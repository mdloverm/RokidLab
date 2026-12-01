package com.rokidlab.phone.ai

import org.json.JSONObject

/**
 * 「原地打转」检测（阶段一 1b，2026-12-01 对齐 DSH `repeat-tool-reminder`）：同一份调用
 * **连续**反复发生后，给模型一句**框架自产的**提醒 —— 只提示、不拦截、不掐断。
 *
 * ## 为什么需要（2026-10-09，gps-live 事故 P0-6）
 *
 * 现有自省只有一条，判据是**"工具抛异常且瞬时重试耗尽"**（[LessonText.retryGuidance]）。
 * 而真机上发生的是**另一种失效模式**：工具**全部成功返回**，但毫无进展 ——
 * 用户说"修"和"重写"，6 轮里 37 次工具调用、**0 次写操作**，
 * `read_code_file` 读的是同一份文件（`index.ink` **5 次**），甚至同一个**不存在**的
 * `index.html` 被读了 2 次。这一切**没有任何异常**，所以所有守卫都看不见它。
 *
 * ## 计数口径：DSH 式**连续链**（1b 定稿，替换旧的滑动窗口）
 *
 * DSH 语义：每个会话维护一条链 —— 上一次被追踪调用的指纹与当前连续长度；
 * 同指纹连续出现则计数 +1，**不同调用把链重置回 1**。与旧实现（40 调用滑窗内累计）
 * 的取舍：
 *  - 连续重复是"打转"的**强信号**：同一个调用连着做 3 遍，几乎不可能是正常勘察；
 *  - 旧滑窗会把"跨多轮的天然重复"（隔几轮查一次时间）也累计进来，靠窗口 40 缓解
 *    但治标不治本 —— 阈值被迫从 DSH 的 3 抬到 2/4/6 还得隔次升级；
 *  - 代价是**交错重复**（A,B,A,B…）不再触发：DSH 刻意如此 —— 交错多为正当轮换
 *    （改一点读一次），误报比漏报更伤（提醒被当背景噪音）。真正的死循环
 *    （同一调用连 hammer）仍被连续链抓住；无界的病态长跑由轮次/token 预算兜底。
 *
 * ## 阈值与分级（1b 定稿：3/5/8，替换旧的 2/4/6）
 *
 * 只在**恰好命中阈值**时注入提醒（DSH 语义：`thresholds.contains(count)`），
 * 不是"≥ 就每次都提" —— 第 3、5、8 次各收到一次升级措辞，第 4、6、7 次沉默
 * （给"听到就改"的机会，同一句话连发只会被当成背景噪音）：
 *  - **3 温和**：说清"第 N 次"，给两条出路（换动作 / 说清卡点）；
 *  - **5 详细**：点名工具、连续次数、**参数预览**（截到 [ARGS_PREVIEW_MAX_CHARS]，
 *    大 payload 场景提醒语本身不能变成新的上下文负担 —— 上限只限模型可见文本，
 *    链键始终比较完整指纹）；
 *  - **8 停手**：判定为病态循环，建议停手换思路或向用户求指示。
 *
 * ## 刻意保留的 Lab 增强（比 DSH 指纹更严）
 *
 *  1. **易变字段不参与指纹**（[VOLATILE_KEYS]）：`timestamp`/`cbId` 每次都不同，
 *     参与指纹会让"同一动作"永远看起来是新的 ⇒ 等于不检测（DSH 只做 key 排序）；
 *  2. **值宽松化**：路径里的引号/空白压掉，避免仅因措辞差异而误判为不同；
 *  3. **按聊天会话隔离**：跨会话互不影响，**轮起点重置**（[reset]，对齐 DSH 的
 *     "用户插话重置链" —— 新一轮的上下文变了，跨轮的重复不是循环）。
 *
 * ⚠️ **只提示、不拦截**（与 DSH "observe-and-enrich, never veto" 同纪律）：
 * 拦截会在"重读一个可能已变化的文件"这类正当场景下造成能力缺失。
 * 提示文案由框架产出、不含任何工具输出 ⇒ 不会成为注入载体（同 [LessonText] 的纪律）。
 */
internal object ToolRepetitionTracker {

    /**
     * 温和提醒阈值（DSH `thresholds[0]`）：同一指纹**连续**第 3 次出现。
     * 3 而不是 2：连续口径下第 2 次就提会把"正当的立即重试"（读一个刚写完的文件）
     * 也打断 —— 一次"听到就改"的机会都不给，提醒很快沦为噪音。
     */
    const val GENTLE_AT = 3

    /**
     * 详细提醒阈值：连续第 5 次，温和档没起作用 —— 措辞升级并点名参数，
     * 让模型无法把"重复"归因于"参数其实不一样"。
     */
    const val DETAIL_AT = 5

    /**
     * 停手阈值：连续第 8 次已是病态循环（DSH 定稿的最后一个档位）。
     * 8 之后**不再提醒**：措辞用尽，继续连发由轮次/token 预算兜底收尾。
     */
    const val STOP_AT = 8

    /** 详细档提醒里引用的参数指纹上限（对齐 DSH `argumentsPreviewChars` 默认 500） */
    const val ARGS_PREVIEW_MAX_CHARS = 500

    /** 阈值命中判定：只在恰好 3/5/8 时注入提醒（见类 KDoc"只在恰好命中阈值时"） */
    fun isReminderAt(count: Int): Boolean = count == GENTLE_AT || count == DETAIL_AT || count == STOP_AT

    /** 参数里**易变**的字段名（每次调用都不同，参与指纹会让"同一动作"看起来不同 ⇒ 等于不检测） */
    private val VOLATILE_KEYS = setOf(
        "timestamp", "ts", "time", "requestId", "request_id", "cbId", "cb_id", "callId", "call_id", "nonce",
    )

    /** 一条连续链：上一次被追踪调用的指纹 + 当前连续长度 */
    private class Chain(val key: String, val count: Int)

    /** sessionId → 连续链（LinkedHashMap 插入序 = 首次出现序，供淘汰最旧） */
    private val chains = LinkedHashMap<String, Chain>()

    /** 会话数上限（超出后丢最旧的一个，防长跑进程里 session 表无限增长） */
    private const val MAX_SESSIONS = 24

    /**
     * 计算调用指纹：`工具名 + 归一化参数`。
     *
     * 归一化三步（缺一不可，判据同"归一化必须排除易变字段，否则等于不检测"）：
     *  1. 解析 JSON、按 key **排序**（同一组参数换个书写顺序仍是同一个动作）；
     *  2. 丢掉 [VOLATILE_KEYS] 里的易变字段；
     *  3. 值做**宽松化**：把项目名等路径里的引号/空白压掉，避免仅因措辞差异而误判为不同。
     *
     * 解析失败（参数不是合法 JSON）时退回原文前 200 字符 —— 宁可少判，不要抛异常。
     * 这个指纹同时充当链键（完整比较）与详细档的**参数预览**（截断后引用）。
     */
    fun fingerprint(name: String, argsJson: String?): String {
        val raw = argsJson?.trim().orEmpty()
        if (raw.isEmpty() || raw == "{}") return "$name()"
        return runCatching {
            val o = JSONObject(raw)
            val keys = o.keys().asSequence().filter { it !in VOLATILE_KEYS }.sorted().toList()
            val body = keys.joinToString(",") { k ->
                val v = o.opt(k)?.toString().orEmpty().replace(Regex("\\s+"), " ").trim()
                "$k=$v"
            }
            if (body.isEmpty()) "$name()" else "$name($body)"
        }.getOrElse { "$name(${raw.take(200)})" }
    }

    /**
     * 记一次调用并返回**当前连续链长度**（DSH 语义：同指纹 +1，不同调用重置回 1）。
     *
     * 返回 1 表示链被打断（新动作），调用方不必提示；[isReminderAt] 命中才值得提醒。
     */
    fun noteAndCount(sessionId: String, fingerprint: String): Int = synchronized(chains) {
        val prev = chains[sessionId]
        val count = if (prev != null && prev.key == fingerprint) prev.count + 1 else 1
        chains[sessionId] = Chain(fingerprint, count)
        if (chains.size > MAX_SESSIONS) {
            // 丢最旧的一个会话（LinkedHashMap 的插入序 = 首次出现序）
            chains.keys.firstOrNull()?.let { chains.remove(it) }
        }
        count
    }

    /** 新一轮开始时重置（对齐 DSH"用户消息重置链"：跨轮的重复不是循环）。 */
    fun reset(sessionId: String) {
        synchronized(chains) { chains.remove(sessionId) }
    }

    /** 参数指纹引用进提醒语前的截断（只限模型可见文本；链键始终用完整指纹） */
    private fun preview(argsFingerprint: String?): String? {
        val s = argsFingerprint?.takeIf { it.isNotEmpty() } ?: return null
        if (s.length <= ARGS_PREVIEW_MAX_CHARS) return s
        return "${s.take(ARGS_PREVIEW_MAX_CHARS)}…(+${s.length - ARGS_PREVIEW_MAX_CHARS} chars)"
    }

    /**
     * 重复调用的提醒文案（**框架自产，不含任何工具输出**），按连续次数分三档：
     *  - 3（[GENTLE_AT]）：温和 —— 说清"第 N 次"，给两条出路（换动作 / 说清卡点）；
     *  - 5（[DETAIL_AT]）：详细 —— 点名工具、连续次数与**参数预览**，明确"不要再次发起相同调用"；
     *  - 8（[STOP_AT]）：停手 —— 判定为原地打转，要求停手换思路或向用户求指示。
     *
     * 措辞要点（三档共通）：① 说清"第 N 次"（让它意识到是重复而非新动作）；
     * ② 给出**出路**（换动作 / 说清卡在哪）而不是单纯禁止 —— 少数场景下重读确实正当
     * （文件可能已变），一刀切会让模型不敢重试真正需要重试的动作。
     */
    fun reminder(toolName: String, occurrence: Int, argsFingerprint: String? = null): String = when {
        occurrence >= STOP_AT ->
            "🛑 停止提醒：同一调用已**连续第 $occurrence 次**出现（`$toolName`）—— 这已经是在原地打转，" +
                "继续重复不可能推进任务。请停止该动作，换一条完全不同的思路；" +
                "如果确实无法推进，直接向用户说明你卡在哪一步、缺什么，不要再调用相同的工具。" +
                (preview(argsFingerprint)?.let { "（重复的调用：$it）" } ?: "")
        occurrence >= DETAIL_AT ->
            "⚠️⚠️ 详细提醒：同一调用已**连续第 $occurrence 次**出现 —— `工具：$toolName`、" +
                "连续次数：$occurrence" +
                (preview(argsFingerprint)?.let { "、参数：$it" } ?: "") +
                "。这些重复调用没有取得任何进展。**不要再次发起相同调用**：" +
                "查看最近一次结果，换一个不同的动作、不同的参数；如果证据已经足够，直接完成任务并给出结论。"
        else ->
            "⚠️ 提醒：你已经在**连续第 $occurrence 次**做完全相同的调用（`$toolName`，参数一致）。" +
                "如果你这次没有拿到**新的**信息，说明这个动作不会推进任务 —— " +
                "请换一个动作（动手写/改、换参数、换工具），或者直接告诉用户你卡在哪一步、缺什么。"
    }
}
