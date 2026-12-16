package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    // ── 2026-11-23 T1 包内 JS/JSON 内嵌 base64 资产提取 ─────────

    private val WAV_BYTES = ByteArray(200).also {
        it[0] = 'R'.code.toByte(); it[1] = 'I'.code.toByte()
        it[2] = 'F'.code.toByte(); it[3] = 'F'.code.toByte()
        it[8] = 'W'.code.toByte(); it[9] = 'A'.code.toByte()
        it[10] = 'V'.code.toByte(); it[11] = 'E'.code.toByte()
    }
    private val PNG_BYTES = ByteArray(200).also {
        it[0] = 0x89.toByte(); it[1] = 'P'.code.toByte()
        it[2] = 'N'.code.toByte(); it[3] = 'G'.code.toByte()
    }

    private fun b64(b: ByteArray) = java.util.Base64.getEncoder().encodeToString(b)

    private fun bundle(vararg entries: TarReader.Entry) =
        DshPetSkinImporter.pickEmbeddedAssets(entries.toList())

    @Test
    fun `data_URI 音频按上下文归相位`() {
        val js = TarReader.Entry("config.js", "var clickSnd = 'data:audio/wav;base64,${b64(WAV_BYTES)}';".toByteArray())
        val out = bundle(js)
        assertEquals("click", out.sounds.keys.single())
        assertEquals(".wav", out.sounds["click"]?.first)
    }

    @Test
    fun `拼接形态裸 base64 音频提取（whale 模式）且无词根兜底 done`() {
        val js = TarReader.Entry(
            "config.js",
            "new Audio('data:audio/wav;base64,'+b64); var b64 = \"${b64(WAV_BYTES)}\";".toByteArray(),
        )
        val out = bundle(js)
        // 前缀后面跟的是 `'+b64)` 非法字符，data URI 正则不命中；裸块命中后按魔数归类
        assertEquals("done", out.sounds.keys.single())
        assertTrue(out.sounds["done"]?.second?.contentEquals(WAV_BYTES) == true)
    }

    @Test
    fun `data URI 与裸块不重复提取`() {
        val js = TarReader.Entry("config.js", "var s='data:audio/mpeg;base64,${b64(WAV_BYTES)}';".toByteArray())
        val out = bundle(js)
        assertEquals(1, out.sounds.size)
        assertEquals("done", out.sounds.keys.single())
        // 魔数优先于 mime 标签：字节是真 wav（RIFF....WAVE），mime 却写 mpeg → .wav 落盘
        assertEquals(".wav", out.sounds["done"]?.first)
    }

    @Test
    fun `data URI 图片变伪条目且可被两态挑选`() {
        val js = TarReader.Entry("config.js", "var img = \"data:image/png;base64,${b64(PNG_BYTES)}\";".toByteArray())
        val out = bundle(js)
        assertEquals(1, out.imageEntries.size)
        val pseudo = out.imageEntries.single()
        assert(pseudo.path.startsWith("embedded/")) { pseudo.path }
        assert(pseudo.path.endsWith(".png")) { pseudo.path }
        val pick = DshPetSkinImporter.pickSkinAssets(out.imageEntries)
        assertEquals(pseudo.path, pick?.first?.path)
    }

    @Test
    fun `裸块图片按上下文词根命名供两态挑选`() {
        val js = TarReader.Entry(
            "config.js",
            "var busyImg = \"${b64(PNG_BYTES)}\"; var normalPic = \"${b64(PNG_BYTES)}\";".toByteArray(),
        )
        val out = bundle(js)
        // busyImg 命中 busy 词根 → busy 态；normalPic 命中 normal 词根 → idle 态
        assertEquals(2, out.imageEntries.size)
        val pick = DshPetSkinImporter.pickSkinAssets(out.imageEntries)
        assertEquals("embedded/busy0.png", pick?.second?.path)
        assertEquals("embedded/idle1.png", pick?.first?.path)
    }

    @Test
    fun `垃圾 base64（超长 hex）被魔数检查丢弃`() {
        val js = TarReader.Entry("config.js", "var token = \"${"abcdef0123456789".repeat(32)}\";".toByteArray())
        val out = bundle(js)
        assertTrue(out.imageEntries.isEmpty())
        assertTrue(out.sounds.isEmpty())
    }

    @Test
    fun `音效条数 cap 生效`() {
        val js = TarReader.Entry(
            "config.js",
            listOf("done", "click", "failed").joinToString("") { phase ->
                "var ${phase}Snd = \"${b64(WAV_BYTES)}\";"
            }.toByteArray(),
        )
        val out = DshPetSkinImporter.pickEmbeddedAssets(listOf(js), maxSounds = 2)
        assertEquals(2, out.sounds.size)
    }

    @Test
    fun `文本条目过大跳过`() {
        val big = TarReader.Entry("config.js", ByteArray(200).also { it[0] = 'a'.code.toByte() })
        val out = DshPetSkinImporter.pickEmbeddedAssets(listOf(big), maxTextBytes = 100)
        assertTrue(out.imageEntries.isEmpty())
        assertTrue(out.sounds.isEmpty())
    }

    @Test
    fun `坏 base64 解码失败静默跳过`() {
        val js = TarReader.Entry("config.js", "var s = 'data:audio/wav;base64,!!notb64!!';".toByteArray())
        val out = bundle(js)
        assertTrue(out.sounds.isEmpty())
    }

    // ── 2026-11-23 T4 dsh-pet webm 透明视频 ─────────────────────

    private val WEBM_BYTES = ByteArray(200).also {
        it[0] = 0x1A.toByte(); it[1] = 0x45.toByte()
        it[2] = 0xDF.toByte(); it[3] = 0xA3.toByte()
    }

    @Test
    fun `webm_config_jsonc 池映射五相位`() {
        val cfg = """
            { // 行注释应被剥离
              "animations": { "idle": ["待机呼吸休闲"], "clicks": ["点击回应-开心跃动"] },
              "events": { "workStatus": [
                "工作状态-思考冒泡", "工作状态-忙碌点按", "工作状态-清点归档",
                "工作状态-原地踱步张望", "工作状态-雀跃庆祝", "工作状态-垂头叹气冒汗"
              ] }
            }
        """.trimIndent()
        val entries = listOf(
            TarReader.Entry("assets/config.jsonc", cfg.toByteArray()),
            TarReader.Entry("assets/webm/待机呼吸休闲.webm", WEBM_BYTES),
            TarReader.Entry("assets/webm/点击回应-开心跃动.webm", WEBM_BYTES),
            TarReader.Entry("assets/webm/工作状态-忙碌点按.webm", WEBM_BYTES),
            TarReader.Entry("assets/webm/工作状态-雀跃庆祝.webm", WEBM_BYTES),
            TarReader.Entry("assets/webm/工作状态-垂头叹气冒汗.webm", WEBM_BYTES),
        )
        val out = DshPetSkinImporter.pickWebmAnim(entries)!!
        assertEquals(setOf("idle", "click", "busy", "done", "failed"), out.videos.keys)
        assertEquals("assets/webm/待机呼吸休闲.webm", out.videos["idle"]?.path)
        assertEquals("assets/webm/工作状态-垂头叹气冒汗.webm", out.videos["failed"]?.path)
    }

    @Test
    fun `webm 无 config 时按文件名关键词兜底`() {
        val entries = listOf(
            TarReader.Entry("anim/stand_breath.webm", WEBM_BYTES),
            TarReader.Entry("anim/working.webm", WEBM_BYTES),
            TarReader.Entry("anim/tap_response.webm", WEBM_BYTES),
        )
        val out = DshPetSkinImporter.pickWebmAnim(entries)!!
        assertEquals("anim/stand_breath.webm", out.videos["idle"]?.path)
        assertEquals("anim/working.webm", out.videos["busy"]?.path)
        assertEquals("anim/tap_response.webm", out.videos["click"]?.path)
    }

    @Test
    fun `webm 坏字节被魔数丢弃且无 idle 返回 null`() {
        val entries = listOf(TarReader.Entry("anim/idle.webm", ByteArray(200)))
        assertNull(DshPetSkinImporter.pickWebmAnim(entries))
    }

    // ── 第十五批（2026-11-25）：package.json 的 dsh.capabilities 抄进皮肤 meta ──

    @Test
    fun `caps_标准 dsh 嵌套键命中`() {
        val pkg = TarReader.Entry(
            "package/package.json",
            """{"name":"x","dsh":{"capabilities":["network:egress","fs:read"]}}""".toByteArray(),
        )
        assertEquals(listOf("network:egress", "fs:read"), DshPetSkinImporter.pickCapabilities(listOf(pkg)))
    }

    @Test
    fun `caps_扁平键兼容`() {
        val pkg = TarReader.Entry(
            "pkg-sha123/package.json",
            """{"dsh.capabilities":["subprocess"]}""".toByteArray(),
        )
        assertEquals(listOf("subprocess"), DshPetSkinImporter.pickCapabilities(listOf(pkg)))
    }

    @Test
    fun `caps_无 package_json 返回空表`() {
        assertEquals(emptyList<String>(), DshPetSkinImporter.pickCapabilities(listOf(entry("package/assets/a.png"))))
    }

    @Test
    fun `caps_未声明 dsh 键返回空表`() {
        val pkg = TarReader.Entry("package/package.json", """{"name":"x","version":"1.0"}""".toByteArray())
        assertEquals(emptyList<String>(), DshPetSkinImporter.pickCapabilities(listOf(pkg)))
    }

    @Test
    fun `caps_坏 JSON 返回空表不抛`() {
        val pkg = TarReader.Entry("package/package.json", "not json".toByteArray())
        assertEquals(emptyList<String>(), DshPetSkinImporter.pickCapabilities(listOf(pkg)))
    }

    @Test
    fun `caps_node_modules 与隐藏目录里的 package_json 被排除`() {
        val dep = TarReader.Entry(
            "package/node_modules/lib/package.json",
            """{"dsh":{"capabilities":["subprocess"]}}""".toByteArray(),
        )
        val hidden = TarReader.Entry(
            "package/.git/package.json",
            """{"dsh":{"capabilities":["credentials:read"]}}""".toByteArray(),
        )
        assertEquals(emptyList<String>(), DshPetSkinImporter.pickCapabilities(listOf(dep, hidden)))
    }

    @Test
    fun `caps_非字符串元素与空串被丢弃`() {
        val pkg = TarReader.Entry(
            "package/package.json",
            """{"dsh":{"capabilities":["network:egress", 42, "", {"bad":1}, "fs:write"]}}""".toByteArray(),
        )
        assertEquals(listOf("network:egress", "fs:write"), DshPetSkinImporter.pickCapabilities(listOf(pkg)))
    }

    // ── 阶段 B：宿主端文件提取 ────────────────────────────────

    private fun hostEntries(prefix: String = "package/") = listOf(
        TarReader.Entry("${prefix}lib/standalone.js", "node-code".toByteArray()),
        TarReader.Entry("${prefix}package.json", """{"name":"dsh-pet"}""".toByteArray()),
        TarReader.Entry("${prefix}assets/config.jsonc", """{"main":{"pets":[]}}""".toByteArray()),
    )

    @Test
    fun `host_三件齐全时按相对路径归一化返回`() {
        val got = DshPetSkinImporter.pickHostFiles(hostEntries())
        assertEquals(3, got.size)
        assertEquals("node-code", String(got.getValue("lib/standalone.js")))
        assertTrue(got.containsKey("package.json"))
        assertTrue(got.containsKey("assets/config.jsonc"))
    }

    @Test
    fun `host_git前缀与嵌套包根同样命中`() {
        val got = DshPetSkinImporter.pickHostFiles(hostEntries("repo-abc123/"))
        assertEquals(3, got.size)
    }

    @Test
    fun `host_缺任一文件整体作废_fail_closed`() {
        val partial = hostEntries().dropLast(1) // 没有 config.jsonc
        assertTrue(DshPetSkinImporter.pickHostFiles(partial).isEmpty())
    }

    @Test
    fun `host_node_modules与隐藏目录不算宿主文件`() {
        val bad = listOf(
            TarReader.Entry("package/node_modules/x/lib/standalone.js", "evil".toByteArray()),
            TarReader.Entry("package/.git/package.json", "evil".toByteArray()),
            TarReader.Entry("package/.hidden/assets/config.jsonc", "evil".toByteArray()),
        )
        assertTrue(DshPetSkinImporter.pickHostFiles(bad).isEmpty())
    }

    @Test
    fun `host_多个同名取路径最浅的包根那个`() {
        val got = DshPetSkinImporter.pickHostFiles(
            hostEntries() + TarReader.Entry("package/test/fixtures/lib/standalone.js", "fixture".toByteArray()),
        )
        assertEquals("node-code", String(got.getValue("lib/standalone.js")))
    }

    @Test
    fun `host_webm素材按assets webm目录提取且排除node_modules`() {
        val good = TarReader.Entry("package/assets/webm/待机呼吸休闲.webm", ByteArray(200) { 1 })
        val bad = TarReader.Entry("package/node_modules/x/assets/webm/evil.webm", ByteArray(200) { 2 })
        val other = TarReader.Entry("package/assets/pic/x.webm", ByteArray(200) { 3 })
        val got = DshPetSkinImporter.pickHostWebm(listOf(good, bad, other))
        assertEquals(1, got.size)
        assertTrue(got.containsKey("assets/webm/待机呼吸休闲.webm"))
    }

    @Test
    fun `host_静态素材收集头像字体音效表情并归一化到assets前缀`() {
        val entries = listOf(
            TarReader.Entry("package/assets/logo.png", ByteArray(100) { 1 }),
            TarReader.Entry("package/assets/main-character.png", ByteArray(100) { 2 }),
            TarReader.Entry("package/assets/sound/click-duck.wav", ByteArray(100) { 3 }),
            TarReader.Entry("package/assets/fonts/上首软糖体.ttf", ByteArray(100) { 4 }),
            TarReader.Entry("package/assets/pic/baifan/bowl-full.png", ByteArray(100) { 5 }),
            TarReader.Entry("package/assets/memes/可爱.png", ByteArray(100) { 6 }),
            // 不该入：依赖 / 隐藏目录 / 非白名单 / 非图片
            TarReader.Entry("package/node_modules/x/assets/logo.png", ByteArray(100) { 7 }),
            TarReader.Entry("package/.git/assets/logo.png", ByteArray(100) { 8 }),
            TarReader.Entry("package/assets/webm/idle.webm", ByteArray(200) { 9 }),
            TarReader.Entry("package/assets/sound/readme.txt", "x".toByteArray()),
        )
        val got = DshPetSkinImporter.pickHostAssets(entries)
        assertEquals(
            setOf(
                "assets/logo.png",
                "assets/main-character.png",
                "assets/sound/click-duck.wav",
                "assets/fonts/上首软糖体.ttf",
                "assets/pic/baifan/bowl-full.png",
                "assets/memes/可爱.png",
            ),
            got.keys,
        )
        assertEquals(1, got.getValue("assets/logo.png")[0].toInt())
    }

    @Test
    fun `host_静态素材同路径取包根最浅且跳过超大文件`() {
        val shallow = TarReader.Entry("package/assets/pic/a.png", ByteArray(100) { 1 })
        val nested = TarReader.Entry("package/sub/assets/pic/a.png", ByteArray(100) { 2 })
        val huge = TarReader.Entry("package/assets/fonts/big.ttf", ByteArray(9 * 1024 * 1024) { 3 })
        val got = DshPetSkinImporter.pickHostAssets(listOf(nested, shallow, huge))
        assertEquals(setOf("assets/pic/a.png"), got.keys)
        assertEquals(1, got.getValue("assets/pic/a.png")[0].toInt())
    }

    @Test
    fun `host_必备清单恰为三项`() {
        assertEquals(
            listOf("lib/standalone.js", "package.json", "assets/config.jsonc"),
            DshPetHostRuntime.REQUIRED_FILES,
        )
    }

    @Test
    fun `三处卸载入口都走闭环 uninstall 不再只删皮肤目录`() {
        val root = findSourceSet()
        val files = listOf(
            "java/com/rokidlab/phone/store/PluginCenterPage.kt",
            "java/com/rokidlab/phone/store/ChatSidePanel.kt",
            "java/com/rokidlab/phone/ai/dsh/ThemeStore.kt",
        )
        files.forEach { rel ->
            val src = File(root, rel).readText(Charsets.UTF_8)
            assertTrue("$rel 必须调用 DshPetSkinImporter.uninstall", src.contains("DshPetSkinImporter.uninstall"))
            assertFalse("$rel 不得绕过 uninstall 直接 PetSkinStore.remove", src.contains("PetSkinStore.remove(ctx"))
        }
    }

    private fun findSourceSet(): File {
        val anchor = "java/com/rokidlab/phone/ai/dsh/DshPetSkinImporter.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, anchor).isFile) return dir
            if (File(dir, "phone-app/src/main/$anchor").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $anchor from ${System.getProperty("user.dir") ?: "."}")
    }
}
