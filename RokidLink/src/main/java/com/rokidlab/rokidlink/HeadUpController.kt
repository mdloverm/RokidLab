package com.rokidlab.rokidlink

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.asin

/**
 * 抬头唤醒（抬头显）控制器（2026-10-28）。
 *
 * 职责：息屏状态下用低帧率姿态传感器检测「抬头」，命中后执行用户配置的动作
 * （亮屏 / 打开 AI 助手页 / 打开指定已安装应用），并支持基准确校。
 *
 * ## 省电设计（本类的核心约束，改动前先读）
 *
 * 1. **传感器常开（2026-11-01 设计变更，用户需求）**：抬头显在**亮屏时也要生效**
 *    （亮屏中抬头 → 照样执行配置动作），因此只要功能开着就保持 10Hz GRV 挂载，
 *    不再随屏幕亮灭反注册。10Hz 单传感器的功耗远低于眼镜端其他常驻（20Hz 三轴
 *    IMU 上行流、HUD 50Hz 眼动），实测可接受。原「只在息屏挂传感器」的设计作废
 *    —— 它导致亮屏时抬头显失效（真机 2026-11-01 用户反馈）。
 *    ⚠️ 与本变更配套：灭屏静默期（[SCREEN_OFF_SETTLE_MS]）从「传感器重开」改挂
 *    「灭屏事件」——传感器不再重开后，静默期必须在灭屏时手动续期，否则摇头息屏
 *    的残余动作又会立刻把屏点亮（2026-11-01 真机实锤过的原始 bug）。
 * 2. **10Hz 而非 50Hz**。抬头是一个秒级的宏观动作，10Hz 完全够（判决还要求
 *    持续 [HOLD_MS]）。项目里 HUD 眼动视差用 `SENSOR_DELAY_GAME`（~50Hz）是因为
 *    那个要跟手；这里不同。
 * 3. **不注册加速度计/陀螺仪**。姿态融合由 QTI 融合层产出
 *    `TYPE_GAME_ROTATION_VECTOR`，只要 GRV 就等于同时拿到了「加速度+陀螺积分」的
 *    结果，自己再挂那两个纯属重复采样。
 * 4. 与 [HeadImuService]（20Hz 三传感器上行流）互不干扰：那个是「手机端要数据」，
 *    这个是「眼镜端自己用」。两者可同时存在，也可各自关闭。
 *
 * ## 与 HUD 眼动的姿态口径一致性
 *
 * 俯仰角算法与 [HudOverlayController] 的 headListener **逐行同源**（旋转矩阵取
 * 第 2 行 → `asin(fz)`），因为那套已在真机做过两轮校准（低=正）。本类必须与它
 * 同口径，否则「抬头 20°」在 HUD 视差里会和用户直觉不一致。
 *
 * ⚠️ 本机 IMU = icm4x6xx（加速度+陀螺，**无磁力计**），融合层只产出 GRV，
 * 没有 `TYPE_ROTATION_VECTOR`（`dumpsys sensorservice` 全表实证）。
 * 因此 GRV 的 yaw 会漂移——但抬头只用到 pitch（重力绝对参考），不受漂移影响。
 *
 * ## 触发判决（防误触）
 *
 * - 超阈值须**持续** [HOLD_MS]：低头捡东西、点头这类瞬时动作不会触发；
 * - 触发后必须**回落到 阈值 - [HYSTERESIS_DEG]** 才重新武装：否则在阈值附近
 *   抖动会连续触发；
 * - 两次触发之间强制 [COOLDOWN_MS]：给动作留出完成时间，也避免连续误亮耗电。
 */
internal class HeadUpController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG

        /** 动作：只亮屏 */
        const val ACTION_WAKE = "wake"
        /** 动作：亮屏并打开官方助手页（= 眼镜桌面表盘页，与 AssistantPageWatcher 同一实证结论） */
        const val ACTION_ASSISTANT = "assistant"
        /** 动作：亮屏并打开指定已安装应用 */
        const val ACTION_APP = "app"

        // ⚠️ 这里曾有 ASSISTANT_PKG/ACT = com.rokid.os.sprite.launcher/.main.SpriteMainActivity，
        // 用作「打开 AI 助手」。真机证伪：那是 launcher 默认入口（桌面），startActivity 过去
        // 只是把桌面拉回前台 ⇒ 用户看到「毫无反应」。AI 助手是 CXR 场景 ai_assist，
        // 正确路径见 launchAssistant()。

        /** 采样周期 100ms = 10Hz（见类注释「省电设计」第 2 条） */
        private const val SAMPLE_PERIOD_US = 100_000

        /** 超阈值需持续的时长：过滤瞬时动作 */
        private const val HOLD_MS = 350L
        /** 回落迟滞：低于 阈值-该值 才重新武装，防阈值附近抖动连触 */
        private const val HYSTERESIS_DEG = 6f
        /** 两次触发最小间隔 */
        private const val COOLDOWN_MS = 6_000L
        /**
         * 灭屏静默期：每次**灭屏事件**后的头 [SCREEN_OFF_SETTLE_MS] 毫秒内只采样、不判决。
         *
         * 2026-11-01 真机实锤（摇头息屏 bug）：摇头息屏走官方 control_screen=off，
         * 灭屏瞬间用户头部残余晃动会让 GRV 的 pitch 估计短暂越过阈值并保持过
         * [HOLD_MS] → 850ms 后 HeadUpWake 把屏又点亮（PowerManagerService 日志：
         * `Powering on ... details=RokidLink::HeadUpWake`），表现为「摇头息屏没用」。
         * 真抬头是秒级主动动作，晚 1.5s 响应无感。
         * ⚠️ 2026-11-01 设计变更：传感器改为常开后不再有「重开」时刻，静默期改由
         * ScreenStateHub 的灭屏回调续期（见 init 注释），不再依赖 startSensor。
         */
        private const val SCREEN_OFF_SETTLE_MS = 1_500L
        /** 亮屏锁持有时长（只为点亮，不长期保亮；用户不操作会按系统超时再灭） */
        private const val WAKE_LOCK_MS = 8_000L

        /** 校准采样窗口：用户姿态稳定后采这么久取均值作零点 */
        private const val CALIB_MS = 1_500L
        /** 校准的「姿态稳定」判据：相邻帧 pitch 变化上限（度） */
        private const val CALIB_STABLE_DEG = 0.8f
        /** 校准：稳定需连续保持的时长 */
        private const val CALIB_STABLE_HOLD_MS = 400L
        /**
         * 校准总超时：点完按钮后用户放下手机、抬头平视通常 2–4 秒；
         * 给到 15 秒仍不稳定说明用户在走动或反复调眼镜，放弃比采到坏值好。
         */
        private const val CALIB_TIMEOUT_MS = 15_000L

        /** 角度配置合法区间（越小越灵敏，太小会因日常点头误触） */
        const val ANGLE_MIN = 5f
        const val ANGLE_MAX = 45f
        const val ANGLE_DEFAULT = 20f
        /** pitchOffset 合法区间（pitch 理论 ±90，留余量） */
        private val OFFSET_RANGE = -80f..80f

        /**
         * 隐含零点的「可佩戴」区间：|pitch| 超过此值视为**未佩戴**
         * （眼镜屏幕朝下放桌上 / 塞镜盒时息屏，pitch 被截断到 ±80°），
         * 不采样零点、继续等。平视/低头看手机等正常佩戴姿态都在 ±40° 内。
         */
        private const val IMPLICIT_ZERO_PLAUSIBLE_DEG = 40f

        /**
         * 存量零点自动作废阈值：超过视为旧版本在未佩戴姿态下采到的极值
         * （[OFFSET_RANGE] 截断后的 ±80°），开机重采。校准值来自真实佩戴姿态，
         * 不可能到 75°；门槛留到 75 而不是 40，避免误伤合法的极端低头校准。
         */
        private const val IMPLICIT_ZERO_DISCARD_DEG = 75f

        /** 读配置（手机端下发落 prefs；本类与 ConfigHandlers 共用同一组键） */
        fun isEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
                .getBoolean(KeyButtonService.KEY_HEADUP_ENABLED, false)

        fun actionOf(ctx: Context): String =
            ctx.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
                .getString(KeyButtonService.KEY_HEADUP_ACTION, ACTION_WAKE)
                ?.takeIf { it == ACTION_WAKE || it == ACTION_ASSISTANT || it == ACTION_APP }
                ?: ACTION_WAKE

        fun targetPkgOf(ctx: Context): String =
            ctx.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
                .getString(KeyButtonService.KEY_HEADUP_PKG, "").orEmpty()

        fun angleOf(ctx: Context): Float =
            ctx.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
                .getFloat(KeyButtonService.KEY_HEADUP_ANGLE, ANGLE_DEFAULT)
                .coerceIn(ANGLE_MIN, ANGLE_MAX)

        /** 校准零点（度）。0 = 未校准，此时以「当前姿态」为隐含零点，语义见类注释 */
        fun offsetOf(ctx: Context): Float =
            ctx.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
                .getFloat(KeyButtonService.KEY_HEADUP_OFFSET, 0f)

        /** 抬头角（正 = 抬头），供日志与调试复算 */
        internal fun upDegreeOf(pitchDeg: Float, offsetDeg: Float): Float = offsetDeg - pitchDeg
    }

    private val sensorManager: SensorManager? by lazy {
        service.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }

    private val rotMatrix = FloatArray(16)

    /** 当前俯仰角（度，低=正；与 HUD headListener 同口径） */
    @Volatile
    private var pitchDeg = 0f

    /** 是否已拿到过首个有效姿态（未拿到时不做任何判决，避免用 0 误判） */
    @Volatile
    private var hasPose = false

    /** 传感器是否已注册（幂等守卫） */
    @Volatile
    private var registered = false

    /** 已武装：上电/回落后才能触发一次 */
    @Volatile
    private var armed = true

    /** 超阈值起始时刻（0 = 当前未超阈值） */
    @Volatile
    private var overSinceMs = 0L

    /** 上次触发时刻（冷却用） */
    @Volatile
    private var lastFireMs = 0L

    /** 息屏静默期截止时刻（0 = 无抑制）；见 [SCREEN_OFF_SETTLE_MS] */
    @Volatile
    private var suppressUntilMs = 0L

    /** 校准中：期间只采样，不判决、不触发 */
    @Volatile
    private var calibPhase = CalibPhase.IDLE

    /**
     * 校准相位。
     *
     * 为什么需要 WAITING_STABLE 而不是点了就采：用户点「校准」时**必然在低头看手机**
     * （设置页在手机上）。2026-10-28 真机实测两次校准得到 27.9° / 32.7° 两个不同零点，
     * 就是采到了各自的低头姿态。必须等用户把手机放下、姿态稳定后才开始采样。
     */
    private enum class CalibPhase { IDLE, WAITING_STABLE, SAMPLING }

    /** WAITING_STABLE 阶段：上一帧 pitch（帧间差分判稳定） */
    private var calibLastPitch = 0f
    /** WAITING_STABLE 阶段：连续稳定的起始时刻（0 = 本帧刚失稳） */
    private var calibStableSinceMs = 0L
    /** SAMPLING 阶段：采样窗口起始时刻 */
    private var calibSampleStartMs = 0L
    /** 整个校准流程的起始时刻（超时兜底） */
    private var calibBeginMs = 0L

    /** 零点是否已确立（读取 prefs 一次后缓存；校准/隐含零点时置真） */
    @Volatile
    private var zeroSettled = false

    private val calibSamples = ArrayList<Float>(32)

    /** 亮屏锁（只为点亮，不常驻；与 KeyRouteCoordinator 的答题点亮同手法） */
    private var wakeLock: PowerManager.WakeLock? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR) return
            // 与 HudOverlayController.headListener 同源：世界→设备矩阵第 2 行 = 设备 Z 轴
            // （屏法线朝眼）的世界方向；asin(Fz) 即俯仰，低头为正。
            runCatching { SensorManager.getRotationMatrixFromVector(rotMatrix, event.values) }
                .onFailure { return }
            val fz = rotMatrix[10].toDouble().coerceIn(-1.0, 1.0)
            val pitch = Math.toDegrees(asin(fz)).toFloat()
            pitchDeg = pitch
            hasPose = true

            if (calibPhase != CalibPhase.IDLE) {
                handleCalibrationSample(pitch)
                return
            }
            evaluate(pitch)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    init {
        // 传感器常开（2026-11-01 设计变更）：亮屏不再反注册——亮屏中抬头也要触发抬头显。
        // 屏幕事件只剩两件事：灭屏时①进入静默期（压制摇头息屏残余动作，见
        // SCREEN_OFF_SETTLE_MS 注释）②确认传感器就位（幂等）。
        // addListener 会立即回放当前屏幕态：息屏中被创建时直接就位，不会先漏一轮。
        ScreenStateHub.addListener { on ->
            // ⚠️ 校准进行中不许动传感器：用户点「校准」→ 放下手机 → 眼镜屏幕按超时熄灭，
            // 这条 SCREEN_OFF/OFF 联动若去 stopSensor/重启，采样立刻中断、校准永远不完成
            // （而 finishCalibration 又依赖采样帧推进）。校准自己负责收尾（见其末尾）。
            if (calibPhase != CalibPhase.IDLE) {
                Log.i(TAG, "headup: screen ${if (on) "on" else "off"} during calibration — sensor kept as is")
                return@addListener
            }
            if (!on) {
                // 静默期挂灭屏事件而非传感器重开：传感器常开后灭屏不再触发重开
                suppressUntilMs = SystemClock.elapsedRealtime() + SCREEN_OFF_SETTLE_MS
                applyConfig()
            }
        }
    }

    // ──────────────────────────────────────────────
    //  配置与生命周期
    // ──────────────────────────────────────────────

    /**
     * 配置变更后调用（ConfigHandlers 落完 prefs 触发 / 屏幕态变化）。
     * 只按当前「开关 + 屏幕态」决定传感器启停，**不重置 [armed] / [lastFireMs]**。
     *
     * ⚠️ 这里曾用 `resetState()`，造成真机可见的严重问题（2026-10-28 实测）：
     * 触发 → 亮屏 → 传感器停 → 8 秒后屏灭 → 本方法被调 → armed 被重置为 true
     * → 用户仍抬着头 → 立即再次触发 ⇒ 「抬头不动，每 9 秒亮一次」的无限循环。
     * 判决状态的复位归 [resetState]（校准/装配）与 [resetDetectionOnly]（传感器重开）。
     */
    fun applyConfig() {
        val enabled = isEnabled(service)
        // 校准进行中只允许"关闭"，其余配置变更等校准结束再生效 ——
        // 中途重启传感器会经 startSensor→resetDetectionOnly 把校准打断（静默失败）
        if (calibPhase != CalibPhase.IDLE && enabled) {
            Log.i(TAG, "headup: applyConfig deferred — calibration in progress")
            return
        }
        if (!enabled) {
            stopSensor()
            cancelCalibration()
            Log.i(TAG, "headup: disabled, sensor released")
            return
        }
        // 传感器常开：不管屏幕亮灭，只要开关开着就保持挂载（2026-11-01 设计变更）
        startSensor()
    }

    private fun startSensor() {
        if (registered) return
        // 每次开流前重新对一次零点的「已确立」标记：用户可能在别处清过 prefs
        zeroSettled = service.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
            .getBoolean(KeyButtonService.KEY_HEADUP_ZERO_SET, false)
        // 存量坏零点自动作废（2026-10-31 修复）：旧版本在眼镜未佩戴（屏幕朝下放桌上/塞镜盒）
        // 时息屏，首帧 pitch 被 OFFSET_RANGE 截断成 ±80° 直接落盘为永久零点——此后
        // up = offset − pitch 平视时约 −79°，永远达不到阈值，抬头唤醒"无声失效"。
        // |offset| > 75° 不可能来自佩戴中的校准，判为毒值，清掉让 claimImplicitZero 重采。
        if (zeroSettled) {
            val stored = service.getSharedPreferences(KeyButtonService.PREFS_NAME, 0)
                .getFloat(KeyButtonService.KEY_HEADUP_OFFSET, 0f)
            if (abs(stored) > IMPLICIT_ZERO_DISCARD_DEG) {
                Log.w(TAG, "headup: implausible stored offset ${"%.1f".format(stored)}° discarded, will re-claim")
                service.getSharedPreferences(KeyButtonService.PREFS_NAME, 0).edit()
                    .putBoolean(KeyButtonService.KEY_HEADUP_ZERO_SET, false)
                    .putFloat(KeyButtonService.KEY_HEADUP_OFFSET, 0f)
                    .apply()
                zeroSettled = false
            }
        }
        val sm = sensorManager ?: run {
            Log.w(TAG, "headup: no SensorManager")
            return
        }
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: run {
            // 本机只有 GRV（无 rotation_vector），拿不到就是硬件/驱动异常，必须高声告警
            Log.e(TAG, "headup: GAME_ROTATION_VECTOR unavailable — 抬头唤醒不可用")
            return
        }
        hasPose = false
        // 传感器重开 = 新的姿态序列，超阈值计时要重新起算；
        // 但 armed / lastFireMs 必须延续（见 resetDetectionOnly 注释）
        resetDetectionOnly()
        val ok = runCatching { sm.registerListener(listener, sensor, SAMPLE_PERIOD_US) }
            .getOrDefault(false)
        registered = ok
        if (ok) {
            // 传感器每次（重）开都进入静默期：摇头息屏/超时灭屏后残余动作不立刻判决。
            // ⚠️ 放在 registered 成功后而非 applyConfig：applyConfig 幂等重入（已注册即 return）
            // 不会刷新静默期，只有真正的传感器重启才会。
            suppressUntilMs = SystemClock.elapsedRealtime() + SCREEN_OFF_SETTLE_MS
            Log.i(
                TAG,
                "headup: sensor on (10Hz, action=${actionOf(service)}, " +
                    "angle=${angleOf(service)}°, offset=${offsetOf(service)}°)",
            )
        } else {
            Log.e(TAG, "headup: registerListener failed")
        }
    }

    private fun stopSensor() {
        if (!registered) return
        registered = false
        runCatching { sensorManager?.unregisterListener(listener) }
        Log.i(TAG, "headup: sensor released")
    }

    /**
     * 完整状态复位（仅「用户主动重新定义基准」时使用：首次装配 / 校准完成）。
     *
     * ⚠️ 绝不能用于「屏幕亮灭导致的传感器重开」——`armed=true` 会在用户仍保持抬头时
     * 立刻再次触发，形成「亮 8 秒 → 灭 → 又亮」的无限循环（2026-10-28 真机实测：
     * 抬头不动，每 9 秒触发一次）。那条路径走 [resetDetectionOnly]。
     */
    private fun resetState() {
        armed = true
        overSinceMs = 0L
        lastFireMs = 0L
        cancelCalibration()
    }

    /**
     * 轻量复位：只清「超阈值计时」与校准态，**保留 [armed] 与 [lastFireMs]**。
     *
     * 用于传感器因屏幕亮灭而重开的场合：姿态序列是新的（overSinceMs 必须归零），
     * 但"用户是否还停在触发姿态里"这件事没有变 —— armed 必须延续，
     * 否则用户保持抬头就会被反复触发。
     */
    private fun resetDetectionOnly() {
        overSinceMs = 0L
        cancelCalibration()
    }

    private fun cancelCalibration() {
        calibPhase = CalibPhase.IDLE
        calibLastPitch = 0f
        calibStableSinceMs = 0L
        calibSampleStartMs = 0L
        calibBeginMs = 0L
        synchronized(calibSamples) { calibSamples.clear() }
    }

    /** 服务销毁 */
    fun release() {
        stopSensor()
        releaseWakeLock()
    }

    // ──────────────────────────────────────────────
    //  判决
    // ──────────────────────────────────────────────

    private fun evaluate(pitch: Float) {
        val now = SystemClock.elapsedRealtime()
        // 息屏静默期：只采样、不判决，也**不做隐含零点claim**——
        // 摇头残余动作的 pitch 不可信，把它采成零点会毁掉后续所有判决
        if (now < suppressUntilMs) {
            overSinceMs = 0L
            return
        }
        val offset = offsetOf(service)
        // 未校准（offset=0）时用户可能本来就抬着头：以一个「首帧置零」的隐含基准兜底，
        // 否则一次校准都没做的情况下会持续超阈值连续触发。见 claimImplicitZero。
        val effOffset = claimImplicitZero(offset, pitch)
        val up = upDegreeOf(pitch, effOffset)
        val threshold = angleOf(service)

        if (up >= threshold) {
            if (overSinceMs == 0L) overSinceMs = now
            if (!armed) return
            if (now - overSinceMs < HOLD_MS) return
            armed = false
            overSinceMs = 0L
            lastFireMs = now
            // 日志带上 offset 与零点状态：远程排查「为什么不触发/乱触发」不用再盲猜零点是什么
            Log.i(
                TAG,
                "headup: TRIGGER up=${"%.1f".format(up)}° >= ${threshold}° " +
                    "(offset=${"%.1f".format(effOffset)}°, zeroSettled=$zeroSettled)",
            )
            fire()
        } else {
            overSinceMs = 0L
            if (armed) return
            // 回落迟滞 + 冷却双闸：先回落够深，且距上次触发足够久，才重新武装
            if (up <= threshold - HYSTERESIS_DEG && now - lastFireMs >= COOLDOWN_MS) {
                armed = true
                Log.i(TAG, "headup: re-armed (up=${"%.1f".format(up)}°)")
            }
        }
    }

    /**
     * 未校准兜底：零点未确立且已取到姿态时，把首帧 pitch 当作隐含零点落盘。
     *
     * 为什么必要：offset 默认 0 表示「设备 Y 轴恰好水平」这个理想姿态，真机上几乎
     * 不可能成立。若不兜底，用户没点过校准就直接开会发现一直触发（或永不触发）。
     * 落盘而非仅在内存：服务重启后隐含零点要延续，否则每次重启都重新取零点，
     * 表现为「重启后灵敏度突然变了」。
     *
     * 用独立布尔 [KeyButtonService.KEY_HEADUP_ZERO_SET] 而非「offset != 0」做判据：
     * 用户校准出的零点恰好是 0.0° 时，哨兵判断会让这次校准被下一次采样覆盖。
     */
    private fun claimImplicitZero(offset: Float, pitch: Float): Float {
        if (zeroSettled) return offset
        if (!hasPose) return offset
        val v = pitch.coerceIn(OFFSET_RANGE)
        // 可佩戴性闸门（2026-10-31 修复）：首帧姿态可能是「未佩戴」——眼镜屏幕朝下放桌上/
        // 塞镜盒时息屏，pitch 被截断到 −80°，旧实现会把它落盘成永久零点，此后抬头永不触发
        // 且无任何报错。|pitch| > 40° 时基本不可能是佩戴姿态：不落盘、不确立，内存里暂用
        // 当前 pitch 当零点（up ≡ 0，绝不会误触发），等姿态回到佩戴区间再真正确立零点。
        if (abs(v) > IMPLICIT_ZERO_PLAUSIBLE_DEG) {
            Log.i(
                TAG,
                "headup: implicit zero deferred (|pitch|=${"%.1f".format(v)}° > " +
                    "$IMPLICIT_ZERO_PLAUSIBLE_DEG°, glasses likely not worn)",
            )
            return pitch
        }
        service.getSharedPreferences(KeyButtonService.PREFS_NAME, 0).edit()
            .putFloat(KeyButtonService.KEY_HEADUP_OFFSET, v)
            .putBoolean(KeyButtonService.KEY_HEADUP_ZERO_SET, true)
            .apply()
        zeroSettled = true
        Log.i(TAG, "headup: implicit zero from first pose = ${"%.1f".format(v)}°")
        return v
    }

    /**
     * 校准（三段式）：**等待姿态稳定 → 采样 [CALIB_MS] → 取均值作零点**。
     *
     * 由手机端下发 `headup_cal` 触发。为什么不点了就采（见 [CalibPhase] 注释）：
     * 用户点按钮时低头看手机，直接采会把"低头姿态"当平视零点。改为等稳定后自动开始，
     * 用户只需点一下、放下手机、自然平视即可。
     *
     * 全程不判决、不触发；超时 [CALIB_TIMEOUT_MS] 未稳定则放弃并高声告警。
     */
    fun calibrate() {
        if (ScreenStateHub.isScreenOn) {
            // 亮屏时传感器没挂，先临时挂上（用户点「校准」时必然是亮屏看着手机）
            Log.i(TAG, "headup: calibrate requested while screen ON — arming sensor for sampling")
            startSensor()
        }
        if (!registered) {
            Log.w(TAG, "headup: calibrate skipped, sensor unavailable")
            return
        }
        cancelCalibration()
        calibBeginMs = SystemClock.elapsedRealtime()
        calibLastPitch = pitchDeg
        calibStableSinceMs = 0L
        calibPhase = CalibPhase.WAITING_STABLE
        Log.i(
            TAG,
            "headup: calibrating — waiting for a steady gaze (put the phone down and look ahead); " +
                "will sample ${CALIB_MS}ms once stable, timeout ${CALIB_TIMEOUT_MS}ms",
        )
    }

    /**
     * 校准采样机（传感器回调线程）。三段推进，全部用 elapsedRealtime 计时。
     *
     * 稳定判据：相邻帧 pitch 变化 < [CALIB_STABLE_DEG] 连续保持 [CALIB_STABLE_HOLD_MS]。
     * 只判帧间差分而不判绝对角度 —— 校准本来就不知道用户平视时的绝对 pitch 是多少。
     */
    private fun handleCalibrationSample(pitch: Float) {
        val now = SystemClock.elapsedRealtime()

        // 超时兜底：用户可能一直没停稳（走动 / 反复调整眼镜）
        if (now - calibBeginMs > CALIB_TIMEOUT_MS) {
            Log.e(
                TAG,
                "headup: calibration TIMEOUT after ${CALIB_TIMEOUT_MS}ms — pose never settled " +
                    "(phase=$calibPhase, last pitch=${"%.1f".format(pitch)}°); keep the head still and retry",
            )
            finishCalibration(failReason = "timeout")
            return
        }

        when (calibPhase) {
            CalibPhase.WAITING_STABLE -> {
                val moved = kotlin.math.abs(pitch - calibLastPitch)
                calibLastPitch = pitch
                if (moved < CALIB_STABLE_DEG) {
                    if (calibStableSinceMs == 0L) calibStableSinceMs = now
                    if (now - calibStableSinceMs >= CALIB_STABLE_HOLD_MS) {
                        calibPhase = CalibPhase.SAMPLING
                        calibSampleStartMs = now
                        synchronized(calibSamples) { calibSamples.clear() }
                        Log.i(TAG, "headup: pose settled, sampling zero point for ${CALIB_MS}ms")
                    }
                } else {
                    calibStableSinceMs = 0L
                }
            }
            CalibPhase.SAMPLING -> {
                synchronized(calibSamples) {
                    if (calibSamples.size < 64) calibSamples.add(pitch)
                }
                if (now - calibSampleStartMs >= CALIB_MS) {
                    finishCalibration(failReason = null)
                }
            }
            CalibPhase.IDLE -> Unit
        }
    }

    /**
     * 结算校准：成功则落盘零点并 [resetState]（用户刚平视，armed=true 合理且不会误触）；
     * 失败只告警，**不动已有点零**（宁可保留旧零点，也不要写进一个坏值）。
     */
    private fun finishCalibration(failReason: String?) {
        val (avg, n) = synchronized(calibSamples) {
            if (calibSamples.isEmpty()) 0f to 0
            else calibSamples.average().toFloat() to calibSamples.size
        }
        cancelCalibration()
        if (failReason != null || n == 0) {
            Log.e(
                TAG,
                "headup: calibration FAILED (${failReason ?: "no samples"}, n=$n) — previous zero kept " +
                    "(offset=${"%.1f".format(offsetOf(service))}°)",
            )
        } else {
            val v = avg.coerceIn(OFFSET_RANGE)
            service.getSharedPreferences(KeyButtonService.PREFS_NAME, 0).edit()
                .putFloat(KeyButtonService.KEY_HEADUP_OFFSET, v)
                .putBoolean(KeyButtonService.KEY_HEADUP_ZERO_SET, true)
                .apply()
            zeroSettled = true
            resetState()
            Log.i(
                TAG,
                "headup: calibrated zero = ${"%.1f".format(v)}° (n=$n) — " +
                    "trigger when up >= ${"%.0f".format(angleOf(service))}°",
            )
        }
        // 校准收尾：传感器常开后无需按屏幕态反注册（2026-11-01 设计变更），
        // 校准前临时挂上的传感器就让它继续挂着（applyConfig 幂等，无害）
    }

    // ──────────────────────────────────────────────
    //  动作
    // ──────────────────────────────────────────────

    private fun fire() {
        val action = actionOf(service)
        wakeScreen()
        when (action) {
            ACTION_ASSISTANT -> launchAssistant()
            ACTION_APP -> launchApp(targetPkgOf(service))
            else -> Unit // ACTION_WAKE：只点亮，不跳页
        }
    }

    /**
     * 点亮屏幕。
     * 只用 ACQUIRE_CAUSES_WAKEUP 的 WakeLock，不启动本应用任何 Activity ——
     * 沿用 KeyRouteCoordinator.wakeScreenForQuiz 的既有结论：本应用不能持有常驻可见
     * Activity，后台 startActivity 本应用页面还会被 AssistServer 判为 third_app 场景强杀。
     */
    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            val pm = service.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isInteractive) {
                Log.i(TAG, "headup: screen already on, skip wake lock")
                return
            }
            val lock = wakeLock ?: pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "RokidLink::HeadUpWake",
            ).apply { setReferenceCounted(false) }
            wakeLock = lock
            lock.acquire(WAKE_LOCK_MS)
            Log.i(TAG, "headup: screen wake requested (${WAKE_LOCK_MS}ms)")
        } catch (e: Exception) {
            Log.w(TAG, "headup: wakeScreen failed: ${e.message}")
        }
    }

    /**
     * 打开官方 AI 助手对话界面。
     *
     * ⚠️ 两次踩坑都要记住：
     * ① **不能用 startActivity 打开 `SpriteMainActivity`** —— 那是 launcher 默认入口（桌面），
     *    `cmd package resolve-activity --brief` 实证 isDefault=true。2026-10-28 真机实测
     *    日志打「assistant launched」但用户看不到任何变化，因为只是把桌面拉回前台。
     * ② **也不能在本机发 `Ai` 频道 `KeyDown_Client`** —— 出站帧进不了官方分发器
     *    （同一项目内已有真机教训，见 `AiTakeoverCoordinator` 注释）。
     *
     * 正确路径：推 RFCOMM 标记上行，手机端下发入站 `KeyDown_Client` 自开 `ai_assist` 场景。
     * 见 [KeyButtonService.requestOpenAiAssistant]。
     */
    private fun launchAssistant() {
        service.requestOpenAiAssistant()
    }

    /** 打开指定已安装应用（优先系统 launch intent，回退显式 activity 由系统解析） */
    private fun launchApp(pkg: String) {
        if (pkg.isBlank()) {
            Log.w(TAG, "headup: action=app but target package empty — only woke screen")
            return
        }
        core.mainHandler.post {
            runCatching {
                val launch = service.packageManager.getLaunchIntentForPackage(pkg)
                if (launch == null) {
                    Log.w(TAG, "headup: no launch intent for $pkg (not installed on glasses?)")
                    return@post
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                service.startActivity(launch)
                Log.i(TAG, "headup: app launched ($pkg)")
            }.onFailure {
                Log.e(TAG, "headup: launch $pkg failed: ${it::class.simpleName}: ${it.message}")
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    /** 当前抬头角（调试/自检用；无姿态时返回 null） */
    fun currentUpDegree(): Float? =
        if (!hasPose) null else upDegreeOf(pitchDeg, offsetOf(service))
}
