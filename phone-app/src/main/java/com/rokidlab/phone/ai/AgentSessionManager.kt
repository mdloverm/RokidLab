package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.compaction.CompactionPolicy
import com.rokidlab.phone.ai.compaction.CompactionResult
import com.rokidlab.phone.ai.compaction.CompactionTrigger
import com.rokidlab.phone.ai.dsh.PluginServiceKeys
import com.rokidlab.phone.ai.dsh.PluginServiceRegistry
import com.rokidlab.phone.ai.llm.ModelCapabilities
import com.rokidlab.phone.ai.session.AgentSessionStore
import com.rokidlab.phone.ai.session.AgentTurn
import com.rokidlab.phone.ai.session.AuthorizationSource
import com.rokidlab.phone.ai.session.MessageSource
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.SessionRecord
import java.io.File

/**
 * AI Agent 会话记忆管理器（**会话级**，事件流驱动）。
 *
 * 维护跨请求的多轮对话历史（user/assistant 文本），使 AI 具备上下文记忆。
 *
 * ★ 改造前的三个真机症状与它们的根因（本次改造逐个消掉）：
 *  1. 「切到另一个会话，AI 还记得上一个会话聊了什么」—— 记忆是一个**全局单例**，不绑会话；
 *  2. 「重启之后聊天记录都在，AI 却一无所知」—— 记忆**只在内存里**，UI 那份落盘的是另一条线；
 *  3. 「上一轮到底调了什么工具、返回了什么」—— 工具调用只在压缩预算里当字符串用，查不到。
 *  根因是同一个：**没有一条权威的、只追加的时间线**。
 *
 * ★ 现在：会话记忆 = `agent_sessions/<sessionId>.jsonl` 的事件流（[SessionLog]），
 *   "模型看到的 messages"是它的**投影**（`SessionProjection`），本对象只负责三件事 ——
 *  开关持久化、**当前绑定哪个会话**、以及日志包装。历史裁剪/压缩的语义在
 *   [AgentSessionStore]（纯 JVM，可单测）。
 *
 * 会话绑定由 [com.rokidlab.phone.store.ChatStateHolder] 驱动：bootstrap / 新建 / 切换会话
 * 后各调一次 [bindSession]；删除会话时调 [forgetSession] 把事件流一并删掉。
 *
 * 不记录的场景：拍照答题（`recordHistory = false`，一次性问答且注入答题指令）、
 * 定时自主任务（同样传 false，不挤占用户主对话的上下文）。
 */
internal object AgentSessionManager {
    private const val TAG = "AgentSession"
    private const val SESSION_PREFS = "agent_session_prefs"
    private const val KEY_ENABLED = "session_memory_enabled"

    /**
     * 会话事件流文件数量上限（2026-10-02 体检）：每条对话一个 `agent_sessions/<id>.jsonl`，
     * 此前只增不减，长期使用目录无限膨胀。绑定会话时顺手按修改时间淘汰最旧的，
     * 只在超出上限时触发（正常几十条对话远够用；当前会话永不参与淘汰）。
     */
    private const val MAX_SESSION_FILES = 50

    @Volatile
    private var appContext: Context? = null

    /**
     * 当前绑定（会话 id + 事件流门面）。
 *
 * ⚠️ 2026-10-07 修复：此前是两个独立字段 [boundSessionId] / [store]，绑定时**分两行赋值**。
 * 并发的 `storeOrNull()` 恰好落在两行之间会取到**旧 store**（而 id 已是新的），
 * 随后 `beginTurn` 把这一轮 append 进旧会话 ⇒ 事件流错位。
 * 窗口极窄，但错位后症状（轨迹记到别的会话）极难排查。
 *
 * 📌 修法就是让「归属」变成**一个值**：单个 `@Volatile` 字段整体替换，
 * 读方拿到的一定是自洽的一对，不存在中间态。
 */
private data class Binding(val id: String, val store: AgentSessionStore?)

@Volatile
private var binding = Binding("", null)

/** 当前绑定会话的事件流读写门面；null = 尚未绑定（启动早期）或记忆被关闭 */
private val store: AgentSessionStore? get() = binding.store

/** 当前绑定的会话 id（空串 = 未绑定） */
private val boundSessionId: String get() = binding.id

    /**
     * 应用启动时注入上下文（`LabApplication.onCreate`，**必须在 ChatStateHolder 之前** ——
     * 后者的 bootstrap 会在读盘完成后调 [bindSession]）。
     */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * 把会话记忆切到 [sessionId]（由 `ChatStateHolder` 在 bootstrap / 新建 / 切换后调用）。
     *
     * 只换绑定，**不销毁**上一个会话的数据 —— 它还在自己的 jsonl 里，切回去就回来了。
     */
    fun bindSession(sessionId: String) {
        if (sessionId == boundSessionId && store != null) return
        val ctx = appContext
        if (sessionId.isBlank()) {
            binding = Binding("", null)
            return
        }
        if (ctx == null) {
            // init 还没跑：记下 id，等真正需要写的时候再懒绑定（见 storeOrNull）
            binding = Binding(sessionId, null)
            Log.w(TAG, "bindSession($sessionId) before init: deferred")
            return
        }
        // ⚠️ 一次替换 id + store（见 Binding 的 KDoc）：分两行写会留下"id 已新、store 仍旧"的中间态
        binding = Binding(sessionId, newStore(ctx, sessionId))
        pruneSessionCap(ctx, sessionId)
        warmUpStore()
        Log.i(TAG, "bind session=$sessionId")
    }

    /**
     * 后台预热会话历史（2026-10-23，底层框架审计修复）。
     *
     * 冷会话的首次历史读取（`ensureLoadedLocked`）是**全量 jsonl 读入 + 逐行 parse**——
     * 长会话几 MB、几千行，同步跑要 100ms~1s。消费方 `ChatScreen.contextUsage()` 在
     * **Compose 组合期间（UI 线程）**调它：不预热的话，切到长会话后的第一条消息收发
     * 就在那里掉帧。
     *
     * 这里在绑定时起一条短命线程把冷加载提前搬走：真读发生时内存里已加载完，
     * UI 线程只剩锁竞争 + 缓存命中（微秒级）。预热失败静默——历史还在盘上，
     * 真正的消费方会再触发加载，本方法不是正确性路径只是延迟优化。
     */
    private fun warmUpStore() {
        val s = binding.store ?: return
        Thread({
            runCatching { s.history() }
                .onFailure { Log.w(TAG, "session warm-up failed: ${it.message}") }
        }, "session-warmup").start()
    }

    /**
     * 当前绑定的会话 id（空串 = 未绑定）。
     *
     * 供会话查询工具族回答"哪个是当前会话"—— 模型列出历史会话时得能看出"我们现在在哪个里面"，
     * 否则它会把自己所在的会话也当成"过去的会话"去读一遍。
     */
    fun currentSessionId(): String = boundSessionId

    /**
     * 删除某个会话的事件流（会话被删除时调用）。
     *
     * 这是**真删**（与 [clear] 的区别见 [AgentSessionStore.wipe]）：会话都没了，轨迹留着没有意义，
     * 而且用户删除会话的意图就是"不要了"。
     */
    fun forgetSession(context: Context, sessionId: String) {
        runCatching { SessionLog.fileFor(context.filesDir, sessionId).delete() }
            .onFailure { Log.w(TAG, "delete session log failed: $sessionId", it) }
        if (sessionId == boundSessionId) {
            binding = Binding("", null)
        }
    }

    private fun newStore(ctx: Context, sessionId: String): AgentSessionStore =
        AgentSessionStore(
            SessionLog(SessionLog.fileFor(ctx.filesDir, sessionId)),
            onTrim = { Log.d(TAG, it) },
            // 摘要 LLM 精炼：压缩后用被压轮原文重写摘要（失败静默保留本地摘要，见 LlmDigestRefiner）
            digestRefiner = LlmDigestRefiner.refinerFor(ctx),
        )

    /** 当前门面；`init` 之后才第一次需要写时才懒绑定（覆盖 bindSession 早于 init 的极早期路径） */
    private fun storeOrNull(): AgentSessionStore? {
        val s = store
        if (s != null) return s
        val ctx = appContext ?: return null
        val id = boundSessionId
        if (id.isBlank()) return null
        // ⚠️ 只在 id 仍是同一个时才回填 store：期间若已切到别的会话，
        // 写回就会把 A 的 store 塞进 B 的绑定里（这正是原两字段方案的失败模式）。
        return newStore(ctx, id).also { if (boundSessionId == id) binding = Binding(id, it) }
    }

    /** 会话记忆总开关（关闭后不注入历史也不记录本轮） */
    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    /**
     * 会话记忆总开关。
     *
     * **纯开关**：关 = 不再注入历史、不再记录本轮，但**不销毁已积累的数据** —— 重新打开后
     * 之前聊过的上下文仍然生效。销毁是另一件事，只由用户显式操作触发
     * （聊天页「清空对话」= 当前对话的记录＋记忆；设置页「清空全部会话记忆」= 全部对话的记忆）。
     *
     * ⚠️ 2026-09-20 之前这里在关闭时会 `clear()`（真删当前会话的事件流）。那让"关一下"变成
     *    一次不可逆的销毁，而且只销毁当前会话 —— 一个全局开关做出了按会话分布不均的副作用。
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        Log.i(TAG, "set enabled=$enabled")
    }

    /**
     * 开始一轮对话，返回本轮的事件记录句柄；`null` = 不记录（记忆关闭 / 会话未绑定）。
     *
     * 句柄抓住了**此刻绑定的会话**，因此生成途中切会话不会把这一轮写进别的会话。
     */
    fun beginTurn(source: MessageSource): AgentTurn? {
        val s = storeOrNull() ?: return null
        return AgentTurn(s, s.beginTurn(source), source)
    }

    /** 取当前历史快照（诊断用；请求装配请走 [AgentTurn.historyForRequest]） */
    fun getHistory(): List<ChatMessage> = storeOrNull()?.history().orEmpty()

    /**
     * 当前会话已分配的最大轮号（0 = 还没有任何一轮）。
     *
     * UI 侧用它做「这一轮到底有没有进事件流」的判据：不是每一轮都会记录
     * （拍照答题 / 定时自主任务传 `recordHistory = false`），而界面收尾时只拿得到
     * "最近一轮"的用量 —— 不加这道闸门，这类回复会被贴上**上一轮**的数字。
     * 用法：派发前记下轮号，收尾时轮号没涨 ⇒ 显示"用量未知"（别编数字）。
     */
    fun currentTurn(): Int = runCatching { storeOrNull()?.maxTurn() ?: 0 }.getOrDefault(0)

    /**
     * 记录一次**已授权的副作用**（写前日志，见 [SideEffectIntent]）。
     *
     * ★ 由 `ApprovalGate.authorizationSink` 在**放行前**调用，不是事后补记 ——
     *   顺序就是这条不变式的全部内容（授权先于效果落盘）。
     *
     * ⚠️ **拒绝路径不要调它**：未授权的副作用不产生记录（反向不变式），
     *   日志里查不到"差点发生什么" —— "不存在"本身就是证据。
     *
     * 存储不可用（开关关闭 / 未绑定会话）时静默跳过：留痕失败**不能**阻断用户功能。
     *
     * @return 落盘 seq；未落盘返回 null
     */
    fun appendSideEffectIntent(
        turn: Int?,
        name: String,
        source: AuthorizationSource,
        callId: String? = null,
        summary: String? = null,
        stageEvidence: List<String> = emptyList(),
    ): Long? = runCatching {
        storeOrNull()?.appendSideEffectIntent(
            turn = turn,
            name = name,
            source = source,
            callId = callId,
            summary = summary,
            stageEvidence = stageEvidence,
        )
    }.onFailure {
        Log.w(TAG, "appendSideEffectIntent failed for $name", it)
    }.getOrNull()

    /** 手动清空**当前会话**记忆（聊天页「清空对话」→ 真删；清全部对话见 [clearAll]） */
    fun clear() {
        storeOrNull()?.wipe()
        Log.i(TAG, "cleared")
    }

    /**
     * 清空**全部对话**的会话记忆（设置页「清空全部会话记忆」）。
     *
     * 与 [clear] 的分工是**作用域**：那个只管当前绑定会话（与聊天页"这条对话"同域），
     * 这个是全局的 —— 按钮文案写"全部"，行为就必须是全部，否则用户以为清干净了、
     * 换个会话一切照旧。每个对话的记忆就是 `agent_sessions/<sessionId>.jsonl`，
     * 所以"全部" = 遍历删除。
     *
     * ★ 为什么不走声明式（`VisibilityCut`）：那是"不进模型上下文、但轨迹留着可回溯"的语义，
     *   适合"也许只是离开了一会儿"这种**推断**；而这里是用户**显式**说不要了 —— 删干净才是它
     *   该有的意思，隐私上也更干净（不然数据还躺在文件里）。
     *
     * ⚠️ 删完必须**重建**内存门面：它抓的是刚被删掉的那个文件，不重建的话下一次 append 会把
     *   文件又写回来（用户看到"清了还在"）。注意与 [forgetSession] 的差别 —— 那里会话本身
     *   已经没了所以解绑，这里会话还在（用户只清了记忆），解绑会让"清完接着聊"的若干轮
     *   静默不进记忆（重新绑定要等下一次切会话，而用户马上就会继续说话）。
     *
     * 聊天记录不受影响：那是另一套存储（`ChatHistoryStore`），本方法一个字节都不碰。
     *
     * @return 实际清掉的对话数（0 = 本来就没有记忆，UI 可据此给不同反馈）
     */
    fun clearAll(context: Context): Int {
        val files = sessionLogFiles(context)
        var cleared = 0
        files.forEach { f ->
            runCatching { f.delete() }
                .onSuccess { if (it) cleared++ }
                .onFailure { Log.w(TAG, "delete session log failed: ${f.name}", it) }
        }
        val ctx = appContext
        val id = boundSessionId
        binding = Binding(id, if (ctx != null && id.isNotBlank()) newStore(ctx, id) else null)
        Log.i(TAG, "clearAll: deleted $cleared of ${files.size} session log(s)")
        return cleared
    }

    /** 当前**存有记忆的对话数**（= `agent_sessions` 下的文件数），供设置页在清空前告知范围 */
    fun memorySessionCount(context: Context): Int = sessionLogFiles(context).size

    /**
     * `agent_sessions` 目录下的 `.jsonl` 文件（⚠️ 别在 KDoc 里写带星号的路径通配：
     * Kotlin 注释**可嵌套**，`斜杠+星号` 会开一个永不闭合的注释，把整个文件吞掉）。
     *
     * ⚠️ 它数的是"**有记忆的**对话"，不是"全部对话" —— 新建但没聊过的会话不会落文件。
     *    文案因此不能说"共 N 个对话"，只能说"全部对话"（见 `agent_memory_clear_confirm`）。
     */
    private fun sessionLogFiles(context: Context): List<File> =
        File(context.filesDir, SessionLog.DIR_NAME)
            .listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.toList()
            .orEmpty()

    /** 事件流文件元信息（4c-1 Web 查看器的会话清单数据源） */
    internal class SessionFileInfo(
        val id: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
    )

    /**
     * 全部会话事件流的**清单**（按最近修改倒序；读取失败返回空，不让查看器崩）。
     *
     * 与 [recordsOf] 同理：id 不必是当前绑定的会话 —— 查看器的语义就是"浏览任意会话"，
     * **不碰绑定状态**。标题不在本层给（它属于 UI 聊天层的状态），由 Web 接线层按 id 自查。
     */
    internal fun sessionFiles(context: Context): List<SessionFileInfo> = runCatching {
        sessionLogFiles(context)
            .map { SessionFileInfo(it.nameWithoutExtension, it.length(), it.lastModified()) }
            .sortedByDescending { it.mtimeMs }
    }.getOrElse {
        Log.w(TAG, "list session files failed", it)
        emptyList()
    }

    /**
     * 会话文件数量底线（[MAX_SESSION_FILES]）：超出时按最后修改时间删最旧的。
     *
     * 与 [clearAll] 的语义分界：那是用户**显式**「全清」，这里只是容量兜底，只动最久没动的
     * 旧会话。排在 [bindSession] 后调用 —— 目录只有几十个文件，列一次的开销可忽略；
     * 当前会话（刚绑定、正要被读写）显式排除，永不参与淘汰。
     */
    private fun pruneSessionCap(context: Context, currentSessionId: String) {
        runCatching {
            val files = sessionLogFiles(context)
            if (files.size <= MAX_SESSION_FILES) return
            files.asSequence()
                .filter { it.nameWithoutExtension != currentSessionId }
                .sortedBy { it.lastModified() }
                .take(files.size - MAX_SESSION_FILES)
                .forEach { f ->
                    runCatching { f.delete() }
                        .onSuccess { if (it) Log.i(TAG, "session cap: pruned old log ${f.name}") }
                        .onFailure { Log.w(TAG, "session cap: prune failed: ${f.name}", it) }
                }
        }.onFailure { Log.w(TAG, "pruneSessionCap failed: ${it.message}") }
    }

    /** 丢弃最后一轮对话上下文（用户点「重新生成 / 编辑重发」时调用） */
    fun dropLastTurn() {
        storeOrNull()?.dropLastTurn()
        // 度量底座（2026-12-18）：用户否定上一轮回复 = 最强质量负反馈。
        // 把最近一条质量样本改判为 0（不新增样本，避免稀释对照）。静默失败。
        appContext?.let { ctx ->
            runCatching { com.rokidlab.phone.ai.QualitySampleStore.markLastRegenerated(ctx) }
                .onFailure { Log.w(TAG, "quality negative feedback failed (silent): ${it.message}") }
        }
        Log.i(TAG, "dropLastTurn")
    }

    /**
     * 丢弃 [fromTurn] 及之后的全部轮（2026-10-09，编辑/删除消息接线用）。
     *
     * 与 [dropLastTurn] 的分工：后者只切**最后一轮**（"重新生成"语义），
     * 而 UI 的 `truncateFrom` 会砍掉从目标消息起的**若干轮** —— 用后者会出现
     * 「界面删了、模型还记着」。详见 [AgentSessionStore.dropFromTurn]。
     *
     * @return 是否真的作废了（false = 无会话绑定或入参无效）
     */
    fun dropFromTurn(fromTurn: Int): Boolean {
        val ok = storeOrNull()?.dropFromTurn(fromTurn) ?: false
        Log.i(TAG, "dropFromTurn($fromTurn) -> $ok")
        return ok
    }

    /**
     * 按当前模型的能力**修正压缩预算**（每轮对话开始前调用一次）。
     *
     * 这是 `llm` 接缝给 `compaction` 接缝的直接输入：`ModelCapabilities.contextWindow` 是
     * 改造前完全拿不到的真实数字，而"历史预算"正是该由它推导的量。规则见
     * [CompactionPolicy.forWindow] —— **双向**：小窗口收紧、大窗口放宽（两侧各有绝对天花板，
     * 见 `MAX_TOKENS_CEIL` / `MAX_MESSAGES_CEIL` / `MAX_DIGEST_CEIL`），窗口未知时原样返回默认档 ——
     * "不知道"不等于"该调小"，否则会平白损失用户的上下文。
     */
    internal fun applyModelCapabilities(caps: ModelCapabilities) {
        val s = storeOrNull() ?: return
        // 插件若覆盖压缩策略：经 registry 的钳制 + 失败回落内置（插件坏了≠App 坏了）。
        // 无覆盖时 inject 返回的就是原 forWindow 结果——默认行为逐字不变。
        val next = PluginServiceRegistry.inject(
            PluginServiceKeys.COMPACTION_POLICY,
            caps.contextWindow,
        ) { window -> CompactionPolicy.forWindow(window) }
        if (!s.applyPolicy(next)) return
        Log.i(
            TAG,
            "compaction policy adjusted by model window: ctx=${caps.contextWindow} " +
                "(src=${caps.source}) -> maxTokens=${next.maxTokens} maxMessages=${next.maxMessages} " +
                "digestMax=${next.digestMaxChars}",
        )
    }

    /**
     * 强制压缩当前历史（`compaction` 接缝的 `MANUAL` / `CONTEXT_OVERFLOW` 入口）。
     *
     * @return 未发生压缩（历史已经足够短）时返回 null
     */
    internal fun compactNow(trigger: CompactionTrigger = CompactionTrigger.MANUAL): CompactionResult? {
        val r = storeOrNull()?.compactNow(trigger) ?: return null
        Log.i(TAG, "compactNow: $r")
        return r
    }

    /**
     * 非强制压力压缩（3b 轮内预检入口，2026-12-01）：未超预算快速返回 null。
     * 调用点在 AiConversationService 工具循环的**每轮请求前**（对齐 DSH agent/pre-step）——
     * 与轮后 trimIfNeeded（改造前唯一触发点）和溢出失败后的 compactNow 是
     * 「事前预防 / 轮后收纳 / 事后补救」三层互补。
     */
    internal fun trimIfNeeded(): CompactionResult? {
        val st = storeOrNull() ?: return null
        val r = st.trimIfNeeded()
        if (r != null) Log.i(TAG, "pre-step trimIfNeeded: $r")
        return r
    }

    /** 压缩策略快照（日志/诊断用） */
    internal fun policy(): CompactionPolicy = storeOrNull()?.policy ?: CompactionPolicy.DEFAULT

    /**
     * 当前会话的**结构化轨迹**（方案 §4.3.5 的轨迹视图数据源）。
     *
     * 与 [SessionDump]（给模型读的连贯文本）同源不同形状：这里保留条目结构，
     * 界面才能按来源筛选、逐条展开看原文。
     */
    fun trajectory(context: Context, limit: Int = 300): List<com.rokidlab.phone.ai.session.SessionTrace.Item> =
        storeOrNull()?.traceItems(com.rokidlab.phone.ai.session.SessionText.of(context), limit).orEmpty()

    /** 轨迹规模摘要（顶部一行）；未绑定会话时返回 null */
    fun trajectorySummary(): com.rokidlab.phone.ai.session.SessionTrace.Summary? =
        storeOrNull()?.traceSummary()

    /**
     * 某个会话的**节点连接图**（会话记录视图的数据源）。
     *
     * ★ 为什么可以传一个**不是当前绑定**的会话 id：会话列表里每个会话都能查看自己的记录，
     *   而"打开另一个会话看看它发生过什么"不该要求先切过去（切会话会打断正在进行的对话、
     *   也会改变模型的记忆上下文）。所以这里直接按 id 读文件，**不碰绑定状态**。
     */
    fun graphOf(context: Context, sessionId: String): com.rokidlab.phone.ai.session.SessionGraph.Graph =
        com.rokidlab.phone.ai.session.SessionGraph.build(
            com.rokidlab.phone.ai.session.SessionText.of(context),
            recordsOf(context, sessionId),
        )

    /** 某个会话的 Markdown 导出（「导出记忆为 md」） */
    fun markdownOf(
        context: Context,
        sessionId: String,
        title: String,
        exportedAt: Long = System.currentTimeMillis(),
    ): String = com.rokidlab.phone.ai.session.SessionGraph.toMarkdown(
        text = com.rokidlab.phone.ai.session.SessionText.of(context),
        records = recordsOf(context, sessionId),
        title = title,
        exportedAt = exportedAt,
    )

    /** 某个会话的全部事件记录（按 seq 升序；读取失败返回空列表，不让视图崩） */
    fun recordsOf(context: Context, sessionId: String): List<SessionRecord> {
        if (sessionId.isBlank()) return emptyList()
        return runCatching {
            SessionLog(SessionLog.fileFor(context.filesDir, sessionId)).read()
        }.getOrElse {
            Log.w(TAG, "read session records failed: $sessionId", it)
            emptyList()
        }
    }

    /**
     * 当前上下文占用快照（乐奇聊天输入框上方进度条的数据源）。
     *
     * 会话记忆关闭时 [ContextUsage.enabled] 为 false，UI 直接不显示 —— 关掉记忆就
     * 没有"上下文会被裁剪"这回事，显示一个永远 0% 的进度条只会造成困惑。
     */
    fun contextUsage(context: Context): ContextUsage {
        val s = storeOrNull()
        val policy = s?.policy ?: CompactionPolicy.DEFAULT
        val history = s?.history().orEmpty()
        val last = s?.lastTurnStat()
        val totals = s?.usageTotals()
        return ContextUsage(
            messages = history.size,
            messageLimit = policy.maxMessages,
            // 真实 token 计量（cl100k）：与压缩预算同口径 —— 单位从字符换成 token 后，
            // "进度条 100%" 与"下一轮会被压缩"终于说的是同一件事
            tokens = history.sumOf { com.rokidlab.phone.ai.compaction.TokenMeter.count(it.content) },
            tokenLimit = policy.maxTokens,
            compressed = s?.hasDigest() ?: false,
            enabled = isEnabled(context),
            windowLimited = policy.windowAdjusted,
            lastTurn = last?.let {
                ContextUsage.TurnSnapshot(
                    turn = it.turn,
                    inputTokens = it.promptTokens,
                    outputTokens = it.completionTokens,
                    promptCacheHitTokens = it.promptCacheHitTokens,
                    outputChars = it.replyChars,
                    modelCalls = it.modelCalls,
                    elapsedMs = it.elapsedMs,
                    // P1-8：半截回复的权威信号 = 本轮结束原因（被抢占 / 预算用尽 = 正文不完整）。
                    // FAILED 由 ChatMsg.failed 的失败提示条承载，这里只标"有正文但没说完"。
                    // ★ 1a：BUDGET_TOKEN（token 总闸）并入 —— 两种预算触顶都"没说完，可续做"。
                    // ★ 1c：MAX_TOKENS（上游输出截断，sticky）并入 —— 截断轮"有正文但被动过刀"。
                    partial = it.reason == com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED ||
                        it.reason == com.rokidlab.phone.ai.session.TurnEndReason.BUDGET_EXHAUSTED ||
                        it.reason == com.rokidlab.phone.ai.session.TurnEndReason.BUDGET_TOKEN ||
                        it.reason == com.rokidlab.phone.ai.session.TurnEndReason.MAX_TOKENS,
                )
            },
            sessionTotals = totals?.let {
                ContextUsage.SessionTotals(it.promptTokens, it.completionTokens, it.turnsWithUsage)
            },
        )
    }
}

/**
 * 上下文占用快照（UI 用）。
 *
 * [ratio] 取「条数占比」与「token 占比」的较大者：两个预算是"或"的关系 ——
 * 任一项触顶都会触发裁剪（见 `BasicCompactionEngine.compactIfNeeded`），
 * 只报其中一项，会在另一项先触顶时让用户毫无预警。
 *
 * ★ token 口径（2026-10-02）：历史预算从字符换成真实 token 计量（`TokenMeter`）——
 * 字符对中英文不等权（英文 4 字符/token、中文约 1 字/token），同一个"6000 字符"
 * 的预算在两种语言下差 4 倍；token 是模型真正消费的单位，进度条与压缩触发自此同口径。
 *
 * @param windowLimited 预算是否已被**模型窗口**调整过（不再是默认档的 8000 token / 25 条）。
 *   必须让用户看得见：否则他会发现"上限怎么变成 600 token 了"（或"怎么变成 3 万了"）却找不到原因 ——
 *   前者是切到小窗口模型（本地 Ollama `num_ctx`）的正常表现，后者是切到大窗口模型后
 *   **主动放宽**的结果，两种都不是功能坏了。名字保留 `windowLimited`（调用点太多），
 *   语义是"被窗口改过"，方向由 `widenedFromDefault` / `tightenedFromDefault` 区分。
 */
data class ContextUsage(
    val messages: Int,
    val messageLimit: Int,
    val tokens: Int,
    val tokenLimit: Int,
    /** 是否已产生置顶滚动摘要（= 早期对话已被压缩） */
    val compressed: Boolean,
    /** 会话记忆是否开启；false 时 UI 不展示 */
    val enabled: Boolean,
    /** 预算由模型上下文窗口推导收紧 */
    val windowLimited: Boolean = false,
    /** 最近一轮的用量与耗时（成本可观测）；null = 这个会话还没有任何一轮 */
    val lastTurn: TurnSnapshot? = null,
    /** 全会话累计用量；null = 服务端从未返回过 usage（不是 0） */
    val sessionTotals: SessionTotals? = null,
) {
    /**
     * 最近一轮的运行快照。
     *
     * ⚠️ [inputTokens] 为 null 的含义是"**服务端没返回用量**"，不是 0 —— UI 必须据此
     * 换成"约 N 字"的口径并标注估算，不能让用户把估算值当成账单（见 [estimated]）。
     */
    data class TurnSnapshot(
        val turn: Int,
        val inputTokens: Int?,
        val outputTokens: Int?,
        /** 输入中命中服务端前缀缓存的部分（null = 服务端没给；连续为 0 = 前缀稳定性退化警报） */
        val promptCacheHitTokens: Int? = null,
        /** 这一轮回复的字符数（拿不到 token 时的估算口径） */
        val outputChars: Int,
        /** 本轮模型调用次数（>1 = 走了工具循环，用量偏高时的第一解释） */
        val modelCalls: Int?,
        val elapsedMs: Long?,
        /** 本轮回复是否半截（被抢占 / 预算用尽），气泡内据此显示轻量标记 */
        val partial: Boolean = false,
    ) {
        /** 服务端没返回真实用量 ⇒ 展示时必须标注为估算 */
        val estimated: Boolean get() = inputTokens == null
    }

    /**
     * 会话累计用量。
     *
     * @param turnsWithUsage 贡献了数字的轮数 —— 与累计值**必须一起展示**：否则"累计 1.2 万"
     *   会被读成"整段对话只花了这么多"，而它可能只来自 20 轮里的 2 轮
     */
    data class SessionTotals(
        val inputTokens: Int,
        val outputTokens: Int,
        val turnsWithUsage: Int,
    ) {
        val total: Int get() = inputTokens + outputTokens
    }

    /** 占用比例 0f..1f */
    val ratio: Float
        get() {
            if (!enabled) return 0f
            val byCount = if (messageLimit > 0) messages.toFloat() / messageLimit else 0f
            val byTokens = if (tokenLimit > 0) tokens.toFloat() / tokenLimit else 0f
            return maxOf(byCount, byTokens).coerceIn(0f, 1f)
        }
}
