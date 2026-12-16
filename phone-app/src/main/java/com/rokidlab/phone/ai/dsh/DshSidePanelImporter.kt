package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh 侧栏插件导入器（2026-11-20 信息卡 → 2026-11-21 升级为可运行插件面板）：
 * 把 dsh 侧边栏面板插件装进 Lab 快捷面板（插座契约见 LabSlots.kt）。
 *
 * 两级能力（诚实分级，卡片文案会区分）：
 * - **可运行**：插件的 web 客户端（client.js）是 `window.__ModuleLoader__.load({id, factory})`
 *   自包含 bundle——原样落盘（≤12MB），侧栏里 WebView 宿主（DshPluginPanel +
 *   assets/dsh_host）补齐宿主服务后**零改动真实运行**插件面板；
 * - **纯信息卡**：client 缺失/超限/保存失败的兜底——manifest + README 首段 + 插槽指纹，
 *   静态展示 + 主页链接。
 *
 * 下载只碰 registry 的 packument + tarball（或 GitHub tarball 直链），流式拉取并 cap
 * 字节数（packument 1MB / tar 解压后 48MB，解析见 DshPackageSource）。
 */
internal object DshSidePanelImporter {

    private const val TAG = "DshSidePanelImporter"
    private const val UA = "RokidLab/6.1 (Android; DshSidePanelImporter)"

    /** 流式拉取的条目过滤器：只把信息卡需要的文本文件读进内存（模型/图片全丢弃） */
    private fun isInfoEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        return !lower.contains("/node_modules/") && lower.split('/').none { it.startsWith(".") } &&
            (base == "client.js" || base == "package.json" || base == "readme.md" || base == "readme")
    }

    /** client.js 单文件读取上限：超大 JS 通常是打包产物，指纹扫描只需要头部/关键片段 */
    private const val MAX_CLIENT_TEXT_BYTES = 2 * 1024 * 1024

    /**
     * client.js 落盘字节天花板：web 客户端是要在 WebView 宿主里**真实运行**的 bundle
     * （实测 dsh-better-sidebar 1.8MB / dsh-posterflow-ai 0.7MB；12MB 覆盖到极端大包）。
     * 超限不落盘 → 区块降级成纯信息卡（clientPath = null）。
     */
    private const val MAX_CLIENT_SAVE_BYTES = 12 * 1024 * 1024

    /** README 首段提取字符天花板：信息卡是一张卡片，不是全文转载 */
    private const val MAX_INTRO_CHARS = 400

    // ── 纯逻辑（可单测）────────────────────────────────────────

    /** 纯提取结果：不含任何 Android 依赖，组装成 SidePanelSection 在 IO 层做。 */
    internal data class SidePanelExtract(
        val title: String,
        val packageName: String,
        val version: String,
        val description: String?,
        val readmeIntro: String?,
        /** client.js 里检测到的侧栏插槽指纹（如 sidebar.panellist） */
        val slots: List<String>,
        /** 上面 slots 的来源 client.js 路径：落盘必须用同一份，否则声明与运行不一致 */
        val slotClientPath: String? = null,
        val homepage: String?,
        /** 阶段 D（2026-11-24）：package.json 的 dsh.capabilities（沙箱策略输入） */
        val capabilities: List<String> = emptyList(),
    )

    internal sealed interface ExtractResult {
        data class Ok(val extract: SidePanelExtract) : ExtractResult
        data class Fail(val reason: String) : ExtractResult
    }

    /**
     * 从 tar 条目里找 client.js：basename 匹配（`client.js` / `lib/client.js` 都算），
     * 排除 node_modules 与隐藏路径段。没有 client.js 的插件不可能注册侧栏面板。
     */
    fun findClientEntries(entries: List<TarReader.Entry>): List<TarReader.Entry> = entries.filter { e ->
        val lower = e.path.lowercase()
        lower.substringAfterLast('/') == "client.js" &&
            !"/$lower".contains("/node_modules/") &&
            lower.split('/').none { it.startsWith(".") }
    }

    /** 指纹检测（纯文本 contains，零执行）。 */
    fun detectSlots(clientText: String): List<String> {
        val lower = clientText.lowercase()
        return PluginClassifier.SIDEBAR_SLOT_FINGERPRINTS.filter { lower.contains(it) }
    }

    /**
     * README 首个非标题、非空、非装饰行的段落（markdown 轻剥离）。
     * README 常以 `# Title` / 徽章行 / `[link]:` 引用定义开头——这些不是给人看的正文。
     */
    fun readmeIntro(readme: String): String? {
        val paragraph = StringBuilder()
        for (raw in readme.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) {
                // 段落边界：已收集到正文就结束
                if (paragraph.isNotEmpty()) break
                continue
            }
            if (line.startsWith("#") || line.startsWith("!") || line.startsWith("[") ||
                line.startsWith("<") || line.startsWith("|") || line.startsWith("---") ||
                line.startsWith("===") || line.startsWith("![]")
            ) continue
            if (paragraph.isNotEmpty()) paragraph.append(' ')
            paragraph.append(line.trimStart('*', '-', '>', ' ', '`').trim())
            if (paragraph.length >= MAX_INTRO_CHARS) break
        }
        val text = paragraph.toString().trim()
        if (text.isEmpty()) return null
        return if (text.length > MAX_INTRO_CHARS) text.take(MAX_INTRO_CHARS - 1) + "…" else text
    }

    /**
     * 从 tar 条目提取信息卡原料（纯函数，同输入同输出）。
     * 🚨 无插槽指纹 = 不是侧栏面板插件 → Fail，**绝不降级成"随便装个说明卡"**：
     * 侧栏提取器的存在意义就是"只装侧栏插件"，指纹是它的硬门槛。
     */
    fun extract(
        entries: List<TarReader.Entry>,
        fallbackName: String,
    ): ExtractResult {
        val clients = findClientEntries(entries)
        if (clients.isEmpty()) return ExtractResult.Fail("no client.js in package")
        // P2-F：槽位声明必须与实际落盘的是同一份 client.js。旧做法把所有 client 的
        // 指纹并起来，落盘却取路径最浅的一份——声明了 lib/client.js 的槽位，
        // 跑的却是顶层没有该槽位的 client.js ⇒ seat 静默空座。
        val slotEntry = clients.firstOrNull { detectSlots(readTextCapped(it)).isNotEmpty() }
        val slots = slotEntry?.let { detectSlots(readTextCapped(it)) }.orEmpty()
        if (slots.isEmpty()) return ExtractResult.Fail("client.js registers no sidebar slot")

        // npm tar 顶层是 package/，git tar 是 <repo>-<sha>/——前缀无关地找 package.json
        val pkgJsonEntry = entries.firstOrNull { e ->
            val lower = e.path.lowercase()
            lower.substringAfterLast('/') == "package.json" &&
                !"/$lower".contains("/node_modules/") &&
                lower.split('/').none { it.startsWith(".") }
        } ?: return ExtractResult.Fail("no package.json in package")
        val pkg = try {
            JSONObject(readTextCapped(pkgJsonEntry))
        } catch (t: Throwable) {
            return ExtractResult.Fail("bad package.json: ${t.message}")
        }
        val name = pkg.optString("name", fallbackName).ifBlank { fallbackName }
        val version = pkg.optString("version")
        val description = pkg.optString("description").ifBlank { null }
        val homepage = pkg.optString("homepage").ifBlank {
            pkg.optJSONObject("repository")?.optString("url")?.takeIf { it.isNotBlank() }
        }
        val readmeEntry = entries.firstOrNull { e ->
            val base = e.path.substringAfterLast('/').lowercase()
            (base == "readme.md" || base == "readme") && !e.path.lowercase().contains("node_modules")
        }
        val intro = readmeEntry?.let { readmeIntro(readTextCapped(it)) }
        val title = description?.take(40)?.substringBefore('。')?.substringBefore(". ")?.trim()
            ?.takeIf { it.isNotBlank() } ?: name
        return ExtractResult.Ok(
            SidePanelExtract(
                title = title,
                packageName = name,
                version = version,
                description = description,
                readmeIntro = intro?.takeIf { it != description },
                slots = slots,
                slotClientPath = slotEntry?.path,
                homepage = homepage,
                // 阶段 D：能力声明进 Extract → 落盘进 section.json（WebView 沙箱策略的输入）
                capabilities = DshCapabilities.parseFromPackageJson(pkg.toString()),
            ),
        )
    }

    private fun readTextCapped(e: TarReader.Entry): String {
        val bytes = if (e.bytes.size > MAX_CLIENT_TEXT_BYTES) e.bytes.copyOf(MAX_CLIENT_TEXT_BYTES) else e.bytes
        return String(bytes, Charsets.UTF_8)
    }

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 从 npm/git 提取侧栏插件信息卡并落盘。
     * [pkgName] 形如 `@scope/pkg` 或 `pkg`；[version] 为空则取 latest；
     * [source] 是索引里推荐版本的安装来源（npm 自定义 registry / git commit），
     * null 时退回镜像+官方源的老行为。
     * [slotLineLabel]/[noteLine]/[runnableNote] 由调用方用 ctx.getString 传入（本类保持纯逻辑可测）：
     * client.js 成功落盘（面板可运行）时用 [runnableNote]，否则用 [noteLine]。
     */
    suspend fun importFromNpm(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        displayName: String,
        slotLineLabel: (String) -> String,
        noteLine: String,
        runnableNote: String,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): SidePanelSectionStore.ImportResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "import start: $pkgName@$version source=$source")
        runCatching {
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isInfoEntry, onEvent)
            val extract = when (val r = extract(entries, pkgName)) {
                is ExtractResult.Ok -> r.extract
                is ExtractResult.Fail -> return@runCatching SidePanelSectionStore.ImportResult.Fail(r.reason)
            }
            val sectionId = "dsh-side-" + "$pkgName@${extract.version}".hashCode().toUInt().toString(16).take(10)

            // 落盘 web 客户端（2026-11-21 升级：client 是自包含 bundle，可在 Lab 侧栏的
            // WebView 宿主里真实运行；原来只做指纹扫描后丢弃）。多个 client.js 时取路径最浅的
            // （顶层 client.js 优先于 lib/client.js——npm 包入口语义）。超限不存 → 降级信息卡。
            val clientEntry = extract.slotClientPath?.let { p -> entries.firstOrNull { it.path == p } }
                ?: findClientEntries(entries).minByOrNull { it.path.count { c -> c == '/' } }
            val clientBytes = clientEntry?.bytes?.takeIf { it.size in 1..MAX_CLIENT_SAVE_BYTES }
            var clientPath: String? = null
            if (clientBytes != null) {
                val dir = SidePanelSectionStore.rootDir(ctx).resolve(sectionId)
                val f = dir.resolve("client.js")
                runCatching {
                    dir.mkdirs()
                    f.writeBytes(clientBytes)
                    clientPath = f.absolutePath
                }.onFailure { t ->
                    Log.w(TAG, "save client.js failed: ${t.message}")
                    f.delete()
                    clientPath = null
                }
            }
            val lines = buildList {
                extract.description?.let { add(it) }
                extract.readmeIntro?.let { add(it) }
                add(slotLineLabel(extract.slots.joinToString("、")))
                // 可运行与否的两条诚实文案：面板跑得起来 ≠ 静态卡片，用户要能分辨
                add(if (clientPath != null) runnableNote else noteLine)
                extract.homepage?.let { add(it) }
            }
            val section = SidePanelSection(
                id = sectionId,
                title = displayName.ifBlank { extract.title },
                lines = lines,
                source = "${extract.packageName}@${extract.version}",
                homepage = extract.homepage,
                installedAt = System.currentTimeMillis(),
                clientPath = clientPath,
                capabilities = extract.capabilities,
            )
            if (SidePanelSectionStore.save(ctx, section)) {
                // 2026-12-15 修复：更新时清理同 packageName 的旧版本
                // sectionId 由 pkg@ver 的 hash 生成，不同版本有不同 id，直接 save 会叠加。
                // 保存成功后再按 source 前缀（pkgName@）匹配并 remove 旧版本，保存失败不丢旧版。
                val sourcePrefix = "${extract.packageName}@"
                val oldOnes = SidePanelSectionStore.list(ctx)
                    .filter { it.source != null && it.source.startsWith(sourcePrefix) && it.id != sectionId }
                if (oldOnes.isNotEmpty()) {
                    Log.i(TAG, "cleaning ${oldOnes.size} old version(s) of ${extract.packageName}")
                    oldOnes.forEach { SidePanelSectionStore.remove(ctx, it.id) }
                }
                SidePanelSectionStore.ImportResult.Ok(section)
            } else {
                SidePanelSectionStore.ImportResult.Fail("save failed")
            }
        }.getOrElse { t ->
            Log.w(TAG, "import failed: $pkgName@$version → ${t.message}")
            SidePanelSectionStore.ImportResult.Fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 显式 UA（图床 403 教训：任何 HTTP 请求都不许用默认 UA 裸奔）。 */
    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000 // 流式读大包（解压后最高 48MB），读超时放宽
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
