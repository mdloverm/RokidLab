// Rokid SDK 的 CXRLink.sendCustomCmd 自带「注意 Caps 体积」的废弃标记（DeprecationLevel.WARNING），
// 但这是当前唯一的下行通道（CUSTOMAPP 会话 + IMediaStreamService Binder AIDL），
// 替代 API CxrSession 属新 session 架构，迁移=重写连接层，短期内不可能替换，故整文件抑制该告警。
// （与 CxrLHiRokidSession.kt 同决策；2026-10-24 补：Phase 3 拆域时本文件漏继承。）
@file:Suppress("DEPRECATION")

package com.rokidlab.phone.domain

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

/**
 * L3 domain/AiConversationService —— Phase 3 拆 `CxrLHiRokidSession` 的 AI 对话域服务。
 *
 * 职责：AI 下行主链路（sendAiTextMessage / sendAiTextViaLink：KeyDown → open →
 * ASR_Result → ASR_End → DeepSeek 工具循环 → TTS_Result → tts_play）、
 * ASR 文字分发（dispatchGlassesAsrText）、发送中断（abortCurrentAi / 代际号）、
 * 工具执行进度推送（sendGlassesProgress）。
 *
 * 依赖：L3 ConnectionService（慢速路径建链，经 session.connection）、
 * L3 AiConfigService（模型配置，经 session.aiConfig / session.getAiConfig()）、
 * L2 会话状态（cxrLink / aiCmdLock / 连接标志经 session 句柄）。
 * Session 保留同名 public 门面（聊天界面 / photoQuiz / asrBridge 零改动）。
 */

/**
 * onResult 的 err 哨兵（2026-11-22 暂停/恢复）：生成在轮边界被暂停时，
 * 回调 `onResult(false, [AI_PAUSE_RESULT])` —— UI 据此不出失败气泡，改出暂停横幅。
 * 文件级常量而非 companion 成员：companion 是 private 的，UI 层（ChatScreen）要引用它。
 */
const val AI_PAUSE_RESULT = "paused"

class AiConversationService(internal val session: com.rokidlab.phone.glasses.CxrLHiRokidSession) {
    /**
     * 会话内累计的**任务工具面**（2026-10-23 装配集合跨轮冻结；2026-11-30 P1-1 升格为
     * 会话级冻结集，全网调研对齐 Anthropic Tool Search Tool 的
     * "discovered tools stay in context" 行为）。
     *
     * ## 解决什么
     *
     * 改造前每个任务轮都从菜单探测重新开始：模型重新点名、装配集合逐轮漂移 ⇒
     * ① 反复付「探测→点名→重装配」的完整往返；② tools 数组逐轮不同让 DeepSeek
     * 前缀缓存反复 miss（schema 是大头，28.6k 全量轮的 miss 一次就是全价）。
     * 累计集让「已展开过的工具」留在后续轮的常驻面里（[ToolIntentRouter.TIER0_CORE_TOOLS]
     * ∪ 本集合 = 冻结装配面），点名/路由命中一次、后续轮直接可用。
     * P1-1 后本集合语义再进一步：**非空 = 会话已确立任务工具面** —— 之后所有任务轮
     * 统一装配冻结面，不再逐轮按关键词在路由子集/探测面/全量之间切换（切换即 cache miss）。
     *
     * ## 三条不变式
     *
     *  1. **只记"正路"展开的工具**：模型点名（picks）与意图路由命中（P1-1 起并入）才记；
     *     `[NEED_TOOLS]`/标记解析失败触发的全量兜底**刻意不记** —— 那是退化路径的临时态，
     *     冻进历史就等于把 120 个工具永久钉进每轮（正是 2026-09-29「子集不自动扩全量」
     *     教训的反面）；
     *  2. **有界**（[MAX_PICKED_HISTORY]）：到顶停止增长，防缓慢膨胀回全量；
     *  3. **按对话会话重置**（[pickedHistorySessionId]）：换会话 = 换任务上下文，
     *     旧会话点过的名不该带偏新会话（也让重启/新建会话后集合确定性地从 Tier0 起）。
     *
     * 线程：只在主循环线程读写（sendAiTextViaLink 同一调用栈），无需同步。
     * 确定性：LinkedHashSet 保插入序，picks 源自 parseToolPick 的保序 filter ⇒
     * 同一串点名历史 ⇒ 同一个集合 ⇒ 同一条缓存前缀。
     */
    internal val pickedToolHistory: LinkedHashSet<String> = LinkedHashSet()

    /**
     * PTC 嵌套派发 spill 存档的序号（4b-3）：存档文件名的单调来源
     * （[ToolOutputCheckpoint.fileNameFor]）。跨程序单调 ⇒ 不同程序的存档不互相覆盖；
     * AtomicLong 是因为嵌套派发虽被桥内 Mutex 串行，序号生成在派发前（无锁即可）。
     */
    private val ptcArchiveSeq = java.util.concurrent.atomic.AtomicLong()

    /** [pickedToolHistory] 所属的对话会话 id；变化即清空（见字段文档不变式 3） */
    private var pickedHistorySessionId: String? = null

    internal companion object {
        const val TAG = "AiConversationService"

        /**
         * 上下文溢出恢复的最大次数（compaction 接缝 CONTEXT_OVERFLOW 入口的重试预算）。
         *
         * 取 2 而不是 1：第一次 compactNow 压到「摘要 + 2 轮」后仍溢出时，允许基于
         * 新的（更短的）历史再判一次 —— 个别场景下首轮恢复后用户又追加了长消息，
         * 历史会重新长回来。但有界：第二次压缩无进展（compactNow 返回 null）
         * 或仍溢出就照旧上抛，绝不在 callModel 里打转（对齐 DSH maxOverflowRetries）。
         */
        internal const val MAX_OVERFLOW_RECOVERIES = 2

        /**
         * [pickedToolHistory] 的容量上限（2026-10-23）。
         *
         * 取 24 而不是更大：Tier0（7）+ 24 = 31 个常驻 Schema ≈ 8k token，约为全量
         * （120 个 ≈ 28.6k）的 28% —— 再大就失去"菜单轮是小面"的意义，且增长主要来自
         * 模型反复点名不同工具，那是路由词表覆盖不足的信号，该修词表而不是放容量。
         */
        private const val MAX_PICKED_HISTORY = 24

        /** 长任务完成通知的渠道 id（渠道名/描述见 strings `agent_done_channel_*`） */
        private const val AGENT_DONE_CHANNEL = "agent_done"

        /** 长任务完成通知的固定 id：同一任务的重复通知直接覆盖（旧通知无需堆积） */
        private const val AGENT_DONE_NOTIF_ID = 40_001

        /**
         * RAG 命中块注入提示词时的字符上限（防御性，见使用处注释）。
         *
         * 现状实际用量远低于它：`KnowledgeBase.CHUNK_SIZE = 500` × top-2 ≈ 1000 字符。
         * 定 1500 是给「调大 chunk 或提高 topN」留余量，同时保证这段注入
         * **永远**只是上下文尾部的一小块，不会变成成本大头。
         */
        const val KB_HIT_MAX_CHARS = com.rokidlab.phone.ai.ContextAssembly.KB_HIT_MAX_CHARS

        /** 「等官方对话场景打开」的基础等待窗口（ms）。官方 App 节奏：KeyDown 后 ~502ms 自开场景、
         *  ~718ms 上行 Ai_SceneStatus（2026-09-19 实测），800ms 足够覆盖**热**场景。 */
        const val SCENE_OPEN_WAIT_MS = 800L

        /**
         * **冷启动**时的追加等待窗口（ms）。
         *
         * 2026-09-21 真机实测：App 刚装完/刚拉起后的第一轮，`waitAiSceneOpen(800)` 返回 **false**，
         * 而旧逻辑照样按节奏发 `ASR_Result`/`ASR_End`；官方 `AsrEndHandler` 里有一个
         * `if (SceneUtils.aiIsRunning())` 门禁 —— 场景没起来时**不置气泡 status 4**，
         * 于是渲染闸门永不打开 ⇒ 本轮「我说的、你说的都不显示，但 TTS 正常」
         * （声音走私有 topic `tts_play`，与官方界面无关）。
         *
         * ⇒ ready=false 时再等这一段（宁可晚一两秒），仍不开才按原节奏发，并留日志便于取证。
         */
        const val SCENE_OPEN_RETRY_MS = 2_500L

        /**
         * **生成期心跳间隔**（2026-12-05 用户反馈）：长任务执行中（工具循环/长思考，
         * Ai 通道可能十几秒无帧），官方 AI 助手场景按自身空闲超时**自动关闭**——
         * 用户看到「官方助手没处理就直接退了」。生成期间每 [AI_HEARTBEAT_INTERVAL_MS]
         * 发一条隐形占位帧（全角空格，见 sendAiTextViaLink 心跳段注释），让官方界面
         * 持续感知活动、维持「考虑中」状态，直到最终回复下行。8s 取值远低于
         * 实测的官方空闲关闭窗（十几秒量级），又不会明显挤占链路。
         */
        const val AI_HEARTBEAT_INTERVAL_MS = 8_000L

        /**
         * 代码生成轮的 HTTP 读超时（毫秒）。
         * 模型产出超大工具参数 JSON（save_code_file 的 content）前可能长时间不向 SSE 下发
         * 数据，默认 30s 会在首包到达前就超时、白白重放整轮（重放等于重新生成一次大文件）。
         */
        const val CODE_GEN_READ_TIMEOUT_MS = 120_000

        /**
         * 思考过程推 UI 的最小间隔（毫秒）。
         *
         * 一次长思考的 reasoning 可能上万个 SSE delta（实测单轮 ~2.5 万字符）。每个 delta 都推一次
         * 会让手机端「过程」卡片持续重组、把主线程写爆，因此按时间节流；最终一轮结束时会再推一次
         * 完整预览（同一个覆盖键），所以节流不会丢信息，只影响过程中的刷新粒度。
         */
        const val THINKING_EMIT_INTERVAL_MS = 400L

        /**
         * 工具参数流式进度推 UI 的最小间隔（毫秒）。
         *
         * 代码生成轮模型会逐帧吐 `save_code_file` 的 content（实测单文件数万字符、上千个 delta），
         * 每个 delta 都推一次会把「过程」卡片刷爆；与思考同一套节流理由。间隔比思考略长：
         * 这里的文案只变一个数字，刷太快反而晃眼。
         */
        const val TOOL_ARG_EMIT_INTERVAL_MS = 600L

        /**
         * 兜底总结轮的最大轮数（主循环工具轮预算用尽后的收尾阶段）。
         * 每轮都会注入「禁止再调工具、直接给结论」的引导语，并把当轮 tool_calls 照常执行 ——
         * 多文件生成时模型可能仍需连续几轮 save_code_file 落盘，因此"当轮没有正文"属正常，
         * 不能提前中断（否则会截断正常的多次落盘）。
         */
        const val SUMMARY_MAX_ROUNDS = 3

        /**
         * 工具循环的「动作轮」预算：含至少一个非只读工具（落盘 / 装机 / 拨号等）的轮次。
         * 分账原因见 [MAX_READONLY_ROUNDS]。
         *
         * 2026-10-01 6→12：多文件项目（HTML+CSS+JS+README 轻松 5-8 文件）加上
         * 「落盘后运行验证→修一轮」的闭环（见 buildSystemMessage 的 save_code_file 准则），
         * 6 轮根本不够用——模型会在第 7 个文件被掐断进兜底总结，这是「执行逻辑差」的
         * 结构性来源之一。放宽靠分账+续段兜住成本，不靠无限轮。
         *
         * 2026-12-06 12→16：Operit 研究 + 真机实测确认——复杂多文件任务（AIUI 彩色跑酷、
         * dsh 插件安装）常需 5+ 次落盘 + 3+ 次验证修正 + 2+ 次技能加载（每次 load_skill
         * 后续常伴随 save_code_file），12 轮在"大技能加载 + 多文件 + 验证闭环"叠加时
         * 还是紧。ComplexityHint.COMPLEX 会再乘 1.5 → 24 轮。
         */
        const val MAX_ACTION_ROUNDS = 16

        /**
         * 工具循环的「只读轮」预算：整轮只调用只读工具（查资料）。
         *
         * **为什么与动作轮分账**：AIUI 任务天然「读多写少」——实测一次生成里 6 轮工具全花在
         * `list_my_aiui_apps` / `read_code_file` / `load_skill_section` 上，勘察把统一预算吃光，
         * 模型还没开始落盘就被判定该收尾，最终只能回固定兜底文案。只读轮本身很轻（单轮 2s 量级），
         * 给它单独额度比整体调大轮次更对症，也不会让「动作轮」被顺带放长。
         *
         * 为什么 8→10（2026-10-01）：aiui-dev 技能是目录式大技能——SKILL.md 要求按任务加载
         * framework/events/components/wxss/design-system/apis+域文件/checklist 等 7-8 份参考，
         * 每次 load_skill(_section) 计 1 只读轮；8 轮会全烧在读文档上还没写一行代码
         * （真机取证：color-runner 只活到 app.json）。10 给文档装载留裕量。
         */
        const val MAX_READONLY_ROUNDS = 10

        /**
         * 工具循环的轮次**异常检测器**基准（2c 改语义，2026-12-01）。
         *
         * ★ 语义演变：改造前它是循环硬顶（`for (round in 0 until MAX_TOTAL_ROUNDS)`），
         *   正常任务靠"分账额度触顶 break"退出，跑满它 = 计数器 bug，终态却可能记成
         *   COMPLETED（说谎）。2c 起：
         *   - **正常终止全部由分账/计划额度驱动**（复杂度 cap / 计划驱动 cap，见
         *     ComplexityHint），额度随任务形态伸缩；
         *   - 循环上限 = [loopCeiling] = max(本值, 分账 cap) —— 无计划任务时它就是本值
         *     防御顶（语义不变）；有计划任务时额度可能放大到 PLAN_ROUND_CAP=24，
         *     上限跟着放大到 28 兜底；
         *   - **跑满即异常**：loopRanOut 置位 → WARN 日志 + budgetExhausted=true
         *     （终态 BUDGET_EXHAUSTED 如实可续做，绝不记 COMPLETED）。
         *
         * 2026-12-06 22→28：动作轮 12→16 后，COMPLEX 任务复杂度 cap 放大到 24
         * （16×1.5），计划驱动 cap 封顶 24——28 作为硬顶有裕量且仍能兜住异常。
         */
        const val MAX_TOTAL_ROUNDS = 28

        /**
         * **自动续做**次数上限（分账额度触顶后自动再开一段，无需用户说「继续」）。
         *
         * 为什么需要：分账额度（动作 12 / 只读 10）触顶 ≠ 任务做完，而总轮次 [MAX_TOTAL_ROUNDS]
         * 通常还有余量 —— 旧实现在触顶处直接跳出工具循环，把剩下的总轮次白扔，然后让模型
         * 在结论里"提示用户说继续"。可用户要的是"你把活干完"，不是"你告诉我该催你一下"。
         *
         * 为什么 2→3（2026-12-06）：动作轮放宽到 16 后，单段预算覆盖的多文件任务更长，
         * 但复杂任务（AIUI 彩色跑酷 + 眼镜部署）实测常需「动作段→只读查错→动作段」
         * 三段式推进——2 次续段刚好能完成闭环，3 次则给异常留了余地。真正无界的长任务
         * 仍走 AgentTaskStore 的多轮续做。
         */
        const val MAX_AUTO_CONTINUES = 3

        /**
         * 计划驱动续做上限（todo 驱动重入，2026-10-02，补评估 C 档 #7「update_plan 无执行引擎」）。
         *
         * 行为：模型给出**无工具调用的正文回复**（它自己认为是收尾）但 [AgentTaskStore] 里
         * 活跃计划仍有 pending/in_progress 步骤时，把剩余步骤清单作为 user 消息注入、
         * 强制 `tool_choice=required`（端点支持时）原地续做 —— 这就是 Manus「todo.md 驱动
         * 续跑」的轮内等价物，与预算触顶触发的 [MAX_AUTO_CONTINUES]（额度维度）互补：
         * 一个管"预算没花完别停"，一个管"计划没做完别停"。
         *
         * 为什么限 2 次：每次续做都是真实的模型+工具开销；无限续做等于把"计划写错"
         * （模型把不可能完成的步骤列进计划）放大成死循环。2 次后如实收尾，
         * AgentTaskStore 会把剩余步骤标为可续做，用户说「继续」即可接着做。
         */
        const val MAX_PLAN_CONTINUES = 2

        /**
         * 内部标记（`[NEED_TOOLS]` / `[TOOLS]`）的**本轮升级上限**（2026-10-09，P0-1 终态护栏；
         * 2026-11-30 P1-3 收紧 2→1）。
         *
         * 背景（gps-live 真机事故）：三层降载的逃生舱曾**只升级一次** —— 升级后
         * `fastPathActive`/`routedToolNames`/`menuModeActive` 全被清空，第二个标记再没人接，
         * 于是 `[NEED_TOOLS]` 那 11 个字符被当成正文播进聊天气泡（还记成 `completed`）。
         * P0-1 引入计数与终态护栏后为 2：第 ② 次消化"升级时机模型看不见、复读一遍标记"
         * 的情形（当时非探测轮升级不重建 messages，尾部旧指令残留）。
         *
         * 为什么收紧到 1（P1-3，2026-11-30）：旧指令残留已由 P0-2（neutralizeMenuTail）
         * 与 InternalMarkerGuard 根治，"复读"的第 ② 次升级失去存在理由；而每次升全量都是
         * 一整轮全价请求（账单事故：4 次 × 30k = 122k 白烧）。现在**升全量每轮只允许一次**，
         * 额度用尽再喊标记 → 直接给用户可见的固定提示并结束本轮（见终态护栏分支），
         * 不再注入引导重烧一次模型调用。
         */
        const val MAX_MARKER_UPGRADES = 1

        /**
         * 项目规则文件（差距⑥，2026-10-01）：下载目录下用户自维护的约定文件，
         * 代码/项目类任务装配工具时注入 system（见 [buildMessages] → buildSystemMessage）。
         * 用户用任意文本编辑器写一份「框架约定/命名风格/禁用项」，生成一致性长期受益。
         * 文件不存在 = 无规则，零开销（每个任务只读一次）。
         *
         * ⚠️ 2026-10-09：常量值改由 [com.rokidlab.phone.ai.PromptGuardrails.PROJECT_RULES_FILE]
         *   提供 —— 同一个文件名有两处用途（这里读、`FileWorkspace` 那里防删），
         *   各写一份字面量会让"改了读取路径忘了改防护"变成静默失效的缺口。
         */
        const val PROJECT_RULES_RELPATH = com.rokidlab.phone.ai.PromptGuardrails.PROJECT_RULES_FILE

        /** 项目规则注入上限（字符）：规则是用户手写约定，超长多半混入了无关内容 */
        const val PROJECT_RULES_MAX_CHARS = 6000

        /**
         * 工具 Schema 自检是否已跑过（每进程一次，见 [auditToolSchemas]）。
         *
         * 服务端对 `tools[].function.parameters` 是**严格 JSON Schema 校验**，且失败是**整请求级**的：
         * 几十个工具里只要 1 个嵌套节点的形状写错，整个请求 400，**所有工具一起失效**
         * ——模型既调不了工具也拿不到正文，症状是「AI 突然不会说话了」。
         * 2026-09-15 真机事故即由 `update_plan` 的 `steps` 被写成 JSON 数组引起。
         * 这里在首次装配工具时本地校验一遍并写进 App 内日志面板，
         * 让这类「症状与原因严重脱节」的故障在本地就能定位，而不是只能靠读服务端 400 报文。
         */
        private val schemaAudited = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    /**
     * 判断工具是否为「只读」—— 用于工具循环的轮次预算分账。
     *
     * 判定收口到 approval 接缝（[com.rokidlab.phone.ai.approval.ApprovalGate.isReadOnly]）：
     * 那里同时管着审批闸门，两者共用同一张风险表 + 同一张伪工具表
     * （[com.rokidlab.phone.ai.approval.PseudoTools]），不会出现「审批按只读放行、
     * 分账按动作轮计费」这种自相矛盾。
     *
     * ⚠️ 改造前这里复制了一份判定，还硬编码了 `load_skill` / `load_skill_section` /
     * `update_plan` 三个伪工具名 —— 新增伪工具时极易漏改（漏了就把只读工具算成动作轮，
     * 让"读多写少"的 AIUI 任务白吃预算，正是当初给只读轮单独分账要解决的问题）。
     */
    internal fun isReadOnlyTool(name: String): Boolean =
        com.rokidlab.phone.ai.approval.ApprovalGate.isReadOnly(name)

    /**
     * 把本轮菜单点名的工具并进会话累计集（2026-10-23，装配集合跨轮冻结）。
     *
     * 有界 + 确定性（见 [pickedToolHistory] 字段文档）：LinkedHashSet 保插入序，
     * 到 [MAX_PICKED_HISTORY] 停止增长。调用点只有菜单点名分支一处 ——
     * wantsFull 全量兜底**绝不**调本方法（那条路是退化临时态，见不变式 1）。
     * 纯逻辑在 [PickedToolHistory]（单测可锁）。
     */
    internal fun rememberPickedTools(names: Set<String>) {
        val added = com.rokidlab.phone.ai.PickedToolHistory
            .addWithinCap(pickedToolHistory, names, MAX_PICKED_HISTORY)
        if (added > 0) {
            Log.i(TAG, "picked history +$added -> ${pickedToolHistory.size}/$MAX_PICKED_HISTORY ($names)")
        }
    }

    /**
     * 按对话会话重置 [pickedToolHistory]（2026-10-23）。
     *
     * 在每轮 sendAiTextViaLink 早期调用：当前绑定会话与累计集所属会话不同 ⇒ 清空。
     * 不依赖 bindSession 钩子的原因是——ChatStateHolder 的绑定时机与本服务的轮次
     * 是两条路径，轮初比对是最不易漏的接缝（漏了最坏是旧会话的点名带偏新会话首轮，
     * 有界且下一轮自愈；比"挂钩子漏调用导致永不清空"安全）。
     * 纯判定在 [PickedToolHistory.shouldReset]（单测可锁）。
     */
    internal fun syncPickedHistorySession(sessionId: String) {
        if (!com.rokidlab.phone.ai.PickedToolHistory.shouldReset(pickedHistorySessionId, sessionId)) {
            if (pickedHistorySessionId == null) pickedHistorySessionId = sessionId
            return
        }
        Log.i(TAG, "picked history reset: session $pickedHistorySessionId -> $sessionId (${pickedToolHistory.size} names)")
        pickedToolHistory.clear()
        pickedHistorySessionId = sessionId
    }

    /**
     * 工具 Schema 本地严格校验（每进程一次，见 [schemaAudited]）。
     *
     * ★ 2026-10-23：校验对象从「本次装配的子集」改为**全量目录**（[ToolRegistry.schemaProblems]，
     *   对齐 DSH 在 `register()` 里做注册期断定的思路）。原实现只校验首次请求实际下发的
     *   那批工具，而三层降载（纯聊天快路/意图路由/菜单探测）下首轮多半不带或只带很少工具 ——
     *   大多数工具的 schema 整个进程生命周期里都不会被自检到，写错了照样在某一个后续轮里
     *   炸掉整请求 400。全量目录是当轮子集的超集（装配侧只可能从中过滤），一次校验全覆盖。
     *
     * 伪工具（update_plan / ask_user / load_skill 系 / manage_memory）不在 provider 目录里
     * （编译期常量 schema，且可能因场景没进本次列表），单独校验。
     * 结果写进 App 内日志面板（「乐奇聊天 → 工具 → 查看日志」）。
     */
    internal fun auditToolSchemas() {
        if (!schemaAudited.compareAndSet(false, true)) return
        runCatching {
            val problems = com.rokidlab.phone.ai.ToolRegistry.schemaProblems().toMutableList()
            // 标签取 schema 自己的 function.name（不手写）—— 手写的名字与真实声明分叉时，
            // 报错定位反而会指错地方。名字为空时 validate() 自己会报，标签空着无碍。
            val pseudo = listOf(
                com.rokidlab.phone.ai.AgentPlan.schema(),
                com.rokidlab.phone.ai.AskUser.schema(),
                com.rokidlab.phone.ai.SkillRegistry.schema(),
                com.rokidlab.phone.ai.SkillRegistry.sectionSchema(),
                com.rokidlab.phone.ai.SkillRegistry.installSchema(),
                com.rokidlab.phone.ai.SkillRegistry.listSchema(),
                com.rokidlab.phone.ai.SkillRegistry.deleteSchema(),
                com.rokidlab.phone.ai.LongTermMemoryManager.schema(),
                com.rokidlab.phone.ai.CapabilityForge.schema,
                com.rokidlab.phone.ai.WorkflowTemplateStore.schema,
                com.rokidlab.phone.ai.PromptPatch.schema,
            ).map { it.optJSONObject("function")?.optString("name").orEmpty() to it }
            problems += com.rokidlab.phone.ai.ToolSchemaValidator.validateAll(pseudo)
            if (problems.isEmpty()) {
                com.rokidlab.phone.util.LogCollector.i(TAG, "工具 schema 自检通过：全量目录 + 伪工具全部合规")
            } else {
                com.rokidlab.phone.util.LogCollector.w(
                    TAG,
                    "工具 schema 自检发现问题（会让 AI 请求被服务端整体拒绝 400）：\n" + problems.joinToString("\n"),
                )
            }
        }.onFailure {
            com.rokidlab.phone.util.LogCollector.w(TAG, "工具 schema 自检异常：${it.message}")
        }
    }

    /**
     * AI 下行发送互斥锁：WiFi 稳定连接时聊天发送 / ASR push / 轮询 / SDK 上行
     * 多个并发入口同时命中 sendAiTextMessage 快速路径，无锁并发 sendCustomCmd
     * 同一 CXRLink 会与 cleanup() 的 disconnect 产生竞态（SDK native 崩溃），
     * 因此 sendAiTextViaLink 全流程加锁串行执行。
     */
    private val aiSendLock = Any()

    /**
     * 上一轮对话是否用过工具（进程内观测位）。
     *
     * ⚠️ 2026-09-29 第六轮起**不再拦截**三层省 token 装配（快路/路由/菜单探测）：三层的
     * 逃生舱（[NEED_TOOLS] 升级、菜单点名）已齐，粘滞位只剩「衔接句少一次探测 RTT」的
     * 延迟收益，却让「查天气→谢谢/那上海呢」这类最高频的后续轮全价发 83 个 Schema，
     * 方舟无缓存端点下净亏。保留落账供日志观测与未来策略使用。
     */
    @Volatile
    internal var lastTurnHadToolCalls = false

    /**
     * 上一轮**实际调用过**的工具所属的域并集（2026-10-15 Phase 1，观测域桶的数据源）。
     *
     * 供续做轮（「继续/重写/还是不行」）按"上一轮真正动过手的能力"装配工具子集，
     * 替代原先无脑下发全量 —— 数据驱动、无需维护域清单、比关键词猜更安全。
     * 与 [lastTurnHadToolCalls] 同时落账（见 processAiTurn 收尾）。
     */
    @Volatile
    internal var lastTurnDomains: Set<String> = emptySet()

    /**
     * AI 生成代际计数：每次新的 sendAiTextMessage（语音唤醒/聊天/拍照答题）进入即 +1。
     * 执行中或排队中的旧请求检测到自身代际已过期（用户已发起新请求）即放弃继续生成，
     * 避免旧的多步工具任务长时间占用 aiSendLock 链路，让新语音/消息尽快接管
     * （用户打断场景：Agent 还在跑工具循环时用户再说话，旧任务应让路）。
     */
    @Volatile
    internal var aiGenSeq = 0L

    /**
     * 当前在途 AI 轮是否由**眼镜链路**发起（2026-11-29 真机修）。
     *
     * 用途只有一个：守卫眼镜侧 abort 不得取消**手机本地**对话。
     * 真机故障链：眼镜离线 → 后台安装检测每 15s 走 `queryInstalledApps` →
     * `session.cleanup()` → `abortCurrentAi()` → bump 代际 + cancel 生成协程 ——
     * 手机本地 `run_shell` 的 `ProcessBuilder.start()` 当场抛 `InterruptedException`，
     * AI 还没来得及回复就被标 `interrupted`。
     *
     * 写入点：[sendAiTextViaLink] 入口按实际 `link` 落值（快/慢路都以最终派发为准）。
     * 代际 bump 时一并复位（旧轮残留值不能借给新轮）。
     */
    @Volatile
    private var activeGenFromGlasses: Boolean = false

    /**
     * 在飞的 Agent 回合数（>0 = 忙）—— [com.rokidlab.phone.ai.AgentInbox] 顺延排队的忙闲判据。
     *
     * 为什么不复用 `ChatStateHolder.generating`：那个标志由 ChatScreen 的 `sending`
     * 状态同步（主线程、UI 驱动），而排队决策发生在服务侧（无人值守任务在聊天页
     * 没渲染时也要能排）。计数在 `sendAiTextMessage` 的派发点 +1、收尾经
     * [com.rokidlab.phone.ai.TurnSettleGuard] -1（finally 归位 + 只认一次，
     * 见该类不变式）：那个入口从这个点起所有分支都会派发一次，且每条出口都过
     * onResult（见该方法注释）。
     */
    private val turnInFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 抢占新一代际号。写入可能来自 UI 主线程 / ASR 轮询线程 / 生成线程，
     * `++` 在 @Volatile 字段上不是原子操作（并发写会丢计数，导致旧任务判断失误），故同步递增。
     */
    @Synchronized
    private fun bumpAiGen(): Long {
        activeGenFromGlasses = false // 旧轮残留不得借给新轮；由 sendAiTextViaLink 入口按实际链路重落
        return ++aiGenSeq
    }

    /**
     * 当前 AI 代际（2026-10-17 审计修，拍照答题的 OCR 回退判据）。
     *
     * 回退前比对「本轮拿到的代际 == 当前代际」：不相等说明用户已发起更新的请求，
     * 此时重问会二次 bump 把那个请求挤掉（"我的消息既没回复也没报错"）。
     */
    fun currentAiGeneration(): Long = aiGenSeq

    /**
     * 是否有生成正在进行（2026-10-17 审计修，拍照答题入口互斥）。
     *
     * 两轮并发会共用同一个 `traceAnchorId`（过程卡互串、答案并进别人的气泡）。
     * 判据取 [activeGenJob] 的存活状态：null = 没有在跑的生成。
     */
    fun isAiBusy(): Boolean = activeGenJob?.second?.isActive == true

    /**
     * AI 主循环的**结构化并发域**（2026-10-02 协程化）。
     *
     * 改造前：生成走裸线程（`namedThread`），被打断的请求要等它**自己**在下一个检查点
     * 比对代际后才退出 —— 若模型阻塞在网络读上，最坏要等一个 readTimeout（120s）。
     * 改造后：生成跑在 [runInterruptible] 里，[abortCurrentAi]/新请求抢占时 cancel
     * 对应 Job ⇒ 取消**当场转化为线程中断** ⇒ OkHttp 的阻塞读立刻以 IO 异常退出，
     * "用户已打断、AI 还在偷偷跑工具烧 token"的窗口从分钟级缩到毫秒级。
     *
     * SupervisorJob：单次生成失败不拖垮域内其它任务（工具 worker、后台收尾）。
     * 线程池 = Dispatchers.IO（64 线程上限，远高于本服务的并发需求）。
     */
    internal val aiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ai-main-loop"))

    /**
     * 并行工具泳道的**专属线程**（2026-10-06 审计修）。
     *
     * ## 为什么不能复用池线程
     * 工具产出（眼镜拍到的图、子代理的用户原话）经 ThreadLocal 从"执行工具的线程"
     * 回传给主循环。这要求**写入与读取在同一根线程**上，而 `Dispatchers.IO` 的池线程
     * 是**跨任务复用**的：下一个任务可能在同一根线程上跑，于是
     * ① 读不到本任务的产出（图丢了，模型"什么都没看到"），
     * ② 更糟的是**残留泄漏**——上一次的产出被下一个任务取走，
     *    即**上一个用户的画面/原话被注入本次对话**。
     *
     * ⇒ 每条并行泳道给一根**自己的**线程，跑完即结束。`latch.countDown()` 在
     * [runToolWorker] 自己的 `finally` 里，与本方法无关，语义不变。
     *
     * 📌 不入 [aiScope]：代际取消不波及工具执行（工具必须跑完当前这一次调用），
     * 与改造前 `aiScope.launch` 的语义一致。线程是**守护**的短命线程
     * （审计修 2026-10-26：非守护时若工具内部无超时卡死，线程会永久泄漏），
     * `countDown` 兜底保证不会永久挂死。
     */
    internal fun launchDedicatedLane(name: String, block: () -> Unit) {
        val t = Thread({
            try {
                block()
            } catch (e: Throwable) {
                Log.e(TAG, "tool lane $name crashed", e)
            }
        }, name)
        // 审计修 2026-10-26：改守护线程。工具内部若无超时卡死，非守护线程会永久泄漏
        // 且阻止进程退出；countDown 兜底逻辑（runToolWorker 的 finally）不变。
        t.isDaemon = true
        t.start()
    }

    /**
     * 工具输出全文落盘（3b）：存 App 私有 `filesDir/tool_outputs/`，写前清理超量旧档。
     * 存档是「按需回读」的临时层不是永久记录：超量删最旧。任何失败只降级为
     * "没存上"（预览消息已带截断说明，不影响本轮）。
     * 3c：写盘/清理逻辑抽到 [com.rokidlab.phone.ai.ToolOutputArchive]，与子代理两侧出口共用。
     */
    internal fun archiveToolOutput(c: com.rokidlab.phone.ai.ToolOutputCheckpoint.Checkpointed) {
        runCatching {
            com.rokidlab.phone.ai.ToolOutputArchive.archive(
                com.rokidlab.phone.ai.ToolOutputArchive.dirFor(session.appContext.filesDir),
                c,
            )
        }.onFailure { Log.w(TAG, "archive tool output failed: ${it.message}") }
    }

    /** 当前代际对应的生成 Job（与 [aiGenSeq] 同生命周期；null = 没有在跑的生成） */
    @Volatile
    private var activeGenJob: Pair<Long, Job>? = null

    /**
     * 把一个代际的生成体跑进结构化并发：登记 Job、抢占时自动取消上一代际。
     *
     * ⚠️ 调用线程**不会被阻塞**（与 `namedThread(start=true)` 语义一致）——
     * 外层主流程稍后用返回的 Job 自行 join。
     */
    private fun launchAiGeneration(generation: Long, block: () -> Unit): Job {
        // 上一代际的 Job：能活着到这里的必然已过期（代际被本请求抢占），
        // 主动 cancel 把"等旧请求下一个检查点自弃"升级成"当场中断其网络读"
        activeGenJob?.let { (oldGen, oldJob) ->
            if (oldGen != generation) {
                oldJob.cancel()
                Log.i(TAG, "superseded gen=$oldGen job cancelled (new gen=$generation)")
                // ★ 2026-10-13 审计修（H1+M3）：被抢占的旧生成可能正**阻塞在确认/提问等待**上。
                //   cancel 会把协程取消翻译成线程中断（runInterruptible），但屏幕上的
                //   确认框/选项卡不会被撤掉 —— 用户面对一个点什么都没用的死弹窗，
                //   而对应的副作用工具还可能按"超时"语义被静默放行（H1）。
                //   aborted=true 让等待方立刻拿到"被中止"，闸门一律拒绝执行。
                com.rokidlab.phone.ai.PhoneToolConfirmChannel.abortAll(aborted = true)
                com.rokidlab.phone.ai.AskUserChannel.abortAll()
            }
        }
        val job = aiScope.launch {
            // 本层已在 Dispatchers.IO 上；runInterruptible 只负责"取消 → 线程中断"的翻译
            runInterruptible { block() }
        }
        activeGenJob = generation to job
        return job
    }

    /** 眼镜端唤醒词对话（语音 ASR）的 UI 回调：同步显示到乐奇聊天窗口 */
    @Volatile
    private var glassesAiTextCb: (String) -> Unit = {}
    @Volatile
    private var glassesAiReplyCb: (String) -> Unit = {}

    /**
     * 「过程」（思考 / 工具调用）的**全局**输出端，由 [setAgentTraceSink] 在 App 启动时注册一次。
     *
     * 为什么做成全局而不是像 [onTrace] 那样逐次调用传参：AI 入口有 **4 条**
     * （打字 / 眼镜语音 ASR / 拍照答题 / 定时自主任务），传参式设计必须每条入口都记得传，
     * 漏一条那条路就完全没有过程显示 —— **实测已因此漏掉眼镜语音**（用户反馈"眼镜上说，
     * 手机上没显示思考链路，但打字可以"）。全局汇聚点让 4 条入口天然全覆盖。
     *
     * 调用级 [onTrace] 依然可用（优先级更高），供测试/特殊链路显式覆盖。
     */
    @Volatile
    private var traceSink: ((com.rokidlab.phone.ai.AgentStep) -> Unit)? = null

    /**
     * 过程收尾（把残留的「进行中」步骤置终态），见 [setAgentTraceSink]。
     *
     * 两个参数：`failed` = 本轮是否失败/被打断；`includeStatus` = 是否连流程状态行
     * （"正在生成答案…"）一起结清。只有**用户主动叫停**（[abortCurrentAi]）传 true ——
     * 入口抢占必须传 false，否则会重演 2026-10-17 拍照答题的状态行误杀坑
     * （状态行刚建立就被"替上一轮收尾"打成 FAILED，见 ChatStateHolder.finishTraceOnMain）。
     */
    @Volatile
    private var traceFinishSink: ((Boolean, Boolean) -> Unit)? = null

    /**
     * 回声判定的「文本 + 时间戳」不可变对（审计修 2026-10-26）：
     * 原先文本与时间戳是分离的 @Volatile 字段，跨线程可读到「新文本 + 旧时间戳」
     * 的错配组合导致回声窗判定失真；合并为单字段后，更新处整体原子替换。
     */
    internal data class EchoMark(val text: String, val at: Long)

    /** 最近一次对话输入登记（任意来源：手机输入/眼镜推送/定时任务等）。
     *  供 [dispatchGlassesAsrText] 做跨入口同文回声判定（见该函数注释）。 */
    @Volatile
    private var lastChatInput: EchoMark? = null

    /** 跨入口同文回声抑制窗：实测眼镜推送经 RFCOMM 拥塞可迟到 3.5s+，取 8s 覆盖 */
    private val CHAT_INPUT_ECHO_MS = 8_000L

    /** 最近一次 AI 回复全文（环境音链路 TTS 回声判定用，见 [dispatchGlassesAsrText]） */
    @Volatile
    internal var lastAiReply: EchoMark? = null

    /** TTS 回声判定窗：回复播报可能持续数十秒，播报期间被远场麦拾到的都算回声 */
    private val AMBIENT_REPLY_ECHO_MS = 45_000L

    /**
     * 通过 CXR-L SDK 发送文字指令到眼镜端 AssistServer（Lab 接管官方 AI 的下行入口）。
     * 协议（反编译自 RokidSpriteAssistServer）：
     *   - topic = "Ai"
     *   - caps[0] = "ASR_Result"  (KEY_BLUETOOTH_AI_ASR_MESSAGE)
     *   - caps[1] = 文字内容 (String)
     * AssistServer 用 CXRServiceBridge.subscribe("Ai", ...) 全局订阅，
     * 理论上 RokidLab 在 CUSTOMAPP 会话内 sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, caps) 即可送达。
     */
    fun sendAiTextMessage(
        text: String,
        onResult: ((Boolean, String?) -> Unit)? = null,
        onReply: ((String) -> Unit)? = null,
        contextText: String? = null,
        interruptOfficialFirst: Boolean = false,
        skipTtsAudioFinished: Boolean = false,
        /** 是否在眼镜端重发用户问题（ASR_Result）：眼镜语音唤醒链路中官方已显示提问，避免重复显示 */
        showAsrResult: Boolean = true,
        /** 眼镜端是否已本地接管显示（KeyButtonService 在 ASR_End 后已本地打开会话并显示提问）：
         *  为 true 时下行只发 DeepSeek 回复（TTS_Result + tts_play），跳过 KeyDown/open/ASR_Result/ASR_End。
         *  ⚠️ 别给它补发 KeyDown/open：实测会让 Lab 回复「有声音没文字」（见 sendAiTextViaLink 步骤0 注释）。 */
        localTakeover: Boolean = false,
        /** 附加指令：注入 system 提示词控制回答方式（如「只显示答案」「给出解题步骤」） */
        instruction: String? = null,
        /** 是否记录到 Agent 会话记忆（多轮上下文）。拍照答题等一次性场景传 false */
        recordHistory: Boolean = true,
        /** AI 回复流式增量回调（每个 content delta），用于 UI 边生成边显示；眼镜 TTS 仍整段发送 */
        onDelta: ((String) -> Unit)? = null,
        /**
         * Agent **过程**回调：思考中 / 调用了哪个工具 / 结果如何。
         *
         * 与 [onDelta] 的区别：[onDelta] 只承载回复正文，工具调用轮 content 通常为空，
         * 所以「手机端聊天窗口只看到长时间空白」——本回调就是补上这条过程通道
         * （详见 [com.rokidlab.phone.ai.AgentStep] 的类注释）。
         * 回调可能在任意子线程触发，UI 侧自行切主线程。
         */
        onTrace: ((com.rokidlab.phone.ai.AgentStep) -> Unit)? = null,
        /**
         * **无人值守模式**：本轮只装配 [com.rokidlab.phone.ai.ToolRegistry.schemasUnattended]
         * （只读档 ∪ 本地媒体白名单），并禁用 AIUI 精简子集切换（那会引入 save_code_file 等写操作）。
         *
         * 用于**无人值守**场景（定时触发的自主任务）。无人监管时模型跑错一次
         * （半夜拨号/装机/改设置）代价远高于「少做一点」，因此物理上不给它副作用工具；
         * 例外只有白名单里的本机可撤销媒体工具（放歌），原因见
         * [com.rokidlab.phone.ai.ToolRegistry.UNATTENDED_MEDIA_ALLOWLIST]。
         */
        readOnlyTools: Boolean = false,
        /**
         * 多模态图像（base64，**不含** `data:` 前缀）。
         *
         * 非空时本轮 user 消息的 content 改成分片数组（text + image_url），
         * 供支持视觉的模型直接看图 —— 拍照问 AI 的「图像理解」路径用它绕开本地 OCR。
         */
        imageBase64: String? = null,
        /**
         * **本会话的附加提示词**（用户在会话设置里为该会话单独指定；null = 没设）。
         *
         * 加在参数表**末尾**是刻意的：既有调用点大量使用位置参数，插在中间会静默错位。
         * 语义是**追加**到全局人设之后（见 `OpenAiService.buildSystemMessage`），不是替换。
         */
        sessionPrompt: String? = null,
        /**
         * **代际回调**（2026-10-17 审计修，拍照答题专用）：抢占代际号分配后**立即同步**回调。
         *
         * 拍照答题的 OCR 回退需要知道"我是否还是最新请求"——回退前比对代际，
         * 已被用户更新的请求抢占就绝不重问（重问的二次 bump 会把那个请求挤掉，
         * 表现为"我的消息既没回复也没报错"）。同样放在参数表末尾，理由同上。
         */
        onGeneration: ((Long) -> Unit)? = null,
        /**
         * **忙时顺延**（2026-10-23，后台到达专用）：true = 当前有回合在飞时，本请求进
         * [com.rokidlab.phone.ai.AgentInbox] 排队，等当前回合落地后再跑，而不是
         * bump 代际抢场（撞场会打断用户正在进行的对话，见 `TimerScheduler.runAgentTask`
         * 的已知局限）。排队期间 onResult 收到 [com.rokidlab.phone.ai.AgentInbox.RESULT_DEFERRED]。
         *
         * ⚠️ 交互入口（聊天 / 眼镜语音 / 拍照）一律不传（默认 false = 改造前的
         * "最后消息赢"）：那些场景要的就是立刻抢场。目前只有 TimerScheduler 的
         * 自主任务传 true。同样放在参数表末尾，理由同上。
         */
        queueIfBusy: Boolean = false,
        /**
         * **本轮会话上下文**（4a-2）：headless 泳道注入的独立会话键与分组配置，
         * 语义见 [com.rokidlab.phone.ai.session.AgentTurnContext]。
         *
         * null = UI 泳道（默认）：内核读点照旧读全局单例 `ChatStateHolder`
         * （当前会话/当前分组），行为与改造前逐字一致。headless 泳道（4a-3）
         * 注入后，本轮的排队键/隔离键/分组收窄/提示词合并都按上下文解析，
         * 不再错挂到 UI 当前会话上。同样放在参数表末尾，理由同上。
         */
        turnContext: com.rokidlab.phone.ai.session.AgentTurnContext? = null,
        /**
         * **本轮渲染面端口**（4a-3 起透传）：语义见 [com.rokidlab.phone.ai.session.AgentTurnSurface]。
         * null = UI 泳道默认装配（写 `ChatStateHolder`，与改造前行为逐字一致）；
         * 真 headless 泳道传 [com.rokidlab.phone.ai.session.AgentTurnSurface.QUIET]
         * （不写无人看的全局 Compose 状态）。同样放在参数表末尾，理由同上。
         */
        surface: com.rokidlab.phone.ai.session.AgentTurnSurface? = null,
    ) {
        // 审计修 2026-10-26：入口主线程防护。本函数返回 Unit、结果全走回调派发，但快速路径会
        // 同步调 sendAiTextViaLink（内含 Thread.sleep 与生成 Job 阻塞 join），主线程调用必 ANR。
        // 现网调用方均在 IO 线程，此判据兜住未来误在主线程的调用：整体转投 IO 重入（回调语义不变）。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "sendAiTextMessage: called on main thread, redispatching on IO")
            session.appScope.launch(Dispatchers.IO) {
                sendAiTextMessage(
                    text = text, onResult = onResult, onReply = onReply,
                    contextText = contextText, interruptOfficialFirst = interruptOfficialFirst,
                    skipTtsAudioFinished = skipTtsAudioFinished, showAsrResult = showAsrResult,
                    localTakeover = localTakeover, instruction = instruction,
                    recordHistory = recordHistory, onDelta = onDelta, onTrace = onTrace,
                    readOnlyTools = readOnlyTools, imageBase64 = imageBase64,
                    sessionPrompt = sessionPrompt, onGeneration = onGeneration,
                    queueIfBusy = queueIfBusy, turnContext = turnContext,
                )
            }
            return
        }
        Log.i(TAG, "sendAiTextMessage(\"$text\") called. session.cxrlConnected=${session.cxrlConnected}, session.glassBtConnected=${session.glassBtConnected}, session.cxrLink=${session.cxrLink != null}, session.token=${session.token?.take(8) ?: "null"}, readOnlyTools=$readOnlyTools")
        // 登记本次对话输入（任意来源），供 dispatchGlassesAsrText 做跨入口同文回声判定
        // 审计修 2026-10-26：文本+时间戳合并为不可变对，整体原子替换
        lastChatInput = EchoMark(text, System.currentTimeMillis())

        // ★ 分组人设（2026-10-19）：当前会话所属分组的提示词 + 会话自己的附加提示词，
        //   在入口**统一合并**（分组在前、会话在后，两段都走轮变尾消息的追加通道）。
        //   在入口合并而不是让每条调用链各自传 —— 与 trace 全局汇聚点同一理由：
        //   打字 / 眼镜语音 / 定时任务都汇进 sendAiTextMessage，合并点只有这里一处，
        //   新入口照常传 sessionPrompt 就自动带上分组人设，不会漏。
        //   ★ 4a-2：headless 轮（注入了 turnContext）没有「当前 UI 会话」可言，
        //   分组人设从上下文取（combinePrompts 纯函数，UI 泳道经 ChatStateHolder 委托同源）。
        val effectiveSessionPrompt =
            if (turnContext != null) {
                com.rokidlab.phone.ai.session.AgentTurnContext.combinePrompts(
                    turnContext.groupPrompt, sessionPrompt,
                )
            } else {
                com.rokidlab.phone.store.ChatStateHolder.combineGroupPrompt(sessionPrompt)
            }

        // ★ 忙时顺延（2026-10-23）：后台到达（自主任务）不在用户聊得正好时抢场。
        //   ⚠️ 必须放在 bumpAiGen **之前** —— bump 代际就是抢占本身，排了也白排。
        if (queueIfBusy && turnInFlight.get() > 0) {
            // ★ 4a-2：排队键按本轮上下文解析（headless 轮用注入的 sessionId，
            //   不读全局单例 —— 否则会与 UI 会话的队列串）
            val sid = turnSid(turnContext)
            var deferrals = 0
            // 排水后重入仍可能又撞上在飞回合（用户在"排水→启动"的窗口里开了新话题）：
            // 预算内重新排，预算尽照旧抢场（改造前行为），绝不无限乒乓。
            fun tryQueue(): Boolean {
                deferrals++
                return com.rokidlab.phone.ai.AgentInbox.enqueueTurn(sid, deferrals) {
                    if (turnInFlight.get() > 0 && tryQueue()) return@enqueueTurn
                    sendAiTextMessage(
                        text, onResult, onReply, contextText, interruptOfficialFirst,
                        skipTtsAudioFinished, showAsrResult, localTakeover, instruction,
                        recordHistory, onDelta, onTrace, readOnlyTools, imageBase64,
                        sessionPrompt, onGeneration, queueIfBusy = false,
                        turnContext = turnContext,
                    )
                }
            }
            if (tryQueue()) {
                Log.i(TAG, "sendAiTextMessage: busy -> deferred to inbox (session=$sid)")
                onResult?.invoke(true, com.rokidlab.phone.ai.AgentInbox.RESULT_DEFERRED)
                return
            }
            Log.w(TAG, "sendAiTextMessage: deferral budget exhausted -> preempt as before")
        }

        // 抢占新一代际：让正在执行/排队的旧 Agent 任务让路（用户打断）
        val myGen = bumpAiGen()
        // 新回合开始：若有等待中的计划批准确认，中性撤销（否则 CONFIRM 显示闸门会压住本轮过程帧）
        com.rokidlab.phone.ai.PlanModeGlassesBridge.onNewTurnStarting()
        // 同步回传代际（拍照答题据此判断"回退 OCR 前我是否还是最新请求"）
        onGeneration?.invoke(myGen)

        // 上一轮已在本行被抢占：它的过程步骤不会再有终态事件，这里替它收尾
        // （否则那条被打断的思考/工具会永远以「进行中」转圈挂在聊天窗口里）
        // includeStatus=false：本行是"替上一轮收尾"，不能碰可能刚由拍照答题建立的
        // 新状态行（见 traceFinishSink 字段注释）。
        traceFinishSink?.invoke(true, false)

        // 过程输出端：调用级参数优先，未传则走 App 级全局汇聚点（见 [setAgentTraceSink]）。
        // 眼镜语音 / 拍照答题 / 定时任务都不传 onTrace —— 全局汇聚点就是它们的通路。
        //
        // ★ 2026-12-04 代际门控（对齐 Codex turn/steer 的 expectedTurnId）：
        //   过程汇聚点是 App 级单例，而已起跑的工具跑在独立守护线程上（"代际取消不波及
        //   已起跑的工具"），它们在本轮被抢占/叫停后仍会往外推步骤。ChatStateHolder 的
        //   `upsertTrace` 只认锚点不认轮次，且会复用末尾那条 content 为空的过程卡并
        //   重新锚定 —— 同 key 后发覆盖把 abort 刚标成 FAILED 的工具行改回 RUNNING，
        //   用户看到"点了停止，过程还在转"。
        //   ⇒ 每条步骤在出口处校验代际：旧轮的迟到步骤一律丢弃；FRAMEWORK 放行
        //   （"任务已中断，进度已保存"是给当前用户看的终态说明，不是旧轮的进行中步骤）。
        val rawTrace = onTrace ?: traceSink
        val trace: ((com.rokidlab.phone.ai.AgentStep) -> Unit)? = rawTrace?.let { sink ->
            { step ->
                if (myGen != aiGenSeq &&
                    step.kind != com.rokidlab.phone.ai.AgentStep.Kind.FRAMEWORK
                ) {
                    Log.i(
                        TAG,
                        "drop stale trace step (gen=$myGen, latest=$aiGenSeq, " +
                            "key=${step.key}, state=${step.state})",
                    )
                } else {
                    sink(step)
                }
            }
        }

        // 本回合的起始时刻（长任务完成通知的耗时起点，2026-11-22）：必须在派发前取，
        // settledResult 闭包按值捕获 —— 慢速路径的建链等待也算进任务耗时（用户视角
        // "我发出去到它跑完"就是这段）。
        val roundStartMs = System.currentTimeMillis()

        // 结果回调统一包一层：请求一结束（不论成功失败）就把残留的「进行中」步骤置终态。
        // 放在这个入口包，比要求每条入口自己记得收尾更可靠；幂等，重复调用无副作用。
        // ★ 2026-10-23 审计补：收尾改走 [com.rokidlab.phone.ai.TurnSettleGuard] ——
        //   onResult 是**调用方代码**（UI 回调 / TimerScheduler latch），改造前它若抛一次
        //   异常，下面的 decrementAndGet 就永不执行 ⇒ 忙闲计数泄漏 ⇒ inbox 相位永停
        //   RUNNING ⇒ 之后所有后台到达排队后**永不排水**（inbox 被单次回调异常永久楔死，
        //   且现场无日志）。guard 的不变式：收尾只认一次 / finally 归位 / body 先于排水，
        //   逐条钉在 TurnSettleGuardTest。
        val settleGuard = com.rokidlab.phone.ai.TurnSettleGuard(turnInFlight) {
            // 最后一个在飞回合落地后才从 inbox 排水 —— 正在生成的回合不抢；
            // 派发在 drainInbox 内已切 IO（settledResult 可能在主线程同步回调）。
            com.rokidlab.phone.ai.AgentInbox.onTurnSettled()
            // ★ 插话兜底（2026-11-22）：快路轮 / 最终回复段没有 round loop，STEP 泳道
            //   的插话残留在这里提升为 TURN，随后 drainInbox 自动执行落盘动作
            //   （round 顶部的正常消费点见 sendAiTextViaLink 主循环）。
            //   ★ 4a-2：提升/排水的会话键按本轮上下文解析（null = UI 泳道，drainInbox
            //   内部照旧读全局单例 —— 排水语义是"排当前会话的队"，保持原样）。
            val promoted = com.rokidlab.phone.ai.AgentInbox.promoteOrphanSteer(
                turnSid(turnContext),
            )
            if (promoted > 0) {
                Log.i(TAG, "settle: promoted $promoted orphan interjection(s) to turn lane")
            }
            drainInbox(sid = turnContext?.sessionId)
        }
        val settledResult: (Boolean, String?) -> Unit = { success, err ->
            settleGuard.settle {
                traceFinishSink?.invoke(!success, false)
                onResult?.invoke(success, err)
                // 长任务完成通知（2026-11-22 DSH 借鉴项）：回合落地时判定"耗时 ≥ 60s
                // 且 App 在后台且成功"，命中则补系统通知 + 眼镜端一行摘要（见 notifyLongTaskDone）
                notifyLongTaskDone(success, System.currentTimeMillis() - roundStartMs)
            }
        }
        // 派发兜底：increment 之后、onResult 之前的**同步**异常（快速路径内部抛错 /
        // 连接 API 同步抛错）同样会让计数永不归零。补一次 settle 再原样上抛 ——
        // onResult 语义不变（调用方照旧收到失败），计数不留泄漏。
        fun dispatchOrSettle(what: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Throwable) {
                Log.w(
                    TAG,
                    "sendAiTextMessage: $what threw, settling turn to keep inbox counter consistent: ${e.message}",
                )
                settledResult(false, "$what error: ${e.message}")
                throw e
            }
        }

        // ★ 本机模式（设置页「乐奇聊天 → 工具 → 本机模式」）：用户明确要求不依赖眼镜时，
        //   直接把 link 置空交给 sendAiTextViaLink —— 那里会跳过全部眼镜下行并摘掉眼镜类工具。
        //   放在最前面是刻意的：**不再尝试连接眼镜**，所以没连眼镜时不会白等 15s 连接超时。
        // 忙闲计数 +1：从这个点起所有分支（本机 / 快速 / 慢速的三个出口）都会派发一次，
        // 收尾经 TurnSettleGuard -1（finally 归位；同步派发异常也有 dispatchOrSettle 兜底）。
        turnInFlight.incrementAndGet()
        com.rokidlab.phone.ai.AgentInbox.onTurnStart()
        val phoneOnly = (session.appContext as? com.rokidlab.phone.app.LabApplication)
            ?.chatLocalOnlyEnabled == true
        if (phoneOnly) {
            Log.i(TAG, "sendAiTextMessage: local-only mode (no glasses), skip link/prerequisites")
            session.onBusyChanged(true)
            session.appScope.launch(Dispatchers.IO) {
                sendAiTextViaLink(null, text, settledResult, onReply, contextText, interruptOfficialFirst, skipTtsAudioFinished, showAsrResult, localTakeover, instruction, recordHistory, onDelta, myGen, readOnlyTools, trace, imageBase64, effectiveSessionPrompt, turnContext = turnContext, surface = surface)
            }
            return
        }

        // 快速路径: 如果 CXR 已连接且 link 可用，直接发送（跳过前置检查 + 重新 connect）
        val link = session.cxrLink
        if (session.glassesReady && link != null) {
            Log.i(TAG, "sendAiTextMessage: using existing CXRLink (fast path)")
            dispatchOrSettle("fast path") {
                sendAiTextViaLink(link, text, settledResult, onReply, contextText, interruptOfficialFirst, skipTtsAudioFinished, showAsrResult, localTakeover, instruction, recordHistory, onDelta, myGen, readOnlyTools, trace, imageBase64, effectiveSessionPrompt, turnContext = turnContext, surface = surface)
            }
            return
        }

        // 慢速路径: 需要先建立连接
        Log.i(TAG, "sendAiTextMessage: no active link, falling back to connectAndRun path")
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            // 前置条件不满足（宿主 App 没装/版本太低/未授权）**同样退本机模式**，而不是报错退出：
            // 用户的诉求就是「没有眼镜也能用聊天」，此时唯一正确的行为是继续把问题交给模型。
            Log.w(TAG, "sendAiTextMessage: missing glasses prerequisites -> fall back to local-only")
            session.onBusyChanged(true)
            session.appScope.launch(Dispatchers.IO) {
                sendAiTextViaLink(null, text, settledResult, onReply, contextText, interruptOfficialFirst, skipTtsAudioFinished, showAsrResult, localTakeover, instruction, recordHistory, onDelta, myGen, readOnlyTools, trace, imageBase64, effectiveSessionPrompt, turnContext = turnContext, surface = surface)
            }
            return
        }
        val authToken = session.token.orEmpty()

        session.onBusyChanged(true)
        dispatchOrSettle("connect") {
            session.connection.connectAndRunCustomAppOperation(
                authToken = authToken,
                targetHostApp = targetHostApp,
                operation = CxrAppOperation(
                    packageName = "com.rokidlab.rokidlink",
                    timeoutMillis = 15_000,
                    timeoutMessage = "AI text send timeout",
                    bindMessage = "Sending AI text: $text",
                    configureFailureMessage = "Configure CXR-L CUSTOMAPP session failed",
                    bindFailureMessage = "Bind host service failed",
                    showConnectionStatus = false,
                    // onReady 后启动的是本地模型生成（多轮工具循环可达几十秒），与眼镜 SDK
                    // 回调无关——连接操作本身已完成，撤掉 15s 超时定时器，避免生成中途被
                    // onFailure → cleanup → abortCurrentAi 误杀（2026-12-01 真机复现）。
                    completeOnReady = true,
                    onReady = { l ->
                        // onReady 由连接回调（maybeRunPendingOperation）在主线程触发；
                        // sendAiTextViaLink 内含多次 Thread.sleep + 生成 Job 的阻塞 join（最长可阻塞 30s），
                        // 必须切后台线程执行，否则慢速路径阻塞主线程导致 ANR/闪退。
                        // session.onStatus/session.onBusyChanged 已线程安全，onReply 由调用方切主线程，onResult 内部 runOnUiThread。
                        session.appScope.launch(Dispatchers.IO) {
                            sendAiTextViaLink(l, text, settledResult, onReply, contextText, interruptOfficialFirst, skipTtsAudioFinished, showAsrResult, localTakeover, instruction, recordHistory, onDelta, myGen, readOnlyTools, trace, imageBase64, effectiveSessionPrompt, turnContext = turnContext, surface = surface)
                        }
                    },
                    onFailure = {
                        // 连接失败不再直接报错 —— 退到本机模式照样把问题回答给用户。
                        // 旧行为是 settledResult(false, "connection failed")，用户侧表现为
                        // 「眼镜不在/连不上 → 聊天完全不能用」，而模型其实完全有能力离线回答。
                        Log.w(TAG, "sendAiTextMessage: glasses connect failed -> fall back to local-only")
                        session.cleanup()
                        session.appScope.launch(Dispatchers.IO) {
                            sendAiTextViaLink(null, text, settledResult, onReply, contextText, interruptOfficialFirst, skipTtsAudioFinished, showAsrResult, localTakeover, instruction, recordHistory, onDelta, myGen, readOnlyTools, trace, imageBase64, effectiveSessionPrompt, turnContext = turnContext, surface = surface)
                        }
                    },
                ),
            )
        }
    }

    /**
     * 从 [com.rokidlab.phone.ai.AgentInbox] 排水一个排队的后台到达（忙闲计数归零时调用）。
     *
     * 过期会话的条目由 inbox 构造性丢弃；丢弃数 >0 时**必须记日志** —— 排队项消失
     * 不能无声（那是"到点的提醒莫名其妙没响"的形态）。排水经 appScope 异步派发：
     * settledResult 可能在主线程同步回调（快速路径），直接重入 sendAiTextMessage
     * 会把下一回合跑在主线程上（慢速路径的 onReady 注释里已有同一判据）。
     */
    // ===== 4a-2：本轮会话上下文解析（null = UI 泳道回退全局单例，行为逐字不变）=====
    //
    // 内核对 `ChatStateHolder` 的「本轮归属」读点（当前会话键 / 当前分组收窄 /
    // 分组人设合并）一律经这三个助手解析：headless 轮（注入了 AgentTurnContext）
    // 按上下文取，UI 泳道照旧读全局单例。助手本身无状态 —— 逐读点调用，
    // 不做"入口快照"，保持与改造前「每处实时读」完全一致的时序语义。

    /** 本轮的会话键（inbox 排队 / 插话提升 / 重复调用检测隔离等） */
    internal fun turnSid(ctx: com.rokidlab.phone.ai.session.AgentTurnContext?): String =
        ctx?.sessionId ?: com.rokidlab.phone.store.ChatStateHolder.currentSessionId

    /** 本轮分组的工具收窄范围（装配侧与执行侧同源） */
    internal fun turnGroupToolScope(
        ctx: com.rokidlab.phone.ai.session.AgentTurnContext?,
    ): com.rokidlab.phone.ai.GroupToolScope? =
        ctx?.groupToolScope ?: com.rokidlab.phone.store.ChatStateHolder.currentGroupToolScope()

    /** 本轮分组排除的技能名集合 */
    internal fun turnGroupDisabledSkills(
        ctx: com.rokidlab.phone.ai.session.AgentTurnContext?,
    ): Set<String> =
        ctx?.groupDisabledSkills
            ?: com.rokidlab.phone.store.ChatStateHolder.currentGroupDisabledSkills()

    /**
     * 本轮是否处于计划模式（只读期，2026-12-16 v12）：装配侧（工具面/提示词段）与
     * 执行侧（`PlanModeGuard`）共用这一位。headless 轮按上下文显式值（默认 false），
     * UI 泳道（null 上下文）回退当前会话的 `planMode`。
     */
    internal fun turnPlanMode(ctx: com.rokidlab.phone.ai.session.AgentTurnContext?): Boolean =
        ctx?.planMode ?: com.rokidlab.phone.store.ChatStateHolder.currentSessionPlanMode()

    private fun drainInbox(sid: String? = null) {
        // ★ 4a-2：sid 缺省 = UI 泳道照旧读全局单例（排水的是"当前会话"的队）；
        //   headless 轮收尾时显式传本轮上下文的 sessionId（它排的队就是这个键）
        val target = sid ?: com.rokidlab.phone.store.ChatStateHolder.currentSessionId
        val (run, droppedStale) = com.rokidlab.phone.ai.AgentInbox.drainTurn(target)
        if (droppedStale > 0) {
            Log.w(TAG, "drainInbox: dropped $droppedStale stale queued item(s) (session switched away)")
        }
        if (run == null) return
        Log.i(TAG, "drainInbox: dispatching deferred turn (session=$target)")
        session.appScope.launch(Dispatchers.IO) { run() }
    }

    /**
     * 用户**插话**（2026-11-22 设计评审定稿）：生成期间到达、但用户明确选择「不打断」的
     * 补充输入。忙时弹窗的第三项 —— 与「排队」（等本轮结束当新请求跑）和
     * 「停止并发送」（抢场打断）并列的第三种处置。
     *
     * ## 链路（只做登记，落盘延迟到消费点）
     *
     *  1. 登记回声标记（与 [sendAiTextMessage] 同口径）—— 插话若来自手机输入，
     *     眼镜 ASR 迟到同文会被 [dispatchGlassesAsrText] 判回声丢弃；
     *  2. `AgentInbox.enqueueStep`：STEP 泳道（弹窗只在生成中出现 ⇒ phase 是 RUNNING），
     *     消费点有两个 —— 主循环 round 顶部 `takeStepSteering`（轮边界逐条落盘，评审决策①）
     *     与回合落地兜底 `promoteOrphanSteer`（快路/最终回复段无 round loop 的孤儿提升）；
     *  3. 消费点执行落盘动作（[com.rokidlab.phone.ai.SteerInjector.persist]）：
     *     beginTurn(INTERJECT) + userMessage，下一轮 `buildMessages()` 自动带上。
     *
     * ## 两条硬边界
     *
     *  - **绝不 bump 代际**：插话的产品语义就是不打断；bump 即抢占，排了也白排。
     *    在飞回合的 `isSuperseded` 检查看到的一直是原代际号。
     *  - **不碰 turnInFlight**：插话不是回合，忙闲计数与 inbox 相位都不动 ——
     *    审批等待中轮边界不动 ⇒ 插话排队等，语义正确。
     */
    fun interject(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        lastChatInput = EchoMark(body, System.currentTimeMillis())
        val sid = com.rokidlab.phone.store.ChatStateHolder.currentSessionId
        com.rokidlab.phone.ai.AgentInbox.enqueueStep(sid) {
            val turn = com.rokidlab.phone.ai.SteerInjector.persist(
                startTurn = { com.rokidlab.phone.ai.AgentSessionManager.beginTurn(com.rokidlab.phone.ai.session.MessageSource.INTERJECT) },
                text = body,
                enabled = com.rokidlab.phone.ai.AgentSessionManager.isEnabled(session.appContext),
                onTrace = traceSink,
            )
            if (turn == null) {
                Log.w(TAG, "interject: not persisted (memory off or session unbound, session=$sid)")
            } else {
                Log.i(TAG, "interject: persisted turn=$turn (session=$sid)")
            }
        }
        Log.i(TAG, "interject: registered step steering (session=$sid, len=${body.length})")
    }

    /**
     * 处理眼镜端上行的语音识别文字（唤醒词 + 语音场景）。
     *
     * 链路：眼镜端唤醒词触发官方 ASR → RokidLink 拦截 ASR_End 文字入队
     *  → RokidLab 定时轮询拉取 → 本方法收到文字
     *  → 用 Lab 配置的模型生成回复 → sendAiTextMessage 走完整链路
     *    （KeyDown_Client → open → ASR_End → TTS_Result → tts_play，不重发 ASR_Result）
     *    在眼镜端显示 Lab 回复并播报。
     * 同时通过 glassesAi 回调把提问与回复同步显示到乐奇聊天窗口。
     */
    /** ASR 文字分发核心（去重由 AsrBridgeCoordinator.onAsrText 负责，此处只做对话链路） */
    internal fun dispatchGlassesAsrText(text: String, fromAmbient: Boolean = false) {
        // 跨入口同文回声抑制：眼镜 ASR 推送可能被 RFCOMM 下行拥塞缓冲数秒后迟到，
        // 而同一句已由手机端输入（或其他入口）先行处理完 —— 协调器的 lastAsrText
        // 看不到不经它入队的输入（2026-09-21 实测两连案例），判定必须在会话层做：
        // 「这句与最近一次对话输入相同，且间隔很短」⇒ 视为同一次语音的迟到回声，丢弃。
        val now = System.currentTimeMillis()
        val recent = lastChatInput
        if (recent != null && text == recent.text && now - recent.at < CHAT_INPUT_ECHO_MS) {
            Log.i(TAG, "dispatchGlassesAsrText: same text as chat input ${now - recent.at}ms ago, skip as echo")
            return
        }
        // 计划模式语音指令（2026-12-17 眼镜完整联动）：精确短语拦截，不进对话链路。
        // ⚠️ ASR 常带语气词/标点（真机原话「嗯，开启计划模式。」），旧实现只 trim 尾部标点，
        // 整句等值匹配必然落空、反而被发给 AI；统一走 normalizeGlassesVoiceCommand。
        val t = normalizeGlassesVoiceCommand(text)
        if (t != text.trim()) Log.i(TAG, "plan voice command normalized: \"$text\" -> \"$t\"")
        if (t == "开启计划模式" || t == "进入计划模式") {
            com.rokidlab.phone.store.ChatStateHolder.setSessionPlanMode(com.rokidlab.phone.store.ChatStateHolder.currentSessionId, true)
            // 文字帧 + 终态播报成对发（见 replyOnGlasses）：眼镜显示正文、播完自动重开拾音
            com.rokidlab.phone.ai.PlanModeGlassesBridge.replyOnGlasses(
                session, "已进入计划模式，直接说出你的任务，我只做只读调研并给出计划",
            )
            return
        }
        if (t == "退出计划模式") {
            if (com.rokidlab.phone.store.ChatStateHolder.currentSessionPlanMode()) {
                com.rokidlab.phone.store.ChatStateHolder.setSessionPlanMode(com.rokidlab.phone.store.ChatStateHolder.currentSessionId, false)
                com.rokidlab.phone.ai.PlanModeGlassesBridge.replyOnGlasses(session, "已退出计划模式")
            } else {
                com.rokidlab.phone.ai.PlanModeGlassesBridge.replyOnGlasses(session, "当前不在计划模式")
            }
            return
        }
        if (t == "批准执行" || t == "执行计划") {
            if (!com.rokidlab.phone.store.ChatStateHolder.currentSessionPlanMode()) {
                com.rokidlab.phone.ai.PlanModeGlassesBridge.replyOnGlasses(session, "当前不在计划模式")
                return
            }
            // 过程卡上的待批准确认（点头/按键）走同一结果分支；未在等待时直接批准
            com.rokidlab.phone.ai.PlanModeGlassesBridge.onVoiceApprove(session)
            return
        }
        if (t == "放弃计划" || t == "放弃执行") {
            if (!com.rokidlab.phone.store.ChatStateHolder.currentSessionPlanMode()) {
                com.rokidlab.phone.ai.PlanModeGlassesBridge.replyOnGlasses(session, "当前不在计划模式")
                return
            }
            com.rokidlab.phone.ai.PlanModeGlassesBridge.onVoiceDiscard(session)
            return
        }
        // 环境音链路 TTS 回声防护（防自激）：AI 回复经眼镜扬声器播报时会被远场麦重新拾到，
        // 若不丢弃会形成「AI 听到自己的回答 → 再回答」死循环。判定：本句在回复播报窗内到达
        // 且内容与最近回复重合（ASR 可能只听到回复中一段，故做互相包含判定）。
        // 内容不重合（对方复述/引用回复之外的独立发言）不受影响，正常进对话。
        if (fromAmbient) {
            val lastReply = lastAiReply
            if (lastReply != null && now - lastReply.at < AMBIENT_REPLY_ECHO_MS && isReplyEcho(text, lastReply.text)) {
                Log.i(TAG, "dispatchGlassesAsrText: ambient text matches recent AI reply, skip as TTS echo")
                return
            }
        }
        // 决策期自由文本作答（2026-12-17）：有 ask_user/选择题挂起时，说出的话回填原题
        // （复用 Answer.freeText），不新开对话轮 —— 否则会双题并发、原题一直挂着。
        // 优先级：计划语音指令 > 环境音回声防护 > 本项 > 普通对话。
        if (com.rokidlab.phone.ai.AskUserChannel.hasPendingForVoice()) {
            val answered = com.rokidlab.phone.ai.AskUserChannel.answerFreeText(text)
            if (answered) {
                Log.i(TAG, "dispatchGlassesAsrText: routed to pending decision as freeText")
                session.sendTtsToGlass("已记下你的回答，继续处理")
                return
            }
        }
        // 标记「本条 ASR 处理中」，供 AsrBridgeCoordinator 判定后续相同文字是否丢弃。
        // sendAiTextMessage 是异步回调式：onResult 在 AI 下行结束（成功/失败）时回调，
        // 此处据此复位 handling；AsrBridgeCoordinator 内还有 90s 超时兜底，防异常路径标志卡死。
        session.asrBridge.markAsrHandling(true)
        // 环境音链路：AI 回合开始 —— 先真闭麦（远场字幕链路 stop）再分发，回答期间不拾音；
        // 眼镜端播完标记（MARKER_AMBIENT_TTS_DONE）到达后自动重开麦进入下一轮，
        // 标记丢失由 150s 兜底强制恢复（AmbientListenCoordinator.onAiRoundStart）。
        if (fromAmbient) session.ambientListen.onAiRoundStart()
        try {
            Log.i(TAG, "dispatchGlassesAsrText: $text")
            // 用户提问同步到聊天窗口（轮询在 IO 线程，需切回主线程更新 Compose 状态）
            session.safeRunOnUiThread { glassesAiTextCb(text) }
            sendAiTextMessage(
                text,
                onResult = { success, err ->
                    Log.i(TAG, "handleGlassesAiAsrText sendAiTextMessage: success=$success err=$err")
                    session.asrBridge.markAsrHandling(false)
                    // 失败/被抢占路径没有播报、也就没有播完标记，立即恢复远场接收
                    if (fromAmbient && !success) session.ambientListen.onAiRoundDone()
                },
                onReply = { reply ->
                    Log.i(TAG, "handleGlassesAiAsrText reply: ${reply.take(40)}")
                    // Lab 回复同步到聊天窗口（onReply 在子线程回调，需切回主线程）
                    session.safeRunOnUiThread { glassesAiReplyCb(reply) }
                },
                // 近场语音（唤醒词）：眼镜端 KeyButtonService 已在 ASR_End 后本地打开会话并显示提问，
                // 下行只发 Lab 回复，不再重发 KeyDown/open/ASR_Result/ASR_End。
                // ⚠️ 近场这条不要改成 localTakeover=false：实测会「有声音没文字」（已回滚）。
                // 环境音（fromAmbient）：眼镜端**从未**显示过提问（远场 ASR 走官方字幕频道，
                // 不经过 KeyButtonService 的本地接管），若沿用上面这组参数，眼镜端全程无字。
                // 故环境音改走与「文字输入」完全相同的下行（见 sendAiTextViaLink 步骤 0/1/2）：
                // KeyDown_Client → 等场景就绪 → ASR_Result → ASR_End，由官方 AI 界面显示对方的话。
                // interruptOfficialFirst 必须为 false —— 该分支会下发入站 `Exit`，把官方置为
                // 「已退出」态，之后 TTS_Result 只出声不上屏（2026-09-17 实测，见步骤-1 注释）。
                interruptOfficialFirst = !fromAmbient,
                skipTtsAudioFinished = true,
                showAsrResult = fromAmbient,
                localTakeover = !fromAmbient,
                // ★ 会话提示词（2026-12-10 漏传修）：眼镜语音入口与手机打字是同一个会话，
                // 用户为该会话设置的附加规则（如"霸王龙是乐奇员工"）必须生效，不能只在打字时有效。
                sessionPrompt = com.rokidlab.phone.store.ChatStateHolder.currentSessionPrompt(),
            )
        } catch (e: Exception) {
            Log.e(TAG, "handleGlassesAiAsrText error", e)
            session.asrBridge.markAsrHandling(false)
            // 抛错路径不会走到 sendAiTextMessage 的结果包装，这里单独兜底「过程」收尾
            traceFinishSink?.invoke(true, false)
        }
    }

    /**
     * 环境音 TTS 回声判定：ambient 句内容与最近 AI 回复是否重合。
     * 启发式：去掉标点空白后，ambient 句是回复的子串（听到了播报中一段），
     * 或包含回复开头片段（从播报起始拾到）。短句（<6 字）不判定，防误杀真实短提问。
     */
    private fun isReplyEcho(text: String, reply: String): Boolean {
        fun norm(s: String) = s.replace(Regex("[\\s，。？！、,.?!；;：:\"'“”‘’…—]"), "")
        val a = norm(text)
        val b = norm(reply)
        if (a.length < 6 || b.length < 6) return false
        return b.contains(a) || a.contains(b.take(12))
    }

    /**
     * 发送过程中校验 CXRLink 是否仍然有效（未被 session.cleanup 断开/替换）。
     * 无效时复位状态并回调失败，返回 false 供调用方中止发送，
     * 避免用已断开的 link 调 sendCustomCmd 导致 SDK native 崩溃。
     */
    internal fun abortAiSendIfLinkInvalid(
        link: CXRLink,
        onResult: ((Boolean, String?) -> Unit)?,
        /** 非空时经 onStatus 给用户一句人话说明（2026-10-17 补：回复已落手机、眼镜静默的原因） */
        linkLostNote: String? = null,
    ): Boolean {
        if (session.cxrLink === link && session.cxrlReady) return true
        Log.w(TAG, "sendAiTextViaLink: link stale/closed, abort send")
        session.mainHandler.post {
            if (!linkLostNote.isNullOrBlank()) session.onStatus(linkLostNote)
            session.connection.completeActiveOperation()
            session.onBusyChanged(false)
            onResult?.invoke(false, "link disconnected")
        }
        return false
    }

    /**
     * 工具执行期间向眼镜推送进度提示（如「正在查询眼镜电量…」）。
     * 仅更新 AI 会话显示文字，不触发语音播报；最终回复的 TTS_Result 会覆盖该文字。
     * 按条加锁（session.aiCmdLock）与下行主链路串行；失败静默——进度提示是增强体验，不能影响主流程。
     *
     * ⚠️ 2026-09-26 真机实测：官方气泡把带来源标记的 Lab 帧**追加进同一块文本缓冲**，
     * 帧边界不产生换行（过程行会连成一片）——换行必须由文本自身携带。每条帧尾补 `\n\n`
     * （双换行：若缓冲按 markdown 渲染，单个 `\n` 会被折叠成空格，双换行才是段落分隔）。
     * [session.onStatus] 是手机端状态行，不吃换行，保持原文。
     */
    internal fun sendGlassesProgress(link: CXRLink, text: String) {
        if (session.cxrLink !== link || !session.cxrlReady) return
        runCatching {
            synchronized(session.aiCmdLock) {
                val caps = Caps()
                caps.write("TTS_Result")
                caps.write(text + "\n\n")
                // 进度帧同样是 Lab 的回复正文，必须带来源标记，否则会被眼镜端当作官方回声丢弃
                caps.write(LinkProtocol.AI_REPLY_MARK)
                link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, caps)
            }
        }
        session.onStatus(text)
    }

    /**
     * 旧单行进度帧的**门禁发送**（v4.7，AI 过程发出点的唯一入口）。
     *
     * 眼镜端带 [LinkProtocol.Cap.PROCESS_TIMELINE] 时，过程已由
     * [com.rokidlab.phone.glasses.GlassesProcessBridge] 走结构化时间线帧
     * （与手机过程面板同一个 trace sink 转发，数据面同源）⇒ 本单行帧**停发**，
     * 否则同一事件在眼镜端显示两遍（时间线一张卡 + 官方对话正文里混一行）。
     *
     * ⚠️ 2026-10-14 用户实拍反馈「√ 获取位置」仍混在对话正文里，根因是当时只堵了
     * runToolWorker 一处，其余出口（计划续做 / 代码落盘 / 通用完成 / 预算追加续做）
     * 全部漏发。**新增 AI 过程发出点必须走本函数，禁止直接调 [sendGlassesProgress]。**
     * （`MotionRuleEngine.notifyGlass` 的头势规则反馈不是过程，仍直走原函数。）
     *
     * 门禁取「!= true」而非「== false」：冷启头几秒握手未完成（null）时旧路径兜底，
     * 握手完成后自然切换。旧眼镜端（无该 Cap 位）行为零变化。
     */
    internal fun sendGlassesProcessLine(link: CXRLink, text: String) {
        if (GlassesHandshake.supports(LinkProtocol.Cap.PROCESS_TIMELINE) != true) {
            sendGlassesProgress(link, text)
        }
    }

    /**
     * 长任务完成通知（2026-11-22 DSH 借鉴项，判定口径见 [LongTaskNotifier]）。
     *
     * 触发点：回合落地（settledResult）。命中条件 = 耗时 ≥ 60s 且 App 在后台且成功。
     * 两个出口，都允许失败静默 —— 通知是增强体验，不能影响主流程收尾：
     *  1. **系统通知**：独立渠道 `agent_done`（高频重要度），点击拉起 MainActivity
     *     （FLAG_UPDATE_CURRENT + IMMUTABLE，同 PermissionBridge 先例）。
     *  2. **眼镜端一行摘要**：复用 [sendGlassesProcessLine] 门禁（结构化时间线-cap 的
     *     眼镜已由 trace sink 携带终态，单行帧停发，避免同一事件显示两遍）。
     *
     * 前后台判定走 [AppForegroundTracker]（计数 + 防抖，透明 Activity 误判已被它处理）。
     */
    private fun notifyLongTaskDone(success: Boolean, durationMs: Long) {
        val ctx = session.appContext
        val foreground = runCatching {
            com.rokidlab.phone.permission.AppForegroundTracker.isForeground
        }.getOrDefault(true)
        if (!com.rokidlab.phone.ai.LongTaskNotifier.shouldNotify(durationMs, foreground, success)) return
        val dur = com.rokidlab.phone.ai.LongTaskNotifier.formatDuration(durationMs)
        Log.i(TAG, "long task done in $dur while backgrounded, posting notification")
        // ① 眼镜端一行摘要（链路不在时门禁内部静默）
        session.cxrLink?.let { sendGlassesProcessLine(it, ctx.getString(R.string.agent_done_glass_line, dur)) }
        // ② 系统通知
        runCatching {
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        AGENT_DONE_CHANNEL,
                        ctx.getString(R.string.agent_done_channel_name),
                        android.app.NotificationManager.IMPORTANCE_HIGH,
                    ).apply { description = ctx.getString(R.string.agent_done_channel_desc) },
                )
            }
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            val pending = launch?.let {
                android.app.PendingIntent.getActivity(
                    ctx, AGENT_DONE_NOTIF_ID, it,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val body = ctx.getString(R.string.agent_done_notif_body, dur)
            val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                android.app.Notification.Builder(ctx, AGENT_DONE_CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(ctx).setPriority(android.app.Notification.PRIORITY_HIGH)
            }
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(ctx.getString(R.string.agent_done_notif_title))
                .setContentText(body)
                .setStyle(android.app.Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
            pending?.let { builder.setContentIntent(it) }
            nm.notify(AGENT_DONE_NOTIF_ID, builder.build())
        }.onFailure { Log.w(TAG, "agent-done notification failed: ${it.message}") }
    }

    /**
     * 语音播报节点（2026-11-22 DSH 借鉴项，判定口径见 [VoiceNodeAnnouncer]）：
     * 关键工具完成时眼镜端 TTS 说一句，用户不看屏也知道任务到哪一步了。
     *
     * 出口走 [CxrLHiRokidSession.sendTtsToGlass]（既有 tts_play 通道，定时提醒同款）；
     * 未连眼镜（本机模式 / 链路断开）直接跳过 —— 节点播报是增强体验，任何失败都静默。
     * 文案按项目纪律走 strings.xml（`voice_node_*`），文件名类节点带上具体文件。
     */
    internal fun speakNodeOnGlass(node: com.rokidlab.phone.ai.VoiceNodeAnnouncer.NodeKind, file: String) {
        if (session.cxrLink == null || !session.cxrlReady) return
        val ctx = session.appContext
        val text = when (node) {
            com.rokidlab.phone.ai.VoiceNodeAnnouncer.NodeKind.FILE_SAVED ->
                if (file.isNotBlank()) ctx.getString(R.string.voice_node_file_saved_named, file)
                else ctx.getString(R.string.voice_node_file_saved)
            com.rokidlab.phone.ai.VoiceNodeAnnouncer.NodeKind.RESEARCH_DONE ->
                ctx.getString(R.string.voice_node_research_done)
            com.rokidlab.phone.ai.VoiceNodeAnnouncer.NodeKind.LONG_TOOL_DONE ->
                ctx.getString(R.string.voice_node_long_tool_done)
        }
        runCatching { session.sendTtsToGlass(text) }
            .onFailure { Log.w(TAG, "voice node TTS failed: ${it.message}") }
    }

    /**
     * 请求眼镜端官方 AssistServer 重开拾音 —— 「连续对话（多轮免唤醒）」的下一轮入口。
     *
     * ⚠️ **为什么这一帧必须由手机端发（而不是眼镜端本机 `sendAi`）**：
     * 官方 AssistServer 的 `AudioFinishedHandler` 只处理**入站**（手机→眼镜）的 `Ai` 帧
     * （真机 `_g_proto_trace.md` 实测：`[wire] recv cmd=Ai` → `AudioFinishedHandler handle`
     * → `aiAudioFinishWake` → `AIModeManager.startNewTalk` → `CXRServiceManager
     * startAudioStream`）。眼镜端本机 `sendAi("TTS_AudioFinished")` 是**出站**帧
     * （`[wire] cmd=Ai caps=...`），官方自己的分发器收不到 —— 实测 21:07:32 发完官方侧
     * 毫无反应，麦克风不重开，用户说下一句没人听。
     *
     * 触发时机由眼镜端决定（只有它拿得到 TTS 真实播完时刻，见 `KeyButtonService`），
     * 眼镜端推 [LinkProtocol.MARKER_CONTINUE_DIALOG] 上来后本方法经 CXR `Ai` 频道下发。
     *
     * 效果：官方 `startNewTalk` 会重开会话（`showAudioFinishUI` 保留已显示的上一轮回复，
     * 只是追加一条新气泡），并重开麦克风 —— 用户无需再说唤醒词。
     *
     * 按条加锁（[CxrLHiRokidSession.aiCmdLock]）与下行主链路串行，避免与
     * `TTS_Result`/`tts_play` 序列交错。失败只记日志：续听是增强体验，不能影响主流程。
     */
    internal fun requestGlassesContinueDialog(): Boolean {
        val link = session.cxrLink
        if (link == null || !session.cxrlReady) {
            Log.w(TAG, "requestGlassesContinueDialog: no active link, skipped")
            return false
        }
        return try {
            val caps = Caps()
            caps.write("TTS_AudioFinished")
            caps.write("true")
            val r = synchronized(session.aiCmdLock) {
                // 加锁期间链路可能被 cleanup 替换，复查同一条 link 再发
                if (session.cxrLink !== link || !session.cxrlReady) return@synchronized -1
                link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, caps)
            }
            Log.i(TAG, "continue dialog: sendCustomCmd(Ai, TTS_AudioFinished, true) -> $r")
            r == 0
        } catch (e: Exception) {
            Log.e(TAG, "requestGlassesContinueDialog failed", e)
            false
        }
    }

    /**
     * 抬头唤醒「打开 AI 助手 + 完整语音轮次」（2026-11-01 14:xx 终版 v3：借道 TTS_AudioFinished）。
     *
     * 🚨 关键认知修正（12:41 真机双帧实测 + AIAssistUtils/aiWake/AudioFinishedHandler 反编译）：
     * **武装识别会话的帧是出站的**——眼镜无网络，AIUI 云识别跑在手机官方 aiapp
     * （com.rokid.sprite.aiapp）上。assistserver 的 `aiWake(N)` 末尾经 CXRServiceManager
     * sendMessage 把唤醒帧发**给手机**：aiWake(1) 发 `["KeyDown",float,{"type":1}]`
     * （官方按键/唤醒词路径，实测能出 ASR）；aiWake(2) 发 `["KeyDown_Client",{"count":N},..]`
     * （手机发起路径，手机 aiapp **不开**识别）。⇒ 上一版从手机发**入站** `KeyDown`
     * 方向反了：帧进眼镜被 AiMessageDispatcher 丢弃（"Unhandled key: KeyDown"），
     * 手机 aiapp 永远收不到——12:41 实测：round 开了、麦开了、音频在送、零 ASR。
     *
     * 终版序列（方向正确的两帧）：
     * ① 入站 `KeyDown_Client {"privacy_level":2}` → AIPhoneOpenHandler → clientOpenAI
     *    → openScene(INITIATOR_MOBILE_CONTROL) → AiAssistCut.directOpenScene → openAIFunction(1,3)
     *    → +100ms aiWake(2)：官方自己开场景+开麦（真机多次实证 openAudioRecord2）；
     * ② +600ms 入站 `TTS_AudioFinished`（同 [requestGlassesContinueDialog] 的帧格式）
     *    → AudioFinishedHandler：ai_assist 场景已运行 ✓ 且 version<=0 → **aiWake(1)**
     *    → assistserver 亲自发出站 `KeyDown`+float(StackingCount)+`{"type":1}` 给手机 aiapp
     *    → 识别会话武装 → 用户说话 → 云 ASR → ASR_Result/ASR_End 入站回流 → Lab 接管。
     *    该帧即「连续对话下一轮」的既有机制，真机已验证能重开麦克风+开新轮次。
     *
     * ⚠️ 勿再发改入站 `KeyDown`（方向错误，见上）；勿把 version 发成 >0（会走
     * aiAudioFinishWake 发 "Audio_Finish_Wake" 而非 "KeyDown"，消费行为未验证）。
     */
    internal fun requestGlassesOpenAi(): Boolean {
        val link = session.cxrLink
        if (link == null || !session.cxrlReady) {
            Log.w(TAG, "requestGlassesOpenAi: no active link, skipped (phone not connected to glasses)")
            return false
        }
        return try {
            val caps = Caps()
            caps.write("KeyDown_Client")
            caps.write("{\"privacy_level\":2}")
            val r1 = synchronized(session.aiCmdLock) {
                // 加锁期间链路可能被 cleanup 替换，复查同一条 link 再发
                if (session.cxrLink !== link || !session.cxrlReady) return@synchronized -1
                link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, caps)
            }
            Log.i(TAG, "headup open-ai: sendCustomCmd(Ai, KeyDown_Client privacy_level=2) -> $r1")
            if (r1 != 0) return false
            aiScope.launch {
                try {
                    // 600ms：等 aiWake(2)（+100ms）把场景置 running、麦克风开好——
                    // AudioFinishedHandler 要求 aiIsRunning()，早于场景就绪会被整个吞掉
                    delay(600)
                    val r2 = requestGlassesContinueDialog()
                    Log.i(TAG, "headup open-ai: continue-dialog(TTS_AudioFinished) -> $r2")
                } catch (e: Exception) {
                    Log.e(TAG, "headup open-ai: audio-finish frame failed", e)
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "requestGlassesOpenAi failed", e)
            false
        }
    }

    /**
     * 用已连接的 CXRLink 直接发送 AI 文字指令。
     *
     * 完整流程（复刻官方 App 行为，12:18:45 日志验证）：
     *   1. 发 ASR_Result（用户文字）→ 眼镜显示用户问题
     *   2. 发 ASR_End → 眼镜标记 ASR 结束
     *   3. 调用 DeepSeek API 获取 AI 回复
     *   4. 发 TTS_Result（AI 回复）→ 眼镜显示回复 + 语音播放
     *
     * 前置条件：眼镜端 ai_assist 场景已开启（用户按按键开 AI），即 aiIsRunning=true
     *
     * ## ★ `link` 可为 null = **本机模式**（乐奇聊天不依赖眼镜）
     *
     * `link == null` 时：**跳过全部眼镜下行**（9 处 `sendCustomCmd`），
     * 并从下发给模型的工具清单里摘掉 [ToolRegistry.GLASSES_REQUIRED_TOOLS]；
     * 而模型调用、Agent 工具循环、会话记忆、长期记忆、流式 `onDelta`、`onReply` 全部照常 ——
     * 也就是说「聊天」这条主业务不再需要眼镜。回复照常进手机聊天窗口，只是不再推给眼镜。
     *
     * 这样设计的原因是：眼镜在线时行为**一字不改**（`link != null` 走原路径），
     * 只有明确无眼镜时才走新分支，不存在回归面。
     */
    /**
     * 本轮一次工具调用的执行上下文（[executeToolInTurn] 的参数包）。
     *
     * 抽出理由（2026-10-05 god-class 拆分第二步）：`executeTool` 原先是
     * `sendAiTextViaLink` 里的局部 `fun`，隐式捕获 6 个外层变量（`phoneOnly` /
     * `readOnlyTools` / `localLight` / `pseudoToolEntries` / `longTermMemory` /
     * `longTermOn`）**加成员 `session`**。隐式捕获的直接后果是**改任何一个判定都要
     * 肉眼扫一遍这 6 个变量在别处有没有被改过**，而这段是"工具会不会真被执行"的唯一闸门。
     *
     * ⚠️ 本包**刻意不含并发同步**（这是取证的结论，不是省事）：
     * 主循环的两级调度里，并行泳道 `runToolWorker` 只写 `results[idx]` / `lookImages[idx]`
     * （按调用下标分槽、互不重叠），**不碰本包任何字段**；而 `executeToolInTurn` 的所有
     * 调用点都在生成线程上（串行泳道内联执行、收尾总结轮同样在生成线程）。
     * ⇒ 本包只被生成线程读写，加 `@Volatile`/锁既无必要又会掩盖真实的共享面。
     * 若将来把工具执行挪到工作线程，**必须同时补同步**（判据= 看 `results[idx]` 之外的字段）。
     */
    internal class TurnExecContext(
        /** 本机模式（`link == null`）：用户明确说了不经眼镜 ⇒ 眼镜类工具单调拒绝 */
        val phoneOnly: Boolean,
        /** 无人值守（定时自主任务）：执行侧据此与装配侧白名单保持一致 */
        val readOnlyTools: Boolean,
        /** 闲聊快路（0 工具）/ 纯参数轮：失败不沉淀教训 */
        val localLight: Boolean,
        /** 本轮真正下发的伪工具条目（名字用于"未知工具"判据） */
        val pseudoToolNames: Set<String>,
        /**
         * 长期记忆是否启用：本轮装配期算出（`LongTermMemoryManager.isEnabled`）。
         * 关掉时既不注入上下文也不沉淀教训，但**执行入口本身仍走**（`manage_memory`
         * 会被 ApprovalGate 拦），所以这里是"要不要记账"的判据而非"能不能调"。
         */
        val longTermOn: Boolean,
        /**
         * 本轮用户消息原文（2026-10-06）。
         *
         * 加它的理由与这个类存在的理由完全一致：[sendAiTextViaLink] 里的 `text` 是隐式捕获的，
         * 搬到成员方法后就取不到了。而它**不是**可有可无的上下文 ——
         * 子代理靠它做指代消解（"这个/刚才那个"指什么），缺了就只能按字面泛泛地查。
         */
        val userText: String,
        /**
         * 过程步骤上报回调（2026-10-06 审计加，供审批等待可见用）。
         *
         * 加它的理由：[executeToolInTurn] 里拿不到主循环的 `onTrace`（局部变量），
         * 而"正在等用户确认"这件事只有它能发 —— 确认等待是 18~40s 的同步阻塞，
         * 不发这条的话过程卡片上只是一个无说明的转圈点（见 [AgentStep.State.AWAITING_CONFIRM]）。
         *
         * 为 null（总结兜底轮不传）时审批等待不可见，但不影响功能 —— 那条路径
         * 不发RUNNING，自然也不会有"转圈不变"的落差。
         */
        val onTrace: ((AgentStep) -> Unit)? = null,
        /**
         * 本轮的事件流记录句柄（2026-10-17 审计修）。
         *
         * 加它的理由：授权留痕原先走 `AgentSessionManager.currentTurn()` 找会话，
         * 而那个值取的是**当前绑定的会话** —— 生成到一半用户切到别的会话，
         * 本轮后续的授权就写进了新会话的时间线（轮号、callId 全是另一个会话的）。
         * 句柄在 [AgentSessionManager.beginTurn] 创建瞬间就抓住了本轮的会话，
         * 所以「授权记到哪」与「本轮事件记到哪」是同一个答案。
         *
         * 为 null（记录关闭 / 会话未绑定）时不留痕 —— 留痕失败不能阻断用户功能。
         */
        val agentTurn: com.rokidlab.phone.ai.session.AgentTurn? = null,
        /**
         * **本轮会话上下文**（4a-2）：语义见 [com.rokidlab.phone.ai.session.AgentTurnContext]。
         *
         * 加它的理由与 [userText] 同型：工具执行侧（[executeToolInTurn]）拿不到
         * sendAiTextViaLink 的局部变量，分组收窄（SkillRegistry 排除表 / 子代理
         * Schema 收窄）原先直接读全局单例 `ChatStateHolder` —— headless 轮会把
         * UI 当前会话的分组配置错套到自己身上。null = UI 泳道回退全局单例。
         */
        val turnContext: com.rokidlab.phone.ai.session.AgentTurnContext? = null,

        /**
         * **PTC 轮的 guest 绑定集**（4b-2，2026-12-01）：本轮装配集合**全集**的名字
         * （真实工具 + 伪工具，用户拍板——「模型在 SDK 声明段看到的」与「程序内调得动的」
         * 同源）。空集 = 非 PTC 轮（run_code 不在 pseudoToolNames、绑定桥不构造，
         * run_code 直调走既有未知工具教学路径）。
         *
         * ⚠️ 装配侧在 ptcMode 分支**不做**域子集/冻结面/路由收窄——PTC 轮绑定集恒为
         * 全量（同 buildTools 全量路径的口径），因为模型直调面只有 run_code 一条，
         * 子集装配的省 token 逻辑对它无意义。
         */
        val ptcToolNames: Set<String> = emptySet(),

        /**
         * **本轮是否处于计划模式**（只读期，2026-12-16 v12）：轮首冻结（与装配侧同一份
         * `prepared.planMode` 取值），整轮不变。执行侧据此在 `ApprovalGate.preExecute`
         * 结算 `planMode` 给 `PlanModeGuard` —— 装配侧不下发 ≠ 调不动，执行侧必须同源。
         */
        val planMode: Boolean = false,
    )

    /**
     * 工具执行统一入口（主循环与总结兜底轮共用）：异常类失败（网络抖动/ADB 隧道
     * 瞬断等瞬时错误）自动重试一次（500ms 退避）再如实回报模型——瞬时失败直接
     * 上报会让模型过早放弃或向用户播报失败；业务性失败（"没有找到歌曲"等字符串
     * 返回值）不重试，语义已经是确定性结果。
     *
     * 2026-10-05：从局部 `fun executeTool` 原样提为成员方法，隐式捕获全部转显式入参。
     * **行为零变更**（逐字搬迁）。
     */
private fun executeToolInTurn(
        tc: com.rokidlab.phone.ai.ToolCallInfo,
        ctx: TurnExecContext,
    ): String {
        // ★ 授权留痕（写前日志，2026-10-09）：把闸门的放行结论落进事件流。
        //
        // 装在这里而不是每个调用点各注册一次的理由：闸门是**纯判定层**（不依赖事件流），
        // 接线只有这一处；`try/finally` 保证即便抛异常也不会留下一个污染全局的 sink
        // —— 那个污染会让后续**别的**会话把授权记到错的流里，比不记还糟。
        //
        // ⚠️ 写入**时机**由闸门保证（放行前），这里只负责"往哪写"（本轮句柄 + 当前 callId）。
        // 拒绝路径不会通知 sink ——「未授权的副作用不产生记录」是反向不变式。
        //
        // ⚠️ 走 `ctx.agentTurn` 句柄而不是 `AgentSessionManager.appendSideEffectIntent`
        //   （后者内部按 `currentTurn()` 找会话）：`currentTurn()` 取的是**当前绑定的**
        //   会话 —— 生成到一半用户切到别的会话，本轮后续授权就会写进新会话的时间线
        //   （轮号、callId 全是另一个会话的）。句柄在 beginTurn 瞬间抓住了本轮的会话，
        //   与 toolCall/toolResult 等其他事件同源。句柄为 null（记录关闭/未绑定）时不留痕。
        val previousSink = com.rokidlab.phone.ai.approval.ApprovalGate.authorizationSink
        com.rokidlab.phone.ai.approval.ApprovalGate.authorizationSink =
            com.rokidlab.phone.ai.approval.ApprovalGate.AuthorizationTrace { name, source, prompt, stages ->
                ctx.agentTurn?.appendSideEffectIntent(
                    name = name,
                    source = source,
                    callId = tc.id,
                    summary = prompt,
                    stageEvidence = stages,
                )
                // ★ 授权结果也进「过程」（2026-10-10）。此前 trace 只有
                //   AWAITING_CONFIRM 这个**瞬时**状态，"最后是谁放行的"完全看不到：
                //   - USER_APPROVED = 用户点了确认（用户记得）；
                //   - POLICY = 问不到用户 / 超时，按 PROCEED 静默放行（用户**不记得**，
                //     却有一个高危动作真的发生了 —— 这是最需要被看见的一条）。
                // ⚠️ 只在这条 sink 里发（放行前）：拒绝路径不调 sink，
                //   所以「被拒绝」不会在这里出现 —— 那由工具结果里的
                //   「被安全策略拦截」表达（见 AgentStep.isFailureResult）。
                ctx.onTrace?.invoke(
                    AgentStep.framework(
                        when (source) {
                            com.rokidlab.phone.ai.session.AuthorizationSource.USER_APPROVED ->
                                "已获你确认：$name"
                            com.rokidlab.phone.ai.session.AuthorizationSource.POLICY ->
                                "未能征求你确认，按策略放行：$name"
                            else -> "已授权：$name"
                        },
                        id = "authz_${tc.id}",
                    )
                )
            }
        try {
            return executeToolWithApproval(tc, ctx)
        } finally {
            com.rokidlab.phone.ai.approval.ApprovalGate.authorizationSink = previousSink
        }
    }

    /**
     * 参数解析 + 审批 + 执行的真正主体（原 `executeToolInTurn` 的全部逻辑，逐字搬迁）。
     *
     * ★ 为什么要拆出这一层：授权留痕需要在**整个调用前后**挂上 sink（`try/finally`），
     * 而原有逻辑是一个数百行的大方法，无法在它内部"前后"包一层而不动它的结构。
     * 拆分保持**行为零变更** —— 调用方仍只经过 [executeToolInTurn] 一个入口。
     */
    private fun executeToolWithApproval(
        tc: com.rokidlab.phone.ai.ToolCallInfo,
        ctx: TurnExecContext,
    ): String {
        // ★ 参数解析 + 审批闸门在**重试循环之外**只过一遍（改造前闸门藏在 else 分支里，
        //   每次重试都会重新 `check`）。两个理由：
        //   ① 瞬时失败重试是同一次调用的重放，不该重复扣限流配额、
        //      更不该重复弹眼镜确认（用户会看到同一个问题被问两次）；
        //   ② 伪工具（manage_memory / load_skill / load_skill_section / update_plan）
        //      原先走下面 when 的前置分支、**完全绕过任何闸门**，现在与真实工具同一条判定。
        //
        // 参数 JSON 非法（非空白却解析失败）：多半是模型单次输出被 max_tokens 截断、
        // 工具参数在半途断开（少数是模型格式瑕疵）。旧实现沿用 ToolRegistry.execute 的
        // 「非法即兜底成空对象」策略，下游只会回「保存失败：项目名不能为空」这类误导性错误
        // —— 模型看不出真实原因，往往原样重试同样大的内容，白耗轮次。这里直接告诉它真因，
        // 且**不重试**（确定性失败，重试只是白等 500ms）。
        // 空白参数仍按空对象处理（国产/本地模型对无参工具常返回 ""）。
        // ★ 截断自愈（2026-10-01）：解析失败先尝试闭合修复（字符串/括号悬空是输出
        //   截断的主要形态），修好了照常执行，只打日志 —— 不再白耗一轮。
        val argsObj = if (tc.arguments.isBlank()) {
            org.json.JSONObject()
        } else {
            runCatching { org.json.JSONObject(tc.arguments) }.getOrNull()
                ?: com.rokidlab.phone.ai.AiToolParamRepair.repairTruncatedJson(tc.arguments)
                    ?.let { repaired ->
                        runCatching { org.json.JSONObject(repaired) }.getOrNull().also {
                            if (it != null) {
                                Log.w(
                                    TAG,
                                    "tool ${tc.name}: arguments JSON repaired after truncation " +
                                        "(${tc.arguments.length} -> $repaired chars)",
                                )
                            }
                        }
                    }
        }
        // ★ 未知工具前置教学（差距③，2026-10-01）：以前走闸门的 UnknownToolGuard
        //   拿回一句「unknown tool: X」，模型只能再猜再错。现在执行侧先查名，
        //   给出最接近的真实工具名（编辑距离 ≤2）当"你可能想调的是"，一步纠正。
        val knownToolNames = ToolRegistry.toolList.map { it.name }.toSet() + ctx.pseudoToolNames
        if (tc.name !in knownToolNames) {
            // 计划模式（v12）：被装配侧收窄掉的**伪工具**（manage_memory / install_skill /
            // delete_skill / run_code）不在本轮 pseudoToolNames 里，但它们是真存在的工具被
            // 模式拦了 —— 放行到审批闸门拿 PLAN_MODE 的精确出路，别回「工具不存在」的误导教学
            val planModeBlockedPseudo = ctx.planMode &&
                com.rokidlab.phone.ai.approval.ApprovalGate.isKnownTool(tc.name)
            if (!planModeBlockedPseudo) {
                val suggestion = knownToolNames
                    .map { it to com.rokidlab.phone.ai.AiToolParamRepair.editDistance(tc.name, it) }
                    .filter { it.second <= 2 }
                    .minByOrNull { it.second }
                    ?.first
                return "工具 ${tc.name} 不存在（名字拼错或已下线）。" +
                    (suggestion?.let { "你可能想调的是 \"$it\"，参数结构以它的 Schema 为准。" }
                        ?: "请核对系统提示里的工具清单后重试。") +
                    "若清单里确实没有所需能力，直接告知用户，不要编造工具名。"
            }
        }
        if (argsObj == null) {
            return "工具 ${tc.name} 的参数不是合法 JSON（多半是内容太长被输出长度" +
                "截断，也可能是格式有误）。请修正后重发，不要原样重试：内容过长就拆小" +
                "——一次只写一个文件、单个文件不超过 120 行、多个文件分多次调用。"
        }
        // 唯一审批入口：未知名 / 工具开关 / 无人值守白名单 / per-source 限流 /
        // 本机模式下的眼镜依赖 / 外部副作用的眼镜端确认，全在 ApprovalGate 里判
        // （不再有第二条判定路径）。
        val decision = com.rokidlab.phone.ai.approval.ApprovalGate.preExecute(
            com.rokidlab.phone.ai.approval.ToolSource.CONVERSATION,
            tc.name,
            argsObj,
            // 本机模式（link == null）：用户明确说了不经眼镜 → 眼镜类工具单调拒绝
            localOnly = ctx.phoneOnly,
            // 无人值守（定时自主任务）：装配侧只下发了只读∪媒体白名单，
            // 这里让**执行侧**与之一致 —— 模型凭历史复述出 call_phone 也会被拦下
            unattended = ctx.readOnlyTools,
            // 计划模式（只读期，v12）：装配侧只下发只读工具，执行侧同源收窄 ——
            // 模型从历史里复述出副作用工具名也调不动（PlanModeGuard 单调拒绝）
            planMode = ctx.planMode,
            // 读工具开关（MCP 第三方工具首次出现时被写成显式 false）
            context = session.appContext,
            // ★ 即将阻塞等用户确认时上报一条 AWAITING_CONFIRM（2026-10-06 审计修）。
            //   确认等待 18~40s 同步阻塞，不发这条的话用户只看到一个无说明的转圈点，
            //   会以为卡死 —— 而它等的正是最危险的副作用动作。
            //   key 与后面那条 RUNNING/终态**相同**（都是 tool:<callId>）⇒ 天然被覆盖，不会多出一行。
            //   摘要由闸门传入（产地唯一，见 ToolEntry.summarize），这里只用来判断"要不要提示渠道"，
            //   不再拼进文案 —— 文案由 awaitingConfirm 的固定 reason 负责，避免与确认框内容不一致。
            onAwaitConfirm = { _ ->
                ctx.onTrace?.invoke(
                    AgentStep.awaitingConfirm(
                        callId = tc.id,
                        name = tc.name,
                        argsRaw = tc.arguments,
                        reason = if (ctx.phoneOnly) "请在手机上确认" else "请在眼镜或手机上确认",
                        presentation = ToolRegistry.presentationOf(tc.name),
                    ),
                )
            },
        )
        if (decision is com.rokidlab.phone.ai.approval.ToolDecision.Deny) {
            Log.w(TAG, "tool ${tc.name} denied by approval gate: [${decision.origin}] ${decision.reason}")
            // ★ 「用户自己点的取消」标成 CANCELLED 而不是 FAILED（2026-10-06 审计修）：
            //   回来看到一圈红点 + "失败"等于告诉用户"你的操作失败了"，
            //   而实际发生的是"你说了不做，它就没做" —— 后者是**用户的决定**，不是错误。
            //   ⚠️ 判据 2026-10-13 从「reason 文本 contains("已取消")」改为**结构化标志**
            //   [com.rokidlab.phone.ai.approval.ToolDecision.Deny.cancelled]：
            //   读文案的写法太脆 —— 改一个字，"你的决定"就变成"操作失败"的红叉。
            if (decision.cancelled) {
                ctx.onTrace?.invoke(AgentStep.cancelled(tc.id, tc.name, decision.reason))
            }
            // 差距③（2026-10-01）：拒绝信息从"一句话"升级为"错误+原因+下一步"，
            // 按来源给模型可执行的出路 —— 尤其 RISK_CONFIRMATION（问不到用户/被取消）
            // 与 UNKNOWN_TOOL 类拒绝，重试同一调用必然再吃一次 Deny。
            val nextStep = when (decision.origin) {
                com.rokidlab.phone.ai.approval.DecisionOrigin.UNKNOWN_TOOL ->
                    "请核对工具清单与拼写；若确实没有该能力，直接告知用户，不要重试本调用"
                com.rokidlab.phone.ai.approval.DecisionOrigin.RISK_CONFIRMATION ->
                    "该动作必须经用户确认但本次确认通道不可用或被取消，**不要重试本工具**；改用无需确认的方式完成，或如实告知用户"
                com.rokidlab.phone.ai.approval.DecisionOrigin.RATE_LIMIT ->
                    "触发频次限制，属暂时性拒绝：请先执行其他步骤或稍后重试，不要立刻原样重发"
                com.rokidlab.phone.ai.approval.DecisionOrigin.TOOL_DISABLED ->
                    "该工具已被用户在设置里关闭：请改用其他工具完成，或告知用户到「设置 → 乐奇工具」里开启，不要重试本调用"
                com.rokidlab.phone.ai.approval.DecisionOrigin.GROUP_SCOPE ->
                    "该工具在当前聊天分组被停用（每个分组是一套独立 agent，能力范围按分组配置）：请换用本分组内可用的方式完成，或告知用户可在会话列表进入该分组的设置放宽范围，不要重试本调用"
                com.rokidlab.phone.ai.approval.DecisionOrigin.PLAN_MODE ->
                    "当前处于计划模式（只读调研期）：只用只读工具调研并用 update_plan 给出计划，等用户点「批准执行」退出计划模式后再执行；不要重试本调用，也不要声称已完成"
                else ->
                    "请换用其他合适的方式完成任务，或如实告知用户"
            }
            return "工具 ${tc.name} 被安全策略拦截：${decision.reason}。$nextStep。"
        }
        // A3 修复：带副作用的工具（拨号/短信/日历/安装/打开应用等）失败不重试，
        // 否则隧道瞬断（命令已送达、回执丢失）会触发重复拨号/重复建日程等不可逆后果。
        // 伪工具里也有带副作用的（manage_memory 写记忆、install_skill 装技能、delete_skill 删技能），
        // 它们不在 SIDE_EFFECT_TOOLS（那张表只由真实工具条目派生），必须一并算进来。
        val sideEffecting = ToolRegistry.SIDE_EFFECT_TOOLS.contains(tc.name) ||
            tc.name in com.rokidlab.phone.ai.approval.PseudoTools.sideEffectNames()
        // ★ 子代理背景注入（2026-10-06）：只传**本轮用户消息**，不带整个历史 ——
        //   子代理看不到对话，少了它就无法做指代消解（"这个/刚才那个"指什么），
        //   只能按 question 的字面泛泛地查。走 ThreadLocal 与 vision 的 takePendingImage() 同一套手法，
        //   理由是改 ToolProvider.execute 签名要动全部 21 个 provider，代价与需求不成比例。
        //   由 ReadOnlySubagent **取走即清**（不取会残留到同线程的下一次调用）。
        //   放在重试循环之外：同一次调用的重放不该重复注入。
        if (tc.name == com.rokidlab.phone.ai.subagent.ReadOnlySubagent.TOOL_NAME ||
            tc.name == com.rokidlab.phone.ai.tools.RoleDispatch.TOOL_NAME
        ) {
            com.rokidlab.phone.ai.subagent.ReadOnlySubagent.setPendingUserText(ctx.userText)
            // ★ 本轮分组工具收窄（4a-2）：子代理装配只读 Schema 时按本轮上下文解析，
            //   与主循环装配侧同源（不读全局单例的「当前 UI 会话」分组）。
            //   ThreadLocal 手法与 setPendingUserText 同款（取走即清）。
            //   ⚠️ 只给 research_subtask 写：角色派活（dispatch_role_task）的收窄范围
            //   必须来自**目标角色**的分组（RoleDispatch 里显式解析），套上发起会话的
            //   收窄反而是 bug（「让财经角色查」不该被「写作分组排掉搜索」拦住）。
            if (tc.name == com.rokidlab.phone.ai.subagent.ReadOnlySubagent.TOOL_NAME) {
                com.rokidlab.phone.ai.subagent.ReadOnlySubagent.setPendingGroupScope(
                    turnGroupToolScope(ctx.turnContext),
                )
            }
            // ★ 内层进度上报（2026-10-06 审计修）：子代理最多 6 轮 × 每轮多个工具、最长 90秒，
            //   此前全部只进 logcat ⇒ 过程时间线上只有外层一行 research_subtask 在转圈，
            //   是唯一一条"用户能明确感到它在骗我"的路径。
            // key 用 `sub:` 前缀，与主循环的 `tool:<id>` 天然不撞（覆盖键相同=同一行）。
            // ★ result 也带上（2026-10-10）：原先终态回调不带结果，每条内层步骤
            //   detail 恒空 —— 用户看到一串工具名却不知道查到了什么、哪一步失败。
            com.rokidlab.phone.ai.subagent.ReadOnlySubagent.setSubStepSink { round, toolName, stateName, result ->
                val state = runCatching { AgentStep.State.valueOf(stateName) }
                    .getOrDefault(AgentStep.State.RUNNING)
                ctx.onTrace?.invoke(
                    AgentStep.subStep(
                        key = "sub:${tc.id}:$round:$toolName",
                        name = toolName,
                        state = state,
                        result = result,
                    ),
                )
            }
        }
        val maxAttempts = if (sideEffecting) 1 else 3
        var lastError: Exception? = null
        repeat(maxAttempts) { attempt ->
            if (attempt > 0) {
                // 指数退避（2026-10-06）：原先固定 500ms，连着三次瞬断（网络抖动/服务冷启动）
                // 会在 1 秒内全部打光，而此时对方根本还没恢复。500→1000→2000ms 才给得出窗口。
                val backoffMs = 500L shl (attempt - 1)
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                Log.w(TAG, "tool ${tc.name} retry #$attempt after ${backoffMs}ms: ${lastError?.message}")
                // ★ 进「过程」（2026-10-10）：重试之间有指数退避的 sleep（最长 2s），
                //   此前界面上是"一个转圈点卡住了"，用户不知道它在重试还是死了。
                //   用 FRAMEWORK 而不是重复工具行：重试是**框架**的决定，不是模型的决定。
                ctx.onTrace?.invoke(
                    AgentStep.framework(
                        "${tc.name} 失败，正在第 $attempt 次重试（${lastError?.message ?: "未知原因"}）",
                        id = "retry_${tc.id}_$attempt",
                        state = AgentStep.State.RUNNING,
                    )
                )
            }
            try {
                // 分组技能收窄（二期）：与装配侧 skillsContext 同一份排除表 ——
                // 清单里看不到的技能，模型从历史里复述出来也读不到正文
                // （读取侧准入见 SkillRegistry.unavailableReason）。
                // ★ 4a-2：按本轮上下文解析（见 TurnExecContext.turnContext）
                val groupDisabledSkills =
                    turnGroupDisabledSkills(ctx.turnContext)
                return when (tc.name) {
                    // run_code（PTC 唯一具名工具，4b-2）：程序在沙箱 QuickJS 里执行，
                    // 全部工具调用经绑定桥回到 [executeToolInTurn]（审批/收窄/核验同源）。
                    // 副作用口径：程序不自动重放（DSH），maxAttempts 已在上方取 1。
                    com.rokidlab.phone.ai.ptc.PtcRunCode.RUN_CODE_NAME ->
                        runPtcProgram(tc, ctx)
                    com.rokidlab.phone.ai.LongTermMemoryManager.TOOL_NAME ->
                        // 作用域按本轮会话归属解析（分组作用域：组内写入归本组、只能看见
                        // 本组 + 账户记忆；未分组 = 账户级）。与注入侧 scopeForSession 同源。
                        com.rokidlab.phone.ai.LongTermMemoryManager.execute(
                            session.appContext, tc.arguments,
                            com.rokidlab.phone.ai.LongTermMemoryManager.scopeForSession(
                                turnSid(ctx.turnContext),
                            ),
                        )
                    com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME ->
                        com.rokidlab.phone.ai.SkillRegistry.execute(
                            session.appContext, tc.arguments, groupDisabledSkills,
                        )
                    com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME_SECTION ->
                        com.rokidlab.phone.ai.SkillRegistry.executeSection(
                            session.appContext, tc.arguments, groupDisabledSkills,
                        )
                    com.rokidlab.phone.ai.SkillRegistry.TOOL_INSTALL ->
                        com.rokidlab.phone.ai.SkillRegistry.executeInstall(session.appContext, tc.arguments)
                    com.rokidlab.phone.ai.SkillRegistry.TOOL_LIST ->
                        com.rokidlab.phone.ai.SkillRegistry.executeList(session.appContext, groupDisabledSkills)
                    com.rokidlab.phone.ai.SkillRegistry.TOOL_DELETE ->
                        com.rokidlab.phone.ai.SkillRegistry.executeDelete(session.appContext, tc.arguments)
                    com.rokidlab.phone.ai.CapabilityForge.TOOL_NAME ->
                        com.rokidlab.phone.ai.CapabilityForge.execute(session.appContext, tc.arguments)
                    // 进化 P1：把沉淀的工作流模板铺成当前任务计划（写 AgentTaskStore，与 update_plan 同链）
                    com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY ->
                        com.rokidlab.phone.ai.WorkflowTemplateStore.execute(
                            session.appContext, tc.arguments, turnSid(ctx.turnContext),
                        )
                    // 进化 P2：提示词追加段候选 → 弹确认卡 → 用户点采纳才写入（只碰追加段，不碰 system 前缀）
                    com.rokidlab.phone.ai.PromptPatch.TOOL_NAME ->
                        com.rokidlab.phone.ai.PromptPatch.execute(
                            session.appContext, tc.arguments, turnSid(ctx.turnContext),
                        )
                    com.rokidlab.phone.ai.AgentPlan.TOOL_NAME ->
                        com.rokidlab.phone.ai.AgentPlan.execute(tc.arguments)
                    // ask_user（决策点伪工具）：阻塞等用户点选（最长 120s，并行泳道专属线程），
                    // 作答原文回填。2026-12-11 起过程行改为 TOOL 形态并接入确认卡状态机：
                    // 等待步上报 AWAITING_CONFIRM（眼镜端渲染成暗绿确认卡，替代旧 lyric 文字条）；
                    // 恰好 2 个选项时 hint 带选项原文（点头=A/摇头=B），否则不进确认态
                    // —— >2 项/自由输入眼镜无法作答，显示"点头允许"是误导。终态同 key 覆盖回 OK。
                    com.rokidlab.phone.ai.AskUser.TOOL_NAME -> {
                        val q = com.rokidlab.phone.ai.AskUser.parse(tc.arguments)
                        if (q != null) {
                            val choice = q.options.size == 2
                            val hint = if (choice) {
                                // 卡片确认行没有 maxWidth（主行才有），提示过长会把面板顶出屏；
                                // 选项原文各截 6 字保辨识度，全文走 TTS 念读
                                "[点头]${q.options[0].label.trim().take(6)}  [摇头]${q.options[1].label.trim().take(6)}"
                            } else ""
                            ctx.onTrace?.invoke(
                                AgentStep(
                                    key = "ask_${tc.id}",
                                    kind = AgentStep.Kind.TOOL,
                                    title = com.rokidlab.phone.ai.AskUser.TOOL_NAME,
                                    detail = q.text.take(AgentStep.MAX_DETAIL_CHARS),
                                    state = if (choice) AgentStep.State.AWAITING_CONFIRM else AgentStep.State.RUNNING,
                                    hint = hint,
                                ),
                            )
                        }
                        val note = com.rokidlab.phone.ai.AskUserChannel.askParsed(
                            session.appContext, tc.arguments,
                        )
                        ctx.onTrace?.invoke(
                            AgentStep(
                                key = "ask_${tc.id}",
                                kind = AgentStep.Kind.TOOL,
                                title = com.rokidlab.phone.ai.AskUser.TOOL_NAME,
                                detail = when {
                                    note.startsWith("用户的选择") || note.startsWith("用户的回答") -> note
                                    note == com.rokidlab.phone.ai.AskUser.DECLINED_NOTE -> "用户跳过了这个问题"
                                    else -> "没有等到用户回应（超时或界面拉不起来）"
                                },
                                state = AgentStep.State.OK,
                            ),
                        )
                        note
                    }
                    // 真实工具：参数合法性与审批已在重试循环外统一处理，这里直接执行
                    else -> ToolRegistry.execute(session.appContext, tc.name, tc.arguments)
                }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "tool ${tc.name} attempt ${attempt + 1} failed: ${e.message}")
            }
        }
        Log.e(TAG, "tool execute failed after retry: ${tc.name}", lastError)
        // 教训自动沉淀（Agent 缺口「同一个错误不犯第二次」）：**由代码写**，不指望模型
        // 自觉去调 manage_memory —— "刚失败完先反思再记一条"恰恰是模型最容易跳过的动作，
        // 而大厂 Agent 的自我改进正是靠这层程序化记账（而不是更长的提示词）。
        // 按工具名去重（addLessonOnce）：同一个坑只留第一条，否则错误串每次不同会把教训窗口塞满。
        if (ctx.longTermOn && !ctx.localLight) {
            // ⚠️ 文案由 LessonText 生成：**不含任何工具输出/异常消息**。
            // 异常 message 对 http_request 这类工具可能整段来自对端响应体（攻击者可控），
            // 而教训库每轮注入且尾句是指令性的「按它来」⇒ 写进去就是一条持久指令。
            //
            // 2026-12-17 收紧：不再单次失败就永久记一条教训（网络抖动/临时拒绝授权也会污染
            // 记忆库并被每轮注入）。recordToolFailure 先累计同一工具失败次数，达到阈值才写。
            com.rokidlab.phone.ai.LongTermMemoryManager.recordToolFailure(
                session.appContext,
                tc.name,
            )
        }
        // 反思引导（Agent 缺口 #4）：瞬时重试耗尽仍失败，不能只回干巴巴的错误串 ——
        // 明确要求模型分析原因并换策略（改参数/换工具/拆任务），禁止原样重试同一调用。
        //⚠️ 这段**可以**引用错误串：它只回填给本轮模型，不进长期记忆库。
        return com.rokidlab.phone.ai.LessonText.retryGuidance(lastError?.message)
    }

    /**
     * **run_code 程序执行**（阶段四 4b-2，2026-12-01；4b-3 补齐 DSH 三件对齐：子派发
     * 事件流留痕 / 嵌套结果 spill 存档 / 程序内限流）。
     *
     * ## 嵌套派发的同源与边界
     *
     * 绑定桥（[com.rokidlab.phone.ai.ptc.PtcToolBridge]）的 dispatch 闭包直接走
     * [executeToolInTurn] —— 审批闸门 / 分组收窄 / 伪工具分支 / 效果核验**全部同源**，
     * 程序内到达的工具调用与直调走同一份安全语义（DSH：嵌套执行用共享守卫管线）。
     *
     * 但**刻意不经** [runToolInTurn]：DSH 语义「只有外层 curated 结果进模型历史」——
     * 嵌套 toolCall/toolResult 若落进会话历史，下轮请求会同时看到嵌套结果与外层
     * run_code 结果（上下文重复 + 配对污染）。取而代之（4b-3）：
     *
     *  1. **子派发事件**：派发前落 [com.rokidlab.phone.ai.session.SessionEventKind.PTC_DISPATCH_START]、
     *     结果落 `PTC_DISPATCH`（DSH `tool/ptc-dispatch-start` / `tool/ptc-dispatch` 同构，
     *     按 subCallId 配对，均不进模型历史）——4b-2 期间嵌套派发在事件流里无记录的缺口收口；
     *  2. **spill（仅日志副本）**：嵌套结果超限时走 [ToolOutputCheckpoint.prepare] +
     *     [archiveToolOutput]（DSH spill-policy log-only spill 的同构）——**guest 程序仍拿
     *     全文**（程序值不动，DSH 语义），只有事件副本换成头尾预览 + tool_outputs 存档引用
     *     （模型可经 read_text_file scope="tool_outputs" 回读）。外层 run_code 结果不经这里
     *     ——它已走主循环既有的存档逻辑（工具循环统一出口）；
     *  3. **限流**：额度随程序超时预算伸缩（[PtcRunCode.maxSubCalls]，DSH
     *     maxSubCallsPerMinute=1024/min 同源），超限由桥抛错中止整个程序。
     *
     * 过程可见性另靠审批链既有的 AWAITING_CONFIRM 上报（闸门在嵌套派发里照常发）。
     *
     * ## 线程与重试
     *
     * `runBlocking` 阻塞当前工具泳道线程等待 QuickJS（跑在 Dispatchers.Default）；
     * 绑定派发切 Dispatchers.IO 并被桥内 Mutex 串行（authorizationSink 全局
     * set/restore 的 LIFO 保证），无死锁。重试：程序不自动重放（PseudoTools 把
     * run_code 登记为 LOCAL_SIDE_EFFECT ⇒ maxAttempts=1）。
     */
    private fun runPtcProgram(
        tc: com.rokidlab.phone.ai.ToolCallInfo,
        ctx: TurnExecContext,
    ): String {
        val parsed = com.rokidlab.phone.ai.ptc.PtcRunCode.parseArgs(tc.arguments)
        val guest = when (parsed) {
            is com.rokidlab.phone.ai.ptc.PtcRunCode.Parsed.Invalid -> {
                Log.w(TAG, "run_code rejected: invalid args (${parsed.message.take(80)})")
                return parsed.message
            }
            is com.rokidlab.phone.ai.ptc.PtcRunCode.Parsed.Ok -> parsed.guest
        }
        val bridge = com.rokidlab.phone.ai.ptc.PtcToolBridge(
            outerCallId = tc.id,
            maxSubCalls = com.rokidlab.phone.ai.ptc.PtcRunCode.maxSubCalls(guest.timeoutMs),
        ) { callId, name, argsJson ->
            // 子派发事件·开始（写前纪律：与 appendSideEffectIntent 同理，先落意图再执行）
            ctx.agentTurn?.ptcDispatchStart(tc.id, callId, name, argsJson)
            // ★ 过程卡上报·开始（2026-12-08 A 期）：程序内每次工具调用都长成一条过程行。
            //   改造前只有审批链的 AWAITING_CONFIRM 会冒头，其余全被外层「运行程序」一行
            //   吞掉 —— 事件流里 30 次真实调用，界面上是一个 204ms 的黑盒（用户原话
            //   "乱七八糟"）。`onTrace` 与本函数上方的重试分支同源（都走 ctx.onTrace），
            //   不新开通道。
            val subBaseDir = AiMainLoopPure.artifactBaseDirOf(session.appContext, argsJson)
            val subPresentation = ToolRegistry.presentationOf(name)
            ctx.onTrace?.invoke(
                AgentStep.runSub(
                    outerCallId = tc.id,
                    subCallId = callId,
                    name = name,
                    state = AgentStep.State.RUNNING,
                    argsRaw = argsJson,
                    artifactBaseDir = subBaseDir,
                    presentation = subPresentation,
                ),
            )
            val subT0 = android.os.SystemClock.elapsedRealtime()
            val out = try {
                executeToolInTurn(
                    com.rokidlab.phone.ai.ToolCallInfo(id = callId, name = name, arguments = argsJson),
                    ctx,
                )
            } catch (e: Throwable) {
                // 抛出也要落终态：否则过程卡会留一条**永远转圈**的内层行，
                // 而外层 run_code 的失败信息讲不出"是哪一步炸的"。
                ctx.onTrace?.invoke(
                    AgentStep.runSub(
                        outerCallId = tc.id,
                        subCallId = callId,
                        name = name,
                        state = AgentStep.State.FAILED,
                        argsRaw = argsJson,
                        result = e.message ?: "执行失败",
                        durationMs = android.os.SystemClock.elapsedRealtime() - subT0,
                        artifactBaseDir = subBaseDir,
                        presentation = subPresentation,
                    ),
                )
                throw e
            }
            val subElapsedMs = android.os.SystemClock.elapsedRealtime() - subT0
            // 终态上报放在 spill 判定**之前**：用户要看的是工具真正返回了什么，
            // 而不是事件副本里那条存档引用（spill 只影响事件流副本，guest 拿的是全文）。
            ctx.onTrace?.invoke(
                AgentStep.runSub(
                    outerCallId = tc.id,
                    subCallId = callId,
                    name = name,
                    state = if (AgentStep.isFailureResult(out)) {
                        AgentStep.State.FAILED
                    } else {
                        AgentStep.State.OK
                    },
                    argsRaw = argsJson,
                    result = out,
                    durationMs = subElapsedMs,
                    artifactBaseDir = subBaseDir,
                    presentation = subPresentation,
                ),
            )
            // ★ 2026-12-17 修：PTC 嵌套调用 update_plan 时，旧实现只回文本 + runSub 子步，
            // 绕过顶层 runToolInTurn 的 PLAN 发射点 ⇒ 眼镜没有多行清单、AgentTaskStore 没有任务单。
            // 与顶层直调共用唯一出口 emitPlanUpdate（顶层在 AiMainLoopRunner，本处覆盖 guest 内调用），
            // 两条路径互斥，不会重复发射。
            if (name == com.rokidlab.phone.ai.AgentPlan.TOOL_NAME && !AgentStep.isFailureResult(out)) {
                emitPlanUpdate(session.appContext, argsJson, ctx.userText, ctx.onTrace, turnSid(ctx.turnContext))
            }
            // spill（仅日志副本）：超限时事件记预览+存档引用，guest 仍拿全文。
            // 刻意不做 skipTruncate 白名单（外层直调豁免 load_skill/read_code_file 是因为
            // 模型要基于全文继续工作；嵌套结果模型根本不读，存档纪律对它没有豁免理由）。
            val checkpoint = com.rokidlab.phone.ai.ToolOutputCheckpoint.prepare(
                out, name, ptcArchiveSeq.incrementAndGet(),
            )
            if (checkpoint != null) {
                archiveToolOutput(checkpoint)
                Log.w(
                    TAG,
                    "ptc dispatch $callId output checkpointed: ${checkpoint.rawLength} chars " +
                        "-> tool_outputs/${checkpoint.fileName}",
                )
            }
            ctx.agentTurn?.ptcDispatch(
                parentCallId = tc.id,
                subCallId = callId,
                name = name,
                args = argsJson,
                content = checkpoint?.message ?: out,
                truncated = checkpoint != null,
            )
            out
        }
        val outcome = kotlinx.coroutines.runBlocking {
            com.rokidlab.phone.ai.ptc.PtcEngine.run(guest, bridge.bindings(ctx.ptcToolNames))
        }
        Log.i(TAG, "run_code done: ok=${outcome.ok} timeout=${outcome.timeout} logs=${outcome.logs.size}")
        return com.rokidlab.phone.ai.ptc.PtcRunCode.toolResult(outcome)
    }

    /**
     * 工具执行 + **事件流记录**的唯一包装。
     *
     * 事件流在这里成对落 [ToolCall] / [ToolResult]：一次调用一条、结果一条，
     * callId 配对。于是"调了但没回来"（进程被杀 / 工具卡死）第一次可以被观察到
     * （`AgentSessionStore.orphanToolCalls()`），而改造前它和"调了并成功"
     * 在记录上完全一样（只有一条 `name(args)` 字符串）。
     *
     * ★ 1c 不变式（对齐 DSH ToolCallRecovery）：**事件流里每个 toolCall 必有配对 toolResult**。
     *   常规失败（网络/重试耗尽/策略拦截）都由 [executeToolInTurn] 返回文本，唯一漏配对的
     *   窗口是它自身意外抛出 —— 此时补一条合成 result 再原样上抛：控制流不变（上层照旧按
     *   异常收尾），但事件流不再留孤儿 call（孤儿只该报告进程被杀这类真正无法进程内修复的洞）。
     *
     * 参数与结果都原样落盘（超长由 store 截断并标记）——"它到底传了什么、返回了什么"
     * 是排查工具体系问题时的第一现场。
     *
     * 2026-10-05：从局部 `fun runTool` 原样提为成员方法（隐式捕获转显式入参）。
     */
    internal fun runToolInTurn(
        tc: com.rokidlab.phone.ai.ToolCallInfo,
        agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        ctx: TurnExecContext,
    ): String {
        agentTurn?.toolCall(tc.id, tc.name, tc.arguments)
        val out = try {
            executeToolInTurn(tc, ctx)
        } catch (e: Exception) {
            // 合成 result 文本与 runToolInTurn 其余回填同风格（模型可见、非 UI 文案）
            agentTurn?.toolResult(
                tc.id, tc.name,
                "工具 ${tc.name} 执行异常终止：${e.message ?: e.javaClass.simpleName}",
            )
            throw e
        }
        agentTurn?.toolResult(tc.id, tc.name, out)
        // 能力自动触发（二期）：记本轮工具最终成败。框架硬信号，失败过就不炼（避免把试错写进能力）。
        if (AgentStep.isFailureResult(out)) agentTurn?.markToolFailed(tc.name)
        return out
    }

    /** [runSummaryPhase] 的显式依赖包：原闭包隐式捕获 → 显式入参（2026-11-15 搬迁）。 */
    private class SummaryPhaseDeps(
        val generation: Long,
        val text: String,
        val onTrace: ((AgentStep) -> Unit)?,
        val readOnlyTools: Boolean,
        val budgetExhausted: Boolean,
        val localLight: Boolean,
        val agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        val streamedBuf: StringBuilder,
        val service: com.rokidlab.phone.ai.OpenAiService,
        val execCtx: TurnExecContext,
        val isSuperseded: () -> Boolean,
        val buildMessages: () -> JSONArray,
        val isCodeGenCall: (String, String) -> Boolean,
        val buildTools: (Set<String>) -> MutableList<JSONObject>,
        val artifactBaseDirOf: (String) -> String?,
        val saveCodeArtifact: (String, Boolean) -> List<AgentStep.Artifact>,
        val codeFileTargetOf: (com.rokidlab.phone.ai.ToolCallInfo) -> Pair<String, String>?,
        /** ★ 2a：收尾阶段 effort 覆盖（SUMMARY 阶段映射，见 [ThinkingPolicy.phaseEffort]） */
        val effortOverride: String?,
    )

    /** 收尾阶段会改写的跨边界可变量；调用方在返回后原样抄回闭包局部（行为等价于闭包 var）。 */
    private class SummaryPhaseState(
        var messages: JSONArray,
        var activeTools: MutableList<JSONObject>,
        var assembledToolNames: Set<String>,
        var aiuiMode: Boolean,
        var codeGenUsed: Boolean,
    )

    /**
     * @property interrupted true = 入口已发现被抢占并做完中断仪式，调用方直接退出本轮；
     * @property reply 收尾正文（可为空串：交给定稿链 finalizeCodeGenReply / 最终兜底决定）。
     * @property truncated ★ 1c sticky：收尾阶段任一轮 finish=length（最终结论可能就是被切的
     *   半截）—— 调用方须并入轮级粘滞位 [truncatedThisTurn]，保证截断轮不落 COMPLETED。
     */
    private class SummaryPhaseOutcome(
        val interrupted: Boolean,
        val reply: String,
        val truncated: Boolean = false,
    )

    /**
     * 收尾阶段（summary rounds）：主循环空轮退出后强制模型给出最终结论，仅放行
     * save_code_file 落盘。2026-11-15 从 [sendAiTextViaLink] **逐字搬迁**（行为零变更）：
     * 隐式捕获转显式入参（[SummaryPhaseDeps]），跨边界可变量经 [SummaryPhaseState] 原样带回
     * （genFilesByProject 就地变更、无需回传）。语义契约：轮次上限 [SUMMARY_MAX_ROUNDS]、
     * 入口/轮内双代际检查点、每轮注入收尾引导（策略在 SummaryNudgePolicy）、工具结果走
     * 同一注入隔离出口。正文逐字保留 —— 改行为先补测试，别在搬迁件里顺手改。
     */
    private fun runSummaryPhase(
        deps: SummaryPhaseDeps,
        st: SummaryPhaseState,
        genFilesByProject: LinkedHashMap<String, MutableSet<String>>,
    ): SummaryPhaseOutcome {
        // —— 隐式捕获转显式（别名区）：正文逐字保留原捕获名，与搬迁前语义一致 ——
        val generation = deps.generation
        val text = deps.text
        val onTrace = deps.onTrace
        val readOnlyTools = deps.readOnlyTools
        val budgetExhausted = deps.budgetExhausted
        val localLight = deps.localLight
        val agentTurn = deps.agentTurn
        val streamedBuf = deps.streamedBuf
        val service = deps.service
        val execCtx = deps.execCtx
        val isSuperseded = deps.isSuperseded
        val buildMessages = deps.buildMessages
        val isCodeGenCall = deps.isCodeGenCall
        val buildTools = deps.buildTools
        val artifactBaseDirOf = deps.artifactBaseDirOf
        val saveCodeArtifact = deps.saveCodeArtifact
        val codeFileTargetOf = deps.codeFileTargetOf
        var reply = ""
        var messages = st.messages
        var activeTools = st.activeTools
        var assembledToolNames = st.assembledToolNames
        var aiuiMode = st.aiuiMode
        var codeGenUsed = st.codeGenUsed

        fun writeBackState() {
            st.messages = messages
            st.activeTools = activeTools
            st.assembledToolNames = assembledToolNames
            st.aiuiMode = aiuiMode
            st.codeGenUsed = codeGenUsed
        }


        // 用户已打断或链路已失效：跳过非流式兜底请求，直接放弃
        if (isSuperseded()) {
            Log.i(TAG, "AI summary superseded (gen=$generation, latest=$aiGenSeq), skip final chat")
            agentTurn?.attempt(
                com.rokidlab.phone.ai.session.AttemptOutcome.SUPERSEDED,
                "summary",
            )
            agentTurn?.finish(
                com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED,
                partialReply = streamedBuf.toString(),
            )
            if (!localLight) {
                com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                    session.appContext,
                    turnSid(execCtx.turnContext),
                    com.rokidlab.phone.ai.AgentTaskStore.STATUS_INTERRUPTED,
                    "收尾阶段被新消息打断（可续做）",
                    userText = text,
                )
            }
            // ★ 进「过程」（2026-10-12，P1）：收尾阶段被抢占也不再静默（同轮首检查点）
            onTrace?.invoke(
                AgentStep.framework(
                    "收尾被打断，进度已保存；说「继续」可接着做",
                    id = "superseded_summary",
                )
            )
            // （原地 return@launchAiGeneration 的语义由调用方的 summary.interrupted 分支承接）
            writeBackState()
            return SummaryPhaseOutcome(interrupted = true, reply = "")
        }
        var finalTurn: com.rokidlab.phone.ai.ChatTurn? = null
        // 最近一次注入的收尾引导语正文（2026-10-18 复审修，同 :2013 主循环）
        var injectedNudge: String? = null
        // 总结轮里模型给出的正文。不能用「最后一轮的 content」代替 —— 末轮若只调了工具，
        // content 为空，而前一轮的结论句其实是有效的（旧实现会连它一起丢掉）。
        var summaryText: String? = null
        // 收尾占位是否真的发出去过（决定要不要补一条 summaryDone 结清它）
        var summaryStepShown = false
        // ★ 1c sticky：收尾阶段是否出现过 finish=length（见 [SummaryPhaseOutcome.truncated]）
        var summaryTruncated = false
        // 收尾阶段摘掉出图工具（look_at_view / capture_screen）：总结轮没有
        // takePendingImage 的带图注入链，模型调了只会得到「图片会随本条消息一起交给你」
        // 的空头承诺 —— 图片永不投递，模型极易幻觉描述画面。收尾唯一必要动作是
        // save_code_file 落盘（收尾引导也是这么说的），出图在这里没有任何正当用途。
        activeTools.removeAll { t ->
            val n = t.optJSONObject("function")?.optString("name")
            n != null && n in com.rokidlab.phone.ai.tools.VisionToolProvider.pendingImageTools
        }
        for (retry in 0 until SUMMARY_MAX_ROUNDS) {
            // ★ 2026-10-17 审计修：轮内代际检查点。改造前只有**入口**查一次
            //   isSuperseded —— 用户在那之后叫停/发新消息，收尾轮照跑：
            //   最多 3×120s 的同步请求 + 工具执行全程无检查，期间一直持着
            //   aiSendLock（外层 runBlocking join 在锁内），用户的新消息
            //   全部干等。与轮首检查点（:2038 同款）保持一致。
            //   用 break 不用 return：下方还有 summaryDone 占位结清与
            //   reply 收敛，跳过着会留下一颗永远转圈的点。
            if (isSuperseded()) {
                Log.i(TAG, "AI summary superseded (gen=$generation, latest=$aiGenSeq), skip final chat")
                agentTurn?.attempt(
                    com.rokidlab.phone.ai.session.AttemptOutcome.SUPERSEDED,
                    "summary",
                )
                agentTurn?.finish(
                    com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED,
                    partialReply = streamedBuf.toString(),
                )
                if (!localLight) {
                    com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                        session.appContext,
                        turnSid(execCtx.turnContext),
                        com.rokidlab.phone.ai.AgentTaskStore.STATUS_INTERRUPTED,
                        "收尾阶段被新消息打断（可续做）",
                        userText = text,
                    )
                }
                onTrace?.invoke(
                    AgentStep.framework(
                        "收尾被打断，进度已保存；说「继续」可接着做",
                        id = "superseded_summary",
                    )
                )
                break
            }
            // 每轮都必须注入收尾引导：实测模型会把总结轮额度继续花在「再读一个文件」上，
            // 三轮 content 全空、最后 reply 落到固定兜底文案，用户被告知"无法处理"，
            // 而文件其实已经落盘。只放行 save_code_file —— 收尾阶段唯一必要的工作是落盘，
            // 其余读取类调用纯属浪费轮次；若上一轮仍没给结论，措辞升级为「禁止」。
            // （构造与合并规则抽为 ai/SummaryNudgePolicy 纯策略，语义与测试见彼处。）
            val nudge = com.rokidlab.phone.ai.SummaryNudgePolicy.compose(
                readOnlyTools = readOnlyTools,
                retry = retry,
                budgetExhausted = budgetExhausted,
            )
            com.rokidlab.phone.ai.SummaryNudgePolicy.mergeIntoTail(messages, injectedNudge, nudge)
            injectedNudge = nudge
            finalTurn = try {
                // 总结轮常携带大工具参数/大段代码，deepseek 单次生成可能远超默认 30s：
                // 用 120s 单次（不重试，避免翻倍等待）保证能等到模型产出 save_code_file 调用。
                // ★ 2a：收尾阶段 effort 覆盖 —— auto 档降 low（收尾只给结论，深思考纯烧钱烧
                //   时间）；deep 恒 high（硬地板）；off 档 override 为 null（短路，同构造形态）。
                service.chatTurn(
                    messages, tools = activeTools,
                    readTimeout = CODE_GEN_READ_TIMEOUT_MS, attempts = 1,
                    effortOverride = deps.effortOverride,
                )
            } catch (e: Exception) {
                // 不能静默吞：收尾轮失败时如果只留 contentLen=0，日志里看不出是
                // 「模型没给结论」还是「请求本身被拒」，而那正是本次事故的排查瓶颈
                Log.w(TAG, "summary chatTurn failed: ${e.message}")
                null
            }
            // 成本记账：收尾轮也是真实请求（且常是大 prompt），一并累进本轮
            agentTurn?.recordModelCall(finalTurn?.usage)
            // ★ 1c sticky：收尾轮被截断同样计入轮级粘滞位 —— 最终结论可能就是被切的半截
            if (finalTurn?.finishReason == "length") summaryTruncated = true
            // 先留下正文（模型可能一边调工具一边给结论），再判断是否继续
            finalTurn?.content?.takeIf { it.isNotBlank() }?.let { summaryText = it }
            // ★ 收尾阶段也要进「过程」（2026-10-10）。此前这段跑工具完全静默：
            //   过程卡片停在主循环最后一个 THINKING:OK 上，用户以为已经答完了，
            //   而模型实际上还在最多 [SUMMARY_MAX_ROUNDS] 轮里写着文件
            //   （每轮最长 [CODE_GEN_READ_TIMEOUT_MS]）—— 界面看着空转。
            // 用 [AgentStep.Kind.SUMMARY] 而非 THINKING：这次等待的语义是
            //   「框架在补跑落盘」，不是「模型在想」—— 用 THINKING 会让用户
            //   以为它还在推理，而实际它在写文件。
            if (!finalTurn?.toolCalls.isNullOrEmpty()) {
                onTrace?.invoke(AgentStep.summaryRunning())
                summaryStepShown = true
            }
            // 收尾轮逐轮打点：这一阶段此前没有任何日志，出问题时只能从"没有输出"反推
            Log.i(
                TAG,
                "summary round=$retry/$SUMMARY_MAX_ROUNDS toolCalls=${finalTurn?.toolCalls?.size ?: 0} " +
                    "contentLen=${finalTurn?.content?.length ?: 0} finish=${finalTurn?.finishReason ?: "none"}",
            )
            if (finalTurn == null || finalTurn.toolCalls.isEmpty()) break
            // ★ 收尾轮开场白播报（同主循环口径）：模型在总结阶段的工具轮也可能同时返回
            // 一段开场白（如"好的让我把这些文件一起落盘"），执行工具前先播报。
            val summaryOpener = finalTurn.content?.trim()?.takeIf { it.isNotBlank() && it.length <= 200 }
            if (summaryOpener != null) {
                runCatching { session.sendTtsToGlass(summaryOpener) }
                runCatching {
                    val act = session.appContext as? android.app.Activity
                    act?.runOnUiThread {
                        android.widget.Toast.makeText(session.appContext, summaryOpener, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            // 回填 assistant tool_calls 消息（协议要求原样携带）
            val assistantMsg = JSONObject()
            assistantMsg.put("role", "assistant")
            assistantMsg.put("content", JSONObject.NULL)
            // 思考开启时回传 reasoning_content（同主循环，DeepSeek V4 多轮校验）
            if (finalTurn.reasoning != null) assistantMsg.put("reasoning_content", finalTurn.reasoning)
            val calls = JSONArray()
            finalTurn.toolCalls.forEach { tc ->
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
            // 同步执行本轮工具调用并回填结果（总结轮工具极少，无需并发）
            finalTurn.toolCalls.forEach { tc ->
                // ★ 收尾轮的工具也进「过程」（与主循环同一条通道，见上方说明）。
                //   这是目前**唯一**能看到"文件还在陆续落盘"的地方 ——
                //   收尾最多跑 3 轮、每轮可达 120s，此前这段时间界面完全无反馈。
                val isSumCodeFile = tc.name == ToolRegistry.TOOL_CODE_FILE
                val sumBase = if (isSumCodeFile) null else artifactBaseDirOf(tc.arguments)
                // save_code_file 的产物走专用提取（参数是 project+file，不在通用表里）；
                // 不传的话 tool() 会把含源码正文的原始参数漏进过程行。
                val sumArtifacts = if (isSumCodeFile) {
                    // （搬迁注：函数类型入参不支持具名实参，原 `succeeded = false` 转位置传参，语义不变）
                    saveCodeArtifact(tc.arguments, false)
                } else {
                    null
                }
                onTrace?.invoke(
                    AgentStep.tool(
                        tc.id, tc.name, AgentStep.State.RUNNING,
                        argsRaw = tc.arguments, artifactBaseDir = sumBase,
                        artifacts = sumArtifacts,
                        presentation = ToolRegistry.presentationOf(tc.name),
                    )
                )
                val sumT0 = android.os.SystemClock.elapsedRealtime()
                // ★ 2026-10-17 审计修：工具执行前的代际检查点（与串行泳道
                //   :2890 同款）。收尾轮的工具此前完全没有这道守卫 ——
                //   用户叫停后 save_code_file（LOCAL 档、无确认）照旧落盘，
                //   事件流记 COMPLETED 而回复被外层丢弃（三边都对不上）。
                val sumSuperseded = isSuperseded()
                val out = if (sumSuperseded) {
                    // ★ 1c（对齐 DSH appendSkippedToolCall / ABORTED_BEFORE_DISPATCH）：被抢占
                    //   跳过的调用必须补"call + 合成 result"成对事件 —— 下方回填 messages 的
                    //   空头结果是**临时态**（turn 结束即弃），事件流才是权威时间线；缺了它，
                    //   "已向模型宣布"与"实际做了什么"对不上账（连 orphanToolCalls 都看不见，
                    //   因为 call 事件根本没落）。
                    val abortedNote = "（任务已被用户中止，本步骤未执行）"
                    agentTurn?.toolCall(tc.id, tc.name, tc.arguments)
                    agentTurn?.toolResult(tc.id, tc.name, abortedNote)
                    abortedNote
                } else {
                    runToolInTurn(tc, agentTurn, execCtx)
                }
                onTrace?.invoke(
                    AgentStep.tool(
                        tc.id,
                        tc.name,
                        when {
                            sumSuperseded -> AgentStep.State.FAILED
                            AgentStep.isFailureResult(out) -> AgentStep.State.FAILED
                            else -> AgentStep.State.OK
                        },
                        argsRaw = tc.arguments,
                        result = out,
                        durationMs = android.os.SystemClock.elapsedRealtime() - sumT0,
                        artifactBaseDir = sumBase,
                        artifacts = if (isSumCodeFile) {
                            saveCodeArtifact(tc.arguments, out.startsWith("已生成"))
                        } else {
                            null
                        },
                        presentation = ToolRegistry.presentationOf(tc.name),
                    )
                )
                // 兜底排水：schema 已摘但模型凭记忆复述出图工具名时仍会真执行 ——
                // ThreadLocal 里的图必须取走（否则滞留到同线程后续轮），并把空头承诺
                // 纠正成明确的事实，防止模型幻觉描述画面
                val outWithDrain = if (tc.name in com.rokidlab.phone.ai.tools.VisionToolProvider.pendingImageTools) {
                    val drained = com.rokidlab.phone.ai.tools.VisionToolProvider.takePendingImage()
                    if (drained != null) {
                        out + "\n（系统更正：收尾阶段无法携带图片，这张图已被丢弃。请不要再调用拍照/截屏工具，直接用文字给出最终结论。）"
                    } else out
                } else out
                if (tc.name == ToolRegistry.TOOL_CODE_FILE) {
                    codeGenUsed = true
                    if (out.startsWith("已生成")) {
                        codeFileTargetOf(tc)?.let { (p, f) ->
                            genFilesByProject.getOrPut(p) { LinkedHashSet() }.add(f)
                        }
                    }
                }
                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", tc.id)
                    // 同一处注入隔离出口（与主工具循环一致）
                    put(
                        "content",
                        com.rokidlab.phone.ai.UntrustedContent.wrap(
                            ToolRegistry.contentTrustOf(tc.name), tc.name, outWithDrain,
                        ),
                    )
                })
            }
            // 兜底总结轮同样支持进入 AIUI 精简工具子集（省 session.token），下一轮重试即生效
            if (!readOnlyTools && !aiuiMode && finalTurn.toolCalls.any { isCodeGenCall(it.name, it.arguments) }) {
                aiuiMode = true
                activeTools = buildTools(ToolRegistry.SESSION_AIUI_DOMAINS)
                assembledToolNames = ToolRegistry.namesOf(activeTools)
                // 同主循环 :2244 —— 只换工具表不重建 messages，下一轮的 system
                // 仍带切换前的全量 has() 闸门，引导模型去调已摘域的工具。
                //
                // ⚠️ 2026-10-09 修正：此处原先是无条件重建，且原注释写着
                // 「buildMessages 从 agentTurn.historyForRequest() 重建、不自引用，
                //  所以在这里重建不会丢掉本轮刚注入的图片消息」—— **与事实相反**：
                // 多模态图片只存在于 messages（事件流只存文本，不存 base64），
                // 而上面几行刚把工具结果 put 进 messages，重建会把它们一并冲掉。
                // 闸门与主循环一致：仅在本轮无工具调用时重建。
                //
                // ⚠️ 2026-10-17 审计备注（**死分支**，不是疏漏）：外层进入条件
                //   `finalTurn.toolCalls.any { isCodeGenCall(...) }` 已经保证
                //   本轮工具调用非空（且 :3505 的 break 也挡在更前面），
                //   所以这个 `isEmpty()` 分支当前永不可达，实际恒走 else。
                // 保留它的理由：① 与主循环 :3232 保持同构，两边对照时不至于
                //   误以为"一边漏了重建"；② 万一将来外层条件放宽成按**意图**
                //   切换（不再依赖本轮真的发出调用），重建判据仍然正确，
                //   不必重新推导一遍"什么时候才能重建"。
                if (finalTurn.toolCalls.isEmpty()) {
                    messages = buildMessages()
                    Log.i(TAG, "aiuiMode on (final chat): tools switched to SESSION_AIUI_DOMAINS (${activeTools.size}), messages rebuilt")
                } else {
                    Log.i(TAG, "aiuiMode on (final chat): tools switched to SESSION_AIUI_DOMAINS (${activeTools.size}), messages NOT rebuilt (in-flight tool results)")
                }
            }
        }
        // 收尾结束：结清那条「收尾中」占位（同 key 覆盖，不需要单独的收尾调用）。
        // ⚠️ **无论有没有产物都要结清** —— 收尾轮 break 有多条出口
        // （无工具调用 / 用完 SUMMARY_MAX_ROUNDS / 请求失败），
        // 漏一条就留下一颗永远转圈的点。
        if (summaryStepShown) {
            onTrace?.invoke(
                AgentStep.summaryDone(genFilesByProject.values.sumOf { it.size })
            )
        }
        // 全程没有正文时先留空，交给下方 finalizeCodeGenReply / 最终兜底决定。
        // 不能在这里就填固定兜底文案：那串文案只有 23 字符、也不像代码，
        // finalizeCodeGenReply 会把它当「模型给出的正常结论句」原样保留，
        // 从而丢掉真正的权威结论 —— 实测表现为「文件已落盘却回报无法处理」。
        reply = summaryText.orEmpty()

        writeBackState()
        return SummaryPhaseOutcome(interrupted = false, reply = reply, truncated = summaryTruncated)
    }

    /** 冻结装配面常驻名：Tier0 ∪ 会话累计集 ∪ domain: 标记展开。从装配段局部提升为成员，
     * 因主循环 expand_domain 分支仍调用它（Step 2a 逐字搬运）。 */
    internal fun residentNames(): Set<String> {
        val domainTools = pickedToolHistory
            .filter { it.startsWith(com.rokidlab.phone.ai.tools.ExpandDomainToolProvider.DOMAIN_MARKER_PREFIX) }
            .flatMap {
                ToolRegistry.entriesInDomain(
                    it.removePrefix(com.rokidlab.phone.ai.tools.ExpandDomainToolProvider.DOMAIN_MARKER_PREFIX),
                ).map { e -> e.name }
            }
        return com.rokidlab.phone.ai.ToolIntentRouter.TIER0_CORE_TOOLS + pickedToolHistory + domainTools
    }

    



    internal fun sendAiTextViaLink(
        link: CXRLink?,
        text: String,
        onResult: ((Boolean, String?) -> Unit)?,
        onReply: ((String) -> Unit)? = null,
        contextText: String? = null,
        interruptOfficialFirst: Boolean = false,
        skipTtsAudioFinished: Boolean = false,
        /** 是否在眼镜端重发用户问题（ASR_Result）：语音唤醒链路中官方已显示提问，传 false 避免重复 */
        showAsrResult: Boolean = true,
        /** 眼镜端是否已本地接管显示（KeyButtonService 在 ASR_End 后已本地打开会话并显示提问）：
         *  为 true 时下行只发 DeepSeek 回复（TTS_Result + tts_play），跳过 KeyDown/open/ASR_Result/ASR_End。
         *  ⚠️ 别给它补发 KeyDown/open：实测会让 Lab 回复「有声音没文字」（见 sendAiTextViaLink 步骤0 注释）。 */
        localTakeover: Boolean = false,
        /** 附加指令：注入 system 提示词控制回答方式（如「只显示答案」「给出解题步骤」） */
        instruction: String? = null,
        /** 是否记录到 Agent 会话记忆（多轮上下文）。拍照答题等一次性场景传 false */
        recordHistory: Boolean = true,
        /** AI 回复流式增量回调（每个 content delta），用于 UI 边生成边显示；眼镜 TTS 仍整段发送 */
        onDelta: ((String) -> Unit)? = null,
        /** 发起时的代际号（sendAiTextMessage 入口抢占）。期间若有更新的代际进入（用户打断），本请求应放弃 */
        generation: Long,
        /** 只读模式（见 sendAiTextMessage 同名参数）：只装配只读工具，禁用 AIUI 子集切换 */
        readOnlyTools: Boolean = false,
        /**
         * Agent 过程回调（思考 / 工具调用），见 [com.rokidlab.phone.ai.AgentStep]。
         * 放在**最后一个参数**是为了让既有位置调用点无需改动。
         */
        onTrace: ((com.rokidlab.phone.ai.AgentStep) -> Unit)? = null,
        /**
         * 多模态图像（base64，不含 `data:` 前缀），语义见 [sendAiTextMessage] 的同名参数。
         * 同样挂在末尾：既有位置调用点加上它只是多一个尾参。
         */
        imageBase64: String? = null,
        /**
         * **本会话的附加提示词**（用户在会话设置里为该会话单独指定；null = 没设）。
         *
         * 加在参数表**末尾**是刻意的：既有调用点大量使用位置参数，插在中间会静默错位。
         * 语义是**追加**到全局人设之后（见 `OpenAiService.buildSystemMessage`），不是替换。
         */
        sessionPrompt: String? = null,
        /**
         * **本轮渲染面端口**（4a-1）：token 计量/总闸/产物文件卡的输出通道。
         * null = UI 泳道默认实现（写 `ChatStateHolder`，与改造前行为逐字一致）；
         * headless 泳道（4a-2/4a-3）传 [com.rokidlab.phone.ai.session.AgentTurnSurface.QUIET]
         * 或自有实现（落事件流/通知栏）——内核不再直依赖 UI 状态持有器。
         */
        surface: com.rokidlab.phone.ai.session.AgentTurnSurface? = null,
        /**
         * **本轮会话上下文**（4a-2）：headless 泳道注入，语义见
         * [com.rokidlab.phone.ai.session.AgentTurnContext]；
         * null = UI 泳道（内核读点回退全局单例，行为与改造前逐字一致）。
         */
        turnContext: com.rokidlab.phone.ai.session.AgentTurnContext? = null,
    ) {
        // 串行化所有 AI 下行发送：聊天发送 / ASR push / 文件轮询 / SDK 上行多个并发入口
        // 在 WiFi 稳定连接时全部命中快速路径，同一 CXRLink 并发 sendCustomCmd 会与
        // session.cleanup() 的 disconnect 产生竞态（SDK native 崩溃）。加锁保证同一时刻只有
        // 一条 AI 下行链路执行，并在发送过程中持续校验 link 有效性。
        synchronized(aiSendLock) {
        // 本机模式（link == null）：没有眼镜可校验，跳过链路有效性检查
        val phoneOnly = link == null
        if (link != null && !abortAiSendIfLinkInvalid(link, onResult)) return
        // 排队期间已有更新的请求进入（用户再次说话/发消息）：本请求作废，让出链路并复位调用方，
        // 避免过期任务抢到锁后继续跑多轮工具（用户新请求正在等待接管）
        if (generation != aiGenSeq) {
            Log.i(TAG, "sendAiTextViaLink superseded by newer request, abort (gen=$generation != latest=$aiGenSeq)")
            session.mainHandler.post {
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, null)
            }
            return
        }
        session.onBusyChanged(true)
        // 来源落值必须在 bumpAiGen 之后、生成体启动之前：眼镜侧 abort 守卫据此判断
        // 「当前轮是不是眼镜发起的」。快/慢路都走本入口，link 就是本轮实际派发的链路。
        activeGenFromGlasses = link != null


        // ★ 本轮渲染面端口（4a-1）：null = UI 泳道默认装配（写 ChatStateHolder，行为不变）。
        //   内核对 UI 状态持有器的直写点（token 总闸/实时计量/产物文件卡）全部经此转发，
        //   headless 泳道传 QUIET 时这些输出天然跳过，不再写进没人看的全局 Compose 状态。
        val turnSurface =
            surface ?: com.rokidlab.phone.ai.session.AgentTurnSurface(
                onTokenCap = { cap ->
                    com.rokidlab.phone.store.ChatStateHolder.setLiveTokenCap(cap)
                },
                onTokenTotal = { total ->
                    com.rokidlab.phone.store.ChatStateHolder.setLiveTokens(total)
                },
                onArtifactFile = { proj, rel, mirror ->
                    // ★ 工具循环线程不是主线程：文件卡要写 Compose 状态列表，
                    //   统一切回主线程（[ChatStateHolder.runOnMain] 是唯一入口）
                    com.rokidlab.phone.store.ChatStateHolder.runOnMain {
                        com.rokidlab.phone.store.ChatStateHolder.addFile(
                            isUser = false,
                            path = mirror.absolutePath,
                            name = "$proj/$rel",
                            chars = mirror.length().toInt(),
                        )
                    }
                },
            )

        try {
        // ===== 步骤-1: （可选）先打断官方乐奇会话 =====
        // ⚠️ 2026-09-17 实测：这条**入站** `Exit` 到了官方只会走 `AIExitHandler.handle`，
        // 官方**不会** dismissAiDialog / clearData（真机判据：14:15:13.417 有 AIExitHandler，
        // 但直到 14:15:38 官方自身超时才出现 clearData）。更糟的是它把官方置为「已退出」态，
        // 之后 Lab 的 TTS_Result 只播声音、不再进 UI（`TtsResultHandler` 有日志但气泡不更新）
        // ⇒ 用户看不到 Lab 回复。故眼镜语音链路（localTakeover）暂时**不发**这条；
        // 待找到真正能清空官方内容又不影响 Lab 渲染的手段再启用。
        val runOfficialInterrupt: () -> Unit = {
            // 本机模式没有眼镜可打断：link == null 时整段跳过（否则会在此处 NPE/编译不过）
            if (interruptOfficialFirst && !localTakeover && link != null) {
                val exitCaps = Caps()
                exitCaps.write("Exit")
                val exitResult = link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, exitCaps)
                Log.i(TAG, "sendCustomCmd(Ai, Exit) interrupt official -> $exitResult")
                Thread.sleep(300)
            }
        }

        // ===== 步骤3 提前并行：后台线程调用 AI 获取回复（与下行显示并行，省 1.5~2s）=====
        // 支持工具调用（function calling）：AI 可自主决定调用本地能力（如知识库检索），
        // 执行结果回填后再生成最终回复；最终回复照常走下方 TTS 链路到眼镜显示并语音播报。
        // 生成期间「应放弃」判定：
        //   1) 代际被更新请求抢占（用户再次说话/发消息）；
        //   2) 链路**彻底消失**（session.cxrLink == null，眼镜真的断了）—— 继续空跑没有意义。
        // ⚠️ 不再用「link 对象身份」判定（2026-12-10 真机事故）：投屏会把 MainActivity 拉回前台并
        //    重建会话，session.cxrLink 被换成新实例，身份比对会把「健康的重建」误判成「被替换/断开」，
        //    于是投屏刚成功、后续步骤还没做就整轮 abort（日志：gen==latest 却 superseded）。
        //    链路被重建但可用时应继续；下行发送处会重绑到当前有效链路（见「步骤4」前的 outLink）。
        // ⚠️ 本机模式（link == null）第 2 条自然不成立。
        val isSuperseded: () -> Boolean = {
            generation != aiGenSeq || (link != null && session.cxrLink == null)
        }

        // 本地轻量会话标志（catch 分支也要用，故提到 try 外；try 内算出后回填）
        var localLightMode = false
        val replyRef = java.util.concurrent.atomic.AtomicReference<String>("")
        // ★ 2026-10-17 审计修：带图请求被服务端拒绝（4xx，最常见是模型不认 image_url）时
        //   不打失败文案、不走 onReply —— 把"图被拒"信号交回调用方（拍照答题）回退 OCR。
        //   改造前这条路径回一句「AI 拒绝了这个请求（HTTP 400）」，与 PhotoQuizFlow
        //   注释承诺的"自动回退 OCR"正面相悖（用户拿不到答案）。
        val visionRejectedRef = java.util.concurrent.atomic.AtomicBoolean(false)
        // 暂停命中标志（2026-11-22）：生成体在轮边界消费 pauseRequested 时置位，
        // 外层下行段据此跳过回复下发（暂停没有"回复"可下行）。与 visionRejectedRef 同款：
        // 本调用的局部可变状态，只被生成协程写、外层读一次。
        val pauseHitRef = java.util.concurrent.atomic.AtomicBoolean(false)
        // 新调用开始即复位暂停请求：requestPause 只在生成期间有意义（UI 的暂停入口
        // 只在生成中可见），防的是"请求落空后标志滞留 → 下一轮开场即自暂停"
        pauseRequested = false
        // 生成体（2026-10-02 协程化）：原先是一个 namedThread 裸线程，抢占要等它跑到
        // 下一个代际检查点才能退出；现在交给 [launchAiGeneration] 跑进结构化并发 +
        // runInterruptible —— 被抢占/打断时 cancel 当场转化为线程中断，
        // 阻塞在 OkHttp 网络读上的生成立刻退出（不再白等一个 readTimeout）。
        // ⚠️ body 必须以**尾 lambda** 形式传给函数（K2 禁止对赋值给 val 的 lambda 做
        // 标签 return，原 return@namedThread 之所以合法正是"函数实参的尾 lambda"形态）
        val deepSeekJob = launchAiGeneration(generation) {
            val tGenStart = System.currentTimeMillis()
            // 本轮的事件流记录句柄（null = 不记录：拍照答题 recordHistory=false / 记忆开关关闭 /
            // 会话尚未绑定）。提到 try 外是为了让 catch 分支也能收尾本轮 —— 否则被打断/失败的轮
            // 会永远停在只有 TurnStart 的半轮状态。
            var agentTurn: com.rokidlab.phone.ai.session.AgentTurn? = null
            // ★ 本轮**已推给 UI 的增量正文**（2026-10-09，被打断时落盘用）。
            // 改造前这半截内容只存在于屏幕气泡里，事件流中一条 assistant 都没有 ——
            // 用户看得见 AI 说到一半，说「继续」时模型却不知道自己说过什么。
            //
            // ⚠️ 声明必须与 [agentTurn] 同级（在 try **之外**）：catch 分支里也要读它
            // （异常导致的打断同样要落半截），放在 try 内则 catch 处不可见。
            val streamedBuf = StringBuilder()
            // 本轮思考全文（跨工具步骤累计；与每步的 reasoningBuf 不是一回事）：
            // 收尾时落到 AssistantMessage.reasoning，供下一轮按模型能力回灌。
            val turnReasoning = StringBuilder()
            // 本轮会话 id（任务检查点按会话隔离：跨会话互不注入、互不可清）。
            // 与 agentTurn 同级提到 try 之外：catch 里的收尾（handleGenerationException）也要按会话记。
            val taskSid = turnSid(turnContext)
            try {
                val prepared = prepareAgentTurn(
                    AgentTurnPrepareDeps(
                        text = text,
                        contextText = contextText,
                        instruction = instruction,
                        imageBase64 = imageBase64,
                        sessionPrompt = sessionPrompt,
                        readOnlyTools = readOnlyTools,
                        recordHistory = recordHistory,
                        turnContext = turnContext,
                        phoneOnly = phoneOnly,
                        localTakeover = localTakeover,
                        onTrace = onTrace,
                        replyRef = replyRef,
                        isSuperseded = isSuperseded,
                        turnSurface = turnSurface,
                        agentTurn = agentTurn,
                    ),
                ) ?: return@launchAiGeneration
                agentTurn = prepared.agentTurn
                localLightMode = prepared.localLightMode
                val localBase = prepared.localBase
                val thinkMode = prepared.thinkMode
                val effortCeiling = prepared.effortCeiling
                val complexity = prepared.complexity
                var actionRoundCap = prepared.actionRoundCap
                var readonlyRoundCap = prepared.readonlyRoundCap
                val loopCeiling = prepared.loopCeiling
                val route = prepared.route
                val service = prepared.service
                val longTermOn = prepared.longTermOn
                val localLight = prepared.localLight
                val groupToolScope = prepared.groupToolScope
                val tokenBudget = prepared.tokenBudget
                val budgetNote = prepared.budgetNote
                val execCtx = prepared.execCtx
                var fastPathActive = prepared.fastPathActive
                var routedToolNames = prepared.routedToolNames
                var menuModeActive = prepared.menuModeActive
                var menuProbeActive = prepared.menuProbeActive
                val buildTools = prepared.buildTools
                var subsetNote = prepared.subsetNote
                var activeTools = prepared.activeTools
                var assembledToolNames = prepared.assembledToolNames
                val buildMessages = prepared.buildMessages
                var messages = prepared.messages
                val isCodeGenCall = prepared.isCodeGenCall
                val agentSession = com.rokidlab.phone.ai.AgentSessionManager

                var reply = ""
                // 每轮开头会 `streamedBuf.setLength(0)`（见工具循环首行）——
                // 跨轮累积会把多段不相干的话拼成一段假正文（工具轮 content 通常为空）。
                // 本轮是否出现过工具调用（含快路升级）：收尾时写入 lastTurnHadToolCalls
                // 观测位（2026-09-29 第六轮起它不再拦截三层装配，仅作日志观测）
                var turnUsedTools = false
                // 本轮实际调用过的工具所属的域（2026-10-15 Phase 1，观测域桶数据源）：
                // 收尾落账给 lastTurnDomains，供下一轮续做按"动过手的能力"装配。
                val turnDomains = LinkedHashSet<String>()
                // 连续空轮计数：空轮 = 既无工具调用也无正文，说明模型在"只思考不出手"。
                // 实测每轮空转 60-75s，若放任空轮到预算用尽要数分钟，用户侧表现就是"一直等待回复"。
                var emptyRounds = 0
                // 上一轮是否被 max_tokens 截断（finish_reason=length）：截断会造成空轮或半截工具参数。
                // 空轮引导语必须点明"被截断了、请拆小再发"，否则模型以为自己没出手，会原样重试同样大的内容。
                var truncatedLastRound = false
                // ★ 1c sticky（对齐 DSH "max-tokens is sticky: once any step hits the ceiling,
                //   later steps that complete normally must not downgrade the turn outcome"）：
                //   本轮**任何一次**模型调用被截断就置位、永不复位 —— 后续轮恢复正常、最终给出
                //   看似完整的回复，也**不得把轮终态降级成 COMPLETED**。截断是"这轮的产出被动过
                //   刀"的轮级事实，粘滞位保证它不被漂亮的收尾掩盖（与 truncatedLastRound 的
                //   瞬态语义互补：那个只服务紧邻空轮的引导语）。
                var truncatedThisTurn = false
                // 最近一次注入的空轮引导语正文（2026-10-18 复审修）：tail 若已是引导语
                // （连续空轮），先剥旧的再并新的，防止引导语在 user 消息里层层堆积。
                var injectedNudge: String? = null
                // AIUI 生成场景标志：命中 load_skill(aiui-dev)/save_code_file 后置位，并把 tools 切到
                // 精简 AIUI 子集（SESSION_AIUI_DOMAINS），仅切换一次
                var aiuiMode = false
                // AIUI/代码生成回合收敛标记：本轮是否执行过 save_code_file，是则最终回复只允许简短结论
                var codeGenUsed = false
                // 记录各项目成功生成的源文件（project -> 文件名集合），供收敛时生成权威结论
                val genFilesByProject = LinkedHashMap<String, MutableSet<String>>()
                // 轮次预算分账（详见 MAX_READONLY_ROUNDS 注释）：只读轮（查资料）与动作轮（落盘/装机等）
                // 各自独立计数，避免 AIUI 任务的勘察把落盘额度吃光。混合轮按动作轮计费。
                var readOnlyRounds = 0
                var actionRounds = 0
                // 轮次预算是否已触顶（触顶后收尾引导要如实告知"预算用完"，而不是笼统收尾）
                var budgetExhausted = false
                // tokenBudget 的创建在上下文装配期（预算文案要读同一个实例，见上方注释）。
                // 新一轮开始：清掉上一轮的实时 token 计数（过程卡在生成中才会重新显示）
                //   4a-1：经本轮渲染面端口转发（UI 泳道写 ChatStateHolder，行为不变）
                turnSurface.onTokenTotal?.invoke(null)
                var tokenExhausted = false
                var burnedHotStop = false
                // ★ 2d 任务级跨段 token 总闸：单轮总闸（tokenBudget.shouldStop）的生命周期 =
                //   **一次回答**；用户说「继续」新开实例累计清零 —— "无限继续"等于无限预算。
                //   本闸的累计跨多次「继续」（基线存任务快照 tokenSpent），触顶不再自动续做、
                //   终态并入 BUDGET_TOKEN（"别烧钱"同语义）。手动兜底值经
                //   session.aiConfig.getTaskTokenCap()（0 = 回落按窗口派生）。
                var taskTokenExhausted = false
                val taskTokenCap = com.rokidlab.phone.ai.compaction.TokenBudget.taskLevelCap(
                    session.aiConfig.getTaskTokenCap(),
                    route.capabilities.contextWindow,
                )
                val taskSpentBase =
                    com.rokidlab.phone.ai.AgentTaskStore.taskTokenSpent(session.appContext, taskSid)
                if (taskTokenCap > 0) {
                    Log.i(TAG, "task-level token cap = $taskTokenCap (baseline=$taskSpentBase)")
                }
                // ★ 2d：上一回答已把任务累计顶满（用户说「继续」接续而来）→ 预置触顶位，
                //   工具循环首轮直接短路（不发请求），收尾说明如实告知任务预算已尽
                if (taskTokenCap > 0 && taskSpentBase >= taskTokenCap) {
                    taskTokenExhausted = true
                    Log.i(
                        TAG,
                        "task token cap already reached before loop " +
                            "(baseline=$taskSpentBase >= cap=$taskTokenCap)",
                    )
                }
                // 已自动续做次数（分账额度触顶后自动再开一段，见 MAX_AUTO_CONTINUES）
                var autoContinues = 0
                // 计划驱动续做次数（todo 驱动重入，见 MAX_PLAN_CONTINUES）：模型给出"收尾"回复
                // 但活跃计划仍有未完成步骤时，注入剩余步骤清单拉回来继续干
                var planContinues = 0
                // ★ 内部标记（[NEED_TOOLS]/[TOOLS]）的**本轮升级次数**（2026-10-09，P0-1）。
                // 为什么必须显式计数：升级分支原先只靠 `probeMode` 这个**瞬时布尔**判定
                // （升级后 fastPath/routed/menu 全被清空 ⇒ probeMode=false ⇒ 第二个标记无人接管 ⇒
                // 直接当正文播给用户）。布尔表达不了"已经升级过几次"，计数才可以。
                var markerUpgrades = 0
                // 本轮是否出现过"标记未产出"（供终态判定 TurnEndReason 用，见下方收尾）
                var markerLeakSeen = false
                // ★「诉求—动作」对齐检查（2026-10-09，P0-6）：本轮是否调用过**有副作用**的工具
                // （落盘/装机/拨号/建日程…）。用来发现"用户要改，agent 却只读了一圈"这种假成功
                // —— gps-live 案 T2~T7 共 37 次工具调用、**0 次写操作**，用户说的却是"修"和"重写"。
                var actionToolUsed = false
                // ★ 诉求漂移提醒只发一次（2026-10-12，补 intent_mismatch）：本轮已就
                // git clone 外部仓库提醒过模型 ⇒ 后续同类调用不再重复注入。
                var driftNoted = false
                // 该检查是否已触发过（只自问一次，防死循环）
                var intentAlignChecked = false
                // 下一轮是否强制工具调用（tool_choice=required）：计划续做轮置位，
                // 模型真的出手调工具后复位 —— 防止续做轮又出一轮"总结性空谈"
                var forceToolChoice = false
                // 上下文溢出恢复次数（compaction 接缝的 CONTEXT_OVERFLOW 入口）。
                // 有界（[MAX_OVERFLOW_RECOVERIES] 次）且**无进展不重试**（见 catch 内的判据）：
                // 改造前是"只允许一次"的布尔位，但那次重试是无条件的 —— 历史已压到最小、
                // 超限真因是固定开销时，照样原样再发一次必然被拒的请求（白烧 30~120s，
                // 还把真实原因埋进第二次失败里）。对齐 DSH overflow 恢复的两条纪律：
                // 重试预算 + durable-progress 才 retry。
                var overflowAttempts = 0
                // 工具循环：支持多步任务（先查时间再设定时等），同时防止模型反复请求工具导致死循环
                // ★ 2c：上限 = loopCeiling（异常检测器）。跑满即预算推导异常（见循环出口）。
                var loopRanOut = false
                // 3b：工具输出存档的序号源（存档文件名确定性要求单调；注入而非组件内取时钟）
                var archiveSeq = 0L
                val loopSt = AgentLoopState(
                    actionRoundCap = actionRoundCap,
                    readonlyRoundCap = readonlyRoundCap,
                    fastPathActive = fastPathActive,
                    routedToolNames = routedToolNames,
                    menuModeActive = menuModeActive,
                    menuProbeActive = menuProbeActive,
                    subsetNote = subsetNote,
                    activeTools = activeTools,
                    assembledToolNames = assembledToolNames,
                    messages = messages,
                    reply = reply,
                    turnUsedTools = turnUsedTools,
                    emptyRounds = emptyRounds,
                    truncatedLastRound = truncatedLastRound,
                    truncatedThisTurn = truncatedThisTurn,
                    injectedNudge = injectedNudge,
                    aiuiMode = aiuiMode,
                    codeGenUsed = codeGenUsed,
                    readOnlyRounds = readOnlyRounds,
                    actionRounds = actionRounds,
                    budgetExhausted = budgetExhausted,
                    tokenExhausted = tokenExhausted,
                    taskTokenExhausted = taskTokenExhausted,
                    burnedHotStop = false,
                    autoContinues = autoContinues,
                    planContinues = planContinues,
                    markerUpgrades = markerUpgrades,
                    markerLeakSeen = markerLeakSeen,
                    actionToolUsed = actionToolUsed,
                    driftNoted = driftNoted,
                    intentAlignChecked = intentAlignChecked,
                    forceToolChoice = forceToolChoice,
                    overflowAttempts = overflowAttempts,
                    loopRanOut = loopRanOut,
                    archiveSeq = archiveSeq,
                )
                val loopResult = runAgentLoop(
                    AgentLoopDeps(
                        text = text,
                        generation = generation,
                        link = link,
                        onDelta = onDelta,
                        instruction = instruction,
                        turnContext = turnContext,
                        readOnlyTools = readOnlyTools,
                        onTrace = onTrace,
                        replyRef = replyRef,
                        pauseHitRef = pauseHitRef,
                        agentTurn = agentTurn,
                        isSuperseded = isSuperseded,
                        turnSurface = turnSurface,
                        streamedBuf = streamedBuf,
                        turnReasoning = turnReasoning,
                        localBase = localBase,
                        thinkMode = thinkMode,
                        effortCeiling = effortCeiling,
                        complexity = complexity,
                        loopCeiling = loopCeiling,
                        service = service,
                        longTermOn = longTermOn,
                        localLight = localLight,
                        groupToolScope = groupToolScope,
                        tokenBudget = tokenBudget,
                        budgetNote = budgetNote,
                        execCtx = execCtx,
                        buildTools = buildTools,
                        buildMessages = buildMessages,
                        isCodeGenCall = isCodeGenCall,
                        turnDomains = turnDomains,
                        genFilesByProject = genFilesByProject,
                        taskTokenCap = taskTokenCap,
                        taskSpentBase = taskSpentBase,
                    ),
                    loopSt,
                )
                if (loopResult.exitTurn) return@launchAiGeneration
                actionRoundCap = loopSt.actionRoundCap
                readonlyRoundCap = loopSt.readonlyRoundCap
                fastPathActive = loopSt.fastPathActive
                routedToolNames = loopSt.routedToolNames
                menuModeActive = loopSt.menuModeActive
                menuProbeActive = loopSt.menuProbeActive
                subsetNote = loopSt.subsetNote
                activeTools = loopSt.activeTools
                assembledToolNames = loopSt.assembledToolNames
                messages = loopSt.messages
                reply = loopSt.reply
                turnUsedTools = loopSt.turnUsedTools
                emptyRounds = loopSt.emptyRounds
                truncatedLastRound = loopSt.truncatedLastRound
                truncatedThisTurn = loopSt.truncatedThisTurn
                injectedNudge = loopSt.injectedNudge
                aiuiMode = loopSt.aiuiMode
                codeGenUsed = loopSt.codeGenUsed
                readOnlyRounds = loopSt.readOnlyRounds
                actionRounds = loopSt.actionRounds
                budgetExhausted = loopSt.budgetExhausted
                tokenExhausted = loopSt.tokenExhausted
                taskTokenExhausted = loopSt.taskTokenExhausted
                burnedHotStop = loopSt.burnedHotStop
                autoContinues = loopSt.autoContinues
                planContinues = loopSt.planContinues
                markerUpgrades = loopSt.markerUpgrades
                markerLeakSeen = loopSt.markerLeakSeen
                actionToolUsed = loopSt.actionToolUsed
                driftNoted = loopSt.driftNoted
                intentAlignChecked = loopSt.intentAlignChecked
                forceToolChoice = loopSt.forceToolChoice
                overflowAttempts = loopSt.overflowAttempts
                loopRanOut = loopSt.loopRanOut
                archiveSeq = loopSt.archiveSeq
                if (loopRanOut) {
                    Log.w(
                        TAG,
                        "loop ceiling ($loopCeiling) reached without account-budget trigger " +
                            "(action=$actionRounds/$actionRoundCap, readonly=$readOnlyRounds/$readonlyRoundCap) " +
                            "-- budget derivation anomaly, treating as exhausted",
                    )
                    budgetExhausted = true
                }
                // ★ 2d：本回答增量并入任务级累计（统一一次落账，实时触顶判定走内存基线）。
                //   无任务槽位/已完成/过期的调用在 chargeTokens 内部跳过（闲聊不计入）。
                if (tokenBudget.total > 0) {
                    com.rokidlab.phone.ai.AgentTaskStore.chargeTokens(
                        session.appContext, taskSid, tokenBudget.total,
                    )
                }
                // 工具轮预算用尽或某轮空返回，仍无最终回复：必须先带 tools 再请求一次强制生成总结。
                // AIUI/代码生成回合模型可能仍需调 save_code_file 等工具落盘；摘掉工具会导致它只能
                // 把源码当纯文本输出、随后被 finalizeCodeGenReply 收敛丢弃（“生成卡死/白耗”根因）。
                // 收尾阶段最多 SUMMARY_MAX_ROUNDS 轮，每轮都注入收尾引导强制模型给出结论。
                // 收尾阶段（summary rounds）整体搬为成员 [runSummaryPhase]（2026-11-15 逐字搬迁，行为零变更）：
                // 入口被抢占的「中断仪式」在成员内自查完成（原地 return@launchAiGeneration 的语义由
                // summary.interrupted 分支承接）；可变状态经 [SummaryPhaseState] 原样抄回。
                if (reply.isBlank()) {
                    val summaryState = SummaryPhaseState(
                        messages = messages,
                        activeTools = activeTools,
                        assembledToolNames = assembledToolNames,
                        aiuiMode = aiuiMode,
                        codeGenUsed = codeGenUsed,
                    )
                    val summary = runSummaryPhase(
                        SummaryPhaseDeps(
                            generation = generation,
                            text = text,
                            onTrace = onTrace,
                            readOnlyTools = readOnlyTools,
                            budgetExhausted = budgetExhausted,
                            localLight = localLight,
                            agentTurn = agentTurn,
                            streamedBuf = streamedBuf,
                            service = service,
                            execCtx = execCtx,
                            isSuperseded = isSuperseded,
                            buildMessages = buildMessages,
                            isCodeGenCall = isCodeGenCall,
                            buildTools = buildTools,
                            artifactBaseDirOf = { args: String ->
                                AiMainLoopPure.artifactBaseDirOf(session.appContext, args)
                            },
                            saveCodeArtifact = { args: String, ok: Boolean ->
                                AiMainLoopPure.saveCodeArtifact(session.appContext, args, ok)
                            },
                            codeFileTargetOf = AiMainLoopPure::codeFileTargetOf,
                            // ★ 2a：收尾阶段按 SUMMARY 映射取 effort 覆盖（off=null / deep=high / auto=low）
                            effortOverride = com.rokidlab.phone.ai.llm.ThinkingPolicy.phaseEffort(
                                thinkMode,
                                com.rokidlab.phone.ai.llm.ThinkingPolicy.Phase.SUMMARY,
                                effortCeiling,
                            ),
                        ),
                        summaryState,
                        genFilesByProject,
                    )
                    if (summary.interrupted) return@launchAiGeneration
                    reply = summary.reply
                    // ★ 1c sticky：收尾阶段的截断并入轮级粘滞位（最终结论可能就是被切的半截）
                    if (summary.truncated) truncatedThisTurn = true
                    messages = summaryState.messages
                    activeTools = summaryState.activeTools
                    assembledToolNames = summaryState.assembledToolNames
                    aiuiMode = summaryState.aiuiMode
                    codeGenUsed = summaryState.codeGenUsed
                }
                // AIUI/代码生成回合的最终收敛 → 终态定稿：两段已外提为纯函数
                // （Step 3a/3b，2026-12-13 逐字搬迁，行为零变更；JVM 单测见 AiMainLoopPureTest）
                // —— 模型可见文本的唯一出口（显示/眼镜 TTS/会话记忆三处统一取 replyRef）。
                if (codeGenUsed) {
                    reply = AiMainLoopPure.finalizeCodeGenTurn(
                        reply = reply,
                        genFilesByProject = genFilesByProject,
                        appContext = session.appContext,
                        onArtifactFile = turnSurface.onArtifactFile,
                        log = { android.util.Log.i(TAG, it) },
                    )
                }
                val finalized = AiMainLoopPure.finalizeTurnReply(
                    rawReply = reply,
                    budgetExhausted = budgetExhausted,
                    tokenExhausted = tokenExhausted,
                    taskTokenExhausted = taskTokenExhausted,
                    markerLeakSeenBefore = markerLeakSeen,
                    stopNoteProvider = {
                        if (localLight) {
                            // 本地轻量模式不落任务快照（markStatus 全程被 !localLight 挡住），
                            // 读快照会拿到旧会话的残留 —— 退化为不带步骤的通用说明
                            // ★ 2d：任务级触顶与单轮总闸同文案语义（"别烧钱"）
                            val reason = if (tokenExhausted || taskTokenExhausted) {
                                "本轮 token 预算用尽"
                            } else {
                                "本轮工具轮次预算用尽"
                            }
                            "（$reason，先做到这里。对我说「继续」我可以接着做。）"
                        } else {
                            com.rokidlab.phone.ai.AgentTaskStore.budgetStopNote(
                                session.appContext,
                                taskSid,
                                tokenExhausted = tokenExhausted || taskTokenExhausted,
                            )
                        }
                    },
                    log = { Log.w(TAG, it) },
                )
                reply = finalized.first
                markerLeakSeen = markerLeakSeen || finalized.second
                replyRef.set(reply)
                // 落账 + 事件流收尾 + 任务终态结算：已外提为成员（Step 3c，2026-12-13 逐字搬迁）
                settleTurnOutcome(
                    reply = reply,
                    agentTurn = agentTurn,
                    turnUsedTools = turnUsedTools,
                    codeGenUsed = codeGenUsed,
                    turnDomains = turnDomains,
                    markerLeakSeen = markerLeakSeen,
                    budgetExhausted = budgetExhausted,
                    tokenExhausted = tokenExhausted,
                    taskTokenExhausted = taskTokenExhausted,
                    truncatedThisTurn = truncatedThisTurn,
                    localLight = localLight,
                    turnReasoning = turnReasoning,
                    tGenStart = tGenStart,
                    sessionId = taskSid,
                )
            } catch (e: Exception) {
                // catch 收尾仪式（抢占/失败/图被拒三分支）：已外提为成员
                // （Step 3d，2026-12-13 逐字搬迁；返回 true = 本生成体直接结束）
                if (handleGenerationException(
                        e = e,
                        generation = generation,
                        text = text,
                        imageBase64 = imageBase64,
                        agentTurn = agentTurn,
                        streamedBuf = streamedBuf,
                        localLightMode = localLightMode,
                        isSuperseded = isSuperseded,
                        onTrace = onTrace,
                        visionRejectedRef = visionRejectedRef,
                        replyRef = replyRef,
                        sessionId = taskSid,
                    )
                ) {
                    return@launchAiGeneration
                }
            }
        }

        deliverGlassesResult(
            AiReplyDeliverDeps(
                link = link,
                onResult = onResult,
                onReply = onReply,
                localTakeover = localTakeover,
                text = text,
                showAsrResult = showAsrResult,
                skipTtsAudioFinished = skipTtsAudioFinished,
                generation = generation,
                deepSeekJob = deepSeekJob,
                runOfficialInterrupt = runOfficialInterrupt,
                isSuperseded = isSuperseded,
                replyRef = replyRef,
                pauseHitRef = pauseHitRef,
                visionRejectedRef = visionRejectedRef,
            ),
        )

        } catch (e: Exception) {
            // 下行指令段（sendCustomCmd/sleep/join）异常：统一复位状态，避免 sending/busy 永久卡死
            // （Step 2c：本 catch 只兜 AI 泳道装配/launch 段，下行段 catch 随尾段搬入 deliverGlassesResult，两处 catch 体逐字相同）
            Log.e(TAG, "AI send downlink failed", e)
            session.mainHandler.post {
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, "AI send error: ${e.message}")
            }
            return
        }
        }
    }

    /**
     * 生成体收尾段（Step 3c，2026-12-13 逐字搬迁自 `sendAiTextViaLink` 生成体，行为零变更）。
     *
     * 职责：落账（粘滞位/观测域桶）→ 事件流收尾（finish + 终态判定）→ 任务终态结算 → 耗时日志。
     *
     * ⚠️ P0-1：本轮出现过标记泄漏 ⇒ **不得记 COMPLETED** ——
     * 记"已完成"等于对用户和后续排查都说谎（gps-live 案 5 轮全是 completed，
     * 单看事件流完全看不出"它其实什么也没产出"）。
     * ★ 1a（2026-12-01）：终态判定收敛到 TurnEndReason.resolveTurnEnd 唯一判定点。
     *   修正 token 触顶轮误记 COMPLETED 的旧缺陷（"莫名打断"假象的来源之一）。
     * ★ 1c（2026-12-01）：maxTokensTruncated 粘滞位入判定 —— 本轮任何一次模型调用
     *   被上游 max_tokens 截断，终态记 MAX_TOKENS，绝不降级成 COMPLETED（DSH
     *   "max-tokens is sticky" 原样语义）。
     */
    private fun settleTurnOutcome(
        reply: String,
        agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        turnUsedTools: Boolean,
        codeGenUsed: Boolean,
        turnDomains: LinkedHashSet<String>,
        markerLeakSeen: Boolean,
        budgetExhausted: Boolean,
        tokenExhausted: Boolean,
        taskTokenExhausted: Boolean,
        truncatedThisTurn: Boolean,
        localLight: Boolean,
        turnReasoning: StringBuilder,
        tGenStart: Long,
        sessionId: String,
    ) {
        // 粘滞位落账：本轮用过工具（含收尾阶段的 save_code_file）→ 下一轮闲聊快路避让
        lastTurnHadToolCalls = turnUsedTools || codeGenUsed
        // 观测域桶落账（2026-10-15 Phase 1）：本轮实际用过的域，供下一轮续做装配子集
        lastTurnDomains = turnDomains.toSet()
        // 收尾本轮事件流：落 [AssistantMessage] + [TurnEnd]，并做压力裁剪
        // （= 改造前 recordTurn 里那一步 trim）。工具轨迹不再单独存一份字符串列表 ——
        // 它由本轮的 ToolCall 事件派生（同一条事实只留一个出处）。
        val finalReason = com.rokidlab.phone.ai.session.TurnEndReason.resolveTurnEnd(
            // ★ 2d：任务级跨段总闸触顶与单轮总闸同终态（BUDGET_TOKEN）——
            //   两者都是"token 总闸触发"，用户解释口径一致（本轮烧了 vs 任务累计烧了）
            tokenExhausted = tokenExhausted || taskTokenExhausted,
            roundBudgetExhausted = budgetExhausted,
            markerLeak = markerLeakSeen,
            maxTokensTruncated = truncatedThisTurn,
        )
        agentTurn?.finish(
            finalReason,
            reply,
            reasoning = turnReasoning.toString().ifBlank { null },
        )
        // 能力自动触发（进化二期）：成功回合 + 反复做成的同类事 → 后台自动提炼能力。
        // 同步返回、失败静默；走 CapabilityForge 同一条管线（清洗/提炼/三道门/落盘），零分叉。
        agentTurn?.let { turn ->
            runCatching {
                com.rokidlab.phone.ai.CapabilityAutoTrigger.onTurnSettled(
                    session.appContext,
                    finalReason,
                    localLight,
                    turn.hasFailedTool(),
                    turn.forgeTrace(),
                )
            }.onFailure { e ->
                Log.w(TAG, "auto trigger hook failed (silent): ${e.message}")
            }
            // 度量底座（2026-12-18）：所有非本地轮都采一条质量样本，按做法签名滚动存。
            // 这是"改完好坏"判据的训练集——候选/基线在同一签名下对照才成立。
            // 只记事实、静默失败，不影响本轮任何行为（与 auto trigger 同款契约）。
            if (!localLight) {
                runCatching {
                    val signature = turn.forgeSignature()
                    val sample = turn.qualitySignals(finalReason)
                    val score = com.rokidlab.phone.ai.CapabilityEvaluator.score(sample).value
                    if (signature.isNotEmpty()) {
                        com.rokidlab.phone.ai.QualitySampleStore.record(session.appContext, signature, score)
                    }
                    // P3：按能力归因（本轮用到的技能/自动工具）——后台复盘据此对比版本前后质量
                    turn.capabilityKeys().forEach { key ->
                        com.rokidlab.phone.ai.QualitySampleStore.recordCapability(session.appContext, key, score)
                    }
                }.onFailure { e ->
                    Log.w(TAG, "quality sample hook failed (silent): ${e.message}")
                }
            }
        }
        // 任务终态结算（缺口「长任务可恢复」）：计划步骤全 done 或没有计划 → 完成；
        // 仍有 pending/in_progress → 标为可续做，下轮注入提示词时模型据此接着做。
        if (!localLight) {
            com.rokidlab.phone.ai.AgentTaskStore.settleAfterTurn(
                session.appContext,
                sessionId,
                reason = if (budgetExhausted) "工具轮次预算用尽（可续做）" else null,
            )
        }
        Log.i(TAG, "AI reply generated in ${System.currentTimeMillis() - tGenStart}ms: ${reply.take(80)}...")
    }

    /**
     * 生成体 catch 分支的收尾仪式（Step 3d，2026-12-13 逐字搬迁自
     * `sendAiTextViaLink` 生成体的 catch 体，行为零变更）。
     *
     * 三分支：
     *  1. **被抢占/链路消失**（isSuperseded）：静默收尾本轮（INTERRUPTED + 半截正文），
     *     不覆盖 replyRef（保持空），不误播"服务不可用"；
     *  2. **带图请求被服务端 4xx 拒**（2026-10-17 审计修）：不打失败文案、不交付回复，
     *     交回调用方走 OCR 重问（visionRejectedRef）；
     *  3. 其余失败：如实上报 + 失败提示落 replyRef（2026-09-15 真机事故：流式 HTTP
     *     报错被静默吞成空轮、日志只有 toolCalls=0）。
     *
     * @return true = 本生成体必须立即结束（调用方 `return@launchAiGeneration`）；
     *         false = 落失败提示后照常走到下行段（与改造前"catch 结束自然落出"一致）
     */
    private fun handleGenerationException(
        e: Exception,
        generation: Long,
        text: String,
        imageBase64: String?,
        agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        streamedBuf: StringBuilder,
        localLightMode: Boolean,
        isSuperseded: () -> Boolean,
        onTrace: ((com.rokidlab.phone.ai.AgentStep) -> Unit)?,
        visionRejectedRef: java.util.concurrent.atomic.AtomicBoolean,
        replyRef: java.util.concurrent.atomic.AtomicReference<String>,
        sessionId: String,
    ): Boolean {
        // 用户打断（代际被抢占）或链路已被替换导致的终止（chatTurnStream 被取消 / 轮间 return
        // 前的异常）：静默退出，不覆盖 replyRef（保持空），也避免误播"服务不可用"
        if (isSuperseded()) {
            Log.i(TAG, "AI generation aborted (superseded, gen=$generation): ${e.message}")
            agentTurn?.attempt(
                com.rokidlab.phone.ai.session.AttemptOutcome.SUPERSEDED,
                e.message,
            )
            // ⚠️ 与上面两处同款：半截正文必须一起落，否则用户看得见、模型看不见
            agentTurn?.finish(
                com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED,
                detail = e.message,
                partialReply = streamedBuf.toString(),
            )
            if (!localLightMode) {
                com.rokidlab.phone.ai.AgentTaskStore.markStatus(
                    session.appContext,
                    sessionId,
                    com.rokidlab.phone.ai.AgentTaskStore.STATUS_INTERRUPTED,
                    "被新消息打断（可续做）",
                    userText = text,
                )
            }
            // ★ 进「过程」（2026-10-12，P1）：异常路径的抢占同样不再静默
            //   （与上方两处 superseded 分支同款；锚点已结清时落空，无害）
            onTrace?.invoke(
                AgentStep.framework(
                    "任务已中断，进度已保存；说「继续」可接着做",
                    id = "superseded_catch",
                )
            )
            return true
        }
        Log.e(TAG, "DeepSeek API failed", e)
        // 事件流收尾：本轮失败（未产出结论）→ 记一次失败尝试并把本轮声明为"不算数"，
        // 与改造前"失败不写会话记忆"的行为一致，但这次**留下了可归因的事实**。
        agentTurn?.attempt(
            com.rokidlab.phone.ai.session.AttemptOutcome.FAILED,
            e.message,
        )
        agentTurn?.finish(
            com.rokidlab.phone.ai.session.TurnEndReason.FAILED,
            detail = e.message,
            // ⚠️ 2026-10-09 补漏：这一分支原先**只**传 detail，与上面两处 superseded
            // 分支不一致 ⇒ 网络异常时已经流式显示的半截正文既没落事件流、
            // 又会被下面的失败提示整段覆盖（用户看到"正在读的字被抹掉"）。
            partialReply = streamedBuf.toString(),
        )
        // 如实上报 + 记进 App 内日志面板：此前流式 HTTP 报错被静默吞成空轮，
        // 用户只看到「我无法处理这个问题」，在「日志」里也找不到任何原因
        // （2026-09-15 真机事故：连续空轮、日志只有 toolCalls=0 content=null）。
        com.rokidlab.phone.util.LogCollector.e(TAG, "AI 生成失败: ${e.message}", e)
        if (imageBase64 != null &&
            e is com.rokidlab.phone.util.HttpStatusException &&
            e.code in 400..499 && e.code != 408 && e.code != 429
        ) {
            // ★ 2026-10-17 审计修：带图请求被服务端拒绝（最常见：模型不认
            //   image_url / 图像内容违规）。这一轮与普通请求的唯一差别就是图，
            //   所以 4xx 基本可归因于图 —— 不打失败文案、不交付回复，
            //   交回调用方走 OCR 重问（见 visionRejectedRef 与下方下行段）。
            //   事件流侧照记失败尝试（上面已 attempt/finish），不留半轮。
            Log.w(TAG, "vision request rejected by server (HTTP ${e.code}), hand back for OCR fallback")
            visionRejectedRef.set(true)
            return true
        }
        replyRef.set(com.rokidlab.phone.ai.OpenAiService.aiFailureHint(e))
        return false
    }

    /**
     * 只停播报、不作废在途生成：停掉手机端与眼镜端正在播放的语音。
     *
     * 覆盖三条播放通道：
     *  - 眼镜端离线 TTS：下发 tts_stop，RokidLink 侧 TtsPlaybackHelper.stop() 作废分块；
     *  - 手机端云萌音色：VoiceBroadcast 代际号作废 AudioTrack；
     *  - 眼镜端 PCM 流：tts_pcm ctrl=stop 立即静音。
     *
     * 用于「眼镜 AI 场景退出」等只需要闭麦、不需要取消请求的场景；
     * 用户主动叫停请用 [abortCurrentAi]（额外 bump 代际 + 撤确认框）。
     */
    fun stopSpeak() {
        // 与下行主链路串行由 stopTtsOnGlass 内部（session.aiCmdLock）保证
        session.stopTtsOnGlass()
        // 云萌 PCM 流同步打断：手机端 AudioTrack 作废 + 眼镜端 PcmStreamPlayer 立即静音
        VoiceBroadcast.cancel()
        // 口型闭嘴（两条语音链路的打断都汇到这里）
        com.rokidlab.phone.glasses.MouthHudFeed.stop()
        runCatching {
            session.cxrLink?.let { l ->
                val caps = Caps()
                caps.write("stop")
                l.sendCustomCmd(LinkProtocol.TOPIC_TTS_PCM_CTRL, caps)
            }
        }
    }

    /**
     * 取消当前正在运行的 Lab AI 请求（用户关闭助手/停止播报时调用）。
     * 实现 = bump 代际号 + **cancel 生成协程**：
     *  - 代际号：deepSeekBody 在每轮工具循环/下行检查点比较 generation != aiGenSeq 后自弃；
     *  - 协程取消（2026-10-02）：生成跑在 runInterruptible 里，cancel 当场转化为线程中断 ——
     *    阻塞在网络读上的生成**立刻**退出，不再有"最坏等一个 readTimeout"的窗口（原局限已消除）。
     *  - SSE 流式读取在 isCancelled 回调处的逐行取消仍然有效（取消前已到检查点的场景）。
     */
    fun abortCurrentAi(onlyIfGlassesTurn: Boolean = false) {
        // 眼镜侧事件（ABORT 标记 / 后台链路查询的 cleanup）不得取消手机本地对话。
        // 2026-11-29 真机：眼镜离线时安装检测每 15s 误 abort，手机本地 run_shell
        // 在容器启动瞬间被 cancel → InterruptedException + superseded。
        // 注意 activeGenJob == null 时不守卫：无在途生成，bump 无害，且仍需撤确认框/停播报。
        if (onlyIfGlassesTurn && activeGenJob != null && !activeGenFromGlasses) {
            Log.i(TAG, "abortCurrentAi: ignored glasses-side abort (current turn is phone-local, gen=${activeGenJob?.first})")
            return
        }
        val seq = bumpAiGen()
        val job = activeGenJob
        if (job != null && job.first != seq) {
            job.second.cancel()
            Log.i(TAG, "abortCurrentAi: bumped aiGenSeq -> $seq, gen=${job.first} job cancelled")
        } else {
            Log.i(TAG, "abortCurrentAi: bumped aiGenSeq -> $seq (no in-flight generation)")
        }
        // ★ 2026-12-10 修「停止不了」：OkHttp 的 socket 读不响应线程中断——生成卡在
        //   无数据的网络读上时，上面的 cancel 要等满 readTimeout（最长 120s）才实际退出。
        //   主动 cancel 在途 POST 类请求（LLM 聊天/SSE、MCP Streamable HTTP、token 端点，
        //   见 HttpClient.cancelInFlightPosts），execute()/readLine() 当场抛 IOException，
        //   生成立即退出。GET/下载不登记，商店图标这类无关下载不受影响。
        val cancelledCalls = com.rokidlab.phone.util.HttpClient.cancelInFlightPosts()
        if (cancelledCalls > 0) {
            Log.i(TAG, "abortCurrentAi: cancelled $cancelledCalls in-flight POST call(s)")
        }
        // ★ 2026-10-13 审计修（M3+H1）：用户叫停时，屏幕上**等待中的**确认框/选项卡必须一起撤掉，
        //   否则留下一个点什么都没用的死弹窗（改造前 abortAll 只在内存压力与眼镜 cleanup 被调，
        //   这条路径从不调）。aborted=true 让等待方立刻拿到"被中止" —— 闸门一律拒绝执行，
        //   不会有"用户已叫停却仍发生副作用"（H1）。
        com.rokidlab.phone.ai.PhoneToolConfirmChannel.abortAll(aborted = true)
        com.rokidlab.phone.ai.AskUserChannel.abortAll()
        // 收尾「过程」：被打断的请求不会再有第二段（OK/FAILED）事件，不兜底的话
        // 聊天窗口里会永远挂着一个转圈的「进行中」步骤，看起来像卡死。
        // ★ 2026-12-04：用户主动叫停时连状态行一起结清（includeStatus=true）——
        //   打断后没有 reply 走 finalizeTraceReply，状态行的 RUNNING 再无别的出口。
        traceFinishSink?.invoke(true, true)
        // 同步停掉三路播报（眼镜离线 TTS / 手机云萌 AudioTrack / 眼镜 PCM 流）
        stopSpeak()
    }

    /**
     * 暂停请求标志（2026-11-22）：置位后主循环在**下一个轮边界**挂起生成
     * （保留 user 消息与半截正文、任务标可续，见 round 顶部消费点）。
     *
     * 与 [abortCurrentAi] 的分工：abort 是"当场作废"（bump 代际 + cancel 协程 +
     * 撤确认框 + 停播报），pause 是"温和地到站下车"（不打断在飞轮、不动确认框，
     * 轮跑完这一轮就停）。UI 侧入口：长按停止键 = 暂停，点按 = 停止。
     */
    @Volatile
    internal var pauseRequested = false

    /** 请求暂停当前生成（轮边界生效）；无在途生成时置位无害（新调用开场即复位） */
    fun requestPause() {
        pauseRequested = true
        Log.i(TAG, "requestPause: will suspend at next round boundary")
    }

    /** 注册眼镜端语音对话的 UI 回调（乐奇聊天界面进入时调用）：
     *  onText：眼镜上识别出的用户提问；onReply：Lab 生成并下发到眼镜的回复 */
    /**
     * 计划批准（PlanModeGlassesBridge）等系统路径把一条用户话显进聊天窗（同眼镜语音提问的显示路径）。
     * 仅显示，不发起 AI 回合 —— 发起由调用方走 sendAiTextMessage。
     */
    fun pushGlassesUserText(text: String) {
        session.safeRunOnUiThread { glassesAiTextCb(text) }
    }

    fun setGlassesAiUiCallbacks(
        onText: (String) -> Unit,
        onReply: (String) -> Unit,
    ) {
        glassesAiTextCb = onText
        glassesAiReplyCb = onReply
    }

    /**
     * 注册「过程」全局汇聚点（App 启动时注册一次，见 `LabApplication.setCxrL`）。
     *
     * 注册在 App 层而不是聊天界面，有两个好处：
     *  1. **覆盖全部 AI 入口**（打字 / 眼镜语音 / 拍照答题 / 定时任务）——
     *     界面级注册只能覆盖"界面自己发起"的那条路，实测漏掉了眼镜语音；
     *  2. **任意页面都能收**：用户停在别的页面时用眼镜提问，过程照样落进聊天记录，
     *     回到聊天页即可看到（不再要求先打开过聊天页）。
     *
     * @param onStep 每条过程步骤（可能从任意后台线程回调，实现方自行切主线程）
     * @param onFinish 本轮收尾。第一个参数 failed=true 表示整体失败/被打断；
     *   第二个参数 includeStatus=true 表示连流程状态行一起结清（仅用户主动叫停时为 true）。
     *   调用点：请求入口抢占上一轮、回合结果落地、[abortCurrentAi]。
     */
    fun setAgentTraceSink(
        onStep: ((com.rokidlab.phone.ai.AgentStep) -> Unit)?,
        onFinish: ((Boolean, Boolean) -> Unit)? = null,
    ) {
        traceSink = onStep
        traceFinishSink = onFinish
    }

    /**
     * 工具**参数流式生成期**的一行实时进度（见 [TOOL_ARG_EMIT_INTERVAL_MS]）。
     *
     * 文案取自 [ToolRegistry.statusText]（眼镜进度行与状态栏的同一份"人性化进度文案"），
     * 剥掉尾缀「…」再挂上"已生成多大"——**不另造一套说法**，否则同一个动作在三处
     * 各说一词。查不到的工具类型走它的兜底（"正在执行 xxx"）。
     */
    internal fun toolArgProgressText(toolName: String, argChars: Int): String {
        val base = ToolRegistry.statusText(toolName).removeSuffix("…")
        if (argChars <= 0) return base
        return "$base · ${argSizeText(argChars)}"
    }

    /** 参数字节数的可读形式（`680 B` / `3.2 KB`），与 AgentStep 的 content 大小同刻度 */
    private fun argSizeText(n: Int): String =
        if (n < 1024) "$n B" else String.format(java.util.Locale.ROOT, "%.1f KB", n / 1024.0)
}

/**
 * `update_plan` 的 PLAN 过程帧 + 任务单落盘 —— 顶层直调与 PTC guest 嵌套派发的唯一出口
 * （2026-12-17）：此前只有顶层路径（[AiMainLoopRunner] 的 `runToolInTurn` 收尾）会调用，
 * PTC 轮模型在 `run_code` 程序内 `await tools.update_plan(...)` 时只回文本，用户既看不到
 * 多行清单、任务计划也不会落盘。两处调用路径互斥，共用此函数杜绝口径漂移。
 */
/** 语音指令两端/common 前导噪声字符（全/半角标点 + 空格 + 全角空格） */
private val VOICE_COMMAND_PUNCT = charArrayOf(
    ' ', '\u3000', '，', ',', '。', '.', '！', '!', '？', '?', '；', ';', '：', ':', '、', '～', '~',
)

/**
 * 眼镜 ASR 计划语音指令归一化（2026-12-17 真机修）。
 *
 * 只做**前导语气词 + 两端标点/空白**的剥离，随后仍走精确短语等值匹配：
 *  - 「嗯，开启计划模式。」→「开启计划模式」（真机原话，旧实现静默失败）；
 *  - 「不要开启计划模式」→ 不变 ⇒ 绝不误命中开启分支（否定语义不在剥离表内）；
 *  - 指令正文中的字一个不动（"退出计划模式" 开头的"退"不在语气词表）。
 *
 * 纯函数，便于 JVM 单测；不在这里做模糊/包含匹配，避免"听起来像"就误切模式。
 */
internal fun normalizeGlassesVoiceCommand(raw: String): String {
    val leadingFillers = listOf(
        "嗯嗯", "嗯", "呃", "啊", "哦", "噢", "诶", "哎", "唉",
        "那个", "这个", "然后", "好吧", "好的", "好", "行",
        "麻烦帮我", "请帮我", "帮我", "麻烦", "请",
        "现在", "立刻", "马上", "我要", "我想",
    )
    var s = raw.trim().trimStart(*VOICE_COMMAND_PUNCT)
    var stripped = true
    while (stripped && s.isNotEmpty()) {
        stripped = false
        for (filler in leadingFillers) {
            if (s.startsWith(filler) && s.length > filler.length) {
                s = s.removePrefix(filler).trimStart(*VOICE_COMMAND_PUNCT)
                stripped = true
                break
            }
        }
    }
    return s.trimEnd(*VOICE_COMMAND_PUNCT)
}

internal fun emitPlanUpdate(
    context: android.content.Context,
    arguments: String,
    goal: String,
    onTrace: ((AgentStep) -> Unit)?,
    sessionId: String,
) {
    val planSteps = com.rokidlab.phone.ai.AgentPlan.parseSteps(arguments) ?: return
    onTrace?.invoke(AgentStep.plan(planSteps, context.getString(R.string.trace_plan_hidden_steps)))
    com.rokidlab.phone.ai.AgentTaskStore.recordPlan(
        context, sessionId, goal = goal, arguments = arguments,
    )
}
