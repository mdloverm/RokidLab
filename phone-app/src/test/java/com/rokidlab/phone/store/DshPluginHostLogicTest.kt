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

    // ── 阶段 A：主题令牌注入（2026-11-24）─────────────────────

    private fun themeSnapshot(
        tokens: Map<String, String>,
        colorScheme: com.rokidlab.phone.ai.dsh.DshThemeTokens.ColorScheme =
            com.rokidlab.phone.ai.dsh.DshThemeTokens.ColorScheme.DARK,
    ) = com.rokidlab.phone.ai.dsh.DshThemeTokens.Snapshot(
        preference = "system",
        themeId = "eva",
        colorScheme = colorScheme,
        themes = listOf("light", "dark", "eva"),
        tokens = tokens,
        revision = 7L,
    )

    @Test
    fun `buildThemeScript 产出确定的 JSON 快照与变量覆盖`() {
        val script = DshPluginHostLogic.buildThemeScript(
            themeSnapshot(mapOf("--dsw-alias-bg-base" to "#0a0a0f")),
        )
        assertEquals(
            "(function(){var t={preference:\"system\",themeId:\"eva\",colorScheme:\"dark\"," +
                "revision:7,tokens:{\"--dsw-alias-bg-base\":\"#0a0a0f\"}};" +
                "window.__dshTheme=t;" +
                "try{var s=document.documentElement.style;for(var k in t.tokens){s.setProperty(k,t.tokens[k]);}}catch(e){/*lab*/}" +
                "try{document.dispatchEvent(new CustomEvent(\"theme/change\",{detail:t}));}catch(e){/*lab*/}" +
                "})();",
            script,
        )
    }

    @Test
    fun `buildThemeScript 转义特殊值且不含裸换行`() {
        val script = DshPluginHostLogic.buildThemeScript(
            themeSnapshot(mapOf("--x" to "a\"b\nc")),
        )
        assertFalse(script.contains('\n'))
        assertTrue(script.contains("\"--x\":\"a\\\"b\\nc\""))
    }

    @Test
    fun `buildThemeScript colorScheme 小写且空 token 表也合法`() {
        val script = DshPluginHostLogic.buildThemeScript(
            themeSnapshot(emptyMap(), com.rokidlab.phone.ai.dsh.DshThemeTokens.ColorScheme.LIGHT),
        )
        assertTrue(script.contains("colorScheme:\"light\""))
        assertTrue(script.contains("tokens:{}"))
    }

    @Test
    fun `buildLoaderScript 先注主题脚本再喂 client（顺序与向后兼容）`() {
        val script = DshPluginHostLogic.buildLoaderScript(
            "x",
            themeSnapshot(mapOf("--dsw-alias-bg-base" to "#0a0a0f")),
        )
        val themeEnd = script.indexOf("})();")
        val loaderStart = script.indexOf("window.__dshLoadClient(")
        assertTrue(themeEnd in 0 until loaderStart)
        // 旧签名行为保持：不传主题时只有 loader
        assertEquals(
            "window.__dshLoadClient(\"x\");",
            DshPluginHostLogic.buildLoaderScript("x"),
        )
    }

    // ── 配置页 Lab 令牌注入（2026-12-15）──────────────────────

    @Test
    fun `labConfigTokens 按 Lab 色板输出完整 dsw 变量`() {
        val light = DshPluginHostLogic.labConfigTokens(com.rokidlab.phone.design.theme.CoolBlue)
        val dark = DshPluginHostLogic.labConfigTokens(com.rokidlab.phone.design.theme.VelvetDark)
        // 底色/文字/边框/品牌色均来自 Lab 当前色板（不再落回 host.html 写死的 dsh 深色）
        assertEquals("#F0F5FF", light["--dsw-alias-bg-base"])
        assertEquals("#1A2332", light["--dsw-alias-label-primary"])
        assertEquals("#00D2D3", light["--dsw-alias-brand-primary"])
        assertEquals("#0B0B0E", dark["--dsw-alias-bg-base"])
        assertEquals("#F2EFEA", dark["--dsw-alias-label-primary"])
        assertEquals("#6EE7B7", dark["--dsw-alias-brand-primary"])
        // 字体与圆角跟 Lab 规范一致
        assertTrue(light["--dsw-font-family"]!!.contains("JetBrains Mono"))
        assertEquals("12px", light["--dsw-radius-md"])
        // 半透明项走 rgba()
        assertTrue(light["--dsw-alias-bg-mask"]!!.startsWith("rgba("))
    }

    @Test
    fun `configThemeSnapshot 亮度推导 colorScheme 且携带 Lab 令牌`() {
        val light = DshPluginHostLogic.configThemeSnapshot(com.rokidlab.phone.design.theme.CoolBlue)
        val dark = DshPluginHostLogic.configThemeSnapshot(com.rokidlab.phone.design.theme.VelvetDark)
        assertEquals("lab-config", light.themeId)
        assertEquals(
            com.rokidlab.phone.ai.dsh.DshThemeTokens.ColorScheme.LIGHT,
            light.colorScheme,
        )
        assertEquals(
            com.rokidlab.phone.ai.dsh.DshThemeTokens.ColorScheme.DARK,
            dark.colorScheme,
        )
        assertEquals(
            DshPluginHostLogic.labConfigTokens(com.rokidlab.phone.design.theme.CoolBlue),
            light.tokens,
        )
    }

    @Test
    fun `labConfigTokens 浮层阴影按底色深浅分档 静态常量不覆写`() {
        val light = DshPluginHostLogic.labConfigTokens(com.rokidlab.phone.design.theme.CoolBlue)
        val dark = DshPluginHostLogic.labConfigTokens(com.rokidlab.phone.design.theme.VelvetDark)
        // 阴影是主题相关的：浅底用轻投影，深底保留深投影
        assertEquals("0 8px 30px rgba(0, 0, 0, 0.14)", light["--dsw-elevation-prominent"])
        assertEquals("0 8px 30px rgba(0, 0, 0, 0.45)", dark["--dsw-elevation-prominent"])
        // 契约里的「静态」中性色与字号是常量，不随主题覆写（落回 host.html :root）
        assertEquals(null, light["--dsw-static-neutral-00"])
        assertEquals(null, light["--dsw-font-xxs-12"])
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
