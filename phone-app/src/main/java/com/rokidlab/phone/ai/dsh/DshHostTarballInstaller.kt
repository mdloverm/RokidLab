package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.platform.ProotShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh **宿主半插件**「tarball 一键装」（P2 产品化第 2 步 B，2026-12-17）。
 *
 * ## 它接的是哪条链路
 * 插件中心识别出宿主半（[PluginClassifier.Target.HOST]）→ 本安装器下载 npm/git 包 →
 * [DshPackageSource] 解包成 tar 条目 → 校验清单/挂载声明/入口 → 原子换入共享盘
 * `Download/Lab/dsh-plugins/<id>`（guest 内 `/mnt/lab/dsh-plugins/<id>`，翻译器只从这个
 * 路径拷工作副本）→ 记台账 [DshHostPluginStore] → 调
 * [DshHostTranslatorRuntime.ensureStarted] 拉起翻译器；成功后该插件的工具与提示词段
 * 由运行时发布进 [DshHostToolRegistry]（默认关、调用仍过审批闸门）。
 *
 * ## 安全边界（与 McpTarballInstaller / DshHostTranslatorRuntime 同款）
 * - **零代码执行**：安装阶段只解包校验字节，不执行包内 JS；JS 只在 proot + Node 的
 *   翻译器里运行，翻译器只绑 127.0.0.1 + 一次性令牌；工具调用仍走审批闸门；
 * - 落盘钳制在共享盘 `dsh-plugins/<id>` 内（canonicalPath 校验防 tar 路径穿越）；
 * - 重装/升级走 [McpTarballInstaller.swapDirectories] 原子换入，失败保留 backup 恢复点；
 * - 单源包体上限沿用 [DshPackageSource]（tar 解压后 96MB），node_modules 里随包分发的
 *   依赖保留（只排除 `.` 开头路径段，同 [McpTarballInstaller.isPackageEntry]）。
 *
 * ## 安装前的硬校验（[validateHostPackage]，纯函数可单测）
 * 1. `dsh.bundle.patch` 必须是包内存在的相对路径 —— 翻译器只按它读 `insert` 挂载行；
 * 2. patch 内容必须含挂载行（空 patch `[]` 的插件如 `dsh-tool-deny` 需要 profile 手动配置
 *    才生效，在 Lab 里装上也没有任何可运行行 ⇒ 如实拒绝，不留下"装了但没工具"的空壳）；
 * 3. 宿主入口（`exports["."]` / `main` / `index.js`）文件必须随包落盘。
 */
internal object DshHostTarballInstaller {

    private const val TAG = "DshHostTarball"
    private const val UA = "RokidLab/6.1 (Android; DshHostTarballInstaller)"

    /** 运行时 SAFE_ID（与 [DshHostTranslatorRuntime] 同口径：会拼进 shell 脚本与路径） */
    private val SAFE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    /** patch 文本里的 insert 挂载行（`- insert:` 或 `insert:` 开头，可带行首空白） */
    private val INSERT_ROW = Regex("""(?m)^\s*-?\s*insert\s*:""")

    sealed interface InstallResult {
        /**
         * [started] = 翻译器是否已拉起（安装落盘与启动解耦：装上但没跑起来要如实告知原因，
         * 而不是把已落盘的包悄悄回滚或假装成功）。
         */
        data class Ok(
            val pluginId: String,
            val name: String,
            val version: String,
            val started: Boolean,
            val startError: String? = null,
        ) : InstallResult

        data class Fail(val reason: String) : InstallResult
    }

    // ── 纯逻辑（可单测）────────────────────────────────────────

    /**
     * 包名 → 稳定插件目录 id（满足运行时 SAFE_ID）。
     * npm scoped 名（`@scope/name`）含 `@`/`/`，不能直接当目录名/脚本参数，所以与
     * [McpTarballInstaller.serverId] 同法取包名哈希（与版本无关，重装覆盖同一目录）。
     */
    fun pluginId(pkgName: String): String =
        "dsh-host-" + pkgName.hashCode().toUInt().toString(16).take(10)

    /** 相对路径安全化：去 `./`、反斜杠归一；空/绝对路径/含 `..` 返回 null。 */
    internal fun safeRel(rel: String?): String? {
        val cleaned = rel?.trim()?.removePrefix("./")?.replace('\\', '/') ?: return null
        if (cleaned.isBlank() || cleaned.startsWith('/') || cleaned.split('/').any { it == ".." }) return null
        return cleaned
    }

    /** patch 文本是否声明了至少一条挂载行（空 patch `[]`/纯注释不算）。 */
    private fun hasMountRows(patchText: String?): Boolean {
        val meaningful = patchText.orEmpty().lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .joinToString("\n")
        if (meaningful.isEmpty() || meaningful == "[]") return false
        return INSERT_ROW.containsMatchIn(meaningful)
    }

    /**
     * 校验解包后的宿主插件能否安装：返回 null = 通过，否则机读失败串
     * （[DshImportErrors] 按子串映射错误码，UI 不直接解析原文）。
     *
     * @param manifest 包根 package.json 原文解析结果
     * @param filePaths 剥掉顶层前缀后的包内文件相对路径集合
     * @param patchText `dsh.bundle.patch` 指向文件的文本（找不到为 null）
     */
    internal fun validateHostPackage(
        manifest: JSONObject,
        filePaths: Set<String>,
        patchText: String?,
    ): String? {
        val patchRaw = manifest.optJSONObject("dsh")
            ?.optJSONObject("bundle")
            ?.opt("patch") as? String
        val patchRel = safeRel(patchRaw) ?: return "no host entry in package"
        if (patchRel !in filePaths) return "host patch file missing in package"
        if (!hasMountRows(patchText)) return "host patch has no mount rows"

        val facts = DshManifest.parse(manifest.toString())
        val entryRel = safeRel(facts?.exports?.get(".") ?: facts?.main ?: "index.js")
            ?: return "no resolvable entry in package.json"
        if (entryRel !in filePaths) return "entry missing in package: $entryRel"
        return null
    }

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 下载 → 解包校验 → 原子换入共享盘 → 记台账 → 拉起翻译器。
     * 失败清 staging；旧包已挪到 backup 时保留 backup（唯一恢复点）。
     * 换入成功但翻译器启动失败 → 返回 [InstallResult.Ok]`(started=false, startError=…)`
     * （包已落盘，下次冷启动会再尝试拉起；不谎报失败也不假装在跑）。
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
            val entries = DshPackageSource.fetchEntries(
                pkgName, version, source, ::stream, McpTarballInstaller::isPackageEntry, onEvent,
            )
            if (entries.isEmpty()) return@runCatching InstallResult.Fail("empty package")
            val root = McpTarballInstaller.commonRoot(entries.map { it.path })
            val manifestEntry = entries.firstOrNull {
                McpTarballInstaller.stripRoot(it.path, root) == "package.json"
            } ?: return@runCatching InstallResult.Fail("no package.json")
            val manifest = runCatching {
                JSONObject(manifestEntry.bytes.toString(Charsets.UTF_8))
            }.getOrNull() ?: return@runCatching InstallResult.Fail("bad package.json")

            // 先剥前缀 + 安全化（tar 条目路径不可信），校验通过才落盘
            val relEntries = ArrayList<Pair<String, TarReader.Entry>>(entries.size)
            for (e in entries) {
                val rel = McpTarballInstaller.stripRoot(e.path, root)
                    ?: return@runCatching InstallResult.Fail("unexpected tar layout")
                val safe = safeRel(rel)
                    ?: return@runCatching InstallResult.Fail("unsafe tar path: ${e.path}")
                relEntries += safe to e
            }
            val filePaths = relEntries.mapTo(HashSet()) { it.first }
            val patchRel = safeRel(
                manifest.optJSONObject("dsh")?.optJSONObject("bundle")?.opt("patch") as? String,
            )
            val patchText = patchRel?.let { p ->
                relEntries.firstOrNull { it.first == p }?.second?.bytes?.toString(Charsets.UTF_8)
            }
            validateHostPackage(manifest, filePaths, patchText)?.let {
                return@runCatching InstallResult.Fail(it)
            }

            val id = pluginId(pkgName)
            val shareRoot = File(ProotShell.shareStatus(ctx).hostPath, DshHostTranslatorRuntime.SHARE_REL)
                .apply { mkdirs() }
            val dir = File(shareRoot, id)
            val stage = File(shareRoot, "$id.stage-${System.nanoTime()}")
            val backup = File(shareRoot, "$id.bak-${System.nanoTime()}")
            var swapped = false
            try {
                if (stage.exists() && !stage.deleteRecursively()) {
                    return@runCatching InstallResult.Fail("clean staging failed")
                }
                if (!stage.mkdirs()) return@runCatching InstallResult.Fail("create staging failed")
                for ((rel, e) in relEntries) {
                    val target = File(stage, rel)
                    // 路径穿越防线：落盘目标必须在 staging 内
                    if (!target.canonicalPath.startsWith(stage.canonicalPath + File.separator)) {
                        return@runCatching InstallResult.Fail("tar path traversal: ${e.path}")
                    }
                    target.parentFile?.mkdirs()
                    target.writeBytes(e.bytes)
                }
                if (!McpTarballInstaller.swapDirectories(stage, dir, backup)) {
                    return@runCatching InstallResult.Fail("replace installed package failed")
                }
                swapped = true

                val pkgVersion = manifest.optString("version").takeIf { it.isNotBlank() } ?: version
                val rec = DshHostPluginStore.Installed(
                    id = id,
                    pkgName = pkgName,
                    name = displayName.ifBlank { pkgName },
                    version = pkgVersion,
                    installedAt = System.currentTimeMillis(),
                )
                DshHostPluginStore.upsert(ctx, rec)
                // 覆盖升级：旧翻译器仍在跑旧 /tmp 工作副本 ⇒ 先停再拉（工作副本每次启动重建）
                DshHostTranslatorRuntime.stop(ctx, id)
                val started = runCatching { DshHostTranslatorRuntime.ensureStarted(ctx, id) }
                val startOk = started.isSuccess
                val startErr = started.exceptionOrNull()?.message
                if (startOk) {
                    Log.i(TAG, "install ok: $pkgName@$pkgVersion id=$id started=true")
                } else {
                    Log.w(TAG, "install ok (not started): $pkgName@$pkgVersion id=$id err=$startErr")
                }
                InstallResult.Ok(id, rec.name, pkgVersion, startOk, startErr)
            } finally {
                if (stage.exists()) stage.deleteRecursively()
                // failure 路径保留 backup —— 它是旧包的唯一恢复点，绝不在这里删。
                if (swapped && backup.exists()) backup.deleteRecursively()
            }
        }.getOrElse { t ->
            Log.w(TAG, "install failed: $pkgName@$version → ${t.message}")
            InstallResult.Fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * 卸载宿主插件：停翻译器（撤下工具/提示词段）→ 删共享盘目录 → 移出台账。
     * 幂等；[pluginId] 不合法直接忽略（防把任意路径拼进删除目标）。
     */
    suspend fun uninstall(ctx: Context, pluginId: String) = withContext(Dispatchers.IO) {
        if (!SAFE_ID.matches(pluginId)) return@withContext
        runCatching { DshHostTranslatorRuntime.stop(ctx, pluginId) }
            .onFailure { Log.w(TAG, "uninstall stop($pluginId) failed: ${it.message}") }
        runCatching {
            val dir = DshHostTranslatorRuntime.pluginDir(ctx, pluginId)
            if (dir.exists()) dir.deleteRecursively()
        }.onFailure { Log.w(TAG, "uninstall delete($pluginId) failed: ${it.message}") }
        DshHostPluginStore.remove(ctx, pluginId)
        Log.i(TAG, "uninstall ok: $pluginId")
    }

    /** 显式 UA（任何 HTTP 请求都不许用默认 UA 裸奔，同 McpTarballInstaller）。 */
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
