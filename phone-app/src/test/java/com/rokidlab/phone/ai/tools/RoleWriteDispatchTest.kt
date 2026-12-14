package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.approval.PageScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色写派活工具（`dispatch_write_role_task`，多角色二期）的接线与安全契约。
 *
 * 这个工具最危险的失败方式不是报错，而是 **把写能力错塞进只读工具**
 * （`dispatch_role_task`）——那会让它撒谎 READ_ONLY、进并行泳道、失败重试 3 次，
 * 于是"设三个提醒"变成"设九个"。所以它必须是独立工具，并逐条锁住：
 *  - 登记为 LOCAL_SIDE_EFFECT（不是 READ_ONLY，也不是 EXTERNAL）；
 *  - sideEffect=true ⇒ 进 SIDE_EFFECT_TOOLS ⇒ 主循环走串行泳道、maxAttempts=1；
 *  - 绝不进无人值守名单（看不见的写循环不能没人打断）；
 *  - 不对 AIUI 页面开放（一次 callTool → 多次写动作且无法取消）。
 *
 * 与 [SubagentToolTest] 对 `execute_subtask` 的护栏同构 —— 因为角色写派活就是
 * "带角色身份的 execute_subtask"，边界必须是同一张。
 */
class RoleWriteDispatchTest {

    private val name = RoleDispatch.WRITE_TOOL_NAME

    @Test
    fun `角色写派活是独立工具名_与只读派活不同`() {
        assertFalse(
            "写派活必须是独立工具：把它并进只读的 dispatch_role_task 会撒谎风险档、进并行泳道、重试写动作",
            name == RoleDispatch.TOOL_NAME,
        )
    }

    @Test
    fun `已注册且登记为本机副作用档`() {
        val meta = ToolRegistry.toolList.firstOrNull { it.name == name }
        assertNotNull("$name 没在 provider 的 tools() 里声明 —— 模型永远调不到，且不会报错", meta)
        assertFalse("角色派活是正常能力，不该藏起来", meta!!.hidden)
        assertEquals(ToolRegistry.DOMAIN_RESEARCH, meta.group)
        assertEquals(
            "角色写派活能执行本机副作用工具，按 LOCAL_SIDE_EFFECT 登记；" +
                "登记成 READ_ONLY 会骗过装配层风险过滤并进并行泳道",
            ToolRisk.LOCAL_SIDE_EFFECT, ToolRegistry.riskOfOrNull(name),
        )
    }

    @Test
    fun `进副作用集合但不进只读与无人值守名单`() {
        assertTrue(
            "必须进 SIDE_EFFECT_TOOLS：主循环据此判串行泳道 + 失败不重试（否则重复写）",
            name in ToolRegistry.SIDE_EFFECT_TOOLS,
        )
        assertFalse(
            "绝不能进只读名单（会连带进无人值守名单，变成无人监管的本机写入）",
            name in ToolRegistry.readOnlyToolNames(),
        )
        assertFalse(
            "无人值守任务不能派角色写活（没人能打断看不见的写状态循环）",
            name in ToolRegistry.unattendedToolNames(),
        )
    }

    @Test
    fun `不对 AIUI 页面开放`() {
        val known = PageScope.pageVisibleTools()
        val reason = PageScope.rejectReason(name, known, PageScope::domainOf)
        assertNotNull("页面不该能派角色写活：一次 callTool 会触发多次写状态动作且无法取消", reason)
        assertTrue("拒绝理由要指明是页面准入限制：$reason", reason!!.contains("not allowed in AIUI pages"))
    }

    @Test
    fun `schema 声明 role 与 task 必填与轮次上限`() {
        val meta = ToolRegistry.toolList.first { it.name == name }
        val params = ToolRegistry.buildSchema(meta)
            .getJSONObject("function").getJSONObject("parameters")
        val props = params.getJSONObject("properties")
        val required = params.getJSONArray("required")
        val req = (0 until required.length()).map { required.getString(it) }

        assertNotNull("没有 role，不知道派给谁", props.optJSONObject("role"))
        assertNotNull("没有 task，角色不知道要做什么", props.optJSONObject("task"))
        assertTrue("role 必填", "role" in req)
        assertTrue("task 必填", "task" in req)
        val rounds = props.optJSONObject("rounds")
        assertNotNull("没有 rounds 就限制不住开销", rounds)
        assertEquals("轮次上限要写在 schema 里（与 execute_subtask 一致的 8）", 8, rounds!!.getInt("maximum"))
    }
}
