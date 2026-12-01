package com.rokidlab.phone.ai.session

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 事件流里的一条记录 = 事件 + 它在时间线上的位置。
 *
 * ★ 为什么 `seq` / `ts` 在这里而不在 [SessionEvent] 上：它们是**日志的属性**，
 * 不是事件的属性。同一个事件被记录两次本就会得到两个不同的 seq；
 * 拆开之后 `append` 不必回填事件字段（Kotlin 的 data class 做不到优雅回填），
 * "事件的业务含义"与"它在时间线上的位置"也不会在复制/比较时互相干扰。
 */
internal data class SessionRecord(
    val seq: Long,
    val ts: Long,
    val event: SessionEvent,
)

/**
 * 会话事件流的**追加式落盘**（对齐 deepseek-harness 的 session log）。
 *
 * 格式：JSONL，**每行一个自洽的记录**（每行都带 `v` 版本号）。这不是为了好看 ——
 * 是"写坏一行只丢一条"这条鲁棒性要求的直接推论：半行/脏行无法解析时跳过它即可，
 * 前后的事件照常回放。若把版本号放在文件头，一次半截写入就能让**整个文件**作废。
 *
 * 三条不变式（接线后由 `SessionProjection` 消费，因此必须钉住）：
 *  1. **只追加**，绝不改写已写行。压缩也不删行 —— 它追加一条 [CompactionSummary]
 *     声明"这些 seq 已被摘要覆盖"（见 [CompactionSummary] 的说明）。
 *  2. **seq 单调递增、会话内唯一**。由本类分配，调用方无法构造出重复 seq。
 *  3. **读得动旧文件**：解析失败的行、未知的 `type`、比当前 [FORMAT_VERSION] 更新的行
 *     一律**跳过**（不是抛异常）—— 旧版本 App 遇到新版本写的文件时，
 *     表现为"少看到几条事件"，而不是"打不开会话"。
 *
 * 纯 JVM（除 `org.json` 外无 Android 依赖），因此可被 JVM 单测直接驱动。
 */
internal class SessionLog(
    /** 事件流文件；父目录不存在时 `append` 自动创建 */
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        /**
         * 当前格式版本。**落盘每行都带**。
         *
         * 升级规则（对齐 DSH 的"代际不可改名"）：将来格式不兼容时改这个数字，
         * 并且**写到新文件名**（如 `<id>.v2.jsonl`），旧文件原地保留 ——
         * 升级只做"加"，不做"改"，这样回退旧版本 App 时数据还在。
         */
        const val FORMAT_VERSION = 1

        /** 事件流文件所在子目录（相对 `filesDir`） */
        const val DIR_NAME = "agent_sessions"

        /**
         * 单个文本字段的落盘上限（字符）。
         *
         * 事件流是**只追加**的，一条超大内容会永久留在文件里（不像 UI 聊天记录那样
         * 会在下次结构性编辑时被重写掉），所以必须在这里设上限。
         * 超限时由写入方截断并置 `truncated = true`（见 [clip]）——
         * 截断必须**显式标记**，否则"模型看到的和文件里存的不一样"就无从判断。
         */
        const val MAX_FIELD_CHARS = 4000

        /**
         * 工具结果**入史**的单条上限（字符；2026-10-29 从 4000 收紧，独立于 [MAX_FIELD_CHARS]）。
         *
         * 为什么单独设一档：工具结果会**原样回灌进模型历史**，一次复杂任务的工具结果
         * （read_file / research / list 类）动辄数千字符，按 4000 放行时一轮就能吃掉大半
         * 历史 token 预算（默认档 12000），正是用户反馈"没聊几句上下文就满"的主要推手之一。
         * 1500 字符 ≈ 1~1.5k token，足够模型理解结果要点；确实需要全文的场景
         * （读代码文件）应由模型分段/按需读取，而不是一次全量入史。
         */
        const val TOOL_RESULT_MAX_CHARS = 1500

    /** 按会话 id 定位事件流文件（落盘位置的唯一产地） */
    fun fileFor(dir: File, sessionId: String): File =
        File(File(dir, DIR_NAME), "$sessionId.jsonl")

        // ── C-M5（2026-11-24）：全局追加观察者 ──────────────────
        // durable 事件源（assistant/message / tool/result 的官方粒度就在这里）。
        // 只读侧信道：观察者拿到的 record 已落盘，**不得**修改它、不得阻塞
        // （append 持有实例锁内调用，慢观察者会拖慢所有会话的写路径）；
        // 观察者抛错被吞掉（runCatching），绝不影响写入本身。
        //
        // ⚠️ 观察者签名带**实例**（2026-11-24 阶段 B 状态适配器）：record 本身没有会话
        // 身份（SessionRecord 只有 seq/ts/event），而投影/checkpoint 都按会话隔离——
        // 订阅方只能从"哪条日志在写"推导会话 id。companion 观察者是全局列表，实例
        // append 时以 `this` 派发。
        private val appendObservers = java.util.concurrent.CopyOnWriteArrayList<(SessionLog, SessionRecord) -> Unit>()

        /** 注册追加观察者；返回退订函数。幂等性由调用方保证（同 lambda 引用不重复注册）。 */
        fun addAppendObserver(observer: (SessionLog, SessionRecord) -> Unit): () -> Unit {
            appendObservers.add(observer)
            return { appendObservers.remove(observer) }
        }

        /**
         * 超长文本截断（[truncated] 同时返回，供事件的 `truncated` 字段使用）。
         *
         * 附尾标是为了**人看日志时一眼可见** —— 否则一段恰好被截在句子中间的内容，
         * 读起来像是"模型就输出了这么多"。
         */
        fun clip(text: String, max: Int = MAX_FIELD_CHARS): Pair<String, Boolean> {
            if (max <= 0 || text.length <= max) return text to false
            return text.take(max) + "…[truncated ${text.length - max} chars]" to true
        }

        // ===== 键名 =====

        private const val KEY_VERSION = "v"
        private const val KEY_SEQ = "seq"

        /**
         * 行首 seq 快速读取（2026-10-18，[read] 的增量预筛用）。
         *
         * ⚠️ **不能依赖字段顺序**：`JSONObject` 的键输出顺序没有契约 —— Android 的实现
         *   用 LinkedHashMap（保插入序，真机上是 `{"v":…,"seq":…,"ts":…}`），而 JVM 单测用的
         *   `org.json:json` 用 HashMap（**顺序由哈希决定**）。锚定 `{"v":N,"seq":M,` 的首版
         *   在真机上能命中、在单测里永远 MISS —— 更糟的是**它是静默的**：预筛是优化，
         *   退化不改变任何返回值，只有断言「增量读 == 全量读后过滤」的测试能抓到。
         *
         * 所以判据改成**顺序无关**：`"seq":` 出现在**结构位置**（其前一个非空白字符是
         * `{` 或 `,`，即它是个键而不是某个字符串值里被转义的同名字面量）。
         */
        private val seqKeyPattern = Regex("""[{,]\s*"seq":\s*(\d+)""")
        private const val KEY_TS = "ts"
        private const val KEY_TYPE = "type"
        private const val KEY_TURN = "turn"
        private const val KEY_STEP = "step"
        private const val KEY_SOURCE = "source"
        private const val KEY_TEXT = "text"
        private const val KEY_DETAIL = "detail"
        private const val KEY_REASON = "reason"
        private const val KEY_OUTCOME = "outcome"
        private const val KEY_CALL_ID = "callId"
        private const val KEY_NAME = "name"
        private const val KEY_ARGS = "args"
        private const val KEY_CONTENT = "content"
        private const val KEY_TRUNCATED = "truncated"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_TRIGGER = "trigger"
        private const val KEY_SEQS = "seqs"
        private const val KEY_CLEAR_DIGEST = "clearDigest"
        private const val KEY_TURNS = "turns"
        private const val KEY_ERROR = "error"

        /** 用量三件套（可空：服务端没返回 usage 时**不落字段**，"有没有这个字段"没有歧义） */
        private const val KEY_PROMPT_TOKENS = "promptTokens"
        private const val KEY_COMPLETION_TOKENS = "completionTokens"
        private const val KEY_MODEL_CALLS = "modelCalls"

        /** 前缀缓存命中的输入 token（可空；2026-09-26 新增，旧文件读不到 = null） */
        private const val KEY_CACHE_HIT = "cacheHitTokens"

        /** 半截正文（2026-10-09 新增；旧文件读不到 = null ⇒ 按"没这字段"处理） */
        private const val KEY_PARTIAL_REPLY = "partialReply"

        /** 这条 assistant 是不是被打断的半截输出（2026-10-09 新增，默认 false 不落字段） */
        private const val KEY_PARTIAL = "partial"

        /** assistant 轮的思考全文（2026-11-30 新增；旧文件读不到 = null，兼容旧会话） */
        private const val KEY_REASONING = "reasoning"

        /**
         * 授权来源（2026-10-09 新增，见 [SideEffectIntent]）。
         *
         * ⚠️ 键名**不能复用 [KEY_SOURCE]**：那个键已经被 [MessageSource] / [TurnStart.source]
         *   占用了（都是 `source`），同键承载两种语义会让"读的人按哪种理解"变成隐式约定。
         */
        private const val KEY_SOURCE_AUTH = "authSource"

        /** 副作用声明的给人看的操作摘要（可空 ⇒ 不落字段） */
        private const val KEY_SUMMARY = "summary"

        /** 分阶段审批的阶段判定摘要（空 ⇒ 不落字段） */
        private const val KEY_STAGES = "stages"

        /** 框架自我纠偏（2026-10-09 新增，见 [Reflect]）：触发原因 / 证据 / 要求的改变 */
        private const val KEY_REFLECT_TRIGGER = "trigger"
        private const val KEY_REFLECT_DETAIL = "evidence"
        private const val KEY_REFLECT_ACTION = "action"

        /** PTC 嵌套派发的外层 callId（4b-3；DSH `parentCallId`） */
        private const val KEY_PARENT_CALL_ID = "parentCallId"

        /** PTC 嵌套派发的子 callId（DSH `${parent}:ptc:${n}`） */
        private const val KEY_SUB_CALL_ID = "subCallId"

        /**
         * 编码为一行 JSONL（不含换行符）。
         *
         * ⚠️ 放在 companion（2026-12-01，4c-1）：本函数不读任何实例状态（只用 record 与常量），
         * 而 Web 查看器要**在手里没有日志实例**的地方把记录重新编码成 JSON（会话按 id 从
         * `recordsOf` 读出后逐条序列化）。实例方法做不到"不造一个假文件就调它"。
         * companion 版是唯一的编码产地，落盘与 Web 出的是**同一份 wire 格式**。
         */
        internal fun encode(record: SessionRecord): String {
            val e = record.event
            val o = JSONObject().apply {
                put(KEY_VERSION, FORMAT_VERSION)
                put(KEY_SEQ, record.seq)
                put(KEY_TS, record.ts)
                put(KEY_TYPE, e.kind.wire)
                e.turn?.let { put(KEY_TURN, it) }
                e.step?.let { put(KEY_STEP, it) }
            }
            // 用作语句的 when 覆盖全部子类型；新增事件类型时这里会给出编译期提醒
            when (e) {
                is TurnStart -> o.put(KEY_SOURCE, e.source.wire)

                is TurnEnd -> {
                    o.put(KEY_REASON, e.reason.wire)
                    e.detail?.let { o.put(KEY_DETAIL, it) }
                    // null 不落字段。文件里出现的用量一律是服务端真给过的数字，
                    // 读的时候"没有这个字段"= 不知道，与"0 token"是两件事
                    e.promptTokens?.let { o.put(KEY_PROMPT_TOKENS, it) }
                    e.completionTokens?.let { o.put(KEY_COMPLETION_TOKENS, it) }
                    e.modelCalls?.let { o.put(KEY_MODEL_CALLS, it) }
                    e.promptCacheHitTokens?.let { o.put(KEY_CACHE_HIT, it) }
                    // 空串按"没产出"处理，不落字段 —— 否则文件里会出现"有 partialReply 但是空的"
                    e.partialReply?.takeIf { it.isNotEmpty() }?.let { o.put(KEY_PARTIAL_REPLY, it) }
                }

                is UserMessage -> {
                    o.put(KEY_TEXT, e.text)
                    o.put(KEY_SOURCE, e.source.wire)
                }

                is AssistantAttempt -> {
                    o.put(KEY_OUTCOME, e.outcome.wire)
                    e.detail?.let { o.put(KEY_DETAIL, it) }
                }

                is AssistantMessage -> {
                    o.put(KEY_TEXT, e.text)
                    // 同 truncated：默认值不落字段，文件里出现 partial 一律为 true
                    if (e.partial) o.put(KEY_PARTIAL, true)
                    // 空串按"没有思考"处理，不落字段（读侧 optString 空 ⇒ null）
                    e.reasoning?.takeIf { it.isNotBlank() }?.let { o.put(KEY_REASONING, it) }
                }

                is ToolCall -> {
                    o.put(KEY_CALL_ID, e.callId)
                    o.put(KEY_NAME, e.name)
                    o.put(KEY_ARGS, e.args)
                }

                is ToolResult -> {
                    o.put(KEY_CALL_ID, e.callId)
                    o.put(KEY_NAME, e.name)
                    o.put(KEY_CONTENT, e.content)
                    // 默认值不落字段：文件里出现的 `truncated` 一律是 true，
                    // "有没有这个字段"比"字段是不是 false"读起来更没有歧义
                    if (e.truncated) o.put(KEY_TRUNCATED, true)
                }

                is ContextInject -> {
                    o.put(KEY_ORIGIN, e.origin)
                    o.put(KEY_CONTENT, e.content)
                    if (e.truncated) o.put(KEY_TRUNCATED, true)
                }

                is CompactionStart -> o.put(KEY_TRIGGER, e.trigger)

                is CompactionSummary -> {
                    o.put(KEY_SEQS, JSONArray(e.shadowedSeqs))
                    o.put(KEY_TEXT, e.text)
                    if (e.turnsCompressed != 0) o.put(KEY_TURNS, e.turnsCompressed)
                }

                is CompactionEnd -> e.error?.let { o.put(KEY_ERROR, it) }

                is VisibilityCut -> {
                    o.put(KEY_SEQS, JSONArray(e.seqs))
                    // 同 truncated：默认值不落字段，文件里出现 `clearDigest` 一律是 true，
                    // "有没有这个字段"比"字段是不是 false"读起来更没有歧义
                    if (e.clearDigest) o.put(KEY_CLEAR_DIGEST, true)
                    o.put(KEY_REASON, e.reason)
                }

                is SideEffectIntent -> {
                    o.put(KEY_NAME, e.name)
                    e.callId?.let { o.put(KEY_CALL_ID, it) }
                    o.put(KEY_SOURCE_AUTH, e.source.wire)
                    // summary/stageEvidence 为空不落字段：文件里出现它们一律非空
                    e.summary?.takeIf { it.isNotBlank() }?.let { o.put(KEY_SUMMARY, it) }
                    if (e.stageEvidence.isNotEmpty()) o.put(KEY_STAGES, JSONArray(e.stageEvidence))
                }

                is Reflect -> {
                    // 三个字段都是**必填**（trigger/detail/action 缺一个，这条反思就读不懂了）
                    o.put(KEY_REFLECT_TRIGGER, e.trigger)
                    o.put(KEY_REFLECT_DETAIL, e.detail)
                    o.put(KEY_REFLECT_ACTION, e.action)
                }

                is PtcDispatchStart -> {
                    o.put(KEY_PARENT_CALL_ID, e.parentCallId)
                    o.put(KEY_SUB_CALL_ID, e.subCallId)
                    o.put(KEY_NAME, e.name)
                    o.put(KEY_ARGS, e.args)
                }

                is PtcDispatch -> {
                    o.put(KEY_PARENT_CALL_ID, e.parentCallId)
                    o.put(KEY_SUB_CALL_ID, e.subCallId)
                    o.put(KEY_NAME, e.name)
                    o.put(KEY_ARGS, e.args)
                    o.put(KEY_CONTENT, e.content)
                    // 同 truncated：默认值不落字段，文件里出现 `truncated` 一律是 true
                    if (e.truncated) o.put(KEY_TRUNCATED, true)
                }
            }
            return o.toString()
        }
    }

    /** 已分配的最大 seq 缓存（-1 = 尚未从文件加载）。写操作与读操作都在 [lock] 内访问 */
    private var cachedLastSeq: Long = -1L

    private val lock = Any()

    /**
     * 本日志的会话 id（文件名去掉扩展名）。观察者据此识别"哪条会话在写"——
     * record 本身不带会话身份（SessionRecord 只有 seq/ts/event），这是唯一来源。
     */
    internal fun sessionId(): String = file.nameWithoutExtension

    // ═══════════════════════ 写 ═══════════════════════

    /**
     * 追加一个事件，返回带 seq/ts 的完整记录。
     *
     * seq 由本方法分配（调用方**无法**指定），因此"单调递增且唯一"不需要调用方配合。
     * 落盘失败（磁盘满/无权限）时抛异常 —— 静默吞掉会让调用方以为自己记下来了。
     *
     * ⚠️ **刻意每次 `appendText` 开写关，不持 BufferedWriter**（2026-10-18 审计复核）：
     *   审计建议「一轮数十次开关文件 ⇒ 持 writer」，前提是**长生命周期实例**。实测本类的
     *   实例是一次性的 —— `StatusToolProvider` 每次工具调用 new 一个、`AgentSessionManager`
     *   每个会话一个。持 writer 对前者收益为零，却对所有实例都引入两个新风险：
     *   ① 未 flush 时进程被杀 ⇒ 尾部事件丢失，而事件流是**取证凭据**（授权/注入都要回查它）；
     *   ② flush 时机成了新的正确性负担（clear 后句柄失效、崩溃恢复要处理半截行）。
     *   一次 `appendText` 的开销是 open+write+close，对闪存日志完全够用。
     *   真要优化写侧，先把实例生命周期改成长生命周期（配套 SessionStore 复用），再谈 writer。
     */
    fun append(event: SessionEvent): SessionRecord {
        synchronized(lock) {
            val seq = lastSeqLocked() + 1
            val record = SessionRecord(seq, clock(), event)
            file.parentFile?.mkdirs()
            file.appendText(encode(record) + "\n")
            cachedLastSeq = seq
            // C-M5：锁内派发保证观察者看到的 seq 顺序与落盘一致；runCatching 吞错，
            // 观察者（主线程折转/后台队列）不阻塞——见 companion 处的观察者契约。
            for (observer in appendObservers) runCatching { observer(this, record) }
            return record
        }
    }

    // ═══════════════════════ 读 ═══════════════════════

    /** 已写入的最大 seq（空文件 = 0）。结果缓存，重复调用不重扫文件。 */
    fun lastSeq(): Long = synchronized(lock) { lastSeqLocked() }

    /**
     * 回放事件流。
     *
     * @param from 只返回 `seq >= from` 的记录（增量读取用；0 = 全部）
     */
    fun read(from: Long = 0L): List<SessionRecord> {
        val text = readText()
        // 注意 from 过滤与"坏行跳过"是**两件事**：
        //   - 坏行是**解析期**的事（decode 返回 null），与"要读哪一段"无关 ——
        //     先按行筛再解析不会让 from 之后的第一条坏行改变增量读的边界。
        //   - 但可以**在解析前**用极廉价的行首扫描挑出明显不相关的行：
        //     seq 由 [encode] 写在每行的第 2 个字段，读出来是十进制数字，
        //     比整行 JSONObject 便宜两个数量级（几千行会话里省掉 99% 的解析）。
        // ⚠️ 挑不出 seq 的行（坏行 / 未来格式）**照旧送进 decode** —— 由它按原规则跳过，
        //    这里绝不自作主张丢行，否则「旧文件读得动」这条不变式就破了。
        if (from <= 0L) return parse(text)
        val out = ArrayList<SessionRecord>()
        for (line in text.lineSequence()) {
            val seq = peekSeq(line)
            if (seq != null && seq < from) continue
            decode(line)?.let { out.add(it) }
        }
        return out
    }

    /**
     * 读出该行的 seq；读不出返回 null（调用方据此照旧走 [decode]）。
     *
     * ⚠️ 只认**第一个**出现在结构位置的 `"seq":`（正则的 [find] 语义）。
     *   若一行里出现第二个结构位置的 `"seq":`（正常编码不可能发生：顶层对象的键唯一），
     *   取第一个即可 —— 一旦猜错，最坏结果是**多解析一行**（浪费）或漏一行（静默）。
     *   为把"漏行"这一侧彻底关掉，[seqKeyPattern] 要求 `"seq"` 前必须是 `{` 或 `,`，
     *   也就是**顶层对象的键位置**；被转义进字符串值里的 `\"seq\":999` 前面是 `\` 或字母，
     *   不会命中（见 SessionLogTest 的「正文里的 seq 字面量」用例）。
     */
    private fun peekSeq(line: String): Long? {
        val m = seqKeyPattern.find(line) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    /** 文件中是否还没有任何可解析的事件 */
    fun isEmpty(): Boolean = synchronized(lock) {
        if (cachedLastSeq > 0L) false else parse(readText()).isEmpty()
    }

    /** 删除整个事件流文件（清空会话记忆用；调用后 seq 从 1 重新开始） */
    fun clear() {
        synchronized(lock) {
            runCatching { file.delete() }
            cachedLastSeq = 0L
        }
    }

    // ═══════════════════════ 内部 ═══════════════════════

    private fun lastSeqLocked(): Long {
        if (cachedLastSeq >= 0L) return cachedLastSeq
        val last = parse(readText()).lastOrNull()?.seq ?: 0L
        cachedLastSeq = last
        return last
    }

    /** 读文件文本；不存在或不可读时返回空串（"没有历史"与"读不出来"都按空处理，不抛） */
    private fun readText(): String {
        if (!file.exists()) return ""
        return runCatching { file.readText() }.getOrDefault("")
    }

    // ═══════════════════════ 编解码（纯函数，可单测）═══════════════════════
    // ⚠️ encode 在 companion（2026-12-01，4c-1）：它不读实例状态，而 Web 查看器要
    //    **在手里没有日志实例**的地方把 `recordsOf` 读出的记录重新编码成 JSON。
    //    companion 版是唯一的编码产地，落盘与 Web 出的是同一份 wire 格式。

    /**
     * 解析一行。**任何形式的看不懂都返回 null**（跳过该行），绝不抛：
     *   - 空行 / 半截写入留下的残行 → JSON 解析失败
     *   - 缺少 `v` / `seq` / `type` → 不是本格式
     *   - `v` 比当前版本新 → 未来格式，当前版本读不懂，跳过
     *   - `type` 不在 [SessionEventKind] 里 → 未来新增的事件类型
     *   - 必填字段缺失（如 [TurnEnd] 没有 `reason`）→ 该行作废
     */
    internal fun decode(line: String): SessionRecord? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        val o = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val version = o.optInt(KEY_VERSION, 0)
        if (version <= 0 || version > FORMAT_VERSION) return null
        val seq = o.optLong(KEY_SEQ, 0L)
        if (seq <= 0L) return null
        val kind = SessionEventKind.fromWire(o.optString(KEY_TYPE)) ?: return null
        val turn = if (o.has(KEY_TURN)) o.optInt(KEY_TURN) else null
        val step = if (o.has(KEY_STEP)) o.optInt(KEY_STEP) else null

        val event: SessionEvent = when (kind) {
            SessionEventKind.TURN_START -> TurnStart(
                turn = turn ?: return null,
                step = step,
                source = MessageSource.fromWire(o.optString(KEY_SOURCE)) ?: MessageSource.UNKNOWN,
            )

            SessionEventKind.TURN_END -> TurnEnd(
                turn = turn ?: return null,
                step = step,
                reason = TurnEndReason.fromWire(o.optString(KEY_REASON)) ?: return null,
                detail = o.optString(KEY_DETAIL).ifBlank { null },
                // 缺字段 = 服务端没返回用量（旧文件里必然没有）→ 保持 null，
                // 绝不能兜成 0：那会让面板显示"本轮 0 token"这种错误信息
                promptTokens = if (o.has(KEY_PROMPT_TOKENS)) o.optInt(KEY_PROMPT_TOKENS) else null,
                completionTokens = if (o.has(KEY_COMPLETION_TOKENS)) o.optInt(KEY_COMPLETION_TOKENS) else null,
                promptCacheHitTokens = if (o.has(KEY_CACHE_HIT)) o.optInt(KEY_CACHE_HIT) else null,
                modelCalls = if (o.has(KEY_MODEL_CALLS)) o.optInt(KEY_MODEL_CALLS) else null,
                // 旧文件没有这个字段 ⇒ null（"没这字段"= 当时没有半截正文，不是"半截是空的"）
                partialReply = o.optString(KEY_PARTIAL_REPLY).ifBlank { null },
            )

            SessionEventKind.USER_MESSAGE -> UserMessage(
                turn = turn ?: return null,
                step = step,
                text = o.optString(KEY_TEXT),
                source = MessageSource.fromWire(o.optString(KEY_SOURCE)) ?: MessageSource.UNKNOWN,
            )

            SessionEventKind.ASSISTANT_ATTEMPT -> AssistantAttempt(
                turn = turn ?: return null,
                step = step,
                outcome = AttemptOutcome.fromWire(o.optString(KEY_OUTCOME)) ?: return null,
                detail = o.optString(KEY_DETAIL).ifBlank { null },
            )

            SessionEventKind.ASSISTANT_MESSAGE -> AssistantMessage(
                turn = turn ?: return null,
                step = step,
                text = o.optString(KEY_TEXT),
                partial = o.optBoolean(KEY_PARTIAL, false),
                reasoning = o.optString(KEY_REASONING).ifBlank { null },
            )

            SessionEventKind.TOOL_CALL -> ToolCall(
                turn = turn ?: return null,
                step = step,
                callId = o.optString(KEY_CALL_ID),
                name = o.optString(KEY_NAME),
                args = o.optString(KEY_ARGS),
            )

            SessionEventKind.TOOL_RESULT -> ToolResult(
                turn = turn ?: return null,
                step = step,
                callId = o.optString(KEY_CALL_ID),
                name = o.optString(KEY_NAME),
                content = o.optString(KEY_CONTENT),
                truncated = o.optBoolean(KEY_TRUNCATED, false),
            )

            SessionEventKind.CONTEXT_INJECT -> ContextInject(
                turn = turn ?: return null,
                step = step,
                origin = o.optString(KEY_ORIGIN),
                content = o.optString(KEY_CONTENT),
                truncated = o.optBoolean(KEY_TRUNCATED, false),
            )

            SessionEventKind.COMPACTION_START -> CompactionStart(
                turn = turn, // 可为 null：手动压缩不归属任何一轮
                step = step,
                trigger = o.optString(KEY_TRIGGER),
            )

            SessionEventKind.COMPACTION_SUMMARY -> CompactionSummary(
                turn = turn,
                step = step,
                shadowedSeqs = readSeqList(o.optJSONArray(KEY_SEQS)),
                text = o.optString(KEY_TEXT),
                turnsCompressed = o.optInt(KEY_TURNS, 0),
            )

            SessionEventKind.COMPACTION_END -> CompactionEnd(
                turn = turn,
                step = step,
                error = o.optString(KEY_ERROR).ifBlank { null },
            )

            SessionEventKind.VISIBILITY_CUT -> VisibilityCut(
                turn = turn,
                step = step,
                seqs = readSeqList(o.optJSONArray(KEY_SEQS)),
                clearDigest = o.optBoolean(KEY_CLEAR_DIGEST, false),
                reason = o.optString(KEY_REASON),
            )

            // ⚠️ source 解析失败 ⇒ return null（整条作废），与 TurnEnd.reason 同口径：
            //   一条记录了副作用授权、却说不清谁授权的记录，比没有更危险 ——
            //   它会让人以为"知道是谁点头的"。宁可丢这条，不留半可信的审计事实。
            SessionEventKind.SIDE_EFFECT_INTENT -> SideEffectIntent(
                turn = turn,
                step = step,
                name = o.optString(KEY_NAME),
                callId = o.optString(KEY_CALL_ID).ifBlank { null },
                source = AuthorizationSource.fromWire(o.optString(KEY_SOURCE_AUTH)) ?: return null,
                summary = o.optString(KEY_SUMMARY).ifBlank { null },
                stageEvidence = readStringList(o.optJSONArray(KEY_STAGES)),
            )

            // ⚠️ 与 SIDE_EFFECT_INTENT 同口径：任一必填字段缺失（空串）⇒ 整条作废。
            //   一条"触发了反思但说不出为什么"的记录没有审计价值，留着只会让人以为它是完整的。
            SessionEventKind.REFLECT -> {
                val detail = o.optString(KEY_REFLECT_DETAIL)
                val action = o.optString(KEY_REFLECT_ACTION)
                if (detail.isBlank() || action.isBlank()) return null
                Reflect(
                    turn = turn,
                    step = step,
                    trigger = o.optString(KEY_REFLECT_TRIGGER),
                    detail = detail,
                    action = action,
                )
            }

            // ⚠️ 与 TOOL_CALL 同口径：subCallId 缺失（空串）⇒ 整条作废 ——
            //   配对键读不出的派发记录无法与结果配对，留着只会污染回放。
            SessionEventKind.PTC_DISPATCH_START -> PtcDispatchStart(
                turn = turn ?: return null,
                step = step,
                parentCallId = o.optString(KEY_PARENT_CALL_ID),
                subCallId = o.optString(KEY_SUB_CALL_ID).ifBlank { return null },
                name = o.optString(KEY_NAME),
                args = o.optString(KEY_ARGS),
            )

            SessionEventKind.PTC_DISPATCH -> PtcDispatch(
                turn = turn ?: return null,
                step = step,
                parentCallId = o.optString(KEY_PARENT_CALL_ID),
                subCallId = o.optString(KEY_SUB_CALL_ID).ifBlank { return null },
                name = o.optString(KEY_NAME),
                args = o.optString(KEY_ARGS),
                content = o.optString(KEY_CONTENT),
                truncated = o.optBoolean(KEY_TRUNCATED, false),
            )
        }
        return SessionRecord(seq, o.optLong(KEY_TS, 0L), event)
    }

    /** JSON 数组 → seq 列表（元素非数字时跳过，不整条作废） */
    private fun readSeqList(arr: JSONArray?): List<Long> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optLong(i, 0L)
            if (v > 0L) out.add(v)
        }
        return out
    }

    /**
     * JSON 数组 → 字符串列表（[SideEffectIntent.stageEvidence] 用）。
     *
     * 空元素跳过而不是整条作废：阶段判定是辅助信息，
     * 一个空字符串不该让整条审计记录作废（那正是审计记录最不该有的脆弱性）。
     */
    private fun readStringList(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }

    /** 按行解析（跳过所有不可解析行），seq 不保证递增 —— 调用方不依赖顺序时无需排序 */
    internal fun parse(text: String): List<SessionRecord> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<SessionRecord>()
        for (raw in text.lineSequence()) {
            decode(raw)?.let { out.add(it) }
        }
        return out
    }
}
