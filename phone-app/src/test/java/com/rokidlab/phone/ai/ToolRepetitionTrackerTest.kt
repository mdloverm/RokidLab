package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolRepetitionTracker] 的指纹语义、连续链计数与分级提醒（1b，2026-12-01 对齐 DSH）。
 *
 * 指纹测试刻意覆盖两个"顺序/字段无关"性质：JSONObject 键序在真机（LinkedHashMap，
 * 保插入序）与单测（org.json:json 的 HashMap，哈希序）下不同，任何"锚定书写顺序"
 * 的实现在单测里永远命中不了 —— 顺序无关正是这条坑的解法，必须有用例钉住。
 */
class ToolRepetitionTrackerTest {

    @Test
    fun `指纹与参数书写顺序无关`() {
        val a = ToolRepetitionTracker.fingerprint("read_code_file", """{"path":"a.ink","line":10}""")
        val b = ToolRepetitionTracker.fingerprint("read_code_file", """{"line":10,"path":"a.ink"}""")
        assertEquals(a, b)
    }

    @Test
    fun `易变字段不参与指纹`() {
        val a = ToolRepetitionTracker.fingerprint("t", """{"path":"a","ts":111}""")
        val b = ToolRepetitionTracker.fingerprint("t", """{"path":"a","ts":999}""")
        assertEquals(a, b)
    }

    @Test
    fun `参数不同则指纹不同`() {
        val a = ToolRepetitionTracker.fingerprint("read_code_file", """{"path":"a.ink"}""")
        val b = ToolRepetitionTracker.fingerprint("read_code_file", """{"path":"b.ink"}""")
        assertNotEquals(a, b)
    }

    @Test
    fun `空参数归一为无参调用`() {
        assertEquals(
            ToolRepetitionTracker.fingerprint("t", "{}"),
            ToolRepetitionTracker.fingerprint("t", null),
        )
    }

    // ═══════════ 连续链计数（1b：DSH 语义）═══════════

    /** 同指纹连续出现 = 计数累加（连续链的基本性质）。 */
    @Test
    fun `同指纹连续出现计数累加`() {
        val sid = "chain-count-test"
        ToolRepetitionTracker.reset(sid)
        try {
            assertEquals(1, ToolRepetitionTracker.noteAndCount(sid, "a()"))
            assertEquals(2, ToolRepetitionTracker.noteAndCount(sid, "a()"))
            assertEquals(3, ToolRepetitionTracker.noteAndCount(sid, "a()"))
        } finally {
            ToolRepetitionTracker.reset(sid)
        }
    }

    /** DSH 核心：**不同调用把链重置回 1** —— 打转是"连续"重复，交错轮换不算。 */
    @Test
    fun `不同指纹打断连续链`() {
        val sid = "chain-break-test"
        ToolRepetitionTracker.reset(sid)
        try {
            assertEquals(1, ToolRepetitionTracker.noteAndCount(sid, "a()"))
            assertEquals(2, ToolRepetitionTracker.noteAndCount(sid, "a()"))
            assertEquals("换个动作 = 链重置", 1, ToolRepetitionTracker.noteAndCount(sid, "b()"))
            assertEquals(1, ToolRepetitionTracker.noteAndCount(sid, "a()"))
        } finally {
            ToolRepetitionTracker.reset(sid)
        }
    }

    /** 交错重复（A,B,A,B…）不触发 —— DSH 刻意的取舍：误报比漏报更伤（见类 KDoc）。 */
    @Test
    fun `交错重复不累计`() {
        val sid = "interleave-test"
        ToolRepetitionTracker.reset(sid)
        try {
            repeat(5) {
                assertEquals(1, ToolRepetitionTracker.noteAndCount(sid, "a()"))
                assertEquals(1, ToolRepetitionTracker.noteAndCount(sid, "b()"))
            }
        } finally {
            ToolRepetitionTracker.reset(sid)
        }
    }

    /** 跨会话隔离是硬要求（判据同"新对话不该记着别的会话"）。 */
    @Test
    fun `按会话隔离`() {
        val s1 = "chain-session-1"
        val s2 = "chain-session-2"
        ToolRepetitionTracker.reset(s1)
        ToolRepetitionTracker.reset(s2)
        try {
            ToolRepetitionTracker.noteAndCount(s1, "a()")
            ToolRepetitionTracker.noteAndCount(s1, "a()")
            assertEquals("别的会话必须从 1 起算", 1, ToolRepetitionTracker.noteAndCount(s2, "a()"))
        } finally {
            ToolRepetitionTracker.reset(s1)
            ToolRepetitionTracker.reset(s2)
        }
    }

    /** 轮起点 reset（对齐 DSH"用户消息重置链"：跨轮的重复不是循环）。 */
    @Test
    fun `轮起点重置连续链`() {
        val sid = "turn-reset-test"
        ToolRepetitionTracker.reset(sid)
        try {
            ToolRepetitionTracker.noteAndCount(sid, "a()")
            ToolRepetitionTracker.noteAndCount(sid, "a()")
            ToolRepetitionTracker.reset(sid)
            assertEquals("重置后从 1 起算", 1, ToolRepetitionTracker.noteAndCount(sid, "a()"))
        } finally {
            ToolRepetitionTracker.reset(sid)
        }
    }

    // ═══════════ 阈值与分级（1b：3/5/8，只在恰好命中时提）═══════════

    /** 只在恰好命中 3/5/8 时注入提醒（DSH 语义：第 4/6/7 次沉默）。 */
    @Test
    fun `提醒只在恰好命中阈值时触发`() {
        val hits = (1..12).filter { ToolRepetitionTracker.isReminderAt(it) }
        assertEquals(listOf(3, 5, 8), hits)
        assertFalse(ToolRepetitionTracker.isReminderAt(9))
    }

    /**
     * 三档文案互不相同（分级的前提：不能第 3 次和第 8 次同一句话），
     * 且阈值常量钉住"只升不降"的单调性。
     */
    @Test
    fun `提醒文案按次数分三档且边界值正确`() {
        val gentle = ToolRepetitionTracker.reminder("read_code_file", 3)
        val detailed = ToolRepetitionTracker.reminder("read_code_file", 5)
        val stop = ToolRepetitionTracker.reminder("read_code_file", 8)
        assertNotEquals(gentle, detailed)
        assertNotEquals(detailed, stop)
        assertNotEquals(gentle, stop)
        // 温和档：说清第 N 次、不含升级措辞
        assertTrue(gentle.contains("第 3 次"))
        assertTrue(!gentle.contains("详细提醒"))
        assertTrue(!gentle.contains("停止"))
        // 详细档：点名工具、次数、参数，出现"不要再次发起相同调用"
        assertTrue(detailed.contains("详细提醒"))
        assertTrue(detailed.contains("read_code_file"))
        assertTrue(detailed.contains("第 5 次"))
        assertTrue(detailed.contains("不要再次发起相同调用"))
        // 停手档：出现停手措辞
        assertTrue(stop.contains("停止"))
        assertTrue(stop.contains("第 8 次"))
        assertTrue(ToolRepetitionTracker.GENTLE_AT < ToolRepetitionTracker.DETAIL_AT)
        assertTrue(ToolRepetitionTracker.DETAIL_AT < ToolRepetitionTracker.STOP_AT)
    }

    /** 详细档必须引用参数指纹（模型无法把"重复"归因于"参数其实不一样"）。 */
    @Test
    fun `详细档引用参数预览`() {
        val fp = ToolRepetitionTracker.fingerprint("read_code_file", """{"path":"a.ink","line":10}""")
        assertTrue(ToolRepetitionTracker.reminder("read_code_file", 5, fp).contains(fp))
        assertTrue(ToolRepetitionTracker.reminder("read_code_file", 8, fp).contains(fp))
        // 温和档不引用参数（轻推不给细节）
        assertTrue(!ToolRepetitionTracker.reminder("read_code_file", 3, fp).contains(fp))
    }

    /** 参数指纹超长时截断并标注省略量（提醒语不能变成新的上下文负担）。 */
    @Test
    fun `参数预览截断`() {
        val longArgs = "x".repeat(ToolRepetitionTracker.ARGS_PREVIEW_MAX_CHARS + 100)
        val r = ToolRepetitionTracker.reminder("t", 5, "t($longArgs)")
        assertTrue(r.length < longArgs.length + 200)
        assertTrue(r.contains("chars)"))
    }
}
