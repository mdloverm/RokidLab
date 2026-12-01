package com.rokidlab.phone.ai.session

import com.rokidlab.phone.R

/**
 * 把事件流折叠成**给界面看的结构化轨迹**（方案 §4.3.5 —— 整个方案的"收口"：
 * 事件流到这里才真正对用户可见）。
 *
 * ★ 与 [SessionDump] 的分工（同源不同消费者，**刻意不合并**）：
 *  - [SessionDump] 产出**给模型读的连贯叙述**（"#12 轮3 调用工具 get_weather({...})"），
 *    要求紧凑、单行、可续读；
 *  - 本对象产出**给界面分组展开的条目**（一行标题 + 可展开的原文 + 来源分类），
 *    要求能扫、能筛、能看细节。
 *  合并成一份的诱惑很真实，但两者要的形状不同 —— 硬合并的结果是两边都不好用，
 *  而且以后改任一侧的文案都会牵动另一侧的测试。
 *
 * ★ 为什么值得做：改造前用户能看到的只有"我发了什么、它回了什么"，中间的**依据与动作**
 *   （注入了哪些记忆/资料、调了哪个工具、参数和返回是什么、哪几轮被压缩了）全部不可见。
 *  于是"它怎么知道这个""它到底做了什么"只能靠猜 —— 这是信任问题的根源，不是体验问题。
 */
internal object SessionTrace {

    /** 轨迹条目的来源分类（界面按它筛选） */
    enum class Category(val wire: String) {
        /** 用户 / AI 的正文消息 */
        MESSAGE("message"),

        /** 工具调用与返回 */
        TOOL("tool"),

        /** 注入到提示词的上下文（长期记忆 / 知识库 / 技能清单 / 续做任务 / 预算说明） */
        INJECT("inject"),

        /** 压缩（滚动摘要） */
        COMPACTION("compaction"),

        /** 可见性裁剪（过期清空 / 丢弃一轮 / 手动清空） */
        CUT("cut"),

        /** 失败尝试与轮次边界 */
        LIFECYCLE("lifecycle"),
    }

    /**
     * 一条轨迹。
     *
     * @param title 一行标题（界面主文案，已压平换行并截断）
     * @param detail 可展开的原文（注入内容 / 工具参数与返回 / 失败详情）；null = 没有更多可看
     */
    data class Item(
        val seq: Long,
        val turn: Int?,
        val ts: Long,
        val category: Category,
        val title: String,
        val detail: String?,
    )

    /** 顶部一行摘要（用户先看规模，再决定要不要展开） */
    data class Summary(
        val turns: Int,
        val toolCalls: Int,
        val injects: Int,
        val compactions: Int,
    )

    /** 标题里正文的截断长度（详情里有全文） */
    private const val TITLE_CLIP = 60

    /** 详情里单条内容的截断长度（界面不该因为一条超长工具返回而卡住） */
    private const val DETAIL_CLIP = 4000

    /**
     * 折叠成轨迹条目（**时间正序**，保留最后 [limit] 条）。
     *
     * 取"最后 N 条"而不是"前 N 条"：用户点开轨迹视图时想看的是**刚刚发生了什么**，
     * 一个几千条事件的会话从第一天开始列没有任何意义。
     *
     * ⚠️ [toItem] 只对**尾段**做（2026-10-18 优化）：它内部要跑 `oneLine` / 截断到
     * [DETAIL_CLIP]=4000 字符，是对记录最重的加工；而 [elapsedByTurn] 里的
     * `turnStats()` 必须扫全量（轮耗时是跨轮首尾相减的，裁了就错）——**两者代价不在一处**，
     * 所以只裁前者。改前是 `records.map{…}` 之后再 `subList`，limit=300 而记录 2000 时
     * 白做 1700 次重量加工。
     */
    fun items(text: SessionText, records: List<SessionRecord>, limit: Int = 300): List<Item> {
        if (records.isEmpty()) return emptyList()
        val elapsedByTurn = records.let { SessionProjection(it).turnStats().associateBy({ s -> s.turn }, { s -> s }) }
        val tail = if (records.size <= limit) records else records.subList(records.size - limit, records.size)
        return tail.map { r -> toItem(text, r, elapsedByTurn[r.event.turn ?: -1]) }
    }

    /** 规模摘要（一眼看出"这次对话有多重"） */
    fun summary(records: List<SessionRecord>): Summary {
        var turns = 0
        var tools = 0
        var injects = 0
        var compactions = 0
        for (r in records) {
            when (r.event) {
                is TurnStart -> turns++
                is ToolCall -> tools++
                is ContextInject -> injects++
                is CompactionSummary -> compactions++
                else -> Unit
            }
        }
        return Summary(turns, tools, injects, compactions)
    }

    // ═══════════════════════ 内部 ═══════════════════════

    private fun toItem(text: SessionText, r: SessionRecord, stat: TurnStat?): Item =
        clipDetail(text, rawItem(text, r, stat))

    private fun rawItem(text: SessionText, r: SessionRecord, stat: TurnStat?): Item {
        val e = r.event
        return when (e) {
            is TurnStart -> Item(
                r.seq, e.turn, r.ts, Category.LIFECYCLE,
                text.get(R.string.trace_turn_start, SessionGraph.sourceLabel(text, e.source)),
                null,
            )

            is UserMessage -> Item(
                r.seq, e.turn, r.ts, Category.MESSAGE,
                text.get(R.string.sgraph_message_you, oneLine(e.text, TITLE_CLIP)),
                e.text,
            )

            is AssistantMessage -> Item(
                r.seq, e.turn, r.ts, Category.MESSAGE,
                // ★ 半截标记（2026-10-13 审计修）：被打断/失败时落的那条 assistant 是半截输出，
                //   与完整结论同形显示会让排查者误以为"它当时就是这么说的"（"为什么这句话没说完"
                //   得另外去翻 TurnEnd 的 reason）。
                text.get(
                    R.string.sgraph_message_assistant,
                    oneLine(e.text, TITLE_CLIP) +
                        (if (e.partial) text.get(R.string.trace_partial_suffix) else ""),
                ),
                e.text,
            )

            is ToolCall -> Item(
                r.seq, e.turn, r.ts, Category.TOOL,
                text.get(R.string.sgraph_tool_call, e.name),
                e.args.takeIf { it.isNotBlank() && it != "{}" },
            )

            is ToolResult -> Item(
                r.seq, e.turn, r.ts, Category.TOOL,
                text.get(
                    R.string.trace_tool_result,
                    e.name,
                    if (e.truncated) text.get(R.string.trace_truncated_suffix) else "",
                ),
                e.content,
            )

            is ContextInject -> Item(
                r.seq, e.turn, r.ts, Category.INJECT,
                text.get(
                    R.string.trace_inject,
                    e.origin,
                    e.content.length,
                    if (e.truncated) text.get(R.string.trace_inject_truncated) else "",
                ),
                e.content,
            )

            is AssistantAttempt -> Item(
                r.seq, e.turn, r.ts, Category.LIFECYCLE,
                text.get(R.string.trace_attempt, e.turn, e.outcome.wire),
                e.detail,
            )

            is TurnEnd -> Item(
                r.seq, e.turn, r.ts, Category.LIFECYCLE,
                text.get(R.string.trace_turn_end, SessionGraph.reasonLabel(text, e.reason)),
                endDetail(text, e, stat),
            )

            is CompactionStart -> Item(
                r.seq, null, r.ts, Category.COMPACTION,
                text.get(R.string.trace_compaction_start, e.trigger),
                null,
            )

            is CompactionSummary -> Item(
                r.seq, null, r.ts, Category.COMPACTION,
                text.get(R.string.trace_compaction_summary, e.shadowedSeqs.size),
                e.text,
            )

            is CompactionEnd -> Item(
                r.seq, null, r.ts, Category.COMPACTION,
                text.get(R.string.trace_compaction_end) +
                    (e.error?.let { text.get(R.string.trace_compaction_end_failed) } ?: ""),
                e.error,
            )

            is VisibilityCut -> Item(
                r.seq, null, r.ts, Category.CUT,
                text.get(
                    R.string.trace_cut,
                    e.seqs.size,
                    SessionGraph.cutReasonLabel(text, e.reason),
                ),
                null,
            )

            // 授权行放在 ToolCall 之前是**时间顺序的自然结果**（授权先于效果落盘），
            // 不为了好看而调换 —— 轨迹的顺序本身就是审计的一部分。
            is SideEffectIntent -> Item(
                r.seq, e.turn, r.ts, Category.TOOL,
                text.get(R.string.sgraph_authorized, e.name, SessionGraph.authLabel(text, e.source)),
                buildString {
                    e.summary?.takeIf { it.isNotBlank() }?.let { append(it) }
                    if (e.stageEvidence.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(text.get(R.string.sgraph_stage_evidence))
                            .append(e.stageEvidence.joinToString(" / "))
                    }
                }.takeIf { it.isNotBlank() },
            )

            // 自我纠偏归 LIFECYCLE 而不是新增 Category：
            // 它就是"框架在这一轮做的决定"，与"开始/结束/失败尝试"同一类；
            // 新增枚举会牵动 UI 的分组渲染（而这里没有新语义需要新分组）。
            is Reflect -> Item(
                r.seq, e.turn, r.ts, Category.LIFECYCLE,
                text.get(R.string.sgraph_reflect, SessionGraph.reflectLabel(text, e.trigger)),
                "${e.detail}\n→ ${e.action}",
            )

            // PTC 嵌套派发（4b-3）：归 TOOL（它是真实的工具执行事实，只是不进模型历史）。
            // start 行带参数、dispatch 行带结果 —— 与直调的 ToolCall/ToolResult 同形不同源。
            is PtcDispatchStart -> Item(
                r.seq, e.turn, r.ts, Category.TOOL,
                text.get(R.string.trace_ptc_dispatch_start, e.name),
                e.args.takeIf { it.isNotBlank() && it != "{}" },
            )

            is PtcDispatch -> Item(
                r.seq, e.turn, r.ts, Category.TOOL,
                text.get(
                    R.string.trace_ptc_dispatch,
                    e.name,
                    if (e.truncated) text.get(R.string.trace_truncated_suffix) else "",
                ),
                e.content,
            )
        }
    }

    /** 结束行的详情：把这一轮的代价摊开（与上下文面板同源，都是事件流的派生量） */
    private fun endDetail(text: SessionText, e: TurnEnd, stat: TurnStat?): String? {
        val parts = ArrayList<String>(4)
        e.detail?.takeIf { it.isNotBlank() }?.let {
            parts.add(text.get(R.string.trace_end_reason, it))
        }
        stat?.modelCalls?.let { parts.add(text.get(R.string.trace_model_calls, it)) }
        if (e.promptTokens != null || e.completionTokens != null) {
            // ⚠️ 2026-10-13 审计修：缺的那一半**必须显示为"?"**，不能 `?: 0`。
            //   服务端 usage 只回一半（例如只给 completionTokens）时，`?: 0` 把"不知道"
            //   渲染成"输入 0 token" —— 与本项目「宁可说不知道，别用 0 冒充」的铁律冲突，
            //   也会让排查者误判模型调用形态。聊天气泡侧（ChatBubble.TraceCostLine）
            //   对部分未知用的是「≥」口径，两处现在是同一个意思。
            parts.add(
                text.get(
                    R.string.trace_usage_tokens,
                    e.promptTokens?.toString() ?: "?",
                    e.completionTokens?.toString() ?: "?",
                )
            )
        }
        stat?.elapsedMs?.let { parts.add(text.get(R.string.trace_elapsed, "%.1f".format(it / 1000.0))) }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun oneLine(s: String, max: Int): String {
        val flat = s.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        return if (flat.length > max) flat.take(max) + "…" else flat
    }

    /** 详情统一截断（界面不该被一条超长工具返回卡住） */
    private fun clipDetail(text: SessionText, i: Item): Item {
        val d = i.detail ?: return i
        return if (d.length <= DETAIL_CLIP) {
            i
        } else {
            i.copy(detail = d.take(DETAIL_CLIP) + text.get(R.string.trace_clip_suffix))
        }
    }
}
