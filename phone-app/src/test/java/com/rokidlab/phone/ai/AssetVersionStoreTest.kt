package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 版本快照纯逻辑契约测试（2026-12-18）。
 * 回滚/裁剪是"改坏了能不能退回去"的命门，锁在纯函数上。
 */
class AssetVersionStoreTest {

    private fun ver(v: Int) = AssetVersionStore.Version(v, v.toLong(), "note-$v", "content-$v")

    @Test
    fun `版本链裁剪只留最新N版且保序`() {
        val all = (1..10).map { ver(it) }
        val kept = AssetVersionStore.trimVersions(all)
        assertEquals(AssetVersionStore.MAX_VERSIONS, kept.size)
        assertEquals(6, kept.first().v)
        assertEquals(10, kept.last().v)
        assertEquals((6..10).toList(), kept.map { it.v })
    }

    @Test
    fun `裁剪对乱序输入也能归一`() {
        val shuffled = listOf(ver(3), ver(1), ver(2), ver(5), ver(4))
        val kept = AssetVersionStore.trimVersions(shuffled)
        assertEquals((1..5).toList(), kept.map { it.v })
    }

    @Test
    fun `版本数未超限原样保留`() {
        val few = listOf(ver(1), ver(2))
        assertEquals(2, AssetVersionStore.trimVersions(few).size)
    }

    @Test
    fun `key安全化稳定且保留箭头`() {
        assertEquals("search_web→send_ai_text", AssetVersionStore.sanitize("search_web→send_ai_text"))
        assertEquals("a_b_c.d", AssetVersionStore.sanitize("a b/c.d"))
    }
}
