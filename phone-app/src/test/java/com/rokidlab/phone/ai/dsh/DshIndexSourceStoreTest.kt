package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 索引源准入校验单测。
 *
 * 关键不变式：与 McpRegistry 同源判定（https 放行、外网 http 拒绝、回环 http 放行），
 * 外加 userinfo / fragment 拒绝。这些是多语言/多页面间最容易分叉的判定，
 * 一旦分叉就是「输入框放行、加载被拒」或反过来。
 */
class DshIndexSourceStoreTest {

    @Test
    fun `https 索引地址放行`() {
        assertNull(DshIndexSourceStore.validateSourceUrl("https://example.com/dsh-plugins.json"))
    }

    @Test
    fun `带路径与查询的 https 放行`() {
        assertNull(DshIndexSourceStore.validateSourceUrl("https://cdn.example.com/index.json?format=1"))
    }

    @Test
    fun `外网明文 http 拒绝`() {
        val err = DshIndexSourceStore.validateSourceUrl("http://example.com/index.json")
        assertEquals("只支持 https 地址（明文 http 仅回环地址可用）", err)
    }

    @Test
    fun `回环 http 放行`() {
        assertNull(DshIndexSourceStore.validateSourceUrl("http://127.0.0.1:8181/index.json"))
        assertNull(DshIndexSourceStore.validateSourceUrl("http://localhost/index.json"))
    }

    @Test
    fun `userinfo 拒绝`() {
        val err = DshIndexSourceStore.validateSourceUrl("https://user:pass@example.com/index.json")
        assertEquals("索引地址不能包含 userinfo（用户名:密码@）", err)
    }

    @Test
    fun `fragment 拒绝`() {
        val err = DshIndexSourceStore.validateSourceUrl("https://example.com/index.json#section")
        assertEquals("索引地址不能包含 # fragment", err)
    }

    @Test
    fun `空白地址拒绝`() {
        assertEquals("地址不能为空", DshIndexSourceStore.validateSourceUrl("   "))
    }

    @Test
    fun `非 http scheme 拒绝`() {
        val err = DshIndexSourceStore.validateSourceUrl("ftp://example.com/index.json")
        assertEquals("索引地址只支持 http/https", err)
    }

    @Test
    fun `前后空格被裁剪后放行`() {
        assertNull(DshIndexSourceStore.validateSourceUrl("  https://example.com/index.json  "))
    }

    // ---- 内置默认源 ----

    @Test
    fun `默认源自身能通过准入校验`() {
        // 自洽性：种子进得来，不能被自己页面的一把锁拒之门外。
        assertNull(DshIndexSourceStore.validateSourceUrl(DshIndexSourceStore.DEFAULT_SOURCE_URL))
        assertEquals(1, DshIndexSourceStore.DEFAULT_SOURCES.size)
    }

    @Test
    fun `首次进入种子默认源`() {
        val got = DshIndexSourceStore.resolveLoaded(fileExists = false, parsed = null)
        assertEquals(listOf(DshIndexSourceStore.DEFAULT_SOURCE_URL), got.map { it.url })
    }

    @Test
    fun `用户清空后不再自动加回默认源`() {
        val got = DshIndexSourceStore.resolveLoaded(fileExists = true, parsed = emptyList())
        assertEquals(emptyList<String>(), got.map { it.url })
    }

    @Test
    fun `配置损坏回落默认源`() {
        val got = DshIndexSourceStore.resolveLoaded(fileExists = true, parsed = null)
        assertEquals(listOf(DshIndexSourceStore.DEFAULT_SOURCE_URL), got.map { it.url })
    }

    @Test
    fun `已有用户源时不被默认源污染`() {
        val user = DshIndexSourceStore.DshIndexSource(url = "https://example.com/own-index.json")
        val got = DshIndexSourceStore.resolveLoaded(fileExists = true, parsed = listOf(user))
        assertEquals(listOf("https://example.com/own-index.json"), got.map { it.url })
    }
}
