package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 宿主半插件台账纯函数单测（P2 第 2 步 B）：JSON 编解码与坏数据容错。 */
class DshHostPluginStoreTest {

    @Test
    fun `encode then parse round trip`() {
        val list = listOf(
            DshHostPluginStore.Installed("dsh-host-1a2b", "dsh-tool-image-gen", "Image Gen", "0.1.0", 100L),
            DshHostPluginStore.Installed("dsh-host-3c4d", "@scope/dsh-x", "X", "1.2.3", 200L),
        )
        val decoded = DshHostPluginStore.parse(DshHostPluginStore.encode(list))
        assertEquals(list, decoded)
    }

    @Test
    fun `parse tolerates blank garbage and partial entries`() {
        assertTrue(DshHostPluginStore.parse(null).isEmpty())
        assertTrue(DshHostPluginStore.parse("  ").isEmpty())
        assertTrue(DshHostPluginStore.parse("not json").isEmpty())
        assertTrue(DshHostPluginStore.parse("""{"plugins":[]}""").isEmpty())
        // 缺 id 或 pkgName 的条目跳过，其余保留
        val decoded = DshHostPluginStore.parse(
            """{"plugins":[
                {"id":"","pkgName":"a"},
                {"id":"dsh-host-aa","pkgName":"b"},
                {"id":"dsh-host-bb","pkgName":"c","name":"C","version":"1.0.0","installedAt":5}
            ]}""".trimIndent(),
        )
        assertEquals(2, decoded.size)
        assertEquals("b", decoded[0].pkgName)
        // name 缺失回落包名，version 缺失为空串
        assertEquals("b", decoded[0].name)
        assertEquals("", decoded[0].version)
        assertEquals("C", decoded[1].name)
        assertEquals(5L, decoded[1].installedAt)
    }
}
