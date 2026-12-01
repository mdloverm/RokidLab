package com.rokidlab.phone.ai.workbuddy

import org.json.JSONObject

/**
 * WorkBuddy 模型**繁忙度**事实信号（P2-10，从 DSH `lib/busy.mjs` 移植）。
 *
 * 与"刚刚被 429 限流"的被动统计互补：那是事后证据，这是**事前探测** —— 用户选模型前
 * 想知道现在哪个模型闲。数据来自只读免费的 `/v2/chat/busy`（5s 超时），国际区 404 静默失败。
 *
 * ## 两条必须守住的纪律
 * 1. **过期就交空，不交旧值**：30 秒前的"空闲"看起来和现在的"空闲"一模一样，
 *    把旧值当实时数据展示是**编造事实**。UI 拿到空 Map 显示「—」，那是诚实的。
 * 2. **从未探过 ≠ 刚刚探过**：freshness 的 ageMs 在从未探过时是 -1（不是 0）。
 *
 * 本对象只含纯函数（解析 / 新鲜度 / gating），不做网络 IO —— 保证 JVM 可直接单测，
 * 且不把"目录能不能打开"绑在探针上（目录绝不等它）。
 */
internal object WorkBuddyBusy {

    const val TIMEOUT_MS = 5_000L
    const val TTL_MS = 30_000L
    const val BATCH_SIZE = 50

    /** 上游等级（未知单独成档，不能混进 normal —— "没数据"和"闲"是两件事） */
    enum class Level(val wire: String) {
        IDLE("idle"), NORMAL("normal"), BUSY("busy"),
        CONGESTED("congested"), UNAVAILABLE("unavailable"), UNKNOWN("unknown"),
        ;

        companion object {
            fun fromWire(wire: String?): Level =
                entries.firstOrNull { it.wire.equals(wire, ignoreCase = true) } ?: UNKNOWN
        }
    }

    data class Freshness(val ageMs: Long, val stale: Boolean, val probed: Boolean)

    /** 一份探测结果的新鲜度。at<=0 = 从没探过 ⇒ ageMs=-1（不是 0） */
    fun freshness(at: Long, now: Long = System.currentTimeMillis(), ttl: Long = TTL_MS): Freshness {
        if (at <= 0) return Freshness(ageMs = -1, stale = false, probed = false)
        val age = now - at
        return Freshness(ageMs = age, stale = age >= ttl, probed = true)
    }

    /** 输出层该用的等级：**过期交空**，不把旧值伪装成实时 */
    fun gated(
        levels: Map<String, Level>,
        at: Long,
        now: Long = System.currentTimeMillis(),
        ttl: Long = TTL_MS,
    ): Map<String, Level> = if (freshness(at, now, ttl).stale) emptyMap() else levels

    /**
     * 解析 `/v2/chat/busy` 的响应体。兼容两种常见形状：
     * - `{"levels":{"model-id":"busy",...}}`
     * - `{"data":{"model-id":"busy",...}}`
     * 解析不出（404 错误体 / 字段缺失 / 未知等级）一律不塞进结果 —— 宁可显示「—」，
     * 也不把错误页当等级。
     */
    fun parse(response: String?): Map<String, Level> {
        if (response.isNullOrBlank()) return emptyMap()
        val root = runCatching { JSONObject(response) }.getOrNull() ?: return emptyMap()
        val obj = root.optJSONObject("levels") ?: root.optJSONObject("data") ?: return emptyMap()
        val out = LinkedHashMap<String, Level>()
        for (key in obj.keys()) {
            val level = Level.fromWire(obj.optString(key))
            // UNKNOWN 不入表：它和"没数据"等价，让 UI 统一显示「—」
            if (level != Level.UNKNOWN) out[key] = level
        }
        return out
    }

    /** 中文短标签（UI 直接显示；未知/null 不显示） */
    fun label(level: Level?): String? = when (level) {
        Level.IDLE -> "空闲"
        Level.NORMAL -> "正常"
        Level.BUSY -> "繁忙"
        Level.CONGESTED -> "拥挤"
        Level.UNAVAILABLE -> "不可用"
        Level.UNKNOWN, null -> null
    }
}
