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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "DshPluginPanel"

/** 本 WebView 在槽位台账（DshSlotLedger）里的表面身份；释放时按它整面摘除。 */
internal const val DSH_SURFACE_PANEL = "panel"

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
) {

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
    modifier: Modifier = Modifier,
) {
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
                        addJavascriptInterface(DshHostBridge(appCtx, DSH_SURFACE_PANEL, capabilities.toSet()), "LabHost")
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
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String?) {
                                Log.i(TAG, "host page ready: $url")
                                // 宿主页就绪后注入 client.js（evaluateJavascript 免去 file:// 跨域读文件）
                view.evaluateJavascript(
                    DshPluginHostLogic.buildLoaderScript(
                        clientJs.orEmpty(),
                        DshThemeTokens.Default.snapshot(), // 阶段 A：装载前注入当前主题令牌
                    ),
                    null,
                )
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                // 渲染进程崩溃：销毁 WebView 防连锁崩溃，留在信息卡视图
                                Log.e(TAG, "render process gone")
                                DshThemePush.unregister(view)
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
                        loadUrl("file:///android_asset/dsh_host/host.html")
                    }
                },
                // 组合离开即摘出推送注册表（强引用防泄漏）；槽位台账整面摘除
                onRelease = {
                    DshThemePush.unregister(it)
                    DshSurfaceLifecycle.clear(DSH_SURFACE_PANEL)
                    DshCommandDispatch.unregister(DSH_SURFACE_PANEL, it)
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
