package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File

/**
 * Lab 的「插件插座」契约（2026-11-20，对齐 dsh `ctx.slots` 的心智，但不引 Cordis）。
 *
 * 背景：Lab ≈ 改版 dsh（用户原话）。dsh 里桌宠/侧边栏面板是插件经 `ctx.slots` / forgePanel
 * 挂进去的；Lab 的桌宠（ChatPet）与快捷面板（ChatSidePanel）就是这两个插座的**原生等价物**。
 * 本文件定义插座上"插什么"的数据契约：
 *
 * - [PetSkin]：桌宠皮肤（形象素材对：idle/busy 两态）。来源两条——
 *   ①dsh 桌宠插件包的素材提取（DshPetSkinImporter，持久化进 store）；
 *   ②进程内原生 provider 经 `PluginServiceKeys.PET_SKIN` 只读登记（不落盘，重启即失）。
 * - [SidePanelSection]：快捷面板自定义区块（READ_ONLY 元信息，只展示、不参与任何判定）。
 *
 * 🚨 安全边界：皮肤/区块都是**纯展示数据**——不执行任何代码、不参与工具判定、
 * 不进提示词。素材文件必须位于 App filesDir 内（[PetSkinStore] 落盘时已保证；
 * 进程内登记的经 key.sanitize 钳制路径，见 PluginServiceKeys.PET_SKIN）。
 */

/** 桌宠皮肤：两态形象素材。文件路径一律是 App filesDir 内的绝对路径。 */
data class PetSkin(
    /** 稳定 id：导入来源包名+版本的哈希；进程内登记的用 provider 给的 id */
    val id: String,
    /** 展示名 */
    val name: String,
    /** 来源描述（npm pkg@version / provider id），纯展示 */
    val source: String,
    /** idle 态图片文件（绝对路径，filesDir 内）；精灵图皮肤时同 sheet 路径（占位满足校验） */
    val idlePath: String,
    /** busy 态图片文件（可空：没有就 idle/busy 同图） */
    val busyPath: String?,
    val importedAt: Long,
    /**
     * dsh 官方 Codex 精灵图集（192×208 网格，9 行动画帧，行序见 ChatSidePanel.CodexPetAnim）。
     * 非空 = 精灵图皮肤（逐帧动画渲染）；null = 旧静态两态皮肤。
     * 2026-11-21 引入：完全复刻 dsh-desktop-pet 官方素材协议。
     */
    val spriteSheetPath: String? = null,
    /**
     * 相位音效（2026-11-23，phase → 音频文件绝对路径）：done（一轮回答收尾）/ failed（失败）/
     * click（点击）。渲染端 SoundPool 播放 + 2.5s 冷却（官方 dsh-ikun-pet playCooldownMs 同款）。
     * 空 map = 静默皮肤。
     */
    val sounds: Map<String, String> = emptyMap(),
    /**
     * in-frame 帧序列清单（frames.json 绝对路径；state → {frames:[文件名], delay}）。
     * 2026-11-23 引入：dsh-pet-in-frame 协议（manifest.json 状态→帧序列映射）的 Kotlin 复刻。
     * 非空 = 帧序列皮肤（ChatPet InFramePetView 渲染）；null = 其他协议。
     */
    val framesPath: String? = null,
    /**
     * dsh 桌宠插件 web 客户端落盘路径（client.js，filesDir 内绝对路径；null = 无 JS 皮肤）。
     * 2026-11-23 T2 引入：包内有 client.js（`window.__ModuleLoader__.load({id, factory})`
     * 自包含 bundle）时原样落盘，DshPetOverlay 全屏透明 WebView 宿主**真实运行**——
     * 插件自绘 position:fixed 宠物 + 自带点击/拖拽/AI 反应，Lab 零改动承载。
     * 覆盖层取数顺序：激活皮肤的 jsPath 优先于侧栏可运行插件（DshPetOverlay）。
     */
    val jsPath: String? = null,
    /**
     * dsh-pet webm 透明视频池（2026-11-23 T4）：phase → webm 绝对路径，
     * phase ∈ VIDEO_PHASES（idle/busy/click/done/failed）。dsh 官方 dsh-pet 包
     * 106 个 VP9 alpha webm（config.jsonc animations.idle/clicks +
     * events.workStatus 档位）。渲染走 Chromium WebView（VP9 alpha 原生支持，
     * media3 无 vp9 扩展可发布）。
     */
    val videos: Map<String, String> = emptyMap(),
    /**
     * 插件声明的 `dsh.capabilities`（第十五批，2026-11-25）：**仅 JS 皮肤（[jsPath] 非空）有意义**——
     * 安装时从包内 package.json 抄进 meta（[DshPetSkinImporter.pickCapabilities]），
     * 覆盖层据此给运行中的皮肤 client 授权（与 [SidePanelSection.capabilities] 同一条
     * fail-closed 链路：空表 = 未声明 = 零授权）。无 JS 皮肤恒空表（纯素材皮肤不跑代码）。
     */
    val capabilities: List<String> = emptyList(),
    /** 主题包附带立绘（2026-11-24 用户拍板「一整套只显示一个主题条目」）：不进任何列表，只随主题激活/删除 */
    val hidden: Boolean = false,
)

/**
 * 快捷面板自定义区块：标题 + 若干行文本（纯展示）。
 *
 * 来源两条——①dsh 侧栏插件的**静态信息卡**（DshSidePanelImporter 提取 manifest/README/
 * 插槽指纹，SidePanelSectionStore 持久化；实时交互面板需 dsh web 宿主，Lab 侧只承载
 * 身份与说明——与桌宠"形象可搬、动画原生"是同一条诚实边界）；
 * ②进程内原生 provider 经 `PluginServiceKeys.SIDE_PANEL_SECTION` 只读登记（不落盘）。
 */
data class SidePanelSection(
    /** 稳定 id（去重用） */
    val id: String,
    val title: String,
    /** 每行一条；行内不解析任何格式 */
    val lines: List<String>,
    /** 来源（pkg@ver）；进程内原生登记的为 null */
    val source: String? = null,
    /** 主页/仓库链接（纯展示，不做任何点击导航） */
    val homepage: String? = null,
    /** 落盘时间；0 = 进程内登记 */
    val installedAt: Long = 0,
    /**
     * 插件 web 客户端脚本落盘路径（`client.js`，filesDir 内绝对路径；null = 没存或不可运行）。
     *
     * 2026-11-21 升级：dsh 侧栏插件的 client 是 `window.__ModuleLoader__.load({id, factory})`
     * 形态的自包含 bundle（CSS/图标全部内联，宿主服务经 require 注入）。把它原样落盘，
     * 侧栏里用 WebView 宿主（DshPluginPanel）加载即可**真实运行**插件面板——
     * 宿主提供 react/jsx-runtime/槽位/设置/语言服务，插件代码零改动。
     */
    val clientPath: String? = null,
    /**
     * 插件声明的 `dsh.capabilities`（阶段 D，2026-11-24）：安装时从 package.json 抄进 meta，
     * WebView 创建时据此决定沙箱策略（只有声明了 `network:egress` 才放开出站请求）。
     *
     * ⚠️ 这是**沙箱加固的输入**，不是权限授予本身——空表 = 插件没声明，
     * 策略按最保守处理（不放行出站），与 [DshCapabilities] 的 fail-closed 同源。
     */
    val capabilities: List<String> = emptyList(),
)

/**
 * 快捷面板区块持久化 store。
 *
 * 目录结构：`files/dsh_side_sections/<sectionId>/section.json`。
 * 与 PetSkinStore 同款纪律：id 由导入器生成（`dsh-side-` + 哈希），读取时钳制
 * （id 不含路径分隔符、section.json 必须真在自己目录内），坏 meta 跳过不抛。
 */
object SidePanelSectionStore {

    private const val DIR = "dsh_side_sections"
    private const val KEY_ID = "id"
    private const val KEY_TITLE = "title"
    private const val KEY_LINES = "lines"
    private const val KEY_SOURCE = "source"
    private const val KEY_HOMEPAGE = "homepage"
    private const val KEY_AT = "installedAt"
    private const val KEY_CLIENT = "clientPath"
    /** 阶段 D：能力声明（string 数组；空/缺失 = 未声明） */
    private const val KEY_CAPS = "capabilities"

    fun rootDir(ctx: Context): File = File(ctx.filesDir, DIR)

    /** 列出已落盘区块 + 进程内登记区块（去重按 id，落盘优先）。文件读取走调用方的 IO 线程。 */
    fun list(ctx: Context): List<SidePanelSection> {
        val persisted = rootDir(ctx).listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                // 2026-11-22：坏 section.json 不再静默消失——保留一条可见的「损坏」占位，
                // 用户看得见、删得掉（id 用目录名，删除走同一条 remove 路径）。
                readSection(ctx, dir.name) ?: corruptedStub(ctx, dir.name)
            }
            .orEmpty()
        val registered = PluginServiceRegistry.runCatching {
            PluginServiceRegistry.readOnlyMeta(PluginServiceKeys.SIDE_PANEL_SECTION)
        }.getOrNull()
        val seen = persisted.asSequence().map { it.id }.toMutableSet()
        val extra = listOfNotNull(registered).filter { seen.add(it.id) }
        return persisted + extra
    }

    /**
     * 坏 section.json 的可见占位条目：title 用本地化「损坏」文案，lines 为空，
     * installedAt 给当下时间让删除按钮可用（撤销窗逻辑同样适用，commit 前校验靠 id）。
     */
    private fun corruptedStub(ctx: Context, dirName: String) = SidePanelSection(
        id = dirName,
        title = ctx.getString(com.rokidlab.phone.R.string.dsh_side_corrupted),
        lines = emptyList(),
        source = dirName,
        installedAt = System.currentTimeMillis(),
    )

    /** 落盘一个区块。id 非法或写失败返回 false（半成品不留目录）。 */
    fun save(ctx: Context, section: SidePanelSection): Boolean {
        if (!isSafeId(section.id)) return false
        val dir = File(rootDir(ctx), section.id)
        return try {
            dir.mkdirs()
            File(dir, "section.json").writeText(toSectionJson(section).toString())
            true
        } catch (t: Throwable) {
            dir.deleteRecursively()
            false
        }
    }

    /** 删除已落盘区块。幂等；进程内登记的区块删不到（没有目录），由登记方自管。 */
    fun remove(ctx: Context, sectionId: String) {
        if (!isSafeId(sectionId)) return
        File(rootDir(ctx), sectionId).deleteRecursively()
    }

    /** id 白名单：导入器生成的 `dsh-side-<hex>` 形态。路径分隔符/`..`/开头点一律拒。 */
    private fun isSafeId(id: String): Boolean =
        id.length in 1..64 && !id.contains("..") && !id.startsWith(".") &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    /** section.json 解析（纯函数可测）。缺 id/title 的直接拒；坏 JSON 返回 null。 */
    fun parseSection(json: String): SidePanelSection? = try {
        val o = JSONObject(json)
        val id = o.getString(KEY_ID)
        val title = o.getString(KEY_TITLE)
        if (id.isBlank() || title.isBlank()) null
        else SidePanelSection(
            id = id,
            title = title,
            lines = o.optJSONArray(KEY_LINES)?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optString(i).takeIf { it.isNotBlank() }
                }
            } ?: emptyList(),
            source = o.optString(KEY_SOURCE).ifBlank { null },
            homepage = o.optString(KEY_HOMEPAGE).ifBlank { null },
            installedAt = o.optLong(KEY_AT, 0L),
            clientPath = o.optString(KEY_CLIENT).ifBlank { null },
            capabilities = o.optJSONArray(KEY_CAPS)?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    (arr.opt(i) as? String)?.takeIf { it.isNotBlank() }
                }
            } ?: emptyList(),
        )
    } catch (_: Throwable) {
        null
    }

    /** internal 仅供单测 round-trip（save 路径内部用）。 */
    internal fun toSectionJsonForTest(s: SidePanelSection): String = toSectionJson(s).toString()

    private fun toSectionJson(s: SidePanelSection): JSONObject = JSONObject().apply {
        put(KEY_ID, s.id)
        put(KEY_TITLE, s.title)
        put(KEY_LINES, org.json.JSONArray(s.lines))
        s.source?.let { put(KEY_SOURCE, it) }
        s.homepage?.let { put(KEY_HOMEPAGE, it) }
        put(KEY_AT, s.installedAt)
        s.clientPath?.let { put(KEY_CLIENT, it) }
        if (s.capabilities.isNotEmpty()) put(KEY_CAPS, org.json.JSONArray(s.capabilities))
    }

    private fun readSection(ctx: Context, sectionId: String): SidePanelSection? {
        if (!isSafeId(sectionId)) return null
        val f = File(File(rootDir(ctx), sectionId), "section.json")
        if (!f.isFile) return null
        val section = parseSection(f.readText()) ?: return null
        // client.js 路径安全 + 存在性：必须真在自己目录里（防 meta 被外部改动指向别处）；
        // 文件丢失时降级成纯信息卡（clientPath = null），不拒绝整个区块。
        val client = section.clientPath?.takeIf { p ->
            val dirPath = File(rootDir(ctx), sectionId).canonicalPath + File.separator
            File(p).canonicalPath.startsWith(dirPath) && File(p).isFile
        }
        return section.copy(clientPath = client)
    }

    sealed interface ImportResult {
        data class Ok(val section: SidePanelSection) : ImportResult
        data class Fail(val reason: String) : ImportResult
    }
}

/**
 * 桌宠皮肤持久化 store。
 *
 * 目录结构：`files/dsh_pet_skins/<skinId>/`（meta.json + idle 图 + busy 图）。
 * 图片落盘前必须过 [decodeCheck]（BitmapFactory 边界解码确认真图 + 尺寸天花板），
 * **绝不盲写任意字节**——meta.json 里记的路径在渲染端也只喂给 BitmapFactory。
 *
 * 可观察性：[activeSkin] 是 Compose snapshot state——导入/切换后 ChatPet 自动重组换装。
 */
object PetSkinStore {

    private const val DIR = "dsh_pet_skins"
    private const val PREFS = "dsh_pet_skins"
    private const val KEY_ACTIVE = "active_skin_id"
    private const val KEY_ID = "id"
    private const val KEY_NAME = "name"
    private const val KEY_SOURCE = "source"
    private const val KEY_IDLE = "idle"
    private const val KEY_BUSY = "busy"
    private const val KEY_SHEET = "sheet"
    private const val KEY_SOUNDS = "sounds"
    private const val KEY_FRAMES = "frames"
    private const val KEY_VIDEOS = "videos"
    private const val KEY_JS = "js"
    private const val KEY_AT = "importedAt"
    private const val KEY_HIDDEN = "hidden"
    /** 第十五批：dsh.capabilities（仅 JS 皮肤落，string 数组；空/缺失 = 未声明 = 零授权） */
    private const val KEY_CAPS = "capabilities"

    // 2026-11-23 T3 全线放宽（用户口径：必须保证功能，边界放宽）——渲染端有 384px 解码
    // 天花板 + SoundPool 失败静默兜底，导入上限不再是功能的敌人。
    /** 单图字节数天花板（原 2MB） */
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    /** 精灵图集字节天花板（原 8MB）：官方 Codex 图集 1536×1872 webp 可到数 MB */
    const val MAX_SHEET_BYTES = 16 * 1024 * 1024
    /** 单条音效字节数天花板（原 2MB） */
    const val MAX_SOUND_BYTES = 5 * 1024 * 1024
    /** 单皮肤音效条数天花板（done/failed/click 三相位也用不完 8 条） */
    const val MAX_SOUND_COUNT = 8
    /** webm 透明视频相位全集（原生状态名，与渲染端 WebmPetView 对齐） */
    val VIDEO_PHASES = setOf("idle", "busy", "click", "done", "failed")
    /** 单个 webm 字节数天花板：官方最大 1.3MB，放宽到 8MB 兜大分辨率包 */
    const val MAX_VIDEO_BYTES = 8 * 1024 * 1024
    /** 单皮肤 webm 条数天花板：5 相位 + 余量 */
    const val MAX_VIDEO_COUNT = 8
    /** in-frame 帧序列帧数天花板（原 32） */
    const val MAX_FRAMES = 64
    /** 解码尺寸天花板（长边像素，原 512）：渲染前就压住内存 */
    const val MAX_DIMENSION = 768
    /** 帧序列清单 JSON 字节数天花板（原 64KB） */
    const val MAX_FRAMES_JSON_BYTES = 256 * 1024
    /** client.js 落盘字节天花板（对齐 DshSidePanelImporter 12MB：web bundle 极端大包） */
    const val MAX_JS_BYTES = 12 * 1024 * 1024
    /** 合法音效相位（渲染端 PetSoundPlayer 只消费这三个） */
    val SOUND_PHASES = setOf("done", "failed", "click")
    /** 帧序列清单文件名（皮肤目录内） */
    private const val FRAMES_JSON = "frames.json"

    /** 当前激活皮肤（null = 默认 SmartToy 图标）。导入/切换/删除时刷新。 */
    var activeSkin by mutableStateOf<PetSkin?>(null)
        private set

    fun rootDir(ctx: Context): File = File(ctx.filesDir, DIR)

    /** 装载激活皮肤进 snapshot state（App 冷启动后 ChatPet LaunchedEffect 调一次）。 */
    fun loadActive(ctx: Context) {
        val id = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE, null)
        activeSkin = id?.let { readMeta(ctx, it) }
    }

    /** 切换激活皮肤；null = 回默认图标。幂等。 */
    fun setActive(ctx: Context, skinId: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE, skinId).apply()
        activeSkin = skinId?.let { readMeta(ctx, it) }
    }

    /** 列出用户可见皮肤（已导入 + 进程内登记，去重按 id，store 优先）。主题包附带的 hidden 立绘不进列表。 */
    fun list(ctx: Context): List<PetSkin> {
        val imported = listAllImported(ctx).filter { !it.hidden }
        val registered = PluginServiceRegistry.runCatching {
            PluginServiceRegistry.readOnlyMeta(PluginServiceKeys.PET_SKIN)
        }.getOrNull()
        val seen = imported.asSequence().map { it.id }.toMutableSet()
        val extra = listOfNotNull(registered).filter { seen.add(it.id) }
        return imported + extra
    }

    /** 全量列出已导入皮肤（含主题包附带的 hidden 立绘）：主题删除联动清理用。 */
    fun listAllImported(ctx: Context): List<PetSkin> = rootDir(ctx).listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { readMeta(ctx, it.name) }
        .orEmpty()

    /** 导入落盘：先解码校验再写文件，全成功才写 meta.json（半成品不留目录）。
     *  精灵图皮肤（sheetBytes 非空）：idle/busy 字节忽略，idlePath 记 sheet 路径占位。
     *  in-frame 帧序列皮肤：idleBytes 传首帧（静态兜底渲染也成立），framesJson+frameImages 走 extra。
     *  [extra] 音效：phase → (扩展名含点, 字节)，导入器已做魔数/尺寸校验，store 只做第二道防线。 */
    fun saveImported(
        ctx: Context,
        meta: PetSkin,
        idleBytes: ByteArray?,
        busyBytes: ByteArray?,
        sheetBytes: ByteArray? = null,
        extra: ExtraAssets? = null,
    ): ImportResult {
        val dir = File(rootDir(ctx), meta.id)
        val idleName = "idle" + sniffImageExt(idleBytes ?: ByteArray(0))
        val busyName = "busy" + sniffImageExt(busyBytes ?: ByteArray(0))
        val sheetName = "sheet.img"
        val sheetCheck = sheetBytes?.let { decodeCheck(it, MAX_SHEET_BYTES) }
        if (sheetCheck?.isFailure == true) return ImportResult.Fail(sheetCheck.failureReason)
        val idleCheck = if (sheetBytes != null) null else decodeCheck(idleBytes ?: ByteArray(0))
        if (idleCheck?.isFailure == true) return ImportResult.Fail(idleCheck.failureReason)
        val busyCheck = busyBytes?.let { decodeCheck(it) }
        if (busyCheck?.isFailure == true) return ImportResult.Fail(busyCheck.failureReason)
        // 音效第二道防线：相位白名单 + 魔数 + 尺寸（导入器已过一遍，这里不信任任何上游）
        val soundPaths = mutableMapOf<String, String>()
        for ((phase, pair) in extra?.sounds.orEmpty()) {
            val (ext, bytes) = pair
            if (phase !in SOUND_PHASES) return ImportResult.Fail("bad sound phase: $phase")
            if (bytes.size !in 65..MAX_SOUND_BYTES || !isAudioBytes(bytes)) {
                return ImportResult.Fail("bad sound bytes: $phase")
            }
            if (!ext.matches(Regex("\\.[a-z0-9]{2,5}"))) return ImportResult.Fail("bad sound ext: $ext")
            soundPaths[phase] = "sound_$phase$ext" // 相对名，落盘后转绝对路径
        }
        // webm 透明视频第二道防线：相位白名单 + EBML 魔数 + 尺寸 + 条数（T4）
        val videoPaths = mutableMapOf<String, String>()
        for ((phase, pair) in extra?.videos.orEmpty()) {
            val (ext, bytes) = pair
            if (phase !in VIDEO_PHASES) return ImportResult.Fail("bad video phase: $phase")
            if (bytes.size !in 65..MAX_VIDEO_BYTES || !isWebmBytes(bytes)) {
                return ImportResult.Fail("bad video bytes: $phase")
            }
            if (!ext.matches(Regex("\\.[a-z0-9]{2,5}"))) return ImportResult.Fail("bad video ext: $ext")
            videoPaths[phase] = "video_$phase$ext"
        }
        if (videoPaths.size > MAX_VIDEO_COUNT) return ImportResult.Fail("too many videos: ${videoPaths.size}")
        // 帧序列第二道防线：清单尺寸 + 帧图逐一过 decodeCheck + 文件名白名单
        var framesRelPath: String? = null
        if (extra?.framesJson != null) {
            if (extra.framesJson.size !in 1..MAX_FRAMES_JSON_BYTES) {
                return ImportResult.Fail("frames manifest size ${extra.framesJson.size}")
            }
            if (extra.frameImages.size !in 1..MAX_FRAMES) {
                return ImportResult.Fail("bad frame count: ${extra.frameImages.size}")
            }
            for ((name, bytes) in extra.frameImages) {
                if (!name.matches(Regex("[a-z0-9_.\\-]{3,64}")) || name.contains("..")) {
                    return ImportResult.Fail("bad frame name: $name")
                }
                val check = decodeCheck(bytes)
                if (check.isFailure) return ImportResult.Fail("frame $name: ${check.failureReason}")
            }
            framesRelPath = FRAMES_JSON
        }
        // JS 客户端第二道防线：只有字节天花板（内容不校验——它在 WebView 宿主沙箱里
        // 运行，见 DshPetOverlay；宿主页不做任何原生桥接注入之外的危险授权）
        var jsRelPath: String? = null
        if (extra?.clientJs != null) {
            if (extra.clientJs.size !in 1..MAX_JS_BYTES) {
                return ImportResult.Fail("client js size ${extra.clientJs.size}")
            }
            jsRelPath = "client.js"
        }
        // 第十五批：能力声明只随 JS 皮肤落盘——纯素材皮肤不跑代码，capabilities 留空
        // （覆盖层对无 JS 皮肤根本不会调工具，落了也是误导授权面）
        val caps = if (jsRelPath != null) {
            extra?.capabilities.orEmpty().filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        return try {
            dir.mkdirs()
            if (sheetBytes != null) {
                File(dir, sheetName).writeBytes(sheetBytes)
            } else {
                File(dir, idleName).writeBytes(idleBytes ?: ByteArray(0))
                if (busyBytes != null) File(dir, busyName).writeBytes(busyBytes)
            }
            for ((phase, rel) in soundPaths) File(dir, rel).writeBytes(extra!!.sounds.getValue(phase).second)
            for ((phase, rel) in videoPaths) File(dir, rel).writeBytes(extra!!.videos.getValue(phase).second)
            if (extra?.framesJson != null) {
                for ((name, bytes) in extra.frameImages) File(dir, name).writeBytes(bytes)
                File(dir, FRAMES_JSON).writeBytes(extra.framesJson)
            }
            if (extra?.clientJs != null) File(dir, "client.js").writeBytes(extra.clientJs)
            val finalMeta = meta.copy(
                idlePath = if (sheetBytes != null) File(dir, sheetName).absolutePath
                else File(dir, idleName).absolutePath,
                busyPath = if (sheetBytes != null) null
                else busyBytes?.let { File(dir, busyName).absolutePath },
                spriteSheetPath = sheetBytes?.let { File(dir, sheetName).absolutePath },
                sounds = soundPaths.mapValues { (_, rel) -> File(dir, rel).absolutePath },
                videos = videoPaths.mapValues { (_, rel) -> File(dir, rel).absolutePath },
                framesPath = framesRelPath?.let { File(dir, it).absolutePath },
                jsPath = jsRelPath?.let { File(dir, it).absolutePath },
                capabilities = caps,
            )
            File(dir, "meta.json").writeText(toMetaJson(finalMeta).toString())
            ImportResult.Ok(finalMeta)
        } catch (t: Throwable) {
            // 半成品不留：删掉整个目录，避免下次 list 读到坏 meta
            dir.deleteRecursively()
            ImportResult.Fail(t.message ?: "io error")
        }
    }

    /** 删除皮肤（目录 + 若是激活皮肤则回默认）。幂等。 */
    fun remove(ctx: Context, skinId: String) {
        File(rootDir(ctx), skinId).deleteRecursively()
        if (activeSkin?.id == skinId) setActive(ctx, null)
    }

    /** meta.json 解析（纯函数可测）。坏 meta 返回 null，list 会跳过。 */
    fun parseMeta(json: String): PetSkin? = try {
        val o = JSONObject(json)
        val idle = o.optString(KEY_IDLE)
        if (idle.isBlank()) null
        else PetSkin(
            id = o.getString(KEY_ID),
            name = o.optString(KEY_NAME),
            source = o.optString(KEY_SOURCE),
            idlePath = idle,
            busyPath = o.optString(KEY_BUSY).ifBlank { null },
            importedAt = o.optLong(KEY_AT, 0L),
            spriteSheetPath = o.optString(KEY_SHEET).ifBlank { null },
            sounds = o.optJSONObject(KEY_SOUNDS)?.let { so ->
                val m = mutableMapOf<String, String>()
                for (key in so.keys()) m[key] = so.optString(key)
                m.filterValues { it.isNotBlank() }
            } ?: emptyMap(),
            videos = o.optJSONObject(KEY_VIDEOS)?.let { vo ->
                val m = mutableMapOf<String, String>()
                for (key in vo.keys()) m[key] = vo.optString(key)
                m.filterValues { it.isNotBlank() }
            } ?: emptyMap(),
            framesPath = o.optString(KEY_FRAMES).ifBlank { null },
            jsPath = o.optString(KEY_JS).ifBlank { null },
            capabilities = o.optJSONArray(KEY_CAPS)?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    (arr.opt(i) as? String)?.takeIf { it.isNotBlank() }
                }
            } ?: emptyList(),
            hidden = o.optBoolean(KEY_HIDDEN, false),
        )
    } catch (_: Throwable) {
        null
    }

    private fun toMetaJson(m: PetSkin): JSONObject = JSONObject().apply {
        put(KEY_ID, m.id)
        put(KEY_NAME, m.name)
        put(KEY_SOURCE, m.source)
        put(KEY_IDLE, m.idlePath)
        m.busyPath?.let { put(KEY_BUSY, it) }
        m.spriteSheetPath?.let { put(KEY_SHEET, it) }
        if (m.sounds.isNotEmpty()) {
            val so = JSONObject()
            for ((phase, path) in m.sounds) so.put(phase, path)
            put(KEY_SOUNDS, so)
        }
        if (m.videos.isNotEmpty()) {
            val vo = JSONObject()
            for ((phase, path) in m.videos) vo.put(phase, path)
            put(KEY_VIDEOS, vo)
        }
        m.framesPath?.let { put(KEY_FRAMES, it) }
        m.jsPath?.let { put(KEY_JS, it) }
        if (m.capabilities.isNotEmpty()) put(KEY_CAPS, org.json.JSONArray(m.capabilities))
        put(KEY_AT, m.importedAt)
        if (m.hidden) put(KEY_HIDDEN, true)
    }

    /** internal 仅供单测 round-trip（save 路径内部用）。 */
    internal fun toMetaJsonForTest(m: PetSkin): String = toMetaJson(m).toString()

    private fun readMeta(ctx: Context, skinId: String): PetSkin? {
        val f = File(File(rootDir(ctx), skinId), "meta.json")
        if (!f.isFile) {
            android.util.Log.w("PetSkinStore", "readMeta($skinId): meta.json 不存在 at ${f.absolutePath}")
            return null
        }
        val raw = f.readText()
        val skin = parseMeta(raw)
        if (skin == null) {
            android.util.Log.w("PetSkinStore", "readMeta($skinId): parseMeta 失败，原始前 200 字: ${raw.take(200)}")
            return null
        }
        // 路径安全：meta 里的 idle/busy/sounds/frames/videos/js 必须真在它自己的目录里（防 meta 被外部改动指向别处）。
        // 同时 canonicalPath 与 absolutePath 都做前缀匹配——Android 多用户设备上 context.filesDir
        // 可能返回 /data/user/0/... 而 canonicalPath 可能被解析成 /data/data/...（或反之），
        // 两者必须同时放行，不能仅凭 canonicalPath 的 startsWith 就判越界。
        val skinDir = File(rootDir(ctx), skinId)
        val canonDir = skinDir.canonicalPath + File.separator
        val absDir = skinDir.absolutePath + File.separator
        android.util.Log.i("PetSkinStore", "readMeta($skinId): canonDir=$canonDir absDir=$absDir")
        fun inDir(path: String): Boolean {
            val file = File(path)
            val canon = runCatching { file.canonicalPath }.getOrDefault(path)
            val abs = file.absolutePath
            val canonOk = canon.startsWith(canonDir)
            val absOk = abs.startsWith(absDir)
            if (!canonOk && !absOk) {
                android.util.Log.w("PetSkinStore", "  inDir FAIL: path=$path canon=$canon(ok=$canonOk) abs=$abs(ok=$absOk)")
            }
            return canonOk || absOk
        }
        val idleOk = inDir(skin.idlePath)
        val busyOk = skin.busyPath == null || inDir(skin.busyPath)
        val sheetOk = skin.spriteSheetPath == null || inDir(skin.spriteSheetPath)
        val soundsOk = skin.sounds.values.all { inDir(it) }
        val videosOk = skin.videos.values.all { inDir(it) }
        val framesOk = skin.framesPath == null || inDir(skin.framesPath)
        val jsOk = skin.jsPath == null || inDir(skin.jsPath)
        val result = if (idleOk && busyOk && sheetOk && soundsOk && videosOk && framesOk && jsOk) skin else null
        android.util.Log.i("PetSkinStore", "readMeta($skinId): idle=$idleOk busy=$busyOk sheet=$sheetOk sounds=$soundsOk videos=$videosOk frames=$framesOk js=$jsOk → ${if (result != null) "OK" else "BLOCKED"}")
        return result
    }

    /** 解码校验结果：isFailure=true 时 failureReason 才有意义。 */
    private class DecodeResult(val isFailure: Boolean, val failureReason: String)

    private val DecodeOk = DecodeResult(false, "")

    /**
     * 真图校验：边界解码（不占像素内存）确认 outWidth>0，长边不超天花板。
     * 注意这里**不做**内容审查——图片内容本来就会显示给用户看，与工具/提示词隔离。
     */
    private fun decodeCheck(bytes: ByteArray, maxBytes: Int = MAX_IMAGE_BYTES): DecodeResult {
        if (bytes.size > maxBytes) return DecodeResult(true, "image too large: ${bytes.size}")
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return DecodeResult(true, "not a decodable image")
        if (maxOf(opts.outWidth, opts.outHeight) > MAX_DIMENSION * 4) {
            return DecodeResult(true, "image dimension too large: ${opts.outWidth}x${opts.outHeight}")
        }
        return DecodeOk
    }

    sealed interface ImportResult {
        data class Ok(val skin: PetSkin) : ImportResult
        data class Fail(val reason: String) : ImportResult
    }
}

/**
 * 皮肤扩展资产（2026-11-23）：相位音效 + in-frame 帧序列。
 * 字节都已过导入器的魔数/尺寸校验，[PetSkinStore.saveImported] 再做一道防线后落盘。
 */
data class ExtraAssets(
    /** 相位 → (扩展名含点如 ".mp3", 音频字节)：phase ∈ done/failed/click */
    val sounds: Map<String, Pair<String, ByteArray>> = emptyMap(),
    /** 归一化帧序列清单（frames.json 内容：states[state] = {frames:[本地文件名], delay}） */
    val framesJson: ByteArray? = null,
    /** 帧图：本地文件名（store 端白名单 [a-z0-9_.\-]）→ 图片字节 */
    val frameImages: Map<String, ByteArray> = emptyMap(),
    /**
     * dsh 插件 web 客户端（client.js 原样字节）：非空时落盘为 [PetSkin.jsPath]，
     * DshPetOverlay 全屏透明 WebView 宿主真实运行（插件自绘桌宠，Lab 零改动承载）。
     */
    val clientJs: ByteArray? = null,
    /**
     * webm 透明视频池（T4）：phase ∈ idle/busy/click/done/failed → (".webm", 字节)。
     * dsh-pet 官方协议（config.jsonc 池 → 相位映射）。渲染走 Chromium WebView
     * VP9 alpha（media3 无可发布的 vp9 扩展）。
     */
    val videos: Map<String, Pair<String, ByteArray>> = emptyMap(),
    /**
     * 插件声明的 `dsh.capabilities`（第十五批）：导入器从包内 package.json 抄来，
     * [PetSkinStore.saveImported] 只在 JS 皮肤（clientJs 非空）时落进 meta。
     * 这是**沙箱授权的输入**而非授予本身——下游 `DshToolScope` 按 fail-closed 收窄。
     */
    val capabilities: List<String> = emptyList(),
)

/** 图片字节 → 落盘扩展名（决定渲染端走动图还是静态解码路径；认不出就 .bin 走静态） */
internal fun sniffImageExt(b: ByteArray): String = when {
    b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() &&
        b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> ".png"
    b.size >= 12 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
        b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() -> ".webp"
    b.size > 4 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() &&
        b[2] == 'F'.code.toByte() -> ".gif"
    b.size > 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> ".jpg"
    else -> ".bin"
}

/** 音频字节魔数判据：wav(RIFF)/ogg(OggS)/mp3(ID3 或裸帧同步头)。 */
internal fun isAudioBytes(b: ByteArray): Boolean = b.size > 64 && (
    b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
        b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() ||
        b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() &&
        b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte() ||
        b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte() ||
        b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0
    )

/** webm/matroska 字节魔数判据（EBML 头 0x1A45DFA3，T4 透明视频第二道防线）。 */
internal fun isWebmBytes(b: ByteArray): Boolean = b.size > 64 &&
    b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
    b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()
