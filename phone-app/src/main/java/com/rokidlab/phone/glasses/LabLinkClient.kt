package com.rokidlab.phone.glasses

import android.content.Context
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.LinkEndpoint
import com.rokidlab.protocol.LinkTiming
import com.rokidlab.protocol.MuxStream
import com.rokidlab.protocol.StreamFramer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject

/**
 * LabLink 客户端（手机端，docs/lablink-protocol-design.md v3.1）
 *
 * 单条多路复用数据面的客户端宿主，与眼镜端 LabLinkServer 配对：
 * - 传输选择与 AsrPushClient 同纪律：WiFi 直连眼镜 [GLASSES_PORT] 优先（每次重连重新取 IP），
 *   不可达回落蓝牙隧道（经 [rfcommLocalPortProvider] 拿 127.0.0.1 本地端口 ——
 *   ConnectionRouteManager.tunnelToLabLink() → **LabLink 专用 SCN 的 RFCOMM** →
 *   眼镜 127.0.0.1:7700；专用 SCN 与 adbd/推送/WebServer 物理隔离，见 LinkTransport）。
 * - AUTH：携带 16B 会话令牌（[sessionTokenB64]，已由调用方经 CXR ll_discover 下发到眼镜端）。
 *   每轮建连前先调 [provisionSession] 确认令牌已引导 —— 未引导就连 = 白吃 AUTH 失败拉黑。
 * - 五条静态流（ctl/asr/confirm/media/bulk）开流后逐流挂读循环，消息经
 *   [StreamFramer] 分帧重组后回调 [onMessage]（流上消息边界；载荷沿用旧 4B 长度头语义）。
 * - 服务端（眼镜端）开的偶数动态流 = 眼镜 APK 的工具调用请求：每条流一个专用线程，
 *   读一条 `{"tool","args"}` JSON，执行 [ToolRegistry] 后把结果写回同一条流并半关闭。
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
    /**
     * 生产令牌覆盖（Base64，16B 解码校验）：持久化令牌（LabApplication Prefs 生成一次
     * 全程复用）。背景：CXR 链路「操作期短命」，空闲期 ll_discover 发不出去；令牌若每
     * 实例随机生成，每次 App 重启都要重新引导，独立蓝牙线路在空闲期永远建不起来。
     * 持久化后仅首次需要引导（CXR 或 ADB 文件交接），此后断线重连直接 AUTH。
     * 非法/缺失时回落随机生成（testToken 优先级更高，测试不受影响）。
     */
    tokenOverrideB64: String? = null,
    /**
     * 竞态回归钩子（仅测试用）：在五条静态流的读线程 `start()` 之后、
     * `hasActiveSession` 置位之前执行一次，用来把「全局标志尚未置位」的窗口
     * 撑成确定性时序。生产恒为 null，零开销。见 `LabLinkClientTest` 重建用例。
     */
    private val attachGate: (() -> Unit)? = null,
    /**
     * 锁竞争回归钩子（仅测试用）：在「会话已从 [sessionLock] 摘下、close 尚未执行」
     * 时调用一次，把清理窗口撑成确定性时序，用于断言 snapshot()/send() 不被
     * [ActiveSession.close] 阻塞。生产恒为 null，零开销。见 `LabLinkClientTest`。
     */
    private val closeGate: (() -> Unit)? = null,
    /**
     * 引导失败原因（仅观测用）：[provisionSession] 返回 false 时取一次，
     * 让 `ll_discover not delivered` 能区分「链路为空 / 未连接 / 客户端没起来 /
     * sendCustomCmd 被拒」。默认 null = 旧实现，日志打 [DiscoverReasons.UNKNOWN]。
     */
    private val provisionFailureReason: () -> String? = { null },
    /**
     * 工具执行所需的 Context（工具调用流用；null = 该能力关闭，收到请求只回 "ERROR: ..."）。
     * 默认 null 让 JVM 单测不必构造 Android Context。
     */
    private val context: Context? = null,
) {
    companion object {
        /** 眼镜端 LabLinkServer 监听端口（与其 LabLinkServer.DEFAULT_PORT 一致） */
        const val GLASSES_PORT = 7700

        /** 五条静态流（本端开的奇数 id）：服务端发来的入站流不可能是这些 id */
        private val STATIC_STREAM_IDS = setOf(
            Channels.CTL, Channels.ASR, Channels.CONFIRM, Channels.MEDIA, Channels.BULK,
        )

        /** 眼镜端约定的「列出全部工具」伪工具名（RokidLink LabToolProvider 同值） */
        private const val TOOL_LIST = "__list__"

        /** WiFi 建链超时（LinkTiming.WIFI_CONNECT_MS 同值；独立常量便于按端调参） */
        private const val WIFI_CONNECT_TIMEOUT_MS = 2_000

        /**
         * WiFi 路由熔断（2026-12-15）：眼镜 IP 持久化残留 + 实际只走蓝牙时，
         * 每次断链重连都先白等 WIFI_CONNECT_TIMEOUT_MS(2s) 才回落蓝牙 —— 真机
         * 5 次 churn 白等 10s。连续 [WIFI_FAIL_TRIP] 次建连失败即熔断：冷却期内
         * 直接走蓝牙隧道，跳过 WiFi 握手；冷却到期放一次探测试 WiFi，成功即恢复。
         * 用「连续」失败计数（非累计），任一 WiFi 成功立即清零，避免偶发抖动永久降级。
         * 冷却取 5min：真机 churn 间隔 37s~2min41s，足够覆盖连续 churn；且 client
         * 实例随 App 重启重建（状态自然清零），冷启动仍会先试 WiFi（眼镜连 WiFi 时用得上）。
         */
        private const val WIFI_FAIL_TRIP = 2
        private const val WIFI_COOLDOWN_MS = 300_000L

        private const val RECONNECT_BASE_MS = LinkTiming.RECONNECT_BACKOFF_MS
        private const val RECONNECT_MAX_MS = LinkTiming.RECONNECT_BACKOFF_MAX_MS

        /**
         * 直连 AUTH 允许的连续失败上限：达到即视为两端令牌不一致，回退「先引导再连接」。
         * 比眼镜端拉黑阈值（3）小 1，留出一次引导窗口，避免对着拉黑白撞。
         */
        private const val MAX_DIRECT_AUTH_FAILURES = 2L
    }

    /**
     * 16B 会话令牌：测试注入 > 持久化覆盖 > 随机生成（经 ll_discover / ADB 交接下发，AUTH 携带同值）。
     * 来源记录在 [tokenFromOverride]：持久化令牌两端一致，断线重连可跳过引导直接 AUTH（见 connectLoop）。
     */
    private val token: ByteArray
    private val tokenFromOverride: Boolean

    init {
        val overridden = tokenOverrideB64?.let { b64 ->
            runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull()
                ?.takeIf { it.size == 16 }
        }
        token = testToken ?: overridden ?: LinkEndpoint.newToken()
        tokenFromOverride = overridden != null
    }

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

    /** WiFi 路由熔断状态机（见 companion 常量注释；独立类便于单测） */
    private val wifiBreaker = WifiRouteCircuitBreaker(
        failTrip = WIFI_FAIL_TRIP,
        cooldownMs = WIFI_COOLDOWN_MS,
        clock = { System.currentTimeMillis() },
    )

    /** 引导失败日志：同原因只打一条，避免 headless 下每轮退避都刷同一句 */
    private val provisionFailureLog = ProvisionFailureLogger(logFn)

    // ── 度量 ──
    val sessionsOpened = AtomicLong(0)
    val authFailures = AtomicLong(0)
    private var currentSession: ActiveSession? = null
    private val sessionLock = Any()

    /**
     * 上行写执行器：单线程串行，绝不阻塞调用方线程（半开 socket 的 write 无超时）。
     * ⚠️ allowCoreThreadTimeOut：stop()/重建客户端时不留常驻 daemon 线程；
     * 不用 shutdown() 是为了实例可复用、且避免 send() 抛 RejectedExecutionException。
     */
    private val upstreamWriter = ThreadPoolExecutor(
        1, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        { r -> Thread(r, "lablink-client-writer").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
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
                // 🚨 只看**本会话**的 closed 标志，绝不能读全局 hasActiveSession。
                // 2026-11-06 真机故障：authAndActivate 先 attach() 再置 hasActiveSession=true，
                // 重建会话时该全局位为 false，读线程 start 后判到 false 立即退出 ⇒ 五条静态流
                // 全部无消费者；帧照收（rx 上涨）、PING 照回（永不判死），却无任何业务回调，
                // 表现为「session up 但白名单恒空、下行 100% 回落 CXR」且不再重连。
                // 会话关闭由 ActiveSession.close() → endpoint.close() → MuxSession.close()
                // → deliverReset() 唤醒 read() 抛 IOException，读线程据此退出，不会泄漏。
                while (!closed.get()) {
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

    /**
     * 摘下并关闭当前会话：**锁内只做「取出 + 置 null」，close 一律在锁外**。
     *
     * 🚨 2026-11-06 真机 13:01:31：`ActiveSession.close()` → `endpoint.close()`
     * 会 join 读线程 / flush writer，持 [sessionLock] 约 2s，ART 报
     * `Long monitor contention ... snapshot() for 2.002s`（主线程被卡住）。
     * 不变式：`synchronized(sessionLock)` 临界区内不许出现任何 IO / join / 回调。
     *
     * 并发下 [closeSession] 与 [connectLoop] 的清理可能同时到达，只有一个线程
     * 能取到非 null 会话，因此 close 仍然只执行一次（[ActiveSession.close] 自身
     * 也有 CAS 幂等）。清理线程自己被 close 拖住只会推迟本轮重连，不再拖累别人。
     */
    private fun releaseSession(reason: String) {
        val stale = synchronized(sessionLock) {
            val s = currentSession
            currentSession = null
            s
        } ?: return
        closeGate?.invoke()
        stale.close(reason)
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
            var provisionBlocked = false
            try {
                // 🚨 持久化令牌且近期无 AUTH 失败 → 跳过引导直接 AUTH（2026-12-02 真机死锁修复）。
                // 折叠/空闲态下引导双路全断：CXR 原路被 cxrlReady（含佩戴态）挡住、
                // 蓝牙 ADB 隧道折叠即断（EOFException）——旧的「先引导成功才连接」
                // 让 LabLink 在折叠态永远起不来，展开自动切回的 WEAR 信号源随之死亡。
                // 但眼镜端令牌早已 provision 并持久化（LabTokenProvisioner），两端
                // 令牌一致，直接 AUTH 即可建连 —— 独立线路的本意就是空闲期无需引导。
                // 连续 AUTH 失败（≥2）说明两端令牌不一致：回退「先引导再连接」的
                // 保守路径，避免对着拉黑白撞 3 次（眼镜端 authFail 连续 3 次拉黑）。
                if (!canSkipProvision() && !provisionSession()) {
                    provisionBlocked = true
                    provisionFailureLog.onFailure(provisionFailureReason() ?: DiscoverReasons.UNKNOWN)
                } else {
                    provisionFailureLog.onSuccess()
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
            // 清理本轮残留（连接失败的半开 socket / 死亡会话的 endpoint）。
            // ⚠️ 必须走 releaseSession：close 不能留在 sessionLock 临界区里（见其 KDoc）。
            releaseSession("reconnect")
            // 死亡通知已由 closeSession 发出（hasActiveSession 已复位）；仅竞态残留时在此补发
            if (established && hasActiveSession) {
                hasActiveSession = false
                runCatching { onSessionDown?.invoke("disconnected") }
            }
            if (!running.get()) break
            // 令牌引导未就绪（本地 CXR 会话还没起来）与「对端不可达」是两回事：
            // 冷启动期每轮 provision(discover) 都会失败，若按连接失败一样指数退避会一路
            // 退到 RECONNECT_MAX_MS(30s)。此时用户「发一条消息」打通 CXR 后仍要干等最多
            // 30s 才重试 discover ⇒ 这段窗口内语音全丢（2026-11-26 真机实测根因）。
            // ⇒ provision 失败固定用 BASE 间隔快速重试，CXR 一就绪下一轮(≤1s)即下发令牌
            //   并建链；只有真正建连失败（对端不可达）才走指数退避。
            if (!established && !provisionBlocked) connectFailures++
            val base = if (established || provisionBlocked) RECONNECT_BASE_MS else {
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

    /**
     * 可否跳过令牌引导直接 AUTH：令牌来自持久化覆盖（双端一致，眼镜端早已 provision）
     * 且近期无 AUTH 失败。随机令牌（首个实例，眼镜端必然没见过）绝不跳过。
     */
    private fun canSkipProvision(): Boolean =
        tokenFromOverride && authFailures.get() < MAX_DIRECT_AUTH_FAILURES

    private fun connectOne() {
        // 1) WiFi 直连优先；熔断冷却期内跳过（冷却到期自动放一次探测）。
        //    ⚠️ 探测失败会重新拉长冷却，成功立刻清零 —— 见 wifiBreaker。
        val wifiIp = runCatching { wifiIpProvider() }.getOrDefault("").trim()
        if (wifiIp.isNotEmpty() && wifiBreaker.shouldTryWifi()) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(wifiIp, port), WIFI_CONNECT_TIMEOUT_MS)
                authAndActivate(s, "WiFi($wifiIp:$port)")
                // 走到这里说明 AUTH 全程成功（失败会抛异常，不会落入此句）
                wifiBreaker.onSuccess()
                return
            } catch (e: Exception) {
                runCatching { s.close() }
                if (!running.get()) throw e
                val justBroke = wifiBreaker.onFailure()
                if (justBroke) {
                    logFn("WiFi $wifiIp:$port circuit-broken, skip ${WIFI_COOLDOWN_MS / 1000}s, fallback RFCOMM")
                } else {
                    logFn("WiFi $wifiIp:$port unavailable (${e.javaClass.simpleName}), fallback RFCOMM tunnel")
                }
            }
        } else if (wifiIp.isNotEmpty()) {
            // 冷却中的探测轮次日志留痕，便于对账「为什么没走 WiFi」
            logFn("WiFi circuit cooling (${wifiBreaker.cooldownRemainingMs() / 1000}s left), use BT-tunnel")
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
        val endpoint = LinkEndpoint(
            isClient = true,
            listener = endpointListener,
            onKeepaliveWarning = { detail -> logFn("keepalive warning: $detail ${snapshot()}") },
            onFrameRateLog = { detail -> logFn("frame rate: $detail") },
        )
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
        // 竞态回归钩子：仅测试注入，用来把「五条读线程已 start、全局标志尚未置位」
        // 这段窗口撑成确定性时序；生产恒为 null。读线程不依赖该标志（见 attach）。
        attachGate?.invoke()
        hasActiveSession = true
        sessionsOpened.incrementAndGet()
        // AUTH 成功：直连失败计数清零，后续断线重连恢复「跳过引导直接 AUTH」路径
        authFailures.set(0)
        logFn("session up via $routeDesc")
        runCatching { onSessionUp?.invoke() }
    }

    private val endpointListener = object : LinkEndpoint.Listener {
        /**
         * 入站流只可能来自眼镜端（服务端开偶数流）：那是「眼镜 APK → 眼镜 RokidLink →
         * 本端」的工具调用请求。**不能**交给 attach 的分帧读循环（它会按消息帧重组、
         * 永远等不到业务边界），必须起专用线程按「一条请求 = 一次 JSON」处理并回写结果。
         */
        override fun onStreamOpened(stream: MuxStream) {
            if (stream.id in STATIC_STREAM_IDS) return
            serveToolCall(stream)
        }

        override fun onGoAway(code: Long) {
            closeSession("go-away($code)")
        }

        override fun onFatal(message: String) {
            closeSession("fatal: $message")
        }

        override fun onTransportDied(direction: String, cause: String) {
            // 半开传输：立刻回收会话并触发 1s 快速重连，不等 30s keepalive。
            // 白名单由 closeSession → onSessionDown 清空，期间下行全部回落 CXR。
            logFn("transport half-open ($direction): $cause ${snapshot()}")
            closeSession("transport-$direction: $cause")
        }

        override fun onDead() {
            closeSession("dead-after-${LinkTiming.DEAD_AFTER_MS}ms")
        }
    }

    private fun closeSession(reason: String) {
        // 快照必须在 currentSession 置 null 之前取，否则 tx/rx 帧计数全变 0，
        // 判死定位（tx 涨 rx 不涨 vs tx 不涨）就失去唯一硬证据。
        val snap = snapshot()
        // 锁外 close：会话指针会先于 endpoint 关闭被置 null，期间 snapshot() 看到
        // tx/rx=0 属预期；本次判死的硬证据已经保存在上面的 snap 里。
        releaseSession(reason)
        if (hasActiveSession) {
            hasActiveSession = false
            logFn("session down ($reason) $snap")
            runCatching { onSessionDown?.invoke(reason) }
        }
    }

    // ── 工具调用流（眼镜 APK → 眼镜 RokidLink → 本端）──

    /**
     * 处理服务端开的一条动态流：读一条 `{"tool":...,"args":"..."}` 请求，执行后把结果写回。
     *
     * 每条流一个专用线程：工具执行可能耗时数秒（网络 / ADB），绝不能占住 MuxSession 的读线程。
     * 会话关闭时 MuxSession 会 RST 全部流（read 抛 IOException），本线程随之退出，不泄漏。
     */
    private fun serveToolCall(stream: MuxStream) {
        val t = Thread({
            var result = "ERROR: malformed tool request"
            try {
                val buf = ByteArray(8 * 1024)
                val acc = ByteArrayOutputStream()
                var request: JSONObject? = null
                while (request == null) {
                    val n = stream.read(buf)
                    if (n == -1) break
                    acc.write(buf, 0, n)
                    // 首段就尝试解析：正常请求一帧写完，不必等 EOF 才开始执行
                    request = parseToolRequest(acc.toByteArray())
                }
                if (request != null) {
                    val tool = request.optString("tool").trim()
                    val args = request.optString("args").ifBlank { "{}" }
                    result = if (tool.isEmpty()) "ERROR: missing 'tool' field" else runLabTool(tool, args)
                }
                // fin=true：EOF 随数据帧一起到，对端据此判定结果读完（不依赖额外的 FIN 帧）。
                // 对端发请求时刻意不带 FIN，所以这里紧接 close() 也不会触发 maybeFree 的
                // removeStream —— 已入队的结果帧保证能发出去。
                stream.write(result.toByteArray(Charsets.UTF_8), fin = true)
            } catch (e: IOException) {
                logFn("tool stream ${stream.id} io error: ${e.message}")
            } catch (e: Exception) {
                logFn("tool stream ${stream.id} failed: ${e.message}")
                runCatching {
                    stream.write("ERROR: ${e.message}".toByteArray(Charsets.UTF_8), fin = true)
                }
            } finally {
                try { stream.close() } catch (_: Exception) {} // catch-ok: 半关闭收尾，失败由会话关闭兜底
            }
        }, "lablink-tool-${stream.id}").apply { isDaemon = true }
        t.start()
    }

    /** 解析一条完整请求；不足一个 JSON 对象（分帧未齐）时返回 null，继续等下一段 */
    private fun parseToolRequest(bytes: ByteArray): JSONObject? {
        if (bytes.isEmpty()) return null
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    /** 同步执行工具（已在本流专用线程上）。任何失败都转成 "ERROR: ..." 回给眼镜端。 */
    private fun runLabTool(tool: String, argsJson: String): String {
        if (tool == TOOL_LIST) {
            val names = ToolRegistry.allProviders
                .flatMap { provider -> provider.tools().map { it.name } }
                .distinct()
                .sorted()
            return JSONArray(names).toString()
        }
        val ctx = context ?: return "ERROR: tool bridge unavailable (no context)"
        return try {
            ToolRegistry.execute(ctx, tool, argsJson)
        } catch (e: IllegalArgumentException) {
            "ERROR: unknown tool '$tool'"
        } catch (e: Exception) {
            logFn("tool '$tool' failed: ${e.message}")
            "ERROR: ${e.javaClass.simpleName}: ${e.message}"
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
                when {
                    !hasActiveSession -> Unit // 会话刚断：closeSession 已带快照日志
                    stream == null -> logFn("send dropped: stream $streamId not open ${snapshot()}")
                    else -> stream.write(StreamFramer.frame(payload), latest = latest)
                }
            } catch (e: IOException) {
                logFn("send write failed (stream=$streamId): ${e.message} ${snapshot()}")
            } catch (e: IllegalStateException) {
                logFn("send rejected (stream=$streamId): ${e.message} ${snapshot()}")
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
