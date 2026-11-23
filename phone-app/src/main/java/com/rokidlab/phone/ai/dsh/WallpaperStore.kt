package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File

/**
 * 聊天背景壁纸（2026-11-23，壁纸资产通道 P0）：从 dsh 主题/壁纸插件包提取的**真图片资产**，
 * 用作 ChatScreen 聊天页背景。
 *
 * 数据契约与 [PetSkinStore] 同款纪律：
 * - 目录结构 `files/dsh_wallpapers/<id>/wall.img + meta.json`；
 * - 图片落盘前必须过边界解码校验（确认真图 + 字节天花板），**绝不盲写任意字节**；
 * - meta 里的路径读取时钳制在自身目录内（防 meta 被外部改动指向别处）；
 * - 壁纸是纯展示数据——不参与任何工具判定、不进提示词。
 *
 * 与桌宠皮肤的区别：壁纸**允许大图**（单张可到 8MB、2048px+），渲染端经
 * [decodeScaled] 按屏幕尺寸降采样解码（inSampleSize），不做像素级上限钳制。
 */
data class Wallpaper(
    /** 稳定 id：导入来源包名+版本哈希 + 组内序号 */
    val id: String,
    /** 展示名 */
    val name: String,
    /** 来源描述（pkg@ver），纯展示 */
    val source: String,
    /** 图片文件绝对路径（filesDir 内） */
    val imagePath: String,
    val importedAt: Long,
    /** 主题包附带资产（2026-11-24 用户拍板「一整套只显示一个主题条目」）：不进任何列表，只随主题激活/删除 */
    val hidden: Boolean = false,
)

object WallpaperStore {

    private const val DIR = "dsh_wallpapers"
    private const val PREFS = "dsh_wallpapers"
    private const val KEY_ACTIVE = "active_wallpaper_id"
    private const val KEY_ID = "id"
    private const val KEY_NAME = "name"
    private const val KEY_SOURCE = "source"
    private const val KEY_IMAGE = "image"
    private const val KEY_AT = "importedAt"
    private const val KEY_HIDDEN = "hidden"

    /** 单图字节天花板：壁纸包实测单张 0.1~7.5MB，超过 8MB 的"壁纸"必是别的用途 */
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    /** 当前激活壁纸（null = 默认纯色背景）。导入/切换/删除时刷新。 */
    var activeWallpaper by mutableStateOf<Wallpaper?>(null)
        private set

    fun rootDir(ctx: Context): File = File(ctx.filesDir, DIR)

    /** 装载激活壁纸进 snapshot state（App 冷启动后聊天页 LaunchedEffect 调一次）。 */
    fun loadActive(ctx: Context) {
        val id = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE, null)
        activeWallpaper = id?.let { readMeta(ctx, it) }
    }

    /** 切换激活壁纸；null = 回默认纯色背景。幂等。 */
    fun setActive(ctx: Context, wallpaperId: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE, wallpaperId).apply()
        activeWallpaper = wallpaperId?.let { readMeta(ctx, wallpaperId) }
    }

    /** 列出用户可见壁纸（文件读取走调用方的 IO 线程）。主题包附带的 hidden 资产不进列表。 */
    fun list(ctx: Context): List<Wallpaper> = listAll(ctx).filter { !it.hidden }

    /** 全量列出（含主题包附带的 hidden 资产）：主题删除联动清理用。 */
    fun listAll(ctx: Context): List<Wallpaper> = rootDir(ctx).listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { readMeta(ctx, it.name) }
        .orEmpty()

    /** 导入落盘：先解码校验再写文件，全成功才写 meta.json（半成品不留目录）。 */
    fun saveImported(ctx: Context, meta: Wallpaper, imageBytes: ByteArray): ImportResult {
        val dir = File(rootDir(ctx), meta.id)
        val check = decodeCheck(imageBytes)
        if (check != null) return ImportResult.Fail(check)
        return try {
            dir.mkdirs()
            File(dir, "wall.img").writeBytes(imageBytes)
            val finalMeta = meta.copy(imagePath = File(dir, "wall.img").absolutePath)
            File(dir, "meta.json").writeText(toMetaJson(finalMeta).toString())
            ImportResult.Ok(finalMeta)
        } catch (t: Throwable) {
            // 半成品不留：删掉整个目录，避免下次 list 读到坏 meta
            dir.deleteRecursively()
            ImportResult.Fail(t.message ?: "io error")
        }
    }

    /** 删除壁纸（目录 + 若是激活壁纸则回默认）。幂等。 */
    fun remove(ctx: Context, wallpaperId: String) {
        if (!isSafeId(wallpaperId)) return
        File(rootDir(ctx), wallpaperId).deleteRecursively()
        if (activeWallpaper?.id == wallpaperId) setActive(ctx, null)
    }

    /** meta.json 解析（纯函数可测）。坏 meta 返回 null，list 会跳过。 */
    fun parseMeta(json: String): Wallpaper? = try {
        val o = JSONObject(json)
        val image = o.optString(KEY_IMAGE)
        if (image.isBlank()) null
        else Wallpaper(
            id = o.getString(KEY_ID),
            name = o.optString(KEY_NAME),
            source = o.optString(KEY_SOURCE),
            imagePath = image,
            importedAt = o.optLong(KEY_AT, 0L),
            hidden = o.optBoolean(KEY_HIDDEN, false),
        )
    } catch (_: Throwable) {
        null
    }

    /**
     * 按目标尺寸降采样解码（渲染端专用）：inSampleSize 折半直到**再折一半仍不小于
     * 目标尺寸**为止——保证解码结果 ≥ 屏幕尺寸，交给 ContentScale.Crop 裁切。
     * 5MB jpg 直接全尺寸解码会吃掉几十 MB 堆内存，降采样是硬要求不是优化。
     */
    fun decodeScaled(path: String, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, opts)
    }

    /** id 白名单：导入器生成的 `dsh-wall-<hex>` 形态（含组内序号后缀）。 */
    private fun isSafeId(id: String): Boolean =
        id.length in 1..64 && !id.contains("..") && !id.startsWith(".") &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    private fun toMetaJson(m: Wallpaper): JSONObject = JSONObject().apply {
        put(KEY_ID, m.id)
        put(KEY_NAME, m.name)
        put(KEY_SOURCE, m.source)
        put(KEY_IMAGE, m.imagePath)
        put(KEY_AT, m.importedAt)
        if (m.hidden) put(KEY_HIDDEN, true)
    }

    private fun readMeta(ctx: Context, wallpaperId: String): Wallpaper? {
        if (!isSafeId(wallpaperId)) return null
        val f = File(File(rootDir(ctx), wallpaperId), "meta.json")
        if (!f.isFile) return null
        val wall = parseMeta(f.readText()) ?: return null
        // 路径安全：meta 里的 image 必须真在它自己的目录里（防 meta 被外部改动指向别处）
        val dirPath = File(rootDir(ctx), wallpaperId).canonicalPath + File.separator
        return if (File(wall.imagePath).canonicalPath.startsWith(dirPath)) wall else null
    }

    /** 真图校验：边界解码确认可解码 + 字节天花板。失败返回原因串，通过返回 null。 */
    private fun decodeCheck(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return "empty image"
        if (bytes.size > MAX_IMAGE_BYTES) return "image too large: ${bytes.size}"
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return "not a decodable image"
        return null
    }

    sealed interface ImportResult {
        data class Ok(val wallpaper: Wallpaper) : ImportResult
        data class Fail(val reason: String) : ImportResult
    }
}
