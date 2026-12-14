package com.rokidlab.phone.store

import android.annotation.SuppressLint
import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.rokidlab.phone.BuildConfig
import com.rokidlab.phone.ai.dsh.DshThemeTokens
import com.rokidlab.phone.ai.dsh.ThemeProfile
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

private const val TAG = "ThemeBootWebView"
/** WebView 假域（shouldInterceptRequest 分流：assets/dshboot 下 → APK 资产，theme/<id> 下 → 主题目录） */
private const val BOOT_DOMAIN = "appassets.androidplatform.net"
/** WebView 起播兜底：超时无 ready 信号（bundle 加载失败/JS 异常/壳没跑起来）→ 回落原生开机动画 */
private const val CINEMA_READY_TIMEOUT_MS = 10_000L

/**
 * 原版开机动画宿主（2026-11-24，用户拍板「装什么主题就跑主题自带的动画」）：
 * 全屏 WebView 加载壳页（assets/dshboot/boot.html），壳原样加载主题包自带的
 * client.cinema.js（three.js 3D 场景 + HUD 监视器 bundle）与 client.voice.js
 * （内嵌 base64 mp3 的原版配音）——动画代码 100% 来自主题包，App 只提供宿主垫片
 * （ModuleLoader / speechSynthesis→系统 TTS 桥 / 字体路由，见 shell.js）。
 * 壳异常或超时未就绪 → [onFallback] 回落原生复刻动画；正常结束走 [onDone]。
 * 全屏覆盖层走原始 Dialog（豁免，RULES 弹窗规范）。
 */
@Composable
internal fun DshCinemaBootHost(
    profile: ThemeProfile,
    onDone: () -> Unit,
    onFallback: () -> Unit,
) {
    val ctx = LocalContext.current
    var ready by remember { mutableStateOf(false) }
    // 返回键全程可用（2026-11-24 黑屏自救）：原版 gate 依赖 three.js 内部长按/点击
    // 跳过，一旦 WebView 卡在黑屏（WebGL 首帧未出 / rAF 被暂停），动画自带跳过就
    // 失效；此时若 ready 已发还会把返回键一并禁用 → 用户彻底困死。始终留系统返回
    // 作为最后出口，正常播放时用户不主动按就不会触发。
    androidx.activity.compose.BackHandler(enabled = true) { onDone() }

    LaunchedEffect(ready) {
        if (ready) return@LaunchedEffect
        delay(CINEMA_READY_TIMEOUT_MS)
        if (!ready) {
            Log.w(TAG, "cinema not ready in ${CINEMA_READY_TIMEOUT_MS}ms → native fallback")
            onFallback()
        }
    }

    Dialog(
        onDismissRequest = onDone,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // 🚨 13:15 黑屏追问修复：Dialog 默认高度是 WRAP_CONTENT，AndroidView 直接
        // fillMaxSize 时会量到 0 高（真机 CSS 侧曾量到 host=369x0）。强制把 dialog
        // window 设成 MATCH_PARENT/MATCH_PARENT，并垫一层 Box 给 WebView 明确边界。
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        LaunchedEffect(dialogWindow) {
            dialogWindow?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
        }
        val themesRoot = remember { File(ctx.filesDir, "dsh_themes") }
        var webView by remember { mutableStateOf<WebView?>(null) }
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { appCtx ->
                    createBootWebView(appCtx, profile, themesRoot,
                        onReady = { ready = true },
                        onDone = onDone,
                        onFail = onFallback,
                    ).also { webView = it }
                },
            )
        }
        DisposableEffect(Unit) {
            onDispose {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }
    }
}

/** 组装 WebView：JS 全开（动画本体）、媒体无需手势（gate 点击即 AudioContext 手势）、外链一律拒绝。 */
@SuppressLint("SetJavaScriptEnabled")
private fun createBootWebView(
    ctx: Context,
    profile: ThemeProfile,
    themesRoot: File,
    onReady: () -> Unit,
    onDone: () -> Unit,
    onFail: () -> Unit,
): WebView {
    val tts = BootTts(ctx)
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    // debug 包开 console 转发（[INFO:CONSOLE] 进 logcat），排壳内 JS 问题用
    if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
    val bridge = object {
        @JavascriptInterface
        fun ready() { main.post { onReady() } }

        @JavascriptInterface
        fun done() { main.post { onDone() } }

        @JavascriptInterface
        fun fail(reason: String) {
            Log.w(TAG, "shell fail: $reason")
            main.post { onFail() }
        }

        @JavascriptInterface
        fun speak(text: String, rate: Double, pitch: Double) { tts.speak(text, rate, pitch) }

        @JavascriptInterface
        fun stopSpeak() { tts.stop() }

        @JavascriptInterface
        fun log(msg: String) { Log.d(TAG, "shell: $msg") }
    }
    val query = "theme=${android.net.Uri.encode(profile.id)}&unit=${android.net.Uri.encode(profile.skinKey ?: "")}"
    return WebView(ctx).apply {
        settings.javaScriptEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        settings.textZoom = 100
        setBackgroundColor(android.graphics.Color.BLACK)
        addJavascriptInterface(bridge, "DshBoot")
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                Log.d(TAG, "onPageStarted: $url")
            }

            override fun onPageFinished(view: WebView, url: String) {
                Log.d(TAG, "onPageFinished: $url")
                // 阶段 A：注入当前主题令牌（boot.html 的背景走 var(--dsw-alias-bg-base,#000)，
                // 主题带 token 则底色跟随主题；缺失回落 #000）。注册表在激活自定义主题时
                // 已注册该主题——快照即正在开机的这份主题。
                runCatching {
                    view.evaluateJavascript(
                        DshPluginHostLogic.buildThemeScript(DshThemeTokens.Default.snapshot()),
                        null,
                    )
                }.onFailure { Log.w(TAG, "theme token inject failed: ${it.message}") }
                view.post {
                    val lp = view.layoutParams
                    Log.d(TAG,
                        "webview size=${view.width}x${view.height} " +
                            "lp=${lp?.width}x${lp?.height} " +
                            "root=${view.rootView.width}x${view.rootView.height}")
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                Log.w(TAG, "onReceivedError: ${request.url} ${error.errorCode} ${error.description}")
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "onRenderProcessGone! detail=${detail.didCrash()}")
                main.post { onFail() }
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.host != BOOT_DOMAIN) return null
                val path = url.path.orEmpty()
                val resp = when {
                    path.startsWith("/assets/dshboot/") ->
                        assetResponse(ctx, path.removePrefix("/assets/dshboot/"))
                    path.startsWith("/theme/") ->
                        themeResponse(themesRoot, path.removePrefix("/theme/"))
                    else -> null
                }
                Log.d(TAG, "intercept: $path → ${if (resp != null) "200" else "MISS"}")
                return resp
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != BOOT_DOMAIN // 壳之外的一切导航（外链/重定向）直接拒绝
        }
        loadUrl("https://$BOOT_DOMAIN/assets/dshboot/boot.html?$query")
    }
}

/** APK 资产响应（boot.html）；mimeType 必须是纯类型（charset 走 encoding 参数，带参数会被当纯文本渲染）。 */
private fun assetResponse(ctx: Context, rel: String): WebResourceResponse? {
    // 壳资产固定，白名单外一律拒绝（防路径穿越）
    if (rel != "boot.html") return null
    return try {
        val mime = when {
            rel.endsWith(".html") -> "text/html"
            rel.endsWith(".js") -> "text/javascript"
            else -> "application/octet-stream"
        }
        val enc = if (mime.endsWith("html") || mime.endsWith("javascript")) "utf-8" else null
        WebResourceResponse(mime, enc, 200, "OK", emptyMap(), ctx.assets.open("dshboot/$rel"))
    } catch (t: Throwable) {
        Log.w(TAG, "asset miss: $rel ${t.message}")
        null
    }
}

/** 主题目录响应（cinema.js / voice.js / unit.json / fonts 下的 woff2；splash 模式放开整套开屏资产）。 */
private fun themeResponse(themesRoot: File, rel: String, allowSplash: Boolean = false): WebResourceResponse? {
    val segs = rel.split('/')
    if (segs.size < 2) return null
    val themeId = segs.first()
    if (!themeId.matches(Regex("[A-Za-z0-9._-]{1,64}")) || themeId.contains("..")) return null
    if (segs.any { it == ".." || it.isEmpty() }) return null
    val sub = segs.drop(1).joinToString("/")
    val allowed = if (allowSplash) {
        val ext = sub.substringAfterLast('.', "").lowercase(Locale.ROOT)
        sub.isNotBlank() && ext in SPLASH_ALLOWED_EXTS
    } else {
        sub == "cinema.js" || sub == "voice.js" || sub == "unit.json" ||
            (segs.size == 3 && segs[1] == "fonts" && segs[2].matches(Regex("[\\w.-]+\\.woff2?")))
    }
    if (!allowed) return null
    val dir = File(themesRoot, themeId)
    val f = File(dir, sub)
    val dirPath = dir.canonicalPath + File.separator
    if (!f.isFile || !f.canonicalPath.startsWith(dirPath)) return null
    return serveThemeFile(f)
}

/** 开屏资产允许的扩展名（splash 模式下主题目录整棵树都可读，但限定类型） */
private val SPLASH_ALLOWED_EXTS = setOf(
    "html", "css", "js", "json", "png", "jpg", "jpeg", "webp", "svg", "gif",
    "woff2", "woff", "ttf", "mp3", "m4a", "ogg", "wav",
)

private fun serveThemeFile(f: File): WebResourceResponse? {
    val mime = when (f.extension.lowercase(Locale.ROOT)) {
        "html" -> "text/html"
        "css" -> "text/css"
        "js" -> "text/javascript"
        "json" -> "application/json"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "gif" -> "image/gif"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }
    val enc = if (mime.startsWith("text/") || mime == "application/json" || mime == "image/svg+xml") "utf-8" else null
    return try {
        WebResourceResponse(mime, enc, 200, "OK", emptyMap(), f.inputStream())
    } catch (t: Throwable) {
        Log.w(TAG, "theme asset miss: ${f.name} ${t.message}")
        null
    }
}

// ── HTML/CSS 开屏通道（2026-12-13，Endfield 等主题）────────────────────────

/** 开屏自动结束时长：Endfield CSS 时间线 2.78s + 0.7s 退场，留余量 */
private const val SPLASH_DURATION_MS = 3_600L
/** 硬超时兜底：WebView 卡死也不把用户困在开屏页 */
private const val SPLASH_HARD_TIMEOUT_MS = 12_000L

/**
 * HTML/CSS 开屏宿主：把主题自带的 splash.html 片段 + splash.css 内联进壳页，
 * 以 `theme/<id>/splash/` 为 base URL 加载，图片/字体/音频由 shouldInterceptRequest
 * 从主题目录读出。dsh 桌面端是把这段 HTML 直接注入首帧，观感一致。
 * 纯 CSS 动画，无 JS 依赖；主题附带的开屏音效（*boot*.mp3 等）自动播放。
 */
@Composable
internal fun DshHtmlSplashBootHost(profile: ThemeProfile, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var webView by remember { mutableStateOf<WebView?>(null) }
    val themesRoot = remember { File(ctx.filesDir, "dsh_themes") }
    androidx.activity.compose.BackHandler(enabled = true) { onDone() }
    LaunchedEffect(Unit) {
        delay(SPLASH_HARD_TIMEOUT_MS)
        onDone()
    }
    Dialog(
        onDismissRequest = onDone,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        LaunchedEffect(dialogWindow) {
            dialogWindow?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
        }
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { appCtx ->
                    createSplashWebView(appCtx, profile, themesRoot, onDone = onDone).also { webView = it }
                },
            )
        }
        DisposableEffect(Unit) {
            onDispose {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createSplashWebView(
    ctx: Context,
    profile: ThemeProfile,
    themesRoot: File,
    onDone: () -> Unit,
): WebView {
    val web = WebView(ctx)
    val htmlFile = profile.splashPath?.let { File(it) }
    val splashRoot = htmlFile?.parentFile
    val fragment = htmlFile?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    if (splashRoot == null || fragment.isNullOrBlank()) {
        Log.w(TAG, "splash html missing: ${profile.splashPath}")
        web.postDelayed({ onDone() }, 300L)
        return web
    }
    val index = buildSplashIndex(splashRoot)
    val css = readSplashCss(splashRoot)
    val audioRel = pickSplashAudio(splashRoot, index)
    val wrapper = buildString {
        append("<!doctype html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">")
        append("<style>html,body{margin:0;padding:0;height:100%;background:#050606;overflow:hidden}</style>")
        css?.let { append("<style>").append(it).append("</style>") }
        append("</head><body>")
        append(fragment)
        audioRel?.let { append("<audio autoplay preload=\"auto\" src=\"").append(it).append("\"></audio>") }
        // 主题的进度数字（.ef-splash__pct 等）平时由 theme.js 驱动；这里给个通用补数
        append("<script>(function(){var d=").append(SPLASH_DURATION_MS).append(";var t0=Date.now();")
        append("function tick(){var p=Math.min(1,(Date.now()-t0)/d);")
        append("var els=document.querySelectorAll('[class*=pct],[class*=percent],[class*=progress]');")
        append("for(var i=0;i<els.length;i++){var e=els[i];")
        append("if(e.children.length===0&&/%/.test(e.textContent||''))e.textContent=Math.round(p*100)+'%';}")
        append("if(p<1)requestAnimationFrame(tick);}requestAnimationFrame(tick);})();</script>")
        append("</body></html>")
    }
    with(web) {
        settings.javaScriptEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        setBackgroundColor(android.graphics.Color.BLACK)
        // 点一下跳过（开屏无交互需求；滑动/点击不阻塞自动结束）
        setOnTouchListener { v, e ->
            if (e.action == android.view.MotionEvent.ACTION_UP) {
                v.performClick()
                onDone()
            }
            false
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.host != BOOT_DOMAIN) return null
                val path = url.path.orEmpty()
                val resp = if (path.startsWith("/theme/")) {
                    themeResponse(themesRoot, path.removePrefix("/theme/"), allowSplash = true)
                } else {
                    // 主题 CSS/HTML 里常写死绝对路径（如 /dsh-endfield/assets/x.webp），
                    // 按文件名在开屏资产索引里兜底命中。
                    val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
                    index[name]?.let { serveThemeFile(it) }
                }
                Log.d(TAG, "splash intercept: $path → ${if (resp != null) "200" else "MISS"}")
                return resp
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                Log.w(TAG, "splash onReceivedError: ${request.url} ${error.errorCode}")
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "splash render gone")
                onDone()
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != BOOT_DOMAIN
        }
        loadDataWithBaseURL(
            "https://$BOOT_DOMAIN/theme/${profile.id}/splash/",
            wrapper,
            "text/html",
            "utf-8",
            null,
        )
    }
    web.postDelayed({ onDone() }, SPLASH_DURATION_MS)
    return web
}

/** 开屏目录索引：basename（小写）→ 文件，供绝对路径请求兜底命中 */
private fun buildSplashIndex(root: File): Map<String, File> {
    val out = HashMap<String, File>()
    var count = 0
    fun walk(dir: File, depth: Int) {
        if (depth > 4 || count >= 300) return
        dir.listFiles()?.forEach { f ->
            if (count >= 300) return@forEach
            if (f.isDirectory) {
                walk(f, depth + 1)
            } else {
                val ext = f.extension.lowercase(Locale.ROOT)
                if (ext in SPLASH_ALLOWED_EXTS) {
                    out.putIfAbsent(f.name.lowercase(Locale.ROOT), f)
                    count++
                }
            }
        }
    }
    walk(root, 0)
    return out
}

/** 开屏样式：优先 splash/boot/startup/opening 命名的 CSS，避免把 UI 主题样式带进来 */
private fun readSplashCss(root: File): String? {
    val files = root.listFiles()?.filter { it.isFile && it.extension.equals("css", true) }.orEmpty()
    val picked = files.filter {
        val n = it.name.lowercase(Locale.ROOT)
        n.contains("splash") || n.contains("boot") || n.contains("startup") || n.contains("opening")
    }.ifEmpty { files.filter { it.name.equals("splash.css", true) } }
    if (picked.isEmpty()) return null
    var total = 0
    return buildString {
        picked.take(6).forEach { f ->
            if (f.length() > 1_048_576L || total > 1_576_576) return@forEach
            val txt = runCatching { f.readText() }.getOrNull() ?: return@forEach
            total += txt.length
            append(txt).append('\n')
        }
    }.ifBlank { null }
}

/** 开屏音效：优先 *boot* / *splash* / *start* 命名的音频，返回相对 splash 目录的路径 */
private fun pickSplashAudio(root: File, index: Map<String, File>): String? {
    val audio = index.values.filter { it.extension.lowercase(Locale.ROOT) in setOf("mp3", "m4a", "ogg", "wav") }
    if (audio.isEmpty()) return null
    val preferred = audio.firstOrNull {
        val n = it.name.lowercase(Locale.ROOT)
        n.contains("boot") || n.contains("splash") || n.contains("start") || n.contains("opening")
    } ?: audio.first()
    return runCatching { preferred.relativeTo(root).path.replace('\\', '/') }.getOrNull()
}

/**
 * 桥接 TTS：原版 Announcer 经 speechSynthesis 桥（shell.js）打过来——ja-JP 系统语音，
 * rate/pitch 透传（原版 1.02/0.82）；每句前原版自行 cancel（映射到 stop）。
 */
private class BootTts(ctx: Context) {
    private val tts = TextToSpeech(ctx) { status -> onTtsReady(status) }

    /** 初始化回调里引用初始化中的属性会触发递归推断——挪到方法里访问 */
    private fun onTtsReady(status: Int) {
        Log.d(TAG, "tts init status=$status")
        if (status == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale.JAPAN)
            Log.d(TAG, "tts language japan → $r")
        }
    }

    fun speak(text: String, rate: Double, pitch: Double) {
        try {
            if (text.isBlank()) return
            tts.setSpeechRate(rate.toFloat().coerceIn(0.1f, 4f))
            val params = android.os.Bundle()
            // pitch 走 params（KEY_PARAM_PITCH 的字面值 "pitch"；该常量在部分 android.jar 里缺失）
            params.putFloat("pitch", pitch.toFloat().coerceIn(0.1f, 2f))
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, "boot_" + System.nanoTime())
        } catch (t: Throwable) {
            Log.w(TAG, "tts speak failed: ${t.message}")
        }
    }

    fun stop() = try { tts.stop() } catch (_: Throwable) {} // catch-ok: 播报中断尽力而为，失败无需处理
}
