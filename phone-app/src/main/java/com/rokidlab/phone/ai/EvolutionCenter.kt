package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import java.util.Locale

/**
 * 能力进化·可观测中心（2026-12-18，补齐"看不见"的缺口）—— 设置页「能力进化」面板的数据层。
 *
 * ## 它聚合什么
 * 四类"会自动变的能力资产" + 它们的版本链与质量分：
 * - 自动技能（[CapabilityPruner.autoSkillNames] 名单，内置/手装不算）
 * - 自动工具（[AutoToolStore]）
 * - 工作流模板（[WorkflowTemplateStore]）
 * - 提示词追加段（[PromptPatch.trackedKeys]）
 * 质量分来自 [QualitySampleStore] 的能力归因样本（均分 + 样本数）。
 * 这里只读、只做"整条能力回滚到某版本 / 删除自动产物"两类显式用户操作；
 * 自动晋级/自动回滚仍分别由 [CapabilityGate.promote] / [CapabilityExperiment] 负责。
 *
 * ## 纪律
 * - 所有读取 runCatching 兜底（坏数据当空，面板打不开不能影响聊天）。
 * - 回滚 = 把目标版本内容写回资产，再在版本链追加一版（不删历史，可再回滚）。
 * - 手动删除/清空：自动技能限 [CapabilityPruner.autoSkillNames] 名单；自动工具限 [AutoToolStore]；
 *   工作流直接删模板；提示词是"清空该会话/分组附加提示词 + 取消追踪 + 清版本链"（不动用户手写
 *   的其它内容之外的机制，提案历史保留作审计）。删除/清空后一并移除该 key 的版本记录，
 *   避免资产重生时被旧链/旧样本误当"同一现版"。
 */
internal object EvolutionCenter {
    private const val TAG = "EvolutionCenter"

    data class VersionView(
        val v: Int,
        val ts: Long,
        val note: String,
        val current: Boolean,
        /** 内容是否与当前版一致（回滚链会产生多份同内容版本，这些版本再点"回滚"没有意义） */
        val sameAsCurrent: Boolean = false,
    )

    data class CapabilityView(
        val key: String,
        val kind: String,       // skill / tool / workflow / prompt
        val name: String,
        val summary: String,
        val hits: Int,
        val avgScore: Double,
        val sampleCount: Int,
        val versions: List<VersionView>,
        val deletable: Boolean,
    )

    data class SignatureView(
        val signature: String,
        val count: Int,
        val avg: Double,
        val last: Int,
    )

    data class Snapshot(
        val capabilities: List<CapabilityView>,
        val signatures: List<SignatureView>,
        val patches: List<PromptPatch.PatchEntry>,
    ) {
        val autoSkillCount: Int get() = capabilities.count { it.kind == "skill" }
        val autoToolCount: Int get() = capabilities.count { it.kind == "tool" }
        val workflowCount: Int get() = capabilities.count { it.kind == "workflow" }
        val promptCount: Int get() = capabilities.count { it.kind == "prompt" }
        val versionedCount: Int get() = capabilities.count { it.versions.size >= 2 }
    }

    /** key 前缀 → 资产类别（纯函数，可单测；未知返回空串） */
    internal fun kindOf(key: String): String = when {
        key.startsWith("skill:") -> "skill"
        key.startsWith("tool:") -> "tool"
        key.startsWith("workflow:") -> "workflow"
        key.startsWith("prompt:") -> "prompt"
        else -> ""
    }

    /** 质量分展示文案（纯函数，可单测）：无样本不装成 0 分（"不知道≠0"纪律） */
    internal fun qualityLabel(avg: Double, samples: Int): String =
        if (samples <= 0) "暂无质量样本"
        else String.format(Locale.US, "均分 %.1f（%d 次）", avg, samples)

    /** 收集面板全量数据（只读） */
    fun snapshot(context: Context): Snapshot {
        val ctx = context.applicationContext
        val out = mutableListOf<CapabilityView>()

        // ① 自动技能（只列自动产物名单）
        runCatching {
            val skills = SkillRegistry.listSkills(ctx).associateBy { it.name }
            CapabilityPruner.autoSkillNames(ctx).forEach { name ->
                val s = skills[name] ?: return@forEach
                out.add(buildCapability(ctx, "skill:$name", "skill", name, s.description, 0, deletable = true))
            }
        }.onFailure { Log.w(TAG, "snapshot skills failed: ${it.message}") }

        // ② 自动工具
        runCatching {
            AutoToolStore.list(ctx).forEach { t ->
                val shortName = t.name.removePrefix(ToolRegistry.AUTO_TOOL_PREFIX)
                out.add(buildCapability(ctx, "tool:${t.name}", "tool", shortName, t.description, t.hits, deletable = true))
            }
        }.onFailure { Log.w(TAG, "snapshot tools failed: ${it.message}") }

        // ③ 工作流模板
        runCatching {
            WorkflowTemplateStore.list(ctx).forEach { t ->
                out.add(
                    buildCapability(
                        ctx, "workflow:${t.name}", "workflow", t.name,
                        "${t.description}（${t.steps.size} 步）", t.hits, deletable = true,
                    )
                )
            }
        }.onFailure { Log.w(TAG, "snapshot workflows failed: ${it.message}") }

        // ④ 提示词追加段（只列 PromptPatch 采纳过的）
        runCatching {
            PromptPatch.trackedKeys(ctx).forEach { key ->
                val parsed = CapabilityExperiment.parsePromptKey(key) ?: return@forEach
                val (scope, targetId) = parsed
                val label = "${if (scope == "group") "分组" else "会话"} $targetId"
                out.add(buildCapability(ctx, key, "prompt", label, "采纳过的提示词偏好追加段", 0, deletable = true))
            }
        }.onFailure { Log.w(TAG, "snapshot prompts failed: ${it.message}") }

        // ⑤ 做法签名质量分（旧版本把 PTC 轮签名记成裸 "run_code"，修好后已不可能再产生，
        //    这类历史脏行不展示——它不对应任何真实做法）
        val sigs = runCatching {
            QualitySampleStore.signatureStats(ctx)
                .filter { it.first.isNotBlank() && it.first != com.rokidlab.phone.ai.ptc.PtcRunCode.RUN_CODE_NAME }
                .map { (sig, xs) ->
                    SignatureView(sig, xs.size, CapabilityExperiment.avg(xs), xs.lastOrNull() ?: 0)
                }
        }.getOrDefault(emptyList())

        // ⑥ 提示词提案历史（最近的在前）
        val patches = runCatching { PromptPatch.history(ctx).reversed() }.getOrDefault(emptyList())

        return Snapshot(out, sigs, patches)
    }

    private fun buildCapability(
        ctx: Context,
        key: String,
        kind: String,
        name: String,
        summary: String,
        hits: Int,
        deletable: Boolean,
    ): CapabilityView {
        val chain = runCatching { AssetVersionStore.chain(ctx, key) }.getOrNull()
        val cur = chain?.current ?: 0
        val curContent = chain?.currentContent
        val versions = chain?.versions.orEmpty().map { v ->
            VersionView(v.v, v.ts, v.note, v.v == cur, v.content == curContent)
        }
        val samples = runCatching { QualitySampleStore.capabilitySamples(ctx, key) }.getOrDefault(emptyList())
        return CapabilityView(
            key = key,
            kind = kind,
            name = name,
            summary = summary,
            hits = hits,
            avgScore = CapabilityExperiment.avg(samples.map { it.first }),
            sampleCount = samples.size,
            versions = versions,
            deletable = deletable,
        )
    }

    /**
     * 手动回滚到指定版本（把该版内容写回资产并追加为新版本）。返回给用户看的结果文本。
     * 提示词走 [PromptPatch.restore]（会核对现值仍是链上最新版，防止覆盖用户手改）。
     */
    fun rollback(context: Context, key: String, toVersion: Int): String {
        val ctx = context.applicationContext
        return runCatching {
            val chain = AssetVersionStore.chain(ctx, key) ?: return "没有版本记录，无法回滚。"
            val target = chain.versions.firstOrNull { it.v == toVersion } ?: return "未找到版本 v$toVersion。"
            if (target.v == chain.versions.last().v) return "已经是当前版本。"
            // 回滚是"把旧内容追加成一版"：v3/v4/… 这类回滚产物与本版常内容相同，
            // 对内容相同的版本再回滚只会平白推进一版（还会把最早的基线挤出 5 版窗口）。
            if (target.content == chain.versions.last().content) {
                return "当前内容已与 v$toVersion 一致，无需回滚。"
            }
            val ok = when (kindOf(key)) {
                "skill" -> {
                    val res = SkillRegistry.installFromMarkdown(ctx, target.content)
                    res.success
                }
                "tool" -> {
                    val t = AutoToolStore.fromSnapshot(target.content) ?: return "快照损坏，无法回滚。"
                    val put = AutoToolStore.put(ctx, t)
                    if (put) runCatching { AutoToolRuntime.publish(ctx) }
                    put
                }
                "workflow" -> {
                    val steps = WorkflowTemplateStore.parseStepsFromSnapshot(target.content)
                        ?: return "快照损坏，无法回滚。"
                    val name = key.removePrefix("workflow:")
                    val cur = WorkflowTemplateStore.find(ctx, name) ?: return "模板已不存在。"
                    WorkflowTemplateStore.put(ctx, cur.copy(steps = steps))
                }
                "prompt" -> {
                    val parsed = CapabilityExperiment.parsePromptKey(key) ?: return "无法解析提示词键。"
                    val (scope, targetId) = parsed
                    PromptPatch.restore(ctx, scope, targetId, chain.versions.last().content, target.content)
                }
                else -> return "未知的能力类型。"
            }
            if (!ok) return "回滚未生效（内容可能已被手动修改，或写入失败）。"
            AssetVersionStore.commit(ctx, key, target.content, "manual rollback→v${target.v}")
            "已回滚到 v$toVersion。"
        }.getOrElse { "回滚失败：${it.message}" }
    }

    /** 删除一条自动产物（只允许自动技能/自动工具）；返回结果文本 */
    fun delete(context: Context, key: String): String {
        val ctx = context.applicationContext
        return runCatching {
            when (kindOf(key)) {
                "skill" -> {
                    val name = key.removePrefix("skill:")
                    if (name !in CapabilityPruner.autoSkillNames(ctx)) return "只能删除自动炼出的技能。"
                    if (SkillRegistry.delete(ctx, name)) {
                        CapabilityPruner.forgetSkill(ctx, name)
                        AssetVersionStore.remove(ctx, key)
                        "已删除技能「$name」。"
                    } else "删除失败。"
                }
                "tool" -> {
                    val wire = key.removePrefix("tool:")
                    if (AutoToolStore.delete(ctx, wire)) {
                        runCatching { AutoToolRuntime.publish(ctx) }
                        AssetVersionStore.remove(ctx, key)
                        "已删除工具「$wire」。"
                    } else "删除失败。"
                }
                "workflow" -> {
                    val name = key.removePrefix("workflow:")
                    if (WorkflowTemplateStore.remove(ctx, name)) {
                        AssetVersionStore.remove(ctx, key)
                        "已删除工作流模板「$name」。"
                    } else "删除失败。"
                }
                "prompt" -> {
                    val parsed = CapabilityExperiment.parsePromptKey(key) ?: return "无法解析提示词键。"
                    val (scope, targetId) = parsed
                    PromptPatch.clearLive(ctx, scope, targetId)
                    PromptPatch.untrackKey(ctx, key)
                    AssetVersionStore.remove(ctx, key)
                    "已清空该${if (scope == "group") "分组" else "会话"}的附加提示词，并移除其版本记录。"
                }
                else -> "未知的能力类型。"
            }
        }.getOrElse { "删除失败：${it.message}" }
    }
}
