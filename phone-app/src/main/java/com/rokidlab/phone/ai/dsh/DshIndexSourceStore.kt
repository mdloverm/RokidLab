package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.mcp.McpRegistry
import com.rokidlab.phone.ai.writeTextFileAtomically
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * dsh 插件索引源的持久化 + 准入校验。
 *
 * 对齐 dsh 的 "Manage index sources"：用户添加的是**索引 URL**（指向一份 plugin index JSON），
 * 而不是插件本身。索引是第三方内容（官方原话：只查格式不查声明真假），所以：
 * - URL 校验**只调** [McpRegistry.isUrlAllowed]，不在 UI 另写一份 `startsWith("https")`
 *   ——否则迟早分叉成「输入框放行、加载被拒」；
 * - 额外禁 userinfo 与 `#` fragment（这两类在 dsh 索引里无意义，且 userinfo 容易误导用户以为鉴权有效）；
 * - 加载失败原因原样落盘并在页面展示 [DshIndexSource.lastError]，对应解析器的 jsonPath。
 *
 * 存储格式与 McpServerStore 同款：`{filesDir}/dsh_index_sources.json`，原子写，坏文件按空表处理。
 */
internal object DshIndexSourceStore {
    private const val TAG = "DshIndexSourceStore"
    private const val FILE = "dsh_index_sources.json"

    /**
     * 内置默认源：dsh.so 的安全审计索引（实测 format:1、约 1.5 万插件、必填字段无缺失）。
     * ⚠️ 它是第三方源，只保证「格式可解析」，不保证条目声明为真；安装前确认对话框不可跳过。
     * 用户可像删除其他源一样删掉它——删掉后不再自动加回（见 [resolveLoaded]）。
     */
    const val DEFAULT_SOURCE_URL = "https://cdn.dsh.so/market/index.json"
    val DEFAULT_SOURCES: List<DshIndexSource> = listOf(DshIndexSource(url = DEFAULT_SOURCE_URL))

    /**
     * 纯函数：决定一次 load 的返回值，便于 JVM 单测覆盖三种情形。
     * - 无配置文件（首次进入）→ 种子默认源；
     * - 配置存在但损坏 → 回落默认源（损坏不是用户主动删除）；
     * - 配置存在且解析成功（含用户主动清空）→ 原样尊重，绝不把删掉的默认源加回来。
     */
    internal fun resolveLoaded(fileExists: Boolean, parsed: List<DshIndexSource>?): List<DshIndexSource> =
        if (!fileExists || parsed == null) DEFAULT_SOURCES else parsed

    data class DshIndexSource(
        val url: String,
        val addedAt: Long = 0L,
        val lastError: String? = null,
        val lastLoadedAt: Long = 0L,
    )

    /**
     * 校验索引 URL，返回可读错误；null = 通过。
     * 🚨 与 McpRegistry 同源判定：https 放行、明文 http 仅回环（两份 network_security_config 都允许），
     * 外网 http 在 release 包必挂，必须在入口就拒。
     */
    fun validateSourceUrl(raw: String): String? {
        val url = raw.trim()
        if (url.isBlank()) return "地址不能为空"
        val lower = url.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return "索引地址只支持 http/https"
        }
        val authority = url.substringAfter("://", "").substringBefore('/')
            .substringBefore('?').substringBefore('#')
        if (authority.contains('@')) return "索引地址不能包含 userinfo（用户名:密码@）"
        if (url.contains('#')) return "索引地址不能包含 # fragment"
        if (!McpRegistry.isUrlAllowed(url)) return "只支持 https 地址（明文 http 仅回环地址可用）"
        return null
    }

    private fun fileOf(ctx: Context) = File(ctx.filesDir, FILE)

    /** 读全部源；无配置种子默认源，文件损坏回落默认源，用户主动清空则保持空表。 */
    fun load(ctx: Context): List<DshIndexSource> {
        val f = fileOf(ctx)
        if (!f.isFile) return resolveLoaded(false, null)
        val parsed = runCatching {
            val arr = JSONObject(f.readText()).optJSONArray("sources") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i -> parse(arr.optJSONObject(i)) }
        }.onFailure { Log.w(TAG, "load failed, treating as default source: ${it.message}") }
            .getOrNull()
        return resolveLoaded(true, parsed)
    }

    fun save(ctx: Context, list: List<DshIndexSource>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { arr.put(toJson(it)) }
            writeTextFileAtomically(fileOf(ctx), JSONObject().put("sources", arr).toString())
        }.onFailure { Log.w(TAG, "save failed: ${it.message}") }
    }

    /** 新增或按 url 覆盖；返回更新后的全表。 */
    fun upsert(ctx: Context, src: DshIndexSource): List<DshIndexSource> {
        val next = load(ctx).filterNot { it.url == src.url } + src
        save(ctx, next)
        return next
    }

    fun remove(ctx: Context, url: String): List<DshIndexSource> {
        val next = load(ctx).filterNot { it.url == url }
        save(ctx, next)
        return next
    }

    private fun parse(o: JSONObject?): DshIndexSource? {
        if (o == null) return null
        val url = o.optString("url").takeIf { it.isNotBlank() } ?: return null
        return DshIndexSource(
            url = url,
            addedAt = o.optLong("addedAt", 0L),
            lastError = o.optString("lastError").takeIf { it.isNotBlank() },
            lastLoadedAt = o.optLong("lastLoadedAt", 0L),
        )
    }

    private fun toJson(s: DshIndexSource) = JSONObject()
        .put("url", s.url)
        .put("addedAt", s.addedAt)
        .put("lastError", s.lastError ?: "")
        .put("lastLoadedAt", s.lastLoadedAt)
}
