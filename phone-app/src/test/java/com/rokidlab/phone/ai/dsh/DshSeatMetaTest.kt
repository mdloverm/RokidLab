package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject

/**
 * 第十二批（2026-11-24）：槽位声明元信息 + fence 语言上报测试。
 *
 * 判据：
 * - 三种语言写法（`language` / `languages` / `lang`）都认，一律小写 trim；
 * - 非字符串元素跳过（`optString` 会把数字转成字符串，不能放进来）；
 * - **未声明语言 = 空集 = 不接管任何块**（fail-closed，最重要的一条）；
 * - `slotMeta` 向后兼容（老 host 不报这一段，解析后是空表且槽名照常）；
 * - fence 语言跨表面取并集。
 */
class DshSeatMetaTest {

    @Before
    fun setUp() {
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
    }

    // ── DshSeatMeta.parse ───────────────────────────────────

    @Test
    fun `parse reads singular language key`() {
        val meta = DshSeatMeta.parse(JSONObject("""{"language":"Mermaid"}"""))
        assertEquals(setOf("mermaid"), meta.languages)
    }

    @Test
    fun `parse reads plural languages array`() {
        val meta = DshSeatMeta.parse(JSONObject("""{"languages":["mermaid","Dot"]}"""))
        assertEquals(setOf("mermaid", "dot"), meta.languages)
    }

    @Test
    fun `parse reads short lang key`() {
        assertEquals(setOf("plantuml"), DshSeatMeta.parse(JSONObject("""{"lang":"plantuml"}""")).languages)
    }

    @Test
    fun `parse unions all three forms`() {
        val meta = DshSeatMeta.parse(
            JSONObject("""{"language":"a","lang":"b","languages":["c"]}"""),
        )
        assertEquals(setOf("a", "b", "c"), meta.languages)
    }

    @Test
    fun `parse trims whitespace and lowercases`() {
        assertEquals(setOf("mermaid"), DshSeatMeta.parse(JSONObject("""{"language":"  MERMAID  "}""")).languages)
    }

    @Test
    fun `parse skips non-string and blank entries`() {
        val meta = DshSeatMeta.parse(
            JSONObject("""{"languages":["ok",42,true,null,"","   ",{"x":1}]}"""),
        )
        assertEquals(setOf("ok"), meta.languages)
    }

    @Test
    fun `parse of null or empty json yields empty set`() {
        assertTrue(DshSeatMeta.parse(null).languages.isEmpty())
        assertTrue(DshSeatMeta.parse(JSONObject("{}")).languages.isEmpty())
        assertTrue("数字不是语言声明", DshSeatMeta.parse(JSONObject("""{"language":42}""")).languages.isEmpty())
    }

    // ── 台账解析：slotMeta 向后兼容 ─────────────────────────

    @Test
    fun `report without slotMeta still parses slots`() {
        val r = DshSlotLedger.parseReport(
            """{"pluginId":"eva","slots":["conversation.chat.turnTail"]}""",
        )!!
        assertEquals(listOf("conversation.chat.turnTail"), r.slots)
        assertTrue("老 host 没有 slotMeta ⇒ 空表", r.meta.isEmpty())
    }

    @Test
    fun `report carries fence meta`() {
        val r = DshSlotLedger.parseReport(
            """{"pluginId":"eva","slots":["conversation.chat.markdown.fence"],""" +
                """"slotMeta":{"conversation.chat.markdown.fence":{"languages":["mermaid"]}}}""",
        )!!
        assertEquals(
            setOf("mermaid"),
            r.meta.getValue("conversation.chat.markdown.fence").languages,
        )
    }

    @Test
    fun `empty declaration is not recorded in meta`() {
        // 上报里带了键但没语言 ⇒ 不入表（诊断口保持干净，且语义上等于没声明）
        val r = DshSlotLedger.parseReport(
            """{"pluginId":"eva","slots":["conversation.chat.markdown.fence"],""" +
                """"slotMeta":{"conversation.chat.markdown.fence":{}}}""",
        )!!
        assertTrue(r.meta.isEmpty())
    }

    @Test
    fun `fence languages union across surfaces`() {
        DshSlotLedger.applyReport(
            "panel",
            DshSlotLedger.parseReport(
                """{"pluginId":"a","slots":["conversation.chat.markdown.fence"],""" +
                    """"slotMeta":{"conversation.chat.markdown.fence":{"language":"mermaid"}}}""",
            )!!,
        )
        assertEquals(setOf("mermaid"), DshSlotLedger.fenceLanguages())
        DshSlotLedger.clearSurface("panel")
        assertTrue(DshSlotLedger.fenceLanguages().isEmpty())
    }

    @Test
    fun `fence languages ignore other slots meta`() {
        DshSlotLedger.applyReport(
            "panel",
            DshSlotLedger.parseReport(
                """{"pluginId":"a","slots":["conversation.input.dock"],""" +
                    """"slotMeta":{"conversation.input.dock":{"language":"mermaid"}}}""",
            )!!,
        )
        assertTrue(
            "只有 fence 槽的语言参与接管判定",
            DshSlotLedger.fenceLanguages().isEmpty(),
        )
    }

    // ── seat 映射 ──────────────────────────────────────────

    @Test
    fun `session body slots map to their seats`() {
        assertEquals(DshSeat.TURN_TAIL, DshSeat.seatOf("conversation.chat.turnTail"))
        assertEquals(DshSeat.MARKDOWN_FENCE, DshSeat.seatOf("conversation.chat.markdown.fence"))
        // chat.node 仍不收养（Lab 无等价 node kind 体系）
        assertNull(DshSeat.seatOf("conversation.chat.node"))
        assertNull(DshSeat.seatOf("tool.call.toolview"))
    }
}
