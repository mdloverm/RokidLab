package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.approval.ApprovalGate
import com.rokidlab.phone.ai.approval.PseudoTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlanMode]（计划模式只读期，v12）判定纯函数单测。
 *
 * 锁住的不变式：
 *  1. 唯一判据是「风险档 == READ_ONLY」—— 与审批闸门 [ApprovalGate.riskOf] 全量等价，
 *     装配侧（看不见）与执行侧（调不动）不可能判出两套结论；
 *  2. 伪工具按 [PseudoTools] 优先：只读伪工具（update_plan / ask_user / load_skill …）放行，
 *     写伪工具（manage_memory / install_skill / delete_skill / run_code）拒绝；
 *  3. 未知名字 fail-closed：风险表兜底 EXTERNAL_SIDE_EFFECT ⇒ 不允许；
 *  4. 提示词段非空且点明 update_plan 与「用户批准」两个关键动作。
 */
class PlanModeTest {

    @Test
    fun `只读真实工具在计划模式放行_写操作拒绝`() {
        listOf("get_current_time", "search_web", "read_text_file").forEach {
            assertTrue("只读工具 $it 应放行", PlanMode.allows(it))
        }
        listOf("save_code_file", "run_shell", "call_phone", "manage_timer").forEach {
            assertFalse("副作用工具 $it 应拒绝", PlanMode.allows(it))
        }
    }

    @Test
    fun `伪工具按只读档区分_只读伪工具放行_写伪工具拒绝`() {
        listOf("update_plan", "load_skill", "load_skill_section", "list_skills").forEach {
            assertTrue("只读伪工具 $it 应放行", PlanMode.allows(it))
        }
        listOf("manage_memory", "install_skill", "delete_skill", "run_code").forEach {
            assertFalse("写伪工具 $it 应拒绝（装配与执行两侧都不该看到它）", PlanMode.allows(it))
        }
    }

    /**
     * 2026-12-17 真机反馈例外：ask_user 风险档是只读，但计划模式明确排除 ——
     * 只读期弹全屏问题卡打断用户（「都没批准执行，为啥还一直问我」）。
     * 假设写进计划里，提问权留给用户审计划那一步。
     */
    @Test
    fun `ask_user 虽是只读档但计划模式排除`() {
        assertEquals(ToolRisk.READ_ONLY, PlanMode.riskOf("ask_user"))
        assertFalse("ask_user 应被计划模式排除", PlanMode.allows("ask_user"))
    }

    @Test
    fun `未知名字 fail-closed_不允许`() {
        assertFalse(PlanMode.allows("totally_made_up_tool_xyz"))
    }

    @Test
    fun `判据与审批闸门全量等价_装配与执行同一张风险表`() {
        val names = ToolRegistry.allToolNames() + PseudoTools.knownToolNames()
        names.forEach { n ->
            assertEquals("riskOf 分叉: $n", ApprovalGate.riskOf(n), PlanMode.riskOf(n))
            // ask_user 是计划模式的显式例外（只读档但排除），其余工具 allows 与 isReadOnly 等价
            if (n == "ask_user") {
                assertFalse("ask_user 是计划模式例外", PlanMode.allows(n))
            } else {
                assertEquals("allows 分叉: $n", ApprovalGate.isReadOnly(n), PlanMode.allows(n))
            }
        }
    }

    @Test
    fun `计划模式提示段非空且点名关键动作`() {
        val s = PlanMode.SYSTEM_SECTION
        assertTrue(s.isNotBlank())
        assertTrue("要告诉模型用 update_plan 出计划", s.contains("update_plan"))
        assertTrue("要告诉模型等用户批准", s.contains("批准"))
        assertTrue("要说明被拒不是工具坏了", s.contains("不要"))
        // 2026-12-17：计划模式禁用 ask_user，提示段要明确「不要提问」
        assertTrue("要禁止计划模式里提问", s.contains("不要调用 ask_user"))
        assertFalse("不得再引导模型用 ask_user", s.contains("时用 ask_user"))
    }
}
