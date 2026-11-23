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
)

object ThemeStore {

    private const val TAG = "ThemeStore"
    private const val DIR = "dsh_themes"
    private const val KEY_ID = "id"
    private const val KEY_NAME = "name"
    private const val KEY_SOURCE = "source"
    private const val KEY_COLORS = "colors"
    private const val KEY_AT = "importedAt"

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
