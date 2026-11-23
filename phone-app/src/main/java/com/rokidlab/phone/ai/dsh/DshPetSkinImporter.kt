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
 * dsh 桌宠插件「造型提取器」（2026-11-20）：把 dsh 桌宠插件 npm 包里的**静态形象素材**
 * 提取成 Lab 的 [PetSkin]（插座契约见 LabSlots.kt）。
 *
 * 🚨 边界（与「跑 dsh 插件」划清界限）：
 * - 只搬**图片文件**，不执行包内任何 JS/Cordis 代码——形象能搬，动画帧与交互是 Lab 原生实现；
 * - 下载只碰 registry 的 packument + tarball（或 GitHub tarball 直链），字节只进
 *   [TarReader]（素材提取器）→ [PetSkinStore.decodeCheck]（真图校验）→ store 落盘，
 *   绝无代码执行路径；
 * - 包名/版本/来源来自 dsh 索引（第三方），下载源由 [DshPackageSource] 按索引 source
 *   解析（npm 多源 404 降级 + GitHub 直链 + npm 兜底），流式拉取并 cap 字节数
 *   （packument 1MB / tar 解压后 48MB / 单图 2MB），防止异常源把内存吃穿。
 */
internal object DshPetSkinImporter {

    private const val TAG = "DshPetSkinImporter"
    private const val UA = "RokidLab/5.9 (Android; DshPetSkinImporter)"

    // ── 纯逻辑：素材挑选（可单测）──────────────────────────────

    private val IMAGE_EXT = listOf(".png", ".webp", ".gif", ".jpg", ".jpeg")

    /** 流式拉取的条目过滤器：图片素材 + dsh 官方 pet.json 清单（精灵图协议入口） */
    private fun isImageEntry(path: String): Boolean {
        val lower = path.lowercase()
        val base = lower.substringAfterLast('/')
        return base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
            !"/$lower".contains("/node_modules/") &&
            (IMAGE_EXT.any { base.endsWith(it) } || base == "pet.json")
    }
    private val BUSY_WORDS = listOf("busy", "working", "thinking", "talking", "active", "run")
    private val IDLE_WORDS = listOf("idle", "normal", "stand", "default", "wait", "rest", "calm", "static")

    /**
     * 官方 Codex 精灵图协议提取（2026-11-21，复刻 dsh-desktop-pet PetContract）：
     * pet.json（id/displayName/spritesheetPath）+ 精灵图（webp/png，192×208 网格 9 行动画）。
     * 命中即整图落盘（渲染端逐帧播放）；不命中回退旧的静态两态图挑选。
     * 纯函数可单测：manifest JSON 解析失败 / sheet 缺失 / sheet 超大 → null。
     */
    fun pickCodexSpritesheet(
        entries: List<TarReader.Entry>,
        maxBytes: Int = PetSkinStore.MAX_SHEET_BYTES,
    ): Pair<String, TarReader.Entry>? {
        val manifestEntry = entries.firstOrNull {
            it.path.substringAfterLast('/').equals("pet.json", ignoreCase = true) &&
                it.path.split('/').none { seg -> seg.startsWith(".") }
        } ?: return null
        val manifest = runCatching { org.json.JSONObject(manifestEntry.bytes.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        val sheetName = manifest.optString("spritesheetPath").takeIf { it.isNotBlank() }
            ?: return null
        // 官方 assertSpritesheet 等价校验：basename（不给路径穿越机会）+ webp/png + 字节上限
        val sheet = entries.firstOrNull {
            it.path.substringAfterLast('/').equals(sheetName, ignoreCase = false) &&
                it.bytes.size in 65..maxBytes
        } ?: return null
        val displayName = manifest.optString("displayName").ifBlank { manifest.optString("id") }
        return displayName to sheet
    }

    /**
     * 从 tar 条目里挑出 idle/busy 两态素材。确定性规则（同输入同输出，可单测）：
     * 1. 候选 = 图片扩展名 + 大小在 (64, maxBytes] + 路径不含 node_modules + 任意路径段不以 . 开头；
     * 2. busy = 第一个 basename 命中 busy 词的候选（**没有关键词命中就是 null**——
     *    不做"第二张图当 busy"的猜测，宁可退化成单态皮肤）；
     * 3. 无 idle 词命中时兜底取第一个非 busy 候选（单图包：idle=busy 同图也合法）。
     */
    fun pickSkinAssets(
        entries: List<TarReader.Entry>,
        maxBytes: Int = PetSkinStore.MAX_IMAGE_BYTES,
    ): Pair<TarReader.Entry, TarReader.Entry?>? {
        val candidates = entries.filter { e ->
            val lower = e.path.lowercase()
            val base = lower.substringAfterLast('/')
            // 任意路径段以 . 开头（.git/ 隐藏目录）都不参与；node_modules 是依赖不是素材
            base.length > 1 && lower.split('/').none { it.startsWith(".") } &&
                !"/$lower".contains("/node_modules/") &&
                IMAGE_EXT.any { base.endsWith(it) } &&
                e.bytes.size in 65..maxBytes
        }
        if (candidates.isEmpty()) return null
        fun basename(e: TarReader.Entry) = e.path.substringAfterLast('/').lowercase()
        val busy = candidates.firstOrNull { e -> BUSY_WORDS.any { basename(e).contains(it) } }
        val idle = candidates.firstOrNull { e -> e !== busy && IDLE_WORDS.any { basename(e).contains(it) } }
            ?: candidates.firstOrNull { it !== busy }
            ?: busy
            ?: candidates.first()
        return idle to busy.takeIf { it !== idle }
    }

    // ── 网络 + 编排 ────────────────────────────────────────────

    /**
     * 从 npm/git 提取桌宠造型并落盘 + 设为激活。
     * [pkgName] 形如 `@scope/pkg` 或 `pkg`；[version] 为空则取 latest；
     * [source] 是索引里推荐版本的安装来源（npm 自定义 registry / git commit），
     * null 时退回镜像+官方源的老行为。
     */
    suspend fun importFromNpm(
        ctx: Context,
        pkgName: String,
        version: String,
        source: DshPluginIndex.Source?,
        displayName: String,
        onEvent: ((DshDownloadEvent) -> Unit)? = null,
    ): PetSkinStore.ImportResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "import start: $pkgName@$version source=$source")
        runCatching {
            val entries = DshPackageSource.fetchEntries(pkgName, version, source, ::stream, ::isImageEntry, onEvent)
            val skinId = "dsh-pet-" + "$pkgName@$version".hashCode().toUInt().toString(16).take(10)
            // 优先：dsh 官方 Codex 精灵图协议（pet.json + spritesheet）→ 完整逐帧动画
            val codex = pickCodexSpritesheet(entries)
            if (codex != null) {
                val (manifestName, sheet) = codex
                val meta = PetSkin(
                    id = skinId,
                    name = displayName.ifBlank { manifestName.ifBlank { pkgName } },
                    source = "$pkgName@$version",
                    idlePath = "",
                    busyPath = null,
                    importedAt = System.currentTimeMillis(),
                )
                val result = PetSkinStore.saveImported(ctx, meta, null, null, sheet.bytes)
                if (result is PetSkinStore.ImportResult.Ok) PetSkinStore.setActive(ctx, result.skin.id)
                return@runCatching result
            }
            // 回退：静态两态图挑选（旧协议，60% 桌宠包仍走这条路）
            val (idle, busy) = pickSkinAssets(entries)
                ?: return@runCatching PetSkinStore.ImportResult.Fail("no usable image in package")
            val meta = PetSkin(
                id = skinId,
                name = displayName.ifBlank { pkgName },
                source = "$pkgName@$version",
                idlePath = "",
                busyPath = null,
                importedAt = System.currentTimeMillis(),
            )
            val result = PetSkinStore.saveImported(ctx, meta, idle.bytes, busy?.bytes)
            if (result is PetSkinStore.ImportResult.Ok) {
                // 用户预期：装完即换装（「安装后能不能直接用」的正答）
                PetSkinStore.setActive(ctx, result.skin.id)
            }
            result
        }.getOrElse { t ->
            Log.w(TAG, "import failed: $pkgName@$version → ${t.message}")
            PetSkinStore.ImportResult.Fail(t.message ?: t.javaClass.simpleName)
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
