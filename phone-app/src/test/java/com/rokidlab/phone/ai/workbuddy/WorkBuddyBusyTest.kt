package com.rokidlab.phone.ai.workbuddy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-10 繁忙度信号回归：过期交空 / 错误体不混进等级 / 未知不当作正常。 */
class WorkBuddyBusyTest {

    @Test
    fun `从没探过 age 为负一不是零`() {
        val f = WorkBuddyBusy.freshness(0, now = 100_000)
        assertEquals(-1L, f.ageMs)
        assertFalse(f.probed)
        assertFalse(f.stale)
    }

    @Test
    fun `过期后交空不交旧值`() {
        val levels = mapOf("deepseek-chat" to WorkBuddyBusy.Level.BUSY)
        assertTrue("刚探过应保留", WorkBuddyBusy.gated(levels, at = 100_000, now = 100_001).isNotEmpty())
        assertTrue(
            "过期必须交空（旧值看起来像实时数据）",
            WorkBuddyBusy.gated(levels, at = 100_000, now = 130_000).isEmpty(),
        )
    }

    @Test
    fun `解析两种响应形状`() {
        val a = WorkBuddyBusy.parse("{\"levels\":{\"m1\":\"busy\",\"m2\":\"idle\"}}")
        assertEquals(WorkBuddyBusy.Level.BUSY, a["m1"])
        assertEquals(WorkBuddyBusy.Level.IDLE, a["m2"])
        val b = WorkBuddyBusy.parse("{\"data\":{\"m1\":\"congested\"}}")
        assertEquals(WorkBuddyBusy.Level.CONGESTED, b["m1"])
    }

    @Test
    fun `错误体与未知等级不混进结果`() {
        assertTrue(WorkBuddyBusy.parse("{\"error\":\"not found\"}").isEmpty())
        assertTrue(WorkBuddyBusy.parse(null).isEmpty())
        assertTrue(WorkBuddyBusy.parse("not json").isEmpty())
        val parsed = WorkBuddyBusy.parse("{\"levels\":{\"m1\":\"unknown\",\"m2\":\"something-else\"}}")
        assertTrue("unknown 不该入表（等于没数据）", parsed.isEmpty())
    }

    @Test
    fun `未知与空不显示标签`() {
        assertNull(WorkBuddyBusy.label(null))
        assertNull(WorkBuddyBusy.label(WorkBuddyBusy.Level.UNKNOWN))
        assertEquals("繁忙", WorkBuddyBusy.label(WorkBuddyBusy.Level.BUSY))
    }

    @Test
    fun `wire 大小写不敏感`() {
        assertEquals(WorkBuddyBusy.Level.IDLE, WorkBuddyBusy.Level.fromWire("IDLE"))
        assertEquals(WorkBuddyBusy.Level.UNKNOWN, WorkBuddyBusy.Level.fromWire(null))
    }
}
