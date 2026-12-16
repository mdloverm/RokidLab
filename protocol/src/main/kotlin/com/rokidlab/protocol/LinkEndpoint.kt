package com.rokidlab.protocol

import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * LabLink 端点：AUTH 握手 → MuxSession → keepalive(10s PING / 30s 判死) → 状态机。
 *
 * 状态机（docs §7.2，双端对称）：
 *   OFFLINE → AUTHENTICATING → ACTIVE → CLOSED
 * keepalive：双端每 PING_INTERVAL 发 PING；DEAD_AFTER 内未收到对端任何帧即判死，
 * 双端独立对称判断 —— 消灭「一端以为在、另一端已死」。
 *
 * 断线恢复：本层不重传（可靠性归传输层）；重连后的业务状态由应用层 RESYNC
 * （复用现有 HELLO 配置补推机制），宿主通过 [Listener.onDead] 感知。
 */
class LinkEndpoint(
    val isClient: Boolean,
    private val listener: Listener,
    /** 可注入时序（仅测试用；生产恒用 LinkTiming 默认值） */
    private val pingIntervalMs: Long = LinkTiming.PING_INTERVAL_MS,
    private val deadAfterMs: Long = LinkTiming.DEAD_AFTER_MS,
    /**
     * 保活诊断出口：只在 idle 超过判死窗口一半、以及判死当刻回调。
     * 正常链路零日志；异常前约 15s 起每轮一条，内容含双端帧计数，
     * 用来区分「PING 根本没发出去」与「发出去了对端没收到」。
     */
    private val onKeepaliveWarning: ((String) -> Unit)? = null,
    /** 帧速率诊断出口（透传给 MuxSession；null=关闭。见 MuxSession.frameLog） */
    private val onFrameRateLog: ((String) -> Unit)? = null,
) {

    interface Listener : MuxSession.Listener {
        fun onStateChanged(state: State) {}
        fun onDead() {}

        /** 见 [MuxSession.Listener.onTransportDied]：半开传输必须即时拆会话，不等判死 */
        override fun onTransportDied(direction: String, cause: String) {}
    }

    enum class State { OFFLINE, AUTHENTICATING, ACTIVE, CLOSED }

    class Config(
        /** 16 字节会话令牌（客户端生成经 CXR ll_discover 下发；服务端持有期望值校验） */
        val token: ByteArray,
        /** 本端能力位 */
        val caps: Int = 0,
        /** 会话 id（客户端生成；服务端从请求读取） */
        val sessionId: ByteArray = newSessionId(),
    ) {
        init {
            require(token.size == 16) { "token must be 16 bytes" }
            require(sessionId.size == 16) { "sessionId must be 16 bytes" }
        }
    }

    @Volatile
    var state = State.OFFLINE
        private set

    var session: MuxSession? = null
        private set

    /** AUTH 协商后的能力位（双方按位与） */
    @Volatile
    var negotiatedCaps = 0
        private set

    private val lastActivityAt = AtomicLong(System.currentTimeMillis())
    private var keepaliveThread: Thread? = null
    private val stopping = AtomicBoolean(false)
    private val pingCounter = AtomicLong(0)

    /**
     * 启动端点：AUTH（带超时）→ 复用会话 → keepalive。
     * AUTH 失败/对端拒绝抛 [AuthException]，状态回 CLOSED（宿主负责退避重连）。
     *
     * [postAuthAction]：AUTH 交换完成后、复用会话启动前执行一次。
     * 服务端典型用途：AUTH 阶段 socket 设了 soTimeout（防半开连接挂死握手），
     * 通过后必须复位为 0（阻塞读），否则 keepalive 的静默间隔会撞上超时误杀会话。
     */
    fun start(input: InputStream, output: OutputStream, config: Config, postAuthAction: (() -> Unit)? = null) {
        check(state == State.OFFLINE || state == State.CLOSED) { "endpoint already started" }
        // 支持同一实例 CLOSED → 再次 start。上一轮 close() 用 stopping 做一次性护栏，
        // 不重置的话第二轮 close() 会直接 CAS 失败返回：keepalive 线程不中断、
        // MuxSession 不关闭、socket 不释放。当前双端宿主都是每会话新建，但 :protocol
        // 是公共模块，复用实例时这就是静默资源泄漏。
        stopping.set(false)
        session = null
        keepaliveThread = null
        negotiatedCaps = 0
        setState(State.AUTHENTICATING)
        val dataIn = java.io.DataInputStream(input)
        val dataOut = java.io.DataOutputStream(output)
        if (isClient) {
            val request = Auth.Request(
                version = LinkTiming.PROTOCOL_VERSION,
                caps = config.caps,
                sessionId = config.sessionId,
                token = config.token,
                role = Auth.ROLE_CLIENT,
            )
            val response = Auth.exchange(dataIn, dataOut, request)
            if (!response.accepted) {
                setState(State.CLOSED)
                throw AuthException("AUTH rejected by peer")
            }
            negotiatedCaps = response.caps and config.caps
        } else {
            val request = Auth.readRequest(dataIn)
            if (!request.token.contentEquals(config.token)) {
                Auth.writeResponse(dataOut, Auth.Response(false, 0, 0))
                setState(State.CLOSED)
                throw AuthException("AUTH token mismatch")
            }
            negotiatedCaps = request.caps and config.caps
            Auth.writeResponse(
                dataOut,
                Auth.Response(true, minOf(request.version, LinkTiming.PROTOCOL_VERSION), negotiatedCaps),
            )
        }
        postAuthAction?.invoke()
        lastActivityAt.set(System.currentTimeMillis())
        val mux = MuxSession(
            input,
            output,
            isClient,
            listener,
            activityHook = { lastActivityAt.set(System.currentTimeMillis()) },
            frameLog = onFrameRateLog,
        )
        session = mux
        mux.start()
        setState(State.ACTIVE)
        val k = Thread({ keepaliveLoop() }, "lablink-keepalive")
        keepaliveThread = k
        k.isDaemon = true
        k.start()
    }

    /** 客户端打开五条静态通道（docs §6.1），ACTIVE 后调用。 */
    fun openStaticChannels(): Map<String, MuxStream> {
        val s = checkNotNull(session) { "not active" }
        val map = linkedMapOf<String, MuxStream>()
        for (id in intArrayOf(Channels.CTL, Channels.ASR, Channels.CONFIRM, Channels.MEDIA, Channels.BULK)) {
            map[Channels.nameOf(id)] = s.openStream(id)
        }
        return map
    }

    fun close(code: Long = GoAwayCode.NORMAL) {
        if (!stopping.compareAndSet(false, true)) return
        keepaliveThread?.interrupt()
        session?.close(code)
        setState(State.CLOSED)
    }

    private fun keepaliveLoop() {
        try {
            while (state == State.ACTIVE) {
                TimeUnit.MILLISECONDS.sleep(pingIntervalMs)
                val idle = System.currentTimeMillis() - lastActivityAt.get()
                if (idle > deadAfterMs / 2) {
                    val mux = session
                    onKeepaliveWarning?.invoke(
                        "idle=${idle}ms tx=${mux?.framesSent?.get() ?: 0} " +
                            "rx=${mux?.framesReceived?.get() ?: 0} pending=${mux?.pendingBytes ?: 0}",
                    )
                }
                if (idle > deadAfterMs) {
                    listener.onDead()
                    close(GoAwayCode.INTERNAL_ERROR)
                    return
                }
                session?.ping(pingCounter.incrementAndGet().toInt())
            }
        } catch (e: InterruptedException) {
            // close() 中断，正常退出
        }
    }

    private fun setState(s: State) {
        state = s
        listener.onStateChanged(s)
    }

    companion object {
        fun newSessionId(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }
        fun newToken(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }
    }
}
