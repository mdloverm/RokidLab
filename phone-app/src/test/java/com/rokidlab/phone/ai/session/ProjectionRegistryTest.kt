package com.rokidlab.phone.ai.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ProjectionRegistry 机制引擎单测（阶段 C 第一批，2026-11-24）。
 * 判据全部来自官方 `session/session-projection/src/index.ts` 契约（HEAD 4b399c39）。
 */
class ProjectionRegistryTest {

    /** 测试事件：seq 由注册表 seqOf 读。 */
    private class Ev(val seq: Long, val kind: String)

    private fun registry() = ProjectionRegistry<Ev> { it.seq }

    /** 带 wire view 的标准计数单元：init 0，`inc` +1，view = "key:state"。 */
    private fun def(key: String, version: Int): ProjectionRegistry.Definition<Int, Ev> =
        ProjectionRegistry.Definition(
            key = key, stateVersion = version,
            init = { _, _ -> 0 },
            apply = { s, e -> if (e.kind == "inc") s + 1 else s },
            view = { s -> key + ":" + s },
        )

    // ── 注册契约 ─────────────────────────────────────────────

    @Test
    fun `stateVersion must be non-negative`() {
        val reg = registry()
        assertThrows(IllegalArgumentException::class.java) {
            reg.register(
                ProjectionRegistry.Definition<Int, Ev>(
                    key = "k", stateVersion = -1,
                    init = { _, _ -> 0 }, apply = { s, _ -> s },
                ),
            )
        }
    }

    @Test
    fun `same key different stateVersion is refused`() {
        val reg = registry()
        reg.register(def("k", 1))
        assertThrows(IllegalArgumentException::class.java) {
            reg.register(def("k", 2))
        }
    }

    @Test
    fun `same key same version shares one unit and double dispose is safe`() {
        val reg = registry()
        val h1 = reg.register(def("k", 1))
        val h2 = reg.register(def("k", 1))
        reg.drive("s1", Ev(0, "inc"))
        reg.drive("s1", Ev(1, "inc"))
        // 共享同一 cell：两个句柄读同值
        assertEquals(2, h1.stateOf("s1"))
        assertEquals(2, h2.stateOf("s1"))
        h1.dispose()
        assertEquals(2, h2.stateOf("s1")) // 还有一个引用，单元存活
        h2.dispose()
        h2.dispose() // 二次注销 no-op：refs 停在 0，不会变负
        // 全部注销后：单元退出 drive（released predecessor 不再前进）
        val before = h1.stateOf("s1")
        reg.drive("s1", Ev(2, "inc"))
        assertEquals(before, h1.stateOf("s1"))
    }

    @Test
    fun `released key can register again replacing the predecessor`() {
        val reg = registry()
        val h1 = reg.register(def("k", 1))
        reg.drive("s1", Ev(0, "inc"))
        h1.dispose()
        val h2 = reg.register(def("k", 1))
        // 新单元 cell 不继承 released 前任：重新从 init 开始
        assertEquals(0, h2.stateOf("s1"))
    }

    // ── 折叠与发布抑制 ───────────────────────────────────────

    @Test
    fun `ignored event returns same reference and costs nothing downstream`() {
        val reg = registry()
        val h = reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "k", stateVersion = 0,
                init = { _, _ -> 0 },
                apply = { s, e -> if (e.kind == "inc") s + 1 else s },
                view = { s -> "v$s" },
            ),
        )
        var views = 0
        reg.onChanged { _, _, _, _ -> views++ }
        reg.drive("s1", Ev(0, "ignore")) // 不关心的事件：同引用
        assertEquals(0, h.stateOf("s1"))
        reg.drive("s1", Ev(1, "inc"))
        assertEquals(1, h.stateOf("s1"))
        assertEquals(1, views) // ignore 事件零通知
    }

    @Test
    fun `view same reference suppresses publication`() {
        val reg = registry()
        // 状态 1 与 2 的 view 都返回同一引用（契约：view 同值必须复用引用）
        val shared = ArrayList<Int>()
        val h = reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "k", stateVersion = 0,
                init = { _, _ -> 0 },
                apply = { s, e -> if (e.kind == "inc") s + 1 else s },
                view = { s -> if (s in 1..2) shared else listOf(s) },
            ),
        )
        var views = 0
        reg.onChanged { _, _, _, _ -> views++ }
        reg.drive("s1", Ev(0, "inc")) // state 1 → view=shared（新引用）→ 通知
        assertEquals(1, views)
        reg.drive("s1", Ev(1, "inc")) // state 2 → view 仍是 shared 同引用 → 抑制
        assertEquals(1, views)
        reg.drive("s1", Ev(2, "inc")) // state 3 → view=listOf(3)（引用变了）→ 通知
        assertEquals(2, views)
        assertEquals(3, h.stateOf("s1"))
    }

    @Test
    fun `observedSeq advances even when state is unchanged`() {
        val reg = registry()
        reg.register(def("k", 1))
        reg.drive("s1", Ev(0, "inc"))
        reg.drive("s1", Ev(5, "ignore")) // seq 前进到 5
        val snap = reg.snapshot("s1", setOf("k"))
        assertEquals(5L, snap.asOfSeq)
    }

    // ── 变更流 ───────────────────────────────────────────────

    @Test
    fun `event listener batches changes in registration order and unsub stops it`() {
        val reg = registry()
        reg.register(def("a", 1))
        reg.register(def("b", 1))
        val batches = ArrayList<Pair<Long, List<String>>>()
        val off = reg.onEventChanged { _, changes, seq -> batches.add(seq to changes.map { it.key }) }
        reg.drive("s1", Ev(0, "inc"))
        assertEquals(1, batches.size)
        assertEquals(listOf("a", "b"), batches[0].second) // 注册序
        assertEquals(0L, batches[0].first)

        off()
        reg.drive("s1", Ev(1, "inc"))
        assertEquals(1, batches.size) // 退订后不再收
    }

    @Test
    fun `unit throw is isolated to its key and later units still advance`() {
        // 2026-12-12：对齐官方 0.3.0 的 per-cell failure —— 一个单元抛错不再拖垮后续单元
        val reg = registry()
        reg.register(def("ok", 1))
        val boomHandle = reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "boom", stateVersion = 0,
                init = { _, _ -> 0 }, apply = { _, _ -> throw IllegalStateException("unit blew up") },
            ),
        )
        reg.register(def("after", 1))
        var batchKeys: List<String>? = null
        reg.onEventChanged { _, changes, _ -> batchKeys = changes.map { it.key } }

        val failures = reg.drive("s1", Ev(0, "inc"))

        // 失败只落在 boom：返回清单、不抛错
        assertEquals(1, failures.size)
        assertEquals("boom", failures[0].key)
        // seq = 失败前最后成功水位；首事件就失败 ⇒ 仍是初始值 -1（停在失败事件之前）
        assertEquals(-1L, failures[0].seq)
        // boom 之前的 ok 与之后的 after 都被驱动（不再被 boom 拖垮）
        assertEquals(listOf("ok", "after"), batchKeys)
        assertEquals("after:1", reg.snapshot("s1", setOf("after")).values["after"])
        // 失败可见：读 boom 抛回原始异常，而不是拿失败前的旧值冒充
        assertThrows(IllegalStateException::class.java) { boomHandle.stateOf("s1") }
        // 粘性：下一次事件 boom 不再尝试（失败不重复计），after 继续前进
        val next = reg.drive("s1", Ev(1, "inc"))
        assertTrue(next.isEmpty())
        assertEquals("after:2", reg.snapshot("s1", setOf("after")).values["after"])
    }

    // ── 快照 / 摘要键 ────────────────────────────────────────

    @Test
    fun `snapshot carries only wire units and honors key selection`() {
        val reg = registry()
        reg.register(def("wire1", 1))
        reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "hostonly", stateVersion = 0,
                init = { _, _ -> 0 }, apply = { s, e -> if (e.kind == "inc") s + 1 else s },
            ),
        )
        reg.drive("s1", Ev(0, "inc"))
        val snap = reg.snapshot("s1")
        assertEquals(0L, snap.asOfSeq)
        assertTrue(snap.values.containsKey("wire1"))
        assertFalse(snap.values.containsKey("hostonly"))
        assertEquals("wire1:1", snap.values["wire1"])
        // key 选择：只算被选的单元
        val narrow = reg.snapshot("s1", setOf("hostonly"))
        assertTrue(narrow.values.isEmpty())
    }

    @Test
    fun `summaryKeys excludes summary false and rebuilds after full release`() {
        val reg = registry()
        val h = reg.register(def("s1k", 1))
        reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "quiet", stateVersion = 0, summary = false,
                init = { _, _ -> 0 }, apply = { s, e -> if (e.kind == "inc") s + 1 else s },
                view = { s -> "q$s" },
            ),
        )
        val keys = reg.summaryKeys()
        assertTrue(keys.contains("s1k"))
        assertFalse(keys.contains("quiet"))
        assertSame(keys, reg.summaryKeys()) // 注册面没变 → 引用稳定
        h.dispose() // 最后一个引用注销 → 键表变化
        val keys2 = reg.summaryKeys()
        assertFalse(keys2.contains("s1k"))
        // quiet 一直是 summary=false：重建后也不进摘要键（注册时声明的成员资格不变）
        assertFalse(keys2.contains("quiet"))
        assertTrue(keys2.isEmpty())
    }

    // ── checkpoint ───────────────────────────────────────────

    @Test
    fun `checkpoint rows carry ver seq detached clone and released unit contributes last cell`() {
        val reg = registry()
        var cloned = 0
        val h = reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "k", stateVersion = 7,
                init = { _, _ -> 0 },
                apply = { s, e -> if (e.kind == "inc") s + 1 else s },
                cloneState = { s -> cloned++; s },
            ),
        )
        reg.drive("s1", Ev(0, "inc"))
        reg.drive("s1", Ev(1, "inc"))
        val rows = reg.checkpoint("s1")
        assertEquals(7, rows["k"]!!.ver)
        assertEquals(1L, rows["k"]!!.seq)
        assertEquals(2, rows["k"]!!.value)
        assertEquals(1, cloned) // cloneState 生效

        h.dispose() // 注销后：checkpoint 仍带该 session 的最后 cell
        val rows2 = reg.checkpoint("s1")
        assertEquals(2, rows2["k"]!!.value)
        // 没驱过的 session：released 单元无 cell → 无行
        assertFalse(reg.checkpoint("s2").containsKey("k"))
    }

    @Test
    fun `restoreFloor anchors one below the lowest usable watermark`() {
        val reg = registry()
        val ha = reg.register(def("a", 1))
        val hb = reg.register(def("b", 3))
        // 两行都版本匹配：offset = min(seq+1) - 1 = min(11, 5) - 1 = 4
        val floor = reg.restoreFloor(
            mapOf(
                "a" to ProjectionRegistry.CheckpointRow(1, 10, 0),
                "b" to ProjectionRegistry.CheckpointRow(3, 4, 0),
            ),
        )
        assertEquals(4L, floor)
        // 任一行版本不符 → 该 key 地板 0 → 全局 0（该 key 必须全折）
        val floor2 = reg.restoreFloor(
            mapOf(
                "a" to ProjectionRegistry.CheckpointRow(1, 10, 0),
                "b" to ProjectionRegistry.CheckpointRow(9, 4, 0), // 版本不符
            ),
        )
        assertEquals(0L, floor2)
        // 无存活单元 → null（无需读日志）
        ha.dispose()
        hb.dispose()
        assertNull(reg.restoreFloor(emptyMap()))
    }

    @Test
    fun `viewCheckpoint serves only version-matched valid rows`() {
        val reg = registry()
        reg.register(
            ProjectionRegistry.Definition<Int, Ev>(
                key = "k", stateVersion = 5,
                init = { _, _ -> 0 }, apply = { s, e -> if (e.kind == "inc") s + 1 else s },
                view = { s -> "v$s" },
                parseState = { raw -> (raw as? Int)?.takeIf { it >= 0 } }, // 负数无效
            ),
        )
        val rows = mapOf("k" to ProjectionRegistry.CheckpointRow(5, 3, 2))
        assertEquals("v2", reg.viewCheckpoint(rows)["k"])
        // 版本不符 → 丢弃
        val stale = mapOf("k" to ProjectionRegistry.CheckpointRow(4, 3, 2))
        assertTrue(reg.viewCheckpoint(stale).isEmpty())
        // 状态校验失败 → 丢弃
        val bad = mapOf("k" to ProjectionRegistry.CheckpointRow(5, 3, -1))
        assertTrue(reg.viewCheckpoint(bad).isEmpty())
    }

    // ── restore ──────────────────────────────────────────────

    @Test
    fun `restore seeds from checkpoint and replays only the tail`() {
        val reg = registry()
        reg.register(def("a", 1))
        val events = (0L..9L).map { Ev(it, "inc") }
        // checkpoint 声明 a 折到 seq 5（值 6）；baseSeq=5 从 seq 6 续折
        val result = reg.restore(
            mapOf("a" to ProjectionRegistry.CheckpointRow(1, 5, 6)),
            events.drop(5),
            baseSeq = 5,
        )
        assertEquals(9L, result.snapshot.asOfSeq)
        assertEquals("a:10", result.snapshot.values["a"]) // snapshot 出的是 view 值
        // 刷新行水位 = 尾部末端
        assertEquals(9L, result.checkpoint["a"]!!.seq)
        assertEquals(10, result.checkpoint["a"]!!.value)
    }

    @Test
    fun `restore without usable row and baseSeq above zero throws`() {
        val reg = registry()
        reg.register(def("a", 1))
        val events = listOf(Ev(5, "inc"))
        assertThrows(IllegalStateException::class.java) {
            reg.restore(emptyMap(), events, baseSeq = 5)
        }
    }

    @Test
    fun `restore from seq zero without checkpoint folds the full log`() {
        val reg = registry()
        reg.register(def("a", 1))
        val events = (0L..2L).map { Ev(it, "inc") }
        val result = reg.restore(emptyMap(), events, baseSeq = 0)
        assertEquals("a:3", result.snapshot.values["a"])
        assertEquals(2L, result.snapshot.asOfSeq)
    }

    @Test
    fun `restore throws across a missing seq`() {
        val reg = registry()
        reg.register(def("a", 1))
        // baseSeq=0 但首个事件 seq=1（缺 seq 0）
        assertThrows(IllegalStateException::class.java) {
            reg.restore(emptyMap(), listOf(Ev(1, "inc")), baseSeq = 0)
        }
    }

    @Test
    fun `restore with empty tail and no checkpoint serves init at cursorBefore baseSeq`() {
        val reg = registry()
        reg.register(def("a", 1))
        val result = reg.restore(emptyMap(), emptyList(), baseSeq = 0)
        assertEquals(-1L, result.snapshot.asOfSeq) // 空日志切面
        assertEquals("a:0", result.snapshot.values["a"]) // init 态的 view
    }

    @Test
    fun `checkpoint then restore roundtrip equals full replay`() {
        val reg = registry()
        reg.register(def("a", 1))
        val events = (0L..7L).map { Ev(it, if (it % 3L == 2L) "ignore" else "inc") }
        events.forEach { reg.drive("s1", it) }
        val full = reg.snapshot("s1")
        val rows = reg.checkpoint("s1")

        // 新注册表：同定义（同 stateVersion），从 checkpoint 恢复
        val reg2 = registry()
        reg2.register(def("a", 1))
        val restored = reg2.restore(rows, events, baseSeq = 0)
        assertEquals(full.values["a"], restored.snapshot.values["a"])
        assertEquals(full.asOfSeq, restored.snapshot.asOfSeq)
    }
}
