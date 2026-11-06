package com.rokidlab.phone.glasses

import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.LinkEndpoint
import com.rokidlab.protocol.LinkTiming
import com.rokidlab.protocol.MuxStream
import com.rokidlab.protocol.StreamFramer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * LabLink 客户端（手机端，docs/lablink-protocol-design.md v3.1）
 *
 * 单条多路复用数据面的客户端宿主，与眼镜端 LabLinkServer 配对：
 * - 传输选择与 AsrPushClient 同纪律：WiFi 直连眼镜 [GLASSES_PORT] 优先（每次重连重新取 IP），
 *   不可达回落蓝牙隧道（经 [rfcommLocalPortProvider] 拿 127.0.0.1 本地端口 ——
 *   ConnectionRouteManager.tunnelTo(7700) → RFCOMM → 眼镜 127.0.0.1:7700）。
 * - AUTH：携带 16B 会话令牌（[sessionTokenB64]，已由调用方经 CXR ll_discover 下发到眼镜端）。
 *   每轮建连前先调 [provisionSession] 确认令牌已引导 —— 未引导就连 = 白吃 AUTH 失败拉黑。
 * - 五条静态流（ctl/asr/confirm/media/bulk）开流后逐流挂读循环，消息经
 *   [StreamFramer] 分帧重组后回调 [onMessage]（流上消息边界；载荷沿用旧 4B 长度头语义）。
 * - keepalive/判死内嵌于 [LinkEndpoint]（10s PING / 30s 无帧判死，双端对称）。
 * - 退避重连：建连后断开 1s 快速重连；一直建不起来指数退避到 30s 封顶（±20% 抖动）。
 *
 * 迁移缝（旁路新建、旧路不删）：本客户端活跃时，眼镜端把上行消息改走 asr 流
 * （AsrPushServer 内的分流），旧推送通道保留但静默 —— 手机端接入即自动切换，无重复投递。
 */
class LabLinkClient(
    /** 监听端口（测试注入临时端口；生产恒 7700） */
    private val port: Int = GLASSES_PORT,
    /** 眼镜 WiFi IP（每次重连重新取；空串 = 直接走蓝牙隧道） */
    private val wifiIpProvider: () -> String,
    /** 蓝牙隧道本地端口提供方（null = 隧道不可用） */
    private val rfcommLocalPortProvider: () -> Int?,
    /** 每轮建连前调用：经 CXR ll_discover 下发会话令牌（幂等）。false = 未送达，本轮跳过连接 */
    private val provisionSession: () -> Boolean,
    /** 收到一条完整业务消息（已分帧重组）。回调运行在 LabLink 读线程，消费方自行切换 */
    private val onMessage: (streamId: Int, payload: ByteArray) -> Unit,
    private val onSessionUp: (() -> Unit)? = null,
    private val onSessionDown: ((reason: String) -> Unit)? = null,
    /** 日志出口（生产传 android.util.Log；默认 println 供 JVM 测试） */
    private val logFn: (String) -> Unit = { println("[LabLinkClient] $it") },
    /** 令牌注入（仅测试用：测试两端须共享同一固定令牌；生产恒内部随机生成） */
    testToken: ByteArray? = null,
) {
    companion object {
        /** 眼镜端 LabLinkServer 监听端口（与其 LabLinkServer.DEFAULT_PORT 一致） */
        const val GLASSES_PORT = 7700

        /** WiFi 建链超时（LinkTiming.WIFI_CONNECT_MS 同值；独立常量便于按端调参） */
        private const val WIFI_CONNECT_TIMEOUT_MS = 2_000

        private const val RECONNECT_BASE_MS = LinkTiming.RECONNECT_BACKOFF_MS
        private const val RECONNECT_MAX_MS = LinkTiming.RECONNECT_BACKOFF_MAX_MS
    }

    /** 16B 会话令牌（本端生成；经 ll_discover 下发，AUTH 携带同值） */
    private val token: ByteArray = testToken ?: LinkEndpoint.newToken()

    /** 令牌 Base64 形式（ll_discover 载荷用）。java.util.Base64：minSdk 28 可用，且 JVM 测试无 Android stub 问题 */
    val sessionTokenB64: String =
        java.util.Base64.getEncoder().encodeToString(token)

    @Volatile
    var hasActiveSession: Boolean = false
        private set

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    /** 当前连接（stop 时关闭以解除读阻塞；仅 interrupt 无法中断 IO 读） */
    @Volatile
    private var conn: Socket? = null

    private var lastRouteDesc: String = ""

    // ── 度量 ──
    val sessionsOpened = AtomicLong(0)
    val authFailures = AtomicLong(0)
    private var currentSession: ActiveSession? = null
    private val sessionLock = Any()

    /** 上行写执行器：单线程串行，绝不阻塞调用方线程（半开 socket 的 write 无超时） */
    private val upstreamWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lablink-client-writer").apply { isDaemon = true }
    }
    private val pendingUpstream = AtomicLong(0)
    private val maxPendingUpstream = 4

    private inner class ActiveSession(
        val endpoint: LinkEndpoint,
        val socket: Socket,
        val routeDesc: String,
    ) {
        private val closed = AtomicBoolean(false)
        private val readers = mutableListOf<Thread>()

        fun attach(stream: MuxStream) {
            val framer = StreamFramer.Accumulator()
            val t = Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    while (hasActiveSession && !closed.get()) {
                        val n = stream.read(buf)
                        if (n == -1) break
                        for (msg in framer.feed(buf, 0, n)) {
                            runCatching { onMessage(stream.id, msg) }
                                .onFailure { logFn("onMessage(${stream.id}) error: ${it.message}") }
                        }
                    }
                } catch (_: IOException) {
                    // catch-ok: 会话关闭/传输断开均为正常退出路径
                }
            }, "lablink-client-rx-${Channels.nameOf(stream.id)}").apply { isDaemon = true }
            synchronized(readers) { readers.add(t) }
            t.start()
        }

        fun close(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            endpoint.close()
            try { socket.close() } catch (_: Exception) {} // catch-ok: 解除读阻塞，关闭失败无补救
        }
    }

    // ── 生命周期 ──

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ connectLoop() }, "lablink-client").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { conn?.close() } catch (_: Exception) {} // catch-ok: 解除阻塞，关闭失败无补救
        conn = null
        thread?.interrupt()
        thread?.join(2000)
        thread = null
        pendingUpstream.set(0)
    }

    private fun connectLoop() {
        var connectFailures = 0
        while (running.get()) {
            var established = false
            try {
                // 令牌引导前置：眼镜端没拿到令牌时 AUTH 必败（还会白吃 3 次拉黑）
                if (!provisionSession()) {
                    logFn("ll_discover not delivered, skip connect this round")
                } else {
                    connectOne()
                    established = true
                    connectFailures = 0
                }
            } catch (e: Exception) {
                if (running.get()) {
                    logFn("connect error ($lastRouteDesc): ${e.message}")
                    if (e is com.rokidlab.protocol.AuthException) authFailures.incrementAndGet()
                }
            }
            if (established) {
                // ⚠️ 会话存活期间挂起本循环（绝不能走清理分支把刚建的会话关掉）；
                // 死亡（判死/EOF/GoAway/stop）由 endpointListener → closeSession 通知并复位标志
                while (running.get() && hasActiveSession) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            // 清理本轮残留（连接失败的半开 socket / 死亡会话的 endpoint）
            synchronized(sessionLock) {
                currentSession?.close("reconnect")
                currentSession = null
            }
            // 死亡通知已由 closeSession 发出（hasActiveSession 已复位）；仅竞态残留时在此补发
            if (established && hasActiveSession) {
                hasActiveSession = false
                runCatching { onSessionDown?.invoke("disconnected") }
            }
            if (!running.get()) break
            if (!established) connectFailures++
            // 建连后断开 = 短暂掉线，1s 快速重连；建不起来 = 对端不可达，指数退避 + 抖动
            val base = if (established) RECONNECT_BASE_MS else {
                val step = minOf(connectFailures - 1, 5).coerceAtLeast(0)
                (RECONNECT_BASE_MS shl step).coerceAtMost(RECONNECT_MAX_MS)
            }
            val jitter = (base * 0.2 * (Random.nextDouble() * 2 - 1)).toLong()
            val delay = (base + jitter).coerceAtLeast(200)
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun connectOne() {
        // 1) WiFi 直连优先
        val wifiIp = runCatching { wifiIpProvider() }.getOrDefault("").trim()
        if (wifiIp.isNotEmpty()) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(wifiIp, port), WIFI_CONNECT_TIMEOUT_MS)
                authAndActivate(s, "WiFi($wifiIp:$port)")
                return
            } catch (e: Exception) {
                runCatching { s.close() }
                if (!running.get()) throw e
                logFn("WiFi $wifiIp:$port unavailable (${e.javaClass.simpleName}), fallback RFCOMM tunnel")
            }
        }
        // 2) 蓝牙隧道兜底：127.0.0.1:localPort → RFCOMM → 眼镜 127.0.0.1:7700
        val localPort = rfcommLocalPortProvider()
            ?: throw IOException("no transport (no wifi ip, no bt tunnel)")
        val s = Socket()
        s.connect(InetSocketAddress("127.0.0.1", localPort), WIFI_CONNECT_TIMEOUT_MS)
        authAndActivate(s, "BT-tunnel(:$localPort→:$port)")
    }

    private fun authAndActivate(socket: Socket, routeDesc: String) {
        lastRouteDesc = routeDesc
        socket.tcpNoDelay = true
        // AUTH 阶段读超时：半开连接只拖死本轮建连
        socket.soTimeout = LinkTiming.AUTH_TIMEOUT_MS.toInt()
        val endpoint = LinkEndpoint(isClient = true, listener = endpointListener)
        endpoint.start(
            socket.getInputStream(),
            socket.getOutputStream(),
            LinkEndpoint.Config(token = token, caps = 0),
            postAuthAction = { socket.soTimeout = 0 }, // 复用会话是阻塞读，必须复位超时
        )
        // stop() 与建链竞态防护（AsrPushClient 同款审计修）：建好即复查 running
        if (!running.get()) {
            try { socket.close() } catch (_: Exception) {} // catch-ok: 竞态收尾
            throw IllegalStateException("client stopped during connect")
        }
        val session = ActiveSession(endpoint, socket, routeDesc)
        synchronized(sessionLock) { currentSession = session }
        conn = socket
        // 手机端开五条静态流（眼镜端为对端角色，静态流奇数 id 由客户端方向开）
        endpoint.openStaticChannels().values.forEach { session.attach(it) }
        hasActiveSession = true
        sessionsOpened.incrementAndGet()
        logFn("session up via $routeDesc")
        runCatching { onSessionUp?.invoke() }
    }

    private val endpointListener = object : LinkEndpoint.Listener {
        override fun onGoAway(code: Long) {
            closeSession("go-away($code)")
        }

        override fun onFatal(message: String) {
            closeSession("fatal: $message")
        }

        override fun onDead() {
            closeSession("dead-after-${LinkTiming.DEAD_AFTER_MS}ms")
        }
    }

    private fun closeSession(reason: String) {
        synchronized(sessionLock) {
            currentSession?.close(reason)
            currentSession = null
        }
        if (hasActiveSession) {
            hasActiveSession = false
            runCatching { onSessionDown?.invoke(reason) }
        }
    }

    // ── 下行发送 API ──

    /**
     * 下行一条业务消息（按 [StreamFramer] 分帧写入指定静态流）。
     * 非阻塞：提交单线程写执行器；排队超上限视为链路忙。
     */
    fun send(streamId: Int, payload: ByteArray, latest: Boolean = false): Boolean {
        if (!hasActiveSession) return false
        if (pendingUpstream.get() >= maxPendingUpstream) return false
        val session = synchronized(sessionLock) { currentSession } ?: return false
        pendingUpstream.incrementAndGet()
        upstreamWriter.execute {
            try {
                val stream = session.endpoint.session?.stream(streamId)
                if (stream != null && hasActiveSession) {
                    stream.write(StreamFramer.frame(payload), latest = latest)
                }
            } catch (_: IOException) {
                // catch-ok: 写失败由判死/读循环感知并收尾
            } catch (_: IllegalStateException) {
                // stream 未开/会话已关：丢弃
            } finally {
                pendingUpstream.decrementAndGet()
            }
        }
        return true
    }

    fun snapshot(): String {
        val session = synchronized(sessionLock) { currentSession }
        val mux = session?.endpoint?.session
        return "lablink-client{up=$hasActiveSession route=${session?.routeDesc ?: "-"} " +
            "tx=${mux?.framesSent ?: 0} rx=${mux?.framesReceived ?: 0} sessions=${sessionsOpened.get()}}"
    }
}
