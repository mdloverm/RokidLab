package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2（2026-11-24）：DshSeatMap 映射契约测试。
 *
 * 判据：官方槽名 → seat 是**精确匹配**（官方 SlotMap 的 seat 是具名洞，不是前缀
 * 通配）；映射表是唯一产地（正反两向同源）；未知槽名 = null，不猜。
 */
class DshSeatMapTest {

    @Test
    fun `official slot names map to their seats`() {
        assertEquals(DshSeat.BRAND, DshSeat.seatOf("sidebar.brand.name"))
        assertEquals(DshSeat.BRAND, DshSeat.seatOf("sidebar.brand.mark"))
        assertEquals(DshSeat.BRAND, DshSeat.seatOf("conversation.hero.brand.mark"))
        assertEquals(DshSeat.HEADER_UTILITIES, DshSeat.seatOf("conversation.session.header.utilities"))
        assertEquals(DshSeat.INPUT_DOCK, DshSeat.seatOf("conversation.input.dock"))
        assertEquals(DshSeat.INPUT_DOCK, DshSeat.seatOf("conversation.input.overlay"))
        assertEquals(DshSeat.INPUT_DOCK, DshSeat.seatOf("conversation.input.left"))
        assertEquals(DshSeat.SHELL_OVERLAY, DshSeat.seatOf("shell.overlay"))
        assertEquals(DshSeat.SETTINGS, DshSeat.seatOf("settings.section"))
        assertEquals(DshSeat.SETTINGS, DshSeat.seatOf("settings.general.item"))
    }

    @Test
    fun `near miss names are not sloppily matched`() {
        // 官方语义：seat 按槽名精确命中。前缀/后缀/大小写漂移都不能糊进来，
        // 否则未知槽会被错误点亮 seat（host.js 侧是精确匹配，两边必须同判据）。
        assertNull(DshSeat.seatOf("shell.overlayX"))
        assertNull(DshSeat.seatOf("shell"))
        assertNull(DshSeat.seatOf("conversation.input.dock.extra"))
        assertNull(DshSeat.seatOf("Shell.Overlay"))
        assertNull(DshSeat.seatOf("settings"))
        assertNull(DshSeat.seatOf(""))
        assertNull(DshSeat.seatOf("conversation.session.header.utilities.legacy"))
    }

    @Test
    fun `seat slot sets are disjoint`() {
        // 同一槽名落两个 seat 会让 seat URL 归属与占位判定漂移——映射表必须不相交
        val seen = HashMap<String, DshSeat>()
        for (seat in DshSeat.entries) {
            for (name in seat.slotNames) {
                val prev = seen.put(name, seat)
                assertTrue("槽名 $name 同时属于 $seat 与 $prev", prev == null)
            }
        }
    }

    @Test
    fun `every seat declares at least one official slot`() {
        for (seat in DshSeat.entries) {
            assertTrue(seat.slotNames.isNotEmpty())
        }
    }

    @Test
    fun `seatOf and slotNames roundtrip`() {
        for (seat in DshSeat.entries) {
            for (name in seat.slotNames) {
                assertEquals(seat, DshSeat.seatOf(name))
            }
        }
        // 会话体内两槽已收编（第十二批），各归自己的 seat，不能串到 INPUT_DOCK
        assertFalse(DshSeat.seatOf("conversation.chat.turnTail") == DshSeat.INPUT_DOCK)
        assertEquals(DshSeat.TURN_TAIL, DshSeat.seatOf("conversation.chat.turnTail"))
        // 仍有官方槽名 Lab 未收编（chat.node 需要 node kind 体系，Lab 没有）——未知即 null
        assertNull(DshSeat.seatOf("conversation.chat.node"))
        assertNull(DshSeat.seatOf("tool.call.toolview"))
    }
}
