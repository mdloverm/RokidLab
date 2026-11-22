package com.rokidlab.phone.imu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * 手机 IMU 纯数据层单测（零 Android 依赖，JVM 直接跑）。
 *
 * 重点盯两件容易静默退化的事：
 *  ① 时间口径必须来自真实时间戳，不能照抄眼镜端「20Hz / step=4=5Hz」的固定假设；
 *  ② 能力缺项时文本必须如实说「无」，不能编造角度。
 */
class PhoneImuCoreTest {

    private fun frame(
        t: Long,
        ax: Float = 1f, ay: Float = 2f, az: Float = 3f,
        gyro: FloatArray = FloatArray(3),
        hasGyro: Boolean = false,
        quat: FloatArray = floatArrayOf(1f, 0f, 0f, 0f),
        hasRotation: Boolean = false,
    ) = PhoneImuFrame(
        t = t,
        sensorTsNs = t * 1_000_000L,
        ax = ax, ay = ay, az = az,
        gx = gyro[0], gy = gyro[1], gz = gyro[2], hasGyro = hasGyro,
        qw = quat[0], qx = quat[1], qy = quat[2], qz = quat[3], hasRotation = hasRotation,
    )

    // ── 欧拉角（纯数学，与眼镜侧 ZYX 约定一致）──

    @Test
    fun unitQuaternion_eulerIsZero() {
        val e = eulerDeg(1f, 0f, 0f, 0f)
        assertEquals(0f, e[0], 0.01f)
        assertEquals(0f, e[1], 0.01f)
        assertEquals(0f, e[2], 0.01f)
    }

    @Test
    fun yaw90Quaternion_yawIsNinetyDegrees() {
        val c = 0.7071068f
        val e = eulerDeg(c, 0f, 0f, c)
        assertEquals(0f, e[0], 0.01f)
        assertEquals(90f, e[1], 0.01f)
        assertEquals(0f, e[2], 0.01f)
    }

    // ── 缓冲 ──

    @Test
    fun buffer_trimsByRealTimeWindow() {
        val buf = PhoneImuBuffer(windowMs = 100L, maxFrames = 500)
        for (i in 0..9) buf.append(frame(i * 20L), nowMs = i * 20L)
        assertEquals(6, buf.recent(100L, 180L).size)
        assertEquals(180L, buf.latest()!!.t)
        assertEquals(0L, buf.newestAgeMs(180L))
    }

    @Test
    fun buffer_rejectsOutOfOrderFrames() {
        val buf = PhoneImuBuffer()
        assertTrue(buf.append(frame(200L), 200L))
        assertFalse(buf.append(frame(100L), 100L))
        assertEquals(1, buf.size())
        assertEquals(200L, buf.latest()!!.t)
    }

    /**
     * 行为等价断言：带裁剪的环形实现，结果必须和「朴素 List + filter」逐帧一致。
     * 项目硬规则「凡加优化必配优化结果==未优化结果用例」——这里守住的是裁剪逻辑，
     * 防止为了省内存把窗口边界改错。
     */
    @Test
    fun optimizedAppend_matchesNaiveFilter() {
        val buf = PhoneImuBuffer(windowMs = 1000L, maxFrames = 500)
        val naive = mutableListOf<PhoneImuFrame>()
        for (i in 0 until 200) {
            val f = frame(i * 10L)
            buf.append(f, i * 10L)
            naive.add(f)
        }
        val nowMs = 1990L
        val windowMs = 500L
        assertEquals(naive.filter { nowMs - it.t <= windowMs }, buf.recent(windowMs, nowMs))
    }

    @Test
    fun accelMagnitudes_matchManualSqrt() {
        val buf = PhoneImuBuffer()
        buf.append(frame(0L, ax = 1f, ay = 2f, az = 3f), 0L)
        buf.append(frame(10L, ax = 0f, ay = 0f, az = 9.8f), 10L)
        val mags = buf.accelMagnitudes(1000L, 20L)
        assertEquals(2, mags.size)
        assertEquals(sqrt(14f), mags[0], 0.001f)
        assertEquals(9.8f, mags[1], 0.001f)
    }

    // ── 给模型看的文本 ──

    @Test
    fun snapshot_missingSensors_reportsUnavailableInsteadOfInventingAngles() {
        val caps = PhoneImuCapabilities(accelerometer = true)
        val text = PhoneImuFormatter.snapshot(caps, frame(1000L), 1100L)
        assertTrue(text.contains("加速度计=有、陀螺仪=无、旋转向量=无"))
        assertTrue(text.contains("无陀螺仪"))
        assertTrue(text.contains("不要编造角度"))
        assertFalse(text.contains("pitch="))
    }

    @Test
    fun snapshot_withRotation_isLabeledAsRelativePose() {
        val caps = PhoneImuCapabilities(true, true, true)
        val f = frame(1000L, gyro = floatArrayOf(0.1f, 0f, 0f), hasGyro = true, hasRotation = true)
        val text = PhoneImuFormatter.snapshot(caps, f, 1050L)
        assertTrue(text.contains("数据延迟 50ms"))
        assertTrue(text.contains("pitch="))
        assertTrue(text.contains("不是绝对罗盘朝向"))
    }

    @Test
    fun history_reportsRealTimeSpanWithoutFixedRateAssumption() {
        val caps = PhoneImuCapabilities(true, true, true)
        val frames = listOf(
            frame(0L), frame(7L), frame(30L), frame(31L), frame(900L), frame(901L),
        )
        val text = PhoneImuFormatter.history(caps, frames, 10, 1000L)
        assertTrue(text.contains("6 帧"))
        assertTrue(text.contains("实际跨度 901ms"))
        assertTrue(text.contains("取样间隔中位数 7ms"))
        assertTrue(text.contains("不要编造动作判定"))
        assertFalse(text.contains("5Hz"))
    }

    @Test
    fun history_downsampling_neverExceedsPointBudget() {
        val caps = PhoneImuCapabilities(true, false, false)
        val frames = (0 until 500).map { frame(it * 10L) }
        val text = PhoneImuFormatter.history(caps, frames, 60, 5000L, maxPoints = 20)
        val series = text.substringAfter("加速度幅值序列: [").substringBefore("]")
        assertEquals(20, series.split(",").size)
        assertTrue(text.contains("只有加速度幅值序列可用"))
    }

    @Test
    fun unavailableText_andInsufficientText_bothTellModelNotToInvent() {
        val caps = PhoneImuCapabilities(true, false, false)
        assertTrue(PhoneImuFormatter.unavailable(caps, "息屏").contains("绝对不要编造"))
        assertTrue(PhoneImuFormatter.insufficient(10, 2).contains("不要编造动作判定"))
    }

    /**
     * 冷启动 60s 内的常态：旋转向量首次回调之前的帧 hasRotation=false，之后的为 true，
     * 两类帧会同时留在缓冲里。旧实现逗号无条件追加、角度数值只在 hasRotation 时 append，
     * 产出 `[,0.0,0.0]` 且角度点数 != 加速度点数 —— 修复前这条必红。
     */
    @Test
    fun history_mixedRotationFrames_keepsAllFourSeriesAligned() {
        val caps = PhoneImuCapabilities(true, true, true)
        val frames = listOf(
            frame(0L),
            frame(10L),
            frame(20L, hasRotation = true),
            frame(30L, hasRotation = true),
        )
        val text = PhoneImuFormatter.history(caps, frames, 60, 100L)
        val accel = text.substringAfter("加速度幅值序列: [").substringBefore("]")
        val pitch = text.substringAfter("pitch序列: [").substringBefore("]")
        val yaw = text.substringAfter("yaw序列: [").substringBefore("]")
        assertFalse("角度序列不得有前导逗号", pitch.startsWith(","))
        assertFalse("角度序列不得有连续逗号", pitch.contains(",,") || yaw.contains(",,"))
        assertEquals("四条序列点数必须一致", accel.split(",").size, pitch.split(",").size)
        assertEquals("四条序列点数必须一致", accel.split(",").size, yaw.split(",").size)
        assertTrue(text.contains("四条序列一一对应"))
    }

    /** 时间戳被 Hub 钳平时同毫秒多帧会产生大量 0 间隔，中位数不能被算成 0ms。 */
    @Test
    fun history_flatTimestamps_ignoreZeroGapsWhenComputingMedian() {
        val caps = PhoneImuCapabilities(true, false, false)
        val frames = listOf(
            frame(0L), frame(0L), frame(0L), frame(0L), frame(40L), frame(80L),
        )
        val text = PhoneImuFormatter.history(caps, frames, 60, 100L)
        assertTrue("取样间隔中位数必须取非零间隔，got=$text", text.contains("取样间隔中位数 40ms"))
    }

    /** 容量必须真的覆盖 60s × 三传感器 ≈150Hz，不能按 100Hz 把前 20s 裁掉。 */
    @Test
    fun buffer_defaultCapacity_coversSixtySecondsAtThreeSensors() {
        val buf = PhoneImuBuffer()
        // 60s 内按 150 帧/s 推进（用不同 wallMs 触发时间窗裁剪）
        for (i in 0 until 9_000) buf.append(frame(i * 6L), nowMs = i * 6L)
        assertEquals("60s 窗口内 150Hz 的帧不该被容量裁掉", 9_000, buf.size())
        assertTrue("窗口起点必须仍在 60s 内", buf.recent(60_000L, 54_000L).size >= 8_000)
    }
}
