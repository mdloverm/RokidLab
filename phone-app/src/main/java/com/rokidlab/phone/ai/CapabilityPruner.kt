package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * 能力低价值淘汰（进化二期）—— 长期没被用、低频的**自动产物**自动回收，防止能力库膨胀拖垮
 * 每轮 token 与选型准确率。与 [LongTermMemoryManager] 价值评分淘汰、[AutoToolStore.MAX_AUTO_TOOLS]
 * 容量淘汰同口径，但判据更简单（自动产物的价值信号只有"命中"）。
 *
 * ## 安全线（不可松动）
 * - **只清自动产物**：自动工具全在 [AutoToolStore]（天然都是炼出来的）；技能必须命中
 *   [AUTO_SKILLS] 名单（由 [CapabilityForge] 炼出时登记）—— 内置技能、用户手动安装/下载的
 *   技能一律不碰。名单外的技能即便零命中也保留。
 * - 判据保守：命中 < [MIN_HITS] 且 超过 [STALE_DAYS] 天没用才淘汰。高频用过的不会因近期
 *   沉寂被误删（看 lastUse 而非创建时间）。
 * - 淘汰是**幂等**清理：重复调用不会误删名单外内容；删完从名单移除。
 *
 * ## 触发时机
 * App 启动（[com.rokidlab.phone.app.LabApplication]）跑一次即可 —— 不需要每轮跑，成本低。
 * [shouldPrune] 是纯函数（可单测），Context 适配分离。
 */
internal object CapabilityPruner {
    private const val TAG = "CapabilityPruner"
    private const val PREFS = "capability_usage"

    /** 命中次数低于该值才算"低频"（用过 ≥2 次说明有真实价值，保留） */
    internal const val MIN_HITS = 2
    /** 距上次使用超过该天数才判陈旧 */
    internal const val STALE_DAYS = 30L
    private val STALE_MS = STALE_DAYS * 24 * 60 * 60 * 1000

    /** 自动炼出的技能名单（name -> 命中统计），与手动/内置技能物理隔离 */
    private const val AUTO_SKILLS = "auto_skills"
    private const val KEY_HITS = "hits"
    private const val KEY_LAST_USE = "lastUse"

    /** 淘汰判据（纯函数，可单测）。老数据 lastUse=0 视为"从未用过"，按 createdAt 兜底。 */
    internal fun shouldPrune(
        hits: Int,
        lastUseAt: Long,
        createdAt: Long,
        nowMs: Long,
    ): Boolean {
        if (hits >= MIN_HITS) return false
        val anchor = if (lastUseAt > 0L) lastUseAt else createdAt
        return nowMs - anchor > STALE_MS
    }

    /**
     * 登记一个技能为"自动产物"（炼出并落盘成功后调用）。纯 prefs 操作。
     * 已在名单里（同名晋级覆盖成 v2）则**保留原命中统计**——升级不是新技能，
     * 重置 hits 会让一个正在被用的技能突然显得"没人用"而被淘汰。
     */
    fun markAutoSkill(context: Context, name: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val map = runCatching { JSONObject(prefs.getString(AUTO_SKILLS, "{}").orEmpty()) }
            .getOrElse { JSONObject() }
        if (map.optJSONObject(name) == null) {
            map.put(name, JSONObject().put(KEY_HITS, 0).put(KEY_LAST_USE, System.currentTimeMillis()))
            prefs.edit().putString(AUTO_SKILLS, map.toString()).apply()
        }
    }

    /** 技能被 load_skill 命中一次（只有自动技能才记，名单外忽略）。 */
    fun recordSkillUse(context: Context, name: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val map = runCatching { JSONObject(prefs.getString(AUTO_SKILLS, "{}").orEmpty()) }
            .getOrElse { JSONObject() }
        val entry = map.optJSONObject(name) ?: return  // 名单外 = 非自动产物，不记不淘汰
        entry.put(KEY_HITS, entry.optInt(KEY_HITS) + 1)
        entry.put(KEY_LAST_USE, System.currentTimeMillis())
        map.put(name, entry)
        prefs.edit().putString(AUTO_SKILLS, map.toString()).apply()
    }

    /**
     * 启动时的统一清理：淘汰陈旧的自动工具 + 自动技能。返回被清理的描述列表（供日志/展示）。
     * 全程 runCatching 包裹单项失败，绝不让一条坏数据阻断启动。
     */
    fun prune(context: Context, nowMs: Long = System.currentTimeMillis()): List<String> {
        val removed = mutableListOf<String>()
        pruneTools(context, nowMs, removed)
        pruneSkills(context, nowMs, removed)
        if (removed.isNotEmpty()) Log.i(TAG, "pruned ${removed.size} stale auto capabilities: $removed")
        return removed
    }

    private fun pruneTools(context: Context, nowMs: Long, removed: MutableList<String>) {
        AutoToolStore.list(context).forEach { t ->
            if (shouldPrune(t.hits, t.lastHitAt, t.createdAt, nowMs)) {
                runCatching {
                    AutoToolStore.delete(context, t.name)
                    removed.add("tool:${t.name}")
                }.onFailure { Log.w(TAG, "prune tool ${t.name} failed: ${it.message}") }
            }
        }
        if (removed.any { it.startsWith("tool:") }) AutoToolRuntime.publish(context)
    }

    private fun pruneSkills(context: Context, nowMs: Long, removed: MutableList<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val map = runCatching { JSONObject(prefs.getString(AUTO_SKILLS, "{}").orEmpty()) }
            .getOrElse { JSONObject() }
        val existing = SkillRegistry.listSkills(context).map { it.name }.toSet()
        val names = map.keys().asSequence().toList()
        var changed = false
        names.forEach { name ->
            val entry = map.optJSONObject(name) ?: return@forEach
            if (name !in existing) {
                // 技能已被用户手动删除 → 从自动名单移除，不留僵尸条目
                map.remove(name)
                changed = true
                return@forEach
            }
            val hits = entry.optInt(KEY_HITS)
            val lastUse = entry.optLong(KEY_LAST_USE)
            // 自动技能没有独立 createdAt，用 lastUse 兜底（markAutoSkill 时已写入 = 创建时间）
            if (shouldPrune(hits, lastUse, lastUse, nowMs)) {
                runCatching {
                    SkillRegistry.delete(context, name)
                    map.remove(name)
                    removed.add("skill:$name")
                    changed = true
                }.onFailure { Log.w(TAG, "prune skill $name failed: ${it.message}") }
            }
        }
        if (changed) prefs.edit().putString(AUTO_SKILLS, map.toString()).apply()
    }

    /** 当前登记在册的自动技能名（P3 复盘只对这些做回滚——内置/手装技能永不自动回退） */
    fun autoSkillNames(context: Context): Set<String> = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val map = JSONObject(prefs.getString(AUTO_SKILLS, "{}").orEmpty())
        map.keys().asSequence().toSet()
    }.getOrDefault(emptySet())

    /** 用户手动删除一个自动技能时同步摘名单（避免下次 prune 误判）。 */
    fun forgetSkill(context: Context, name: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val map = runCatching { JSONObject(prefs.getString(AUTO_SKILLS, "{}").orEmpty()) }
            .getOrElse { JSONObject() }
        if (map.remove(name) != null) prefs.edit().putString(AUTO_SKILLS, map.toString()).apply()
    }
}
