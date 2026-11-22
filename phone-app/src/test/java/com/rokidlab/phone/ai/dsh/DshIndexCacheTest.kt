package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** dsh 索引缓存取数决策（6h 新鲜度 + etag 协商）的回归钉。 */
class DshIndexCacheTest {

    private val body = """{"format":1,"plugins":[]}"""

    @Test
    fun `无缓存必走网络`() {
        assertEquals(
            DshIndexCache.Decision.Network,
            DshIndexCache.decide(now = 1000L, lastLoadedAt = 0L, cachedBody = null, etag = null),
        )
    }

    @Test
    fun `6h 新鲜期内无 etag 直接用缓存`() {
        val last = 1000L
        assertEquals(
            DshIndexCache.Decision.Cache(body),
            DshIndexCache.decide(now = last + DshIndexCache.FRESH_MS - 1, lastLoadedAt = last, cachedBody = body, etag = null),
        )
    }

    @Test
    fun `过新鲜期走网络`() {
        val last = 1000L
        assertEquals(
            DshIndexCache.Decision.Network,
            DshIndexCache.decide(now = last + DshIndexCache.FRESH_MS, lastLoadedAt = last, cachedBody = body, etag = null),
        )
    }

    @Test
    fun `有 etag 即使新鲜期内也走协商`() {
        val last = 1000L
        assertEquals(
            DshIndexCache.Decision.Network,
            DshIndexCache.decide(now = last + 1, lastLoadedAt = last, cachedBody = body, etag = "\"abc\""),
        )
    }

    @Test
    fun `lastLoadedAt 缺席不新鲜`() {
        assertEquals(
            DshIndexCache.Decision.Network,
            DshIndexCache.decide(now = 1000L, lastLoadedAt = 0L, cachedBody = body, etag = null),
        )
    }

    @Test
    fun `缓存文件名对同一 URL 稳定且不同 URL 不同名`() {
        val a = DshIndexCache.fileName("https://cdn.dsh.so/market/index.json", ".json")
        assertEquals(a, DshIndexCache.fileName("https://cdn.dsh.so/market/index.json", ".json"))
        assertTrue(a.endsWith(".json"))
        assertTrue(
            DshIndexCache.fileName("https://other.example/index.json", ".json") !=
                DshIndexCache.fileName("https://other.example/index.json#x", ".json"),
        )
    }
}
