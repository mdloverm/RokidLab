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
