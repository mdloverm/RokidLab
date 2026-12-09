package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「读回执抬头被写回文件」的剥离规则（[FileWorkspace.stripReadReceiptEcho]）。
 *
 * 真实事故（2026-12-07）：模型调 `read_text_file` 拿到
 * `「today-news/pages/index/index.ink」完整内容（14081 字符）：\n<script def>…`，
 * 改完逻辑后用 `edit_text_file(mode=overwrite)` 把**整段返回**写回去 ⇒ 文件首行
 * 多了一行抬头，AIUI 页面结构被污染（同批还写坏了列表容器）。
 *
 * 这组用例要锁住两件事：
 *  1. 带抬头写进来的内容，落盘时抬头**一定**被剥掉（正例）；
 *  2. 正文自己第一行就长这样时**不能**误伤（反例）——否则会把正常文档吃掉一行。
 */
class ReadReceiptEchoStripTest {

    private fun strip(content: String, fileName: String = "index.ink") =
        FileWorkspace.stripReadReceiptEcho(content, fileName)

    @Test
    fun `剥离完整内容抬头`() {
        val dirty = "「today-news/pages/index/index.ink」完整内容（14081 字符）：\n<script def>\n{}\n</script>\n"
        val (clean, stripped) = strip(dirty)
        assertTrue("带抬头的内容必须被剥离", stripped)
        assertEquals("<script def>\n{}\n</script>\n", clean)
    }

    @Test
    fun `剥离已截断抬头`() {
        val dirty = "「today-news/pages/index/index.ink」共 30000 字符，已截断为前 20000 字符：\nBODY"
        val (clean, stripped) = strip(dirty)
        assertTrue(stripped)
        assertEquals("BODY", clean)
    }

    @Test
    fun `剥离 tool_outputs 存档抬头`() {
        val dirty = "「tool_outputs/run-1/stdout.log」完整内容（12 字符）：\nhello world\n"
        val (clean, stripped) = strip(dirty, fileName = "stdout.log")
        assertTrue(stripped)
        assertEquals("hello world\n", clean)
    }

    @Test
    fun `兼容 CRLF 行尾`() {
        val dirty = "「today-news/pages/index/index.ink」完整内容（10 字符）：\r\nBODY\r\n"
        val (clean, stripped) = strip(dirty)
        assertTrue(stripped)
        assertEquals("BODY\r\n", clean)
    }

    @Test
    fun `抬头指向别的文件时不动`() {
        // 抬头里的 label 不是本次要写的文件 ⇒ 很可能是正文在"引用"这段回执格式，不能剥
        val content = "「today-news/pages/index/index.ink」完整内容（10 字符）：\nBODY"
        val (clean, stripped) = strip(content, fileName = "readme.md")
        assertFalse("抬头指向别的文件时不该剥", stripped)
        assertEquals(content, clean)
    }

    @Test
    fun `普通正文原样返回`() {
        val content = "<script def>\n{ \"description\": \"今日资讯\" }\n</script>\n"
        val (clean, stripped) = strip(content)
        assertFalse(stripped)
        assertEquals(content, clean)
    }

    @Test
    fun `首行类似抬头但格式不完整时不剥`() {
        // 不是我们回执模板的行（没有全角括号 + 字符数 + 全角冒号），一律原样
        val cases = listOf(
            "「today-news/pages/index/index.ink」完整内容：\nBODY",
            "「today-news/pages/index/index.ink」完整内容(10 字符):\nBODY",
            "「today-news/pages/index/index.ink」完整内容（十 字符）：\nBODY",
        )
        for (c in cases) {
            val (clean, stripped) = strip(c)
            assertFalse("不该剥：${c.lineSequence().first()}", stripped)
            assertEquals(c, clean)
        }
    }

    @Test
    fun `空内容与单行内容不炸`() {
        assertEquals("" to false, strip(""))
        assertEquals("BODY" to false, strip("BODY"))
        assertEquals("BODY\n" to false, strip("BODY\n"))
    }
}
