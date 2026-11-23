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
    private const val KEY_AT = "importedAt"
    private const val KEY_HIDDEN = "hidden"

    /** 单图字节数天花板：桌宠 36dp 渲染，超过 2MB 的"形象"必是别的用途（壁纸/贴包） */
    const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    /** 精灵图集字节天花板：官方 Codex 图集 1536×1872 webp 可到数 MB */
    const val MAX_SHEET_BYTES = 8 * 1024 * 1024
    /** 解码尺寸天花板（长边像素）：渲染前就压住内存 */
    const val MAX_DIMENSION = 512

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
     *  精灵图皮肤（sheetBytes 非空）：idle/busy 字节忽略，idlePath 记 sheet 路径占位。 */
    fun saveImported(
        ctx: Context,
        meta: PetSkin,
        idleBytes: ByteArray?,
        busyBytes: ByteArray?,
        sheetBytes: ByteArray? = null,
    ): ImportResult {
        val dir = File(rootDir(ctx), meta.id)
        val idleName = "idle.bin"
        val busyName = "busy.bin"
        val sheetName = "sheet.img"
        val sheetCheck = sheetBytes?.let { decodeCheck(it, MAX_SHEET_BYTES) }
        if (sheetCheck?.isFailure == true) return ImportResult.Fail(sheetCheck.failureReason)
        val idleCheck = if (sheetBytes != null) null else decodeCheck(idleBytes ?: ByteArray(0))
        if (idleCheck?.isFailure == true) return ImportResult.Fail(idleCheck.failureReason)
        val busyCheck = busyBytes?.let { decodeCheck(it) }
        if (busyCheck?.isFailure == true) return ImportResult.Fail(busyCheck.failureReason)
        return try {
            dir.mkdirs()
            if (sheetBytes != null) {
                File(dir, sheetName).writeBytes(sheetBytes)
            } else {
                File(dir, idleName).writeBytes(idleBytes ?: ByteArray(0))
                if (busyBytes != null) File(dir, busyName).writeBytes(busyBytes)
            }
            val finalMeta = meta.copy(
                idlePath = if (sheetBytes != null) File(dir, sheetName).absolutePath
                else File(dir, idleName).absolutePath,
                busyPath = if (sheetBytes != null) null
                else busyBytes?.let { File(dir, busyName).absolutePath },
                spriteSheetPath = sheetBytes?.let { File(dir, sheetName).absolutePath },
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
        put(KEY_AT, m.importedAt)
        if (m.hidden) put(KEY_HIDDEN, true)
    }

    private fun readMeta(ctx: Context, skinId: String): PetSkin? {
        val f = File(File(rootDir(ctx), skinId), "meta.json")
        if (!f.isFile) return null
        val skin = parseMeta(f.readText()) ?: return null
        // 路径安全：meta 里的 idle/busy 必须真在它自己的目录里（防 meta 被外部改动指向别处）
        val dirPath = File(rootDir(ctx), skinId).canonicalPath + File.separator
        val idleOk = File(skin.idlePath).canonicalPath.startsWith(dirPath)
        val busyOk = skin.busyPath == null || File(skin.busyPath).canonicalPath.startsWith(dirPath)
        val sheetOk = skin.spriteSheetPath == null || File(skin.spriteSheetPath).canonicalPath.startsWith(dirPath)
        return if (idleOk && busyOk && sheetOk) skin else null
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
