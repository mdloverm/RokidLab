package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主题提取器纯逻辑（2026-11-24 三改）：文本扫描兜底候选 caps + 立绘挑选词根/排除。
 * 配色映射本身由 CssThemeParserTest 覆盖，这里钉死挑选层。
 */
class DshThemeImporterTest {

    private fun entry(path: String, size: Int = 64 * 1024) =
        TarReader.Entry(path, ByteArray(size))

    private val acidNoirYml = """
        theme:
          name: acid-noir
        css:
          --an-accent: "#B4FF39"
          --an-structure: "#111111"
          --an-event: "#FF3EA5"
          --an-warning: "#FFB347"
    """.trimIndent()

    // ── 文本扫描兜底 ─────────────────────────────────────────

    @Test
    fun `无 CSS 时文本文件可扫描出配色变量`() {
        val vars = CssThemeParser.extractVars(acidNoirYml)
        val mapped = CssThemeParser.mapTheme(vars)
        assertTrue(mapped != null && mapped.matched >= 2)
        assertTrue(mapped!!.slots.values.all { it.matches(Regex("#[0-9A-F]{6}")) })
    }

    @Test
    fun `pickTextFiles 只收文本扩展名且确定性排序`() {
        val yml = entry("package/theme/theme.yml")
        val js = entry("package/src/index.js")
        val css = entry("package/style.css")
        val png = entry("package/assets/a.png")
        val pick = DshThemeImporter.pickTextFiles(listOf(png, js, yml, css))
        // css 不进文本兜底候选（css 走优先路径），png 不参与
        assertEquals(listOf(js.path, yml.path), pick.map { it.path })
    }

    @Test
    fun `pickTextFiles capped：单文件超限剔除 总量封顶`() {
        val big = entry("package/a.js", size = DshThemeImporter.MAX_CSS_BYTES + 1) // 单文件超限
        val many = (0 until 40).map { entry("package/b%02d.json".format(it), size = 100 * 1024) }
        val pick = DshThemeImporter.pickTextFiles(listOf(big) + many)
        assertEquals(DshThemeImporter.MAX_TEXT_FILES, pick.size) // 32×100KB=3.2MB 未触总量顶
        assertEquals("package/b00.json", pick.first().path)
        // 总量封顶：300KB/个，4MB 只装得下 13 个
        val fat = (0 until 20).map { entry("package/c%02d.json".format(it), size = 300 * 1024) }
        assertEquals(13, DshThemeImporter.pickTextFiles(fat).size)
    }

    // ── 立绘挑选 ─────────────────────────────────────────────

    @Test
    fun `立绘词根命中优先（路径序）`() {
        val rope = entry("package/assets/rope.png")
        val maid = entry("package/assets/maid.png")
        val wall = entry("package/assets/bg.jpg", size = 3 * 1024 * 1024)
        val pick = DshThemeImporter.pickPetIllustration(listOf(wall, maid, rope))
        assertEquals(maid.path, pick?.path) // maid < rope 字典序，取路径序第一个
    }

    @Test
    fun `立绘兜底取最大 PNG 且排除壁纸撞图`() {
        val wall = entry("package/assets/best.png", size = 2 * 1024 * 1024)
        val other = entry("package/assets/illust.png", size = 100 * 1024)
        val pick = DshThemeImporter.pickPetIllustration(listOf(wall, other), excludePaths = setOf(wall.path))
        assertEquals(other.path, pick?.path)
    }

    @Test
    fun `立绘候选过小或全排除时返回 null`() {
        val icon = entry("package/assets/icon.png", size = 1024) // < 32KB 不配当立绘
        assertNull(DshThemeImporter.pickPetIllustration(listOf(icon)))
        val cand = entry("package/assets/char.png")
        assertNull(DshThemeImporter.pickPetIllustration(listOf(cand), excludePaths = setOf(cand.path)))
    }

    @Test
    fun `previews 截图目录不进立绘候选`() {
        val shot = entry("package/previews/char-1.png", size = 512 * 1024)
        assertNull(DshThemeImporter.pickPetIllustration(listOf(shot)))
    }

    @Test
    fun `SVG 背景可进主题通道但立绘不收 SVG`() {
        // 2026-11-24 全量审计缺口修复（songgrid 实证）：IMAGE_EXTS 加 .svg 后壁纸候选有了，
        // 但立绘渲染走 BitmapFactory 解不了 SVG——必须显式排除
        val svgWall = TarReader.Entry(
            "package/assets/ink-night.svg",
            ("<svg xmlns=\"http://www.w3.org/2000/svg\"/>" + "<!-- pad -->").repeat(200).toByteArray(),
        )
        val pngChar = entry("package/assets/char.png", size = 100 * 1024)
        assertTrue(
            DshWallpaperImporter.pickWallpapers(listOf(svgWall), { DshWallpaperImporter.svgViewBoxBounds(it) })
                .map { it.path }.contains(svgWall.path),
        )
        assertEquals(pngChar.path, DshThemeImporter.pickPetIllustration(listOf(pngChar, svgWall))?.path)
        assertNull(DshThemeImporter.pickPetIllustration(listOf(svgWall)))
    }

    @Test
    fun `主题包整体编排：配套壁纸只取首张（一整套语义）`() {
        val walls = (0 until 8).map { entry("package/assets/%02d-narrow.webp".format(it), size = 1024 * 1024) }
        assertEquals(1, DshWallpaperImporter.pickWallpapers(walls) { null }.take(1).size)
    }

    @Test
    fun `主题 meta 往返：附带壁纸与立绘 id 不丢`() {
        val meta = ThemeProfile(
            id = "dsh-theme-x",
            name = "Holo",
            source = "Holo@1.0.0",
            colors = mapOf("bg" to "#111111", "panel" to "#222222", "chat" to "#333333"),
            tokens = mapOf("xp-face" to "#c0c0c0", "xp-blue" to "#0055ea"),
            importedAt = 42L,
            wallpaperId = "dsh-wall-x",
            petSkinId = "dsh-pet-x",
        )
        val round = ThemeStore.parseMeta(
            """{"id":"dsh-theme-x","name":"Holo","source":"Holo@1.0.0","importedAt":42,
                "wallpaperId":"dsh-wall-x","petSkinId":"dsh-pet-x",
                "tokens":{"xp-face":"#c0c0c0","xp-blue":"#0055ea"},
                "colors":{"bg":"#111111","panel":"#222222","chat":"#333333"}}""".trimIndent(),
        )
        assertEquals(meta, round)
        // 旧版 meta（无附带资产/无 tokens 字段）兼容：tokens 落空表，不判坏
        val legacy = ThemeStore.parseMeta(
            """{"id":"dsh-theme-y","name":"T","source":"T@1","importedAt":1,
                "colors":{"bg":"#111111","panel":"#222222","chat":"#333333"}}""".trimIndent(),
        )
        assertTrue(legacy?.wallpaperId == null && legacy?.petSkinId == null)
        assertTrue(legacy?.tokens?.isEmpty() == true)
    }

    // ── 多皮肤合并显示 / 主题配置 unit 字段（2026-12-16）────────

    @Test
    fun `resolveUnitSkinKey 支持精确与前导零归一匹配`() {
        val keys = listOf("01", "02")
        assertEquals("01", ThemeStore.resolveUnitSkinKey("01", keys))
        assertEquals("02", ThemeStore.resolveUnitSkinKey("02", keys))
        assertEquals("02", ThemeStore.resolveUnitSkinKey("2", keys))
        assertEquals("01", ThemeStore.resolveUnitSkinKey(" 1 ", keys))
        assertNull(ThemeStore.resolveUnitSkinKey("03", keys))
        assertNull(ThemeStore.resolveUnitSkinKey(null, keys))
        assertNull(ThemeStore.resolveUnitSkinKey("", keys))
        assertNull(ThemeStore.resolveUnitSkinKey("01", emptyList()))
    }

    @Test
    fun `groupBySource 同源多皮肤只出一行且激活皮肤优先作代表`() {
        fun profile(id: String, source: String, skinKey: String?, at: Long) = ThemeProfile(
            id = id, name = id, source = source,
            colors = mapOf("bg" to "#111111", "panel" to "#222222", "chat" to "#333333"),
            importedAt = at, skinKey = skinKey,
        )
        val one = profile("dsh-theme-aaa-01", "Eva@1.0", "01", 10)
        val two = profile("dsh-theme-aaa-02", "Eva@1.0", "02", 10)
        val other = profile("dsh-theme-bbb", "Nahida@2.0", null, 20)
        val all = listOf(two, one, other)

        // 未激活：同源取 skinKey 最小者作代表，组按 importedAt 倒序
        val idle = ThemeStore.groupBySource(all, null)
        assertEquals(listOf("dsh-theme-bbb", "dsh-theme-aaa-01"), idle.map { it.id })

        // 激活 02：同源代表变成 02，不再重复出现
        val active02 = ThemeStore.groupBySource(all, "dsh-theme-aaa-02")
        assertEquals(listOf("dsh-theme-bbb", "dsh-theme-aaa-02"), active02.map { it.id })
        assertEquals(2, active02.size)
    }
}
