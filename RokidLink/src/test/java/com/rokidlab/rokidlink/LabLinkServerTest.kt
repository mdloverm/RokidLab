package com.rokidlab.rokidlink

import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.ControlMessage
import com.rokidlab.protocol.LinkEndpoint
import com.rokidlab.protocol.MuxStream
import com.rokidlab.protocol.StreamFramer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * LabLinkServer 端到端测试（真 loopback socket + :protocol LinkEndpoint 扮演手机端）。
 *
 * 覆盖 docs §5/§7 的服务端职责：AUTH 校验、失败拉黑（3 次→限时拉黑）、静态流接入、
 * 上行 sendUp、入站消息分帧、无令牌拒绝、单会话替换。
 */
class LabLinkServerTest {

    private val token = ByteArray(16) { (0x20 + it).toByte() }
    private lateinit var server: LabLinkServer

    private val upLatch = CountDownLatch(1)
    private val downReasons = ConcurrentLinkedQueue<String>()
    private val inbound = ConcurrentLinkedQueue<Pair<Int, ByteArray>>()
    private val inboundLatch = CountDownLatch(1)
    private val listener = object : LabLinkServer.Listener {
        override fun onMessage(streamId: Int, payload: ByteArray) {
            inbound.add(streamId to payload)
            inboundLatch.countDown()
        }

        override fun onSessionUp() {
            upLatch.countDown()
        }

        override fun onSessionDown(reason: String) {
            downReasons.add(reason)
        }
    }

    @Before
    fun setUp() {
        server = LabLinkServer(port = 0, blacklistMs = 500, logFn = { /* 静音 */ })
        server.listener = listener
        server.provisionToken(token)
        assertTrue("server must bind", server.start())
        assertTrue("ephemeral port expected", server.boundPort > 0)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    /** 手机端替身：连上、AUTH、开五条静态流。 */
    private class PhoneRig(serverPort: Int, authToken: ByteArray) {
        val socket = Socket("127.0.0.1", serverPort)
        val endpoint = LinkEndpoint(isClient = true, listener = object : LinkEndpoint.Listener {})
        val channels: Map<String, MuxStream>

        init {
            endpoint.start(
                socket.getInputStream(),
                socket.getOutputStream(),
                LinkEndpoint.Config(token = authToken),
            )
            channels = endpoint.openStaticChannels()
        }

        /** 从指定通道读一条完整消息（阻塞带超时）。 */
        fun readMessage(streamId: Int, timeoutMs: Long = 3000): ByteArray {
            val stream = channels.values.first { it.id == streamId }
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
            runCatching { socket.close() }
        }
    }

    /** AUTH 预期失败的连接（如错令牌/被拉黑）：尝试握手，返回 socket 供关闭。 */
    private fun failingPhone(port: Int, authToken: ByteArray): Socket {
        val socket = Socket("127.0.0.1", port)
        val endpoint = LinkEndpoint(isClient = true, listener = object : LinkEndpoint.Listener {})
        try {
            endpoint.start(
                socket.getInputStream(),
                socket.getOutputStream(),
                LinkEndpoint.Config(token = authToken),
            )
        } catch (_: Exception) {
            // AUTH 被拒/连接被断：预期的失败路径
            // ⚠️ 不能立刻返回让调用方 close socket：服务端 handleConnection 在独立线程，
            // 客户端过早 FIN 会让它走 "connection dropped before session"（不计 strikes），
            // 导致 3 次错令牌只记到 2 次的 flake。等服务端记完再交还 socket。
            Thread.sleep(50)
        }
        return socket
    }

    @Test
    fun `auth brings session up and upstream message reaches phone asr stream`() {
        val phone = PhoneRig(server.boundPort, token)
        assertTrue("session up expected", upLatch.await(3, TimeUnit.SECONDS))
        assertTrue(server.hasActiveSession)

        // 手机端开流与服务端感知存在竞态窗口：sendUp 失败时短暂重试（轮询直到送达）
        val payload = "ASR 文字测试".toByteArray(Charsets.UTF_8)
        var received: ByteArray? = null
        val deadline = System.currentTimeMillis() + 3000
        while (received == null && System.currentTimeMillis() < deadline) {
            if (server.sendUp(Channels.ASR, payload)) {
                received = try {
                    phone.readMessage(Channels.ASR, timeoutMs = 500)
                } catch (e: AssertionError) {
                    null
                }
            }
            if (received == null) Thread.sleep(20)
        }
        assertTrue("upstream message must reach phone", payload.contentEquals(received))
        phone.close()
    }

    @Test
    fun `inbound framed message is delivered to listener`() {
        val phone = PhoneRig(server.boundPort, token)
        assertTrue(upLatch.await(3, TimeUnit.SECONDS))
        val message = "{\"cbId\":\"t1\",\"name\":\"tap\"}".toByteArray(Charsets.UTF_8)
        phone.channels.getValue("ctl").write(StreamFramer.frame(message))
        assertTrue(inboundLatch.await(3, TimeUnit.SECONDS))
        val entry = inbound.first()
        assertEquals(Channels.CTL, entry.first)
        assertTrue(message.contentEquals(entry.second))
        phone.close()
    }

    @Test
    fun `wrong token rejected three times then address blacklisted then recovered`() {
        val wrong = ByteArray(16) { 0x00 }
        repeat(3) { attempt ->
            val socket = failingPhone(server.boundPort, wrong)
            socket.close()
            assertFalse("no session from wrong token #$attempt", server.hasActiveSession)
        }
        assertEquals(3L, server.authFailures.get())
        // 拉黑窗口（500ms）内即使携带正确令牌也被拒
        val blacklisted = runCatching { PhoneRig(server.boundPort, token) }
        assertTrue("correct token must be rejected while blacklisted", blacklisted.isFailure)
        blacklisted.getOrNull()?.close()
        assertFalse(server.hasActiveSession)
        assertEquals(0L, server.sessionsOpened.get())
        // 拉黑过期后恢复
        Thread.sleep(600)
        val recovered = PhoneRig(server.boundPort, token)
        assertTrue("session up after blacklist expiry", upLatch.await(3, TimeUnit.SECONDS))
        assertTrue(server.hasActiveSession)
        recovered.close()
    }

    @Test
    fun `no token provisioned rejects everything`() {
        server.stop()
        val unprovisioned = LabLinkServer(port = 0, blacklistMs = 500, logFn = { })
        var upCount = 0
        unprovisioned.listener = object : LabLinkServer.Listener {
            override fun onMessage(streamId: Int, payload: ByteArray) = Unit
            override fun onSessionUp() { upCount++ }
        }
        assertTrue(unprovisioned.start())
        try {
            val socket = failingPhone(unprovisioned.boundPort, token)
            socket.close()
            assertFalse(unprovisioned.hasActiveSession)
            assertEquals(0, upCount)
        } finally {
            unprovisioned.stop()
        }
    }

    @Test
    fun `half-open transport tears down session immediately with reason`() {
        // 真机 2026-11-06 回归：RFCOMM 通道被别的隧道踢掉时，眼镜→手机方向静默死亡，
        // 会话仍显示 ACTIVE 直到 30s 后判死。宿主必须在传输 EOF 当刻就拆会话并通知。
        val phone = PhoneRig(server.boundPort, token)
        assertTrue(upLatch.await(3, TimeUnit.SECONDS))
        assertTrue(server.hasActiveSession)

        // 不发 GO_AWAY、不走 endpoint.close()：模拟进程被杀/单向链路断裂
        phone.socket.close()

        val deadline = System.currentTimeMillis() + 3000
        while (downReasons.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("host must be notified about transport death", downReasons.isNotEmpty())
        assertTrue(
            "reason must name the dead direction, got ${downReasons.first()}",
            downReasons.first().startsWith("transport-reader"),
        )
        assertFalse(server.hasActiveSession)
        phone.close()
    }

    @Test
    fun `new session replaces stale one`() {
        val first = PhoneRig(server.boundPort, token)
        assertTrue(upLatch.await(3, TimeUnit.SECONDS))
        // 第二个客户端连上后替换式单会话生效
        val second = PhoneRig(server.boundPort, token)
        // 旧会话被服务端关闭：客户端侧 mux 会话收到 GoAway 进入 closed
        val deadline = System.currentTimeMillis() + 3000
        while (first.endpoint.session?.closed != true && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("old session must be torn down", first.endpoint.session?.closed == true)
        assertTrue("new session must stay active", server.hasActiveSession)
        second.close()
    }

    /**
     * 生产时序回归：手机端在 onSessionUp 里**立即**发 TOPICS? 请求（此时眼镜端
     * 可能刚 attach 完 ctl 流）。若这条请求被丢弃，手机端白名单永远为空，
     * 下行迁移静默失效且无任何报错 —— 必须靠端到端真 socket 才能抓到。
     */
    @Test
    fun `ctl topics request right after session up is answered with capabilities`() {
        val phone = PhoneRig(server.boundPort, token)
        val topics = setOf("rokidlab_show_image", "rokidlab_hud_ctrl", "rokidlab_tool_confirm")
        server.listener = object : LabLinkServer.Listener {
            override fun onMessage(streamId: Int, payload: ByteArray) {
                if (ControlMessage.isTopicsRequest(payload)) {
                    server.sendUp(Channels.CTL, ControlMessage.topicsAnnounce(topics))
                }
            }

            // 替换 listener 后必须自己放行 upLatch，否则等的是上一个默认 listener 的计数
            override fun onSessionUp() { upLatch.countDown() }
        }
        assertTrue("session up expected", upLatch.await(3, TimeUnit.SECONDS))
        // 不 sleep：刻意复现「AUTH 一完成就发请求」的最坏时序
        phone.channels.getValue("ctl").write(
            StreamFramer.frame(ControlMessage.topicsRequest())
        )
        val reply = phone.readMessage(Channels.CTL, timeoutMs = 3000)
        assertEquals(topics, ControlMessage.parseTopics(reply))
        phone.close()
    }

    /**
     * 与手机端 LabLinkClientTest 对称的根因 A 回归（docs §14.9）：
     * onSessionUp 里 currentSession 已置位、hasActiveSession 仍是 false 的窗口内，
     * 手机端 SYN 到达会起静态流读线程。旧实现读循环用全局 while (hasActiveSession)，
     * 读线程判到 false 立即退出 ⇒ ctl 流永久无消费者、TOPICS? 无人应答、
     * 下行 100% 回落 CXR，而 PING 仍刷新 lastActivityAt 永不判死。修复前这条必红。
     */
    @Test
    fun `static stream readers consume messages before global active flag is set`() {
        server.stop()
        val holder = AtomicReference<PhoneRig?>(null)
        val sentInGate = CountDownLatch(1)
        val gated = LabLinkServer(
            port = 0, blacklistMs = 500, logFn = { },
            attachGate = {
                // AUTH 响应先于客户端 openStaticChannels，等 PhoneRig 构造完再发消息
                val deadline = System.currentTimeMillis() + 2_000
                while (holder.get() == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
                Thread.sleep(200) // 让五条读线程充分调度；此刻 hasActiveSession 仍为 false
                holder.get()?.let { p ->
                    p.channels.getValue("ctl").write(
                        StreamFramer.frame("{\"gate\":1}".toByteArray(Charsets.UTF_8))
                    )
                    sentInGate.countDown()
                }
                Thread.sleep(200) // 给读线程消费时间；若它们已退出，消息会永远积压在流缓冲里
            },
        )
        gated.listener = listener
        gated.provisionToken(token)
        assertTrue(gated.start())
        server = gated

        val phone = PhoneRig(gated.boundPort, token)
        holder.set(phone)
        assertTrue("session up", upLatch.await(4, TimeUnit.SECONDS))
        assertTrue("gate must have delivered a ctl message", sentInGate.await(0, TimeUnit.MILLISECONDS))
        assertTrue(
            "message sent while hasActiveSession=false must still reach onMessage",
            inboundLatch.await(2, TimeUnit.SECONDS),
        )
        phone.close()
    }

    /**
     * 与手机端 releaseSession 对称的锁竞争回归（docs §14.11）：
     * 旧实现 closeCurrentSession 在 synchronized(sessionLock) 内跑完整 ActiveSession.close()
     * （endpoint.close/join、socket.close、log→snapshot 重入、onSessionDown），
     * 持锁约 2s，主线程 snapshot() 被卡住。把 closeGate 放回锁内即必红。
     */
    @Test
    fun `snapshot stays responsive while a dead session is being closed`() {
        server.stop()
        val closingEntered = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val snapshotDone = CountDownLatch(1)
        val gated = LabLinkServer(
            port = 0, blacklistMs = 500, logFn = { },
            closeGate = {
                closingEntered.countDown()
                allowClose.await(2, TimeUnit.SECONDS)
            },
        )
        gated.listener = listener
        gated.provisionToken(token)
        assertTrue(gated.start())
        server = gated

        val phone = PhoneRig(gated.boundPort, token)
        assertTrue(upLatch.await(3, TimeUnit.SECONDS))
        phone.socket.close() // 触发 reader EOF → onTransportDied → closeSession
        assertTrue("closeGate must be entered", closingEntered.await(3, TimeUnit.SECONDS))

        val probe = Thread({ gated.snapshot(); snapshotDone.countDown() }, "snapshot-probe")
            .apply { isDaemon = true; start() }
        val responsive = snapshotDone.await(500, TimeUnit.MILLISECONDS)
        allowClose.countDown() // 无论断言结果都放行，避免测试线程泄漏
        probe.join(1_000)
        assertTrue("snapshot() must not wait for session close (sessionLock held during close)", responsive)
        phone.close()
    }
}
