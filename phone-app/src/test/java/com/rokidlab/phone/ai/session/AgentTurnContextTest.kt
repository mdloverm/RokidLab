package com.rokidlab.phone.ai.session

import com.rokidlab.phone.ai.GroupToolScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [AgentTurnContext] 本轮会话上下文契约（阶段四 4a-2，2026-12-01）。
 *
 * 内核对全局单例（`store.ChatStateHolder`）的「本轮归属」读点收敛于此：
 * UI 泳道的回退解析在 AiConversationService 内（依赖 Android 单例，不可 JVM 测），
 * 这里锁的是上下文本身的契约 —— headless 泳道（4a-3 接入）依赖的两条：
 * ① `combinePrompts` 合并语义与 `ChatStateHolder.combineGroupPrompt` 同源
 *   （同一纯函数，UI 泳道经委托共用）；
 * ② 字段缺省即「无分组配置」语义（scope null / skills 空集 / prompt null）。
 */
class AgentTurnContextTest {

    // ===== combinePrompts（分组在前、会话在后；两段都可能为 null）=====

    @Test
    fun `两段都为 null 时合并结果为 null`() {
        assertNull(AgentTurnContext.combinePrompts(null, null))
    }

    @Test
    fun `只有分组人设时原样返回`() {
        val g = "你是写作助手"
        assertSame(g, AgentTurnContext.combinePrompts(g, null))
        // 会话侧只有空白 ⇒ 视为没设
        assertSame(g, AgentTurnContext.combinePrompts(g, "   "))
    }

    @Test
    fun `只有会话人设时 trim 后返回`() {
        assertEquals("答案只显示结论", AgentTurnContext.combinePrompts(null, "  答案只显示结论  "))
        // 会话侧只有空白 ⇒ null（调用方区分「没设」与「设了但是空的」）
        assertNull(AgentTurnContext.combinePrompts(null, "   "))
    }

    @Test
    fun `两段都有时分组在前会话在后`() {
        assertEquals(
            "分组人设\n\n会话人设",
            AgentTurnContext.combinePrompts("分组人设", "会话人设"),
        )
    }

    // ===== 字段缺省语义（headless 调用方只传 sessionId 时的合法形状）=====

    @Test
    fun `只传 sessionId 时分组配置全部缺省`() {
        val ctx = AgentTurnContext(sessionId = "headless-demo")
        assertEquals("headless-demo", ctx.sessionId)
        assertNull(ctx.groupToolScope)
        assertEquals(emptySet<String>(), ctx.groupDisabledSkills)
        assertNull(ctx.groupPrompt)
    }

    @Test
    fun `注入的分组配置按构造原样携带`() {
        val ctx = AgentTurnContext(
            sessionId = "headless-demo",
            groupToolScope = GroupToolScope(groupId = "g1", disabledTools = setOf("dial")),
            groupDisabledSkills = setOf("search_web"),
            groupPrompt = "分组人设",
        )
        assertEquals("g1", ctx.groupToolScope?.groupId)
        assertEquals(setOf("dial"), ctx.groupToolScope?.disabledTools)
        assertEquals(setOf("search_web"), ctx.groupDisabledSkills)
        assertEquals("分组人设", ctx.groupPrompt)
        // 分组人设能直接进同一合并点
        assertEquals("分组人设\n\n任务指令", AgentTurnContext.combinePrompts(ctx.groupPrompt, "任务指令"))
    }
}
