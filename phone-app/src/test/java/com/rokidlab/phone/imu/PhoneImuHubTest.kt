package com.rokidlab.phone.imu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 手机 IMU Hub 的宿主级单测。
 *
 * 判据⑫：「组件自身单测全绿」不等于「被调用链正确启动」。所以这里不测内部字段，
 * 而是注入 FakeHost 断言 **真 register / 真 unregister / 真收帧**，覆盖从冷启动到
 * 停流的整条链。fallback 把故障伪装成全绿（LabLinkServer 51+39 单测全绿、真机 0 覆盖）
 * 正是这类旁路组件最容易翻车的地方。
 *
 * 传感器类型用字面量（AOSP 常量值），避免 JVM 单测碰 android.hardware.Sensor 的桩类：
 * ACCELEROMETER=1 / GYROSCOPE=4 / ROTATION_VECTOR=11。
 */
class PhoneImuHubTest {

    private companion object {
        const val ACCEL = 1
        const val GYRO = 4
        const val ROTV = 11
    }

    private class FakeHost(
        private val caps: PhoneImuCapabilities = PhoneImuCapabilities(true, true, true),
    ) : PhoneImuHub.SensorHost {
        var startCalls = 0
        var stopCalls = 0
        var interactive = true
        var sink: ((Int, FloatArray, Long) -> Unit)? = null
        var screenCb: ((Boolean) -> Unit)? = null

        override fun capabilities(): PhoneImuCapabilities = caps
        override fun isInteractive(): Boolean = interactive
        override fun start(sink: (Int, FloatArray, Long) -> Unit): Boolean {
            startCalls++
            this.sink = sink
            return true
        }
        override fun stop() {
            stopCalls++
            sink = null
        }
        override fun wallMsFrom(sensorTsNs: Long): Long = sensorTsNs / 1_000_000L
        override fun setScreenCallback(cb: (Boolean) -> Unit) {
            screenCb = cb
        }
    }

    private class FakeScheduler : PhoneImuHub.LeaseScheduler {
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        override fun schedule(delayMs: Long, task: () -> Unit) {
            tasks += delayMs to task
        }
    }

    private lateinit var host: FakeHost
    private lateinit var scheduler: FakeScheduler

    @Before
    fun setUp() {
        host = FakeHost()
        scheduler = FakeScheduler()
        PhoneImuHub.bindHostForTest(null)
        PhoneImuHub.setLeaseSchedulerForTest(scheduler)
        PhoneImuHub.bindHostForTest(host)
    }

    // ── 宿主级：冷启动 → 真注册 → 真注销 ──

    @Test
    fun coldStart_reallyRegisters_andReallyUnregisters() {
        assertFalse("冷启动不该有监听", PhoneImuHub.isListeningForTest())
        assertEquals(0, host.startCalls)

        val err = PhoneImuHub.acquire(host, "alpha", 0L, 1000L)
        assertNull(err)
        assertEquals("acquire 必须真的调用 Host.start", 1, host.startCalls)
        assertTrue(PhoneImuHub.isListeningForTest())
        assertNotNull("start 必须登记回调，否则数据永远进不来", host.sink)
        assertEquals(setOf("alpha"), PhoneImuHub.ownersForTest())

        PhoneImuHub.release("alpha", 1001L)
        assertEquals("最后一个 owner 释放必须真的注销", 1, host.stopCalls)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertNull(host.sink)
    }

    @Test
    fun twoOwners_releasingOneDoesNotStopTheOther() {
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        PhoneImuHub.acquire(host, "b", 0L, 0L)
        assertEquals("幂等：两个 owner 只注册一次", 1, host.startCalls)

        PhoneImuHub.release("a", 1L)
        assertTrue(PhoneImuHub.isListeningForTest())
        assertEquals(0, host.stopCalls)
        assertEquals(setOf("b"), PhoneImuHub.ownersForTest())

        PhoneImuHub.release("b", 2L)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertEquals(1, host.stopCalls)
    }

    // ── 屏幕态门控 ──

    @Test
    fun screenOff_unregisters_andScreenOn_restores() {
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        host.interactive = false
        PhoneImuHub.setScreenInteractive(false, 1L)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertEquals(1, host.stopCalls)
        assertEquals("息屏只停监听，不丢 owner", setOf("a"), PhoneImuHub.ownersForTest())

        host.interactive = true
        PhoneImuHub.setScreenInteractive(true, 2L)
        assertTrue(PhoneImuHub.isListeningForTest())
        assertEquals(2, host.startCalls)
    }

    @Test
    fun screenReceiverMissing_interactiveFallbackStillStops() {
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        host.interactive = false
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), 1_000_000L, 10L)
        assertFalse("广播注册失败时也要靠 isInteractive 兜住息屏空转", PhoneImuHub.isListeningForTest())
    }

    /**
     * 屏幕广播必须活得比传感器 listener 长：`stop()` 曾把广播一起注销，
     * 息屏后收不到亮屏事件，采样永远不恢复。这里钉住「息屏 → 亮屏回调」整条链。
     */
    @Test
    fun screenOff_stillDeliversScreenOnCallback_andRestoresListening() {
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        val cb = requireNotNull(host.screenCb) { "acquire 后必须登记屏幕回调" }

        host.interactive = false
        cb(false)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertEquals(1, host.stopCalls)
        assertNotNull("停流后屏幕回调不能被摘掉", host.screenCb)

        host.interactive = true
        cb(true)
        assertTrue(PhoneImuHub.isListeningForTest())
        assertEquals(2, host.startCalls)
    }

    // ── 租约 ──

    @Test
    fun leaseExpiry_stopsStream_andRenewalSurvivesEarlierExpiryTask() {
        PhoneImuHub.acquire(host, PhoneImuHub.OWNER_TOOL_LEASE, 1000L, 0L)
        PhoneImuHub.acquire(host, PhoneImuHub.OWNER_TOOL_LEASE, 1000L, 500L) // 续期到 1500
        assertEquals(2, scheduler.tasks.size)

        PhoneImuHub.expireLeases(1001L) // 第一个定时任务到点，但已续期
        assertTrue("续租不能被早到的定时任务误删", PhoneImuHub.isListeningForTest())
        assertEquals(0, host.stopCalls)

        PhoneImuHub.expireLeases(1501L)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertEquals(1, host.stopCalls)
    }

    @Test
    fun leaseAndResidentOwner_coexist() {
        PhoneImuHub.acquire(host, "resident", 0L, 0L)
        PhoneImuHub.acquire(host, "lease", 1000L, 0L)
        assertTrue(PhoneImuHub.isListeningForTest())

        PhoneImuHub.expireLeases(1001L) // 租约到期，常驻还在
        assertTrue(PhoneImuHub.isListeningForTest())
        assertEquals(0, host.stopCalls)
        assertEquals(setOf("resident"), PhoneImuHub.ownersForTest())

        PhoneImuHub.release("resident", 1002L)
        assertFalse(PhoneImuHub.isListeningForTest())
    }

    // ── 能力降级（多品牌国产机的核心差异）──

    @Test
    fun noMotionSensors_returnsReasonAndDoesNotRegister() {
        val bare = FakeHost(PhoneImuCapabilities(false, false, false))
        PhoneImuHub.bindHostForTest(bare)
        val err = PhoneImuHub.acquire(bare, "a", 0L, 0L)
        assertNotNull(err)
        assertTrue(err!!.contains("没有可用的运动传感器"))
        assertEquals(0, bare.startCalls)
        assertFalse(PhoneImuHub.isListeningForTest())
    }

    @Test
    fun accelOnlyDevice_producesFramesWithoutInventingAngles() {
        val bare = FakeHost(PhoneImuCapabilities(true, false, false))
        PhoneImuHub.bindHostForTest(bare)
        assertNull(PhoneImuHub.acquire(bare, "a", 0L, 0L))
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(0f, 0f, 9.8f, 0f), 1_000_000L, 10L)

        val f = PhoneImuHub.latestFrame()!!
        assertFalse(f.hasRotation)
        assertFalse(f.hasGyro)
        val text = PhoneImuFormatter.snapshot(PhoneImuHub.capabilities(), f, 20L)
        assertTrue(text.contains("加速度计=有、陀螺仪=无、旋转向量=无"))
        assertFalse("无旋转向量时绝不能输出姿态角", text.contains("pitch="))
    }

    // ── 数据面 ──

    @Test
    fun sensorEvents_buildFramesWithLatestSnapshots() {
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        PhoneImuHub.onSensorEvent(GYRO, floatArrayOf(0.1f, 0.2f, 0.3f, 0f), 1_000_000L, 10L)
        PhoneImuHub.onSensorEvent(ROTV, floatArrayOf(1f, 0f, 0f, 0f, 0f), 2_000_000L, 20L)
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), 3_000_000L, 30L)

        assertEquals(3, PhoneImuHub.bufferSize())
        val f = PhoneImuHub.latestFrame()!!
        assertEquals(1f, f.ax, 0.001f)
        assertEquals(3f, f.az, 0.001f)
        assertTrue(f.hasGyro)
        assertEquals(0.1f, f.gx, 0.001f)
        assertTrue(f.hasRotation)
        assertEquals(1f, f.qw, 0.001f)
    }

    @Test
    fun formatter_endToEndThroughHub_reportsRealAge() {
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), 1_000_000L, 10L)
        val text = PhoneImuFormatter.snapshot(
            PhoneImuHub.capabilities(), PhoneImuHub.latestFrame()!!, 20L,
        )
        assertTrue(text.contains("数据延迟 10ms"))
        assertTrue(text.contains("来自手机 IMU"))
    }

    // ── 逐帧订阅（AIUI 页面推流器的原生接缝）──

    @Test
    fun frameSink_receivesEveryAcceptedFrame_withRealTimestamp() {
        val seen = mutableListOf<PhoneImuFrame>()
        PhoneImuHub.setFrameSink { f -> seen += f }
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), 1_000_000L, 10L)
        PhoneImuHub.onSensorEvent(GYRO, floatArrayOf(0.1f, 0.2f, 0.3f, 0f), 2_000_000L, 20L)

        assertEquals(2, seen.size)
        assertEquals(10L, seen[0].t)
        assertEquals(20L, seen[1].t)
        assertTrue(seen[1].hasGyro)
        assertEquals("订阅者不能改变缓冲写入", 2, PhoneImuHub.bufferSize())
    }

    @Test
    fun frameSink_throwingConsumer_isIsolatedFromSampling() {
        PhoneImuHub.setFrameSink { throw RuntimeException("boom") }
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), 1_000_000L, 10L)
        assertEquals("消费者异常不能吞掉这一帧", 1, PhoneImuHub.bufferSize())
        assertTrue(PhoneImuHub.isListeningForTest())
    }

    @Test
    fun setFrameSinkNull_reallyUnsubscribes() {
        val seen = mutableListOf<PhoneImuFrame>()
        PhoneImuHub.setFrameSink { f -> seen += f }
        PhoneImuHub.acquire(host, "a", 0L, 0L)
        PhoneImuHub.setFrameSink(null)
        PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), 1_000_000L, 10L)
        assertTrue(seen.isEmpty())
        assertEquals(1, PhoneImuHub.bufferSize())
    }

    // ── 息屏豁免（只给页面订阅 owner，不能外溢）──

    @Test
    fun screenOffExempt_keepsListening_andIsClearedOnRelease() {
        PhoneImuHub.acquire(host, PhoneImuHub.OWNER_PAGE_STREAM, 0L, 0L, allowScreenOff = true)
        assertEquals(setOf(PhoneImuHub.OWNER_PAGE_STREAM), PhoneImuHub.screenOffExemptForTest())

        host.interactive = false
        PhoneImuHub.setScreenInteractive(false, 1L)
        assertTrue("戴眼镜看页面时手机息屏，豁免没了这条链必挂", PhoneImuHub.isListeningForTest())
        assertEquals(0, host.stopCalls)

        PhoneImuHub.release(PhoneImuHub.OWNER_PAGE_STREAM, 2L)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertTrue(PhoneImuHub.screenOffExemptForTest().isEmpty())
    }

    @Test
    fun screenOffExempt_doesNotLeakToPlainOwner() {
        PhoneImuHub.acquire(host, PhoneImuHub.OWNER_PAGE_STREAM, 0L, 0L, allowScreenOff = true)
        PhoneImuHub.release(PhoneImuHub.OWNER_PAGE_STREAM, 1L)
        PhoneImuHub.acquire(host, "proactive", 0L, 1L)

        host.interactive = false
        // 前面 release 已产生过一次注销，这里只断言「息屏又真的注销了一次」
        val stopsBefore = host.stopCalls
        PhoneImuHub.setScreenInteractive(false, 2L)
        assertFalse("豁免绝不能外溢成全局关掉门控", PhoneImuHub.isListeningForTest())
        assertEquals("息屏必须真的再注销一次，而不是只改个标志", stopsBefore + 1, host.stopCalls)
    }

    @Test
    fun expiredLease_clearsScreenOffExempt() {
        PhoneImuHub.acquire(host, "lease", 1_000L, 0L, allowScreenOff = true)
        assertTrue(PhoneImuHub.screenOffExemptForTest().contains("lease"))
        PhoneImuHub.expireLeases(1_001L)
        assertTrue(PhoneImuHub.screenOffExemptForTest().isEmpty())
        assertFalse(PhoneImuHub.isListeningForTest())
    }
}
