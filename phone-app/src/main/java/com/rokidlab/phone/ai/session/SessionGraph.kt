package com.rokidlab.phone.ai.session

import android.content.Context
import com.rokidlab.phone.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话事件流的**节点连接图**（会话记录视图的数据层，纯函数、可单测）。
 *
 * ★ 为什么是"图"而不是"列表"：事件流里有两类**不是时间顺序**的关系，列表表达不了 ——
 *  1. **工具配对**：`tool_call` 与它的 `tool_result` 由 `callId` 配对，中间可能隔着别的调用
 *     （并发执行时落盘顺序不等于调用顺序）。只看时间顺序，"哪个结果属于哪次调用"要靠猜；
 *     有配对连线，这件事在图上是一眼可见的。
 *  2. **可见性**：被压缩覆盖（[CompactionSummary.shadowedSeqs]）或作废（[VisibilityCut.seqs]）的事件
 *     **仍在图里**（只追加不变式），但已经不进模型上下文 —— 图上必须能区分，
 *     否则"AI 为什么忘了这段"和"这段到底发生过没有"会混成一件事。
 *
 * ★ 布局口径（**刻意选竖向节点链**，不是力导向二维布局）：事件流本身是一条**线性路径**，
 *   力导向布局只会把一条直线随机摊开、还失去"发生的先后"这个最重要的信息；
 *   而手机屏幕是窄的竖屏。所以主脊是竖向时间线，工具调用/结果作为**分支**挂在主脊上，
 *   配对关系用回连（elbow）画出来。它仍是严格意义的节点连接图（路径图 + 配对边）。
 */
/**
 * 取一条文案的接缝。
 *
 * ★ 为什么不直接吃 `Context`：本包数据层跑在**纯 JVM 单测**里，而 `Context.getString` 是 final
 *   （测试里无法覆写，项目也没有 Robolectric）。把"取文案"抽成一个函数接口：
 *   生产传 [of] 包装的 Context，测试传内存表 —— 同一份数据层代码两边都能跑。
 */
internal fun interface SessionText {
    fun get(id: Int, vararg args: Any?): String

    companion object {
        fun of(ctx: Context): SessionText = SessionText { id, args ->
            if (args.isEmpty()) ctx.getString(id) else ctx.getString(id, *args)
        }
    }
}

internal object SessionGraph {

    /** 节点类型（决定颜色/图标；由事件类型退化而来，不含"未知"—— 未知类型根本进不了流） */
    enum class Kind {
        /** 第 N 轮开始/结束这类生命周期事件 */
        LIFECYCLE,

        /** 用户消息（模型可见） */
        USER,

        /** AI 回复（模型可见） */
        ASSISTANT,

        /** 一次失败/被抢占的尝试（不进模型历史） */
        ATTEMPT,

        /** 模型请求调用工具 */
        TOOL_CALL,

        /** 工具返回 */
        TOOL_RESULT,

        /** 注入到提示词的上下文（记忆/知识库/技能/预算…） */
        CONTEXT,

        /** 压缩（开始/摘要/结束） */
        COMPACTION,

        /** 事件被声明为不进模型上下文（过期清空 / 丢弃一轮） */
        CUT,
    }

    /**
     * 生命周期节点在导出时的角色。
     *
     * ★ 为什么需要这个字段：标题是**本地化文案**（跟语言包走），拿它做字符串匹配
     *   （`startsWith("第 N 轮开始")` / `contains("轮结束")`）在英文界面下会全部失配，
     *   导出的 Markdown 会丢掉轮次标题与结束行。结构信息必须留在字段里，不能藏在文案里。
     */
    enum class LifecycleRole { TURN_START, TURN_END, REFLECT }

    /** 连线类型 */
    enum class EdgeKind {
        /** 时间顺序：上一条 → 这一条（主脊） */
        NEXT,

        /** 工具配对：`tool_call` → 它的 `tool_result`（括号连线，图上画成分支） */
        TOOL_PAIR,
    }

    /**
     * 一个节点。
     *
     * @param title 图上显示的一行（已压平空白并截断）
     * @param detail 详情（点击展开 / 复制用）；工具调用是参数，工具结果是返回内容
     * @param callId 工具配对 id（仅 TOOL_CALL / TOOL_RESULT 非空）
     * @param excludedFromContext 这条记录是否**已被排除出模型上下文**（被压缩覆盖 / 作废）。
     *   ⚠️ 判据刻意**不是** `SessionEvent.modelVisible` —— 那个说的是"能不能变成一条聊天消息"，
     *   于 `TurnStart`/`ToolCall`/`ContextInject` 全是 false，而它们确实在请求里
     *   （工具调用是 tool 消息、注入在 system 里）。照它判会把图上**除消息以外的每个节点**
     *   都标成"不进上下文"（一片灰 + 红色标注），那既错误又掩盖了真正被排除的那几条。
     */
    data class Node(
        val seq: Long,
        val ts: Long,
        val turn: Int?,
        val kind: Kind,
        val title: String,
        val detail: String,
        val callId: String? = null,
        val excludedFromContext: Boolean = false,
        /** 工具名（仅 TOOL_CALL / TOOL_RESULT）；标题已本地化，导出时不能再从标题里剥名字 */
        val toolName: String? = null,
        /** 是否已截断（TOOL_RESULT / CONTEXT） */
        val truncated: Boolean = false,
        /** 生命周期角色（仅 LIFECYCLE）；Markdown 导出靠它区分开始/结束/纠偏 */
        val lifecycle: LifecycleRole? = null,
    ) {
        /** 该节点是否代表一条**用户/助手消息**（决定能否编辑/删除 —— 它们与 UI 消息一一对应） */
        val isMessage: Boolean get() = kind == Kind.USER || kind == Kind.ASSISTANT

        /** 是否属于用户（用于编辑重发的方向判断） */
        val isUserMessage: Boolean get() = kind == Kind.USER
    }

    data class Edge(val from: Long, val to: Long, val kind: EdgeKind)

    /**
     * 图。
     *
     * @param shadowedCount 被压缩覆盖的节点数（"AI 忘了这段"的原因之一）
     * @param cutCount 被作废的节点数（原因之二）
     */
    data class Graph(
        val nodes: List<Node>,
        val edges: List<Edge>,
        val shadowedCount: Int,
        val cutCount: Int,
    ) {
        val toolPairCount: Int get() = edges.count { it.kind == EdgeKind.TOOL_PAIR }

        /** 有调用、无结果的工具调用（崩溃留下的痕迹） */
        val orphanCalls: List<Node>
            get() {
                val answered = nodes.filter { it.kind == Kind.TOOL_RESULT }
                    .mapNotNull { it.callId }
                    .toSet()
                return nodes.filter { it.kind == Kind.TOOL_CALL && it.callId != null && it.callId !in answered }
            }

        /** 关键词过滤（标题 + 详情，忽略大小写）；空串返回原图 */
        fun filter(keyword: String): Graph {
            val k = keyword.trim()
            if (k.isEmpty()) return this
            val hit = nodes.filter {
                it.title.contains(k, ignoreCase = true) || it.detail.contains(k, ignoreCase = true)
            }
            val keep = hit.map { it.seq }.toSet()
            // 边只保留两端都在的（过滤后画一条指向不存在节点的线会误导）
            return copy(nodes = hit, edges = edges.filter { it.from in keep && it.to in keep })
        }
    }

    // ═══════════════════════ 构建 ═══════════════════════

    fun build(text: SessionText, records: List<SessionRecord>): Graph {
        // 可见性：被压缩覆盖的 + 被作废的。两者都**不删行**，只是不再进模型上下文。
        val shadowed = HashSet<Long>()
        val cut = HashSet<Long>()
        records.forEach { r ->
            when (val e = r.event) {
                is CompactionSummary -> shadowed.addAll(e.shadowedSeqs)
                is VisibilityCut -> cut.addAll(e.seqs)
                else -> Unit
            }
        }

        val nodes = records.map { r -> toNode(text, r, r.seq in shadowed, r.seq in cut) }

        val edges = ArrayList<Edge>(nodes.size)
        nodes.zipWithNext { a, b -> edges.add(Edge(a.seq, b.seq, EdgeKind.NEXT)) }
        // 工具配对：call → result（按 callId 找第一条匹配的结果；重放/重试可能产生多条，
        // 只连第一条 —— 连多条会让图里出现一团交叉线，反而看不出配对）
        val resultByCall = HashMap<String, Long>()
        nodes.forEach { n ->
            if (n.kind == Kind.TOOL_RESULT && n.callId != null) resultByCall.putIfAbsent(n.callId, n.seq)
        }
        nodes.forEach { n ->
            if (n.kind == Kind.TOOL_CALL && n.callId != null) {
                resultByCall[n.callId]?.let { edges.add(Edge(n.seq, it, EdgeKind.TOOL_PAIR)) }
            }
        }

        return Graph(nodes, edges, shadowed.size, cut.size)
    }

    private fun toNode(text: SessionText, r: SessionRecord, shadowed: Boolean, cut: Boolean): Node {
        val e = r.event
        val kind: Kind
        val title: String
        val detail: String
        var toolName: String? = null
        var truncated = false
        var lifecycle: LifecycleRole? = null
        when (e) {
            is TurnStart -> {
                kind = Kind.LIFECYCLE
                lifecycle = LifecycleRole.TURN_START
                title = text.get(R.string.sgraph_turn_start, e.turn, sourceLabel(text, e.source))
                detail = ""
            }

            is TurnEnd -> {
                kind = Kind.LIFECYCLE
                lifecycle = LifecycleRole.TURN_END
                val cost = buildString {
                    if (e.promptTokens != null || e.completionTokens != null) {
                        append(
                            text.get(
                                R.string.sgraph_usage_tokens,
                                e.promptTokens ?: "?",
                                e.completionTokens ?: "?",
                            )
                        )
                    }
                    e.modelCalls?.let {
                        if (isNotEmpty()) append(" · ")
                        append(text.get(R.string.sgraph_model_calls, it))
                    }
                    if (isEmpty()) append(text.get(R.string.sgraph_usage_unknown))
                }
                title = text.get(R.string.sgraph_turn_end, e.turn, reasonLabel(text, e.reason))
                detail = cost + (e.detail?.let { "\n$it" } ?: "")
            }

            is UserMessage -> {
                kind = Kind.USER
                title = text.get(R.string.sgraph_message_you, oneLine(e.text))
                detail = e.text
            }

            is AssistantMessage -> {
                kind = Kind.ASSISTANT
                title = text.get(R.string.sgraph_message_assistant, oneLine(e.text))
                detail = e.text
            }

            is AssistantAttempt -> {
                kind = Kind.ATTEMPT
                title = text.get(R.string.sgraph_attempt_failed, e.outcome.wire)
                detail = e.detail.orEmpty()
            }

            is ToolCall -> {
                kind = Kind.TOOL_CALL
                toolName = e.name
                title = text.get(R.string.sgraph_tool_call, e.name)
                detail = e.args
            }

            is ToolResult -> {
                kind = Kind.TOOL_RESULT
                toolName = e.name
                truncated = e.truncated
                title = text.get(
                    R.string.sgraph_tool_result,
                    e.name,
                    if (e.truncated) text.get(R.string.sgraph_truncated_suffix) else "",
                )
                detail = e.content
            }

            is ContextInject -> {
                kind = Kind.CONTEXT
                truncated = e.truncated
                title = text.get(
                    R.string.sgraph_inject,
                    e.origin,
                    if (e.truncated) text.get(R.string.sgraph_truncated_suffix) else "",
                )
                detail = e.content
            }

            is CompactionStart -> {
                kind = Kind.COMPACTION
                title = text.get(R.string.sgraph_compaction_start, e.trigger)
                detail = ""
            }

            is CompactionSummary -> {
                kind = Kind.COMPACTION
                // ⚠️ 标题由两段拼成（"覆盖 N 条" + 可选"，M 轮"），可选段必须作为参数传进去，
                //   不能在字符串拼接里塞 if/else —— 曾经因为 `+` 优先级导致右括号丢失。
                val turnsPart = if (e.turnsCompressed > 0) {
                    text.get(R.string.sgraph_compaction_turns, e.turnsCompressed)
                } else {
                    ""
                }
                title = text.get(R.string.sgraph_compaction_summary, e.shadowedSeqs.size, turnsPart)
                detail = e.text
            }

            is CompactionEnd -> {
                kind = Kind.COMPACTION
                title = text.get(
                    if (e.error == null) R.string.sgraph_compaction_done else R.string.sgraph_compaction_failed
                )
                detail = e.error.orEmpty()
            }

            is VisibilityCut -> {
                kind = Kind.CUT
                title = text.get(R.string.sgraph_cut, e.seqs.size, cutReasonLabel(text, e.reason))
                detail = text.get(
                    if (e.clearDigest) R.string.sgraph_cut_digest_cleared else R.string.sgraph_cut_digest_kept
                )
            }

            // 复用 TOOL_RESULT 这一档而不是新增 Kind：授权行在图上表达的是
            // "这个工具动作已被允许"，与"它的结果"是同一类事实的延续。
            // 新增 Kind 会让图例、筛选与配色都要跟着改，收益却只多一个视觉区分。
            is SideEffectIntent -> {
                kind = Kind.TOOL_RESULT
                title = text.get(R.string.sgraph_authorized, e.name, authLabel(text, e.source))
                detail = buildString {
                    e.summary?.takeIf { it.isNotBlank() }?.let { append(it) }
                    if (e.stageEvidence.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(text.get(R.string.sgraph_stage_evidence))
                            .append(e.stageEvidence.joinToString(" / "))
                    }
                }
            }

            // 自我纠偏：归 LIFECYCLE（框架在这一轮做的决定，与开始/结束同类）。
            // ⚠️ 不新增 Kind：Kind 只被 UI 用来选颜色/图标，这里没有新语义需要新分类，
            //   而新增取值会牵动所有 when(Kind) 的消费点。
            is Reflect -> {
                kind = Kind.LIFECYCLE
                lifecycle = LifecycleRole.REFLECT
                title = text.get(R.string.sgraph_reflect, reflectLabel(text, e.trigger))
                detail = "${e.detail}\n→ ${e.action}"
            }

            // PTC 嵌套派发（4b-3）：复用 TOOL_CALL/TOOL_RESULT 两档 —— 图上的
            // 工具配对逻辑按 callId 连边，start/dispatch 以 subCallId 配对后
            // 自动获得与直调相同的连线语义（无需新增 EdgeKind）。
            is PtcDispatchStart -> {
                kind = Kind.TOOL_CALL
                toolName = e.name
                title = text.get(R.string.sgraph_ptc_dispatch_start, e.name)
                detail = e.args
            }

            is PtcDispatch -> {
                kind = Kind.TOOL_RESULT
                toolName = e.name
                truncated = e.truncated
                title = text.get(
                    R.string.sgraph_ptc_dispatch,
                    e.name,
                    if (e.truncated) text.get(R.string.sgraph_truncated_suffix) else "",
                )
                detail = e.content
            }
        }
        return Node(
            seq = r.seq,
            ts = r.ts,
            turn = e.turn,
            kind = kind,
            title = title,
            detail = detail,
            callId = when (e) {
                is ToolCall -> e.callId
                is ToolResult -> e.callId
                is PtcDispatchStart -> e.subCallId
                is PtcDispatch -> e.subCallId
                else -> null
            },
            excludedFromContext = shadowed || cut,
            toolName = toolName,
            truncated = truncated,
            lifecycle = lifecycle,
        )
    }

    // ═══════════════════════ Markdown 导出 ═══════════════════════

    /**
     * 导出成 Markdown（用户要求的「导出记忆为 md」）。
     *
     * 口径：**按轮次组织**，而不是按 seq 平铺 —— 人读的是"这一轮发生了什么"，
     * seq 是我们内部的编号。非轮次事件（压缩/作废）单独归到末尾一节，
     * 因为它们描述的是"整段历史怎么被裁剪的"，不属于某一轮。
     *
     * ⚠️ 拿不到的用量写"未知"，**不写 0**（理由同 [TurnEnd] 的注释）。
     */
    fun toMarkdown(
        text: SessionText,
        records: List<SessionRecord>,
        title: String,
        exportedAt: Long = System.currentTimeMillis(),
    ): String {
        val graph = build(text, records)
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder()
        sb.append("# ").append(title.ifBlank { text.get(R.string.sgraph_md_default_title) })
            .append("\n\n")

        val turns = graph.nodes.filter { it.kind == Kind.LIFECYCLE && it.turn != null }
            .mapNotNull { it.turn }.distinct().sorted()
        val toolCalls = graph.nodes.count { it.kind == Kind.TOOL_CALL }
        sb.append(
            text.get(R.string.sgraph_md_summary, fmt.format(Date(exportedAt)), turns.size, toolCalls, records.size)
        ).append('\n')
        if (graph.shadowedCount > 0) {
            sb.append(text.get(R.string.sgraph_md_shadowed, graph.shadowedCount)).append('\n')
        }
        if (graph.cutCount > 0) {
            sb.append(text.get(R.string.sgraph_md_cut, graph.cutCount)).append('\n')
        }
        sb.append('\n')

        val turnScoped = graph.nodes.filter { it.turn != null }
        turnScoped.groupBy { it.turn!! }.toSortedMap().forEach { (turn, nodes) ->
            val startNode = nodes.firstOrNull { it.lifecycle == LifecycleRole.TURN_START }
            sb.append(text.get(R.string.sgraph_md_turn_heading, turn))
            startNode?.let { sb.append("　").append(fmt.format(Date(it.ts))) }
            sb.append("\n\n")
            appendTurnBody(text, sb, nodes)
            sb.append('\n')
        }

        val globals = graph.nodes.filter { it.turn == null }
        if (globals.isNotEmpty()) {
            sb.append(text.get(R.string.sgraph_md_globals_heading)).append("\n\n")
            globals.forEach { n ->
                sb.append("- [").append(n.seq).append("] ").append(n.title)
                if (n.detail.isNotBlank() && n.detail != "0") sb.append("：").append(oneLine(n.detail, 160))
                sb.append('\n')
            }
            sb.append('\n')
        }

        val orphans = graph.orphanCalls
        if (orphans.isNotEmpty()) {
            sb.append(text.get(R.string.sgraph_md_orphans_heading)).append("\n\n")
            orphans.forEach { sb.append("- [").append(it.seq).append("] ").append(it.title).append('\n') }
            sb.append('\n')
        }
        return sb.toString().trimEnd() + "\n"
    }

    private fun appendTurnBody(text: SessionText, sb: StringBuilder, nodes: List<Node>) {
        nodes.filter { it.kind == Kind.CONTEXT }.forEach { n ->
            sb.append("<details><summary>").append(n.title).append("</summary>\n\n")
            sb.append("```\n").append(n.detail.trim()).append("\n```\n\n</details>\n\n")
        }
        nodes.filter { it.kind == Kind.USER || it.kind == Kind.ASSISTANT }.forEach { n ->
            sb.append(
                text.get(
                    if (n.kind == Kind.USER) R.string.sgraph_md_you else R.string.sgraph_md_assistant
                )
            ).append(n.detail.trim()).append("\n\n")
        }
        nodes.filter { it.kind == Kind.TOOL_CALL || it.kind == Kind.TOOL_RESULT }.forEach { n ->
            if (n.kind == Kind.TOOL_CALL) {
                sb.append(text.get(R.string.sgraph_md_tool_call, n.toolName.orEmpty())).append("\n\n")
                sb.append("```json\n").append(n.detail.trim().ifBlank { "{}" }).append("\n```\n\n")
            } else {
                sb.append(
                    text.get(
                        R.string.sgraph_md_tool_result,
                        if (n.truncated) text.get(R.string.sgraph_truncated_suffix) else "",
                    )
                ).append("\n\n")
                sb.append("```\n").append(n.detail.trim()).append("\n```\n\n")
            }
        }
        nodes.filter { it.kind == Kind.ATTEMPT }.forEach { n ->
            sb.append("> ⚠️ ").append(n.title)
            if (n.detail.isNotBlank()) sb.append("：").append(oneLine(n.detail, 200))
            sb.append('\n')
        }
        nodes.filter { it.lifecycle == LifecycleRole.TURN_END }.forEach { n ->
            sb.append("> ").append(n.title)
            if (n.detail.isNotBlank()) sb.append("　").append(oneLine(n.detail, 120))
            sb.append('\n')
        }
    }

    // ═══════════════════════ 文案 ═══════════════════════
    // 以下标签被 SessionTrace 复用（同 package 直接引用），同一件事两处渲染不能各说一套。

    internal fun sourceLabel(text: SessionText, s: MessageSource): String = text.get(
        when (s) {
            MessageSource.TEXT -> R.string.sgraph_source_text
            MessageSource.VOICE -> R.string.sgraph_source_voice
            MessageSource.IMAGE -> R.string.sgraph_source_image
            // 插话（2026-11-22）：会话记录图里标出来源，回溯"这句是插的还是正常发的"
            MessageSource.INTERJECT -> R.string.sgraph_source_interject
            MessageSource.UNKNOWN -> R.string.sgraph_source_unknown
        }
    )

    internal fun reasonLabel(text: SessionText, r: TurnEndReason): String = text.get(
        when (r) {
            TurnEndReason.COMPLETED -> R.string.sgraph_reason_completed
            TurnEndReason.INTERRUPTED -> R.string.sgraph_reason_interrupted
            TurnEndReason.FAILED -> R.string.sgraph_reason_failed
            TurnEndReason.BUDGET_EXHAUSTED -> R.string.sgraph_reason_budget
            TurnEndReason.BUDGET_TOKEN -> R.string.sgraph_reason_budget_token
            TurnEndReason.MAX_TOKENS -> R.string.sgraph_reason_max_tokens
        }
    )

    internal fun cutReasonLabel(text: SessionText, raw: String): String = when (raw) {
        "expire" -> text.get(R.string.sgraph_cut_expire)
        "drop_last_turn" -> text.get(R.string.sgraph_cut_drop_turn)
        "manual_clear" -> text.get(R.string.sgraph_cut_manual)
        else -> raw
    }

    /** 授权来源标签（SessionTrace 复用） */
    internal fun authLabel(text: SessionText, s: AuthorizationSource): String = text.get(
        when (s) {
            AuthorizationSource.USER_APPROVED -> R.string.sgraph_auth_user
            AuthorizationSource.POLICY -> R.string.sgraph_auth_policy
            AuthorizationSource.LLM_JUDGE -> R.string.sgraph_auth_llm
            AuthorizationSource.DENIED -> R.string.sgraph_auth_denied
        }
    )

    /** 纠偏原因标签（SessionTrace 复用） */
    internal fun reflectLabel(text: SessionText, trigger: String): String = when (trigger) {
        ReflectTrigger.MARKER_LEAK.wire -> text.get(R.string.sgraph_reflect_marker_leak)
        ReflectTrigger.REPEATED_CALL.wire -> text.get(R.string.sgraph_reflect_repeated_call)
        ReflectTrigger.INTENT_ACTION_MISMATCH.wire -> text.get(R.string.sgraph_reflect_intent_mismatch)
        ReflectTrigger.UNVERIFIED_ASSUMPTION.wire -> text.get(R.string.sgraph_reflect_unverified)
        else -> trigger
    }

    /** 压平空白 + 截断（图里一行放得下） */
    private fun oneLine(text: String, max: Int = 60): String {
        val flat = text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        return if (flat.length > max) flat.take(max) + "…" else flat
    }
}
