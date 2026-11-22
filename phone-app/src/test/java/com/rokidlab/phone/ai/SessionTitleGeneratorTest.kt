package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SessionTitleGenerator] 纯函数契约（对齐 dsh session-titles）。
 *
 * 标题生成是"锦上添花"的后处理，失败静默降级——因此真正需要钉住的是
 * **输出清洗**（模型偶尔加引号/前缀/围栏/超长）和**输入截断**（不让标题成本失控），
 * 这两处一旦退化不会报错，只会让用户看到一堆"标题：""\"…\""垃圾标题。
 */
class SessionTitleGeneratorTest {

    @Test
    fun `普通标题原样返回`() {
        assertEquals("查询Q3财报", SessionTitleGenerator.clean("查询Q3财报"))
    }

    @Test
    fun `剥掉标题前缀与包裹引号`() {
        assertEquals("冒泡排序实现", SessionTitleGenerator.clean("标题：冒泡排序实现"))
        assertEquals("冒泡排序实现", SessionTitleGenerator.clean("\"冒泡排序实现\""))
        assertEquals("冒泡排序实现", SessionTitleGenerator.clean("Title: 冒泡排序实现"))
    }

    @Test
    fun `只取第一行剥掉代码围栏`() {
        assertEquals("天气查询", SessionTitleGenerator.clean("```\n天气查询\n别的内容"))
        assertEquals("天气查询", SessionTitleGenerator.clean("天气查询\n解释：这是标题"))
    }

    @Test
    fun `空白与默认标记视为无标题`() {
        assertNull(SessionTitleGenerator.clean("   "))
        assertNull(SessionTitleGenerator.clean("\n\n```\n"))
        assertNull(SessionTitleGenerator.clean("新对话"))
    }

    @Test
    fun `超长标题截断到上限并带省略号`() {
        val long = "一".repeat(50)
        val out = SessionTitleGenerator.clean(long)
        assertEquals(SessionTitleGenerator.TITLE_MAX, out?.length)
        assertTrue(out!!.endsWith("…"))
    }

    @Test
    fun `prompt 含用户与AI输入且明确输出格式约束`() {
        val prompt = SessionTitleGenerator.buildPrompt("帮我查Q3财报", "好的，正在查")
        assertTrue(prompt.contains("帮我查Q3财报"))
        assertTrue(prompt.contains("好的，正在查"))
        assertTrue(prompt.contains("不要引号"))
        assertTrue(prompt.contains("不超过"))
    }

    @Test
    fun `prompt 把超长输入截断`() {
        val huge = "测".repeat(5000)
        val prompt = SessionTitleGenerator.buildPrompt(huge, "")
        // 输入上限 900：prompt 里不可能出现完整 5000 字
        assertTrue(prompt.length < 3000)
        assertNull(SessionTitleGenerator.clean(""))
    }
}
