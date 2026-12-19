package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.CapabilityAutoTrigger.Trace
import com.rokidlab.phone.ai.session.TurnEndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 进化二期契约测试：自动触发判据 + 低价值淘汰判据。
 *
 * 这两处是"静默退化"高危：判据松一点就会往库里攒垃圾能力，紧一点就永远炼不出东西。
 * 全部锁在纯函数上（不依赖 Context / 网络），跑得快、结果确定。
 */
class CapabilityEvolutionPhase2Test {

    private fun trace(vararg names: String) = Trace(names.toList(), List(names.size) { "" })

    // ── 自动触发：成功判据 ────────────────────────────

    @Test
    fun `只有 COMPLETED 且非本地档且无失败且工具数达标才炼`() {
        val good = trace("search_web", "send_ai_text")
        assertTrue(CapabilityAutoTrigger.shouldForge(TurnEndReason.COMPLETED, false, false, good))
        assertFalse(CapabilityAutoTrigger.shouldForge(TurnEndReason.FAILED, false, false, good))
        assertFalse(CapabilityAutoTrigger.shouldForge(TurnEndReason.INTERRUPTED, false, false, good))
        assertFalse(CapabilityAutoTrigger.shouldForge(TurnEndReason.BUDGET_EXHAUSTED, false, false, good))
        assertFalse(CapabilityAutoTrigger.shouldForge(TurnEndReason.COMPLETED, true, false, good))
        assertFalse(CapabilityAutoTrigger.shouldForge(TurnEndReason.COMPLETED, false, true, good))
    }

    @Test
    fun `工具数太少或太多都不炼`() {
        assertTrue(CapabilityAutoTrigger.shouldForge(
            TurnEndReason.COMPLETED, false, false, trace("a_tool", "b_tool"),
        ))
        assertFalse(CapabilityAutoTrigger.shouldForge(
            TurnEndReason.COMPLETED, false, false, trace("a_tool"),
        ))
        assertFalse(CapabilityAutoTrigger.shouldForge(
            TurnEndReason.COMPLETED, false, false,
            trace("t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8", "t9"),
        ))
    }

    @Test
    fun `只有控制类工具凑数不算做法`() {
        assertFalse(CapabilityAutoTrigger.shouldForge(
            TurnEndReason.COMPLETED, false, false, trace("ask_user", "update_plan"),
        ))
    }

    // ── 自动触发：签名与骨架 ──────────────────────────

    @Test
    fun `签名保序去重且剔除控制类工具`() {
        assertEquals(
            "search_web→send_ai_text",
            CapabilityAutoTrigger.signatureOf(listOf("ask_user", "search_web", "search_web", "send_ai_text")),
        )
        // 保序：顺序不同 = 不同做法，签名必须不同（先发再查 ≠ 先查再发）
        assertEquals("send_ai_text→search_web", CapabilityAutoTrigger.signatureOf(listOf("send_ai_text", "search_web")))
    }

    @Test
    fun `骨架只含工具名与参数key不含参数值`() {
        val t = Trace(
            listOf("http_request", "send_ai_text"),
            listOf("url,method", "content"),
        )
        val sk = CapabilityAutoTrigger.buildSkeleton(t)
        assertTrue(sk.contains("http_request(url,method)"))
        assertTrue(sk.contains("send_ai_text(content)"))
        assertFalse(sk.contains("https://"))
        assertTrue(sk.contains("成功"))
    }

    @Test
    fun `阈值判定在第N次才达标`() {
        assertFalse(CapabilityAutoTrigger.countReached(0))
        assertFalse(CapabilityAutoTrigger.countReached(CapabilityAutoTrigger.SUCCESS_THRESHOLD - 1))
        assertTrue(CapabilityAutoTrigger.countReached(CapabilityAutoTrigger.SUCCESS_THRESHOLD))
    }

    // ── 低价值淘汰：判据 ──────────────────────────────

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `高频工具永不淘汰即便很久没用`() {
        val now = 1_000_000L * day
        assertFalse(CapabilityPruner.shouldPrune(CapabilityPruner.MIN_HITS, 0L, 0L, now))
    }

    @Test
    fun `低频且长期未用才淘汰`() {
        val now = 1_000L * day
        val stale = now - (CapabilityPruner.STALE_DAYS + 1) * day
        assertTrue(CapabilityPruner.shouldPrune(0, stale, stale, now))
        assertTrue(CapabilityPruner.shouldPrune(CapabilityPruner.MIN_HITS - 1, stale, stale, now))
        assertFalse(CapabilityPruner.shouldPrune(CapabilityPruner.MIN_HITS - 1, now - day, now - day, now))
    }

    @Test
    fun `老数据无lastUse时按创建时间兜底`() {
        val now = 1_000L * day
        val old = now - (CapabilityPruner.STALE_DAYS + 1) * day
        assertTrue(CapabilityPruner.shouldPrune(0, 0L, old, now))
    }
}
