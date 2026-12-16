package com.rokidlab.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 复用会话引擎回环测试：真线程 + 管道流，覆盖开流/大数据/窗口流控/FIN/RST/GoAway/奇偶校验 */
class MuxLoopbackTest {

    private class Listener : MuxSession.Listener {
        val openedStreams = ConcurrentLinkedQueue<MuxStream>()
        val closedIds = ConcurrentLinkedQueue<Int>()
        val goAway = AtomicReference<Long?>(null)
        val goAwayLatch = CountDownLatch(1)
        val fatal = AtomicReference<String?>(null)

        override fun onStreamOpened(stream: MuxStream) {
            openedStreams.add(stream)
        }

        override fun onStreamClosed(streamId: Int, reason: String) {
            closedIds.add(streamId)
        }

        override fun onGoAway(code: Long) {
            goAway.compareAndSet(null, code)
            goAwayLatch.countDown()
        }

        override fun onFatal(message: String) {
            fatal.compareAndSet(null, message)
        }
    }

    /** 回环夹具：一对互连的会话 + 各自监听器 */
    private class Rig(val client: MuxSession, val clientListener: Listener, val server: MuxSession, val serverListener: Listener)

    private fun pair(): Rig {
        val c2sIn = PipedInputStream(65536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)
        val clientListener = Listener()
        val serverListener = Listener()
        val client = MuxSession(s2cIn, c2sOut, isClient = true, listener = clientListener)
        val server = MuxSession(c2sIn, s2cOut, isClient = false, listener = serverListener)
        client.start()
        server.start()
        return Rig(client, clientListener, server, serverListener)
    }

    private fun awaitLatch(l: CountDownLatch, seconds: Long = 5) = l.await(seconds, TimeUnit.SECONDS)

    /**
     * 等待对端 onStreamOpened 交付流对象。不能用裸 poll()：SYN 帧经写线程/读线程
     * 异步到达，测试线程 poll 与之存在竞态（曾靠时序运气假绿）。
     */
    private fun awaitStream(listener: Listener, timeoutMs: Long = 5_000): MuxStream {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            listener.openedStreams.poll()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("stream not opened within ${timeoutMs}ms")
    }

    @Test
    fun `open stream and echo data across sessions`() {
        val rig = pair()
        val stream = rig.client.openStream(Channels.CTL)
        val latch = CountDownLatch(1)
        Thread {
            val s = awaitStream(rig.serverListener)
            val buf = ByteArray(64)
            val n = s.read(buf)
            if (n > 0 && String(buf, 0, n) == "hello lablink") latch.countDown()
        }.start()
        stream.write("hello lablink".toByteArray())
        assertTrue(awaitLatch(latch))
    }

    @Test
    fun `large payload is fragmented and reassembled in order`() {
        val rig = pair()
        val stream = rig.client.openStream(Channels.BULK)
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        val got = AtomicReference<ByteArray?>()
        val latch = CountDownLatch(1)
        Thread {
            val s = awaitStream(rig.serverListener)
            val acc = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32768)
            while (acc.size() < payload.size) {
                val n = s.read(buf)
                if (n == -1) break
                acc.write(buf, 0, n)
            }
            got.set(acc.toByteArray())
            latch.countDown()
        }.start()
        stream.write(payload)
        assertTrue(awaitLatch(latch, 15))
        assertArrayEquals(payload, got.get())
    }

    @Test
    fun `send window flow control throttles sender until receiver consumes`() {
        val rig = pair()
        val stream = rig.client.openStream(Channels.BULK)
        // 300KB > 256KB 窗口：对端不读取时写线程停住；读取后应全部送达
        val payload = ByteArray(300_000) { (it % 199).toByte() }
        stream.write(payload)
        Thread.sleep(400)
        val stuckBefore = rig.client.pendingBytes
        assertTrue("window must throttle sender, pending=$stuckBefore", stuckBefore > 0)
        val got = AtomicReference<ByteArray?>()
        val latch = CountDownLatch(1)
        Thread {
            val s = awaitStream(rig.serverListener)
            val acc = java.io.ByteArrayOutputStream()
            val buf = ByteArray(65536)
            while (acc.size() < payload.size) {
                val n = s.read(buf)
                if (n == -1) break
                acc.write(buf, 0, n)
            }
            got.set(acc.toByteArray())
            latch.countDown()
        }.start()
        assertTrue(awaitLatch(latch, 15))
        assertArrayEquals(payload, got.get())
        val deadline = System.currentTimeMillis() + 5_000
        while (rig.client.pendingBytes > 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(0, rig.client.pendingBytes)
    }

    @Test
    fun `fin delivers EOF after buffered data`() {
        val rig = pair()
        val stream = rig.client.openStream(Channels.ASR)
        stream.write("final answer".toByteArray(), fin = true)
        val s = awaitStream(rig.serverListener)
        val buf = ByteArray(64)
        val n1 = s.read(buf)
        assertEquals("final answer", String(buf, 0, n1))
        assertEquals(-1, s.read(buf))
    }

    @Test
    fun `reset makes peer read throw instead of hang`() {
        val rig = pair()
        val stream = rig.client.openStream(Channels.CONFIRM)
        stream.write("x".toByteArray())
        val s = awaitStream(rig.serverListener)
        rig.server.resetStream(Channels.CONFIRM)
        try {
            val buf = ByteArray(64)
            repeat(10) {
                val n = s.read(buf)
                if (n == -1) fail("expected IOException from reset, got EOF")
            }
            fail("expected IOException from reset")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("reset"))
        }
    }

    @Test
    fun `goAway closes session and notifies peer`() {
        val rig = pair()
        rig.server.close(GoAwayCode.NORMAL)
        assertTrue(awaitLatch(rig.clientListener.goAwayLatch))
        assertEquals(GoAwayCode.NORMAL, rig.clientListener.goAway.get())
        assertTrue(rig.client.closed)
    }

    @Test
    fun `ping is echoed by peer`() {
        val rig = pair()
        rig.client.ping(1234)
        val deadline = System.currentTimeMillis() + 2_000
        while (rig.client.framesReceived.get() == 0L && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("peer must echo ping", rig.client.framesReceived.get() > 0)
    }

    @Test
    fun `ping reply does not loop back into ping-pong storm`() {
        // 回归 2026-12-15 真机 ~2200fps 帧洪水：PING 应答曾被对端再回显 → 两端无限乒乓。
        // 修复后：请求有且仅有一个应答，应答（ACK 标志）不再回。
        val rig = pair()
        rig.client.ping(4321)
        Thread.sleep(500) // 给乒乓（此前同一时刻可达数千帧）充分时间暴露
        val clientRx = rig.client.framesReceived.get()
        val serverRx = rig.server.framesReceived.get()
        assertEquals("client 应只收到 1 个 ping 应答", 1L, clientRx)
        assertEquals("server 应只收到 1 个 ping 请求", 1L, serverRx)
        // 隔一段时间不再增长（确认无慢速回弹循环）
        Thread.sleep(300)
        assertEquals(1L, rig.client.framesReceived.get())
        assertEquals(1L, rig.server.framesReceived.get())
    }

    @Test
    fun `ack ping is ignored (no reply to reply)`() {
        val rig = pair()
        rig.server.ping(7, reply = true) // server 发 ACK 应答帧
        Thread.sleep(300)
        assertEquals("client 收到 1 个应答帧", 1L, rig.client.framesReceived.get())
        assertEquals("client 不得应答 ACK ping", 0L, rig.server.framesReceived.get())
    }

    @Test
    fun `ping request and reply carry distinct ack flag`() {
        assertEquals(0, Frame.ping(5).flags)
        assertEquals(FrameFlags.ACK, Frame.ping(5, reply = true).flags)
        assertEquals(FrameType.PING, Frame.ping(5, reply = true).type)
        // ACK 是白名单标志，校验必须放行（否则应答帧会被对端重同步丢弃）
        assertTrue(FrameCodec.validate(Frame.VERSION, FrameType.PING, FrameFlags.ACK, 0, 5))
    }

    @Test
    fun `auto stream ids follow parity - client odd server even`() {
        val rig = pair()
        val c = rig.client.openStream()
        val s = rig.server.openStream()
        assertEquals(1, c.id)
        assertEquals(2, s.id)
        // 客户端收到服务端开的偶数流；服务端收到客户端开的奇数流
        val clientGot = awaitStream(rig.clientListener)
        val serverGot = awaitStream(rig.serverListener)
        assertEquals(0, clientGot.id % 2)
        assertEquals(1, serverGot.id % 2)
    }

    @Test
    fun `inbound stream parity violation triggers protocol error GoAway`() {
        // 我方是服务端：入站 SYN 必须是奇数（客户端开的流）；伪造偶数 SYN = 协议错误
        val fromTest = PipedInputStream(65536)
        val testOut = PipedOutputStream(fromTest)
        val discardIn = PipedInputStream(65536)
        val serverOut = PipedOutputStream(discardIn)
        val listener = Listener()
        val server = MuxSession(fromTest, serverOut, isClient = false, listener = listener)
        server.start()
        // 伪造客户端发来偶数 SYN（服务端开的流才是偶数）
        FrameCodec.encode(Frame(FrameType.DATA, FrameFlags.SYN, 2, 0), testOut)
        testOut.flush()
        // 服务端应回 GoAway(PROTOCOL_ERROR)
        val header = ByteArray(Frame.HEADER_SIZE)
        val deadline = System.currentTimeMillis() + 3_000
        var gotGoAway = false
        while (System.currentTimeMillis() < deadline) {
            var read = 0
            try {
                while (read < Frame.HEADER_SIZE) {
                    val n = discardIn.read(header, read, Frame.HEADER_SIZE - read)
                    if (n == -1) break
                    read += n
                }
                if (read == Frame.HEADER_SIZE && header[1] == FrameType.GO_AWAY.toByte()) {
                    gotGoAway = true
                    break
                }
            } catch (e: IOException) {
                break
            }
        }
        assertTrue("parity violation must yield GoAway", gotGoAway)
        assertTrue(server.closed)
        server.close()
    }
}
