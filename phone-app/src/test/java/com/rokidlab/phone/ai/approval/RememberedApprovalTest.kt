package com.rokidlab.phone.ai.approval

import com.rokidlab.phone.ai.tools.ShellToolProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject

/**
 * [ApprovedToolMemory] 与 [RememberedApprovalGuard] 的单测（纯 JVM）。
 *
 * 记忆：存取幂等 + run_shell 不可记忆；guard：五道收窄条件逐条正反验证
 * （在场/无人值守/fail-closed/run_shell/未记忆），最后锁"显式 Allow 终止链"的语义。
 */
class RememberedApprovalTest {

    @Before
    fun reset() = ApprovedToolMemory.resetForTest()

    @After
    fun clean() = ApprovedToolMemory.resetForTest()

    // ── ApprovedToolMemory：存取与粒度 ──

    @Test
    fun `add and contains roundtrip`() {
        assertFalse(ApprovedToolMemory.contains("install_packages"))
        ApprovedToolMemory.add("install_packages")
        assertTrue(ApprovedToolMemory.contains("install_packages"))
        // 幂等
        ApprovedToolMemory.add("install_packages")
        assertTrue(ApprovedToolMemory.contains("install_packages"))
    }

    @Test
    fun `run_shell can never be remembered`() {
        assertFalse(ApprovedToolMemory.canRemember(ShellToolProvider.TOOL_RUN))
        // 即使被误写入（防御性兜底路径），guard 也不该为它放行
        ApprovedToolMemory.add(ShellToolProvider.TOOL_RUN)
        val guard = RememberedApprovalGuard()
        val ctx = ToolCallContext(
            source = ToolSource.CONVERSATION,
            name = ShellToolProvider.TOOL_RUN,
            args = JSONObject().put("command", "rm -rf /mnt/lab/whatever"),
        )
        assertNull(guard.evaluate(ctx))
    }

    // ── RememberedApprovalGuard：收窄条件 ──

    private fun ctx(
        name: String = "install_packages",
        source: ToolSource = ToolSource.CONVERSATION,
        unattended: Boolean = false,
    ) = ToolCallContext(source = source, name = name, args = JSONObject(), unattended = unattended)

    @Test
    fun `remembered tool on conversation path allows`() {
        ApprovedToolMemory.add("install_packages")
        assertEquals(ToolDecision.Allow, RememberedApprovalGuard().evaluate(ctx()))
    }

    @Test
    fun `unremembered tool does not speak`() {
        assertNull(RememberedApprovalGuard().evaluate(ctx()))
    }

    @Test
    fun `unattended turns are not covered by memory`() {
        ApprovedToolMemory.add("install_packages")
        assertNull(RememberedApprovalGuard().evaluate(ctx(unattended = true)))
    }

    @Test
    fun `fail-closed tools are not covered by memory`() {
        // send_sms 声明 BLOCK（问不到即拒）—— 记忆不代答（即使被误记也不放行）
        ApprovedToolMemory.add("send_sms")
        assertNull(RememberedApprovalGuard().evaluate(ctx(name = "send_sms")))
    }

    @Test
    fun `guard only speaks for conversation source`() {
        assertEquals(setOf(ToolSource.CONVERSATION), RememberedApprovalGuard().sources)
    }

    // ── ApprovedToolMemory：可查可撤销（2026-12-17 收口） ──

    @Test
    fun `list exposes all remembered tools in insertion order`() {
        ApprovedToolMemory.add("install_packages")
        ApprovedToolMemory.add("send_sms")
        assertEquals(listOf("install_packages", "send_sms"), ApprovedToolMemory.list())
    }

    @Test
    fun `remove revokes a single tool and guard stops allowing it`() {
        ApprovedToolMemory.add("install_packages")
        assertTrue(ApprovedToolMemory.remove("install_packages"))
        assertFalse(ApprovedToolMemory.contains("install_packages"))
        // 撤销后 guard 不再放行（回落到"不插嘴"，交给后续确认环节）
        assertNull(RememberedApprovalGuard().evaluate(ctx()))
        // 再撤一次返回 false（幂等）
        assertFalse(ApprovedToolMemory.remove("install_packages"))
    }

    @Test
    fun `clear revokes everything`() {
        ApprovedToolMemory.add("install_packages")
        ApprovedToolMemory.add("send_sms")
        ApprovedToolMemory.clear()
        assertTrue(ApprovedToolMemory.list().isEmpty())
        assertFalse(ApprovedToolMemory.contains("install_packages"))
        assertFalse(ApprovedToolMemory.contains("send_sms"))
    }
}
