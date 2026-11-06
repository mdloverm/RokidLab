package com.rokidlab.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 端点集成测试：AUTH 握手 + 静态通道 + keepalive 判死（短时序注入） */
class LinkEndpointTest {

    private class Recorder : LinkEndpoint.Listener {
        val states = ConcurrentLinkedQueue<LinkEndpoint.State>()
        val openedIds = ConcurrentLinkedQueue<Int>()
        val activeLatch = CountDownLatch(1)
        val deadLatch = CountDownLatch(1)
        val rejected = AtomicReference<String?>(null)

        override fun onStateChanged(state: LinkEndpoint.State) {
            states.add(state)
            if (state == LinkEndpoint.State.ACTIVE) activeLatch.countDown()
        }

        override fun onStreamOpened(stream: MuxStream) {
            openedIds.add(stream.id)
        }

        override fun onDead() {
            deadLatch.countDown()
        }

        override fun onFatal(message: String) {
            rejected.compareAndSet(null, message)
        }
    }

    private fun pipes(): Pair<Pair<PipedInputStream, PipedOutputStream>, Pair<PipedInputStream, PipedOutputStream>> {
        // 接线：client.output → server.input；server.output → client.input（不可接成自环）
        val clientIn = PipedInputStream(65536)
        val serverOut = PipedOutputStream(clientIn)
        val serverIn = PipedInputStream(65536)
        val clientOut = PipedOutputStream(serverIn)
        return (clientIn to clientOut) to (serverIn to serverOut)
    }

    /** 线程无关管道（PipedInput/Output 的「写端线程死亡」检测会误伤 AUTH 临时线程，见 OneWayPipe） */
    private fun pipes2(): Pair<Pair<InputStream, OutputStream>, Pair<InputStream, OutputStream>> {
        val c2s = OneWayPipe() // client.src → server.dst
        val s2c = OneWayPipe() // server.src → client.dst
        return (s2c.dst to c2s.src) to (c2s.dst to s2c.src)
    }

    @Test
    fun `full handshake then five static channels open on both ends`() {
        val (cPipes, sPipes) = pipes2()
        val (cIn, cOut) = cPipes
        val (sIn, sOut) = sPipes
        val token = LinkEndpoint.newToken()
        val clientRec = Recorder()
        val serverRec = Recorder()
        val client = LinkEndpoint(isClient = true, listener = clientRec)
        val server = LinkEndpoint(isClient = false, listener = serverRec)
        val serverThread = Thread { server.start(sIn, sOut, LinkEndpoint.Config(token)) }
        serverThread.start()
        client.start(cIn, cOut, LinkEndpoint.Config(token))
        serverThread.join(5_000)
        assertTrue(clientRec.activeLatch.await(2, TimeUnit.SECONDS))
        assertTrue(serverRec.activeLatch.await(2, TimeUnit.SECONDS))
        assertEquals(LinkEndpoint.State.ACTIVE, client.state)
        assertEquals(LinkEndpoint.State.ACTIVE, server.state)

        val channels = client.openStaticChannels()
        assertEquals(setOf("ctl", "asr", "confirm", "media", "bulk"), channels.keys)
        val deadline = System.currentTimeMillis() + 3_000
        while (serverRec.openedIds.size < 5 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf(1, 3, 5, 7, 9), serverRec.openedIds.toList())

        // ctl 通道双向数据
        val got = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        val serverCtl = server.session?.stream(Channels.CTL)
        assertNotNull(serverCtl)
        Thread {
            val buf = ByteArray(64)
            val n = serverCtl!!.read(buf)
            if (n > 0) got.set(String(buf, 0, n))
            latch.countDown()
        }.start()
        channels["ctl"]!!.write("ping-over-ctl".toByteArray())
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        assertEquals("ping-over-ctl", got.get())
        client.close()
        server.close()
    }

    @Test
    fun `wrong token is rejected on both ends`() {
        val (cPipes, sPipes) = pipes()
        val (cIn, cOut) = cPipes
        val (sIn, sOut) = sPipes
        val clientRec = Recorder()
        val serverRec = Recorder()
        val client = LinkEndpoint(isClient = true, listener = clientRec)
        val server = LinkEndpoint(isClient = false, listener = serverRec)
        val serverError = AtomicReference<Exception?>()
        val serverThread = Thread {
            try {
                // token 必须 16 字节（Config 构造约束）
                server.start(sIn, sOut, LinkEndpoint.Config(ByteArray(16) { 0x11 }))
            } catch (e: Exception) {
                serverError.set(e)
            }
        }
        serverThread.start()
        try {
            client.start(cIn, cOut, LinkEndpoint.Config(ByteArray(16) { 0x22 }))
            fail("client must be rejected")
        } catch (e: AuthException) {
            assertEquals("AUTH rejected by peer", e.message)
        }
        serverThread.join(5_000)
        assertNotNull(serverError.get())
        assertTrue(serverError.get() is AuthException)
        assertEquals(LinkEndpoint.State.CLOSED, client.state)
        assertEquals(LinkEndpoint.State.CLOSED, server.state)
    }

    @Test
    fun `silent peer triggers dead detection within injected window`() {
        // 伪造对端：完成 AUTH 后永久静默（既不发 PONG 也不发任何帧）
        val (cPipes, sPipes) = pipes2()
        val (cIn, cOut) = cPipes
        val (sIn, sOut) = sPipes
        val token = LinkEndpoint.newToken()
        val deadLatch = CountDownLatch(1)
        val rec = object : LinkEndpoint.Listener by Recorder() {
            override fun onDead() = deadLatch.countDown()
        }
        val client = LinkEndpoint(
            isClient = true,
            listener = rec,
            pingIntervalMs = 50,
            deadAfterMs = 300,
        )
        // 静默对端：读 AUTH 请求 → 回应答 → 之后什么也不做
        val fakePeer = Thread {
            val sin = DataInputStream(sIn)
            val sout = DataOutputStream(sOut)
            val req = Auth.readRequest(sin)
            Auth.writeResponse(sout, Auth.Response(true, req.version, req.caps))
            Thread.sleep(10_000) // 永不读、永不写
        }
        fakePeer.isDaemon = true
        fakePeer.start()
        client.start(cIn, cOut, LinkEndpoint.Config(token))
        val t0 = System.currentTimeMillis()
        assertTrue("dead must be detected", deadLatch.await(3, TimeUnit.SECONDS))
        assertTrue("detection must be near deadAfter(300ms), took ${System.currentTimeMillis() - t0}ms",
            System.currentTimeMillis() - t0 < 2_000)
        // onDead 先于 close 完成：轮询等待状态收敛，不假设原子性
        val deadline = System.currentTimeMillis() + 1_000
        while (client.state != LinkEndpoint.State.CLOSED && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(LinkEndpoint.State.CLOSED, client.state)
    }

    @Test
    fun `live peer with pings never triggers dead detection`() {
        val (cPipes, sPipes) = pipes2()
        val (cIn, cOut) = cPipes
        val (sIn, sOut) = sPipes
        val token = LinkEndpoint.newToken()
        val clientRec = Recorder()
        val serverRec = Recorder()
        val client = LinkEndpoint(isClient = true, listener = clientRec, pingIntervalMs = 50, deadAfterMs = 300)
        val server = LinkEndpoint(isClient = false, listener = serverRec, pingIntervalMs = 50, deadAfterMs = 300)
        val serverThread = Thread { server.start(sIn, sOut, LinkEndpoint.Config(token)) }
        serverThread.start()
        client.start(cIn, cOut, LinkEndpoint.Config(token))
        serverThread.join(5_000)
        // 1 秒内双向 PING 持续 → 双端都不得判死
        Thread.sleep(1_000)
        assertEquals(LinkEndpoint.State.ACTIVE, client.state)
        assertEquals(LinkEndpoint.State.ACTIVE, server.state)
        assertTrue("client must have received ping echoes", client.session!!.framesReceived.get() > 0)
        assertTrue("server must have received pings", server.session!!.framesReceived.get() > 0)
        client.close()
        server.close()
    }
}
