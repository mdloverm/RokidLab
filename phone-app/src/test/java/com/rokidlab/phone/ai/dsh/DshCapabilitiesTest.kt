package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 D（2026-11-24，同日修正）：`dsh.capabilities` → Lab 授予结论测试。
 *
 * ## 🚨 判据的重大修正（这条比测试本身重要）
 * 旧版把 `fs:*` / `subprocess` / `mcp-server` 全判成 `DENIED`，理由是
 * 「插件跑在 WebView 沙箱，架构性给不了」。那是把「**插件宿主**」误当成「**Lab 执行能力**」。
 * 实测确认 Lab 有 proot Ubuntu、125 个工具、FileWorkspace、无障碍、MCP stdio 桥 ——
 * **能力都在，缺的只是「插件 → 能力」那座桥**（而桥也已存在，只接了 AIUI 页面一侧）。
 *
 * 所以现在的判据是「**桥通没通**」：
 * - `BRIDGED` = Lab 有真实承载 + 有现成通路，接线即可用（`bridge` 必须写真实承载方）；
 * - `DENIED` = **刻意不给**（安全边界选择），不是能力缺失；未收录能力 fail-closed 落此档；
 * - `credentials:read` 2026-12-14 起以实现为准判 **WIRED**（仅当前 provider + ref 白名单）。
 */
class DshCapabilitiesTest {

    // ── 单条结论 ────────────────────────────────────────────

    @Test
    fun `network egress is granted natively`() {
        val v = DshCapabilities.verdict("network:egress")
        assertEquals(DshCapabilities.Grant.GRANTED, v.grant)
        assertNull("天然拥有，不挂闸门", v.gate)
    }

    @Test
    fun `tools register is wired through the host plugin registry`() {
        // 2026-12-17 第 2 步 A/B 口径修正：宿主半已接线
        // （ctx.tools.register → host-translator → DshHostToolRegistry → ToolRegistry 动态 provider）。
        val v = DshCapabilities.verdict("tools:register")
        assertEquals(DshCapabilities.Grant.WIRED, v.grant)
        assertEquals("RiskApprovalGuard", v.gate)
        assertTrue(v.bridge!!.contains("DshHostToolRegistry"))
        // 未接线的只剩 client 半，bridge 文案里必须写清这一点，避免又被读成“全没接”
        assertTrue(v.bridge!!.contains("client"))
    }

    @Test
    fun `sessions read is bridged through the info domain`() {
        val v = DshCapabilities.verdict("sessions:read")
        // 修正：info 域有 list_sessions / read_session / session_trace /
        // search_past_conversations —— 能真读到会话内容，不是只有替身
        assertEquals(DshCapabilities.Grant.WIRED, v.grant)
        assertEquals("PageScopeGuard", v.gate)
        assertTrue("必须写明真实承载方", v.bridge!!.contains("info 域"))
    }

    @Test
    fun `credentials read is wired with a narrowed bridge`() {
        // 2026-12-14 口径修正：以实现为准（DshCtxServiceBridge.resolveCredentialJson）。
        // 边界写进 bridge：仅当前 provider + ref 白名单，其余 ref → undefined。
        val v = DshCapabilities.verdict("credentials:read")
        assertEquals(DshCapabilities.Grant.WIRED, v.grant)
        assertTrue("必须写明收窄边界", v.bridge!!.contains("仅当前 provider"))
        // 其余官方能力一个都不能是 DENIED（未收录能力才 fail-closed 落 DENIED）
        listOf("fs:read", "fs:write", "subprocess", "sessions:read", "sessions:write",
            "system-prompt:write", "global-hook", "mcp-server", "tools:register", "network:egress",
        ).forEach { name ->
            assertTrue(
                "$name 不该被判成 DENIED（Lab 有承载）",
                DshCapabilities.verdict(name).grant != DshCapabilities.Grant.DENIED,
            )
        }
    }

    @Test
    fun `wired capabilities name a real carrier`() {
        // WIRED = 桥已接好、插件的 ctx.tools.call() 现在就能调通。
        // 前提是承载方写得清 —— 空着就等于又回到"说不清能不能用"的老问题。
        listOf("fs:read", "fs:write", "subprocess", "sessions:read", "mcp-server", "credentials:read", "tools:register").forEach { name ->
            val v = DshCapabilities.verdict(name)
            assertEquals("$name 应为 WIRED", DshCapabilities.Grant.WIRED, v.grant)
            assertTrue("$name 必须写明真实承载方", !v.bridge.isNullOrBlank())
        }
    }

    @Test
    fun `every wired capability actually unlocks tools for plugins`() {
        // 🚨 这是 WIRED 这个词的**唯一合法依据**：该能力在 DshToolScope 里有对应的可调工具。
        // 若某条能力标了 WIRED 但工具表里一个都换不来，那就该退回 BRIDGED/GATED。
        // 注意方向：本表是「插件 → Lab 工具」的白名单（DshToolScope）；
        // tools:register 是反方向（插件向 agent 注册自己的工具，走 DshHostToolRegistry），
        // 所以它不在本断言清单里，由上面 `tools register is wired through the host plugin registry` 专测。
        listOf("fs:read", "fs:write", "subprocess", "sessions:read", "network:egress").forEach { cap ->
            assertTrue(
                "$cap 标了 WIRED 但 DshToolScope 换不出任何工具",
                com.rokidlab.phone.ai.dsh.DshToolScope.toolsFor(cap).isNotEmpty(),
            )
        }
    }

    @Test
    fun `subprocess is bridged to proot through the shell domain`() {
        val v = DshCapabilities.verdict("subprocess")
        assertEquals(DshCapabilities.Grant.WIRED, v.grant)
        assertEquals("ShellStageGuard", v.gate)
        assertTrue("承载方应是 proot", v.bridge!!.contains("ProotShell"))
    }

    @Test
    fun `mcp server is bridged through the stdio bridge`() {
        val v = DshCapabilities.verdict("mcp-server")
        assertEquals(DshCapabilities.Grant.WIRED, v.grant)
        assertTrue("承载方应是 McpStdioBridge", v.bridge!!.contains("McpStdioBridge"))
    }

    @Test
    fun `unknown capability fails closed`() {
        val v = DshCapabilities.verdict("future:superpower")
        assertEquals(DshCapabilities.Grant.DENIED, v.grant)
        assertNull(v.gate)
    }

    @Test
    fun `every table entry references a real guard name or null`() {
        // 闸门名必须是 Lab 真实存在的 guard 类名（ToolGuards.default 的成员），
        // 不允许编造 —— 这里用已知清单硬断言，新增能力时若写错闸门会红。
        val realGuards = setOf(
            "PageScopeGuard", "UnknownToolGuard", "ToolEnabledGuard", "GroupScopeGuard",
            "UnattendedScopeGuard", "SourceRateLimitGuard", "PageElevatedDomainGuard",
            "GlassesDependencyGuard", "RememberedApprovalGuard", "ShellStageGuard",
            "RiskApprovalGuard",
        )
        val officialCaps = listOf(
            "tools:register", "network:egress", "fs:read", "subprocess", "fs:write",
            "sessions:read", "sessions:write", "system-prompt:write", "global-hook",
            "mcp-server", "credentials:read",
        )
        for (cap in officialCaps) {
            val gate = DshCapabilities.verdict(cap).gate
            if (gate != null) {
                assertTrue("$cap 的闸门 $gate 不是真实 guard", gate in realGuards)
            }
        }
    }

    // ── 汇总 ────────────────────────────────────────────────

    @Test
    fun `summary counts each grant kind`() {
        val s = DshCapabilities.summarize(
            listOf("network:egress", "sessions:read", "tools:register", "fs:write", "subprocess"),
        )
        assertEquals(5, s.declared)
        assertEquals(1, s.granted)   // network:egress
        assertEquals(4, s.wired)     // sessions:read + fs:write + subprocess + tools:register
        assertEquals(0, s.bridged)   // 桥接档已空（该接的都接完了）
        assertEquals(0, s.partial)
        assertEquals(0, s.gated)     // tools:register 2026-12-17 起 WIRED（宿主半已接线）
        assertEquals(0, s.denied)    // 没有一条被拒——这正是修正的重点
        assertTrue(s.hasUsable)
        assertFalse(s.incompatible)
    }

    @Test
    fun `summary is incompatible only when nothing is usable`() {
        // 修正后 fs:write / subprocess / mcp-server 全是 BRIDGED ⇒ 这个插件其实是能跑的
        val runnable = DshCapabilities.summarize(listOf("fs:write", "subprocess", "mcp-server"))
        assertTrue("三条都是桥已接通、真能调的", runnable.hasUsable)
        assertFalse(runnable.incompatible)
        assertEquals("三条都是 WIRED，不是待接线", 0, runnable.readyToBridge)

        // 真正不可用的组合：只有未收录能力（fail-closed = DENIED）
        val blocked = DshCapabilities.summarize(listOf("made:up"))
        assertFalse("一条都用不上", blocked.hasUsable)
        assertTrue(blocked.incompatible)

        // 只有 gated（未接线）也算暂时用不上（例子用 sessions:write，再无外部工具出口）
        val gatedOnly = DshCapabilities.summarize(listOf("sessions:write"))
        assertFalse(gatedOnly.hasUsable)
        assertTrue(gatedOnly.incompatible)

        // 声明 tools:register 的宿主半插件现在算“可用”，详情页不再误报「均不可用」
        val hostOnly = DshCapabilities.summarize(listOf("tools:register"))
        assertTrue(hostOnly.hasUsable)
        assertFalse(hostOnly.incompatible)
    }

    @Test
    fun `empty declaration is not incompatible`() {
        val s = DshCapabilities.summarize(emptyList())
        assertEquals(0, s.declared)
        assertFalse("未声明 ≠ 不可用", s.incompatible)
        assertFalse(s.hasUsable)
    }

    @Test
    fun `unknown capabilities are listed but still counted as denied`() {
        val s = DshCapabilities.summarize(listOf("network:egress", "made:up"))
        assertEquals(listOf("made:up"), s.unknown)
        assertEquals(2, s.declared)
        assertEquals(1, s.denied)
    }

    @Test
    fun `blank entries are skipped`() {
        val s = DshCapabilities.summarize(listOf("  ", "", "network:egress"))
        assertEquals(1, s.declared)
    }

    // ── package.json 解析 ───────────────────────────────────

    @Test
    fun `parse reads nested dsh capabilities`() {
        val json = """{"name":"p","dsh":{"capabilities":["tools:register","network:egress"]}}"""
        assertEquals(listOf("tools:register", "network:egress"), DshCapabilities.parseFromPackageJson(json))
    }

    @Test
    fun `parse reads flat dsh dot capabilities key`() {
        val json = """{"name":"p","dsh.capabilities":["fs:read"]}"""
        assertEquals(listOf("fs:read"), DshCapabilities.parseFromPackageJson(json))
    }

    @Test
    fun `parse tolerates missing capabilities and bad json`() {
        assertTrue(DshCapabilities.parseFromPackageJson("""{"name":"p"}""").isEmpty())
        assertTrue(DshCapabilities.parseFromPackageJson("""{"name":"p","dsh":{}}""").isEmpty())
        assertTrue(DshCapabilities.parseFromPackageJson("not json").isEmpty())
    }

    @Test
    fun `parse skips non-string entries`() {
        // optString 会把数字/对象转成字符串混进来 —— 只认真正的 JSON 字符串
        val json = """{"name":"p","dsh":{"capabilities":["fs:read",42,{"name":"x"},true,""]}}"""
        assertEquals(listOf("fs:read"), DshCapabilities.parseFromPackageJson(json))
    }

    @Test
    fun `parse trims whitespace`() {
        val json = """{"name":"p","dsh":{"capabilities":["  fs:read  "]}}"""
        assertEquals(listOf("fs:read"), DshCapabilities.parseFromPackageJson(json))
    }
}
