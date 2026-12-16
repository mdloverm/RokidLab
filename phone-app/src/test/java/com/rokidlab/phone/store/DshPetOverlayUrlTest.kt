package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 B 时序回归（2026-11-25 真机 bug）：clientJs 先就位触发 loadClient（端口 null），
 * 端口随后就位但旧 reloadKey 只含 clientPath ⇒ 永不重载 ⇒ 宠物拿不到宿主端配置。
 * 这两条纯函数不变式锁住「端口变化必然改变重载键」+「有端口必带 proxyPort」。
 */
class DshPetOverlayUrlTest {

    @Test
    fun `null port loads host without proxy param - fail closed`() {
        val url = overlayHostUrl(null)
        assertEquals("file:///android_asset/dsh_host/host.html?mode=overlay", url)
        assertTrue(!url.contains("proxyPort"))
    }

    @Test
    fun `real port is appended as proxyPort param`() {
        val url = overlayHostUrl(38621)
        assertTrue(url.contains("&proxyPort=38621"))
        assertTrue(url.startsWith("file:///android_asset/dsh_host/host.html?mode=overlay"))
    }

    @Test
    fun `reload key changes when port becomes ready - guarantees re-loadClient`() {
        val before = overlayReloadKey("/mnt/lab/client.js", null)
        val after = overlayReloadKey("/mnt/lab/client.js", 38621)
        assertNotEquals("端口就位必须改变重载键，否则 AndroidView.update 不会重载", before, after)
    }

    @Test
    fun `reload key stable for same path and port`() {
        assertEquals(
            overlayReloadKey("/mnt/lab/client.js", 38621),
            overlayReloadKey("/mnt/lab/client.js", 38621),
        )
    }

    @Test
    fun `reload key changes when client path changes`() {
        assertNotEquals(
            overlayReloadKey("/a/client.js", 38621),
            overlayReloadKey("/b/client.js", 38621),
        )
    }

    // ── 2026-12-16 位置记忆：/state 前缀解析 + 从 /config 代理响应解出覆盖层宠物 id ──

    private fun cfgProxyResponse(json: String): String {
        val b64 = java.util.Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return "{\"ok\":true,\"status\":200,\"contentType\":\"application/json\",\"bodyBase64\":\"$b64\"}"
    }

    @Test
    fun `state route prefix strips state suffix and keeps query off`() {
        assertEquals("/dsh-pet-7340", stateRoutePrefix("http://127.0.0.1:39431/dsh-pet-7340/state?since=12&timeout=1000"))
        assertEquals("/dsh-pet-7340", stateRoutePrefix("http://127.0.0.1:39431/dsh-pet-7340/state"))
        assertEquals(null, stateRoutePrefix("http://127.0.0.1:39431/dsh-pet-7340/config"))
        assertEquals(null, stateRoutePrefix("http://127.0.0.1:39431/dsh-pet-7340/state/extra"))
        assertEquals(null, stateRoutePrefix("not a url"))
    }

    @Test
    fun `overlay pet id prefers web visible pet over desktop only`() {
        val cfg = """
            {"main":{"pets":[
              {"id":"desk","display":"desktop"},
              {"id":"main","display":"web"}
            ]}}
        """.trimIndent()
        assertEquals("main", resolveOverlayPetId(cfgProxyResponse(cfg)))
    }

    @Test
    fun `overlay pet id falls back to first pet when none web visible`() {
        val cfg = """{"main":{"pets":[{"id":"only","display":"desktop"}]}}"""
        assertEquals("only", resolveOverlayPetId(cfgProxyResponse(cfg)))
    }

    @Test
    fun `overlay pet id rejects failed proxy response`() {
        assertEquals(null, resolveOverlayPetId("{\"ok\":false,\"error\":\"boom\"}"))
    }

    // ── 2026-12-16 桌宠配置页修复：子资源路径提取 / 业务成功判定 / 保存重载触发 ──

    @Test
    fun `asset path extracts dsh route from file url with query`() {
        assertEquals("/dsh-pet-7340/logo?v=1", dshLoopbackAssetPath("file:///dsh-pet-7340/logo?v=1"))
        assertEquals("/dsh-pet-7340/state?since=1&timeout=1000", dshLoopbackAssetPath("file:///dsh-pet-7340/state?since=1&timeout=1000"))
        // 百分号编码的字体路径必须原样保留
        assertEquals(
            "/dsh-pet-7340/font/%E4%B8%8A%E9%A6%96.ttf",
            dshLoopbackAssetPath("file:///dsh-pet-7340/font/%E4%B8%8A%E9%A6%96.ttf"),
        )
    }

    @Test
    fun `asset path ignores host page and non file schemes`() {
        assertEquals(null, dshLoopbackAssetPath("file:///android_asset/dsh_host/host.html?mode=config"))
        assertEquals(null, dshLoopbackAssetPath("http://127.0.0.1:39431/dsh-pet-7340/logo"))
        assertEquals(null, dshLoopbackAssetPath("https://example.com/dsh-pet-7340/logo"))
        assertEquals(null, dshLoopbackAssetPath("file:///other/logo.png"))
        assertEquals(null, dshLoopbackAssetPath("not a url"))
    }

    @Test
    fun `parse loopback asset decodes body and keeps status`() {
        val raw = cfgProxyResponse("""{"ok":true}""")
        val asset = parseLoopbackAsset(raw)!!
        assertEquals(200, asset.status)
        assertEquals("application/json", asset.contentType)
        assertEquals("""{"ok":true}""", String(asset.bytes, Charsets.UTF_8))
        val notFound = parseLoopbackAsset(
            "{\"ok\":true,\"status\":404,\"contentType\":\"text/plain\",\"bodyBase64\":\"" +
                java.util.Base64.getEncoder().encodeToString("missing".toByteArray()) + "\"}",
        )!!
        assertEquals(404, notFound.status)
        assertEquals("missing", String(notFound.bytes, Charsets.UTF_8))
        assertEquals(null, parseLoopbackAsset("{\"ok\":false,\"error\":\"boom\"}"))
        assertEquals(null, parseLoopbackAsset("garbage"))
    }

    @Test
    fun `business ok requires http 200 and inner ok not false`() {
        assertTrue(loopbackBusinessOk(cfgProxyResponse("""{"ok":true,"x":0.5}""")))
        // PUT /config 的成功体是合并后的配置（没有 ok 字段）→ 也算成功
        assertTrue(loopbackBusinessOk(cfgProxyResponse("""{"main":{"pets":[]}}""")))
        // 业务失败也是 HTTP 200 + ok:false（旧实现只看外层会误判成功）
        assertEquals(false, loopbackBusinessOk(cfgProxyResponse("""{"ok":false,"reason":"bad-request"}""")))
        assertEquals(
            false,
            loopbackBusinessOk("{\"ok\":true,\"status\":404,\"bodyBase64\":\"" +
                java.util.Base64.getEncoder().encodeToString("x".toByteArray()) + "\"}"),
        )
        assertEquals(false, loopbackBusinessOk("{\"ok\":false,\"error\":\"boom\"}"))
    }

    @Test
    fun `inner preview exposes business failure body for logs`() {
        val res = cfgProxyResponse("""{"ok":false,"reason":"bad-request","message":"surface 必填"}""")
        val preview = loopbackInnerPreview(res)
        assertTrue(preview.contains("status=200"))
        assertTrue(preview.contains("surface 必填"))
    }

    @Test
    fun `pet config mutations trigger overlay reload only for writes`() {
        assertTrue(isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/config", "PUT"))
        assertTrue(isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/config", "POST"))
        assertTrue(isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/pet-config", "POST"))
        assertTrue(isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/pet-avatar?root=x", "POST"))
        assertEquals(false, isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/config", "GET"))
        assertEquals(false, isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/state", "POST"))
        assertEquals(false, isPetConfigMutation("http://127.0.0.1:39431/dsh-pet-7340/position?pet=main", "POST"))
        assertTrue(isPetConfigMutation("http://localhost:39431/dsh-pet-7340/config?force=1", "PUT"))
    }

    @Test
    fun `file chooser mime narrows image accept list`() {
        assertEquals("image/*", fileChooserMimeType(listOf("image/png", "image/jpeg", "image/webp", "image/gif")))
        assertEquals("image/*", fileChooserMimeType(listOf("image/png,image/jpeg")))
        assertEquals("video/*", fileChooserMimeType(listOf("video/mp4")))
        assertEquals("*/*", fileChooserMimeType(emptyList()))
        assertEquals("*/*", fileChooserMimeType(null))
        assertEquals("*/*", fileChooserMimeType(listOf("image/png", "application/pdf")))
    }
}
