package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 快捷面板（侧边栏）纯逻辑测试：分组保序 + 桌宠拖动边界。
 * UI 不进单测（Compose），这里只钉住会被「优化/重构」打歪的两条判据。
 */
class ChatSidePanelLogicTest {

    // ── groupTools：按分类标签分组，保持首次出现顺序 ──────────────

    private fun tool(title: String, cat: String) =
        SideEntry(title, cat, SideEntry.Kind.TOOL)

    private fun skill(name: String) =
        SideEntry(name, "desc", SideEntry.Kind.SKILL)

    @Test
    fun groupTools_keepsFirstAppearanceOrder() {
        val entries = listOf(
            tool("b", "手机"),
            tool("a", "眼镜"),
            tool("c", "手机"),
        )
        val groups = SidePanelLogic.groupTools(entries)
        assertEquals(listOf("手机", "眼镜"), groups.map { it.first })
        assertEquals(listOf("b", "c"), groups[0].second.map { it.title })
        assertEquals(listOf("a"), groups[1].second.map { it.title })
    }

    @Test
    fun groupTools_skipsSkillEntries() {
        val entries = listOf(skill("天气"), tool("拍照", "媒体"), skill("翻译"))
        val groups = SidePanelLogic.groupTools(entries)
        assertEquals(1, groups.size)
        assertEquals("媒体", groups[0].first)
        assertEquals(listOf("拍照"), groups[0].second.map { it.title })
    }

    @Test
    fun groupTools_emptyInput() {
        assertEquals(emptyList<Pair<String, List<SideEntry>>>(), SidePanelLogic.groupTools(emptyList()))
    }

    // ── clampOffset：全屏拖动（2026-11-20 语义升级），四边可达且不跑出屏幕 ──

    @Test
    fun clampOffset_anchorAtZero_staysPut() {
        val (x, y) = SidePanelLogic.clampOffset(0f, 0f, 900f, 1900f, 1000f, 2000f, 100f)
        assertEquals(0f, x, 0.001f)
        assertEquals(0f, y, 0.001f)
    }

    @Test
    fun clampOffset_allowsUpLeftWithinScreen() {
        // 往左 500、往上 1500 都在范围内（屏幕 1000x2000，宠物 100）
        val (x, y) = SidePanelLogic.clampOffset(-500f, -1500f, 900f, 1900f, 1000f, 2000f, 100f)
        assertEquals(-500f, x, 0.001f)
        assertEquals(-1500f, y, 0.001f)
    }

    @Test
    fun clampOffset_neverBeyondLeftEdge() {
        // 锚 x=900，想往左拖出屏幕：全局 x 最多到 0 → offset -900
        val (x, _) = SidePanelLogic.clampOffset(-5000f, 0f, 900f, 1900f, 1000f, 2000f, 100f)
        assertEquals(-900f, x, 0.001f)
    }

    @Test
    fun clampOffset_neverBeyondTopEdge() {
        // 锚 y=1900，往上最多到全局 0 → offset -1900
        val (_, y) = SidePanelLogic.clampOffset(0f, -5000f, 900f, 1900f, 1000f, 2000f, 100f)
        assertEquals(-1900f, y, 0.001f)
    }

    @Test
    fun clampOffset_allowsDownRightToScreenEdge() {
        // 2026-11-20 新语义：往下/往右也可拖（原语义禁止），到屏幕边缘为止
        val (x, y) = SidePanelLogic.clampOffset(200f, 300f, 900f, 1900f, 1000f, 2000f, 100f)
        assertEquals(0f, x, 0.001f) // 900+200 → 1000-100=900 上限 → offset 0
        assertEquals(0f, y, 0.001f) // 1900+300 → 2000-100=1900 上限 → offset 0
    }

    @Test
    fun clampOffset_downFromTopAnchor_movesToBottom() {
        // 锚在顶部（y=0），往下拖 1500 → 全局 1500 ≤ 1900，允许
        val (_, y) = SidePanelLogic.clampOffset(0f, 1500f, 900f, 0f, 1000f, 2000f, 100f)
        assertEquals(1500f, y, 0.001f)
    }

    @Test
    fun clampOffset_tinyScreen_fallsBackToZero() {
        // 屏幕比宠物还小（极端防御）：不允许拖动
        val (x, y) = SidePanelLogic.clampOffset(-500f, 300f, 20f, 20f, 50f, 50f, 100f)
        assertEquals(0f, x, 0.001f)
        assertEquals(0f, y, 0.001f)
    }

    // ── CodexPetAnim：dsh 官方精灵图协议复刻（2026-11-21）──────────

    @Test
    fun codex_idleIsRow0_withOfficialDurations() {
        assertEquals(0, CodexPetAnim.rowIndexOf("idle"))
        assertEquals(listOf(280, 110, 110, 140, 140, 320), CodexPetAnim.ROWS[0].durations)
    }

    @Test
    fun codex_wavingIsRow3_frame4() {
        // 官方：row 3 = waving（4 帧），running 是 row 7（6 帧）
        assertEquals(3, CodexPetAnim.rowIndexOf("waving"))
        assertEquals(4, CodexPetAnim.frameCount("waving"))
        assertEquals(7, CodexPetAnim.rowIndexOf("running"))
        assertEquals(6, CodexPetAnim.frameCount("running"))
    }

    @Test
    fun codex_frameRect_matchesOfficialFormula() {
        // 官方 frameRect：x = 帧号×192，y = 行号×208
        assertEquals(2 * 192, CodexPetAnim.frameX("idle", 2))
        assertEquals(3 * 208, CodexPetAnim.frameY("waving"))
        // running 8 帧行：帧 7 → x=1344
        assertEquals(7 * 192, CodexPetAnim.frameX("failed", 7))
    }

    @Test
    fun codex_unknownState_fallsBackToIdle() {
        assertEquals(0, CodexPetAnim.rowIndexOf("nonexistent"))
        assertEquals(6, CodexPetAnim.frameCount("nonexistent"))
    }
}
