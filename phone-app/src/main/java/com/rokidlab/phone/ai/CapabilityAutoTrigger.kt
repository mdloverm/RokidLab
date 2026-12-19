package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.session.TurnEndReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 能力自动触发器（进化二期）—— 框架在"反复成功"后**自动**炼能力，不再只靠模型主动调
 * `forge_capability`。
 *
 * ## 为什么不判"单次成功"
 * "这轮算不算成功"极难判定（部分成功 / 用户中途改需求 / 工具返回成功但结果是错的）。
 * 借鉴教训库的 [LongTermMemoryManager.RECORD_TOOL_FAILURE] 对称思路：**同类成功重复 N 次**
 * 才炼一次 —— 偶发成功不写，反复做成同一类事才固化为能力。判据全部是框架可观测的硬信号
 * （终态 COMPLETED、工具数、失败数、签名），不读语义，不猜用户意图。
 *
 * ## 触发链（唯一入口 [onTurnSettled]）
 * 回合成功结算 → [shouldForge] 判据 → [bumpAndCheck] 计数达阈 → 清计数 → 异步
 * [CapabilityForge.forgeFromSkeleton]（复用一期管线：清洗/提炼/三道门/分流落盘，零分叉）。
 *
 * ## 安全纪律
 * - 只在云端档炼：本地模型小窗口 + 慢首字，收益盖不住开销（与 [CapabilityDistiller] 同判据）。
 * - 提炼失败 / 门控不过 → 静默跳过，绝不变成对话故障点。
 * - 轨迹素材取"工具名 + 参数骨架"，经 [CapabilityForge.skeletonize] 清洗；外部正文不进产物。
 * - 全程 [scope] 后台执行，`onTurnSettled` 同步返回，不阻塞回合落地。
 */
internal object CapabilityAutoTrigger {
    private const val TAG = "CapabilityAutoTrigger"
    private const val PREFS = "capability_auto_trigger"

    /** 同一工具序列签名累计多少次"干净成功"才自动炼一次（比教训侧更保守） */
    internal const val SUCCESS_THRESHOLD = 3
    /** 参与提炼的工具数下限：单工具不值得炼，最多 8 个（再多是发散探索，不是可复用做法） */
    internal const val MIN_TOOLS = 2
    internal const val MAX_TOOLS = 8
    /** 签名计数器的存活期：30 天没再出现就自然归零（避免跨月旧成功凑数） */
    private const val SIGNATURE_TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** 单线程 + Supervisor：一个提炼失败不影响后续；不与 UI / 主循环抢线程 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 一次干净回合的工具轨迹素材（只留工具名 + 参数骨架，不含结果正文） */
    data class Trace(
        val toolNames: List<String>,
        val argSkeletons: List<String>,
    )

    /**
     * 成功判据（纯函数，可单测）。全部是框架硬信号，不读模型回复语义。
     *
     * @param reason 回合终态：只有 COMPLETED 算成功
     * @param localLight 本地轻量档：不炼
     * @param hadFailedTool 本轮是否有工具最终失败（失败过就不炼，避免把试错写进能力）
     * @param trace 本轮工具轨迹
     */
    internal fun shouldForge(
        reason: TurnEndReason,
        localLight: Boolean,
        hadFailedTool: Boolean,
        trace: Trace,
    ): Boolean {
        if (reason != TurnEndReason.COMPLETED) return false
        if (localLight) return false
        if (hadFailedTool) return false
        // 控制类伪工具与 PTC 的 run_code 容器不算"做法"：它们不改变外部世界，凑数只会稀释签名。
        // 口径统一在"有效工具"上（PTC 轮外层只有 run_code，真正做法是程序内嵌套派发的工具，
        // 由 AgentTurn.ptcDispatchStart 记进本轮轨迹）——同一做法不论是否走 PTC 签名一致。
        val meaningful = trace.toolNames.filterNot { it in CONTROL_TOOLS }
        return meaningful.size in MIN_TOOLS..MAX_TOOLS
    }

    /**
     * 控制类工具：不进能力签名（问用户 / 计划 / 技能加载 / 记忆 / 锻造 / 模板 / 提示词提案本身），
     * 外加 PTC 的 `run_code` 容器（它只是派发壳，真正调用的是程序内嵌套派发的工具）。
     */
    private val CONTROL_TOOLS = setOf(
        "ask_user", "update_plan", "load_skill", "load_skill_section", "list_skills",
        "manage_memory", LongTermMemoryManager.TOOL_NAME, CapabilityForge.TOOL_NAME,
        WorkflowTemplateStore.TOOL_APPLY, PromptPatch.TOOL_NAME,
        com.rokidlab.phone.ai.ptc.PtcRunCode.RUN_CODE_NAME,
    )

    /** 不同有效工具数达到该值 ⇒ 自动路径炼成工作流模板（顺序本身就是可复用的多步做法） */
    internal const val WORKFLOW_MIN_TOOLS = 3

    /**
     * 自动提炼选形（纯函数，可单测）：多步有序做法（≥ [WORKFLOW_MIN_TOOLS] 个不同有效工具）⇒
     * [CapabilityCandidate.Kind.WORKFLOW]（步骤模板，下次 apply_workflow_template 直接铺计划）；
     * 短序列（2 个工具）⇒ [CapabilityCandidate.Kind.SKILL]（步骤说明书）。
     * 自动路径**不产 TOOL**：不凭后台轨迹直接往工具箱塞可执行脚本（那是模型主动 forge 的选择）。
     */
    internal fun autoKindOf(trace: Trace): CapabilityCandidate.Kind {
        val distinct = meaningfulTools(trace).distinct()
        return if (distinct.size >= WORKFLOW_MIN_TOOLS) {
            CapabilityCandidate.Kind.WORKFLOW
        } else {
            CapabilityCandidate.Kind.SKILL
        }
    }

    /** 本轮有效工具名（按出现顺序，剔除控制类伪工具） */
    private fun meaningfulTools(trace: Trace): List<String> =
        trace.toolNames.filterNot { it in CONTROL_TOOLS }

    /**
     * 工具序列签名（纯函数）：有意义的工具名按**出现顺序**去重后 join。
     * 顺序是"做法"的一部分（先查再发 ≠ 先发再查），所以不排序；同名重复调用只算一次。
     */
    internal fun signatureOf(toolNames: List<String>): String =
        toolNames.filterNot { it in CONTROL_TOOLS }
            .distinct()
            .joinToString("→")

    /**
     * 计数 + 阈值判定：同一签名累计达 [SUCCESS_THRESHOLD] 返回 true 并清零；否则返回 false。
     * 每个签名带时间戳，超过 [SIGNATURE_TTL_MS] 自动失效（跨月的旧成功不凑数）。
     * 纯逻辑抽成 [countReached] 便于单测，这里只做 prefs 读写。
     */
    internal fun bumpAndCheck(context: Context, signature: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (signature.isEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val state = runCatching { JSONObject(prefs.getString(KEY_SIGNATURES, "{}").orEmpty()) }
            .getOrElse { JSONObject() }
        val prev = state.optJSONObject(signature)
        val count = if (prev == null || nowMs - prev.optLong("ts") > SIGNATURE_TTL_MS) {
            1
        } else {
            prev.optInt("n") + 1
        }
        val reached = countReached(count)
        if (reached) {
            state.remove(signature)              // 炼一次就清零：避免每次成功都重复炼
        } else {
            state.put(signature, JSONObject().put("n", count).put("ts", nowMs))
        }
        prefs.edit().putString(KEY_SIGNATURES, state.toString()).apply()
        return reached
    }

    /** 阈值判定（纯函数，可单测） */
    internal fun countReached(count: Int): Boolean = count >= SUCCESS_THRESHOLD

    private const val KEY_SIGNATURES = "signatures"

    /**
     * 回合结算入口：**所有 COMPLETED 回合的必经之路** [settleTurnOutcome] 调用。
     * 同步返回，提炼在后台进行。
     *
     * @param hadFailedTool 由主循环传入"本轮是否有工具最终失败"（失败钩子已在那两处记录）
     */
    fun onTurnSettled(
        context: Context,
        reason: TurnEndReason,
        localLight: Boolean,
        hadFailedTool: Boolean,
        trace: Trace,
    ) {
        if (!shouldForge(reason, localLight, hadFailedTool, trace)) return
        val signature = signatureOf(trace.toolNames)
        if (signature.isEmpty()) return
        if (!bumpAndCheck(context.applicationContext, signature)) return

        val skeleton = buildSkeleton(trace)
        val kind = autoKindOf(trace)
        val appCtx = context.applicationContext
        scope.launch {
            runCatching {
                // 复用一期唯一入口：清洗 → 提炼 → 门控/晋级 → skill/workflow 落盘，零分叉
                CapabilityForge.forgeFromSkeleton(appCtx, skeleton, kind = kind)
            }.onFailure { e ->
                Log.w(TAG, "auto forge failed (silent): ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** 轨迹 → 骨架文本（纯函数，可单测）：只有工具名 + 参数骨架 + 成功标记 */
    internal fun buildSkeleton(trace: Trace): String = buildString {
        val meaningful = trace.toolNames.indices.filter { trace.toolNames[it] !in CONTROL_TOOLS }
        meaningful.forEach { i ->
            val name = trace.toolNames[i]
            val args = trace.argSkeletons.getOrNull(i).orEmpty()
            append("$name($args) → 成功\n")
        }
    }.trim()

    /** 清空计数（设置页"重置进化统计"或用户删库时调用） */
    fun reset(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_SIGNATURES).apply()
    }
}
