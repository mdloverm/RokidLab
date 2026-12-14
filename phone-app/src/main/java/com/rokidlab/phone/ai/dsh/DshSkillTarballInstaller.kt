package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.SkillRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * dsh 技能类插件「tarball 直装」（2026-11-22）：插件中心点安装 = 下载 npm/git 包 →
 * 过滤出技能可携带文件（SKILL.md + md 参考手册 + 脚本/数据附件）→ 内存重打包成 zip →
 * 交给 [SkillRegistry.installFromZip] 既有校验管线落盘。
 *
 * 为什么能直装了（推翻早前「只能跳技能页」的结论）：早前理由是「dsh 索引给的是
 * npm/git 坐标，不是可直接下载的 md/zip URL」——但 [DshPackageSource] 早已把
 * npm 坐标（registry tarball）与 git 坐标（codeload commit 直链 + npm 同名兜底）
 * 翻译成 tar 条目（MCP 一键装/桌宠皮肤提取同源管线），缺的只是这层「包 → 技能」的
 * 装配，装配本身就是把 tar 条目过滤后塞回 installFromZip——零新校验逻辑。
 *
 * 安全边界（与 McpTarballInstaller/DshPetSkinImporter 同款）：
 * - 零代码执行：包内文件只当文本读，附件扩展名白名单由 [SkillRegistry.isSkillAssetFile]
 *   把关（脚本最终仍经受管 run_shell 执行，不绕审批闸门）；
 * - tar 路径不可信：顶层前缀剥离后拒绝绝对路径/`..` 穿越（installFromZip 还有第二道）；
 * - 单文件 ≤320KB、总量 ≤1MB（对齐 installFromZip 的 zip 包上限，防超大包吃内存）；
 * - git 来源带 path 时若该子树内有 SKILL.md，只装该子树——不把仓库里其它无关技能一起拖进来；
 * - 包内没有合法 SKILL.md 时如实失败（索引层 SKILL 线索只有 LOW 置信，下载后验真才算数）。
 */
internal object DshSkillTarballInstaller {
    private const val TAG = "DshSkillTarball"

    /** 与 SkillRegistry.installFromZip 的 zip 包上限一致（文本总量，未压缩口径） */
    private const val MAX_TOTAL_BYTES = 1024L * 1024

    /** 与 SkillRegistry.MAX_ENTRY_BYTES 一致：单文件上限，超限条目跳过 */
    private const val MAX_ENTRY_BYTES = 320L * 1024

    sealed class InstallResult {
        /** [installedCount]/[failedCount]：一个 tar 里可能有多套 SKILL.md，如实汇报而非只报首个。 */
        data class Ok(
            val skillName: String,
            val message: String,
            val installedCount: Int = 1,
            val failedCount: Int = 0,
        ) : InstallResult()
        data class Fail(val reason: String) : InstallResult()
    }

    /** tar 条目 → 技能 zip 的纯装配结果（可单测，不碰 Context/网络） */
    internal sealed class PackResult {
        internal data class Ok(val zipBytes: ByteArray) : PackResult()
        internal data class Fail(val reason: String) : PackResult()
    }

    /** fetchEntries 的 keep 过滤：只拉技能可携带文件（目录/其它扩展名不解压驻留） */
    private fun isCarryable(path: String): Boolean =
        SkillRegistry.isSkillAssetFile(path.substringAfterLast('/'))

    // ── 纯装配：tar 条目 → zip 字节 ────────────────────────────

    /**
     * 过滤 + 前缀剥离 + 体积限额后，把技能文件重打包成 zip。
     * 失败 reason 约定（localizeFailReason 按子串映射）：
     * - `empty package`：没拉到任何条目；
     * - `no SKILL.md in package`：包内没有技能入口（不是技能包）；
     * - `skill pack oversize`：文本总量超 1MB。
     */
    internal fun packSkillZip(entries: List<TarReader.Entry>, gitPath: String?): PackResult {
        if (entries.isEmpty()) return PackResult.Fail("empty package")
        val root = McpTarballInstaller.commonRoot(entries.map { it.path })
        val files = LinkedHashMap<String, String>() // 剥离前缀后的相对路径 → 文本
        for (e in entries) {
            if (e.bytes.size > MAX_ENTRY_BYTES) continue // 单文件超限：跳过不驻留
            val rel = McpTarballInstaller.stripRoot(e.path, root)?.replace('\\', '/') ?: continue
            // 路径不可信：绝对路径与 .. 穿越一律丢弃（installFromZip 还有第二道防线）
            val unsafe = rel.startsWith("/") || rel.split('/').any { it == ".." }
            if (unsafe) continue
            if (!SkillRegistry.isSkillAssetFile(rel.substringAfterLast('/'))) continue
            files[rel.trimStart('/')] = String(e.bytes, Charsets.UTF_8)
        }
        if (files.isEmpty()) return PackResult.Fail("no SKILL.md in package")

        // git 来源 path 子树优先：子树内确有技能入口时只装子树，不拖仓库其它技能
        val scoped = if (!gitPath.isNullOrBlank()) {
            val prefix = gitPath.trim('/') + "/"
            val sub = files.filterKeys { it.startsWith(prefix) }
            if (sub.keys.any { it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }) sub else files
        } else {
            files
        }
        val hasEntry = scoped.keys.any { it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }
        if (!hasEntry) return PackResult.Fail("no SKILL.md in package")
        val total = scoped.values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
        if (total > MAX_TOTAL_BYTES) return PackResult.Fail("skill pack oversize")

        return PackResult.Ok(buildZip(scoped))
    }

    /** 把相对路径 → 文本装进内存 zip（entry 名已过安全校验，直接可用） */
    private fun buildZip(files: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, text) in files) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 下载 → 过滤重打包 → installFromZip 落盘（多技能包逐条安装，取首个成功汇报）。
     * 失败时无落盘副作用（installFromZip 失败不写技能目录；下载只是内存态）。
     */
    suspend fun install(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): InstallResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "install start: $pkgName@$version source=$source")
        runCatching {
            val gitPath = (source as? DshPluginIndex.Source.Git)?.path
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isCarryable, onEvent)
            when (val pack = packSkillZip(entries, gitPath)) {
                is PackResult.Fail -> return@runCatching InstallResult.Fail(pack.reason)
                is PackResult.Ok -> {
                    val results = SkillRegistry.installFromZip(ctx, pack.zipBytes)
                    val oks = results.filter { it.success }
                    if (oks.isNotEmpty()) {
                        // P2-F：多技能包只报首个成功会掩盖「装了 1 套、失败 2 套」——
                        // 用户以为什么都装好了，实际技能数量对不上。
                        val failed = results.size - oks.size
                        Log.i(TAG, "install ok: $pkgName@$version → ${oks.first().skillName} (${oks.size}/${results.size} roots)")
                        InstallResult.Ok(oks.first().skillName!!, oks.first().message, oks.size, failed)
                    } else {
                        InstallResult.Fail(results.firstOrNull()?.message ?: "no installable skill")
                    }
                }
            }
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
            setRequestProperty("User-Agent", "RokidLab/1.0")
        }

    /** 已校验状态码的响应流；close 时同步 disconnect。状态码异常先断开再抛。 */
    private fun stream(url: String): java.io.InputStream {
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
