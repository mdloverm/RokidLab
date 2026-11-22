package com.rokidlab.phone.store

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.rokidlab.phone.network.lruCache
import com.rokidlab.phone.util.namedThread
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 气泡图片请求的显式 User-Agent（2026-11-06 真机取证修复）。
 *
 * OkHttp 在未设置该头时会自动补 `okhttp/<版本>`；部分图床对这类"库默认 UA"
 * 直接返回 403（实测 upload.wikimedia.org：okhttp/4.12.0 → 403、换成应用标识 → 200）。
 * 症状很隐蔽：同一个 URL，[com.rokidlab.phone.ai.tools.DisplayToolProvider] 推眼镜
 * 走 HttpURLConnection（Android 默认 Dalvik UA）下载成功并显示，气泡这边却只剩
 * 「图片加载失败」——用户看到的就是「眼镜有图、手机气泡没图」。
 *
 * 用应用自有标识而不是伪装浏览器：既满足图床对"描述性 UA"的要求，也不会被
 * 当成爬虫流量；纯 JVM 结构，便于 [ChatImageHeadersTest] 无需 Android 环境即可断言。
 */
internal const val IMAGE_USER_AGENT = "RokidLab/5.4 (Android; ChatImageCache)"

/** 唯一构造入口：所有气泡图片请求都必须带 [IMAGE_USER_AGENT]。 */
internal fun buildImageRequest(url: String): Request = Request.Builder()
    .url(url)
    .header("User-Agent", IMAGE_USER_AGENT)
    .build()

/**
 * 聊天气泡图片缓存与加载器（轻量自研：项目原本未引入 Coil/Glide）。
 *
 * - 内存级 ConcurrentHashMap 缓存，按 URL 去重；同一张图只下载一次。
 * - 异步在 worker 线程下载（OkHttp）+ 解码（BitmapFactory），完成后切回主线程回调。
 * - 解码后按 [maxSize] 长边缩放（默认 600px），避免大图撑爆气泡 / 触发 Bitmap 大小限制。
 *
 * Compose 侧用法见 [ChatBubble]。
 */
internal object ChatImageCache {
    private const val TAG = "ChatImageCache"

    /**
     * 内存缓存的条目上限。
     *
     * ## 为什么必须有上限（2026-10-06 审计修）
     * 本类原先 [memCache] 是**无界** `ConcurrentHashMap<String, Bitmap>`：键是聊天图片 URL，
     * 随会话**单调增长、永不淘汰**，而本类又是个 `object`（进程级单例）⇒ 泄漏持续整个进程生命。
     * 单张按 [load] 的 `maxSize=600` 采样后最坏 ≈1.4MB（ARGB_8888），用户连续看 300 张 ≈**420MB**
     * ⇒ 老机型（华为 P204GB 这类4GB 机器）必被 LMK 杀掉，症状是"聊天翻图翻久了闪退"。
     *
     * 与 [com.rokidlab.phone.network.MediaLoader] / [com.rokidlab.phone.network.IconLoader]
     * **同一类缺陷、同一套修法**（都走 `lruCache`）—— 之前只有 MediaLoader 改了，
     * 职责相同的这两个漏了，"有没有上限"在 review 时肉眼极难逐个注意到。
     *
     * 取 48：聊天看图的实际并发窗口很小（当前屏+ 预取几张），48 条足够，
     * 最坏 ≈67MB，**真到极端也不至于崩**。
     */
    private const val MEM_CACHE_ENTRIES = 48

    /**
     * 所有 [memCache] 读写都在 [lock] 内：`LinkedHashMap` 非线程安全，
     * 且淘汰需要在**写**路径上判断容量（CHM 不支持）。
     * ⚠️ 锁内**绝不做 IO** —— 网络请求与解码都在锁外，只在锁内做 map 读写。
     */
    private val lock = Any()

    /**
     * 命中缓存（url→[Bitmap]）。**LRU + 访问序**，上限 [MEM_CACHE_ENTRIES]。
     *
     * ⚠️ 淘汰只**丢引用**，绝不 `recycle()` 里面的 Bitmap —— 它可能正被某个 Compose painter
     * 持有并绘制中，recycle 会让那次绘制抛 "Canvas: trying to use a recycled bitmap"。等 GC 自然回收。
     */
    private val memCache = lruCache<String, Bitmap>(MEM_CACHE_ENTRIES)

    private val inflight = ConcurrentHashMap<String, Unit>()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 异步加载图片；命中缓存则立即在主线程回调 [onResult]。
     * @param url 图片直链（http/https）
     * @param maxSize 长边像素上限（默认 600）
     * @param onResult 主线程回调，参数为加载到的 Bitmap（失败或为空时为 null）
     */
    fun load(url: String, maxSize: Int = 600, onResult: (Bitmap?) -> Unit) {
        if (url.isBlank()) {
            onResult(null)
            return
        }
        synchronized(lock) { memCache[url]?.let { cached ->
            onResult(cached)
            return
        } }
        // 去重：同一 URL 的并发请求只发一次网络
        if (inflight.putIfAbsent(url, Unit) != null) {
            // 简单轮询等待缓存命中（最长 10s）
            namedThread("chat-image-io", start = true) {
                val deadline = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < deadline) {
                    val hit = synchronized(lock) { memCache[url] }
                    if (hit != null) {
                        mainHandler.post { onResult(hit) }
                        return@namedThread
                    }
                    Thread.sleep(120)
                }
                mainHandler.post { onResult(null) }
            }
            return
        }
        namedThread("chat-image-clean", start = true) {
            val bmp = runCatching {
                val bytes = fetchBytesLocked(url) ?: return@runCatching null
                decodeSampled(bytes, maxSize)
            }.onFailure { Log.w(TAG, "load $url failed: ${it.message}") }.getOrNull()
            if (bmp != null) synchronized(lock) { memCache[url] = bmp }
            inflight.remove(url)
            mainHandler.post { onResult(bmp) }
        }
    }

    /**
     * 拉取图片**原始字节**（不采样、不缩放），供「保存到手机」保存原图。
     * 支持 http(s) 直链与 `data:image/...;base64,` 内联图。调用方需在 worker 线程。
     */
    fun fetchBytes(url: String): ByteArray? = fetchBytesLocked(url)

    private fun fetchBytesLocked(url: String): ByteArray? {
        if (url.startsWith("data:", ignoreCase = true)) {
            val raw = url.substringAfter(",", "")
            if (raw.isBlank()) return null
            return runCatching { Base64.decode(raw, Base64.DEFAULT) }
                .onFailure { Log.w(TAG, "bad data url: ${it.message}") }
                .getOrNull()
        }
        // 本地附件（用户从相册/文件选给模型的图，落盘在 files/chat_attachments）：
        // 不是网络请求，直接读盘 —— 走 OkHttp 会因为不认识 file:// 直接抛异常。
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            val file = java.io.File(url.removePrefix("file://"))
            if (!file.exists()) return null
            return runCatching { file.readBytes() }
                .onFailure { Log.w(TAG, "read local image failed: ${it.message}") }
                .getOrNull()
        }
        val req = buildImageRequest(url)
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "fetch $url: HTTP ${resp.code}")
                return null
            }
            return resp.body?.bytes()
        }
    }

    /**
     * 按 [maxSize] 采样解码：**先读尺寸算 inSampleSize 再解码**，而不是解码原图再缩放。
     *
     * 背景：聊天历史里的图片消息持久化后，每次进聊天界面 [ChatBubble] 都会重新解码所有历史图。
     * 旧实现 `decodeByteArray(body)` 直接按原图尺寸分配（4000×3000 ≈ 48MB/张），
     * 华为 P20 这类 4GB 老机型上多张并发解码即 OOM，进程被 LMK 直接杀掉 →「进聊天界面过几秒闪退」
     * （runCatching 只能接住 Java 异常，救不了进程被杀）。采样后单张峰值内存降到 ~2×maxSize 级别。
     */
    private fun decodeSampled(body: ByteArray, maxSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(body, 0, body.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSize || bounds.outHeight / (sample * 2) >= maxSize) {
            sample *= 2
        }
        val raw = BitmapFactory.decodeByteArray(body, 0, body.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        return scale(raw, maxSize)
    }

    private fun scale(bmp: Bitmap, maxSize: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w <= maxSize && h <= maxSize) return bmp
        val ratio = maxSize.toDouble() / maxOf(w, h)
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
        // 释放中间大图：否则原图对象滞留到 GC，多张历史图累积同样拖垮老设备
        if (scaled !== bmp) bmp.recycle()
        return scaled
    }
}