package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * LyricCursor 纯函数单测：拉平/游标/窗口（歌词逐字数据流，2026-10-29）。
 * 基准歌词：0ms「你好 世界」(4 字, 行窗 4000ms) → 4000ms「再见」(2 字, 行窗 fallback 5000ms)。
 */
class LyricCursorTest {

    private fun flat() = LyricCursor.flatten(
        listOf(4000L to "再见", 0L to "你好 世界"), // 故意乱序：flatten 必须按时间排序
    )

    @Test
    fun `flatten skips whitespace sorts by time and splits by code point`() {
        val f = flat()
        assertEquals(listOf("你", "好", "世", "界", "再", "见"), f.chars)
        assertEquals(2, f.lines.size)
        // 行 1：start=0 dur=4000 firstIdx=0 4 字；行 2：start=4000 dur=5000(兜底) firstIdx=4 2 字
        assertEquals(LyricCursor.Flat.Line(0L, 4000L, 0, 4), f.lines[0])
        assertEquals(
            LyricCursor.Flat.Line(4000L, LyricCursor.LAST_LINE_FALLBACK_MS, 4, 2),
            f.lines[1],
        )
    }

    @Test
    fun `cursor before first line is -1 and window is empty`() {
        val f = flat()
        assertEquals(-1, LyricCursor.cursorAt(f, -1L))
        assertEquals(listOf("", "", "", "", "", "", "", ""), LyricCursor.window(f, -1, 8))
    }

    @Test
    fun `cursor advances within line by time share`() {
        val f = flat()
        assertEquals(0, LyricCursor.cursorAt(f, 0L)) // 你
        assertEquals(1, LyricCursor.cursorAt(f, 1000L)) // 好（0.25×4）
        assertEquals(3, LyricCursor.cursorAt(f, 3999L)) // 界（行尾前）
    }

    @Test
    fun `cursor crosses into next line at its timestamp`() {
        val f = flat()
        assertEquals(4, LyricCursor.cursorAt(f, 4000L)) // 再
        assertEquals(5, LyricCursor.cursorAt(f, 6500L)) // 见（行内 0.5×2）
    }

    @Test
    fun `cursor clamps at line end during interlude gap`() {
        val f = flat()
        assertEquals(5, LyricCursor.cursorAt(f, 9000L)) // 末行窗尾
        assertEquals(5, LyricCursor.cursorAt(f, 999_999L)) // 歌曲放完仍钳行尾
    }

    @Test
    fun `window is newest first with oldest sliding out`() {
        val f = flat()
        assertEquals(
            listOf("见", "再", "界", "世", "好", "你", "", ""),
            LyricCursor.window(f, 5, 8),
        )
    }

    @Test
    fun `empty interlude line keeps cursor at previous char`() {
        // 间奏空行（3000ms 无文本行）：游标应停在上一行最后一个字
        val f = LyricCursor.flatten(listOf(0L to "你好", 3000L to "", 6000L to "再见"))
        assertEquals(1, LyricCursor.cursorAt(f, 4500L))
    }

    @Test
    fun `surrogate pair is not split`() {
        val f = LyricCursor.flatten(listOf(0L to "𝄞a"))
        assertEquals(listOf("𝄞", "a"), f.chars)
        assertEquals(1, LyricCursor.cursorAt(f, LyricCursor.LAST_LINE_FALLBACK_MS - 1))
    }
}
