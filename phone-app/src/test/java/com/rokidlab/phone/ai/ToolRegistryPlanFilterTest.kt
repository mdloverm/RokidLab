package com.rokidlab.phone.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 装配侧计划模式过滤（[ToolRegistry.visibleInAssembly] 的 `planMode` 参数）单测（v12）。
 *
 * 与分组收窄同一族不变式：**计划模式只可能收窄，永远不放宽** —— 第 5 个条件是
 * `(!planMode || PlanMode.allows(name))`，与其余四条是「与」关系；
 * planMode=false 时行为与改造前逐字一致（默认参数，不破坏既有调用）。
 */
class ToolRegistryPlanFilterTest {

    private fun meta(
        name: String,
        group: String,
        pageOnly: Boolean = false,
    ) = ToolRegistry.ToolMeta(
        name = name,
        group = group,
        displayNameRes = 0,
        descriptionRes = 0,
        pageOnly = pageOnly,
    )

    private val enabled = mapOf(
        "get_current_time" to true,
        "search_web" to true,
        "save_code_file" to true,
        "run_shell" to true,
        "call_phone" to true,
    )

    @Test
    fun `计划模式下只读真实工具照常可见`() {
        assertTrue(
            ToolRegistry.visibleInAssembly(
                meta("get_current_time", ToolRegistry.DOMAIN_INFO),
                enabled,
                setOf(ToolRegistry.DOMAIN_INFO),
                null,
                planMode = true,
            )
        )
    }

    @Test
    fun `计划模式下副作用工具被装配侧摘掉`() {
        assertFalse(
            ToolRegistry.visibleInAssembly(
                meta("save_code_file", ToolRegistry.DOMAIN_FILES),
                enabled,
                setOf(ToolRegistry.DOMAIN_FILES),
                null,
                planMode = true,
            )
        )
        assertFalse(
            ToolRegistry.visibleInAssembly(
                meta("run_shell", ToolRegistry.DOMAIN_SHELL),
                enabled,
                setOf(ToolRegistry.DOMAIN_SHELL),
                null,
                planMode = true,
            )
        )
    }

    @Test
    fun `planMode 缺省或 false 时行为不变`() {
        val m = meta("save_code_file", ToolRegistry.DOMAIN_FILES)
        val domains = setOf(ToolRegistry.DOMAIN_FILES)
        assertTrue(ToolRegistry.visibleInAssembly(m, enabled, domains, null))
        assertTrue(ToolRegistry.visibleInAssembly(m, enabled, domains, null, planMode = false))
    }

    @Test
    fun `默认参数加在最后_旧调用按位传 null 不受影响`() {
        // 与 ToolRegistryGroupFilterTest 的调用形态逐字一致：四参调用仍然编译且结果不变
        assertTrue(
            ToolRegistry.visibleInAssembly(
                meta("search_web", ToolRegistry.DOMAIN_INFO),
                enabled,
                setOf(ToolRegistry.DOMAIN_INFO),
                GroupToolScope("g1", setOf("call_phone")),
            )
        )
    }

    @Test
    fun `计划模式只收窄不放宽_全量工具逐条验证`() {
        val domains = ToolRegistry.DOMAIN_ALL
        val allOn = ToolRegistry.toolList.associate { it.name to true }
        ToolRegistry.toolList.forEach { m ->
            val withPlan = ToolRegistry.visibleInAssembly(m, allOn, domains, null, planMode = true)
            val withoutPlan = ToolRegistry.visibleInAssembly(m, allOn, domains, null, planMode = false)
            if (withPlan) {
                assertTrue("计划模式不得把原本不可见的 ${m.name} 打开", withoutPlan)
            }
            if (withPlan) {
                assertTrue(
                    "计划模式下可见的 ${m.name} 必须是 READ_ONLY 档",
                    PlanMode.riskOf(m.name) == ToolRisk.READ_ONLY,
                )
            }
        }
    }
}
