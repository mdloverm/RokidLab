package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 壁纸素材挑选纯逻辑：判定特征逐条钉死（narrow 优先 / full 兜底 / 截图目录排除 / 大小窗）。 */
class DshWallpaperImporterTest {

    private fun entry(path: String, size: Int = 1024 * 1024) =
        TarReader.Entry(path, ByteArray(size))

    @Test
    fun `narrow 命名优先 且按路径确定性排序`() {
        val aaa = entry("package/assets/aaa-narrow.webp")
        val bbb = entry("package/assets/bbb-narrow.webp")
        val wide = entry("package/assets/aaa-wide.webp")
        val pick = DshWallpaperImporter.pickWallpapers(listOf(bbb, wide, aaa))
        assertEquals(listOf(aaa.path, bbb.path), pick.map { it.path })
    }

    @Test
    fun `无 narrow 回退 full 与 background 与 current`() {
        val full = entry("package/assets/builtin/full-01.webp")
        val bg = entry("package/assets/background.jpg")
        val cur = entry("package/assets/current.jpg")
        val icon = entry("package/assets/icon.png", size = 1024) // 小图不参与
        val pick = DshWallpaperImporter.pickWallpapers(listOf(icon, full, bg, cur))
        // 确定性按路径排序：background.jpg < builtin/full-01.webp < current.jpg
        assertEquals(listOf(bg.path, full.path, cur.path), pick.map { it.path })
    }

    @Test
    fun `无命名特征兜底取最大单图`() {
        val small = entry("package/img/a.png", size = 200 * 1024)
        val big = entry("package/img/b.png", size = 3 * 1024 * 1024)
        val pick = DshWallpaperImporter.pickWallpapers(listOf(small, big))
        assertEquals(listOf(big.path), pick.map { it.path })
    }

    @Test
    fun `previews 与 readme 截图目录排除`() {
        val shot = entry("package/previews/screenshot-1.webp")
        val readme = entry("package/readme/preview.jpg")
        val pick = DshWallpaperImporter.pickWallpapers(listOf(shot, readme))
        assertTrue(pick.isEmpty())
    }

    @Test
    fun `过小图标与过大图排除`() {
        val icon = entry("package/assets/icon.webp", size = 1024)
        val huge = entry("package/assets/wall.webp", size = WallpaperStore.MAX_IMAGE_BYTES + 1)
        val pick = DshWallpaperImporter.pickWallpapers(listOf(icon, huge))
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
        val pick = DshWallpaperImporter.pickWallpapers(listOf(ink, icon, doc))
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
        val pick = DshWallpaperImporter.pickWallpapers(entries)
        assertEquals(DshWallpaperImporter.MAX_PER_IMPORT, pick.size)
    }

    @Test
    fun `node_modules 与隐藏文件不参与`() {
        val dep = entry("package/node_modules/lib/wall.webp")
        val hidden = entry("package/.git/wall.webp")
        val pick = DshWallpaperImporter.pickWallpapers(listOf(dep, hidden))
        assertTrue(pick.isEmpty())
    }
}
