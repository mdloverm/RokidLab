package com.rokidlab.phone.imu

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import com.rokidlab.phone.aiui.AiuiWebHost

/**
 * 手机 IMU 数值帧流 → AIUI 页面（框架的原生侧全部落点）。
 *
 * ## 为什么不用新增下行 topic
 * 手机 → 眼镜 → 页面已有**活的通用 JSON 通道**：
 * `CxrLHiRokidSession.sendAiuiHostMessage()` → `AiuiFrontendController` 的
 * `rokidlab_aiui_host` / `msg` 指令 → 眼镜 `AiuiHostController.CMD_AIUI_MSG` →
 * `AiuiLinkActivity.dispatchMessageToActive()` → `window.__aiuiHost.hostMessage()`。
 * 而 `lab-page-bridge.js` 只消费 `type==='toolResult'`，自定义 `phoneMotion` 直接
 * 放行给页面 `onMessage`。所以本版**零眼镜端 Kotlin 改动、零 host.js 改动**。
 *
 * ## 两条投递路径必须都在
 * - 手机预览：`AiuiWebHost` 同进程，直接 `dispatchHostMessageToActive`；
 * - 眼镜端：上面的 CXR msg 通道。
 * 只做一条会造出「手机上能跑 / 眼镜上没数据」的假绿（上一轮审计记过同型问题）。
 *
 * ## 频率上限的取舍
 * 本版 ≤5Hz、每包 1 帧，`dispatchMessageToActive` 每条会打一次 Log.i 并过一次
 * toolResult 解析，5Hz 可接受；若要 20Hz 帧流，应改走独立 MEDIA topic + 日志节流，
 * 别直接把这里的上限调高把控制通道压垮。
 *
 * ⚠️ Android 框架全部收在 [PhoneMotionHostBridge] / [PhoneMotionTicker] /
 * [PhoneMotionDispatcher] 三个接缝后面：状态机在 [PhoneMotionControl]，
 * 所以「冷启动 → 真注册 / 真注销 / 真收到帧」能在纯 JVM 单测里被断言（判据⑫）。
 */
internal object PhoneMotionStream {
    private const val TAG = "PhoneMotionStream"
    /** ticker 固定 20ms 触发，真正的发送节流由 Control.periodMs 决定（20Hz 时实际 40~60ms 一包） */
    private const val TICK_MS = 20L
    private const val LOG_STRIDE = 100L

    private val lock = Any()
    private var control = PhoneMotionControl()
    private var bridge: PhoneMotionHostBridge? = null
    private var ticker: PhoneMotionTicker? = null
    private var dispatcher: PhoneMotionDispatcher? = null
    /** 时钟接缝：测试注入可控时间，才能精确断言 5Hz 节流而不依赖真实 sleep */
    private var clock: () -> Long = { System.currentTimeMillis() }

    @Volatile
    private var lastLogSeq = 0L

    /** 由 `control_phone_motion(action=start)` 调用；重复 start 只续租，不会重复注册。 */
    fun start(context: Context, owner: String, rateHz: Int): String =
        startInternal(owner, rateHz) { ensureBridge(context) }

    /** 测试入口：跳过 Android Context，其余链路与生产逐字一致（判据⑫）。 */
    internal fun startForTest(owner: String, rateHz: Int): String =
        startInternal(owner, rateHz) { bridge ?: error("bindForTest 未调用") }

    private fun startInternal(
        owner: String,
        rateHz: Int,
        bridgeProvider: () -> PhoneMotionHostBridge,
    ): String = synchronized(lock) {
        val b = bridgeProvider()
        val state = control.start(owner, rateHz, clock())
        // 🚨 三步建链（acquire → setFrameSink → ticker.start）必须与 cleanup() 的拆链
        // 串行化在同一把锁里。原来它在锁外，而 tick()/stop() 又在锁外无条件 cleanup()：
        // 两者交错时刚挂好的 sink/ticker/owner 会被拆掉，但 subscribers 仍非空 ⇒
        // status 显示「运行中」、后续 start 因 first=false 不再重建 ⇒ 帧流永久静止且不可恢复。
        // 页面 onHide→onShow、60s 租约到期瞬间续租是最常见的触发时序。
        if (state.first) {
            // 页面订阅必须豁免息屏门控：戴眼镜看页面时手机在口袋里，不豁免这条链必挂。
            val err = b.acquire(PhoneImuHub.OWNER_PAGE_STREAM, allowScreenOff = true)
            if (err != null) {
                control.stop(owner, clock())
                return@synchronized "订阅失败：$err。本机能力：${b.capabilities().describe()}。" +
                    "请如实告知用户手机 IMU 暂时不可用，不要编造动作数据。"
            }
            b.setFrameSink { frame -> onFrame(frame) }
            ensureTicker().start(TICK_MS) { tick() }
        }
        "已订阅手机 IMU 数值帧（${state.rateHz}Hz，订阅者 ${state.owners} 个，租约 60 秒）。" +
            "页面在 onMessage 收 type=phoneMotion 的 frames；onHide / 离开页面时必须调 action=stop，" +
            "否则 60 秒租约到期会自动停。"
    }

    /** 由 `control_phone_motion(action=stop)` 调用；最后一个订阅者退出才真注销监听。 */
    fun stop(owner: String): String {
        val state = synchronized(lock) { control.stop(owner, clock()) }
        if (!state.active) cleanup()
        return if (state.active) {
            "已退订 $owner，仍有 ${state.owners} 个订阅者在跑，帧流继续。"
        } else {
            "已退订 $owner，帧流已停止并注销手机 IMU 监听。"
        }
    }

    fun status(): String {
        val (state, counters) = synchronized(lock) {
            control.state(clock()) to control.counters()
        }
        val caps = bridge?.capabilities() ?: PhoneImuCapabilities()
        return buildString {
            append("手机 IMU 帧流：").append(if (state.active) "运行中" else "未运行")
            append("（").append(state.rateHz).append("Hz，订阅者 ").append(state.owners)
                .append(" 个，租约 60 秒）\n")
            append("本机能力：").append(caps.describe()).append('\n')
            append("计数：收到帧 ").append(counters.framesIn)
                .append(" / 发出包 ").append(counters.packetsOut)
                .append(" / 无可投递端丢弃 ").append(counters.packetsDropped).append('\n')
            append("数据经 type=phoneMotion 的 hostMessage 推给手机预览与眼镜页面。")
            append("戴眼镜时手机息屏仍需保活放行（前台服务 + 厂商电池白名单）；")
            append("计数持续增长但没有页面收到数据时，先查这两处与两端投递计数，别直接判成传感器故障。")
        }
    }

    /** Hub 的帧订阅回调（传感器线程）：只更新状态机，绝不做序列化 / 跨端发送。 */
    private fun onFrame(frame: PhoneImuFrame) {
        synchronized(lock) { control.onFrame(frame) }
    }

    /** ticker 线程：锁内算包，锁外投递；顺带处理租约全部过期后的真注销。 */
    private fun tick() {
        var packet: PhoneMotionPacket? = null
        var active = false
        var d: PhoneMotionDispatcher? = null
        synchronized(lock) {
            val now = clock()
            packet = control.flush(now, bridge?.capabilities() ?: PhoneImuCapabilities())
            active = control.isActive(now)
            d = dispatcher
        }
        if (!active) {
            cleanup()
            return
        }
        val p = packet ?: return
        val ok = try {
            d?.dispatch(p.toJson()) ?: false
        } catch (e: Exception) {
            Log.w(TAG, "dispatch failed: ${e.javaClass.simpleName}")
            false
        }
        if (!ok) synchronized(lock) { control.noteDropped() }
        if (!ok || p.seq - lastLogSeq >= LOG_STRIDE) {
            lastLogSeq = p.seq
            Log.i(TAG, "phoneMotion seq=${p.seq} delivered=$ok")
        }
    }

    /**
     * 停流：清 sink、停 ticker、释放 Hub owner（三者都幂等，重复调用无害）。
     *
     * 🚨 必须在锁内二次确认 control 仍非 active：tick()/stop() 拿到的是锁内快照，
     * 走到这里之前可能已有新订阅者在 [startInternal] 里重新建链。无条件拆链会把它
     * 刚挂好的 sink/ticker/owner 一起拆掉，而 subscribers 仍非空 ⇒ 后续 start 因
     * first=false 再也不会重建，帧流永久静止（「幂等早退写成永不启动」）。
     * 拆链与建链都在同一把锁内，二次确认后不会再交错。
     */
    private fun cleanup() {
        synchronized(lock) {
            if (!control.isActive(clock())) {
                bridge?.setFrameSink(null)
                ticker?.stop()
                bridge?.release(PhoneImuHub.OWNER_PAGE_STREAM)
            }
        }
    }

    private fun ensureBridge(context: Context): PhoneMotionHostBridge = synchronized(lock) {
        bridge ?: AndroidHostBridge(context.applicationContext).also { bridge = it }
    }

    private fun ensureTicker(): PhoneMotionTicker = synchronized(lock) {
        ticker ?: HandlerTicker().also { ticker = it }
    }

    /** 测试注入三条接缝并重置状态（生产不调用）。 */
    internal fun bindForTest(
        b: PhoneMotionHostBridge,
        t: PhoneMotionTicker,
        d: PhoneMotionDispatcher,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ) {
        synchronized(lock) {
            control = PhoneMotionControl()
            bridge = b
            ticker = t
            dispatcher = d
            clock = nowMs
            lastLogSeq = 0L
        }
    }

    /** 测试驱动一次 tick（生产由 HandlerTicker 驱动）。 */
    internal fun tickForTest() = tick()

    /**
     * 测试驱动一次 cleanup：验证「迟到的非活跃快照」不会拆掉随后刚建好的链路
     * （并发竞态的结构化等价断言，见 PhoneMotionStreamTest）。
     */
    internal fun cleanupForTest() = cleanup()

    // ═══════════════════ 接缝 ═══════════════════

    internal interface PhoneMotionHostBridge {
        fun acquire(owner: String, allowScreenOff: Boolean): String?
        fun release(owner: String)
        fun capabilities(): PhoneImuCapabilities
        fun setFrameSink(sink: ((PhoneImuFrame) -> Unit)?)
    }

    internal interface PhoneMotionTicker {
        fun start(periodMs: Long, task: () -> Unit)
        fun stop()
    }

    internal interface PhoneMotionDispatcher {
        /** @return 至少一端接下了这包；不代表页面已渲染（判据⑬靠计数对账，不靠这个布尔值） */
        fun dispatch(json: String): Boolean
    }

    private class AndroidHostBridge(private val ctx: Context) : PhoneMotionHostBridge {
        override fun acquire(owner: String, allowScreenOff: Boolean): String? =
            PhoneImuHub.ensureStarted(ctx, owner, 0L, allowScreenOff)
        override fun release(owner: String) = PhoneImuHub.stop(owner)
        override fun capabilities(): PhoneImuCapabilities = PhoneImuHub.capabilities()
        override fun setFrameSink(sink: ((PhoneImuFrame) -> Unit)?) = PhoneImuHub.setFrameSink(sink)
    }

    private class HandlerTicker : PhoneMotionTicker {
        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private var runnable: Runnable? = null

        override fun start(periodMs: Long, task: () -> Unit) {
            stop()
            val t = HandlerThread("phone-motion-stream").apply { start() }
            val h = Handler(t.looper)
            val r = object : Runnable {
                override fun run() {
                    runCatching(task).onFailure { Log.w(TAG, "tick failed: ${it.message}") }
                    handler?.postDelayed(this, periodMs)
                }
            }
            thread = t; handler = h; runnable = r
            h.postDelayed(r, periodMs)
        }

        override fun stop() {
            val r = runnable
            if (r != null) handler?.removeCallbacks(r)
            runnable = null
            thread?.quitSafely()
            thread = null
            handler = null
        }
    }

    private object AndroidDispatcher : PhoneMotionDispatcher {
        override fun dispatch(json: String): Boolean {
            var accepted = false
            // ① 手机预览：同进程，直接投给当前活跃宿主的 onMessage
            if (AiuiWebHost.dispatchHostMessageToActive(json)) accepted = true
            // ② 眼镜端：复用 CMD_AIUI_MSG 通道，零协议改动
            val session = GlassToolConfirmChannel.global.liveSession()
            if (session != null) {
                val r = runCatching { session.sendAiuiHostMessage(json) }
                    .onFailure { Log.w(TAG, "glasses downlink failed: ${it.message}") }
                    .getOrDefault(-1)
                if (r == 0) accepted = true
            }
            return accepted
        }
    }

    init {
        dispatcher = AndroidDispatcher
    }
}
