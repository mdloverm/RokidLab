package com.rokidlab.rokidlink

import com.rokidlab.protocol.AuthException
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.LinkEndpoint
import com.rokidlab.protocol.LinkTiming
import com.rokidlab.protocol.MuxStream
import com.rokidlab.protocol.StreamFramer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * LabLink 服务端（眼镜端，docs/lablink-protocol-design.md v3.1）
 *
 * 单条多路复用数据面的服务端宿主：
 * - TCP 监听 [DEFAULT_PORT]（绑 0.0.0.0，WiFi 同网段直连；蓝牙场景由 BtTunnelServer
 *   按 RFCOMM 隧道透传到 127.0.0.1:[DEFAULT_PORT]，同一份代码服务两条传输路径）。
 * - AUTH：校验 [tokenSource] 提供的 16B 会话令牌（最终由手机经 CXR ll_discover 引导，
 *   未引导前返回 null → 拒绝一切连接）；同源连续失败 3 次拉黑 60s（防爆破）。
 * - 静态流：手机（客户端）开 ctl/asr/confirm/media/bulk 五条流（奇数 id），
 *   本端经 [Listener.onStreamOpened] 接入读循环；上行发送经 [sendUp]。
 * - 单会话替换式：新 AUTH 成功即关闭旧会话（手机 WiFi↔RFCOMM 切换/重连风暴安全）。
 * - keepalive/判死内嵌于 [LinkEndpoint]（10s PING / 30s 无帧判死，双端对称），
 *   会话死亡经 [Listener.onSessionDown] 通知宿主——未来迁移后替代 AsrPushServer.hasClient
 *   + KeepAliveManager 的「手机在场」判据链。
 *
 * 线程模型（与 AsrPushServer 同纪律）：
 * - accept 线程只 accept；AUTH 在每连接独立线程（半开连接只拖死自己）；
 * - 每条入站流一个读线程；上行写走单线程写执行器（绝不在 CXR 回调线程同步写 socket，
 *   实测教训见 AsrPushServer.writerExecutor 注释）。
 *
 * 🚨 会话生命周期两条硬不变式（docs §14.9 / §14.11，与手机端 LabLinkClient 对称）：
 *  1. 子组件生命周期只锚自己的会话对象，绝不读全局 hasActiveSession；
 *  2. synchronized(sessionLock) 临界区内不许出现任何 IO / join / 回调。
 *
 * 纯 JVM 类（零 Android 依赖）：LabLinkServerTest 用真 loopback socket +
 * :protocol LinkEndpoint 客户端做端到端验证。
 */
class LabLinkServer(
    /** 监听端口；0 = 系统分配（测试用），实际值看 [boundPort] */
    private val port: Int = DEFAULT_PORT,
    /** AUTH 失败拉黑时长（测试注入；生产 60s） */
    private val blacklistMs: Long = BLACKLIST_MS,
    /** 日志出口（生产传 android.util.Log；默认 println 供 JVM 测试） */
    private val logFn: (String) -> Unit = { println("[LabLinkServer] $it") },
    /**
     * 竞态回归钩子（仅测试）：在 [onSessionUp] 把 hasActiveSession 置位之前执行一次，
     * 把「静态流读线程已 start、全局标志仍为 false」的窗口撑成确定性时序。
     * 生产恒为 null，零开销。见 LabLinkServerTest。
     */
    private val attachGate: (() -> Unit)? = null,
    /**
     * 锁竞争回归钩子（仅测试）：在会话已从 sessionLock 摘下、close 尚未执行时调用，
     * 用来断言 snapshot()/sendUp() 不被 ActiveSession.close() 阻塞。生产恒为 null。
     */
    private val closeGate: (() -> Unit)? = null,
) {

    /** 业务回调：入站消息与会话生命周期。全部回调运行在 LabLink 自有线程，消费方自行切换。 */
    interface Listener {
        /** 收到一条完整业务消息（已按 [StreamFramer] 分帧重组）。streamId 为静态通道 id。 */
        fun onMessage(streamId: Int, payload: ByteArray)

        /** 会话建立（AUTH 通过 + 五条静态流可用的首条流到达）。 */
        fun onSessionUp() {}

        /** 会话死亡（对端判死/GoAway/传输 EOF/协议错误）。reason 供日志与度量。 */
        fun onSessionDown(reason: String) {}
    }

    companion object {
        const val DEFAULT_PORT = 7700

        /** 工具调用默认超时：Provider 线程阻塞等待，超时即 RST 释放流 */
        const val TOOL_CALL_TIMEOUT_MS = 20_000L

        /** 无活动会话时的固定返回（调用方按 "ERROR: " 前缀判定失败） */
        const val NO_SESSION_ERROR = "ERROR: no active Lab session"

        /** AUTH 连续失败拉黑阈值与时长（docs §5：3 次 → 60s） */
        private const val MAX_AUTH_STRIKES = 3
        private const val BLACKLIST_MS = 60_000L

        /** 上行写队列上限（与 AsrPushServer.MAX_PENDING_FRAMES 同语义：写线程卡死防堆积） */
        private const val MAX_PENDING_UPSTREAM = 4

        /** 当前活动实例（BtTunnelService 创建；AsrPushServer 重路由与在场判据用） */
        @Volatile
        var active: LabLinkServer? = null
            private set

        internal fun setActive(server: LabLinkServer?) {
            active = server
        }
    }

    /** 实际绑定的端口（port=0 时由系统分配） */
    var boundPort: Int = -1
        private set

    /**
     * 真在监听：运行标志 + listen socket 存活 + accept 线程存活。
     * 启动幂等与看门狗重建的唯一判据 —— 不能只看 boundPort（start 失败也可能留下旧值），
     * 也不能只看 active（曾出现「绑定失败的死实例被 setActive」造成静默不可达）。
     */
    val isListening: Boolean
        get() = running.get() && serverSocket?.isClosed == false && acceptThread?.isAlive == true

    /** 最近一次 start() 失败原因（端口占用/权限问题，供宿主日志定位） */
    @Volatile
    var lastStartError: String? = null
        private set

    /** 16B 会话令牌（手机生成，经 CXR ll_discover 引导；未引导前拒绝一切 AUTH） */
    @Volatile
    private var sessionToken: ByteArray? = null

    /** 会话令牌引导（task #3 的 CXR ll_discover 处理器与测试共用同一入口） */
    fun provisionToken(token: ByteArray) {
        require(token.size == 16) { "token must be 16 bytes" }
        sessionToken = token.copyOf()
    }

    @Volatile
    var hasActiveSession: Boolean = false
        private set

    @Volatile
    var listener: Listener? = null

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    /** 当前会话（endpoint + socket 绑定；替换/停止时整体关闭） */
    private val sessionLock = Any()
    private var currentSession: ActiveSession? = null

    /** AUTH 失败计数与拉黑表（按远端地址） */
    private val authStrikes = ConcurrentHashMap<String, Int>()
    private val blacklist = ConcurrentHashMap<String, Long>()

    /**
     * 上行写执行器：单线程串行，半开 socket 的 write 阻塞只拖死自己。
     *
     * ⚠️ allowCoreThreadTimeOut：Bootstrap 会 stop() 后丢弃实例再 new，
     * 核心线程若不超时回收，每次重建都泄漏一个常驻 daemon 线程。
     * 不直接 shutdown() 是为了实例可复用、且避免 sendUp 抛 RejectedExecutionException。
     */
    private val upstreamWriter = ThreadPoolExecutor(
        1, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        { r -> Thread(r, "lablink-upstream-writer").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
    private val pendingUpstream = AtomicLong(0)

    // ── 度量（METRIC 帧尚未上线的最小版；会话快照供日志/诊断） ──
    val sessionsOpened = AtomicLong(0)
    val authFailures = AtomicLong(0)

    /**
     * 上行速率计数（2026-12-15 耗电诊断）：眼镜→手机 LabLink 侧的每通道发送。
     * 合腿退出后本类不再跑；展开息屏态若 lablink-writer 仍高 CPU，这里的
     * 10s 窗口日志直接给出「是哪个通道在灌」——ctl（wear report）/asr（文本流）。
     * key 用 [Channels.nameOf] 的通道名（ctl/asr/confirm/media/bulk），两端日志对账。
     */
    val uplinkRate = com.rokidlab.protocol.TopicRateCounter(
        log = { log("uplink rate: $it") },
    )

    // ── 生命周期 ──

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val server = ServerSocket()
        return try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(port))
            serverSocket = server
            boundPort = server.localPort
            lastStartError = null
            acceptThread = Thread({ acceptLoop(server) }, "lablink-accept").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            lastStartError = "${e.javaClass.simpleName}: ${e.message}"
            log("listen failed on port $port: $lastStartError")
            running.set(false)
            try { server.close() } catch (_: Exception) {} // catch-ok: 绑定失败收尾，关闭失败无补救
            false
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {} // catch-ok: 停止收尾，关闭失败无补救
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        closeSession(null, "server-stopped")
        pendingUpstream.set(0)
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                // listen socket 死亡时继续 accept 只会刷异常：清运行标志让 isListening 变 false，
                // 由宿主的 30s 健康巡检 / 下轮 ll_discover 重建（stop() 主动关闭时 running 已为 false）。
                if (running.get()) log("accept loop died: ${e.javaClass.simpleName}: ${e.message}")
                running.set(false)
                return
            }
            Thread({ handleConnection(socket) }, "lablink-auth").apply { isDaemon = true }.start()
        }
    }

    // ── 连接处理（AUTH → 会话） ──

    private fun handleConnection(socket: Socket) {
        val remote = socket.inetAddress?.hostAddress ?: "?"
        // 本连接要成为的会话：finally 据此判断 socket 是否该由自己关闭；
        // 死亡回调也据此做身份校验，避免旧会话的迟到回调拆掉刚建立的新会话。
        var ownedSession: ActiveSession? = null
        try {
            // 拉黑检查：AUTH 连续失败 3 次的来源，60s 内直接断（读都懒得读）
            val bannedUntil = blacklist[remote]
            if (bannedUntil != null && System.currentTimeMillis() < bannedUntil) {
                log("connection rejected (blacklisted $remote)")
                return
            }
            if (bannedUntil != null) blacklist.remove(remote)

            val expected = sessionToken ?: run {
                // 令牌尚未经 CXR ll_discover 引导：不校验任何口令就放行等于裸奔
                log("AUTH rejected: no session token provisioned ($remote)")
                return
            }

            // AUTH 阶段读超时：半开连接只拖死本连接线程，不挂 accept
            socket.soTimeout = LinkTiming.AUTH_TIMEOUT_MS.toInt()
            socket.tcpNoDelay = true

            // 每条连接独享一个 listener：旧实现全实例共用一个 listener，
            // 死亡回调无法区分来自哪个 endpoint，closeCurrentSession 一律关「当前」会话。
            val slot = AtomicReference<ActiveSession?>()
            val endpoint = LinkEndpoint(
                isClient = false,
                listener = sessionListenerFor(slot),
                onKeepaliveWarning = { detail -> log("keepalive warning: $detail ${snapshot()}") },
                onFrameRateLog = { detail -> log("frame rate: $detail") },
            )
            // 🚨 会话对象必须在 endpoint.start() 之前放进槽：start() 立刻启动 reader 线程，
            // 手机端 AUTH 一完成就发 SYN，onStreamOpened 可能早于 onSessionUp 到达。
            // 旧实现在 onStreamOpened 里读 currentSession，这个窗口会直接丢流（ctl 流丢了
            // 就没人应答 TOPICS?，下行 100% 回落 CXR 且 PING 让她永不判死）。
            val session = ActiveSession(endpoint, socket, remote)
            slot.set(session)
            ownedSession = session
            endpoint.start(
                socket.getInputStream(),
                socket.getOutputStream(),
                LinkEndpoint.Config(token = expected, caps = 0),
                postAuthAction = { socket.soTimeout = 0 }, // 复用会话是阻塞读，必须复位超时
            )
            // AUTH 通过：清空该来源的失败计数
            authStrikes.remove(remote)
            onSessionUp(session, remote)
        } catch (e: AuthException) {
            authFailures.incrementAndGet()
            val strikes = authStrikes.merge(remote, 1, Int::plus) ?: 1
            if (strikes >= MAX_AUTH_STRIKES) {
                blacklist[remote] = System.currentTimeMillis() + blacklistMs
                authStrikes.remove(remote)
                log("AUTH failed $strikes times from $remote, blacklisted ${blacklistMs}ms")
            }
            log("AUTH failed from $remote: ${e.message}")
        } catch (e: Exception) {
            // 握手超时/EOF/传输异常：不计 strikes（多数是手机切换前的残连接）
            log("connection dropped before session ($remote): ${e.message}")
        } finally {
            // AUTH 失败/未成为活跃会话的连接在此关闭；成功会话由 currentSession 持有，不能误关
            synchronized(sessionLock) {
                val cur = currentSession
                if (ownedSession == null || cur !== ownedSession) {
                    try { socket.close() } catch (_: Exception) {} // catch-ok: 拒绝/失败连接，关闭失败无补救
                }
            }
        }
    }

    private fun onSessionUp(session: ActiveSession, remote: String) {
        val old = synchronized(sessionLock) {
            val prev = currentSession
            currentSession = session
            prev
        }
        // 静默替换：旧会话关闭但不回调 onSessionDown —— 会话级「断线」并未发生（新会话已顶上），
        // 若回调会误导宿主把「重连」当成「掉线」触发自杀/重建逻辑
        old?.let {
            log("replacing stale session (${it.remote})")
            it.close()
        }
        // 测试钩子：此刻静态流读线程可能已 start，但全局标志尚未置位
        attachGate?.invoke()
        hasActiveSession = true
        sessionsOpened.incrementAndGet()
        log("session up ($remote)")
        listener?.onSessionUp()
    }

    /**
     * 摘下并关闭会话：**锁内只做「身份校验 + 取快照 + 置 null」，close 一律锁外**。
     *
     * 🚨 docs §14.11 不变式：`synchronized(sessionLock)` 临界区内不许出现任何 IO / join / 回调。
     * 旧实现在这里跑完整 ActiveSession.close()（含 endpoint.close/join、socket.close、
     * log→snapshot 重入、onSessionDown），真机上持锁约 2s，主线程 snapshot() 被卡住。
     * 手机端 LabLinkClient 已用 releaseSession 修掉，这里是对称修复。
     *
     * [expected] 非 null 时只关仍为当前会话的那一个：会话替换期间旧会话 reader 迟到的
     * EOF 回调不得拆掉刚建立的新会话（否则形成重连风暴）。
     *
     * 快照必须在摘除前取，否则 tx/rx 帧计数全变 0，判死定位失去唯一硬证据。
     */
    private fun closeSession(expected: ActiveSession?, reason: String) {
        val (stale, snap) = synchronized(sessionLock) {
            val cur = currentSession
            if (cur == null || (expected != null && cur !== expected)) return
            // snapshot() 会重入 sessionLock；同线程可重入，且必须在置 null 前取
            val s = snapshot()
            currentSession = null
            cur to s
        }
        closeGate?.invoke()
        stale.close()
        if (hasActiveSession) {
            hasActiveSession = false
            log("session down ($reason) $snap")
            listener?.onSessionDown(reason)
        }
    }

    // ── 入站流读循环 ──

    private inner class ActiveSession(
        val endpoint: LinkEndpoint,
        val socket: Socket,
        val remote: String,
    ) {
        private val closed = AtomicBoolean(false)
        private val readers = ConcurrentHashMap<Int, Thread>()

        /** 手机端开流（静态通道）即接入读循环。 */
        fun attach(stream: MuxStream) {
            if (closed.get()) return
            val framer = StreamFramer.Accumulator()
            val t = Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    // 🚨 只看**本会话**的 closed，绝不能读全局 hasActiveSession（docs §14.9）。
                    // 2026-11-06 真机：重建会话时该全局位为 false，读线程 start 后判到 false
                    // 立即退出 ⇒ 五条静态流全无消费者；帧照收、PING 照回（永不判死），
                    // 却无任何业务回调，表现为「session up 但白名单恒空、下行 100% 回落 CXR」。
                    // 会话关闭由 close() → endpoint.close() → MuxSession.close()
                    // → deliverReset() 唤醒 read() 抛 IOException，读线程据此退出，不泄漏。
                    while (!closed.get()) {
                        val n = stream.read(buf)
                        if (n == -1) break
                        for (msg in framer.feed(buf, 0, n)) {
                            listener?.onMessage(stream.id, msg)
                        }
                    }
                } catch (_: IOException) {
                    // catch-ok: 会话关闭/传输断开均为正常退出路径
                }
            }, "lablink-rx-${Channels.nameOf(stream.id)}").apply { isDaemon = true }
            readers[stream.id] = t
            t.start()
        }

        /** 只做资源回收；断链通知统一由 [closeSession] 在锁外发出，避免重复/误报。 */
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            endpoint.close()
            try { socket.close() } catch (_: Exception) {} // catch-ok: 解除读阻塞，关闭失败无补救
            readers.clear()
        }
    }

    /** 每条连接独享的端点监听：入站流接入读循环；死亡只收自己那条会话。 */
    private fun sessionListenerFor(owner: AtomicReference<ActiveSession?>): LinkEndpoint.Listener =
        object : LinkEndpoint.Listener {
            override fun onStreamOpened(stream: MuxStream) {
                // 锚定本连接的会话对象，不依赖 currentSession：SYN 可能早于 onSessionUp 到达
                owner.get()?.attach(stream)
            }

            override fun onStreamClosed(streamId: Int, reason: String) {
                // 读线程随流 read 抛 IOException / 返回 -1 自行退出，无需显式 join
            }

            override fun onGoAway(code: Long) = closeOwned(owner, "go-away($code)")

            override fun onFatal(message: String) = closeOwned(owner, "fatal: $message")

            override fun onTransportDied(direction: String, cause: String) {
                // 半开传输（RFCOMM 通道被踢/单向 EOF）：立即拆会话让手机端重连，
                // 不再靠 30s keepalive 才恢复 —— 期间下行会全部回落 CXR，不会静默丢帧。
                log("transport half-open ($direction): $cause ${snapshot()}")
                closeOwned(owner, "transport-$direction: $cause")
            }

            override fun onDead() = closeOwned(owner, "dead-after-${LinkTiming.DEAD_AFTER_MS}ms")
        }

    private fun closeOwned(owner: AtomicReference<ActiveSession?>, reason: String) {
        val s = owner.get() ?: return
        closeSession(s, reason)
    }

    // ── 上行发送 API ──

    /**
     * 上行一条业务消息（按 [StreamFramer] 分帧写入指定静态流）。
     *
     * 非阻塞：提交给单线程写执行器，排队超 [MAX_PENDING_UPSTREAM] 视为链路忙
     * （写线程被半开 socket 卡死时防堆积，调用方走兜底路径）。
     *
     * @return true = 已提交发送（不保证对端收到——传输层可靠 + 判死机制兜底）
     */
    fun sendUp(streamId: Int, payload: ByteArray, latest: Boolean = false): Boolean {
        if (!hasActiveSession) return false
        if (pendingUpstream.get() >= MAX_PENDING_UPSTREAM) return false
        val session = synchronized(sessionLock) { currentSession } ?: return false
        uplinkRate.note(Channels.nameOf(streamId)) // 诊断：已确认提交才计数（含 sendUp/通告/ASR）
        pendingUpstream.incrementAndGet()
        upstreamWriter.execute {
            try {
                val stream = session.endpoint.session?.stream(streamId)
                when {
                    !hasActiveSession -> Unit // 会话刚断：closeSession 已带快照日志，不刷屏
                    stream == null -> log("sendUp dropped: stream $streamId not open ${snapshot()}")
                    else -> stream.write(StreamFramer.frame(payload), latest = latest)
                }
            } catch (e: IOException) {
                // 原来这里静默吞掉：真机上「眼镜端三次通告、手机端零次收到」正是
                // 无法区分「没发」与「发了没到」。失败必须留痕且带帧计数快照。
                log("sendUp write failed (stream=$streamId): ${e.message} ${snapshot()}")
            } catch (e: IllegalStateException) {
                log("sendUp rejected (stream=$streamId): ${e.message} ${snapshot()}")
            } finally {
                pendingUpstream.decrementAndGet()
            }
        }
        return true
    }

    // ── 工具调用（同设备 APK → 本端 → 手机 Lab）──

    /**
     * 调手机端 Lab 的 AI 工具（**阻塞**，供 [LabToolProvider] 的 Provider 线程调用）。
     *
     * 为什么由本端开流：本端 role=server，按协议只能开偶数流；手机端（client）收到 SYN
     * 后在自己的监听里起专用线程执行工具，把结果写回同一条流。复用既有 RFCOMM 链路，
     * 不新建蓝牙连接、不走 WiFi/HTTP。
     *
     * 阻塞语义与超时：读线程是 [MuxStream.read] 的拉模型阻塞读，无法设 socket 超时 ⇒
     * 整个「写请求 + 读到 EOF」放在独立线程里 join(timeoutMs)；超时即 [MuxStream.reset]
     * 唤醒它（对端也会收到 RST 释放流），保证不永久占住调用线程。
     *
     * @return 工具结果文本；无会话/异常/超时一律返回 "ERROR: ..."（不抛异常）
     */
    fun callLabTool(tool: String, argsJson: String, timeoutMs: Long = TOOL_CALL_TIMEOUT_MS): String? {
        if (!hasActiveSession) return NO_SESSION_ERROR
        val mux = synchronized(sessionLock) { currentSession }?.endpoint?.session
            ?: return NO_SESSION_ERROR
        // args 是**字符串**字段（里面才是 JSON 文本）：用 JSONObject 转义，不手工拼引号
        val payload = try {
            JSONObject().put("tool", tool).put("args", argsJson).toString().toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            return "ERROR: bad request: ${e.message}"
        }
        val stream = try {
            mux.openStream()
        } catch (e: Exception) {
            return "ERROR: open stream failed: ${e.message}"
        }
        // 结果/错误用单元素数组承载：Kotlin 捕获的可变局部变量无法跨线程原子可见，
        // 由 join() 的内存屏障保证下面的读取能看到 worker 的写入
        val result = arrayOfNulls<String>(1)
        val failure = arrayOfNulls<String>(1)
        val worker = Thread({
            try {
                // ⚠️ 请求**不能**带 fin：MuxSession 收到对端 FIN 后再 close() 会判 isClosed
                // 并 removeStream，把手机端「已入队但还没发出」的结果帧一起丢掉（结果永远读不到）。
                // 请求体是一帧写完的 JSON，手机端解析首段即开始执行，不需要 FIN 划边界。
                stream.write(payload)
                val buf = ByteArray(8 * 1024)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = stream.read(buf)
                    if (n == -1) break
                    out.write(buf, 0, n)
                }
                result[0] = String(out.toByteArray(), Charsets.UTF_8)
            } catch (e: Exception) {
                failure[0] = "${e.javaClass.simpleName}: ${e.message}"
            }
        }, "lablink-tool-call").apply { isDaemon = true }
        worker.start()
        try {
            worker.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (worker.isAlive) {
            // 超时：RST 双向终结，把仍阻塞在 read() 的 worker 唤醒后退出
            try { stream.reset() } catch (_: Exception) {} // catch-ok: 超时收尾，RST 失败由会话关闭兜底
            try { worker.join(500) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
            log("tool call timed out after ${timeoutMs}ms: $tool ${snapshot()}")
            return "ERROR: timeout after ${timeoutMs}ms"
        }
        // 读结束用 RST 释放（而非 close）：两端都已「半关闭」时，close() 入队的 FIN 会被
        // MuxSession.maybeFree 的 removeStream 连队列一起丢掉，对端流表就永远留着这条流。
        // RST 走控制优先队列、不会被丢，对端收到后立即释放该流。
        try { stream.reset() } catch (_: Exception) {} // catch-ok: 收尾释放，失败由会话关闭兜底
        val err = failure[0]
        if (err != null) {
            log("tool call failed: $tool -> $err")
            return "ERROR: $err"
        }
        val out = result[0] ?: return "ERROR: empty response for $tool"
        log("tool call done: $tool -> ${out.length} chars")
        return out
    }

    /** 会话度量快照（日志/诊断用）。 */
    fun snapshot(): String {
        val session = synchronized(sessionLock) { currentSession }
        val mux = session?.endpoint?.session
        return "lablink{up=$hasActiveSession remote=${session?.remote ?: "-"} " +
            "tx=${mux?.framesSent ?: 0} rx=${mux?.framesReceived ?: 0} " +
            "latestDropped=${mux?.latestCoalesced ?: 0} sessions=${sessionsOpened.get()} " +
            "authFail=${authFailures.get()} uplinkTotal=${uplinkRate.grandTotal()}}"
    }

    private fun log(message: String) {
        logFn(message)
    }
}
