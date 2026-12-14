package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-C：元数据负缓存必须有 TTL，临时网络失败不能把插件永久钉成 UNKNOWN。 */
class DshPluginMetaCacheNegativeTtlTest {

    @Test
    fun `正缓存永不过期`() {
        val meta = DshPluginMetaCache.Meta(description = "some package", at = 1L)
        assertFalse(DshPluginMetaCache.isExpired(meta, now = Long.MAX_VALUE))
    }

    @Test
    fun `负缓存 TTL 内有效 超时后失效`() {
        val at = 10_000L
        val meta = DshPluginMetaCache.Meta(at = at)
        assertFalse("TTL 内不重复拉", DshPluginMetaCache.isExpired(meta, now = at + 1L))
        assertFalse("边界前一毫秒仍有效",
            DshPluginMetaCache.isExpired(meta, now = at + DshPluginMetaCache.NEGATIVE_TTL_MS - 1))
        assertTrue("TTL 到点可重试",
            DshPluginMetaCache.isExpired(meta, now = at + DshPluginMetaCache.NEGATIVE_TTL_MS))
    }

    @Test
    fun `老格式无时间戳的负缓存按过期处理`() {
        assertTrue(DshPluginMetaCache.isExpired(DshPluginMetaCache.Meta(), now = 1L))
    }
}
