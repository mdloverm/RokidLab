package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh 主题/皮肤插件「主题提取器」（2026-11-24，配色通道；同日三改：文本扫描兜底 + 顺带提取壁纸/立绘）：
 * 把包里的 **CSS 变量** 解析成 Lab 全局色板（见 [CssThemeParser]），落盘 + 立即激活（装完即生效）；
 * 包里的 **背景图资产** 与 **透明立绘** 顺带提取为**隐藏资产**（2026-11-24 用户拍板「一整套」：
 * 主题 = 配色 + 配套壁纸 + 配套桌宠，侧栏/已装里只有一个主题条目，配套资产随主题
 * 激活/删除联动，不在壁纸/桌宠列表单独展示）——用户预期「主题包 = 换色 + 换背景 + 换桌宠」
 * 一装全生效，而不是只有预览。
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
    private const val UA = "RokidLab/6.1 (Android; DshThemeImporter)"

    /** 单个 CSS/文本文件解析天花板 */
    const val MAX_CSS_BYTES = 512 * 1024
    /** 单包最多解析的 CSS 文件数 */
    const val MAX_FILES = 16
    /** 文本扫描兜底：最多扫描的文件数 / 总字节 */
    const val MAX_TEXT_FILES = 32
    const val MAX_TEXT_TOTAL_BYTES = 4 * 1024 * 1024

    private val CSS_EXTS = listOf(".css", ".scss")
    private val TEXT_EXTS = listOf(".js", ".cjs", ".mjs", ".ts", ".json", ".yml", ".yaml", ".md", ".html", ".txt")
    // .svg（2026-11-24 全量审计缺口修复）：songgrid 等包的背景是 SVG 矢量图，
    // 之前上游过滤把它丢掉导致主题通道拿不到背景（壁纸通道有、主题通道没有的怪象）
    private val IMAGE_EXTS = listOf(".png", ".webp", ".jpg", ".jpeg", ".svg")
    // .woff2（2026-11-24 原版开机动画通道）：主题自带字体（EVA Mincho/Condensed）随包提取
    private val FONT_EXTS = listOf(".woff2", ".woff")
    // 音频（2026-12-13 HTML 开屏通道）：Endfield 等主题的开屏音效是独立 mp3
    // （assets/endfield-boot.mp3），之前不在过滤器里导致整个开屏资产都拉不到。
    private val AUDIO_EXTS = listOf(".mp3", ".m4a", ".ogg", ".wav")

    /** 单个流式拉取条目的字节天花板（cinema bundle 实测 629KB、voice 392KB，字体 ~50KB） */
    const val MAX_ENTRY_BYTES = 2 * 1024 * 1024
    /** 开屏音频单文件天花板（通常 100~800KB） */
    private const val MAX_SPLASH_AUDIO_BYTES = 4 * 1024 * 1024
    /** 开屏资产总预算（html/css/图片/字体/音频合计） */
    private const val MAX_SPLASH_TOTAL_BYTES = 12 * 1024 * 1024

    /** 流式拉取的条目过滤器：CSS/文本/图片全收（挑选/caps 在 pick 阶段做，可单测） */
    private fun isThemeEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        if (base.length <= 1 || lower.split('/').any { it.startsWith(".") } ||
            "/$lower".contains("/node_modules/")
        ) return false
        return CSS_EXTS.any { base.endsWith(it) } ||
            TEXT_EXTS.any { base.endsWith(it) } ||
            IMAGE_EXTS.any { base.endsWith(it) } ||
            FONT_EXTS.any { base.endsWith(it) } ||
            AUDIO_EXTS.any { base.endsWith(it) }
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

    /** 主题图标词根（basename 命中即取，路径序第一个）；命中不了不兜底——图标必须名正言顺 */
    private val ICON_ROOTS = listOf("icon", "logo")

    /** 主题图标字节天花板：eva 实测 icon.svg 533B，512KB 顶到头像级大图 */
    const val MAX_ICON_BYTES = 512 * 1024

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
                // 立绘渲染走 BitmapFactory 解码，SVG 不在能力内（壁纸通道才支持）
                !base.endsWith(".svg") &&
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
     * 主题图标挑选（纯函数可单测，2026-11-24 主题图标通道）：候选 = 图片扩展名
     * + basename 命中 icon/logo 词根 + 64B..512KB + 不在排除目录。
     * SVG 允许（运行时经 ThemeStore.decodeIcon 栅格化，与壁纸通道同款能力）。
     * 没命中词根不兜底随便拿图——避免误抓大立绘/截图当图标。没有候选 → null。
     */
    fun pickIcon(entries: List<TarReader.Entry>): TarReader.Entry? {
        return entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                lower.split('/').none { seg -> EXCLUDE_DIR_WORDS.any { it == seg } } &&
                IMAGE_EXTS.any { base.endsWith(it) } &&
                ICON_ROOTS.any { base.contains(it) } &&
                e.bytes.size in 64..MAX_ICON_BYTES
        }.minByOrNull { it.path }
    }

    // ── 多皮肤拆包（2026-11-24 通用机制第一批）─────────────────────────────

    /** 皮肤档案规格（落盘前的中间态）：每个皮肤最终长成一个 ThemeProfile。 */
    internal data class SkinSpec(
        val id: String,
        val skinKey: String?,
        val name: String,
        val colors: Map<String, String>,
        val importedAt: Long,
        val backdropSvg: String?,
        val backdropLeftSvg: String?,
        val markSvg: String?,
        val heroTitle: String? = null,
        val heroSubtitle: String? = null,
        val brandTitle: String? = null,
        val brandTag: String? = null,
        val bootTitle: String? = null,
        val bootSubtitle: String? = null,
        val bootVoice: String? = null,
        // ── 开机 cinema 剧本（2026-11-24 完整复刻 DSH cinema）──
        val bootConfirmJa: String? = null,
        val bootConfirmEn: String? = null,
        val bootConfirmVoice: String? = null,
        val bootFinalJa: String? = null,
        val bootFinalEn: String? = null,
        val bootFinalVoice: String? = null,
        val bootSyncStop: Double? = null,
    )

    /**
     * 皮肤表挑选（纯函数可单测）：候选 = js/cjs/mjs + 单文件 ≤ [SkinTableParser.MAX_FILE_BYTES]
     * + 不在隐藏目录，按路径排序取前 [SkinTableParser.MAX_FILES] 个逐个解析，
     * 首个解析出皮肤表的即用（解析失败如实返回 null → 单主题行为）。
     */
    fun pickSkins(entries: List<TarReader.Entry>): SkinTableParser.Result? {
        val candidates = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            (base.endsWith(".js") || base.endsWith(".cjs") || base.endsWith(".mjs")) &&
                e.bytes.size in 1..SkinTableParser.MAX_FILE_BYTES &&
                lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/")
        }.sortedBy { it.path }.take(SkinTableParser.MAX_FILES)
        for (e in candidates) {
            val r = runCatching { SkinTableParser.parse(e.bytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (r != null && r.hasSkins) return r
        }
        return null
    }

    /**
     * 皮肤 → 档案规格（纯函数可单测）：0 套 = 单档案（既有行为，皮肤字段全空）；
     * ≥1 套时每套皮肤带各自配色（单位色板映射 → 17 槽位，映射不出回落 CSS 提取色）与
     * Q1 同款配色替换后的 SVG。多皮肤才改名/改 id——单皮肤包对外行为不变。
     */
    internal fun skinSpecs(
        baseId: String,
        themeName: String,
        baseSlots: Map<String, String>,
        parsed: SkinTableParser.Result?,
        now: Long,
        skinNameFallback: (key: String) -> String = { it },
    ): List<SkinSpec> {
        val skins = parsed?.skins ?: return listOf(
            SkinSpec(baseId, null, themeName, baseSlots, now, null, null, null),
        )
        return skins.mapIndexed { i, skin ->
            fun themed(svg: String?) = svg?.let { SkinTableParser.applyPalette(it, skin, parsed.defaultHexes) }
            val key = skin.key.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { i.toString() }
            // 展示名：单位中文名（初号机）→ 英文名尾段（UNIT-01）→ 语言包兜底；单皮肤不改名
            val unitName = skin.unitLabelZh
                ?: skin.unitLabelEn?.trim()?.substringAfterLast(' ')
                ?: skinNameFallback(skin.key)
            SkinSpec(
                id = if (skins.size == 1) baseId else "$baseId-$key",
                skinKey = skin.key,
                name = if (skins.size == 1) themeName else "$themeName·$unitName",
                colors = skinSlots(skin, baseSlots),
                importedAt = now - i, // 第一套皮肤排最前（列表按导入时间倒序）
                backdropSvg = themed(skin.backdropSvg),
                backdropLeftSvg = themed(parsed.backdropLeftSvg),
                markSvg = themed(skin.markSvg),
                heroTitle = skin.heroTitle,
                heroSubtitle = skin.heroSubtitle,
                brandTitle = skin.brandTitle,
                brandTag = skin.unitLabelEn,
                bootTitle = skin.bootTitle,
                bootSubtitle = skin.bootSubtitle,
                bootVoice = skin.bootVoice,
                bootConfirmJa = skin.confirmJa,
                bootConfirmEn = skin.confirmEn,
                bootConfirmVoice = skin.confirmVoice,
                bootFinalJa = skin.finalJa,
                bootFinalEn = skin.finalEn,
                bootFinalVoice = skin.finalVoice,
                bootSyncStop = skin.syncStop,
            )
        }
    }

    /**
     * 皮肤单位色板 → Lab 17 槽位（复用 [CssThemeParser.mapTheme] 的词根映射）：
     * 取 bg/panel/border/text + accent/marking/tint/green/warn/red 等语义键喂给映射器
     * （HUD/hudText 等显示性键不喂，避免词根误命中）；映射不出回落 CSS 提取色。
     */
    internal fun skinSlots(skin: SkinTableParser.Skin, baseSlots: Map<String, String>): Map<String, String> {
        val p = skin.palette
        if (!p.containsKey("bg") || !p.containsKey("accent")) return baseSlots
        val vars = buildMap {
            p["bg"]?.let { put("bg", it) }
            p["panel"]?.let { put("panel", it) }
            p["border"]?.let { put("border", it) }
            p["text"]?.let { put("text", it) }
            p["muted"]?.let { put("muted", it) }
            p["accent"]?.let { put("accent", it) }
            p["accentHot"]?.let { put("accent-hot", it) }
            p["marking"]?.let { put("brand", it) }
            p["markingHot"]?.let { put("brand-hot", it) }
            p["tint"]?.let { put("highlight", it) }
            p["green"]?.let { put("info", it) }
            p["warn"]?.let { put("warning", it) }
            p["red"]?.let { put("danger", it) }
        }
        return CssThemeParser.mapTheme(vars)?.slots ?: baseSlots
    }

    /**
     * 从 npm/git 提取主题并落盘，立即激活（BrewThemeManager.applyCustomTheme）；
     * 成功后顺带提取壁纸（取首张）与立绘（≤1 张）作为**隐藏配套资产**（一整套语义）。
     * [pkgName] 形如 `@scope/pkg` 或 `pkg`；[version] 为空则取 latest；
     * [source] 是索引里推荐版本的安装来源，null 时退回镜像+官方源的老行为。
     */
    suspend fun importFromNpm(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        displayName: String,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): ThemeImportResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "import start: $pkgName@$version source=$source")
        // P2-B：一次导入产生的所有副作用都登记在这里，任何失败点统一回滚，
        // 不再留下「隐藏壁纸已落盘 / 档案目录半截 / 主题 meta 没写」的孤儿资产。
        val createdProfileIds = ArrayList<String>()
        val createdAssetDirs = ArrayList<File>()
        var createdWallpaperId: String? = null
        var createdPetSkinId: String? = null
        val assetFailures = ArrayList<String>()
        fun rollback() {
            createdProfileIds.forEach { id -> runCatching { ThemeStore.remove(ctx, id) } }
            createdAssetDirs.forEach { dir -> runCatching { dir.deleteRecursively() } }
            createdWallpaperId?.let { id -> runCatching { WallpaperStore.remove(ctx, id) } }
            createdPetSkinId?.let { id -> runCatching { DshPetSkinImporter.uninstall(ctx, id) } }
            createdProfileIds.clear()
            createdAssetDirs.clear()
            createdWallpaperId = null
            createdPetSkinId = null
        }
        runCatching {
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isThemeEntry, onEvent)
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
            // ── 1.5) 主题兜底（2026-11-24 全量审计拍板）：配色提不出来但包里有壁纸 →
            //    不硬拒，降级为壁纸导入（救回「无配色仅图」类 50 包）；连壁纸都没有才如实拒
            if (mapped == null) {
                ThemeImportFallback.themeBundleOrNull(ctx, entries, pkgName, version, displayName)
                    ?.let { return@runCatching it }
                return@runCatching ThemeImportResult.Fail("no recognizable theme variables")
            }
            val sourceTag = "${DshPluginCenterSupport.prettyPkgName(pkgName)}@$version"
            val id = "dsh-theme-" + sourceTag.hashCode().toUInt().toString(16).take(10)
            val themeName = displayName.ifBlank { pkgName }
            // ── 2) 顺带提取背景图 → 隐藏壁纸（一整套：不进壁纸列表，只随主题激活/删除）──
            val idBase = "dsh-wall-" + sourceTag.hashCode().toUInt().toString(16).take(10)
            var wallpaperId: String? = null
            var wallpaperSrcPath: String? = null
            DshWallpaperImporter.pickWallpapers(entries, DshWallpaperImporter::decodeBounds).firstOrNull()?.let { entry ->
                val meta = Wallpaper(
                    id = idBase,
                    name = themeName,
                    source = sourceTag,
                    imagePath = "",
                    importedAt = System.currentTimeMillis(),
                    hidden = true,
                )
                when (val r = WallpaperStore.saveImported(ctx, meta, entry.bytes)) {
                    is WallpaperStore.ImportResult.Ok -> {
                        wallpaperId = r.wallpaper.id
                        createdWallpaperId = r.wallpaper.id
                        wallpaperSrcPath = entry.path
                    }
                    is WallpaperStore.ImportResult.Fail -> {
                        Log.w(TAG, "wallpaper save failed: ${r.reason}")
                        assetFailures += "wallpaper: ${r.reason}"
                    }
                }
            }
            // ── 3) 顺带提取立绘 → 隐藏桌宠皮肤（同上，一整套）──
            var petSkinId: String? = null
            pickPetIllustration(entries, excludePaths = wallpaperSrcPath?.let { setOf(it) } ?: emptySet())?.let { illu ->
                val meta = PetSkin(
                    id = "dsh-pet-" + sourceTag.hashCode().toUInt().toString(16).take(10),
                    name = themeName,
                    source = sourceTag,
                    idlePath = "",
                    busyPath = null,
                    importedAt = System.currentTimeMillis(),
                    hidden = true,
                )
                when (val r = PetSkinStore.saveImported(ctx, meta, illu.bytes, null)) {
                    is PetSkinStore.ImportResult.Ok -> {
                        petSkinId = r.skin.id
                        createdPetSkinId = r.skin.id
                    }
                    is PetSkinStore.ImportResult.Fail -> {
                        Log.w(TAG, "pet skin save failed: ${r.reason}")
                        assetFailures += "pet skin: ${r.reason}"
                    }
                }
            }
            // ── 3.5) 多皮肤拆包（2026-11-24 通用机制第一批）：脚本源码静态解析皮肤表，
            //    每套皮肤拆独立 ThemeProfile（背景线稿/mark/单位色板随皮肤各自落盘）。
            //    解析不出皮肤表 = 没有这个能力 → 单档案路径与既有行为完全一致 ──
            val parsedSkins = pickSkins(entries)
            val skins = parsedSkins?.skins ?: emptyList()
            val now = System.currentTimeMillis()
            val iconBytes = pickIcon(entries)?.bytes
            val layoutStyle = parsedSkins?.takeIf { it.nervTypography }?.let { "nerv" }
            val specs = skinSpecs(id, themeName, mapped.slots, parsedSkins, now,
                skinNameFallback = { key -> ctx.getString(R.string.dsh_theme_skin_name, key) })

            // ── 3.6) 原版开机动画通道（2026-11-24 用户拍板「必须跑主题自带的动画」）：
            // 包内 three.js 3D 场景 bundle（esbuild 自包含）+ base64 mp3 配音 + woff2 字体。
            // 文件名识别：官方 dsh 用 client.cinema.js / client.voice.js，其他主题可能叫
            // cinema.js / boot.js / startup.js / theme.boot.js / animation.js 等；
            // 加内容启发式兜底——任何 JS bundle 含 THREE.Scene / cinemaBoot / UnitParser 特征就认。
            // unit 数据 + 包 locale 界面文案由 [UnitParser] 静态提取成 unit.json（不执行 JS）。
            // ✅ 2026-12-13 扩展：文件名不再只认 client.cinema.js，Endfield 等主题作者
            // 的命名（cinema.js / boot.js / startup.js / theme.boot.js / animation.js 等）
            // 现在都能识别到，加上内容启发式 three.js bundle 兜底，任何开机动画都不会漏。
            val cinemaNames = listOf(
                "client.cinema.js", "cinema.js", "client.boot.js", "boot.js",
                "boot.animation.js", "startup.js", "theme.boot.js", "theme.cinema.js",
                "animation.js", "client.animation.js", "client.startup.js",
            )
            val voiceNames = listOf(
                "client.voice.js", "voice.js", "client.audio.js", "audio.js",
                "boot.voice.js", "theme.voice.js",
            )
            val isCinemaBundle: (TarReader.Entry) -> Boolean = { e ->
                val base = e.path.substringAfterLast('/')
                if (cinemaNames.any { base.endsWith(it) } && e.bytes.size in 1..MAX_ENTRY_BYTES) true
                else runCatching {
                    val txt = e.bytes.toString(Charsets.US_ASCII)
                    e.bytes.size in 20_000..MAX_ENTRY_BYTES && (
                        txt.contains("THREE.Scene") || txt.contains("three.min.js") ||
                        txt.contains("cinemaBoot") || txt.contains("CinemaBoot") ||
                        txt.contains("client.cinema") || txt.contains("confirmGate") ||
                        txt.contains("bootConfirm") || txt.contains("unit.json") ||
                        (txt.contains("new THREE") && (txt.contains("THREE.WebGLRenderer") || txt.contains("THREE.PerspectiveCamera")))
                    )
                }.getOrDefault(false)
            }
            // 🐛 2026-12-13 诊断日志：打印包里所有 JS 文件名，快速定位作者到底打了什么
            val allJs = entries.filter {
                it.path.substringAfterLast('/').lowercase().endsWith(".js") ||
                it.path.substringAfterLast('/').lowercase().endsWith(".cjs") ||
                it.path.substringAfterLast('/').lowercase().endsWith(".mjs")
            }.sortedBy { it.bytes.size }
            Log.i(TAG, "cinema scan: total=${entries.size} entries, JS=${allJs.size} → ${allJs.joinToString(",") { "${it.path.substringAfterLast('/')}(${it.bytes.size})" }}")
            val cinemaEntry = entries.firstOrNull(isCinemaBundle)
            Log.i(TAG, "cinema result: cinema=${cinemaEntry?.path?.substringAfterLast('/') ?: "none"}, size=${cinemaEntry?.bytes?.size ?: 0}")
            val voiceEntry = entries.firstOrNull { e ->
                val base = e.path.substringAfterLast('/')
                voiceNames.any { base.endsWith(it) } && e.bytes.size in 1..MAX_ENTRY_BYTES
            }
            Log.i(TAG, "voice result: voice=${voiceEntry?.path?.substringAfterLast('/') ?: "none"}")
            val fontEntries = entries.filter { e ->
                val base = e.path.substringAfterLast('/').lowercase()
                base.endsWith(".woff2") || base.endsWith(".woff")
            }.take(6)
            // cinema 文案（gate/skip/confirm 按钮文字）内嵌在 client.js 的平铺语言表里
            // 主题配置页（2026-12-15）：包内客户端 bundle（根 client.js 优先，其次 lib/client.js），
            // 与 cinema/voice bundle 区分；保存后配置页可在 WebView 里渲染主题自己的 settings.section。
            val clientEntry = entries
                .filter {
                    val base = it.path.substringAfterLast('/')
                    base.endsWith("client.js") && !it.path.contains("node_modules/") &&
                        it.bytes.size in 1..MAX_ENTRY_BYTES
                }
                .minByOrNull { it.path.count { c -> c == '/' } }
            val clientJsText = clientEntry?.bytes?.toString(Charsets.UTF_8)
            // 可映射字段：主题自带的配色变体（body.<class> 规则块）静态提取成 Lab 色板
            val themePalettes = clientEntry?.let { e ->
                runCatching { CssThemeParser.extractPalettes(e.bytes.toString(Charsets.UTF_8), cssVars) }
                    .getOrDefault(emptyMap())
            }.orEmpty()
            val themeCapabilities = if (clientEntry != null) DshPetSkinImporter.pickCapabilities(entries) else emptyList()
            if (themePalettes.isNotEmpty()) {
                Log.i(TAG, "theme palettes: ${themePalettes.keys.joinToString(",")}")
            }
            // 14:19：unit 本体会由 boot.html 在 WebView 里从 bundle 闭包自吐，
            // unit.json 退化为只提供 strings（UI 文案）+ 老包兜底。解析失败不再是
            // 「不启用动画」的理由——只要 cinema.js 在，就交给壳去拿 unit。
            val unitJson = cinemaEntry?.let {
                runCatching {
                    UnitParser.buildUnitJson(it.bytes.toString(Charsets.UTF_8), clientJsText)
                }.getOrNull()
            }
            val cinemaOk = cinemaEntry != null

            // ── 3.7) HTML/CSS 开屏通道（2026-12-13）：Endfield 等主题的开屏动画是
            // splash.html + splash.css（+ assets 图片/字体/音频），dsh 桌面端直接把它注入
            // 首帧渲染；这里把 splash.html 同目录的整套资产原样落盘，开机时用 WebView 还原。
            // 与 three.js cinema 通道并存：有 cinema 走 cinema，没有 cinema 但有 splash 走这条。
            val splashEntry = entries.firstOrNull {
                it.path.substringAfterLast('/').equals("splash.html", ignoreCase = true) &&
                    it.bytes.size in 1..MAX_ENTRY_BYTES
            }
            val splashDirPrefix = splashEntry?.let { se ->
                val idx = se.path.lastIndexOf('/')
                if (idx <= 0) "" else se.path.substring(0, idx + 1)
            }.orEmpty()
            val splashBundle = ArrayList<TarReader.Entry>()
            if (splashEntry != null) {
                var total = 0
                entries.sortedBy { it.path }.forEach { e ->
                    if (!e.path.startsWith(splashDirPrefix)) return@forEach
                    val rel = e.path.removePrefix(splashDirPrefix)
                    if (rel.isEmpty() || rel.split('/').any { it.startsWith(".") }) return@forEach
                    val base = rel.lowercase().substringAfterLast('/')
                    val isAudio = AUDIO_EXTS.any { base.endsWith(it) }
                    val extOk = CSS_EXTS.any { base.endsWith(it) } || TEXT_EXTS.any { base.endsWith(it) } ||
                        IMAGE_EXTS.any { base.endsWith(it) } || FONT_EXTS.any { base.endsWith(it) } || isAudio
                    if (!extOk) return@forEach
                    val cap = if (isAudio) MAX_SPLASH_AUDIO_BYTES else MAX_ENTRY_BYTES
                    if (e.bytes.size !in 1..cap) return@forEach
                    if (total + e.bytes.size > MAX_SPLASH_TOTAL_BYTES) return@forEach
                    total += e.bytes.size
                    splashBundle.add(e)
                }
                Log.i(TAG, "splash scan: dir=$splashDirPrefix files=${splashBundle.size} total=${total}B")
            }

            // ── 4) 逐档案落盘（P2-B：staging 写全 → 换入 → meta；任一步失败统一回滚）──
            // 旧写法直接在最终目录里边写边记路径，写一半失败就留下无 meta 的残目录；
            // 隐藏壁纸/立绘更早落盘，主题失败时它们仍留在库里。这里先写 .stage-<id>，
            // 全写成功才 rename 换入，并把所有副作用登记给 rollback()。
            val saved = ArrayList<ThemeProfile>()
            val themeRoot = ThemeStore.rootDir(ctx)
            for (spec in specs) {
                val stage = File(themeRoot, ".stage-" + spec.id)
                if (stage.exists() && !stage.deleteRecursively()) {
                    assetFailures += "stage cleanup: ${spec.id}"
                    continue
                }
                if (!stage.mkdirs()) {
                    assetFailures += "stage mkdir: ${spec.id}"
                    continue
                }
                var iconRel: String? = null
                var backdropRel: String? = null
                var backdropLeftRel: String? = null
                var markRel: String? = null
                var cinemaRel: String? = null
                var voiceRel: String? = null
                var fontsRel: String? = null
                var unitJsonRel: String? = null
                var splashRel: String? = null
                var clientRel: String? = null
                var writeError: String? = null
                try {
                    // 主题配置页 client（与 cinema/voice 分开，原样字节落盘）
                    clientEntry?.let {
                        File(stage, "client.js").writeBytes(it.bytes)
                        clientRel = "client.js"
                    }
                    iconBytes?.let {
                        File(stage, "icon.img").writeBytes(it)
                        iconRel = "icon.img"
                    }
                    spec.backdropSvg?.let {
                        val name = "skin-${spec.skinKey ?: "main"}-backdrop.img"
                        File(stage, name).writeText(it)
                        backdropRel = name
                    }
                    spec.backdropLeftSvg?.let {
                        File(stage, "backdrop-left.img").writeText(it)
                        backdropLeftRel = "backdrop-left.img"
                    }
                    spec.markSvg?.let {
                        val name = "skin-${spec.skinKey ?: "main"}-mark.img"
                        File(stage, name).writeText(it)
                        markRel = name
                    }
                    // 原版开机动画资产（cinema.js/voice.js/fonts/unit.json，每档案一份）
                    if (cinemaOk) {
                        File(stage, "cinema.js").writeBytes(cinemaEntry!!.bytes)
                        cinemaRel = "cinema.js"
                        voiceEntry?.let {
                            File(stage, "voice.js").writeBytes(it.bytes)
                            voiceRel = "voice.js"
                        }
                        val fonts = File(stage, "fonts")
                        fonts.mkdirs()
                        fontEntries.forEach { e -> File(fonts, e.path.substringAfterLast('/')).writeBytes(e.bytes) }
                        if (fontEntries.isNotEmpty()) fontsRel = "fonts"
                        val uj = File(stage, "unit.json")
                        // unitJson 解析失败时写空壳：strings 空、units 空；
                        // unit 本体由 boot.html 从 bundle 闭包自吐，不依赖这里。
                        uj.writeText(unitJson ?: "{\"strings\":{},\"units\":[]}")
                        unitJsonRel = "unit.json"
                    }
                    // HTML/CSS 开屏资产（splash.html + 同目录整套资产）
                    if (splashEntry != null && splashBundle.isNotEmpty()) {
                        val root = File(stage, "splash")
                        val rootCanonical = root.canonicalPath + File.separator
                        splashBundle.forEach { e ->
                            val rel = e.path.removePrefix(splashDirPrefix)
                            val f = File(root, rel)
                            if (!f.canonicalPath.startsWith(rootCanonical)) return@forEach
                            f.parentFile?.mkdirs()
                            f.writeBytes(e.bytes)
                        }
                        val rel = splashEntry.path.removePrefix(splashDirPrefix)
                        if (File(root, rel).isFile) splashRel = "splash/$rel"
                        Log.i(TAG, "splash staged: $splashRel (${splashBundle.size} files)")
                    }
                } catch (t: Throwable) {
                    writeError = t.message ?: t.javaClass.simpleName
                }
                if (writeError != null) {
                    Log.w(TAG, "theme asset stage failed: ${spec.id} → $writeError")
                    assetFailures += "${spec.id}: $writeError"
                    stage.deleteRecursively()
                    continue
                }
                // 换入：旧目录先清，再原子 rename；两者失败都不污染最终目录。
                val target = File(themeRoot, spec.id)
                if ((target.exists() && !target.deleteRecursively()) || !stage.renameTo(target)) {
                    assetFailures += "stage swap: ${spec.id}"
                    stage.deleteRecursively()
                    continue
                }
                createdAssetDirs += target
                fun abs(rel: String?) = rel?.let { File(target, it).absolutePath }
                val profile = ThemeProfile(
                    id = spec.id,
                    name = spec.name,
                    source = sourceTag,
                    colors = spec.colors,
                    // 阶段 A：完整原始 token 集随档案落盘（cssVars 是多文件合并后的最终级联结果）
                    tokens = cssVars,
                    importedAt = spec.importedAt,
                    wallpaperId = wallpaperId,
                    petSkinId = petSkinId,
                    iconPath = abs(iconRel),
                    skinKey = spec.skinKey,
                    layoutStyle = layoutStyle,
                    backdropPath = abs(backdropRel),
                    backdropLeftPath = abs(backdropLeftRel),
                    markPath = abs(markRel),
                    heroTitle = spec.heroTitle,
                    heroSubtitle = spec.heroSubtitle,
                    brandTitle = spec.brandTitle,
                    brandTag = spec.brandTag,
                    bootTitle = spec.bootTitle,
                    bootSubtitle = spec.bootSubtitle,
                    bootVoice = spec.bootVoice,
                    bootConfirmJa = spec.bootConfirmJa,
                    bootConfirmEn = spec.bootConfirmEn,
                    bootConfirmVoice = spec.bootConfirmVoice,
                    bootFinalJa = spec.bootFinalJa,
                    bootFinalEn = spec.bootFinalEn,
                    bootFinalVoice = spec.bootFinalVoice,
                    bootSyncStop = spec.bootSyncStop,
                    cinemaPath = abs(cinemaRel),
                    voicePath = abs(voiceRel),
                    fontsDir = abs(fontsRel),
                    unitJsonPath = abs(unitJsonRel),
                    splashPath = abs(splashRel),
                    clientPath = abs(clientRel),
                    capabilities = if (clientRel != null) themeCapabilities else emptyList(),
                    palettes = themePalettes,
                )
                when (val r = ThemeStore.saveImported(ctx, profile)) {
                    is ThemeStore.ImportResult.Ok -> {
                        saved.add(profile)
                        createdProfileIds += profile.id
                    }
                    is ThemeStore.ImportResult.Fail -> {
                        rollback()
                        return@runCatching ThemeImportResult.Fail(r.reason)
                    }
                }
            }
            if (saved.isEmpty()) {
                rollback()
                return@runCatching ThemeImportResult.Fail(
                    assetFailures.firstOrNull() ?: "no theme profile saved",
                )
            }
            // 装完即生效：激活第一套皮肤（多皮肤时中央图标点击循环切换其余皮肤）
            saved.firstOrNull()?.let { ThemeStore.activateBundle(ctx, it) }
            ThemeImportResult.Ok(themeName, if (wallpaperId != null) 1 else 0,
                petSkinId?.let { themeName }, assetFailures = assetFailures.toList())
        }.getOrElse { t ->
            Log.w(TAG, "import failed: $pkgName@$version → ${t.message}")
            rollback()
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
        /** 非致命的资产级失败清单（如某套 splash 写失败）；主题本体仍可用，但用户可见。 */
        val assetFailures: List<String> = emptyList(),
    ) : ThemeImportResult

    /** 兜底结果（2026-11-24 全量审计拍板）：包内无可识别配色，但壁纸已按壁纸通道语义导入 */
    data class Partial(val wallpaperCount: Int) : ThemeImportResult

    data class Fail(val reason: String) : ThemeImportResult
}

/**
 * 主题兜底导入（2026-11-24 全量审计「无配色仅图」桶，50 包）：配色提不出来但包里有
 * 背景图资产 → 不硬拒，降级为**壁纸通道语义**导入（可见、进壁纸列表、首张激活）。
 * 与一整套语义（hidden 资产）不同：没有主题可联动，壁纸独立存在、用户可自行删除。
 */
internal object ThemeImportFallback {

    private const val TAG = "ThemeImportFallback"

    /** 有壁纸可导入返回 [ThemeImportResult.Partial]，否则 null（调用方如实报 Fail）。 */
    fun themeBundleOrNull(
        ctx: Context,
        entries: List<TarReader.Entry>,
        pkgName: String,
        version: String,
        displayName: String,
    ): ThemeImportResult.Partial? {
        val picks = DshWallpaperImporter.pickWallpapers(entries, DshWallpaperImporter::decodeBounds)
        if (picks.isEmpty()) return null
        val sourceTag = "$pkgName@$version"
        val idBase = "dsh-wall-" + sourceTag.hashCode().toUInt().toString(16).take(10)
        val name = displayName.ifBlank { pkgName }
        var saved = 0
        picks.forEachIndexed { i, entry ->
            val meta = Wallpaper(
                id = if (picks.size == 1) idBase else "$idBase-$i",
                name = name + if (picks.size > 1) " · ${i + 1}" else "",
                source = sourceTag,
                imagePath = "",
                importedAt = System.currentTimeMillis(),
                // hidden 缺省 false：可见，进壁纸列表
            )
            when (val r = WallpaperStore.saveImported(ctx, meta, entry.bytes)) {
                is WallpaperStore.ImportResult.Ok -> saved++
                is WallpaperStore.ImportResult.Fail -> Log.w(TAG, "wallpaper save failed: ${r.reason}")
            }
        }
        if (saved == 0) return null
        // 用户预期：装完即生效——首张设为聊天背景
        WallpaperStore.setActive(ctx, if (picks.size == 1) idBase else "$idBase-0")
        return ThemeImportResult.Partial(saved)
    }
}
