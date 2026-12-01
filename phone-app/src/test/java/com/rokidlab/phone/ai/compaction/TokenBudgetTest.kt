package com.rokidlab.phone.ai.compaction

import com.rokidlab.phone.ai.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TokenBudget] 回归测试 —— 轮次预算之外的**第二道闸门**。
 *
 * ## 锁的是哪个缺口
 * 原来只有轮次预算（只读 10 / 动作 12 / 总 22）。轮次表达"能做多少步"，
 * 但管不住"要花多少钱"：一轮里可以有 5 个并行工具 + 8K 输出，也可以只有一次轻量查询，
 * **22 轮的成本浮动能差一个数量级**。
 *
 * ## 两条不能被"优化"掉的规则
 * 1. **窗口未知时不限**（`forWindow(0)` → 0/0）。本项目大量用户用国产端点不报窗口，
 *    拿猜的数当上限会让预算变成**随机截断** —— 用户看到的现象是"有时候能做有时候不能"，
 *    比多花点钱糟糕得多。
 * 2. **增量口径**（2026-10-29 修订）。prompt（人设+记忆+工具 schema，固定 10~33k）每轮
 *    原样重发，`usage.totalTokens` 的全额累计会让预算被固定开销烧光 —— deepseek 131k
 *    下每次计 4 万、约 10 次烧满总预算，正是用户反馈"没聊几句复杂任务就断"的根因。
 *    [TokenBudget.chargeRound] 只计**输出 + 本轮新增输入**，usage 与估算两路径同语义。
 */
class TokenBudgetTest {

    // ── 推导 ────────────────────────────────────────────────────

    @Test
    fun `窗口未知 - 不限 - 绝不猜一个上限`() {
        val b = TokenBudget.forWindow(0)

        assertEquals(0, b.totalLimitForTest())
        assertEquals(0, b.perRoundLimitForTest())
        // 不限 ⇒ 记多少都不停
        repeat(50) { b.chargeRound(TokenUsage(100_000, 100_000), 0, 0) }
        assertFalse(b.shouldStop(100_000))
    }

    @Test
    fun `窗口已知 - 总预算取窗口4倍 - 单轮取窗口二分之一`() {
        val b = TokenBudget.forWindow(8_000)

        assertEquals(32_000, b.totalLimitForTest())
        assertEquals(4_000, b.perRoundLimitForTest())
    }

    @Test
    fun `小窗口 - 单轮上限必须大于系统提示词量级 - 否则第一轮就超`() {
        // 🔴 这条是真实的踩坑：初版单轮上限取「窗口/4」，8k 窗口算出 2k/轮，
        // 而**系统提示词 + 105 个工具的 schema 本身就 8~10k token**
        // ⇒ 每轮都触发单轮触顶，多步任务被砍到只剩 1 轮。
        // 判据：单轮上限不得低于 4000（与 MIN_PER_ROUND 一致）。
        listOf(4_096, 8_192, 16_384).forEach { w ->
            val b = TokenBudget.forWindow(w)
            assertTrue(
                "窗口 $w 的单轮上限 ${b.perRoundLimitForTest()} 低于 4000，会被系统提示词本身撑爆",
                b.perRoundLimitForTest() >= 4_000,
            )
        }
    }

    @Test
    fun `总预算取窗口4倍 - 长任务累计新增远超单窗口 - 按1个窗口算会中途掐断`() {
        // 增量口径下累计的是"输出 + 新增输入"，但 20 轮、每轮 1.5k 新增就是 30k，
        // 仍会超过 1 个窗口。若总预算 = 1 个窗口（8k），第 6 轮就 break ——
        // 等于把工具循环关掉；4 倍窗口（32k）应能撑满 20 轮。
        // ⚠️ 判断顺序照主循环：**先记账，再问是否该停**。
        val b = TokenBudget.forWindow(8_000)
        var round = 0
        var stopped = false
        while (round < 20 && !stopped) {
            val charged = b.chargeRound(null, 1_500, 0)
            stopped = b.shouldStop(charged)
            round++
        }
        assertTrue("4 倍窗口（32k）按 1.5k 新增/轮应能撑满 20 轮，实际 $round 轮", round >= 20)
    }

    @Test
    fun `超大窗口 - 总预算封顶 - 不因为窗口大就无限放行`() {
        val b = TokenBudget.forWindow(2_000_000)

        assertTrue("再大的窗口也该有天花板，实际 ${b.totalLimitForTest()}", b.totalLimitForTest() <= 400_000)
    }

    @Test
    fun `极小窗口 - 单轮下限兜底 - 不允许小到一次正常输出都放不下`() {
        val b = TokenBudget.forWindow(500)

        assertTrue("单轮下限应兜住 500 token 的窗口，实际 ${b.perRoundLimitForTest()}",
            b.perRoundLimitForTest() >= 4_000)
    }

    // ── 记账口径（增量） ────────────────────────────────────────

    @Test
    fun `服务端usage - 只计输出加新增输入 - prompt重发不计`() {
        val b = TokenBudget.forWindow(8_000)

        // usage.totalTokens=4000，但 prompt 3000 是每轮原样重发的固定开销 ——
        // 若按全额计，deepseek 131k 下每次调用计 4 万、约 10 次就烧满总预算。
        // 只计 completion(1000) + 本轮新增输入(500) ⇒ 1500
        val charged = b.chargeRound(TokenUsage(promptTokens = 3_000, completionTokens = 1_000), 500, 0)

        assertEquals(1_500, charged)
        assertEquals(1_500, b.total)
        assertTrue("拿到过服务端 usage，数字应当被标记为可信", b.sawServerUsage)
    }

    @Test
    fun `端点不给usage - 用本地估算兜底 - 且不标记为可信`() {
        val b = TokenBudget.forWindow(8_000)

        val charged = b.chargeRound(null, 500, 1_000)

        assertEquals(1_500, charged)
        assertFalse("估算值不能冒充真实用量", b.sawServerUsage)
    }

    @Test
    fun `usage存在时 - 估算输出被忽略 - 只补新增输入`() {
        // ⚠️ 增量口径下最容易被"优化"坏的不变式：若误用 totalTokens（20_000）或
        // 把 estOutput 也加上，累计会翻几倍，复杂任务中途误触顶。
        val b = TokenBudget.forWindow(8_000)

        b.chargeRound(TokenUsage(10_000, 10_000), 5_000, 7_000)   // estOutput 必须被忽略

        // completion(10_000) + estNewInput(5_000)；prompt 10_000 不计
        assertEquals(15_000, b.total)
    }

    @Test
    fun `两者都拿不到 - 记0而不是瞎猜`() {
        val b = TokenBudget.forWindow(8_000)

        assertEquals(0, b.chargeRound(null, 0, 0))
        assertEquals(0, b.total)
    }

    @Test
    fun `peakRound - 记录单轮最高消耗 - 用于定位哪一轮突然烧起来`() {
        val b = TokenBudget.forWindow(64_000)

        b.chargeRound(TokenUsage(1_000, 500), 0, 0)        // 500
        b.chargeRound(TokenUsage(9_000, 2_000), 1_000, 0)  // 2000 + 1000 = 3000
        b.chargeRound(TokenUsage(2_000, 800), 0, 0)        // 800

        assertEquals(3_000, b.peakRound)
    }

    // ── 触顶判定 ────────────────────────────────────────────────

    @Test
    fun `总预算耗尽 - 停`() {
        val b = TokenBudget.forWindow(8_000)   // 总 32000

        var n = 0
        repeat(7) { b.chargeRound(TokenUsage(5_000, 5_000), 0, 0); n++ }   // 每轮计 5000，7 轮 35000
        assertTrue("累计超总预算应停", b.shouldStop(0))
        assertEquals(7, n)
    }

    @Test
    fun `单轮超限 - 立刻停 - 不等总预算耗尽`() {
        val b = TokenBudget.forWindow(64_000)   // 单轮 32000

        val charged = b.chargeRound(null, 40_000, 0)

        assertTrue("单轮新增 40k 已超 32k 上限，应立刻停", b.shouldStop(charged))
        assertFalse("总预算还很空，不该是总预算触顶", b.totalExhausted())
    }

    @Test
    fun `未触顶 - 继续`() {
        val b = TokenBudget.forWindow(64_000)

        val charged = b.chargeRound(null, 1_000, 2_000)

        assertFalse(b.shouldStop(charged))
        assertFalse(b.totalExhausted())
    }

    @Test
    fun `summary - 区分真实用量与估算值 - 便于排查时判断数字可信度`() {
        val real = TokenBudget.forWindow(8_000).apply { chargeRound(TokenUsage(1_000, 500), 0, 0) }
        val est = TokenBudget.forWindow(8_000).apply { chargeRound(null, 500, 1_000) }

        assertTrue("真实口径应标 server=real：${real.summary()}", real.summary().contains("server=real"))
        assertTrue("估算口径应标 server=estimated：${est.summary()}", est.summary().contains("server=estimated"))
    }

    // ═══════════════ 2d：任务级跨段总闸（2026-12-01）═══════════════

    /**
     * 手动值 > 0 直接采用（显式兜底压过一切派生）；0/负数 = 无手动值回落派生。
     */
    @Test
    fun `任务级总闸手动值优先`() {
        assertEquals(123_456L, TokenBudget.taskLevelCap(123_456L, 131_000))
        // 手动 0 → 回落派生
        val derived = TokenBudget.taskLevelCap(0L, 131_000)
        assertEquals(TokenBudget.forWindow(131_000).totalCap * 3L, derived)
        // 负数当无手动值处理（防御）
        assertEquals(derived, TokenBudget.taskLevelCap(-5L, 131_000))
    }

    /** 窗口未知且无手动值 = 不限（同 forWindow 的"不猜数"原则：猜的上限=随机截断） */
    @Test
    fun `任务级总闸窗口未知时不猜数`() {
        assertEquals(0L, TokenBudget.taskLevelCap(0L, 0))
        // 但手动值仍生效（用户显式兜底不依赖窗口）
        assertEquals(50_000L, TokenBudget.taskLevelCap(50_000L, 0))
    }

    /** 派生 = 单次回答 totalCap × 3（一个任务约三次完整回答的工作量） */
    @Test
    fun `任务级总闸派生量级`() {
        // 8k 窗口：单次 32k → 任务 96k
        assertEquals(96_000L, TokenBudget.taskLevelCap(0L, 8_000))
        // 2M 窗口：单次被 MAX_TOTAL 钳到 400k → 任务 1.2M
        assertEquals(1_200_000L, TokenBudget.taskLevelCap(0L, 2_000_000))
    }
}
