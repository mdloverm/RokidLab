package com.rokidlab.phone.imu

import java.util.Locale

/**
 * AIUI 页面订阅用的手机 IMU **数值帧包**（零 Android 依赖，可在 JVM 单测里真跑）。
 *
 * 设计判据：**跨端只推数值帧，不推语义结论**。走路 / 摇一摇 / 挥剑的识别全部留在
 * AIUI 页面里做，否则每加一个玩法都要回来改原生。`get_phone_motion*` 那套
 * [PhoneImuFormatter] 是「一句人话给模型看」的口径，不能拿来当数据流。
 *
 * 体积：本版 ≤5Hz、每包 1 帧（最新值抽样），约 200B / 包 ≈ 1KB/s，
 * 复用现成的 `rokidlab_aiui_host` msg 通道即可，不必新增下行 topic。
 * ⚠️ 每包 1 帧不是完整波形：适合走路步频、静止/晃动这类低频判定，
 * 不适合快速挥击的峰值检测（那要 20Hz 帧流，见 README 的后续路线）。
 *
 * 序列化手写而不用 org.json：这一层要能在纯 JVM 单测里断言字节内容，
 * 不依赖 Android framework 的 stub。数值统一钳掉 NaN/Inf，
 * 避免个别 ROM 传感器异常值把整包 JSON 变成页面 realm 里的解析失败。
 */
data class PhoneMotionPacket(
    val seq: Long,
    val ts: Long,
    val rateHz: Int,
    val caps: PhoneImuCapabilities,
    val frames: List<PhoneImuFrame>,
) {
    fun toJson(): String = buildString {
        append("{\"type\":\"").append(TYPE).append('"')
        append(",\"seq\":").append(seq)
        append(",\"ts\":").append(ts)
        append(",\"rateHz\":").append(rateHz)
        append(",\"caps\":{\"accelerometer\":").append(caps.accelerometer)
        append(",\"gyroscope\":").append(caps.gyroscope)
        append(",\"rotationVector\":").append(caps.rotationVector)
        append("},\"frames\":[")
        frames.forEachIndexed { idx, f ->
            if (idx > 0) append(',')
            append("{\"t\":").append(f.t)
            append(",\"ax\":").append(num(f.ax))
            append(",\"ay\":").append(num(f.ay))
            append(",\"az\":").append(num(f.az))
            append(",\"hasGyro\":").append(f.hasGyro)
            if (f.hasGyro) {
                append(",\"gx\":").append(num(f.gx))
                append(",\"gy\":").append(num(f.gy))
                append(",\"gz\":").append(num(f.gz))
            }
            append(",\"hasRotation\":").append(f.hasRotation)
            if (f.hasRotation) {
                append(",\"qw\":").append(num(f.qw))
                append(",\"qx\":").append(num(f.qx))
                append(",\"qy\":").append(num(f.qy))
                append(",\"qz\":").append(num(f.qz))
            }
            append('}')
        }
        append("]}")
    }

    companion object {
        /** 自定义 type：lab-page-bridge.js 只消费 `toolResult`，其余放行给页面 onMessage */
        const val TYPE = "phoneMotion"
    }
}

/** 传感器异常值（NaN / Inf）一律归零，页面据此判定，绝不把非法数字塞进 JSON。 */
private fun num(v: Float): String =
    if (v.isNaN() || v.isInfinite()) "0.000" else String.format(Locale.US, "%.3f", v)

/**
 * `control_phone_motion` 的解析结果。
 *
 * ⚠️ [error] 非 null 时必须**原样返回给页面**，绝不允许 else 兜底成「订阅成功」——
 * `control_music` 那次就是 else 吞掉非法 action，模型/页面以为动作已生效。
 * 解析放纯数据层是为了让这条断言能在 JVM 单测里真跑（工具层需要 Android Context）。
 */
data class PhoneMotionRequest(
    val action: String,
    val owner: String,
    val rateHz: Int,
    val error: String? = null,
)

object PhoneMotionRequestParser {
    private val ownerPattern = Regex("[A-Za-z0-9_-]{1,32}")

    fun parse(actionRaw: String?, ownerRaw: String?, rateHzRaw: Int): PhoneMotionRequest {
        val action = actionRaw?.trim()?.lowercase().orEmpty()
        if (action.isEmpty()) {
            return PhoneMotionRequest(action, "", rateHzRaw, "参数错误：action 必填，取值 start / stop / status。")
        }
        val owner = ownerRaw?.takeIf { it.isNotBlank() } ?: PhoneMotionControl.DEFAULT_OWNER
        if (!ownerPattern.matches(owner)) {
            return PhoneMotionRequest(
                action, owner, rateHzRaw,
                "参数错误：owner 只能用字母/数字/下划线/连字符，长度 1~32。",
            )
        }
        if (action !in setOf("start", "stop", "status")) {
            return PhoneMotionRequest(
                action, owner, rateHzRaw,
                "参数错误：未知 action=$action，只支持 start / stop / status。",
            )
        }
        // 只在 start 校验频率：stop / status 带什么 rateHz 都无意义，不该因此报错
        if (action == "start" &&
            rateHzRaw !in PhoneMotionControl.MIN_RATE_HZ..PhoneMotionControl.MAX_RATE_HZ
        ) {
            return PhoneMotionRequest(
                action, owner, rateHzRaw,
                "参数错误：rateHz 只支持 1~20（默认 5Hz；实时波形 / 快速动作请用 20Hz）。",
            )
        }
        return PhoneMotionRequest(action, owner, rateHzRaw)
    }
}

/**
 * 订阅状态机（纯 Kotlin，无 Android / 无线程）。
 *
 * 三个必须守住的约束：
 *  1. **引用计数 + 租约**：多页面订阅互不干扰；页面崩溃 / 忘了在 onHide 退订时，
 *     [LEASE_MS] 到期自动失效，不会留下一个永久常驻的 50Hz 采样。
 *  2. **节流按真实墙钟**：不用帧数反推时间（手机端 sensorhub 批处理会打乱间隔）。
 *  3. **能力如实**：caps 由 Hub 逐项探测后传入，缺陀螺 / 旋转向量就是 false，
 *     页面不得把占位零值当读数。
 *
 * 判据⑮：长会话要有进度出口 —— [counters] 暴露「收到帧 / 发出包 / 丢弃包」，
 * 供 status 文本与两端对账，避免「看起来在跑、其实一包没发」。
 */
class PhoneMotionControl(
    private val leaseMs: Long = LEASE_MS,
) {
    companion object {
        const val MIN_RATE_HZ = 1
        const val MAX_RATE_HZ = 20
        /** 未显式指定 rateHz 时用旧默认：步频 / 静止类页面不需要 20Hz 的跨端流量 */
        const val DEFAULT_RATE_HZ = 5
        const val LEASE_MS = 60_000L
        const val DEFAULT_OWNER = "page"
    }

    data class State(
        val active: Boolean,
        val rateHz: Int,
        val owners: Int,
        /** true = 本次 start 是首个订阅者（调用方据此真注册 / 真注销） */
        val first: Boolean,
    )

    /** 计数快照：收到帧数 / 发出包数 / 无可投递端而丢弃的包数 */
    data class Counters(val framesIn: Long, val packetsOut: Long, val packetsDropped: Long)

    private val subscribers = LinkedHashMap<String, Long>()
    private var latest: PhoneImuFrame? = null
    private var seq = 0L
    private var lastFlushMs: Long? = null
    private var rateHz = DEFAULT_RATE_HZ
    private var framesIn = 0L
    private var packetsOut = 0L
    private var packetsDropped = 0L

    fun start(owner: String, requestedRateHz: Int, nowMs: Long): State {
        expireLocked(nowMs)
        val first = subscribers.isEmpty()
        val req = requestedRateHz.coerceIn(MIN_RATE_HZ, MAX_RATE_HZ)
        // 多订阅者取最高频，保证谁都不被悄悄降频；上限仍钉在 MAX_RATE_HZ。
        rateHz = if (first) req else maxOf(rateHz, req)
        subscribers[owner] = nowMs + leaseMs
        return State(true, rateHz, subscribers.size, first)
    }

    fun stop(owner: String, nowMs: Long): State {
        expireLocked(nowMs)
        subscribers.remove(owner)
        if (subscribers.isEmpty()) {
            latest = null
            lastFlushMs = null
        }
        return State(subscribers.isNotEmpty(), rateHz, subscribers.size, false)
    }

    fun onFrame(frame: PhoneImuFrame) {
        framesIn++
        // 每包只带最新一帧：5Hz 抽样，不缓存整段波形（见文件头注释）。
        latest = frame
    }

    /**
     * 到点产出一包；未到点 / 无订阅者 / 无新帧都返回 null。
     * 调用方每 [periodMs] 触发一次即可，不需要关心采样线程频率。
     */
    fun flush(nowMs: Long, caps: PhoneImuCapabilities): PhoneMotionPacket? {
        expireLocked(nowMs)
        if (subscribers.isEmpty()) {
            latest = null
            return null
        }
        val period = 1000L / rateHz
        val last = lastFlushMs
        if (last != null && nowMs - last < period) return null
        val frame = latest ?: return null
        latest = null
        lastFlushMs = nowMs
        seq++
        packetsOut++
        return PhoneMotionPacket(seq, nowMs, rateHz, caps, listOf(frame))
    }

    fun isActive(nowMs: Long): Boolean {
        expireLocked(nowMs)
        return subscribers.isNotEmpty()
    }

    fun state(nowMs: Long): State {
        expireLocked(nowMs)
        return State(subscribers.isNotEmpty(), rateHz, subscribers.size, false)
    }

    fun periodMs(): Long = 1000L / rateHz

    fun noteDropped() {
        packetsDropped++
    }

    fun counters(): Counters = Counters(framesIn, packetsOut, packetsDropped)

    private fun expireLocked(nowMs: Long) {
        val it = subscribers.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value <= nowMs) it.remove()
        }
        if (subscribers.isEmpty()) {
            latest = null
            lastFlushMs = null
        }
    }
}
