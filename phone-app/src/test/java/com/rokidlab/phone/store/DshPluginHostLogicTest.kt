package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * dsh 插件面板宿主注入脚本组装测试（纯逻辑）。
 *
 * 注入走 evaluateJavascript：client.js 原文必须被包成合法 JS 字符串字面量——
 * 任何提前闭合字符串的字节都会让注入变成任意代码注入/语法错误。
 */
class DshPluginHostLogicTest {

    @Test
    fun `buildLoaderScript 包裹为 __dshLoadClient 调用`() {
        val script = DshPluginHostLogic.buildLoaderScript("window.__ModuleLoader__.load({id:\"x\"});")
        assertTrue(script.startsWith("window.__dshLoadClient(\""))
        assertTrue(script.endsWith("\");"))
        assertTrue(script.contains("__ModuleLoader__"))
    }

    @Test
    fun `jsQuote 转义引号与反斜杠`() {
        assertEquals("\"a\\\"b\"", DshPluginHostLogic.jsQuote("a\"b"))
        assertEquals("\"a\\\\b\"", DshPluginHostLogic.jsQuote("a\\b"))
        // client.js 里的 sourceMappingURL 注释、字符串里嵌 </script> 都不能提前闭合
        val src = "var s = \"</script>\"; //# sourceURL=client.js"
        val quoted = DshPluginHostLogic.jsQuote(src)
        assertEquals(src, unquoteSimple(quoted))
    }

    @Test
    fun `jsQuote 转义换行与控制字符`() {
        assertEquals("\"a\\nb\"", DshPluginHostLogic.jsQuote("a\nb"))
        assertEquals("\"a\\tb\"", DshPluginHostLogic.jsQuote("a\tb"))
        assertEquals("\"a\\rb\"", DshPluginHostLogic.jsQuote("a\rb"))
        // \u0000-\u001f 其余控制字符 → \uXXXX（如 \u0001）
        assertEquals("\"\\u0001\"", DshPluginHostLogic.jsQuote("\u0001"))
        // 普通可打印字符原样
        assertEquals("\"abc 123\"", DshPluginHostLogic.jsQuote("abc 123"))
        // 中文/Unicode 直接保留（evaluateJavascript 走 UTF-8）
        assertEquals("\"生图模式\"", DshPluginHostLogic.jsQuote("生图模式"))
    }

    @Test
    fun `注入脚本不含裸换行（多行 client 折叠为合法单条 JS 语句）`() {
        val script = DshPluginHostLogic.buildLoaderScript("line1\nline2\r\nline3")
        assertFalse(script.contains('\n'))
        assertFalse(script.contains('\r'))
        assertTrue(script.contains("\\n"))
    }

    /** 测试辅助：对称还原 jsQuote 输出（只处理本实现产出的转义形态）。 */
    private fun unquoteSimple(q: String): String {
        val body = q.removeSurrounding("\"")
        val sb = StringBuilder()
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                when (val n = body[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'b' -> sb.append('\b')
                    'u' -> {
                        sb.append(body.substring(i + 2, i + 6).toInt(16).toChar())
                        i += 4
                    }
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
