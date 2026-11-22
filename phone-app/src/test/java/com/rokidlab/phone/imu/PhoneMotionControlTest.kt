package com.rokidlab.phone.imu

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手机 IMU 数值帧的纯数据层单测（零 Android 依赖）。
 *
 * 这里守住三件最容易被「跑通一次」掩盖的事：
 *  1. 跨端帧里**缺能力时不能出现占位字段**（国产入门机常缺陀螺 / 旋转向量）；
 *  2. 节流按**墙钟**而非帧数（手机端 sensorhub 批处理会让采样间隔抖动）；
 *  3. 非法参数必须显式报错，不能 else 兜底成「订阅成功」。
 */
class PhoneMotionControlTest {

    private val capsBare = PhoneImuCapabilities(true, false, false)
    private val capsFull = PhoneImuCapabilities(true, true, true)

    private fun frame(
        t: Long,
        hasGyro: Boolean = false,
        hasRotation: Boolean = false,
        ax: Float = 1f,
    ) = PhoneImuFrame(
        t = t,
        sensorTsNs = t * 1_000_000L,
        ax = ax, ay = 2f, az = 3f,
        gx = 0.1f, gy = 0.2f, gz = 0.3f,
        hasGyro = hasGyro,
        qw = 1f, qx = 0f, qy = 0f, qz = 0f,
        hasRotation = hasRotation,
    )

    @Test
    fun packet_carriesRealTimestampAndHonestCaps() {
        val json = PhoneMotionPacket(7L, 12_345L, 5, capsBare, listOf(frame(12_300L))).toJson()
        val o = JSONObject(json)
        assertEquals(PhoneMotionPacket.TYPE, o.getString("type"))
        assertEquals(7L, o.getLong("seq"))
        assertEquals(12_345L, o.getLong("ts"))
        assertEquals(5, o.getInt("rateHz"))
        assertFalse(o.getJSONObject("caps").getBoolean("gyroscope"))
        assertFalse(o.getJSONObject("caps").getBoolean("rotationVector"))

        val f = o.getJSONArray("frames").getJSONObject(0)
        assertEquals("必须用真实事件时间戳，不能用帧序号", 12_300L, f.getLong("t"))
        assertEquals(1.0, f.getDouble("ax"), 0.001)
        assertFalse(f.getBoolean("hasGyro"))
        assertFalse(f.getBoolean("hasRotation"))
        assertFalse("缺陀螺时绝不能出现 gx（页面会把 0 当读数）", f.has("gx"))
        assertFalse("缺旋转向量时绝不能出现 qw", f.has("qw"))
    }

    @Test
    fun packet_fullCapabilities_includeGyroAndQuaternion() {
        val o = JSONObject(
            PhoneMotionPacket(1L, 100L, 5, capsFull, listOf(frame(90L, true, true))).toJson(),
        )
        val f = o.getJSONArray("frames").getJSONObject(0)
        assertTrue(f.getBoolean("hasGyro"))
        assertTrue(f.getBoolean("hasRotation"))
        assertEquals(0.1, f.getDouble("gx"), 0.001)
        assertEquals(1.0, f.getDouble("qw"), 0.001)
    }

    @Test
    fun packet_nonFiniteValues_areSanitizedNotEmittedAsNaN() {
        val f = frame(100L).copy(ax = Float.NaN, gx = Float.POSITIVE_INFINITY)
        val json = PhoneMotionPacket(1L, 100L, 5, capsFull, listOf(f.copy(hasGyro = true))).toJson()
        assertFalse("JSON 里不能出现 NaN/Infinity，否则页面 JSON.parse 会挂", json.contains("NaN"))
        assertFalse(json.contains("Infinity"))
        val o = JSONObject(json).getJSONArray("frames").getJSONObject(0)
        assertEquals(0.0, o.getDouble("ax"), 0.001)
        assertEquals(0.0, o.getDouble("gx"), 0.001)
    }

    @Test
    fun flush_throttlesByWallClock_notByFrameCount() {
        val c = PhoneMotionControl()
        c.start("page", 5, 1_000L)
        c.onFrame(frame(1_000L))
        assertNotNull("首个 tick 应立即产出", c.flush(1_000L, capsBare))

        // 50Hz 连喂 10 帧也只算「有新帧」，不能按点数触发发送
        for (i in 1..10) c.onFrame(frame(1_000L + i * 20L, ax = i.toFloat()))
        assertNull("100ms 内不得发包", c.flush(1_100L, capsBare))
        assertNull("199ms 仍不得发包", c.flush(1_199L, capsBare))
        assertNotNull("到 200ms 才发第二包", c.flush(1_200L, capsBare))
        assertNull("同一时刻重复 tick 不能重复发", c.flush(1_200L, capsBare))
    }

    @Test
    fun flush_withoutNewFrame_emitsNothing() {
        val c = PhoneMotionControl()
        c.start("page", 5, 1_000L)
        assertNull(c.flush(1_000L, capsBare))
        c.onFrame(frame(1_000L))
        assertNotNull(c.flush(1_000L, capsBare))
        assertNull("没有新帧就不该造一包重复数据", c.flush(1_200L, capsBare))
    }

    @Test
    fun multipleOwners_referenceCounted_andHighestRateWins() {
        val c = PhoneMotionControl()
        val s1 = c.start("a", 2, 1_000L)
        assertTrue(s1.first)
        val s2 = c.start("b", 5, 1_000L)
        assertFalse("第二个订阅者不能重复真注册", s2.first)
        assertEquals(5, s2.rateHz)
        assertEquals(200L, c.periodMs())

        val afterOneStops = c.stop("a", 1_100L)
        assertTrue("退掉一个不应停掉别人的流", afterOneStops.active)
        assertEquals(1, afterOneStops.owners)
        assertFalse(c.stop("b", 1_200L).active)
        assertNull(c.flush(1_400L, capsBare))
    }

    @Test
    fun leaseExpiry_stopsStream_afterPageCrashes() {
        val c = PhoneMotionControl()
        c.start("game", 5, 1_000L)
        c.onFrame(frame(1_000L))
        assertTrue(c.isActive(1_000L + PhoneMotionControl.LEASE_MS - 1))
        assertFalse("页面崩溃忘记 stop 时租约必须兜住", c.isActive(1_000L + PhoneMotionControl.LEASE_MS))
        assertNull(c.flush(1_000L + PhoneMotionControl.LEASE_MS, capsBare))
    }

    @Test
    fun counters_exposeProgressForLongSessions() {
        val c = PhoneMotionControl()
        c.start("game", 5, 1_000L)
        c.onFrame(frame(1_000L))
        c.flush(1_000L, capsBare)
        c.noteDropped()
        val k = c.counters()
        assertEquals(1L, k.framesIn)
        assertEquals(1L, k.packetsOut)
        assertEquals(1L, k.packetsDropped)
    }

    @Test
    fun parseRequest_rejectsIllegalInputsInsteadOfSilentSuccess() {
        assertNotNull(PhoneMotionRequestParser.parse(null, null, 5).error)
        assertNotNull(PhoneMotionRequestParser.parse("", null, 5).error)
        assertNotNull(PhoneMotionRequestParser.parse("SHUTDOWN", null, 5).error)
        assertNotNull(PhoneMotionRequestParser.parse("start", "bad owner!", 5).error)
        assertNotNull(PhoneMotionRequestParser.parse("start", null, 20).error)
        assertNotNull(PhoneMotionRequestParser.parse("start", null, 0).error)

        val ok = PhoneMotionRequestParser.parse(" START ", null, 5)
        assertNull(ok.error)
        assertEquals("start", ok.action)
        assertEquals(PhoneMotionControl.DEFAULT_OWNER, ok.owner)
        assertEquals(5, ok.rateHz)

        // stop / status 带非法 rateHz 不该被拒（频率与它们无关）
        assertNull(PhoneMotionRequestParser.parse("stop", null, 99).error)
        assertNull(PhoneMotionRequestParser.parse("status", null, -1).error)
    }
}
