package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LongTaskNotifier] 的判定与格式化单测（纯 JVM）。
 *
 * 判定三条件（耗时 / 前后台 / 成败）逐条正反验证；formatDuration 锁
 * `m:ss` / `h:mm:ss` 的语言无关格式（通知正文与眼镜摘要共用）。
 */
class LongTaskNotifierTest {

    // ── shouldNotify：三条件缺一不可 ──

    @Test
    fun `long background success notifies`() {
        assertTrue(LongTaskNotifier.shouldNotify(61_000, appInForeground = false, success = true))
    }

    @Test
    fun `short duration does not notify`() {
        // 阈值以下（59.9s）不算长任务 —— 闲聊轮通知是骚扰
        assertFalse(LongTaskNotifier.shouldNotify(LongTaskNotifier.THRESHOLD_MS - 1, false, true))
    }

    @Test
    fun `exactly at threshold notifies`() {
        assertTrue(LongTaskNotifier.shouldNotify(LongTaskNotifier.THRESHOLD_MS, false, true))
    }

    @Test
    fun `foreground does not notify`() {
        // 前台用户正盯着聊天窗口，回复流式可见
        assertFalse(LongTaskNotifier.shouldNotify(120_000, appInForeground = true, success = true))
    }

    @Test
    fun `failed turn does not notify`() {
        // 失败轮的错误已由失败气泡/状态行给出，完成通知只认成功
        assertFalse(LongTaskNotifier.shouldNotify(120_000, false, success = false))
    }

    // ── formatDuration：语言无关的 m:ss / h:mm:ss ──

    @Test
    fun `formats under an hour`() {
        assertEquals("0:59", LongTaskNotifier.formatDuration(59_000))
        assertEquals("1:00", LongTaskNotifier.formatDuration(60_000))
        assertEquals("5:25", LongTaskNotifier.formatDuration(325_000))
    }

    @Test
    fun `formats over an hour`() {
        assertEquals("1:00:00", LongTaskNotifier.formatDuration(3_600_000))
        assertEquals("1:02:03", LongTaskNotifier.formatDuration(3_723_000))
    }

    @Test
    fun `zero duration`() {
        assertEquals("0:00", LongTaskNotifier.formatDuration(0))
    }
}
