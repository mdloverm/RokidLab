package com.rokidlab.phone.imu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 手机 IMU 统一数据源（唯一底座）。
 *
 * 定位：这是**给内部功能用的数据 API**，不是 AI 工具。AI 工具 `get_phone_motion*` 只是它的
 * 一层薄壳（见 `ai/tools/PhoneImuToolProvider`）。后期做摇一摇 / 抬手 / 移动判定 / HUD 绑定
 * 时直接 `acquire` 一个 owner 拿 [recentFrames]，不要反过来「调工具再解析字符串」——
 * 工具返回的是给模型看的文本，执行还要过审批 / 限流 / 事件流，语义完全不同。
 *
 * 三条设计判据（都是这个项目真踩过的）：
 *  1. **能力探测必须逐项**：AOSP 不保证任何传感器存在，融合旋转向量尤其常缺。
 *     缺项降级、如实回报，绝不编造角度。
 *  2. **引用计数 + 租约**：多个消费方共存时，一个 release 不能把别人的流停掉；
 *     工具走 60s 租约，避免「问了一句就永久常驻采样」。
 *  3. **屏幕态门控**：息屏注销监听（保住 owners），亮屏恢复。手机端省电审计
 *     `docs/power-saving-design.md` 已记过 `SENSOR_DELAY_GAME` 无屏幕判断的功耗问题。
 *
 * Android 框架全部收在 [SensorHost] 后面，状态机本身可注入 fake，
 * 这样「冷启动 → 真注册 → 真注销」能在 JVM 单测里被断言（判据⑫：
 * 组件自身单测全绿不等于被调用链真的启动了）。
 */
object PhoneImuHub {
    private const val TAG = "PhoneImuHub"

    /** 主动式兜底采样（关怀提醒 / 走走拍拍共用，由 MobileMotionTracker 委托） */
    const val OWNER_PROACTIVE = "proactive"
    /** 工具查询租约 */
    const val OWNER_TOOL_LEASE = "tool-lease"
    /**
     * AIUI 页面订阅的数值帧流。
     * 这个 owner 需要**息屏豁免**：戴眼镜看页面时手机大概率在口袋里息屏，
     * 沿用默认门控会让「眼镜页用手机 IMU」整条链拿不到数据。
     */
    const val OWNER_PAGE_STREAM = "page-motion-stream"
    /** 工具租约时长：覆盖 [PhoneImuBuffer.WINDOW_MS] 的完整历史窗口 */
    const val TOOL_LEASE_MS = PhoneImuBuffer.WINDOW_MS

    private const val STALE_MS = 5_000L
    private const val REARM_WAIT_MS = 2_000L
    private const val POLL_MS = 100L
    /** 50Hz：远低于 targetSdk 34 的 200Hz 限流线，不需要 HIGH_SAMPLING_RATE_SENSORS */
    private const val SAMPLE_PERIOD_US = 20_000
    private const val WARN_THROTTLE_MS = 30_000L

    /**
     * 传感器宿主接缝。生产实现是 [AndroidSensorHost]；单测注入 fake 以验证注册/注销链。
     * 回调里的 Int 是归一化后的传感器类型（GAME_ROTATION_VECTOR 会被折成 ROTATION_VECTOR）。
     */
    internal interface SensorHost {
        fun capabilities(): PhoneImuCapabilities
        fun isInteractive(): Boolean
        fun start(sink: (Int, FloatArray, Long) -> Unit): Boolean
        fun stop()
        /** 事件纳秒时间戳换算成墙钟毫秒；不可信时退回当前时间（少数 ROM 基准不同） */
        fun wallMsFrom(sensorTsNs: Long): Long
        fun setScreenCallback(cb: (Boolean) -> Unit)
    }

    /** 租约到期调度接缝（默认 daemon 线程池；单测注入可控 fake） */
    internal interface LeaseScheduler {
        fun schedule(delayMs: Long, task: () -> Unit)
    }

    private val defaultScheduler = object : LeaseScheduler {
        private val pool = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "phone-imu-lease").apply { isDaemon = true }
        }

        override fun schedule(delayMs: Long, task: () -> Unit) {
            pool.schedule(
                { runCatching(task).onFailure { Log.w(TAG, "lease expiry failed: ${it.message}") } },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private val lock = Any()
    private val buffer = PhoneImuBuffer()

    /** owner -> 到期墙钟毫秒；0 = 常驻，需显式 release */
    private val owners = LinkedHashMap<String, Long>()
    private var host: SensorHost? = null
    private var leaseScheduler: LeaseScheduler = defaultScheduler
    private var caps = PhoneImuCapabilities()
    private var listening = false
    private var screenOn = true
    private var lastAccel = FloatArray(3)
    private var lastGyro = FloatArray(3)
    /** (w,x,y,z)，单位四元数占位 */
    private var lastQuat = floatArrayOf(1f, 0f, 0f, 0f)
    private var hasAccel = false
    private var hasGyro = false
    private var hasRotation = false
    private var lastWarnReason = ""
    private var lastWarnAtMs = 0L

    /**
     * 逐帧订阅者（AIUI 页面推流器用）。单个 sink 足够：多消费方由 owner 引用计数负责，
     * 订阅者自己再做分发。回调必须**锁外**执行且异常隔离，否则一个慢消费者会拖垮采样。
     */
    @Volatile
    private var frameSink: ((PhoneImuFrame) -> Unit)? = null

    /** 允许息屏继续采样的 owner 白名单。默认空 ⇒ 保持原有省电语义不变。 */
    private val screenOffExempt = mutableSetOf<String>()

    // ═══════════════════ 公开 API（生产消费方）═══════════════════

    /**
     * 登记一个消费者并开始采样（幂等）。
     * @param leaseMs 0 = 常驻（须 [stop] 释放）；>0 = 租约，到期自动失效
     */
    fun ensureStarted(
        context: Context,
        owner: String = OWNER_PROACTIVE,
        leaseMs: Long = 0L,
        allowScreenOff: Boolean = false,
    ): String? {
        val h = hostFor(context)
        return acquire(h, owner, leaseMs, System.currentTimeMillis(), allowScreenOff)
            ?.also { warnThrottled(it) }
    }

    /** 释放一个消费者；owner 全空时真正注销监听 */
    fun stop(owner: String = OWNER_PROACTIVE) {
        release(owner, System.currentTimeMillis())
    }

    /**
     * 工具查询前的「确保有新鲜数据」：已有活流就直接续租约，否则开流等首批数据。
     * @return null = 数据可用；非 null = 给模型的失败说明
     */
    fun ensureFresh(context: Context, timeoutMs: Long = REARM_WAIT_MS): String? {
        val h = hostFor(context)
        val now = System.currentTimeMillis()
        val fresh = synchronized(lock) {
            expireLeasesLocked(now)
            if (listening && buffer.newestAgeMs(now) <= STALE_MS) {
                owners[OWNER_TOOL_LEASE] = now + TOOL_LEASE_MS
                true
            } else {
                false
            }
        }
        if (fresh) {
            scheduleExpiry(TOOL_LEASE_MS)
            return null
        }
        acquire(h, OWNER_TOOL_LEASE, TOOL_LEASE_MS, now)?.let { return it }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (buffer.newestAgeMs(System.currentTimeMillis()) <= STALE_MS) return null
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return "手机 IMU 在 ${timeoutMs}ms 内没有产出数据（可能处于息屏、省电限制或传感器不可用）"
    }

    /**
     * 注册 / 注销逐帧订阅者。传 null 即退订。
     *
     * 这是「页面侧可编程」框架的原生接缝：Hub 只推数值帧，识别算法留在 AIUI 页面里，
     * 以后加走路 / 摇一摇 / 挥剑不用再改原生。
     */
    fun setFrameSink(sink: ((PhoneImuFrame) -> Unit)?) {
        frameSink = sink
    }

    fun capabilities(): PhoneImuCapabilities = synchronized(lock) { caps }

    fun latestFrame(): PhoneImuFrame? = buffer.latest()

    fun recentFrames(windowMs: Long): List<PhoneImuFrame> =
        buffer.recent(windowMs, System.currentTimeMillis())

    /** 兼容 `ProactiveGatePolicy.isMoving(List<Float>)` 的 |a| 幅值序列 */
    fun accelMagnitudes(windowMs: Long): List<Float> =
        buffer.accelMagnitudes(windowMs, System.currentTimeMillis())

    fun bufferSize(): Int = buffer.size()

    // ═══════════════════ 状态机（可注入，供单测与后期功能复用）═══════════════════

    /** 注入宿主并重置全部状态（测试 / 宿主切换用） */
    internal fun bindHostForTest(newHost: SensorHost?) {
        synchronized(lock) {
            if (listening) {
                runCatching { host?.stop() }.onFailure { Log.w(TAG, "old host stop failed: ${it.message}") }
            }
            host = newHost
            listening = false
            caps = newHost?.capabilities() ?: PhoneImuCapabilities()
            screenOn = newHost?.isInteractive() ?: true
            owners.clear()
            screenOffExempt.clear()
            frameSink = null
            buffer.clear()
            resetDerived()
            newHost?.setScreenCallback { on -> setScreenInteractive(on, System.currentTimeMillis()) }
        }
    }

    internal fun setLeaseSchedulerForTest(scheduler: LeaseScheduler) {
        synchronized(lock) { leaseScheduler = scheduler }
    }

    internal fun isListeningForTest(): Boolean = synchronized(lock) { listening }

    internal fun ownersForTest(): Set<String> = synchronized(lock) { owners.keys.toSet() }

    internal fun screenOffExemptForTest(): Set<String> = synchronized(lock) { screenOffExempt.toSet() }

    internal fun frameSinkForTest(): ((PhoneImuFrame) -> Unit)? = frameSink

    /**
     * 登记消费者。返回 null = 已在监听；非 null = 失败原因（调用方应如实回报，不要静默吞）。
     */
    internal fun acquire(
        h: SensorHost,
        owner: String,
        leaseMs: Long,
        nowMs: Long,
        allowScreenOff: Boolean = false,
    ): String? {
        var err: String? = null
        synchronized(lock) {
            if (host !== h) {
                if (listening) {
                    runCatching { host?.stop() }.onFailure { Log.w(TAG, "host switch stop failed: ${it.message}") }
                }
                listening = false
                host = h
                caps = h.capabilities()
                screenOn = h.isInteractive()
                buffer.clear()
                resetDerived()
                h.setScreenCallback { on -> setScreenInteractive(on, System.currentTimeMillis()) }
            }
            expireLeasesLocked(nowMs)
            if (!caps.hasAny) {
                err = "本机没有可用的运动传感器"
            } else {
                owners[owner] = if (leaseMs > 0L) nowMs + leaseMs else 0L
                // 只在显式要求时加入豁免；清理由 release / 租约到期负责，
                // 避免同 owner 的普通续租把页面订阅的豁免悄悄抹掉。
                if (allowScreenOff) screenOffExempt.add(owner)
                err = syncListeningLocked()
            }
        }
        if (leaseMs > 0L && err == null) scheduleExpiry(leaseMs)
        return err
    }

    internal fun release(owner: String, nowMs: Long) {
        var err: String? = null
        synchronized(lock) {
            owners.remove(owner)
            screenOffExempt.remove(owner)
            expireLeasesLocked(nowMs)
            err = syncListeningLocked()
        }
        err?.let { warnThrottled(it) }
    }

    /** 屏幕亮灭：息屏注销（owners 保留），亮屏按 owners 恢复 */
    internal fun setScreenInteractive(on: Boolean, nowMs: Long) {
        var err: String? = null
        synchronized(lock) {
            expireLeasesLocked(nowMs)
            if (screenOn == on) return
            screenOn = on
            err = syncListeningLocked()
            Log.i(TAG, "screen interactive=$on listening=$listening owners=${owners.keys}")
        }
        err?.let { warnThrottled(it) }
    }

    /** 传感器回调（type 已由 Host 归一化） */
    internal fun onSensorEvent(type: Int, values: FloatArray, sensorTsNs: Long, wallMs: Long) {
        val frame = synchronized(lock) {
            when (type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    lastAccel = floatArrayOf(v(values, 0), v(values, 1), v(values, 2))
                    hasAccel = true
                }
                Sensor.TYPE_GYROSCOPE -> {
                    lastGyro = floatArrayOf(v(values, 0), v(values, 1), v(values, 2))
                    hasGyro = true
                }
                Sensor.TYPE_ROTATION_VECTOR -> {
                    lastQuat = floatArrayOf(v(values, 0), v(values, 1), v(values, 2), v(values, 3))
                    hasRotation = true
                }
                else -> return
            }
            // 多传感器批处理回调可能交错到达；钳到上一帧时刻保持时间升序，
            // sensorTsNs 仍保留原值供排障（不静默改写数据口径）
            val t = maxOf(wallMs, buffer.latest()?.t ?: wallMs)
            PhoneImuFrame(
                t = t,
                sensorTsNs = sensorTsNs,
                ax = lastAccel[0], ay = lastAccel[1], az = lastAccel[2],
                gx = lastGyro[0], gy = lastGyro[1], gz = lastGyro[2],
                hasGyro = hasGyro,
                qw = lastQuat[0], qx = lastQuat[1], qy = lastQuat[2], qz = lastQuat[3],
                hasRotation = hasRotation,
            )
        }
        val accepted = buffer.append(frame, wallMs)
        if (!accepted) {
            warnThrottled("倒序帧已丢弃 ts=$sensorTsNs")
        } else {
            // 帧订阅者在锁外回调：慢消费者 / 异常都不许拖垮采样线程。
            frameSink?.let { sink ->
                runCatching { sink(frame) }
                    .onFailure { warnThrottled("帧订阅回调失败: ${it.javaClass.simpleName}") }
            }
        }
        // 兜底：即便屏幕广播没注册成功，也用 isInteractive 惰性查一次，避免息屏后长期空转
        val interactive = synchronized(lock) { host?.isInteractive() ?: true }
        if (!interactive) setScreenInteractive(false, wallMs)
    }

    /** 租约到期：按当前 expireAt 判断，续租过的不会被早到的定时任务误删 */
    internal fun expireLeases(nowMs: Long) {
        var err: String? = null
        synchronized(lock) {
            expireLeasesLocked(nowMs)
            err = syncListeningLocked()
        }
        err?.let { warnThrottled(it) }
    }

    // ═══════════════════ 内部 ═══════════════════

    private fun v(a: FloatArray, i: Int): Float = a.getOrElse(i) { 0f }

    private fun resetDerived() {
        lastAccel = FloatArray(3)
        lastGyro = FloatArray(3)
        lastQuat = floatArrayOf(1f, 0f, 0f, 0f)
        hasAccel = false
        hasGyro = false
        hasRotation = false
    }

    private fun expireLeasesLocked(nowMs: Long) {
        val it = owners.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value > 0L && e.value <= nowMs) {
                it.remove()
                screenOffExempt.remove(e.key)
            }
        }
    }

    /** 在锁内调用：把「想不想监听」对齐到「实际有没有监听」 */
    private fun syncListeningLocked(): String? {
        // 默认息屏停采样；只有被显式豁免的 owner 仍活跃时才允许息屏继续。
        // 这是按 owner 开的一条例外，不是全局删掉门控 —— 主动式兜底 / 工具租约
        // 仍保持「息屏即停」，否则常驻 50Hz 会把电吃完。
        val exempt = screenOffExempt.any { owners.containsKey(it) }
        val want = owners.isNotEmpty() && (screenOn || exempt)
        if (want == listening) return null
        val h = host ?: return "传感器宿主未初始化"
        return if (want) {
            val ok = h.start { type, values, tsNs ->
                onSensorEvent(type, values, tsNs, h.wallMsFrom(tsNs))
            }
            if (!ok) {
                "传感器注册失败（可能被系统省电策略限制）"
            } else {
                listening = true
                Log.i(TAG, "imu listening started owners=${owners.keys}")
                null
            }
        } else {
            runCatching { h.stop() }.onFailure { Log.w(TAG, "imu stop failed: ${it.message}") }
            listening = false
            Log.i(TAG, "imu listening stopped owners=${owners.keys} screenOn=$screenOn")
            null
        }
    }

    private fun scheduleExpiry(delayMs: Long) {
        val s = synchronized(lock) { leaseScheduler }
        runCatching { s.schedule(delayMs) { expireLeases(System.currentTimeMillis()) } }
            .onFailure { Log.w(TAG, "lease schedule failed: ${it.message}") }
    }

    private fun warnThrottled(reason: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (reason == lastWarnReason && now - lastWarnAtMs < WARN_THROTTLE_MS) return
            lastWarnReason = reason
            lastWarnAtMs = now
        }
        Log.w(TAG, "imu: $reason")
    }

    private fun hostFor(context: Context): SensorHost {
        val h = synchronized(lock) {
            val existing = host
            if (existing != null) {
                existing
            } else {
                val created = AndroidSensorHost(context.applicationContext)
                host = created
                caps = created.capabilities()
                screenOn = created.isInteractive()
                created
            }
        }
        if (h is AndroidSensorHost) {
            h.setScreenCallback { on -> setScreenInteractive(on, System.currentTimeMillis()) }
        }
        return h
    }

    // ═══════════════════ Android 实现 ═══════════════════

    private class AndroidSensorHost(private val ctx: Context) : SensorHost {
        private val sensorManager: SensorManager? =
            ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        private val powerManager: PowerManager? =
            ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        private var listener: SensorEventListener? = null
        private var screenReceiver: BroadcastReceiver? = null
        private var screenCb: ((Boolean) -> Unit)? = null

        override fun capabilities(): PhoneImuCapabilities {
            val sm = sensorManager ?: return PhoneImuCapabilities()
            return PhoneImuCapabilities(
                accelerometer = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null,
                gyroscope = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null,
                rotationVector = pickRotation(sm) != null,
            )
        }

        override fun isInteractive(): Boolean = powerManager?.isInteractive ?: true

        override fun wallMsFrom(sensorTsNs: Long): Long {
            val nowWall = System.currentTimeMillis()
            val deltaMs = (SystemClock.elapsedRealtimeNanos() - sensorTsNs) / 1_000_000L
            val candidate = nowWall - deltaMs
            // 个别 ROM 的 timestamp 基准不是 elapsedRealtime，换算会离谱；退回当前墙钟并保留原值在帧里
            return if (candidate in (nowWall - 5_000L)..(nowWall + 1_000L)) candidate else nowWall
        }

        override fun setScreenCallback(cb: (Boolean) -> Unit) {
            screenCb = cb
        }

        override fun start(sink: (Int, FloatArray, Long) -> Unit): Boolean {
            val sm = sensorManager ?: return false
            if (listener != null) return true
            val sensors = listOfNotNull(
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
                sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE),
                pickRotation(sm),
            )
            if (sensors.isEmpty()) return false
            val l = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val raw = event.values
                    val copy = FloatArray(maxOf(4, raw.size)) { i -> raw.getOrElse(i) { 0f } }
                    val type = if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
                        Sensor.TYPE_ROTATION_VECTOR
                    } else {
                        event.sensor.type
                    }
                    if (type == Sensor.TYPE_ROTATION_VECTOR) {
                        // SensorManager 的旋转向量是 [x,y,z,w(可省)]，转成 Host 约定的 (w,x,y,z)
                        val q = FloatArray(4)
                        SensorManager.getQuaternionFromVector(q, raw)
                        copy[0] = q[0]; copy[1] = q[1]; copy[2] = q[2]; copy[3] = q[3]
                    }
                    sink(type, copy, event.timestamp)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            // 工具线程无 Looper，事件投递必须显式指定主线程 Handler
            val mainHandler = Handler(Looper.getMainLooper())
            var ok = false
            for (s in sensors) {
                val registered = runCatching {
                    sm.registerListener(l, s, SAMPLE_PERIOD_US, mainHandler)
                }.onFailure { Log.w(TAG, "register type=${s.type} failed: ${it.message}") }
                    .getOrDefault(false)
                ok = registered || ok
            }
            if (!ok) return false
            listener = l
            registerScreenReceiver()
            return true
        }

        override fun stop() {
            listener?.let { l ->
                runCatching { sensorManager?.unregisterListener(l) }
                    .onFailure { Log.w(TAG, "unregister failed: ${it.message}") }
            }
            listener = null
            // ⚠️ 屏幕广播**不能**跟着 listener 一起注销：息屏时正是它把亮屏事件送回来
            // 才能恢复采样。这里只停传感器，广播用 applicationContext 常驻到进程结束
            //（registerScreenReceiver 幂等，不会重复注册）。
        }

        /** 缺磁力计时 GAME_ROTATION_VECTOR 仍可给相对姿态（无绝对罗盘朝向） */
        private fun pickRotation(sm: SensorManager): Sensor? =
            sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

        private fun registerScreenReceiver() {
            if (screenReceiver != null) return
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val on = intent?.action == Intent.ACTION_SCREEN_ON
                    screenCb?.invoke(on)
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            // targetSdk 34：API 33+ 必须显式声明导出标志；失败则退化为 onSensorEvent 里的
            // isInteractive 惰性兜底（门控仍生效，只是恢复会晚一帧）
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ctx.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    ctx.registerReceiver(r, filter)
                }
            }.onFailure { Log.w(TAG, "screen receiver register failed: ${it.message}") }
            screenReceiver = r
        }
    }
}
