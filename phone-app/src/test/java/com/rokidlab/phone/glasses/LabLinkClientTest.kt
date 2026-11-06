package com.rokidlab.phone.glasses

import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.LinkEndpoint
import com.rokidlab.protocol.MuxStream
import com.rokidlab.protocol.StreamFramer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * LabLinkClient 端到端测试（真 loopback socket + :protocol LinkEndpoint 扮演眼镜端）。
 *
 * 覆盖：WiFi 传输建连、WiFi 失败回落蓝牙隧道、令牌引导门控（provision=false 不建连）、
 * 上行消息（眼镜→手机 asr 流）、下行 send（手机→眼镜 ctl 流）。
 */
class LabLinkClientTest {

    private val token = ByteArray(16) { (0x10 + it).toByte() }

    /** 眼镜端替身：LinkEndpoint 服务端角色 + 静态流登记。 */
    private class FakeGlasses(authToken: ByteArray) {
        val serverSocket = ServerSocket(0)
        val boundPort: Int get() = serverSocket.localPort
        private val streams = java.util.concurrent.ConcurrentHashMap<Int, MuxStream>()
        private val serverLatch = CountDownLatch(1)
        private val endpoint = LinkEndpoint(isClient = false, listener = object : LinkEndpoint.Listener {
            override fun onStreamOpened(stream: MuxStream) {
                streams[stream.id] = stream
                serverLatch.countDown()
            }
        })
        private var accepted: Socket? = null

        init {
            Thread {
                try {
                    val s = serverSocket.accept()
                    accepted = s
                    s.tcpNoDelay = true
                    s.soTimeout = 5_000
                    endpoint.start(
                        s.getInputStream(),
                        s.getOutputStream(),
                        LinkEndpoint.Config(token = authToken),
                        postAuthAction = { s.soTimeout = 0 },
                    )
                } catch (_: Exception) {
                    // catch-ok: 测试结束关闭 socket 的正常路径
                }
            }.apply { isDaemon = true; start() }
        }

        /** 等客户端开流（带超时）。 */
        fun awaitStreams(timeoutMs: Long = 3000): Boolean = serverLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** 眼镜端上行一条消息（StreamFramer 分帧写入指定静态流）。 */
        fun send(streamId: Int, payload: ByteArray): Boolean {
            val stream = streams[streamId] ?: return false
            stream.write(StreamFramer.frame(payload))
            return true
        }

        /** 读取手机端下行的一条消息（带超时）。 */
        fun receive(streamId: Int, timeoutMs: Long = 3000): ByteArray {
            val stream = streams[streamId] ?: throw AssertionError("stream $streamId not open")
            val acc = StreamFramer.Accumulator()
            val buf = ByteArray(16 * 1024)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val n = stream.read(buf)
                if (n == -1) throw AssertionError("stream $streamId EOF")
                val messages = acc.feed(buf, 0, n)
                if (messages.isNotEmpty()) return messages.first()
            }
            throw AssertionError("timeout waiting message on stream $streamId")
        }

        fun close() {
            runCatching { endpoint.close() }
            runCatching { accepted?.close() }
            runCatching { serverSocket.close() }
        }
    }

    private val received = ConcurrentLinkedQueue<Pair<Int, ByteArray>>()
    private val messageLatch = CountDownLatch(1)
    private val upLatch = CountDownLatch(1)
    private val downReasons = ConcurrentLinkedQueue<String>()
    private val upCallback = { upLatch.countDown() }
    private val messageCallback: (Int, ByteArray) -> Unit = { streamId, payload ->
        received.add(streamId to payload)
        messageLatch.countDown()
    }

    private var client: LabLinkClient? = null
    private var fake: FakeGlasses? = null

    private fun newClient(
        wifiIp: String,
        rfcommPort: Int?,
        provision: () -> Boolean = { true },
    ): LabLinkClient = LabLinkClient(
        port = checkNotNull(fake?.boundPort),
        wifiIpProvider = { wifiIp },
        rfcommLocalPortProvider = { rfcommPort },
        provisionSession = provision,
        onMessage = messageCallback,
        onSessionUp = upCallback,
        onSessionDown = { downReasons.add(it) },
        logFn = { /* 静音 */ },
        // 测试两端共享同一固定令牌（生产由 ll_discover 下发，此处无该环节）
        testToken = token,
    )

    @After
    fun tearDown() {
        client?.stop()
        fake?.close()
    }

    @Test
    fun `wifi transport brings session up and upstream message arrives`() {
        fake = FakeGlasses(token)
        val c = newClient(wifiIp = "127.0.0.1", rfcommPort = null)
        client = c
        c.start()
        assertTrue("session up", upLatch.await(3, TimeUnit.SECONDS))
        assertTrue(c.hasActiveSession)
        assertTrue("fake glasses saw static streams", fake!!.awaitStreams())

        // 眼镜端上行（asr 流）→ 手机 onMessage
        val payload = "你好，来自眼镜".toByteArray(Charsets.UTF_8)
        var delivered: Pair<Int, ByteArray>? = null
        val deadline = System.currentTimeMillis() + 3000
        while (delivered == null && System.currentTimeMillis() < deadline) {
            if (fake!!.send(Channels.ASR, payload)) {
                delivered = try {
                    if (messageLatch.await(500, TimeUnit.MILLISECONDS)) received.first() else null
                } catch (e: AssertionError) {
                    null
                }
            }
            if (delivered == null) Thread.sleep(20)
        }
        assertEquals(Channels.ASR, delivered?.first)
        assertTrue(payload.contentEquals(delivered?.second ?: ByteArray(0)))
    }

    @Test
    fun `downstream send reaches glasses ctl stream`() {
        fake = FakeGlasses(token)
        val c = newClient(wifiIp = "127.0.0.1", rfcommPort = null)
        client = c
        c.start()
        assertTrue(upLatch.await(3, TimeUnit.SECONDS))
        assertTrue(fake!!.awaitStreams())
        // 客户端刚开流，服务端流登记有竞态窗口：短暂重试
        val message = "{\"cmd\":\"hud\"}".toByteArray(Charsets.UTF_8)
        var ok = false
        val deadline = System.currentTimeMillis() + 3000
        while (!ok && System.currentTimeMillis() < deadline) {
            ok = c.send(Channels.CTL, message)
            if (!ok) {
                Thread.sleep(20)
                continue
            }
            ok = try {
                message.contentEquals(fake!!.receive(Channels.CTL, timeoutMs = 500))
            } catch (e: AssertionError) {
                false
            }
        }
        assertTrue("downstream message must reach glasses", ok)
    }

    @Test
    fun `wifi failure falls back to rfcomm tunnel`() {
        fake = FakeGlasses(token)
        // WiFi 目标用黑洞地址（不可达 → 2s 超时/快速拒绝），强制走蓝牙隧道兜底；
        // 注意测试端口与假眼镜一致，所以 WiFi 目标不能是本机回环（会直接连上假眼镜）
        val c = newClient(wifiIp = "10.255.255.1", rfcommPort = fake!!.boundPort)
        client = c
        c.start()
        assertTrue("session up via rfcomm fallback", upLatch.await(6, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertTrue("route desc: ${c.snapshot()}", c.snapshot().contains("BT-tunnel"))
    }

    @Test
    fun `provision gate blocks connect when token not delivered`() {
        fake = FakeGlasses(token)
        var provisionCalls = 0
        val c = newClient(wifiIp = "127.0.0.1", rfcommPort = fake!!.boundPort, provision = {
            provisionCalls++
            false
        })
        client = c
        c.start()
        // 引导失败的轮次不建连：等几轮调用后仍无会话
        Thread.sleep(1500)
        assertTrue("provision must have been retried", provisionCalls >= 2)
        assertFalse(c.hasActiveSession)
        assertEquals(0L, c.sessionsOpened.get())
        assertTrue(downReasons.isEmpty())
    }
}
