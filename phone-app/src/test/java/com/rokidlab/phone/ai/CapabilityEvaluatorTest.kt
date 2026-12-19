package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.session.TurnEndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 度量底座契约测试（2026-12-18）。
 *
 * 质量分是"自动进化敢不敢合入"的唯一判据——松一点会奖励坏改动，
 * 紧一点则永远晋级不了。全部锁在纯函数上（无 Context / 无网络）。
 */
class CapabilityEvaluatorTest {

    private fun sample(
        reason: TurnEndReason = TurnEndReason.COMPLETED,
        failed: Boolean = false,
        regenerated: Boolean = false,
        usageSeen: Boolean = false,
        calls: Int = 1,
    ) = CapabilityEvaluator.Sample(
        reason = reason,
        hadFailedTool = failed,
        userRegenerated = regenerated,
        usageSeen = usageSeen,
        modelCalls = calls,
    )

    // ── 质量分：终态分桶 ─────────────────────────────

    @Test
    fun `干净完成得满分`() {
        val s = CapabilityEvaluator.score(sample())
        assertEquals(100, s.value)
        assertTrue(s.reasons.contains("正常完成"))
    }

    @Test
    fun `失败与中断明显扣分且失败更重`() {
        val failed = CapabilityEvaluator.score(sample(reason = TurnEndReason.FAILED)).value
        val interrupted = CapabilityEvaluator.score(sample(reason = TurnEndReason.INTERRUPTED)).value
        assertTrue(failed < interrupted)
        assertTrue(interrupted < 100)
    }

    @Test
    fun `预算触顶与输出截断各自扣分但轻于真失败`() {
        val budget = CapabilityEvaluator.score(sample(reason = TurnEndReason.BUDGET_TOKEN)).value
        val truncated = CapabilityEvaluator.score(sample(reason = TurnEndReason.MAX_TOKENS)).value
        val failed = CapabilityEvaluator.score(sample(reason = TurnEndReason.FAILED)).value
        assertTrue(budget < 100)
        assertTrue(truncated < 100)
        assertTrue(budget > failed)
        assertTrue(truncated > failed)
    }

    // ── 质量分：负反馈与打转 ─────────────────────────

    @Test
    fun `用户重生成是最强负反馈`() {
        val clean = CapabilityEvaluator.score(sample()).value
        val regen = CapabilityEvaluator.score(sample(regenerated = true)).value
        val toolFail = CapabilityEvaluator.score(sample(failed = true)).value
        assertTrue(regen < toolFail)
        assertTrue(regen < clean)
        assertTrue(CapabilityEvaluator.score(sample(regenerated = true)).reasons.contains("用户重生成"))
    }

    @Test
    fun `多轮打转按次数扣分`() {
        val few = CapabilityEvaluator.score(sample(calls = 2)).value
        val many = CapabilityEvaluator.score(sample(calls = 8)).value
        assertEquals(100, few)
        assertTrue(many < few)
    }

    @Test
    fun `分数恒在0到100之间`() {
        val worst = CapabilityEvaluator.score(
            sample(reason = TurnEndReason.FAILED, failed = true, regenerated = true, calls = 20)
        ).value
        assertTrue(worst >= 0)
        assertTrue(worst <= 100)
    }

    // ── 晋级门禁：对照而非绝对阈值 ────────────────────

    @Test
    fun `样本不足不晋级`() {
        val v = CapabilityEvaluator.promotionVerdict(
            candidate = listOf(90, 91, 92),
            baseline = listOf(80, 81, 82),
            minSamples = 5,
        )
        assertFalse(v.promote)
        assertTrue(v.reason.contains("样本不足"))
    }

    @Test
    fun `样本数不一致直接否决`() {
        val v = CapabilityEvaluator.promotionVerdict(
            candidate = listOf(90, 91, 92, 93, 94),
            baseline = listOf(80, 81),
        )
        assertFalse(v.promote)
    }

    @Test
    fun `显著提升且无倒退才晋级`() {
        val v = CapabilityEvaluator.promotionVerdict(
            candidate = listOf(90, 92, 93, 91, 94),
            baseline = listOf(80, 82, 83, 81, 84),
            minSamples = 5,
            minDelta = 3,
        )
        assertTrue(v.promote)
        assertTrue(v.delta >= 3)
    }

    @Test
    fun `提升不足不晋级`() {
        val v = CapabilityEvaluator.promotionVerdict(
            candidate = listOf(82, 83, 84, 81, 83),
            baseline = listOf(80, 81, 82, 80, 81),
            minSamples = 5,
            minDelta = 3,
        )
        assertFalse(v.promote)
        assertTrue(v.reason.contains("提升不足"))
    }

    @Test
    fun `平均分变好但倒退过多仍否决`() {
        // 均分 +4（cand avg 84 vs base avg 80），但有 3 个样本倒退 ⇒ 平均变好掩盖了部分场景崩掉
        val v = CapabilityEvaluator.promotionVerdict(
            candidate = listOf(100, 74, 74, 74, 100),
            baseline = listOf(80, 82, 82, 82, 80),
            minSamples = 5,
            minDelta = 3,
            maxRegressions = 1,
        )
        assertFalse(v.promote)
        assertTrue(v.reason.contains("倒退"))
    }

    // ── 签名安全化 ───────────────────────────────────

    @Test
    fun `签名安全化稳定且保留箭头顺序`() {
        assertEquals(
            "search_web→send_ai_text",
            CapabilityEvaluator.sanitizeSig("search_web→send_ai_text"),
        )
        assertEquals("a_b", CapabilityEvaluator.sanitizeSig("a b"))
    }
}
