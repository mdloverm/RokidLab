package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2（2026-11-24）：DshSlotLedger 台账测试。
 *
 * 判据：
 * - report-all 整表替换：重报后旧槽名必须消失（增量协议的漂移面在这里被结构性消灭）；
 * - 占位是并集派生（任一表面报了 seat 的槽即占位，对齐官方 list 型 seat 的 additive）;
 * - 坏报告整条拒绝（不半信半疑）；
 * - clearSurface 幂等，摘面后占位随之收敛；
 * - firstSlotOf 按「表面到达序」给第一个命中槽（seat WebView 的 URL 参数来源）。
 */
class DshSlotLedgerTest {

    private fun report(pluginId: String, vararg slots: String) =
        DshSlotLedger.SurfaceReport(pluginId, slots.toList())

    private fun reportJson(pluginId: String, vararg slots: String): String {
        val arr = slots.joinToString(",") { "\"$it\"" }
        return """{"pluginId":"$pluginId","slots":[$arr]}"""
    }

    // ── parseReport ─────────────────────────────────────────

    @Test
    fun `parseReport accepts well formed json`() {
        val r = DshSlotLedger.parseReport(reportJson("eva", "conversation.input.dock", "shell.overlay"))
        assertEquals("eva", r?.pluginId)
        assertEquals(listOf("conversation.input.dock", "shell.overlay"), r?.slots)
    }

    @Test
    fun `parseReport rejects malformed input outright`() {
        assertNull(DshSlotLedger.parseReport("not json"))
        assertNull(DshSlotLedger.parseReport(""))
        // 缺 pluginId
        assertNull(DshSlotLedger.parseReport("""{"slots":["a"]}"""))
        // 缺 slots
        assertNull(DshSlotLedger.parseReport("""{"pluginId":"eva"}"""))
        // slots 不是数组
        assertNull(DshSlotLedger.parseReport("""{"pluginId":"eva","slots":"a"}"""))
    }

    @Test
    fun `parseReport drops blank slot names and empty pluginId slots`() {
        val r = DshSlotLedger.parseReport("""{"pluginId":"eva","slots":["","conversation.input.dock"]}""")
        assertEquals(listOf("conversation.input.dock"), r?.slots)
        val empty = DshSlotLedger.parseReport("""{"pluginId":"eva","slots":[]}""")
        assertEquals(emptyList<String>(), empty?.slots)
    }

    // ── report-all 整表替换 ─────────────────────────────────

    @Test
    fun `re-report replaces surface wholesale not accumulates`() {
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
        DshSlotLedger.applyReport("panel", report("eva", "conversation.input.dock", "sidebar.brand.mark"))
        assertTrue(DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
        assertTrue(DshSlotLedger.isOccupied(DshSeat.BRAND))
        // 重载后插件只注册了 dock：旧槽名必须从台账消失（不是叠加）
        DshSlotLedger.applyReport("panel", report("eva", "conversation.input.dock"))
        assertTrue(DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
        assertFalse("整表替换后旧槽不得残留", DshSlotLedger.isOccupied(DshSeat.BRAND))
        DshSlotLedger.clearSurface("panel")
    }

    @Test
    fun `occupancy is a union across surfaces`() {
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
        DshSlotLedger.applyReport("panel", report("eva", "conversation.input.dock"))
        DshSlotLedger.applyReport("overlay", report("eva", "shell.overlay"))
        assertTrue(DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
        assertTrue(DshSlotLedger.isOccupied(DshSeat.SHELL_OVERLAY))
        // overlay 面整表清空只影响自己的槽
        DshSlotLedger.applyReport("overlay", report("eva"))
        assertTrue("别的表面的占位不受影响", DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
        assertFalse(DshSlotLedger.isOccupied(DshSeat.SHELL_OVERLAY))
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
    }

    @Test
    fun `clearSurface is idempotent and removes only that surface`() {
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
        DshSlotLedger.applyReport("panel", report("a", "conversation.input.dock"))
        DshSlotLedger.applyReport("overlay", report("b", "conversation.input.dock"))
        assertTrue(DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
        DshSlotLedger.clearSurface("overlay")
        assertTrue("panel 还在，占位保持", DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
        DshSlotLedger.clearSurface("overlay") // 再摘一次不崩不炸
        DshSlotLedger.clearSurface("panel")
        assertFalse(DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK))
    }

    // ── firstSlotOf ─────────────────────────────────────────

    @Test
    fun `firstSlotOf returns arrival order first hit`() {
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
        DshSlotLedger.applyReport("panel", report("eva", "conversation.input.overlay"))
        DshSlotLedger.applyReport("overlay", report("eva", "conversation.input.dock"))
        // 面板先到 → 取面板的槽名（官方 list 型 additive 的到达序语义）
        assertEquals("conversation.input.overlay", DshSlotLedger.firstSlotOf(DshSeat.INPUT_DOCK))
        DshSlotLedger.clearSurface("panel")
        assertEquals("面板摘除后落到 overlay 的槽名", "conversation.input.dock", DshSlotLedger.firstSlotOf(DshSeat.INPUT_DOCK))
        DshSlotLedger.clearSurface("overlay")
        assertNull(DshSlotLedger.firstSlotOf(DshSeat.INPUT_DOCK))
    }

    @Test
    fun `firstSlotOf is null for unoccupied seat`() {
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.applyReport("panel", report("eva", "shell.overlay"))
        assertNull(DshSlotLedger.firstSlotOf(DshSeat.INPUT_DOCK))
        assertEquals("shell.overlay", DshSlotLedger.firstSlotOf(DshSeat.SHELL_OVERLAY))
        DshSlotLedger.clearSurface("panel")
    }

    // ── 纯派生函数 ──────────────────────────────────────────

    @Test
    fun `deriveOccupied unions seats across reports`() {
        val all = mapOf(
            "panel" to report("a", "conversation.input.dock", "settings.section"),
            "overlay" to report("b", "shell.overlay", "conversation.session.header.utilities"),
        )
        assertEquals(
            setOf(DshSeat.INPUT_DOCK, DshSeat.SETTINGS, DshSeat.SHELL_OVERLAY, DshSeat.HEADER_UTILITIES),
            DshSlotLedger.deriveOccupied(all),
        )
    }

    @Test
    fun `deriveOccupied ignores unknown slot names`() {
        val all = mapOf("panel" to report("a", "conversation.chat.node", "made.up.slot"))
        assertTrue(DshSlotLedger.deriveOccupied(all).isEmpty())
    }

    @Test
    fun `deriveOccupied of empty map is empty`() {
        assertTrue(DshSlotLedger.deriveOccupied(emptyMap()).isEmpty())
    }
}
