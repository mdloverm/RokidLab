package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DshCategorySupport：16 类官方分类的图标/本地化名映射（2026-11-23 分类图标改版）。
 * 判据对齐 dshfind 大索引实测分布（13152 条全落 16 类，条数降序见 ICONS 注释）。
 */
class DshCategorySupportTest {

    @Test
    fun `sixteen official categories have icons and labels`() {
        val keys = listOf(
            "knowledge", "office", "appearance", "files", "web", "connect", "ai", "dev",
            "creator", "runtime", "security", "finance", "interface", "client", "life", "desktop",
        )
        keys.forEach { key ->
            assertTrue("[$key] 应有专属图标", DshCategorySupport.icon(key) != null)
            assertTrue("[$key] 应有本地化名", DshCategorySupport.labelRes(key) != null)
            assertTrue("[$key] 应被收录", DshCategorySupport.isKnown(key))
        }
    }

    @Test
    fun `unknown or missing category falls back`() {
        assertNull(DshCategorySupport.icon("not-a-key"))
        assertNull(DshCategorySupport.icon(null))
        assertNull(DshCategorySupport.labelRes("not-a-key"))
        assertNull(DshCategorySupport.labelRes(null))
        assertFalse(DshCategorySupport.isKnown("not-a-key"))
    }

    @Test
    fun `all sixteen icons are distinct`() {
        val keys = listOf(
            "knowledge", "office", "appearance", "files", "web", "connect", "ai", "dev",
            "creator", "runtime", "security", "finance", "interface", "client", "life", "desktop",
        )
        assertTrue(keys.map { DshCategorySupport.icon(it) }.toSet().size == 16)
    }
}
