package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.session.PtcDispatchStart
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.ToolCall

/**
 * 失败步骤的「单步重试」纯逻辑（2026-12-08 C2）。
 *
 * ## 边界（务必先读，决定了这个功能的定位）
 * 单步重试的结果**不进模型上下文**：事件流里那次失败的 `ToolResult` 已是既成历史，
 * 手动重放只是让用户确认「这一步到底能不能成」。要 AI 接着往下做，得走整轮「重新生成」。
 * 因此重试结果以**新的一行**回填过程卡（原失败行保留），并标注「手动重试」，
 * 绝不伪造一条 `ToolResult` 混进事件流去冒充模型的调用。
 *
 * ## 安全判据（用户 2026-12-08 拍板：只对只读工具开放）
 * [isRetryable] 只放行 `ToolRisk.READ_ONLY` 失败步骤 —— 副作用工具失败常常是
 * 「命令已送达、回执丢失」，重放会造成重复拨号/重复推送，不能因为入口在 UI 上就绕过这条。
 * 风险档从 [ToolRegistry] 现成的声明里读，不另造清单。
 *
 * ## 为什么是纯函数
 * 反查参数与判定都不碰 Android Context，可在 JVM 单测里直接覆盖；
 * 真正的执行（审批闸门 + ToolRegistry.execute）由调用方在非主线程完成。
 */
internal object FailedStepRetry {

    /** 一次可重放调用的三要素：工具名 + 原始参数（从事件流反查） */
    data class Invocation(val name: String, val args: String)

    /**
     * 从步骤 key 反解模型侧的 callId。
     *
     * - 普通工具：`tool:<callId>` → `<callId>`
     * - PTC 内层：`ptc:<外层callId>:<内层callId>` → `<内层callId>`
     *   （内层 callId 自身形如 `call_x:ptc:1` 带冒号，所以只按**第一个**冒号切，
     *    与 [AgentStep.runSubParentOf] 同一纪律）
     */
    internal fun callIdOf(key: String): String? {
        if (key.startsWith(AgentStep.RUN_SUB_KEY_PREFIX)) {
            val rest = key.substring(AgentStep.RUN_SUB_KEY_PREFIX.length)
            val sep = rest.indexOf(':')
            return if (sep > 0) rest.substring(sep + 1).takeIf { it.isNotBlank() } else null
        }
        if (key.startsWith(TOOL_KEY_PREFIX)) {
            return key.substring(TOOL_KEY_PREFIX.length).takeIf { it.isNotBlank() }
        }
        return null
    }

    /**
     * 是否可单步重试：
     * - 必须是 [AgentStep.Kind.TOOL] 且状态为 [AgentStep.State.FAILED]；
     * - 工具名非空，且风险档为 [ToolRisk.READ_ONLY]（副作用工具一律不放行）。
     *
     * @param riskOf 风险档查询（注入以便 JVM 单测不依赖 Android 注册表）
     */
    internal fun isRetryable(
        step: AgentStep,
        riskOf: (String) -> ToolRisk = { ToolRiskMap.riskOf(it) },
    ): Boolean {
        if (step.kind != AgentStep.Kind.TOOL) return false
        if (step.state != AgentStep.State.FAILED) return false
        val name = step.title
        if (name.isBlank()) return false
        return riskOf(name) == ToolRisk.READ_ONLY
    }

    /**
     * 从事件流按 callId 反查原始工具调用（重放的数据源）。
     *
     * 同时认两种调用：
     * - 普通工具 [ToolCall]（`callId` / `name` / `args`）
     * - PTC 内层 [PtcDispatchStart]（`subCallId` / `name` / `args`）
     *
     * 倒序查找：同 callId 若因重试出现多次，取**最后**一次的参数（与 UI 上显示的
     * 那条步骤最接近）。找不到返回 null —— 调用方据此禁用重试入口，而不是拿空参数去跑。
     */
    internal fun findInvocation(records: List<SessionRecord>, callId: String): Invocation? {
        if (callId.isBlank()) return null
        for (i in records.indices.reversed()) {
            when (val event = records[i].event) {
                is ToolCall -> if (event.callId == callId) {
                    return Invocation(event.name, event.args)
                }
                is PtcDispatchStart -> if (event.subCallId == callId) {
                    return Invocation(event.name, event.args)
                }
                else -> Unit
            }
        }
        return null
    }

    /**
     * 构造「手动重试」的结果步骤：复用 [AgentStep.tool] 保证 detail/命令卡/产物口径同源，
     * 只换 key（`retry:<原key>`）避免覆盖原失败行，并在 detail 前标注「手动重试」。
     *
     * @param original 原失败步骤（提供工具名、展示契约）
     * @param invocation 反查到的原始参数
     * @param result 重放结果文本（成功=工具返回；失败=异常信息）
     * @param ok 是否成功
     * @param durationMs 实际耗时
     * @param retryLabel 「手动重试」前缀文案（由调用方本地化传入）
     */
    internal fun buildRetryStep(
        original: AgentStep,
        invocation: Invocation,
        result: String,
        ok: Boolean,
        durationMs: Long,
        retryLabel: String,
    ): AgentStep {
        val step = AgentStep.tool(
            callId = retryCallId(original.key),
            name = invocation.name,
            state = if (ok) AgentStep.State.OK else AgentStep.State.FAILED,
            argsRaw = invocation.args,
            result = result,
            durationMs = durationMs,
            presentation = ToolRegistry.presentationOf(invocation.name),
        )
        val detail = if (step.detail.isBlank()) retryLabel else "$retryLabel · ${step.detail}"
        return step.copy(key = RETRY_KEY_PREFIX + original.key, detail = detail)
    }

    /** 重试步骤用一个独立且稳定的 callId（同一步重复点重试会覆盖上一次重试结果，符合预期） */
    private fun retryCallId(originalKey: String): String = "retry:$originalKey"

    private const val TOOL_KEY_PREFIX = "tool:"
    private const val RETRY_KEY_PREFIX = "retry:"
}
