package com.rokidlab.phone.ai.workbuddy

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** P2-10 促销时段调度回归：脏值 / 时区 / 跨午夜 / activeOnly 过期隐藏。 */
class PromotionScheduleTest {

    private fun nowUtc(hour: Int, minute: Int = 0): Long =
        ZonedDateTime.ofInstant(Instant.EPOCH, ZoneId.of("UTC"))
            .withHour(hour).withMinute(minute).toInstant().toEpochMilli()

    @Test
    fun `脏 factor 不会被当成零即免费`() {
        assertNull("null 必须是无折扣，不是免费", PromotionSchedule.promotionFactor(null))
        assertNull("空串必须是无折扣", PromotionSchedule.promotionFactor(""))
        assertNull("false 必须是无折扣", PromotionSchedule.promotionFactor(false))
        assertTrue("0 是合法的免费", PromotionSchedule.promotionFactor(0) == 0.0)
        assertTrue("字符串折扣可解析", PromotionSchedule.promotionFactor("0.5") == 0.5)
        assertNull("超过 1 的异常值视为无折扣", PromotionSchedule.promotionFactor(1.5))
    }

    @Test
    fun `按时区判断每日时段而非本机时区`() {
        // 规则：Asia/Shanghai 夜间 23:00–08:00 生效
        val schedule = JSONObject()
            .put("timezone", "Asia/Shanghai")
            .put("daily", JSONArray().put(JSONObject().put("start", "23:00").put("end", "08:00")))
        val rule = PromotionSchedule.Rule("夜间免费", false, 0.0, 0, schedule)
        // UTC 15:30 = 上海 23:30 ⇒ 生效
        assertTrue(PromotionSchedule.isActive(rule, nowUtc(15, 30)))
        // UTC 03:00 = 上海 11:00 ⇒ 不生效
        assertFalse(PromotionSchedule.isActive(rule, nowUtc(3, 0)))
    }

    @Test
    fun `00点到24点视为全天`() {
        val schedule = JSONObject()
            .put("timezone", "UTC")
            .put("daily", JSONArray().put(JSONObject().put("start", "00:00").put("end", "00:00")))
        val rule = PromotionSchedule.Rule("全天", false, 0.5, 0, schedule)
        assertTrue(PromotionSchedule.isActive(rule, nowUtc(3)))
        assertTrue(PromotionSchedule.isActive(rule, nowUtc(23)))
    }

    @Test
    fun `绝对边界之外不生效`() {
        val schedule = JSONObject()
            .put("validFrom", "2026-01-01T00:00:00Z")
            .put("validUntil", "2026-02-01T00:00:00Z")
        val rule = PromotionSchedule.Rule("限时", false, 0.5, 0, schedule)
        assertFalse(PromotionSchedule.isActive(rule, Instant.parse("2025-12-31T23:59:59Z").toEpochMilli()))
        assertTrue(PromotionSchedule.isActive(rule, Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()))
        assertFalse(PromotionSchedule.isActive(rule, Instant.parse("2026-02-01T00:00:00Z").toEpochMilli()))
    }

    @Test
    fun `过期且 activeOnly 的规则不展示`() {
        val schedule = JSONObject()
            .put("timezone", "UTC")
            .put("daily", JSONArray().put(JSONObject().put("start", "20:00").put("end", "23:00")))
        val expired = PromotionSchedule.Rule("夜间专享", true, 0.0, 0, schedule)
        val sel = PromotionSchedule.select(listOf(expired), nowUtc(10))
        assertNull("过期且 activeOnly 必须完全隐藏", sel.rule)
        assertFalse(sel.discounted)
    }

    @Test
    fun `未生效但非 activeOnly 保留活动名但不打折`() {
        val schedule = JSONObject()
            .put("timezone", "UTC")
            .put("daily", JSONArray().put(JSONObject().put("start", "20:00").put("end", "23:00")))
        val marketing = PromotionSchedule.Rule("夜间免费预告", false, 0.0, 0, schedule)
        val sel = PromotionSchedule.select(listOf(marketing), nowUtc(10))
        assertEquals("夜间免费预告", sel.rule?.label)
        assertFalse("没生效就不能打折", sel.discounted)
        assertFalse(sel.active)
    }

    @Test
    fun `生效折扣里选折扣最低的即最优惠`() {
        val a = PromotionSchedule.Rule("8折", false, 0.8, 10, null)
        val b = PromotionSchedule.Rule("3折", false, 0.3, 0, null)
        val sel = PromotionSchedule.select(listOf(a, b), nowUtc(12))
        assertEquals("3折", sel.rule?.label)
        assertTrue(sel.active)
        assertTrue(sel.discounted)
    }

    @Test
    fun `normalize 不把 enabled false 的规则收进来`() {
        val raw = JSONObject()
            .put("enabled", false)
            .put("badge", JSONObject().put("label", "已下线"))
            .put("discount", 0.0)
        assertNull(PromotionSchedule.normalize(raw))
    }

    @Test
    fun `group 按模型 id 归组`() {
        val raw = JSONArray().put(
            JSONObject()
                .put("badge", JSONObject().put("label", "夜间免费"))
                .put("discount", 0.0)
                .put("modelIds", JSONArray().put("deepseek-chat").put("glm-5")),
        )
        val grouped = PromotionSchedule.group(raw)
        assertEquals(1, grouped["deepseek-chat"]?.size)
        assertEquals(1, grouped["glm-5"]?.size)
        assertTrue(grouped["nonexistent"].isNullOrEmpty())
    }
}
