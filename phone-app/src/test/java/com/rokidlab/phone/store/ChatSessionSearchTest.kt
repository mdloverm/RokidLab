package com.rokidlab.phone.store

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChatSessionStore.matchesSearch] 会话级搜索契约（对齐 dsh session-search）。
 *
 * 搜索退化不会崩，只会让用户"搜不到明明存在的对话"——所以把三个判定维度
 * （标题/预览/正文）和大小写/空查询语义用用例钉住。
 */
class ChatSessionSearchTest {

    private fun meta(title: String = "Q3财报分析", preview: String = "我：帮我查一下财报") =
        ChatSessionMeta(
            id = "s1",
            title = title,
            preview = preview,
            createdAt = 0L,
            updatedAt = 0L,
            messageCount = 2,
        )

    @Test
    fun `空查询命中全部`() {
        assertTrue(ChatSessionStore.matchesSearch(meta(), emptyList(), ""))
        assertTrue(ChatSessionStore.matchesSearch(meta(), emptyList(), "   "))
    }

    @Test
    fun `标题命中`() {
        assertTrue(ChatSessionStore.matchesSearch(meta(title = "冒泡排序实现"), emptyList(), "冒泡"))
    }

    @Test
    fun `预览命中`() {
        assertTrue(ChatSessionStore.matchesSearch(meta(preview = "我：查天气"), emptyList(), "天气"))
    }

    @Test
    fun `正文命中`() {
        assertTrue(ChatSessionStore.matchesSearch(meta(), listOf("第一句", "营业额同比增长 30%"), "营业额"))
    }

    @Test
    fun `大小写不敏感`() {
        assertTrue(ChatSessionStore.matchesSearch(meta(title = "Kotlin Coroutines"), emptyList(), "kotlin"))
        assertTrue(ChatSessionStore.matchesSearch(meta(), listOf("DeepSeek API"), "deepseek"))
    }

    @Test
    fun `不匹配时返回假`() {
        assertFalse(ChatSessionStore.matchesSearch(meta(), listOf("无关内容"), "足球"))
    }

    @Test
    fun `查询词带空格按去空白后匹配`() {
        assertTrue(ChatSessionStore.matchesSearch(meta(), emptyList(), "  Q3  "))
    }
}
