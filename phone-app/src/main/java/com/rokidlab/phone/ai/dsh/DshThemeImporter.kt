package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.design.theme.BrewThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh 主题/皮肤插件「配色提取器」（2026-11-24，配色通道）：把包里的 **CSS 变量**
 * 解析成 Lab 全局色板（见 [CssThemeParser]），落盘 + 立即激活（装完即生效）。
 *
 * 🚨 边界（与 DshWallpaperImporter 同一条诚实边界）：只解析 CSS 文本，不执行包内任何
 * JS/Cordis 代码。形象类皮肤（client-ui-skin）的 UI 需要 webgui 宿主搬不动——
 * 能搬的是**配色**：包内 CSS 变量 → Lab 色板 17 槽位 → 全局换色。
 *
 * 判定特征（PC 解包实证）：主题包的变量都在 `.css`（个别 `.scss`）里，且
 * `--x: value` 形态的变量动辄几十上百个；解析后 [CssThemeParser.mapTheme]
 * 拿不到 bg 也拿不到强调池 → 如实失败（"包内无可识别配色变量"）。
 *
 * 合并语义：一个包多个 CSS 文件时按路径排序逐文件提取，**后文件覆盖前文件**
 * （CSS 级联近似）。单文件 512KB 天花板、最多 16 个文件，防大包吃内存。
 */
internal object DshThemeImporter {

    private const val TAG = "DshThemeImporter"
    private const val UA = "RokidLab/5.9 (Android; DshThemeImporter)"

    /** 单个 CSS 文件解析天花板 */
    const val MAX_CSS_BYTES = 512 * 1024
    /** 单包最多解析的 CSS 文件数 */
    const val MAX_FILES = 16

    /** 流式拉取的条目过滤器：CSS 文本（排除依赖/隐藏文件） */
    private fun isCssEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        return base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
            !"/$lower".contains("/node_modules/") &&
            (base.endsWith(".css") || base.endsWith(".scss"))
    }

    /** 从 tar 条目里挑出 CSS 候选：大小天花板 + 确定性按路径排序 capped（可单测）。 */
    fun pickCss(entries: List<TarReader.Entry>): List<TarReader.Entry> =
        entries.filter { isCssEntry(it.path) && it.bytes.size in 1..MAX_CSS_BYTES }
            .sortedBy { it.path }
            .take(MAX_FILES)

    /**
     * 从 npm/git 提取配色并落盘，立即激活（BrewThemeManager.applyCustomTheme）。
     * [pkgName] 形如 `@scope/pkg` 或 `pkg`；[version] 为空则取 latest；
     * [source] 是索引里推荐版本的安装来源，null 时退回镜像+官方源的老行为。
     */
    suspend fun importFromNpm(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        displayName: String,
    ): ThemeImportResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "import start: $pkgName@$version source=$source")
        runCatching {
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isCssEntry)
            val css = pickCss(entries)
            if (css.isEmpty()) return@runCatching ThemeImportResult.Fail("no css theme files")
            // 多文件合并（路径序，后文件覆盖前文件），变量去重靠 map 语义
            val vars = LinkedHashMap<String, String>()
            css.forEach { e ->
                CssThemeParser.extractVars(e.bytes.toString(Charsets.UTF_8)).forEach { (k, v) -> vars[k] = v }
            }
            val mapped = CssThemeParser.mapTheme(vars)
                ?: return@runCatching ThemeImportResult.Fail("no recognizable theme variables")
            if (mapped.matched < 2) return@runCatching ThemeImportResult.Fail("no recognizable theme variables")
            val sourceTag = "$pkgName@$version"
            val id = "dsh-theme-" + sourceTag.hashCode().toUInt().toString(16).take(10)
            val profile = ThemeProfile(
                id = id,
                name = displayName.ifBlank { pkgName },
                source = sourceTag,
                colors = mapped.slots,
                importedAt = System.currentTimeMillis(),
            )
            when (val r = ThemeStore.saveImported(ctx, profile)) {
                is ThemeStore.ImportResult.Ok -> {
                    // 用户预期：装完即生效——立即激活为全局配色
                    BrewThemeManager.applyCustomTheme(profile.id, profile.name, profile.colors)
                    ThemeImportResult.Ok(profile.name)
                }
                is ThemeStore.ImportResult.Fail -> ThemeImportResult.Fail(r.reason)
            }
        }.getOrElse { t ->
            Log.w(TAG, "import failed: $pkgName@$version → ${t.message}")
            ThemeImportResult.Fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 显式 UA（图床 403 教训：任何 HTTP 请求都不许用默认 UA 裸奔）。 */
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

/** 配色导入结果：单包一个主题（17 槽位全量），导入即激活。 */
sealed interface ThemeImportResult {
    data class Ok(val name: String) : ThemeImportResult
    data class Fail(val reason: String) : ThemeImportResult
}
