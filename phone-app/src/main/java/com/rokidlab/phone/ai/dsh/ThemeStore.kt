package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.Log
import com.caverock.androidsvg.SVG
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 第三方全局配色主题（2026-11-24，配色通道）：从 dsh 主题/皮肤插件包提取的 CSS 变量
 * 映射成 Lab 色板 17 槽位（见 [CssThemeParser]），落盘供美化页签管理/切换。
 *
 * 数据契约与 [WallpaperStore]/[PetSkinStore] 同款纪律：
 * - 目录结构 `files/dsh_themes/<id>/meta.json`；
 * - meta 只存**纯色板数据**（槽位 → #RRGGBB），不含任何脚本/引用路径——
 *   配色是纯数据，没有可被注入的执行面；
 * - 激活状态不在这里：统一走 [com.rokidlab.phone.design.theme.BrewThemeManager]
 *   （设计层的换色状态机），本 store 只管"已导入清单 + 落盘 + 删除"。
 */
data class ThemeProfile(
    /** 稳定 id：导入来源包名+版本哈希（`dsh-theme-<hex>`） */
    val id: String,
    /** 展示名 */
    val name: String,
    /** 来源描述（pkg@ver），纯展示 */
    val source: String,
    /** 色板：槽位名（BrewColors 字段名）→ #RRGGBB，17 个槽位全量 */
    val colors: Map<String, String>,
    /**
     * 完整原始 token 集（阶段 A，2026-11-24）：包内 CSS 变量原文（name 不含 `--` → 原始值），
     * 不做槽位拍平——17 槽位只是派生视图，原始 token 集是后续「保留完整 token 集」路线的数据底座。
     * 纯数据，无可执行面；旧档案无此字段 = 空表。
     */
    val tokens: Map<String, String> = emptyMap(),
    val importedAt: Long,
    /** 附带壁纸 id（hidden 资产，2026-11-24「一整套」：激活主题时随配色一起生效，列表不可见） */
    val wallpaperId: String? = null,
    /** 附带桌宠立绘 id（hidden 资产，同上） */
    val petSkinId: String? = null,
    /**
     * 主题包图标绝对路径（2026-11-24 主题图标通道）：basename 命中 icon/logo 的图片资产，
     * SVG/位图统一落 `icon.img` 原始字节，渲染端经 [decodeIcon] 解码。
     * null = 包里没有图标（UI 回落既有样式）。
     */
    val iconPath: String? = null,
    // ── 多皮肤拆包（2026-11-24 通用机制第一批）：每个皮肤 = 独立 ThemeProfile ──
    /** 皮肤 key（包内皮肤表的 "01"/"02"…；单皮肤包 / 无皮肤 → null） */
    val skinKey: String? = null,
    /** 聊天排版风格："nerv" = EVA 风排版（直角气泡+色条/标题竖条/渐变分隔线）；null = 默认 */
    val layoutStyle: String? = null,
    /** 皮肤背景线稿绝对路径（skin-<key>-backdrop.img，SVG 原始字节）；null = 回落程序化背景 */
    val backdropPath: String? = null,
    /** 共享角落线稿绝对路径（backdrop-left.img）；null = 不画 */
    val backdropLeftPath: String? = null,
    /** mark 徽章绝对路径（skin-<key>-mark.img，48x48 意象）；null = 回落 iconPath */
    val markPath: String? = null,
    // ── 主题定义文案（2026-11-24 补全，DSH 单位定义 hero/kanji/title 泛化）──
    /** 空会话主标题（hero.ja）；null = 空会话只画 mark 徽章 */
    val heroTitle: String? = null,
    /** 空会话副标题（hero.en，宽字距小字）；null = 不画 */
    val heroSubtitle: String? = null,
    /** 侧栏品牌字（kanji）；null = 侧栏沿用 RokidLab 品牌字标 */
    val brandTitle: String? = null,
    /** 侧栏品牌小标签（label.en）；null = 不画 */
    val brandTag: String? = null,
    /** 开机标题卡主行（title.ja）；null = 开机卡回落语言包通用文案 */
    val bootTitle: String? = null,
    /** 开机标题卡副行（title.en）；null = 不画 */
    val bootSubtitle: String? = null,
    /** 开机 TTS 台词（title.voice，系统 TTS 尽力播）；null = 静音 */
    val bootVoice: String? = null,
    // ── 开机 cinema 剧本（2026-11-24 完整复刻 DSH cinema：确认门 + 最终台词 + 同步率冻结值）──
    /** 确认门主文案（confirm.ja）；null = 语言包通用文案 */
    val bootConfirmJa: String? = null,
    /** 确认门副文案（confirm.en）；null = 不画 */
    val bootConfirmEn: String? = null,
    /** 确认门 TTS 台词（confirm.voice）；null = 静音 */
    val bootConfirmVoice: String? = null,
    /** 最终台词主行（final.ja）；null = 语言包通用文案 */
    val bootFinalJa: String? = null,
    /** 最终台词副行（final.en）；null = 不画 */
    val bootFinalEn: String? = null,
    /** 最终台词 TTS（final.voice）；null = 静音 */
    val bootFinalVoice: String? = null,
    /** 同步率冻结值（syncStop，如 99.2）；null = 99.2 默认 */
    val bootSyncStop: Double? = null,
    // ── 原版开机动画通道（2026-11-24 用户拍板「必须跑主题自带的动画」）──
    // 主题包自带的 lib/client.cinema.js（three.js 3D 场景 + HUD 监视器 bundle）等资产
    // 原样落盘，开机时 WebView 原样加载运行主题自己的动画代码；null = 包里没有 → 原生动画。
    /** 主题自带 cinema bundle（cinema.js，原样字节）；null = 无原版动画 */
    val cinemaPath: String? = null,
    /** 主题自带配音 chunk（voice.js，内嵌 base64 mp3）；null = 原版播报走 TTS 回落 */
    val voicePath: String? = null,
    /** 主题字体目录（fonts/，EVA Mincho/Condensed woff2）；null = 无主题字体 */
    val fontsDir: String? = null,
    /** unit.json（unit 数据 + 包 locale 界面文案，UnitParser 静态提取）；null = 同上 */
    val unitJsonPath: String? = null,
    // ── HTML/CSS 开屏通道（2026-12-13）──
    /** 主题自带 splash.html（Endfield 等主题的开屏动画）；null = 该主题没有 HTML 开屏 */
    val splashPath: String? = null,
    // ── 主题配置页（2026-12-15）：主题自带 client.js + 可映射字段 ──
    /** 主题包自带客户端 bundle（配置页在 WebView 里加载其 settings.section）；null = 包内没有 */
    val clientPath: String? = null,
    /** 主题包 package.json 声明的 dsh.capabilities（沙箱策略输入，fail-closed） */
    val capabilities: List<String> = emptyList(),
    /** 当前选中的配色变体（对应主题配置页的 palette 设置）；null = 用默认 colors */
    val palette: String? = null,
    /** 配色变体 id → Lab 17 槽位（导入时从包内 CSS 规则静态提取；空表 = 无可映射变体） */
    val palettes: Map<String, Map<String, String>> = emptyMap(),
)

object ThemeStore {

    private const val TAG = "ThemeStore"
    private const val DIR = "dsh_themes"
    private const val KEY_ID = "id"
    private const val KEY_NAME = "name"
    private const val KEY_SOURCE = "source"
    private const val KEY_COLORS = "colors"
    private const val KEY_TOKENS = "tokens"
    private const val KEY_AT = "importedAt"
    private const val KEY_WALLPAPER_ID = "wallpaperId"
    private const val KEY_PET_SKIN_ID = "petSkinId"
    private const val KEY_ICON_PATH = "iconPath"
    // ── 多皮肤拆包（2026-11-24 通用机制第一批）──
    private const val KEY_SKIN_KEY = "skinKey"
    private const val KEY_LAYOUT_STYLE = "layoutStyle"
    private const val KEY_BACKDROP_PATH = "backdropPath"
    private const val KEY_BACKDROP_LEFT_PATH = "backdropLeftPath"
    private const val KEY_MARK_PATH = "markPath"
    // ── 主题定义文案（2026-11-24 补全）──
    private const val KEY_HERO_TITLE = "heroTitle"
    private const val KEY_HERO_SUBTITLE = "heroSubtitle"
    private const val KEY_BRAND_TITLE = "brandTitle"
    private const val KEY_BRAND_TAG = "brandTag"
    private const val KEY_BOOT_TITLE = "bootTitle"
    private const val KEY_BOOT_SUBTITLE = "bootSubtitle"
    private const val KEY_BOOT_VOICE = "bootVoice"
    // ── 开机 cinema 剧本（2026-11-24）──
    private const val KEY_BOOT_CONFIRM_JA = "bootConfirmJa"
    private const val KEY_BOOT_CONFIRM_EN = "bootConfirmEn"
    private const val KEY_BOOT_CONFIRM_VOICE = "bootConfirmVoice"
    private const val KEY_BOOT_FINAL_JA = "bootFinalJa"
    private const val KEY_BOOT_FINAL_EN = "bootFinalEn"
    private const val KEY_BOOT_FINAL_VOICE = "bootFinalVoice"
    private const val KEY_BOOT_SYNC_STOP = "bootSyncStop"
    // ── 原版开机动画通道（2026-11-24）──
    private const val KEY_CINEMA_PATH = "cinemaPath"
    private const val KEY_VOICE_PATH = "voicePath"
    private const val KEY_FONTS_DIR = "fontsDir"
    private const val KEY_UNIT_JSON_PATH = "unitJsonPath"
    private const val KEY_SPLASH_PATH = "splashPath"
    // ── 主题配置页（2026-12-15）──
    private const val KEY_CLIENT_PATH = "clientPath"
    private const val KEY_CAPABILITIES = "capabilities"
    private const val KEY_PALETTE = "palette"
    private const val KEY_PALETTES = "palettes"

    fun rootDir(ctx: Context): File = File(ctx.filesDir, DIR)

    /** 列出已导入配色主题（文件读取走调用方的 IO 线程），按导入时间倒序。 */
    fun list(ctx: Context): List<ThemeProfile> = rootDir(ctx).listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { readMeta(ctx, it.name) }
        .orEmpty()
        .sortedByDescending { it.importedAt }

    /** 导入落盘：meta 只写纯色板数据（半成品不留目录）。 */
    fun saveImported(ctx: Context, profile: ThemeProfile): ImportResult {
        return try {
            val dir = File(rootDir(ctx), profile.id)
            dir.mkdirs()
            File(dir, "meta.json").writeText(toMetaJson(profile).toString())
            ImportResult.Ok(profile)
        } catch (t: Throwable) {
            Log.w(TAG, "saveImported failed: ${t.message}")
            File(rootDir(ctx), profile.id).deleteRecursively()
            ImportResult.Fail(t.message ?: "io error")
        }
    }

    /** 删除配色主题；若是当前激活主题则回默认配色。幂等。 */
    fun remove(ctx: Context, themeId: String) {
        if (!isSafeId(themeId)) return
        File(rootDir(ctx), themeId).deleteRecursively()
        if (com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId == themeId) {
            com.rokidlab.phone.design.theme.BrewThemeManager.restoreDefault()
        }
    }

    // ── 一整套主题（2026-11-24 用户拍板：主题 = 配色 + 配套壁纸 + 配套桌宠立绘，
    //    侧栏/已装里只显示一个主题条目，配套资产 hidden 不单独展示）──────────

    /** 实际生效色板：配置页选了配色变体且存在映射 → 用变体色板，否则用导入时的默认色板。 */
    fun effectiveColors(profile: ThemeProfile): Map<String, String> =
        profile.palette?.let { profile.palettes[it] } ?: profile.colors

    /** 激活整套主题：配色 + 附带壁纸/立绘一起生效。 */
    fun activateBundle(ctx: Context, profile: ThemeProfile) {
        // 配置页可能刚改过 palette：以落盘 meta 为准，避免列表里的旧对象把变体选择冲掉
        val latest = readMeta(ctx, profile.id) ?: profile
        val effective = if (latest.palette != null) latest.copy(colors = effectiveColors(latest)) else latest
        com.rokidlab.phone.design.theme.BrewThemeManager.applyCustomTheme(
            effective.id, effective.name, effective.colors,
        )
        latest.wallpaperId?.let { WallpaperStore.setActive(ctx, it) }
        latest.petSkinId?.let { PetSkinStore.setActive(ctx, it) }
        // 眼镜配色推送预留点（2026-11-27）：所有换色路径都过这里；今天无 sink = no-op。
        // 放在本地生效之后——推送失败不能拖垮手机端换色。
        ThemePalettePush.publish(effective)
    }

    /**
     * 主题配置页的可映射字段写入（2026-12-15）：
     * - `palette`：切配色变体 → 写回 meta（下次激活也记住），当前激活则立刻换色；
     * - `enabled`：主题开关 → 关（0/false）恢复默认，开（1/true）激活整套；
     * - `unit`（2026-12-16）：主题配置页选皮肤（如 EVA 主题 unit=01/02）→ 切换到同源
     *   拆包的对应皮肤档案并整套激活。此前只落 prefs 不生效（用户反馈「配置无效」）。
     * 其余字段 Lab 没有对应承载面，忽略（返回 false，不伪冒生效）。
     */
    fun applyConfigField(ctx: Context, themeId: String, field: String, value: String?): Boolean {
        if (!isSafeId(themeId)) return false
        val profile = readMeta(ctx, themeId) ?: return false
        return when (field) {
            "palette" -> {
                val chosen = value?.trim()?.lowercase().orEmpty()
                if (chosen.isEmpty() || !profile.palettes.containsKey(chosen)) return false
                val updated = profile.copy(palette = chosen)
                if (runCatching { writeMeta(ctx, updated) }.isFailure) return false
                if (com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId == themeId) {
                    val effective = updated.copy(colors = effectiveColors(updated))
                    com.rokidlab.phone.design.theme.BrewThemeManager.applyCustomTheme(
                        effective.id, effective.name, effective.colors,
                    )
                    ThemePalettePush.publish(effective)
                }
                true
            }
            "unit" -> {
                val siblings = list(ctx).filter { it.source == profile.source }
                val targetKey = resolveUnitSkinKey(value, siblings.mapNotNull { it.skinKey })
                    ?: return false
                val target = siblings.firstOrNull { it.skinKey == targetKey } ?: return false
                if (com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId != target.id) {
                    activateBundle(ctx, target)
                }
                true
            }
            "enabled" -> {
                val on = value == "1" || value.equals("true", ignoreCase = true)
                if (on) {
                    if (com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId != themeId) {
                        activateBundle(ctx, profile)
                    }
                } else if (com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId == themeId) {
                    restoreBundleDefault(ctx)
                }
                true
            }
            else -> false
        }
    }

    /**
     * 皮肤键归一化（纯函数，2026-12-16）：主题配置页的 unit 设置值（"01"/"1"/"02"…）
     * → 包内 skinKey（"01"/"02"…）。匹配规则：先精确匹配，再按「去前导零后的数值相等」
     * 匹配（"2" ↔ "02"）。无匹配 / value 为空 / 包无 skinKey → null（调用方按不支持处理）。
     */
    fun resolveUnitSkinKey(value: String?, skinKeys: List<String>): String? {
        val v = value?.trim().orEmpty()
        if (v.isEmpty() || skinKeys.isEmpty()) return null
        skinKeys.firstOrNull { it == v }?.let { return it }
        val vn = v.trimStart('0').ifEmpty { "0" }
        return skinKeys.firstOrNull { it.trimStart('0').ifEmpty { "0" } == vn }
    }

    /**
     * 同源皮肤组展示代表（纯函数，2026-12-16）：多皮肤拆包（同一包导入出 skinKey
     * 01/02… 多个档案）在美化页签**只显示一行**——激活中的皮肤优先，否则 skinKey 最小者。
     * 皮肤间切换统一走主题配置页的 unit 设置（applyConfigField "unit"），
     * 不再让同一主题在列表里占多行（2026-12-16 用户反馈「既然加了配置就不用分开显示」）。
     */
    fun groupBySource(profiles: List<ThemeProfile>, activeId: String?): List<ThemeProfile> =
        profiles
            .groupBy { it.source }
            .map { (_, group) ->
                group.firstOrNull { it.id == activeId }
                    ?: group.minByOrNull { it.skinKey ?: "\uffff" }
                    ?: group.first()
            }
            .sortedByDescending { it.importedAt }

    /** 同上，激活 id 取自 [BrewThemeManager]（UI 装载用）。 */
    fun groupBySource(profiles: List<ThemeProfile>): List<ThemeProfile> =
        groupBySource(profiles, com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId)

    private fun writeMeta(ctx: Context, profile: ThemeProfile) {
        val dir = File(rootDir(ctx), profile.id)
        dir.mkdirs()
        File(dir, "meta.json").writeText(toMetaJson(profile).toString())
    }

    /** 恢复默认主题：配色回冰蓝；当前壁纸/桌宠若是任何主题包的附带资产则一并卸下（用户自装的保留）。 */
    fun restoreBundleDefault(ctx: Context) {
        val profiles = list(ctx)
        val wallIds = profiles.mapNotNull { it.wallpaperId }.toSet()
        val petIds = profiles.mapNotNull { it.petSkinId }.toSet()
        com.rokidlab.phone.design.theme.BrewThemeManager.restoreDefault()
        if (WallpaperStore.activeWallpaper?.id in wallIds) WallpaperStore.setActive(ctx, null)
        if (PetSkinStore.activeSkin?.id in petIds) PetSkinStore.setActive(ctx, null)
    }

    /**
     * 删除整套主题：主题目录（**多皮肤拆包 = 同源整组**：一次导入拆出的所有皮肤档案
     * 共享同一 source，删除任意一个即整组下架，避免侧栏里残留同包的其他皮肤）+
     * 附带壁纸/立绘（hidden 资产按 id、旧版散落条目按 source 兜底清理）。
     */
    fun removeBundle(ctx: Context, profile: ThemeProfile) {
        WallpaperStore.listAll(ctx)
            .filter { it.source == profile.source || it.id == profile.wallpaperId }
            .forEach { WallpaperStore.remove(ctx, it.id) }
        PetSkinStore.listAllImported(ctx)
            .filter { it.source == profile.source || it.id == profile.petSkinId }
            .forEach { DshPetSkinImporter.uninstall(ctx, it.id) }
        list(ctx).filter { it.source == profile.source }.forEach { remove(ctx, it.id) }
    }

    /** meta.json 解析（纯函数可测）。坏 meta / 槽位不足返回 null，list 会跳过。 */
    fun parseMeta(json: String): ThemeProfile? = try {
        val o = JSONObject(json)
        val colorsJson = o.optJSONObject(KEY_COLORS) ?: return null
        val colors = LinkedHashMap<String, String>()
        for (key in colorsJson.keys()) colors[key] = colorsJson.getString(key)
        if (colors.size < 3 || colors["bg"].isNullOrBlank()) null
        else ThemeProfile(
            id = o.getString(KEY_ID),
            name = o.optString(KEY_NAME),
            source = o.optString(KEY_SOURCE),
            colors = colors,
            // 完整原始 token 集（旧档案没有 → 空表，不判坏）
            tokens = o.optJSONObject(KEY_TOKENS)?.let { tj ->
                val m = LinkedHashMap<String, String>()
                for (key in tj.keys()) m[key] = tj.getString(key)
                m
            } ?: emptyMap(),
            importedAt = o.optLong(KEY_AT, 0L),
            wallpaperId = o.optString(KEY_WALLPAPER_ID).ifBlank { null },
            petSkinId = o.optString(KEY_PET_SKIN_ID).ifBlank { null },
            iconPath = o.optString(KEY_ICON_PATH).ifBlank { null },
            skinKey = o.optString(KEY_SKIN_KEY).ifBlank { null },
            layoutStyle = o.optString(KEY_LAYOUT_STYLE).ifBlank { null },
            backdropPath = o.optString(KEY_BACKDROP_PATH).ifBlank { null },
            backdropLeftPath = o.optString(KEY_BACKDROP_LEFT_PATH).ifBlank { null },
            markPath = o.optString(KEY_MARK_PATH).ifBlank { null },
            heroTitle = o.optString(KEY_HERO_TITLE).ifBlank { null },
            heroSubtitle = o.optString(KEY_HERO_SUBTITLE).ifBlank { null },
            brandTitle = o.optString(KEY_BRAND_TITLE).ifBlank { null },
            brandTag = o.optString(KEY_BRAND_TAG).ifBlank { null },
            bootTitle = o.optString(KEY_BOOT_TITLE).ifBlank { null },
            bootSubtitle = o.optString(KEY_BOOT_SUBTITLE).ifBlank { null },
            bootVoice = o.optString(KEY_BOOT_VOICE).ifBlank { null },
            bootConfirmJa = o.optString(KEY_BOOT_CONFIRM_JA).ifBlank { null },
            bootConfirmEn = o.optString(KEY_BOOT_CONFIRM_EN).ifBlank { null },
            bootConfirmVoice = o.optString(KEY_BOOT_CONFIRM_VOICE).ifBlank { null },
            bootFinalJa = o.optString(KEY_BOOT_FINAL_JA).ifBlank { null },
            bootFinalEn = o.optString(KEY_BOOT_FINAL_EN).ifBlank { null },
            bootFinalVoice = o.optString(KEY_BOOT_FINAL_VOICE).ifBlank { null },
            bootSyncStop = if (o.has(KEY_BOOT_SYNC_STOP)) o.optDouble(KEY_BOOT_SYNC_STOP).takeIf { !it.isNaN() } else null,
            cinemaPath = o.optString(KEY_CINEMA_PATH).ifBlank { null },
            voicePath = o.optString(KEY_VOICE_PATH).ifBlank { null },
            fontsDir = o.optString(KEY_FONTS_DIR).ifBlank { null },
            unitJsonPath = o.optString(KEY_UNIT_JSON_PATH).ifBlank { null },
            splashPath = o.optString(KEY_SPLASH_PATH).ifBlank { null },
            clientPath = o.optString(KEY_CLIENT_PATH).ifBlank { null },
            capabilities = o.optJSONArray(KEY_CAPABILITIES)?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
            } ?: emptyList(),
            palette = o.optString(KEY_PALETTE).ifBlank { null },
            palettes = o.optJSONObject(KEY_PALETTES)?.let { pj ->
                val out = LinkedHashMap<String, Map<String, String>>()
                for (id in pj.keys()) {
                    val obj = pj.optJSONObject(id) ?: continue
                    val slots = LinkedHashMap<String, String>()
                    for (k in obj.keys()) slots[k] = obj.getString(k)
                    if (slots.isNotEmpty()) out[id] = slots
                }
                out
            } ?: emptyMap(),
        )
    } catch (_: Throwable) {
        null
    }

    /** id 白名单：导入器生成的 `dsh-theme-<hex>` 形态。 */
    private fun isSafeId(id: String): Boolean =
        id.length in 1..64 && !id.contains("..") && !id.startsWith(".") &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    private fun toMetaJson(m: ThemeProfile): JSONObject = JSONObject().apply {
        put(KEY_ID, m.id)
        put(KEY_NAME, m.name)
        put(KEY_SOURCE, m.source)
        put(KEY_AT, m.importedAt)
        val colors = JSONObject()
        m.colors.forEach { (k, v) -> colors.put(k, v) }
        put(KEY_COLORS, colors)
        // 完整原始 token 集：空表不写字段（旧档案兼容）
        if (m.tokens.isNotEmpty()) {
            val tokens = JSONObject()
            m.tokens.forEach { (k, v) -> tokens.put(k, v) }
            put(KEY_TOKENS, tokens)
        }
        m.wallpaperId?.let { put(KEY_WALLPAPER_ID, it) }
        m.petSkinId?.let { put(KEY_PET_SKIN_ID, it) }
        m.iconPath?.let { put(KEY_ICON_PATH, it) }
        m.skinKey?.let { put(KEY_SKIN_KEY, it) }
        m.layoutStyle?.let { put(KEY_LAYOUT_STYLE, it) }
        m.backdropPath?.let { put(KEY_BACKDROP_PATH, it) }
        m.backdropLeftPath?.let { put(KEY_BACKDROP_LEFT_PATH, it) }
        m.markPath?.let { put(KEY_MARK_PATH, it) }
        m.heroTitle?.let { put(KEY_HERO_TITLE, it) }
        m.heroSubtitle?.let { put(KEY_HERO_SUBTITLE, it) }
        m.brandTitle?.let { put(KEY_BRAND_TITLE, it) }
        m.brandTag?.let { put(KEY_BRAND_TAG, it) }
        m.bootTitle?.let { put(KEY_BOOT_TITLE, it) }
        m.bootSubtitle?.let { put(KEY_BOOT_SUBTITLE, it) }
        m.bootVoice?.let { put(KEY_BOOT_VOICE, it) }
        m.bootConfirmJa?.let { put(KEY_BOOT_CONFIRM_JA, it) }
        m.bootConfirmEn?.let { put(KEY_BOOT_CONFIRM_EN, it) }
        m.bootConfirmVoice?.let { put(KEY_BOOT_CONFIRM_VOICE, it) }
        m.bootFinalJa?.let { put(KEY_BOOT_FINAL_JA, it) }
        m.bootFinalEn?.let { put(KEY_BOOT_FINAL_EN, it) }
        m.bootFinalVoice?.let { put(KEY_BOOT_FINAL_VOICE, it) }
        m.bootSyncStop?.let { put(KEY_BOOT_SYNC_STOP, it) }
        m.cinemaPath?.let { put(KEY_CINEMA_PATH, it) }
        m.voicePath?.let { put(KEY_VOICE_PATH, it) }
        m.fontsDir?.let { put(KEY_FONTS_DIR, it) }
        m.unitJsonPath?.let { put(KEY_UNIT_JSON_PATH, it) }
        m.splashPath?.let { put(KEY_SPLASH_PATH, it) }
        m.clientPath?.let { put(KEY_CLIENT_PATH, it) }
        if (m.capabilities.isNotEmpty()) put(KEY_CAPABILITIES, JSONArray(m.capabilities))
        m.palette?.let { put(KEY_PALETTE, it) }
        if (m.palettes.isNotEmpty()) {
            val pj = JSONObject()
            m.palettes.forEach { (id, slots) ->
                val sj = JSONObject()
                slots.forEach { (k, v) -> sj.put(k, v) }
                pj.put(id, sj)
            }
            put(KEY_PALETTES, pj)
        }
    }

    private fun readMeta(ctx: Context, themeId: String): ThemeProfile? {
        if (!isSafeId(themeId)) return null
        val dir = File(rootDir(ctx), themeId)
        val f = File(dir, "meta.json")
        if (!f.isFile) return null
        val p = parseMeta(f.readText()) ?: return null
        // 路径安全：meta 里的图片路径必须真在主题自己的目录里（与壁纸通道同款防线，
        // 防 meta 被外部改动指向别处）
        val dirPath = dir.canonicalPath + File.separator
        val pathsOk = listOfNotNull(
            p.iconPath, p.backdropPath, p.backdropLeftPath, p.markPath, p.splashPath, p.clientPath,
        ).all { File(it).canonicalPath.startsWith(dirPath) }
        return if (pathsOk) p else null
    }

    /**
     * 主题图标解码（渲染端专用，2026-11-24 主题图标通道）：SVG 经 androidsvg 按目标边长
     * **contain**（等比缩进目标边内，图标不裁切）栅格化；位图走 inSampleSize 降采样。
     * 解析/解码失败如实返回 null（UI 回落既有样式），不抛。
     */
    fun decodeIcon(path: String, targetPx: Int): Bitmap? {
        return try {
            val f = File(path)
            if (!f.isFile || targetPx <= 0) return null
            val head = f.inputStream().use { it.readNBytes(512) }
            if (WallpaperStore.isSvg(head)) {
                val svg = f.inputStream().use { SVG.getFromInputStream(it) }
                var w = svg.documentWidth
                var h = svg.documentHeight
                if (w <= 0f || h <= 0f) {
                    val vb = svg.documentViewBox
                    if (vb != null) {
                        w = vb.width()
                        h = vb.height()
                    }
                }
                if (w <= 0f || h <= 0f) return null
                val scale = targetPx / maxOf(w, h)
                val bw = (w * scale).toInt().coerceIn(1, targetPx)
                val bh = (h * scale).toInt().coerceIn(1, targetPx)
                val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.scale(scale, scale)
                canvas.drawPicture(svg.renderToPicture(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1)))
                bmp
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
                    sample *= 2
                }
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } catch (t: Throwable) {
            Log.w(TAG, "decodeIcon failed: ${t.message}")
            null
        }
    }

    sealed interface ImportResult {
        data class Ok(val profile: ThemeProfile) : ThemeStore.ImportResult
        data class Fail(val reason: String) : ThemeStore.ImportResult
    }
}
