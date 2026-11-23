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

    // ── 2026-11-23 音效相位挑选 ────────────────────────────────

    private fun audio(path: String, size: Int = 1000) = TarReader.Entry(path, ByteArray(size))

    @Test
    fun `音效词根各归相位`() {
        val pick = DshPetSkinImporter.pickSounds(
            listOf(audio("assets/fail.mp3"), audio("assets/complete.wav"), audio("assets/tap.ogg")),
        )
        assertEquals("assets/fail.mp3", pick["failed"]?.path)
        assertEquals("assets/complete.wav", pick["done"]?.path)
        assertEquals("assets/tap.ogg", pick["click"]?.path)
    }

    @Test
    fun `唯一无词根音频当 done（ikun voice_mp3 模式）`() {
        val pick = DshPetSkinImporter.pickSounds(listOf(audio("assets/voice.mp3")))
        assertEquals(mapOf("done" to "assets/voice.mp3").keys, pick.keys)
        assertEquals("assets/voice.mp3", pick["done"]?.path)
    }

    @Test
    fun `音效排除 node_modules 与隐藏目录`() {
        val pick = DshPetSkinImporter.pickSounds(
            listOf(audio("node_modules/lib/done.mp3"), audio(".git/done.mp3")),
        )
        assertEquals(emptyMap<String, TarReader.Entry>().keys, pick.keys)
    }

    @Test
    fun `过大音效被排除`() {
        val huge = audio("assets/done.mp3", size = PetSkinStore.MAX_SOUND_BYTES + 1)
        val ok = audio("assets/done.wav")
        val pick = DshPetSkinImporter.pickSounds(listOf(huge, ok))
        assertEquals("assets/done.wav", pick["done"]?.path)
    }

    @Test
    fun `音效条数 cap`() {
        val entries = (0 until 20).map { audio("assets/done$it.mp3") }
        val pick = DshPetSkinImporter.pickSounds(entries)
        assertEquals(1, pick.size) // 词根全命中 done，putIfAbsent 只留第一个
    }

    // ── 2026-11-23 in-frame 帧序列协议 ─────────────────────────

    private fun inFrameManifest() = """
        {"default":"default.webp",
         "think":{"imgs":["think1.webp","think2.webp"],"delay":400},
         "error":"oops.webp"}
    """.toByteArray()

    @Test
    fun `inframe_manifest 加全帧图命中`() {
        val manifest = TarReader.Entry("assets/manifest.json", inFrameManifest())
        val frames = listOf(
            entry("assets/default.webp", size = 500),
            entry("assets/think1.webp", size = 500),
            entry("assets/think2.webp", size = 500),
            entry("assets/oops.webp", size = 500),
        )
        val pick = DshPetSkinImporter.pickInFrame(listOf(manifest) + frames)
        assertEquals(4, pick?.images?.size)
        // 归一化清单：本地 frame_N_ 前缀文件名（org.json HashMap 无序，不断言具体序号）
        val json = pick?.framesJson?.toString(Charsets.UTF_8) ?: ""
        assert(json.contains("\"think\"")) { json }
        assert(json.contains("delay\":400")) { json }
        assert(json.contains("_think1.webp")) { json }
        assert(json.contains("frame_")) { json }
    }

    @Test
    fun `inframe_缺帧放弃（宁可退化也不残废）`() {
        val manifest = TarReader.Entry("assets/manifest.json", inFrameManifest())
        val partial = listOf(entry("assets/default.webp", size = 500))
        assertNull(DshPetSkinImporter.pickInFrame(listOf(manifest) + partial))
    }

    @Test
    fun `inframe_无 manifest 回退 null`() {
        assertNull(DshPetSkinImporter.pickInFrame(listOf(entry("assets/pet.png"))))
    }

    @Test
    fun `inframe_坏 JSON 回退 null`() {
        val bad = TarReader.Entry("assets/manifest.json", "not-json{{{".toByteArray())
        assertNull(DshPetSkinImporter.pickInFrame(listOf(bad)))
    }

    @Test
    fun `inframe_帧数超 cap 放弃`() {
        val count = PetSkinStore.MAX_FRAMES + 2
        val manifest = TarReader.Entry(
            "assets/manifest.json",
            org.json.JSONObject().put(
                "default",
                org.json.JSONObject().put("imgs", org.json.JSONArray((0 until count).map { "f$it.webp" })),
            ).toString().toByteArray(),
        )
        val frames = (0 until count).map { entry("assets/f$it.webp", size = 500) }
        assertNull(DshPetSkinImporter.pickInFrame(listOf(manifest) + frames))
    }
}
