package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 桌宠素材挑选纯逻辑：确定性规则逐条钉死（关键词优先、兜底、排除项）。 */
class DshPetSkinImporterTest {

    private fun entry(path: String, size: Int = 100) =
        TarReader.Entry(path, ByteArray(size))

    @Test
    fun `idle 与 busy 关键词各归其位`() {
        val idle = entry("package/assets/cat-idle.png")
        val busy = entry("package/assets/cat-busy.png")
        val pick = DshPetSkinImporter.pickSkinAssets(listOf(busy, idle))
        assertEquals(idle.path, pick?.first?.path)
        assertEquals(busy.path, pick?.second?.path)
    }

    @Test
    fun `单图包兜底为 idle 且无 busy`() {
        val only = entry("package/img/pet.png")
        val pick = DshPetSkinImporter.pickSkinAssets(listOf(only))
        assertEquals(only.path, pick?.first?.path)
        assertNull(pick?.second)
    }

    @Test
    fun `没有关键词时不猜 busy 只给单态 idle`() {
        // 不做"第二张图当 busy"的猜测：宁缺勿错，退化成单态皮肤
        val first = entry("package/img/a.png")
        val second = entry("package/img/b.webp")
        val pick = DshPetSkinImporter.pickSkinAssets(listOf(first, second))
        assertEquals(first.path, pick?.first?.path)
        assertNull(pick?.second)
    }

    @Test
    fun `过大图片被排除`() {
        val huge = entry("package/wallpaper.png", size = PetSkinStore.MAX_IMAGE_BYTES + 1)
        val ok = entry("package/pet-idle.png")
        val pick = DshPetSkinImporter.pickSkinAssets(listOf(huge, ok))
        assertEquals(ok.path, pick?.first?.path)
    }

    @Test
    fun `node_modules 与隐藏文件不参与`() {
        val dep = entry("package/node_modules/lib/idle.png")
        val hidden = entry("package/.git/idle.png")
        val pick = DshPetSkinImporter.pickSkinAssets(listOf(dep, hidden))
        assertNull(pick)
    }

    @Test
    fun `非图片扩展名不参与`() {
        val pick = DshPetSkinImporter.pickSkinAssets(listOf(entry("package/pet.json"), entry("package/README.md")))
        assertNull(pick)
    }

    // ── dsh 官方 Codex 精灵图协议（2026-11-21）───────────────────

    private fun manifestJson(displayName: String = "Codex Pet") =
        """{"id":"codex","displayName":"$displayName","spritesheetPath":"spritesheet.webp"}""".toByteArray()

    @Test
    fun `codex_manifest 加精灵图命中`() {
        val manifest = TarReader.Entry("package/pet.json", manifestJson())
        val sheet = entry("package/spritesheet.webp", size = 1536)
        val pick = DshPetSkinImporter.pickCodexSpritesheet(listOf(manifest, sheet))
        assertEquals("Codex Pet", pick?.first)
        assertEquals(sheet.path, pick?.second?.path)
    }

    @Test
    fun `codex_无 manifest 回退 null`() {
        assertNull(DshPetSkinImporter.pickCodexSpritesheet(listOf(entry("package/img/pet.png"))))
    }

    @Test
    fun `codex_sheet 缺失回退 null`() {
        val pick = DshPetSkinImporter.pickCodexSpritesheet(
            listOf(TarReader.Entry("package/pet.json", manifestJson())),
        )
        assertNull(pick)
    }

    @Test
    fun `codex_sheet 超大排除`() {
        val huge = entry("package/spritesheet.webp", size = PetSkinStore.MAX_SHEET_BYTES + 1)
        val pick = DshPetSkinImporter.pickCodexSpritesheet(
            listOf(TarReader.Entry("package/pet.json", manifestJson()), huge),
        )
        assertNull(pick)
    }

    @Test
    fun `codex_坏 manifest JSON 回退 null`() {
        val bad = TarReader.Entry("package/pet.json", "not-json{{{".toByteArray())
        assertNull(DshPetSkinImporter.pickCodexSpritesheet(listOf(bad, entry("package/spritesheet.webp"))))
    }
}
