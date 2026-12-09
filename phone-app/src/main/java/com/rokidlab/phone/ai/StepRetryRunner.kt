package com.rokidlab.phone.ai

import android.content.Context
import android.os.SystemClock
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.approval.ApprovalGate
import com.rokidlab.phone.ai.approval.ToolDecision
import com.rokidlab.phone.ai.approval.ToolSource
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.util.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 失败步骤「单步重试」的执行编排（2026-12-08 C2，配合 [FailedStepRetry] 纯逻辑）。
 *
 * 一次重试的完整链路（全部在非主线程执行，结果由本对象切回主线程回填）：
 *  1. 从事件流按 callId 反查原始 name + args（[FailedStepRetry.findInvocation]）；
 *  2. **二次校验风险档**：过程卡是历史投影，可能被旧版本写进不该放行的工具 ——
 *     执行前再判一次 READ_ONLY，绝不信 UI 传进来的「可重试」结论（fail-closed）；
 *  3. 走 [ApprovalGate.preExecute]（[ToolSource.CONVERSATION]）——
 *     只读工具通常直接放行，但工具开关 / 分组收窄 / 限流闸门一个不少；
 *  4. [ToolRegistry.execute] 真正执行；
 *  5. 构造 `retry:` 前缀的结果步骤，[ChatStateHolder.upsertRetryResult] 定点写回原消息。
 *
 * ## 明确的边界
 * 重试结果**只回填过程卡**，不写事件流、不进模型上下文 —— 它不等于模型那次失败的调用。
 * 想让 AI 接着做，走整轮「重新生成」。
 */
internal object StepRetryRunner {

    /** 重试结果（UI 用它 toast 成功/失败原因） */
    sealed class Outcome {
        object Ok : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    /**
     * @param msgId 用户点重试的那条消息 id（回填目标）
     * @param step 失败的那一步（提供 key / 工具名）
     * @param records 当前会话事件流记录（由调用方按 sessionId 读出）
     * @param retryLabel 「手动重试」本地化前缀
     */
    suspend fun retry(
        context: Context,
        msgId: Long,
        step: AgentStep,
        records: List<SessionRecord>,
        retryLabel: String,
    ): Outcome = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val callId = FailedStepRetry.callIdOf(step.key)
        if (callId == null) {
            return@withContext Outcome.Failed(appCtx.getString(R.string.chat_step_retry_no_call_id))
        }
        val invocation = FailedStepRetry.findInvocation(records, callId)
        if (invocation == null) {
            return@withContext Outcome.Failed(appCtx.getString(R.string.chat_step_retry_no_args))
        }
        // ★ 二次校验：不信 UI 的可重试结论，按原始工具名当场再判一次
        if (!FailedStepRetry.isRetryable(step, riskOf = { ToolRiskMap.riskOf(it) }) ||
            ToolRiskMap.riskOf(invocation.name) != ToolRisk.READ_ONLY
        ) {
            LogCollector.w(TAG, "拒绝重试非只读工具: ${invocation.name}")
            return@withContext Outcome.Failed(appCtx.getString(R.string.chat_step_retry_not_readonly))
        }

        val args = try {
            JSONObject(invocation.args.ifBlank { "{}" })
        } catch (e: Exception) {
            return@withContext Outcome.Failed(
                appCtx.getString(R.string.chat_step_retry_bad_args, e.message ?: "")
            )
        }
        val decision = try {
            ApprovalGate.preExecute(ToolSource.CONVERSATION, invocation.name, args, context = appCtx)
        } catch (e: Throwable) {
            return@withContext Outcome.Failed(
                appCtx.getString(R.string.chat_step_retry_approval_failed, e.message ?: "")
            )
        }
        if (decision is ToolDecision.Deny) {
            return@withContext Outcome.Failed(decision.reason)
        }

        val t0 = SystemClock.elapsedRealtime()
        val (ok, result) = try {
            true to ToolRegistry.execute(appCtx, invocation.name, invocation.args.ifBlank { "{}" })
        } catch (e: Throwable) {
            false to (e.message ?: e.javaClass.simpleName
                ?: appCtx.getString(R.string.chat_step_retry_exec_failed))
        }
        val elapsed = SystemClock.elapsedRealtime() - t0

        val retryStep = FailedStepRetry.buildRetryStep(
            original = step,
            invocation = invocation,
            result = result,
            ok = ok,
            durationMs = elapsed,
            retryLabel = retryLabel,
        )
        com.rokidlab.phone.store.ChatStateHolder.upsertRetryResult(msgId, retryStep)

        if (ok) Outcome.Ok else Outcome.Failed(result)
    }

    private const val TAG = "StepRetryRunner"
}
