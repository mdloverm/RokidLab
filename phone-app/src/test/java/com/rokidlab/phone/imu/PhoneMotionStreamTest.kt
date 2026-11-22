package com.rokidlab.phone.imu

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「页面订阅手机 IMU」的**宿主级**单测（判据⑫）。
 *
 * 不测内部字段，而是把三条接缝注入后断言整条链真的动了：
 * 冷启动 → 真 acquire Hub → 真注册 frameSink / ticker → 真收到帧 → 真发包 → 真 release / 真注销。
 * 旁路新建组件最容易「单测全绿、真机 0 覆盖」（LabLinkServer 51+39 那次），
 * 所以这里连息屏门控与超时兜底也一并钉在 Hub 的真实状态上。
 *
 * 传感器类型用字面量 1（TYPE_ACCELEROMETER），避免 JVM 单测碰 Android 桩类。
 */
class PhoneMotionStreamTest {

    private companion object {
        const val ACCEL = 1
        const val T0 = 1_000L
    }

    private class FakeSensorHost : PhoneImuHub.SensorHost {
        var startCalls = 0
        var stopCalls = 0
        var interactive = true
        var sink: ((Int, FloatArray, Long) -> Unit)? = null
        var screenCb: ((Boolean) -> Unit)? = null
        override fun capabilities() = PhoneImuCapabilities(true, false, false)
        override fun isInteractive() = interactive
        override fun start(sink: (Int, FloatArray, Long) -> Unit): Boolean {
            startCalls++; this.sink = sink; return true
        }
        override fun stop() {
            stopCalls++; sink = null
        }
        override fun wallMsFrom(sensorTsNs: Long) = sensorTsNs / 1_000_000L
        override fun setScreenCallback(cb: (Boolean) -> Unit) {
            screenCb = cb
        }
    }

    /** 生产 bridge 的替身，但**真的**去调 PhoneImuHub 的状态机 —— 这才叫宿主级断言。 */
    private class FakeBridge(private val h: FakeSensorHost) : PhoneMotionStream.PhoneMotionHostBridge {
        var acquireCalls = 0
        var releaseCalls = 0
        var allowScreenOff = false
        var sink: ((PhoneImuFrame) -> Unit)? = null

        override fun acquire(owner: String, allowScreenOff: Boolean): String? {
            acquireCalls++
            this.allowScreenOff = allowScreenOff
            return PhoneImuHub.acquire(h, owner, 0L, T0, allowScreenOff)
        }
        override fun release(owner: String) {
            releaseCalls++
            PhoneImuHub.release(owner, T0)
        }
        override fun capabilities() = PhoneImuCapabilities(true, false, false)
        override fun setFrameSink(sink: ((PhoneImuFrame) -> Unit)?) {
            this.sink = sink
            PhoneImuHub.setFrameSink(sink)
        }
    }

    private class FakeTicker : PhoneMotionStream.PhoneMotionTicker {
        var startCalls = 0
        var stopCalls = 0
        var periodMs = 0L
        override fun start(periodMs: Long, task: () -> Unit) {
            startCalls++; this.periodMs = periodMs
        }
        override fun stop() {
            stopCalls++
        }
    }

    private class FakeDispatcher : PhoneMotionStream.PhoneMotionDispatcher {
        val sent = mutableListOf<String>()
        var accept = true
        override fun dispatch(json: String): Boolean {
            if (accept) sent += json
            return accept
        }
    }

    private lateinit var host: FakeSensorHost
    private lateinit var bridge: FakeBridge
    private lateinit var ticker: FakeTicker
    private lateinit var dispatcher: FakeDispatcher
    private var now = T0

    @Before
    fun setUp() {
        host = FakeSensorHost()
        PhoneImuHub.bindHostForTest(null)
        PhoneImuHub.setLeaseSchedulerForTest(object : PhoneImuHub.LeaseScheduler {
            override fun schedule(delayMs: Long, task: () -> Unit) = Unit
        })
        PhoneImuHub.bindHostForTest(host)
        bridge = FakeBridge(host)
        ticker = FakeTicker()
        dispatcher = FakeDispatcher()
        now = T0
        PhoneMotionStream.bindForTest(bridge, ticker, dispatcher) { now }
    }

    private fun feedFrames(count: Int, fromMs: Long = T0, stepMs: Long = 20L) {
        repeat(count) { i ->
            val t = fromMs + i * stepMs
            PhoneImuHub.onSensorEvent(ACCEL, floatArrayOf(1f, 2f, 3f, 0f), t * 1_000_000L, t)
        }
    }

    @Test
    fun coldStart_reallyAcquires_andStopReallyReleases() {
        assertFalse("冷启动不该有监听", PhoneImuHub.isListeningForTest())
        PhoneMotionStream.startForTest("game", 5)

        assertEquals(1, bridge.acquireCalls)
        assertTrue("页面订阅必须带息屏豁免", bridge.allowScreenOff)
        assertEquals(1, host.startCalls)
        assertTrue(PhoneImuHub.isListeningForTest())
        assertNotNull("必须真的把 sink 挂到 Hub，否则一帧都收不到", PhoneImuHub.frameSinkForTest())
        assertEquals(1, ticker.startCalls)
        assertEquals(100L, ticker.periodMs)
        assertEquals(setOf(PhoneImuHub.OWNER_PAGE_STREAM), PhoneImuHub.ownersForTest())

        PhoneMotionStream.stop("game")
        assertEquals(1, bridge.releaseCalls)
        assertEquals(1, host.stopCalls)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertNull("停流必须摘掉 sink", PhoneImuHub.frameSinkForTest())
        assertEquals(1, ticker.stopCalls)
        assertTrue(PhoneImuHub.screenOffExemptForTest().isEmpty())
    }

    @Test
    fun framesFromHub_reallyReachDispatcher_at5Hz() {
        PhoneMotionStream.startForTest("game", 5)
        feedFrames(10)

        PhoneMotionStream.tickForTest() // now=1000，首包即发
        assertEquals(1, dispatcher.sent.size)
        val o = JSONObject(dispatcher.sent[0])
        assertEquals(PhoneMotionPacket.TYPE, o.getString("type"))
        assertEquals(5, o.getInt("rateHz"))
        assertFalse(o.getJSONObject("caps").getBoolean("gyroscope"))
        assertEquals(1, o.getJSONArray("frames").length())
        assertEquals(1_180L, o.getJSONArray("frames").getJSONObject(0).getLong("t"))

        feedFrames(3, fromMs = 1_181L, stepMs = 5L)
        now = 1_100L
        PhoneMotionStream.tickForTest()
        assertEquals("100ms 内不能重复发包", 1, dispatcher.sent.size)
        now = 1_200L
        PhoneMotionStream.tickForTest()
        assertEquals("到 200ms 才发第二包", 2, dispatcher.sent.size)
    }

    @Test
    fun pageStream_screenOffKeepsListening() {
        PhoneMotionStream.startForTest("game", 5)
        host.interactive = false
        PhoneImuHub.setScreenInteractive(false, 1_001L)
        assertTrue("戴眼镜看页面时手机息屏，豁免没了这条链必挂", PhoneImuHub.isListeningForTest())
        assertEquals(setOf(PhoneImuHub.OWNER_PAGE_STREAM), PhoneImuHub.screenOffExemptForTest())
        assertEquals(0, host.stopCalls)

        PhoneMotionStream.stop("game")
        assertFalse("退订后门控必须恢复", PhoneImuHub.isListeningForTest())
        assertTrue(PhoneImuHub.screenOffExemptForTest().isEmpty())
    }

    @Test
    fun dispatchFailure_isCountedAndReported_notSilentlySwallowed() {
        PhoneMotionStream.startForTest("game", 5)
        dispatcher.accept = false
        feedFrames(2)
        PhoneMotionStream.tickForTest()

        val text = PhoneMotionStream.status()
        assertTrue(text.contains("发出包 1"))
        assertTrue(text.contains("无可投递端丢弃 1"))
        assertTrue(text.contains("加速度计=有、陀螺仪=无、旋转向量=无"))
    }

    @Test
    fun leaseExpiry_reallyStopsHubListener_whenPageNeverCallsStop() {
        PhoneMotionStream.startForTest("game", 5)
        feedFrames(2)
        PhoneMotionStream.tickForTest()
        assertTrue(PhoneImuHub.isListeningForTest())

        now = T0 + PhoneMotionControl.LEASE_MS
        PhoneMotionStream.tickForTest() // 租约全过期 → cleanup
        assertEquals(1, bridge.releaseCalls)
        assertEquals(1, host.stopCalls)
        assertFalse(PhoneImuHub.isListeningForTest())
        assertNull(PhoneImuHub.frameSinkForTest())
        assertEquals(1, ticker.stopCalls)
    }

    @Test
    fun repeatedStart_renewsWithoutRegisteringTwice() {
        PhoneMotionStream.startForTest("game", 5)
        PhoneMotionStream.startForTest("game", 5)
        assertEquals("重复 start 只续租，不能重复注册传感器", 1, bridge.acquireCalls)
        assertEquals(1, host.startCalls)
        assertEquals(1, ticker.startCalls)
    }

    /**
     * 并发竞态的结构化等价断言：tick()/stop() 拿到「非活跃」快照后、cleanup 执行前，
     * 可能已有新订阅者把链路重新建好。修复前 cleanup 无条件拆链（摘 sink / 停 ticker /
     * release owner），但 subscribers 仍非空 ⇒ 后续 start 因 first=false 不再重建，
     * 帧流永久静止且不可恢复。修复前这条必红。
     */
    @Test
    fun lateCleanup_doesNotTearDownFreshlyRebuiltStream() {
        PhoneMotionStream.startForTest("game", 5)
        PhoneMotionStream.cleanupForTest()

        assertNotNull("活跃订阅下 cleanup 绝不能摘 sink", PhoneImuHub.frameSinkForTest())
        assertTrue(PhoneImuHub.isListeningForTest())
        assertEquals(0, bridge.releaseCalls)
        assertEquals(0, ticker.stopCalls)
    }

    /** 租约过期真注销后，新一轮订阅必须能重新建链并真的发包（防「永不启动」残留）。 */
    @Test
    fun leaseExpiryThenRenew_restartsStreamAndReallyDelivers() {
        PhoneMotionStream.startForTest("game", 5)
        now = T0 + PhoneMotionControl.LEASE_MS
        PhoneMotionStream.tickForTest()
        assertNull(PhoneImuHub.frameSinkForTest())

        PhoneMotionStream.startForTest("game", 5)
        assertNotNull("重新订阅必须真挂回 sink", PhoneImuHub.frameSinkForTest())
        assertEquals(2, bridge.acquireCalls)
        assertEquals(2, ticker.startCalls)

        feedFrames(2, fromMs = now, stepMs = 20L)
        PhoneMotionStream.tickForTest()
        assertEquals(1, dispatcher.sent.size)
    }
}
