package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 快捷面板（侧边栏）纯逻辑测试：桌宠拖动边界。
 * UI 不进单测（Compose），这里只钉住会被「优化/重构」打歪的判据。
 * （2026-11-22 Tab 改版：工具分组 groupTools 已随工具区块移除。）
 */
class ChatSidePanelLogicTest {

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

    // ── groupSessionsForPanel：历史页会话分组（2026-11-22 会话目录改版）──

    private fun meta(id: String, group: String, at: Long) = ChatSessionMeta(
        id = id, title = "t-$id", createdAt = 0, updatedAt = at,
        preview = "", messageCount = 1, groupId = group,
    )

    @Test
    fun groupPanel_byGroupsWithUngroupedLast() {
        val groups = listOf(
            ChatGroupMeta(id = "g1", name = "工作", createdAt = 1),
            ChatGroupMeta(id = "g2", name = "生活", createdAt = 2),
        )
        val sessions = listOf(
            meta("a", "g1", at = 10),
            meta("b", "", at = 20),
            meta("c", "g2", at = 30),
        )
        val out = groupSessionsForPanel(sessions, groups)
        // 分组按存储顺序，未分组兜底在最后
        assertEquals(listOf("g1", "g2", ""), out.map { it.id })
        assertEquals(listOf("a"), out[0].sessions.map { it.id })
        assertEquals(listOf("c"), out[1].sessions.map { it.id })
        assertEquals(listOf("b"), out[2].sessions.map { it.id })
    }

    @Test
    fun groupPanel_emptyGroupsHidden_withinSortByUpdatedAtDesc() {
        val groups = listOf(ChatGroupMeta(id = "g1", name = "工作", createdAt = 1))
        val sessions = listOf(
            meta("new", "g1", at = 30),
            meta("old", "g1", at = 10),
            meta("mid", "g1", at = 20),
        )
        val out = groupSessionsForPanel(sessions, groups)
        // 没会话的分组不出现；组内按 updatedAt 倒序
        assertEquals(listOf("g1"), out.map { it.id })
        assertEquals(listOf("new", "mid", "old"), out[0].sessions.map { it.id })
    }

    @Test
    fun groupPanel_danglingGroupId_fallsIntoUngrouped() {
        // 指向已删分组的会话归入未分组（groupId 不在 known 集合里）
        val sessions = listOf(meta("x", "ghost", at = 5))
        val out = groupSessionsForPanel(sessions, emptyList())
        assertEquals(listOf(""), out.map { it.id })
        assertEquals(listOf("x"), out[0].sessions.map { it.id })
    }
}
