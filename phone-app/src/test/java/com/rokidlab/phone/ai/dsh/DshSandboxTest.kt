package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 沙箱策略测试（阶段 C 第 3 项 + 阶段 D 运行时拦截，2026-11-24）。
 *
 * 判据（每条都对应改造前的一个真实宽松项）：
 * - 未声明 `network:egress` ⇒ 不放行出站（改造前恒 true）；
 * - 调试只在 Debug 开（改造前恒 true，正式包也能 attach DevTools）；
 * - fileAccess 恒 true（宿主页在 assets，能力最小集，不可关）。
 */
class DshSandboxTest {

    // ── policyFor ───────────────────────────────────────────

    @Test
    fun `no declaration means no egress`() {
        val p = DshSandbox.policyFor(emptyList(), debuggable = false)
        assertFalse("未声明能力 ⇒ 无出站（fail-closed）", p.networkEgress)
    }

    @Test
    fun `declaring network egress opens egress`() {
        val p = DshSandbox.policyFor(listOf("network:egress"), debuggable = false)
        assertTrue(p.networkEgress)
    }

    @Test
    fun `other capabilities do not open egress`() {
        val p = DshSandbox.policyFor(listOf("fs:read", "tools:register", "sessions:read"), debuggable = false)
        assertFalse("只有 network:egress 放行出站", p.networkEgress)
    }

    @Test
    fun `capability name is trimmed before matching`() {
        assertTrue(DshSandbox.policyFor(listOf("  network:egress  "), false).networkEgress)
    }

    @Test
    fun `near miss capability names do not open egress`() {
        assertFalse(DshSandbox.policyFor(listOf("network:egress2", "network", "egress"), false).networkEgress)
    }

    @Test
    fun `debuggable follows the build flag not the plugin`() {
        assertFalse(DshSandbox.policyFor(listOf("network:egress"), debuggable = false).debuggable)
        assertTrue(DshSandbox.policyFor(emptyList(), debuggable = true).debuggable)
    }

    @Test
    fun `file access is always on because the host page lives in assets`() {
        assertTrue(DshSandbox.policyFor(emptyList(), false).fileAccess)
        assertTrue(DshSandbox.policyFor(listOf("fs:write"), true).fileAccess)
    }

    // ── overlayPolicy（2026-12-14 分代收口）──────────────────

    @Test
    fun `overlay with no declared caps keeps the legacy egress exemption`() {
        // 分代过渡窗：历史皮肤 meta 无 capabilities → 保底放开（收口会集体断网）
        val p = DshSandbox.overlayPolicy(emptyList(), debuggable = false)
        assertTrue("空声明 = 历史皮肤，保底放开", p.networkEgress)
        assertFalse("正式包不开调试", p.debuggable)
        assertTrue(p.fileAccess)
    }

    @Test
    fun `overlay with declared caps follows the declaration`() {
        // 新皮肤有声明 → 与面板同档：声明了才开出站
        assertTrue(
            DshSandbox.overlayPolicy(listOf("network:egress"), debuggable = false).networkEgress,
        )
        assertFalse(
            "声明里没有 network:egress 就不再豁免出站",
            DshSandbox.overlayPolicy(listOf("fs:read"), debuggable = false).networkEgress,
        )
    }

    // ── seatPolicy ──────────────────────────────────────────

    @Test
    fun `seat policy matches the panel policy for the same plugin`() {
        for (caps in listOf(emptyList(), listOf("network:egress"), listOf("fs:write"))) {
            for (dbg in listOf(true, false)) {
                assertEquals(
                    "seat 与面板必须同档（同一插件的两个渲染面）",
                    DshSandbox.policyFor(caps, dbg),
                    DshSandbox.seatPolicy(caps, dbg),
                )
            }
        }
    }

    @Test
    fun `seat without capabilities is conservative`() {
        assertFalse(DshSandbox.seatPolicy(emptyList(), false).networkEgress)
    }

    // ── 默认值 ──────────────────────────────────────────────

    @Test
    fun `default policy is the most conservative one`() {
        val d = DshSandbox.Policy()
        assertFalse(d.networkEgress)
        assertFalse(d.debuggable)
        assertTrue(d.fileAccess)
    }
}
