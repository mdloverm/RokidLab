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
 * dsh 主题/皮肤插件「主题提取器」（2026-11-24，配色通道；同日三改：文本扫描兜底 + 顺带提取壁纸/立绘）：
 * 把包里的 **CSS 变量** 解析成 Lab 全局色板（见 [CssThemeParser]），落盘 + 立即激活（装完即生效）；
 * 包里的 **背景图资产** 顺带提取进壁纸库（首张激活）、**透明立绘** 顺带收进桌宠造型——
 * 用户预期「主题包 = 换色 + 换背景 + 换桌宠」一装全生效，而不是只有预览。
 *
 * 🚨 边界（与 DshWallpaperImporter 同一条诚实边界）：只解析文本/搬图片文件，不执行包内任何
 * JS/Cordis 代码。形象类皮肤（client-ui-skin）的 UI 需要 webgui 宿主搬不动——
 * 能搬的是**配色 + 图片资产**。
 *
 * 配色来源两级（2026-11-24 三改）：
 * 1. CSS 优先：`.css`/`.scss` 里的 `--x: value`（判定特征：主题包变量动辄几十上百个）；
 * 2. 文本扫描兜底：包内没有 CSS 时，扫 `.js/.cjs/.mjs/.ts/.json/.yml/.yaml/.md/.html/.txt`
 *    里的同款变量模式（如 acid-noir 的 `--an-accent: #hex` 写在 yml/js 里）——
 *    只扫文本不执行，caps：≤32 文件、单文件 512KB、总量 4MB。
 *
 * 合并语义：一个包多个文件时按路径排序逐文件提取，**后文件覆盖前文件**（CSS 级联近似）。
 */
internal object DshThemeImporter {

    private const val TAG = "DshThemeImporter"
    private const val UA = "RokidLab/5.9 (Android; DshThemeImporter)"

    /** 单个 CSS/文本文件解析天花板 */
    const val MAX_CSS_BYTES = 512 * 1024
    /** 单包最多解析的 CSS 文件数 */
    const val MAX_FILES = 16
    /** 文本扫描兜底：最多扫描的文件数 / 总字节 */
    const val MAX_TEXT_FILES = 32
    const val MAX_TEXT_TOTAL_BYTES = 4 * 1024 * 1024
    /** 主题包顺带提取的壁纸张数天花板（整包壁纸通道是 12；主题包背景图通常 1~4 张） */
    const val MAX_WALLPAPERS = 4

    private val CSS_EXTS = listOf(".css", ".scss")
    private val TEXT_EXTS = listOf(".js", ".cjs", ".mjs", ".ts", ".json", ".yml", ".yaml", ".md", ".html", ".txt")
    private val IMAGE_EXTS = listOf(".png", ".webp", ".jpg", ".jpeg")

    /** 流式拉取的条目过滤器：CSS/文本/图片全收（挑选/caps 在 pick 阶段做，可单测） */
    private fun isThemeEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        if (base.length <= 1 || lower.split('/').any { it.startsWith(".") } ||
            "/$lower".contains("/node_modules/")
        ) return false
        return CSS_EXTS.any { base.endsWith(it) } ||
            TEXT_EXTS.any { base.endsWith(it) } ||
            IMAGE_EXTS.any { base.endsWith(it) }
    }

    /** 从 tar 条目里挑出 CSS 候选：大小天花板 + 确定性按路径排序 capped（可单测）。 */
    fun pickCss(entries: List<TarReader.Entry>): List<TarReader.Entry> =
        entries.filter { isCssEntry(it.path) && it.bytes.size in 1..MAX_CSS_BYTES }
            .sortedBy { it.path }
            .take(MAX_FILES)

    private fun isCssEntry(path: String): Boolean {
        val base = path.lowercase().substringAfterLast('/')
        return CSS_EXTS.any { base.endsWith(it) }
    }

    /**
     * 文本扫描兜底候选（纯函数可单测）：文本扩展名 + 单文件 ≤ [MAX_CSS_BYTES]，
     * 按路径排序取前 [MAX_TEXT_FILES] 个且总量 ≤ [MAX_TEXT_TOTAL_BYTES]。
     */
    fun pickTextFiles(entries: List<TarReader.Entry>): List<TarReader.Entry> {
        var total = 0
        return entries.filter { e ->
            val base = e.path.lowercase().substringAfterLast('/')
            TEXT_EXTS.any { base.endsWith(it) } && e.bytes.size in 1..MAX_CSS_BYTES
        }.sortedBy { it.path }
            .take(MAX_TEXT_FILES)
            .filter {
                total += it.bytes.size
                total <= MAX_TEXT_TOTAL_BYTES
            }
    }

    /** 立绘词根（basename 命中即优先）；命中不了兜底取最大的 PNG 候选。 */
    private val PET_ROOTS = listOf("mascot", "rope", "maid", "pet", "char", "figure", "stand", "illust")

    /** README 截图目录（同 DshWallpaperImporter 的排除词：全是误报样板） */
    private val EXCLUDE_DIR_WORDS = listOf(
        "previews", "preview", "readme", "about", "doc", "docs", "screenshots", "screenshot",
    )

    /**
     * 立绘挑选（纯函数可单测）：候选 = 图片扩展名 + 字节 32KB..2MB（桌宠渲染上限）
     * + 不在排除目录 + 不与壁纸候选撞图。优先 basename 命中立绘词根（路径序第一个），
     * 兜底取最大的 PNG。没有候选 → null（主题包不一定带立绘）。
     */
    fun pickPetIllustration(entries: List<TarReader.Entry>, excludePaths: Set<String> = emptySet()): TarReader.Entry? {
        val candidates = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                lower.split('/').none { seg -> EXCLUDE_DIR_WORDS.any { seg == it } } &&
                IMAGE_EXTS.any { base.endsWith(it) } &&
                e.bytes.size in 32 * 1024..PetSkinStore.MAX_IMAGE_BYTES &&
                e.path !in excludePaths
        }
        if (candidates.isEmpty()) return null
        val named = candidates.filter { e ->
            val base = e.path.substringAfterLast('/').lowercase()
            PET_ROOTS.any { base.contains(it) }
        }.minByOrNull { it.path }
        return named ?: candidates.filter { it.path.lowercase().substringAfterLast('/').endsWith(".png") }
            .maxByOrNull { it.bytes.size }
    }

    /**
     * 从 npm/git 提取主题并落盘，立即激活（BrewThemeManager.applyCustomTheme）；
     * 成功后顺带提取壁纸（≤[MAX_WALLPAPERS] 张，首张激活）与立绘（≤1 张，激活）。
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
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isThemeEntry)
            // ── 1) 配色：CSS 优先 → 文本扫描兜底（多文件合并，路径序，后文件覆盖前文件）──
            val cssVars = LinkedHashMap<String, String>()
            pickCss(entries).forEach { e ->
                CssThemeParser.extractVars(e.bytes.toString(Charsets.UTF_8)).forEach { (k, v) -> cssVars[k] = v }
            }
            val mapped = CssThemeParser.mapTheme(cssVars)?.takeIf { it.matched >= 2 }
                ?: run {
                    val textVars = LinkedHashMap<String, String>()
                    pickTextFiles(entries).forEach { e ->
                        CssThemeParser.extractVars(e.bytes.toString(Charsets.UTF_8)).forEach { (k, v) -> textVars[k] = v }
                    }
                    CssThemeParser.mapTheme(textVars)?.takeIf { it.matched >= 2 }
                }
                ?: return@runCatching ThemeImportResult.Fail("no recognizable theme variables")
            val sourceTag = "$pkgName@$version"
            val id = "dsh-theme-" + sourceTag.hashCode().toUInt().toString(16).take(10)
            val profile = ThemeProfile(
                id = id,
                name = displayName.ifBlank { pkgName },
                source = sourceTag,
                colors = mapped.slots,
                importedAt = System.currentTimeMillis(),
            )
            val themeName = when (val r = ThemeStore.saveImported(ctx, profile)) {
                is ThemeStore.ImportResult.Ok -> {
                    // 用户预期：装完即生效——立即激活为全局配色
                    BrewThemeManager.applyCustomTheme(profile.id, profile.name, profile.colors)
                    profile.name
                }
                is ThemeStore.ImportResult.Fail -> return@runCatching ThemeImportResult.Fail(r.reason)
            }
            // ── 2) 顺带提取背景图 → 壁纸库（首张激活，与壁纸包行为一致）──
            var wallpaperCount = 0
            val wallPicks = DshWallpaperImporter.pickWallpapers(entries).take(MAX_WALLPAPERS)
            if (wallPicks.isNotEmpty()) {
                val idBase = "dsh-wall-" + sourceTag.hashCode().toUInt().toString(16).take(10)
                wallPicks.forEachIndexed { i, entry ->
                    val meta = Wallpaper(
                        id = if (wallPicks.size == 1) idBase else "$idBase-$i",
                        name = themeName + if (wallPicks.size > 1) " · ${i + 1}" else "",
                        source = sourceTag,
                        imagePath = "",
                        importedAt = System.currentTimeMillis(),
                    )
                    when (val r = WallpaperStore.saveImported(ctx, meta, entry.bytes)) {
                        is WallpaperStore.ImportResult.Ok -> {
                            if (wallpaperCount == 0) WallpaperStore.setActive(ctx, meta.id)
                            wallpaperCount++
                        }
                        is WallpaperStore.ImportResult.Fail -> Log.w(TAG, "wallpaper save failed: ${r.reason}")
                    }
                }
            }
            // ── 3) 顺带提取立绘 → 桌宠造型（挑 1 张，装完即换装）──
            var petSkinName: String? = null
            pickPetIllustration(entries, wallPicks.map { it.path }.toSet())?.let { illu ->
                val meta = PetSkin(
                    id = "dsh-pet-" + sourceTag.hashCode().toUInt().toString(16).take(10),
                    name = themeName,
                    source = sourceTag,
                    idlePath = "",
                    busyPath = null,
                    importedAt = System.currentTimeMillis(),
                )
                when (val r = PetSkinStore.saveImported(ctx, meta, illu.bytes, null)) {
                    is PetSkinStore.ImportResult.Ok -> {
                        PetSkinStore.setActive(ctx, r.skin.id)
                        petSkinName = r.skin.name
                    }
                    is PetSkinStore.ImportResult.Fail -> Log.w(TAG, "pet skin save failed: ${r.reason}")
                }
            }
            ThemeImportResult.Ok(themeName, wallpaperCount, petSkinName)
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

/** 主题导入结果：单包一个主题（17 槽位全量），导入即激活；附带顺带提取的壁纸/立绘信息。 */
sealed interface ThemeImportResult {
    data class Ok(
        val name: String,
        /** 顺带提取进壁纸库的张数（0 = 包里没有可用背景图） */
        val wallpaperCount: Int = 0,
        /** 顺带收进桌宠造型的立绘名（null = 包里没有可用立绘） */
        val petSkinName: String? = null,
    ) : ThemeImportResult
    data class Fail(val reason: String) : ThemeImportResult
}
