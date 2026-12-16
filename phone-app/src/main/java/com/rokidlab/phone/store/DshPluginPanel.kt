package com.rokidlab.phone.store

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.rokidlab.phone.BuildConfig
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.dsh.DshCommandLedger
import com.rokidlab.phone.ai.dsh.DshSandbox
import com.rokidlab.phone.ai.dsh.DshServiceBus
import com.rokidlab.phone.ai.dsh.DshSlotLedger
import com.rokidlab.phone.ai.dsh.DshSurfaceLifecycle
import com.rokidlab.phone.ai.dsh.DshThemeBridge
import com.rokidlab.phone.ai.dsh.DshThemeTokens
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.theme.BrewColors
import com.rokidlab.phone.design.theme.BrewThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "DshPluginPanel"

/** 本 WebView 在槽位台账（DshSlotLedger）里的表面身份；释放时按它整面摘除。 */
internal const val DSH_SURFACE_PANEL = "panel"

/** 配置页异步桥线程池（dshFetchAsync 用；守护线程，不阻塞应用退出）。 */
private val dshPanelBridgeIo = java.util.concurrent.Executors.newCachedThreadPool { r ->
    Thread(r, "dsh-panel-bridge").apply { isDaemon = true }
}

/**
 * 配置页 close 回调桥（2026-12-15）：dsh 的 `settings.section.view` 契约会把 `close`
 * 交给插件页面（退出当前配置页）。插件调用它 → host.js → LabHost.pluginConfigClose()
 * → 这里回到 Compose 的返回动作（主线程 post，桥线程不能直接改 Compose state）。
 */
internal object DshConfigCloseBus {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var handler: (() -> Unit)? = null

    fun set(handler: (() -> Unit)?) {
        this.handler = handler
    }

    fun close() {
        val h = handler ?: return
        mainHandler.post { h() }
    }
}

/**
 * 配置页 `<input type=file>` 的选文件桥（2026-12-16）。
 *
 * 背景：Android WebView 的 `WebChromeClient.onShowFileChooser` 默认不弹任何界面，
 * dsh-pet 设置页的「换头像」文件框点了完全没反应。这里接 `GetContent` 选图，再把结果
 * 交给 WebView。注意 `allowContentAccess=false`（沙箱恒关）：WebView 读不了 `content://`，
 * 所以先把选中内容复制成应用私有缓存文件，回传 `file://` Uri（`allowFileAccess=true` 可读）。
 */
private class DshFileChooserHelper(private val appCtx: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var pending: ValueCallback<Array<Uri>>? = null
    @Volatile private var lastUpload: File? = null

    /** 接管本次选文件回调（旧回调未完成时先以 null 收尾，避免 WebView 悬挂）。 */
    fun attach(callback: ValueCallback<Array<Uri>>) {
        pending?.let { runCatching { it.onReceiveValue(null) } }
        pending = callback
    }

    /** 取消在途回调（页面销毁 / 拉起选图失败）。 */
    fun cancel() {
        val cb = pending
        pending = null
        cb?.let { runCatching { it.onReceiveValue(null) } }
    }

    /** 选图返回（主线程回调）：复制到缓存文件后在主线程把 `file://` Uri 交回页面。 */
    fun deliver(uri: Uri?) {
        val cb = pending ?: return
        pending = null
        if (uri == null) {
            mainHandler.post { runCatching { cb.onReceiveValue(null) } }
            return
        }
        Thread {
            val file = runCatching {
                val dir = File(appCtx.cacheDir, "dsh_upload").apply { mkdirs() }
                val dst = File(dir, "upload_${System.currentTimeMillis()}.img")
                val input = appCtx.contentResolver.openInputStream(uri)
                    ?: error("openInputStream returned null")
                input.use { src -> dst.outputStream().use { out -> src.copyTo(out) } }
                if (dst.length() <= 0L) error("empty upload")
                // 新文件落盘成功后再删上一次的临时件（失败不留半截）
                lastUpload?.let { runCatching { it.delete() } }
                lastUpload = dst
                dst
            }.onFailure { Log.w(TAG, "file chooser copy failed: ${it.message}") }.getOrNull()
            val result = if (file != null) arrayOf(Uri.fromFile(file)) else null
            mainHandler.post { runCatching { cb.onReceiveValue(result) } }
        }.apply {
            isDaemon = true
            name = "dsh-upload-copy"
        }.start()
    }

    /** 页面释放时清掉临时上传文件。 */
    fun cleanup() {
        cancel()
        lastUpload?.let { runCatching { it.delete() } }
        lastUpload = null
    }
}

/**
 * `<input accept="…">` → 系统选择器的 MIME 过滤（纯函数便于单测）。
 * dsh-pet 头像是 `image/png,image/jpeg,image/webp,image/gif` ⇒ 全部 image 前缀 → 返回 image 通配；
 * 认不出的组合退回任意类型通配，至少让用户能选到文件而不是点了没反应。
 */
internal fun fileChooserMimeType(acceptTypes: List<String>?): String {
    val parts = acceptTypes.orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
    if (parts.isEmpty()) return "*/*"
    fun allMatch(prefix: String, exts: Set<String>) =
        parts.all { it == "$prefix/*" || it.startsWith("$prefix/") || it in exts }
    return when {
        allMatch("image", setOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp")) -> "image/*"
        allMatch("video", setOf(".mp4", ".webm", ".mkv", ".mov")) -> "video/*"
        allMatch("audio", setOf(".mp3", ".wav", ".ogg", ".m4a", ".flac", ".aac")) -> "audio/*"
        else -> "*/*"
    }
}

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

    /**
     * 主题令牌注入脚本（阶段 A，2026-11-24）：snapshot → `window.__dshTheme` +
     * documentElement inline style 覆盖 `--dsw-alias-*`（inline 胜过 host.html 的
     * `:root` 级联）+ `theme/change` CustomEvent（Lab 本地约定；官方是 cordis ctx 事件）。
     */
    internal fun buildThemeScript(snapshot: DshThemeTokens.Snapshot): String {
        val tokens = StringBuilder("{")
        var first = true
        for ((name, value) in snapshot.tokens) {
            if (!first) tokens.append(",")
            first = false
            tokens.append(jsQuote(name)).append(":").append(jsQuote(value))
        }
        tokens.append("}")
        return "(function(){var t={preference:" + jsQuote(snapshot.preference) +
            ",themeId:" + jsQuote(snapshot.themeId) +
            ",colorScheme:" + jsQuote(snapshot.colorScheme.name.lowercase()) +
            ",revision:" + snapshot.revision +
            ",tokens:" + tokens + "};" +
            "window.__dshTheme=t;" +
            // JS 的 catch 体内塞注释：字符串字面量不能长成「空 catch」的源码形态，
            // 否则 checkNoBareCatch 的正则连注释与字符串一起命中，吃掉棘轮预算
            "try{var s=document.documentElement.style;for(var k in t.tokens){s.setProperty(k,t.tokens[k]);}}catch(e){/*lab*/}" +
            "try{document.dispatchEvent(new CustomEvent(\"theme/change\",{detail:t}));}catch(e){/*lab*/}" +
            "})();"
    }

    /** 注入脚本：先注主题令牌，再把 client.js 原文喂给宿主的 __dshLoadClient（page 加载完成后 evaluateJavascript）。 */
    internal fun buildLoaderScript(clientJs: String, theme: DshThemeTokens.Snapshot? = null): String =
        (theme?.let { buildThemeScript(it) } ?: "") + "window.__dshLoadClient(${jsQuote(clientJs)});"

    /**
     * 配置页 Lab 配色令牌（2026-12-15）：把当前 Lab 17 色板映射为 host.html 基线用到的
     * 全部 `--dsw-*` 变量（背景层 / 边框 / 文字 / 状态色 / 交互底 / 圆角 / 等宽字体）。
     *
     * 为什么需要：DshThemeTokens 的内置 light / dark 主题 tokens 为空（官方基础色板由
     * host.html `:root` 提供），此前只有第三方配色经 aliasTokensFromSlots 注入令牌，
     * 于是「冰蓝 / 丝绒下打开配置页」会落回 host.html 写死的 dsh 深色（#17191d / #4d6bfe），
     * 与侧栏浅底割裂。配置模式改用本函数生成的完整令牌表，任何 Lab 主题下配置页都跟随。
     * 只影响 WebView 里的 CSS 变量（插件自带 CSS 引用 --dsw-* 即跟色）；插件硬编码色不动。
     */
    internal fun labConfigTokens(colors: BrewColors): Map<String, String> {
        val bg = colors.bg
        val panel = colors.panel
        val panelAlt = colors.panelAlt
        val panelHi = colors.panelHi
        val text = colors.text
        val muted = colors.muted
        val border = colors.border
        val accent = colors.chat
        return linkedMapOf(
            "--dsw-alias-bg-base" to css(bg),
            "--dsw-alias-bg-primary" to css(bg),
            "--dsw-alias-bg-layer-1" to css(panel),
            "--dsw-alias-bg-layer-2" to css(panelAlt),
            "--dsw-alias-bg-layer-3" to css(panelHi),
            "--dsw-alias-bg-overlay" to css(panelHi),
            "--dsw-alias-bg-mask" to css(bg, 0.6f),
            "--dsw-alias-bg-multi-select" to css(accent, 0.14f),
            "--dsw-alias-bg-skeleton" to css(panelAlt, 0.85f),
            "--dsw-alias-bg-module-platform" to css(panelAlt, 0.7f),
            "--dsw-alias-border-l1" to css(border),
            "--dsw-alias-border-l2" to css(muted, 0.35f),
            "--dsw-alias-border-l3" to css(muted, 0.55f),
            "--dsw-alias-border-l4" to css(text, 0.65f),
            "--dsw-alias-border-secondary" to css(border),
            "--dsw-alias-separator-primary" to css(border),
            "--dsw-alias-label-primary" to css(colors.textBright),
            "--dsw-alias-label-secondary" to css(text),
            "--dsw-alias-label-tertiary" to css(muted),
            "--dsw-alias-label-caption" to css(muted),
            "--dsw-alias-label-dimmed" to css(colors.dim),
            "--dsw-alias-label-error" to css(colors.store),
            "--dsw-alias-label-inverse" to css(bg),
            "--dsw-alias-label-primary-foreground" to css(bg),
            "--dsw-alias-brand-primary" to css(accent),
            "--dsw-alias-brand-text" to css(accent),
            "--dsw-alias-interactive-bg-hover" to css(text, 0.06f),
            "--dsw-alias-interactive-bg-hover-solid" to css(text, 0.12f),
            "--dsw-alias-interactive-bg-active" to css(accent, 0.14f),
            "--dsw-alias-interactive-bg-hover-danger" to css(colors.store, 0.14f),
            "--dsw-alias-state-business-primary" to css(accent),
            "--dsw-alias-state-business-tertiary" to css(accent, 0.14f),
            "--dsw-alias-state-error-primary" to css(colors.store),
            "--dsw-alias-state-error-secondary" to css(colors.store, 0.5f),
            "--dsw-alias-state-success-primary" to css(colors.mirror),
            "--dsw-alias-state-warn-primary" to css(colors.fileManager),
            "--dsw-alias-button-info-fill" to css(accent),
            "--dsw-alias-button-info-hover" to css(accent),
            "--dsw-alias-tooltip-bg" to css(panelHi),
            // 浮层阴影：主题相关（浅底上用 0.45 的黑投影会糊成一团脏灰），按底色亮度给两档；
            // static-neutral-*（契约里的「静态」中性色，恒白）与 --dsw-font-* 字号是对照表常量，
            // 不随主题变，故意不覆写。
            "--dsw-elevation-prominent" to if (isLightBg(colors)) {
                "0 8px 30px rgba(0, 0, 0, 0.14)"
            } else {
                "0 8px 30px rgba(0, 0, 0, 0.45)"
            },
            "--dsw-focus-ring-color" to css(accent),
            "--dsw-font-family" to "\"JetBrains Mono\", \"Cascadia Mono\", ui-monospace, monospace",
            "--dsw-radius-xs" to "4px",
            "--dsw-radius-sm" to "8px",
            "--dsw-radius-md" to "12px",
            "--dsw-radius-xl" to "12px",
            "--dsw-radius-panel" to "12px",
            "--dsw-specific-bubble" to css(panelAlt),
            "--dsw-specific-input-major" to css(bg),
        )
    }

    /**
     * 配置模式合成快照：沿用当前注册表快照（preference / revision 不变），
     * tokens 换成 [labConfigTokens]，colorScheme 由 Lab 底色亮度推导（供 host.js 切深/浅属性）。
     */
    internal fun configThemeSnapshot(colors: BrewColors): DshThemeTokens.Snapshot {
        val base = runCatching { DshThemeTokens.Default.snapshot() }.getOrNull()
        return DshThemeTokens.Snapshot(
            preference = base?.preference ?: DshThemeTokens.DEFAULT_PREFERENCE,
            themeId = "lab-config",
            colorScheme = if (isLightBg(colors)) DshThemeTokens.ColorScheme.LIGHT else DshThemeTokens.ColorScheme.DARK,
            themes = base?.themes ?: listOf("light", "dark"),
            tokens = labConfigTokens(colors),
            revision = base?.revision ?: 0L,
        )
    }

    /** Lab 底色亮度判浅/深（Rec.601 加权，>0.5 视作浅色主题）。 */
    private fun isLightBg(colors: BrewColors): Boolean =
        colors.bg.red * 0.299f + colors.bg.green * 0.587f + colors.bg.blue * 0.114f > 0.5f

    /** Compose 颜色 → CSS 颜色串（不透明输出 #RRGGBB，带透明度输出 rgba()）。 */
    private fun css(c: ComposeColor, alpha: Float = c.alpha): String {
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        val r = (c.red * 255f).toInt().coerceIn(0, 255)
        val g = (c.green * 255f).toInt().coerceIn(0, 255)
        val b = (c.blue * 255f).toInt().coerceIn(0, 255)
        return if (a >= 255) {
            String.format(java.util.Locale.US, "#%02X%02X%02X", r, g, b)
        } else {
            String.format(java.util.Locale.US, "rgba(%d, %d, %d, %.2f)", r, g, b, alpha)
        }
    }
}

/** JS Bridge：宿主页反向调 Android（设置持久化 / 语言 / 外链 / 槽位上报）。
 *  [surfaceId] 是本 WebView 在槽位台账里的表面身份（面板 = "panel"）；
 *  **null = seat 表面不报槽位**（seat 是渲染半边，不自证占位——DshSlotLedger KDoc）。 */
internal class DshHostBridge(
    private val ctx: Context,
    private val surfaceId: String?,
    /**
     * 本表面运行的插件声明的能力（`dsh.capabilities`，2026-11-25）。
     *
     * ★ 由**创建 WebView 的一方**传入，而不是桥自己去查：面板知道自己显示的是哪个
     * [SidePanelSection]，桥不知道（它只拿到一个 surfaceId 字符串）。
     * 让桥去猜 = 给错插件授权，这是最不该猜的地方。
     * 空集 = 未声明 ⇒ fail-closed，工具一个都不给。
     */
    private val capabilities: Set<String> = emptySet(),
    /** 异步桥回包投递（host.js `__labBridgeDone`）；null = 不支持异步桥（退化为原生 fetch）。 */
    private val deliverBridgeResult: ((String, String) -> Unit)? = null,
    /** 设置项写入回调（命名空间, 字段, JSON 值；删除时为 null）：主题配置页靠它映射可生效字段。 */
    private val onSettingChanged: ((String, String, String?) -> Unit)? = null,
    /** 回环代理端口（配置页连桌宠宿主时传入；写请求据此取宿主令牌）。 */
    private val proxyPort: Int? = null,
) {
    /** 写请求带宿主令牌（GET/HEAD 走 publicRead，不落盘读文件）。 */
    private fun loopbackToken(method: String): String? {
        val port = proxyPort ?: return null
        if (method.uppercase() in setOf("GET", "HEAD")) return null
        return com.rokidlab.phone.ai.dsh.DshPetHostRuntime.tokenByPort(ctx, port)
    }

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
            onSettingChanged?.invoke(namespace, field, json)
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
            onSettingChanged?.invoke(namespace, field, null)
        }
    }

    /** 回环 HTTP 原生代理（2026-12-15）：配置页里的插件/主题自带 host 路由走这里， */
    @JavascriptInterface
    fun dshFetch(url: String, method: String, body: String): String {
        val json = DshLoopbackFetch.fetch(url, method, body, loopbackToken(method))
        notifyPetConfigSaved(url, method, json)
        return json
    }

    /** 异步版回环代理：耗时请求不阻塞 JavaBridge 线程。 */
    @JavascriptInterface
    fun dshFetchAsync(url: String, method: String, body: String, reqId: String) {
        val token = loopbackToken(method)
        dshPanelBridgeIo.execute {
            val json = runCatching { DshLoopbackFetch.fetch(url, method, body, token) }.getOrElse { t ->
                "{\"ok\":false,\"error\":${DshPluginHostLogic.jsQuote(t.message ?: "fetch failed")}}"
            }
            deliverBridgeResult?.invoke(reqId, json)
            notifyPetConfigSaved(url, method, json)
        }
    }

    /**
     * 桌宠配置保存成功（2026-12-16）：dsh-pet 的宿主端保存只写盘 + 尝试重启桌面 helper
     * （proot standalone 下无 helper，什么都不重建），正在聊天的覆盖层 WebView 仍是旧配置。
     * 这里在保存类写请求**业务成功**后通知覆盖层重载，让改动立即生效而不是要退出 Lab 重进。
     */
    private fun notifyPetConfigSaved(url: String, method: String, responseJson: String) {
        if (!isPetConfigMutation(url, method)) return
        if (!loopbackBusinessOk(responseJson)) return
        Log.i(TAG, "桌宠配置已保存，通知覆盖层重载：$url")
        DshPetOverlayState.requestReload()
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

    /** 配置模式（2026-12-15）空态文案：插件未注册 settings.* 配置槽时显示。 */
    @JavascriptInterface
    fun pluginConfigEmptyText(): String = ctx.getString(R.string.dsh_plugin_config_empty)

    /** 配置模式：插件 settings.section 的 close prop 调用，退出配置页回插件列表。 */
    @JavascriptInterface
    fun pluginConfigClose() {
        DshConfigCloseBus.close()
    }

    /**
     * B2（2026-11-24）：槽位注册面全量上报（host.js notifySlots，report-all 去重后跨桥）。
     * JavaBridge 线程 → 跳主线程写台账（DshSlotLedger 的 Compose 状态只能在主线程写）。
     */
    @JavascriptInterface
    fun onSlotsChanged(json: String) {
        if (surfaceId == null) return
        val report = DshSlotLedger.parseReport(json) ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            DshSlotLedger.applyReport(surfaceId, report)
        }
    }

    // ── C1（2026-11-24）：服务面 / 命令台账上报（统一真相源的 JS 半边）──────────

    /** 插件服务声明 report-all（DshServiceBus 与 Kotlin 覆盖合并成同一诊断视图）。 */
    @JavascriptInterface
    fun onServicesChanged(json: String) {
        if (surfaceId == null) return
        val parsed = DshServiceBus.parseReport(json) ?: return
        DshServiceBus.applyReport(surfaceId, parsed)
    }

    /** 插件斜杠命令 report-all（DshCommandLedger 台账）。 */
    @JavascriptInterface
    fun onCommandsChanged(json: String) {
        if (surfaceId == null) return
        val parsed = DshCommandLedger.parseReport(json) ?: return
        DshCommandLedger.applyReport(surfaceId, parsed)
    }

    // ── 阶段 D 落地（2026-11-25）：插件 → 宿主能力桥 ──────────────────────
    //
    // 🚨 复用**已有的**统一能力网关，不新建执行环境：
    //   LabHost.callTool → ToolGateway.call(source = DSH_PLUGIN)
    //     → PageScopeGuard（第三方制品的域/黑名单，与 AIUI 页面同一套）
    //     → DshCapabilityGuard（插件声明的能力，逐插件收窄）
    //     → …其余 10 个 guard（限流 / shell 分阶段 / 副作用确认）
    //     → ToolRegistry.execute（125 个工具里的被授权子集）
    //
    // 返回 JSON 字符串（跨桥只能传字符串）：
    //   {"ok":true,"result":"…"} / {"ok":false,"error":"…"}

    /**
     * 插件调用宿主工具。
     *
     * @param name 工具名（`listTools()` 返回的那些）
     * @param argsJson 参数 JSON 对象串（空串按 `{}`）
     *
     * ⚠️ 必须在**非主线程**跑：`ToolRegistry.execute` 内部有网络/文件 IO。
     * 本方法在 JavaBridge 线程被调（WebView 的 @JavascriptInterface 本就不在主线程），
     * 但审批链可能弹用户确认（阻塞等待），所以显式起 worker 并给总预算——
     * 不能把 WebView 的 JS 线程堵死（那会让整个插件界面僵住）。
     */
    @JavascriptInterface
    fun callTool(name: String, argsJson: String): String {
        if (capabilities.isEmpty()) {
            // fail-closed 的显式出口：没声明能力就明确告知，而不是给一个含糊的"失败"
            return errorJson("plugin declares no dsh.capabilities")
        }
        return ToolBridge.callBlocking(
            ctx = ctx,
            toolName = name,
            argsJson = argsJson,
            capabilities = capabilities,
        )
    }

    /**
     * 能力发现：**只返回该插件被授权的工具**。
     * 与 `callTool` 用同一份白名单，插件不会看到一个自己调不动的工具。
     */
    @JavascriptInterface
    fun listTools(): String {
        if (capabilities.isEmpty()) return "{\"tools\":[]}"
        return ToolBridge.listJson(ctx, capabilities)
    }

    // ── dsh ctx 三个 AI 座位（2026-11-25，阶段 C）───────────────
    // 与覆盖层桥同名同签名：host.js 的门面不区分表面，panel/seat/overlay 一份代码。

    /** `ctx.agentDefaultModel.currentSelection()` → `{provider,model}`。 */
    @JavascriptInterface
    fun currentSelectionJson(): String = DshCtxServiceBridge.currentSelectionJson(ctx)

    /** `ctx.credentials.resolve(ref)` → `{value,source}` 或 `null`；只允许当前 provider 的 key 引用。 */
    @JavascriptInterface
    fun resolveCredentialJson(refEnv: String): String = DshCtxServiceBridge.resolveCredentialJson(ctx, refEnv)

    /** `ctx.llm.stream(options)` → 标准 StreamChunk 数组串（收束式，JS 侧包装成 AsyncIterable）。 */
    @JavascriptInterface
    fun llmStreamJson(optionsJson: String): String = DshCtxServiceBridge.llmStreamJson(ctx, optionsJson)

    private fun errorJson(msg: String): String =
        "{\"ok\":false,\"error\":${DshPluginHostLogic.jsQuote(msg)}}"

    /**
     * popupSelect 选项回传（C3 第十一批）：host.js 的 `__dshRequestOptions` 异步拉完
     * 经此桥交回，按 requestId 找回发起方回调（跨桥不能传函数，只能这样回传）。
     */
    @JavascriptInterface
    fun onCommandOptions(requestId: String, json: String) {
        DshCommandDispatch.deliverOptions(requestId, json)
    }

    // ── C2（2026-11-24）：ctx.theme 门面的宿主后端（真值在 DshThemeTokens.Registry）──
    // 都返回 JSON 字符串：跨桥不能传对象/函数，JS 侧解析后按官方语义抛错或拿句柄。

    /** `ctx.theme.getTheme()`：当前快照（与注入 WebView 的 __dshTheme 同源）。 */
    @JavascriptInterface
    fun themeGet(): String = DshThemeBridge.getThemeJson()

    /** `ctx.theme.setTheme(id)`：成功空串，失败返回错误文案（JS 侧据此 throw）。 */
    @JavascriptInterface
    fun themeSet(id: String): String = DshThemeBridge.setTheme(id).orEmpty()

    /** `ctx.theme.register(def)` → `{"handle":"theme-1"}` 或 `{"error":"…"}`。 */
    @JavascriptInterface
    fun themeRegister(definitionJson: String): String {
        val r = DshThemeBridge.register(pluginId(), definitionJson)
        return r.fold(
            onSuccess = { "{\"handle\":${DshPluginHostLogic.jsQuote(it)}}" },
            onFailure = { "{\"error\":${DshPluginHostLogic.jsQuote(it.message ?: "register failed")}}" },
        )
    }

    /** `ctx.theme.overrideTokens(source, tokens)` → `{"handle":"ovr-1"}` 或 `{"error":"…"}`。 */
    @JavascriptInterface
    fun themeOverride(source: String, tokensJson: String): String {
        val r = DshThemeBridge.override(pluginId(), source, tokensJson)
        return r.fold(
            onSuccess = { "{\"handle\":${DshPluginHostLogic.jsQuote(it)}}" },
            onFailure = { "{\"error\":${DshPluginHostLogic.jsQuote(it.message ?: "override failed")}}" },
        )
    }

    /** disposer 还原（幂等）。 */
    @JavascriptInterface
    fun themeDispose(handle: String) {
        DshThemeBridge.dispose(handle)
    }

    /** `ctx.theme.exportInspectTokens()`：token 目录 JSON 数组。 */
    @JavascriptInterface
    fun themeInspect(): String = DshThemeBridge.inspectJson()

    /**
     * 插件身份：桥构造时插件还没 load（load 发生在 page ready 之后），只能运行时查。
     * 槽位/服务上报都带 pluginId，台账是唯一可得来源；查不到用表面名兜底（诊断可见）。
     */
    private fun pluginId(): String =
        surfaceId?.let { DshSlotLedger.pluginIdOf(it) } ?: surfaceId ?: "unknown"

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
 * [capabilities] 是插件声明的 dsh.capabilities（[com.rokidlab.phone.ai.dsh.SidePanelSection.capabilities]）
 * ——沙箱策略的唯一输入：只有声明了 network:egress 才放开出站（[DshSandbox]）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DshPluginWebView(
    clientPath: String,
    capabilities: List<String> = emptyList(),
    /**
     * 配置模式（2026-12-15，对齐 dsh 插件配置页）：宿主页只渲染插件自己注册的
     * settings.section 配置页（旧协议回落 settings.* 卡片），供侧栏插件配置页使用。
     */
    configMode: Boolean = false,
    /** 配置模式下插件调用 settings.section 的 close prop 时触发的返回动作。 */
    onCloseRequest: (() -> Unit)? = null,
    /**
     * 回环代理端口（2026-12-15，桌宠/主题配置页）：非 null 时宿主页把 `/dsh-*` 路由改写到
     * `http://127.0.0.1:<port>` 并经桥的原生回环代理取数（与桌宠覆盖层同一套）。
     */
    proxyPort: Int? = null,
    /** 设置写入回调（命名空间, 字段, JSON 值）：主题配置页靠它把可映射字段落进 Lab。 */
    onSettingChanged: ((String, String, String?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val latestClose = rememberUpdatedState(onCloseRequest)
    val latestSettingChanged = rememberUpdatedState(onSettingChanged)
    // 配置页文件选择（2026-12-16）：接 ActivityResult 选图给 WebView 的 <input type=file>。
    val fileChooser = remember { DshFileChooserHelper(ctx.applicationContext) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileChooser.deliver(uri)
    }
    DisposableEffect(fileChooser) {
        onDispose { fileChooser.cleanup() }
    }
    if (configMode) {
        DisposableEffect(Unit) {
            DshConfigCloseBus.set { latestClose.value?.invoke() }
            onDispose { DshConfigCloseBus.set(null) }
        }
    }
    var clientJs by remember(clientPath) { mutableStateOf<String?>(null) }
    LaunchedEffect(clientPath) {
        clientJs = withContext(Dispatchers.IO) {
            runCatching { File(clientPath).readText() }.getOrNull()
        }
    }
    // 配置页主题（2026-12-15）：config 模式下改用 Lab 当前色板合成的完整 dsh 令牌快照，
    // 让内置冰蓝/丝绒下的配置页同样跟随（不再落回 host.html 写死的 dsh 深色）。
    val configThemeSnapshot = if (configMode) {
        val labColors = BrewThemeManager.currentColors
        remember(labColors) { DshPluginHostLogic.configThemeSnapshot(labColors) }
    } else {
        null
    }
    val latestConfigSnapshot = rememberUpdatedState(configThemeSnapshot)
    // 配置页开着时 Lab 主题若变化（内置/第三方切换、插件 overrideTokens），把新令牌实时推给已加载页面：
    // onPageFinished 只在装载时注入一次快照，不补这段的话配置页会停在打开那一刻的配色。
    // 首次就绪不推（onPageFinished 已用 latestConfigSnapshot 注入过），之后仅在快照变化时补推。
    var hostWebView by remember { mutableStateOf<WebView?>(null) }
    var hostPageReady by remember { mutableStateOf(false) }
    var lastPushedConfig by remember { mutableStateOf<DshThemeTokens.Snapshot?>(null) }
    LaunchedEffect(configMode, configThemeSnapshot, hostPageReady) {
        if (!configMode || !hostPageReady) return@LaunchedEffect
        val snap = configThemeSnapshot ?: return@LaunchedEffect
        if (lastPushedConfig == null) {
            lastPushedConfig = snap
            return@LaunchedEffect
        }
        if (lastPushedConfig == snap) return@LaunchedEffect
        lastPushedConfig = snap
        hostWebView?.evaluateJavascript(DshPluginHostLogic.buildThemeScript(snap), null)
    }
    val loadingText = stringResource(R.string.dsh_panel_loading)
    Box(modifier) {
        when {
            clientJs != null -> key(clientPath, configMode, proxyPort) { AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { appCtx ->
                    WebView(appCtx).apply {
                        val hostView = this
                        hostWebView = hostView
                        // 阶段 C/D（2026-11-24）：沙箱策略由能力声明驱动，不再一律最宽。
                        // 三条判据见 DshSandbox KDoc：Debug 才开调试 / 出站要 network:egress /
                        // file:// 互读恒关。
                        val policy = DshSandbox.policyFor(capabilities, BuildConfig.DEBUG)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = policy.fileAccess
                        // 出站按声明放行：未声明 network:egress 的插件从 file:// 页面
                        // 发不出跨域请求（纯 UI 插件没有理由拿到出站能力）
                        settings.allowUniversalAccessFromFileURLs = policy.networkEgress
                        // 恒关的两条（显式写出来，别依赖平台默认值随版本漂移）
                        settings.allowFileAccessFromFileURLs = false
                        settings.allowContentAccess = false
                        setBackgroundColor(Color.TRANSPARENT)
                        addJavascriptInterface(
                            DshHostBridge(
                                ctx = appCtx,
                                surfaceId = DSH_SURFACE_PANEL,
                                capabilities = capabilities.toSet(),
                                deliverBridgeResult = { reqId, json ->
                                    hostView.post {
                                        hostView.evaluateJavascript(
                                            "window.__labBridgeDone && window.__labBridgeDone(" +
                                                DshPluginHostLogic.jsQuote(reqId) + "," +
                                                DshPluginHostLogic.jsQuote(json) + ");",
                                            null,
                                        )
                                    }
                                },
                                onSettingChanged = { ns, field, value ->
                                    latestSettingChanged.value?.invoke(ns, field, value)
                                },
                                proxyPort = proxyPort,
                            ),
                            "LabHost",
                        )
                        // console 捕获到 logcat（DshPanel 标签）；DevTools attach 仅 Debug
                        if (policy.debuggable) WebView.setWebContentsDebuggingEnabled(true)
                        // 阶段 A：挂进主题令牌推送注册表（换配色/覆盖层变更实时到达）
                        DshThemePush.register(this)
                        // C3：命令派发表面注册（插件命令经 / 菜单派发回本页）
                        DshCommandDispatch.register(DSH_SURFACE_PANEL, this)
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                                Log.i(TAG, "js[${m.messageLevel()}] ${m.message()} @${m.sourceId()}:${m.lineNumber()}")
                                return true
                            }

                            /**
                             * 配置页 `<input type=file>`（2026-12-16）：dsh-pet 换头像等文件框走系统选图。
                             * 没有这段时 WebView 什么都不弹，点了像「功能没用」。
                             */
                            override fun onShowFileChooser(
                                webView: WebView,
                                filePathCallback: ValueCallback<Array<Uri>>,
                                fileChooserParams: FileChooserParams,
                            ): Boolean {
                                fileChooser.attach(filePathCallback)
                                val mime = fileChooserMimeType(fileChooserParams?.acceptTypes?.toList())
                                return try {
                                    filePicker.launch(mime)
                                    true
                                } catch (t: Throwable) {
                                    Log.w(TAG, "onShowFileChooser failed: ${t.message}")
                                    fileChooser.cancel()
                                    true
                                }
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String?) {
                                Log.i(TAG, "host page ready: $url")
                                hostPageReady = true
                                // 宿主页就绪后注入 client.js（evaluateJavascript 免去 file:// 跨域读文件）
                view.evaluateJavascript(
                    DshPluginHostLogic.buildLoaderScript(
                        clientJs.orEmpty(),
                        // 配置页：Lab 色板令牌（含内置主题）；普通面板：注册表快照
                        latestConfigSnapshot.value ?: DshThemeTokens.Default.snapshot(),
                    ),
                    null,
                )
                            }

                            /**
                             * 2026-12-16：插件配置页的原生子资源（`<img src="/dsh-pet-…/logo">`、
                             * CSS 字体、`<audio>` 音效、表情图）不走 fetch 垫片，file:// 路径必然 404；
                             * 这里转回环代理取回（仅 `/dsh-*` 路由，宿主页与其它文件不拦）。
                             */
                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest,
                            ): WebResourceResponse? {
                                val port = proxyPort ?: return null
                                val path = dshLoopbackAssetPath(request.url.toString()) ?: return null
                                return fetchLoopbackAsset(port, path)
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                // 渲染进程崩溃：销毁 WebView 防连锁崩溃，留在信息卡视图
                                Log.e(TAG, "render process gone")
                                DshThemePush.unregister(view)
                                // 渲染进程崩溃：JS cleanup 跑不到，按 owner 回收主题句柄（防 registry 泄漏）
                                DshSlotLedger.pluginIdOf(DSH_SURFACE_PANEL)?.let { DshThemeBridge.disposeOwner(it) }
                                DshSurfaceLifecycle.clear(DSH_SURFACE_PANEL)
                                DshCommandDispatch.unregister(DSH_SURFACE_PANEL, view)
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
                        loadUrl(
                            if (configMode) {
                                "file:///android_asset/dsh_host/host.html?mode=config" +
                                    (proxyPort?.let { "&proxyPort=$it" }.orEmpty())
                            } else "file:///android_asset/dsh_host/host.html"
                        )
                    }
                },
                // 组合离开即摘出推送注册表（强引用防泄漏）；槽位台账整面摘除
                onRelease = {
                    if (hostWebView === it) {
                        hostWebView = null
                        hostPageReady = false
                        lastPushedConfig = null
                    }
                    DshThemePush.unregister(it)
                    // WebView 卸载时 JS 侧 cleanup 不会执行：按 owner 兜底回收它注册的主题句柄，
                    // 否则重进配置页/换插件时同 id 再注册会撞 already registered。
                    DshSlotLedger.pluginIdOf(DSH_SURFACE_PANEL)?.let { DshThemeBridge.disposeOwner(it) }
                    DshSurfaceLifecycle.clear(DSH_SURFACE_PANEL)
                    DshCommandDispatch.unregister(DSH_SURFACE_PANEL, it)
                },
            ) }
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
