package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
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
    val importedAt: Long,
    /** 附带壁纸 id（hidden 资产，2026-11-24「一整套」：激活主题时随配色一起生效，列表不可见） */
    val wallpaperId: String? = null,
    /** 附带桌宠立绘 id（hidden 资产，同上） */
    val petSkinId: String? = null,
)

object ThemeStore {

    private const val TAG = "ThemeStore"
    private const val DIR = "dsh_themes"
    private const val KEY_ID = "id"
    private const val KEY_NAME = "name"
    private const val KEY_SOURCE = "source"
    private const val KEY_COLORS = "colors"
    private const val KEY_AT = "importedAt"
    private const val KEY_WALLPAPER_ID = "wallpaperId"
    private const val KEY_PET_SKIN_ID = "petSkinId"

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

    /** 激活整套主题：配色 + 附带壁纸/立绘一起生效。 */
    fun activateBundle(ctx: Context, profile: ThemeProfile) {
        com.rokidlab.phone.design.theme.BrewThemeManager.applyCustomTheme(profile.id, profile.name, profile.colors)
        profile.wallpaperId?.let { WallpaperStore.setActive(ctx, it) }
        profile.petSkinId?.let { PetSkinStore.setActive(ctx, it) }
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

    /** 删除整套主题：主题目录 + 附带壁纸/立绘（hidden 资产按 id、旧版散落条目按 source 兜底清理）。 */
    fun removeBundle(ctx: Context, profile: ThemeProfile) {
        WallpaperStore.listAll(ctx)
            .filter { it.source == profile.source || it.id == profile.wallpaperId }
            .forEach { WallpaperStore.remove(ctx, it.id) }
        PetSkinStore.listAllImported(ctx)
            .filter { it.source == profile.source || it.id == profile.petSkinId }
            .forEach { PetSkinStore.remove(ctx, it.id) }
        remove(ctx, profile.id)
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
            importedAt = o.optLong(KEY_AT, 0L),
            wallpaperId = o.optString(KEY_WALLPAPER_ID).ifBlank { null },
            petSkinId = o.optString(KEY_PET_SKIN_ID).ifBlank { null },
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
        m.wallpaperId?.let { put(KEY_WALLPAPER_ID, it) }
        m.petSkinId?.let { put(KEY_PET_SKIN_ID, it) }
    }

    private fun readMeta(ctx: Context, themeId: String): ThemeProfile? {
        if (!isSafeId(themeId)) return null
        val f = File(File(rootDir(ctx), themeId), "meta.json")
        if (!f.isFile) return null
        return parseMeta(f.readText())
    }

    sealed interface ImportResult {
        data class Ok(val profile: ThemeProfile) : ThemeStore.ImportResult
        data class Fail(val reason: String) : ThemeStore.ImportResult
    }
}
