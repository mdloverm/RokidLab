package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.session.PtcDispatchStart
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 失败步骤单步重试的纯逻辑回归（[FailedStepRetry]）。
 *
 * 值得锁的三条：
 * 1. **幂等边界**：只有 READ_ONLY 失败步骤可重试 —— 副作用工具重放会造成重复拨号/推送；
 * 2. **callId 反解**：PTC 内层 callId 自带冒号，只能按第一个冒号切，否则反查永远落空；
 * 3. **回填步骤不覆盖原行**：key 加 `retry:` 前缀，原失败行保留。
 */
class FailedStepRetryTest {

    // ── 风险判据 ──

    @Test
    fun `只读工具失败步骤可重试`() {
        val step = AgentStep.tool("call_1", "get_weather", AgentStep.State.FAILED, result = "timeout")
        assertTrue(FailedStepRetry.isRetryable(step, riskOf = { ToolRisk.READ_ONLY }))
    }

    @Test
    fun `副作用工具失败步骤不可重试`() {
        val step = AgentStep.tool("call_1", "call_phone", AgentStep.State.FAILED, result = "err")
        assertFalse(FailedStepRetry.isRetryable(step, riskOf = { ToolRisk.EXTERNAL_SIDE_EFFECT }))
        assertFalse(FailedStepRetry.isRetryable(step, riskOf = { ToolRisk.LOCAL_SIDE_EFFECT }))
    }

    @Test
    fun `非失败态或非工具步骤不可重试`() {
        val ok = AgentStep.tool("c", "get_weather", AgentStep.State.OK)
        val running = AgentStep.tool("c", "get_weather", AgentStep.State.RUNNING)
        val framework = AgentStep.framework("fw:1", "retry", AgentStep.State.FAILED)
        val readOnly = { _: String -> ToolRisk.READ_ONLY }
        assertFalse(FailedStepRetry.isRetryable(ok, readOnly))
        assertFalse(FailedStepRetry.isRetryable(running, readOnly))
        assertFalse(FailedStepRetry.isRetryable(framework, readOnly))
    }

    @Test
    fun `空工具名不可重试`() {
        val step = AgentStep.tool("c", "", AgentStep.State.FAILED)
        assertFalse(FailedStepRetry.isRetryable(step, riskOf = { ToolRisk.READ_ONLY }))
    }

    // ── callId 反解 ──

    @Test
    fun `普通工具键反解 callId`() {
        assertEquals("call_abc", FailedStepRetry.callIdOf("tool:call_abc"))
    }

    @Test
    fun `PTC 内层键按第一个冒号切出内层 callId`() {
        // 内层 callId 自身形如 call_x:ptc:1，不能按最后一个冒号切
        assertEquals("call_x:ptc:1", FailedStepRetry.callIdOf("ptc:call_outer:call_x:ptc:1"))
    }

    @Test
    fun `无法识别的键返回 null`() {
        assertNull(FailedStepRetry.callIdOf("fw:auth_1"))
        assertNull(FailedStepRetry.callIdOf("tool:"))
        assertNull(FailedStepRetry.callIdOf("ptc:call_outer"))
    }

    // ── 事件流反查 ──

    private fun records(vararg events: com.rokidlab.phone.ai.session.SessionEvent): List<SessionRecord> =
        events.mapIndexed { i, e -> SessionRecord(i.toLong(), i.toLong(), e) }

    @Test
    fun `按 callId 反查普通工具调用的原始参数`() {
        val recs = records(
            ToolCall(1, null, "call_a", "get_weather", """{"city":"北京"}"""),
            ToolCall(2, null, "call_b", "fetch_webpage", """{"url":"https://x"}"""),
        )
        val inv = FailedStepRetry.findInvocation(recs, "call_b")
        assertEquals("fetch_webpage", inv?.name)
        assertEquals("""{"url":"https://x"}""", inv?.args)
    }

    @Test
    fun `按 callId 反查 PTC 内层调用`() {
        val recs = records(
            PtcDispatchStart(1, null, "call_outer", "call_x:ptc:1", "search_web", """{"q":"天气"}"""),
        )
        val inv = FailedStepRetry.findInvocation(recs, "call_x:ptc:1")
        assertEquals("search_web", inv?.name)
        assertEquals("""{"q":"天气"}""", inv?.args)
    }

    @Test
    fun `同 callId 多次取最后一次并跳过无关事件`() {
        val recs = records(
            ToolCall(1, null, "call_a", "get_weather", """{"city":"旧"}"""),
            PtcDispatchStart(2, null, "o", "other:ptc:1", "search_web", "{}"),
            ToolCall(3, null, "call_a", "get_weather", """{"city":"新"}"""),
        )
        assertEquals("""{"city":"新"}""", FailedStepRetry.findInvocation(recs, "call_a")?.args)
    }

    @Test
    fun `找不到或空 callId 返回 null`() {
        val recs = records(ToolCall(1, null, "call_a", "get_weather", "{}"))
        assertNull(FailedStepRetry.findInvocation(recs, "call_missing"))
        assertNull(FailedStepRetry.findInvocation(recs, ""))
    }

    // ── 回填步骤构造 ──

    @Test
    fun `回填步骤用 retry 前缀不覆盖原行且标注手动重试`() {
        val original = AgentStep.tool(
            "call_a", "get_weather", AgentStep.State.FAILED,
            argsRaw = """{"city":"北京"}""", result = "timeout",
        )
        val out = FailedStepRetry.buildRetryStep(
            original = original,
            invocation = FailedStepRetry.Invocation("get_weather", """{"city":"北京"}"""),
            result = "晴 25℃",
            ok = true,
            durationMs = 1200L,
            retryLabel = "手动重试",
        )
        assertTrue(out.key.startsWith("retry:"))
        assertEquals("get_weather", out.title)
        assertEquals(AgentStep.State.OK, out.state)
        assertTrue(out.detail.startsWith("手动重试"))
        assertEquals(1200L, out.durationMs)
    }
}
