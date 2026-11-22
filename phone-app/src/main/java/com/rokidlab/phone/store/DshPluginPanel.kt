package com.rokidlab.phone.store

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.rokidlab.phone.R
import com.rokidlab.phone.design.BrewMuted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "DshPluginPanel"

/**
 * dsh 插件面板的 WebView 宿主（2026-11-21）。
 *
 * 协议（从三个真实 dsh 插件包核对，见 assets/dsh_host/host.js 头注）：
 * 插件 client 是 `window.__ModuleLoader__.load({id, factory(require)})` 自包含 bundle，
 * 宿主服务（react / slots / locale / settingsScope 及 @deepseek-ai 系宿主模块）由 factory 的 require 注入。
 * Lab 的宿主页面（assets/dsh_host/host.html + host.js + React UMD）补齐这套服务面，
 * 插件代码**零改动**运行：sidebar.panellist 行 → 点开 main 面板；其它 sidebar.* 槽直接渲染。
 *
 * 安全边界（用户已明确豁免，与 dsh 原版同水位）：client.js 是导入时用户自己挑的插件包内容，
 * WebView 只加载本应用 assets 的宿主页面 + 该 client；外链统一交给系统浏览器。
 */

/** 纯逻辑（单测盯这里）：JS 字符串字面量转义 + 注入脚本组装。 */
internal object DshPluginHostLogic {

    /**
     * JS 字符串字面量转义（与 org.json.HTTPTokener/JSONObject.quote 同语义的本地实现）：
     * 控制字符全部 \uXXXX，防 client.js 里任何字节提前闭合字符串。
     */
    internal fun jsQuote(s: String): String {
        val sb = StringBuilder(s.length + 16)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\u000c")
                else ->
                    if (ch < ' ') sb.append("\\u").append(String.format("%04x", ch.code))
                    else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** 注入脚本：把 client.js 原文喂给宿主的 __dshLoadClient（page 加载完成后 evaluateJavascript）。 */
    internal fun buildLoaderScript(clientJs: String): String =
        "window.__dshLoadClient(${jsQuote(clientJs)});"
}

/** JS Bridge：宿主页反向调 Android（设置持久化 / 语言 / 外链）。 */
private class DshHostBridge(private val ctx: Context) {

    /** 宿主按设备语言选插件字典。 */
    @JavascriptInterface
    fun lang(): String =
        ctx.resources.configuration.locales[0].language ?: "zh"

    /** 插件设置读取：返回 namespace 对应的 JSON 对象串（无则 "null"，宿主解析成空对象）。 */
    @JavascriptInterface
    fun getSetting(namespace: String): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(safeKey(namespace), null) ?: "null"
    }

    /** 插件设置写入：field 值是 JSON 字面量，并入 namespace 对象后落盘。 */
    @JavascriptInterface
    fun setSetting(namespace: String, field: String, json: String) {
        try {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val key = safeKey(namespace)
            val obj = JSONObject(prefs.getString(key, null) ?: "{}")
            obj.put(field, JSONObject("""{"v":$json}""").get("v"))
            prefs.edit().putString(key, obj.toString()).apply()
            notifyPetSettings(key, field)
        } catch (t: Throwable) {
            Log.w(TAG, "setSetting failed: ${t.message}")
        }
    }

    @JavascriptInterface
    fun unsetSetting(namespace: String, field: String) {
        runCatching {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val key = safeKey(namespace)
            val obj = JSONObject(prefs.getString(key, null) ?: "{}")
            obj.remove(field)
            prefs.edit().putString(key, obj.toString()).apply()
            notifyPetSettings(key, field)
        }
    }

    /**
     * 桌宠设置变更信号（2026-11-22）：dshpet 卡片写 desktop-pet 命名空间的受控字段时
     * 通知 PetSettingsSignal——ChatPet 订阅它重读 prefs，设置才能「只存」变「生效」。
     */
    private fun notifyPetSettings(resolvedKey: String, field: String) {
        if (resolvedKey == DshPetSettings.NAMESPACE && field in DshPetSettings.WATCHED_FIELDS) {
            PetSettingsSignal.bump()
        }
    }

    /** 外链统一交给系统浏览器（WebView 内不导航走）。 */
    @JavascriptInterface
    fun openUrl(url: String) {
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { Log.w(TAG, "openUrl failed: ${it.message}") }
    }

    @JavascriptInterface
    fun pluginFallbackText(): String = ctx.getString(R.string.dsh_panel_fallback_empty)

    @JavascriptInterface
    fun pluginBackLabel(): String = ctx.getString(R.string.dsh_panel_back)

    companion object {
        private const val PREFS = "dsh_plugin_settings"

        /** namespace 白名单：字母数字/点/横线/下划线，其余整串哈希（防 prefs key 注入）。 */
        private fun safeKey(ns: String): String =
            if (ns.isNotEmpty() && ns.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) ns
            else "ns-" + ns.hashCode().toUInt().toString(16)
    }
}

/**
 * 插件面板 WebView：加载 assets 宿主页，页面就绪后注入 client.js。
 * [clientPath] 是 SidePanelSection.clientPath（filesDir 内绝对路径，store 读取时已验过）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DshPluginWebView(clientPath: String, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var clientJs by remember(clientPath) { mutableStateOf<String?>(null) }
    LaunchedEffect(clientPath) {
        clientJs = withContext(Dispatchers.IO) {
            runCatching { File(clientPath).readText() }.getOrNull()
        }
    }
    val loadingText = stringResource(R.string.dsh_panel_loading)
    Box(modifier) {
        when {
            clientJs != null -> AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { appCtx ->
                    WebView(appCtx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = true
                        // file:// 宿主页 fetch 外部 API 的跨域放行（用户已豁免安全顾虑）：
                        // 插件要从网络拉数据的场景（如 dsh-desktop-pet 的 Petdex 通道），不开会全被 CORS 拦掉
                        settings.allowUniversalAccessFromFileURLs = true
                        setBackgroundColor(Color.TRANSPARENT)
                        addJavascriptInterface(DshHostBridge(appCtx), "LabHost")
                        // 装机调试期：捕获插件 JS 的 console/error 到 logcat（DshPanel 标签）
                        WebView.setWebContentsDebuggingEnabled(true)
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                                Log.i(TAG, "js[${m.messageLevel()}] ${m.message()} @${m.sourceId()}:${m.lineNumber()}")
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String?) {
                                Log.i(TAG, "host page ready: $url")
                                // 宿主页就绪后注入 client.js（evaluateJavascript 免去 file:// 跨域读文件）
                                view.evaluateJavascript(
                                    DshPluginHostLogic.buildLoaderScript(clientJs.orEmpty()),
                                    null,
                                )
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                // 渲染进程崩溃：销毁 WebView 防连锁崩溃，留在信息卡视图
                                Log.e(TAG, "render process gone")
                                (view.parent as? android.view.ViewGroup)?.removeView(view)
                                view.destroy()
                                return true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean {
                                Log.i(TAG, "nav request: ${request.url}")
                                // http(s) 导航不吞成 WebView 页面：交系统浏览器，宿主页保持原样
                                val scheme = request.url.scheme
                                if (scheme == "http" || scheme == "https") {
                                    runCatching {
                                        appCtx.startActivity(
                                            Intent(Intent.ACTION_VIEW, request.url)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                    return true
                                }
                                return false
                            }
                        }
                        loadUrl("file:///android_asset/dsh_host/host.html")
                    }
                },
            )
            else -> Text(
                text = loadingText,
                color = BrewMuted,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(16.dp),
            )
        }
    }
}
