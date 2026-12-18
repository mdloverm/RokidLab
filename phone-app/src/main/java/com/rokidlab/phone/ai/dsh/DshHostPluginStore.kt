package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.writeTextFileAtomically
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * DSH 宿主半插件的**已装台账**（P2 第 2 步 B，2026-12-17）。
 *
 * ## 为什么需要一份台账，而不是扫共享盘
 * 宿主半插件落盘在共享盘 `Download/Lab/dsh-plugins/<id>`（运行时只认这个路径，见
 * [DshHostTranslatorRuntime.pluginDir]），但共享盘的真实路径随「所有文件访问」权限状态
 * 在**公共下载/Lab** 与 **App 私有降级目录**之间切换（[com.rokidlab.phone.platform.ProotShell.shareStatus]）。
 * 若插件中心/冷启动只扫共享盘目录：权限一撤或刚授权，已装状态就"丢件"，冷启动也无法把
 * 已装宿主插件拉起来。台账固定落 `filesDir/dsh_host_plugins.json`：
 *  - 记 `id`（= 共享盘目录名，[DshHostTarballInstaller.pluginId]）、`pkgName`（索引包名，
 *    用于插件中心已装匹配/更新提示）、`name`（显示名）、`version`、`installedAt`；
 *  - 存储格式与 [DshIndexSourceStore] 同款（原子写、坏文件按空表处理）。
 *
 * 纯函数 [parse] / [encode] 零 Android 依赖，JVM 单测直接覆盖。
 */
internal object DshHostPluginStore {

    private const val TAG = "DshHostPluginStore"
    private const val FILE = "dsh_host_plugins.json"

    /** 一条已装宿主插件记录。[id] 即共享盘 `dsh-plugins/<id>` 目录名（满足运行时 SAFE_ID）。 */
    data class Installed(
        val id: String,
        val pkgName: String,
        val name: String,
        val version: String,
        val installedAt: Long = 0L,
    )

    // ── 纯函数（可单测）────────────────────────────────────────

    internal fun parse(json: String?): List<Installed> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONObject(json).optJSONArray("plugins") ?: JSONArray() }.getOrNull()
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> fromJson(arr.optJSONObject(i)) }
    }

    internal fun encode(list: List<Installed>): String {
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        return JSONObject().put("plugins", arr).toString()
    }

    private fun fromJson(o: JSONObject?): Installed? {
        if (o == null) return null
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val pkgName = o.optString("pkgName").takeIf { it.isNotBlank() } ?: return null
        return Installed(
            id = id,
            pkgName = pkgName,
            name = o.optString("name").takeIf { it.isNotBlank() } ?: pkgName,
            version = o.optString("version"),
            installedAt = o.optLong("installedAt", 0L),
        )
    }

    private fun toJson(i: Installed) = JSONObject()
        .put("id", i.id)
        .put("pkgName", i.pkgName)
        .put("name", i.name)
        .put("version", i.version)
        .put("installedAt", i.installedAt)

    // ── 落盘 ──────────────────────────────────────────────────

    private fun fileOf(ctx: Context) = File(ctx.filesDir, FILE)

    fun load(ctx: Context): List<Installed> {
        val f = fileOf(ctx)
        if (!f.isFile) return emptyList()
        return runCatching { parse(f.readText(Charsets.UTF_8)) }
            .onFailure { Log.w(TAG, "load failed: ${it.message}") }
            .getOrDefault(emptyList())
    }

    fun save(ctx: Context, list: List<Installed>) {
        runCatching { writeTextFileAtomically(fileOf(ctx), encode(list)) }
            .onFailure { Log.w(TAG, "save failed: ${it.message}") }
    }

    /** 新增或按 id 覆盖（覆盖更新同一 id，不重复）。 */
    fun upsert(ctx: Context, rec: Installed): List<Installed> {
        val next = load(ctx).filterNot { it.id == rec.id } + rec
        save(ctx, next)
        return next
    }

    fun remove(ctx: Context, id: String): List<Installed> {
        val next = load(ctx).filterNot { it.id == id }
        save(ctx, next)
        return next
    }

    /** 包名 → 已装记录（插件中心已装状态匹配 + 更新提示用；重装同 id 覆盖）。 */
    fun byPkgName(ctx: Context): Map<String, Installed> = load(ctx).associateBy { it.pkgName }
}
