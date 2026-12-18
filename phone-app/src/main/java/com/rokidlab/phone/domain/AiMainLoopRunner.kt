package com.rokidlab.phone.domain

/**
 * agent 主循环（门面委派 Step 4，2026-12-13）：`runAgentLoop` 与其依赖包 [AgentLoopDeps]、
 * 状态包 [AgentLoopState]、出口包 [AgentLoopOutcome] 从 AiConversationService.kt
 * **物理拆出**（逐字保真搬运，行为零变更）。
 * 宿主保留同名调用点（同包顶层扩展函数）。
 * 🔴 ThreadLocal 线程拓扑三锚点（launchDedicatedLane 专属单线程 / serialIdx.forEach 串行纪律 /
 *    finally 残留清理）随本文件迁入，护栏 AiMainLoopEventFlowTest 已升级为全源集扫描。
 * 可见性翻转清单（private→internal）：aiScope、archiveToolOutput、isReadOnlyTool、launchAiGeneration、launchDedicatedLane、pauseRequested、runToolInTurn、sendGlassesProcessLine、speakNodeOnGlass、toolArgProgressText、session、companion 常量。
 */

import android.os.Looper
import android.util.Log
import com.rokid.cxr.Caps
import com.rokid.cxr.link.CXRLink
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.AgentStep
import com.rokidlab.phone.ai.LongTermMemoryManager
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.design.RokidHostApp
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.ChartGlassPush
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.LinkProtocol
import com.rokidlab.phone.store.VoiceBroadcast
import com.rokidlab.phone.store.VoicePrefs
import com.rokidlab.phone.store.extractEChartsSources
import com.rokidlab.phone.store.replaceEChartsBlocks
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject

import com.rokidlab.phone.domain.AiConversationService.Companion.TAG
import com.rokidlab.phone.domain.AiConversationService.TurnExecContext
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_OVERFLOW_RECOVERIES
import com.rokidlab.phone.domain.AiConversationService.Companion.CODE_GEN_READ_TIMEOUT_MS
import com.rokidlab.phone.domain.AiConversationService.Companion.THINKING_EMIT_INTERVAL_MS
import com.rokidlab.phone.domain.AiConversationService.Companion.TOOL_ARG_EMIT_INTERVAL_MS
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_ACTION_ROUNDS
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_READONLY_ROUNDS
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_AUTO_CONTINUES
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_PLAN_CONTINUES
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_MARKER_UPGRADES

    /** [runAgentLoop] 的显式依赖包：闭包捕获与装配段只读结果 → 显式入参（Step 2b，2026-12-05）。 */
    internal class AgentLoopDeps(
        val text: String,
        val generation: Long,
        val link: CXRLink?,
        val onDelta: ((String) -> Unit)?,
        val instruction: String?,
        val turnContext: com.rokidlab.phone.ai.session.AgentTurnContext?,
        val readOnlyTools: Boolean,
        val onTrace: ((AgentStep) -> Unit)?,
        val replyRef: java.util.concurrent.atomic.AtomicReference<String>,
        val pauseHitRef: java.util.concurrent.atomic.AtomicBoolean,
        val agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        val isSuperseded: () -> Boolean,
        val turnSurface: com.rokidlab.phone.ai.session.AgentTurnSurface,
        val streamedBuf: StringBuilder,
        val turnReasoning: StringBuilder,
        val localBase: Boolean,
        val thinkMode: String,
        val effortCeiling: String,
        val complexity: com.rokidlab.phone.ai.llm.ComplexityHint.Hint,
        val loopCeiling: Int,
        val service: com.rokidlab.phone.ai.OpenAiService,
        val longTermOn: Boolean,
        val localLight: Boolean,
        val groupToolScope: com.rokidlab.phone.ai.GroupToolScope?,
        val tokenBudget: com.rokidlab.phone.ai.compaction.TokenBudget,
        val budgetNote: String?,
        val execCtx: TurnExecContext,
        val buildTools: (Set<String>) -> MutableList<JSONObject>,
        val buildMessages: () -> JSONArray,
        val isCodeGenCall: (String, String) -> Boolean,
        val turnDomains: LinkedHashSet<String>,
        val genFilesByProject: LinkedHashMap<String, MutableSet<String>>,
        val taskTokenCap: Long,
        val taskSpentBase: Long,
    )

    /**
     * 主循环会改写的跨边界可变量；调用方构造时传入当前值，返回后逐个抄回闭包局部
     * （等价于原闭包 var）。函数内部经别名区读写、退出前 [writeBackState] 统一回填。
     */
    internal class AgentLoopState(
        var actionRoundCap: Int,
        var readonlyRoundCap: Int,
        var fastPathActive: Boolean,
        var routedToolNames: Set<String>?,
        var menuModeActive: Boolean,
        var menuProbeActive: Boolean,
        var subsetNote: Set<String>?,
        var activeTools: MutableList<JSONObject>,
        var assembledToolNames: Set<String>,
        var messages: JSONArray,
        var reply: String,
        var turnUsedTools: Boolean,
        var emptyRounds: Int,
        var truncatedLastRound: Boolean,
        var truncatedThisTurn: Boolean,
        var injectedNudge: String?,
        var aiuiMode: Boolean,
        var codeGenUsed: Boolean,
        var readOnlyRounds: Int,
        var actionRounds: Int,
        var budgetExhausted: Boolean,
        var tokenExhausted: Boolean,
        var taskTokenExhausted: Boolean,
        // ★ P2-B 协同提前熔断标记：一次回答内最多触发一次（自动续做段也不会再触发）
        var burnedHotStop: Boolean,
        var autoContinues: Int,
        var planContinues: Int,
        var markerUpgrades: Int,
        var markerLeakSeen: Boolean,
        var actionToolUsed: Boolean,
        var driftNoted: Boolean,
        var intentAlignChecked: Boolean,
        var forceToolChoice: Boolean,
        var overflowAttempts: Int,
        var loopRanOut: Boolean,
        var archiveSeq: Long,
    )

    /**
     * @property exitTurn true = 原地 `return@launchAiGeneration` 语义（轮边界抢占/暂停消费），
     *   调用方必须立即退出本轮；false = 循环自然结束，继续收尾定稿链。
     */
    internal class AgentLoopOutcome(val exitTurn: Boolean)

    /**
     * agent 主循环：轮边界抢占/插话/暂停消费、上下文压缩预检、模型调用（含溢出恢复）、
     * 工具执行与升级、预算分账与自动续做。2026-12-05 从 [sendAiTextViaLink] 逐字搬迁
     * （行为零变更）：只读依赖经 [AgentLoopDeps]，可变状态经 [AgentLoopState] 显式进出。
     * 两处轮边界提前退出改写为 `AgentLoopOutcome(exitTurn = true)`，由调用点承接
     * `return@launchAiGeneration`。分槽数组写（results/lookImages 按下标互不重叠）
     * **不需要加锁**；若挪到别的工作线程必须补同步。
     */
    internal fun AiConversationService.runAgentLoop(deps: AgentLoopDeps, st: AgentLoopState): AgentLoopOutcome {
        val text = deps.text
        val generation = deps.generation
        val link = deps.link
        val onDelta = deps.onDelta
        val instruction = deps.instruction
        val turnContext = deps.turnContext
        val readOnlyTools = deps.readOnlyTools
        val onTrace = deps.onTrace
        val replyRef = deps.replyRef
        val pauseHitRef = deps.pauseHitRef
        val agentTurn = deps.agentTurn
        val isSuperseded = deps.isSuperseded
        val turnSurface = deps.turnSurface
        val streamedBuf = deps.streamedBuf
        val turnReasoning = deps.turnReasoning
        val localBase = deps.localBase
        val thinkMode = deps.thinkMode
        val effortCeiling = deps.effortCeiling
        val complexity = deps.complexity
        val loopCeiling = deps.loopCeiling
        val service = deps.service
        val longTermOn = deps.longTermOn
        val localLight = deps.localLight
        val groupToolScope = deps.groupToolScope
        val tokenBudget = deps.tokenBudget
        val budgetNote = deps.budgetNote
        val execCtx = deps.execCtx
        val buildTools = deps.buildTools
        val buildMessages = deps.buildMessages
        val isCodeGenCall = deps.isCodeGenCall
        val turnDomains = deps.turnDomains
        val genFilesByProject = deps.genFilesByProject
        val taskTokenCap = deps.taskTokenCap
        val taskSpentBase = deps.taskSpentBase
        var actionRoundCap = st.actionRoundCap
        var readonlyRoundCap = st.readonlyRoundCap
        var fastPathActive = st.fastPathActive
        var routedToolNames = st.routedToolNames
        var menuModeActive = st.menuModeActive
        var menuProbeActive = st.menuProbeActive
        var subsetNote = st.subsetNote
        var activeTools = st.activeTools
        var assembledToolNames = st.assembledToolNames
        var messages = st.messages
        var reply = st.reply
        var turnUsedTools = st.turnUsedTools
        var emptyRounds = st.emptyRounds
        var truncatedLastRound = st.truncatedLastRound
        var truncatedThisTurn = st.truncatedThisTurn
        var injectedNudge = st.injectedNudge
        var aiuiMode = st.aiuiMode
        var codeGenUsed = st.codeGenUsed
        var readOnlyRounds = st.readOnlyRounds
        var actionRounds = st.actionRounds
        var budgetExhausted = st.budgetExhausted
        var tokenExhausted = st.tokenExhausted
        var taskTokenExhausted = st.taskTokenExhausted
        var burnedHotStop = st.burnedHotStop
        var autoContinues = st.autoContinues
        var planContinues = st.planContinues
        var markerUpgrades = st.markerUpgrades
        var markerLeakSeen = st.markerLeakSeen
        var actionToolUsed = st.actionToolUsed
        var driftNoted = st.driftNoted
        var intentAlignChecked = st.intentAlignChecked
        var forceToolChoice = st.forceToolChoice
        var overflowAttempts = st.overflowAttempts
        var loopRanOut = st.loopRanOut
        var archiveSeq = st.archiveSeq
        val agentSession = com.rokidlab.phone.ai.AgentSessionManager

        fun writeBackState() {
            st.actionRoundCap = actionRoundCap
            st.readonlyRoundCap = readonlyRoundCap
            st.fastPathActive = fastPathActive
            st.routedToolNames = routedToolNames
            st.menuModeActive = menuModeActive
            st.menuProbeActive = menuProbeActive
            st.subsetNote = subsetNote
            st.activeTools = activeTools
            st.assembledToolNames = assembledToolNames
            st.messages = messages
            st.reply = reply
            st.turnUsedTools = turnUsedTools
            st.emptyRounds = emptyRounds
            st.truncatedLastRound = truncatedLastRound
            st.truncatedThisTurn = truncatedThisTurn
            st.injectedNudge = injectedNudge
            st.aiuiMode = aiuiMode
            st.codeGenUsed = codeGenUsed
            st.readOnlyRounds = readOnlyRounds
            st.actionRounds = actionRounds
            st.budgetExhausted = budgetExhausted
            st.tokenExhausted = tokenExhausted
            st.taskTokenExhausted = taskTokenExhausted
            st.autoContinues = autoContinues
            st.planContinues = planContinues
            st.markerUpgrades = markerUpgrades
            st.markerLeakSeen = markerLeakSeen
            st.actionToolUsed = actionToolUsed
            st.driftNoted = driftNoted
            st.intentAlignChecked = intentAlignChecked
            st.forceToolChoice = forceToolChoice
            st.overflowAttempts = overflowAttempts
            st.loopRanOut = loopRanOut
            st.archiveSeq = archiveSeq
        }

        for (round in 0 until loopCeiling) {
            // ★ 2d：上一回答已触顶（用户说「继续」接续而来）→ 不发请求直接收尾告知
            if (taskTokenExhausted) {
                Log.i(TAG, "skip tool loop: task token cap already reached (baseline=$taskSpentBase)")
                break
            }
            // ★ 3b pre-step pressure（对齐 DSH agent/pre-step）：每次模型请求前跑一次
            //   压力压缩预检。改造前压缩只在轮后（recordTurn→trimIfNeeded）与溢出失败后
            //  （CONTEXT_OVERFLOW 恢复）发生 —— 长任务单轮 22 个工具轮的 in-flight 消息
            //   只能先付一次「必然失败的请求」才知道超了。轮首预检超预算时先压当前投影
            //  （buildMessages 每轮从当前投影重建，天然吃到压缩后的历史），省掉失败请求；
            //   未超预算时这是条廉价的字符快路径（连编码都不用），无 IO。
            //   ⚠️ 溢出恢复路径（catch 分支）不变 —— 两者是"事前预防/事后补救"互补。
            if (!localLight) {
                runCatching { agentSession.trimIfNeeded() }
                    .onSuccess { r -> if (r != null) Log.i(TAG, "pre-step compaction: $r") }
                    .onFailure { Log.w(TAG, "pre-step compaction skipped: ${it.message}") }
            }
            // 每轮清空增量缓冲：本轮推给 UI 的正文就是"这一轮说到哪"，
            // 跨轮累积会把多段不相干的话拼成一段假正文（工具轮 content 通常为空）
            streamedBuf.setLength(0)
            // ★ 2a 阶段自适应（ThinkingPolicy.phaseEffort）：轮首按当前阶段取本轮
            //   effort 覆盖。探测/快路/路由子集轮归 PROBE（点名质量优先），其余执行轮
            //   EXECUTE；off 档返回 null（短路：沿用构造参数形态，思考必关）。
            //   判据只读轮首已定态的变量（menuProbeActive 在请求前置位、
            //   fastPathActive/routedToolNames 是上一轮收束后的装配状态）。
            val roundPhase = when {
                menuProbeActive || fastPathActive || routedToolNames != null ->
                    com.rokidlab.phone.ai.llm.ThinkingPolicy.Phase.PROBE
                else -> com.rokidlab.phone.ai.llm.ThinkingPolicy.Phase.EXECUTE
            }
            val roundEffortOverride = com.rokidlab.phone.ai.llm.ThinkingPolicy.phaseEffort(
                thinkMode, roundPhase, effortCeiling, complexity,
            )
            // 用户打断（有更新代际的请求进入）或链路已被替换：放弃后续生成，尽快让出 aiSendLock
            if (isSuperseded()) {
                Log.i(TAG, "AI generation superseded at round=$round (gen=$generation, latest=$aiGenSeq), abort")
                // 事件流：本轮被抢占 —— 记一次"被抢占的尝试"，并落下半截正文
                //（⚠️ 2026-10-09 行为变更：本轮**不再整轮作废**。整轮剪掉会连用户原话
                //  一起剪掉，用户说「继续」时模型既看不到原话、也不知道发生过什么。
                //  现在保留 user 消息 + 落半截 assistant，占位保证不出现连续两条 user。）
                agentTurn?.attempt(
                    com.rokidlab.phone.ai.session.AttemptOutcome.SUPERSEDED,
                    "round=$round",
                )
                agentTurn?.finish(
                    com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED,
                    partialReply = streamedBuf.toString(),
                )
                // 被打断的长任务标为可续做：下轮用户说「继续」即可接着做
                if (!localLight) {
                    com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                        session.appContext,
                        turnSid(turnContext),
                        com.rokidlab.phone.ai.AgentTaskStore.STATUS_INTERRUPTED,
                        "被新消息打断（可续做）",
                        userText = text,
                    )
                }
                // ★ 进「过程」（2026-10-12，P1）：抢占此前全程静默——半截正文只落
                //   事件流，气泡里没有任何"任务被打断、可续做"的痕迹，用户感知
                //   就是"跑到一半悄悄没了"。FRAMEWORK 行：中断是框架的决定。
                //   （锚点若已被结清，这条会落空 —— 无害，只是少一行提示。）
                onTrace?.invoke(
                    AgentStep.framework(
                        "任务已中断，进度已保存；说「继续」可接着做",
                        id = "superseded_round_$round",
                    )
                )
                writeBackState()
                return AgentLoopOutcome(exitTurn = true)
            }
            // ★ 插话消费（2026-11-22 设计评审定稿）：轮边界从 STEP 泳道取走待注入的
            //   插话并逐条落盘成独立轮（INTERJECT，多条逐条 beginTurn 轮号递增）——
            //   不 bump 代际、不打断在飞生成；后续 buildMessages() 重建时
            //   historyForRequest 只排除在飞轮号，插话轮自动带上。
            //   落盘动作由 interject() 在入队时闭包好，这里只负责在轮边界执行。
            com.rokidlab.phone.ai.AgentInbox.takeStepSteering(
                turnSid(turnContext),
            ).forEach { it() }
            // ★ 暂停消费（2026-11-22）：轮边界检查 pauseRequested —— 用户长按停止键
            //   请求暂停。与抢占同仪式（保留 user 消息 + 落半截正文 + 任务标可续），
            //   但**不写**「任务已中断」框架行：暂停不是被打断，UI 层出「已暂停」横幅
            //   与恢复入口（恢复 = 重发该轮原文）。
            //   粒度说明：只吃轮边界 —— 在飞的那一轮照常跑完（与插话同口径）。
            if (pauseRequested) {
                pauseRequested = false
                pauseHitRef.set(true)
                Log.i(TAG, "AI generation paused at round boundary (round=$round)")
                agentTurn?.attempt(
                    com.rokidlab.phone.ai.session.AttemptOutcome.SUPERSEDED,
                    "paused at round=$round",
                )
                agentTurn?.finish(
                    com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED,
                    partialReply = streamedBuf.toString(),
                )
                if (!localLight) {
                    com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                        session.appContext,
                        turnSid(turnContext),
                        com.rokidlab.phone.ai.AgentTaskStore.STATUS_INTERRUPTED,
                        "已暂停（可恢复）",
                        userText = text,
                    )
                }
                writeBackState()
                return AgentLoopOutcome(exitTurn = true)
            }
            // 流式：实时推送 content 增量给 UI（工具调用轮 content 通常为空，最终回复轮逐字推送）；
            // isCancelled 使 SSE 行间隙可感知打断并立即停止读取
            //
            // Agent 过程（手机端「过程」时间线）：先发一条「正在思考」。
            // 工具调用轮 content 为空，若不发这条，用户从点发送到最终回复之间只看到空白，
            // 无法判断 Agent 是在思考、在等网络、还是已经卡死（这正是"看不到调用工具"的根因）。
            // ★ thinkT0（2026-12-08「Thought for Ns」对标 Claude）：终态思考行带真实耗时 ——
            //   有刻度的数字比任何形容词都建立信任；包含溢出恢复重试的等待，如实不粉饰。
            val thinkT0 = System.currentTimeMillis()
            onTrace?.invoke(AgentStep.thinking(round))
            // 思考增量（仅开启长思考时有数据）：节流后再推 UI —— 推理可能上万个 delta，
            // 每个都写一次 SnapshotStateList 会让主线程持续重组。
            val reasoningBuf = StringBuilder()
            var lastThinkEmitAt = 0L
            // 工具参数流式进度的节流时间戳（见 TOOL_ARG_EMIT_INTERVAL_MS）
            var lastToolArgEmitAt = 0L
            // 本轮模型请求。抽成局部函数是为了在里面接**有界**的上下文溢出恢复：
            // 改造前溢出只会整轮失败，给用户一句「这次内容太长了，换个短一点的问题再试」——
            // 而真正能修的动作（压掉历史再发一次）代码里根本没有。现在命中"输入超长"
            // 就强压历史 + 整体重建消息序列 + 原地重试同一轮（最多
            // [MAX_OVERFLOW_RECOVERIES] 次，且压缩无进展时不重试，见 catch 内判据）。
            // ★ 流式标记扣留（2026-10-29）：菜单后续轮/路由子集轮是流式的，模型按约定回
            //   "[TOOLS] 名字"/"[NEED_TOOLS]" 时增量会实时闪进气泡 —— 用户看到"气泡里
            //   显示正在调用的工具"。扣留器把可能是内部标记的尾巴先扣住：构成标记就丢弃
            //   （该轮反正会被点名/升级分支消费），不是就照常吐出（final 回复里合法的
            //   "[" 不受影响）。streamedBuf 与 UI 都从它的 emit 取，两边保持一致。
            val streamHoldback = if (onDelta == null) {
                null
            } else {
                com.rokidlab.phone.ai.InternalMarkerGuard.StreamMarkerHoldback { clean ->
                    streamedBuf.append(clean)
                    onDelta.invoke(clean)
                }
            }
            fun callModel(effortOverride: String?): com.rokidlab.phone.ai.ChatTurn = try {
                service.chatTurnStream(
                    messages,
                    tools = activeTools,
                    // ★ 2a：本轮阶段 effort 覆盖（null = 不覆盖，off 档/无钳制变化时同构造值）
                    // 闲聊快路/菜单探测轮不流式：模型可能按约定回复 [NEED_TOOLS]/[TOOLS] 标记，
                    // 流出去会闪现在聊天气泡里（探测回复都很短，损失可忽略）
                    onDelta = if (fastPathActive || menuProbeActive || streamHoldback == null) {
                    null
                } else {
                    // ★ 2026-10-09：旁路一份到 streamedBuf —— 打断时用它把半截正文
                    // 落进事件流（见 finishTurn 的 partialReply）。改造前这半截只到 UI，
                    // 模型侧完全失忆。**必须与推给 UI 的是同一份增量**，否则落盘内容
                    // 与用户看到的对不上，续做时模型会以为自己说过别的话。
                    // （旁路在 streamHoldback 的 emit 里完成：扣住的标记两边都看不到）
                    { delta -> streamHoldback.push(delta) }
                },
                    isCancelled = isSuperseded,
                    // 计划续做轮强制出手（P1 协议现代化 tool_choice）：防止模型又出一轮
                    // "总结性空谈"。探测/菜单轮绝不带（会破坏 [TOOLS] 标记协议）；
                    // 端点不认时 OpenAiService 自动撤字段重试并记住
                    toolChoice = if (forceToolChoice && !fastPathActive &&
                        !menuModeActive && !menuProbeActive
                    ) "required" else null,
                    // 本地 Ollama 不重试：首字慢是「加载/思考中」而非抖动，重试只会重复加载翻倍等待；
                    // 远程 3 次配合指数退避（500ms→1s→2s），重放安全边界=尚无 content 推给 UI
                    retryAttempts = if (localBase) 1 else 3,
                    // 代码生成模式（已 load_skill(aiui-dev) / 已开始落盘）才放大读超时：模型产出
                    // 超大工具参数 JSON 前可能长时间无 SSE 数据，30s 会在首包前超时、白白重放整轮。
                    // 非代码生成轮保持 30s，让「用户打断」的让出时间有界（见 chatTurnStream doc）。
                    readTimeout = if (aiuiMode) CODE_GEN_READ_TIMEOUT_MS else null,
                    onReasoning = { delta ->
                        // 即使没有过程回调（眼镜语音轮）也要累计：回灌不依赖 UI 是否展开
                        turnReasoning.append(delta)
                        reasoningBuf.append(delta)
                        onTrace?.let { trace ->
                            val now = System.currentTimeMillis()
                            if (now - lastThinkEmitAt >= THINKING_EMIT_INTERVAL_MS) {
                                lastThinkEmitAt = now
                                trace.invoke(AgentStep.thinking(round, reasoningBuf.toString()))
                            }
                        }
                    },
                    // ★ 工具参数流式进度（2026-10-12 对标 Codex）：代码生成的**主耗时**
                    //   在模型逐帧吐 save_code_file 的 content 上 —— 这期间既无 reasoning
                    //   也无 content，过程卡片此前只有一行静止的「正在思考」，用户不知道
                    //   它在写哪个文件、写到哪了（用户反馈"生成/修改文件全程只有思考中"）。
                    //   这里把累积参数长度刷成实时进度（「正在生成代码文件 · 3.2 KB」）。
                    //   ⚠️ 思考已产出内容时不覆盖：那行正在流式显示推理正文，用它换一个
                    //   数字是净损失；思考没开（reasoningBuf 恒空）时才由它接管这一行。
                    onToolArgs = if (onTrace == null) null else { toolName, argChars ->
                        if (reasoningBuf.isEmpty()) {
                            val now = System.currentTimeMillis()
                            if (now - lastToolArgEmitAt >= TOOL_ARG_EMIT_INTERVAL_MS) {
                                lastToolArgEmitAt = now
                                onTrace.invoke(
                                    AgentStep.thinking(round, toolArgProgressText(toolName, argChars)),
                                )
                            }
                        }
                    },
                )
            } catch (e: Exception) {
                // 只认**输入侧**超长（ContextOverflow 特意与"输出被 max_tokens 截断"分开：
                // 后者压缩历史毫无用处，重试只是白烧一次请求）
                if (overflowAttempts >= MAX_OVERFLOW_RECOVERIES ||
                    !com.rokidlab.phone.ai.compaction.ContextOverflow.isOverflow(e)
                ) {
                    throw e
                }
                Log.w(
                    TAG,
                    "context overflow rejected by server " +
                        "(marker=${com.rokidlab.phone.ai.compaction.ContextOverflow.matchedMarker(e)}, " +
                        "round=$round, attempt=${overflowAttempts + 1}/$MAX_OVERFLOW_RECOVERIES): " +
                        "${e.message} —— 压缩历史后重试同一轮",
                )
                // 事件流：这次失败尝试也要留痕 —— 改造前它只表现为"这轮特别慢"，
                // 日志里连"被服务端以超长拒过"都查不到（不进模型历史，见 AssistantAttempt）
                agentTurn?.attempt(
                    com.rokidlab.phone.ai.session.AttemptOutcome.OVERFLOW,
                    com.rokidlab.phone.ai.compaction.ContextOverflow.matchedMarker(e),
                )
                val turnForRecovery = agentTurn
                val compacted = if (turnForRecovery != null) {
                    turnForRecovery.compactNow(com.rokidlab.phone.ai.compaction.CompactionTrigger.CONTEXT_OVERFLOW)
                } else {
                    agentSession.compactNow(com.rokidlab.phone.ai.compaction.CompactionTrigger.CONTEXT_OVERFLOW)
                }
                // ★ 无进展不重试（2026-10-23，对齐 DSH overflow 恢复的 durable-progress 判据）：
                //   compactNow 返回 null = 历史已压到最小（置顶摘要 + keepRecentTurns 轮）仍超限 ——
                //   此时超限真因是**固定开销**（系统提示 + 工具 schema，实测约 33k token）而非历史，
                //   原样再发一次必然被同样拒绝。改造前这里无条件重试：用户白等一个请求的时间，
                //   第二次失败还把"压不动了"这个事实埋掉。现在直接抛原异常（用户侧的
                //   "内容太长"提示保持真实），并在过程里留一句"已压至最小"说明。
                if (compacted == null) {
                    Log.w(
                        TAG,
                        "overflow recovery: nothing to compact (history already at minimum) —— " +
                            "固定开销超限，重试无意义，向上抛出让用户看到真实原因",
                    )
                    onTrace?.invoke(
                        AgentStep.compressed(
                            "对话历史已压至最小仍超限：本轮请求的固定开销（系统提示 + 工具清单）" +
                                "超出模型窗口，已停止重试",
                        ),
                    )
                    throw e
                }
                overflowAttempts++
                messages = buildMessages()
                // ★ 上报"压缩了历史"（2026-10-06 审计修）：原先只有下面那行 Log，
                //   用户只觉得"这轮怎么这么慢"。而压缩**改变了后续回答的基础**，
                //   用户必须知道自己之前提过的那些历史被压掉了 —— 否则追问时会基于
                //   一个自己没意识到的残缺上下文继续对话。
                // （走到这里 compacted 必然非 null —— 无进展的路径在上方已抛掉。）
                onTrace?.invoke(
                    AgentStep.compressed(
                        "对话历史已过长，已自动压缩早期内容以继续回答（${messages.length()} 条消息在册）",
                    ),
                )
                Log.i(
                    TAG,
                    "overflow recovery: compact=$compacted, " +
                        "messages rebuilt (${messages.length()} entries)",
                )
                callModel(roundEffortOverride)
            }
            val turn = callModel(roundEffortOverride)
            // 成本记账：每次成功的模型调用都把真实用量累进本轮（多轮工具循环 = 多次请求，
            // 输入 token 每轮都要重发，那才是成本大头）。服务端没给 usage 时记 null，
            // 只累加调用次数 —— 绝不用字符数编一个 token 数冒充真实值。
            agentTurn?.recordModelCall(turn.usage)
            // 本轮思考收束：有推理内容就把预览落到过程卡片上（同一个 key 覆盖）；
            // fullText 带推理全文（仅结束态这一次），手机端过程卡片可点击展开。
            // ★ durationMs（2026-12-08）：终态回填本轮真实耗时，UI 在行右端显示 "Thought for Ns"
            onTrace?.invoke(
                AgentStep.thinking(
                    round,
                    reasoningBuf.toString(),
                    AgentStep.State.OK,
                    fullText = reasoningBuf.toString(),
                    durationMs = System.currentTimeMillis() - thinkT0,
                ),
            )
            truncatedLastRound = turn.finishReason == "length"
            // ★ 1c sticky：截断是轮级事实，粘滞位只置不复位（见声明处注释）
            if (truncatedLastRound) truncatedThisTurn = true
            // ★ 菜单模式标记收束（探测轮 + 后续轮通用）：模型要么直接作答（无标记 →
            // 落到下方最终回复路径）；要么点名 [TOOLS] → 按名装配完整 Schema；
            // 要么 [NEED_TOOLS]/空响应（仅探测轮）/"[" 开头的变形标记 → 全量兜底。
            // ⚠️ 探测轮（menuProbeActive）尚无 in-flight assistant/tool 消息，重建
            // 消息序列是协议安全的（顺带摘掉菜单文本、换上正式人设）；后续轮只换
            // tools 不重建 —— in-flight 的 tool 配对在 messages 里，重建会劈散 → 400。
            // 菜单贯穿本轮（在轮 0 的尾消息里），模型随时可追加点名；
            // 用量已在上面 recordModelCall 落账，多花的只是 ~3k token 的探测成本。
            if (menuModeActive && turn.toolCalls.isEmpty()) {
                val probeRound = menuProbeActive
                val menuContent = turn.content
                val menuTrimmed = menuContent?.trim().orEmpty()
                // 点名集合含伪工具（R11）：否则模型回「[TOOLS] update_plan」时
                // update_plan 不在 knownNames 里 → picks 空集 → 走全量兜底 ——
                // 功能上碰巧能跑，但点名单工具的省 token 语义被静默破坏。
                val knownNames = ToolRegistry.toolList.map { it.name }.toSet() +
                    execCtx.pseudoToolNames
                val picks = com.rokidlab.phone.ai.ToolIntentRouter.parseToolPick(menuContent, knownNames)
                val wantsFull = com.rokidlab.phone.ai.ChatFastPath.needsUpgrade(menuContent) ||
                    (com.rokidlab.phone.ai.ToolIntentRouter.isMarkerLike(menuContent) &&
                        picks.isNullOrEmpty()) ||
                    (probeRound && menuTrimmed.isEmpty()) ||
                    // ★ 含 [TOOLS] 标记但一个已知名都没对上（2026-10-21 刷屏事故）：
                    // 模型回 "glasshud,huddisplay[TOOLS]"（名字连写拼错）——实词开头
                    // 不满足 isMarkerLike，旧判据漏接 ⇒ 标记复读当正文上屏。
                    // 有标记=它想要工具，点名解析失败就全量兜底，绝不收尾上屏。
                    (picks != null && picks.isEmpty())
                if (wantsFull) {
                    menuModeActive = false
                    menuProbeActive = false
                    turnUsedTools = true
                    routedToolNames = null
                    // 与 probeMode 分支共用同一个升级计数（P0-1）：菜单模式的"要全量"
                    // 也是标记驱动的升级，必须一起计数，否则"菜单→全量"之后的第二个
                    // 标记会被算作第一次、白多升一轮。
                    markerUpgrades++
                    activeTools = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                    assembledToolNames = ToolRegistry.namesOf(activeTools)
                    // 探测轮：整体重建（摘菜单文本）；后续轮只换表（in-flight 消息不可重建）
                    if (probeRound) {
                        messages = buildMessages()
                    } else {
                        // ★ P0-2 的真实落点：**后续轮升级不重建** ⇒ `<tool_menu>` 那段
                        // "不够用时回复 [NEED_TOOLS]" 的约定**留在 messages 里到本轮结束**。
                        // 于是模型既拿到全量工具、又仍读到那条旧指令，还会再喊一次标记
                        // —— 这就是 gps-live 案每轮多烧 2 次模型调用的来源。
                        // 不重建是因为 in-flight 的 assistant(tool_calls)/tool 配对在 messages 里，
                        // 劈散会被服务端 400；所以改用**追加显式覆盖**（幂等、位置更靠后＝优先级更高）。
                        AiMainLoopPure.neutralizeMenuTail(messages, activeTools.size) { Log.i(TAG, it) }
                    }
                    Log.i(
                        TAG,
                        "tool menu -> full toolset (${activeTools.size} schemas, " +
                            "content=${menuTrimmed.take(40)}, finish=${turn.finishReason}), " +
                            "upgrade#$markerUpgrades/$MAX_MARKER_UPGRADES" +
                            if (probeRound) " (rebuilt)" else " (menu instruction revoked)",
                    )
                    continue
                }
                if (picks != null && picks.isNotEmpty()) {
                    turnUsedTools = true
                    // 点名 ∪ 引导集：搜索/时间常是后续轮的辅助，保留在场
                    val wanted = picks + com.rokidlab.phone.ai.ToolIntentRouter.BOOTSTRAP_TOOLS
                    // 冻结：本回合展开的工具集进会话累计（有界、只增、按会话重置）——
                    // 后续任务轮的装配统一走冻结面，模型不必反复重名（见 pickedToolHistory）
                    rememberPickedTools(wanted)
                    routedToolNames = wanted
                    // ★ P1-1：装配面 = 冻结面 ∪ 本轮点名（点名已并入累计集；cap 顶到
                    //   限时 wanted 仍须在场 —— 本轮点名的工具必须本轮可用）
                    val routed = wanted +
                        com.rokidlab.phone.ai.ToolIntentRouter.TIER0_CORE_TOOLS +
                        pickedToolHistory
                    activeTools = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                        .filter { ToolRegistry.nameOf(it) in routed }
                        .toMutableList()
                    if (activeTools.isEmpty()) {
                        // 点的名全被设置页禁用 → 全量兜底（装配侧尊重用户开关，
                        // 但不能因此一个工具都没有）
                        routedToolNames = null
                        activeTools = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                    }
                    assembledToolNames = ToolRegistry.namesOf(activeTools)
                    if (probeRound) {
                        // 探测轮：整体重建（摘掉菜单文本，人设/闸门按新工具集重算）
                        menuProbeActive = false
                        messages = buildMessages()
                    }
                    Log.i(
                        TAG,
                        "tool menu -> ${activeTools.size} schemas picked ($routedToolNames)",
                    )
                    continue
                }
                // 其余情况 = 模型直接作答（无任何标记）：落到下方最终回复收尾路径
            }
            menuProbeActive = false
            // ★ 快路/路由升级判定（探测轮只生效一次）：模型声明需要工具（[NEED_TOOLS]）、
            // 或探测轮干脆没出声（无法确认能作答）、或回复以 "[" 开头（约定标记的变形
            // —— 子集轮正常作答不会这样开头），都按"需要工具"处理 —— 全量重装、
            // 整体重建消息序列原地重来。此时本轮尚无 in-flight 的 assistant/tool 消息，
            // 重建是协议安全的。探测/子集轮的用量已在上面 recordModelCall 落账，
            // 升级后多花的只是千级 token 的探测成本；换来的保障是**绝不因省 token 丢能力**。
            // 菜单模式不走此分支：标记/空响应/点名已由上方菜单分支收束
            val probeMode = !menuModeActive && (fastPathActive || routedToolNames != null || subsetNote != null)
            if (probeMode && turn.toolCalls.isEmpty() &&
                (com.rokidlab.phone.ai.ChatFastPath.needsUpgrade(turn.content) ||
                    turn.content.isNullOrBlank() ||
                    com.rokidlab.phone.ai.ToolIntentRouter.isMarkerLike(turn.content) ||
                    // ★ 任意位置出现内部标记（2026-10-21 刷屏事故）：实词开头+复读
                    // 标记的退化回复不满足上面三条，升级兜底绝不把标记播给用户
                    com.rokidlab.phone.ai.InternalMarkerGuard.containsMarker(turn.content))
            ) {
                fastPathActive = false
                routedToolNames = null
                // 观域桶升级到全量后清空逃生舱提示源，否则重建的消息里仍会带着"只有这些工具"
                subsetNote = null
                turnUsedTools = true
                markerUpgrades++
                activeTools = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                assembledToolNames = ToolRegistry.namesOf(activeTools)
                messages = buildMessages()
                Log.i(
                    TAG,
                    "chat probe upgraded: model requested tools " +
                        "(content=${turn.content?.take(40)}, finish=${turn.finishReason}), " +
                        "full toolset attached (${activeTools.size} schemas), " +
                        "upgrade#$markerUpgrades/$MAX_MARKER_UPGRADES",
                )
                continue
            }
            // ★ 终态护栏（2026-10-09，P0-1）：**升级额度已用完，它还在回内部标记**。
            // 上面的 probeMode 分支靠 `fastPathActive || routedToolNames != null` 判定，
            // 升级后这两个都被清空 ⇒ 第二个标记原本无人接管、直接被当正文播给用户
            // （gps-live 事故：气泡里就是一行 `[NEED_TOOLS]`，还记成 completed）。
            // 这里补上那个缺失的分支：额度没用完就再升一次（消化"重复喊"），
            // 用完则注入硬引导要求给出可读结论 —— 绝不把标记留给用户。
            // ⚠️ 与 probeMode 分支的**判据不同**：那里还管"空响应/变形标记"，
            // 这里只认 `isMarkerOnly`（严格整段匹配）—— 因为此处已无法重建 messages，
            // 误判的代价是白注一轮引导，所以要保守。
            if (turn.toolCalls.isEmpty() &&
                com.rokidlab.phone.ai.InternalMarkerGuard.isMarkerOnly(turn.content)
            ) {
                markerLeakSeen = true
                if (markerUpgrades < MAX_MARKER_UPGRADES) {
                    // 还有额度：再升一次（此时 activeTools 可能已是全量，重建无害）
                    fastPathActive = false
                    routedToolNames = null
                    turnUsedTools = true
                    markerUpgrades++
                    activeTools = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                    assembledToolNames = ToolRegistry.namesOf(activeTools)
                    messages = buildMessages()
                    Log.w(
                        TAG,
                        "marker re-upgrade #$markerUpgrades/$MAX_MARKER_UPGRADES " +
                            "(content=${turn.content?.take(40)}, finish=${turn.finishReason})",
                    )
                    continue
                }
                // 额度用完（P1-3，2026-11-30）：**不再烧下一次模型调用**。旧实现注入
                // 硬引导再要一轮"可读结论" —— 那仍是全价 prompt 的又一整轮，账单事故
                // 里"4 次 × 30k = 122k"就是这么烧出来的。现在直接以固定提示收尾：
                // 显示/播报/会话记忆三处统一走 reply 出口（sanitize/兜底链照常生效），
                // markerLeakSeen 已置位 ⇒ 本轮记 FAILED（不谎报完成）。
                reply = session.appContext.getString(R.string.ai_marker_upgrade_exhausted)
                Log.w(
                    TAG,
                    "marker leaked with no upgrade left ($markerUpgrades/$MAX_MARKER_UPGRADES): " +
                        "canned notice, ending turn without another model call " +
                        "(content=${turn.content?.take(40)}, finish=${turn.finishReason})",
                )
                // P0-7：反思落盘 —— 这是"它哪一轮意识到自己错了"的唯一证据来源
                agentTurn?.reflect(
                    com.rokidlab.phone.ai.session.ReflectTrigger.MARKER_LEAK,
                    detail = "模型回了内部标记 ${turn.content?.take(40)}，升级额度已用尽（$markerUpgrades/$MAX_MARKER_UPGRADES）",
                    action = "不再注入引导重问，直接以固定提示收尾（本轮记 FAILED）",
                )
                // ★ 进「过程」：用户看到的是"回复突然结束"，不说明会以为 App 出了问题
                onTrace?.invoke(
                    AgentStep.reflect(
                        "marker_leak",
                        "模型连续输出内部标记，已停止重试并告知用户",
                    )
                )
                break
            }
            fastPathActive = false
            // 流式扣留放行（2026-10-29）：走到这里 = 本轮不是被"点名/升级"消费的标记轮，
            // 把仍扣住的尾巴（final 回复末尾未闭合的 "[" 等）照常吐给 UI，不吞正文。
            // 上方各 continue 分支（菜单点名/全量兜底/probe 升级/标记重升级）不经过这里，
            // 它们扣住的标记自然丢弃 —— 那正是本修复的目的。
            streamHoldback?.flush()
            // ⚠️ 路由子集**不再自动扩全量**（2026-09-29 第七轮，实测教训：一条天气消息
            // 42.4k token，其中 ~30k 是扩全量后第 2/3 轮的全价 83 Schema，且扩全量打断
            // 缓存前缀让第 2 轮全 miss）。子集贯穿本轮：多步意图由路由并集覆盖；模型中途
            // 发现需要清单外工具时，按 escapeNote 约定回 [NEED_TOOLS] → 上方升级分支
            // 挂全量重答（重建消息序列会丢本轮 in-flight 工具结果，模型会重新查 ——
            // 这是罕见路径，为它常驻全价不划算）。escapeNote 每轮都在（tail 稳定可缓存）。
            if (turn.toolCalls.isEmpty()) {
                // 有正文：先看计划驱动续做（todo 驱动重入，2026-10-02）——
                // 模型自己认为是收尾，但活跃计划仍有未完成步骤时，注入剩余步骤清单
                // + 强制 tool_choice=required 拉回来继续干（受 MAX_PLAN_CONTINUES 约束；
                // 无人值守 readOnlyTools / 本地轻量不续做，与预算续做同一边界）。
                // ★ 计划模式（只读期，2026-12-16 v12 补丁）：**不续做**。计划模式里
                //   「剩余步骤 > 0」是常态（本轮本来就不执行），拿它当"还没干完"会把
                //   刚出完计划的模型硬拉回循环 —— 每轮一次全价请求 + 全价带全部工具
                //   schema，写工具又全被 PlanModeGuard 拒，表现就是真机「发送后卡死」。
                if (!turn.content.isNullOrBlank()) {
                    val planPrompt = if (planContinues < MAX_PLAN_CONTINUES &&
                        !readOnlyTools && !localLight && !execCtx.planMode
                    ) {
                        com.rokidlab.phone.ai.AgentTaskStore.planContinuationPrompt(
                            session.appContext,
                            turnSid(turnContext),
                        )
                    } else {
                        null
                    }
                    if (planPrompt != null) {
                        planContinues++
                        forceToolChoice = true
                        // 回填 assistant 正文（下一轮请求的历史连贯性：assistant 内容
                        // 之后接 user 续做指令是协议合法的；reasoning 按工具轮同规则带回）
                        messages.put(JSONObject().apply {
                            put("role", "assistant")
                            if (turn.reasoning != null) put("reasoning_content", turn.reasoning)
                            put("content", turn.content)
                        })
                        messages.put(JSONObject().apply {
                            put("role", "user")
                            put("content", planPrompt)
                        })
                        link?.let { sendGlassesProcessLine(it, "→ 继续执行…") }
                        // ★ 同时上报手机过程（2026-10-06 审计修）：原先只发眼镜，
                        //   手机过程里**没有任何痕迹** ⇒ 用户看到的是
                        //   「多出几个 think 但工具行没增加」，以为它卡住重复思考；
                        //   而眼镜端用户反而能看到这个说明。同一件事两端可见性不一致。
                        // 用 THINKING 而不是新增 Kind：它就是"框架自己决定再想一轮"，
                        // 且 round 与后续 THINKING 步骤共用覆盖键 ⇒ 下一轮的 think 覆盖它。
                        onTrace?.invoke(
                            AgentStep.thinking(
                                round = round,
                                detail = "计划未完成，继续执行…",
                                state = AgentStep.State.RUNNING,
                            ),
                        )
                        Log.i(
                            TAG,
                            "plan continuation #$planContinues/$MAX_PLAN_CONTINUES at round=$round: " +
                                "model tried to wrap up with pending plan steps, re-entering loop",
                        )
                        continue
                    }
                    // ★「诉求—动作」对齐检查（2026-10-09，P0-6）：模型准备收尾了，
                    // 但**用户要的是"改"，本轮却一个动作类工具都没调** —— 这是真机上
                    // 最典型的"假成功"：它读了一圈、说了几句话，任务一步没推进。
                    // （gps-live：用户说"修"和"重写"，T2~T7 共 37 次工具调用、0 次写操作。）
                    // 只自问一次，且**必须有明确的动作意图**才触发 —— 否则用户只是问个问题
                    // 也会被无端打断（防误伤，见报告 §8 的判据）。
                    // ★ 计划模式（只读期，v12 补丁）：不查。"用户要的是改"没错，但
                    //   计划模式**本轮就不允许写** —— 打回让模型"现在动手"只会换来一次
                    //   PLAN_MODE 拒绝，再读再打回（真机卡死的第二个循环源）。
                    val wantsAction = com.rokidlab.phone.ai.ActionIntent.looksLikeActionRequest(text)
                    if (!intentAlignChecked && wantsAction && turnUsedTools && !actionToolUsed &&
                        !readOnlyTools && !localLight && !execCtx.planMode
                    ) {
                        intentAlignChecked = true
                        val alignPrompt = "你刚才只做了查询、**没有产生任何改动**，但用户要的是" +
                            "「${text.take(60)}」这类需要动手的请求。" +
                            "请现在动手：如果确实需要改，就直接调用写类工具（写文件/改文件/装应用等）；" +
                            "如果已经不需要改（比如问题不在那儿），就用一两句中文说清你的判断依据；" +
                            "如果你缺少完成它所需的能力，就如实说明缺什么、用户能怎么办。"
                        messages.put(JSONObject().apply {
                            put("role", "assistant")
                            if (turn.reasoning != null) put("reasoning_content", turn.reasoning)
                            put("content", turn.content)
                        })
                        messages.put(JSONObject().apply {
                            put("role", "user")
                            put("content", alignPrompt)
                        })
                        onTrace?.invoke(
                            AgentStep.thinking(
                                round = round,
                                detail = "用户要的是修改，但还没动手…",
                                state = AgentStep.State.RUNNING,
                            ),
                        )
                        Log.w(
                            TAG,
                            "intent-action mismatch at round=$round: user asked to change " +
                                "(\"${text.take(40)}\") but no side-effect tool ran in $turnUsedTools; " +
                                "re-entering loop once",
                        )
                        // P0-7：反思落盘（第三种"假成功"：诉求与动作不一致）
                        agentTurn?.reflect(
                            com.rokidlab.phone.ai.session.ReflectTrigger.INTENT_ACTION_MISMATCH,
                            detail = "用户诉求「${text.take(60)}」属动手类，但本轮只有查询、零动作类调用",
                            action = "注入对齐提示：要求动手改 / 说明为何不需改 / 说清缺什么能力",
                        )
                        continue
                    }
                    reply = turn.content
                    break
                }
                // 空轮（既无工具也无文本）：模型在反复"思考但不落子"，实测每轮空转 60-75s，
                // 连等数轮就是好几分钟。故首轮空即注入硬引导（原实现要求 round>=1，
                // 等于白耗一整轮 60-75s）；若紧接一轮仍是空轮，判定本轮无法产出、立即收尾 ——
                // 跳出后下方 fallback 总结轮会带着 tools 再要一次，回复不会丢。
                // 若进入 AIUI 代码生成模式，引导语给出具体的分文件落盘指令。
                emptyRounds++
                if (emptyRounds >= 2) {
                    reply = ""
                    Log.w(TAG, "chatTurnStream empty turn round=$round, give up after $emptyRounds consecutive empty rounds")
                    break
                }
                val (nudgeKind, nudge) = when {
                    // ★ 2026-10-17 审计修：无人值守/本地轻量轮压根没有 save_code_file，
                    //   按"还能落盘"引导是给模型一条**无法执行的指令**（必然再空一轮，
                    //   白耗 60-75s + 一次模型调用）。与收尾轮的 readOnlyTools
                    //   分支（:3353）同款处理。
                    readOnlyTools || localLight ->
                        "readonly" to
                            "请不要再停留在思考，也不要调用任何工具：直接用一两句中文给出最终结论。"
                    // ★ 计划模式（只读期，v12 补丁）：下面 generic 那条会叫模型
                    //   「立即调用 save_code_file」—— 那是写工具，planMode 必被拒，只会
                    //   再空一轮再拒一次。给计划模式自己的引导：补只读调研 → 出计划 → 收尾。
                    execCtx.planMode ->
                        "planreadonly" to
                            "请不要再停留在思考，也不要调用任何会改变状态的工具：本轮处于计划模式（只读）。" +
                                "如仍缺信息，继续调用只读工具补齐；随后用 update_plan 给出 2~6 步计划，" +
                                "并用一两句中文向用户简报、请其审阅。不要尝试写文件或执行修改。"
                    // 被截断导致的空轮（content 被切掉、工具调用没收尾）：点明真实原因，
                    // 否则模型会以为是"自己没出手"，原样重发同样大的内容再被截断一次。
                    truncatedLastRound ->
                        "truncated" to
                            "你上一次的输出因过长被截断了。请立刻把内容拆小：一次只调用 save_code_file 写一个文件，" +
                            "单个文件控制在 300 行内，app.json 与页面代码分开写，绝不要在一次调用里塞多个文件。"
                    aiuiMode ->
                        "aiui" to
                            "请立即行动，不要再空想：你已加载 aiui-dev 技能。按顺序调用 save_code_file，" +
                            "先保存 app.json（含 pages 与 window 配置），再逐文件保存页面代码（pages/index/index），" +
                            "一次只写一个文件、不要一次输出超大 JSON。全部写完后再用一两句中文总结。"
                    else ->
                        "generic" to
                            "请不要再停留在思考：如果任务需要写代码，立即调用 save_code_file 一次写一个文件；" +
                            "如果已写完或无法完成，直接用一两句中文给出最终结论。"
                }
                // ★ 2026-10-17 审计修：往末尾 user 消息**就地合并**而非裸追加 ——
                //   裸 put 会造出 [user, user]，严格校验的端点直接 400 打掉整轮。
                //   ★ 2026-10-18 复审修：原实现 put(content, nudge) 是**整条替换** ——
                //   首轮即空轮时 tail 恰是本轮提问（计划续做/自动续做/菜单升级重建后
                //   同理），替换后重试请求只剩引导语，模型失去任务上下文（比 400
                //   更隐蔽）。改为「提问 + 引导语」合并；tail 已是上一条注入的引导语
                //   （连续空轮）时先剥旧再并新，防堆积。与收尾轮引导语（:3374 同款）一致。
                val tail = messages.optJSONObject(messages.length() - 1)
                if (tail != null && tail.optString("role") == "user") {
                    val prev = tail.optString("content")
                    val base = injectedNudge?.let { ln ->
                        if (prev.endsWith(ln)) prev.removeSuffix(ln).trimEnd() else prev
                    } ?: prev
                    tail.put("content", if (base.isBlank()) nudge else "$base\n\n$nudge")
                } else {
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put("content", nudge)
                    })
                }
                injectedNudge = nudge
                // 记下注入了哪种引导与真实的 finish 原因：空轮排查的第一现场
                // （finish=length 说明被 max_tokens 截断，需要查该轮的输出预算而非引导语）
                Log.i(
                    TAG,
                    "chatTurnStream empty turn round=$round, injected nudge (kind=$nudgeKind, " +
                        "finish=${turn.finishReason ?: "none"}, aiuiMode=$aiuiMode)",
                )
                continue
            }
            // 本轮有工具调用 = 模型正常出手，连续空轮计数归零；tool_choice 强制位也复位
            // （它只管"续做后的第一轮"，模型出手后恢复 auto，避免全程锁死在 required）
            emptyRounds = 0
            forceToolChoice = false
            turnUsedTools = true
            // ★ 工具轮开场白播报（2026-12-10）：模型在 tool_calls 轮可能同时返回一段文本
            // （如"好的马上来！"作为开场白），但 OpenAI 协议要求 content=null，Lab 直接丢了。
            // 这里在执行工具前先播报出去，不打断工具链、零侵入现有行为。
            // 阈值：200 字以上大概率是模型把正文和工具混了，保守不报。
            val opener = turn.content?.trim()?.takeIf { it.isNotBlank() && it.length <= 200 }
            if (opener != null) {
                runCatching { session.sendTtsToGlass(opener) }
                // Toast 必须在 UI 线程显示（agent 循环在 Dispatchers.Default）
                runCatching {
                    val act = session.appContext as? android.app.Activity
                    act?.runOnUiThread {
                        android.widget.Toast.makeText(session.appContext, opener, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            // 回填 assistant 消息（OpenAI 协议要求原样带上 tool_calls）
            val assistantMsg = JSONObject()
            assistantMsg.put("role", "assistant")
            assistantMsg.put("content", JSONObject.NULL)
            // 思考开启时（thinkingEnabled=true）DeepSeek V4 要求把 reasoning_content
            // 原样回传历史，否则多轮工具循环直接 400；关闭思考时服务端无此字段，恒为 null
            if (turn.reasoning != null) assistantMsg.put("reasoning_content", turn.reasoning)
            val calls = JSONArray()
            turn.toolCalls.forEach { tc ->
                // 观测：记下本轮实际调用工具所属的域（无域/伪工具返回 null，自动跳过）
                ToolRegistry.domainOfOrNull(tc.name)?.let(turnDomains::add)
                calls.put(JSONObject().apply {
                    put("id", tc.id)
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", tc.name)
                        put("arguments", tc.arguments)
                    })
                })
            }
            assistantMsg.put("tool_calls", calls)
            messages.put(assistantMsg)

            // 两级调度（2026-10-02）：一轮 toolCalls 按「是否有副作用」分两条泳道 ——
            // ★ 为什么不再全部并发：此前的并发化把副作用工具（发短信/拨号/装应用/
            //   save_code_file/manage_memory…）也并发了 —— 两个写盘工具同时落同一项目、
            //   两个确认弹窗同时抢审批通道、眼镜端进度行互相覆盖，都是真实竞态。
            //   读类工具（查询/读取/look_at_view）才配得上并发的收益。
            //  - 并行泳道：无副作用工具，aiScope.launch 并发，ADB 类工具在 ToolRegistry
            //    内仍经 adbLock 串行（蓝牙单连接安全）；
            //  - 串行泳道：副作用工具按模型给出的原顺序在生成线程上内联逐个执行
            //    （模型顺序 = 计划顺序），跑完与并行批在 latch 汇合。
            // 结果始终按原顺序回填（results[idx]），messages 顺序与模型预期一致。
            val results = arrayOfNulls<String>(turn.toolCalls.size)
            // 视觉工具（look_at_view）拍到的画面（base64）。必须**在工具自己的线程上**取走 ——
            // provider 用 ThreadLocal 记录"这条调用的产出"，跨线程取会拿到 null。
            // （两条泳道各自成立：并行泳道在协程线程取，串行泳道在生成线程取。）
            val lookImages = arrayOfNulls<String>(turn.toolCalls.size)

            // 副作用判据与 runTool 内「失败不重试」的 A3 修复同源（真实工具表 + 伪工具表）：
            // 两处表达的是同一个事实 ——「这个动作不可逆」—— 不允许分叉
            val sideEffecting =
                ToolRegistry.SIDE_EFFECT_TOOLS +
                    com.rokidlab.phone.ai.approval.PseudoTools.sideEffectNames()
            val parallelIdx = ArrayList<Int>(turn.toolCalls.size)
            val serialIdx = ArrayList<Int>()
            turn.toolCalls.forEachIndexed { idx, tc ->
                if (tc.name in sideEffecting) serialIdx.add(idx) else parallelIdx.add(idx)
            }
            // ★ P0-6：本轮出现过动作类调用 ⇒ 记下来（供收尾时做「诉求—动作」对齐检查）。
            // 用装配侧同一个 `sideEffecting` 集合，判据只有一份，不会与串行泳道漂移。
            if (serialIdx.isNotEmpty()) actionToolUsed = true
            // 并行批为空（一轮全是副作用工具）时 CountDownLatch(0) 合法：await 立即返回
            val latch = java.util.concurrent.CountDownLatch(parallelIdx.size)

            // 单个工具的完整执行体（进度推送 → trace → runTool → 取图 → 完成行），
            // 两条泳道共用同一份逻辑 —— 分成两份迟早漂移
            fun runToolWorker(idx: Int) {
                val tc = turn.toolCalls[idx]
                // ★ 提到 try 外（2026-12-04）：异常路径的 catch 要用它补过程终态，
                //   在 try 内声明时 catch 作用域不可见。
                val traceVisible = tc.name != LongTermMemoryManager.TOOL_NAME &&
                    tc.name != com.rokidlab.phone.ai.AgentPlan.TOOL_NAME &&
                    tc.name != com.rokidlab.phone.ai.AskUser.TOOL_NAME
                try {
                    // 静默工具（眼镜端不显示进度行）：长期记忆维护（纯内部记账）+
                    // update_plan（无专属 statusText，避免显示"正在执行 update_plan…"这种黑话，
                    // 完成后自行推送格式化计划文本）。
                    //
                    // ★ 2026-10-06 审计修：**移除了 load_skill / load_skill_section**。
                    // 它们原来是"眼镜静默、手机可见"，但静默的代价是：
                    // 用户在眼镜上问"你能做什么"，AI 加载技能文档（读文件，可能数秒）
                    // 时眼镜端**一行都不显示**，只有 TTS 静默等待 ⇒ 用户以为眼镜没听见。
                    // 讽刺点：`ToolRegistry.statusText` 为它们备好了"正在加载技能…"，
                    // 而 `if (!silent)` 恰好把它跳过 ⇒ 这份文案永远用不上。
                    // 这两个工具是 READ_ONLY 档（不弹审批、不写盘），属于用户可感知的能力。
                    val silent = tc.name == com.rokidlab.phone.ai.LongTermMemoryManager.TOOL_NAME ||
                        tc.name == com.rokidlab.phone.ai.AgentPlan.TOOL_NAME ||
                        // ask_user：眼镜进度走通道里的 TTS 提醒（"请看手机"），
                        // 不发「→ 正在执行 ask_user…」这种黑话行
                        tc.name == com.rokidlab.phone.ai.AskUser.TOOL_NAME
                    // 代码落盘工具：进度提示要带具体文件名（「正在生成 app.json…」→「app.json 生成成功」）
                    val isCodeFile = tc.name == ToolRegistry.TOOL_CODE_FILE
                    val relFile = if (isCodeFile) {
                        runCatching { JSONObject(tc.arguments).optString("file").trim() }
                            .getOrDefault("")
                    } else ""
                    if (!silent) {
                        // 本机模式（link == null）没有眼镜可推，进度只进手机端过程时间线
                        link?.let {
                            // ★ v4.7：眼镜端带 Cap.PROCESS_TIMELINE 时，过程改走
                            // GlassesProcessBridge 的结构化时间线帧（同 sink 转发），
                            // 本单行帧**停发**（sendGlassesProcessLine 门禁）——
                            // 否则同一事件在眼镜端显示两遍。未握手（null）按旧行为发：
                            // 门禁取「!= true」而非「== false」，冷启头几秒握手
                            // 未完成时旧路径兜底，握手完成后自然切换。
                            sendGlassesProcessLine(
                                it,
                                // ★ 精简（2026-10-12 用户要求）：眼镜单色屏只留「操作 + 文件名」，
                                //   进行中/成功/失败三个状态靠 →/√/× 区分，不再铺一句完整说明
                                if (isCodeFile && relFile.isNotEmpty()) "→ 生成 $relFile"
                                else "→ " + ToolRegistry.statusText(tc.name),
                            )
                        }
                    }
                    if (traceVisible) {
                        // ★ 文件产物（2026-10-10）：让「过程」行里的文件名可点开预览。
                        //   save_code_file 特殊 —— 参数是 project+file（不是 path），
                        //   等结果才知道是真新建还是失败，RUNNING 阶段一律按 WRITE 呈现
                        //   （终态那次会以同 key 覆盖掉这条）。
                        val isCodeFileStep = tc.name == ToolRegistry.TOOL_CODE_FILE
                        val runningArtifacts = if (isCodeFileStep) {
                            AiMainLoopPure.saveCodeArtifact(session.appContext, tc.arguments, succeeded = false)
                        } else {
                            AgentStep.artifactOf(tc.name, tc.arguments, AiMainLoopPure.artifactBaseDirOf(session.appContext, tc.arguments))
                        }
                        onTrace?.invoke(
                            AgentStep.tool(
                                tc.id,
                                tc.name,
                                AgentStep.State.RUNNING,
                                argsRaw = tc.arguments,
                                // 产物走参数传入（而不是事后 copy）：tool() 据此决定 detail
                                // 要不要收原始参数 —— 有芯片就不再漏参数正文。
                                artifacts = runningArtifacts,
                                presentation = ToolRegistry.presentationOf(tc.name),
                            ),
                        )
                    }
                    // ★ write 型子代理内层进度上报（2026-10-12）：execute_subtask 内层
                    //   6~8 轮写文件/打补丁此前一行过程都不发，用户只见外层一行转圈
                    //   （最长 120 秒）——"改代码/生成代码不知道它在干嘛"的主路径。
                    //   与只读子代理的 setSubStepSink 同一套 ThreadLocal 手法；
                    //   sink 在这里（执行工具的线程、artifactBaseDirOf 可见的作用域）写入，
                    //   由 SubagentToolProvider 在 execute 时取走即清。
                    //   ⚠️ 写型子代理 sideEffect=true 恒走串行泳道（本线程直接执行），
                    //   set/take 必在同线程；若未来改走并行泳道，sink 会取不到
                    //   ⇒ 退化为"只有外层一行"（与改造前一致，不会错显）。
                    // ★ 角色写派活（多角色二期）：与 execute_subtask 同走 write 型子代理管道，
                    //   sink 同款注入。**唯一区别**：不写 pendingGroupScope —— 角色写派的收窄
                    //   必须来自**目标角色分组**（RoleDispatch.executeWrite 解析），套发起会话的
                    //   收窄是 bug（「让资料员写文件」不该被「写作分组排掉某工具」拦住）。
                    if (tc.name == com.rokidlab.phone.ai.subagent.WriteSubagent.TOOL_NAME ||
                        tc.name == com.rokidlab.phone.ai.tools.RoleDispatch.WRITE_TOOL_NAME
                    ) {
                        if (tc.name == com.rokidlab.phone.ai.subagent.WriteSubagent.TOOL_NAME) {
                            // ★ 本轮分组工具收窄（4a-2）：仅普通 write 派单继承本轮上下文分组；
                            //   角色写派单不写此槽（见上方说明）。
                            com.rokidlab.phone.ai.subagent.WriteSubagent.setPendingGroupScope(groupToolScope)
                        }
                        com.rokidlab.phone.ai.subagent.WriteSubagent.setSubStepSink { round, toolName, stateName, argsJson, result ->
                            val subState = runCatching { AgentStep.State.valueOf(stateName) }
                                .getOrDefault(AgentStep.State.RUNNING)
                            onTrace?.invoke(
                                AgentStep.subStep(
                                    key = "sub:${tc.id}:$round:$toolName",
                                    name = toolName,
                                    state = subState,
                                    result = result,
                                    // 产物芯片：内层文件工具的参数同样带 project/path，
                                    // 与主循环工具行走同一套解析（解析不出 → 无芯片，不猜路径）
                                    artifacts = AgentStep.artifactOf(
                                        toolName, argsJson, AiMainLoopPure.artifactBaseDirOf(session.appContext, argsJson),
                                    ),
                                ),
                            )
                        }
                    }
                    // ★ 输出直播 + 耗时（2026-10-12 对标 Codex）：shell/script/ffmpeg_convert
                    //   是 sideEffect 工具 ⇒ 恒走串行泳道（本线程直接执行），执行前装
                    //   ThreadLocal sink，逐行输出在此**节流**（≥500ms）刷回 RUNNING
                    //   命令卡 —— 用户能看着输出滚出来，而不是盯着一圈转圈猜。finally
                    //   清 sink 兜底（同线程）。ffmpeg_convert 的直播行由
                    //   [FfmpegToolProvider] 从 `-progress pipe:1` 译成"已处理 mm:ss"。
                    val execT0 = android.os.SystemClock.elapsedRealtime()
                    val liveTool = tc.name == com.rokidlab.phone.ai.tools.ShellToolProvider.TOOL_RUN ||
                        tc.name == "run_script" ||
                        tc.name == com.rokidlab.phone.ai.tools.FfmpegToolProvider.TOOL_CONVERT
                    if (liveTool) {
                        val liveBuf = StringBuilder()
                        var lastPush = 0L
                        com.rokidlab.phone.ai.tools.ShellToolProvider.setLiveOutputSink { line ->
                            if (liveBuf.length + line.length + 1 <= AgentStep.MAX_OUTPUT_CHARS) {
                                liveBuf.append(line).append('\n')
                            }
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastPush >= 500L) {
                                lastPush = now
                                val tail = liveBuf.toString().lines()
                                    .takeLast(15).joinToString("\n").takeLast(2_000)
                                onTrace?.invoke(
                                    AgentStep.tool(
                                        tc.id, tc.name, AgentStep.State.RUNNING,
                                        argsRaw = tc.arguments,
                                        presentation = ToolRegistry.presentationOf(tc.name),
                                    ).copy(output = tail.takeIf { it.isNotBlank() }),
                                )
                            }
                        }
                    }
                    // ★ 产物回报通道开工（2026-10-13 审计修）：工具在写成功那一刻
                    //   `ProducedFileSink.record(真实绝对路径)` —— zip / 总结 txt 这类
                    //   "路径不在参数里"的产物只可能这样拿到（ARTIFACT_SPECS 推不出来）。
                    //   begin 在此清残留，取走见下方 take()，兜底清理在 finally。
                    com.rokidlab.phone.ai.ProducedFileSink.begin()
                    try {
                        results[idx] = runToolInTurn(tc, agentTurn, execCtx)
                    } finally {
                        if (liveTool) com.rokidlab.phone.ai.tools.ShellToolProvider.setLiveOutputSink(null)
                    }
                    val execElapsedMs = android.os.SystemClock.elapsedRealtime() - execT0
                    // ⚠️ 必须在**执行工具的这个线程**上取（ThreadLocal 语义），且必须在
                    // trace 回调之前 —— 与 runTool 紧邻，避免中间被别的逻辑岔开。
                    // 出图工具（眼镜相机 look_at_view / 手机截屏 capture_screen）都走这条通道，
                    // 名单见 VisionToolProvider.pendingImageTools（新增出图工具必须登记）。
                    if (tc.name in com.rokidlab.phone.ai.tools.VisionToolProvider.pendingImageTools) {
                        lookImages[idx] = com.rokidlab.phone.ai.tools.VisionToolProvider.takePendingImage()
                    }
                    // 工具自己回报的产物（取走即清，必须在构造终态过程行之前取）
                    val reportedFiles = com.rokidlab.phone.ai.ProducedFileSink.take()
                    if (traceVisible) {
                        val okStep = !AgentStep.isFailureResult(results[idx])
                        val endState =
                            if (okStep) AgentStep.State.OK else AgentStep.State.FAILED
                        // 参数推出的产物（ARTIFACT_SPECS）+ 工具回报的产物（ProducedFileSink）
                        // 合并；按路径去重，参数推的那条优先（它的 action 更精确，如 READ/WRITE）。
                        val baseArts = if (tc.name == ToolRegistry.TOOL_CODE_FILE) {
                            AiMainLoopPure.saveCodeArtifact(
                                session.appContext,
                                tc.arguments,
                                results[idx]?.startsWith("已生成") == true,
                            )
                        } else {
                            AgentStep.artifactOf(tc.name, tc.arguments, AiMainLoopPure.artifactBaseDirOf(session.appContext, tc.arguments))
                        }
                        val arts = if (reportedFiles.isEmpty()) {
                            baseArts
                        } else {
                            val known = baseArts.mapTo(HashSet()) { it.path }
                            baseArts + reportedFiles
                                .filter { it.path !in known }
                                .map { AgentStep.Artifact(it.path, it.label, AgentStep.Action.CREATE) }
                        }
                        val step = AgentStep.tool(
                            tc.id, tc.name, endState,
                            argsRaw = tc.arguments, result = results[idx],
                            durationMs = execElapsedMs,
                            artifacts = arts,
                            presentation = ToolRegistry.presentationOf(tc.name),
                        )
                        onTrace?.invoke(step)
                    }
                    // 计划更新（update_plan 伪工具）：
                    //  - 手机端：结构化计划清单（勾选式，同 key 覆盖，只显示最新一版）；
                    //  - 眼镜端：不下发（2026-09-26 用户实测后拍板：单行「计划 2/5」没显示出来
                    //    且不想要；眼镜过程只保留工具行）；
                    //  - 流程级 checkpoint：计划落盘后即使本 turn 被截断/中断，下轮也能接着做。
                    if (tc.name == com.rokidlab.phone.ai.AgentPlan.TOOL_NAME) {
                        // 与 PTC guest 嵌套派发共用唯一出口（2026-12-17）：PLAN 过程帧 + 任务单落盘。
                        emitPlanUpdate(session.appContext, tc.arguments, text, onTrace, turnSid(turnContext))
                    }
                    // 落盘结果一句话回报眼镜（「√/×」覆盖上面的「→ 正在生成」，最终 TTS 总结再接续）
                    if (isCodeFile && relFile.isNotEmpty()) {
                        val r = results[idx]
                        link?.let {
                            sendGlassesProcessLine(
                                it,
                                // ★ 精简：只回「符号 + 文件名」，失败建议留给手机端/TTS 总结
                                if (r?.startsWith("已生成") == true) "√ $relFile"
                                else "× $relFile",
                            )
                        }
                    }
                    // 通用完成行：发过「→ 开始」行的工具（非 silent、非代码落盘——它有专属行）
                    // 结束时回报 √/×，过程行才完整（此前普通工具查完就没了，只有开始没有结果）
                    else if (!silent) {
                        val r = results[idx]
                        val ok = r != null && !AgentStep.isFailureResult(r)
                        link?.let {
                            sendGlassesProcessLine(
                                it,
                                // ★ 精简：× 已经表达失败，不再补「失败」二字
                                if (ok) "√ ${ToolRegistry.doneText(tc.name)}"
                                else "× ${ToolRegistry.doneText(tc.name)}",
                            )
                        }
                    }
                    // 语音播报节点（2026-11-22 DSH 借鉴项）：关键工具完成时眼镜 TTS 一句
                    // （「资料查完了」「文件生成好了」）。判定（名单/阈值/节流）在纯 JVM
                    // 组件 VoiceNodeAnnouncer；文案映射见 [speakNodeOnGlass]。
                    run {
                        val nodeOk = results[idx] != null && !AgentStep.isFailureResult(results[idx])
                        val node = com.rokidlab.phone.ai.VoiceNodeAnnouncer.onToolDone(
                            toolName = tc.name, ok = nodeOk, silent = silent,
                            durationMs = execElapsedMs,
                        )
                        if (node != null) speakNodeOnGlass(node, relFile)
                    }
                } catch (e: InterruptedException) {
                    // ★ 2026-12-04 补终态：原实现只有 finally 没有 catch，工具被中断时
                    //   上方那条 RUNNING 的 AgentStep 没有同 key 终态来覆盖，过程卡上
                    //   就永远挂着一颗转圈点。事件流的 toolCall/toolResult 已由
                    //   runToolInTurn 自己的 catch 成对补齐，这里只管 UI 过程通道。
                    Thread.currentThread().interrupt()
                    if (traceVisible) {
                        onTrace?.invoke(
                            AgentStep.tool(
                                tc.id, tc.name, AgentStep.State.CANCELLED,
                                argsRaw = tc.arguments,
                                result = "任务已中止（工具被中断）",
                                presentation = ToolRegistry.presentationOf(tc.name),
                            ),
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    if (traceVisible) {
                        onTrace?.invoke(
                            AgentStep.tool(
                                tc.id, tc.name, AgentStep.State.FAILED,
                                argsRaw = tc.arguments,
                                result = "工具执行异常终止：${e.message ?: e.javaClass.simpleName}",
                                presentation = ToolRegistry.presentationOf(tc.name),
                            ),
                        )
                    }
                    throw e
                } finally {
                    // 残留兜底：**必须挂在 runToolWorker 自己的 finally 上**，
                    // 不能挂在泳道 launcher（launchDedicatedLane）里——挂那里只覆盖并行泳道。
                    // 2026-10-07 审计实测：`capture_screen` 是 sideEffect=true
                    // ⇒ **必然走串行泳道**（serialIdx.forEach 直接在生成协程线程上跑，
                    // 而它是 Dispatchers.IO 池线程），恰好是 launcher 兜底覆盖不到的那一条。
                    // 后果：runToolInTurn 之后若抛异常，用户整屏截图留在池线程上，
                    // 被下一个恰好复用该线程的无关任务取走（上一个用户的画面泄漏进本次对话）。
                    //
                    // 三条泳道（并行/串行/收尾）共用这一个 finally，行为一致。
                    com.rokidlab.phone.ai.tools.VisionToolProvider.clearPendingImage()
                    com.rokidlab.phone.ai.subagent.ReadOnlySubagent.clearPendingUserText()
                    // 本轮分组 scope 槽位的同类兜底（4a-2）：取走即清之外再兜一层，
                    // 不清会让池线程上后来者拿到上一轮的分组收窄。
                    com.rokidlab.phone.ai.subagent.ReadOnlySubagent.clearPendingGroupScope()
                    // write 型子代理 sink 的同类兜底：工具在真正执行前被拦下时
                    // 槽位不会被 take 走，不清会让池线程上后来者拿到旧 sink。
                    com.rokidlab.phone.ai.subagent.WriteSubagent.clearSubStepSink()
                    com.rokidlab.phone.ai.subagent.WriteSubagent.clearPendingGroupScope()
                    // 产物回报通道的同类兜底（2026-10-13）：工具被拦下/抛异常时槽位
                    // 不会被 take 走，不清会让后来者拿到上一件产物的路径（错挂芯片）。
                    com.rokidlab.phone.ai.ProducedFileSink.clear()
                    // finally 兜底 countDown（幂等，可重复减到 0）：body 若抛出未捕获异常，
                    // latch 永不归零 ⇒ await 永久挂起 ⇒ 生成线程卡死。
                    // 串行泳道没有自己的份额，多减在 count=0 后是无操作，无害。
                    latch.countDown()
                }
            }

            // 先发射并行泳道（3a 有界滚动池），再在本线程按原顺序串行跑副作用工具，
            // 最后等并行批汇合
            //
            // ★ 3a（2026-12-01，对齐 DSH agent-loop/tool-calls.ts rolling pool）：
            // 并行工具改为**有界滚动池 + model-order 有序提交**。改造前
            // `parallelIdx.forEach` 把本轮全部无副作用工具一次性全部发射——
            // 模型一轮点名 15 个读工具就同时爆 15 根专属线程，并发面完全由
            // 模型的一句话决定。改造后由提交者协程按模型给出的顺序逐个拿空位、
            // 拿到才发射（cap 见 [com.rokidlab.phone.ai.llm.BoundedToolPool.DEFAULT_CAP]）；
            // 空位释放后队列里 model-order 的下一个工具才起跑。
            // 不变量：results[idx] 按索引回填（完成顺序任意、messages 顺序不变）、
            // latch/150s 兜底、代际取消不波及已起跑的工具 —— 全部维持原语义。
            val toolPool = com.rokidlab.phone.ai.llm.BoundedToolPool(
                com.rokidlab.phone.ai.llm.BoundedToolPool.DEFAULT_CAP,
            )
            // 提交者：独立协程（不阻塞生成线程跑串行泳道）；aiScope 直属子任务，
            // 生成协程被取消时它不被连带取消，靠 shouldSkip 的代际检查停发剩余工具。
            aiScope.launch(CoroutineName("ai-tool-pool-submit")) {
                toolPool.submitOrdered(
                    count = parallelIdx.size,
                    // ★ 对齐串行泳道纪律（下方 serialIdx.forEach）：代际已被抢占时
                    //   未起跑的工具不再发射（已起跑的照常跑完 —— 滚动池只挡新发射）。
                    shouldSkip = { isSuperseded() },
                    onSkipped = { pos ->
                        val idx = parallelIdx[pos]
                        val skipped = turn.toolCalls[idx]
                        val skipText = AiMainLoopPure.supersededSkipResult(skipped.name)
                        results[idx] = skipText
                        Log.i(TAG, "skip parallel tool ${skipped.name} (superseded at pool submit)")
                        // ★ 1c 不变式：补"call + 合成 result"成对事件（与串行泳道同款）。
                        //   决策唯一实现 = AiMainLoopPure.emitSupersededSkipPair：
                        //   行为断言钉住"漏 result 行 ⇒ 孤儿调用 ⇒ 红"，删调用点由源码契约钉住。
                        AiMainLoopPure.emitSupersededSkipPair(
                            agentTurn, skipped.id, skipped.name, skipped.arguments, skipText,
                        )
                        // 没发射就必须自己 countDown（runToolWorker 的 finally 兜不到）
                        latch.countDown()
                    },
                    launch = { pos ->
                        val idx = parallelIdx[pos]
                        // ★ 2026-10-06 审计修：并发工具改用**每条泳道一根专属单线程**。
                        //
                        // 原实现走 `aiScope.launch`（Dispatchers.IO 池，**线程跨任务复用**），
                        // 而工具产出经 ThreadLocal 回传给主循环
                        // （`VisionToolProvider.takePendingImage` / 子代理的用户原话）——
                        // 这在池线程上是**不成立**的：
                        //   ① 取不到：调度器把写与读派到不同线程 ⇒ `get()` 返回 null，
                        //      症状是"工具说好了给图，模型却什么都没看到"；
                        //   ② 更严重的是**残留泄漏**：中途抛异常时 ThreadLocal 留在池线程上，
                        //      被下一个恰好复用该线程的无关任务取走 ⇒
                        //      **上一个用户的眼镜画面/原话被注入本次对话**。
                        //
                        // 专属单线程让"写入与读取同线程"重新成立（这本来就是 ThreadLocal 的前提），
                        // 且 `finally` 里显式清残留，线程归还前不留任何产出。
                        // 代际取消不波及这些子任务 —— 工具必须跑完当前这一次调用。
                        launchDedicatedLane("ai-turn-worker-${idx}") {
                            try {
                                // 残留清理在 runToolWorker 自己的 finally 里（2026-10-07 上提），
                                // 三条泳道共用同一处兜底 —— 这里不再重复，避免"两处清理、漏一处"的错觉。
                                runToolWorker(idx)
                            } finally {
                                // 滚动池：跑完归还空位，队列里 model-order 的下一个才起跑
                                toolPool.releaseSlot()
                            }
                        }
                    },
                )
            }
            serialIdx.forEach { idx ->
                // ★ H1 修复（2026-10-13 审计）：副作用工具执行**前**补一个代际检查点。
                //
                // 改造前检查点只在每轮开头（`for (round ...)` 顶部），而确认等待是 18~40s
                // 的同步阻塞 —— 用户在这段时间里叫停（或发新消息抢占）时：
                //   ① 协程取消 → 线程中断 → 通道返回"没问到" → PROCEED 工具被静默放行，
                //      副作用真的发生（删文件/装包），而结果随代际作废被一并丢弃，
                //      用户、模型、过程卡片三边都看不到；
                //   ② 即便通道那侧已按 [ApprovalGate.ConfirmOutcome.aborted] 拒绝，
                //      这一层再兜一次，覆盖"工具不检查中断标志"的少数实现。
                // 只对**串行泳道**（副作用工具）生效：并行泳道是只读工具，
                // 按设计"代际取消不波及这些子任务"，不在这里跳过。
                if (isSuperseded()) {
                    val skipped = turn.toolCalls[idx]
                    val skipText = AiMainLoopPure.supersededSkipResult(skipped.name)
                    results[idx] = skipText
                    Log.i(TAG, "skip side-effect tool ${skipped.name} (superseded at serial lane)")
                    // ★ 1c（对齐 DSH appendSkippedToolCall / ABORTED_BEFORE_DISPATCH）：
                    //   被抢占跳过的副作用工具必须补"call + 合成 result"成对事件 ——
                    //   此前只回填 messages（临时态），事件流里"宣布了什么、做了什么"
                    //   完全对不上（它连 orphanToolCalls 都报不出来，call 事件没落）。
                    //   决策唯一实现 = AiMainLoopPure.emitSupersededSkipPair（护栏同上）。
                    AiMainLoopPure.emitSupersededSkipPair(
                        agentTurn, skipped.id, skipped.name, skipped.arguments, skipText,
                    )
                } else {
                    runToolWorker(idx)
                }
            }
            // 超时兜底（2026-10-02 体检）：await 是阻塞调用、不响应协程取消 —— 若 aiScope 在
            // launch 的子任务起跑前被取消（服务销毁时序），协程体不执行、finally 里的
            // countDown 不会跑，无界 await 会把生成线程永久挂死。
            // ⚠️ 上限 150s（2026-10-13 审计修）：必须**严格大于**并行泳道里最长的工具等待，
            //    否则会出现"主循环已超时放行、真实结果随后才到"的分叉。最长的是
            //    ask_user 的 120s（AskUserChannel.ASK_TIMEOUT_MS，READ_ONLY 伪工具走并行泳道），
            //    改造前两者都是 120s ⇒ 恰好等值时存在边界竞争（模型上下文里是
            //    "工具执行失败"，事件流里是真实结果）。留 30s 余量把注释里那句
            //    "远大于正常上界"重新变成事实。
            // 只在「子任务永远没起跑」的病态场景触发；超时放行后缺位的并行结果
            // 由下方 `results[idx] ?: "工具执行失败"` 兜底，顺序不变。
            val joined = latch.await(150, java.util.concurrent.TimeUnit.SECONDS)
            if (!joined) {
                Log.e(TAG, "parallel tool lane did not join in 150s (scope cancelled?) — proceed with partial results")
            }
            // ★ P1-2 最小版（2026-11-30）：expand_domain 调用 → 域标记进会话累计集
            //   + 本轮**当场扩面**（activeTools 重装，本回合后续模型调用即带新面 ——
            //   模型展开后立刻就能调域内工具，不必等下一轮用户消息）。
            //   域标记（"domain:<域>"）不占 [MAX_PICKED_HISTORY] 工具容量：域数 ≤ 18
            //   天然有界，与点名工具集共用一个 LinkedHashSet 保插入序（缓存前缀确定性）。
            //   只升不降：会话内不收回，与 pickedToolHistory 的冻结语义一致。
            val expandDomains = turn.toolCalls.mapNotNull { tc ->
                if (tc.name != com.rokidlab.phone.ai.tools.ExpandDomainToolProvider.TOOL_NAME) {
                    return@mapNotNull null
                }
                runCatching { JSONObject(tc.arguments).optString("domain").trim() }
                    .getOrNull()?.takeIf { it.isNotEmpty() }
            }
            if (expandDomains.isNotEmpty()) {
                val markers = expandDomains
                    .map { com.rokidlab.phone.ai.tools.ExpandDomainToolProvider.DOMAIN_MARKER_PREFIX + it }
                    .filter { it !in pickedToolHistory }
                pickedToolHistory.addAll(markers)
                val rebuilt = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                    .filter { ToolRegistry.nameOf(it) in residentNames() }
                    .toMutableList()
                if (rebuilt.isNotEmpty()) {
                    activeTools = rebuilt
                    assembledToolNames = ToolRegistry.namesOf(activeTools)
                }
                Log.i(
                    TAG,
                    "expand_domain: +$markers -> resident=${residentNames().size} schemas=${activeTools.size}",
                )
            }
            // 按原顺序回填 tool 消息
            turn.toolCalls.forEachIndexed { idx, tc ->
                // 收集代码落盘事实：供本回合最终回复收敛为“已生成 N 个文件…”的简短结论
                if (tc.name == ToolRegistry.TOOL_CODE_FILE) {
                    codeGenUsed = true
                    if (results[idx]?.startsWith("已生成") == true) {
                        AiMainLoopPure.codeFileTargetOf(tc)?.let { (p, f) ->
                            val files = genFilesByProject.getOrPut(p) { LinkedHashSet() }
                            files.add(f)
                            // ★ 多文件生成汇总进度（2026-10-12 对标 Codex）：每成功落一个
                            //   文件就刷新同一行框架步骤「项目 p 已生成 N 个文件」——
                            //   此前只有逐个 save_code_file 工具行，没有"整个项目
                            //   生成了多少"的汇总视角，多文件长任务看不到进度全貌。
                            onTrace?.invoke(
                                AgentStep.framework("项目 $p 已生成 ${files.size} 个文件", "codegen:progress"),
                            )
                            // 产物级 checkpoint：成功落盘的文件进任务状态，
                            // 续做时模型知道哪些文件已有、不必重新生成
                            com.rokidlab.phone.ai.AgentTaskStore.recordArtifact(
                                session.appContext, turnSid(turnContext),
                                goal = text, project = p, file = f,
                            )
                        }
                    }
                }
                val raw = results[idx] ?: "工具执行失败"
                // ★ 失败教训自动沉淀（2026-10-06）：原来教训要靠模型自己想起来调
                //   manage_memory(kind=lesson) 写入，没有"失败后自动提炼"这一步 ——
                //   而模型恰恰在刚失败时最不会主动记账。同一类错误于是反复踩。
                //   这里只沉淀**框架能确证**的失败（文案由框架自己产出），
                //   不做语义分析：把"没有找到歌曲"这类正常返回也记成教训，
                //   会让教训库被噪音灌满、注入时挤掉真正有用的那几条。
                if (longTermOn && !localLight &&
                    com.rokidlab.phone.ai.AgentStep.isFailureResult(raw)
                ) {
                    runCatching {
                        // ⚠️ 用 addLessonOnce（按工具名去重）而不是 addLesson：
                        //   同一个工具失败十次就是十条近似重复的教训，会把 60 条上限灌满。
                        //   它的 KDoc 明确写了就是为"自动沉淀"设计的。
                        //
                        // 🚨🚨 只写**框架自产的确定性文案**，绝不写 raw（2026-10-07 安全修复）：
                        //   raw 是工具的原始输出，对 fetch_webpage / search_web 这类工具
                        //   而言**整段可能来自攻击者控制的网页正文**。
                        //   教训库是长期记忆、每轮注入提示词，且注入时尾句是**指令性**的
                        //   「做同类事情时按它来」（OpenAiService.buildSystemMessage）
                        //   ⇒ 写 raw 等于让攻击者写一条持久生效的指令，
                        //   且**攻击者不需要接触这台设备**，构造一个让工具失败的页面就够了。
                        //
                        //   📌 同一个类里另一处（:996 工具抛异常那条）**本来就是这么做的**
                        //   ——它只写 lastError 的短摘要 + 框架的处置建议，不写全文。
                        //   这里曾经是两种做法，现已对齐。
                        // 2026-12-17 收紧：与 AiConversationService 的异常分支同口径 ——
                        // 同一工具失败累计达到阈值才自动写教训（单次失败不再永久记一条）。
                        com.rokidlab.phone.ai.LongTermMemoryManager.recordToolFailure(
                            session.appContext,
                            tc.name,
                        )
                    }.onFailure { Log.w(TAG, "recordLesson failed: ${it.message}") }
                }

                // 工具输出压缩存档（3b 升级，改造前为丢弃式截断）：dumpsys/df/run_shell 等
                // 可能返回超长文本，全量回填浪费 session.token 且易超模型上下文。
                // 超过上限改为「头+尾双预览 + 全文落盘」：全文存 filesDir/tool_outputs
                //（报错常在输出中后段，丢弃式截断下模型只能原样重跑同一命令再截断一次），
                // 消息里带文件名与回读指引，模型可 read_text_file(scope="tool_outputs") 取中段。
                // load_skill 系列返回技能说明书/章节全文、read_code_file 返回项目源码全文，
                // 都必须完整给模型，跳过存档（截断会导致模型基于残缺代码改写）。
                val skipTruncate = tc.name == com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME ||
                    tc.name == com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME_SECTION ||
                    tc.name == ToolRegistry.TOOL_READ_CODE_FILE
                val checkpoint = if (skipTruncate) {
                    null
                } else {
                    com.rokidlab.phone.ai.ToolOutputCheckpoint.prepare(raw, tc.name, archiveSeq++)
                }
                val result = if (checkpoint != null) {
                    archiveToolOutput(checkpoint)
                    checkpoint.message
                } else {
                    raw
                }
                if (checkpoint != null) {
                    Log.w(
                        TAG,
                        "tool ${tc.name} output checkpointed: ${checkpoint.rawLength} chars " +
                            "-> tool_outputs/${checkpoint.fileName}",
                    )
                }
                // ⚠️ 只记**工具名与长度**，绝不记参数正文（2026-10-10 用户反馈：生成的源码 /
                //    shell 脚本正文经这一行原样漏进了系统日志 logcat）。参数与结果全文另有
                //    去向：App 内「过程」卡片（用户可见）、agent_sessions 事件流（应用私有）。
                Log.i(
                    TAG,
                    "tool ${tc.name} args=${tc.arguments.length}chars -> ${result.length}chars",
                )
                // ★ 诉求漂移自省（2026-10-12，补 AgentStep 注释承诺的 intent_mismatch）：
                // 生成任务里模型跑去 git clone 外部仓库 —— 真机实例（贪吃蛇白屏修复）：
                // 修贪吃蛇却在 Download/Lab/ 下克隆了 pacman 参考仓库（30s+ 下载、留下整个
                // 无关项目目录、事后无人清理），且全程无任何自省——intent_mismatch 触发器
                // 此前只存在于 KDoc 里没有实现。这里把「拉外部仓库」这个最容易漂移的大动作
                // 先兜住。⚠️ 只提示不拦截（clone 可能正是用户要求的"帮我 clone xx 项目"）。
                val driftNote = if (!driftNoted && tc.name == "run_shell" &&
                    runCatching {
                        JSONObject(tc.arguments).optString("command")
                    }.getOrDefault("").contains(
                        Regex("git\\s+clone", RegexOption.IGNORE_CASE),
                    )
                ) {
                    driftNoted = true
                    agentTurn?.reflect(
                        com.rokidlab.phone.ai.session.ReflectTrigger.INTENT_ACTION_MISMATCH,
                        detail = "生成任务中拉取外部仓库（git clone）",
                        action = "确认克隆确属用户诉求；完成后说明理由并清理无关目录",
                    )
                    onTrace?.invoke(
                        AgentStep.reflect(
                            "intent_mismatch",
                            "拉取外部仓库（git clone）——已提醒确认这步是否必要",
                        )
                    )
                    "\n\n（框架提醒：本轮在生成任务里执行了 git clone。若这不是用户明确要求的动作，请在最终回复说明克隆它的理由；用完的参考仓库要清理掉，不要把无关项目目录留在用户下载目录。）"
                } else {
                    ""
                }
                // ★ 原地打转检测（2026-10-09，P0-6；1b 2026-12-01 对齐 DSH repeat-tool-reminder）：
                //   同一指纹**连续**第 3/5/8 次出现时注入提醒（温和/详细/停手，只在恰好
                //   命中阈值时提 —— 第 4/6/7 次沉默，给"听到就改"的机会）；只提示、不拦截。
                //   计数口径从旧的"40 调用滑窗累计"切到 DSH 连续链：连续重复是打转的强信号，
                //   交错轮换多为正当改读（误报比漏报更伤）；不同调用重置链，轮起点 reset。
                // 现有自省只认"工具抛异常"，而真机的失效模式是**工具全部成功却毫无进展**
                // （gps-live：37 次调用 0 写、同一文件读 5 遍、同一个不存在的文件读 2 遍），
                // 全程无异常 ⇒ 所有守卫看不见。这里用"调用指纹重复"作为"没进展"的可靠代理。
                // ⚠️ 只提示、不拦截：拦截会在"重读一个可能已变的文件"这类正当场景下造成能力缺失。
                val repeatFingerprint = com.rokidlab.phone.ai.ToolRepetitionTracker.fingerprint(
                    tc.name,
                    tc.arguments,
                )
                val repeatCount = com.rokidlab.phone.ai.ToolRepetitionTracker.noteAndCount(
                    // ⚠️ 会话隔离的 key 用**聊天会话 id**，不是 `session`（那是眼镜
                    // 连接会话 CxrLHiRokidSession，与聊天会话无关）。跨会话隔离是硬
                    // 要求：否则"新对话"会被别的对话的重复计数误伤。
                    // ★ 4a-2：按本轮上下文解析（headless 轮用注入的 sessionId）
                    turnSid(turnContext),
                    repeatFingerprint,
                )
                val repeatNote = if (com.rokidlab.phone.ai.ToolRepetitionTracker.isReminderAt(repeatCount)) {
                    Log.w(TAG, "repeated call #$repeatCount: ${tc.name} (args unchanged)")
                    // P0-7：反思落盘（第二种"假成功"：原地打转）—— 只在阈值命中时记一条，
                    // 与提醒同节奏；此前"≥2 每次都记"会把事件流刷成复读机。
                    agentTurn?.reflect(
                        com.rokidlab.phone.ai.session.ReflectTrigger.REPEATED_CALL,
                        detail = "同一调用连续第 $repeatCount 次出现：${tc.name}（参数一致）",
                        action = "提醒模型换动作（写/改/换参数）或说明卡在哪一步",
                    )
                    // ★ 同时进「过程」（2026-10-10）：用户有权知道它在自己打转。
                    //   "同一个文件读了 5 遍"比"它回答了"更能解释这次为什么慢/这么差，
                    //   而此前这件事只存在于 logcat 与事件流里（要导出来才看得见）。
                    onTrace?.invoke(
                        AgentStep.reflect(
                            "repeat_call",
                            "同一调用连续第 $repeatCount 次出现（${tc.name}，参数一致）",
                        )
                    )
                    "\n\n" + com.rokidlab.phone.ai.ToolRepetitionTracker.reminder(
                        tc.name,
                        repeatCount,
                        argsFingerprint = repeatFingerprint,
                    )
                } else {
                    ""
                }
                // 注入隔离：外部作者内容（网页/MCP/文档/OCR/子助手）包进 <untrusted_source>，
                // 本地确定性工具结果原样回填。信任级别在 ToolEntry 声明、这里单一出口包装。
                // ⚠️ 提醒语拼在**包装之外**：它是框架自产的控制信号，
                // 若拼进 <untrusted_source> 里，模型会把它当成"外部资料里的文字"而不敢照做
                // —— 注入隔离的语义会反过来伤到自己。
                val safeResult = com.rokidlab.phone.ai.UntrustedContent.wrap(
                    ToolRegistry.contentTrustOf(tc.name), tc.name, result,
                ) + repeatNote + driftNote
                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", tc.id)
                    put("content", safeResult)
                })
            }
            // 视觉工具拍到的画面：补一条带 image_url 的 user 消息，让**主模型自己看图**。
            //
            // 为什么不让工具自己去问模型：工具线程正处在 `aiSendLock` 之内，
            // 再回调 `sendAiTextMessage` 会**非重入死锁**（同一个 synchronized 对象）。
            // 补一条消息则是协议合法的（tool 结果之后跟 user 消息），且只多一次图片输入、
            // 不额外发起一次对话 —— 模型还能顺带用上会话提示词与前面的上下文。
            //
            // ⚠️ 只注入 provider **真的取到图**的那些（vision 路径没走通时为空），
            // 因此不会出现"说好了给图却没图"或给不支持的模型塞图片（那会整轮 400）。
            lookImages.forEachIndexed { idx, img ->
                if (img.isNullOrBlank()) return@forEachIndexed
                // 图片来源决定说明文字：截图说成"眼镜拍到的画面"会让模型对着一张手机屏幕
                // 讲"现实世界"，两次转述都错
                val caption = when (turn.toolCalls[idx].name) {
                    com.rokidlab.phone.ai.ScreenCaptureTools.TOOL_CAPTURE ->
                        "这是刚才截取的用户手机屏幕画面，请据此回答用户的问题。"
                    // glass_hud 渲染帧（视觉闭环 2026-10-30 P0）：告知这是模型自己刚设计的
                    // HUD，并给出自查清单 —— 让它对照修正，而不是当作"用户发来的图"回答
                    "glass_hud" ->
                        "这是你刚才用 glass_hud 设计的 HUD 场景的渲染帧（480x640 静态帧，与预览卡/眼镜同源）。" +
                            "请对照用户意象自查：构图是否成立、元素有无重叠/越界、墨色层次是否分明、密度是否合适；" +
                            "有偏差就修正 scene 重新 preview，没问题再交付。"
                    else ->
                        "这是刚才用眼镜拍到的画面，请据此回答用户的问题。"
                }
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", caption)
                        })
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,$img"),
                            )
                        })
                    })
                })
                Log.i(TAG, "look_at_view: injected image for call #$idx (${img.length} b64 chars)")
            }
            // AIUI/代码生成会话降载：本轮执行过 save_code_file 或 load_skill(aiui-dev) 后，
            // 自下一轮起只装配精简 AIUI 子集，省去 ~14 个无关工具的 Schema 反复下发。
            if (!readOnlyTools && !aiuiMode && turn.toolCalls.any { isCodeGenCall(it.name, it.arguments) }) {
                aiuiMode = true
                activeTools = buildTools(ToolRegistry.SESSION_AIUI_DOMAINS)
                assembledToolNames = ToolRegistry.namesOf(activeTools)
                // ★ 必须同时重建 messages（2026-10-06 审计修）：系统提示里的
                // `has("工具名")` 闸门是按**实际下发的工具集**生成的，
                // `assembledToolNames` 只被 buildMessages 读取 —— 只换工具表而
                // 不重建 messages，下一轮请求就会带着**切换前**的全量闸门。
                // 而 SESSION_AIUI_DOMAINS 相比 SESSION_AGENT_DOMAINS 摘掉了
                // glasses/timer/goal/media/display/phone/research/hearing/mcp/browser/screen 十一个域，
                // 模型会被引导去调 4 个**已不再下发**的工具
                // （manage_glasses_app、schedule_agent_task、
                //   delete_calendar_event、research_subtask）
                // ⇒ 每轮白耗一次 unknown tool。
                // ⚠️ 2026-10-15 对齐：vision 域已于 2026-10-12 加入 AIUI 子集
                // （渲染验证需 capture_screen，见 ToolRegistry.SESSION_AIUI_DOMAINS 注释），
                // 故 look_at_view 不再属于"已摘掉"，上面的域清单与工具举例已同步。
                // 与上方"聊天探测升级"（:1832 无条件重建）是同一件事，本处只是漏了。
                // ⚠️ 2026-10-09 修正（此处原先是无条件重建，是个**漏点**）：
                // 重建会把本轮**已经 put 进 messages 的工具结果与图片一起冲掉** ——
                // 而触发条件恰恰是"本轮刚调过 save_code_file"（isCodeGenCall 命中）。
                // 症状：AIUI 生成时进度显示文件已落盘，下一轮却不认、重复生成；
                // 多模态轮刚拍的照片模型自己看不见（图片只在 messages 里，事件流不存 base64）。
                //
                // 📌 判据：**只有本轮没有任何工具调用/结果时才能重建**（与上方探测轮
                // 的 probeRound 闸门同款）。工具表闸门不刷新会导致"模型去调已摘掉的工具"，
                // 那个代价是每轮白耗一次 unknown tool；而在这里丢的是**已执行动作的结果**，
                // 代价更大 —— 两者不可比，不能为了闸门正确性牺牲 in-flight 的工具配对。
                //
                // 代价：首次切入 aiuiMode 那一轮，人设里的工具闸门仍按切换前的全量算，
                // 可能多引导一次调已摘掉的工具（下一个 tool-call 轮会自然纠正）。
                if (turn.toolCalls.isEmpty()) {
                    messages = buildMessages()
                    Log.i(TAG, "aiuiMode on: tools switched to SESSION_AIUI_DOMAINS subset (${activeTools.size} schemas), messages rebuilt")
                } else {
                    // ⚠️ 本轮有工具调用 ⇒ **不重建**。只换工具表、不重建 messages：
                    // 下一轮请求带的是"切换前"的人设闸门，可能多引导一次调已摘掉的工具
                    //（代价：一次 unknown tool）；反过来重建则要丢掉本轮刚 put 的工具结果
                    //（代价：已执行动作的结果丢失 + 模型不认刚生成的文件）。
                    // 两者不可比，选代价小的那个。
                    Log.i(TAG, "aiuiMode on: tools switched to SESSION_AIUI_DOMAINS subset (${activeTools.size} schemas), messages NOT rebuilt (in-flight tool results)")
                }
            }
            // ★ token 记账（2026-10-06 引入；2026-10-29 改**增量口径**）：在**分账结算之前**，
            //   因为两者任一触顶都要收尾，而收尾分支的文案要能区分是"轮次用完"还是"预算用完"。
            //   每轮只计**新增**：输出（正文）+ 新增输入（工具结果回灌）—— prompt（人设+记忆+
            //   工具 schema，固定 10~33k）每轮原样重发，**两条路径都不计**：usage 路径取
            //   completionTokens 而非 totalTokens（全额累计是账单口径，deepseek 131k 下每次
            //   计 4 万、约 10 次烧满总预算，用户看到"没聊几句复杂任务就断"）；估算路径同语义。
            val estNewInput = com.rokidlab.phone.ai.compaction.TokenMeter.count(
                results.joinToString("") { it ?: "" },
            )
            val estOutput = com.rokidlab.phone.ai.compaction.TokenMeter.count(turn.content ?: "")
            val charged = tokenBudget.chargeRound(turn.usage, estNewInput, estOutput)
            // ★ 实时 token 计量（2026-10-12 对标 Codex）：每轮计费后刷新的累计值，
            //   过程卡在生成中显示「≈N tokens」。
            //   4a-1：经本轮渲染面端口转发（UI 泳道写 ChatStateHolder.liveTokens，行为不变）
            turnSurface.onTokenTotal?.invoke(tokenBudget.total)
            if (turn.usage != null || estNewInput + estOutput > 0) {
                Log.i(
                    TAG,
                    "token round=$round charged=$charged total=${tokenBudget.total} " +
                        "(${tokenBudget.summary()})",
                )
            }
            // 分账结算：整轮都是只读工具才扣只读额度，否则（含混合轮）按动作轮计费
            if (turn.toolCalls.all { isReadOnlyTool(it.name) }) readOnlyRounds++ else actionRounds++
            // ★ P2-B 协同提前熔断（2026-12-06）：硬顶之前 token 已证明失控 → 提前收敛。
            // 触发：① 动作轮还剩 1~2 轮（即将触顶但还没真顶）；② 单轮峰值 token 已达
            //   perRoundCap（至少有一轮真的烧过）。语义："这个任务是 token 大户，
            //   硬顶只会让它在最后一轮被掐得更惨 —— 不如现在停，让它给个完整的收尾
            //   结论"。熔断后和 tokenBudget.shouldStop() 同款不续做语义（只记框架级
            //   决定的过程卡，不自动追加预算）。
            if (!burnedHotStop && tokenBudget.perRoundCap > 0) {
                val remainingAction = actionRoundCap - actionRounds
                val burnHot = remainingAction in 1..2 &&
                    tokenBudget.peakRound >= tokenBudget.perRoundCap
                if (burnHot) {
                    burnedHotStop = true
                    Log.w(
                        TAG,
                        "coordinated early stop: actionRounds=$actionRounds/$actionRoundCap " +
                            "(remaining=$remainingAction), peakRound=${tokenBudget.peakRound} " +
                            ">= perRoundCap=${tokenBudget.perRoundCap}, " +
                            "summary=${tokenBudget.summary()}",
                    )
                    if (!localLight) {
                        com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                            session.appContext,
                            turnSid(turnContext),
                            com.rokidlab.phone.ai.AgentTaskStore.STATUS_BUDGET_EXHAUSTED,
                            "动作轮即将用尽且 token 消耗偏高，提前收尾（可续做）",
                            userText = text,
                        )
                    }
                    onTrace?.invoke(
                        AgentStep.framework(
                            "工具轮次即将用尽且 token 消耗偏高，提前收尾（动作轮 $actionRounds/$actionRoundCap）",
                            id = "coordinated_early_stop",
                        ),
                    )
                    break
                }
            }
            if (tokenBudget.shouldStop(charged)) {
                // ⚠️ token 触顶**不自动续做**（与轮次触顶相反）：续做意味着再来一轮
                //   请求，而触发条件本身就是"这一轮已经花了不少"。续做会把超支放大，
                //   那是拿"把活干完"换"账单失控"。这里如实收尾并说清原因。
                tokenExhausted = true
                Log.i(
                    TAG,
                    "token budget exhausted at round=$round (${tokenBudget.summary()}), " +
                        "rounds: action=$actionRounds readonly=$readOnlyRounds",
                )
                if (!localLight) {
                    com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                        session.appContext,
                        turnSid(turnContext),
                        com.rokidlab.phone.ai.AgentTaskStore.STATUS_BUDGET_EXHAUSTED,
                        "token 预算用尽（可续做）",
                        userText = text,
                    )
                }
                // ★ 进「过程」（2026-10-10）：token 触顶是**框架替用户做的决定**
                //   （"我不再让它继续花钱"），此前只落任务快照与 logcat ——
                //   用户只看到回答突然变短，没有任何解释。
                //   用 FRAMEWORK 而不是 THINKING：不是模型在想，是框架叫停。
                onTrace?.invoke(
                    AgentStep.framework(
                        "token 预算用尽，就此收尾（${tokenBudget.summary()}）",
                        id = "token_exhausted",
                    )
                )
                break
            }
            // ★ 2d 任务级跨段总闸：基线（任务快照，跨多次「继续」）+ 本回答累计 ≥ cap。
            //   与单轮总闸同款不续做语义 —— 触顶条件本身是"这个任务已经花了这么多"，
            //   续做只会放大超支。实时判定走内存（基线 + tokenBudget.total），落账统一
            //   在轮循环出口一次完成（见循环后 chargeTokens）。
            if (!taskTokenExhausted && taskTokenCap > 0 &&
                taskSpentBase + tokenBudget.total >= taskTokenCap
            ) {
                taskTokenExhausted = true
                Log.w(
                    TAG,
                    "task-level token cap reached: baseline=$taskSpentBase + " +
                        "this-turn=${tokenBudget.total} >= cap=$taskTokenCap",
                )
                if (!localLight) {
                    com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                        session.appContext,
                        turnSid(turnContext),
                        com.rokidlab.phone.ai.AgentTaskStore.STATUS_BUDGET_EXHAUSTED,
                        "任务 token 总预算用尽（跨多次续做累计，可续做）",
                        userText = text,
                    )
                }
                onTrace?.invoke(
                    AgentStep.framework(
                        "任务 token 总预算用尽（含之前续做的累计），就此收尾",
                        id = "task_token_exhausted",
                    )
                )
                break
            }
            // ★ 2b/2c 同源：结算处读轮循环外冻结的同一份 cap（复杂度 + 计划驱动），
            //   与提示词 budgetNote 一致 —— "说的"与"做的"不可能分叉
            if (actionRounds >= actionRoundCap || readOnlyRounds >= readonlyRoundCap) {
                Log.i(
                    TAG,
                    "tool loop budget exhausted at round=$round " +
                        "(action=$actionRounds/$actionRoundCap, readonly=$readOnlyRounds/$readonlyRoundCap, " +
                        "complexity=$complexity)",
                )
                // ── 自动续做（缺口「把活干完」）────────────────────────────────────
                // 分账额度触顶 ≠ 任务做完：总轮次硬顶往往还有余量，而旧实现在这里直接
                // 跳出，把余量扔掉、把"接着做"推给用户的一句「继续」。这里改成**就地
                // 再开一段**（受 MAX_AUTO_CONTINUES 约束，仍受 MAX_TOTAL_ROUNDS 硬顶限制），
                // 并注入一条"接着做、别重做已完成部分"的引导。
                //
                // 例外：只读模式（定时自主任务）不续做 —— 那是无人值守场景，没人能打断，
                // 越长的自主执行越像失控；宁可如实报告本轮查到什么。
                // ★ 计划模式（只读期，v12 补丁）：同样不续做。这里续做还会把
                //   planMode 在 prepare 里放宽的只读额度冲掉（1864 行按 complexity 重算），
                //   且剩余步骤在只读期永不减少 ⇒ 续做段一段接一段，上限是 loopCeiling
                //   硬顶（数十轮全价请求、每轮只读却收不了尾）——真机「卡死」的主循环源。
                if (autoContinues < MAX_AUTO_CONTINUES && !readOnlyTools && !localLight &&
                    !execCtx.planMode
                ) {
                    autoContinues++
                    readOnlyRounds = 0
                    actionRounds = 0
                    // ★ 2c：续做段刷新计划驱动 cap —— 步骤在推进中，剩余步骤数变了，
                    //   新一段的额度按**当前**计划重推（复杂度 cap 保持冻结不变）
                    run {
                        val steps = com.rokidlab.phone.ai.AgentTaskStore.remainingSteps(
                            session.appContext,
                            turnSid(turnContext),
                        )
                        actionRoundCap = com.rokidlab.phone.ai.llm.ComplexityHint.actionRoundCap(
                            MAX_ACTION_ROUNDS, complexity, steps,
                        )
                        readonlyRoundCap = com.rokidlab.phone.ai.llm.ComplexityHint.readonlyRoundCap(
                            MAX_READONLY_ROUNDS, complexity, steps,
                        )
                        Log.i(
                            TAG,
                            "auto-continue: plan-driven caps refreshed " +
                                "(planSteps=$steps, action=$actionRoundCap, readonly=$readonlyRoundCap)",
                        )
                    }
                    // ★ 进「过程」（2026-10-10）：自动续做是**框架追加了预算**，
                    //   用户看到的现象是"它怎么还在跑"—— 不说就会以为死循环。
                    onTrace?.invoke(
                        AgentStep.framework(
                            "工具轮次额度已自动追加，继续执行剩余步骤",
                            id = "auto_continue_$autoContinues",
                        )
                    )
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put(
                            "content",
                            "继续执行剩余步骤（已完成的不要重做）：工具轮次额度已自动追加。" +
                                "请接着完成目标；若确实已经全部完成，直接用一两句中文给出最终结论。",
                        )
                    })
                    link?.let { sendGlassesProcessLine(it, "→ 继续执行…") }
                    // ★ 同上：手机过程也要能看到预算触顶的自动续做（原先只有眼镜有）
                    onTrace?.invoke(
                        AgentStep.thinking(
                            round = round,
                            detail = "预算已自动追加，继续执行剩余步骤…",
                            state = AgentStep.State.RUNNING,
                        ),
                    )
                    Log.i(
                        TAG,
                        "auto-continue #$autoContinues at round=$round: split budget reset, " +
                            "remaining total rounds=${loopCeiling - round - 1}",
                    )
                    continue
                }
                budgetExhausted = true
                // 立即落一条终态：即使随后进程被杀/链路断，下轮也知道「上次是预算用尽」
                if (!localLight) {
                    com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                        session.appContext,
                        turnSid(turnContext),
                        com.rokidlab.phone.ai.AgentTaskStore.STATUS_BUDGET_EXHAUSTED,
                        "工具轮次预算用尽（可续做）",
                        userText = text,
                    )
                }
                break
            }
            // ★ 2c 异常检测器置位：整轮正常跑完且分账未触顶、循环已到最后一轮 ——
            //   for 跑满只可能是计数器失灵/额度推导异常（正常出口都会 break）
            if (round == loopCeiling - 1) loopRanOut = true
        }
        writeBackState()
        return AgentLoopOutcome(exitTurn = false)
    }
