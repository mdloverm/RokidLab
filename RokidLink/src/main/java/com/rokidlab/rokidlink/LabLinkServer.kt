package com.rokidlab.rokidlink

import com.rokidlab.protocol.AuthException
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.LinkEndpoint
import com.rokidlab.protocol.LinkTiming
import com.rokidlab.protocol.MuxStream
import com.rokidlab.protocol.StreamFramer
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

    /** 上行写执行器：单线程串行，半开 socket 的 write 阻塞只拖死自己 */
    private val upstreamWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lablink-upstream-writer").apply { isDaemon = true }
    }
    private val pendingUpstream = AtomicLong(0)

    // ── 度量（METRIC 帧尚未上线的最小版；会话快照供日志/诊断） ──
    val sessionsOpened = AtomicLong(0)
    val authFailures = AtomicLong(0)

    // ── 生命周期 ──

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(port))
            serverSocket = server
            boundPort = server.localPort
            acceptThread = Thread({ acceptLoop(server) }, "lablink-accept").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {} // catch-ok: 停止收尾，关闭失败无补救
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        closeCurrentSession("server-stopped")
        pendingUpstream.set(0)
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                if (running.get()) {
                    // listen socket 死亡时继续 accept 只会刷异常：退出由宿主看门狗重建
                    return
                }
                return
            }
            Thread({ handleConnection(socket) }, "lablink-auth").apply { isDaemon = true }.start()
        }
    }

    // ── 连接处理（AUTH → 会话） ──

    private fun handleConnection(socket: Socket) {
        val remote = socket.inetAddress?.hostAddress ?: "?"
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
            val endpoint = LinkEndpoint(isClient = false, listener = sessionListener)
            endpoint.start(
                socket.getInputStream(),
                socket.getOutputStream(),
                LinkEndpoint.Config(token = expected, caps = 0),
                postAuthAction = { socket.soTimeout = 0 }, // 复用会话是阻塞读，必须复位超时
            )
            // AUTH 通过：清空该来源的失败计数
            authStrikes.remove(remote)
            onSessionUp(endpoint, socket, remote)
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
            // AUTH 失败的连接在此关闭；成功会话由 currentSession 持有，不能误关
            synchronized(sessionLock) {
                val cur = currentSession
                if (cur == null || cur.socket !== socket) {
                    try { socket.close() } catch (_: Exception) {} // catch-ok: 拒绝/失败连接，关闭失败无补救
                }
            }
        }
    }

    private fun onSessionUp(endpoint: LinkEndpoint, socket: Socket, remote: String) {
        val session = ActiveSession(endpoint, socket, remote)
        val old = synchronized(sessionLock) {
            val prev = currentSession
            currentSession = session
            prev
        }
        // 静默替换：旧会话关闭但不回调 onSessionDown —— 会话级「断线」并未发生（新会话已顶上），
        // 若回调会误导宿主把「重连」当成「掉线」触发自杀/重建逻辑
        old?.let {
            log("replacing stale session (${it.remote})")
            it.close("replaced", notifyDown = false)
        }
        hasActiveSession = true
        sessionsOpened.incrementAndGet()
        log("session up ($remote)")
        listener?.onSessionUp()
    }

    private fun closeCurrentSession(reason: String) {
        synchronized(sessionLock) {
            currentSession?.close(reason)
            currentSession = null
        }
        if (hasActiveSession) {
            hasActiveSession = false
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
            val framer = StreamFramer.Accumulator()
            val t = Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    while (hasActiveSession) {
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

        fun close(reason: String, notifyDown: Boolean = true) {
            if (!closed.compareAndSet(false, true)) return
            endpoint.close()
            try { socket.close() } catch (_: Exception) {} // catch-ok: 解除读阻塞，关闭失败无补救
            readers.clear()
            if (notifyDown && hasActiveSession) {
                hasActiveSession = false
                listener?.onSessionDown(reason)
            }
        }
    }

    /** 端点监听：入站流接入读循环；死亡即收尾。 */
    private val sessionListener = object : LinkEndpoint.Listener {
        override fun onStreamOpened(stream: MuxStream) {
            synchronized(sessionLock) {
                val cur = currentSession ?: return
                // 静态通道之外的入站流（动态流）暂无消费方：仍接入读循环，交给 listener
                cur.attach(stream)
            }
        }

        override fun onStreamClosed(streamId: Int, reason: String) {
            // 读线程随流 read 抛 IOException / 返回 -1 自行退出，无需显式 join
        }

        override fun onGoAway(code: Long) {
            closeCurrentSession("go-away($code)")
        }

        override fun onFatal(message: String) {
            closeCurrentSession("fatal: $message")
        }

        override fun onDead() {
            closeCurrentSession("dead-after-${LinkTiming.DEAD_AFTER_MS}ms")
        }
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
                // stream 未开（手机还没开这条静态流）或会话已关：丢弃
            } finally {
                pendingUpstream.decrementAndGet()
            }
        }
        return true
    }

    /** 会话度量快照（日志/诊断用）。 */
    fun snapshot(): String {
        val session = synchronized(sessionLock) { currentSession }
        val mux = session?.endpoint?.session
        return "lablink{up=$hasActiveSession remote=${session?.remote ?: "-"} " +
            "tx=${mux?.framesSent ?: 0} rx=${mux?.framesReceived ?: 0} " +
            "latestDropped=${mux?.latestCoalesced ?: 0} sessions=${sessionsOpened.get()} " +
            "authFail=${authFailures.get()}}"
    }

    private fun log(message: String) {
        logFn(message)
    }
}
