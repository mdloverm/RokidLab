package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    private fun source(anchor: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val direct = File(dir, anchor)
            if (direct.isFile) return direct.readText()
            val nested = File(dir, "phone-app/src/main/$anchor")
            if (nested.isFile) return nested.readText()
            dir = dir.parentFile
        }
        error("cannot locate $anchor")
    }

    @Test
    fun `解析失败的 200 不写缓存 坏正文不配 304`() {
        val ui = source("java/com/rokidlab/phone/store/PluginCenterPage.kt")
        val start = ui.indexOf("private suspend fun loadIndexUrl")
        val end = ui.indexOf("\n    }", start)
        assertTrue("找不到 loadIndexUrl", start >= 0 && end > start)
        val fn = ui.substring(start, end)
        assertTrue("200 解析失败必须清缓存", fn.contains("parsed is DshPluginIndex.Result.Invalid"))
        assertTrue("Invalid 分支必须 purge", fn.contains("DshIndexCache.purge(ctx, url)"))
        assertTrue("有 etag 时先验证本地正文", fn.contains("DshPluginIndex.parse(cached) is DshPluginIndex.Result.Invalid"))

        val cache = source("java/com/rokidlab/phone/ai/dsh/DshIndexCache.kt")
        val w = cache.substring(cache.indexOf("fun write("), cache.indexOf("fun purge("))
        assertTrue("写正文前先撤旧 etag，避免新正文配旧协商头",
            w.indexOf("etagFile(ctx, url).delete()") < w.indexOf("writeTextFileAtomically(bodyFile"))
        assertTrue("etag 也走原子写", w.contains("writeTextFileAtomically(etagFile"))
    }
}
