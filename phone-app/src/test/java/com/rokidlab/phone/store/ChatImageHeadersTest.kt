package com.rokidlab.phone.store

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 气泡图片请求的 UA 护栏（2026-11-06 真机取证）。
 *
 * 背景：`show_image` 的配图在眼镜端显示、手机气泡却显示「图片加载失败」。
 * 同一 URL 用手机侧 curl 实测：OkHttp 默认 UA（okhttp/4.x）→ 403，
 * 换成应用标识 / Dalvik / 浏览器 UA → 200；眼镜端走 HttpURLConnection
 * （Android 默认 UA）故能成功。这里只锁"请求构造"这一层，不联网。
 */
class ChatImageHeadersTest {

    private val sampleUrl =
        "https://upload.wikimedia.org/wikipedia/commons/c/c2/Giant_Wild_Goose-Pagoda.jpg"

    @Test
    fun `图片请求必须带显式应用 UA`() {
        val req = buildImageRequest(sampleUrl)
        assertEquals(IMAGE_USER_AGENT, req.header("User-Agent"))
        assertEquals(sampleUrl, req.url.toString())
    }

    @Test
    fun `UA 不得回落为 OkHttp 库默认值`() {
        val ua = buildImageRequest(sampleUrl).header("User-Agent")
        assertTrue("缺少 UA 会让 upload.wikimedia.org 返回 403", !ua.isNullOrBlank())
        assertFalse(ua.orEmpty().startsWith("okhttp/", ignoreCase = true))
        assertTrue(ua.orEmpty().startsWith("RokidLab/"))
    }

    @Test
    fun `对照 裸 Request 拿不到显式 UA 证明上面断言真能抓到退化`() {
        // OkHttp 的默认 UA 是发送时由 BridgeInterceptor 补的，Request 上取不到。
        // 若哪天 buildImageRequest 漏掉 .header(...)，用例 1/2 会立刻变红。
        val bare = Request.Builder().url(sampleUrl).build()
        assertNull(bare.header("User-Agent"))
    }

    @Test
    fun `任意图片 URL 都走同一构造入口且 URL 不被改写`() {
        listOf(
            sampleUrl,
            "https://img2.kuwo.cn/star/albumcover/800/s4s5/78/2871279872.jpg",
            "https://example.com/pic?q=1&x=2",
        ).forEach { url ->
            val req = buildImageRequest(url)
            assertEquals(IMAGE_USER_AGENT, req.header("User-Agent"))
            assertEquals(url, req.url.toString())
        }
    }
}
