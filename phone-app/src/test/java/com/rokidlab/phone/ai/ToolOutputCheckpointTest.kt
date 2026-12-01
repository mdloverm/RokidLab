package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolOutputCheckpoint] 工具输出压缩存档契约（3b 补齐版，2026-12-01）。
 *
 * 契约核心：① 未超限原样回填（null）；② 超限 = 头+尾双预览 + 存档引用，
 * 模型可按文件名回读中段；③ 文件名确定性（工具名消毒 + 注入序号）；
 * ④ 存档全文与 raw 逐字节一致（信息不丢是本次升级的底线）。
 */
class ToolOutputCheckpointTest {

    @Test
    fun `未超限返回 null 原样回填`() {
        assertNull(ToolOutputCheckpoint.prepare("正常工具返回", "run_shell", seq = 1))
        // 恰好等于上限也不截断（与改造前行为分界一致）
        assertNull(ToolOutputCheckpoint.prepare("x".repeat(4000), "t", seq = 1))
    }

    @Test
    fun `超限产出头尾双预览加存档引用`() {
        val raw = "HEAD".repeat(400) + "M".repeat(6000) + "TAIL".repeat(80) // 1600+6000+320=7920
        val c = ToolOutputCheckpoint.prepare(raw, "run_shell", seq = 7)!!
        // 头部预览在开头
        assertTrue(c.message.startsWith("H"))
        // 尾部预览在存档引用之前
        assertTrue(c.message.contains("（以上为结尾"))
        assertTrue(c.message.indexOf("TAIL") < c.message.indexOf("已存档"))
        // 存档引用带 scope 指引与文件名
        assertTrue(c.message.contains("tool_outputs/out-run_shell-7.txt"))
        assertTrue(c.message.contains("read_text_file"))
        // 全文逐字节保留（信息不丢）
        assertEquals(raw, c.fullText)
        assertEquals(raw.length, c.rawLength)
        // 预览显著小于全文（上下文瘦身的目标）
        assertTrue(c.message.length < raw.length / 2)
    }

    @Test
    fun `略超限时尾部为空不重复展示`() {
        // 1700 字符：超 maxChars=1600 但 ≤ head+tail（1740）⇒ tail 段与 head 相接，
        // 不出现「以上为结尾」段，避免重复展示同一段内容
        val raw = "a".repeat(1700)
        val c = ToolOutputCheckpoint.prepare(raw, "t", seq = 1, maxChars = 1600)!!
        // tail 与 head 相接时（total ≤ head+tail）不出现「以上为结尾」段，避免重复展示
        assertTrue(!c.message.contains("以上为结尾"))
        assertTrue(c.message.contains("全文共 1700 字符"))
    }

    @Test
    fun `文件名确定性且消毒`() {
        assertEquals("out-read_text_file-3.txt", ToolOutputCheckpoint.fileNameFor("read_text_file", 3))
        assertEquals("out-run_shell-1.txt", ToolOutputCheckpoint.fileNameFor("run_shell", 1))
        // 特殊字符消毒成下划线；空名兜底 "tool"
        assertEquals("out-a_b-2.txt", ToolOutputCheckpoint.fileNameFor("a/b", 2))
        assertEquals("out-tool-4.txt", ToolOutputCheckpoint.fileNameFor("   ", 4))
    }

    @Test
    fun `自定义阈值生效`() {
        val raw = "b".repeat(100)
        val c = ToolOutputCheckpoint.prepare(raw, "t", seq = 1, maxChars = 50, headChars = 20, tailChars = 10)!!
        assertTrue(c.message.startsWith("bbbbbbbbbbbbbbbbbbbb"))
        assertEquals(raw, c.fullText)
        assertTrue(c.message.contains("全文共 100 字符"))
    }

    // ===== 3c 子代理两侧出口的参数组合契约（子代理经 checkpointOut 调用，形状在此锁定）=====

    @Test
    fun `子代理内层输出组合是纯增量`() {
        // 内层工具输出：maxChars=headChars=6000（与改造前盲切同预算）+尾 240
        // ⇒ 与改造前相比模型不少看任何字符，只多看尾部 + 存档可回读
        val raw = "H".repeat(6000) + "M".repeat(500) + "TAIL-TAIL"
        val c = ToolOutputCheckpoint.prepare(
            raw, "search_web", seq = 1,
            maxChars = 6000, headChars = 6000, tailChars = ToolOutputCheckpoint.DEFAULT_TAIL_CHARS,
        )!!
        assertTrue(c.message.startsWith("HHHH"))
        assertTrue("改造前尾部报错区直接丢失，升级后必须保留", c.message.contains("TAIL-TAIL"))
        assertTrue(c.message.contains("tool_outputs/out-search_web-1.txt"))
        assertEquals(raw, c.fullText)
    }

    @Test
    fun `子代理结论组合保两头且交叉文本更短`() {
        // 结论回传：maxChars=3000（上限不变），头 2400（结论区）+ 尾 300（依据/来源区）
        // ⇒ 旧盲切把结尾的依据/来源切掉且原文丢失；新组合两头都保、全文可回读
        val answer = "结".repeat(2800) + "据".repeat(400) // 3200 > 3000
        val c = ToolOutputCheckpoint.prepare(
            answer, "research_subtask", seq = 1,
            maxChars = 3000, headChars = 2400, tailChars = 300,
        )!!
        assertTrue(c.message.startsWith("结"))
        assertTrue("依据/来源按系统提示词列在结尾，必须保住", c.message.contains("据据据"))
        assertTrue(c.message.contains("tool_outputs/out-research_subtask-1.txt"))
        // 交叉文本比旧盲切（3000+省略号）还短 —— 省上下文的目标不回退
        assertTrue(c.message.length < 3000)
        assertEquals(answer, c.fullText)
    }
}
