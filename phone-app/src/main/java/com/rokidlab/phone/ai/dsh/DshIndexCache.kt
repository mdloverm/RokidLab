package com.rokidlab.phone.ai.dsh

import android.content.Context
import com.rokidlab.phone.ai.writeTextFileAtomically
import java.io.File
import java.security.MessageDigest

/**
 * dsh 插件索引的本地缓存（2026-11-22，dsh market 同款语义）：
 *
 * - **ETag 条件请求**：有 etag 就带 `If-None-Match` 重验——200 换新、304 用缓存，
 *   索引动辄几 MB，没变就不白拉；
 * - **6h 新鲜度**：无 etag 的源在 6h 内直接用本地副本，不发起网络；
 * - **离线回退**：网络失败但有上次副本时回退副本并明确提示（不冒充新鲜数据）；
 *   没有任何副本才是明确失败（Invalid）。
 *
 * 落盘位置：`files/dsh_index_cache/<sha256(url)>.json` + `.etag`。
 */
internal object DshIndexCache {

    /** 新鲜度窗口：6h 内直接用本地副本（dsh market 同款） */
    const val FRESH_MS = 6L * 60 * 60 * 1000

    private fun dir(ctx: Context) = File(ctx.filesDir, "dsh_index_cache")

    /** URL → 稳定文件名（SHA-256 hex；URL 可含 query/hash，hashCode 太易碰撞） */
    internal fun fileName(url: String, suffix: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return digest + suffix
    }

    private fun bodyFile(ctx: Context, url: String) = File(dir(ctx), fileName(url, ".json"))
    private fun etagFile(ctx: Context, url: String) = File(dir(ctx), fileName(url, ".etag"))

    fun readBody(ctx: Context, url: String): String? = runCatching {
        bodyFile(ctx, url).takeIf { it.isFile }?.readText()
    }.getOrNull()

    fun readEtag(ctx: Context, url: String): String? = runCatching {
        etagFile(ctx, url).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * 缓存正文 + ETag（etag 空则清掉旧 etag 文件——服务器不再下发协商头）。
     * P2-C：先撤旧 etag 再原子换入正文，最后原子写新 etag——杜绝「新正文配旧 etag」
     * 导致下次 304 把旧协商头用到新正文上；中途失败也只留下「无 etag」，下次全量重验。
     */
    fun write(ctx: Context, url: String, etag: String?, body: String) {
        runCatching {
            dir(ctx).mkdirs()
            etagFile(ctx, url).delete()
            writeTextFileAtomically(bodyFile(ctx, url), body)
            if (!etag.isNullOrBlank()) writeTextFileAtomically(etagFile(ctx, url), etag)
        }
    }

    /** 删除某源的缓存副本（源被移除时调用可选；保留也不影响正确性）。 */
    fun purge(ctx: Context, url: String) {
        runCatching {
            bodyFile(ctx, url).delete()
            etagFile(ctx, url).delete()
        }
    }

    // ── 纯逻辑（JVM 可单测）────────────────────────────────────

    /** 一次加载的取数决策。 */
    internal sealed interface Decision {
        /** 发起网络（无缓存 / 过新鲜期 / 有 etag 可协商） */
        data object Network : Decision
        /** 直接用本地副本（有缓存 + 无 etag + 6h 新鲜期内） */
        data class Cache(val body: String) : Decision
    }

    internal fun decide(now: Long, lastLoadedAt: Long, cachedBody: String?, etag: String?): Decision =
        when {
            cachedBody == null -> Decision.Network
            // 有 etag 就协商：服务器 304 比 6h 新鲜期更准（内容没变就免下载，变了就能拿新）
            etag != null -> Decision.Network
            now - lastLoadedAt < FRESH_MS && lastLoadedAt > 0 -> Decision.Cache(cachedBody)
            else -> Decision.Network
        }
}
