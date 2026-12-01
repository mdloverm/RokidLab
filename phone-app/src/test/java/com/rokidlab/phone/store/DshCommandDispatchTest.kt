package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `DshCommandDispatch.unquoteJsString` 测试（2026-11-24）。
 *
 * 为什么需要它：`evaluateJavascript` 的 result 是 **JS 转义过的 JSON 字面量**
 * （`"{\"kind\":\"action\"}"`），外层有引号、内部有反斜杠。直接 `JSONObject(raw)`
 * 会解析失败 ⇒ kind 恒为空 ⇒ 所有 popupSelect 命令退化成"无 spec"。
 * 这是跨桥取结构化数据的必经一步，值得单测。
 */
class DshCommandDispatchTest {

    @Test
    fun `plain json literal passes through`() {
        assertEquals("""{"kind":"action"}""", DshCommandDispatch.unquoteJsString("""{"kind":"action"}"""))
    }

    @Test
    fun `js string literal is unquoted and unescaped`() {
        // evaluateJavascript 回调收到的真实形态
        assertEquals("""{"kind":"action"}""", DshCommandDispatch.unquoteJsString(""" "{\"kind\":\"action\"}" """))
    }

    @Test
    fun `escape sequences are decoded`() {
        assertEquals("a\nb", DshCommandDispatch.unquoteJsString("\"a\\nb\""))
        assertEquals("a\tb", DshCommandDispatch.unquoteJsString("\"a\\tb\""))
        assertEquals("a\"b", DshCommandDispatch.unquoteJsString("\"a\\\"b\""))
        assertEquals("a\\b", DshCommandDispatch.unquoteJsString("\"a\\\\b\""))
    }

    @Test
    fun `unicode escape is decoded`() {
        assertEquals("中", DshCommandDispatch.unquoteJsString("\"\\u4e2d\""))
    }

    @Test
    fun `null and empty results become empty string`() {
        assertEquals("", DshCommandDispatch.unquoteJsString(null))
        assertEquals("", DshCommandDispatch.unquoteJsString(""))
        assertEquals("", DshCommandDispatch.unquoteJsString("null"))
        assertEquals("", DshCommandDispatch.unquoteJsString("   "))
    }

    @Test
    fun `unbalanced quotes are returned as-is`() {
        // 只有一侧引号 = 不是完整的 JS 字符串字面量，原样返回（调用方会解析失败按空处理）
        assertEquals("\"abc", DshCommandDispatch.unquoteJsString("\"abc"))
        assertEquals("\"", DshCommandDispatch.unquoteJsString("\""))
    }

    @Test
    fun `trailing backslash does not crash`() {
        // body 以反斜杠结尾：不能再读下一个字符
        assertEquals("a\\", DshCommandDispatch.unquoteJsString("\"a\\\\\"") )
    }

    @Test
    fun `empty js string literal`() {
        assertEquals("", DshCommandDispatch.unquoteJsString("\"\""))
    }
}
