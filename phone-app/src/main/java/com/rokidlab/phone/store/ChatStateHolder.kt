package com.rokidlab.phone.store

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.rokidlab.phone.ai.AgentSessionManager
import com.rokidlab.phone.ai.AgentStep
import com.rokidlab.phone.ai.GroupToolScope
import com.rokidlab.phone.ai.mcp.McpRegistry
import com.rokidlab.phone.ai.tools.GlassHudToolProvider
import com.rokidlab.phone.ai.writeTextFileAtomically
import com.rokidlab.phone.util.LogCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "ChatStateHolder"
private const val STATE_PREFS = "chat_state_prefs"
private const val KEY_ACTIVE_SESSION = "active_session_id"

/**
 * 单条草稿的落盘上限（字符）。
 *
 * 草稿是输入框里**未发送**的文本：超长多半是整段粘贴，而真正的长内容另有
 * pendingFile 附件通道（不进草稿、也不进 prefs）。SharedPreferences 是整份
 * XML 加载的，单 key 写大值会拖慢该文件所有读取 —— 超出截断即弃尾。
 */
private const val DRAFT_MAX_CHARS = 4_000

/**
 * 聊天消息状态全局持有器（多会话）。
 *
 * 解决切到其他功能页面后聊天对话被清空的问题：原实现用 [ChatScreen] 内的
 * `remember { mutableStateOf(listOf<ChatMsg>()) }`，离开组合即销毁。
 * 改为单例持有 [messages]（当前会话），Compose 跨页面共享，状态持久。
 *
 * **多会话**（2026-09-19 新增）：
 *   - [sessions] 为会话索引（按最近更新倒序），[currentSessionId] 指向当前会话
 *   - 每个会话的消息落在 `chat_sessions/<id>.jsonl`（格式见 [ChatHistoryStore]）
 *   - 切会话只换内容、**不换 [messages] 实例** —— Compose 侧持有的是同一个
 *     `SnapshotStateList`，原地 clear + addAll 才能正确触发重组
 *   - 旧版单文件 `chat_history.json` 在 [init] 时迁成第一个会话后删除
 *
 * 另支持落盘持久化（App 重启不丢失）与流式增量更新（AI 回复边生成边显示）：
 *   - [init] 在 Application.onCreate 调用，**后台**加载索引与当前会话
 *   - [add]/[addImage]/[finalizeLastAi] 写入后追加一行 JSONL（增量，不重写整份文件）
 *   - [deleteMessage]/[truncateFrom]/[replaceMessage] 是结构性变更，整体重写该会话文件
 *     （单会话上限 [MAX_HISTORY] 条，重写开销可忽略）
 *   - [appendAiDelta] 流式增量累积（不落盘，高频），[finalizeLastAi] 完成后统一持久化
 *
 * **线程模型**（格式与回放逻辑见 [ChatHistoryStore] / [ChatSessionStore]）：
 *   - `SnapshotStateList` 只在调用线程（Compose 主线程）读写，**绝不**在后台线程触碰；
 *   - 所有文件 I/O 交给单线程 [writer]，按提交顺序串行执行 —— 既避免阻塞主线程，
 *     也避免并发写坏文件；
 *   - 序列化在调用线程完成后再把字符串交给 [writer]，因此后台任务只碰普通字符串。
 *   - 例外：[upsertTrace] / [finishTrace] / [finalizeTraceReply] 可**从任意线程**调用 ——
 *     它们由 AI 生成线程 / ASR 轮询线程直接触发，内部用 [runOnMain] 自行切主线程。
 */
internal object ChatStateHolder {
    /** 当前会话的消息列表（Compose 可观察） */
    val messages: SnapshotStateList<ChatMsg> = mutableStateListOf()

    /** 会话索引（Compose 可观察，按最近更新倒序） */
    val sessions: SnapshotStateList<ChatSessionMeta> = mutableStateListOf()

    /**
     * 分组索引（Compose 可观察，按创建先后排，见 [ChatGroupStore.sorted]）。
     *
     * 分组 = 一套独立 agent 的配置容器（人设 + 能力收窄），
     * 会话靠 [ChatSessionMeta.groupId] 挂到分组；空串 = 未分组。
     * 分组不存在时整个聊天 UI 退化为改造前的扁平列表（完全向后兼容）。
     */
    val groups: SnapshotStateList<ChatGroupMeta> = mutableStateListOf()

    /**
     * 当前会话 id；未初始化时为空串。
     *
     * 用 Compose 可变状态而非普通字段：标题栏要显示当前会话名，而会话标题由首条用户消息
     * **异步派生**（见 [touchSession]）—— 普通字段变了不会触发重组，标题会一直停在「新对话」。
     * 只在主线程读写。
     */
    var currentSessionId: String by mutableStateOf("")
        private set

    /** 自增消息 id，避免 LazyColumn key 冲突（原子操作，防并发重复 key） */
    private val msgIdCounter = AtomicLong(0L)

    /**
     * 本轮「过程」（思考 / 工具调用）落在**哪一条消息**上（[ChatMsg.id]；0 = 本轮还没有过程）。
     *
     * ★ 为什么必须是显式锚点，而不能像原先那样「每次取列表末尾那条非用户非状态消息」：
     *   **位置不是身份**。一轮对话在进行中，任何**别的**消息被追加，都会让"末尾"指向另一条
     *   消息 —— 于是同一个 `tool:<call_id>` 的 RUNNING 写进旧气泡、OK/FAILED 写进新气泡，
     *   [AgentStep] 约定的「同 key 覆盖」失效（覆盖只在单条消息内生效），旧气泡永远转圈。
     *   2026-09-20 真机复现两条**互相独立**的插入路径（都不是 show_image 独有）：
     *     1. `show_image` 的图片气泡（[addImage]）；
     *     2. 拍照答题流程的状态气泡（`onStage` → [add] / `onStageText` → [updateLastStatus]
     *        在末尾不是状态气泡时会**新增**一条）—— 所以它跟"调用了哪个工具"无关，
     *        任何工具只要落在这条时间线里就会中招。
     *   ⇒ 一轮的过程必须**认出自己的那条消息**，与它在列表里的位置无关。
     *
     * 生命周期：本轮第一次 [upsertTrace] 时锚定 → [finishTrace] 收尾时清除 →
     * 会话被换掉/清空时由 [forgetTraceAnchor] 作废。
     * 只在主线程读写（与 [messages] 同一约束）。
     */
    private var traceAnchorId: Long = 0L

    /** 本轮过程消息在 [messages] 里的下标；无锚点、或锚点已被删除/裁掉时返回 -1 */
    private fun traceAnchorIndex(): Int =
        if (traceAnchorId > 0L) messages.indexOfFirst { it.id == traceAnchorId } else -1

    /**
     * ★ **本轮已计费 token 的实时计数**（2026-10-12 对标 Codex 的常驻计量缺口）。
     *
     * 此前 token 只在**整轮结束**后由 [MsgUsage] 一次性给出 —— 长任务跑到第 8 轮时用户
     * 完全不知道已经花了多少。这里由主循环每轮 [TokenBudget.chargeRound] 后更新，
     * 聊天窗口的「过程」卡头部在**生成中**显示「≈N tokens」，跑得越久数字越大。
     *
     * ⚠️ 是**本轮**（一次回答）的累计，不是会话累计；[null] = 非生成中（无数字可显示）。
     * 用 StateFlow 而不是塞进 ChatMsg：它不属于任何一条消息，是生成期的瞬时全局状态。
     */
    private val _liveTokens = MutableStateFlow<Int?>(null)

    /** 本轮实时 token 计数（生成中才有值）；过程卡在 running 时订阅它显示轻量计数 */
    val liveTokens: StateFlow<Int?> get() = _liveTokens

    /** 主循环每轮计费后更新；传 null 清除（生成结束/新一轮开始） */
    fun setLiveTokens(value: Int?) {
        _liveTokens.value = value
    }

    /**
     * 本轮 token 总闸的展示值（阶段二 2e，2026-12-01）：过程卡的实时计数升级为
     * 「≈N / cap tokens」—— 只有**数字**没有**刻度**的进度条不是进度条（用户看到
     * 1.2k 涨到 3.8k 依然不知道"快满了还是才刚开始"）。
     *
     * 值 = [TokenBudget.totalCap]（0 = 窗口未知不限，显示回退为纯数字）；
     * 主循环在 tokenBudget 创建时设置一次，与轮同生命周期。
     */
    private val _liveTokenCap = MutableStateFlow<Int?>(null)

    /** 本轮 token 总闸（null/0 = 不限，过程卡回退纯数字显示） */
    val liveTokenCap: StateFlow<Int?> get() = _liveTokenCap

    /** 主循环创建预算实例时设置；传 null 清除 */
    fun setLiveTokenCap(value: Int?) {
        _liveTokenCap.value = value
    }

    /**
     * 本轮「过程」的**实时快照**（2026-11-22 实时执行视图）：[LiveExecCard] 折叠成
     * 输入栏上方的执行卡头条。upsertTrace 即发布、收尾即清空（空 = 非生成中）。
     *
     * 为什么是 StateFlow 而不是让 UI 直接读 [messages]：UI 拿到的会是整份消息列表，
     * 还得自己找锚点、再判断"这是不是本轮" —— 锚点本来就是私有状态，出去一个
     * 快照流比暴露锚点机制干净。
     */
    private val _liveSteps = MutableStateFlow<List<AgentStep>>(emptyList())

    /** 本轮 trace 实时快照（执行卡数据源；空 = 无进行中的一轮） */
    val liveSteps: StateFlow<List<AgentStep>> get() = _liveSteps

    /** 发布当前锚点消息的 trace（锚点失效/被删时发布空） */
    private fun publishLiveSteps() {
        val at = traceAnchorIndex()
        _liveSteps.value = if (at >= 0) messages[at].trace else emptyList()
    }

    /**
     * 生成中标志（2026-10-12 用户反馈「聊天记录很乱」的 H1 修复）。
     *
     * 在途那一轮会把过程 / 正文写进**当前会话**（[traceAnchorId] 只认消息 id，不认会话）。
     * 中途切会话 / 建会话，这一轮就会把内容落进**别人的**记录里 —— 表现为历史对话里冒出
     * 不属于它的步骤与回复。⇒ 生成期间禁掉会话结构变更。
     *
     * 由 [ChatScreen] 在 `sending` 变化时同步（[setGenerating]）；只在主线程读写。
     * 第二个来源是拍照答题（[photoQuizActiveProvider]，App 级，不随页面组合销毁）。
     */
    private var generating = false

    /** 生成中标志同步入口（[ChatScreen] 是唯一调用点，见 [generating] 说明） */
    fun setGenerating(value: Boolean) {
        generating = value
    }

    /**
     * 拍照答题进行中查询（2026-10-17 由 [com.rokidlab.phone.domain.PhotoQuizService] 注册）。
     *
     * 生成门禁的**第二个来源**：答题是 App 级流程（镜腿按键可在非聊天页触发），
     * 在途状态不能依赖聊天页的 photoAsking 镜像 —— 组合一销毁镜像就丢，门禁跟着
     * 失效，在途那一轮会把答案写进用户新切到的会话里（H1 要防的就是这件事）。
     */
    var photoQuizActiveProvider: (() -> Boolean)? = null

    /** 生成期间禁止任何会话结构变更（新建 / 切换 / 删除 / 清空 / 删消息 / 截断）；
     *  返回 true 表示已被拦下。2026-10-17 审计修：覆盖面从 new/switch 扩到全部结构变更。 */
    private fun blockedByGenerating(): Boolean = generating || photoQuizActiveProvider?.invoke() == true

    /**
     * 生成/答题是否进行中（UI 侧置灰判据，2026-10-17 审计修）。
     *
     * 与 [blockedByGenerating] 同源：权威闸门在 ChatStateHolder（返回即无效），
     * 这里给 UI 一个查询入口 —— 否则用户点了被拦下的按钮没有任何反馈，
     * 只会以为界面卡了（`newSession` 旧注释声称"UI 侧已置灰入口"，实际没有）。
     */
    fun isGenerating(): Boolean = blockedByGenerating()

    /**
     * 把一组过程步骤里仍处于「进行中」的置为终态。
     *
     * 判据含 [AgentStep.State.AWAITING_CONFIRM]（2026-10-06）：它同样表示
     * "这一轮还没结束"，若不收尾，UI 上那颗点会停在"等你确认…"再也不会动
     * —— 而闸门返回后本来是会有 OK/CANCELLED 覆盖的，
     * 没覆盖到说明这一轮中途异常退出了。
     *
     * @return 有改动时返回新列表；**本来就没有进行中步骤时返回 null**（调用方据此跳过落盘）
     */
    /**
     * @param includeStatus false = **不碰流程状态行**（[AgentStep.STATUS_STEP_KEY]，
     *   目前唯一产地是拍照答题的 onStage）。它的终态只由显式路径管：
     *   onStage terminal → [finishStatusTrace]、正常交付 → [finalizeTraceReply]
     *   （后者用 includeStatus=true）—— 见 [finishTraceOnMain] 2026-10-17 的根因注释。
     */
    private fun settledSteps(
        steps: List<AgentStep>,
        failed: Boolean,
        includeStatus: Boolean = true,
    ): List<AgentStep>? {
        fun isPending(state: AgentStep.State) =
            state == AgentStep.State.RUNNING || state == AgentStep.State.AWAITING_CONFIRM
        fun needsSettle(step: AgentStep) =
            isPending(step.state) && (includeStatus || step.key != AgentStep.STATUS_STEP_KEY)

        if (steps.none { needsSettle(it) }) return null
        return steps.map {
            if (!needsSettle(it)) it
            else it.copy(state = if (failed) AgentStep.State.FAILED else AgentStep.State.OK)
        }
    }

    /** 同 key 覆盖（[AgentStep] 的覆盖约定：同 key 的后发步骤替换先前步骤） */
    private fun mergeStep(msg: ChatMsg, step: AgentStep): ChatMsg {
        val pos = msg.trace.indexOfFirst { it.key == step.key }
        val merged = if (pos >= 0) msg.trace.toMutableList().also { it[pos] = step } else msg.trace + step
        return msg.copy(trace = merged)
    }

    /**
     * 是否是「本轮**正文**气泡」——纯 AI 文本，不带过程 / 文件 / 图片。
     *
     * ## 为什么需要它（2026-10-10 用户反馈）
     * 期望的渲染顺序是「过程 → 文件气泡 → 正文」：正文必须排在**文件气泡之后**。
     * 而过程消息（带 trace）在文件气泡之前，正文若继续长在过程消息里，就会渲染在文件
     * 上方 —— 更糟的是正文还在流式增长，每长一行都把下面的文件气泡往下推，
     * 表现为**文件气泡上下跳动**（用户反馈的第二个问题）。
     * ⇒ 正文单独成一条，且恒为列表末条；AI 产出的文件气泡插在它之前（见 [addFile]）。
     */
    private fun ChatMsg.isReplyText(): Boolean =
        !isUser && !isStatus && filePath == null && imageUrl == null && trace.isEmpty()

    /**
     * 把本轮正文放到它该在的位置（用户 2026-10-10：「过程 → 文件气泡 → 正文」）。
     *
     * 三种落点，按序判定：
     *  ① 过程消息之后已有本轮流式正文气泡 ⇒ **就地更新**（它本来就落在文件之后）；
     *  ② 过程消息之后有**文件 / 图片气泡** ⇒ **末尾另起一条** —— 直接写进过程消息会让
     *     正文渲染在文件上方（顺序错），且正文继续增长会把文件气泡往下推（跳动）；
     *  ③ 其余情况 ⇒ 并进过程消息（历史形态：过程在上、正文在下同一个气泡）。
     *
     * ⚠️ ② 只认**文件 / 图片**气泡，不认状态气泡（`isStatus`）：状态气泡是过程性的、
     * 会随轮次消失，为它把正文另起一条只会多出一个空气泡（既有回归测试锁住了这一点）。
     *
     * @param anchorAt 本轮过程消息下标；&lt;0 表示本轮没有过程消息（兜底另起一条）
     */
    /**
     * 候选 AI 气泡是否「属于本轮」（2026-12-01 修，快路回复并进上一轮气泡事故）。
     *
     * 两个收尾落点（[placeReply] 分支① / [finalizeLastAi] 兜底循环）都是"找一条已有的
     * AI 正文气泡来收尾"，但只看形态（[ChatMsg.isReplyText] / 非用户非状态）不看轮次 ——
     * 直办/闲聊**快路**（QuickActionRouter）没有过程锚点、没有流式气泡，收尾时
     * 上一轮的正文气泡就成了唯一候选，新回复被 `preserveOnReplace` 用 `\n\n`
     * 追加进去（真机：turn2「播放西厢」的「已开始播放…」被并进 turn1 的定位回复，
     * 且候选的 turn 还被覆盖成本轮号）。校验口径（保守，避免误伤流式收尾）：
     * 候选 turn 明确存在**且**与本轮不同 ⇒ 不属于本轮；候选 turn == null 视为本轮
     * （流式气泡创建时通常还没带轮号，收尾才补）；本轮 turn == null 不校验（旧路径）。
     */
    private fun belongsToCurrentTurn(candidate: ChatMsg, turn: Int?): Boolean =
        turn == null || candidate.turn == null || candidate.turn == turn

    private fun placeReply(
        reply: String,
        usage: MsgUsage?,
        turn: Int?,
        anchorAt: Int,
        partial: Boolean = false,
    ) {
        val anchorId = messages.getOrNull(anchorAt)?.id
        // ① 本轮已有的流式正文气泡（必须在过程消息之后，否则会撞到上一轮的回复；
        //    "本轮"由轮次归属校验兜住 —— 跨轮候选一律不算，见 [belongsToCurrentTurn]）
        val replyIdx = if (anchorAt >= 0) {
            messages.indices.lastOrNull { i ->
                i > anchorAt && messages[i].isReplyText() && belongsToCurrentTurn(messages[i], turn)
            } ?: -1
        } else {
            val li = messages.size - 1
            if (li >= 0 && messages[li].isReplyText()) li else -1
        }
        if (replyIdx >= 0) {
            // 成本行挂「过程」而不是正文（2026-10-10 用户反馈："token 显示跑到输出气泡里了"）：
            // 流式正文气泡是**先**出现的，收尾补 usage 时若直接写它，过程卡就永远拿不到成本行
            // —— 而 ChatBubble 的气泡内成本行只是"没有过程卡的纯闲聊"的兜底出口，
            // 一写就变成正文气泡里凭空多出一行 token。⇒ 与分支②同一口径：成本留过程消息。
            if (anchorAt >= 0 && usage != null) {
                val anchorOld = messages[anchorAt]
                val costed = anchorOld.copy(usage = usage, turn = turn ?: anchorOld.turn)
                if (costed != anchorOld) {
                    messages[anchorAt] = costed
                    persist(costed)
                }
            }
            val old = messages[replyIdx]
            val merged = old.copy(
                content = preserveOnReplace(old.content, reply),
                usage = if (anchorAt >= 0) null else (usage ?: old.usage),
                turn = turn ?: old.turn,
                partial = partial,
            )
            messages[replyIdx] = merged
            persist(merged)
            touchSession()
            return
        }
        // ② 过程消息之后已有文件 / 图片气泡 ⇒ 正文排在它们后面
        val durableAfter = anchorId != null && messages.indices.any { i ->
            i > anchorAt && (messages[i].filePath != null || messages[i].imageUrl != null)
        }
        if (durableAfter) {
            val old = messages[anchorAt]
            // 成本行属于「过程」（见 ChatBubble.TraceCostLine 注释），留在过程消息上；
            // 正文消息只拿内容 + 轮号（轮号是会话记录图里编辑/删除的定位依据）
            val costed = old.copy(usage = usage ?: old.usage, turn = turn ?: old.turn)
            if (costed != old) {
                messages[anchorAt] = costed
                persist(costed)
            }
            add(false, reply, usage = null, turn = turn, partial = partial)
            return
        }
        // ③ 无文件：正文同样**另起一条独立气泡**（2026-12-08 落点统一）。
        //   旧形态把正文并进过程消息，于是眼镜语音/拍照答题（无流式、直走 finalizeTraceReply）
        //   看到的是「正文长在过程卡里」，而手机打字（有流式气泡）看到的是「过程卡 + 独立正文」
        //   —— 同一个回答两种长相，用户划对话时节奏不一致。现统一为：过程卡只承载步骤与成本，
        //   正文恒为独立气泡，与入口无关。usage 仍留在过程消息（同分支①②口径，成本行只在一处）。
        if (anchorId != null) {
            val old = messages[anchorAt]
            val costed = old.copy(usage = usage ?: old.usage, turn = turn ?: old.turn)
            if (costed != old) {
                messages[anchorAt] = costed
                persist(costed)
            }
            add(false, reply, usage = null, turn = turn, partial = partial)
            return
        }
        add(false, reply, usage = usage, turn = turn, partial = partial)
    }

    /**
     * 作废本轮的过程锚点（换会话 / 清空 / 删除会话时调用）。
     *
     * 为什么只清锚点、不做"结清残留"：这三个调用点后面**紧跟** `messages.clear()`，
     * 被结清的那条消息马上就没了，结清它没有任何可观察效果。
     * 真正需要的是**别留着旧锚点** —— 新会话消息 id 从 `resetIdCounter` 重新开始，
     * 一旦撞上旧锚点的 id，[traceAnchorIndex] 就会把新会话里某条同 id 的消息
     * 误认成"本轮过程消息"，让在途的那一轮把过程写进别人的气泡。
     */
    private fun forgetTraceAnchor() {
        traceAnchorId = 0L
        // 实时快照同步作废：换会话/清空后执行卡不该残留旧会话的步骤（锚点已失效，
        // publishLiveSteps 也会发布空，但这里直接清更明确）
        _liveSteps.value = emptyList()
    }

    @Volatile
    private var appContext: Context? = null

    /** 会话切换代际：快速连点切会话时，只让最后一次的异步加载结果落地 */
    private var loadGen = 0

    /** 单线程落盘器：daemon 线程，不阻止 JVM 退出 */
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "chat-history-writer").apply { isDaemon = true }
    }

    /**
     * 会话标题 AI 生成的独立单线程池（对齐 dsh session-titles）。
     *
     * 绝不复用 [writer]：那是落盘串行队列，标题要发一次网络请求（数秒），
     * 塞进去会把所有消息落盘堵住。标题是锦上添花，失败/超时都不影响主链路。
     */
    private val titleExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "session-title-gen").apply { isDaemon = true } }
    }

    /** 已排队/正在生成标题的会话 id（主线程访问），防止同一会话重复触发多次网络调用 */
    private val pendingTitleSessions = mutableSetOf<String>()

    /** 后台读取完成后把结果投回主线程（SnapshotStateList 只能在主线程写） */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    // ===== 路径 =====

    private fun indexFile(ctx: Context): File = File(ctx.filesDir, ChatSessionStore.INDEX_FILE)

    private fun groupsFile(ctx: Context): File = File(ctx.filesDir, ChatGroupStore.GROUPS_FILE)

    private fun sessionFile(ctx: Context, id: String): File =
        File(File(ctx.filesDir, ChatSessionStore.SESSION_DIR), "$id.jsonl")

    private fun newSessionId(): String =
        UUID.randomUUID().toString().replace("-", "").take(12)

    /**
     * 索引损坏时，从**会话消息文件**重建列表（2026-10-06 审计修）。
     *
     * ## 为什么消息文件才是真相源
     * 索引（`chat_sessions.json`）是「读旧 + 拼新 + 写回」的产物，只存列表页要的展示字段；
     * 而每个 `chat_sessions/<id>.jsonl` 才是消息本体。索引坏了时**消息一条都没丢**，
     * 所以能从文件重建列表，而不是让用户面对一个空的历史。
     *
     * 📌 恢复的精度：标题/预览/条数从消息重新派生（与 [ChatSessionStore.titleFrom] /
     * [previewFrom] 同一套口径，恢复后与原索引基本一致）；只有 `systemPrompt` 恢复不了
     * （它只存在索引里）—— 那是个别会话的附加人设，缺失不影响历史可见性。
     */
    private fun rebuildFromSessionFiles(ctx: Context): List<ChatSessionMeta> {
        val dir = File(ctx.filesDir, ChatSessionStore.SESSION_DIR)
        return ChatSessionStore.rebuildIndexFrom(
            sessionDir = dir,
            readCount = { f -> runCatching { ChatHistoryStore.readHistory(f) }.getOrDefault(emptyList()).size },
            titleOf = { f ->
                runCatching { ChatSessionStore.titleFrom(ChatHistoryStore.readHistory(f)) }
                    .getOrDefault(ChatSessionStore.DEFAULT_TITLE)
            },
            previewOf = { f ->
                runCatching { ChatSessionStore.previewFrom(ChatHistoryStore.readHistory(f)) }.getOrDefault("")
            },
        )
    }

    // ===== 初始化与迁移 =====

    /** 应用启动时初始化上下文，并在后台加载会话索引与当前会话消息 */
    fun init(context: Context) {
        appContext = context.applicationContext
        bootstrap()
    }

    /**
     * 后台引导：读索引 → 必要时迁移旧单文件历史 → 选定当前会话 → 读该会话消息。
     *
     * 迁移只在「索引为空」时发生，因此正常启动不会重复扫描旧文件；
     * 旧文件在新会话文件写成功之后才删除 —— 中途失败最多留下一个孤儿文件，
     * 不会出现"两边都没有"的历史丢失。
     */
    private fun bootstrap() {
        val ctx = appContext ?: return
        submit("bootstrap") {
            val idx = indexFile(ctx)
            val raw = if (idx.exists()) idx.readText() else ""
            // ★ 关键区分（2026-10-06 审计修）：`null` = 索引**损坏**，不是"没有会话"。
            // 旧实现对半截/ 0 字节索引与"首次启动"一视同仁地返回空列表 ⇒ 走新建分支 ⇒
            // **磁盘上的会话文件全都还在，但整个历史列表消失**（用户以为数据被清空）。
            val parsed = ChatSessionStore.parseIndexOrNull(raw)
            var list = parsed.orEmpty()
            var indexWasCorrupt = parsed == null
            var active = ctx.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ACTIVE_SESSION, "").orEmpty()

            // 索引坏了但消息文件还在 ⇒ 从消息文件（真相源）重建，而不是当作没有会话。
            if (indexWasCorrupt && list.isEmpty()) {
                val rebuilt = rebuildFromSessionFiles(ctx)
                if (rebuilt.isNotEmpty()) {
                    LogCollector.w(TAG, "session index corrupted; rebuilt ${rebuilt.size} sessions from files")
                    list = rebuilt
                    indexWasCorrupt = false
                }
            }

            if (list.isEmpty()) {
                val id = newSessionId()
                val now = System.currentTimeMillis()
                val legacy = File(ctx.filesDir, ChatSessionStore.LEGACY_FILE)
                val migrated = if (legacy.exists()) {
                    runCatching { ChatHistoryStore.readHistory(legacy) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                if (migrated.isNotEmpty()) {
                    ChatHistoryStore.rewrite(
                        sessionFile(ctx, id),
                        migrated.map { ChatHistoryStore.toLine(it) },
                    )
                    legacy.delete()
                    LogCollector.i(TAG, "migrated ${migrated.size} legacy messages into session $id")
                }
                list = listOf(
                    ChatSessionMeta(
                        id = id,
                        title = ChatSessionStore.titleFrom(migrated),
                        createdAt = now,
                        updatedAt = now,
                        preview = ChatSessionStore.previewFrom(migrated),
                        messageCount = migrated.size,
                    )
                )
                active = id
                writeTextFileAtomically(idx, ChatSessionStore.toIndexJson(list))
                setActiveIdPref(ctx, id)
            } else if (indexWasCorrupt) {
                // 走到这里说明重建也没成功（消息文件确实不存在）⇒ 保持"没有会话"的原语义，
                // 但把索引**重新写一份合法的**，否则损坏的原文会一直留着。
                writeTextFileAtomically(idx, ChatSessionStore.toIndexJson(list))
            }

            val ordered = ChatSessionStore.sorted(list)
            if (ordered.none { it.id == active }) {
                active = ordered.first().id
                setActiveIdPref(ctx, active)
            }
            // 分组索引： auxiliary 配置，损坏（null）时静默按空处理 —— 会话侧 groupId
            // 指向不存在的分组时按「未分组」渲染，不丢任何消息数据。
            // 📌 指向已消失分组的会话**不**改写 groupId：分组可能只是索引暂时读不到，
            // 改写会把"配置文件短暂损坏"升级成"永久丢归属"。
            val loadedGroups = runCatching {
                val gf = groupsFile(ctx)
                ChatGroupStore.parseGroupsOrNull(if (gf.exists()) gf.readText() else "").orEmpty()
            }.getOrDefault(emptyList())
            val loaded = ChatHistoryStore.readHistory(sessionFile(ctx, active))
            mainHandler.post { applyBootstrap(ordered, active, loaded, ChatGroupStore.sorted(loadedGroups)) }
        }
    }

    /** 主线程：把后台读到的索引与消息并入可观察状态 */
    private fun applyBootstrap(
        ordered: List<ChatSessionMeta>,
        activeId: String,
        loaded: List<ChatMsg>,
        loadedGroups: List<ChatGroupMeta> = emptyList(),
    ) {
        currentSessionId = activeId
        sessions.clear()
        sessions.addAll(ordered)
        groups.clear()
        groups.addAll(loadedGroups)
        messages.clear()
        messages.addAll(loaded)
        resetIdCounter(loaded)
        // Agent 会话记忆（事件流）绑定到同一个会话 —— UI 与 AI 看的是同一条时间线
        AgentSessionManager.bindSession(activeId)
        LogCollector.i(TAG, "bootstrap: session=$activeId, sessions=${ordered.size}, messages=${loaded.size}")
    }

    // ===== 会话管理 =====

    /**
     * 新建会话并切过去（标题随后由首条用户消息派生）。
     *
     * @param groupId 所属分组；不在 [groups] 里的 id 一律落回未分组（防御分组刚被删的竞态）。
     *   **缺省继承当前会话所在分组**（2026-10-19 三期）：用户在「写小说」分组里点新建对话，
     *   新对话就该还在这个分组里（人设与能力收窄都跟着走）—— 此前缺省是未分组，
     *   等于每次新建都被踢出分组，还得手动挪回去。删除补偿路径（[deleteSession]）
     *   与 bootstrap 不受影响：那两处调用时 sessions 为空，[currentGroupId] 天然返回未分组。
     */
    fun newSession(groupId: String = currentGroupId()): String {
        // ★ H1（2026-10-12）：生成期间禁止新建 —— 在途那一轮会把过程/正文写进新会话。
        //   UI 侧入口已置灰（ChatSessionsDialog 的 busy 参数），这里是防绕过
        //   （如 deleteSession 的内部补位路径、斜杠指令）。
        if (blockedByGenerating()) return currentSessionId
        // 眼镜计划卡跟着会话切：旧会话若在计划模式，新会话（默认非计划）要收掉计划帧
        val wasPlan = sessionPlanMode(currentSessionId)
        val ctx = appContext
        val id = newSessionId()
        val now = System.currentTimeMillis()
        val meta = ChatSessionMeta(
            id = id,
            title = ChatSessionStore.DEFAULT_TITLE,
            createdAt = now,
            updatedAt = now,
            preview = "",
            messageCount = 0,
            groupId = groupId.takeIf { gid -> gid.isNotEmpty() && groups.any { it.id == gid } }
                ?: UNGROUPED_ID,
        )
        sessions.add(0, meta)
        settleOrder()
        loadGen++ // 作废进行中的加载，防止旧结果覆盖空会话
        // 换会话 = 放弃本轮：旧锚点必须作废（新会话消息 id 重排，撞上就会被误认成本轮过程）
        forgetTraceAnchor()
        currentSessionId = id
        messages.clear()
        msgIdCounter.set(0L)
        ctx?.let { setActiveIdPref(it, id) }
        // 新会话的记忆从零开始（新的空事件流）
        AgentSessionManager.bindSession(id)
        persistIndex()
        if (wasPlan) com.rokidlab.phone.ai.PlanModeGlassesBridge.onPlanModeChanged(false)
        return id
    }

    /** 切换当前会话（异步加载消息；同一 id 重复调用无效） */
    fun switchTo(id: String) {
        if (id == currentSessionId) return
        if (sessions.none { it.id == id }) return
        // ★ H1（2026-10-12）：生成期间禁止切换 —— 在途那一轮会落进新切到的会话。
        if (blockedByGenerating()) return
        val ctx = appContext ?: return
        // 眼镜计划卡跟着会话切（2026-12-17）：旧会话在计划模式、新会话不在（或反之）时
        // 必须同步眼镜过程卡与待批准确认，否则眼镜还挂着上一个会话的计划帧。
        val wasPlan = sessionPlanMode(currentSessionId)
        val nextPlan = sessionPlanMode(id)
        currentSessionId = id
        setActiveIdPref(ctx, id)
        // 记忆跟着切 —— 否则「切到新会话，AI 还记得上一个会话」的老问题会原样复现
        AgentSessionManager.bindSession(id)
        loadSessionMessages(id)
        if (wasPlan != nextPlan) {
            com.rokidlab.phone.ai.PlanModeGlassesBridge.onPlanModeChanged(nextPlan)
        }
    }

    /** 删除会话；删到最后一个会话被删时自动补一个空会话（界面永远有会话可用） */
    fun deleteSession(id: String) {
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx < 0) return
        // ★ H1（2026-10-17 审计修）：生成期间禁止删除 —— 与 new/switch 同口径。
        //   漏这道闸的两条故障路径：① 删**当前**会话 ⇒ 下方 loadSessionMessages
        //   清空 messages，在途轮的过程/答案落进别的会话（正是 H1 要防的事），
        //   且被删的 jsonl 会被在途轮的 append 重新写出、成为索引外僵尸文件；
        //   ② 删**最后一个**会话 ⇒ 下方 newSession() 被门禁静默拦下 ⇒
        //   sessions 空 + persistIndex 把空索引写盘 ⇒ 重启后磁盘上的 jsonl
        //   全部变成索引外孤儿，历史在 UI 上不可见（用户视角=数据被清空）。
        if (blockedByGenerating()) return
        val ctx = appContext
        val deletingCurrent = id == currentSessionId
        val wasPlan = sessionPlanMode(currentSessionId)
        sessions.removeAt(idx)
        if (ctx != null) {
            submit("delete session") { sessionFile(ctx, id).delete() }
            // 任务检查点随会话一并回收（否则 agent_task_<id>.json 成为孤儿，
            // 且会话重建同 id 时旧计划会"复活"）
            com.rokidlab.phone.ai.AgentTaskStore.clear(ctx, id)
            // ★ 2026-10-17 审计修：回收附件 —— chat_attachments 只写不回收，
            //   删会话后该会话的图片/文本附件就成了永久的孤儿（每张 200-500KB）。
            //   判据 = 其余全部会话的 JSONL 里仍被引用的路径；目录内未引用的才删
            //   （见 ChatAttachments.pruneUnreferenced 的双重保险）。
            // ★ 审计修 2026-10-26：sessions 是 SnapshotStateList，后台线程直接遍历
            //   与主线程并发可 CME/脏读误删在用附件 —— 提交任务前先在主线程取快照。
            val sessionSnapshot = sessions.toList()
            submit("prune attachments") {
                val referenced = HashSet<String>()
                sessionSnapshot.forEach { s ->
                    runCatching {
                        ChatHistoryStore.readHistory(sessionFile(ctx, s.id))
                    }.getOrNull().orEmpty().forEach { m ->
                        m.imageUrl?.let(referenced::add)
                        m.filePath?.let(referenced::add)
                    }
                }
                ChatAttachments.pruneUnreferenced(ctx, referenced)
            }
            // 事件流一并删除：会话都没了，AI 记忆留着没有意义（也不该被"审计留痕"绑架）
            AgentSessionManager.forgetSession(ctx, id)
            // 草稿桶一并回收（同口径：会话没了，未发送的文字没有归属）
            clearDraft(id)
        }
        when {
            sessions.isEmpty() -> newSession()
            id == currentSessionId -> {
                val next = sessions[0].id
                currentSessionId = next
                ctx?.let { setActiveIdPref(it, next) }
                AgentSessionManager.bindSession(next)
                loadSessionMessages(next)
            }
        }
        if (deletingCurrent) {
            val nowPlan = sessionPlanMode(currentSessionId)
            if (wasPlan != nowPlan) {
                com.rokidlab.phone.ai.PlanModeGlassesBridge.onPlanModeChanged(nowPlan)
            }
        }
        persistIndex()
    }

    /** 重命名会话（不改 updatedAt，避免重命名把会话顶到列表最前） */
    fun renameSession(id: String, title: String) {
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx < 0) return
        val clean = title.trim().ifBlank { ChatSessionStore.DEFAULT_TITLE }
        if (sessions[idx].title == clean) return
        sessions[idx] = sessions[idx].copy(title = clean)
        persistIndex()
    }

    /**
     * 设置某个会话的**附加提示词**（空串 = 取消）。见 [ChatSessionMeta.systemPrompt]。
     *
     * 它**不进消息列表**、不落会话消息文件，只改索引 —— 它是会话的"配置"，不是"内容"。
     */
    fun setSessionPrompt(id: String, prompt: String) {
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx < 0) return
        val clean = prompt.trim()
        if (sessions[idx].systemPrompt == clean) return
        sessions[idx] = sessions[idx].copy(systemPrompt = clean)
        persistIndex()
    }

    /**
     * 给某个分组的人设**追加**一条偏好（P2 半自动提示词采纳落地用）。
     * 只加不减、已包含则跳过；写入必须回主线程（[android.os.Handler] 主线程 post）。
     * 返回是否真的写入。
     */
    fun appendGroupPrompt(id: String, addition: String): Boolean {
        val idx = groups.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val add = addition.trim()
        if (add.isEmpty()) return false
        val cur = groups[idx].systemPrompt.trimEnd()
        if (cur.contains(add)) return false
        groups[idx] = groups[idx].copy(systemPrompt = if (cur.isEmpty()) add else cur + "\n" + add)
        persistGroups()
        return true
    }

    /**
     * 直接设置某个分组的提示词（P2/P3 提示词回滚用，替换整个字段内容）。
     * 写入必须回主线程。返回是否真的写入（值未变返回 false）。
     */
    fun setGroupPrompt(id: String, prompt: String): Boolean {
        val idx = groups.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val clean = prompt.trim()
        if (groups[idx].systemPrompt == clean) return false
        groups[idx] = groups[idx].copy(systemPrompt = clean)
        persistGroups()
        return true
    }

    /** 某个会话的附加提示词（空串 = 没设） */
    fun sessionPrompt(id: String): String =
        sessions.firstOrNull { it.id == id }?.systemPrompt.orEmpty()

    /**
     * **当前会话**的附加提示词；没设或为空时返回 null（调用方据此不往提示词里塞空块）。
     *
     * 取 null 而不是空串：拼提示词的那一侧要区分"没设"与"设了但是空的"，
     * 前者不该在 system 消息里留下一个空的标题行。
     */
    fun currentSessionPrompt(): String? = sessionPrompt(currentSessionId).takeIf { it.isNotBlank() }

    // ===== 计划模式（只读期，2026-12-16 v12）=====

    /**
     * 设置某个会话的**计划模式**开关（见 [ChatSessionMeta.planMode] 与 `PlanMode`）。
     *
     * 只改索引（会话配置，不是消息）；与 [setSessionPrompt] 同一种落盘纪律。
     * UI 侧点了横幅的「批准执行」/「退出」、或 `/plan` 入口打开时调用。
     */
    fun setSessionPlanMode(id: String, enabled: Boolean) {
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx < 0) return
        if (sessions[idx].planMode == enabled) return
        sessions[idx] = sessions[idx].copy(
            planMode = enabled,
            // 进入时刻打点（横幅用它区分「本模式内新出的计划」与上一任务的残留卡）；
            // 退出/关闭清 0。
            planModeSince = if (enabled) System.currentTimeMillis() else 0L,
        )
        persistIndex()
        // 眼镜过程卡联动（2026-12-17：计划并入过程时间线，PlanModeGlassesBridge 内部投后台队列，主线程直接调安全）
        com.rokidlab.phone.ai.PlanModeGlassesBridge.onPlanModeChanged(enabled)
    }

    /** 某个会话是否处于计划模式 */
    fun sessionPlanMode(id: String): Boolean =
        sessions.firstOrNull { it.id == id }?.planMode == true

    /**
     * 某个会话**进入计划模式的时刻**（epoch ms；不在计划模式 = 0）。
     * 见 [ChatSessionMeta.planModeSince]。
     */
    fun sessionPlanModeSince(id: String): Long =
        sessions.firstOrNull { it.id == id }?.planModeSince ?: 0L

    /** **当前会话**进入计划模式的时刻（横幅判「计划是否本模式内生成」用） */
    fun currentSessionPlanModeSince(): Long = sessionPlanModeSince(currentSessionId)

    /** **当前会话**是否处于计划模式（UI 泳道工具执行侧 / 装配侧的回退取值） */
    fun currentSessionPlanMode(): Boolean = sessionPlanMode(currentSessionId)

    // ===== 临时对话（本会话不记忆，2026-12-17）=====

    /**
     * 设置某个会话**不记忆**（临时对话）：true = 不读/不写会话记忆与长期记忆。
     * 与 [setSessionPlanMode] 同一种"会话配置"落盘纪律（只改索引）。
     * 开启时若就是当前会话，顺手把已积累的事件流/任务检查点清掉（用户意图就是"别记"）。
     */
    fun setSessionNoMemory(id: String, enabled: Boolean) {
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx < 0) return
        if (sessions[idx].noMemory == enabled) return
        sessions[idx] = sessions[idx].copy(noMemory = enabled)
        persistIndex()
        if (enabled && id == currentSessionId) {
            com.rokidlab.phone.ai.AgentSessionManager.clear()
            appContext?.let { com.rokidlab.phone.ai.AgentTaskStore.clear(it, id) }
        }
    }

    /** 某个会话是否「不记忆」（临时对话） */
    fun sessionNoMemory(id: String): Boolean =
        sessions.firstOrNull { it.id == id }?.noMemory == true

    /** **当前会话**是否「不记忆」（装配侧回退取值） */
    fun currentSessionNoMemory(): Boolean = sessionNoMemory(currentSessionId)

    /** 切换当前会话的「不记忆」开关（`/temp` 指令与 UI 入口共用），返回切换后的状态 */
    fun toggleCurrentSessionNoMemory(): Boolean {
        val id = currentSessionId
        val next = !sessionNoMemory(id)
        setSessionNoMemory(id, next)
        return next
    }

    // ===== 分组管理（2026-10-19：一个分组 = 一套独立 agent 配置） =====

    /** 未分组常量（= [ChatGroupStore.UNGROUPED]，本地常量省一次跨对象引用） */
    const val UNGROUPED_ID = ""

    private fun newGroupId(): String = "g" + UUID.randomUUID().toString().replace("-", "").take(10)

    /**
     * 写分组索引（与会话索引同样走**原子写**：分组配置也是「读旧+改+写回」序列，
     * 裸写被杀 ⇒ 半截 JSON ⇒ bootstrap 静默按空处理 ⇒ 分组全丢）。
     */
    private fun persistGroups() {
        val ctx = appContext ?: return
        val snapshot = ChatGroupStore.toGroupsJson(groups.toList())
        submit("persist groups") { writeTextFileAtomically(groupsFile(ctx), snapshot) }
    }

    /** 当前会话所属分组的 id（未分组返回空串） */
    fun currentGroupId(): String =
        sessions.firstOrNull { it.id == currentSessionId }?.groupId ?: UNGROUPED_ID

    /**
     * **任意会话**所属分组的 id（未分组 / 查不到返回空串）。
     * 供长期记忆按会话解析作用域用（[com.rokidlab.phone.ai.LongTermMemoryManager.scopeForSession]）——
     * 异步轮（眼镜语音/主动轮）跑的时候 `currentSessionId` 可能已经切走，必须按会话 id 取。
     * 只读快照状态，可从任意线程调用。
     */
    fun sessionGroupId(sessionId: String): String =
        sessions.firstOrNull { it.id == sessionId }?.groupId ?: UNGROUPED_ID

    /**
     * 该分组是否额外使用**账户级**长期记忆（默认 true）。
     *
     * 对标 Claude Projects 的 “Use account memory”：关闭后本组对话只看到本组记忆，
     * 完全隔离；打开（默认）则「本组记忆 + 账户记忆」都可见、组内会话共享本组记忆。
     * 经验教训（工具失败沉淀）不受影响，始终跨分组共享。
     * 查不到分组（已删除/悬空 id）按 true 兜底。
     */
    fun groupUseAccountMemory(groupId: String): Boolean =
        groups.firstOrNull { it.id == groupId }?.useAccountMemory ?: true

    /** 某个分组的提示词（空串 = 没设） */
    fun groupPrompt(groupId: String): String =
        groups.firstOrNull { it.id == groupId }?.systemPrompt.orEmpty()

    /**
     * **当前会话所属分组**的提示词；没设或为空时返回 null。
     * 语义与 [currentSessionPrompt] 同口径：调用方要区分「没设」与「设了但是空的」。
     */
    fun currentGroupPrompt(): String? = groupPrompt(currentGroupId()).takeIf { it.isNotBlank() }

    /**
     * 分组提示词 + 会话提示词**合并**成一条追加段（分组在前、会话在后）。
     *
     * 为什么在 [ChatStateHolder] 合并而不是让调用方各自读两份：合并点是**唯一**的，
     * 调用方（AiConversationService.sendAiTextMessage）只有一行改动；任何一条新入口
     * （眼镜语音 / 定时任务）只要照常传 sessionPrompt 就自动带上分组人设，不会漏。
     * 两段都在分组与会话各自的配置里编辑，这里只负责拼装顺序。
     */
    internal fun combineGroupPrompt(sessionPrompt: String?): String? =
        // 4a-2：合并逻辑下沉为纯函数（ai.session.AgentTurnContext.combinePrompts），
        // 与 headless 泳道的入口合并共用同一份实现；这里只负责取「当前分组」的人设。
        com.rokidlab.phone.ai.session.AgentTurnContext.combinePrompts(
            currentGroupPrompt(),
            sessionPrompt,
        )

    /**
     * **当前会话所属分组**的工具收窄范围；未分组或该组没有任何收窄配置时返回 null。
     *
     * 装配侧（`ToolRegistry.schemasFor` 的 groupScope）与审批侧
     * （`ApprovalGate.preExecute` 的 groupDisabled）都从这里取 —— 同一份状态、
     * 同一个解析函数，从结构上排除「开关与执行判定分裂」。
     *
     * ⚠️ 可从任意线程调用（工具执行线程 / AIUI 网关 worker 都会读）：只读
     * Compose 快照状态，不写。写侧（createGroup/updateGroup）仍在主线程。
     */
    fun currentGroupToolScope(): GroupToolScope? {
        val g = groups.firstOrNull { it.id == currentGroupId() } ?: return null
        return GroupToolScope.resolve(
            groupId = g.id,
            disabledTools = g.disabledTools,
            disabledMcpServers = g.disabledMcpServers,
            mcpToolNamesOfServer = McpRegistry::activeToolNamesOfServer,
        )
    }

    /** 当前分组排除的技能名集合（空集 = 不收窄；未分组恒为空集） */
    fun currentGroupDisabledSkills(): Set<String> =
        groups.firstOrNull { it.id == currentGroupId() }?.disabledSkills ?: emptySet()

    /**
     * 某个分组的专属模型配置；未配置（或配置残缺、钥匙失效）返回 null = 跟随全局。
     *
     * 为什么要 `ctx`：UI 产出的选择式配置只存 `providerId + modelName`，baseUrl / apiKey
     * 在 [com.rokidlab.phone.ai.llm.ProviderStore] 钥匙串里 —— 解析必须读钥匙串。
     *
     * ⚠️ 2026-12-13 修复（用户实测：「分组选好模型后，外面对话窗口还是普通对话的模型」）：
     *   旧实现是一个 `provider = null` 的版本，对**选择式**（也就是 UI 唯一产出的形态）
     *   恒返回 null —— 于是「分组选的模型」只有角色派活那条链自己带 Context 另解析了一次，
     *   主对话永远读全局。那个恒 null 的重载已删除，避免再被当成"跟随全局的合理实现"误用。
     *
     * 与 [currentGroupToolScope] 同一套「读快照、返回不可变值」模式：要么完整可用，要么明确 null。
     */
    fun groupModelConfig(groupId: String, ctx: Context): com.rokidlab.phone.domain.AiConfig? {
        val g = groups.firstOrNull { it.id == groupId } ?: return null
        if (!g.hasModelOverride()) return null
        val provider = g.modelProviderId.takeIf { it.isNotBlank() }
            ?.let { com.rokidlab.phone.ai.llm.ProviderStore.get(ctx, it) }
        return ChatGroupStore.resolveModelConfig(g, provider)
    }

    /** 当前会话所属分组的专属模型；未配置返回 null = 跟随全局 */
    fun currentGroupModelConfig(ctx: Context): com.rokidlab.phone.domain.AiConfig? =
        currentGroupId().let { if (it.isBlank()) null else groupModelConfig(it, ctx) }

    /**
     * 只改分组的专属模型（对话窗口模型选择器 / 供应商页「使用」的写入口）。
     *
     * 为什么不复用 [updateGroup]：那个是**全量覆盖**（人设 + 收窄 + 模型一次全写），
     * 从对话窗口改模型时手上只有「分组 id + 供应商 + 模型」，拿旧快照回填其余字段
     * 会把并发的分组编辑覆盖掉（读旧+改+写回的典型丢更新）。
     *
     * @param providerId 供应商 id（空 = 清掉分组模型，回到「跟随全局」）
     */
    fun setGroupModel(groupId: String, providerId: String, modelName: String) {
        val idx = groups.indexOfFirst { it.id == groupId }
        if (idx < 0) return
        // 两项要么全落要么全清 —— 与 ChatGroupStore.usesProviderRef 同一条纪律的两端；
        // 同时清掉旧版手填三项（选择式一旦生效，明文 key 不该继续留在分组文件里）
        val useRef = providerId.isNotBlank() && modelName.isNotBlank()
        groups[idx] = groups[idx].copy(
            modelProviderId = if (useRef) providerId.trim() else "",
            modelName = if (useRef) modelName.trim() else "",
            modelBaseUrl = "",
            modelApiKey = "",
        )
        persistGroups()
    }

    /**
     * 任意分组的工具收窄范围（[currentGroupToolScope] 的按 id 版本）。
     *
     * 为什么收口在 store 侧而不是让调用方自己拼：`GroupToolScope.resolve` 的
     * `mcpToolNamesOfServer` 参数要接 [McpRegistry]——这个依赖只有 store 层该有，
     * ai 层（角色派活）按分组 id 取范围时必须走同一入口，才能保证
     * 「装配侧与审批侧同源」的既有承诺不破。
     */
    fun groupToolScopeOf(groupId: String): GroupToolScope? {
        val g = groups.firstOrNull { it.id == groupId } ?: return null
        return GroupToolScope.resolve(
            groupId = g.id,
            disabledTools = g.disabledTools,
            disabledMcpServers = g.disabledMcpServers,
            mcpToolNamesOfServer = McpRegistry::activeToolNamesOfServer,
        )
    }

    /**
     * 分组名去重：与既有分组重名时追加「（2）」「（3）」…（2026-10-19 三期）。
     *
     * 为什么不拒绝重名而是自动加后缀：对话框确认即生效，弹错误让用户重新想名字
     * 比帮他加个后缀更烦；而分组列表**只按名字分辨**（组头没有第二标识），
     * 两个「写作」会让用户点错分组、改错配置。
     *
     * @param excludeId 更新场景传入被编辑分组自己的 id —— 名字没变时不该被判重名
     */
    private fun uniqueGroupName(raw: String, excludeId: String? = null): String {
        val base = raw.trim().ifBlank { "分组" }
        val taken = groups.filter { it.id != excludeId }.map { it.name }.toSet()
        if (base !in taken) return base
        var i = 2
        while ("$base（$i）" in taken) i++
        return "$base（$i）"
    }

    /**
     * 新建分组，返回分组 id。
     *
     * 📌 **刻意不走 [blockedByGenerating] 门禁**：分组 CRUD 只改索引元数据，不碰任何
     * 会话消息文件 —— 在途轮照旧写它自己的会话文件，不受影响（门禁防的是「在途轮
     * 写错会话」这类消息错位，分组操作不会造成）。移动/删除分组同理，见各自注释。
     */
    fun createGroup(
        name: String,
        systemPrompt: String = "",
        disabledTools: Set<String> = emptySet(),
        disabledMcpServers: Set<String> = emptySet(),
        disabledSkills: Set<String> = emptySet(),
        modelProviderId: String = "",
        modelName: String = "",
        useAccountMemory: Boolean = true,
    ): String {
        val id = newGroupId()
        groups.add(
            ChatGroupMeta(
                id = id,
                name = uniqueGroupName(name),
                createdAt = System.currentTimeMillis(),
                systemPrompt = systemPrompt.trim(),
                disabledTools = disabledTools.filterTo(LinkedHashSet()) { it.isNotBlank() },
                disabledMcpServers = disabledMcpServers.filterTo(LinkedHashSet()) { it.isNotBlank() },
                disabledSkills = disabledSkills.filterTo(LinkedHashSet()) { it.isNotBlank() },
                modelProviderId = modelProviderId.trim(),
                modelName = modelName.trim(),
                useAccountMemory = useAccountMemory,
            )
        )
        persistGroups()
        return id
    }

    /** 更新分组的全部可配置项（分组编辑对话框的唯一写入口；id 与 createdAt 不可改） */
    fun updateGroup(
        id: String,
        name: String,
        systemPrompt: String,
        disabledTools: Set<String> = emptySet(),
        disabledMcpServers: Set<String> = emptySet(),
        disabledSkills: Set<String> = emptySet(),
        modelProviderId: String = "",
        modelName: String = "",
        useAccountMemory: Boolean = true,
    ) {
        val idx = groups.indexOfFirst { it.id == id }
        if (idx < 0) return
        // 两项要么全落、要么全清：只选供应商没选模型（或反之）按未配置整体清空 —— 与
        // ChatGroupStore.usesProviderRef 的"两项全齐才生效"是同一条纪律的两端。
        // 顺带把旧版手填三项清掉：UI 已改为选择式，保存一次即完成迁移，
        // 不再让 apiKey 明文留在新写出的分组文件里。
        val useRef = modelProviderId.isNotBlank() && modelName.isNotBlank()
        groups[idx] = groups[idx].copy(
            name = uniqueGroupName(name, excludeId = id),
            systemPrompt = systemPrompt.trim(),
            disabledTools = disabledTools.filterTo(LinkedHashSet()) { it.isNotBlank() },
            disabledMcpServers = disabledMcpServers.filterTo(LinkedHashSet()) { it.isNotBlank() },
            disabledSkills = disabledSkills.filterTo(LinkedHashSet()) { it.isNotBlank() },
            modelProviderId = if (useRef) modelProviderId.trim() else "",
            modelName = if (useRef) modelName.trim() else "",
            modelBaseUrl = "",
            modelApiKey = "",
            useAccountMemory = useAccountMemory,
        )
        persistGroups()
    }

    /**
     * 删除分组：**分组内会话保留**，全部移回未分组（数据安全优先——删配置不该连带删历史；
     * 要删会话去会话卡片上逐个删）。同样不碰消息文件，无需生成门禁。
     */
    fun deleteGroup(id: String) {
        val idx = groups.indexOfFirst { it.id == id }
        if (idx < 0) return
        groups.removeAt(idx)
        var moved = false
        sessions.indices.forEach { i ->
            if (sessions[i].groupId == id) {
                sessions[i] = sessions[i].copy(groupId = UNGROUPED_ID)
                moved = true
            }
        }
        // 分组自己的长期记忆不跟着分组一起消失：并入账户级（group_id 置空），
        // 会话已移回未分组且默认用账户记忆，所以这些记忆仍然可用、不会变成孤儿行。
        appContext?.let { ctx ->
            runCatching { com.rokidlab.phone.ai.LongTermMemoryManager.migrateGroup(ctx, id) }
                .onFailure { LogCollector.w(TAG, "deleteGroup: migrate memories failed", it) }
        }
        persistGroups()
        if (moved) persistIndex()
    }

    /**
     * 把会话移动到分组（groupId 为空串 = 移出分组）。只改索引元数据，无生成门禁
     * （同 [deleteGroup] 的理由：在途轮写的是会话消息文件，与归属无关）。
     */
    fun moveSessionToGroup(sessionId: String, groupId: String) {
        val sIdx = sessions.indexOfFirst { it.id == sessionId }
        if (sIdx < 0) return
        val target = groupId.takeIf { it.isNotEmpty() && groups.any { g -> g.id == it } }
            ?: UNGROUPED_ID
        if (sessions[sIdx].groupId == target) return
        sessions[sIdx] = sessions[sIdx].copy(groupId = target)
        persistIndex()
    }

    /**
     * 清空**当前会话**（聊天记录 + AI 上下文记忆 + 任务检查点 + 计划模式，全部一起清）。
     *
     * 返回 true = 已清空；false = 被门禁拦下（调用方须据此给用户可见提示）。
     *
     * ★ 2026-12-17 记忆边界收口：以前这里只清消息，AI 事件流要调用方另调
     *   `clearAgentHistory()`，而任务检查点（当时是全局单槽）与计划模式**根本没清** ——
     *   用户清完对话后 AI 还挂着「上次任务还有两步没做 / 说继续接着做」，眼镜还停在
     *   待批准计划帧。现在统一在本方法内收口：
     *     1. 消息（内存 + 会话文件）
     *     2. AI 上下文记忆（`AgentSessionManager.clear()` → 当前会话事件流 wipe）
     *     3. 任务检查点（`AgentTaskStore.clear(ctx, id)`，按会话清）
     *     4. 计划模式位（关掉并通知眼镜收起计划帧 + 撤掉待批准确认）
     *   长期记忆（用户事实/经验教训）是跨会话共享的，不清（设置页有独立入口）。
     */
    fun clear(): Boolean {
        // ★ H1（2026-10-17 审计修）：生成期间禁止清空 —— 屏幕清了，几秒后在途轮的
        //   过程卡与回复会原样长回来（用户视角"清了没生效"）；且清事件流
        //   与在途轮竞态会把该轮 turn 从 1 重算，UI 与事件流永久对不上。
        // ★ 审计修 2026-10-26：原来静默 return，调用方（确认弹窗）无从区分"清了"与
        //   "被拦"，仍会照调 clearAgentHistory 绕过门禁 —— 改为返回 Boolean。
        if (blockedByGenerating()) return false
        val ctx = appContext ?: return false
        val id = currentSessionId
        forgetTraceAnchor()
        messages.clear()
        msgIdCounter.set(0L)
        submit("clear session") { ChatHistoryStore.rewrite(sessionFile(ctx, id), emptyList()) }
        // 该会话的 AI 上下文记忆（事件流）一并清掉：清空对话 = 这条对话的「记忆」也归零
        com.rokidlab.phone.ai.AgentSessionManager.clear()
        // 该会话的任务检查点（计划/产物/中断原因）一并清掉：否则清完还说「说继续接着做」
        com.rokidlab.phone.ai.AgentTaskStore.clear(ctx, id)
        // ★ 2026-12-05 用户反馈：清空后标题栏还挂着老标题，重进才变"新对话" ——
        //   上面只清了消息，会话元数据（标题/预览/条数）没动。同步重置：界面立即回
        //   "新对话"，下一轮首条消息会按 isFirstTurn（messageCount==0）重新派生标题；
        //   之前排队的标题精炼回写时按"当前标题是否还是触发时的标题"自校验，会主动放弃。
        // ★ 2026-12-17：计划模式位一并关掉（清空后不该还停在只读调研期，眼镜也不该
        //   还挂着待批准计划帧）—— 变动时通知眼镜收起。
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx >= 0) {
            val wasPlan = sessions[idx].planMode
            sessions[idx] = sessions[idx].copy(
                title = ChatSessionStore.DEFAULT_TITLE,
                preview = "",
                messageCount = 0,
                planMode = false,
                planModeSince = 0L,
            )
            if (wasPlan) {
                com.rokidlab.phone.ai.PlanModeGlassesBridge.onPlanModeChanged(false)
            }
        }
        touchSession()
        return true
    }

    /**
     * 当前会话是否存在**可清空的内容**（聊天消息 / AI 上下文记忆 / 任务检查点 / 计划模式）。
     *
     * 清空入口的判空不能只看 `messages.isNotEmpty()`：消息为空但事件流或任务检查点仍有
     * 残留（历史缺陷/中途异常）时，用户点清空会被判成"没东西可清"而点不动。
     */
    fun hasClearableContent(): Boolean {
        if (messages.isNotEmpty()) return true
        if (sessionPlanMode(currentSessionId)) return true
        if (com.rokidlab.phone.ai.AgentSessionManager.getHistory().isNotEmpty()) return true
        val ctx = appContext ?: return false
        return runCatching {
            com.rokidlab.phone.ai.AgentTaskStore.readCard(ctx, currentSessionId) != null
        }.getOrDefault(false)
    }

    /** 后台加载指定会话的消息（带代际校验，快速连点切会话时旧结果作废） */
    private fun loadSessionMessages(id: String) {
        val ctx = appContext ?: return
        val gen = ++loadGen
        // 切会话 = 放弃本轮：旧锚点作废（见 forgetTraceAnchor），再换掉整个列表
        forgetTraceAnchor()
        messages.clear()
        msgIdCounter.set(0L)
        submit("load session") {
            val loaded = ChatHistoryStore.readHistory(sessionFile(ctx, id))
            mainHandler.post {
                // 期间用户又切走了：丢弃本次结果，避免把别的会话内容填进来
                if (gen != loadGen || currentSessionId != id) return@post
                messages.clear()
                messages.addAll(loaded)
                resetIdCounter(loaded)
            }
        }
    }

    // ===== 消息级操作 =====

    /**
     * 删除单条消息。
     *
     * JSONL 是追加式的，"删中间一条"没法靠追加表达（追加只能覆盖同 id），
     * 因此这里整体重写当前会话文件 —— 单会话上限 [MAX_HISTORY] 条，重写成本可忽略。
     */
    fun deleteMessage(id: Long) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        // ★ H1（2026-10-17 审计修）：生成期间禁止删消息 —— 删掉的若正是在途那一轮，
        //   dropFromTurn 会把**还在跑**的轮次一起作废（UI 可见、模型上下文里没有），
        //   且锚点被删会悬空（本轮后续步骤另起一张过程卡，一轮两卡）。
        if (blockedByGenerating()) return@runOnMain
        // ★ 2026-10-17 审计修：被删消息正是本轮锚点时一并作废（防悬空锚点）。
        if (messages.getOrNull(idx)?.id == traceAnchorId) forgetTraceAnchor()
        // ★ 2026-10-09：删消息要**同步作废事件流里对应的那一轮**，否则"删了它还记得" ——
        //   界面少了这条，模型上下文里还留着，下一轮照着它回答。
        //   判据取被删消息自己的轮号（ChatMsg.turn 就是事件流的轮号，写入时一一对应），
        //   并作废该轮及其之后（删中间一条 ⇒ 后续轮次建立在这个上下文上，一并失效）。
        val deadTurn = messages[idx].turn
        messages.removeAt(idx)
        if (deadTurn != null && deadTurn > 0) {
            com.rokidlab.phone.ai.AgentSessionManager.dropFromTurn(deadTurn)
        }
        persistAll()
        touchSession()
    }

    /**
     * 关闭手机端 HUD 预览卡（2026-10-25 用户要求：「预览只有放大没有关闭」）。
     *
     * 只认 `hud://` 预览消息（[GlassHudToolProvider.postPreviewToChat] 落的户）——
     * 普通图片/文件消息传进来直接忽略，这条路摸不到它们。
     *
     * 两种落点（[addImage] 的合并逻辑决定预览图挂在哪儿）：
     *  - 独立预览消息（非用户、无过程、正文空或只是 caption）⇒ 整条移除；
     *  - 合并进 AI 回复气泡的（本轮锚点在，图挂在那条上）⇒ 只摘 imageUrl 留正文，
     *    caption 占位文案一并清掉（图没了它也没有存在意义）。
     *
     * ⚠️ 与 [deleteMessage] 的差别：**不查 [blockedByGenerating]**。预览卡多半在模型
     * 还在输出时就出现（工具轮里落的户），生成期禁删会让关闭按钮变成死键——用户点了
     * 没反应比"一轮两卡"更糟。锚点安全照查（摘到锚点先 [forgetTraceAnchor]）。
     * 事件流不受影响：预览消息 turn=null（[addImage] 不传轮号），没有轮可作废。
     */
    fun dismissHudPreview(id: Long) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        val m = messages[idx]
        if (m.imageUrl?.startsWith("hud://") != true) return@runOnMain
        val previewOnly = !m.isUser && m.trace.isEmpty() &&
            GlassHudToolProvider.isPreviewCaption(appContext, m.content)
        if (previewOnly) {
            // 整条就是预览卡：移除（锚点检查同 deleteMessage，防悬空锚点）
            if (m.id == traceAnchorId) forgetTraceAnchor()
            messages.removeAt(idx)
        } else {
            // 合并进回复气泡：只摘图（caption 是占位文案，一并清）
            val content = if (GlassHudToolProvider.isPreviewCaption(appContext, m.content)) "" else m.content
            val stripped = m.copy(imageUrl = null, content = content)
            messages[idx] = stripped
            persist(stripped)
        }
        persistAll()
        touchSession()
    }

    /**
     * 删除 [id] **及其之后**的全部消息（编辑重发 / 重新生成用）。
     *
     * 语义是"回退到这条之前"：编辑重发时先删掉该用户消息之后的所有内容再重发，
     * 重新生成时删掉末尾那条 AI 回复。
     */
    fun truncateFrom(id: Long) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        // ★ H1（2026-10-17 审计修）：同 [deleteMessage] —— 生成期间禁止截断
        //   （编辑重发/重新生成会砍掉在途轮的消息，dropFromTurn 波及仍在跑的轮次）。
        if (blockedByGenerating()) return@runOnMain
        // ★ 2026-10-17 审计修：截断范围**覆盖**锚点时一并作废（防悬空锚点）。
        //   判据用 any 不用 none：锚点在截断范围外（更早的位置）时必须保留。
        if (traceAnchorId != 0L && messages.drop(idx).any { it.id == traceAnchorId }) {
            forgetTraceAnchor()
        }
        // ⚠️ 2026-10-09：与 [deleteMessage] 同款同步。这里砍掉的是"从该条起**全部**"，
        //   而事件流侧的 `dropLastTurn` 只切**最后一轮** —— 口径不一致会让被砍掉的那些轮
        //   仍然进模型上下文（编辑靠前的一条消息时，后面若干轮模型照旧引用）。
        val deadTurn = messages[idx].turn
        while (messages.size > idx) messages.removeAt(messages.size - 1)
        if (deadTurn != null && deadTurn > 0) {
            com.rokidlab.phone.ai.AgentSessionManager.dropFromTurn(deadTurn)
        }
        persistAll()
        touchSession()
    }

    /** 替换单条消息的正文（编辑重发时更新那条用户消息） */
    fun replaceMessage(id: Long, content: String) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        messages[idx] = messages[idx].copy(content = content)
        persistAll()
        touchSession()
    }

    /**
     * 本轮"正文伴侣"：[holderIdx] 之后、仍在**同一轮**范围内的流式正文气泡。
     *
     * 工具轮的回答会分家（过程卡在锚点消息、流式正文在其后另起一条，见 [placeReply]），
     * 版本归档 / 翻页必须把两者当成**一版** —— 否则翻页只换过程卡、正文纹丝不动。
     *
     * 扫描在首个用户消息 / 下一条过程卡（带 trace）/ 运行卡 / 失败提示条处停：
     * 越过它们就进了别的轮次。文件 / 图片 / 状态气泡跳过（可能横在本轮中间）。
     * 找不到（纯闲聊：正文与过程同体）返回 -1。
     */
    private fun replyCompanionIndex(holderIdx: Int): Int {
        var found = -1
        for (j in holderIdx + 1 until messages.size) {
            val m2 = messages[j]
            if (m2.isUser || m2.trace.isNotEmpty() || m2.runId != null || m2.failed) break
            if (m2.isStatus) continue
            if (m2.filePath == null && m2.imageUrl == null && m2.content.isNotBlank()) found = j
        }
        return found
    }

    /**
     * 重新生成（P2b 版本化回溯）：与 [truncateFrom] 的差别是**保留被重答的那条 AI 消息** ——
     * 旧回答先归档进它的 [ChatMsg.versions]，主字段清空后作为新一版的落点：
     * 纯闲聊轮它仍是末尾正文气泡（[appendAiDelta] 往里流），工具轮它会被 [upsertTrace]
     * 的"空占位复用"分支重新锚定成过程卡 —— 新一版无论形态如何都落在同一条消息上，
     * 版本归档与翻页不会跟回答分家。
     *
     * @param newTurn 新一轮的轮号：直接写进复用消息 —— 收尾判据 [belongsToCurrentTurn]
     *   要求轮号匹配（或为空），不写的话纯闲聊轮收尾会因旧轮号不匹配另起新消息，
     *   版本归档与正文就此脱钩（新轮号同时让记录图在本轮生成期间就能对上）。
     *
     * 其后全部消息照 [truncateFrom] 语义移除（含事件流按旧轮号作废）。
     */
    fun beginRegeneration(id: Long, newTurn: Int) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        if (blockedByGenerating()) return@runOnMain
        val m = messages[idx]
        // ① 归档被重答的版本。正文可能流在"伴侣"气泡里（工具轮分家），截断之后就没了
        //    —— 先把过程与正文拼回一版完整回答再入库。
        val companion = messages.getOrNull(replyCompanionIndex(idx))
        val dying = MsgVersion(
            content = companion?.content ?: m.content,
            trace = m.trace,
            usage = companion?.usage ?: m.usage,
            time = companion?.time ?: m.time,
            partial = (companion?.partial ?: false) || m.partial,
        )
        val versions = if (dying.content.isNotBlank() || dying.trace.isNotEmpty()) {
            // 对换不变式保证主字段的版本不在 versions 里（不会重复归档）；空回答（失败重答）
            // 不值得占一个版本位
            m.versions + dying
        } else {
            m.versions
        }
        // ② 其后全部移除（口径与 truncateFrom 一致：事件流按被截首轮作废）
        if (traceAnchorId != 0L && messages.drop(idx).any { it.id == traceAnchorId }) {
            forgetTraceAnchor()
        }
        val deadTurn = m.turn
        while (messages.size > idx + 1) messages.removeAt(messages.size - 1)
        // ③ 主字段清空：这条消息变成新一版的落点。轮号先记后换（deadTurn 已捕获）
        messages[idx] = m.copy(
            versions = versions,
            versionIndex = versions.size,
            content = "",
            trace = emptyList(),
            usage = null,
            partial = false,
            failed = false,
            turn = newTurn,
        )
        if (deadTurn != null && deadTurn > 0) {
            com.rokidlab.phone.ai.AgentSessionManager.dropFromTurn(deadTurn)
        }
        persistAll()
        touchSession()
    }

    /**
     * 版本翻页（P2b ‹N/N›）：把 [ChatMsg.versions] 中第 [index] 个版本换到主字段显示，
     * 当前主字段的版本换进去存放 —— **对换**保证两边合计恒等于全部历史版本、每版一份，
     * 重新生成只追加、永不覆盖。
     *
     * [index] == versions.size 表示"主字段槽位"（最新一版）：把之前换出去的那版换回来。
     * 生成期间拒绝切换（在途正文被换进归档会把流式打乱）；纯主线程，落盘整体重写。
     */
    fun switchVersion(id: Long, index: Int) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        if (blockedByGenerating()) return@runOnMain
        val m = messages[idx]
        if (m.versions.isEmpty()) return@runOnMain
        if (index < 0 || index > m.versions.size || index == m.versionIndex) return@runOnMain
        // 主字段此刻显示的版本：正文可能在"伴侣"气泡里（工具轮分家），拼回完整一版再对换
        val companionIdx = replyCompanionIndex(idx)
        val companion = messages.getOrNull(companionIdx)
        val snap = MsgVersion(
            content = companion?.content ?: m.content,
            trace = m.trace,
            usage = companion?.usage ?: m.usage,
            time = companion?.time ?: m.time,
            partial = (companion?.partial ?: false) || m.partial,
        )
        val toMain = if (index == m.versions.size) m.versions[m.versionIndex] else m.versions[index]
        val putAt = if (index == m.versions.size) m.versionIndex else index
        // 空版本（失败重答后的空主字段）不值得存档：直接丢弃而不是换进 versions
        val blankSnap = snap.content.isBlank() && snap.trace.isEmpty()
        val vers = m.versions.toMutableList()
        if (blankSnap) vers.removeAt(putAt) else vers[putAt] = snap
        messages[idx] = m.copy(
            trace = toMain.trace,
            // 分家形态（有伴侣）：正文/用量/时间留在伴侣气泡上，这里只换过程与归档账目；
            // 合体形态（纯闲聊）：全部换到主字段
            content = if (companion == null) toMain.content else m.content,
            usage = if (companion == null) toMain.usage else null,
            time = if (companion == null) toMain.time else m.time,
            partial = if (companion == null) toMain.partial else m.partial,
            versions = vers,
            versionIndex = if (blankSnap) index.coerceAtMost(vers.size) else index,
        )
        if (companion != null) {
            messages[companionIdx] = companion.copy(
                content = toMain.content,
                usage = toMain.usage,
                time = toMain.time,
                partial = toMain.partial,
            )
        }
        persistAll()
        touchSession()
    }

    /**
     * 一个**按会话归组**的落盘历史（供跨会话检索工具使用）。
     *
     * 存在的理由就是 [readPersistedSessions] 的 ★ 注释：扁平列表丢掉的那个字段，
     * 恰恰是模型判断"这句是不是当前这次对话说的"的唯一依据。
     */
    internal data class PersistedSession(
        val id: String,
        val title: String,
        val updatedAt: Long,
        val messages: List<ChatMsg>,
        /** 所属分组（空串 = 未分组）；分组间隔离的过滤判据，见 [ChatSessionMeta.groupId] */
        val groupId: String = "",
    )

    /**
     * 供「跨会话检索」Agent 工具读取落盘历史（**按会话分组**）。
     *
     * ★ 本 API **取代**了原先的 `readPersistedHistory()`（已删除）。原因不是"想要个新接口"，
     *   而是旧接口的形状本身会制造 bug：它把**全部会话拼成一条扁平列表**，会话身份在那一步
     *   就丢了。消费方（`search_past_conversations`）于是把它渲染成"一次对话的最近 N 轮" ——
     *   模型看到的是一条连贯的"刚才"，而它其实是**两个会话**的内容交错。
     *   真机症状（2026-09-19 复现）：新建一个对话问「刚才聊什么了」，模型答
     *   "刚才咱聊了两件事：一是您让我记住叫您周哥，二是您问附近有什么好吃的" ——
     *   第二件事发生**在另一个会话里**，它把别的会话当成了"刚才"。
     *   ⇒ 检索要跨会话是对的，**但不能不给归属**。扁平 API 让"给归属"变成不可能，
     *     所以删的是接口本身，不是改它的调用点。
     *
     * 排序：[PersistedSession.updatedAt] 升序（新的在后）；空会话（一条消息都没有）
     * 直接跳过 —— 它们没有任何可检索内容，只会占位置。
     *
     * 只读文件，**不触碰**主线程 [messages]。可在任意后台线程调用。
     */
    internal fun readPersistedSessions(context: Context): List<PersistedSession> {
        val dir = File(context.filesDir, ChatSessionStore.SESSION_DIR)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") } ?: return emptyList()
        val index = runCatching {
            val f = File(context.filesDir, ChatSessionStore.INDEX_FILE)
            ChatSessionStore.parseIndex(if (f.exists()) f.readText() else "")
        }.getOrDefault(emptyList()).associateBy { it.id }

        return files.mapNotNull { f ->
            val id = f.name.removeSuffix(".jsonl")
            val msgs = runCatching { ChatHistoryStore.readHistory(f) }.getOrDefault(emptyList())
            if (msgs.isEmpty()) return@mapNotNull null
            val meta = index[id]
            PersistedSession(
                id = id,
                // 索引里没有（旧数据/索引损坏）时用首条用户消息兜底，标题不该是空的
                title = meta?.title?.takeIf { it.isNotBlank() } ?: ChatSessionStore.titleFrom(msgs),
                updatedAt = meta?.updatedAt?.takeIf { it > 0L } ?: f.lastModified(),
                messages = msgs,
                // 分组归属随索引走；索引损坏时（重建/读不到）按未分组 —— 与 ChatSessionMeta 同口径
                groupId = meta?.groupId ?: "",
            )
        }.sortedBy { it.updatedAt }
    }

    // ===== 消息写入（原有语义，落盘目标改为当前会话文件）=====

    /**
     * 添加一条消息并返回它。
     *
     * @param usage 只有 AI 回复会带（本轮成本，见 [ChatMsg.usage]）
     * @param turn 这一轮在事件流里的轮号（见 [ChatMsg.turn]；拍照答题等不进事件流的轮传 null）
     */
    fun add(
        isUser: Boolean,
        content: String,
        isStatus: Boolean = false,
        usage: MsgUsage? = null,
        turn: Int? = null,
        failed: Boolean = false,
        partial: Boolean = false,
    ): ChatMsg {
        val id = msgIdCounter.incrementAndGet()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val msg = ChatMsg(
            id, isUser, content, time, isStatus,
            usage = usage, turn = turn, failed = failed, partial = partial,
        )
        messages.add(msg)
        trimIfNeeded()
        persist(msg)
        touchSession()
        return msg
    }

    /**
     * 添加一条**文件消息**（用户上传的文本文件 / AI 用 `run_shell` 写出的文件）。
     *
     * 与 [addImage] 的区别（刻意不同）：
     *  - **不往本轮 AI 气泡上挂**：文件是"一份独立的东西"，可能一轮产出好几个 ——
     *    挂到同一条气泡上只能显示一个，且会把正文和文件混在一起；
     *  - 路径/名字/字数落在消息上，正文留在磁盘（见 [ChatMsg.filePath] 的说明）。
     *
     * @param turn 事件流轮号（AI 产出文件时传当前轮，用户上传时传 turnBefore + 1）
     */
    fun addFile(
        isUser: Boolean,
        path: String,
        name: String,
        chars: Int?,
        caption: String = "",
        turn: Int? = null,
    ): ChatMsg {
        val id = msgIdCounter.incrementAndGet()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val msg = ChatMsg(
            id = id,
            isUser = isUser,
            content = caption,
            time = time,
            isStatus = false,
            filePath = path,
            fileName = name,
            fileChars = chars,
            turn = turn,
        )
        // ★ 顺序（2026-10-10 用户要求「过程 → 文件气泡 → 正文」）：AI 产出的文件排在
        //   **末尾那条正文气泡之前** —— 正文恒为末条，文件插到它前面才能保证文件在正文之上。
        //   用户上传的文件（isUser）没有这个约束，直接追加（它就是用户这一问的一部分）。
        val lastIdx = messages.size - 1
        val last = messages.getOrNull(lastIdx)
        val insertAt = if (!isUser && last != null && last.isReplyText() && last.content.isNotEmpty()) {
            lastIdx
        } else {
            messages.size
        }
        messages.add(insertAt, msg)
        trimIfNeeded()
        persist(msg)
        touchSession()
        return msg
    }

    /**
     * 原地更新末尾状态消息（用于 OCR 模型下载百分比等高频进度）。
     * 末尾是状态消息就覆盖内容（不新增气泡、不落盘，避免每 1% 刷一条 + 高频写文件）；
     * 末尾不是状态消息时退化为新增一条状态消息。必须在主线程调用。
     *
     * ⚠️ **不落盘是有意的**（高频），但它有个后果必须配套处理（2026-10-06 审计修）：
     * 首次 [add] 时落的是**最初那条**文案（如"正在识别文字…"），后续覆盖只在内存里。
     * 于是进程被杀 / 用户强退后，盘上留下的是那条**永远不会再更新**的进度文案 ⇒
     * 重启后聊天里立着一行"正在识别文字…"，永远转不完。
     *
     * ⇒ 配套：[clearStatusLines] 在**一轮结束时**把状态行删掉并落盘一次。
     * 高频期间不写盘、结束时一次写，既不刷屏也不会残留。
     */
    fun updateLastStatus(content: String) {
        val last = messages.lastOrNull()
        if (last != null && last.isStatus) {
            messages[messages.size - 1] = last.copy(content = content)
        } else {
            add(false, content, isStatus = true)
        }
    }

    /**
     * 清掉末尾连续的状态消息，并在有改动时落盘一次（2026-10-06 审计修）。
     *
     * ## 为什么必须清而不是留着
     * 状态行的语义是"**进行中**"。一轮结束后它就变成了一句**过期的话**——
     * 尤其"正在识别文字…"这种，重启后永远停在那里，用户以为 App 卡住了。
     * 项目里已有同类纪律：会话标题/摘要都排除状态行（[ChatSessionStore]）、
     * 代码卡的"运行最近代码"也跳过状态行 —— 状态行**本来就不该进入历史**。
     *
     * 📌 只删**末尾连续**的那些：中间的状态行（若有）可能是另一轮的，
     * 删掉会丢掉"当时正在做什么"的历史信息，而末尾这些是**当前这轮**的残留。
     *
     * @return 有改动时返回 true（调用方据此决定要不要播报）
     */
    fun clearStatusLines(): Boolean {
        var removed = 0
        while (messages.lastOrNull()?.isStatus == true) {
            messages.removeAt(messages.size - 1)
            removed++
        }
        if (removed == 0) return false
        // 一次性落盘：把"残留的进行中文案"从历史里抹掉（高频期间不写盘的代价在这里还清）
        persistAll()
        return true
    }

    // ═══════════ 状态行 → 过程面板（2026-10-10） ═══════════

    /**
     * 流程状态（拍照答题的"正在识别文字…"／OCR 下载百分比）**进过程面板**，不再是对话气泡。
     *
     * ## 为什么归位
     * 改造前它们是 `isStatus = true` 的独立消息（居中灰字）。这有两处不对：
     * 1. **分流错了**：它回答的是"App 正在做什么"（= 过程），却占了对话流的位置；
     * 2. **位置靠不住**：`clearStatusLines` 只挂在拍照答题的两个 `onReply` 上
     *    （打字路径与眼镜语音路径都没有对等调用），所以它靠"必须排在 finalizeTraceReply 之前"
     *    这个**调用顺序**才能被清掉 —— 顺序一变就留下永久残留。
     *    既然现在只落在过程面板（而过程面板**每轮必被收尾**），这条脆弱的配套就不需要了。
     *
     * 📌 高频进度的代价照旧由 `upsertTrace` 承担（不落盘、由 `finishTrace` 统一收尾）。
     */
    fun updateStatusTrace(text: String) = upsertTrace(
        AgentStep.statusProgress(text),
    )

    /**
     * 流程状态的**终态**（失败 / 没识别出文字）。
     *
     * 为什么要单独一个入口：进行中的那颗转圈点必须被**显式结清**，
     * 否则它会一直转到本轮 `finishTrace` 才消失 —— 而失败轮往往不经过 finishTrace，
     * 界面上就留着一颗永远转的点，看起来像"还在识别"。
     *
     * @param ok false ⇒ 画成 FAILED。**不能一律画成功**：拍照失败显示绿勾会让用户
     *   以为照片已处理完（这是**撒谎**，比不显示更糟）。
     */
    fun finishStatusTrace(text: String, ok: Boolean = true) = runOnMain {
        upsertTraceOnMain(AgentStep.statusDone(text, ok))
        // ★ 2026-10-17 审计修：终态落定后按"整条消息再无待终态步骤"作废锚点
        //   （与 [finishTraceOnMain] 收紧后的口径一致）。
        //   改造前这里不清锚点 ⇒ OCR 空 / 拍照失败 / native 不可用这些
        //   **不经 onReply** 的终止轮会把锚点留在那条失败消息上，下一轮答题的
        //   过程/答案全部并进它（旧失败文案被同 key 覆盖消失，答案气泡还排在
        //   问题气泡之前 —— 历史记录错乱、失败证据被抹）。
        val at = traceAnchorIndex()
        if (at >= 0) {
            val stillPending = messages[at].trace.any {
                it.state == AgentStep.State.RUNNING || it.state == AgentStep.State.AWAITING_CONFIRM
            }
            if (!stillPending) traceAnchorId = 0L
        }
    }

    // ═══════════ 运行卡片（本地交互式程序，见 InteractiveRunManager） ═══════════

    /**
     * 插入一条**运行卡片**消息（程序启动时调用）。必须在主线程调用。
     *
     * ⚠️ **刻意不走 [persist]**：输出高频原地更新（每行一次），落盘会把聊天记录文件写成
     * 灾难；且程序/输出在会话重放里没有意义 —— 会话重载后运行卡自然消失。
     *
     * ⚠️ 定位**只认 [ChatMsg.runId]**，不按"列表末尾" —— 教训来自 upsertTrace 时代：
     * 按位置定位的消息，被中途插入的新消息一顶就劈开（永久转圈 bug）。
     */
    fun addRunCard(runId: String, label: String): ChatMsg {
        val id = msgIdCounter.incrementAndGet()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val msg = ChatMsg(
            id = id,
            isUser = false,
            content = "",
            time = time,
            isStatus = false,
            runId = runId,
        )
        // ★ 过程面板也记一笔（2026-10-10）：运行卡本身**留在对话区**
        //   （它是用户主动触发的产物，输出要占地方看），但"启动了它"这个动作属于过程。
        //   没有它，程序跑 30 秒期间过程面板是空的 —— 用户点了"运行"然后界面毫无反应。
        //
        // ⚠️ 必须用 [upsertDetachedTrace]（**不占本轮锚点**），不能用 [upsertTrace]：
        //   手动运行程序**不属于任何一轮**，若它占了 traceAnchorId，紧接着的那一轮 AI
        //   的思考/工具步骤会全部合并进这张运行过程卡（用户看到"我手动跑的程序"里
        //   混着"AI 刚才想了什么"）。
        // ⚠️ 也必须在 messages.add 之前发：落在末尾那条运行卡上会被
        //   ChatBubble 的 `runId != null` 早退分支吃掉（运行卡与过程卡互斥）。
        upsertDetachedTrace(AgentStep.runStarted(label, runId))
        messages.add(msg)
        runMeta[runId] = label
        // ★ 2026-10-17 审计修：runMeta 只写不删 ⇒ 随手动跑程序的次数只增不减。
        //   回收判据 = 消息列表里已无该 runId 的卡片（卡片没了，标题也没人要看）。
        //   放在 add 之后：新卡片一定在列表里，不会被误删。
        runMeta.keys.retainAll(messages.mapNotNull { it.runId }.toSet())
        return msg
    }

    /** 运行卡片的语言标签（runId → label；程序从 runs 移除后渲染层还要用它显示标题） */
    private val runMeta = mutableMapOf<String, String>()
    fun runLabel(runId: String): String = runMeta[runId] ?: ""

    /** 程序输出到达：按 runId 原地更新对应消息（高频、不落盘）。必须在主线程调用 */
    fun upsertRunOutput(runId: String, output: String) {
        val idx = messages.indexOfFirst { it.runId == runId }
        if (idx >= 0) messages[idx] = messages[idx].copy(content = output)
    }

    /**
     * 程序结束：把最终输出定格进运行卡片并追加收尾行（退出码/超时原因）。
     * Run 已从管理器移除 ⇒ 渲染层此后读 content。必须在主线程调用。
     */
    fun finishRunCard(runId: String, output: String, tail: String) {
        val idx = messages.indexOfFirst { it.runId == runId }
        if (idx >= 0) {
            val body = listOf(output.trim(), tail).filter { it.isNotBlank() }.joinToString("\n")
            messages[idx] = messages[idx].copy(content = body)
        }
        // 结清过程面板里那条「正在运行」（同 key 覆盖）。⚠️ 无论卡片是否还在
        // （idx < 0）都要结清 —— 那颗转圈点转下去比"过程里多一行"糟糕得多。
        upsertDetachedTrace(AgentStep.runFinished(runId, tail))
    }

    /**
     * 写入一条**不属于本轮**的过程步骤（按 [AgentStep.key] 定位它自己那条消息）。
     *
     * ## 为什么不能复用 [upsertTrace]
     * [upsertTrace] 是**锚点制**的：第一个步骤会认领本轮的过程消息
     * （`traceAnchorId`），后续步骤全部并进那一条。这对"一轮对话"是对的，
     * 但手动运行程序、拍照答题这类**跨轮**动作会把它占住 ——
     * 于是**下一轮** AI 的思考/工具步骤被合并进上一张卡里
     * （表现：用户手动跑的程序，过程里混着 AI 后面想了什么）。
     *
     * 这里改用"key 自认领"：同一个 key（如 `run:<runId>`）永远落在同一条消息，
     * 与轮次锚点完全解耦。
     */
    private fun upsertDetachedTrace(step: AgentStep) = runOnMain {
        val at = messages.indexOfFirst { m -> m.trace.any { it.key == step.key } }
        if (at >= 0) {
            messages[at] = mergeStep(messages[at], step)
            return@runOnMain
        }
        val id = msgIdCounter.incrementAndGet()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        messages.add(ChatMsg(id, false, "", time, false, trace = listOf(step)))
        trimIfNeeded()
    }

    /**
     * 添加一条图片消息：content = 图片说明（caption），[imageUrl] = 远端图片直链。
     * 由 `show_image` 工具调用，必须在主线程调用（Compose 快照线程）。
     *
     * ⚠️ **本轮还在进行时就地挂到本轮那条 AI 气泡上，不要另起一条**。
     *
     * 理由不是"少一条气泡"这么表面：图片是本轮回答的一部分，另起一条会把它和
     * 过程 / 正文拆开；更要紧的是[upsertTrace]以前按"末尾"定位目标，新气泡会把后续
     * 过程步骤从旧气泡上顶走（那条 bug 的根因已在 [upsertTraceOnMain] 用锚点解决，
     * 这里保持"就地挂"是为了让图片、过程、正文落在同一个气泡里）。
     *
     * 落点顺序：① 本轮锚点（[traceAnchorIndex]）→ ② 末尾那条"看起来属于本轮的 AI 气泡"
     * （非用户/非状态，且**带过程**或**正文还空**）。都不满足说明这是历史回复之外的一次
     * 独立展示 ⇒ 另起一条（保留旧行为，如"再给我看张图"）。
     *
     * @param turn 这一轮在事件流里的轮号（见 [ChatMsg.turn]）。用户从相册/拍照发的图也要带 ——
     *   不带的话它在会话记录图里找不到对应轮次，只能"复制"，**不能编辑重发/删除**
     *   （图片恰恰是最需要重发的一类消息：发错图、图不清楚）。
     */
    fun addImage(isUser: Boolean, imageUrl: String, caption: String, turn: Int? = null): ChatMsg {
        val anchorAt = if (isUser) -1 else traceAnchorIndex()
        val idx = if (anchorAt >= 0) {
            anchorAt
        } else {
            val lastIdx = messages.size - 1
            val last = messages.getOrNull(lastIdx)
            if (!isUser && last != null && !last.isUser && !last.isStatus &&
                (last.trace.isNotEmpty() || last.content.isEmpty())
            ) {
                lastIdx
            } else {
                -1
            }
        }
        if (idx >= 0) {
            val old = messages[idx]
            // 正文已有内容（本轮已流出一段）就保留，不拿 caption 覆盖
            val merged = old.copy(
                content = old.content.ifEmpty { caption },
                imageUrl = imageUrl,
            )
            messages[idx] = merged
            persist(merged)
            touchSession()
            return merged
        }
        val id = msgIdCounter.incrementAndGet()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val msg = ChatMsg(id, isUser, caption, time, isStatus = false, imageUrl = imageUrl, turn = turn)
        messages.add(msg)
        trimIfNeeded()
        persist(msg)
        touchSession()
        return msg
    }

    /**
     * 超出历史上限时裁掉最旧的消息（落盘文件由冷启动压实收敛）。
     *
     * ★ M3（2026-10-12 修）：**本轮过程锚点那条不能被裁**。旧实现无脑 `removeAt(0)`，
     * 若锚点恰好是最旧那条（一轮产出极多时会发生），它被裁掉后 [traceAnchorIndex] 变成 -1，
     * 后续步骤就会**另起一条**过程气泡 —— 表现为"一轮里出现两个过程卡"，记录看起来很乱。
     * ⇒ 锚点在最旧位置时改裁它的下一条，保证它在收尾前一直存活。
     */
    private fun trimIfNeeded() {
        while (messages.size > MAX_HISTORY) {
            val at0 = messages[0].id
            val idx = if (traceAnchorId > 0L && at0 == traceAnchorId && messages.size > 1) 1 else 0
            messages.removeAt(idx)
        }
    }

    /**
     * Agent 过程步骤合并（思考 / 工具调用），按 [AgentStep.key] 覆盖。
     *
     * 落盘策略：**新建过程消息时立刻落盘一次**（保证它早于本轮文件气泡入库，顺序见
     * [addFile] 的注释），后续步骤的合并**不落盘**（频率高），统一由 [finishTrace] /
     * [finalizeTraceReply] 收尾时持久化。
     * 可在任意线程调用（内部自动切主线程，见 [runOnMain]）。
     */
    fun upsertTrace(step: AgentStep) = runOnMain { upsertTraceOnMain(step) }

    /**
     * 把「手动重试」的结果步骤写回**指定消息**（2026-12-08 C2）。
     *
     * ## 为什么不用 [upsertTrace]
     * 重试发生在整轮结束之后，本轮锚点早已清除；[upsertTrace] 此时会认领末尾那条
     * 「空的 AI 占位」或**新建一条消息** —— 结果就跑到别的气泡上了。重试必须定点写回
     * 用户点按钮的那条消息，所以按 [msgId] 定位、`mergeStep` 合并（`retry:` key 同键覆盖，
     * 重复点同一行不会堆出一串结果）。
     *
     * 可在任意线程调用（内部切主线程）。消息已不存在（被删/被裁）时静默丢弃。
     */
    fun upsertRetryResult(msgId: Long, step: AgentStep) = runOnMain {
        val idx = messages.indexOfFirst { it.id == msgId }
        if (idx < 0) return@runOnMain
        val merged = mergeStep(messages[idx], step)
        messages[idx] = merged
        persist(merged)
    }

    private fun upsertTraceOnMain(step: AgentStep) {
        // ① 锚点优先：本轮的过程只认这一条消息 —— 中途插入的图片 / 状态气泡不再把它劈开
        val at = traceAnchorIndex()
        if (at >= 0) {
            messages[at] = mergeStep(messages[at], step)
            publishLiveSteps()
            return
        }
        // ② 本轮还没有锚点（第一条步骤）：末尾若是一条**空的** AI 占位（无正文、无文件/图片）
        //    就复用它，否则新建一条并锚定它。
        //    ⚠️ H2（2026-10-12 修）：判据**必须要求 content 为空**。旧判据含 `trace.isNotEmpty()`，
        //    为真时会把**上一轮**已有的「过程 + 正文」气泡当成"本轮占位"复用 —— 本轮的第一条
        //    步骤就直接写进历史消息里（用户反馈：步骤跑到别的回复上、记录很乱）。
        val lastIdx = messages.size - 1
        val last = messages.getOrNull(lastIdx)
        if (last != null && !last.isUser && !last.isStatus &&
            last.filePath == null && last.imageUrl == null && last.content.isEmpty()
        ) {
            messages[lastIdx] = mergeStep(last, step)
            traceAnchorId = last.id
            publishLiveSteps()
            return
        }
        val id = msgIdCounter.incrementAndGet()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val msg = ChatMsg(id, false, "", time, false, trace = listOf(step))
        messages.add(msg)
        traceAnchorId = id
        publishLiveSteps()
        trimIfNeeded()
        // ★ 立刻落盘（2026-10-10）：过程消息是**本轮第一条** AI 消息，必须早于本轮的
        //   文件气泡入库。否则文件气泡（[addFile] 是即时落盘）会先写进 JSONL，
        //   重启后按文件顺序恢复就变成「文件气泡 → 过程」——用户看到的顺序错乱
        //   （用户反馈：产出的文件气泡跑到了过程前面）。
        persist(msg)
    }

    /**
     * 眼镜语音 / 拍照答题一轮的回复落地：**先结清本轮过程**，再按 [placeReply] 决定正文落点
     * （没有文件时仍是「过程 + 正文」同一个气泡，历史形态不变）。
     * 过程消息认 [traceAnchorId] 锚点；锚点缺失时退回旧判据
     * （末尾那条非用户、非状态、trace 非空的）。
     */
    fun finalizeTraceReply(
        reply: String,
        usage: MsgUsage? = null,
        turn: Int? = null,
        partial: Boolean = false,
    ) = runOnMain { finalizeTraceReplyOnMain(reply, usage, turn, partial) }

    private fun finalizeTraceReplyOnMain(reply: String, usage: MsgUsage?, turn: Int?, partial: Boolean) {
        val anchorAt = traceAnchorIndex()
        val lastIdx = messages.size - 1
        val at = if (anchorAt >= 0) {
            anchorAt
        } else if (lastIdx >= 0) {
            val last = messages[lastIdx]
            // ⚠️ 只认"末尾那条"，**不要**整表倒序找"最近一条带过程的" —— 那会捞到上一轮的
            //    回复，把这一轮的答案写进历史消息里（用户改一条、动的是别的）。
            if (!last.isUser && !last.isStatus && last.trace.isNotEmpty()) lastIdx else -1
        } else {
            -1
        }
        // ① 先结清过程残留（正常收尾：残留的 RUNNING 视为已完成 —— 不知道那步失败没，
        //    标 FAILED 等于编造错误）。正文落点与过程分离后，这一步只动 trace。
        //    ★ 无论有没有残留都必须落盘（2026-10-10 用户反馈：重启后过程只剩 1 步）：
        //    [upsertTraceOnMain] 只在"新建过程消息"那一刻落盘，后续步骤全攒在内存里等收尾；
        //    若这里沿用 `settledSteps(...)?.let{...}`，则**没有 RUNNING 残留时那次 persist 被跳过**
        //    —— 而工具都正常拿到结果时正是这种情况，于是盘上永远只有第一条步骤。
        if (at >= 0) {
            val old = messages[at]
            val settled = settledSteps(old.trace, failed = false)?.let { old.copy(trace = it) } ?: old
            messages[at] = settled
            persist(settled)
        }
        // ② 正文落点（2026-10-10）：见 [placeReply] —— 「过程 → 文件气泡 → 正文」
        placeReply(reply, usage, turn, at, partial)
        // ★ H3（2026-10-12 修）：本轮到此结束，锚点必须作废 —— 与 [finishTraceOnMain] 同一口径。
        //   漏清会让下一轮（无锚点时）仍指向这一条，把新过程写进上一轮的回复气泡里。
        traceAnchorId = 0L
        // 执行卡快照同步清空（2026-11-22）：本轮已交付，没有"进行中"可展示
        _liveSteps.value = emptyList()
    }

    /**
     * 把动作切到主线程（[SnapshotStateList] 只能在 Compose 快照线程写）。
     *
     * `internal`（2026-10-12）：代码生成落盘后由 [com.rokidlab.phone.domain.AiConversationService]
     * 的工具线程调用（补文件卡），需要从这里切主线程 —— 它是写 [messages] 的**唯一**入口。
     */
    internal inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
    }

    /**
     * 收尾本轮过程：把**本轮过程消息**里仍处于 [AgentStep.State.RUNNING] 的步骤置为终态并落盘。
     *
     * @param failed true = 本轮整体失败/被打断（失败气泡场景），残留步骤标 FAILED；false = 正常收尾标 OK
     * @param includeStatus true = 连流程状态行一起结清。**只有用户主动叫停**才传 true：
     *   入口抢占时"替上一轮收尾"必须传 false，否则会误杀刚由拍照答题建立的新状态行
     *   （见下方 2026-10-17 根因注释）。打断后没有 reply 走 finalizeTraceReply，
     *   状态行的 RUNNING 再无别的出口，所以叫停路径必须自己收。
     */
    fun finishTrace(failed: Boolean = false, includeStatus: Boolean = false) =
        runOnMain { finishTraceOnMain(failed, includeStatus) }

    private fun finishTraceOnMain(failed: Boolean, includeStatus: Boolean) {
        // 只结清**本轮锚定的那一条**消息（[traceAnchorId]）。一轮的过程只落在一条消息上
        // （由 [upsertTraceOnMain] 的锚点保证），所以"这一条"就是"本轮全部过程"。
        //
        // 为什么刻意**不**扫全表、见到 RUNNING 就统统标 OK：那是拿兜底盖住症状 —— 它会把
        // "这里为什么会有残留"一起抹掉。历史消息里若真有残留，它应该被看见、被查，
        // 而不是被顺手改成绿色的。锚点制让"残留"在结构上不再产生，收尾就不需要兜底。
        val at = traceAnchorIndex()
        if (at < 0) return
        val old = messages[at]
        // ★ 2026-10-17（用户报「过程还显示正在生成答案」）：includeStatus=false 时**不碰流程状态行**。
        //   ★ 2026-12-04：新增 includeStatus 参数，仅用户主动叫停传 true —— 打断后没有 reply
        //   走 finalizeTraceReply，状态行的 RUNNING 再无别的出口，必须在叫停路径结清；
        //   入口抢占仍传 false，下面这段根因链依然成立。
        //
        //   根因链：拍照答题在调 sendAiQuestion **之前几毫秒**刚通过 onStage 建立了
        //   状态行（"正在生成答案..."，RUNNING）并锚定；而 sendAiTextMessage 入口
        //   无条件 traceFinishSink(true)（"替上一轮收尾"，AiConversationService.kt:508）——
        //   两条都经主线程 FIFO，收尾排在那条状态行之后执行，把它误打 FAILED
        //   并清掉锚点。随后 onReply 的 finalizeTraceReply 因无锚点跳过收尾，
        //   答案也退化成独立消息 —— 过程卡上那行"正在生成答案"从此没有任何路径
        //   能翻正，永留卡上（onReply 被页面 scope 吞掉的旧包同理，且更看不到答案）。
        //
        //   状态行的终态只归显式路径管：onStage terminal → finishStatusTrace；
        //   正常交付 → finalizeTraceReply 的 settledSteps（includeStatus=true）。
        //   Agent 轮自己的步骤（思考/工具/计划/运行/框架）仍在这里收，语义不变。
        val updated = settledSteps(old.trace, failed, includeStatus)?.let { old.copy(trace = it) }
        val after = updated ?: old
        if (after != old) messages[at] = after
        // ★ 同 [finalizeTraceReplyOnMain]：没有残留也要落盘 —— 这一轮攒下的步骤
        //   （[upsertTraceOnMain] 合并不落盘）全靠这两处收尾时持久化。
        persist(after)
        // 锚点作废条件收紧：整条消息**再无待终态步骤**才作废。只剩状态行时不清 ——
        // 那说明本轮还在早期（状态行马上会被 onReply 翻正、正文会并进这条消息），
        // 清了锚点就会重演"答案与过程卡分离 + 状态行永不翻正"。
        val stillPending = after.trace.any {
            it.state == AgentStep.State.RUNNING || it.state == AgentStep.State.AWAITING_CONFIRM
        }
        if (!stillPending) {
            traceAnchorId = 0L
            // 执行卡快照同步清空：本轮过程已全部终态，没有"进行中"可展示
            publishLiveSteps()
        }
    }

    /**
     * 流式增量累积：AI 回复边生成边显示。若尚无正文气泡则先创建一条。
     * 不落盘（高频调用），由 [finalizeLastAi] 完成后统一持久化。
     *
     * ⚠️ 只认**正文气泡**（[isReplyText]），不认过程消息 / 文件气泡：
     * 过程消息带 trace、文件气泡带 filePath，正文若流进去就会解析错位置 ——
     * 前者让正文渲染在文件上方（顺序错 + 文件跳动），后者把正文塞进文件卡的 caption。
     *
     * ★ 2026-10-17 审计修：内部 [runOnMain]。改造前调用方（ChatScreen 打字路径）
     *   用 `scope.launch` 切主线程 —— 页面组合一销毁 scope 即取消，launch 静默
     *   永不执行，流式气泡整条消失（且不落盘，进程一死历史里也没有）。
     */
    fun appendAiDelta(delta: String) = runOnMain {
        if (delta.isEmpty()) return@runOnMain
        val last = messages.lastOrNull()
        if (last != null && last.isReplyText()) {
            messages[messages.size - 1] = last.copy(content = last.content + delta)
        } else {
            val id = msgIdCounter.incrementAndGet()
            val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            messages.add(ChatMsg(id, false, delta, time, false))
        }
    }

    /**
     * 流式结束（或失败兜底）后，用完整回复修正**本轮那条 AI 消息**内容并落盘。
     * 锚点优先（提问/回复/过程必须落在同一条）；锚点缺失时退回"从末尾找第一条非用户非状态
     * 消息" —— 该判据会跳过末尾的状态气泡，所以仍是安全的。
     * 一条 AI 消息都没有时直接新增（兜底路径，如流式未触发直接 onReply）。
     *
     * ⚠️ 2026-10-09：**已有正文时不整段覆盖**（[preserveOnReplace]）。
     * 失败兜底会把一句"服务不可用"当 fullContent 传进来，而此时屏幕上可能已经有
     * 模型流式打出的半截（"好的，我在帮你查…"）—— 整段覆盖等于**把用户正在读的字抹掉**，
     * 且事件流侧同时补了 partial 半截，两边对不上。
     * 改为追加在原文之后，失败原因仍然可见，但不销毁已有内容。
     *
     * ★ 2026-10-17 审计修：内部 [runOnMain]（同 [appendAiDelta]）—— 调用方不再
     *   需要页面级 scope 切主线程，答案投递与页面生命周期解钩。
     */
    fun finalizeLastAi(
        fullContent: String,
        usage: MsgUsage? = null,
        turn: Int? = null,
        partial: Boolean = false,
    ) = runOnMain {
        val anchorAt = traceAnchorIndex()
        if (anchorAt >= 0) {
            // 正文落点统一走 placeReply（2026-10-10）：本轮有文件气泡时正文排到它们之后，
            // 否则仍并进过程气泡 —— 这里不再直接写锚点。
            placeReply(fullContent, usage, turn, anchorAt, partial)
            return@runOnMain
        }
        for (i in messages.size - 1 downTo 0) {
            val m = messages[i]
            // ⚠️ H4（2026-10-12 修）：必须排除**文件 / 图片气泡** —— 旧判据只有「非用户、非状态」，
            //    末尾那几条正好是文件/图片卡时会把正文写进它们的 caption 里（文件卡凭空多出一段话）。
            // ⚠️ 2026-12-01 修：还必须排除**上一轮**的正文气泡 —— 快路/直办轮（无锚点无流式）
            //    走到这里时，末尾最近的 AI 气泡是上一轮的回复，旧判据会把它当收尾目标，
            //    新回复被 `\n\n` 追加进旧气泡（真机：turn2「已开始播放《西厢》」并进 turn1 定位回复）。
            if (!m.isUser && !m.isStatus && m.filePath == null && m.imageUrl == null &&
                belongsToCurrentTurn(m, turn)
            ) {
                // 已经有了的就别抹掉：新值缺失只说明"这次没拿到"，不代表之前那条是错的
                val updated = m.copy(
                    content = preserveOnReplace(m.content, fullContent),
                    usage = usage ?: m.usage,
                    turn = turn ?: m.turn,
                    partial = partial,
                )
                messages[i] = updated
                persist(updated)
                touchSession()
                return@runOnMain
            }
        }
        add(false, fullContent, usage = usage, turn = turn, partial = partial)
    }

    /**
     * 收尾时的内容取值：已有正文就**追加**，否则直接用新值（见 [finalizeLastAi]）。
     *
     * @param existing 屏幕上已有的正文（可能是模型流式打出的半截）
     * @param incoming 本次收尾拿到的内容（完整回复，或失败兜底的一句提示）
     */
    private fun preserveOnReplace(existing: String, incoming: String): String {
        val old = existing.trim()
        if (old.isEmpty()) return incoming
        val newText = incoming.trim()
        if (newText.isEmpty()) return existing
        // 代码生成回合的收尾状态句（"已生成 N 个文件，保存在手机下载目录的"xxx"项目。"）
        // 是框架/模型产出的**机器口吻状态复述** —— 过程卡片的产物芯片 + 文件卡已经讲清楚了。
        // 正文气泡已有内容（模型流式打出的自然表述）时不再追加，否则气泡尾部就多出一句
        // 系统状态（2026-10-10 用户反馈："最后生成的气泡里有部分内容不该在回复的气泡里"）。
        // 无正文时仍原样采用它（见上方 `old.isEmpty()` 分支）—— 它是"模型没给结论"时的兜底。
        if (com.rokidlab.phone.ai.isCodeGenStatusLine(newText)) return existing
        // 同一段（正常收尾把已显示的内容又下发一次）⇒ 不重复追加
        if (newText == old) return incoming
        // ★ 2026-12-08 修「长换短」：屏幕上已显示的正文比收尾那条**更长**时，
        //   必须保留已显示的。旧写法 `old.contains(newText)` 返回 incoming，等于把用户
        //   正在读的内容悄悄砍短（与上面"不抹掉用户正在读的字"的意图正相反）。
        //   典型触发：流式多吐了一段、收尾接口返回的是截断版；或 holdback 扣标记后
        //   两边口径不一致。已显示内容永远是用户看到的事实，收尾无权回退它。
        if (old.contains(newText)) return existing
        // 收尾那条更长且完整包含已显示（流式只吐了一半就收尾）⇒ 用完整版补齐
        if (newText.contains(old)) return incoming
        // 两段不同的内容（如半截正文 + 失败兜底提示）⇒ 都留，追加
        return "$existing\n\n$newText"
    }

    /**
     * 给某条消息补上/改掉轮号（用于「重新生成」：它复用原来那条用户消息，
     * 但那一轮已经换成了新的轮号 —— 不更新的话记录图里这一轮的用户消息永远对不上）。
     */
    fun setMessageTurn(id: Long, turn: Int) = runOnMain {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return@runOnMain
        val updated = messages[idx].copy(turn = turn)
        messages[idx] = updated
        persist(updated)
    }

    /**
     * 按轮号找对应的 UI 消息（会话记录图里"点某条消息节点 → 编辑/删除"的映射）。
     *
     * @param isUser 用户消息还是 AI 回复（同一轮两者都有，只靠轮号分不开）
     * @return 找不到时返回 null —— 视图据此**只给复制、不给编辑/删除**，而不是猜一条改错。
     */
    fun messageOfTurn(turn: Int, isUser: Boolean): ChatMsg? =
        messages.firstOrNull { it.turn == turn && it.isUser == isUser && !it.isStatus }

    // ===== 落盘 =====

    /** 在落盘线程上执行任务，失败落日志面板（聊天历史丢失是用户可见问题，不能只写 logcat） */
    private fun submit(action: String, task: () -> Unit) {
        writer.execute {
            runCatching(task).onFailure { LogCollector.w(TAG, "$action failed", it) }
        }
    }

    /** 追加一条消息到当前会话文件（JSONL 一行）。序列化在调用线程完成，文件写在后台 */
    private fun persist(msg: ChatMsg) {
        val ctx = appContext ?: return
        val id = currentSessionId
        val line = ChatHistoryStore.toLine(msg)
        submit("persist") { ChatHistoryStore.appendLine(sessionFile(ctx, id), line) }
    }

    /** 整体重写当前会话文件（结构性变更：删除 / 截断 / 编辑 / 清空） */
    private fun persistAll() {
        val ctx = appContext ?: return
        val id = currentSessionId
        val lines = messages.map { ChatHistoryStore.toLine(it) }
        submit("persist all") { ChatHistoryStore.rewrite(sessionFile(ctx, id), lines) }
    }

    /**
     * 写会话索引。
     *
     * ⚠️ 走**原子写**（2026-10-06 审计修）：这里也是「读旧 + 拼新 + 写回」序列
     * （[sessions] 是内存全量，重算后整体覆盖）。
     * 裸写时提交后台线程后被 LMK 杀掉 ⇒ 索引成半截/ 0 字节，而
     * [ChatSessionStore.parseIndex] 对残缺 JSON **静默返回空列表** ⇒
     * `bootstrap()` 判定"索引为空"并走新建会话分支 ⇒
     * **磁盘上的会话文件全都还在，但整个历史列表消失**（用户以为数据被清空），
     * 且后续持久化会用新索引覆盖，原始索引彻底不可恢复。
     */
    private fun persistIndex() {
        val ctx = appContext ?: return
        val snapshot = ChatSessionStore.toIndexJson(sessions.toList())
        submit("persist index") { writeTextFileAtomically(indexFile(ctx), snapshot) }
    }

    /**
     * 当前会话内容变化后同步列表展示字段（预览 / 条数 / 更新时间）。
     *
     * 标题只在会话"从空变有"时派生一次 —— 用 `old.messageCount == 0` 而不是
     * `title == 默认标题` 判断，是为了不把用户手动改成的「新对话」覆盖掉。
     */
    private fun touchSession() {
        val idx = sessions.indexOfFirst { it.id == currentSessionId }
        if (idx < 0) return
        val old = sessions[idx]
        val isFirstTurn = old.messageCount == 0 && messages.isNotEmpty()
        val derivedTitle = if (isFirstTurn) ChatSessionStore.titleFrom(messages) else old.title
        sessions[idx] = old.copy(
            updatedAt = System.currentTimeMillis(),
            preview = ChatSessionStore.previewFrom(messages),
            messageCount = messages.size,
            title = derivedTitle,
        )
        settleOrder()
        persistIndex()
        // dsh session-titles：首轮落定后异步把截断标题精炼成主题标题。
        // 只在"从空变有"这一刻触发一次；失败/本地模型由生成器内部静默降级。
        if (isFirstTurn) scheduleTitleRefine(currentSessionId, derivedTitle)
    }

    /**
     * 首轮对话后把"首条消息截断"的标题交给轻量模型精炼成主题标题（对齐 dsh session-titles）。
     * 全程不碰主线程以外的 [messages]/[sessions]：后台只做纯文本 LLM 调用，
     * 回写前用三条不变式校验，任一不满足就放弃，绝不覆盖用户操作。
     *
     * ## 为什么只用首条用户消息
     * 触发点是用户第一句话落定（[add] → [touchSession]，此时 messageCount 0→1），
     * AI 回复还没生成；等到回复落定时已不满足 isFirstTurn，不会二次触发。
     * 用户第一句通常已含主题（"查Q3财报""写个冒泡排序"），够模型定标题，
     * 且避免为"等 AI 回复"引入多阶段状态机/代际判断。
     *
     * @param sessionId 触发时的会话 id（回写时要比对 currentSessionId，防用户切走后串会话）
     * @param truncatedAtTrigger 触发瞬间的截断标题（回写时比对其是否仍是当前标题——用户改过就放弃）
     */
    private fun scheduleTitleRefine(sessionId: String, truncatedAtTrigger: String) {
        val ctx = appContext ?: return
        if (sessionId.isEmpty() || truncatedAtTrigger == ChatSessionStore.DEFAULT_TITLE) return
        if (!pendingTitleSessions.add(sessionId)) return
        // 触发瞬间只有用户第一句（见上方说明）；firstAi 通常为空，生成器能容忍
        val firstUser = messages.firstOrNull { it.isUser && !it.isStatus && it.content.isNotBlank() }?.content.orEmpty()
        val firstAi = messages.firstOrNull { !it.isUser && !it.isStatus && it.content.isNotBlank() }?.content.orEmpty()
        if (firstUser.isBlank()) {
            pendingTitleSessions.remove(sessionId)
            return
        }
        titleExecutor.execute {
            val refined = runCatching {
                com.rokidlab.phone.ai.SessionTitleGenerator.generate(ctx.applicationContext, firstUser, firstAi)
            }.getOrNull()
            pendingTitleSessions.remove(sessionId)
            if (refined.isNullOrBlank()) return@execute
            runOnMain {
                // 不变式①：用户没切走会话；②：会话还在索引里；③：标题仍是我们设的截断值（没被手动改）
                if (currentSessionId != sessionId) return@runOnMain
                val i = sessions.indexOfFirst { it.id == sessionId }
                if (i < 0 || sessions[i].title != truncatedAtTrigger) return@runOnMain
                sessions[i] = sessions[i].copy(title = refined)
                persistIndex()
                LogCollector.i(TAG, "title refined: '$truncatedAtTrigger' -> '$refined'")
            }
        }
    }

    /** 列表按最近更新重排；顺序没变时不动列表（避免每轮对话都整表重组） */
    private fun settleOrder() {
        val ordered = ChatSessionStore.sorted(sessions.toList())
        if (ordered.size == sessions.size &&
            ordered.indices.all { ordered[it].id == sessions[it].id }
        ) {
            return
        }
        sessions.clear()
        sessions.addAll(ordered)
    }

    private fun resetIdCounter(loaded: List<ChatMsg>) {
        msgIdCounter.set(0L)
        loaded.forEach { if (it.id > msgIdCounter.get()) msgIdCounter.set(it.id) }
    }

    private fun setActiveIdPref(ctx: Context, id: String) {
        ctx.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE_SESSION, id).apply()
    }

    // ═══════════ 草稿（按会话分桶，跨重启持久；2026-11-22 对标 ChatGPT/Cursor）═══════════
    //
    // 之前输入框是整页共享的 remember 状态：会话 A 打一半切到 B，文字串台。
    // 草稿归属会话，落 STATE_PREFS（与 active_session 同文件）：写盘点只有
    // 切会话 / 退后台 / 退页三处（见 ChatScreen 的草稿接线），不逐键写。

    /** 存某会话的输入草稿（空串也存 —— 语义是"清空草稿"，与 remove 等价且免判空） */
    fun saveDraft(id: String, text: String) {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit().putString("chat_draft_$id", text.take(DRAFT_MAX_CHARS)).apply()
    }

    /** 取某会话的输入草稿（无 = 空串） */
    fun loadDraft(id: String): String {
        val ctx = appContext ?: return ""
        return ctx.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .getString("chat_draft_$id", null).orEmpty()
    }

    /** 删会话时回收草稿桶（否则删除-重建同 id 概率极低，但 prefs 里的僵尸 key 会一直留着） */
    fun clearDraft(id: String) {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit().remove("chat_draft_$id").apply()
    }
}
