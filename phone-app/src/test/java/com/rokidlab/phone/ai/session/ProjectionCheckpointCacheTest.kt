package com.rokidlab.phone.ai.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * C-M7：投影 checkpoint 持久缓存 roundtrip。
 * drive 出状态 → checkpoint → save → 新注册表 load → restore 播种 → 状态等值；
 * 坏文件/坏行的鲁棒性与 cached listing 一并钉住。
 */
class ProjectionCheckpointCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private data class Ev(val seq: Long, val n: Int)

    private fun newRegistry(): ProjectionRegistry<Ev> {
        val reg = ProjectionRegistry<Ev> { it.seq }
        reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "counter",
                stateVersion = 1,
                init = { _, _ -> 0 },
                apply = { s, e -> s + e.n },
                view = { s -> s },
                parseState = { it as? Int },
            ),
        )
        return reg
    }

    @Test
    fun `save load roundtrip seeds a fresh registry to the driven state`() {
        val dir = ProjectionCheckpointCache.dirFor(tmp.newFolder())
        val cache = ProjectionCheckpointCache(dir)

        val reg = newRegistry()
        reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "counter",
                stateVersion = 1,
                init = { _, _ -> 0 },
                apply = { s, e -> s + e.n },
                view = { s -> s },
                parseState = { it as? Int },
            ),
        )
        reg.drive("s1", Ev(1, 3))
        reg.drive("s1", Ev(2, 4))
        val rows = reg.checkpoint("s1")
        assertEquals(1, rows["counter"]!!.ver)
        assertEquals(2L, rows["counter"]!!.seq)
        cache.save("s1", rows)

        // 冷读侧：全新注册表 + 缓存行 → restore 播种（无尾部事件，baseSeq = lastSeq + 1）
        val reg2 = newRegistry()
        reg2.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "counter",
                stateVersion = 1,
                init = { _, _ -> 0 },
                apply = { s, e -> s + e.n },
                view = { s -> s },
                parseState = { it as? Int },
            ),
        )
        val loaded = cache.load("s1")
        assertNotNull(loaded)
        val result = reg2.restore(loaded!!, emptyList(), baseSeq = 3L)
        assertEquals(2L, result.snapshot.asOfSeq)
        assertEquals(7, result.snapshot.values["counter"])
        // restore 是纯冷读：不写回 live cells（snapshot 照常出值），刷新行在 result.checkpoint
        assertEquals(7, result.checkpoint["counter"]!!.value)
        assertEquals(2L, result.checkpoint["counter"]!!.seq)
    }

    @Test
    fun `missing file loads null and corrupt file loads null`() {
        val dir = ProjectionCheckpointCache.dirFor(tmp.newFolder())
        val cache = ProjectionCheckpointCache(dir)
        assertNull(cache.load("absent"))

        ProjectionCheckpointCache.fileFor(dir, "broken").parentFile?.mkdirs()
        ProjectionCheckpointCache.fileFor(dir, "broken").writeText("{not json")
        assertNull(cache.load("broken"))

        ProjectionCheckpointCache.fileFor(dir, "wrongver").writeText("""{"v":99,"rows":[]}""")
        assertNull(cache.load("wrongver"))
    }

    @Test
    fun `bad rows are skipped and good rows survive in the same file`() {
        val dir = ProjectionCheckpointCache.dirFor(tmp.newFolder())
        val cache = ProjectionCheckpointCache(dir)
        ProjectionCheckpointCache.fileFor(dir, "mixed").parentFile?.mkdirs()
        ProjectionCheckpointCache.fileFor(dir, "mixed").writeText(
            """{"v":1,"rows":[
                {"key":"counter","ver":1,"seq":5,"value":12},
                {"key":"norow","ver":1},
                {"key":42,"ver":1,"seq":1,"value":1},
                {"key":"ok2","ver":2,"seq":6,"value":true}
            ]}""",
        )
        val rows = cache.load("mixed")!!
        // 两个合法行（counter、ok2）存活；坏行（缺字段 / key 非字符串）跳过
        assertEquals(2, rows.size)
        assertEquals(5L, rows["counter"]!!.seq)
        assertEquals(12, rows["counter"]!!.value)
        assertEquals(2, rows["ok2"]!!.ver)
    }

    @Test
    fun `cachedSessionIds lists sorted session ids`() {
        val dir = ProjectionCheckpointCache.dirFor(tmp.newFolder())
        val cache = ProjectionCheckpointCache(dir)
        val reg = newRegistry()
        reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "counter",
                stateVersion = 1,
                init = { _, _ -> 0 },
                apply = { s, e -> s + e.n },
                view = { s -> s },
                parseState = { it as? Int },
            ),
        )
        reg.drive("b", Ev(1, 1))
        reg.drive("a", Ev(1, 1))
        cache.save("b", reg.checkpoint("b"))
        cache.save("a", reg.checkpoint("a"))
        assertEquals(listOf("a", "b"), cache.cachedSessionIds())
        assertTrue(cache.load("a")!!.containsKey("counter"))
    }
}
