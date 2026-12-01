package com.rokidlab.phone.ai.ptc

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 工具绑定桥契约（4b-2，2026-12-01；4b-3 补限流）。
 *
 * 锁五件事：绑定名覆盖（= 本轮装配集合全集）、子 callId 派生与递增、参数透传、
 * 有序车道串行化（authorizationSink 全局 set/restore 的 LIFO 保证）、错误不抛契约
 * （唯一例外：子派发额度超限抛错中止程序，DSH ToolCallLimitExceededError 同构）。
 */
class PtcToolBridgeTest {

    @Test
    fun `绑定名覆盖装配集合全集`() {
        val bridge = PtcToolBridge("outer", maxSubCalls = 100) { _, _, _ -> "ok" }
        val bindings = bridge.bindings(listOf("get_time", "send_sms", "update_plan"))
        assertEquals(setOf("get_time", "send_sms", "update_plan"), bindings.keys)
    }

    @Test
    fun `派发透传参数且子 callId 递增`() = runBlocking {
        val calls = mutableListOf<Triple<String, String, String>>()
        val bridge = PtcToolBridge("outer_id", maxSubCalls = 100) { callId, name, argsJson ->
            calls.add(Triple(callId, name, argsJson))
            "结果_$name"
        }
        val bindings = bridge.bindings(listOf("a_tool", "b_tool"))
        assertEquals("结果_a_tool", bindings["a_tool"]!!.execute("""{"x":1}"""))
        assertEquals("结果_b_tool", bindings["b_tool"]!!.execute("""{"y":2}"""))
        assertEquals(2, calls.size)
        // callId 按 DSH 格式派生且严格递增
        assertEquals("outer_id:ptc:1", calls[0].first)
        assertEquals("outer_id:ptc:2", calls[1].first)
        assertEquals("a_tool", calls[0].second)
        assertEquals("""{"x":1}""", calls[0].third)
        assertEquals("""{"y":2}""", calls[1].third)
        Unit
    }

    @Test
    fun `派发异常不抛——错误文本回填（PtcBinding 契约）`() = runBlocking {
        val bridge = PtcToolBridge("outer", maxSubCalls = 100) { _, name, _ ->
            error("工具 $name 内部炸了")
        }
        val out = bridge.bindings(listOf("broken"))["broken"]!!.execute("{}")
        assertTrue(out.contains("broken"))
        assertTrue(out.contains("内部炸了") || out.contains("IllegalStateException"))
        Unit
    }

    @Test
    fun `并发派发被有序车道串行化`() = runBlocking {
        val inFlight = AtomicInteger()
        val maxObserved = AtomicInteger()
        val bridge = PtcToolBridge("outer", maxSubCalls = 100) { _, _, _ ->
            val now = inFlight.incrementAndGet()
            maxObserved.updateAndGet { prev -> maxOf(prev, now) }
            kotlinx.coroutines.delay(30)
            inFlight.decrementAndGet()
            "ok"
        }
        val bindings = bridge.bindings(listOf("a", "b", "c", "d"))
        // guest Promise.all 同款并发形态：四路同时派发，车道必须串行
        bindings.values.map { binding -> async { binding.execute("{}") } }.awaitAll()
        assertEquals("并发派发不得重叠（authorizationSink set/restore 的 LIFO 保证）", 1, maxObserved.get())
        Unit
    }

    // ===== 程序内限流（4b-3，DSH ToolCallLimitExceededError 同构）=====

    @Test
    fun `额度内派发照常`() = runBlocking {
        val bridge = PtcToolBridge("outer", maxSubCalls = 2) { _, name, _ -> "结果_$name" }
        val bindings = bridge.bindings(listOf("a", "b"))
        assertEquals("结果_a", bindings["a"]!!.execute("{}"))
        assertEquals("结果_b", bindings["b"]!!.execute("{}"))
        Unit
    }

    @Test
    fun `超限抛错中止程序且失败调用也耗额度`() = runBlocking {
        var dispatched = 0
        val bridge = PtcToolBridge("outer", maxSubCalls = 2) { _, _, _ ->
            dispatched++
            "ok"
        }
        val bindings = bridge.bindings(listOf("a"))
        bindings["a"]!!.execute("{}")
        bindings["a"]!!.execute("{}")
        // 第 3 次（n=3 > maxSubCalls=2）抛错：派发通道不得再执行
        val err3 = runCatching { bindings["a"]!!.execute("{}") }.exceptionOrNull()!!.message!!
        assertEquals("额度用尽后派发通道不得再执行", 2, dispatched)
        assertTrue("错误要说明额度与出路", err3.contains("子调用") && err3.contains("run_code"))
        Unit
    }

    @Test
    fun `超限错误可引导模型缩小规模`() = runBlocking {
        val bridge = PtcToolBridge("outer", maxSubCalls = 1) { _, _, _ -> "ok" }
        val bindings = bridge.bindings(listOf("a"))
        bindings["a"]!!.execute("{}")
        val err = runCatching { bindings["a"]!!.execute("{}") }.exceptionOrNull()!!.message!!
        assertTrue("错误要说明额度与出路", err.contains("子调用") && err.contains("run_code"))
        Unit
    }
}
