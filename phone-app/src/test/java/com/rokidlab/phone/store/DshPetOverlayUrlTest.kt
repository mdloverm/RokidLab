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
}
