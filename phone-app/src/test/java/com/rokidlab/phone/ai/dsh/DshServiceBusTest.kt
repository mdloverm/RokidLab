package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * C1（2026-11-24）：服务面台账 + 命令台账测试。
 *
 * 判据：
 * - 服务台账是**视图合并**不是存储合并：JS 声明与 Kotlin 覆盖各记各的，读时聚合；
 *   同名服务的三种状态（hosted / js 提供 / stub 消费）必须能同时看见；
 * - report-all 按表面整面替换（重载不残留）；
 * - 命令台账：名字唯一跨贡献、report-all、同 surface 重报收敛、跨 surface 冲突拒绝。
 */
class DshServiceBusTest {

    @Before
    fun setUp() {
        DshServiceBus.clearAllForTest()
        DshCommandLedger.clearAllForTest()
        DshSlotLedger.clearSurface("panel")
        DshSlotLedger.clearSurface("overlay")
        PluginServiceRegistry.clearAllForTest()
    }

    private fun report(pluginId: String, provided: List<String>, consumed: List<String>, stubs: List<String>): String {
        fun arr(l: List<String>) = l.joinToString(",", "[", "]") { "\"$it\"" }
        return """{"pluginId":"$pluginId","provided":${arr(provided)},"consumed":${arr(consumed)},"stubs":${arr(stubs)}}"""
    }

    // ── 服务台账 ────────────────────────────────────────────

    @Test
    fun `parseReport splits three kinds`() {
        val (id, decls) = DshServiceBus.parseReport(
            report("eva", listOf("betterLocale"), listOf("sessions"), listOf("module:x")),
        )!!
        assertEquals("eva", id)
        assertEquals(3, decls.size)
        assertEquals(DshServiceBus.Declaration.Kind.PROVIDED, decls[0].kind)
        assertEquals(DshServiceBus.Declaration.Kind.CONSUMED, decls[1].kind)
        assertEquals(DshServiceBus.Declaration.Kind.STUB, decls[2].kind)
    }

    @Test
    fun `parseReport reads unsupported list and keeps it apart from stub`() {
        // P1（2026-12-16）：host.js 上报 unsupported（uiWorkspace / workspaces 这类 Lab 明确拒绝的服务）
        val (_, decls) = DshServiceBus.parseReport(
            """{"pluginId":"eva","provided":[],"consumed":[],"stubs":["module:x"],"unsupported":["uiWorkspace","workspaces"]}""",
        )!!
        assertEquals(2, decls.count { it.kind == DshServiceBus.Declaration.Kind.UNSUPPORTED })
        assertEquals(1, decls.count { it.kind == DshServiceBus.Declaration.Kind.STUB })
    }

    @Test
    fun `report without unsupported key stays compatible`() {
        // 旧版 host.js 不发 unsupported：按空处理，不报错（向后兼容）
        val (_, decls) = DshServiceBus.parseReport(report("eva", listOf("a"), emptyList(), emptyList()))!!
        assertEquals(1, decls.size)
        assertFalse(decls.any { it.kind == DshServiceBus.Declaration.Kind.UNSUPPORTED })
    }

    @Test
    fun `unified view puts unsupported consumers on their own field`() {
        DshServiceBus.applyReport("panel", DshServiceBus.parseReport(
            """{"pluginId":"p1","provided":[],"consumed":[],"stubs":["module:x"],"unsupported":["uiWorkspace"]}""",
        )!!)
        val rows = DshServiceBus.unifiedSnapshot().associateBy { it.name }
        assertEquals(listOf("p1"), rows.getValue("uiWorkspace").unsupportedConsumers)
        assertTrue("明确拒绝不得混进 stub 消费者", rows.getValue("uiWorkspace").stubConsumers.isEmpty())
        assertTrue("stub 不得被当成拒绝", rows.getValue("module:x").unsupportedConsumers.isEmpty())
    }

    @Test
    fun `parseReport rejects malformed json`() {
        assertNull(DshServiceBus.parseReport("nope"))
        assertNull(DshServiceBus.parseReport("""{"provided":["a"]}""")) // 缺 pluginId
    }

    @Test
    fun `unified view merges kotlin override and js declarations by name`() {
        // Kotlin 侧一个覆盖（用真实注册路径，验证 ownerSnapshot 参与合并）
        val key = PluginServiceRegistry.ServiceKey<String, String>(
            id = "compaction.policy", capability = PluginServiceRegistry.Capability.SAFE_OVERRIDE,
        )
        PluginServiceRegistry.provide(key, "eva", { "impl" })
        DshServiceBus.applyReport(
            "panel",
            DshServiceBus.parseReport(report("eva", listOf("compaction.policy"), listOf("sessions"), listOf("module:x")))!!,
        )
        val rows = DshServiceBus.unifiedSnapshot().associateBy { it.name }
        val compaction = rows.getValue("compaction.policy")
        assertTrue("Kotlin 覆盖可见", compaction.hosted)
        assertEquals("eva", compaction.kotlinOwner)
        assertEquals(listOf("eva"), compaction.jsProviders)
        val sessions = rows.getValue("sessions")
        assertFalse(sessions.hosted)
        assertEquals(listOf("eva"), sessions.jsConsumers)
        val module = rows.getValue("module:x")
        assertEquals(listOf("eva"), module.stubConsumers)
    }

    @Test
    fun `report-all replaces surface wholesale`() {
        DshServiceBus.applyReport("panel", DshServiceBus.parseReport(report("p1", listOf("a", "b"), emptyList(), emptyList()))!!)
        assertEquals(2, DshServiceBus.unifiedSnapshot().size)
        DshServiceBus.applyReport("panel", DshServiceBus.parseReport(report("p1", listOf("a"), emptyList(), emptyList()))!!)
        val rows = DshServiceBus.unifiedSnapshot()
        assertEquals(1, rows.size)
        assertEquals("a", rows[0].name)
    }

    @Test
    fun `surfaces union independently`() {
        DshServiceBus.applyReport("panel", DshServiceBus.parseReport(report("p1", listOf("a"), emptyList(), emptyList()))!!)
        DshServiceBus.applyReport("overlay", DshServiceBus.parseReport(report("p2", emptyList(), listOf("a"), emptyList()))!!)
        val row = DshServiceBus.unifiedSnapshot().single()
        assertEquals(listOf("p1"), row.jsProviders)
        assertEquals(listOf("p2"), row.jsConsumers)
        DshServiceBus.clearSurface("overlay")
        val after = DshServiceBus.unifiedSnapshot().single()
        assertTrue(after.jsConsumers.isEmpty())
        assertEquals(listOf("p1"), after.jsProviders)
    }

    @Test
    fun `diagnosticJson carries both faces`() {
        DshServiceBus.applyReport("panel", DshServiceBus.parseReport(report("p1", listOf("a"), listOf("b"), emptyList()))!!)
        val arr = org.json.JSONArray(DshServiceBus.diagnosticJson())
        assertEquals(2, arr.length())
        val first = arr.getJSONObject(0)
        assertTrue(first.has("hosted"))
        assertTrue(first.has("jsProviders"))
        assertTrue("P1：诊断 JSON 必须带 unsupportedConsumers 字段", first.has("unsupportedConsumers"))
    }

    // ── 命令台账 ────────────────────────────────────────────

    @Test
    fun `command report parses and strips leading slash`() {
        val (id, cmds) = DshCommandLedger.parseReport(
            """{"pluginId":"eva","commands":[{"name":"/sync","label":"Sync","description":"d"}]}""",
        )!!
        assertEquals("eva", id)
        assertEquals("sync", cmds[0].name)
        assertEquals("Sync", cmds[0].label)
    }

    @Test
    fun `command report skips nameless entries but keeps the batch`() {
        val (_, cmds) = DshCommandLedger.parseReport(
            """{"pluginId":"eva","commands":[{"label":"no name"},{"name":"ok"}]}""",
        )!!
        assertEquals(1, cmds.size)
        assertEquals("ok", cmds[0].name)
        assertEquals("ok", cmds[0].label) // 缺 label 回落 name
    }

    @Test
    fun `command report is report-all per surface`() {
        DshCommandLedger.applyReport("panel", DshCommandLedger.parseReport(
            """{"pluginId":"eva","commands":[{"name":"a"},{"name":"b"}]}""",
        )!!)
        assertEquals(2, DshCommandLedger.list().size)
        DshCommandLedger.applyReport("panel", DshCommandLedger.parseReport(
            """{"pluginId":"eva","commands":[{"name":"a"}]}""",
        )!!)
        assertEquals(1, DshCommandLedger.list().size)
        DshCommandLedger.clearSurface("panel")
        assertTrue(DshCommandLedger.list().isEmpty())
    }

    @Test
    fun `command name conflict across surfaces is rejected not overridden`() {
        DshCommandLedger.applyReport("panel", DshCommandLedger.parseReport(
            """{"pluginId":"p1","commands":[{"name":"sync","label":"P1"}]}""",
        )!!)
        val rejected = DshCommandLedger.applyReport("overlay", DshCommandLedger.parseReport(
            """{"pluginId":"p2","commands":[{"name":"sync","label":"P2"}]}""",
        )!!)
        assertEquals(listOf("sync"), rejected)
        assertEquals("P1", DshCommandLedger.list().single().label)
    }

    @Test
    fun `same surface can re-register its own command`() {
        DshCommandLedger.applyReport("panel", DshCommandLedger.parseReport(
            """{"pluginId":"p1","commands":[{"name":"sync","label":"old"}]}""",
        )!!)
        val rejected = DshCommandLedger.applyReport("panel", DshCommandLedger.parseReport(
            """{"pluginId":"p1","commands":[{"name":"sync","label":"new"}]}""",
        )!!)
        assertTrue(rejected.isEmpty())
        assertEquals("new", DshCommandLedger.list().single().label)
    }

    @Test
    fun `surface release clears slots services and commands together`() {
        DshSlotLedger.applyReport(
            "panel",
            DshSlotLedger.parseReport("""{"pluginId":"eva","slots":["conversation.input.dock"]}""")!!,
        )
        DshServiceBus.applyReport("panel", DshServiceBus.parseReport(report("eva", listOf("s1"), emptyList(), emptyList()))!!)
        DshCommandLedger.applyReport(
            "panel",
            DshCommandLedger.parseReport("""{"pluginId":"eva","commands":[{"name":"cmd1","label":"C1"}]}""")!!,
        )
        assertTrue(DshSlotLedger.snapshot().containsKey("panel"))
        assertTrue(DshServiceBus.unifiedSnapshot().any { it.name == "s1" })
        assertTrue(DshCommandLedger.list().isNotEmpty())

        DshSurfaceLifecycle.clear("panel")

        assertFalse(DshSlotLedger.snapshot().containsKey("panel"))
        assertFalse(DshServiceBus.unifiedSnapshot().any { it.name == "s1" })
        assertTrue(DshCommandLedger.list().isEmpty())
    }
}
