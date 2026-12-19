package com.rokidlab.phone.ai.session

import com.rokidlab.phone.ai.ChatMessage
import com.rokidlab.phone.ai.TokenUsage
import com.rokidlab.phone.ai.compaction.CompactionResult
import com.rokidlab.phone.ai.compaction.CompactionTrigger

/**
 * 一轮对话的**记录句柄**（由 [AgentSessionStore.beginTurn] 产出）。
 *
 * ★ 为什么是一个句柄而不是"在全局单例上按轮号记"：句柄在创建的瞬间就**抓住了那个会话说**，
 *   所以"生成到一半用户切到别的会话"不会把这一轮的事件写进新会话的时间线。
 *   改造前 `AgentSessionManager` 是一个全局单例，切会话不改变它的记忆 ——
 *   真机症状就是「切到另一个会话，AI 还记得上一个会话聊了什么」。
 *
 * ★ 为什么把 `historyForRequest()` 也挂在这里：请求装配必须读**同一份**会话，
 *   而"读哪个会话"与"写哪个会话"必须是同一个答案，否则事件流与请求各说各话。
 *
 * 生命周期：`beginTurn` → 若干 `userMessage`/`toolCall`/`toolResult`/`contextInject`/`attempt`
 * → 恰好一次 `finish`。`finish` 之后的调用不会报错，但也不会再产生新的可见历史。
 */
internal class AgentTurn internal constructor(
    private val store: AgentSessionStore,
    /** 本轮轮号（由 [AgentSessionStore.beginTurn] 唯一分配） */
    val turn: Int,
    /** 本轮用户输入的来源（落进 [UserMessage]，供回溯"这句是说的还是打的"） */
    val source: MessageSource,
) {

    // ===== 本轮的模型调用成本（累加，收尾时落到 [TurnEnd] 上）=====
    private var promptTotal = 0
    private var completionTotal = 0
    /** 前缀缓存命中的输入 token 合计（2026-09-26 P0，随 [TurnEnd] 落盘供面板展示） */
    private var cacheHitTotal = 0
    private var cacheHitSeen = false

    /** 服务端**至少给过一次** usage 才报数字；一次都没给就保持 null（不知道，不是 0） */
    private var usageSeen = false
    private var modelCalls = 0

    // ===== 能力自动触发的本轮轨迹（进化二期，纯内存，不落事件流）=====
    // 只留工具名 + 参数 key 骨架，绝不存参数值/结果正文（外部内容不进提炼，防注入）。
    // AgentTurn 每轮一个实例 ⇒ 天然按 turn 隔离；只被生成线程读写（同 TurnExecContext 纪律）。
    private val forgeToolNames = mutableListOf<String>()
    private val forgeArgSkeletons = mutableListOf<String>()
    private val forgeFailedTools = mutableSetOf<String>()
    // P3 归因（2026-12-18）：本轮用到了哪些"能力资产"（技能 / 自动工具）——
    // 供后台复盘对比"某版本提交前后"的质量，给自动回滚一个客观依据。
    private val forgeCapabilities = LinkedHashSet<String>()

    /** 本轮是否出现过工具最终失败（自动提炼的"成功判据"之一） */
    internal fun hasFailedTool(): Boolean = forgeFailedTools.isNotEmpty()

    /** 本轮用到的能力 key（`skill:<名>` / `tool:<wireName>`），归因给度量样本用 */
    internal fun capabilityKeys(): List<String> = forgeCapabilities.toList()

    /**
     * 标记本轮用到了某个"能力资产"（由准备阶段调用，如本轮带着的提示词追加段）；
     * 只记名字不记内容。与 [capabilityOf] 一样是纯归因，不改变任何行为。
     */
    internal fun noteCapability(key: String) {
        if (key.isNotBlank()) forgeCapabilities.add(key)
    }

    /** 从工具调用归因能力 key（纯观察，不改变任何行为） */
    private fun capabilityOf(name: String, args: String): String? {
        if (name == "load_skill" || name == "load_skill_section") {
            val n = runCatching { org.json.JSONObject(args).optString("name").trim() }.getOrNull()
            if (!n.isNullOrEmpty()) return "skill:$n"
        }
        if (name == com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY) {
            // 套用模板也算"用到该能力"：name 留空是列清单，不归因到任何模板
            val n = runCatching { org.json.JSONObject(args).optString("name").trim() }.getOrNull()
            if (!n.isNullOrEmpty()) return "workflow:$n"
        }
        if (name.startsWith(com.rokidlab.phone.ai.ToolRegistry.AUTO_TOOL_PREFIX)) return "tool:$name"
        return null
    }

    /**
     * 本轮的质量采样信号（度量底座，2026-12-18）。只读上面已有的计数字段，零行为变更。
     * 与 [finish] 用同一套 usageSeen 纪律：服务端没给 usage 就不填 token 字段。
     * 终态由调用方传入（本句柄不重复判定，避免两处口径分叉）。
     */
    internal fun qualitySignals(reason: com.rokidlab.phone.ai.session.TurnEndReason) =
        com.rokidlab.phone.ai.CapabilityEvaluator.Sample(
            reason = reason,
            hadFailedTool = hasFailedTool(),
            usageSeen = usageSeen,
            modelCalls = modelCalls,
            promptTokens = promptTotal.toLong(),
            cacheHitTokens = cacheHitTotal.toLong(),
        )

    /** 本轮做法签名（度量采样与自动提炼同款口径，避免两套签名） */
    internal fun forgeSignature(): String =
        com.rokidlab.phone.ai.CapabilityAutoTrigger.signatureOf(forgeToolNames)

    /** 交给 [com.rokidlab.phone.ai.CapabilityAutoTrigger] 的本轮轨迹快照 */
    internal fun forgeTrace(): com.rokidlab.phone.ai.CapabilityAutoTrigger.Trace =
        com.rokidlab.phone.ai.CapabilityAutoTrigger.Trace(forgeToolNames.toList(), forgeArgSkeletons.toList())

    /** 标记某工具本轮最终失败（由 executeToolInTurn 的失败钩子调用） */
    internal fun markToolFailed(name: String) {
        forgeFailedTools.add(name)
    }

    /** 本轮用户说了什么 —— **轮次一开始就落盘**，这样进程被杀也不会丢掉"用户问了什么" */
    fun userMessage(text: String) = store.appendUserMessage(turn, text, source)

    /** 本轮注入到提示词的上下文（长期记忆 / 知识库 / 技能清单 / 续做任务 / 预算说明） */
    fun contextInject(origin: String, content: String?) =
        store.appendContextInject(turn, origin, content.orEmpty())

    fun toolCall(callId: String, name: String, args: String) {
        store.appendToolCall(turn, callId, name, args)
        // 能力自动触发（二期）：只记工具名 + 参数 key 骨架，不记 value（value 可能含外部正文）。
        forgeToolNames.add(name)
        forgeArgSkeletons.add(argKeySkeleton(args))
        // P3 归因：本轮用到了哪个技能 / 自动工具（只记名字，不记内容）
        capabilityOf(name, args)?.let { forgeCapabilities.add(it) }
    }

    /** 参数骨架：只取 JSON 顶层 key 名，逗号分隔；非法/空参数返回空串。纯函数。 */
    private fun argKeySkeleton(args: String): String = runCatching {
        if (args.isBlank()) return@runCatching ""
        org.json.JSONObject(args).keys().asSequence().toList().sorted().joinToString(",")
    }.getOrDefault("")

    fun toolResult(callId: String, name: String, content: String) =
        store.appendToolResult(turn, callId, name, content)

    /**
     * 记一次 **PTC 程序的嵌套派发开始**（4b-3，DSH `tool/ptc-dispatch-start` 同源）。
     *
     * 走 [toolCall] 同款句柄纪律（本轮句柄而非全局单例）：切会话不串流。
     * 刻意不落 [toolCall] —— 嵌套事件不进模型历史，见 [PtcDispatchStart]。
     */
    fun ptcDispatchStart(parentCallId: String, subCallId: String, name: String, args: String) {
        store.appendPtcDispatchStart(turn, parentCallId, subCallId, name, args)
        // 能力进化（2026-12-18 修）：PTC 轮模型外层只直接调 `run_code`，真正的"做法"是程序内
        // 嵌套派发的工具序列。这里按派发顺序记进本轮能力轨迹（与顶层 toolCall 同口径：只记
        // 工具名 + 参数 key 骨架，不记参数值）；否则 PTC 轮轨迹永远只有 ["run_code"]，
        // 自动提炼因有效工具数<2 永不触发、质量签名全塌成 "run_code"、技能/自动工具归因全丢。
        forgeToolNames.add(name)
        forgeArgSkeletons.add(argKeySkeleton(args))
        capabilityOf(name, args)?.let { forgeCapabilities.add(it) }
    }

    /** 记一次 **PTC 嵌套派发的结果**（与 [ptcDispatchStart] 按 `subCallId` 配对） */
    fun ptcDispatch(
        parentCallId: String,
        subCallId: String,
        name: String,
        args: String,
        content: String,
        truncated: Boolean = false,
    ) = store.appendPtcDispatch(turn, parentCallId, subCallId, name, args, content, truncated)

    /** 一次失败 / 被抢占的尝试（不进模型历史，但让"这轮为什么慢/为什么报错"可归因） */
    fun attempt(outcome: AttemptOutcome, detail: String? = null) =
        store.appendAttempt(turn, outcome, detail)

    /**
     * 记一次**框架驱动的自我纠偏**（2026-10-09，P0-7）。
     *
     * 三处调用点对应三种"假成功"：① 标记泄漏（升级额度用完仍在回标记）
     * ② 原地打转（同指纹重复）③ 诉求—动作不一致（要改却零动作调用）。
     * 它们**都不是"工具报错"**，所以老的异常驱动自省一个都覆盖不到 ——
     * 这也正是"反思必须落盘"的理由：不落盘就永远查不到"它哪一轮意识到自己错了"。
     */
    fun reflect(trigger: ReflectTrigger, detail: String, action: String) =
        store.appendReflect(turn, trigger, detail, action)

    /**
     * 记一次模型调用（**每次成功的 `chatTurn*` 之后都调**，含工具循环里的中间轮）。
     *
     * ★ 为什么要累加而不是取最后一次：一轮带工具循环 = **多次请求**，而输入 token 每轮都要重发
     *   （整段 system + 历史），它才是成本大头。只报最后一次会把 6 次请求算成 1 次，
     *   用户看到"这么便宜"就再也解释不了账单。
     *
     * ⚠️ 未成功的调用不记（拿不到它的 usage）—— 编一个数字比不报更糟。
     */
    fun recordModelCall(usage: TokenUsage?) {
        modelCalls++
        if (usage == null) return
        usageSeen = true
        promptTotal += usage.promptTokens
        completionTotal += usage.completionTokens
        // 缓存命中单独累加：它的口径是「省了多少钱」，与总输入分开看才有意义。
        // 服务端给过该字段（哪怕 0）就置 seen —— 长期为 0 恰恰是前缀稳定性退化的警报。
        usage.promptCacheHitTokens?.let {
            cacheHitTotal += it
            cacheHitSeen = true
        }
    }

    /**
     * 记一次**已授权的副作用**（写前日志，见 [AgentSessionStore.appendSideEffectIntent]）。
     *
     * ★ 为什么留痕必须走本句柄而不是 `AgentSessionManager.appendSideEffectIntent`
     *   （后者内部按 `currentTurn()` 找会话）：`currentTurn()` 取的是**当前绑定的会话**
     *   的最大轮号 —— 生成到一半用户切到别的会话，本轮后续的授权就会写进**新会话**的
     *   时间线（轮号、callId 全是另一个会话的）。句柄在创建瞬间就抓住了本轮的会话，
     *   所以「这轮的授权记到哪」与「这轮的事件记到哪」是同一个答案。
     *
     * 调用时机由 [com.rokidlab.phone.ai.approval.ApprovalGate] 保证（放行前）；
     * 拒绝路径不调用（未授权的副作用不产生记录，反向不变式）。
     *
     * @return 落盘记录的 seq（供上层断言"授权 seq < 结果 seq"）
     */
    fun appendSideEffectIntent(
        name: String,
        source: AuthorizationSource,
        callId: String? = null,
        summary: String? = null,
        stageEvidence: List<String> = emptyList(),
    ): Long = store.appendSideEffectIntent(
        turn = turn,
        name = name,
        source = source,
        callId = callId,
        summary = summary,
        stageEvidence = stageEvidence,
    )

    /** 请求装配用的历史（**不含**本轮 —— 本轮用户消息要单独构造，多模态时是分片数组） */
    fun historyForRequest(): List<ChatMessage> = store.historyForRequest(turn)

    /** 溢出恢复入口：历史过长被服务端拒后强压一次（`compaction` 接缝的 `CONTEXT_OVERFLOW`） */
    fun compactNow(trigger: CompactionTrigger): CompactionResult? = store.compactNow(trigger)

    /**
     * 收尾本轮，**恰好调用一次**。
     *
     * @param reply 最终回复；被打断 / 失败时传 null（本轮会被声明为"不算数"，见
     *   [AgentSessionStore.finishTurn]）
     * @param partialReply 被打断时**已经产出**的那部分正文（流式推给 UI 的内容）。
     *   非空时会作为 `partial = true` 的 [AssistantMessage] 落盘，模型才知道"我刚才说到哪"——
     *   否则屏幕上看得见半截回复，模型上下文里却空无一物。
     */
    fun finish(
        reason: TurnEndReason,
        reply: String? = null,
        detail: String? = null,
        partialReply: String? = null,
        /** 本轮思考全文（思考开启时由调用方从流式增量累计）；落 [AssistantMessage.reasoning] */
        reasoning: String? = null,
    ): CompactionResult? =
        store.finishTurn(
            turn = turn,
            reply = reply,
            reason = reason,
            detail = detail,
            promptTokens = if (usageSeen) promptTotal else null,
            completionTokens = if (usageSeen) completionTotal else null,
            promptCacheHitTokens = if (cacheHitSeen) cacheHitTotal else null,
            // 调用次数是**我们自己的事实**（不依赖服务端），所以哪怕拿不到 usage 也报
            modelCalls = if (modelCalls > 0) modelCalls else null,
            partialReply = partialReply,
            reasoning = reasoning,
        )
}
