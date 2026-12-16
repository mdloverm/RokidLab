package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.platform.ProotShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh 桌宠插件「造型提取器」（2026-11-20）：把 dsh 桌宠插件 npm 包里的**静态形象素材**
 * 提取成 Lab 的 [PetSkin]（插座契约见 LabSlots.kt）。
 *
 * 🚨 边界（与「跑 dsh 插件」划清界限）：
 * - 搬**素材文件**（图片/音频/帧清单）+ 从包内 JS/JSON 文本提取 **base64 内嵌资产**
 *   （T1，2026-11-23：dsh-whale-pet-plugin 实证 40 个 wav 藏在配置 JS 里）——
 *   只做数据解码按魔数分类，绝不执行包内任何 JS/Cordis 代码，形象与动画帧由
 *   Lab 原生复刻（PetStateMachine / InFramePetView / PetSoundPlayer）；
 * - 下载只碰 registry 的 packument + tarball（或 GitHub tarball 直链），字节只进
 *   [TarReader]（素材提取器）→ [PetSkinStore.decodeCheck]（真图校验）→ store 落盘，
 *   绝无代码执行路径；
 * - 包名/版本/来源来自 dsh 索引（第三方），下载源由 [DshPackageSource] 按索引 source
 *   解析（npm 多源 404 降级 + GitHub 直链 + npm 兜底），流式拉取并 cap 字节数
 *   （packument 1MB / tar 解压后 48MB / 单图 2MB），防止异常源把内存吃穿。
 */
internal object DshPetSkinImporter {

    private const val TAG = "DshPetSkinImporter"
    private const val UA = "RokidLab/6.1 (Android; DshPetSkinImporter)"

    // ── 纯逻辑：素材挑选（可单测）──────────────────────────────

    private val IMAGE_EXT = listOf(".png", ".webp", ".gif", ".jpg", ".jpeg")
    private val AUDIO_EXT = listOf(".mp3", ".wav", ".ogg")
    private val VIDEO_EXT = listOf(".webm")
    /** 宿主端气泡/聊天字体（2026-12-16）：dsh-pet 的 `@font-face` 读 `/font/<名>.ttf`，
     *  不入流就永远 404 → 气泡退回系统字体。 */
    private val FONT_EXT = listOf(".ttf", ".otf", ".woff", ".woff2")

    /** 流式拉取的条目过滤器：图片/音频/webm/字体素材 + dsh 官方 pet.json（精灵图）+ in-frame manifest.json
     *  + JS/JSON 文本条目（T1 内嵌 base64 资产的数据源；总 tar 96MB cap 兜底内存） */
    private fun isImageEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        return base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
            !"/$lower".contains("/node_modules/") &&
            (IMAGE_EXT.any { base.endsWith(it) } || AUDIO_EXT.any { base.endsWith(it) } ||
                VIDEO_EXT.any { base.endsWith(it) } || FONT_EXT.any { base.endsWith(it) } ||
                base.endsWith(".js") || base.endsWith(".json") ||
                // 阶段 B：宿主端默认配置源（standalone 的 readAllConfig 必须有它，缺了 500）
                base.endsWith(".jsonc"))
    }
    private val BUSY_WORDS = listOf("busy", "working", "thinking", "talking", "active", "run")
    private val IDLE_WORDS = listOf("idle", "normal", "stand", "default", "wait", "rest", "calm", "static")

    /**
     * 官方 Codex 精灵图协议提取（2026-11-21，复刻 dsh-desktop-pet PetContract）：
     * pet.json（id/displayName/spritesheetPath）+ 精灵图（webp/png，192×208 网格 9 行动画）。
     * 命中即整图落盘（渲染端逐帧播放）；不命中回退旧的静态两态图挑选。
     * 纯函数可单测：manifest JSON 解析失败 / sheet 缺失 / sheet 超大 → null。
     */
    fun pickCodexSpritesheet(
        entries: List<TarReader.Entry>,
        maxBytes: Int = PetSkinStore.MAX_SHEET_BYTES,
    ): Pair<String, TarReader.Entry>? {
        val manifestEntry = entries.firstOrNull {
            it.path.substringAfterLast('/').equals("pet.json", ignoreCase = true) &&
                it.path.split('/').none { seg -> seg.startsWith(".") }
        } ?: return null
        val manifest = runCatching { org.json.JSONObject(manifestEntry.bytes.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        val sheetName = manifest.optString("spritesheetPath").takeIf { it.isNotBlank() }
            ?: return null
        // 官方 assertSpritesheet 等价校验：basename（不给路径穿越机会）+ webp/png + 字节上限
        val sheet = entries.firstOrNull {
            it.path.substringAfterLast('/').equals(sheetName, ignoreCase = false) &&
                it.bytes.size in 65..maxBytes
        } ?: return null
        val displayName = manifest.optString("displayName").ifBlank { manifest.optString("id") }
        return displayName to sheet
    }

    /**
     * 从 tar 条目里挑出 idle/busy 两态素材。确定性规则（同输入同输出，可单测）：
     * 1. 候选 = 图片扩展名 + 大小在 (64, maxBytes] + 路径不含 node_modules + 任意路径段不以 . 开头；
     * 2. busy = 第一个 basename 命中 busy 词的候选（**没有关键词命中就是 null**——
     *    不做"第二张图当 busy"的猜测，宁可退化成单态皮肤）；
     * 3. 无 idle 词命中时兜底取第一个非 busy 候选（单图包：idle=busy 同图也合法）。
     */
    fun pickSkinAssets(
        entries: List<TarReader.Entry>,
        maxBytes: Int = PetSkinStore.MAX_IMAGE_BYTES,
    ): Pair<TarReader.Entry, TarReader.Entry?>? {
        val candidates = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            // 任意路径段以 . 开头（.git/ 隐藏目录）都不参与；node_modules 是依赖不是素材
            base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                IMAGE_EXT.any { base.endsWith(it) } &&
                e.bytes.size in 65..maxBytes
        }
        if (candidates.isEmpty()) return null
        fun basename(e: TarReader.Entry) = e.path.substringAfterLast('/').lowercase()
        val busy = candidates.firstOrNull { e -> BUSY_WORDS.any { basename(e).contains(it) } }
        val idle = candidates.firstOrNull { e -> e !== busy && IDLE_WORDS.any { basename(e).contains(it) } }
            ?: candidates.firstOrNull { it !== busy }
            ?: busy
            ?: candidates.first()
        return idle to busy.takeIf { it !== idle }
    }

    // ── 纯逻辑：音效相位挑选（2026-11-23，对齐 dsh 生态三种音效协议）──────────

    /** 相位词根：done/failed/click（PetSoundPlayer 只消费这三个相位） */
    private val SOUND_DONE_WORDS = listOf("done", "finish", "complete", "success", "ok")
    private val SOUND_FAILED_WORDS = listOf("fail", "error", "oops", "sad")
    private val SOUND_CLICK_WORDS = listOf("click", "tap", "pet", "touch", "press")

    /**
     * 从 tar 条目里挑相位音效。确定性规则（可单测）：
     * 1. 候选 = 音频扩展名 + 大小在 (64, maxBytes] + 排除隐藏/node_modules；
     * 2. 词根分类：failed > done > click（一个文件只归一个相位，每相位取第一个）；
     * 3. 词根全不命中且没有 done 音效 → 第一个候选当 done
     *    （dsh-ikun-pet voice.mp3 模式：playVoiceAtDone + playCooldownMs，完成音是唯一音效）；
     * 4. 总条数 cap maxCount。
     */
    fun pickSounds(
        entries: List<TarReader.Entry>,
        maxBytes: Int = PetSkinStore.MAX_SOUND_BYTES,
        maxCount: Int = PetSkinStore.MAX_SOUND_COUNT,
    ): Map<String, TarReader.Entry> {
        val candidates = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            base.length > 4 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                AUDIO_EXT.any { base.endsWith(it) } &&
                e.bytes.size in 65..maxBytes
        }
        if (candidates.isEmpty()) return emptyMap()
        fun classify(e: TarReader.Entry): String? {
            val base = e.path.substringAfterLast('/').lowercase()
            return when {
                SOUND_FAILED_WORDS.any { base.contains(it) } -> "failed"
                SOUND_DONE_WORDS.any { base.contains(it) } -> "done"
                SOUND_CLICK_WORDS.any { base.contains(it) } -> "click"
                else -> null
            }
        }
        val out = mutableMapOf<String, TarReader.Entry>()
        var firstUnmatched: TarReader.Entry? = null
        for (e in candidates) {
            if (out.size >= maxCount) break
            val phase = classify(e)
            if (phase != null) out.putIfAbsent(phase, e) else if (firstUnmatched == null) firstUnmatched = e
        }
        if (!out.containsKey("done")) firstUnmatched?.let { out["done"] = it }
        return out.toMap()
    }

    // ── 纯逻辑：in-frame 帧序列协议（2026-11-23，复刻 dsh-pet-in-frame manifest.json）──────

    private const val FRAMES_DELAY_DEFAULT = 500

    /** in-frame 提取结果：归一化清单 JSON + 帧图（本地文件名 → tar 条目） */
    class InFrameBundle(val framesJson: ByteArray, val images: Map<String, TarReader.Entry>)

    /**
     * dsh-pet-in-frame 协议提取：manifest.json（state → 单图字符串 或 {imgs:[...], delay}）。
     * 命中判据：manifest 存在且至少一个键 conforming；**帧图必须全部找到**（缺帧 = 残废协议，
     * 宁可放弃回退静态挑选，不给用户一个播一半的皮肤）。帧图总量 cap maxFrames。
     */
    fun pickInFrame(
        entries: List<TarReader.Entry>,
        maxFrameBytes: Int = PetSkinStore.MAX_IMAGE_BYTES,
        maxFrames: Int = PetSkinStore.MAX_FRAMES,
    ): InFrameBundle? {
        val manifest = entries.firstOrNull {
            it.path.substringAfterLast('/').equals("manifest.json", ignoreCase = true) &&
                it.path.split('/').none { seg -> seg.startsWith(".") } &&
                !it.path.contains("node_modules")
        } ?: return null
        val o = runCatching { org.json.JSONObject(manifest.bytes.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        // 收集 conforming 状态（值是字符串或 {imgs,delay}；其他键忽略——manifest 可能混注释性字段）
        val states = mutableListOf<Triple<String, List<String>, Int>>()
        val frameNames = LinkedHashSet<String>()
        for (key in o.keys()) {
            val v = o.opt(key) ?: continue
            val frames: List<String>
            val delay: Int
            when (v) {
                is String -> { frames = listOf(v); delay = FRAMES_DELAY_DEFAULT }
                is org.json.JSONObject -> {
                    val imgs = v.optJSONArray("imgs") ?: continue
                    frames = (0 until imgs.length()).mapNotNull { i -> imgs.optString(i).takeIf { it.isNotBlank() } }
                    if (frames.isEmpty()) continue
                    delay = v.optInt("delay", FRAMES_DELAY_DEFAULT).coerceIn(50, 2000)
                }
                else -> continue
            }
            states += Triple(key, frames, delay)
            frameNames += frames
        }
        if (states.isEmpty() || frameNames.size > maxFrames) return null
        // 帧图按 basename 匹配（manifest 里的名字不带路径）
        val imageByBase = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                IMAGE_EXT.any { base.endsWith(it) } &&
                e.bytes.size in 65..maxFrameBytes
        }.associateBy { it.path.substringAfterLast('/').lowercase() }
        // 本地文件名重排为 frame_<序>_<原名>，避免包内名字带路径/非常规字符
        val images = mutableMapOf<String, TarReader.Entry>()
        val nameToLocal = mutableMapOf<String, String>()
        for (n in frameNames) {
            val img = imageByBase[n.lowercase()] ?: return null // 缺帧 = 不完整协议，放弃
            val local = "frame_${nameToLocal.size}_${n.lowercase()}"
            nameToLocal[n] = local
            images[local] = img
        }
        // 归一化清单：本地文件名 + 状态表（渲染端 InFrameManifest.parse 消费）
        val norm = org.json.JSONObject()
        val st = org.json.JSONObject()
        for ((key, frames, delay) in states) {
            val arr = org.json.JSONArray()
            frames.forEach { arr.put(nameToLocal.getValue(it)) }
            st.put(key, org.json.JSONObject().put("frames", arr).put("delay", delay))
        }
        norm.put("states", st)
        return InFrameBundle(norm.toString().toByteArray(), images)
    }

    // ── 纯逻辑：包内 JS/JSON 内嵌 base64 资产提取（2026-11-23，T1）──────────
    // dsh-whale-pet-plugin 实证形态：`new Audio('data:audio/wav;base64,'+b64)`——
    // 完整 data URI 与「前缀+裸 base64 块拼接」两种都要抓。只提取数据不执行代码：
    // 解码后按魔数分类（isAudioBytes / sniffImageExt），垃圾字节（长 hex token 等）直接丢弃。

    /** 单个文本条目字节数天花板：再大就不是「带内嵌素材的配置 JS」了 */
    const val MAX_TEXT_ENTRY_BYTES = 16 * 1024 * 1024
    /** 内嵌图片伪条目数天花板 */
    const val MAX_EMBEDDED_IMAGES = 16

    private val DATA_URI = Regex("data:(audio|image)/[a-z0-9.+-]{2,10};base64,([A-Za-z0-9+/=\\r\\n]{64,})")
    private val BARE_B64 = Regex("[A-Za-z0-9+/=]{256,}")
    private const val SOUND_CONTEXT_WINDOW = 160

    /** 内嵌资产提取结果：图片伪条目（喂 pickSkinAssets）+ 相位音效（喂 ExtraAssets.sounds） */
    class EmbeddedBundle(
        val imageEntries: List<TarReader.Entry>,
        val sounds: Map<String, Pair<String, ByteArray>>,
    )

    /**
     * 扫描包内 .js/.json 文本条目，提取 base64 内嵌的音频/图片。确定性规则（可单测）：
     * 1. 完整 data URI（`data:audio|image/<mime>;base64,<payload>`）先抓并消费；
     * 2. 裸 base64 块（≥256 字符）后抓——已消费的 data URI 区间置空防重复；
     * 3. 解码后按魔数分类：音频 → 相位（匹配点前 160 字符窗口内的相位词根，
     *    全不命中进 unmatched，结束时兜底当 done，对齐 pickSounds 语义）；
     *    图片 → 伪条目 `embedded/<idle|busy|img>_<n>.<ext>`（同样按上下文词根命名，
     *    喂给 pickSkinAssets 时真实文件在前、伪条目在后，关键词命中真实文件优先）。
     */
    fun pickEmbeddedAssets(
        entries: List<TarReader.Entry>,
        maxTextBytes: Int = MAX_TEXT_ENTRY_BYTES,
        maxImages: Int = MAX_EMBEDDED_IMAGES,
        maxSounds: Int = PetSkinStore.MAX_SOUND_COUNT,
    ): EmbeddedBundle {
        val images = mutableListOf<TarReader.Entry>()
        val sounds = LinkedHashMap<String, Pair<String, ByteArray>>()
        val unmatchedAudio = mutableListOf<Pair<String, ByteArray>>()
        for (e in entries) {
            if (images.size >= maxImages && sounds.size >= maxSounds) break
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            if (!(base.endsWith(".js") || base.endsWith(".json"))) continue
            if (lower.split('/').any { it.startsWith(".") } || "/$lower".contains("/node_modules/")) continue
            if (e.bytes.size !in 1..maxTextBytes) continue
            val text = runCatching { String(e.bytes, Charsets.UTF_8) }.getOrNull() ?: continue
            // 第一遍：完整 data URI
            val spans = mutableListOf<IntRange>()
            for (m in DATA_URI.findAll(text)) {
                if (images.size >= maxImages && sounds.size >= maxSounds) break
                spans += m.range
                handleEmbedded(m.groupValues[2], m.groupValues[1], text, m.range.first, images, sounds, unmatchedAudio, maxImages, maxSounds)
            }
            // 第二遍：裸 base64 块（已消费的 data URI 区间置空，避免同一份数据抓两次）
            val chars = text.toCharArray()
            for (r in spans) for (i in r) if (i < chars.size) chars[i] = ' '
            val blanked = String(chars)
            for (m in BARE_B64.findAll(blanked)) {
                if (images.size >= maxImages && sounds.size >= maxSounds) break
                handleEmbedded(m.value, null, text, m.range.first, images, sounds, unmatchedAudio, maxImages, maxSounds)
            }
        }
        if (!sounds.containsKey("done")) unmatchedAudio.firstOrNull()?.let { sounds["done"] = it }
        return EmbeddedBundle(images, sounds)
    }

    /** 单个 base64 块的处理：解码 → 魔数分类 → 归位（音效相位 / 图片伪条目）。 */
    private fun handleEmbedded(
        b64: String,
        mimeLabel: String?,
        text: String,
        matchStart: Int,
        images: MutableList<TarReader.Entry>,
        sounds: MutableMap<String, Pair<String, ByteArray>>,
        unmatchedAudio: MutableList<Pair<String, ByteArray>>,
        maxImages: Int,
        maxSounds: Int,
    ) {
        val bytes = runCatching { java.util.Base64.getMimeDecoder().decode(b64) }.getOrNull() ?: return
        if (bytes.size < 65) return
        val context = text.substring(maxOf(0, matchStart - SOUND_CONTEXT_WINDOW), matchStart).lowercase()
        if (isAudioBytes(bytes)) {
            val pair = audioExt(bytes, mimeLabel) to bytes
            when (val phase = phaseFromContext(context)) {
                null -> unmatchedAudio += pair
                else -> if (phase !in sounds && sounds.size < maxSounds) sounds[phase] = pair
            }
        } else {
            val ext = sniffImageExt(bytes)
            if (ext == ".bin" || images.size >= maxImages) return
            val keyword = when {
                BUSY_WORDS.any { context.contains(it) } -> "busy"
                IDLE_WORDS.any { context.contains(it) } -> "idle"
                else -> "img"
            }
            images += TarReader.Entry("embedded/$keyword${images.size}$ext", bytes)
        }
    }

    /** 音频落盘扩展名：魔数（RIFF....WAVE / OggS）优先，mime 标签兜底，缺省 .mp3。 */
    private fun audioExt(b: ByteArray, label: String?): String = when {
        b.size > 12 && b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte() &&
            b[10] == 'V'.code.toByte() && b[11] == 'E'.code.toByte() -> ".wav"
        b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() -> ".ogg"
        label == "wav" -> ".wav"
        label == "ogg" -> ".ogg"
        else -> ".mp3"
    }

    /** 匹配点前窗口文本 → 相位（failed > done > click，与 pickSounds 词根同序）。 */
    private fun phaseFromContext(ctx: String): String? = when {
        SOUND_FAILED_WORDS.any { ctx.contains(it) } -> "failed"
        SOUND_DONE_WORDS.any { ctx.contains(it) } -> "done"
        SOUND_CLICK_WORDS.any { ctx.contains(it) } -> "click"
        else -> null
    }

    // ── 纯逻辑：dsh-pet webm 透明视频协议（2026-11-23，T4）──────────
    // dsh 官方 dsh-pet：assets/config.jsonc 的 animations 池（idle/turn/drag/clicks/
    // moves/categories）+ events.workStatus 档位（0=thinking,1=working,2=result,
    // 3=waiting,4=success,5=error）→ assets/webm/<动作名>.webm（VP9 alpha）。
    // Lab 映射到五相位（idle/busy/click/done/failed）；渲染走 Chromium WebView
    // （Chromium 原生支持 VP9 alpha；media3 无可发布的 vp9 软解扩展）。

    class WebmBundle(val videos: Map<String, TarReader.Entry>)

    /** 兜底用：无 config.jsonc 时按 webm 文件名关键词映射相位（中英都收） */
    private val VIDEO_KEYWORDS = mapOf(
        "idle" to listOf("idle", "stand", "breath", "wait", "待机", "呼吸", "漂浮"),
        "busy" to listOf("work", "busy", "think", "工作", "忙碌", "思考", "点按"),
        "click" to listOf("click", "tap", "press", "点击", "回应", "挠痒"),
        "done" to listOf("success", "done", "celebrat", "result", "成功", "庆祝", "雀跃", "归档"),
        "failed" to listOf("error", "fail", "失败", "叹气", "错误"),
    )

    /** JSONC → JSON：去掉块注释（斜杠星号）与行注释（双斜杠）。池值都是动作名，无 URL 场景。 */
    private fun stripJsonComments(s: String): String =
        s.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("(?m)//[^\\n\\r]*"), "")

    fun pickWebmAnim(
        entries: List<TarReader.Entry>,
        maxPerFile: Int = PetSkinStore.MAX_VIDEO_BYTES,
        maxCount: Int = PetSkinStore.MAX_VIDEO_COUNT,
    ): WebmBundle? {
        val videos = LinkedHashMap<String, TarReader.Entry>()
        fun webmFiles() = entries.filter {
            it.path.lowercase().endsWith(".webm") &&
                it.bytes.size in 65..maxPerFile && isWebmBytes(it.bytes)
        }
        // 主路径：config.jsonc（官方协议，池里取首个动作）
        val config = entries.firstOrNull { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            (base == "config.jsonc" || base == "config.json") &&
                lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") && e.bytes.size in 1..MAX_TEXT_ENTRY_BYTES
        }
        if (config != null) {
            val o = runCatching { stripJsonComments(String(config.bytes, Charsets.UTF_8)) }
                .getOrNull()?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
            if (o != null) {
                val anims = o.optJSONObject("animations")
                val work = o.optJSONObject("events")?.optJSONArray("workStatus")
                fun firstOf(arr: org.json.JSONArray?): String? {
                    if (arr == null) return null
                    for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { return it }
                    return null
                }
                val wants = listOfNotNull(
                    firstOf(anims?.optJSONArray("idle"))?.let { "idle" to it },
                    firstOf(anims?.optJSONArray("clicks"))?.let { "click" to it },
                    work?.optString(1)?.takeIf { it.isNotBlank() }?.let { "busy" to it },
                    work?.optString(4)?.takeIf { it.isNotBlank() }?.let { "done" to it },
                    work?.optString(5)?.takeIf { it.isNotBlank() }?.let { "failed" to it },
                )
                val webm = webmFiles()
                for ((phase, name) in wants) {
                    if (videos.size >= maxCount) break
                    webm.firstOrNull { it.path.lowercase().substringAfterLast('/') == "${name.lowercase()}.webm" }
                        ?.let { videos[phase] = it }
                }
            }
        }
        // 兜底：无 config（或 config 里没抽全）时按文件名关键词映射，相位互不重复用图
        val fallback = webmFiles().filter { e -> videos.values.none { it.path == e.path } }
        for ((phase, words) in VIDEO_KEYWORDS) {
            if (videos.size >= maxCount) break
            if (videos.containsKey(phase)) continue
            fallback.firstOrNull { e ->
                val base = e.path.lowercase().substringAfterLast('/')
                words.any { base.contains(it) }
            }?.let { videos[phase] = it }
        }
        // idle 是底座：没有 idle 视频就不能当视频皮肤（回退静态挑选）
        return if ("idle" in videos) WebmBundle(videos) else null
    }

    // ── T2：包内 client.js（dsh 插件 web 客户端）──────────────

    /** 1×1 透明 PNG（JS-only 桌宠包的原生占位：真形象由 WebView 插件自绘） */
    private val PLACEHOLDER_PNG = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
    )

    // ── 第十五批（2026-11-25）：包内 package.json 的 dsh.capabilities 抄进皮肤 meta ──

    /**
     * 提取包内 package.json 的 `dsh.capabilities`（与 [DshSidePanelImporter.extract] 同款
     * 前缀无关定位：npm tar 顶层是 `package/`，git tar 是 `<repo>-<sha>/`，排除
     * node_modules 与隐藏目录）。无 package.json / 坏 JSON / 未声明 dsh 键 → **空表**
     * （与 [DshCapabilities] fail-closed 同源：未声明 = 零授权）。纯函数可测。
     */
    fun pickCapabilities(entries: List<TarReader.Entry>): List<String> {
        val pkgJson = entries.firstOrNull { e ->
            val lower = e.path.lowercase()
            lower.substringAfterLast('/') == "package.json" &&
                !"/$lower".contains("/node_modules/") &&
                lower.split('/').none { it.startsWith(".") }
        } ?: return emptyList()
        val text = runCatching { String(pkgJson.bytes, Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return DshCapabilities.parseFromPackageJson(text)
    }

    /** 包图标字节上限（DSH 官方 icon 规范：≤256 KiB） */
    private const val MAX_ICON_BYTES = 256 * 1024

    /**
     * 包图标（2026-11-26）：DSH 插件管理页展示的图标由 package.json 的 `icon` 字段声明
     * （相对包根的图片路径，只认 png/jpg/jpeg/webp，≤256 KiB）。webm 视频皮肤与 JS-only
     * 皮肤的 idle 图都是 1×1 占位，侧边栏缩略图因此只能显示默认图标——这里把真图标捞出来
     * 当作皮肤 idle 图承载（缩略图 / 原生静态兜底都直接可用）。
     *
     * 定位规则（前缀无关：npm tar 是 `package/`，git tar 是 `<repo>-<sha>/`）：
     * 1. 根 package.json（最浅、非 node_modules）的 `icon` 字段 → 同后缀条目；
     * 2. 字段缺失/路径不存在 → 回退 basename 为 logo.png / icon.png 的条目（取最浅）。
     * 纯函数可测；无可用图标返回 null（调用方回退 1×1 占位）。
     */
    fun pickIconImage(entries: List<TarReader.Entry>): ByteArray? {
        fun usable(e: TarReader.Entry): Boolean =
            e.bytes.size in 65..MAX_ICON_BYTES &&
                sniffImageExt(e.bytes) in setOf(".png", ".webp", ".jpg", ".jpeg")
        fun shallowest(list: Sequence<TarReader.Entry>): TarReader.Entry? =
            list.minByOrNull { it.path.count { c -> c == '/' } }
        val pkg = shallowest(
            entries.asSequence().filter { e ->
                val lower = e.path.lowercase()
                lower.substringAfterLast('/') == "package.json" &&
                    !"/$lower".contains("/node_modules/") &&
                    lower.split('/').none { it.startsWith(".") }
            },
        )
        val declared = pkg?.let { p ->
            runCatching {
                org.json.JSONObject(String(p.bytes, Charsets.UTF_8)).optString("icon")
            }.getOrNull()
        }?.trim()?.removePrefix("./")?.takeIf { it.isNotBlank() }
        if (declared != null) {
            shallowest(
                entries.asSequence().filter { e ->
                    e.path.lowercase().endsWith("/" + declared.lowercase()) && usable(e)
                },
            )?.let { return it.bytes }
        }
        return shallowest(
            entries.asSequence().filter { e ->
                val base = e.path.substringAfterLast('/').lowercase()
                (base == "logo.png" || base == "icon.png") && usable(e)
            },
        )?.bytes
    }

    /**
     * 阶段 B：从 tarball 条目里挑宿主端必备文件（按 tarball 内的相对路径归一化）。
     *
     * 判据（防误取）：排除 node_modules / 隐藏目录；只认 [DshPetHostRuntime.REQUIRED_FILES]
     * 列出的三个精确路径后缀（lib/standalone.js、package.json、assets/config.jsonc）——
     * 前缀无关（npm 是 package/、git 是 <repo>-<sha>/），取路径最浅的那个（包根语义）。
     * 纯函数可测。
     */
    fun pickHostFiles(entries: List<TarReader.Entry>): Map<String, ByteArray> {
        val found = LinkedHashMap<String, ByteArray>()
        for (rel in DshPetHostRuntime.REQUIRED_FILES) {
            val hit = entries.asSequence()
                .filter { e ->
                    val lower = e.path.lowercase()
                    !"/$lower".contains("/node_modules/") &&
                        lower.split('/').none { it.startsWith(".") } &&
                        lower.endsWith("/$rel")
                }
                .minByOrNull { it.path.count { c -> c == '/' } }
                ?: continue
            found[rel] = hit.bytes
        }
        // 三个必备文件缺一即整体作废——半套文件比没有更误导（会启动失败但看起来"装过了"）
        return if (found.size == DshPetHostRuntime.REQUIRED_FILES.size) found else emptyMap()
    }

    /** 阶段 B：宿主端动画素材（config 里的中文动画名 ↔ assets/webm/<名>.webm）。
     *  cap 总量 60MB / 180 个：真包 106 个 ~53MB，留一点余量；超限整体放弃素材
     *  （客户端仍能出图/播静态，只是动画 404——如实降级，不让共享盘被撑爆）。
     *  key 用 `assets/webm/<basename>`（与 standalone 的 PACKAGE_ROOT 相对路径一致）。 */
    internal fun pickHostWebm(entries: List<TarReader.Entry>): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        for (e in entries) {
            val lower = e.path.lowercase()
            val base = e.path.substringAfterLast('/')
            if (!lower.endsWith("/assets/webm/$base".lowercase()) || !base.endsWith(".webm", ignoreCase = true)) continue
            if ("/$lower".contains("/node_modules/")) continue
            if (e.bytes.size !in 65..PetSkinStore.MAX_VIDEO_BYTES) continue
            if (out.size >= 180 || total + e.bytes.size > 60L * 1024 * 1024) return emptyMap()
            out["assets/webm/$base"] = e.bytes
            total += e.bytes.size
        }
        return out
    }

    /** 宿主端静态素材单文件上限（logo/字体/主立绘/表情图都远小于此）。 */
    private const val MAX_HOST_ASSET_FILE = 8 * 1024 * 1024
    /** 宿主端静态素材总量上限：dsh-pet 全套 logo+pic+sound+fonts+memes+main-character ≈ 10.4MB。 */
    private const val MAX_HOST_ASSET_TOTAL = 16 * 1024 * 1024

    /**
     * 阶段 B 补全（2026-12-16）：宿主端 `assets/` 下的静态资源（头像 logo、主立绘、
     * 表情图 pic、点击/提示音效 sound、气泡字体 fonts、表情包 memes）。
     *
     * 背景：宿主端的 `/logo`、`/pic`、`/sound`、`/font` 路由直接读 `assets/` 里的文件；
     * 旧导入只写三件套 + webm，宿主端 assets 只有 config.jsonc 和 webm → `/logo` 404
     * （配置页头像看不到）、`/sound/click-duck.wav` 404（点击没声）、字体/表情图也全缺。
     *
     * 规则：只收包根 `assets/` 下的白名单路径（排除 node_modules/隐藏目录），按优先级排序
     * （logo → 主立绘 → 音效 → 字体 → 表情图 → 表情包）逐项累加；单文件 >8MB 跳过，
     * 总量超 16MB 跳过后续项（核心项靠优先级保先）。纯函数可测。
     */
    internal fun pickHostAssets(entries: List<TarReader.Entry>): Map<String, ByteArray> {
        data class Pick(val rel: String, val priority: Int, val entry: TarReader.Entry, val depth: Int)
        val picks = ArrayList<Pick>()
        for (e in entries) {
            val segs = e.path.split('/')
            if (segs.any { it.startsWith(".") }) continue
            if ("/${e.path.lowercase()}".contains("/node_modules/")) continue
            // 包内最浅的一段 `assets/` 视为包根素材目录（npm: package/assets/…，git: repo-sha/assets/…）
            val ai = segs.indexOfFirst { it.equals("assets", ignoreCase = true) }
            if (ai < 0 || ai == segs.lastIndex) continue
            val rel = segs.subList(ai, segs.size).joinToString("/")
            val relLower = rel.lowercase()
            val base = relLower.substringAfterLast('/')
            if (base.isEmpty() || base.startsWith(".")) continue
            val priority = when {
                relLower == "assets/logo.png" -> 0
                relLower == "assets/main-character.png" -> 1
                relLower.startsWith("assets/sound/") && AUDIO_EXT.any { base.endsWith(it) } -> 2
                relLower.startsWith("assets/fonts/") && FONT_EXT.any { base.endsWith(it) } -> 3
                relLower.startsWith("assets/pic/") && IMAGE_EXT.any { base.endsWith(it) } -> 4
                relLower.startsWith("assets/memes/") && IMAGE_EXT.any { base.endsWith(it) } -> 5
                else -> continue
            }
            if (e.bytes.size !in 1..MAX_HOST_ASSET_FILE) continue
            picks.add(Pick(rel, priority, e, ai))
        }
        // 同一相对路径在包内可能出现多次（包根 + 子目录副本）：按优先级/深度取最浅那个
        val chosen = LinkedHashMap<String, Pick>()
        for (p in picks.sortedWith(compareBy({ it.priority }, { it.depth }, { it.entry.path.length }))) {
            val key = p.rel.lowercase()
            val prev = chosen[key]
            if (prev == null || p.depth < prev.depth) chosen[key] = p
        }
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        for (p in chosen.values.sortedWith(compareBy({ it.priority }, { it.entry.path }))) {
            val bytes = p.entry.bytes
            if (total + bytes.size > MAX_HOST_ASSET_TOTAL) continue
            out[p.rel] = bytes
            total += bytes.size
        }
        return out
    }

    /**
     * 阶段 B：把宿主端文件写进 /mnt/lab/dsh-host/<skinId>/（proot 可访问）+ 两个 Electron stub 包。
     *
     * stub 的必要性（源码确定）：standalone.js 顶层 `import { downloadArtifact } from "@electron/get"`
     * 与 `import extract from "@electron-internal/extract-zip"`，但这两个只在「桌面 Electron 下载」
     * 路径调用；proot 无 DISPLAY 走不到 ⇒ 用最小 stub 满足 ESM import，免去 npm install 3 分钟。
     * 若真走到桌面路径，stub 抛错即失败——fail-closed，不伪冒。
     */
    fun installHostFiles(
        ctx: Context, skinId: String,
        files: Map<String, ByteArray>, webm: Map<String, ByteArray> = emptyMap(),
        hostAssets: Map<String, ByteArray> = emptyMap(),
    ): Boolean = runCatching {
        if (files.size != DshPetHostRuntime.REQUIRED_FILES.size) return false
        val root = File(ProotShell.shareStatus(ctx).hostPath, "dsh-host/$skinId")
        for ((rel, bytes) in (files + hostAssets + webm)) {
            val target = File(root, rel)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        // Electron stub：最小 package.json + index.js，只导出签名，调用即抛（桌面路径本不该走到）
        fun stub(pkg: String, exportLine: String) {
            val dir = File(root, "node_modules/$pkg")
            dir.mkdirs()
            File(dir, "package.json").writeText(
                "{\"name\":\"$pkg\",\"version\":\"0.0.0-lab-stub\",\"type\":\"module\",\"main\":\"index.js\"}",
                Charsets.UTF_8,
            )
            File(dir, "index.js").writeText(
                "// RokidLab stub：桌面 Electron 路径在 proot 无 DISPLAY 环境下不可达。\n$exportLine\n",
                Charsets.UTF_8,
            )
        }
        stub("@electron/get", "export function downloadArtifact() { throw new Error('lab-stub: desktop electron unavailable'); }")
        stub("@electron-internal/extract-zip", "export default function extract() { throw new Error('lab-stub: desktop electron unavailable'); }")
        // 私有副本（2026-12-13，用户反馈「动态桌宠以前可以、现在不显示」的根治）：
        // 宿主端写在**公共 Download** 里（ProotShell.shareStatus 的 hostPath），
        // 用户清理下载目录 / 迁移存储就整个消失；而唯一写入点只有导入流程 ⇒
        // 删了之后永不重建，再叠上 12-09 的 canLoad 门禁（有皮肤必须端口就绪）
        // 就变成"静默死亡"：桌宠永久回落原生，没有任何提示。
        // 私有目录（filesDir，清理器与用户都不会碰）留一份不含 webm 的小副本，
        // 由 DshPetHostRuntime 在缺失时补回。webm 不缓存：几十 MB，缺了只影响
        // pet_action 动画，不影响宠物本体（本体走 pic/thumb 路由）。
        cacheHostFiles(ctx, skinId, root)
        true
    }.getOrElse { t ->
        Log.w(TAG, "installHostFiles failed: $skinId → ${t.message}")
        false
    }

    /**
     * 卸载桌宠造型的闭环清理（2026-12-14）：皮肤目录 + 宿主 Node 进程 + 共享盘宿主端 +
     * 私有留底副本，四者同生同灭。此前只删皮肤目录 ⇒ 不在聊天页卸载时 Node 成孤儿、
     * 磁盘泄漏，重新导入同 id 还会复用旧宿主端文件。
     */
    fun uninstall(ctx: Context, skinId: String): Boolean = runCatching {
        DshPetHostRuntime.stop(ctx, skinId)
        val shared = File(ProotShell.shareStatus(ctx).hostPath, "dsh-host/$skinId")
        val cache = File(File(ctx.filesDir, DshPetHostRuntime.CACHE_DIR), skinId)
        for (dir in listOf(shared, cache)) {
            if (dir.exists() && !dir.deleteRecursively()) {
                Log.w(TAG, "uninstall: 清理失败 $dir")
            }
        }
        PetSkinStore.remove(ctx, skinId)
        true
    }.getOrElse { t ->
        Log.w(TAG, "uninstall failed: $skinId → ${t.message}")
        false
    }

    /** 把宿主端小文件（三件套 + Electron stub，不含 assets/webm）复制到私有目录留底。 */
    private fun cacheHostFiles(ctx: Context, skinId: String, root: File) {
        runCatching {
            val cache = File(File(ctx.filesDir, DshPetHostRuntime.CACHE_DIR), skinId)
            cache.deleteRecursively()
            var n = 0
            root.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(root).invariantSeparatorsPath
                if (rel.startsWith("assets/webm/")) return@forEach
                val t = File(cache, rel)
                t.parentFile?.mkdirs()
                f.copyTo(t, overwrite = true)
                n++
            }
            Log.i(TAG, "宿主端私有副本已留底：$skinId（$n 个文件，可自愈共享盘被清理）")
        }.onFailure { Log.w(TAG, "cacheHostFiles failed: $skinId → ${it.message}") }
    }

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 从 npm/git 提取桌宠造型并落盘 + 设为激活。
     * [pkgName] 形如 `@scope/pkg` 或 `pkg`；[version] 为空则取 latest；
     * [source] 是索引里推荐版本的安装来源（npm 自定义 registry / git commit），
     * null 时退回镜像+官方源的老行为。
     */
    suspend fun importFromNpm(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        displayName: String,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): PetSkinStore.ImportResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "import start: $pkgName@$version source=$source")
        runCatching {
            val fetched = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isImageEntry, onEvent)
            // T1：包内 JS/JSON 内嵌 base64 资产（音频/图片）——只提取数据不执行代码；
            // 伪条目排真实文件之后，两态挑选与协议命中都以真实文件优先
            val embedded = pickEmbeddedAssets(fetched)
            val entries = fetched + embedded.imageEntries
            val skinId = "dsh-pet-" + "$pkgName@$version".hashCode().toUInt().toString(16).take(10)
            // 音效（三种 dsh 协议共用）：phase → (ext, bytes)，文件音效优先，内嵌音效补位
            val sounds = pickSounds(entries).mapValues { (_, e) ->
                val ext = "." + e.path.substringAfterLast('/').substringAfterLast('.', "bin").lowercase()
                ext to e.bytes
            }.let { fileSounds ->
                LinkedHashMap(fileSounds).apply { embedded.sounds.forEach { (phase, pair) -> putIfAbsent(phase, pair) } }
            }
            // T2：包内 client.js（dsh 插件 web 客户端）原样落盘 → DshPetOverlay WebView
            // 宿主真实运行（插件自绘桌宠 + 自带交互，Lab 零改动承载）。多个 client.js 取
            // 路径最浅（npm 包入口语义，与侧栏导入器同款）；超 12MB 不落盘。
            val clientJs = DshSidePanelImporter.findClientEntries(entries)
                .minByOrNull { it.path.count { c -> c == '/' } }
                ?.bytes?.takeIf { it.size in 1..PetSkinStore.MAX_JS_BYTES }
            // 第十五批：能力声明只对会跑代码的皮肤有意义（clientJs 非空才有运行面）；
            // 无 JS 皮肤恒空表，与「纯素材皮肤不参与工具授权」的边界一致
            val capabilities = if (clientJs != null) pickCapabilities(entries) else emptyList()
            // 阶段 B：宿主端文件（standalone.js + package.json + config.jsonc）；
            // 只有带 client.js 的插件才有宿主端意义，纯素材皮肤不落。
            val hostFiles = if (clientJs != null) pickHostFiles(entries) else emptyMap()
            val hostWebm = if (hostFiles.isNotEmpty()) pickHostWebm(entries) else emptyMap()
            // 宿主端静态素材（头像/字体/音效/表情图）：宿主路由直接读文件，缺了就是 404
            val hostAssets = if (hostFiles.isNotEmpty()) pickHostAssets(entries) else emptyMap()
            // 包图标（2026-11-26）：webm / JS-only 皮肤的 idle 是 1×1 占位，侧边栏缩略图
            // 只能显示默认图标。用包内 icon（DSH 插件管理页同源）承载 idle，缩略图即真图标。
            val iconBytes = pickIconImage(entries)
            fun afterInstall(result: PetSkinStore.ImportResult): PetSkinStore.ImportResult {
                if (result is PetSkinStore.ImportResult.Ok) {
                    if (hostFiles.isNotEmpty()) {
                        installHostFiles(ctx, result.skin.id, hostFiles, hostWebm, hostAssets)
                    }
                    // 2026-12-15 修复：更新时清理同 packageName 的旧皮肤（保存成功后）
                    val sourcePrefix = "$pkgName@"
                    val oldOnes = PetSkinStore.listAllImported(ctx)
                        .filter { !it.hidden && it.source.startsWith(sourcePrefix) && it.id != skinId }
                    if (oldOnes.isNotEmpty()) {
                        Log.i(TAG, "cleaning ${oldOnes.size} old skin(s) of $pkgName")
                        oldOnes.forEach { PetSkinStore.remove(ctx, it.id) }
                    }
                    PetSkinStore.setActive(ctx, result.skin.id)
                }
                return result
            }
            // 优先 1：dsh 官方 Codex 精灵图协议（pet.json + spritesheet）→ 完整逐帧动画
            val codex = pickCodexSpritesheet(entries)
            if (codex != null) {
                val (manifestName, sheet) = codex
                val meta = PetSkin(
                    id = skinId,
                    name = displayName.ifBlank { manifestName.ifBlank { pkgName } },
                    source = "$pkgName@$version",
                    idlePath = "",
                    busyPath = null,
                    importedAt = System.currentTimeMillis(),
                )
                val result = PetSkinStore.saveImported(
                    ctx, meta, null, null, sheet.bytes,
                    ExtraAssets(sounds = sounds, clientJs = clientJs, capabilities = capabilities),
                )
                return@runCatching afterInstall(result)
            }
            // 优先 2：in-frame 帧序列协议（manifest.json 状态→帧序列）→ 多状态逐帧动画
            val inframe = pickInFrame(entries)
            if (inframe != null) {
                // idle 传首帧：静态兜底渲染也成立；帧序列走 extra
                val firstFrame = inframe.images.values.first()
                val meta = PetSkin(
                    id = skinId,
                    name = displayName.ifBlank { pkgName },
                    source = "$pkgName@$version",
                    idlePath = "",
                    busyPath = null,
                    importedAt = System.currentTimeMillis(),
                )
                val result = PetSkinStore.saveImported(
                    ctx, meta, firstFrame.bytes, null, null,
                    ExtraAssets(
                        sounds = sounds,
                        framesJson = inframe.framesJson,
                        frameImages = inframe.images.mapValues { (_, e) -> e.bytes },
                        clientJs = clientJs,
                        capabilities = capabilities,
                    ),
                )
                return@runCatching afterInstall(result)
            }
            // 优先 3：dsh-pet webm 透明视频协议（config.jsonc 池 + VP9 alpha webm）→
            // Chromium WebView 播放。idle 用包图标承载（真形象是透明视频；图标给侧边栏缩略图）。
            val webm = pickWebmAnim(entries)
            if (webm != null) {
                val meta = PetSkin(
                    id = skinId,
                    name = displayName.ifBlank { pkgName },
                    source = "$pkgName@$version",
                    idlePath = "",
                    busyPath = null,
                    importedAt = System.currentTimeMillis(),
                )
                val result = PetSkinStore.saveImported(
                    ctx, meta, iconBytes ?: PLACEHOLDER_PNG, null, null,
                    ExtraAssets(
                        sounds = sounds,
                        videos = webm.videos.mapValues { (_, e) -> ".webm" to e.bytes },
                        clientJs = clientJs,
                        capabilities = capabilities,
                    ),
                )
                return@runCatching afterInstall(result)
            }
            // 回退：静态两态图挑选（旧协议）；JS-only 包（无任何图片素材但带 client.js）
            // 用包图标承载 JS 皮肤（真形象由 WebView 插件自绘，图标给侧边栏缩略图）
            val picked = pickSkinAssets(entries)
            val idleBytes: ByteArray
            val busyBytes: ByteArray?
            if (picked != null) {
                idleBytes = picked.first.bytes
                busyBytes = picked.second?.bytes
            } else if (clientJs != null) {
                idleBytes = iconBytes ?: PLACEHOLDER_PNG
                busyBytes = null
            } else {
                return@runCatching PetSkinStore.ImportResult.Fail("no usable image in package")
            }
            val meta = PetSkin(
                id = skinId,
                name = displayName.ifBlank { pkgName },
                source = "$pkgName@$version",
                idlePath = "",
                busyPath = null,
                importedAt = System.currentTimeMillis(),
            )
            val result = PetSkinStore.saveImported(
                ctx, meta, idleBytes, busyBytes, null,
                ExtraAssets(sounds = sounds, clientJs = clientJs, capabilities = capabilities),
            )
            // afterInstall 内含「装完即换装」+ 宿主端文件落盘
            afterInstall(result)
        }.getOrElse { t ->
            Log.w(TAG, "import failed: $pkgName@$version → ${t.message}")
            PetSkinStore.ImportResult.Fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 显式 UA（图床 403 教训：任何 HTTP 请求都不许用默认 UA 裸奔）。 */
    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000 // 流式读大包（解压后最高 48MB），读超时放宽
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }

    /** 已校验状态码的响应流；close 时同步 disconnect。状态码异常先断开再抛。 */
    private fun stream(url: String): InputStream {
        val conn = open(url)
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw DshPackageSource.HttpStatusException(code, url)
        }
        return object : FilterInputStream(conn.inputStream) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    conn.disconnect()
                }
            }
        }
    }
}
