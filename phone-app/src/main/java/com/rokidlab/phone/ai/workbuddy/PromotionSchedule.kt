package com.rokidlab.phone.ai.workbuddy

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/**
 * WorkBuddy 模型促销的**时区 / 时段**调度（P2-10，从 DSH `bridge/promotions.mjs` 移植）。
 *
 * Lab 的 `WorkBuddyAuth` 已经在拉 `/v3/config`，但只取了 `credits`，把 `modelPromotions` 丢了 ——
 * 结果夜间免费、错峰折扣这类有时效的活动在模型列表里要么全程显示、要么全程不显示。
 * 本对象是**纯函数**：不碰网络、不碰 UI，只把上游原文翻译成"当前是否生效 / 要不要展示"。
 *
 * ## 三条必须守住的纪律（DSH 踩过）
 * 1. `factor: null / "" / false` **不能**被当成 0（=免费）—— 只接受 `Number` 且字符串需能解析；
 * 2. `daily` 时段按 `schedule.timezone` 的**当地墙上时间**判断，支持跨午夜（23:00–08:00）；
 * 3. `badge.display == "activeOnly"` 的规则**过期即隐藏**（不显示活动名、不显示折扣）。
 *
 * 上游字段缺失 / 格式不认识 ⇒ 一律按"无限制、不打折"处理（fail-open 到原价显示），
 * 不因为促销解析失败而让整个模型列表消失。
 */
internal object PromotionSchedule {

    /** 一条已归一化的规则（纯数据，JVM 可构造） */
    internal data class Rule(
        val label: String,
        val activeOnly: Boolean,
        val factor: Double?,
        val priority: Int,
        val schedule: JSONObject?,
    )

    /** 展示决策：active=折扣是否正在生效；discounted=是否真的打折；rule=要展示的规则 */
    internal data class Selection(
        val rule: Rule?,
        val active: Boolean,
        val discounted: Boolean,
    )

    /** 上游 `modelPromotions` 数组 → `Map<modelId, List<Rule>>` */
    fun group(raw: Any?): Map<String, List<Rule>> {
        val array = raw as? JSONArray ?: return emptyMap()
        val out = LinkedHashMap<String, MutableList<Rule>>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val rule = normalize(obj) ?: continue
            val ids = obj.optJSONArray("modelIds") ?: continue
            for (j in 0 until ids.length()) {
                val id = ids.optString(j).trim()
                if (id.isEmpty()) continue
                out.getOrPut(id) { ArrayList() }.add(rule)
            }
        }
        return out
    }

    /** 单条规则归一化；返回 null = 这条无展示价值（既没徽章也没折扣） */
    fun normalize(raw: JSONObject): Rule? {
        if (raw.optBoolean("enabled", true).not()) return null
        val badge = raw.optJSONObject("badge")
        var label = ""
        var activeOnly = false
        if (badge != null) {
            label = listOf("label", "text", "name", "value")
                .firstNotNullOfOrNull { key -> badge.optString(key).takeIf { it.isNotBlank() } }
                ?.trim().orEmpty()
            activeOnly = badge.optString("display").equals("activeOnly", ignoreCase = true)
        } else {
            label = raw.optString("badge").trim()
        }
        val factor = promotionFactor(raw.opt("discount"))
        if (label.isEmpty() && raw.opt("discount") is Number) {
            val pct = (raw.opt("discount") as Number).toDouble()
            if (pct > 0) label = "-${pct}%"
        }
        if (label.isEmpty() && factor == null) return null
        return Rule(
            label = label,
            activeOnly = activeOnly,
            factor = factor,
            priority = raw.optInt("priority", 0),
            schedule = raw.optJSONObject("schedule"),
        )
    }

    /**
     * 折扣因子：只认数字 / 可解析字符串。null / 空串 / boolean 一律返回 null（不是 0）。
     * 0 是合法值（免费），必须保留；负数 / >1 的异常值视为无折扣。
     */
    fun promotionFactor(raw: Any?): Double? {
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (value < 0 || value > 1 || value.isNaN()) return null
        return value
    }

    /** 规则当前是否生效（无 schedule = 永久生效；绝对边界 + 每日时段都满足才算） */
    fun isActive(rule: Rule, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val schedule = rule.schedule ?: return true
        parseBoundary(schedule.optString("validFrom"))?.let { if (nowMillis < it) return false }
        parseBoundary(schedule.optString("validUntil"))?.let { if (nowMillis >= it) return false }
        val daily = schedule.optJSONArray("daily") ?: return true
        if (daily.length() == 0) return true
        val zone = runCatching { ZoneId.of(schedule.optString("timezone").ifBlank { "UTC" }) }
            .getOrDefault(ZoneId.of("UTC"))
        val minutes = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone).let {
            it.hour * 60 + it.minute
        }
        for (i in 0 until daily.length()) {
            val window = daily.optJSONObject(i) ?: continue
            val start = parseClock(window.optString("start")) ?: continue
            val end = parseClock(window.optString("end")) ?: continue
            if (start == end) {
                // 00:00–00:00 = 全天；其余相等窗口没有可服务的时间
                if (start == 0) return true
                continue
            }
            if (start < end) {
                if (minutes in start until end) return true
            } else if (minutes >= start || minutes < end) {
                return true // 跨午夜
            }
        }
        return false
    }

    /**
     * 选一条规则用于展示（DSH `selectPromotion` 同款优先级）：
     * 生效且打折（factor 最小优先） > 生效无折扣 > 未生效但非 activeOnly（只显示活动名） > 不展示。
     */
    fun select(rules: List<Rule>, nowMillis: Long = System.currentTimeMillis()): Selection {
        val active = rules.filter { isActive(it, nowMillis) }
        val discounts = active.filter { it.factor != null && it.factor!! < 1.0 }
            .sortedWith(compareBy<Rule> { it.factor }.thenByDescending { it.priority })
        if (discounts.isNotEmpty()) {
            return Selection(discounts.first(), active = true, discounted = true)
        }
        val scheduled = active.maxByOrNull { it.priority }
        if (scheduled != null) return Selection(scheduled, active = true, discounted = false)
        val marketing = rules.filter { it.label.isNotEmpty() && !it.activeOnly }
            .maxByOrNull { it.priority }
        if (marketing != null) return Selection(marketing, active = false, discounted = false)
        return Selection(null, active = false, discounted = false)
    }

    private fun parseBoundary(raw: String): Long? {
        if (raw.isBlank()) return null
        return try {
            ZonedDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
        }
    }

    /** "HH:mm" → 当日分钟数；不认识返回 null */
    private fun parseClock(raw: String): Int? {
        val parts = raw.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }
}
