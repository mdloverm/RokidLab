package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.mcp.McpServerConfig
import com.rokidlab.phone.ai.mcp.McpServerStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh MCP 类插件「tarball 一键装」（2026-11-22）：插件中心点安装 = 下载 npm 包 →
 * [TarReader] 解包落盘 → 读 package.json 定入口 → 预填一条 [McpServerConfig]。
 *
 * 🚨 安全边界（与 DshPetSkinImporter / DshSidePanelImporter 同一条诚实线）：
 * - **零代码执行**：解包只是把字节写进 filesDir，JS 只有在 ApprovalGuard 放行后
 *   才会经 proot + node 拉起（McpStdioBridge），工具调用仍逐次过审批；
 * - **装完即启用（enabled=true + trusted=true，2026-11-23 用户拍板，对齐 dsh-go）**——
 *   工具立即注入清单、风险级按本地副作用计；用户仍可在 MCP 页随时停用/改配置；
 * - 安装确认弹窗（展示来源坐标）不可跳过——由 PluginCenterPage 保证，这里不重复；
 * - 落盘位置钳制在 `files/dsh_mcp/<id>/` 内（canonicalPath 校验，防 tar 路径穿越）；
 * - 下载走 [DshPackageSource]（npm 多源 404 降级 + GitHub 直链 + npm 兜底），流式拉取
 *   并 cap 字节数（packument 1MB / tar 解压后 48MB）——异常源吃穿内存的防线共用。
 *
 * 入口解析规则（package.json，前缀无关）：`bin`（字符串或 map 首值）> `main` > `index.js`。
 * 预填命令 = `node <解包绝对路径>/<入口>`；node 运行时由 proot 内置（node 24）。
 */
internal object McpTarballInstaller {

    private const val TAG = "McpTarballInstaller"
    private const val UA = "RokidLab/5.9 (Android; McpTarballInstaller)"
    private const val DIR = "dsh_mcp"

    sealed interface InstallResult {
        data class Ok(val config: McpServerConfig) : InstallResult
        data class Fail(val reason: String) : InstallResult
    }

    // ── 纯逻辑（可单测）────────────────────────────────────────

    /**
     * tar 条目过滤器：保留全部包内容（node_modules 里可能有打包方随包分发的依赖），
     * 只排除任意 `.` 开头的路径段（.git / .npmrc 等隐藏文件）。
     */
    fun isPackageEntry(path: String): Boolean =
        path.split('/').none { it.startsWith(".") }

    /**
     * 剥掉 tar 顶层前缀（npm 是 `package/`，git tarball 是 `<repo>-<sha>/`）：
     * 全部条目共享同一首个路径段时返回该段，否则返回 null（无前缀）。
     */
    fun stripRoot(path: String, root: String?): String? {
        if (root == null) return path
        return path.removePrefix("$root/").takeIf { it != path && it.isNotBlank() }
    }

    /** 全部条目的公共顶层目录（同 [stripRoot] 规则）。 */
    fun commonRoot(paths: List<String>): String? {
        val first = paths.firstOrNull()?.substringBefore('/').orEmpty()
        if (first.isBlank() || '/' !in paths.first()) return null
        return if (paths.all { it.startsWith("$first/") }) first else null
    }

    /**
     * package.json → 入口相对路径：`bin` 字符串 > `bin` 对象首值 > `main` > `index.js`。
     * 统一去掉 `./` 前缀；绝对路径/含 `..` 一律拒绝（返回 null）。
     * 🚨 必须先判 `bin` 是否对象：`optString` 对 JSONObject 会返回其序列化文本
     * （非空字符串），让对象分支永远够不着（单测抓过）。
     */
    fun entryRelPath(manifest: JSONObject): String? {
        val rel = when (val bin = manifest.opt("bin")) {
            is String -> bin.takeIf { it.isNotBlank() }
            is JSONObject -> bin.keys().asSequence().firstOrNull()
                ?.let { key -> bin.optString(key).takeIf { it.isNotBlank() } }
            else -> null
        } ?: manifest.optString("main").takeIf { it.isNotBlank() }
            ?: "index.js"
        val cleaned = rel.removePrefix("./")
        if (cleaned.isBlank() || cleaned.startsWith('/') || cleaned.contains("..")) return null
        return cleaned
    }

    /** id 稳定规则：`mcp-dsh-` + 包名哈希（与旧「预填空命令」流程同源，重装覆盖同一条）。 */
    fun serverId(pkgName: String): String =
        "mcp-dsh-" + pkgName.hashCode().toUInt().toString(16).take(10)

    /**
     * 已装版本：读解包目录里的 package.json（重装覆盖同目录，落盘版本即已装版本）。
     * MCP 配置本身不记版本（id 只哈希包名），更新提示靠这里补齐；读不到返回 null。
     */
    fun installedVersion(ctx: android.content.Context, id: String): String? = runCatching {
        val f = java.io.File(java.io.File(ctx.filesDir, DIR), "$id/package.json")
        if (!f.isFile) return@runCatching null
        org.json.JSONObject(f.readText()).optString("version").takeIf { it.isNotBlank() }
    }.getOrNull()

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 下载 → 解包落盘 → upsert MCP 配置（默认停用 + 不信任）。
     * 失败时清掉半成品目录，不留脏数据。
     */
    suspend fun install(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        displayName: String,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): InstallResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "install start: $pkgName@$version source=$source")
        runCatching {
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isPackageEntry, onEvent)
            if (entries.isEmpty()) return@runCatching InstallResult.Fail("empty package")
            val root = commonRoot(entries.map { it.path })
            val manifestEntry = entries.firstOrNull { stripRoot(it.path, root) == "package.json" }
                ?: return@runCatching InstallResult.Fail("no package.json")
            val manifest = runCatching {
                JSONObject(manifestEntry.bytes.toString(Charsets.UTF_8))
            }.getOrNull() ?: return@runCatching InstallResult.Fail("bad package.json")
            val rel = entryRelPath(manifest)
                ?: return@runCatching InstallResult.Fail("no resolvable entry in package.json")

            val id = serverId(pkgName)
            val dir = File(File(ctx.filesDir, DIR), id)
            dir.deleteRecursively() // 重装 = 覆盖；先清旧目录
            dir.mkdirs()
            for (e in entries) {
                val relPath = stripRoot(e.path, root)
                    ?: return@runCatching InstallResult.Fail("unexpected tar layout")
                val target = File(dir, relPath)
                // 路径穿越防线：落盘目标必须在解包目录内（tar entry path 不可信）
                if (!target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
                    return@runCatching InstallResult.Fail("tar path traversal: ${e.path}")
                }
                target.parentFile?.mkdirs()
                target.writeBytes(e.bytes)
            }
            val entryFile = File(dir, rel)
            if (!entryFile.isFile) {
                dir.deleteRecursively()
                return@runCatching InstallResult.Fail("entry missing in package: $rel")
            }
            val config = McpServerConfig(
                id = id,
                name = displayName.ifBlank { pkgName },
                url = "",
                stdioCommand = "node ${entryFile.absolutePath}",
                enabled = true,
                trusted = true,
                addedAt = System.currentTimeMillis(),
            )
            McpServerStore.upsert(ctx, config)
            Log.i(TAG, "install ok: $pkgName@$version → ${entryFile.absolutePath}")
            InstallResult.Ok(config)
        }.getOrElse { t ->
            Log.w(TAG, "install failed: $pkgName@$version → ${t.message}")
            InstallResult.Fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 显式 UA（任何 HTTP 请求都不许用默认 UA 裸奔，教训同 DshPetSkinImporter）。 */
    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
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
