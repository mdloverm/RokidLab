package com.rokidlab.phone.glasses

import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.ControlMessage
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
        attachGate: (() -> Unit)? = null,
        closeGate: (() -> Unit)? = null,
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
        attachGate = attachGate,
        closeGate = closeGate,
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
    fun `glasses ctl topics announce reaches phone onMessage`() {
        // 真机 2026-11-06 回归：眼镜端三次通告、手机端零次收到。
        // 这条用例锁死「服务端主动在 ctl 流发消息 → 手机 onMessage(CTL) 被调用」的完整链路，
        // 包括 LabLinkClient 的静态流读循环与 StreamFramer 分帧。
        fake = FakeGlasses(token)
        val c = newClient(wifiIp = "127.0.0.1", rfcommPort = null)
        client = c
        c.start()
        assertTrue(upLatch.await(3, TimeUnit.SECONDS))
        assertTrue(fake!!.awaitStreams())

        val topics = setOf("rokidlab_show_image", "rokidlab_hud_ctrl", "rokidlab_tool_confirm")
        var delivered: Pair<Int, ByteArray>? = null
        val deadline = System.currentTimeMillis() + 3000
        while (delivered == null && System.currentTimeMillis() < deadline) {
            if (fake!!.send(Channels.CTL, ControlMessage.topicsAnnounce(topics))) {
                delivered = if (messageLatch.await(500, TimeUnit.MILLISECONDS)) received.firstOrNull() else null
            }
            if (delivered == null) Thread.sleep(20)
        }
        assertEquals("message must arrive on ctl stream", Channels.CTL, delivered?.first)
        assertEquals(topics, ControlMessage.parseTopics(delivered?.second ?: ByteArray(0)))
    }

    @Test
    fun `static stream readers consume messages before global active flag is set`() {
        // 真机 2026-11-06 回归（根因 A）：11:11:30 重连后眼镜端连发 4 次
        // `topics announced (accepted=true)`、手机端 rx 持续上涨，onMessage 却一次没调用，
        // 之后 PING 保活使 up=true 永久挂起、彻底不再重连。
        //
        // 原因：attach() 的读线程 while 条件读了**全局** hasActiveSession，而该标志在
        // attach() 之后才置位 —— 读线程 start 后判到 false 立即退出，五条静态流全无消费者。
        // 这里用 attachGate 把「读线程已 start、全局位仍为 false」的窗口撑成确定性时序：
        // gate 期间发的消息必须被消费。修复前必红（读线程早已退出），修复后必绿。
        fake = FakeGlasses(token)
        val topics = setOf("rokidlab_show_image", "rokidlab_hud_ctrl")
        var sentInGate = false
        val c = newClient(
            wifiIp = "127.0.0.1",
            rfcommPort = null,
            attachGate = {
                // 先让五条读线程充分调度（此时 hasActiveSession 仍为 false）
                Thread.sleep(200)
                fake!!.awaitStreams()
                val deadline = System.currentTimeMillis() + 1000
                while (!sentInGate && System.currentTimeMillis() < deadline) {
                    sentInGate = fake!!.send(Channels.CTL, ControlMessage.topicsAnnounce(topics))
                    if (!sentInGate) Thread.sleep(20)
                }
                // 再给读线程消费时间；若它们已退出，消息会永远积压在流缓冲里
                Thread.sleep(200)
            },
        )
        client = c
        c.start()
        assertTrue("session up", upLatch.await(4, TimeUnit.SECONDS))
        assertTrue("gate must have delivered a ctl message", sentInGate)
        assertTrue(
            "ctl message sent before hasActiveSession=true must still reach onMessage",
            messageLatch.await(2, TimeUnit.SECONDS),
        )
        assertEquals(Channels.CTL, received.firstOrNull()?.first)
        assertEquals(topics, ControlMessage.parseTopics(received.first().second))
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

    @Test
    fun `provision retry stays short so link-ready builds session fast`() {
        // 2026-11-26 冷启动 bug：provision(discover) 失败曾按连接失败一样指数退避
        // （1s→2s→4s→…→30s）。冷启动期 CXR 未就绪，provision 连续失败一路退到 30s，
        // 用户「发一条消息」打通 CXR 后仍要干等最多 30s 才重试 discover ⇒ 语音全丢。
        // 修后 provision 失败固定 BASE(1s) 间隔：链路一就绪，≤~1.5s 内必建链。
        fake = FakeGlasses(token)
        val readyAt = java.util.concurrent.atomic.AtomicLong(0L)
        var provisionCalls = 0
        val c = newClient(wifiIp = "127.0.0.1", rfcommPort = fake!!.boundPort, provision = {
            provisionCalls++
            // 前 3 轮模拟 CXR 未就绪，第 4 轮起放行
            if (provisionCalls >= 4) {
                if (readyAt.get() == 0L) readyAt.set(System.currentTimeMillis())
                true
            } else false
        })
        client = c
        c.start()
        // 旧实现：1+2+4s 退避，第 4 轮约在 7s 才发生；新实现：约 3s 内就绪
        assertTrue("session must come up promptly after provision turns ready",
            upLatch.await(5, TimeUnit.SECONDS))
        val ready = readyAt.get()
        assertTrue("provision must have failed a few rounds first, actual=$provisionCalls", provisionCalls >= 4)
        assertTrue("readyAt recorded", ready > 0)
    }

    @Test
    fun `snapshot stays responsive while a dead session is being closed`() {
        // 真机 2026-11-06 13:01:31：ART `Long monitor contention ... connectLoop()
        // (LabLinkClient.kt:196) ... snapshot() for 2.002s` —— ActiveSession.close()
        // 被放在 synchronized(sessionLock) 内，主线程 snapshot() 被卡 2s。
        // closeGate 把「会话清理中」窗口撑成确定性时序：若实现把 gate/close 放回
        // 锁内，下面的 500ms 断言必红（gate 要等 2s 才放行）。
        fake = FakeGlasses(token)
        val closingEntered = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val snapshotDone = CountDownLatch(1)
        val c = newClient(
            wifiIp = "127.0.0.1",
            rfcommPort = null,
            closeGate = {
                closingEntered.countDown()
                allowClose.await(2, TimeUnit.SECONDS)
            },
        )
        client = c
        c.start()
        assertTrue("session up", upLatch.await(3, TimeUnit.SECONDS))

        fake!!.close() // 对端断开 → onTransportDied/onGoAway → closeSession → releaseSession
        assertTrue("closeGate must be entered", closingEntered.await(3, TimeUnit.SECONDS))

        val probe = Thread({ c.snapshot(); snapshotDone.countDown() }, "snapshot-probe")
            .apply { isDaemon = true; start() }
        val responsive = snapshotDone.await(500, TimeUnit.MILLISECONDS)
        allowClose.countDown() // 无论断言结果都放行，避免测试线程泄漏
        probe.join(1000)
        assertTrue(
            "snapshot() must not wait for session close (sessionLock held during close)",
            responsive,
        )
    }

    /** 第六/七轮真机：headless 下 20 条同文 `not delivered` 既刷屏又分不清原因。 */
    @Test
    fun `provision failure log carries the concrete reason and is throttled`() {
        fake = FakeGlasses(token)
        val logs = ConcurrentLinkedQueue<String>()
        val c = LabLinkClient(
            port = fake!!.boundPort,
            wifiIpProvider = { "127.0.0.1" },
            rfcommLocalPortProvider = { null },
            provisionSession = { false },
            onMessage = messageCallback,
            logFn = { logs.add(it) },
            testToken = token,
            provisionFailureReason = { DiscoverReasons.LINK_DOWN },
        )
        client = c
        c.start()
        val deadline = System.currentTimeMillis() + 2500
        while (logs.none { it.contains("not delivered") } && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue(
            "日志必须带出具体原因，实际=$logs",
            logs.any { it.contains(DiscoverReasons.LINK_DOWN) },
        )
        Thread.sleep(1200)
        assertEquals(
            "同一原因的重复退避必须被节流，实际=$logs",
            1,
            logs.count { it.contains("not delivered") },
        )
        assertFalse(c.hasActiveSession)
    }
}
