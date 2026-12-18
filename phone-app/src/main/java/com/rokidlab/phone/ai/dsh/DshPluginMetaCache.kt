package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.util.HttpClient
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * dsh 插件元数据补全缓存（2026-11-23 方案 A+B，评估结论见项目记忆）。
 *
 * 🚨 背景事实：cdn.dsh.so 的审计索引（format:1）**所有插件 title/description 全空**
 * （13832 条实证）——[PluginClassifier.fromIndex] 只剩包名可看，92% 插件被判 UNKNOWN。
 * npm 源插件在 registry 上有完整描述与自定义字段（`dsh.bundle`），可以补全；
 * PC 抽样 60/60 可达。
 *
 * **git 源走 jsDelivr 镜像（2026-12-18 实测）**：raw.githubusercontent.com 国内网络
 * 36/40 超时，但 `cdn.jsdelivr.net/gh/{owner}/{repo}@{commit}/package.json` 可达——
 * 12 个抽样 11 个返回真实清单（另 1 个是真 404），且 11/11 带 `dsh` 字段。
 * 全量 9718 条 git 源都是 github.com + commit + 无子路径，URL 可确定拼接（见 [jsdelivrUrl]）。
 * 之前「git 源拿不到清单、通道计数只是下限」的结论因此放开：git 与 npm 一样进补全。
 *
 * - [Meta] 同时存 `description`（喂 [PluginClassifier.fromIndex] 的 descriptionHint）
 *   与 `packageJson`（喂 [PluginClassifier.fromManifest] 的二级定性）——一个请求两用；
 * - [probeManifest] 按 source 分策略：npm → registry /latest；git → jsDelivr 镜像。
 *
 * 存储格式：`{filesDir}/dsh_meta_cache.json`，`{"name": {"d": 描述, "pj": package.json 原文}}`。
 * description 为 null 且无 pj 的「负缓存」条目表示「拉过但没有」（404/无描述），下次会话不再重试。
 */
internal object DshPluginMetaCache {

    private const val TAG = "DshPluginMetaCache"
    private const val FILE = "dsh_meta_cache.json"
    private const val CONCURRENCY = 8

    /**
     * 负缓存 TTL（P2-C）：全空 Meta 表示「拉过但没拿到」，以前永久不再重试——
     * 一次临时网络故障会把插件钉死成 UNKNOWN。24h 后允许重试；正缓存仍然长期有效。
     */
    const val NEGATIVE_TTL_MS = 24L * 60 * 60 * 1000

    /** 单条元数据。两个槽位都可空：全空 = 负缓存（拉过但没拿到）。 */
    data class Meta(
        val description: String? = null,
        val packageJson: String? = null,
        /** 写入时刻（epoch ms）；0 = 老格式条目，负缓存按已过期处理。 */
        val at: Long = 0,
    )

    /** 负缓存是否过期：全空条目超过 TTL（或无时间戳的旧条目）视为失效。 */
    internal fun isExpired(meta: Meta, now: Long = System.currentTimeMillis()): Boolean =
        meta.description == null && meta.packageJson == null &&
            (meta.at <= 0 || now - meta.at >= NEGATIVE_TTL_MS)

    private val mem = ConcurrentHashMap<String, Meta>()
    @Volatile private var loaded = false
    @Volatile private var dirty = false
    /** 首次加载时记住 app context，供 [peek] 无 ctx 快捷读。 */
    @Volatile private var appCtx: Context? = null

    // ── 存取 ──────────────────────────────────────────────────────────────

    private fun fileOf(ctx: Context) = File(ctx.filesDir, FILE)

    private fun ensureLoaded(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            appCtx = ctx.applicationContext
            runCatching {
                val f = fileOf(ctx)
                if (f.exists()) {
                    val root = JSONObject(f.readText())
                    for (key in root.keys()) {
                        val o = root.optJSONObject(key) ?: continue
                        mem[key] = Meta(
                            description = o.optString("d").takeIf { it.isNotEmpty() },
                            packageJson = o.optString("pj").takeIf { it.isNotEmpty() },
                            at = o.optLong("at", 0),
                        )
                    }
                }
            }.onFailure { Log.w(TAG, "meta cache load failed, start empty: ${it.message}") }
            loaded = true
        }
    }

    private fun flush(ctx: Context) {
        if (!dirty) return
        synchronized(this) {
            if (!dirty) return
            runCatching {
                val root = JSONObject()
                for ((name, m) in mem) {
                    root.put(
                        name,
                        JSONObject()
                            .put("d", m.description ?: "")
                            .put("pj", m.packageJson ?: "")
                            .put("at", m.at),
                    )
                }
                val tmp = File(fileOf(ctx).parentFile, "$FILE.tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(fileOf(ctx))) {
                    fileOf(ctx).writeText(root.toString())
                    tmp.delete()
                }
                dirty = false
            }.onFailure { Log.w(TAG, "meta cache flush failed: ${it.message}") }
        }
    }

    /** 只读（UI/分类用）。不触发磁盘加载之外的动作；过期的负缓存按「未补全」返回。 */
    fun cached(ctx: Context, name: String): Meta? {
        ensureLoaded(ctx)
        return mem[name]?.takeIf { !isExpired(it) }
    }

    /**
     * 无 ctx 快捷读（UI 卡片/详情页用）：依赖本会话已发生过一次 [cached]/[enrichBatch]。
     * 还没加载过时返回 null——调用方拿 null 会让 UI 走「未补全」分支，语义安全。
     */
    fun peek(name: String): Meta? = appCtx?.let { cached(it, name) }

    private fun put(ctx: Context, name: String, meta: Meta) {
        mem[name] = meta.copy(at = System.currentTimeMillis())
        dirty = true
    }

    // ── 方案 A：批量补全描述 ──────────────────────────────────────────────

    /**
     * 批量拉描述 + 清单（并发 [CONCURRENCY]，npm 走 registry、git 走 jsDelivr 镜像，
     * 只补内存里没有/已过期的插件）。
     * 进度每 50 条回传 UI（[onProgress]）；落盘每 200 条一次——全量 1.6 万条时
     * 每次 flush 都重写整份 JSON，50 条一写会放大成几百次全量写盘。
     * 单条失败只影响该条（记负缓存），不中断批次。
     */
    suspend fun enrichBatch(
        ctx: Context,
        plugins: List<DshPluginIndex.Plugin>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Unit = withContext(Dispatchers.IO) {
        ensureLoaded(ctx)
        val targets = plugins
            .filter { p ->
                when (val src = p.versions.firstOrNull()?.source) {
                    is DshPluginIndex.Source.Npm -> true
                    is DshPluginIndex.Source.Git -> jsdelivrUrl(src) != null
                    null -> false
                }
            }
            .distinctBy { it.name }
            .filter { m -> mem[m.name]?.let { !isExpired(it) } != true }
        if (targets.isEmpty()) return@withContext
        Log.i(TAG, "enrichBatch: ${targets.size} plugins to fetch")
        val sem = Semaphore(CONCURRENCY)
        val done = AtomicInteger(0)
        onProgress(0, targets.size)
        coroutineScope {
            targets.map { p ->
                async {
                    sem.withPermit {
                        fetchMeta(ctx, p)
                        val n = done.incrementAndGet()
                        if (n % 50 == 0 || n == targets.size) {
                            if (n % 200 == 0 || n == targets.size) flush(ctx)
                            onProgress(n, targets.size)
                        }
                    }
                }
            }
        }.awaitAll()
        flush(ctx)
        Log.i(TAG, "enrichBatch done: ${targets.size}")
    }

    // ── 方案 B：单个懒探测（详情页用） ────────────────────────────────────

    /**
     * 单插件探测：npm 源拉 registry /latest，git 源拉 jsDelivr 镜像的 package.json
     * （描述 + 清单原文一次拿全）。返回本次探测后的最新 [Meta]（可能仍全空 = 负缓存）。
     */
    suspend fun probeManifest(ctx: Context, plugin: DshPluginIndex.Plugin): Meta = withContext(Dispatchers.IO) {
        ensureLoaded(ctx)
        val name = plugin.name
        mem[name]?.takeIf { !isExpired(it) }?.let { return@withContext it }
        val meta = fetchMeta(ctx, plugin)
        flush(ctx)
        meta
    }

    /** 按 source 分派：npm → registry；git → jsDelivr 镜像；其余记负缓存。 */
    private fun fetchMeta(ctx: Context, plugin: DshPluginIndex.Plugin): Meta =
        when (val src = plugin.versions.firstOrNull()?.source) {
            is DshPluginIndex.Source.Npm -> fetchNpmMeta(ctx, plugin.name)
            is DshPluginIndex.Source.Git -> fetchGitMeta(ctx, plugin, src)
            null -> Meta()
        }

    /**
     * 拉一条 npm 元数据并写缓存（失败也写负缓存，避免每会话重试死包）。
     * 返回写入的 [Meta]。
     */
    private fun fetchNpmMeta(ctx: Context, name: String): Meta {
        val url = "https://registry.npmjs.org/" + URLEncoder.encode(name, "UTF-8") + "/latest"
        val meta = runCatching {
            // 描述 + package.json 原文（registry /latest 返回的就是该版本 manifest，
            // 含 dsh.bundle 等自定义字段）——一个请求同时喂 fromIndex/fromManifest。
            val raw = HttpClient.getString(url, connectTimeout = 8000, readTimeout = 12000)
            val o = JSONObject(raw)
            Meta(
                description = o.optString("description").takeIf { it.isNotBlank() },
                packageJson = raw.takeIf { it.length <= 64 * 1024 },
            )
        }.getOrElse {
            Log.d(TAG, "npm meta fetch failed: $name ${it.message}")
            Meta()
        }
        put(ctx, name, meta)
        return meta
    }

    /**
     * 拉一条 git 源的 package.json（jsDelivr 镜像，见 [jsdelivrUrl]）。
     * 404 / 网络失败一律记负缓存（24h 后可重试），不区分——上层只需要「有没有清单」。
     */
    private fun fetchGitMeta(
        ctx: Context,
        plugin: DshPluginIndex.Plugin,
        src: DshPluginIndex.Source.Git,
    ): Meta {
        val url = jsdelivrUrl(src)
        if (url == null) {
            put(ctx, plugin.name, Meta())
            return Meta()
        }
        val meta = runCatching {
            val raw = HttpClient.getString(url, connectTimeout = 8000, readTimeout = 12000)
            val o = JSONObject(raw)
            Meta(
                description = o.optString("description").takeIf { it.isNotBlank() },
                packageJson = raw.takeIf { it.length <= 64 * 1024 },
            )
        }.getOrElse {
            Log.d(TAG, "git meta fetch failed: ${plugin.name} ${it.message}")
            Meta()
        }
        put(ctx, plugin.name, meta)
        return meta
    }

    /**
     * 拼 git 源的 jsDelivr 镜像清单地址；形态不合法（非 github.com / 缺 commit）返回 null。
     *
     * 形如 `https://cdn.jsdelivr.net/gh/{owner}/{repo}@{commit}/{path}package.json`。
     * path 为空时不能拼出 `//package.json`（那是 301 重定向，对 000 式的连接失败不友好）。
     */
    internal fun jsdelivrUrl(src: DshPluginIndex.Source.Git): String? {
        val trimmed = src.url.trim()
        val repo = when {
            trimmed.startsWith("https://github.com/") -> trimmed.removePrefix("https://github.com/")
            trimmed.startsWith("http://github.com/") -> trimmed.removePrefix("http://github.com/")
            else -> return null // 非 github.com（gitlab 等）jsDelivr gh 路由不适用
        }.trim('/')
        if (repo.isEmpty() || '/' !in repo || src.commit.isBlank()) return null
        val path = src.path?.trim('/').orEmpty()
        val prefix = if (path.isEmpty()) "" else "$path/"
        return "https://cdn.jsdelivr.net/gh/$repo@${src.commit}/${prefix}package.json"
    }
}
