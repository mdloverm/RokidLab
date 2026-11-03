package com.rokidlab.phone.glasses

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 摇头息屏检测器（手机端检测 + 官方熄屏指令，2026-11 新增）。
 *
 * ## 设计分工
 * - **检测**全在手机端：复用已就绪的 [MotionBuffer]（眼镜 ~20Hz 上行）+ [MotionPatternDetector]，
 *   在**屏幕亮着**时识别 yaw 轴往复（摇头）动作；
 * - **熄屏指令**走官方协议：[com.rokidlab.phone.domain.DeviceControlService.sendControlScreenOff]
 *   在 `Ai` 频道发 `Ai_OnLineInstruct {"command":"control_screen","params":{"action":"off"}}`，
 *   眼镜端 assistserver 执行 `PowerManager.goToSleep(reason=6, flags=NO_DOZE)`——
 *   **纯灭屏：不写 screen_offTimeout、不写驱动文件，抬头/按键/语音/文字唤醒全部照常**
 *   （逆向 assistserver 实锤：ControlScreenAction → PowerUtils.screenSleep，官方手机 APP 同款）。
 *
 * ## 🚨 为什么绝不能用 Settings_Update(0) 熄屏（2026-10-31 实机教训）
 * `RKSettingsManager.setScreenOffTimeout(0)` 走的是 `screenAlwaysOff()`：
 * 写驱动文件 `FILE_SCREEN_TURN_OFF="0"` + 系统属性 `screen_turn_off_mode=0`，
 * **在驱动层把显示钉死**——抬头/按键/语音/文字所有唤醒路径全部失效，
 * **且重启无效**（开机 initScreen 读到 0 再次常灭），只能再发一次非 0 值解锁。
 * 早期版本曾用它做摇头息屏且删掉了还原逻辑，导致用户眼镜整机唤不醒。
 *
 * ## 一次性迁移解锁（unstick）
 * 旧版本可能已把用户眼镜打入常灭态。[applyConfig] 在开关开启且
 * `shake_sleep_unstick_done` 未置位时发一次 [UNSTICK_TIMEOUT_SEC]（30s）解锁
 * （非 0 值写入 → assistserver 退出常灭：goToSleep+wakeUp+恢复驱动文件/prop）。
 * 只写这一次：新路径不再碰超时设置，无后续冲突。
 *
 * ## 屏幕态如何获取（纯手机端推断，规避易失效的反向通道）
 * 眼镜屏幕亮时 IMU 以 20Hz 上行、灭时降到 5Hz（logcat 实证 `imu rate -> 20Hz/5Hz`）。
 * 取 1.8s 尾窗样本数：亮≈36、灭≈9，阈值 16 即可干净区分。该推断仅用于**门控**
 * 「只在亮屏时检测摇头」，不依赖任何眼镜→手机反向通道，鲁棒。
 *
 * ## 与 IMU 流的关系
 * 检测需要 yaw 数据，故开启时要求 IMU 流保持武装（[MotionToolProvider.syncImuStreamWithRules]
 * 已把 shake 开关纳入 armed 条件，会话就绪路径亦据此补开）。
 *
 * ## 调度
 * 单线程 daemon 定时器每 [TICK_MS] 拉一次 [MotionBuffer] 尾窗做判定；不在 CXR binder 线程判定
 * （阻塞它会卡死整条自定义指令通道）。数据流断（缓冲陈旧 > [DATA_STALE_MS]）时 tick 直接空转。
 */
internal object ShakeToSleepDetector {
    private const val TAG = "ShakeToSleepDetector"

    private const val TICK_MS = 120L
    /** 判定窗口（覆盖摇头动作的时长） */
    private const val EVAL_WINDOW_MS = 1_800L
    /** 摇头幅度阈值（度，与头动规则默认阈值一致） */
    private const val THRESHOLD_DEG = 15f
    /** 需要的往复次数：一次完整「摇头」（左-中-右-中）≈ 2 次，过滤偶然转头 */
    private const val REQ_COUNT = 2
    /** 同一次摇头触发冷却：避免窗口滑动期间连续判中 */
    private const val COOLDOWN_MS = 2_500L
    /** 数据流陈旧判定：超过即认为眼镜端流断，空转等待 */
    private const val DATA_STALE_MS = 2_000L
    /**
     * 屏幕态推断阈值（1.8s 窗口内 IMU 样本数）：屏幕亮(20Hz)≈36、灭(5Hz)≈9，取 16 作分界。
     */
    private const val SAMPLES_ON_THRESHOLD = 16
    /** 一次性解锁写入值（秒）＝官方默认屏幕超时，与 AdbScreenMirrorClient.restoreScreenTimeout 同源 */
    private const val UNSTICK_TIMEOUT_SEC = 30

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var enabled = false

    /** 上次触发时刻（冷却用，仅 tick 线程写） */
    private var lastFiredMs = 0L

    /** IMU 推导的屏幕态（亮灭），仅用于门控「只在亮屏时检测摇头」 */
    private var lastDerivedOn = true

    /** 上次打日志时的推断屏态（状态翻转才打，见 tick 内注释） */
    private var lastLoggedScreenOn: Boolean? = null

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    /** 持有应用上下文（幂等；会话生命周期与会话就绪都会传入） */
    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    /**
     * 单一重评估入口：从 [HeadUpConfig] 读最新配置，据此启停检测器。
     * UI 开关、会话就绪、断连重连都走这里（调用方负责先把配置落盘到 [HeadUpConfig]）。
     *
     * 入口先 [init] 自身：早期版本依赖会话就绪回调注入 context，但实测该回调在 UI 切换路径
     * 之前不可靠触发（logcat 实证 `applyConfig: context not initialized, skip`），导致检测器
     * 永远起不来。现改为「谁调 applyConfig 谁带 context」，自包含、无外部时序依赖。
     */
    fun applyConfig(context: Context) {
        init(context)
        val ctx = appContext!!
        enabled = HeadUpConfig.loadShakeSleep(ctx).enabled
        Log.i(TAG, "applyConfig: enabled=$enabled")
        if (enabled) start() else stop()
        // 一次性迁移：旧版本可能已把眼镜打入驱动级常灭态（Settings_Update(0)），
        // 首次启用新版时发一次非 0 值解锁。发送失败不置位，下次 applyConfig 重试。
        if (enabled && !HeadUpConfig.isShakeUnstickDone(ctx)) unstick(ctx)
    }

    /** 启动判定循环（幂等）。会话就绪 / 配置开启时调用。 */
    private fun start() {
        synchronized(this) {
            if (scheduler != null) return
            val ex = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "shake-to-sleep").apply { isDaemon = true }
            }
            ex.scheduleWithFixedDelay(::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
            scheduler = ex
            Log.i(TAG, "detector started")
        }
    }

    /** 停止判定循环。配置关闭 / 断连时调用。 */
    private fun stop() {
        synchronized(this) {
            scheduler?.shutdownNow()
            scheduler = null
        }
        Log.i(TAG, "detector stopped")
    }

    private fun tick() {
        try {
            if (!enabled) return
            // 数据流断：空转等待（眼镜端流未启动 / 断链）
            if (MotionBuffer.newestAgeMs() > DATA_STALE_MS) return
            val samples = MotionBuffer.recent(EVAL_WINDOW_MS)
            if (samples.size < 8) return
            // 屏幕态推断：亮(20Hz)≈36、灭(5Hz)≈9，阈值 16 分界
            val screenOn = samples.size >= SAMPLES_ON_THRESHOLD
            lastDerivedOn = screenOn
            // ⚠️ 只在推断态翻转时打日志：120ms 一条 V 日志曾把手机端 logcat 环形缓冲
            // 刷爆，AI 对话等关键日志全部被冲掉（2026-11-01 排障实证）。
            if (screenOn != lastLoggedScreenOn) {
                lastLoggedScreenOn = screenOn
                Log.i(TAG, "screen state inferred -> ${if (screenOn) "ON" else "OFF"} (n=${samples.size})")
            }
            // 只在屏幕亮着时检测：屏幕已熄则无需再熄，也防误触
            if (!screenOn) return
            val n = MotionPatternDetector.countOscillations(
                samples, EVAL_WINDOW_MS, MotionAxes.YAW, THRESHOLD_DEG,
            )
            if (n < REQ_COUNT) return
            val now = System.currentTimeMillis()
            if (now - lastFiredMs < COOLDOWN_MS) return
            lastFiredMs = now
            fireShake()
        } catch (t: Throwable) {
            // tick 线程绝不允许带异常退出（scheduleWithFixedDelay 任务抛异常会静默终止整个调度）
            Log.w(TAG, "tick failed", t)
        }
    }

    /**
     * 命中摇头：走官方 control_screen 指令熄屏（纯灭屏，不碰超时设置，唤醒路径不受影响）。
     * 官方 handler 会先 exitAI 再 goToSleep(200ms)，无需我们额外处理。
     */
    private fun fireShake() {
        val session = GlassToolConfirmChannel.global.liveSession() ?: run {
            Log.w(TAG, "shake detected but no session, skip")
            return
        }
        val r = session.deviceControl.sendControlScreenOff()
        Log.i(TAG, "shake detected -> sendControlScreenOff -> $r")
    }

    /**
     * 一次性解锁：发非 0 超时值让 assistserver 退出 screenAlwaysOff 驱动级常灭态
     * （goToSleep+wakeUp+恢复驱动文件/prop）。成功后落盘标记，永不再发。
     */
    private fun unstick(ctx: Context) {
        val session = GlassToolConfirmChannel.global.liveSession()
        if (session == null) {
            Log.w(TAG, "unstick: no live session, retry on next applyConfig")
            return
        }
        val r = session.deviceControl.sendScreenOffTimeout(UNSTICK_TIMEOUT_SEC)
        Log.i(TAG, "unstick: sendScreenOffTimeout($UNSTICK_TIMEOUT_SEC) -> $r")
        if (r == 0) HeadUpConfig.markShakeUnstickDone(ctx)
    }
}
