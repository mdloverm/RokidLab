package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.compaction.CompactionPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 服务接缝单测：覆盖/钳制/回收/隔离/只读/锁定六类不变式。 */
class PluginServiceRegistryTest {

    @After
    fun tearDown() = PluginServiceRegistry.clearAllForTest()

    private val builtIn: (Int) -> CompactionPolicy = { CompactionPolicy.forWindow(it) }

    @Test
    fun `无覆盖时回落内置实现`() {
        val got = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn)
        assertEquals(CompactionPolicy.forWindow(32000), got)
    }

    @Test
    fun `合法覆盖生效且能拿到 C 上下文`() {
        val custom = CompactionPolicy.DEFAULT.copy(maxTokens = 9000)
        PluginServiceRegistry.provide(PluginServiceKeys.COMPACTION_POLICY, "p1") { ctx: Int ->
            custom.copy(maxTokens = ctx)
        }
        val got = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 9000, builtIn)
        assertEquals(9000, got.maxTokens)
    }

    @Test
    fun `插件函数抛异常时回落内置而非冒泡`() {
        PluginServiceRegistry.provide(PluginServiceKeys.COMPACTION_POLICY, "p1") { _: Int ->
            throw RuntimeException("plugin bug")
        }
        val got = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn)
        assertEquals(CompactionPolicy.forWindow(32000), got)
    }

    @Test
    fun `插件返回非法值时被钳制拒绝并回落内置`() {
        // 零预算 = 关掉压缩 = 下一轮必撞 context length，必须挡住
        PluginServiceRegistry.provide(PluginServiceKeys.COMPACTION_POLICY, "p1") { _: Int ->
            CompactionPolicy.DEFAULT.copy(maxTokens = 0)
        }
        val got = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn)
        assertEquals(CompactionPolicy.forWindow(32000), got)
    }

    @Test
    fun `插件突破天花板时被钳制拒绝`() {
        PluginServiceRegistry.provide(PluginServiceKeys.COMPACTION_POLICY, "p1") { _: Int ->
            CompactionPolicy.DEFAULT.copy(maxTokens = CompactionPolicy.MAX_TOKENS_CEIL + 1)
        }
        val got = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn)
        assertEquals(CompactionPolicy.forWindow(32000), got)
    }

    @Test
    fun `dispose 后精确回落内置`() {
        PluginServiceRegistry.provide(PluginServiceKeys.COMPACTION_POLICY, "p1") { _: Int ->
            CompactionPolicy.DEFAULT.copy(maxTokens = 100)
        }
        assertEquals(100, PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn).maxTokens)
        assertEquals(1, PluginServiceRegistry.dispose("p1"))
        assertEquals(CompactionPolicy.forWindow(32000), PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn))
        assertEquals(0, PluginServiceRegistry.dispose("p1")) // 幂等
    }

    @Test
    fun `dispose 一个插件不误伤另一个插件的覆盖`() {
        val key = PluginServiceRegistry.ServiceKey<Int, Int>(
            "test.shared", PluginServiceRegistry.Capability.SAFE_OVERRIDE,
        )
        PluginServiceRegistry.provide(key, "p1") { 1 }
        PluginServiceRegistry.provide(key, "p2") { 2 } // 后注册胜出
        assertEquals(2, PluginServiceRegistry.inject(key, 0) { 0 })

        PluginServiceRegistry.dispose("p1") // p1 已被 p2 覆盖，dispose 不该动 p2 的值
        assertEquals(2, PluginServiceRegistry.inject(key, 0) { 0 })

        PluginServiceRegistry.dispose("p2")
        assertEquals(0, PluginServiceRegistry.inject(key, 0) { 0 })
    }

    @Test
    fun `同插件重复注册同一 key 幂等覆盖`() {
        val key = PluginServiceRegistry.ServiceKey<Int, Int>(
            "test.idempotent", PluginServiceRegistry.Capability.SAFE_OVERRIDE,
        )
        PluginServiceRegistry.provide(key, "p1") { 1 }
        PluginServiceRegistry.provide(key, "p1") { 9 }
        assertEquals(9, PluginServiceRegistry.inject(key, 0) { 0 })
        assertEquals(1, PluginServiceRegistry.dispose("p1"))
    }

    @Test
    fun `LOCKED 能力拒绝覆盖`() {
        val locked = PluginServiceRegistry.ServiceKey<Int, Int>("approval.guards")
        val r = PluginServiceRegistry.provide(locked, "p1") { 42 }
        assertTrue(r is PluginServiceRegistry.Result.Rejected)
        // LOCKED 的正确语义：覆盖被拒，inject 必须走内置 7（不是插件的 42）
        assertEquals(7, PluginServiceRegistry.inject(locked, 0) { 7 })
    }

    @Test
    fun `只读键只登记元信息不影响运行时判定`() {
        val r = PluginServiceRegistry.registerReadOnly(PluginServiceKeys.GUARD_METADATA, "p1", "my-guard")
        assertTrue(r is PluginServiceRegistry.Result.Ok)
        assertEquals("my-guard", PluginServiceRegistry.readOnlyMeta(PluginServiceKeys.GUARD_METADATA))
        // 运行时判定不读只读元信息：inject 仍走 builtIn
        val got = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn)
        assertEquals(CompactionPolicy.forWindow(32000), got)
    }

    @Test
    fun `只读键即使被 provide 也不参与运行时判定`() {
        // READ_ONLY 不是 LOCKED，provide 会接受；但 inject 对 READ_ONLY 永远走 builtIn，
        // 所以即使插件塞了个"恶意 provider"进只读键，也影响不了真实判定链。
        val r = PluginServiceRegistry.provide(PluginServiceKeys.GUARD_METADATA, "p1") { _: String -> "evil" }
        assertTrue(r is PluginServiceRegistry.Result.Ok)
        // 用同一个只读 key 做 inject：必须返回 builtIn 的 "safe"，而不是插件的 "evil"
        assertEquals("safe", PluginServiceRegistry.inject(PluginServiceKeys.GUARD_METADATA, "ctx") { "safe" })
        // 且它不该污染另一个 key
        assertNull(PluginServiceRegistry.readOnlyMeta(PluginServiceKeys.COMPACTION_POLICY))
    }

    @Test
    fun `钳制规则跟着 key 走不跟着调用点走`() {
        // 两个调用点、两个 owner，但同一个 key ⇒ 同一套钳制
        val bad = CompactionPolicy.DEFAULT.copy(maxTokens = -1)
        PluginServiceRegistry.provide(PluginServiceKeys.COMPACTION_POLICY, "p1") { bad }
        val a = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 32000, builtIn)
        val b = PluginServiceRegistry.inject(PluginServiceKeys.COMPACTION_POLICY, 4096, builtIn)
        assertEquals(CompactionPolicy.forWindow(32000), a)
        assertEquals(CompactionPolicy.forWindow(4096), b)
    }
}
