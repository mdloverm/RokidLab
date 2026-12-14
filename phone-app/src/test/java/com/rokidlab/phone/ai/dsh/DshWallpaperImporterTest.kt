package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 壁纸素材挑选纯逻辑：判定特征逐条钉死（narrow 优先 / full 兜底 / 截图目录排除 / 大小窗 / 宽高分档）。 */
class DshWallpaperImporterTest {

    private fun entry(path: String, size: Int = 1024 * 1024) =
        TarReader.Entry(path, ByteArray(size))

    /**
     * 测试用 boundsOf：SVG 走真实 viewBox 解析（纯 JVM），位图按「bytes 引用 → 尺寸」
     * 查表（ByteArray equals 即引用相等）；没登记的 bytes = 解不出尺寸。
     */
    private fun boundsFn(vararg dims: Pair<TarReader.Entry, DshWallpaperImporter.ImageBounds>) =
        { bytes: ByteArray -> dims.firstOrNull { it.first.bytes === bytes }?.second }

    private fun dims(e: TarReader.Entry, w: Int, h: Int) = e to DshWallpaperImporter.ImageBounds(w, h)

    private fun pick(entries: List<TarReader.Entry>, bounds: Array<out Pair<TarReader.Entry, DshWallpaperImporter.ImageBounds>> = emptyArray()) =
        DshWallpaperImporter.pickWallpapers(entries, boundsFn(*bounds))

    // ── 既有判定特征（尺寸未知 = 解不出，行为与旧版一致）──────────────

    @Test
    fun `narrow 命名优先 且按路径确定性排序`() {
        val aaa = entry("package/assets/aaa-narrow.webp")
        val bbb = entry("package/assets/bbb-narrow.webp")
        val wide = entry("package/assets/aaa-wide.webp")
        val pick = pick(listOf(bbb, wide, aaa))
        assertEquals(listOf(aaa.path, bbb.path), pick.map { it.path })
    }

    @Test
    fun `无 narrow 回退 full 与 background 与 current`() {
        val full = entry("package/assets/builtin/full-01.webp")
        val bg = entry("package/assets/background.jpg")
        val cur = entry("package/assets/current.jpg")
        val icon = entry("package/assets/icon.png", size = 1024) // 小图不参与
        val pick = pick(listOf(icon, full, bg, cur))
        // 尺寸未知 → 同档内按路径排序：background.jpg < builtin/full-01.webp < current.jpg
        assertEquals(listOf(bg.path, full.path, cur.path), pick.map { it.path })
    }

    @Test
    fun `无命名特征兜底取最大单图`() {
        val small = entry("package/img/a.png", size = 200 * 1024)
        val big = entry("package/img/b.png", size = 3 * 1024 * 1024)
        val pick = pick(listOf(small, big))
        assertEquals(listOf(big.path), pick.map { it.path })
    }

    @Test
    fun `previews 与 readme 截图目录排除`() {
        val shot = entry("package/previews/screenshot-1.webp")
        val readme = entry("package/readme/preview.jpg")
        val pick = pick(listOf(shot, readme))
        assertTrue(pick.isEmpty())
    }

    @Test
    fun `过小图标与过大图排除`() {
        val icon = entry("package/assets/icon.webp", size = 1024)
        val huge = entry("package/assets/wall.webp", size = WallpaperStore.MAX_IMAGE_BYTES + 1)
        val pick = pick(listOf(icon, huge))
        assertTrue(pick.isEmpty())
    }

    @Test
    fun `SVG 背景按独立地板纳入候选`() {
        // 2026-11-24 增强②（songgrid 实证）：背景是 5-17KB 的 SVG 矢量图——96KB 位图
        // 地板对文本格式无意义，SVG 用 2KB 独立地板；docs/ 截图目录排除不变
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 200\"><rect width=\"100\" height=\"200\"/></svg>"
        // svg + 注释垫到 2KB 以上（MIN_SVG_BYTES 地板），模拟真实矢量背景的体积量级
        val ink = TarReader.Entry(
            "dsh-theme-songgrid-3497be9/assets/ink-night.svg",
            (svg + "<!-- pad -->".repeat(210)).toByteArray(),
        )
        val icon = TarReader.Entry("dsh-theme-songgrid-3497be9/assets/icon.svg", "<svg/>".toByteArray())
        val doc = TarReader.Entry("dsh-theme-songgrid-3497be9/docs/yemo.png", ByteArray(200 * 1024))
        val pick = pick(listOf(ink, icon, doc))
        assertEquals(listOf(ink.path), pick.map { it.path })
    }

    @Test
    fun `isSvg 嗅探只看魔数头部`() {
        assertTrue(WallpaperStore.isSvg("<?xml version=\"1.0\"?><svg xmlns=\"x\"/>".toByteArray()))
        assertTrue(WallpaperStore.isSvg("<svg>".toByteArray()))
        // png 魔数开头的二进制不会在头部出现 <svg 字样
        // 0x89 超出 Byte 范围（-128..127），需显式 toByte()
        assertTrue(!WallpaperStore.isSvg(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(600) { 'x'.code.toByte() }))
        assertTrue(!WallpaperStore.isSvg(ByteArray(0)))
    }

    @Test
    fun `多组 narrow capped 到上限`() {
        val entries = (0 until 20).map {
            entry("package/assets/%02d-narrow.webp".format(it))
        }
        val pick = pick(entries)
        assertEquals(DshWallpaperImporter.MAX_PER_IMPORT, pick.size)
    }

    @Test
    fun `node_modules 与隐藏文件不参与`() {
        val dep = entry("package/node_modules/lib/wall.webp")
        val hidden = entry("package/.git/wall.webp")
        val pick = pick(listOf(dep, hidden))
        assertTrue(pick.isEmpty())
    }

    // ── 2026-12-14 宽高分档（横版在 Crop 下两侧全丢，竖版优先）──────────

    @Test
    fun `兜底档竖版优先于更大横版`() {
        // 横版 3MB 更大，但 Crop 成竖版背景只剩中间一条——竖版 1MB 才是正中靶心
        val landscape = entry("package/img/pano.png", size = 3 * 1024 * 1024)
        val portrait = entry("package/img/wall.png", size = 1024 * 1024)
        val pick = pick(
            listOf(landscape, portrait),
            arrayOf(dims(landscape, 1920, 1080), dims(portrait, 1080, 1920)),
        )
        assertEquals(listOf(portrait.path), pick.map { it.path })
    }

    @Test
    fun `narrow 档内竖版排前横版靠后`() {
        val a = entry("package/assets/a-narrow.webp")
        val b = entry("package/assets/b-narrow.webp")
        val pick = pick(
            listOf(a, b),
            arrayOf(dims(a, 800, 600), dims(b, 600, 1600)), // a 横版 / b 竖版
        )
        assertEquals(listOf(b.path, a.path), pick.map { it.path })
    }

    @Test
    fun `全横版时兜底仍取最大单图`() {
        val small = entry("package/img/s.png", size = 200 * 1024)
        val big = entry("package/img/b.png", size = 3 * 1024 * 1024)
        val pick = pick(
            listOf(small, big),
            arrayOf(dims(small, 400, 300), dims(big, 3840, 2160)),
        )
        assertEquals(listOf(big.path), pick.map { it.path })
    }

    @Test
    fun `未知尺寸排在横版前竖版后`() {
        val unknown = entry("package/assets/u-narrow.webp")
        val landscape = entry("package/assets/l-narrow.webp")
        val portrait = entry("package/assets/p-narrow.webp")
        val pick = pick(
            listOf(unknown, landscape, portrait),
            arrayOf(dims(landscape, 1600, 900), dims(portrait, 900, 1600)),
        )
        assertEquals(listOf(portrait.path, unknown.path, landscape.path), pick.map { it.path })
    }

    @Test
    fun `SVG viewBox 参与形状分档`() {
        val svgWide = "<svg xmlns=\"x\" viewBox=\"0 0 400 100\"><rect/></svg>"
        val wide = TarReader.Entry("package/assets/wide-narrow.svg", (svgWide + "<!-- pad -->".repeat(200)).toByteArray())
        val svgTall = "<svg xmlns=\"x\" viewBox=\"0 0 100 400\"><rect/></svg>"
        val tall = TarReader.Entry("package/assets/tall-narrow.svg", (svgTall + "<!-- pad -->".repeat(200)).toByteArray())
        val pick = pick(listOf(wide, tall))
        assertEquals(listOf(tall.path, wide.path), pick.map { it.path })
    }

    @Test
    fun `viewBox 解析边界`() {
        val b = DshWallpaperImporter.svgViewBoxBounds(
            "<svg viewBox='0 0 100 200'></svg>".toByteArray(), // 单引号
        )
        assertEquals(DshWallpaperImporter.ImageBounds(100, 200), b)
        assertNull(DshWallpaperImporter.svgViewBoxBounds("<svg></svg>".toByteArray())) // 无 viewBox
        assertNull(
            DshWallpaperImporter.svgViewBoxBounds(
                "<svg viewBox=\"0 0 100 -5\"></svg>".toByteArray(), // 负值无效
            ),
        )
        assertTrue(DshWallpaperImporter.ImageBounds(100, 100).isPortrait) // 正方形算竖版（不劣于横版）
    }
}
