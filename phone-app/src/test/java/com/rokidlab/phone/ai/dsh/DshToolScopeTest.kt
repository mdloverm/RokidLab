package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.approval.DshCapabilityGuard
import com.rokidlab.phone.ai.approval.ToolCallContext
import com.rokidlab.phone.ai.approval.ToolDecision
import com.rokidlab.phone.ai.approval.ToolSource

/**
 * 阶段 D 落地（2026-11-25）：插件工具授权面测试。
 *
 * 这是「Lab 到底有没有能力」这个问题的最终落点——不是嘴上说"有承载"，
 * 而是**真的能调通**。所以判据必须比普通单测更硬：
 *
 * 1. 白名单里每个名字都得是 `ToolRegistry` 里真实存在的工具（写错名字 = 静默失效）；
 * 2. 未声明能力 ⇒ 零授权（fail-closed，不是"全给"）；
 * 3. `DshCapabilityGuard` 只对 `DSH_PLUGIN` 生效，且**不参与**其它来源的判定；
 * 4. 插件能做的 ⊆ 页面能做的 ⊆ AI 能做的（包含关系不能被这批改动打破）。
 */
class DshToolScopeTest {

    // ══════════════════════════════════════════════════════
    // A. 白名单完整性（最容易被忽略、后果最隐蔽的一条）
    // ══════════════════════════════════════════════════════

    @Test
    fun `every mapped tool name really exists in the registry`() {
        // 🚨 这条是本文件最重要的断言：白名单写错名字不会报错，
        // 插件只会得到"没权限"，排查时人以为是能力声明问题。
        val unknown = DshToolScope.unknownToolNames()
        assertEquals(
            "白名单里有 ToolRegistry 不存在的工具（改名/删工具后必须同步这里）: $unknown",
            emptyList<String>(),
            unknown,
        )
    }

    @Test
    fun `mapped tools are all real and count is sane`() {
        val all = DshToolScope.allMappedToolNames()
        assertTrue("授权面不该是空的（否则桥等于没做）", all.size >= 20)
        // 每个名字唯一（Flatten + distinct 后不该有重复残留）
        assertEquals(all.size, all.distinct().size)
    }

    // ══════════════════════════════════════════════════════
    // B. fail-closed
    // ══════════════════════════════════════════════════════

    @Test
    fun `no capabilities grants nothing`() {
        assertTrue(DshToolScope.allowedTools(emptyList()).isEmpty())
        assertTrue(DshToolScope.allowedTools(listOf("  ", "")).isEmpty())
    }

    @Test
    fun `unknown capability grants nothing`() {
        assertTrue(DshToolScope.allowedTools(listOf("made:up")).isEmpty())
        // tools:register 是反方向（插件向 agent 注册工具，走 DshHostToolRegistry），不换 Lab 工具；
        // mcp-server 走 McpStdioBridge 自带的 server，也不从本白名单换工具
        assertTrue(DshToolScope.allowedTools(listOf("tools:register")).isEmpty())
        assertTrue(DshToolScope.allowedTools(listOf("mcp-server")).isEmpty())
    }

    @Test
    fun `empty set denies every tool`() {
        DshToolScope.allMappedToolNames().forEach { name ->
            assertFalse("空能力集不该授权 $name", DshToolScope.allows(emptySet(), name))
        }
    }

    // ══════════════════════════════════════════════════════
    // C. 逐能力授权范围
    // ══════════════════════════════════════════════════════

    @Test
    fun `fs read grants reads but not writes`() {
        val caps = setOf("fs:read")
        assertTrue(DshToolScope.allows(caps, "read_text_file"))
        assertTrue(DshToolScope.allows(caps, "list_files"))
        assertTrue(DshToolScope.allows(caps, "search_files"))
        // 写/删不能靠 fs:read 拿到 —— 这是"逐工具列举"而非"按域放行"的理由
        assertFalse(DshToolScope.allows(caps, "save_code_file"))
        assertFalse(DshToolScope.allows(caps, "delete_file"))
        assertFalse(DshToolScope.allows(caps, "apply_patch"))
    }

    @Test
    fun `fs write grants writes and includes undo`() {
        val caps = setOf("fs:write")
        assertTrue(DshToolScope.allows(caps, "save_code_file"))
        assertTrue(DshToolScope.allows(caps, "apply_patch"))
        assertTrue(DshToolScope.allows(caps, "delete_file"))
        assertTrue("能改就必须能改回来", DshToolScope.allows(caps, "restore_file"))
        assertFalse("写不隐含读", DshToolScope.allows(caps, "read_text_file"))
    }

    @Test
    fun `subprocess grants the shell domain surface`() {
        val caps = setOf("subprocess")
        assertTrue(DshToolScope.allows(caps, "run_shell"))
        assertTrue(DshToolScope.allows(caps, "run_script"))
        assertTrue(DshToolScope.allows(caps, "list_runs"))
        assertTrue(DshToolScope.allows(caps, "read_run_output"))
        assertFalse(DshToolScope.allows(caps, "read_text_file"))
    }

    @Test
    fun `sessions read is keyword search level only`() {
        val caps = setOf("sessions:read")
        assertTrue(DshToolScope.allows(caps, "search_past_conversations"))
        // 批量枚举 / 整段事件流导出：第三方制品一律不给（与 PageScope 同一界线）
        assertFalse("list_sessions 不给第三方", DshToolScope.allows(caps, "list_sessions"))
        assertFalse("read_session 不给第三方", DshToolScope.allows(caps, "read_session"))
        assertFalse("session_trace 不给第三方", DshToolScope.allows(caps, "session_trace"))
    }

    @Test
    fun `network egress also grants guarded fetch tools`() {
        val caps = setOf("network:egress")
        assertTrue(DshToolScope.allows(caps, "fetch_webpage"))
        assertTrue(DshToolScope.allows(caps, "search_web"))
        // 走 NetGuard 的宿主工具比 WebView 裸出站可控（能拦内网/回环）
        assertTrue(DshToolScope.allows(caps, "http_request"))
    }

    @Test
    fun `multiple capabilities union`() {
        val caps = setOf("fs:read", "subprocess")
        assertTrue(DshToolScope.allows(caps, "read_text_file"))
        assertTrue(DshToolScope.allows(caps, "run_shell"))
        assertFalse("没声明的还是不给", DshToolScope.allows(caps, "delete_file"))
    }

    // ══════════════════════════════════════════════════════
    // D. 能力归属反查（拒绝文案的可用性）
    // ══════════════════════════════════════════════════════

    @Test
    fun `capabilityFor names the missing declaration`() {
        assertEquals("fs:write", DshToolScope.capabilityFor("delete_file"))
        assertEquals("subprocess", DshToolScope.capabilityFor("run_shell"))
        assertEquals("sessions:read", DshToolScope.capabilityFor("search_past_conversations"))
    }

    @Test
    fun `capabilityFor is null for tools no capability unlocks`() {
        // 这类工具被 PageScope 长期挡住，任何能力声明都换不来 —— 插件作者不该白试
        assertNull(DshToolScope.capabilityFor("call_phone"))
        assertNull(DshToolScope.capabilityFor("tap_screen"))
        assertNull(DshToolScope.capabilityFor("nothing_like_this"))
    }

    // ══════════════════════════════════════════════════════
    // E. DshCapabilityGuard —— 真正的闸门
    // ══════════════════════════════════════════════════════

    private val guard = DshCapabilityGuard()

    private fun ctx(
        name: String,
        caps: Set<String>?,
        source: ToolSource = ToolSource.DSH_PLUGIN,
    ) = ToolCallContext(
        source = source,
        name = name,
        args = JSONObject(),
        dshCapabilities = caps,
    )

    @Test
    fun `guard only watches dsh plugin source`() {
        assertEquals(setOf(ToolSource.DSH_PLUGIN), guard.sources)
    }

    @Test
    fun `guard abstains for non plugin calls`() {
        // null = 不是插件调用 ⇒ 不表态（不是"允许"，是不参与）
        assertNull(guard.evaluate(ctx("delete_file", null, ToolSource.CONVERSATION)))
        assertNull(guard.evaluate(ctx("delete_file", null, ToolSource.AIUI_PAGE)))
    }

    @Test
    fun `guard denies when plugin declares nothing`() {
        val d = guard.evaluate(ctx("read_text_file", emptySet()))
        assertNotNull("空声明必须拒", d)
        assertTrue(d is ToolDecision.Deny)
        assertTrue((d as ToolDecision.Deny).reason.contains("未声明任何"))
    }

    @Test
    fun `guard allows a declared tool`() {
        assertNull(guard.evaluate(ctx("read_text_file", setOf("fs:read"))))
    }

    @Test
    fun `guard denies an undeclared tool and names the missing capability`() {
        val d = guard.evaluate(ctx("delete_file", setOf("fs:read")))
        assertTrue(d is ToolDecision.Deny)
        val reason = (d as ToolDecision.Deny).reason
        assertTrue("拒绝文案必须点出缺哪条能力: $reason", reason.contains("fs:write"))
    }

    @Test
    fun `guard denies tools no capability can unlock`() {
        val d = guard.evaluate(ctx("call_phone", setOf("fs:read", "subprocess", "network:egress")))
        assertTrue(d is ToolDecision.Deny)
        assertTrue((d as ToolDecision.Deny).reason.contains("不对插件开放"))
    }

    // ══════════════════════════════════════════════════════
    // F. 包含关系：插件 ⊆ 页面 ⊆ AI（不能因为加桥而放大边界）
    // ══════════════════════════════════════════════════════

    @Test
    fun `plugin surface is a subset of the page surface`() {
        val pageVisible = ToolRegistry.pageCallableToolNames
        val pluginSurface = DshToolScope.allMappedToolNames().toSet()
        val leaked = pluginSurface - pageVisible
        assertTrue(
            "插件授权面里出现了页面都看不到的工具（边界被放大了）: $leaked",
            leaked.isEmpty(),
        )
    }

    @Test
    fun `plugin surface respects the page deny list`() {
        val denied = com.rokidlab.phone.ai.approval.PageScope.DENY_TOOLS
        val hit = DshToolScope.allMappedToolNames().filter { it in denied }
        assertTrue("插件白名单里出现了 PageScope 明确禁止的工具: $hit", hit.isEmpty())
    }
}
