package com.rokidlab.phone.imu

import java.util.Locale
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 手机 IMU 的纯数据层（零 Android 依赖）。
 *
 * 为什么要单独一层：`SensorManager` 是 Android 框架类，JVM 单测里方法全是 not-mocked 桩，
 * 把缓冲 / 裁剪 / 格式化跟它写在一起，等于「能力探测降级」这类最该被测的逻辑永远测不到。
 * 这里只放数据形状与确定性计算，Android 注册那层在 [PhoneImuHub]。
 *
 * 与眼镜侧 `MotionBuffer` 的区别（别照抄那边的假设）：
 *  - 眼镜端是固定固件 20Hz、500ms 批量上行，所以那边可以写死「step=4 约等于 5Hz」；
 *  - 手机端受省电模式 / sensorhub 批处理 / 多传感器频率差异影响，**采样间隔不固定**，
 *    一切时间口径必须来自 [PhoneImuFrame.t] 的真实差值，不允许按点数反推秒数。
 */
data class PhoneImuFrame(
    /** 墙钟毫秒（由事件 timestamp 换算；换算不可信时退回 System.currentTimeMillis） */
    val t: Long,
    /** 原始事件时间戳（ns），保留用于排障时核对换算是否失真 */
    val sensorTsNs: Long,
    val ax: Float, val ay: Float, val az: Float,
    val gx: Float, val gy: Float, val gz: Float,
    /** 陀螺仪是否真的出过数据；false 时 gx/gy/gz 是占位零值，不得当作读数 */
    val hasGyro: Boolean,
    /** 四元数 (w,x,y,z) */
    val qw: Float, val qx: Float, val qy: Float, val qz: Float,
    /** 旋转向量是否真的出过数据；false 时四元数是单位占位，不得当作姿态 */
    val hasRotation: Boolean,
) {
    val accelMagnitude: Float get() = sqrt(ax * ax + ay * ay + az * az)
    val gyroMagnitude: Float get() = sqrt(gx * gx + gy * gy + gz * gz)
}

/**
 * 本机传感器能力探测结果。
 *
 * AOSP 不要求厂商提供任何特定传感器（见 Sensors Overview「Verify sensors before you use them」）：
 * 加速度计近乎全有，陀螺仪在入门机可能缺，`TYPE_ROTATION_VECTOR` 是融合虚拟传感器，
 * 依赖陀螺 + 磁力计 + 厂商 sensorhub，中低端与部分联发科平台会直接返回 null。
 * 所以能力必须逐项探测、逐项降级，缺项时如实回报而不是编造数值。
 */
data class PhoneImuCapabilities(
    val accelerometer: Boolean = false,
    val gyroscope: Boolean = false,
    val rotationVector: Boolean = false,
) {
    val hasAny: Boolean get() = accelerometer || gyroscope || rotationVector

    fun describe(): String = buildString {
        append("加速度计=").append(if (accelerometer) "有" else "无")
        append("、陀螺仪=").append(if (gyroscope) "有" else "无")
        append("、旋转向量=").append(if (rotationVector) "有" else "无")
    }
}

/**
 * 时间窗环形缓冲（与眼镜侧 MotionBuffer 同构，但按真实墙钟裁剪）。
 *
 * 线程安全：写入来自传感器回调线程（主线程 Handler 投递），读取来自 ai-turn-worker /
 * 主动式自检线程，统一锁保护。
 *
 * ⚠️ 容量按「3 个传感器 × 50Hz ≈ 150Hz」估算并留到 200Hz 余量：Hub 对每个传感器的
 * **每次回调**都 append 一帧（不是按采样时刻合成一帧），按 100Hz 估的 6000 帧会在
 * 约 40s 就把 60s 窗口的前 20s 裁掉，让 `get_phone_motion_history(60)` 少报三分之一。
 */
class PhoneImuBuffer(
    private val windowMs: Long = WINDOW_MS,
    private val maxFrames: Int = MAX_FRAMES,
) {
    companion object {
        const val WINDOW_MS = 60_000L
        const val MAX_FRAMES = 12_000
        /** 工具历史序列最多输出点数（按真实时间戳降采样，不是按固定 Hz 假设） */
        const val MAX_SERIES_POINTS = 60
    }

    private val lock = Any()
    private val frames = ArrayDeque<PhoneImuFrame>()

    /**
     * 追加一帧；倒序帧会被拒绝（多传感器回调交错时可能发生），保证时间升序不变式。
     * @return true = 已写入
     */
    fun append(frame: PhoneImuFrame, nowMs: Long = frame.t): Boolean {
        synchronized(lock) {
            val last = frames.lastOrNull()
            if (last != null && frame.t < last.t) return false
            frames.addLast(frame)
            while (frames.isNotEmpty() &&
                (nowMs - frames.first().t > windowMs || frames.size > maxFrames)
            ) {
                frames.removeFirst()
            }
        }
        return true
    }

    fun clear() = synchronized(lock) { frames.clear() }

    fun latest(): PhoneImuFrame? = synchronized(lock) { frames.lastOrNull() }

    fun size(): Int = synchronized(lock) { frames.size }

    fun newestAgeMs(nowMs: Long): Long {
        val l = latest() ?: return Long.MAX_VALUE
        return nowMs - l.t
    }

    fun recent(windowMs: Long, nowMs: Long): List<PhoneImuFrame> = synchronized(lock) {
        frames.filter { nowMs - it.t <= windowMs }
    }

    /** 兼容主动式 `ProactiveGatePolicy.isMoving` 的 List&lt;Float&gt; 口径（|a| 幅值序列） */
    fun accelMagnitudes(windowMs: Long, nowMs: Long): List<Float> =
        recent(windowMs, nowMs).map { it.accelMagnitude }
}

/** 四元数转 ZYX 欧拉角（度）：[pitch, yaw, roll]，坐标系为设备传感器系。 */
fun eulerDeg(qw: Float, qx: Float, qy: Float, qz: Float): FloatArray {
    val pitch = asin((-2.0 * (qx * qz - qw * qy)).coerceIn(-1.0, 1.0))
    val yaw = atan2(2.0 * (qw * qz + qx * qy), 1.0 - 2.0 * (qy * qy + qz * qz))
    val roll = atan2(2.0 * (qw * qx + qy * qz), 1.0 - 2.0 * (qx * qx + qy * qy))
    return floatArrayOf(Math.toDegrees(pitch).toFloat(), Math.toDegrees(yaw).toFloat(), Math.toDegrees(roll).toFloat())
}

/**
 * 给模型看的文本（确定性格式化）。
 *
 * 口径与 `get_head_pose` / `get_motion_history` 一致：缺数据、缺能力、样本不足一律如实说明，
 * 明确要求模型不要编造角度或动作判定。这里是**数据面**格式化，
 * 不是 UI 文案；UI 要展示过程请走 AgentStep，别改这里的字符串。
 */
object PhoneImuFormatter {

    fun unavailable(caps: PhoneImuCapabilities, reason: String): String = buildString {
        append("手机 IMU 数据不可用（")
        append(reason)
        append("）。本机传感器能力：")
        append(caps.describe())
        append("。请如实告知用户暂时读不到手机姿态，绝对不要编造角度或动作数值。")
    }

    fun snapshot(caps: PhoneImuCapabilities, frame: PhoneImuFrame, nowMs: Long): String = buildString {
        val age = nowMs - frame.t
        append("手机姿态（数据延迟 ").append(age).append("ms，来自手机 IMU）：\n")
        append("本机能力：").append(caps.describe()).append('\n')
        append(String.format(Locale.US, "加速度(m/s²) ax=%.2f ay=%.2f az=%.2f |a|=%.2f%n",
            frame.ax, frame.ay, frame.az, frame.accelMagnitude))
        if (frame.hasGyro) {
            append(String.format(Locale.US, "角速度(rad/s) gx=%.3f gy=%.3f gz=%.3f%n",
                frame.gx, frame.gy, frame.gz))
        } else {
            append("角速度：本机无陀螺仪或暂无数据，不要编造\n")
        }
        if (frame.hasRotation) {
            val e = eulerDeg(frame.qw, frame.qx, frame.qy, frame.qz)
            append(String.format(Locale.US, "四元数(w,x,y,z)=%.3f,%.3f,%.3f,%.3f%n",
                frame.qw, frame.qx, frame.qy, frame.qz))
            append(String.format(Locale.US, "相对姿态 pitch=%.1f° yaw=%.1f° roll=%.1f°%n",
                e[0], e[1], e[2]))
            append("注意：角度是相对设备自然方向的姿态，不是绝对罗盘朝向；不要当成方位角回答。")
        } else {
            append("姿态角：本机无旋转向量传感器或暂无数据，不要编造角度。")
        }
    }

    fun insufficient(windowSec: Int, count: Int): String =
        "最近 $windowSec 秒内手机 IMU 样本不足（仅 $count 帧，数据流可能刚启动）。" +
            "请如实告知用户稍等片刻再问，不要编造动作判定。"

    fun history(
        caps: PhoneImuCapabilities,
        frames: List<PhoneImuFrame>,
        windowSec: Int,
        nowMs: Long,
        maxPoints: Int = PhoneImuBuffer.MAX_SERIES_POINTS,
    ): String {
        if (frames.isEmpty()) return unavailable(caps, "窗口内无样本")
        // 按真实时间戳等距取样，不假设任何固定采样率
        val step = maxOf(1, frames.size / maxPoints)
        val picked = frames.filterIndexed { idx, _ -> idx % step == 0 }
        val spanMs = frames.last().t - frames.first().t
        // 多传感器交错回调的时间戳被 Hub 钳平，同毫秒多帧会产生大量 0 间隔；
        // 全部取中位数会算出 0ms，误导模型判断采样率。只统计正间隔。
        val medianIntervalMs = if (frames.size < 2) 0L else {
            val gaps = frames.zipWithNext { a, b -> b.t - a.t }
                .filter { it > 0 }
                .sorted()
            if (gaps.isEmpty()) 0L else gaps[gaps.size / 2]
        }
        var gyroPeak = 0f
        var accelPeak = 0f
        for (f in frames) {
            if (f.gyroMagnitude > gyroPeak) gyroPeak = f.gyroMagnitude
            if (f.accelMagnitude > accelPeak) accelPeak = f.accelMagnitude
        }
        val accelSb = StringBuilder()
        val pitchSb = StringBuilder()
        val yawSb = StringBuilder()
        val rollSb = StringBuilder()
        // 🚨 四条序列必须基于**同一批帧**。Hub 的 hasRotation 是实例级标志：
        // 旋转向量首次回调之前的帧为 false，且会整段留在 60s 窗口里（冷启动常态）。
        // 旧实现逗号对四个 sb 无条件追加、角度数值却只在 hasRotation 时 append，
        // 会产出 [,12.3,13.1] 这种前导/连续逗号，且角度点数 != 加速度点数，
        // 模型按「看序列趋势下判断」时会基于错位序列误判动作。
        // 有姿态的采样点才同时产出四条序列；全窗口无姿态时只给加速度序列。
        val angleFrames = picked.filter { it.hasRotation }
        val hasAngle = angleFrames.isNotEmpty()
        val series = if (hasAngle) angleFrames else picked
        for ((idx, f) in series.withIndex()) {
            if (idx > 0) {
                accelSb.append(',')
                if (hasAngle) {
                    pitchSb.append(','); yawSb.append(','); rollSb.append(',')
                }
            }
            accelSb.append(String.format(Locale.US, "%.2f", f.accelMagnitude))
            if (hasAngle) {
                val e = eulerDeg(f.qw, f.qx, f.qy, f.qz)
                pitchSb.append(String.format(Locale.US, "%.1f", e[0]))
                yawSb.append(String.format(Locale.US, "%.1f", e[1]))
                rollSb.append(String.format(Locale.US, "%.1f", e[2]))
            }
        }
        return buildString {
            append("最近 $windowSec 秒手机动作历史（").append(frames.size)
                .append(" 帧，实际跨度 ").append(spanMs).append("ms，取样间隔中位数 ")
                .append(medianIntervalMs).append("ms，序列点 ").append(series.size).append(" 个）：\n")
            append("本机能力：").append(caps.describe()).append('\n')
            append("加速度幅值序列: [").append(accelSb).append("]\n")
            if (hasAngle) {
                append("pitch序列: [").append(pitchSb).append("]\n")
                append("yaw序列: [").append(yawSb).append("]\n")
                append("roll序列: [").append(rollSb).append("]\n")
                append("四条序列一一对应（只取含旋转向量的采样点）。\n")
                append("角度为相对姿态，非绝对罗盘朝向。\n")
            } else {
                append("姿态角序列：本机无旋转向量传感器，只有加速度幅值序列可用。\n")
            }
            append(String.format(Locale.US, "角速度峰值: %.3f rad/s | 加速度峰值: %.2f m/s²", gyroPeak, accelPeak))
            append("\n看序列趋势下判断：往复起伏=连续动作，长期平稳=静止，单次突变=单次动作；")
            append("数据不足时如实告知，不要编造动作判定。")
        }
    }
}
