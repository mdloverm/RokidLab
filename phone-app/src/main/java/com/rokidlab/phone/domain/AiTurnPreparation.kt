package com.rokidlab.phone.domain

/**
 * 轮首装配（门面委派 Step 4，2026-12-13）：`prepareAgentTurn` 与其依赖包
 * [AgentTurnPrepareDeps]、回传包 [AgentTurnPreparation] 从 AiConversationService.kt
 * **物理拆出**（逐字保真搬运，行为零变更）。
 * 宿主保留同名调用点（同包顶层扩展函数）。
 * 可见性翻转清单（private→internal）：auditToolSchemas、lastTurnDomains、lastTurnHadToolCalls、launchAiGeneration、pickedToolHistory、rememberPickedTools、residentNames、syncPickedHistorySession、turnGroupDisabledSkills、turnGroupToolScope、turnSid、session、companion 常量。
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
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_ACTION_ROUNDS
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_READONLY_ROUNDS
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_TOTAL_ROUNDS
import com.rokidlab.phone.domain.AiConversationService.Companion.MAX_AUTO_CONTINUES
import com.rokidlab.phone.domain.AiConversationService.Companion.PROJECT_RULES_RELPATH
import com.rokidlab.phone.domain.AiConversationService.Companion.PROJECT_RULES_MAX_CHARS

    /** [prepareAgentTurn] 的显式依赖包：闭包捕获 → 显式入参（Step 2a，2026-12-05）。 */
    internal class AgentTurnPrepareDeps(
        val text: String,
        val contextText: String?,
        val instruction: String?,
        val imageBase64: String?,
        val sessionPrompt: String?,
        val readOnlyTools: Boolean,
        val recordHistory: Boolean,
        val turnContext: com.rokidlab.phone.ai.session.AgentTurnContext?,
        val phoneOnly: Boolean,
        val localTakeover: Boolean,
        val onTrace: ((AgentStep) -> Unit)?,
        val replyRef: java.util.concurrent.atomic.AtomicReference<String>,
        val isSuperseded: () -> Boolean,
        val turnSurface: com.rokidlab.phone.ai.session.AgentTurnSurface,
        val agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
    )

    /** 装配段产出：调用方按原 val/var 语义逐个抄回闭包局部（等价于原局部变量）。 */
    internal class AgentTurnPreparation(
        val agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        val localLightMode: Boolean,
        val localBase: Boolean,
        val thinkMode: String,
        val effortCeiling: String,
        val complexity: com.rokidlab.phone.ai.llm.ComplexityHint.Hint,
        val actionRoundCap: Int,
        val readonlyRoundCap: Int,
        val loopCeiling: Int,
        val route: com.rokidlab.phone.ai.llm.ModelRoute,
        val service: com.rokidlab.phone.ai.OpenAiService,
        val longTermOn: Boolean,
        val localLight: Boolean,
        val groupToolScope: com.rokidlab.phone.ai.GroupToolScope?,
        val tokenBudget: com.rokidlab.phone.ai.compaction.TokenBudget,
        val budgetNote: String?,
        val execCtx: TurnExecContext,
        val fastPathActive: Boolean,
        // 计划模式（v12）：不单列字段 —— 本轮冻结位已在 execCtx.planMode（执行侧
        //   ApprovalGate 与主循环同一份），宿主/UI 都能从 execCtx 读；单列一份是
        //   无人消费的死字段，还会让「回传字段数」契约失真。
        val routedToolNames: Set<String>?,
        val menuModeActive: Boolean,
        val menuProbeActive: Boolean,
        val buildTools: (Set<String>) -> MutableList<JSONObject>,
        val subsetNote: Set<String>?,
        val activeTools: MutableList<JSONObject>,
        val assembledToolNames: Set<String>,
        val buildMessages: () -> JSONArray,
        val messages: JSONArray,
        val isCodeGenCall: (String, String) -> Boolean,
    )

    /**
     * 轮首装配：模型配置/凭证、路由与服务、会话消息、知识/技能/长期记忆上下文、
     * 工具面与 system 消息装配。2026-12-05 从 [sendAiTextViaLink] 逐字搬迁（行为零变更）：
     * 隐式捕获转 [AgentTurnPrepareDeps]，27 个装配结果经 [AgentTurnPreparation] 原样抄回。
     * 一句话直办快路命中时返回 null，调用方原地 `return@launchAiGeneration`。
     * 不改装配顺序，不在搬迁件里顺手优化。
     */
    internal fun AiConversationService.prepareAgentTurn(deps: AgentTurnPrepareDeps): AgentTurnPreparation? {
        val text = deps.text
        val contextText = deps.contextText
        val instruction = deps.instruction
        val imageBase64 = deps.imageBase64
        val sessionPrompt = deps.sessionPrompt
        val readOnlyTools = deps.readOnlyTools
        val recordHistory = deps.recordHistory
        val turnContext = deps.turnContext
        // 本轮所属会话 id（任务检查点按会话隔离；headless 轮用 turnContext.sessionId）
        val turnSessionId = turnSid(turnContext)
        // 临时对话（本会话不记忆）：不注入/不记录会话记忆，也不读写长期记忆与教训。
        // headless 轮的 sessionId 不在会话索引里 ⇒ 恒为 false（定时任务/拍照答题不受影响）。
        val tempNoMemory = runCatching {
            com.rokidlab.phone.store.ChatStateHolder.sessionNoMemory(turnSessionId)
        }.getOrDefault(false)
        val phoneOnly = deps.phoneOnly
        val localTakeover = deps.localTakeover
        val onTrace = deps.onTrace
        val replyRef = deps.replyRef
        val isSuperseded = deps.isSuperseded
        val turnSurface = deps.turnSurface
        var agentTurn = deps.agentTurn
        var localLightMode = false
        // 本轮模型配置 = **分组专属模型 ?: 全局唯一份**（getEffectiveChatAiConfig 一处给答案）。
        //
        // ★ 2026-12-13 修复用户实测 bug：「在分组选好模型后，外面对话窗口还是普通对话的模型」。
        //   来历：2026-10-19 按用户要求把分组级模型覆盖整段删掉（"走全局唯一份"），
        //   12-12 多角色一期又把分组模型加回来，但只喂给了「角色派活」一条链 ——
        //   主对话仍读全局，于是同一份分组配置"派活时生效、自己聊天时不生效"。
        //   修法照 combineGroupPrompt 的先例：在**唯一装配点**解析一次，下游 8 处消费
        //   （凭证保鲜/本地判定/思考决策/路由/服务构造/预算估算）全部跟着这条 cfg 走，
        //   不给"某条链漏改"留缝。
        val cfg = session.getEffectiveChatAiConfig()
        // OAuth 凭证保鲜（轮首）：WorkBuddy/Trae token 过期时静默刷新一次。
        // 否则 App 重启后第一轮聊天拿磁盘上的旧 token 请求 → 上游 401「密钥无效」，
        // 用户必须进设置页点一下才能恢复（refreshIfNeeded 未过期时零网络开销）。
        com.rokidlab.phone.ai.llm.LlmRegistry.refreshChatCredential(session.appContext, cfg)
        // 是否本机 Ollama 端点：判断口径统一走 LlmRegistry（改造前这里另有一份完全相同的
        // 字符串判断，与构造参数里的口径各写一遍，任何一处漏改都会让本地模型的超时/调参失效）
        val localBase = com.rokidlab.phone.ai.llm.LlmRegistry.isLocalBase(cfg.baseUrl)
        // 本地用户自定义请求参数（JSON，替代原「深度思考」布尔开关）：逐字段合并进每次
        // 本地对话请求体（如 {"think": false, "options": {"num_ctx": 2048}}）；远程服务不附加
        val localParams = if (localBase) session.aiConfig.parseLocalChatParams() else null
        // 本轮附带的运行时参数（「思考深度」三档：auto/deep/off）。
        // ★ 2026-11-30 修正：改造前只写 ai_thinking 布尔、三档字符串没有下游读取点，
        //   于是「关闭」与「自动」在请求层完全等价，deep 也只是默认 medium 档。
        //   现在档位在轮首判定一次并冻结（对应 DSH 的步骤快照），工具循环内所有
        //   请求复用同一份决策；off 明确禁掉 autoThink，deep 落到 high 档。
        //   auto 沿用既有安全口径：闲聊快路/高置信路由/图片答题轮不自动开思考，
        //   其余任务轮由思考系模型自动开。本地 Ollama 由 localParams 自行调参。
        val thinkMode = session.thinkMode()
        val autoThinkEligible = imageBase64 == null && instruction == null &&
            !com.rokidlab.phone.ai.ChatFastPath.isPureChat(text) &&
            com.rokidlab.phone.ai.ToolIntentRouter.route(text) == null
        // ★ 2a：effort 天花板（用户显式约束压过档位语义；decide 与每轮 phaseEffort 同源钳制）
        val effortCeiling = session.aiConfig.getEffortCeiling()
        // ★ 2b：任务复杂度评估（唯一纯函数 ComplexityHint，effort 升档与预算放宽
        //   同源消费）—— 本轮用户输入定稿后评估一次、整轮冻结。
        // ★ 2c：planSteps 接入 —— 活跃计划剩余步骤 ≥3 直接判 COMPLEX（计划本身就是
        //   复杂任务的权威信号，比文本启发式可靠）；一次读盘两处消费（evaluate + cap）。
        val initialPlanSteps = if (tempNoMemory) 0 else {
            com.rokidlab.phone.ai.AgentTaskStore.remainingSteps(session.appContext, turnSessionId)
        }
        val complexity =
            com.rokidlab.phone.ai.llm.ComplexityHint.evaluate(text, initialPlanSteps)
        // ★ 2c 计划驱动预算：分账 cap = max(复杂度 cap, 剩余步骤×3 封顶 24)。
        //   整轮循环冻结（步骤推进中额度不抖动；自动续做分支重置时刷新），
        //   提示词 budgetNote 与结算处读同一份 —— "说的"与"做的"不分叉。
        var actionRoundCap = com.rokidlab.phone.ai.llm.ComplexityHint.actionRoundCap(
            MAX_ACTION_ROUNDS, complexity, initialPlanSteps,
        )
        var readonlyRoundCap = com.rokidlab.phone.ai.llm.ComplexityHint.readonlyRoundCap(
            MAX_READONLY_ROUNDS, complexity, initialPlanSteps,
        )
        // ★ 2c：MAX_TOTAL_ROUNDS 降级为**异常检测器** —— 正常终止由分账/计划额度驱动。
        // ⚠️ 2026-12-10 修复「预算推导异常」误杀：自动续做会重置分账额度，但旧实现把
        //   loopCeiling 冻结成首段的 max(MAX_TOTAL_ROUNDS, 首段cap)，于是出现「分账还有余额、
        //   硬顶却先到」→ loopRanOut 误报「推导异常」，把还差几步才做完的长任务提前收尾
        //   （真机事故：round27 明明 action=12/16 只剩 4 个动作未用，却被判预算耗尽）。
        //   治本：硬顶按「初始段 + 全部自动续做段」的最大可能轮次反推，恒 ≥ 一切可达预算，
        //   因此它只可能在计数器失灵时触发，绝不会因任务正常偏长而误杀。MAX_AUTO_CONTINUES 仍是真正闸门。
        val perSegmentMax = maxOf(MAX_ACTION_ROUNDS, MAX_READONLY_ROUNDS)
        val loopCeiling = maxOf(MAX_TOTAL_ROUNDS, (MAX_AUTO_CONTINUES + 1) * perSegmentMax + 1)
        Log.i(
            TAG,
            "complexity hint = $complexity (len=${text.length}, planSteps=$initialPlanSteps, " +
                "caps: action=$actionRoundCap readonly=$readonlyRoundCap, loopCeiling=$loopCeiling)",
        )
        val thinkingDecision = com.rokidlab.phone.ai.llm.ThinkingPolicy.decide(
            mode = thinkMode,
            legacyEnabled = session.isThinkingEnabled(),
            autoThinkEligible = autoThinkEligible,
            prefersThinking = com.rokidlab.phone.ai.llm.ModelPresets.prefersThinking(cfg.model),
            model = cfg.model,
            baseUrl = cfg.baseUrl,
            ceiling = effortCeiling,
        )
        Log.i(
            TAG,
            "AI thinking decision: mode=${thinkingDecision.mode} " +
                "enabled=${thinkingDecision.thinkingEnabled} " +
                "effort=${thinkingDecision.effort ?: "unset"} reason=${thinkingDecision.reason}",
        )
        val llmOptions = com.rokidlab.phone.ai.llm.LlmRegistry.Options(
            thinkingEnabled = thinkingDecision.thinkingEnabled,
            reasoningEffort = thinkingDecision.effort,
            localParams = localParams,
        )
        // 路由解析 + 打点：这一轮实际打到哪个服务商/模型、它有哪些能力。
        // 「连续空轮」「工具请求 400」「送图被拒」的第一现场都在这几个数字里 ——
        // 改造前这些事实在日志里完全看不到（能力根本没有表达，见 ModelCapabilities）。
        val route = com.rokidlab.phone.ai.llm.LlmRegistry.route(cfg, session.appContext, llmOptions)
        Log.i(
            TAG,
            "AI route: provider=${route.provider} model=${route.model} local=${route.isLocal} " +
                "ctx=${route.capabilities.contextWindow} tools=${route.capabilities.supportsTools} " +
                "image=${route.capabilities.supportsImage} capSrc=${route.capabilities.source}",
        )
        // 客户端构造收口到 llm 接缝（超时/本地调参/关思考字段的取值规则只在注册表一份）
        val service = com.rokidlab.phone.ai.llm.LlmRegistry.newService(
            cfg,
            com.rokidlab.phone.ai.llm.LlmRegistry.Profile.CHAT,
            llmOptions,
        )
        // Agent 会话记忆：注入历史消息（多轮上下文），使 AI 能理解「再来一首」等指代。
        // ⚠️ 这里**不再**做空闲过期清理：原先"10 分钟无活动自动清空"已于 2026-09-20 移除 ——
        //    它与"记忆随对话持久保存"的用户心智正面相抵，而且是**静默**发生的（满屏对话还在、
        //    AI 却不认了）。清空现在只由用户显式触发（聊天页「清空对话」/ 设置页「清空全部会话记忆」）。
        val agentSession = com.rokidlab.phone.ai.AgentSessionManager
        // 压缩预算跟着这一轮的模型窗口走（compaction 接缝 ← llm 接缝：
        // ModelCapabilities.contextWindow 就是它的输入）。规则是**只收紧不放宽**，
        // 大窗口模型与窗口未知时行为与改造前逐字一致（见 CompactionPolicy.forWindow）。
        agentSession.applyModelCapabilities(route.capabilities)
        // 菜单点名累计集按对话会话归属（换会话即清空，见 syncPickedHistorySession）
        // ★ 4a-2：headless 轮跳过 —— picked history 是 UI 菜单的会话态，
        //   headless 的 sessionId 不在 UI 会话索引里，sync 进去会把用户
        //   聊天页的点名历史误清（UI 状态污染，与 4a-1 收敛写点同一理由）
        if (turnContext == null) {
            syncPickedHistorySession(agentSession.currentSessionId())
        }
        // 同时校验 AgentSessionManager 开关与「临时对话」标记，关闭时本次不注入历史也不记录本轮
        val memoryEnabled = agentSession.isEnabled(session.appContext) && !tempNoMemory
        val effectiveRecord = recordHistory && memoryEnabled
        // 本轮用户输入的来源（"这句是说的、打的、还是拍的"）—— 只为落盘回溯，不参与逻辑
        val msgSource = when {
            imageBase64 != null -> com.rokidlab.phone.ai.session.MessageSource.IMAGE
            // 眼镜端已本地接管显示 = KeyButtonService 在 ASR_End 后接管，即语音唤醒链路
            localTakeover -> com.rokidlab.phone.ai.session.MessageSource.VOICE
            else -> com.rokidlab.phone.ai.session.MessageSource.TEXT
        }
        // ★ 开始一轮事件流记录：轮号由事件流唯一分配，用户消息**此刻就落盘** ——
        //   生成到一半进程被杀，也不至于丢掉"用户问了什么"（改造前只在一轮结束时
        //   一次性 recordTurn，中途崩溃等于这轮从未存在）。
        if (effectiveRecord) {
            agentTurn = agentSession.beginTurn(msgSource)
            agentTurn?.userMessage(text)
        }
        // 1b（DSH 对齐）：新用户消息 = 上下文变了，跨轮的重复不是循环 ——
        // 连续链在轮起点重置（DSH 在 agent/pre-step 见到 user 消息时删链，同语义）
        // ★ 4a-2：隔离键按本轮上下文解析
        com.rokidlab.phone.ai.ToolRepetitionTracker.reset(
            turnSid(turnContext),
        )
        // 决策门钩子（只在用户真实发起的轮次生效）：刷新空闲检测活跃时刻 +
        // 「别烦我」句式命中记 24h 冷却。自主任务/拍照答题 recordHistory=false，
        // Agent 自发的 prompt 不算「用户活跃」，否则空闲问候永远不触发
        if (recordHistory) {
            com.rokidlab.phone.proactive.ProactiveGate.get(session.appContext)
                .onUserText(text)
        }
        // 长期记忆：跨会话记住用户事实/偏好（注入 <memories> + 注册 manage_memory 工具）
        val longTermMemory = com.rokidlab.phone.ai.LongTermMemoryManager
        // 临时对话既不注入长期记忆/教训，也不在工具失败时沉淀新教训（见 executeToolInTurn）
        val longTermOn = longTermMemory.isEnabled(session.appContext) && !tempNoMemory
        // 记忆作用域（2026-12-17 分组作用域，对齐 Claude/ChatGPT Projects）：
        // 按**本轮会话**归属解析（不是 currentSessionId —— 异步轮可能已切会话）：
        // 未分组 = 账户级；分组会话 = 本组记忆 + 账户记忆（分组关了「使用账户记忆」则只有本组）。
        // 其他分组的记忆不会被注入，组内会话共享本组记忆。教训不走作用域（始终全局，见 lessonsContext）。
        val memoryScope = longTermMemory.scopeForSession(turnSessionId)
        // 检索式注入：按当前提问相关性取 top-K 长期记忆（无相关性时回退最近 K 条）
        val longTermContext = if (longTermOn) longTermMemory.memoriesContext(session.appContext, text, scope = memoryScope) else null
        // 经验教训（Agent 缺口「同一错误不犯第二次」）：同样是跨会话积累，但与用户事实
        // 分开成独立注入窗口 —— 教训是会自己长大的（失败后自动写、模型也可主动记），
        // 混在一个 top-K 里迟早把用户亲口说过的事实挤出窗口（见 LongTermMemoryManager 类注释）。
        val lessonsContext = if (longTermOn) longTermMemory.lessonsContext(session.appContext, text) else null
        // 本地模型 → 本地轻量会话：不装配工具/技能/长期记忆工具，精简人设，仅闲聊问答。
        // 本地小模型背不动全部工具 Schema（每轮全量下发拖慢 prefill 且小模型调用工具不可靠），
        // 设备操作/联网等能力由用户切回在线 Agent 提供（对齐 RikkaHub 按会话装配思路）。
        val localLight = localBase
        localLightMode = localLight
        // ★ 计划模式（只读期，2026-12-16 v12）：轮首冻结一次。装配侧（工具面/菜单/提示词段）
        // 与执行侧（TurnExecContext.planMode → ApprovalGate.preExecute → PlanModeGuard）
        // 同吃这一位，整轮不变 —— 中途切会话被 H1 门禁拦住，不会出现"装配只读、执行放开"。
        // 本地轻量（无工具）与无人值守（只读∪媒体白名单自有一套）不叠加计划模式。
        // ⚠️ 必须声明在 QuickActionRouter 门禁之前（直办快路不吃计划模式：它直接执行动作）。
        val planMode = !localLight && !readOnlyTools &&
            turnPlanMode(turnContext)
        // 计划模式下伪工具的准入：与 ToolRegistry.visibleInAssembly 同一判据
        // （风险档 == READ_ONLY，见 PlanMode.allows）—— update_plan / ask_user /
        // load_skill / load_skill_section / list_skills 是只读，照常装配；
        // manage_memory / install_skill / delete_skill / run_code 会被排掉。
        fun planAllows(name: String): Boolean =
            !planMode || com.rokidlab.phone.ai.PlanMode.allows(name)
        // ★ 一句话动作/查询直办快路（2026-10-25，结构性省 token 第三刀，通用化）：
        //   「放一首晴天」「打开手电筒」「现在几点」「5分钟后提醒我喝水」「378*56」这类
        //   高置信、参数自含的整句本地直办，模型零往返 —— 完整循环要付两次全价模型调用
        //   （工具轮 + 收尾轮，每轮重发整段 system + 历史 + Schema ≈13~14k input token），
        //   方舟等无前缀缓存的端点每轮全价，对一句话动作是纯浪费。
        //   判据与漏放边界见 [com.rokidlab.phone.ai.QuickActionRouter]（anchored
        //   白名单，宁可漏放不可误放；音乐判据委托 MusicDirectAction）；
        //   执行体经 ToolRegistry.execute 与工具链同一份（行为零漂移），
        //   回复文案即工具结果原文（「没找到/失败」如实说）。
        //   门禁与闲聊快路/意图路由同款（本机/只读/图片/答题轮不走）；工具开关与
        //   分组收窄在路由器 execute 内核对（快路不是绕过装配的后门）；
        //   抢占检查同副作用工具纪律（执行前 isSuperseded）。
        //   ⚠️ execute 返回 null = 不直办（未命中或被门禁挡下）⇒ 必须落回完整循环。
        if (!localLight && !readOnlyTools && !planMode && imageBase64 == null && instruction == null &&
            !isSuperseded()
        ) {
            val directReply = com.rokidlab.phone.ai.QuickActionRouter.execute(session.appContext, text)
            if (directReply != null) {
                Log.i(TAG, "quick action direct: ${directReply.take(60)}")
                // 回复走既有 replyRef ⇒ 下方 sanitize/onReply/TTS/onResult 全链路复用；
                // 事件流落 user + assistant（无模型调用 ⇒ modelCalls/usage 为 null，
                // 如实反映这一轮 0 token 成本，与闲聊快路的记录形状一致）。
                replyRef.set(directReply)
                agentTurn?.finish(
                    com.rokidlab.phone.ai.session.TurnEndReason.COMPLETED,
                    directReply,
                )
                return null
            }
        }
        // 用户自定义技能：注入技能清单（第 1 层渐进披露）+ 注册 load_skill 伪工具（仅在线 Agent）
        //
        // ⚠️ 这里拆成两个概念，不要合并：
        //  - [skillsOn] = 技能功能是否可用（在线 Agent + 总开关开）→ 决定**技能工具下不下发**；
        //  - [skillsContext] = 有没有**技能清单可注入**（零技能时为 null）→ 只决定清单那段文本。
        // 合成一个布尔会漏掉「一个技能都没装」这个场景：那时清单为空、却恰恰是最需要
        // install_skill 的时候（用户说「把这个技能装上」）—— 旧实现按清单空否挂工具，
        // 于是零技能用户**根本没有装技能的工具**，只能自己去设置页点。
        // 分组收窄（二期，2026-10-19）：当前会话所属分组的**能力排除表**。
        // 工具/MCP 走 ToolRegistry 的 groupScope（装配侧），审批侧读同一个
        // resolver（ChatStateHolder.currentGroupToolScope）—— 两侧同源，
        // 「不下发」与「调不动」不可能分裂。技能另有一份排除表。
        // ★ 4a-2：headless 轮按本轮上下文解析（不读全局单例的当前分组）
        val groupToolScope =
            turnGroupToolScope(turnContext)
        val groupDisabledSkills =
            turnGroupDisabledSkills(turnContext)
        // 计划模式下整轮几乎全是只读轮（连 update_plan / ask_user 也是只读档）→ 只吃
        // 只读分账，10（NORMAL）/15（COMPLEX）的默认额度对「调研 + 出计划」偏紧。
        // 这里只**放宽**这一次冻结的值：按 COMPLEX 档的只读额度给足；仍受 loopCeiling
        // 硬顶与 MAX_AUTO_CONTINUES 约束，不会失控。动作分账不动（批准后重开一轮新冻结）。
        if (planMode) {
            readonlyRoundCap = maxOf(
                readonlyRoundCap,
                com.rokidlab.phone.ai.llm.ComplexityHint.readonlyRoundCap(
                    MAX_READONLY_ROUNDS,
                    com.rokidlab.phone.ai.llm.ComplexityHint.Hint.COMPLEX,
                    0,
                ),
            )
        }
        val skillsOn = !localLight && com.rokidlab.phone.ai.SkillRegistry.isEnabled(session.appContext)
        val skillsContext = if (skillsOn) {
            com.rokidlab.phone.ai.SkillRegistry.skillsContext(session.appContext, groupDisabledSkills)
        } else null
        // DSH 宿主插件提示词段（P2 第 2 步 A，2026-12-17）：运行中且 applied 的插件声明的段。
        // 本地轻量轮不注入（无工具面，与 skills 同门控）；走尾消息不进稳定 system（缓存前缀纪律）。
        val dshPluginContext = if (!localLight) {
            com.rokidlab.phone.ai.dsh.DshHostToolRegistry.promptText()
        } else null
        // 工作流模板清单（进化 P1/①，2026-12-18）：已沉淀的模板名 + 用途 + 步数注入尾消息，
        // 模型才"发现得了"模板并 apply_workflow_template。门控与 TOOL_APPLY 逐条一致
        // （计划模式下该工具不下发，清单也不注入——不留"菜单承诺了却没有工具"的空头承诺）；
        // 尾消息逐轮变化，不碰稳定 system 前缀（缓存前缀纪律）。
        val workflowContext = if (!localLight &&
            planAllows(com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY)
        ) {
            com.rokidlab.phone.ai.WorkflowTemplateStore.promptContext(session.appContext)
        } else null
        // P3 归因补全（2026-12-18）：本轮带着的"追加提示词"（分组/会话）也记进本轮能力归因 —
        // 采纳的提示词才有质量样本，复盘才能对比采纳前后、必要时自动回退。只记 key 不记内容。
        if (!localLight && turnSessionId.isNotBlank()) {
            runCatching {
                if (com.rokidlab.phone.store.ChatStateHolder.sessionPrompt(turnSessionId).isNotBlank()) {
                    agentTurn?.noteCapability("prompt:session:$turnSessionId")
                }
                val gid = com.rokidlab.phone.store.ChatStateHolder.sessionGroupId(turnSessionId)
                if (gid.isNotBlank() &&
                    com.rokidlab.phone.store.ChatStateHolder.groupPrompt(gid).isNotBlank()
                ) {
                    agentTurn?.noteCapability("prompt:group:$gid")
                }
            }
        }
        // 伪工具的菜单/点名口径（R11）：伪工具不在 ToolRegistry.toolList 里，
        // 菜单漏列 + 点名集合不含它们 ⇒ 模型回「[TOOLS] update_plan」会被静默丢弃
        // （它以为点到了）。这里的**装配条件必须与 buildTools 的伪工具装配逐条一致** ——
        // 菜单承诺了的，点名后必须真能被装配出来，否则又是一个"空头承诺"。
        // 一份产地供「菜单文本」与「点名解析的 knownNames」两处共用。
        // ★ 伪工具 Schema 的唯一产地（2026-12-17 修）：buildTools 的直调面与 PTC 的 SDK
        // 声明段必须同源 —— 此前 PTC 的 `ptcToolNames` 绑定集含 update_plan 等伪工具，
        // 但 `ptcSchemas` 只取 ToolRegistry 真实工具，模型在提示词里看不到它们的声明，
        // 只能靠"记忆"猜 `tools.update_plan(...)`：猜中了也只是回文本、没有 PLAN 帧/任务单。
        // 装配条件逐条对齐 buildTools 的 apply 块，新增伪工具只改这里。
        val pseudoSchemas: () -> List<JSONObject> = {
            buildList {
                if (longTermOn && !localLight && planAllows(LongTermMemoryManager.TOOL_NAME)) {
                    add(longTermMemory.schema())
                }
                if (!localLight) add(com.rokidlab.phone.ai.AgentPlan.schema())
                if (!localLight && planAllows(com.rokidlab.phone.ai.AskUser.TOOL_NAME)) {
                    add(com.rokidlab.phone.ai.AskUser.schema())
                }
                if (skillsOn) {
                    if (skillsContext != null) {
                        add(com.rokidlab.phone.ai.SkillRegistry.schema())
                        add(com.rokidlab.phone.ai.SkillRegistry.sectionSchema())
                    }
                    if (planAllows(com.rokidlab.phone.ai.SkillRegistry.TOOL_INSTALL)) {
                        add(com.rokidlab.phone.ai.SkillRegistry.installSchema())
                    }
                    add(com.rokidlab.phone.ai.SkillRegistry.listSchema())
                    if (planAllows(com.rokidlab.phone.ai.SkillRegistry.TOOL_DELETE)) {
                        add(com.rokidlab.phone.ai.SkillRegistry.deleteSchema())
                    }
                }
                // 自我进化统一入口（本地模型提炼会被 distiller 直接拒，故 !localLight 不装配）
                if (!localLight && planAllows(com.rokidlab.phone.ai.CapabilityForge.TOOL_NAME)) {
                    add(com.rokidlab.phone.ai.CapabilityForge.schema)
                }
                // 进化 P1：套用已沉淀的工作流模板（把步骤 DAG 铺成任务计划）
                if (!localLight && planAllows(com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY)) {
                    add(com.rokidlab.phone.ai.WorkflowTemplateStore.schema)
                }
                // 进化 P2：提议提示词追加段（弹确认卡，用户点采纳才写入）
                if (!localLight && planAllows(com.rokidlab.phone.ai.PromptPatch.TOOL_NAME)) {
                    add(com.rokidlab.phone.ai.PromptPatch.schema)
                }
            }
        }
        val pseudoToolEntries: List<Pair<String, String>> = buildList {
            // 计划模式（v12）：只读伪工具照常进菜单/点名集；会改状态的（manage_memory /
            // install_skill / delete_skill）按 planAllows 排掉 —— 与 buildTools 逐条同源
            if (longTermOn && planAllows(LongTermMemoryManager.TOOL_NAME)) {
                add(LongTermMemoryManager.TOOL_NAME to "读写长期记忆：跨会话记住/查询用户的事实与偏好")
            }
            if (!localLight) {
                add(com.rokidlab.phone.ai.AgentPlan.TOOL_NAME to "多步任务显式规划：生成带状态的步骤计划")
                // ask_user 计划模式排除（2026-12-17）：只读期不弹全屏问题卡打断用户，
                // 假设写进计划里 —— 与 PlanMode.allows 的例外同源
                if (planAllows(com.rokidlab.phone.ai.AskUser.TOOL_NAME)) {
                    add(com.rokidlab.phone.ai.AskUser.TOOL_NAME to "需要用户拍板时给出候选项，弹选项卡等用户点选后继续")
                }
            }
            if (skillsOn) {
                if (skillsContext != null) {
                    add(com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME to "加载指定技能的完整说明")
                    add(com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME_SECTION to "按章节读技能文档（省 token）")
                }
                if (planAllows(com.rokidlab.phone.ai.SkillRegistry.TOOL_INSTALL)) {
                    add(com.rokidlab.phone.ai.SkillRegistry.TOOL_INSTALL to "安装技能包")
                }
                add(com.rokidlab.phone.ai.SkillRegistry.TOOL_LIST to "列出已安装的技能")
                if (planAllows(com.rokidlab.phone.ai.SkillRegistry.TOOL_DELETE)) {
                    add(com.rokidlab.phone.ai.SkillRegistry.TOOL_DELETE to "删除已安装的技能")
                }
                if (!localLight && planAllows(com.rokidlab.phone.ai.CapabilityForge.TOOL_NAME)) {
                    add(com.rokidlab.phone.ai.CapabilityForge.TOOL_NAME to "把一次成功做法沉淀成可复用技能或工具")
                }
            }
            // 进化 P1/P2 伪工具菜单项（与 buildTools 逐条一致）
            if (!localLight && planAllows(com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY)) {
                add(com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY to "套用已沉淀的工作流模板，把步骤铺成任务计划")
            }
            if (!localLight && planAllows(com.rokidlab.phone.ai.PromptPatch.TOOL_NAME)) {
                add(com.rokidlab.phone.ai.PromptPatch.TOOL_NAME to "提议一条提示词偏好，弹确认卡由用户拍板")
            }
        }
        // 自动 RAG（Agent 缺口 #3）：知识库有文档时，按当前提问自动检索 top-2 命中注入
        // system 提示词（带文档名/块序号来源），不再依赖模型自觉调用 search_knowledge_base
        // —— 词法检索对「换个说法问」的召回缺口仍由模型按需补调工具（工具口保留，双通道）。
        // 限制：仅在线 Agent、提问长度合理时才检索，避免短感叹词/超长粘贴无意义扫库。
        //
        // ⚠️ 改造前这里只有"命中才注入"，于是词法检索一失手（用户换了个说法、或问的
        //    是「这个文档讲了什么」这种没有可命中关键词的泛问），模型连"存在知识库"都
        //    不知道 ⇒ 既没有资料、又不会去调 search_knowledge_base，表现就是
        //    "问文档里的内容答不出来"。所以**未命中也要把库里有哪些文档告诉模型**
        //    （只给文档名这份"目录"，不塞正文，避免把无关内容误当答案依据）。
        val kb = com.rokidlab.phone.ai.KnowledgeBase
        val kbDocs: List<com.rokidlab.phone.ai.KbDocInfo> = if (localLight) {
            emptyList()
        } else {
            runCatching { kb.listDocs(session.appContext) }.getOrDefault(emptyList())
        }
        // 真去检索一次：命中块既用于注入提示词，也用于「过程」里的来源标注
        val kbSearched = kbDocs.isNotEmpty() && text.length in 4..500
        val kbHits: List<com.rokidlab.phone.ai.KbHit> = if (kbSearched) {
            runCatching { kb.searchHits(session.appContext, text, 2) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        // 「过程」可视化（2026-09-20）：这条检索**不是工具调用**（没有 tool_call id），
        // 若不手工上报，用户就完全看不到"AI 先去查了我导入的文档" —— 只看到它直接回答了，
        // 于是合理地怀疑"它到底看没看我传的东西"。只在**真的检索过**时上报
        // （没知识库、或提问过短/过长时不发），不凭空多出一步。
        if (kbSearched) {
            onTrace?.invoke(
                AgentStep.knowledge(
                    hitCount = kbHits.size,
                    sources = kbHits.map { "《${it.docName}》第${it.chunkIdx + 1}块" },
                    docCount = kbDocs.size,
                ),
            )
        }
        val kbContext = com.rokidlab.phone.ai.ContextAssembly.knowledgeContext(
            hitLines = kbHits.map {
                com.rokidlab.phone.ai.ContextAssembly.formatHit(it.docName, it.chunkIdx, it.text)
            },
            docCount = kbDocs.size,
            docNames = kbDocs.map { it.name },
        )
        // 与调用方已带的 contextText（如拍照答题资料）合并，共用「知识库参考资料」槽位
        val mergedContext = com.rokidlab.phone.ai.ContextAssembly.mergeSources(kbContext, contextText)
        // ★ token 预算（2026-10-06，与轮次预算**并行**，不是替代）：
        //   轮次管"能做多少步"，token 管"别烧钱/别撑爆窗口" —— 一轮的成本能差一个数量级，
        //   22 轮既可能几乎不花钱也可能烧掉整月配额。判据见 TokenBudget 类注释。
        //   按窗口推导（窗口未知时不限），服务端 usage 优先、TokenMeter 兜底。
        //   ⚠️ 创建点在预算文案**之前**（2026-10-17 审计修）：文案要读同一个实例的
        //   totalCap/perRoundCap，否则"提示词里说的上限"与"实际执行的上限"
        //   会各算一遍（大窗口下 MAX_TOTAL 钳制让两处数字对不上）。
        val tokenBudget = com.rokidlab.phone.ai.compaction.TokenBudget
            .forWindow(route.capabilities.contextWindow)
        // ★ 2e：预算进度展示的总闸值（过程卡「≈N / cap tokens」）
        //   4a-1：经本轮渲染面端口转发（UI 泳道写 ChatStateHolder，行为不变）
        turnSurface.onTokenCap?.invoke(tokenBudget.totalCap.takeIf { it > 0 })
        // 预算自感知（Agent 缺口「自我认知」）：把本轮轮次预算如实写进提示词，
        // 让模型有能力规划"把额度花在哪" —— 旧行为是触顶后静默截断，
        // 模型和用户都不知道为什么任务只做了一半。
        val budgetNote = if (localLight) null else {
            // ★ 2b/2c 同源放宽：提示词里的轮次额度必须与结算处读同一份 cap
            //   （ComplexityHint 唯一放宽源：复杂度 cap + 计划驱动 cap）—— 否则
            //   "模型按 12 轮规划、实际 18 轮"各说各话（同 TokenBudget 的 totalCap 教训）。
            com.rokidlab.phone.ai.ContextAssembly.budgetNote(
                maxTotalRounds = loopCeiling,
                maxReadonlyRounds = readonlyRoundCap,
                maxActionRounds = actionRoundCap,
                maxAutoContinues = MAX_AUTO_CONTINUES,
                // token 上限读**执行收尾判定的同一个预算实例**（窗口未知时两档都是
                // 0 = 不限，文案整句省略；给一个猜的数反而会让模型按错误假设分配步骤）
                budget = tokenBudget,
            )
        }
        // 长任务续做（Agent 缺口「长任务可恢复」）：TTL 内未完成任务的流程级状态
        // （原话 / 计划进度 / 已产出文件 / 上次中断原因）注入提示词 —— 用户说「继续」时
        // 模型能接着做而不是从头重来；已完成或过期任务不会注入。
        val taskNote = if (localLight || tempNoMemory) null else {
            com.rokidlab.phone.ai.ContextAssembly.taskNote(
                com.rokidlab.phone.ai.AgentTaskStore.pendingContext(session.appContext, turnSessionId)
            )
        }
        // 事件流：把本轮**实际注入提示词的上下文**记下来。改造前这些注入是一次性的 ——
        // 拼进 system、发出去、消失，用户问"它怎么知道这个"时无从回溯。
        // 超长自动截断并标记（见 AgentSessionStore.appendContextInject）。
        agentTurn?.contextInject("memory", longTermContext)
        agentTurn?.contextInject("lesson", lessonsContext)
        agentTurn?.contextInject("knowledge", mergedContext)
        agentTurn?.contextInject("skills", skillsContext)
        agentTurn?.contextInject("dsh_plugin", dshPluginContext)
        agentTurn?.contextInject("workflow", workflowContext)
        agentTurn?.contextInject("task", taskNote)
        agentTurn?.contextInject("budget", budgetNote)
        // ★ 注入也进「过程」（2026-10-10）。此前 6 个 origin 里只有 `knowledge`
        //   有对应 Kind（KNOWLEDGE），另外 5 类对用户完全隐形 ——
        //   于是"它凭什么知道我的偏好/上次教训/这个技能/还有哪些没做完"全都没有答案。
        //
        // ⚠️ 只显示**来源摘要，不显示注入内容**：注入体可能含外部文档正文，
        //   原样回显既刷屏，又把外部内容重新摆到用户面前（注入隔离的意义就在这里）。
        //   因此这里给的是"注入了什么来源"，不是"注入了什么字"。
        onTrace?.let { tr ->
            // 记忆：只报条数，不报内容（内容是用户自己说过的，但没必要在过程里复述）
            longTermContext?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("memory", "已注入长期记忆"))
            }
            lessonsContext?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("lesson", "已注入历史教训"))
            }
            // knowledge 走 [AgentStep.knowledge]，它带命中来源（用户核对答案出处要用）
            skillsContext?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("skills", "已注入技能说明"))
            }
            // 插件说明：同技能一样只报来源摘要，不回显正文
            dshPluginContext?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("dsh_plugin", "已注入插件说明"))
            }
            // 工作流模板清单：同技能一样只报来源摘要，不回显正文
            workflowContext?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("workflow", "已注入工作流模板清单"))
            }
            taskNote?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("task", "已接上未完成的任务进度"))
            }
            budgetNote?.takeIf { it.isNotBlank() }?.let {
                tr(AgentStep.contextInjected("budget", "已告知本轮预算限制"))
            }
        }
        // 当前提问那条 user 消息（多模态时 content 是 text + image_url 分片数组）。
        // 独立构造一次：溢出恢复要整体重建 messages，重建时复用同一条提问。
        val userMsg = JSONObject()
        userMsg.put("role", "user")
        if (imageBase64.isNullOrBlank()) {
            userMsg.put("content", text)
        } else {
            // 多模态：content 改成分片数组。文本在前、图片在后 —— 先给"要做什么"再给素材，
            // 符合模型读取指令+素材的常规顺序。
            // data URL 前缀必须带（OpenAI 兼容服务靠它判图片类型），base64 本体不含换行
            // （`Base64.NO_WRAP`），否则 JSON 里出现裸换行会直接坏掉请求体。
            userMsg.put(
                "content",
                JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "text")
                        put("text", text)
                    })
                    put(JSONObject().apply {
                        put("type", "image_url")
                        put(
                            "image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,$imageBase64"),
                        )
                    })
                },
            )
        }
        // ★ 闲聊快路（2026-09-29，结构性省 token）：高置信纯闲聊轮不装配任何工具 ——
        // 83 个工具 Schema 每轮 ~2 万 input token 是闲聊场景的成本大头（方舟等无
        // 前缀缓存的端点每轮全价）。误判兜底=精简人设里的逃生舱：模型声明
        // [NEED_TOOLS] 时主循环自动挂载全量工具原地重来（见下方升级分支）。
        // 触发条件：只读自主任务/图片/答题指令不走。
        // ⚠️ 2026-09-29 第六轮：撤掉「上一轮用过工具就跳过」的粘滞位 —— 三层的逃生舱
        // 已齐（[NEED_TOOLS] 升级/菜单点名），粘滞位只剩延迟收益，却让「查天气→谢谢/
        // 那上海呢」这类最高频的后续轮全价发 83 个 Schema（方舟无缓存端点尤其亏）。
        // 计划模式（v12）不走闲聊快路：快路无工具、精简人设，与「计划模式只能只读调研」
        // 的确定性行为冲突（一句「你好」会得到一套不带计划模式说明的回复面）。
        var fastPathActive = !localLight && !readOnlyTools && !planMode && imageBase64 == null &&
            instruction == null &&
            com.rokidlab.phone.ai.ChatFastPath.isPureChat(text)
        if (fastPathActive) {
            Log.i(TAG, "chat fast path armed: pure-chat turn, tools withheld (probe mode)")
        }
        // ★ 意图路由（第二刀，2026-09-29）：高置信任务意图 → 只装配命中意图的工具子集
        //（按工具名截取，不按粗域）。天气问题带 3 个 Schema 而不是 83 个。与快路同款
        // 护栏（本机/只读/图片/答题不走）；结构排除（写代码/生成页面/翻译等）在路由器
        // 内部兜底。误判逃生舱与快路共用 [NEED_TOOLS]：模型喊标记或子集轮空响应 →
        // 升级全量（见下方升级分支）。子集**贯穿本轮不扩全量**（2026-09-29 第七轮，
        // 实测 42.4k 账单教训）：扩全量让工具循环的每一轮都背全价 83 个 Schema，
        // 还会打断缓存前缀；多步意图由路由并集覆盖（「查天气然后提醒我」= 天气∪提醒），
        // 清单外能力由 escapeNote 里的 [NEED_TOOLS] 约定兜底。粘滞位已撤（第六轮）。
        // 计划模式（v12 补丁）：不路由。路由会按意图只给一小撮工具（还可能全是写工具，
        // 被只读过滤后只剩 Tier0）—— 计划模式要的是「全部只读工具都在手边」才能调研。
        var routedToolNames: Set<String>? = if (!fastPathActive && !localLight &&
            !readOnlyTools && imageBase64 == null && instruction == null && !planMode
        ) {
            com.rokidlab.phone.ai.ToolIntentRouter.route(text)
        } else {
            null
        }
        if (routedToolNames != null) {
            Log.i(TAG, "tool intent routed: ${routedToolNames.size} schemas ($routedToolNames)")
        }
        // ★ P1-1 会话级冻结（2026-11-30）：路由命中的工具并入会话累计集（只增、有界）。
        // 此后所有任务轮统一装配「Tier0 ∪ 会话累计」一个面，不再逐轮按关键词在
        // 路由子集/探测面/全量之间切换 —— tools 数组 + system 人设逐字节稳定，
        // 服务端前缀缓存从 tools 起全程命中（DSH 实测命中/未命中成本差 26×）。
        if (routedToolNames != null) {
            rememberPickedTools(routedToolNames)
        }
        // ★ 菜单模式（第三层兜底，2026-09-29）：关键词路由没命中的任务轮，不再无脑
        // 全量 83 个 Schema —— 发轻量「工具菜单」（名称+一句话用途，≈2k token）+
        // 引导工具集已扩为 Tier0 常驻面（查询/时间/计算/文件列读/代码落盘，
        // 见 TIER0_CORE_TOOLS ∪ pickedToolHistory），模型先查证、再点名
        // [TOOLS]，点中后按名装配完整 Schema。菜单模式贯穿本轮所有轮次（模型随时可
        // 追加点名）；全量 83 只剩 [NEED_TOOLS]（模型坚持要清单外能力）与探测轮空响应
        // 两种窄兜底。护栏与快路/路由同款；粘滞位已撤（同快路，2026-09-29 第六轮）——
        // 「那上海呢」「再来一首」这类工具对话衔接句现在走菜单点名（多一次探测 RTT，
        // 换每轮 ~1.8 万 input token 的节省，方舟无缓存端点下净赚）。
        // ★ 续说词豁免（2026-10-09，P1-10）：**接着上一轮继续做**的短句（继续/重写/还是不行）
        // 关键词路由天然无命中，原先会掉进菜单探测轮 —— 而探测轮**没有写文件能力**，
        // 模型想改也改不了，只能再读一遍文件（gps-live 案 T5/T6/T7 三轮都是这样空转的）。
        // 判据两段：① 句子指代上一轮产物（`isContinuation`）② 上一轮确实动过手
        // （`lastTurnHadToolCalls`）—— 少了 ② 会把"继续聊天"也误判成续做任务。
        // ⚠️ 这不违反「路由子集不自动扩全量」那条教训：那是"别为省事无脑扩全量"，
        // 这里是"续做轮本就需要动手能力，而探测轮把它削没了" —— 修的是能力缺失。
        val continuationTurn = com.rokidlab.phone.ai.ToolIntentRouter.isContinuation(text) &&
            lastTurnHadToolCalls
        if (continuationTurn) {
            Log.i(TAG, "continuation turn: skip menu probe, give full toolset (text=${text.take(20)})")
        }
        // ★ PTC 模式（阶段四 4b-2，2026-12-01；2026-12-06 自动开启策略）：
        //   - **任务轮自动开启**：非闲聊快路 + 非只读 + 非本地轻量 + 非意图探测 = 自动 PTC
        //     （每轮省 ~28k schema token，长会话翻倍有效）；
        //   - 用户显式开关（ai_ptc_mode）可以**强制覆盖**——手动关则所有轮都不进 PTC；
        //   - 无人值守 / 本地轻量 / 只读轮不进（各自白名单口径优先，PTC 语义叠加只会添乱）；
        //   - 绑定集 = 本轮装配集合全集（真实工具 + 伪工具）；
        //   - 与意图路由/菜单模式互斥（menuModeActive 追加 !ptcMode）：run_code
        //     没有"点名"概念，探测面反而诱导模型直调清单里的工具（必失败）。
        val ptcUserOverride = session.aiConfig.isPtcMode()
        // ⚠️ 2026-12-07 修复：intent route 子集已明确工具面 → 不再 PTC 全量 SDK 声明
        //（每轮省 ~5k token，且模型看得到精确的少量 schema 更不易幻觉）。
        // 子集不够用由 [NEED_TOOLS] 升级全量（清空 routedToolNames → 下一轮自动 PTC）。
        val ptcAutoTaskTurn = !localLight && !readOnlyTools && !fastPathActive && !continuationTurn &&
            routedToolNames == null &&
            imageBase64 == null && instruction == null
        // 计划模式（v12）不进 PTC：run_code 是 LOCAL 副作用工具（会被 PlanModeGuard 拒），
        // 且 PTC 把全部工具塞进 SDK 声明段 —— 绕开装配侧的只读收窄，与计划模式语义相悖。
        val ptcMode = (ptcUserOverride || ptcAutoTaskTurn) && !localLight && !readOnlyTools && !planMode
        // PTC 轮的全量 schema（绑定集 + SDK 声明段的数据源；schemaCache 兜住重复取用）。
        // 口径与 buildTools 全量路径逐字一致（AGENT_DOMAINS / phoneOnly / 分组收窄）。
        // ⚠️ includeManagement=true：第⑤层平台自管理工具只在 PTC SDK 声明段随装配
        // （guest 程序内可用），普通 schema 面 / 菜单 / expand_domain 恒排除 —— 见
        // ToolRegistry.MANAGEMENT_ONLY_TOOLS。
        val ptcSchemas: List<JSONObject> = if (ptcMode) {
            ToolRegistry.schemasFor(
                session.appContext,
                ToolRegistry.SESSION_AGENT_DOMAINS,
                excludeGlassesTools = phoneOnly,
                groupScope = groupToolScope,
                includeManagement = true,
            ) + pseudoSchemas() // 伪工具声明与绑定集同源（见 pseudoSchemas 注释）
        } else {
            emptyList()
        }
        // PTC_ONLY 指令 + SDK 工具声明段（DSH tools:ptc-only + tools:sdk 的拼接形），
        // 由 buildSystemMessage 追加在稳定头部尾部（null = 非 PTC 轮不进提示词）
        val ptcSdkSection: String? = if (ptcMode) {
            buildString {
                append(com.rokidlab.phone.ai.ptc.PtcRunCode.PTC_ONLY_INSTRUCTION)
                append("\n\n【宿主工具声明（程序内调用）】\n")
                append(com.rokidlab.phone.ai.ptc.PtcSdkRenderer.render(ptcSchemas))
            }
        } else {
            null
        }
        // 绑定集：全量 schema 名 + 伪工具名。nameOf 对形状异常的 schema 返回缺省，
        // 不会让坏条目拖垮整轮（与 ToolRegistry.namesOf 同一份解析）。
        val ptcToolNames: Set<String> = if (ptcMode) {
            ptcSchemas.mapNotNull { ToolRegistry.nameOf(it) }.toSet() +
                pseudoToolEntries.map { it.first }
        } else {
            emptySet()
        }
        // ★ 冻结会话不再进菜单模式（P1-1，2026-11-30）：pickedToolHistory 非空 =
        //   会话已确立过任务工具面 —— 后续任务轮直接装配冻结面（Tier0 ∪ 累计集），
        //   不再每次挂菜单文本做探测（清单外能力走 subsetNote 的 [NEED_TOOLS] 逃生舱）。
        //   菜单探测只在会话首轮（累计集还空着）发生一次；点名/路由并入后即冻结。
        //   4b-2：PTC 轮恒不进菜单模式（见上方 ptcMode 注释）。
        // ★ 计划模式（v12 补丁）同样不进：会话首轮 pickedToolHistory 还是空的，且我们
        //   上面把 routedToolNames 关了 —— 不拦这一条就会掉进「菜单探测轮」这条在
        //   PTC 自动开启后已基本没人走的老路（首轮不流式、先菜单再点名多一次往返；
        //   模型持续只点名不干活时每轮 continue，全程无流式 = 用户眼里的卡死）。
        //   计划模式要的就是一次性给全「全部只读工具面」，本来就不需要探测。
        var menuModeActive = !fastPathActive && routedToolNames == null && !localLight &&
            !readOnlyTools && imageBase64 == null && instruction == null && !continuationTurn &&
            pickedToolHistory.isEmpty() && !ptcMode && !planMode
        // 探测轮 = 菜单模式的第一轮（不流式；响应后菜单收束，后续轮转常规处理）
        var menuProbeActive = menuModeActive
        // 可用工具随会话推进可变：主 Agent 全量域起步；命中 AIUI 生成场景后切到精简
        // AIUI 子集，每轮少发 ~14 个无关工具 Schema（省 input session.token、加快 prefill）。
        // buildTools 按域装配，并附上仅在线 Agent 的长期记忆 manage_memory 与技能
        // load_skill/load_skill_section 两个动态伪工具；切换子集时复用同一装配逻辑。
        //
        // ⚠️ 必须排在 buildMessages 之前：系统提示里的"可选能力"条款要按**真实下发的**
        // 工具做闸门（见 buildSystemMessage 的 availableTools），所以先装配工具、再装消息。
        val buildTools: (Set<String>) -> MutableList<JSONObject> = { domains ->
            val built = if (readOnlyTools) {
                // 无人值守（定时自主任务，见 readOnlyTools 说明）：只读档 + 本地媒体白名单。
                // 连伪工具也不挂 —— manage_memory 会写长期记忆库、load_skill 可能把模型
                // 引向代码生成（写出文件），update_plan 的进度也无人看，全部无意义。
                ToolRegistry.schemasUnattended(
                    session.appContext,
                    excludeGlassesTools = phoneOnly,
                    groupScope = groupToolScope,
                ).toMutableList()
            } else {
                // 本机模式（无眼镜）：把「需要眼镜的工具」从 Schema 里摘掉 ——
                // 模型看不到就不会去调，避免每轮白等一次注定失败的调用与 15s 超时。
                ToolRegistry.schemasFor(
                    session.appContext,
                    domains,
                    excludeGlassesTools = phoneOnly,
                    groupScope = groupToolScope,
                    planMode = planMode,
                ).toMutableList().apply {
                    // 伪工具（长期记忆/任务计划/决策点/技能）：与 PTC SDK 声明段同源，
                    // 唯一产地见上方 pseudoSchemas（2026-12-17 收敛）。
                    addAll(pseudoSchemas())
                }
            }
            // 本地严格校验一遍（每进程一次）：服务端对 schema 是严格校验，
            // 一个节点形状写错会让整个请求 400、所有工具一起失效。
            // ⚠️ 校验的是**全量目录**（见方法 KDoc）—— 传进来的 built 只是当轮子集，
            //    三层降载下首轮多半不带工具，拿它校验等于大多工具永远检不到。
            auditToolSchemas()
            built
        }
        // ★ 观测域桶（2026-10-15 Phase 1）：续做轮按"上一轮实际用过的域"装配，替代原先直接给全量。
        // continuationTurn 已排除菜单探测（menuModeActive 含 !continuationTurn）；护栏与路由同款。
        // 计划模式（v12 补丁）不进：要的是全部只读工具面，不是上一轮用过的几个域。
        val observedSeed: Set<String>? = if (continuationTurn && !fastPathActive && !localLight &&
            !readOnlyTools && imageBase64 == null && instruction == null && !planMode
        ) {
            ToolRegistry.observedSeedDomains(lastTurnDomains)
        } else {
            null
        }
        // 本轮"给了子集"的逃生舱提示工具名（观测域桶/冻结轮共用；语义相同：
        // 给了子集、不够用喊 [NEED_TOOLS]），共用下方注入点与 probeMode 判定。
        var subsetNote: Set<String>? = null
        // ★ 会话冻结装配面（P1-1，2026-11-30）：Tier0 常驻核心 ∪ 会话累计集
        // （菜单点名 + 路由命中都并入，见上方 rememberPickedTools）。会话内一旦
        // 确立过任务工具面，后续任务轮统一用它 —— tools 数组 + system 人设逐字节
        // 稳定 ⇒ 服务端前缀缓存从 tools 起全程命中（DSH 实测命中/未命中成本差 26×）。
        // 旧实现逐轮切换装配面（裸路由子集 2 个 ↔ 探测面 7 个 ↔ 全量 105 个），
        // 每次切换都是一次全量 cache miss；冻结面只在新意图并入时增大一次
        // （一次性 miss，随后继续命中）。
        val residentToolset = com.rokidlab.phone.ai.ToolIntentRouter.TIER0_CORE_TOOLS +
            pickedToolHistory
        // P1-2 最小版（2026-11-30）：冻结面有效名 = Tier0 ∪ 累计集，
        // 其中 "domain:<域>" 标记展开为该域当前可用的全部工具名（expand_domain 写入）。
        // 现算而非缓存：设置页禁用/MCP 断连的工具不会被展开进来（与 schemasFor 同判据）。
        var activeTools = when {
            fastPathActive -> mutableListOf()
            // ★ PTC 轮（4b-2）：工具面收敛为唯一具名工具 run_code——伪工具不挂
            //   Schema（模型不直调它们，guest 程序内经绑定到达）；全部工具改为
            //   SDK 声明进提示词段（ptcSdkSection）。assembledToolNames 随之收窄为
            //   {run_code} ⇒ buildSystemMessage 的可选能力条款全部被 has() 关掉，
            //   「提示词引导直调的工具」与「直调面」天然同源。
            ptcMode -> mutableListOf(com.rokidlab.phone.ai.ptc.PtcRunCode.schema())
            // ★ 会话冻结轮 / 本轮路由命中轮：统一装配冻结面。路由名已在上方并入
            //   累计集，residentToolset 天然包含本轮路由结果 —— 比旧"裸路由子集"
            //   多带的 Tier0 是常驻成本（~7 个 Schema），换来跨轮前缀稳定。
            //   伪工具（长期记忆/任务计划/技能）本轮不挂（同旧路由分支，求最小面）。
            //   续做轮（continuationTurn）也走这里：冻结面含 save_code_file 等动手
            //   工具，能力不缺；逃生舱兜清单外。
            // ★ 计划模式（v12 补丁）不走：上一轮普通模式下点过名的 pickedToolHistory
            //   仍非空，走冻结面只会拿到「Tier0 ∪ 旧点名」个别只读工具 —— 计划模式要
            //   全部只读工具都在手边（落到最下面的 else：buildTools 全量，planMode 过滤）。
            !localLight && !readOnlyTools && imageBase64 == null && instruction == null &&
                !planMode &&
                (routedToolNames != null || pickedToolHistory.isNotEmpty()) -> {
                val subset = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                    .filter { ToolRegistry.nameOf(it) in residentNames() }
                    .toMutableList()
                // 空集兜底（对齐旧路由分支 2026-10-13 审计修）：词表与注册表可能漂移
                // （工具改名/被设置页禁用后名字全匹配不上），退化成全量 ——
                // 宁多花 token 也不让能力凭空消失。
                if (subset.isEmpty()) {
                    Log.w(TAG, "frozen resident produced 0 schemas ($residentToolset) -> fall back to full set")
                    buildTools(ToolRegistry.SESSION_AGENT_DOMAINS).toMutableList()
                } else {
                    // 逃生舱提示面 = 冻结面：模型发现不够用时按约定回 [NEED_TOOLS]
                    //（升全量；全量兜底路径**不并入**累计集 —— 退化临时态不冻结）。
                    // 提示面只列**具体工具名**（域标记滤掉），escapeNote 的清单不出现
                    // "domain:xxx" 这种内部形态；expand_domain 的使用说明在工具描述里
                    subsetNote = residentNames() - pickedToolHistory.filter {
                        it.startsWith(com.rokidlab.phone.ai.tools.ExpandDomainToolProvider.DOMAIN_MARKER_PREFIX)
                    }.toSet()
                    Log.i(
                        TAG,
                        "frozen assembly: ${subset.size} schemas " +
                            "(resident=${residentNames().size}, routed=${routedToolNames != null})",
                    )
                    subset
                }
            }
            // 续做轮观测域桶（会话尚未冻结时）：给"上一轮动过手的域 + 兜底域"，
            // 不是全量 105 个
            observedSeed != null -> {
                // ★ 2026-10-17 审计修：与意图路由取**并集**。冻结分支已接管所有
                //   routedToolNames != null 的轮次，这里的并集代码保留为护栏
                //   （分支序若调整仍保证新意图域不缺席）。
                val seed = if (routedToolNames != null) {
                    val routedDomains = routedToolNames
                        .mapNotNull { ToolRegistry.domainOfOrNull(it) }
                        .toSet()
                    if (routedDomains.isNotEmpty()) observedSeed + routedDomains else observedSeed
                } else {
                    observedSeed
                }
                val built = buildTools(seed)
                if (built.isEmpty()) {
                    // 空集硬兜底：宁多花 token 也不让能力凭空消失（同路由分支护栏）
                    Log.w(TAG, "observed-domain seed produced 0 schemas -> fall back to full set ($seed)")
                    buildTools(ToolRegistry.SESSION_AGENT_DOMAINS).toMutableList()
                } else {
                    subsetNote = ToolRegistry.namesOf(built)
                    Log.i(TAG, "continuation turn: observed-domain subset ${seed.size} domains -> ${built.size} schemas")
                    built
                }
            }
            // 菜单探测轮（仅会话首轮，冻结后不再进菜单模式）：Tier0 常驻核心工具，
            // 全量清单以菜单文本进上下文尾（见 buildMessages）—— 模型可先查证再点名，
            // 不空手探测；多数任务轮靠常驻面直接开做，省掉一次"点名→重装配"往返
            menuProbeActive -> {
                val built = buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                    .filter { ToolRegistry.nameOf(it) in residentNames() }
                    .toMutableList()
                if (built.isEmpty()) {
                    // 常驻面全被设置页禁用/分组排除：退回原 3 个引导工具；
                    // 仍空 = 用户主动关光查询能力，不强行塞（模型自会喊 [NEED_TOOLS]）
                    Log.w(TAG, "menu probe: tier0 produced 0 schemas -> fall back to bootstrap")
                    buildTools(ToolRegistry.SESSION_AGENT_DOMAINS)
                        .filter {
                            ToolRegistry.nameOf(it) in
                                com.rokidlab.phone.ai.ToolIntentRouter.BOOTSTRAP_TOOLS
                        }
                        .toMutableList()
                } else {
                    Log.i(TAG, "menu probe: resident ${built.size} schemas (tier0)")
                    built
                }
            }
            else -> buildTools(
                if (localLight) ToolRegistry.SESSION_LOCAL_DOMAINS
                else ToolRegistry.SESSION_AGENT_DOMAINS,
            )
        }
        // 本次请求**真正下发**的工具名（装配侧的唯一投影，供系统提示做能力闸门）。
        // 切换域子集（aiuiMode）时一并更新 —— 见下面两处 buildTools 调用。
        var assembledToolNames: Set<String> = ToolRegistry.namesOf(activeTools)
        // 计划模式排障锚点：真机「计划模式卡住」时这一行能一眼看出本轮工具面/额度对不对
        // （只读全量面、无探测轮、只读分账），不用再从一堆日志里倒推。
        if (planMode) {
            Log.i(
                TAG,
                "plan mode turn: ${activeTools.size} readonly schemas, " +
                    "readonlyRoundCap=$readonlyRoundCap, menuMode=$menuModeActive, ptc=$ptcMode",
            )
        }

        // 项目规则（差距⑥，2026-10-01）：用户写在「下载/RokidLab规则.md」的约定，
        // 代码/项目类任务注入 system。**懒加载 + 每任务只读一次**：闲聊快路轮零开销
        // （不注入），工具轮首次装配时读；缓存后任务内逐字节稳定（缓存前缀纪律）。
        // MediaStore 查询 + 流读取都套 runCatching：文件不存在/读取失败 = 无规则，静默降级。
        var projectRulesCache: String? = null
        var projectRulesLoaded = false
        fun projectRules(): String? {
            if (projectRulesLoaded) return projectRulesCache
            projectRulesLoaded = true
            if (localLight || readOnlyTools) return null
            projectRulesCache = runCatching {
                com.rokidlab.phone.ai.FileWorkspace.openDownloadInput(
                    session.appContext,
                    PROJECT_RULES_RELPATH,
                )?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(PROJECT_RULES_MAX_CHARS)
            if (projectRulesCache != null) {
                Log.i(TAG, "project rules loaded: ${PROJECT_RULES_RELPATH} " +
                    "(${projectRulesCache!!.length} chars)")
            }
            return projectRulesCache
        }

        // 消息序列的**装配**抽成可重放的 lambda（compaction 接缝的 CONTEXT_OVERFLOW 需要）。
        //
        // 溢出恢复**不能**就地删掉 in-flight 里最早的 assistant/tool 段：拆散
        // assistant(tool_calls) 与它对应的 tool 结果，服务端会直接以 400 拒绝
        // （这正是 DSH 要求"压缩范围保持 tool-call/result 配对平衡"的那件事）。
        // 「丢掉本轮已累积的一切、按压缩后的历史重新装配一遍」是唯一协议合法的收敛方式。
        val buildMessages: () -> JSONArray = {
            JSONArray().apply {
                // 稳定头部（人设+工具准则+风格，逐字节稳定）：DeepSeek/OpenAI 服务端按请求
                // 前缀自动做 prompt caching，首条 system 一旦掺入每轮变化的记忆/资料，
                // 缓存就从那里断掉 —— 命中价 ≈ miss 价的 2%，差距是真金白银。
                put(
                // 闲聊快路：精简人设（无工具准则，含 [NEED_TOOLS] 逃生舱约定）；
                // 菜单探测轮：中间档人设（2026-10-12 P2 —— 探测轮只挂 Tier0 常驻面，
                // 完整版人设 ~10.5k 字符的准则绝大多数用不上，却每轮付全价；
                // 点中工具重建请求时 menuProbeActive 已复位，自动换回完整人设）；
                // 正常轮：完整人设，可选能力条款按**本次真正下发的**工具做闸门
                if (fastPathActive) service.buildChatOnlySystemMessage()
                else if (menuProbeActive) service.buildMenuProbeSystemMessage()
                else service.buildSystemMessage(
                        localMode = localLight,
                        availableTools = assembledToolNames,
                        projectRules = projectRules(),
                        // PTC 轮（4b-2）：PTC_ONLY 指令 + SDK 工具声明段（稳定头部尾部）
                        ptcSdkSection = ptcSdkSection,
                    ),
                )
                // 本轮**之前**的历史（不含本轮）：本轮用户消息在下面单独构造 ——
                // 多模态时它是 text+image_url 分片数组，而事件流里只存文本（base64 不落盘）。
                // 这句读的是"当前投影"，所以溢出恢复重跑它时拿到的是**压缩之后**的历史，
                // 而不是冻结在轮次开始时的旧快照（否则压完再发一次还是原来那条超长请求）。
                // 按模型能力回灌上一轮的 reasoning_content（DSH 状态模型）：
                // 默认关，只对明确要求多轮回传的 DeepSeek V4/flash/reasoner/r1 族开启。
                // 不靠「服务端可能接受」—— 历史里凭空多出的非标准字段最容易 400。
                val replayReasoning = com.rokidlab.phone.ai.llm.ThinkingPolicy
                    .shouldReplayReasoning(cfg.model, cfg.baseUrl)
                var replayedReasoningCount = 0
                agentTurn?.historyForRequest()?.forEach { msg ->
                    put(JSONObject().apply {
                        put("role", msg.role)
                        put("content", msg.content)
                        if (replayReasoning && msg.role == "assistant") {
                            msg.reasoning?.takeIf { it.isNotBlank() }?.let {
                                put("reasoning_content", it)
                                replayedReasoningCount++
                            }
                        }
                    })
                }
                // 只报真实注入的条数；没有就是没发生，不伪装成 0 之外的值
                if (replayedReasoningCount > 0) {
                    Log.i(TAG, "AI history reasoning replay: $replayedReasoningCount assistant message(s)")
                }
                // 轮变上下文（记忆/教训/技能/任务说明/RAG 资料/答题要求/会话要求）插在
                // 历史之后、本轮输入之前：每轮变的只有请求尾部，system+整段历史保持
                // 逐字节稳定的缓存前缀（P0 优化，2026-09-26，见 buildContextTailMessage KDoc）
                service.buildContextTailMessage(
                    contextText = mergedContext,
                    instruction = instruction,
                    // 记忆/教训按轮降档（2026-10-12 P2）：闲聊快路与菜单探测轮要么不干活、
                    // 要么只做意图盘点，top-12 记忆（峰值 ~3.6k 字符）+ top-6 教训纯属陪跑
                    // —— 各降为 4/2 条。正常轮（含工具轮）不变。
                    // ⚠️ 只影响尾消息（历史之后），不碰缓存前缀纪律。
                    memories = if ((fastPathActive || menuProbeActive) && longTermOn) {
                        longTermMemory.memoriesContext(session.appContext, text, topK = 4, scope = memoryScope)
                    } else {
                        longTermContext
                    },
                    lessons = if ((fastPathActive || menuProbeActive) && longTermOn) {
                        longTermMemory.lessonsContext(session.appContext, text, lessonTopK = 2)
                    } else {
                        lessonsContext
                    },
                    skills = skillsContext,
                    pluginSections = dshPluginContext,
                    workflowTemplates = workflowContext,
                    // 闲聊快路不下发预算说明：那段讲的是"工具调用轮次"，本轮压根没有工具，
                    // 提它等于诱导模型去找不存在的额度机制
                    budget = if (fastPathActive) {
                        null
                    } else {
                        // 路由轮/观测域桶多注入一条逃生舱说明：模型发现子集不够用 → 回 [NEED_TOOLS]
                        listOfNotNull(
                            taskNote,
                            budgetNote,
                            (subsetNote ?: routedToolNames)?.let {
                                com.rokidlab.phone.ai.ToolIntentRouter.escapeNote(it)
                            },
                        ).joinToString("\n\n").ifBlank { null }
                    },
                    sessionPrompt = sessionPrompt,
                    availableTools = assembledToolNames,
                    // 菜单探测轮：83 个完整 Schema 换成轻量菜单 + 点名约定
                    toolMenu = if (menuProbeActive) {
                        // 伪工具补进菜单（R11）：条件见 pseudoToolEntries 注释
                        ToolRegistry.toolMenu(
                            session.appContext,
                            excludeGlassesTools = phoneOnly,
                            groupScope = groupToolScope,
                            planMode = planMode,
                        ) +
                            pseudoToolEntries.joinToString("\n") { (n, d) -> "- $n：$d" }
                    } else {
                        null
                    },
                    // ★ 计划模式说明段（v12）：进尾消息（工具菜单之后、预算之前），
                    // 不进稳定 system 头部 —— 保住缓存前缀纪律（见 buildContextTailMessage KDoc）。
                    planModeNote = if (planMode) {
                        com.rokidlab.phone.ai.PlanMode.SYSTEM_SECTION
                    } else {
                        null
                    },
                )?.let { put(it) }
                put(userMsg)
            }
        }
        // var（不是 val）：溢出恢复时整体替换，见下方 callModel 的 catch
        var messages = buildMessages()

        // 命中该调用的回合视为进入 AIUI/代码生成会话 → 下轮起切精简工具子集（仅切一次）
        val isCodeGenCall: (String, String) -> Boolean = { name, args ->
            name == ToolRegistry.TOOL_CODE_FILE ||
                (name == com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME && args.contains("aiui-dev"))
        }

        // 工具参数截断自愈、未知工具名纠错、save_code_file 目标提取：纯函数，已抽到
        // com.rokidlab.phone.ai.AiToolParamRepair（2026-10-05 第一次 god-class 拆分第一步）。
        // 抽出动机不是"文件太长"，而是这四段原先是局部函数 ⇒ **单测碰不到**，
        // 「AI 空轮 400」「参数截断白耗一轮」只能靠真机肉眼验证。抽完后有单测锁定。

        // executeTool / runTool 已提为成员方法 executeToolInTurn / runToolInTurn
        //（2026-10-05 god-class 拆分第二步）：隐式捕获 6 个外层变量 + session 全转显式入参。
val execCtx =                 TurnExecContext(
            phoneOnly = phoneOnly,
            readOnlyTools = readOnlyTools,
            localLight = localLight,
            pseudoToolNames = pseudoToolEntries.map { it.first }.toSet() +
                // run_code 只在 PTC 轮进「已知名」清单（4b-2）：非 PTC 轮它不在
                // 装配面，直调走既有未知工具教学路径（模型学到「没有这个工具」）
                (if (ptcMode) setOf(com.rokidlab.phone.ai.ptc.PtcRunCode.RUN_CODE_NAME) else emptySet()),
            longTermOn = longTermOn,
            userText = text,
            // 供 [executeToolInTurn] 上报「正在等你确认」/「你已取消」两条过程步骤
            // （2026-10-06 审计修）。取本函数的 onTrace 参数 —— 它在 execCtx 之前
            // 就是可用的函数参数，无需再往下传一层。
            onTrace = onTrace,
            // 授权留痕走**本轮句柄**而非 `AgentSessionManager.currentTurn()`
            // （2026-10-17 审计修）：后者按当前绑定会话取轮号，生成中途切会话
            // 会把本轮授权写进新会话的时间线。句柄构造点在本轮 beginTurn 之后，
            // 取到的就是"这一轮自己的"会话记录。
            agentTurn = agentTurn,
            // ★ 4a-2：工具执行侧的分组收窄（SkillRegistry 排除表 / 子代理
            //   Schema 收窄）按本轮上下文解析 —— 见 TurnExecContext.turnContext
            turnContext = turnContext,
            // ★ 4b-2：PTC 轮的 guest 绑定集（本轮装配集合全集，空 = 非 PTC 轮）
            ptcToolNames = ptcToolNames,
            // ★ 计划模式（v12）：轮首冻结位，执行侧据此结算给 PlanModeGuard；
            //   装配侧不下发 ≠ 调不动（模型硬调写工具会拿到 PLAN_MODE 的明确 Deny）
            planMode = planMode,
        )
        return AgentTurnPreparation(
            agentTurn = agentTurn,
            localLightMode = localLightMode,
            localBase = localBase,
            thinkMode = thinkMode,
            effortCeiling = effortCeiling,
            complexity = complexity,
            actionRoundCap = actionRoundCap,
            readonlyRoundCap = readonlyRoundCap,
            loopCeiling = loopCeiling,
            route = route,
            service = service,
            longTermOn = longTermOn,
            localLight = localLight,
            groupToolScope = groupToolScope,
            tokenBudget = tokenBudget,
            budgetNote = budgetNote,
            execCtx = execCtx,
            fastPathActive = fastPathActive,
            routedToolNames = routedToolNames,
            menuModeActive = menuModeActive,
            menuProbeActive = menuProbeActive,
            buildTools = buildTools,
            subsetNote = subsetNote,
            activeTools = activeTools,
            assembledToolNames = assembledToolNames,
            buildMessages = buildMessages,
            messages = messages,
            isCodeGenCall = isCodeGenCall,
        )
    }
