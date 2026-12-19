package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 能力进化 P3：**后台持续复盘 + 自动回滚**（度量底座真正"跑起来"的那一环）。
 *
 * ## 它做什么（诚实边界）
 * 真正的大厂式"后台持续实验"= 定期拿新轨迹重跑 A/B、自动晋级/降级。Lab 没有轨迹重放引擎
 * （也没必要为一个手机 App 造一个），所以这里做**线上观测版**：
 * - 采集端（[com.rokidlab.phone.ai.session.AgentTurn]）已经把每轮用到的能力（技能/自动工具/工作流模板）
 *   和质量分（[CapabilityEvaluator]）归到 `skill:<名>` / `tool:<wireName>` / `workflow:<名>` 上并带时间戳；
 * - 本类在 App 启动时（24h 节流、后台线程、静默失败）对每条**自动产物**：
 *   取它最新版本提交的时间点，把样本切成"提交前 / 提交后"两段，
 *   若**提交后**质量显著低于**提交前**（均分掉 ≥ [DROP_THRESHOLD]，且两段样本都够），
 *   就把资产**回滚到上一版**（[AssetVersionStore] 取快照 → 写回 → 记一次回滚版本）。
 *   注意：版本链出现 v2 靠的是 forge 的晋级覆盖（[CapabilityGate.promote]）——没有覆盖就没有可回滚的对象。
 *
 * ## 为什么只回滚"自动产物"
 * 内置技能、用户手动装的技能/脚本不参与：它们不是进化引擎产出的，
 * 质量下滑的归因不在"上一版更好"这个假设里（与 [CapabilityPruner] 同一条安全线）。
 *
 * ## 回滚后的防循环
 * 回滚本身也是一次版本提交（时间戳 = 现在）⇒ 下一轮复盘时"提交后"样本还不足
 * [MIN_AFTER] 条，不会触发；等攒够样本再判，若依旧差就再退一版（最多退到 v1）。
 */
internal object CapabilityExperiment {
    private const val TAG = "CapabilityExperiment"
    private const val PREFS = "capability_experiment"
    private const val KEY_LAST_REVIEW = "last_review"

    /** 两次复盘的最小间隔（一天一次，别在启动时天天算） */
    private const val INTERVAL_MS = 24L * 60 * 60 * 1000

    /** 提交后至少这么多样本才敢判（防小样本噪声把好版本退掉） */
    internal const val MIN_AFTER = 5
    /** 提交前至少这么多样本才有对照基线 */
    internal const val MIN_BEFORE = 3
    /** 质量分均分下滑达到这个幅度才回滚 */
    internal const val DROP_THRESHOLD = 10.0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 回滚判据（纯函数，可单测）：提交后均分比提交前掉够多、两段样本都够才回滚。
     */
    internal fun shouldRollback(
        avgBefore: Double,
        avgAfter: Double,
        nBefore: Int,
        nAfter: Int,
    ): Boolean {
        if (nBefore < MIN_BEFORE || nAfter < MIN_AFTER) return false
        return avgBefore - avgAfter >= DROP_THRESHOLD
    }

    /** 按时间点把样本切成"之前 / 之后"（纯函数） */
    internal fun splitByTs(samples: List<Pair<Int, Long>>, pivotTs: Long): Pair<List<Int>, List<Int>> {
        val before = samples.filter { it.second < pivotTs }.map { it.first }
        val after = samples.filter { it.second >= pivotTs }.map { it.first }
        return before to after
    }

    /** 均分（纯函数）；空集返回 0 */
    internal fun avg(xs: List<Int>): Double = if (xs.isEmpty()) 0.0 else xs.sum().toDouble() / xs.size

    /** 解析提示词资产 key（纯函数）：`prompt:session:<id>` / `prompt:group:<id>` → (scope, targetId)；非法返回 null */
    internal fun parsePromptKey(key: String): Pair<String, String>? {
        if (!key.startsWith("prompt:")) return null
        val rest = key.removePrefix("prompt:")
        val scope = when {
            rest.startsWith("session:") -> "session"
            rest.startsWith("group:") -> "group"
            else -> return null
        }
        val id = rest.removePrefix("$scope:").trim()
        if (id.isEmpty()) return null
        return scope to id
    }

    /**
     * 启动时调用（[com.rokidlab.phone.app.LabApplication]）：24h 节流 → 后台复盘。
     * 任何异常静默（度量/复盘失败绝不能变成启动故障点）。
     */
    fun maybeRun(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_REVIEW, 0L) < INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_REVIEW, now).apply()
        scope.launch {
            runCatching { review(ctx) }.onFailure { e ->
                Log.w(TAG, "review failed (silent): ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * 复盘一次：检查所有自动技能、自动工具、工作流模板与提示词追加段，显著下滑的退回上一版。
     * 返回被回滚的 key 列表。同步执行（已在后台线程，可测）。
     */
    fun review(context: Context): List<String> {
        val out = mutableListOf<String>()
        // ① 自动技能：由 CapabilityPruner 名单界定（内置/手装技能不在里面）
        CapabilityPruner.autoSkillNames(context).forEach { name ->
            runCatching {
                val key = "skill:$name"
                val chain = AssetVersionStore.chain(context, key) ?: return@forEach
                if (chain.versions.size < 2) return@forEach
                val pivot = chain.versions.last().ts
                val (before, after) = splitByTs(QualitySampleStore.capabilitySamples(context, key), pivot)
                if (!shouldRollback(avg(before), avg(after), before.size, after.size)) return@forEach
                val prev = chain.versions[chain.versions.size - 2].content
                val res = SkillRegistry.installFromMarkdown(context, prev)
                if (res.success) {
                    AssetVersionStore.commit(context, key, prev, "auto-rollback (quality ${avg(before)}→${avg(after)})")
                    out.add(key)
                    Log.i(TAG, "rolled back $key: ${avg(before)} -> ${avg(after)}")
                }
            }.onFailure { Log.w(TAG, "skill review $name failed: ${it.message}") }
        }
        // ② 自动工具
        AutoToolStore.list(context).forEach { t ->
            runCatching {
                val key = "tool:${t.name}"
                val chain = AssetVersionStore.chain(context, key) ?: return@forEach
                if (chain.versions.size < 2) return@forEach
                val pivot = chain.versions.last().ts
                val (before, after) = splitByTs(QualitySampleStore.capabilitySamples(context, key), pivot)
                if (!shouldRollback(avg(before), avg(after), before.size, after.size)) return@forEach
                val prevJson = chain.versions[chain.versions.size - 2].content
                val prev = AutoToolStore.fromSnapshot(prevJson) ?: return@forEach
                if (AutoToolStore.put(context, prev)) {
                    AssetVersionStore.commit(context, key, prevJson, "auto-rollback (quality ${avg(before)}→${avg(after)})")
                    out.add(key)
                    Log.i(TAG, "rolled back $key: ${avg(before)} -> ${avg(after)}")
                }
            }.onFailure { Log.w(TAG, "tool review ${t.name} failed: ${it.message}") }
        }
        if (out.any { it.startsWith("tool:") }) {
            runCatching { AutoToolRuntime.publish(context) }
        }
        // ③ 工作流模板（快照只存步骤 DAG；回滚只退步骤，保留现值描述与命中统计）
        WorkflowTemplateStore.list(context).forEach { t ->
            runCatching {
                val key = "workflow:${t.name}"
                val chain = AssetVersionStore.chain(context, key) ?: return@forEach
                if (chain.versions.size < 2) return@forEach
                val pivot = chain.versions.last().ts
                val (before, after) = splitByTs(QualitySampleStore.capabilitySamples(context, key), pivot)
                if (!shouldRollback(avg(before), avg(after), before.size, after.size)) return@forEach
                val prevSnap = chain.versions[chain.versions.size - 2].content
                val prevSteps = WorkflowTemplateStore.parseStepsFromSnapshot(prevSnap) ?: return@forEach
                val cur = WorkflowTemplateStore.find(context, t.name) ?: return@forEach
                if (WorkflowTemplateStore.put(context, cur.copy(steps = prevSteps))) {
                    AssetVersionStore.commit(context, key, prevSnap, "auto-rollback (quality ${avg(before)}→${avg(after)})")
                    out.add(key)
                    Log.i(TAG, "rolled back $key: ${avg(before)} -> ${avg(after)}")
                }
            }.onFailure { Log.w(TAG, "workflow review ${t.name} failed: ${it.message}") }
        }
        // ④ 提示词追加段（只有 PromptPatch 采纳过的才有版本链与名单）
        PromptPatch.trackedKeys(context).forEach { key ->
            runCatching {
                val chain = AssetVersionStore.chain(context, key) ?: return@forEach
                if (chain.versions.size < 2) return@forEach
                val pivot = chain.versions.last().ts
                val (before, after) = splitByTs(QualitySampleStore.capabilitySamples(context, key), pivot)
                if (!shouldRollback(avg(before), avg(after), before.size, after.size)) return@forEach
                val parsed = parsePromptKey(key) ?: return@forEach
                val (scope, targetId) = parsed
                val expected = chain.versions.last().content
                val prev = chain.versions[chain.versions.size - 2].content
                // restore 内部核对"现值仍是最新版"（用户后来手改过就不覆盖），并切主线程写入
                if (PromptPatch.restore(context, scope, targetId, expected, prev)) {
                    AssetVersionStore.commit(
                        context, key, prev, "auto-rollback (quality ${avg(before)}→${avg(after)})",
                    )
                    out.add(key)
                    Log.i(TAG, "rolled back $key: ${avg(before)} -> ${avg(after)}")
                }
            }.onFailure { Log.w(TAG, "prompt review $key failed: ${it.message}") }
        }
        return out
    }
}
