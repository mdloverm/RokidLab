package com.rokidlab.phone.ai

/**
 * 内部协议标记的**终态护栏**（2026-10-09，gps-live 事故 P0-1）。
 *
 * ## 事故现场
 *
 * 三层降载（闲聊快路 / 意图路由 / 菜单探测）用一个**只该给框架看**的标记做逃生舱：
 * 模型手头工具子集不够用时，按约定只回一行 `[NEED_TOOLS]`，主循环挂全量工具重建请求重来。
 *
 * 但升级分支**只生效一次**（`routedToolNames`/`menuModeActive` 被清空后 `probeMode=false`），
 * 第二次喊标记时没有任何分支接住它 ⇒ `reply = turn.content` 原样落到用户可见文本上。
 * 真机表现：**聊天气泡里就是一行 `[NEED_TOOLS]`**，而且该轮被记成 `reason=completed`（"做完了"）。
 * 实测 5 轮全部命中（T2/T3/T5/T6/T7），每轮还白烧 2 次模型调用。
 *
 * ## 为什么护栏放在**终态**而不是升级分支
 *
 * 升级分支只能覆盖"它认得的那几种情形"。标记的**变形**是无穷的
 * （模型会写 `[NEED_TOOLS]`、`[NEED TOOLS]`、`[NEED-TOOLS]`、`[TOOLS]`…），
 * 而**唯一能穷尽的情形是"它最后变成了要播给用户的那段文本"** ——
 * 所以判据放在收尾处：**凡是给用户看/念的文本里出现标记，就是未产出**。
 *
 * 同源判据：**安全不变量要放在"签名就装不下坏数据"的地方** ——
 * 这里就是"用户可见文本"这一个出口，显示、TTS、会话记忆三处都从它取。
 */
object InternalMarkerGuard {

    /**
     * 判定用的**归一化**：去掉空白、下划线、连字符并转大写。
     *
     * 为什么必须归一化：模型写标记时三种分隔符都会用（`NEED_TOOLS` / `NEED TOOLS` / `NEED-TOOLS`），
     * 只比对原样字面量会漏掉后两种（真机上模型确实写成过带空格的形态）。
     */
    private fun normalize(s: String): String =
        s.uppercase().replace(Regex("[\\s_\\-]+"), "")

    /** 归一化后的标记字面量（唯一产地） */
    private val NO_TOOLS = normalize(ChatFastPath.NEED_TOOLS_MARKER)      // [NEEDTOOLS]
    private val PICK_TOOLS = normalize(ToolIntentRouter.TOOLS_PICK_MARKER) // [TOOLS]

    /** 判定用的长度上限：正常回复里不该出现这些标记，超长文本一律不判（防误伤长文） */
    private const val MAX_SCAN_CHARS = 400

    /**
     * 这段文本是不是"**只由内部标记构成**"（= 未产出）。
     *
     * 判据刻意收窄成**整段就是标记**（允许前后空白与少量标点），而不是"包含标记"：
     *  - 误判代价不对称：把正常回复误判为"未产出"会让用户白等一轮重试；
     *  - 真·未产出的形态**就是**整段一个标记（约定是"只回复一行"）；
     *  - 用户问「[NEED_TOOLS] 是什么」时模型会正常解释，那是回答、不该被拦。
     *
     * @param text 待检查的**用户可见**文本（reply / summaryText）
     */
    fun isMarkerOnly(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || t.length > MAX_SCAN_CHARS) return false
        // 去掉包裹的常见标点（模型偶尔写 `[NEED_TOOLS]。`）
        val stripped = normalize(t).trim('。', '.', '!', '！', '?', '？', '~', '～', '，', ',', '*', '`', '"', '\'')
        return stripped == NO_TOOLS || stripped == PICK_TOOLS
    }

    /** 标记的任意位置匹配（[stripMarkers] 专用；判定仍走更严的 [isMarkerOnly]） */
    private val MARKER_RE =
        Regex("\\[\\s*(?:NEED[\\s_\\-]*TOOLS|TOOLS)\\s*]", RegexOption.IGNORE_CASE)

    /** 行首/行尾判定时视为"不算内容"的标点（模型偶尔写 `[NEED_TOOLS]。`） */
    private fun isPunctOnly(s: String): Boolean =
        s.isEmpty() || s.all { !it.isLetterOrDigit() }

    /**
     * 文本里是否出现任意形态的内部标记（宽松，供探测轮升级分支兜底用）。
     *
     * 与 [isMarkerOnly]（严格整段）分工：探测轮发现"回复里带着标记"就该升级重装工具
     * ——哪怕标记贴着实词（真机案例 "glasshud,huddisplay[TOOLS]" 复读刷屏，实词开头
     * 不满足 isMarkerLike/isMarkerOnly，标记被当正文播给用户）。探测轮升级只多花一轮
     * 往返、重建协议安全，宁可误升不可漏播；正常作答不会讨论标记本身（那是全量轮）。
     */
    fun containsMarker(text: String?): Boolean =
        text != null && MARKER_RE.containsMatchIn(text)

    /**
     * 从任意文本里**剥掉**内部标记（用于清洗，不用于判定）。
     *
     * 场景：模型可能写"我看看…\n[NEED_TOOLS]"（带一句前缀）。判定走 [isMarkerOnly]（严格），
     * 而**清洗**走本方法（宽）—— 两者分工不同：判定要防误伤，清洗要防漏。
     * 剥完若什么都不剩，调用方按"空回复"处理。
     *
     * ## 逐行判定（2026-10-17 审计修，收紧任意位置版）
     *
     * 旧版直接 `replace(标记, "")` 删**全文任意位置** —— 用户问「[TOOLS] 是什么」时
     * 模型正常解释，标记却被从句子中间挖掉，答案是断的（误伤）。收紧后的判据按行：
     *  - 整行就是标记（前后只有空白/标点）→ 删整行（逃生舱约定的标准形态）；
     *  - 标记贴着行首**或行尾**（另一侧才有正文）→ 只删标记本身，正文保留
     *    （"我看看…[NEED_TOOLS]" / "[NEED_TOOLS] 工具不够，需要全量" 这类 sloppy 逃生形态）；
     *  - 标记**夹在句中**（两侧都有实词）→ **原样保留** —— 那几乎总是模型在
     *    讨论标记本身（用户问它是什么），不是逃生舱调用，删了只会把答案截断。
     *
     * 每行**循环处理全部匹配**（2026-10-18 复审修）：旧版只取 find 的第一个匹配，
     * 同行第二个标记（如整行 `[NEED_TOOLS] [TOOLS]`）会残留并展示给用户。
     * 句中保留的标记要**越过它继续向后扫**，防止同一匹配死循环。
     */
    fun stripMarkers(text: String?): String {
        val t = text ?: return ""
        return t.lines().joinToString("\n") { line ->
            var cur = line
            var from = 0
            while (true) {
                val m = MARKER_RE.find(cur, from) ?: break
                val head = cur.substring(0, m.range.first)
                val tail = cur.substring(m.range.last + 1)
                val replaced = when {
                    isPunctOnly(head.trim()) && isPunctOnly(tail.trim()) -> ""
                    isPunctOnly(head.trim()) -> tail.trim()
                    isPunctOnly(tail.trim()) -> head.trim()
                    // 标记两侧都是实词：句中讨论，不动 —— 越过它继续扫后续标记
                    else -> null
                }
                if (replaced == null) {
                    from = m.range.last + 1
                } else {
                    cur = replaced
                    from = 0
                }
            }
            cur
        }.trim()
    }

    /** 覆盖说明的幂等标记（出现它就说明已经撤过旧指令，不再重复追加） */
    private const val OVERRIDE_TAG = "【已挂载全量工具】"

    /**
     * 撤掉尾部那段"不够用时回复 `[NEED_TOOLS]`"的旧指令（2026-10-09，P0-2）。
     *
     * ## 为什么必须撤
     *
     * `<tool_menu>` 段的约定是在**本轮 tail**注入的（`OpenAiService.buildContextTailMessage`），
     * 一旦注入就留在上下文里到本轮结束。而升级到全量时，**非探测轮只换工具表、不重建
     * messages**（重建会劈散 in-flight 的 tool 配对 → 服务端 400）——
     * 于是模型**既拿到了全量工具，又仍然读到"要回 `[NEED_TOOLS]`"这条指令**，
     * 而且拿不到任何"已经升级完成"的反馈 ⇒ 它照着旧指令又喊了一次标记。
     * 这是 gps-live 事故里**每轮多烧 2 次模型调用**的直接原因。
     *
     * 判据同「指令不能指向一个已经不成立的状态」（审计判据 ⑥）：
     * 升级之后，"你手头工具不够"这个前提**已经不成立**，那条指令必须随之失效。
     *
     * ## 为什么是"追加覆盖"而不是"删掉那段"
     *
     * tail 是一整条拼好的 system 消息，段落边界靠自然语言而非结构；
     * 精确删除容易误伤相邻段落（记忆/知识库/会话要求）。**追加一段显式覆盖**更安全：
     * 位置更靠后 = 优先级更高（提示词的位置本身就是优先级信号），且幂等可重复调用。
     *
     * @param content  含 `<tool_menu>` 的 system 消息正文
     * @param toolCount 本轮真正挂载的工具数（写进文案，让模型知道"已经给全了"）
     * @return 处理后的正文；不含菜单段、或已撤过则**原样返回**
     */
    fun neutralizeMenuInstruction(content: String?, toolCount: Int): String? {
        val c = content ?: return null
        if (!c.contains("<tool_menu>")) return c
        if (c.contains(OVERRIDE_TAG)) return c
        return c + "\n\n" + OVERRIDE_TAG +
            "本轮已经为你挂载全部 $toolCount 个工具（完整参数定义都在工具表里）。" +
            "**上面 <tool_menu> 里关于回复 " + ChatFastPath.NEED_TOOLS_MARKER + " 或 " +
            ToolIntentRouter.TOOLS_PICK_MARKER + " 的约定即刻作废** —— " +
            "不要再输出任何方括号标记，直接从工具表里选择并调用你需要的工具。"
    }

    /**
     * 流式增量里的内部标记**扣留器**（2026-10-29）。
     *
     * ## 解决什么
     *
     * 三层降载里只有快路/菜单探测轮关流式；**菜单模式后续轮与路由子集轮是流式的**，
     * 而菜单贯穿本轮（模型随时可追加点名）。于是模型在这些轮按约定回
     * `[TOOLS] 名字` / `[NEED_TOOLS]`（含变形）时，增量会**实时闪进聊天气泡** ——
     * 用户看到的就是"气泡里显示正在调用的工具"（真机反馈 2026-10-29）。
     * [stripMarkers] 的终态清洗只管"最终回复"，管不了已经流出去的字；
     * 且 [com.rokidlab.phone.store.ChatStateHolder] 收尾对已有正文是**追加**而非覆盖
     * （preserveOnReplace），部分路径（如代码生成的状态句收尾）下泄漏会**持久残留**。
     *
     * ## 策略
     *
     * 增量先过这里再推 UI：从最后一个 `[` 起的尾巴若可能构成内部标记就**扣住不发**，
     * 直到能判定 ——
     *  - 构成完整标记（含变形分隔符，判据与 [MARKER_RE] 归一化口径一致）→ **丢弃**，
     *    且**其后整段内容转为扣留**（标记后的载荷 —— 点名的工具名、逃生舱说明 ——
     *    同属内部协议，同样不该上屏；"[TOOLS] glass_hud" 若只丢标记，
     *    " glass_hud" 照样漏出去）。被点名/升级分支消费的轮走不到 [flush]，
     *    这段就永远不给用户；轮正常落地时 [flush] 完整放行，不吞正文。
     *  - 判定不是标记（偏离标记形态）→ 连同后续增量照常吐出，final 回复里合法的
     *    `[`（markdown 链接、引用标注）不受影响；
     *  - 轮结束调 [flush] → 剩余扣留全部放行（宁多吐不吞正文）。
     *
     * ⚠️ 调用方必须让"推给 UI 的字"与"落事件流的字"都从这里的 emit 出
     * （两处消费同一份增量），否则打断续做时模型记录与用户所见对不上。
     */
    class StreamMarkerHoldback(private val emit: (String) -> Unit) {

        /** 仍扣留、尚未判定的尾巴（从某个 `[` 起；之前的文本已吐出） */
        private val held = StringBuilder()

        /**
         * 流中已出现过完整标记：其后内容一律扣留到 [flush]（见类 doc ——
         * 标记后的载荷同属内部协议）。被消费的轮走不到 flush ⇒ 永不上屏。
         */
        private var suppressRest = false

        /** 单次 push 交给判定器的最多字符数：超过即按"不是标记"放行，防病态长串挂住 */
        private companion object {
            /** 归一化后最长标记 `[NEEDTOOLS]` = 11 字符；留一倍余量给变形分隔符 */
            private const val MAX_PENDING_CHARS = 24

            /** 归一化后的标记词干（判据与 [normalize] 一致，但扣留器要增量比对，自带常量） */
            private const val NEED_TOOLS_WORD = "NEEDTOOLS"
            private const val PICK_TOOLS_WORD = "TOOLS"
        }

        /** 流式增量入口：可能触发 0~N 次 [emit] */
        fun push(delta: String) {
            if (delta.isEmpty()) return
            held.append(delta)
            if (!suppressRest) drain()
        }

        /** 轮结束放行：剩余扣留全部吐出（不吞任何正文） */
        fun flush() {
            if (held.isEmpty()) return
            val rest = held.toString()
            held.setLength(0)
            emit(rest)
        }

        private fun drain() {
            var from = 0
            while (true) {
                val bracket = held.indexOf('[', from)
                if (bracket < 0) {
                    emitRest(from)
                    return
                }
                if (bracket > from) emit(held.substring(from, bracket))
                when (val end = classifyAt(held, bracket)) {
                    // 还判定不了：扣留从 bracket 起的尾巴，等下一个增量
                    0 -> {
                        held.delete(0, bracket)
                        return
                    }
                    // 不是标记：吐到下一个 '['（若有）否则全吐
                    -1 -> {
                        val next = held.indexOf('[', bracket + 1)
                        if (next < 0) {
                            emitRest(bracket)
                            return
                        }
                        emit(held.substring(bracket, next))
                        from = next
                    }
                    // 完整标记：丢弃，其后整段转扣留（flush 才放行）
                    else -> {
                        suppressRest = true
                        held.delete(0, end)
                        return
                    }
                }
            }
        }

        private fun emitRest(from: Int) {
            if (from < held.length) emit(held.substring(from))
            held.setLength(0)
        }

        /**
         * [text] 从 [start]（应为 `'['`）起是否为/会成为内部标记。
         * @return `-1` = 确定不是；`0` = 需要更多数据；`>0` = 完整标记的结束下标（不含）
         */
        internal fun classifyAt(text: CharSequence, start: Int): Int {
            var mNeed = 0 // 已连续匹配 "NEEDTOOLS" 的长度（-1 = 已偏离）
            var mPick = 0 // 已连续匹配 "TOOLS" 的长度
            var i = start + 1
            while (i < text.length) {
                val ch = text[i]
                if (ch == ']') {
                    return if (mNeed == NEED_TOOLS_WORD.length || mPick == PICK_TOOLS_WORD.length) i + 1 else -1
                }
                // 与 InternalMarkerGuard.normalize 同口径：空白/下划线/连字符不参与比对
                if (!ch.isWhitespace() && ch != '_' && ch != '-') {
                    val up = ch.uppercaseChar()
                    mNeed = if (mNeed in 0 until NEED_TOOLS_WORD.length && NEED_TOOLS_WORD[mNeed] == up) mNeed + 1 else -1
                    mPick = if (mPick in 0 until PICK_TOOLS_WORD.length && PICK_TOOLS_WORD[mPick] == up) mPick + 1 else -1
                    if (mNeed < 0 && mPick < 0) return -1
                }
                i++
                if (i - start > MAX_PENDING_CHARS) return -1
            }
            return 0
        }
    }
}
