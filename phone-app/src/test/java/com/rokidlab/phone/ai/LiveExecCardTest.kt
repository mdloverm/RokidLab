package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [LiveExecCard] 的头条折叠单测（纯 JVM）。
 *
 * 覆盖：TOOL/PLAN/THINKING 三类头条、框架类不抢头条（继续回扫主线）、
 * 最新优先、无进行中步骤返回 null。
 */
class LiveExecCardTest {

    private fun step(
        kind: AgentStep.Kind,
        state: AgentStep.State,
        title: String = "",
        planSteps: List<AgentPlan.PlanStep> = emptyList(),
    ) = AgentStep(
        key = "k-${title.ifEmpty { kind.name }}-${state.name}",
        kind = kind,
        state = state,
        title = title,
        planSteps = planSteps,
    )

    @Test
    fun `running tool is the headline`() {
        val steps = listOf(
            step(AgentStep.Kind.THINKING, AgentStep.State.OK),
            step(AgentStep.Kind.TOOL, AgentStep.State.RUNNING, title = "search_web"),
        )
        assertEquals(
            LiveExecCard.Headline.Tool("search_web", awaitingConfirm = false),
            LiveExecCard.headline(steps),
        )
    }

    @Test
    fun `latest pending step wins`() {
        val steps = listOf(
            step(AgentStep.Kind.TOOL, AgentStep.State.RUNNING, title = "search_web"),
            step(AgentStep.Kind.TOOL, AgentStep.State.RUNNING, title = "fetch_webpage"),
        )
        assertEquals(
            LiveExecCard.Headline.Tool("fetch_webpage", awaitingConfirm = false),
            LiveExecCard.headline(steps),
        )
    }

    @Test
    fun `awaiting confirm is flagged`() {
        val steps = listOf(step(AgentStep.Kind.TOOL, AgentStep.State.AWAITING_CONFIRM, title = "send_sms"))
        assertEquals(
            LiveExecCard.Headline.Tool("send_sms", awaitingConfirm = true),
            LiveExecCard.headline(steps),
        )
    }

    @Test
    fun `thinking headline when no tool pending`() {
        val steps = listOf(step(AgentStep.Kind.THINKING, AgentStep.State.RUNNING))
        assertEquals(LiveExecCard.Headline.Thinking, LiveExecCard.headline(steps))
    }

    @Test
    fun `plan progress counts done steps`() {
        val steps = listOf(
            step(
                AgentStep.Kind.PLAN,
                AgentStep.State.RUNNING,
                planSteps = listOf(
                    AgentPlan.PlanStep(title = "a", status = "done"),
                    AgentPlan.PlanStep(title = "b", status = "done"),
                    AgentPlan.PlanStep(title = "c", status = "in_progress"),
                ),
            ),
        )
        assertEquals(LiveExecCard.Headline.Plan(2, 3), LiveExecCard.headline(steps))
    }

    @Test
    fun `framework kinds do not steal the headline`() {
        // 框架类瞬时动作（FRAMEWORK）即使 RUNNING 也不该当头条 —— 回扫到主线
        val steps = listOf(
            step(AgentStep.Kind.TOOL, AgentStep.State.RUNNING, title = "search_web"),
            step(AgentStep.Kind.FRAMEWORK, AgentStep.State.RUNNING, title = "fw"),
        )
        assertEquals(
            LiveExecCard.Headline.Tool("search_web", awaitingConfirm = false),
            LiveExecCard.headline(steps),
        )
    }

    @Test
    fun `no pending steps returns null`() {
        val steps = listOf(
            step(AgentStep.Kind.THINKING, AgentStep.State.OK),
            step(AgentStep.Kind.TOOL, AgentStep.State.OK, title = "search_web"),
        )
        assertNull(LiveExecCard.headline(steps))
    }

    @Test
    fun `empty list returns null`() {
        assertNull(LiveExecCard.headline(emptyList()))
    }
}
