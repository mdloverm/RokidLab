package com.rokidlab.phone.ai.session

import com.rokidlab.phone.ai.AgentInbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [HeadlessAgentRunner.runTurnBy] 纯 JVM 编排契约（阶段四 4a-3，2026-12-01）。
 *
 * 从 TimerScheduler.requestAgentReply 逐字搬迁的同步语义，四条硬约束：
 * ① 回复经 onReply 通道返回（onResult 只管收尾信号）；
 * ② [AgentInbox.RESULT_DEFERRED] ≠ 失败 —— 落 [HeadlessAgentRunner.TurnOutcome.deferred]，
 *   调用方据此走「任务已排队」分支而不是失败分支；
 * ③ send 同步抛异常 = 派发失败（deferred=false，error 带原因）；
 * ④ 超时**不清空已到手的回复**（onReply 与 onResult 是两条独立通道）。
 */
class HeadlessAgentRunnerTest {

    private fun req(timeoutMs: Long = HeadlessAgentRunner.DEFAULT_TIMEOUT_MS) =
        HeadlessAgentRunner.TurnRequest(prompt = "今天天气如何", timeoutMs = timeoutMs)

    @Test
    fun `正常路径 onReply 带回全文`() {
        val outcome = HeadlessAgentRunner.runTurnBy(req()) { onResult, onReply ->
            onReply("今天晴，25 度")
            onResult(true, null)
        }
        assertEquals("今天晴，25 度", outcome.reply)
        assertFalse(outcome.deferred)
        assertNull(outcome.error)
        assertTrue(outcome.hasReply)
    }

    @Test
    fun `顺延标记不丢也不算失败`() {
        val outcome = HeadlessAgentRunner.runTurnBy(req()) { onResult, _ ->
            onResult(false, AgentInbox.RESULT_DEFERRED)
        }
        assertFalse(outcome.hasReply)
        assertNull(outcome.reply)
        assertTrue(outcome.deferred)
        assertNull(outcome.error)
    }

    @Test
    fun `send 同步抛异常按派发失败处理`() {
        val outcome = HeadlessAgentRunner.runTurnBy(req()) { _, _ ->
            throw IllegalStateException("cxrL not ready")
        }
        assertFalse(outcome.hasReply)
        assertFalse(outcome.deferred)
        assertEquals("send failed: cxrL not ready", outcome.error)
    }

    @Test
    fun `等待超时返回无回复`() {
        val outcome = HeadlessAgentRunner.runTurnBy(req(timeoutMs = 50)) { _, _ ->
            // 既不 onReply 也不 onResult —— 模拟内核挂死
        }
        assertFalse(outcome.hasReply)
        assertFalse(outcome.deferred)
        assertTrue(outcome.error!!.startsWith("timeout after 50"))
    }

    @Test
    fun `超时不清空已到手的回复`() {
        // 回复先到（onReply），结果回执迟到/超时 —— 回复照旧返回。
        // 原 requestAgentReply 同语义：latch 超时后仍返回 out.get()。
        val outcome = HeadlessAgentRunner.runTurnBy(req(timeoutMs = 50)) { _, onReply ->
            onReply("回复正文先到手")
        }
        assertEquals("回复正文先到手", outcome.reply)
        assertTrue(outcome.hasReply)
        assertTrue(outcome.error!!.startsWith("timeout after 50"))
    }

    @Test
    fun `缺省参数等于 TimerScheduler 特例口径`() {
        val r = HeadlessAgentRunner.TurnRequest(prompt = "x")
        assertTrue(r.readOnlyTools)
        assertFalse(r.recordHistory)
        assertTrue(r.queueIfBusy)
        assertTrue(r.interruptOfficialFirst)
        assertTrue(r.skipTtsAudioFinished)
        assertFalse(r.showAsrResult)
        assertNull(r.turnContext)
        // 真 headless 泳道默认静默渲染面（TimerScheduler 混合泳道显式传 null）
        assertEquals(AgentTurnSurface.QUIET, r.surface)
        assertEquals(HeadlessAgentRunner.DEFAULT_TIMEOUT_MS, r.timeoutMs)
    }

    @Test
    fun `hasReply 对纯空白回复为 false`() {
        val outcome = HeadlessAgentRunner.runTurnBy(req()) { onResult, onReply ->
            onReply("   ")
            onResult(true, null)
        }
        assertFalse(outcome.hasReply)
        assertEquals("   ", outcome.reply)
    }
}
