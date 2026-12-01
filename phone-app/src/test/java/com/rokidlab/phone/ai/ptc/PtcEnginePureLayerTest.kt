package com.rokidlab.phone.ai.ptc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PTC 引擎纯 JVM 层契约（4b-1，2026-12-01）。
 *
 * 引擎本体（[PtcEngine]）依赖 JNI，JVM 单测不可达；这里锁数据面与源码包装：
 * ① function-body 的 IIFE 包装语义（DSH `new AsyncFunction(..., body)` 的等价形）；
 * ② JSON wire 编解码 —— 工具桥正确性的关键接缝（整数不漂成 1.0、错误文本原样回填）。
 */
class PtcEnginePureLayerTest {

    // ===== PtcGuestSource.wrapFunctionBody =====

    @Test
    fun `函数体包装为 async IIFE 且源码逐字嵌入`() {
        val body = "const a = await get_weather({city:'北京'});\nreturn a.temp"
        val wrapped = PtcGuestSource.wrapFunctionBody(body)
        assertTrue(wrapped.startsWith("(async () => {\n"))
        assertTrue(wrapped.endsWith("\n})()"))
        // 逐字嵌入：不 trim 不改写 —— guest 语法错误保持原样抛回，行号不漂移
        assertTrue(wrapped.contains(body))
    }

    @Test
    fun `缺省请求参数与护栏缺省值`() {
        val guest = PtcGuest(source = "return 1")
        assertEquals(PtcFormat.FUNCTION_BODY, guest.format)
        assertEquals(PtcGuest.DEFAULT_TIMEOUT_MS, guest.timeoutMs)
        assertNull(guest.memoryLimitBytes)
        assertNull(guest.maxStackSize)
        // 64MB 堆上限：runaway 分配被引擎拒绝而非 OOM 进程
        assertEquals(64L * 1024 * 1024, PtcGuest.DEFAULT_MEMORY_LIMIT_BYTES)
    }

    // ===== PtcMarshalling.argToJson（guest → 宿主方向）=====

    @Test
    fun `标量编解码`() {
        assertEquals("null", PtcMarshalling.argToJson(null))
        assertEquals("true", PtcMarshalling.argToJson(true))
        assertEquals("\"北京\"", PtcMarshalling.argToJson("北京"))
        assertEquals("42", PtcMarshalling.argToJson(42))
        assertEquals("42", PtcMarshalling.argToJson(42L))
    }

    @Test
    fun `整数值的 Double 不漂成 1_0`() {
        // QuickJS→Kotlin 数值统一落 Double：guest 传 1 到宿主必须是 "1" 而不是 "1.0"
        assertEquals("1", PtcMarshalling.argToJson(1.0))
        assertEquals("-7", PtcMarshalling.argToJson(-7.0))
        assertEquals("1.5", PtcMarshalling.argToJson(1.5))
        // 非有限值不是整数语义，原样输出
        assertEquals("NaN", PtcMarshalling.argToJson(Double.NaN))
    }

    @Test
    fun `结构与嵌套编解码`() {
        assertEquals(
            """{"city":"北京","days":3}""",
            PtcMarshalling.argToJson(mapOf("city" to "北京", "days" to 3)),
        )
        assertEquals("[1,2,3]", PtcMarshalling.argToJson(listOf(1, 2, 3)))
        assertEquals(
            """{"a":{"b":[true,null]}}""",
            PtcMarshalling.argToJson(mapOf("a" to mapOf("b" to listOf(true, null)))),
        )
    }

    @Test
    fun `非 JS 值类型按字符串表意兜底不抛`() {
        assertEquals("\"x\"", PtcMarshalling.argToJson(object { override fun toString() = "x" }))
    }

    // ===== PtcMarshalling.jsonToValue（宿主 → guest 方向）=====

    @Test
    fun `JSON 回填解析`() {
        // org.json 的小整数解析为 Int（回填 guest 后仍是无小数数值，语义无损）
        assertEquals(mapOf("temp" to 25), PtcMarshalling.jsonToValue("""{"temp":25}"""))
        assertEquals(listOf(1, 2), PtcMarshalling.jsonToValue("[1,2]"))
        assertEquals("abc", PtcMarshalling.jsonToValue("\"abc\""))
        assertEquals(true, PtcMarshalling.jsonToValue("true"))
        assertNull(PtcMarshalling.jsonToValue("null"))
        assertNull(PtcMarshalling.jsonToValue(null))
    }

    @Test
    fun `非 JSON 错误文本原样回填不抛`() {
        // 绑定执行体的失败说明（非 JSON）必须原样传到 guest 给模型看 —— 编解码层不许抛
        val err = "工具执行失败：网络超时"
        assertEquals(err, PtcMarshalling.jsonToValue(err))
        assertEquals("   ", PtcMarshalling.jsonToValue("   "))
    }

    // ===== RunOutcome 形状（引擎层回调契约）=====

    @Test
    fun `RunOutcome 判定标志`() {
        val ok = PtcEngine.RunOutcome(resultJson = "42", error = null, timeout = false)
        assertTrue(ok.ok)
        val failed = PtcEngine.RunOutcome(resultJson = null, error = "boom", timeout = false)
        assertFalse(failed.ok)
        // undefined/异常 ⇒ resultJson null（与 DSH「undefined 不进上下文」同口径）
        assertNull(failed.resultJson)
    }
}
