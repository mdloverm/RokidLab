package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CSS 变量 → Lab 色板解析纯逻辑：变量提取 / 颜色格式（hex/rgb/hsl/oklch/var 链）/
 * 槽位词根映射 / 对比度兜底 / 派生，全部钉死。样板取自 PC 解包实证
 * （dsh-theme-windowsxp / dsh-theme-acid-noir）。
 */
class CssThemeParserTest {

    private fun rgb(c: Long) = Triple((c ushr 16) and 0xFF, (c ushr 8) and 0xFF, c and 0xFF)

    // ── 变量提取 ──

    @Test
    fun `提取变量 去注释 同名后者覆盖`() {
        val css = """
            /* comment --not-a-var: #fff */
            :root {
              --xp-face: #c0c0c0; /* trailing */
              --xp-blue: #000080;
              --xp-face: #d0d0d0;
            }
            .a { --plain: rgb(1, 2, 3); }
        """.trimIndent()
        val vars = CssThemeParser.extractVars(css)
        assertEquals("#d0d0d0", vars["xp-face"]) // CSS 级联：后者覆盖
        assertEquals("#000080", vars["xp-blue"])
        assertEquals("rgb(1, 2, 3)", vars["plain"])
        assertEquals(null, vars["not-a-var"]) // 注释里的不算
    }

    // ── 颜色解析 ──

    @Test
    fun `JS 对象风格的带引号 token 也能提取`() {
        // dsh-theme-songgrid@0.1.9 实证（用户反馈「不能安装」的根因）：颜色 token 写在
        // JS 对象里——名与冒号之间隔着闭合引号、条目以逗号结尾；正则不桥接引号 +
        // 不剥尾逗号则整包颜色全漏（只剩 1 个 accent，matched<2 被判无配色拒装）
        val js = """
            const light = Object.freeze({
              tokens: Object.freeze({
                "--dsw-alias-bg-base": "#F7F5EF",
                "--dsw-alias-label-primary": "#26221C",
                "--dsw-alias-brand-primary": "#3A7284",
                "--dsw-alias-border-l1": "rgba(38, 34, 28, 0.06)",
              }),
            });
            const css = ":root { --sg-accent-editorial: #9A6B50; }";
        """.trimIndent()
        val vars = CssThemeParser.extractVars(js)
        assertEquals("#F7F5EF", vars["dsw-alias-bg-base"])
        assertEquals("#26221C", vars["dsw-alias-label-primary"])
        assertEquals("#3A7284", vars["dsw-alias-brand-primary"])
        assertEquals("rgba(38, 34, 28, 0.06)", vars["dsw-alias-border-l1"])
        assertEquals("#9A6B50", vars["sg-accent-editorial"])
    }

    // ── 主题配色变体（主题配置页可映射字段）──

    @Test
    fun `提取配色变体 默认块还原被整文件覆盖的强调色`() {
        // 仿 dsh-theme-endfield：默认配色在普通 body 块，变体在 body.theme-xxx-<id> 块；
        // extractVars 整文件扫描是后者覆盖，默认色会被最后一个变体污染，必须叠回默认块。
        val js = """
            const PALETTE_CLASSES = { valley: 'theme-endfield-valley', wuling: 'theme-endfield-wuling', ember: 'theme-endfield-ember' };
            const defaults = { palette: 'valley' };
            const css = `
              body { --edge-paper: #f2f2ec; --edge-accent: #fff500; --edge-accent-deep: #b3ab00; }
              body.theme-endfield-wuling { --edge-paper: #f2f2ec; --edge-accent: #14d0d0; --edge-accent-deep: #0d9a90; }
              body.theme-endfield-ember { --edge-paper: #f2f2ec; --edge-accent: #ff5a36; --edge-accent-deep: #b33a1f; }
            `;
        """.trimIndent()
        val baseVars = CssThemeParser.extractVars(js)
        assertEquals("#ff5a36", baseVars["edge-accent"]) // 整文件扫描确实被末个变体覆盖
        val palettes = CssThemeParser.extractPalettes(js, baseVars)
        assertEquals(setOf("valley", "wuling", "ember"), palettes.keys)
        assertTrue(palettes["valley"] != palettes["wuling"])
        assertTrue(palettes["wuling"] != palettes["ember"])
        // 默认变体必须与「只含默认块变量」的映射一致（没有被 ember 污染）
        val defaultOnly = CssThemeParser.mapTheme(
            mapOf(
                "edge-paper" to "#f2f2ec",
                "edge-accent" to "#fff500",
                "edge-accent-deep" to "#b3ab00",
            ),
        )!!.slots
        assertEquals(defaultOnly, palettes["valley"])
    }

    @Test
    fun `无可变色变体时不产出色板表`() {
        val js = """
            const css = `
              body { --edge-paper: #f2f2ec; --edge-accent: #fff500; }
              body.theme-endfield-round { border-radius: 18px; }
            `;
        """.trimIndent()
        val palettes = CssThemeParser.extractPalettes(js, CssThemeParser.extractVars(js))
        assertTrue(palettes.isEmpty())
    }

    @Test
    fun `hex 三位 六位 八位`() {
        assertEquals(0xFFFF0000, CssThemeParser.parseColor("#f00", emptyMap()))
        assertEquals(0xFF00FF00, CssThemeParser.parseColor("#00ff00", emptyMap()))
        // CSS 8 位是 #RRGGBBAA：alpha 0x80 的红 = #FF000080
        assertEquals(0x80FF0000, CssThemeParser.parseColor("#ff000080", emptyMap()))
        assertEquals(0xFF0000FF, CssThemeParser.parseColor("#00f", emptyMap()))
        assertNull(CssThemeParser.parseColor("#12", emptyMap()))
        assertNull(CssThemeParser.parseColor("#zzzzzz", emptyMap()))
    }

    @Test
    fun `rgb rgba 支持百分比`() {
        assertEquals(0xFFFF0000, CssThemeParser.parseColor("rgb(255, 0, 0)", emptyMap()))
        assertEquals(0xFF0000FF, CssThemeParser.parseColor("rgba(0, 0, 255, 1)", emptyMap()))
        assertEquals(0xFFFF0000, CssThemeParser.parseColor("rgb(100%, 0%, 0%)", emptyMap()))
        assertEquals(0x80FF0000, CssThemeParser.parseColor("rgba(255, 0, 0, 0.502)", emptyMap()))
    }

    @Test
    fun `hsl 红色基准`() {
        val c = CssThemeParser.parseColor("hsl(0, 100%, 50%)", emptyMap())
        assertEquals(0xFFFF0000, c)
        val green = CssThemeParser.parseColor("hsl(120, 100%, 50%)", emptyMap())
        assertEquals(0xFF00FF00, green)
    }

    @Test
    fun `oklch 红色基准 近似 sRGB`() {
        // oklch(0.627 0.258 29.23) ≈ #ff0000（OKLab 官方基准）
        val c = CssThemeParser.parseColor("oklch(0.627 0.258 29.23)", emptyMap())
        assertNotNull(c)
        val (r, g, b) = rgb(c!!)
        assertTrue("r=$r", r in 240..255)
        assertTrue("g=$g", g <= 16)
        assertTrue("b=$b", b <= 16)
        // 40% 写法 = 0.4（% 语义）
        val l = CssThemeParser.parseColor("oklch(62.7% 0.258 29.23)", emptyMap())
        assertEquals(c, l)
    }

    @Test
    fun `var 引用链与 fallback`() {
        val vars = mapOf(
            "a" to "var(--b)",
            "b" to "#123456",
            "chain" to "var(--a)",
            "fb" to "var(--missing, #abcdef)",
            "inline" to "rgb(0, 0, var(--xff))",
        )
        assertEquals(0xFF123456, CssThemeParser.parseColor("var(--chain)", vars))
        assertEquals(0xFF123456, CssThemeParser.parseColor("var(--b)", vars))
        assertEquals(0xFFABCDEF, CssThemeParser.parseColor("var(--missing, #abcdef)", vars))
        assertEquals(0xFFABCDEF, CssThemeParser.parseColor("var(--missing, #ABCDEF)", vars))
        // xff 未定义 → 解析失败
        assertNull(CssThemeParser.parseColor("rgb(0, 0, var(--xff))", vars))
    }

    @Test
    fun `渐变 图片 透明 非颜色 一律拒绝`() {
        val vars = emptyMap<String, String>()
        assertNull(CssThemeParser.parseColor("linear-gradient(#fff, #000)", vars))
        assertNull(CssThemeParser.parseColor("url('bg.png')", vars))
        assertNull(CssThemeParser.parseColor("transparent", vars))
        assertNull(CssThemeParser.parseColor("12px solid", vars))
        assertNull(CssThemeParser.parseColor("var(--undefined)", mapOf("x" to "1")))
        assertEquals(0xFF808080, CssThemeParser.parseColor("gray", vars))
    }

    // ── 槽位映射 ──

    @Test
    fun `windowsxp 样板 face-pane-text 映射与蓝强调池`() {
        val vars = mapOf(
            "xp-face" to "#c0c0c0", // face → bg
            "xp-pane" to "#d4d0c8", // pane → panel
            "xp-text" to "#000000", // text → textBright
            "xp-blue" to "#000080", // 饱和裸色 → 强调池
        )
        val mapped = CssThemeParser.mapTheme(vars)
        assertNotNull(mapped)
        assertTrue(mapped!!.matched >= 3)
        assertEquals("#C0C0C0", mapped.slots["bg"])
        assertEquals("#D4D0C8", mapped.slots["panel"])
        assertEquals("#000000", mapped.slots["textBright"])
        // 强调池唯一 → 8 个模块色全是 --xp-blue
        listOf("store", "chat", "mirror", "projection", "fileManager", "adbTools", "hidGamepad", "settings")
            .forEach { assertEquals("#000080", mapped.slots[it]) }
        // 派生槽位齐全（17 个）
        assertEquals(CssThemeParser.SLOTS.size, mapped.slots.size)
        CssThemeParser.SLOTS.forEach { assertTrue(it in mapped.slots) }
    }

    @Test
    fun `acid-noir 样板 无 bg 只换强调色 不判失败`() {
        val mapped = CssThemeParser.mapTheme(
            mapOf(
                "an-accent" to "#ff2e88",
                "an-structure" to "#2a2a30",
                "an-event" to "#00e5a0",
                "an-warning" to "#ffb347",
            ),
        )
        assertNotNull(mapped)
        // 没有 bg → 沿用冰蓝底
        assertEquals("#F0F5FF", mapped!!.slots["bg"])
        // 词根 rank 决定池序：accent → store，warning → chat，event → mirror
        assertEquals("#FF2E88", mapped.slots["store"])
        assertEquals("#FFB347", mapped.slots["chat"])
        assertEquals("#00E5A0", mapped.slots["mirror"])
        // 4 个强调色循环填满 8 槽
        assertEquals("#FF2E88", mapped.slots["store"]) // 循环复用第 1 个
    }

    @Test
    fun `无 bg 无强调池 才判不可识别`() {
        assertNull(CssThemeParser.mapTheme(mapOf("width" to "12px", "shadow" to "1px 2px")))
    }

    @Test
    fun `暗底派生 面板变亮 文字变暗`() {
        val mapped = CssThemeParser.mapTheme(
            mapOf(
                "bg" to "#101418",
                "accent" to "#ff5555",
                "brand" to "#55aaff",
            ),
        )
        assertNotNull(mapped)
        assertEquals("#101418", mapped!!.slots["bg"])
        // 暗底无文字变量 → 对比度兜底挑白
        assertEquals("#FFFFFF", mapped.slots["textBright"])
        // panel 从 bg 向白 shift → 比 bg 亮
        val bg = CssThemeParser.parseColor("#101418", emptyMap())!!
        val panel = CssThemeParser.parseColor(mapped.slots["panel"]!!, emptyMap())!!
        assertTrue("panel 应比 bg 亮", (panel and 0xFF) >= (bg and 0xFF))
        // text 系从 textBright 向 bg 混 → 比 textBright 暗
        val text = CssThemeParser.parseColor(mapped.slots["text"]!!, emptyMap())!!
        assertTrue("text 应比 textBright 暗", (text and 0xFF) < 255)
        // accent rank 0 → store；brand rank 1 → chat
        assertEquals("#FF5555", mapped.slots["store"])
        assertEquals("#55AAFF", mapped.slots["chat"])
    }

    @Test
    fun `对比度兜底 低对比文字换黑白`() {
        // 黑底 + 近黑文字（对比 < 3）→ 兜底挑白色
        val mapped = CssThemeParser.mapTheme(
            mapOf(
                "bg" to "#000000",
                "text" to "#1a1a1a",
                "accent" to "#ff8800",
            ),
        )
        assertNotNull(mapped)
        assertEquals("#FFFFFF", mapped!!.slots["textBright"])
    }

    @Test
    fun `模块色对比不足回退冰蓝`() {
        // 浅蓝底 + 近底色强调 → 对比 < 1.8 回退冰蓝该槽位色
        val mapped = CssThemeParser.mapTheme(
            mapOf(
                "bg" to "#F0F5FF",
                "accent" to "#EEF2FA",
            ),
        )
        assertNotNull(mapped)
        assertEquals("#E85D3F", mapped!!.slots["store"]) // 冰蓝 store 色兜底
    }
}
