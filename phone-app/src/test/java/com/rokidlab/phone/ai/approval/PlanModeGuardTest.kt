package com.rokidlab.phone.ai.approval

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlanModeGuard]（计划模式只读期闸门，v12）单测。
 *
 * 这是计划模式在**执行侧**的落点：装配侧摘掉写工具只省 schema，模型仍可能从历史里
 * 复述出写工具名硬调 —— 执行侧不判，计划模式就只是提示词级约定。
 *
 * 锁住四类不变式：
 *  1. planMode 且非 READ_ONLY ⇒ 单调拒绝，origin = [DecisionOrigin.PLAN_MODE]；
 *  2. planMode 且 READ_ONLY ⇒ 不表态（只读调研与 update_plan 照常）；
 *  2b. **ask_user 例外**（2026-12-17 真机反馈）：只读档但计划模式排除 ——
 *      只读期弹全屏问题卡打断用户，假设应写进计划里；
 *  3. planMode=false ⇒ 不表态（默认关闭，不影响任何既有路径）；
 *  4. 来源只覆盖对话（不接手势规则 / 插件 / AIUI 页面），且排在限流之前 ——
 *     被计划模式拒掉的调用不烧配额、不该弹确认。
 */
class PlanModeGuardTest {

    private fun ctx(name: String, planMode: Boolean = true): ToolCallContext = ToolCallContext(
        source = ToolSource.CONVERSATION,
        name = name,
        args = JSONObject(),
        enabled = true,
        planMode = planMode,
    )

    private class Probe(
        override val id: String,
        private val fixed: ToolDecision?,
    ) : ToolGuard {
        var calls = 0
        override fun evaluate(ctx: ToolCallContext): ToolDecision? {
            calls++
            return fixed
        }
    }

    @Test
    fun `计划模式下写工具单调拒绝且 origin 是 PLAN_MODE`() {
        listOf("run_shell", "save_code_file", "call_phone").forEach { name ->
            val r = PlanModeGuard().evaluate(ctx(name))
            assertTrue("$name 必须被拒", r is ToolDecision.Deny)
            assertEquals(DecisionOrigin.PLAN_MODE, (r as ToolDecision.Deny).origin)
            assertTrue("文案要说明是计划模式", r.reason.contains("计划模式"))
        }
    }

    @Test
    fun `计划模式下只读工具不表态`() {
        listOf("get_current_time", "search_web", "read_text_file", "research_subtask").forEach { name ->
            assertNull("$name 是只读档，应放行", PlanModeGuard().evaluate(ctx(name)))
        }
    }

    /** ask_user 是只读档，但计划模式排除（2026-12-17：只读期不弹全屏问题卡） */
    @Test
    fun `计划模式下 ask_user 被拒`() {
        val r = PlanModeGuard().evaluate(ctx("ask_user"))
        assertTrue("ask_user 必须被拒", r is ToolDecision.Deny)
        assertEquals(DecisionOrigin.PLAN_MODE, (r as ToolDecision.Deny).origin)
        assertTrue("文案要说明是计划模式", r.reason.contains("计划模式"))
    }

    @Test
    fun `未知名字按最保守档拒绝_fail-closed`() {
        val r = PlanModeGuard().evaluate(ctx("totally_made_up_tool_xyz"))
        assertTrue(r is ToolDecision.Deny)
        assertEquals(DecisionOrigin.PLAN_MODE, (r as ToolDecision.Deny).origin)
    }

    @Test
    fun `planMode 为 false 时完全不表态`() {
        assertNull(PlanModeGuard().evaluate(ctx("run_shell", planMode = false)))
    }

    @Test
    fun `只对对话来源生效`() {
        assertEquals(setOf(ToolSource.CONVERSATION), PlanModeGuard().sources)
    }

    @Test
    fun `default 中计划模式闸门排在分组之后_限流与无人值守之前`() {
        val ids = ToolGuards.default().map { it.id }
        val groupScope = ids.indexOf("group-scope")
        val planMode = ids.indexOf("plan-mode")
        val unattended = ids.indexOf("unattended-scope")
        val rateLimit = ids.indexOf("rate-limit")
        assertTrue("计划模式闸门必须注册进 default", planMode >= 0)
        assertTrue("计划模式在分组之后（更临时的判定在里层）", planMode > groupScope)
        assertTrue("计划模式在无人值守之前", planMode < unattended)
        assertTrue(
            "被计划模式拒掉的调用不该烧限流配额/弹确认",
            planMode < rateLimit,
        )
    }

    @Test
    fun `经 compose 合成时计划模式拒绝短路后续判定`() {
        val ask = Probe("ask", ToolDecision.Ask(DecisionOrigin.RISK_CONFIRMATION, "确认？"))
        val r = ApprovalGate.compose(ctx("run_shell"), listOf(PlanModeGuard(), ask))
        assertTrue("计划模式拒绝必须短路，不该弹确认", r is ToolDecision.Deny)
        assertEquals(DecisionOrigin.PLAN_MODE, (r as ToolDecision.Deny).origin)
        assertEquals("短路后后续 guard 不得被求值", 0, ask.calls)
    }

    @Test
    fun `与全局开关分层_全局关着时先由开关闸门拒绝`() {
        val r = ApprovalGate.compose(
            ctx("run_shell").copy(enabled = false),
            listOf(ToolEnabledGuard(), PlanModeGuard()),
        )
        assertTrue(r is ToolDecision.Deny)
        assertEquals(
            "全局关闭优先于计划模式（长期配置的关比临时模式更根本）",
            DecisionOrigin.TOOL_DISABLED,
            (r as ToolDecision.Deny).origin,
        )
    }
}
