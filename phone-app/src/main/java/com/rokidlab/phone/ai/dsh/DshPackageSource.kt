package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * 下载过程事件（2026-11-24 用户反馈「下载进度、出错原因都没显示」——对齐 DSH 官方
 * 安装详情体验：显示当前源、已下载字节、失败原因链）：
 * - [DshDownloadPhase.TRYING]：开始连接某源（source=域名，技术术语可直接展示）；
 * - [DshDownloadPhase.PROGRESS]：tar 流式下载中，bytes=累计原始字节数；
 * - [DshDownloadPhase.FALLBACK]：该源失败（error=原因）落下一个源；
 * - [DshDownloadPhase.DONE]：整体完成。
 */
internal enum class DshDownloadPhase { TRYING, PROGRESS, FALLBACK, DONE }

internal data class DshDownloadEvent(
    val source: String,
    val phase: DshDownloadPhase,
    val bytes: Long = -1L,
    val error: String? = null,
)

/**
 * dsh 插件包「下载源解析」（2026-11-20，修复造型提取 404）：把索引 [DshPluginIndex.Version.source]
 * 翻译成**按序尝试的下载 URL 列表**，并提供两个导入器共用的 tar 条目拉取。
 *
 * 404 的真实根因（真实索引 211 个桌宠插件实测）：
 * - 旧实现无视 source 类型一律拼 npmmirror → 其中 145 个是 git 来源，包名在 npm registry
 *   上根本不存在 → 必 404；
 * - npmmirror 是官方源的镜像，个别新版本未同步（66 个 npm 插件里实测 4 个镜像 404、
 *   官方源 200，如 pet-kit@0.4.2）→ npm 包按「索引声明 registry → npmmirror → 官方源」
 *   确定性降级，npm 目标**只在 HTTP 404 时降级**——镜像缺包是可证明的同步滞后，
 *   不是探测型回退；其余错误（网络断、5xx）原样抛出不重试。
 * - git 来源走 GitHub commit 直链（codeload），**同名 npm 包兜底**——实测部分 git 插件
 *   （如 dsh-desktop-pet）同名发布在 npm；git 目标**任意 IOException 都降级**，因为
 *   国内 GitHub 直链大概率连接失败/超时而非 404。
 * - 大包实测：Live2D 模型类桌宠 tarball 解压后可达 20~190MB，全量驻留内存必 OOM →
 *   流式 + [TarReader.readFiltered] 只保留素材条目，解压总量超 96MB 才拒。
 *
 * 纯逻辑与 IO 分离：URL 解析可单测；[fetchEntries] 只碰 packument + tarball 字节，
 * 沿用两个导入器的诚实边界——零代码执行。
 */
internal object DshPackageSource {

    const val NPM_MIRROR = "https://registry.npmmirror.com"
    const val NPM_OFFICIAL = "https://registry.npmjs.org"

    /**
     * P2-D：packument 里的 `dist.tarball` 来自远端 JSON，不能无条件信任——
     * 一个被篡改/被污染的 registry 可以把它指到内网地址（SSRF）。
     * 只允许 https + 已知 registry 域 + 当前声明源自身，且不接受 userinfo/非标端口。
     */
    private val TARBALL_HOSTS = setOf("registry.npmjs.org", "registry.npmmirror.com")

    internal fun isAllowedTarballUrl(url: String, registryHost: String): Boolean = runCatching {
        val u = java.net.URL(url)
        u.protocol.equals("https", ignoreCase = true) &&
            u.userInfo == null &&
            (u.port == -1 || u.port == 443) &&
            (u.host.lowercase() in TARBALL_HOSTS || u.host.equals(registryHost, ignoreCase = true))
    }.getOrDefault(false)

    /** 字节 cap：packument 1MB / tar 解压后 96MB（T4 放宽 48→96MB：官方 dsh-pet 106 个
     *  webm 解压后 ~67MB，48MB 会拒；实测 190MB 的 Live2D 巨包仍拒） */
    const val MAX_PACKUMENT_BYTES = 1 * 1024 * 1024
    const val MAX_TARBALL_BYTES = 96 * 1024 * 1024

    /**
     * 单源整体时间预算（2026-11-24 用户反馈：git 直链慢速滴流可拖几分钟、忙标志全程被占）：
     * readTimeout=60s 只约束单次 read，数据每 29s 滴一个字节就永不超时。git 直链 90s、
     * npm tarball 240s 预算到点即抛，落 npm 同名包兜底（与 DSH「先探测、失败即换源」同思路）。
     */
    const val GIT_TARBALL_BUDGET_MS = 90_000L
    const val NPM_TARBALL_BUDGET_MS = 240_000L
    /** 进度事件节流：每 256KB 上报一次 */
    private const val PROGRESS_STEP_BYTES = 256L * 1024

    /**
     * jsdelivr gh 代理（2026-11-24 用户拍板增强①）：codeload 被墙的真兜底——实测大陆
     * 网络 api.github.com 可通而 codeload 整站 404（git clone 反而能通），此时 npm
     * 同名包往往不存在（58% 主题包是 git 源）。文件树 API + 按文件 CDN 合成条目。
     */
    const val JSDELIVR_DATA = "https://data.jsdelivr.com/v1/packages/gh"
    const val JSDELIVR_CDN = "https://cdn.jsdelivr.net/gh"
    private const val MAX_JSDELIVR_FILES = 4000
    private const val MAX_JSDELIVR_FILE_BYTES = 16 * 1024 * 1024

    /** HTTP 状态异常：让降级逻辑能精确识别 404，而不是靠 message 字符串匹配。 */
    internal class HttpStatusException(val code: Int, val url: String) : IOException("HTTP $code for $url")

    /** 下载目标类型：git tarball 直链 / jsdelivr 文件树合成 / npm packument 流程 */
    internal enum class TargetKind { GIT_TARBALL, JSDELIVR, NPM }

    /**
     * 下载目标：[url] + [kind]（git tarball 拿到就是 tar.gz；jsdelivr 走文件树 API
     * + 逐文件下载合成条目，[jsdelivrCdnBase]/[jsdelivrRootLabel] 仅供合成用；
     * npm 按 packument JSON → dist.tarball 再下载）。
     */
    internal data class Target(
        val url: String,
        val kind: TargetKind,
        val jsdelivrCdnBase: String? = null,
        val jsdelivrRootLabel: String? = null,
    ) {
        /** 兼容旧判据：git 侧（tarball 直链 + jsdelivr 合成）任意 IOException 可降级 */
        val isGitTarball get() = kind != TargetKind.NPM
    }

    /** npm 包候选：镜像优先（国内快），官方源兜底（镜像同步滞后的可证明补位）。 */
    private fun npmTargets(pkgName: String, version: String, declared: String?): List<Target> {
        val encoded = pkgName.replace("/", "%2F")
        val ver = version.ifBlank { "latest" }
        return listOfNotNull(declared?.trimEnd('/'), NPM_MIRROR, NPM_OFFICIAL)
            .distinct()
            .map { Target("$it/$encoded/$ver", TargetKind.NPM) }
    }

    /**
     * GitHub codeload tarball 直链（免跳转）；只支持 GitHub，其余托管平台返回 null。
     * commit 是索引强制的 40 位 hex，直接当 ref 用。
     */
    fun gitTarballUrl(git: DshPluginIndex.Source.Git): String? {
        val m = Regex("""^https://github\.com/([^/\s]+)/([^/\s]+?)(?:\.git)?/?$""").find(git.url) ?: return null
        return "https://codeload.github.com/${m.groupValues[1]}/${m.groupValues[2]}/tar.gz/${git.commit}"
    }

    /**
     * git 侧目标链（2026-11-24 用户拍板增强①）：
     * codeload commit → codeload HEAD（commit 被 force-push 掉时按仓库默认分支重取，
     * 一次快速 404 的代价；被墙时同样快速失败落兜底）→ **jsdelivr gh 代理合成条目**
     * （codeload 整站被墙的真兜底，按索引强制的 commit 精确取文件树）→ npm 同名包。
     */
    private fun gitTargets(git: DshPluginIndex.Source.Git): List<Target> {
        val direct = gitTarballUrl(git) ?: return emptyList()
        val rest = direct.removePrefix("https://codeload.github.com/")
        val owner = rest.substringBefore('/')
        val repo = rest.substringAfter('/').substringBefore('/')
        val commit = git.commit
        if (commit.isBlank()) return listOf(Target(direct, TargetKind.GIT_TARBALL))
        return listOf(
            Target(direct, TargetKind.GIT_TARBALL),
            Target("https://codeload.github.com/$owner/$repo/tar.gz/HEAD", TargetKind.GIT_TARBALL),
            Target(
                "$JSDELIVR_DATA/$owner/$repo@$commit",
                TargetKind.JSDELIVR,
                jsdelivrCdnBase = "$JSDELIVR_CDN/$owner/$repo@$commit",
                jsdelivrRootLabel = "$repo-${commit.take(7)}",
            ),
        )
    }

    /**
     * 按序尝试的下载目标。
     * - npm 来源：声明 registry → 镜像 → 官方源（版本空取 latest）；
     * - git 来源：codeload commit → codeload HEAD → jsdelivr gh 代理 → **npm 同名包兜底**——
     *   实测 145 个 git 来源桌宠插件里部分同名发布在 npm（如 dsh-desktop-pet），
     *   国内 GitHub 直链不可达时仍可走镜像装上；非 GitHub 托管（gitee 等）时
     *   直链缺席，只剩 npm 兜底。
     */
    fun downloadTargets(pkgName: String, version: String, source: DshPluginIndex.Source?): List<Target> {
        return when (source) {
            is DshPluginIndex.Source.Git ->
                gitTargets(source) + npmTargets(pkgName, version, declared = null)
            else -> npmTargets(
                pkgName,
                version,
                declared = (source as? DshPluginIndex.Source.Npm)?.registry,
            )
        }
    }

    /**
     * 拉取插件包中 [keep] 命中的 tar 条目（流式过滤，未命中条目不驻留内存）。
     * [openStream] 由调用方注入：已做状态码检查的响应流（各自带显式 UA），close 时断开连接。
     *
     * 降级策略（逐源尝试，直到拿全条目或全部失败）：
     * - npm 目标：只在 HTTP 404 降级（镜像同步滞后是可证明的）；
     * - git 目标：**任意 IOException 都降级**——国内 GitHub 直链大概率连接失败/超时
     *   （不是 404），必须落到 npm 同名包兜底，否则 145 个 git 来源桌宠插件全灭。
     *
     * git tar 的顶层前缀是 `<repo>-<sha>/` 而非 npm 的 `package/`——上层素材挑选与
     * package.json 查找必须前缀无关。
     */
    fun fetchEntries(
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        openStream: (String) -> java.io.InputStream,
        keep: (path: String) -> Boolean,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): List<TarReader.Entry> {
        val targets = downloadTargets(pkgName, version, source)
        var lastError: Exception? = null
        for (target in targets) {
            val host = java.net.URL(target.url).host
            try {
                onEvent?.invoke(DshDownloadEvent(host, DshDownloadPhase.TRYING))
                val entries = when (target.kind) {
                    TargetKind.GIT_TARBALL ->
                        readTarCapped(openStream(target.url), keep, GIT_TARBALL_BUDGET_MS) {
                            onEvent?.invoke(DshDownloadEvent(host, DshDownloadPhase.PROGRESS, it))
                        }
                    TargetKind.JSDELIVR -> fetchViaJsdelivr(target, openStream, keep, onEvent)
                    TargetKind.NPM -> {
                        val bytes = readCapped(openStream(target.url), MAX_PACKUMENT_BYTES)
                        val tarball = runCatching {
                            JSONObject(String(bytes, Charsets.UTF_8)).getJSONObject("dist").getString("tarball")
                        }.getOrElse { throw IOException("bad dist.tarball: ${it.message}") }
                        if (!isAllowedTarballUrl(tarball, host)) {
                            throw IOException("disallowed tarball URL: $tarball")
                        }
                        val tarHost = java.net.URL(tarball).host
                        onEvent?.invoke(DshDownloadEvent(tarHost, DshDownloadPhase.TRYING))
                        readTarCapped(openStream(tarball), keep, NPM_TARBALL_BUDGET_MS) {
                            onEvent?.invoke(DshDownloadEvent(tarHost, DshDownloadPhase.PROGRESS, it))
                        }
                    }
                }
                onEvent?.invoke(DshDownloadEvent(host, DshDownloadPhase.DONE))
                return entries
            } catch (e: Exception) {
                val canFallThrough = e is HttpStatusException && e.code == 404 ||
                    (target.kind != TargetKind.NPM && e is IOException)
                if (canFallThrough) {
                    lastError = e
                    onEvent?.invoke(
                        DshDownloadEvent(host, DshDownloadPhase.FALLBACK, error = e.message ?: e.javaClass.simpleName),
                    )
                    continue
                }
                throw e
            }
        }
        throw lastError ?: IOException("all download sources failed")
    }

    /**
     * jsdelivr gh 代理合成 tar 条目（2026-11-24 用户拍板增强①）：codeload 被墙时的
     * 真兜底——实测大陆网络 api.github.com 可通而 codeload 整站 404（git clone 反而
     * 能通），此时 npm 同名包往往不存在（58% 主题包是 git 源）。文件树 API + 按文件
     * CDN 下载，合成与 git tarball 同构的条目列表：顶层前缀 `<repo>-<sha7>/`，
     * 上层前缀无关规则照旧。逐文件 readCapped + 文件数/总量天花板沿用同一套纪律。
     */
    private fun fetchViaJsdelivr(
        target: Target,
        openStream: (String) -> java.io.InputStream,
        keep: (path: String) -> Boolean,
        onEvent: ((DshDownloadEvent) -> Unit)?,
    ): List<TarReader.Entry> {
        val bytes = readCapped(openStream(target.url), MAX_PACKUMENT_BYTES)
        val files = ArrayList<String>()
        walkFiles(JSONObject(String(bytes, Charsets.UTF_8)), "", files)
        // 树为空 = 响应不是合法文件树（ref 不存在时 jsdelivr 返回 404 已在上游抛，
        // 200 却没有 files 是异常响应）——如实失败落下一源，不让 0 条目当"成功"
        if (files.isEmpty()) throw IOException("jsdelivr tree empty: ${target.url}")
        if (files.size > MAX_JSDELIVR_FILES) throw IOException("too many files in repo: ${files.size}")
        val cdnBase = target.jsdelivrCdnBase ?: throw IOException("jsdelivr cdn base missing")
        val rootLabel = target.jsdelivrRootLabel ?: throw IOException("jsdelivr root label missing")
        val out = ArrayList<TarReader.Entry>()
        var total = 0L
        for (rel in files.sorted()) {
            val fullPath = "$rootLabel/$rel"
            if (!keep(fullPath)) continue
            val fb = readCapped(openStream("$cdnBase/$rel"), MAX_JSDELIVR_FILE_BYTES)
            total += fb.size
            if (total > MAX_TARBALL_BYTES) throw IOException("tar too large: >$MAX_TARBALL_BYTES bytes")
            out.add(TarReader.Entry(fullPath, fb))
            onEvent?.invoke(DshDownloadEvent("cdn.jsdelivr.net", DshDownloadPhase.PROGRESS, total))
        }
        return out
    }

    /** jsdelivr 文件树 JSON 递归展开（type=directory 嵌套 files 数组；隐藏文件跳过）。 */
    private fun walkFiles(node: JSONObject, prefix: String, out: MutableList<String>) {
        val arr = node.optJSONArray("files") ?: return
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val name = f.optString("name")
            if (name.isBlank()) continue
            when (f.optString("type")) {
                "directory" -> walkFiles(f, "$prefix$name/", out)
                else -> if (!name.startsWith(".")) out.add("$prefix$name")
            }
        }
    }

    /** 读满最多 [max] 字节；超过即抛（防异常源吃内存）。 */
    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray = input.use {
        val body = it.readNBytes(max + 1)
        if (body.size > max) throw IOException("response too large: ${body.size}")
        body
    }

    /**
     * 解压流式读 tar：边解压边计数，解压后总量超 [MAX_TARBALL_BYTES] 即抛；
     * [budgetMs] 单源整体时间预算（慢速滴流防挂死），每 [PROGRESS_STEP_BYTES] 经
     * [onBytes] 上报累计原始字节（下载进度展示用）。
     */
    private fun readTarCapped(
        raw: java.io.InputStream,
        keep: (path: String) -> Boolean,
        budgetMs: Long,
        onBytes: ((Long) -> Unit)? = null,
    ): List<TarReader.Entry> {
        var count = 0L
        var nextMark = PROGRESS_STEP_BYTES
        val startAt = System.currentTimeMillis()
        val counting = object : java.io.FilterInputStream(raw) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) {
                    count += n
                    if (onBytes != null && count >= nextMark) {
                        nextMark = count + PROGRESS_STEP_BYTES
                        onBytes(count)
                    }
                    if (count > MAX_TARBALL_BYTES) throw IOException("tar too large: >$MAX_TARBALL_BYTES bytes")
                    val elapsed = System.currentTimeMillis() - startAt
                    if (elapsed > budgetMs) throw IOException("download budget exceeded: ${budgetMs / 1000}s")
                }
                return n
            }
            override fun read(): Int {
                val n = super.read()
                if (n >= 0) {
                    count++
                    if (onBytes != null && count >= nextMark) {
                        nextMark = count + PROGRESS_STEP_BYTES
                        onBytes(count)
                    }
                    if (count > MAX_TARBALL_BYTES) throw IOException("tar too large: >$MAX_TARBALL_BYTES bytes")
                    val elapsed = System.currentTimeMillis() - startAt
                    if (elapsed > budgetMs) throw IOException("download budget exceeded: ${budgetMs / 1000}s")
                }
                return n
            }
        }
        GZIPInputStream(counting).use { return TarReader.readFiltered(it, keep) }
    }
}
