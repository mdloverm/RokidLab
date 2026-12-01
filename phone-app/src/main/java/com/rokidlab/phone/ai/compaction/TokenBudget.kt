package com.rokidlab.phone.ai.compaction

import com.rokidlab.phone.ai.TokenUsage

/**
 * **单轮工具循环的 token 预算**（2026-10-06）。
 *
 * ## 为什么要有它：轮次预算管不住"单轮成本"
 *
 * 现有预算是**轮次**（只读 10 / 动作 12 / 总 22）。轮次适合表达"能做多少步"，
 * 但对"要花多少钱"完全无能为力 ——
 * 一轮里可以有 5 个并行工具 + 8K 输出 + 几万 token 的系统提示词，
 * 也可以只有一次轻量查询。**22 轮的成本浮动能差一个数量级**。
 *
 * 后果在真机上表现为两种很不一样的故障：
 *  - **本地小窗口模型**（4k）：第 3 轮就撑爆，`ContextOverflow` 兜一次重建，仍失败；
 *  - **在线大窗口模型**：一路绿灯跑完 22 轮，用户拿到账单才发现钱花了。
 *
 * Codex / claude-code 用的都是 **token 预算 + 窗口占用率**，本文件是把这件事补齐。
 *
 * ## 为什么是「双轨」而不是替换轮次
 * 轮次预算**不能删** —— 它表达的是"多步任务要能做完"这件事，
 * 而 token 预算表达的是"别烧钱/别撑爆"。两者的触发条件不同：
 *  - 一个 30 轮但每轮都很轻的任务，token 预算不会拦，轮次预算也不会拦（30 > 22 会拦）；
 *  - 一个 3 轮但每轮都往死里写的任务，token 预算会拦，轮次预算不会。
 * 所以两个都在，任一触顶都进收尾（[exhausted]）。
 *
 * ## 记账口径：**增量**（输出 + 新增输入），prompt 重发不计（2026-10-29 修订）
 * `ChatTurn.usage` 是服务端的真实数字，但**并非所有端点都给**
 * （部分实现忽略 `stream_options.include_usage`，见 [TokenUsage] KDoc）。
 *
 * ⚠️ 初版 usage 路径取 `usage.totalTokens`（prompt+completion 全额），那是**账单口径**
 * 而不是**工作量口径**：工具循环里 prompt（人设+记忆+工具 schema，固定 10~33k）每轮
 * 原样重发，全额累加会让累计被固定开销烧光 —— deepseek 131k 窗口下每次调用计 4 万，
 * 约 10 次就烧满总预算，用户看到"没聊几句复杂任务就断"。
 * 所以无论哪条路径，每轮只计**新增**：输出 + 本轮新增输入（工具结果回灌）。
 * prompt 重发不计 —— 它代表"窗口被占用了多少"（归 `CompactionPolicy` 管），
 * 不是"这轮干了多少活"（归本类管）。
 *
 * ⚠️ **两条路径必须同一增量语义**：估算路径本来就只计新增，usage 路径却计全额 ——
 * 同样的任务，报 usage 的端点会提前几倍触顶。现在统一为增量。
 */
internal class TokenBudget(
    /** 本次回答的 token 总预算（增量口径：输出+新增输入的累计，见类 KDoc） */
    private val totalLimit: Int,
    /**
     * 单轮 token 上限。
     *
     * 存在的理由：总预算管的是"累计"，但**一轮**也能失控（一次超长输出 + 5 个并行工具）。
     * 单轮触顶比总预算触顶更早介入，能在烧掉总预算之前先收一次。
     */
    private val perRoundLimit: Int,
) {
    /** 本次回答已计费 token 合计 */
    var total: Int = 0
        private set

    /** 单轮最高计费（诊断用：看是哪一轮突然烧起来的） */
    var peakRound: Int = 0
        private set

    /** 是否有任何一轮真的拿到服务端 usage（false = 全是本地估算，数字只能当量级看） */
    var sawServerUsage: Boolean = false
        private set

    /**
     * 本次回答的 token 总上限（0 = 不限）。
     *
     * 存在的理由（2026-10-17 审计修）：提示词里的「预算自感知」文案原先自己按
     * `窗口 × 4` 推算，而**真正执行收尾判定**的是这里 —— 大窗口下总量会被
     * [MAX_TOTAL] 钳到 400k，两处数字对不上，模型按 800k 规划、实际 400k 就收尾。
     * 现在文案与判定都读同一个实例，从结构上消除"说的"与"做的"不一致。
     */
    val totalCap: Int get() = totalLimit

    /** 单轮 token 上限（0 = 不限）。同 [totalCap]：文案与判定同源。 */
    val perRoundCap: Int get() = perRoundLimit

    /**
     * 记一轮的消耗（**增量口径**：只计本轮新增内容，prompt 重发不计，见类 KDoc）。
     *
     * @param usage 服务端真实用量；null = 端点没给。非空时取
     *   `completionTokens + [estNewInput]` —— **不能用** `totalTokens`：
     *   它把每轮原样重发的 prompt 全额计入，是账单口径不是工作量口径
     * @param estNewInput 本轮新增输入的估算（工具结果回灌给模型的部分）
     * @param estOutput 本轮输出的估算（正文等；usage 非空时被忽略，以服务端为准）
     * @return 本轮实际计入的 token
     */
    fun chargeRound(usage: TokenUsage?, estNewInput: Int, estOutput: Int): Int {
        val charged = when {
            usage != null -> {
                sawServerUsage = true
                usage.completionTokens + estNewInput
            }
            else -> estOutput + estNewInput
        }
        total += charged
        if (charged > peakRound) peakRound = charged
        return charged
    }

    /** 总预算是否已耗尽 */
    fun totalExhausted(): Boolean = totalLimit > 0 && total >= totalLimit

    /**
     * 本轮之后是否应当收尾。
     *
     * @param justCharged 本轮刚计入的 token
     * @return true = 该进收尾阶段了
     */
    fun shouldStop(justCharged: Int): Boolean {
        if (totalLimit > 0 && total >= totalLimit) return true
        if (perRoundLimit > 0 && justCharged >= perRoundLimit) return true
        return false
    }

    /** 诊断文本（进 logcat，不进提示词） */
    fun summary(): String =
        "token=$total/$totalLimit" +
            (if (peakRound > 0) ", peakRound=$peakRound" else "") +
            (if (sawServerUsage) ", server=real" else ", server=estimated")

    // ── 测试可见的只读访问器 ──────────────────────────────────────
    // 存在理由同 AiToolParamRepair：预算是**决策逻辑**（何时停），
    // 不锁住"按窗口怎么推导"就等于让下一个人随手改推导口径而无人察觉。
    internal fun totalLimitForTest(): Int = totalLimit

    internal fun perRoundLimitForTest(): Int = perRoundLimit

    companion object {
        /**
         * 按模型窗口推导默认预算。
         *
         * ## 总预算 = 窗口 × 4
         * 增量口径下（2026-10-29）累计的是"输出 + 新增输入"，但长任务的累计工作量
         * 仍会远超单个窗口（20 轮、每轮 2k 新增就是 40k）。按 1 个窗口算，复杂任务
         * 中途就被掐断收尾 —— 等于把工具循环关掉；4 倍给长任务留足空间，
         * 超大窗口另有 [MAX_TOTAL] 天花板兜住。
         *
         * ## 单轮上限 = max(窗口 / 2, 4000)，**不是** 窗口 / 4
         * ⚠️ 这里踩过一次：初版取 `窗口/4`，在 8k 窗口下算出 2k/轮，而
         * **系统提示词 + 105 个工具的 schema 本身就要 8~10k token** ——
         * 在旧全额口径下"第一轮的输入"就超过 2k，于是每轮都触发单轮触顶，
         * 多步任务被砍到只剩 1 轮。
         *
         * 取窗口/2 的理由：增量口径下单轮计入的是**新增内容**（输出 + 工具结果回灌），
         * 正常一轮远到不了这个数；触顶意味着单轮真的失控（超长输出 + 一堆并行工具的大结果）。
         * 历史占用量由 `CompactionPolicy` 按窗口份额独立管着，两套机制各管一段。
         * 4000 的下限保证小窗口模型也允许一次正常规模的输出。
         *
         * ## 窗口未知（0）时返回 0 = 不限
         * 本项目大量用户用国产端点（不报 contextWindow），拿"猜一个数"当上限
         * 会让预算变成**随机截断** —— 用户看到的现象是"有时候能做有时候不能"，
         * 比多花点钱糟糕得多。
         */
        fun forWindow(contextWindow: Int): TokenBudget {
            if (contextWindow <= 0) return TokenBudget(0, 0)
            val total = (contextWindow.toLong() * 4).coerceAtMost(MAX_TOTAL).toInt()
            val perRound = (contextWindow / 2).coerceAtLeast(MIN_PER_ROUND)
            return TokenBudget(total, perRound)
        }

        /** 天花板：再大的窗口也不该允许单次回答无限烧 token */
        private const val MAX_TOTAL = 400_000L

        /** 单轮下限：窗口再小也要允许一次正常规模的输出（且要大于系统提示词量级） */
        private const val MIN_PER_ROUND = 4_000

        /**
         * **任务级跨段总闸**（阶段二 2d，2026-12-01）。
         *
         * ## 为什么需要它
         * [forWindow] 的总闸生命周期 = **一次回答**（launchAiGeneration 内，跨自动续做/
         * 计划续做段同实例累计）。用户说「继续」→ 新实例 → 累计清零 —— 于是"无限
         * 继续"就是无限预算，任务级成本没有任何闸门。本函数给出**任务级**（跨多次
         * 「继续」）的 cap，记账落任务快照（AgentTaskStore.taskTokenSpent）。
         *
         * ## 口径
         * @param manual 用户手动总预算（>0 时**直接采用** —— 显式兜底压过一切派生，
         *   增量口径的 token 数）
         * @param contextWindow 模型窗口；派生 = 单次回答 totalCap × 3（一个任务允许
         *   约三次完整回答的工作量，与 MAX_AUTO_CONTINUES=2 的分段语义量级一致）
         * @return 0 = 不限（窗口未知且无手动值 —— 同 forWindow 的"不猜数"原则：
         *   拿猜的数当上限等于随机截断）
         */
        fun taskLevelCap(manual: Long, contextWindow: Int): Long {
            if (manual > 0) return manual
            if (contextWindow <= 0) return 0L
            return forWindow(contextWindow).totalCap * 3L
        }
    }
}
