package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * dsh 主题/壁纸插件「壁纸提取器」（2026-11-23，壁纸资产通道 P0）：把包里的**真壁纸图片资产**
 * 提取成 [Wallpaper]（ChatScreen 聊天背景）。
 *
 * 🚨 边界（与 DshPetSkinImporter 同一条诚实边界）：只搬图片文件，不执行包内任何 JS/Cordis 代码。
 *
 * 判定特征（PC 解包 33 包实证，见 docs/dsh-theme-wallpaper-desktop-eval.md）：
 * - 真壁纸包：`assets/<md5>-narrow.webp`（手机竖版）/ `assets/builtin/full-*.webp` /
 *   单张 `background.jpg`/`current.jpg`，单张 0.1~7.5MB；
 * - **必须排除** `previews/`、`readme/`、`about/`、`doc/` 目录——theme-pack 的 17 张
 *   README 截图全在这些目录里，不排除会整包误报；
 * - 小图（<96KB）是图标/装饰素材，不配当壁纸。
 *
 * 挑选优先级：`-narrow`（手机竖版，正中靶心）→ `full-`/`background`/`current`/`-portrait`
 * → 兜底取最大单图。多组素材（如 dsh-arknights-theme 36 组）全收、capped 到
 * [MAX_PER_IMPORT] 张，组内 dedupe 靠 narrow 命名本身唯一。
 */
internal object DshWallpaperImporter {

    private const val TAG = "DshWallpaperImporter"
    private const val UA = "RokidLab/6.1 (Android; DshWallpaperImporter)"

    // ── 纯逻辑：素材挑选（可单测）──────────────────────────────

    // .svg（2026-11-24 用户拍板增强②）：songgrid 等包的背景是 5-17KB 的 SVG 矢量图，
    // 经 WallpaperStore.isSvg 嗅探 + androidsvg 渲染成位图，天然无损缩放
    private val IMAGE_EXT = listOf(".png", ".webp", ".jpg", ".jpeg", ".svg")

    /** README 截图目录（PC 全量解包实证：theme-pack 17 张截图全在这些目录，全是误报样板） */
    private val EXCLUDE_DIR_WORDS = listOf(
        "previews", "preview", "readme", "about", "doc", "docs", "screenshots", "screenshot",
    )

    /** 小于 96KB 的是图标/装饰素材，不配当壁纸（判定特征实证下限 ~100KB） */
    const val MIN_IMAGE_BYTES = 96 * 1024

    /**
     * SVG 的字节下限：SVG 是文本格式，5KB 就能画满整页矢量背景（songgrid 实证
     * celadon.svg 5KB / ink-night.svg 17KB），96KB 位图地板对它无意义；
     * 2KB 以下基本是图标（icon.svg 之类）。
     */
    const val MIN_SVG_BYTES = 2 * 1024

    /** 单次导入张数天花板：36 组的 arknights 包也只收前 12 张，防列表撑爆 */
    const val MAX_PER_IMPORT = 12

    /** 流式拉取的条目过滤器：图片素材（排除截图目录/依赖/隐藏文件） */
    private fun isImageEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        return base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
            !"/$lower".contains("/node_modules/") &&
            lower.split('/').none { seg -> EXCLUDE_DIR_WORDS.any { seg == it || seg == "$it/" } } &&
            IMAGE_EXT.any { base.endsWith(it) }
    }

    /**
     * 图片的真实像素尺寸（挑图分级用）。位图经 `inJustDecodeBounds` 只读边界不解码；
     * SVG 读根元素 viewBox。null = 解不出（损坏数据 / SVG 无 viewBox）。
     */
    data class ImageBounds(val width: Int, val height: Int) {
        /** 竖版（高≥宽）：手机聊天背景的首选形状——横版在 Crop 裁切下两侧全丢。 */
        val isPortrait: Boolean get() = height >= width
    }

    /** 从 SVG 头部解析 viewBox（纯 JVM；viewBox 在根元素属性上，前 2KB 足够）。 */
    internal fun svgViewBoxBounds(bytes: ByteArray): ImageBounds? {
        val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.UTF_8)
        val m = VIEWBOX_RE.find(head) ?: return null
        val n = m.groupValues[1].trim().split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
        if (n.size < 4) return null
        if (n[2] <= 0f || n[3] <= 0f) return null
        return ImageBounds(n[2].toInt(), n[3].toInt())
    }

    private val VIEWBOX_RE = Regex("""viewBox\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /** 生产解码器：位图走 BitmapFactory 边界读，SVG 走 viewBox（解码失败/异常 → null）。 */
    fun decodeBounds(bytes: ByteArray): ImageBounds? = runCatching {
        if (WallpaperStore.isSvg(bytes)) {
            return@runCatching svgViewBoxBounds(bytes)
        }
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) ImageBounds(opts.outWidth, opts.outHeight) else null
    }.getOrNull()

    /** 形状分档序：竖版(0) < 未知(1) < 横版(2)——未知可能是没解出尺寸的竖图，排在横版前。 */
    private fun shapeRank(e: TarReader.Entry, boundsOf: (ByteArray) -> ImageBounds?): Int =
        when (val b = boundsOf(e.bytes)) {
            null -> 1
            else -> if (b.isPortrait) 0 else 2
        }

    /**
     * 从 tar 条目里挑出壁纸候选。确定性规则（同输入同输出，可单测）：
     * 1. 候选 = 图片扩展名 + 大小在 [MIN_IMAGE_BYTES]..[WallpaperStore.MAX_IMAGE_BYTES]
     *    + 不在排除目录 + 路径段不以 . 开头 + 无 node_modules；
     * 2. 优先 `-narrow`（手机竖版）→ 其次 `full-`/`background*`/`current*`/`-portrait`
     *    → 兜底：形状最优（竖版 > 未知 > 横版）中最大单图；
     * 3. 每档内按「形状分档 → 路径」确定性排序、capped [MAX_PER_IMPORT]；
     * 4. 形状来自 [boundsOf]（真实宽高），文件名特征仍是第一优先——命名明确的横版
     *    （如 `full-` 全景图）保留原有语义，只在同档内被竖版排前。
     */
    fun pickWallpapers(
        entries: List<TarReader.Entry>,
        boundsOf: (ByteArray) -> ImageBounds?,
    ): List<TarReader.Entry> {
        val candidates = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                lower.split('/').none { seg -> EXCLUDE_DIR_WORDS.any { seg == it } } &&
                IMAGE_EXT.any { base.endsWith(it) } &&
                // SVG 是文本格式（2KB 就能画满整页矢量背景），位图沿用 96KB 地板
                if (WallpaperStore.isSvg(e.bytes)) {
                    e.bytes.size >= MIN_SVG_BYTES
                } else {
                    e.bytes.size in MIN_IMAGE_BYTES..WallpaperStore.MAX_IMAGE_BYTES
                }
        }
        if (candidates.isEmpty()) return emptyList()
        fun base(e: TarReader.Entry) = e.path.substringAfterLast('/').lowercase()
        fun byShapeThenPath(group: List<TarReader.Entry>) =
            group.sortedWith(compareBy({ shapeRank(it, boundsOf) }, { it.path }))
        val narrow = candidates.filter { base(it).contains("-narrow") }
        if (narrow.isNotEmpty()) return byShapeThenPath(narrow).take(MAX_PER_IMPORT)
        val portrait = candidates.filter {
            val b = base(it)
            b.contains("full-") || b.startsWith("background") || b.startsWith("current") ||
                b.contains("-portrait")
        }
        if (portrait.isNotEmpty()) return byShapeThenPath(portrait).take(MAX_PER_IMPORT)
        // 兜底：形状最优优先，同形状取字节最大（大图信息量大）；仍只有一张
        val best = candidates.minWith(
            compareBy({ shapeRank(it, boundsOf) }, { -it.bytes.size }, { it.path }),
        )
        return listOf(best)
    }

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 从 npm/git 提取壁纸并落盘，首张设为激活聊天背景。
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
    ): WallpaperImportResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "import start: $pkgName@$version source=$source")
        runCatching {
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isImageEntry, onEvent)
            val picks = pickWallpapers(entries, ::decodeBounds)
            if (picks.isEmpty()) return@runCatching WallpaperImportResult.Fail("no usable wallpaper image")
            val sourceTag = "$pkgName@$version"
            val idBase = "dsh-wall-" + sourceTag.hashCode().toUInt().toString(16).take(10)

            var firstName: String? = null
            var saved = 0
            picks.forEachIndexed { i, entry ->
                val meta = Wallpaper(
                    id = if (picks.size == 1) idBase else "$idBase-$i",
                    name = displayName.ifBlank { pkgName } + if (picks.size > 1) " · ${i + 1}" else "",
                    source = sourceTag,
                    imagePath = "",
                    importedAt = System.currentTimeMillis(),
                )
                when (val r = WallpaperStore.saveImported(ctx, meta, entry.bytes)) {
                    is WallpaperStore.ImportResult.Ok -> {
                        if (firstName == null) firstName = r.wallpaper.name
                        saved++
                    }
                    is WallpaperStore.ImportResult.Fail -> Log.w(TAG, "save failed: ${r.reason}")
                }
            }
            if (saved == 0) return@runCatching WallpaperImportResult.Fail("all wallpaper images failed to decode")
            // 2026-12-15 修复：保存成功后清理同 packageName 的旧壁纸
            val sourcePrefix = "$pkgName@"
            val oldOnes = WallpaperStore.list(ctx)
                .filter { it.source.startsWith(sourcePrefix) && !it.id.startsWith(idBase) }
            if (oldOnes.isNotEmpty()) {
                Log.i(TAG, "cleaning ${oldOnes.size} old wallpaper(s) of $pkgName")
                oldOnes.forEach { WallpaperStore.remove(ctx, it.id) }
            }
            // 用户预期：装完即生效——首张设为聊天背景
            WallpaperStore.setActive(ctx, if (picks.size == 1) idBase else "$idBase-0")
            WallpaperImportResult.Ok(saved, firstName.orEmpty())
        }.getOrElse { t ->
            Log.w(TAG, "import failed: $pkgName@$version → ${t.message}")
            WallpaperImportResult.Fail(t.message ?: t.javaClass.simpleName)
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

/** 壁纸导入结果：多张包一次导入（[DshWallpaperImporter.MAX_PER_IMPORT] capped），首张自动激活。 */
sealed interface WallpaperImportResult {
    data class Ok(val count: Int, val firstName: String) : WallpaperImportResult
    data class Fail(val reason: String) : WallpaperImportResult
}
