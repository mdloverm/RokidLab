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

/** 主题目录响应（cinema.js / voice.js / unit.json / fonts 下的 woff2），白名单 + 主题 id 校验。 */
private fun themeResponse(themesRoot: File, rel: String): WebResourceResponse? {
    val segs = rel.split('/')
    if (segs.size !in 2..3) return null
    val themeId = segs.first()
    if (!themeId.matches(Regex("[A-Za-z0-9._-]{1,64}")) || themeId.contains("..")) return null
    val sub = segs.drop(1).joinToString("/")
    val allowed = sub == "cinema.js" || sub == "voice.js" || sub == "unit.json" ||
        (segs.size == 3 && segs[1] == "fonts" && segs[2].matches(Regex("[\\w.-]+\\.woff2?")))
    if (!allowed) return null
    val f = File(themesRoot, "$themeId/$sub")
    if (!f.isFile) return null
    val mime = when {
        sub.endsWith(".js") -> "text/javascript"
        sub.endsWith(".json") -> "application/json"
        sub.endsWith(".woff2") -> "font/woff2"
        sub.endsWith(".woff") -> "font/woff"
        else -> "application/octet-stream"
    }
    val enc = if (mime.endsWith("javascript") || mime.endsWith("json")) "utf-8" else null
    return try {
        WebResourceResponse(mime, enc, 200, "OK", emptyMap(), f.inputStream())
    } catch (t: Throwable) {
        Log.w(TAG, "theme asset miss: $themeId/$sub ${t.message}")
        null
    }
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
