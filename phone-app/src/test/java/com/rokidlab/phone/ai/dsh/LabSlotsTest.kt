package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插座契约解析测试：meta.json 解析的容错边界。
 * （PetSkinStore 的 IO/落盘部分依赖 Android Context，不进单测；这里只测纯函数。）
 */
class LabSlotsTest {

    @Test
    fun `meta 解析完整字段`() {
        val json = """
            {"id":"dsh-pet-abc","name":"小猫","source":"@x/dsh-pet@1.0",
             "idle":"/data/user/0/com.rokidlab.phone/files/dsh_pet_skins/dsh-pet-abc/idle.bin",
             "busy":"/data/user/0/com.rokidlab.phone/files/dsh_pet_skins/dsh-pet-abc/busy.bin",
             "importedAt":1234567890}
        """.trimIndent()
        val skin = PetSkinStore.parseMeta(json)!!
        assertEquals("dsh-pet-abc", skin.id)
        assertEquals("小猫", skin.name)
        assertEquals("@x/dsh-pet@1.0", skin.source)
        assertEquals("/data/user/0/com.rokidlab.phone/files/dsh_pet_skins/dsh-pet-abc/idle.bin", skin.idlePath)
        assertEquals(1234567890L, skin.importedAt)
    }

    @Test
    fun `busy 缺省为 null`() {
        val json = """{"id":"x","name":"n","source":"s","idle":"/files/idle.bin"}"""
        val skin = PetSkinStore.parseMeta(json)!!
        assertNull(skin.busyPath)
    }

    @Test
    fun `缺 idle 的 meta 直接拒绝`() {
        val json = """{"id":"x","name":"n","source":"s"}"""
        assertNull(PetSkinStore.parseMeta(json))
    }

    @Test
    fun `坏 JSON 返回 null 不抛异常`() {
        assertNull(PetSkinStore.parseMeta("not json at all"))
    }

    // ═══════════════ 2026-11-23 动态扩展：sounds / framesPath ═══════════════

    @Test
    fun `meta sounds 与 frames 字段可解析`() {
        val json = """
            {"id":"x","name":"n","source":"s","idle":"/files/idle.gif",
             "sounds":{"done":"/files/sound_done.mp3","failed":"/files/sound_failed.wav"},
             "frames":"/files/frames.json","importedAt":1}
        """.trimIndent()
        val skin = PetSkinStore.parseMeta(json)!!
        assertEquals(mapOf("done" to "/files/sound_done.mp3", "failed" to "/files/sound_failed.wav"), skin.sounds)
        assertEquals("/files/frames.json", skin.framesPath)
    }

    @Test
    fun `sounds 与 frames 缺省为空`() {
        val json = """{"id":"x","name":"n","source":"s","idle":"/files/idle.png"}"""
        val skin = PetSkinStore.parseMeta(json)!!
        assertEquals(emptyMap<String, String>(), skin.sounds)
        assertNull(skin.framesPath)
    }

    @Test
    fun `sounds 值为空串的相位被丢弃`() {
        val json = """{"id":"x","name":"n","source":"s","idle":"/files/idle.png",
            "sounds":{"done":"","click":"/files/sound_click.mp3"}}"""
        val skin = PetSkinStore.parseMeta(json)!!
        assertEquals(mapOf("click" to "/files/sound_click.mp3"), skin.sounds)
    }

    // ═══════════════ 2026-11-23 T2：jsPath（client.js 皮肤）═══════════════

    @Test
    fun `meta js 字段可解析且缺省 null`() {
        val with = PetSkinStore.parseMeta(
            """{"id":"x","name":"n","source":"s","idle":"/files/idle.png",
                "js":"/files/dsh_pet_skins/x/client.js"}""",
        )!!
        assertEquals("/files/dsh_pet_skins/x/client.js", with.jsPath)
        val without = PetSkinStore.parseMeta("""{"id":"x","name":"n","source":"s","idle":"/files/idle.png"}""")!!
        assertNull(without.jsPath)
    }

    // ═══════════════ 2026-11-23 T4：videos（webm 透明视频池）═══════════════

    @Test
    fun `meta videos 字段可解析且坏值被过滤`() {
        val skin = PetSkinStore.parseMeta(
            """{"id":"x","name":"n","source":"s","idle":"/files/idle.png",
                "videos":{"idle":"/d/x/video_idle.webm","click":"","busy":"/d/x/video_busy.webm"}}""",
        )!!
        assertEquals(
            mapOf("idle" to "/d/x/video_idle.webm", "busy" to "/d/x/video_busy.webm"),
            skin.videos,
        )
        val without = PetSkinStore.parseMeta("""{"id":"x","name":"n","source":"s","idle":"/files/idle.png"}""")!!
        assertTrue(without.videos.isEmpty())
    }

    // ═══════════════ 第十五批（2026-11-25）：capabilities（仅 JS 皮肤）═══════════════

    @Test
    fun `meta capabilities 字段可解析且非字符串被丢弃`() {
        val skin = PetSkinStore.parseMeta(
            """{"id":"x","name":"n","source":"s","idle":"/files/idle.png",
                "js":"/files/dsh_pet_skins/x/client.js",
                "capabilities":["network:egress","fs:write",42,"",null]}""",
        )!!
        assertEquals(listOf("network:egress", "fs:write"), skin.capabilities)
        val without = PetSkinStore.parseMeta("""{"id":"x","name":"n","source":"s","idle":"/files/idle.png"}""")!!
        assertTrue(without.capabilities.isEmpty())
    }

    @Test
    fun `meta capabilities 往返保留（落盘→JSON→读回）`() {
        val skin = PetSkin(
            id = "dsh-pet-x", name = "n", source = "pkg@1.0", idlePath = "/files/idle.png",
            busyPath = null, importedAt = 0L,
            jsPath = "/files/dsh_pet_skins/dsh-pet-x/client.js",
            capabilities = listOf("subprocess", "sessions:read"),
        )
        val roundTrip = PetSkinStore.parseMeta(PetSkinStore.toMetaJsonForTest(skin))!!
        assertEquals(skin.capabilities, roundTrip.capabilities)
        assertEquals(skin.jsPath, roundTrip.jsPath)
        // 无 JS 皮肤：capabilities 恒空（纯素材皮肤不参与工具授权）
        val noJs = PetSkin(
            id = "dsh-pet-y", name = "n", source = "pkg@1.0", idlePath = "/files/idle.png",
            busyPath = null, importedAt = 0L,
        )
        val roundTripNoJs = PetSkinStore.parseMeta(PetSkinStore.toMetaJsonForTest(noJs))!!
        assertTrue(roundTripNoJs.capabilities.isEmpty())
    }

    @Test
    fun `sniffImageExt 魔数判据`() {
        assertEquals(".png", sniffImageExt(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0, 0, 0, 0, 0)))
        assertEquals(".webp", sniffImageExt("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()))
        assertEquals(".gif", sniffImageExt("GIF89a".toByteArray()))
        assertEquals(".jpg", sniffImageExt(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x10)))
        assertEquals(".bin", sniffImageExt("whatever".toByteArray()))
        assertEquals(".bin", sniffImageExt(ByteArray(0)))
    }

    @Test
    fun `isAudioBytes 魔数判据`() {
        // wav: RIFF 头
        assertEquals(true, isAudioBytes(("RIFF" + "\u0000".repeat(80)).toByteArray()))
        // ogg: OggS 头
        assertEquals(true, isAudioBytes(("OggS" + "\u0000".repeat(80)).toByteArray()))
        // mp3: ID3 头
        assertEquals(true, isAudioBytes(("ID3" + "\u0000".repeat(80)).toByteArray()))
        // mp3: 裸帧同步头 0xFFEx
        assertEquals(true, isAudioBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte()) + ByteArray(80)))
        // 非音频（png 头）
        assertEquals(false, isAudioBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(80)))
        // 太短
        assertEquals(false, isAudioBytes("RIFF".toByteArray()))
    }

    // ═══════════════ SidePanelSectionStore.parseSection ═══════════════

    @Test
    fun `section 解析完整字段`() {
        val json = """
            {"id":"dsh-side-abc","title":"Skill Center","lines":["第一行","第二行"],
             "source":"dsh-skill-center@1.2.0","homepage":"https://github.com/x/y","installedAt":999}
        """.trimIndent()
        val s = SidePanelSectionStore.parseSection(json)!!
        assertEquals("dsh-side-abc", s.id)
        assertEquals("Skill Center", s.title)
        assertEquals(listOf("第一行", "第二行"), s.lines)
        assertEquals("dsh-skill-center@1.2.0", s.source)
        assertEquals("https://github.com/x/y", s.homepage)
        assertEquals(999L, s.installedAt)
    }

    @Test
    fun `section 缺省字段回默认（lines 空 source null）`() {
        val json = """{"id":"x1","title":"T"}"""
        val s = SidePanelSectionStore.parseSection(json)!!
        assertEquals(emptyList<String>(), s.lines)
        assertNull(s.source)
        assertNull(s.homepage)
        assertEquals(0L, s.installedAt)
    }

    @Test
    fun `section 缺 id 或 title 直接拒绝`() {
        assertNull(SidePanelSectionStore.parseSection("""{"title":"only title"}"""))
        assertNull(SidePanelSectionStore.parseSection("""{"id":"only-id"}"""))
        assertNull(SidePanelSectionStore.parseSection("""{"id":"","title":"T"}"""))
    }

    @Test
    fun `section 坏 JSON 返回 null 不抛异常`() {
        assertNull(SidePanelSectionStore.parseSection("{{{"))
    }

    @Test
    fun `section clientPath 字段可读写（2026-11-21 可运行插件面板）`() {
        val json = """
            {"id":"dsh-side-abc","title":"PosterFlow","lines":["x"],
             "clientPath":"/data/user/0/com.rokidlab.phone/files/dsh_side_sections/dsh-side-abc/client.js"}
        """.trimIndent()
        val s = SidePanelSectionStore.parseSection(json)!!
        assertEquals(
            "/data/user/0/com.rokidlab.phone/files/dsh_side_sections/dsh-side-abc/client.js",
            s.clientPath,
        )
        // 落盘 → JSON → 读回：clientPath 路径原样保留（真实运行靠它定位 client.js）
        val roundTrip = SidePanelSectionStore.parseSection(
            SidePanelSectionStore.toSectionJsonForTest(s),
        )!!
        assertEquals(s.clientPath, roundTrip.clientPath)
        // 没有 clientPath 的旧格式：读回为 null（纯信息卡）
        assertNull(SidePanelSectionStore.parseSection("""{"id":"x1","title":"T"}""")!!.clientPath)
    }
}
