package com.rokidlab.phone.ai.session

import android.util.Log
import com.rokidlab.phone.ai.AgentInbox
import com.rokidlab.phone.ai.AgentStep
import com.rokidlab.phone.glasses.CxrLHiRokidSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * **通用无头入口**（阶段四 4a-3，2026-12-01）。
 *
 * 让 Agent 在**没有用户输入**的情况下跑一轮并拿回回复 —— 4a-1/4a-2 把内核的
 * 输出端（[AgentTurnSurface]）与输入端（[AgentTurnContext]）都参数化之后，
 * 「无头」只剩最后一件事：把 [com.rokidlab.phone.domain.AiConversationService.sendAiTextMessage]
 * 的**异步回调**包成一次**同步调用**。这个包装原先长在 TimerScheduler 里
 * （`requestAgentReply`，私用特例：强制只读 + latch 同步），本类把它提为
 * 通用入口，供三类调用方复用：
 *
 *  - **定时/主动派发**（TimerScheduler，现状）：只读工具白名单 + 忙时顺延 +
 *    失败通知 —— 本类落成后它只剩参数拼装；
 *  - **4b PTC 模式**：脚本执行引擎需要在轮内再起模型调用；
 *  - **4c Web/CLI 渲染端**：外部终端经 [TurnRequest.onDelta]/[TurnRequest.onTrace]
 *    流式消费过程与正文（`turnContext` 注入独立会话键）。
 *
 * ## 两条语义（从 TimerScheduler 原实现逐字继承）
 *
 *  - **顺延 ≠ 失败**：[AgentInbox.RESULT_DEFERRED] 落在 [TurnOutcome.deferred]，
 *    调用方据此走「任务已排队」分支而不是失败分支（否则忙时排队会被当成
 *    "无回复"发一条失败通知）；
 *  - **超时不清空已到手的回复**：`onReply` 与 `onResult` 是两条独立通道，
 *    回复先到、结果回执超时 —— 回复照旧返回（error 带 timeout 说明）。
 *
 * ⚠️ **事件流边界（4a-2 已定）**：本入口不触碰 `AgentSessionManager` 的单例绑定。
 * 默认 `recordHistory=false`（不 beginTurn、历史不注入、事件流零写入）；headless
 * 对话要有多轮记忆时由调用方显式传 `recordHistory=true`，此时事件流写进**当前绑定**
 * 的会话 —— 4c 渲染端接入独立会话事件流时需先解决绑定独占问题（见
 * [AgentTurnContext] 类注释）。
 *
 * 同步阻塞（latch await）—— 调用方自行放后台线程/协程（TimerScheduler 已在
 * `withContext(Dispatchers.IO)`）。[runTurnBy] 是纯 JVM 编排（无 Android API），
 * JVM 单测全覆盖；[runTurn] 只做 Android 侧接线与日志。
 */
object HeadlessAgentRunner {

    private const val TAG = "HeadlessAgentRunner"

    /** 默认超时：多轮只读工具 + 联网查询的正常量级（TimerScheduler 原值 90s） */
    const val DEFAULT_TIMEOUT_MS = 90_000L

    /**
     * 一轮无头执行的参数。缺省值 = TimerScheduler 现行特例的口径
     * （无人值守只读白名单 + 忙时顺延 + 不写会话记忆），TimerScheduler 调用方
     * 几乎不用传参；4b/4c 按需覆盖。
     */
    data class TurnRequest(
        /** 本轮输入（用户视角的 prompt，Agent 自主推理的任务描述） */
        val prompt: String,
        /** 同步等待上限；超时按「无回复（已到手的除外）」处理，不抛异常 */
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        /** 只装配无人值守只读白名单（见 ToolRegistry.schemasUnattended）；副作用工具物理缺席 */
        val readOnlyTools: Boolean = true,
        /** 是否记录到会话记忆/事件流（见类注释的事件流边界） */
        val recordHistory: Boolean = false,
        /** 先打断官方乐奇会话（无人值守轮不走完整 ASR 回注时的双响应规避） */
        val interruptOfficialFirst: Boolean = true,
        /** 眼镜端播报完成后保留回复在屏上 */
        val skipTtsAudioFinished: Boolean = true,
        /** 不在眼镜端重发 ASR_Result（官方 AI 无感知，杜绝双响应） */
        val showAsrResult: Boolean = false,
        /** 忙时顺延排队（不抢用户的在飞对话），见 [TurnOutcome.deferred] */
        val queueIfBusy: Boolean = true,
        /**
         * 本轮会话上下文（4a-2）：4c 渲染端的独立会话键 + 分组配置。
         * **null = UI 泳道键**（inbox/重复检测挂在当前 UI 会话上）——TimerScheduler
         * 的顺延链路必须保持 null：`AgentInbox.drainTurn` 会把非当前会话的排队项
         * 构造性丢弃，headless sid 的顺延项会被 UI 轮收尾排水时丢掉。
         */
        val turnContext: AgentTurnContext? = null,
        /**
         * 本轮渲染面端口（4a-1）。默认 [AgentTurnSurface.QUIET]（真 headless：
         * 不写全局 Compose 状态）；TimerScheduler 是「后台但可见」的混合泳道
         * （trace 走全局汇聚点进聊天窗，token 计量与过程卡同源）—— 它显式传
         * null 保持 UI 装配，行为与改造前逐字一致。
         */
        val surface: AgentTurnSurface? = AgentTurnSurface.QUIET,
        /** 回复正文流式增量回调（4c 外部终端的流式渲染通道） */
        val onDelta: ((String) -> Unit)? = null,
        /** 过程回调（思考/工具调用）；null 时走 App 级全局汇聚点 */
        val onTrace: ((AgentStep) -> Unit)? = null,
        /** 代际回调（抢占代际号分配后同步回传，一般无人头场景用不到） */
        val onGeneration: ((Long) -> Unit)? = null,
    )

    /**
     * 一轮无头执行的同步结果。
     *
     * 判定顺序（与 TimerScheduler 原实现的消费逻辑一致）：
     * 先看 [deferred]（顺延=任务已排队，不算失败也不算回复），
     * 再看 [hasReply]（null/blank = 无回复，调用方走失败分支），
     * [error] 只是诊断信息（send 异常 / 等待超时），不影响前两条判定。
     */
    data class TurnOutcome(
        /** 最终回复全文；null = 无回复（未开始 / 失败 / 超时且正文未到手） */
        val reply: String?,
        /** true = 撞上在飞对话已顺延排队（任务本身还在队列里，落地后会照常跑） */
        val deferred: Boolean,
        /** 诊断信息：`send failed: ...`（派发同步异常）/ `timeout after ...`（等待超时） */
        val error: String? = null,
    ) {
        /** 有可用的回复正文（null 或纯空白都算没有） */
        val hasReply: Boolean get() = !reply.isNullOrBlank()
    }

    /**
     * 跑一轮无头推理并**同步**返回结果。
     *
     * Android 侧接线：把 [TurnRequest] 翻译成 `sendAiTextMessage` 的参数表
     * （回调闭包），编排主体在 [runTurnBy]。异常/超时只落在 [TurnOutcome.error]，
     * 不向调用方抛。
     */
    fun runTurn(session: CxrLHiRokidSession, request: TurnRequest): TurnOutcome {
        val outcome = runTurnBy(
            request = request,
            send = { onResult, onReply ->
                session.sendAiTextMessage(
                    text = request.prompt,
                    onResult = onResult,
                    onReply = onReply,
                    interruptOfficialFirst = request.interruptOfficialFirst,
                    skipTtsAudioFinished = request.skipTtsAudioFinished,
                    showAsrResult = request.showAsrResult,
                    recordHistory = request.recordHistory,
                    onDelta = request.onDelta,
                    onTrace = request.onTrace,
                    readOnlyTools = request.readOnlyTools,
                    onGeneration = request.onGeneration,
                    queueIfBusy = request.queueIfBusy,
                    turnContext = request.turnContext,
                    surface = request.surface,
                )
            },
        )
        if (outcome.deferred) {
            Log.i(TAG, "runTurn: deferred behind active conversation (queued, will run after)")
        }
        outcome.error?.let { Log.w(TAG, "runTurn: $it") }
        return outcome
    }

    /**
     * 纯 JVM 编排核心：latch 把异步回调转成同步结果。
     *
     * 从 TimerScheduler.requestAgentReply 逐字搬迁（判定顺序、超时不清回复、
     * 顺延标记、send 异常即失败），只把 `out.get()` 换成 [TurnOutcome] 三元组。
     * 无 Android API —— JVM 单测全覆盖（[HeadlessAgentRunnerTest]）。
     *
     * @param send 派发动作；参数为内核的两个回调（结果回执 / 回复全文）。
     *   同步抛出的异常按「派发失败」处理（deferred=false，error 带原因）。
     */
    internal fun runTurnBy(
        request: TurnRequest,
        send: (
            onResult: (Boolean, String?) -> Unit,
            onReply: (String) -> Unit,
        ) -> Unit,
    ): TurnOutcome {
        val latch = CountDownLatch(1)
        val out = AtomicReference<String?>(null)
        val deferred = AtomicBoolean(false)
        try {
            send(
                { _, err ->
                    // 顺延 ≠ 失败：任务没跑但也没错，跑完会照常执行。
                    if (err == AgentInbox.RESULT_DEFERRED) {
                        deferred.set(true)
                    }
                    latch.countDown()
                },
                { r -> out.set(r) },
            )
        } catch (e: Throwable) {
            return TurnOutcome(
                reply = null,
                deferred = false,
                error = "send failed: ${e.message}",
            )
        }
        val timedOut = !latch.await(request.timeoutMs, TimeUnit.MILLISECONDS)
        return TurnOutcome(
            reply = out.get(),
            deferred = deferred.get(),
            // 超时不清空已到手的回复（onReply 与 onResult 是两条独立通道）
            error = if (timedOut) "timeout after ${request.timeoutMs}ms" else null,
        )
    }
}
