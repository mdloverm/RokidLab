package com.rokidlab.phone.store

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.rokidlab.phone.ai.dsh.DshCommandLedger
import com.rokidlab.phone.ai.dsh.DshPetHostRuntime
import com.rokidlab.phone.ai.dsh.DshSandbox
import com.rokidlab.phone.ai.dsh.DshServiceBus
import com.rokidlab.phone.ai.dsh.DshSlotLedger
import com.rokidlab.phone.ai.dsh.DshThemeBridge
import com.rokidlab.phone.ai.dsh.DshThemeTokens
import com.rokidlab.phone.BuildConfig
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.dsh.SidePanelSectionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "DshPetOverlay"

/** 覆盖层首帧淡入时长（ms）：够短不拖沓，够长遮住一帧抖动。 */
private const val OVERLAY_REVEAL_FADE_MS = 120L

/**
 * 覆盖层显示兜底超时（ms）：迟迟收不到 petRect 时强制显示，防「有内容但不上报」时
 * 桌宠永久不可见。刻意设得较长——宿主端 Node 起来（1~3s）+ 插件拉配置、素材
 * （实测 3~6s）都要算进去；宁可慢一点也不能把加载画面放出来。
 */
private const val OVERLAY_REVEAL_TIMEOUT_MS = 10_000L

/** 本覆盖层在槽位台账（DshSlotLedger）里的表面身份；摘除时按它整面摘除。 */
internal const val DSH_SURFACE_OVERLAY = "overlay"

/**
 * 阶段 B（2026-11-25 时序修复）：overlay 加载 URL 与重载键的纯函数。
 * 端口为 null 时不带参数（fail-closed）；重载键必须随端口变化，否则宿主端就绪后
 * AndroidView.update 不会重新 loadClient，宠物永远拿不到宿主端的 config 路由。
 */
internal fun overlayHostUrl(proxyPort: Int?): String =
    "file:///android_asset/dsh_host/host.html?mode=overlay" +
        (proxyPort?.let { "&proxyPort=$it" }.orEmpty())

internal fun overlayReloadKey(clientPath: String, proxyPort: Int?): String =
    "$clientPath|${proxyPort ?: "none"}"

/** 触摸分发决策：是否交给 WebView + 新的锁定态。纯函数便于单测锁住拖拽不中断的不变式。 */
internal data class PetTouchDecision(val toWebView: Boolean, val locked: Boolean)

// MotionEvent action 常量值（JVM 单测不依赖 android.jar 的 stub）。
private const val ACT_DOWN = 0
private const val ACT_UP = 1
private const val ACT_MOVE = 2
private const val ACT_CANCEL = 3

/**
 * 触摸目标锁定（2026-11-25 真机「只有点击、拖拽无效」修复）：
 * - DOWN 命中宠物矩形 → 锁定 WebView，后续 MOVE/UP 不看当前坐标一律续传（拖拽不因
 *   手指滑出初始矩形而断裂，矩形 300ms 才更新跟不上手指）；
 * - 矩形外 DOWN → 穿透聊天页，且不锁定；无矩形同理；
 * - UP/CANCEL 解锁；锁定期间的其他 action（含多指）续传。
 * 通用机制，不针对具体插件，所有 overlay 桌宠一致生效。
 */
internal fun decidePetTouch(action: Int, locked: Boolean, inRect: Boolean): PetTouchDecision =
    when (action) {
        ACT_DOWN -> if (inRect) PetTouchDecision(true, true) else PetTouchDecision(false, false)
        ACT_UP, ACT_CANCEL -> if (locked) PetTouchDecision(true, false) else PetTouchDecision(false, false)
        else -> if (locked) PetTouchDecision(true, true) else PetTouchDecision(false, false)
    }

/**
 * 宠物覆盖层（2026-11-22）：全屏透明 WebView 跑"可点击桌宠"插件（dsh-codex-pet /
 * deepseek-harness-pets 实测同款：插件自绘 position:fixed 宠物 + 自处理点击/拖拽）。
 *
 * 交互分层（Android 侧按插件上报的宠物矩形分发）：
 * - 矩形内：事件交给 WebView → 插件 pointer 处理（点击挥手/拖拽挪位）
 * - 矩形外：dispatchTouchEvent 返回 false → 事件穿透到下层聊天页
 * 插件矩形经 host.js（?mode=overlay）每 300ms 扫描可见渲染元素并集上报（JS px = dp×dpr）。
 *
 * AI 联动：host.js 每 1s 经 [PetOverlayBridge.getLabAgentState] 拉发送中/失败状态，
 * 灌进 sessions 快照 store——插件宠物对 AI 轮次播 working/failed/得意 动画
 * （dsh 桌面同源机制，插件端已实测消费 sessions.list 快照）。
 */

/** 单例开关与 AI 状态源：侧栏宠物区块开关写这里，ChatPet 显示条件与覆盖层都读这里。 */
object DshPetOverlayState {

    private const val PREFS = "chat_pet_overlay"

    /** 插件桌宠开关（覆盖层显示、原生宠物隐藏的唯一切换点）。默认开：首次安装就见宠物。 */
    var liveEnabled by mutableStateOf(true)

    /** Lab AI 状态：聊天发送中（→ 插件播 working 动画）。ChatScreen 的 sending 同步进来。 */
    var labBusy by mutableStateOf(false)

    /** Lab AI 状态：最近一轮回答是否成功（PetTurnSignal.report 同步进来，失败 → failed 动画）。 */
    var labOk by mutableStateOf(true)

    /**
     * Lab AI 状态：等待用户确认（AWAITING_CONFIRM → 插件 pendingInteraction=true，
     * dsh 桌宠同源语义「举手等确认」）。PetTurnSignal.setWaitingConfirm 同步进来。
     */
    var labWaiting by mutableStateOf(false)

    /** 当前覆盖层运行的插件 client 路径（侧栏 store 里第一个可运行区块；皮肤 JS 不存这里，见 DshPetOverlay）。
     *  null = 无可运行插件。 */
    var clientPath by mutableStateOf<String?>(null)

    /**
     * 阶段 B（2026-11-25）：桌宠**宿主端**在 127.0.0.1 上的端口（null = 没在跑/启动失败）。
     * null 时 host.js 的 fetch 垫片不改写相对路径 → 插件请求照旧失败但**不伪冒数据**；
     * 换肤时随新皮肤重算（见 [DshPetOverlay] 的 LaunchedEffect），旧宿主同步停掉。
     */
    var proxyPort by mutableStateOf<Int?>(null)

    /**
     * 当前活跃插件声明的能力（阶段 D，2026-11-24）：与 [clientPath] 同源装载
     * （同一个 section 的 [SidePanelSection.capabilities]），供 seat 沙箱策略使用。
     *
     * ⚠️ 这只是**侧栏插件**分支的能力源。皮肤 JS 分支（[PetSkinStore.activeSkin] 带 jsPath）
     * 的能力**必须在调用时实时读皮肤 meta**（见 [activeCaps]）——换肤入口
     * （侧栏换装/主题套用/导入完成）都不经过 [sync]，而覆盖层 WebView 却会随
     * activeSkin 立即换 client；若在 sync 时快照，授权会滞留在错误的运行代码上
     * （第十五批，2026-11-25）。
     */
    var activeCapabilities by mutableStateOf<List<String>>(emptyList())
        private set

    /**
     * 覆盖层能力唯一出口（第十五批）：与覆盖层 client 取数顺序严格同源——
     * 皮肤 JS（jsPath 非空）在跑 → 读皮肤 meta 的 capabilities（snapshot state，调用时
     * 实时取，换肤即刻生效）；否则 → 侧栏 section 的声明（[activeCapabilities]）。
     * 两条链路都是 fail-closed：空表 = 未声明 = 零授权。
     */
    fun activeCaps(): Set<String> {
        PetSkinStore.activeSkin?.takeIf { it.jsPath != null }?.let { return it.capabilities.toSet() }
        return activeCapabilities.toSet()
    }

    /**
     * 覆盖层里**实际有可见宠物内容**（插件上报过非空交互矩形）。
     * false = 所选插件是 sidebar 型（无 overlay 槽）或还没渲染出来——
     * 此时显示条件回落到原生宠物，屏幕上永远有一只宠物（2026-11-22 装机反馈）。
     */
    var overlayHasContent by mutableStateOf(false)

    /** 进入聊天页 / 开关切换时同步：prefs → liveEnabled，皮肤装载，store → clientPath。 */
    fun sync(ctx: Context) {
        liveEnabled = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("enabled", true)
        // 皮肤先装载（T2：覆盖层取数依赖 activeSkin.jsPath；ChatPet 也装载但组合有先有后）
        PetSkinStore.loadActive(ctx)
        val section = runCatching {
            SidePanelSectionStore.list(ctx).firstOrNull { it.clientPath != null }
        }.getOrNull()
        clientPath = section?.clientPath
        // 阶段 D：能力声明与 clientPath 同源（侧栏分支的沙箱策略输入）。
        // 皮肤 JS 分支的能力不走这里——见 activeCaps()（调用时实时读皮肤 meta）。
        activeCapabilities = section?.capabilities.orEmpty()
    }

    /** 侧栏开关回调：落 prefs + 立即生效。 */
    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled).apply()
        liveEnabled = enabled
        sync(ctx)
    }
}

/**
 * 覆盖层根容器：持有 WebView 与最新宠物矩形，按矩形决定触摸分发。
 * - 矩形内 → [webView.dispatchTouchEvent]（插件处理点击/拖拽）
 * - 矩形外/无宠物 → false（Compose 树继续向下分发，聊天页正常可点）
 */
private class PetOverlayFrame(context: Context) : ViewGroup(context) {

    private val webView: WebView

    /** 插件上报的交互矩形（px，view 坐标系；null = 页面上暂无可交互宠物元素）。 */
    @Volatile
    var petRect: Rect? = null
        internal set

    init {
        webView = buildWebView(context)
        // 阶段 A：挂进主题令牌推送注册表（换配色/覆盖层变更实时到达）
        DshThemePush.register(webView)
        // C3：命令派发表面注册（覆盖层插件注册的命令从 / 菜单派发回本页）
        DshCommandDispatch.register(DSH_SURFACE_OVERLAY, webView)
        addView(
            webView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    override fun onDetachedFromWindow() {
        // 覆盖层摘除即注销（强引用防泄漏）；注册进 DshThemePush 时已折到主线程
        DshThemePush.unregister(webView)
        // B2：槽位台账整面摘除（shell.overlay 占位随覆盖层消失）
        DshSlotLedger.clearSurface(DSH_SURFACE_OVERLAY)
        DshCommandDispatch.unregister(DSH_SURFACE_OVERLAY, webView)
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildWebView(context: Context): WebView = WebView(context).apply {
        // 阶段 C/D（2026-11-24）：覆盖层沿用"桌宠取数需出站"的既有豁免（DshSandbox.overlayPolicy
        // 记录了这个不对称），但**调试只在 Debug 开**、file:// 互读恒关。
        val policy = DshSandbox.overlayPolicy(BuildConfig.DEBUG)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = policy.fileAccess
        settings.allowUniversalAccessFromFileURLs = policy.networkEgress
        settings.allowFileAccessFromFileURLs = false
        settings.allowContentAccess = false
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        // 🎬 首帧前不可见（2026-12-09 用户反馈「切到聊天页先闪一个花背景」）：
        // 全屏 WebView 的渲染进程冷启动 + 首次硬件合成完成前，像素层是空的，会先画出
        // 一片浅色/杂色（皮肤 idle.png 恰好是 256×256 实心米白，观感更接近"花背景"）。
        // setBackgroundColor 只管 View 层，挡不住内部渲染进程首帧。
        // alpha=0 不影响布局与脚本执行（区别于 INVISIBLE/零高——那会导致不测量、脚本不跑），
        // 只挡最终合成；onPageFinished + client 注入完成后再淡入（见 loadClient）。
        alpha = 0f
        addJavascriptInterface(PetOverlayBridge(this@PetOverlayFrame), "LabHost")
        if (policy.debuggable) WebView.setWebContentsDebuggingEnabled(true)
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                Log.i(TAG, "js[${m.messageLevel()}] ${m.message()} @${m.sourceId()}:${m.lineNumber()}")
                return true
            }
        }
    }

    /** 注入插件 client（宿主页就绪后 evaluateJavascript，与 DshPluginPanel 同款）。 */
    fun loadClient(clientJs: String, proxyPort: Int?) {
        // 每次（重新）装载都从不可见起步：换肤 / 端口变化会重新 loadUrl，同样有首帧空白
        webView.alpha = 0f
        // ⏱ 兜底：迟迟收不到 petRect（插件未上报 / 上报异常）时强制显示，防永远不可见。
        // 判据**不是** onPageFinished——实测 host ready 时插件还在画"加载中/配置失败"，
        // 那一刻显示就会闪加载画面（2026-12-09 日志：host ready 后 60ms 就 config fetch 失败）。
        webView.postDelayed({
            if (webView.alpha < 1f) {
                Log.w(TAG, "overlay reveal by timeout (no petRect within ${OVERLAY_REVEAL_TIMEOUT_MS}ms)")
                webView.alpha = 1f
            }
        }, OVERLAY_REVEAL_TIMEOUT_MS)
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                Log.i(TAG, "overlay host ready: $url")
                view.evaluateJavascript(
                    DshPluginHostLogic.buildLoaderScript(
                        clientJs,
                        DshThemeTokens.Default.snapshot(), // 阶段 A：装载前注入当前主题令牌
                    ),
                    null, // 淡入改由 setPetRect 驱动，见 reveal()
                )
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.e(TAG, "overlay render process gone")
                DshThemePush.unregister(view)
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                return true
            }
        }
        // 阶段 B：宿主端端口经 URL 传给 host.js 的 fetch 垫片（把 /dsh-pet-*/ 相对路径
        // 改写成 http://127.0.0.1:<port>/...）。端口为 null（未装宿主端/启动失败）时不带参数，
        // 插件照旧走原路径失败——fail-closed，不伪冒配置数据。
        webView.loadUrl(overlayHostUrl(proxyPort))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        measureChildren(widthMeasureSpec, heightMeasureSpec)
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            MeasureSpec.getSize(heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        getChildAt(0)?.layout(0, 0, r - l, b - t)
    }

    /** 触摸目标锁定：DOWN 命中矩形即锁定，MOVE/UP 续传，UP/CANCEL 解锁。 */
    private var touchingPet = false

    /**
     * 覆盖层淡入（2026-12-09）：判据是「插件真的画出了宠物」——即 host.js 上报了非空
     * 交互矩形（`setPetRect`）。**不能用 onPageFinished**：那一刻宿主端可能还没起、
     * 插件正在画加载态/配置失败态，提前显示就是用户看到的"闪一个花背景"。
     * 幂等：重复调用只在 alpha<1 时动画一次。
     */
    fun reveal() {
        webView.post {
            if (webView.alpha < 1f) {
                webView.animate().alpha(1f).setDuration(OVERLAY_REVEAL_FADE_MS).start()
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val rect = petRect
        val inRect = rect != null && rect.contains(ev.x.toInt(), ev.y.toInt())
        val decision = decidePetTouch(ev.actionMasked, touchingPet, inRect)
        touchingPet = decision.locked
        return if (decision.toWebView) webView.dispatchTouchEvent(ev) else false
    }
}

/** 覆盖层专用 bridge：宿主页（host.js overlay 模式）反向调 Android。 */
private class PetOverlayBridge(private val frame: PetOverlayFrame) {

    /** host.js 每 300ms 上报宠物交互矩形（Android px；空串 = 页面上没有可见宠物元素）。 */
    @JavascriptInterface
    fun setPetRect(json: String) {
        runCatching {
            if (json.isEmpty()) {
                frame.petRect = null
                DshPetOverlayState.overlayHasContent = false
                return
            }
            val o = JSONObject(json)
            val x = o.getInt("x")
            val y = o.getInt("y")
            frame.petRect = Rect(x, y, x + o.getInt("w"), y + o.getInt("h"))
            DshPetOverlayState.overlayHasContent = true
            // 宠物真的画出来了 → 此刻才让覆盖层可见（加载态/失败态不会进用户视野）
            frame.reveal()
        }.onFailure { Log.w(TAG, "setPetRect: ${it.message}") }
    }

    /** host.js 每 1s 拉取：Lab AI 状态（running=发送中 / waiting=等确认 / failed=上轮失败）灌 sessions 快照。 */
    @JavascriptInterface
    fun getLabAgentState(): String =
        """{"running":${DshPetOverlayState.labBusy},"waiting":${DshPetOverlayState.labWaiting},"failed":${!DshPetOverlayState.labOk}}"""

    /**
     * B2（2026-11-24）：槽位注册面全量上报（host.js notifySlots）。覆盖层是
     * shell.overlay seat 的占位信息来源——插件注册 shell.overlay 槽即点亮该 seat。
     * JavaBridge 线程 → 跳主线程写台账。
     */
    @JavascriptInterface
    fun onSlotsChanged(json: String) {
        val report = DshSlotLedger.parseReport(json) ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            DshSlotLedger.applyReport(DSH_SURFACE_OVERLAY, report)
        }
    }

    // ── C（2026-11-24）：服务面 / 命令台账 / ctx.theme（与面板桥同一套宿主后端）──

    @JavascriptInterface
    fun onServicesChanged(json: String) {
        DshServiceBus.parseReport(json)?.let { DshServiceBus.applyReport(DSH_SURFACE_OVERLAY, it) }
    }

    @JavascriptInterface
    fun onCommandsChanged(json: String) {
        DshCommandLedger.parseReport(json)?.let { DshCommandLedger.applyReport(DSH_SURFACE_OVERLAY, it) }
    }

    // ── 阶段 D 落地（2026-11-25）：覆盖层插件 → 宿主能力桥（与面板同一条网关）──

    /**
     * 插件调用宿主工具。能力经 [DshPetOverlayState.activeCaps] 调用时实时取
     * （皮肤 JS 分支读皮肤 meta；侧栏分支读 section 声明——两者必须与
     * 实际运行的 client 严格同源，否则授权会挂在错误的代码上）。
     */
    @JavascriptInterface
    fun callTool(name: String, argsJson: String): String {
        val caps = DshPetOverlayState.activeCaps()
        if (caps.isEmpty()) {
            return "{\"ok\":false,\"error\":\"plugin declares no dsh.capabilities\"}"
        }
        return ToolBridge.callBlocking(frame.context, name, argsJson, caps)
    }

    /** 能力发现：只列该插件被授权的工具。 */
    @JavascriptInterface
    fun listTools(): String {
        val caps = DshPetOverlayState.activeCaps()
        if (caps.isEmpty()) return "{\"tools\":[]}"
        return ToolBridge.listJson(frame.context, caps)
    }

    /**
     * 桌宠右键菜单「查余额」接桥（2026-11-25）：host.js 拦截 `/state` 后调本方法，
     * 用 Lab 在线配置账户的余额覆盖 standalone 的 `sections.balance`。
     * 返回 client 可直接塞进 `sections.balance.data` 的 JSON（见 [DshPetHostBridge]）。
     */
    @JavascriptInterface
    fun queryBalanceJson(): String = DshPetHostBridge.queryBalanceJson(frame.context)

    /**
     * 桌宠右键菜单「对话/碎碎念」接桥（2026-11-25）：host.js 拦截 `/chat`/`/whisper`
     * 后调本方法，用 Lab 的在线模型生成一句话回复。
     * @param requestJson `{"text":"…","whisper":false}`
     * @return `{"ok":true,"reply":"…"}` 或 `{"ok":false,"reason":…}`
     */
    @JavascriptInterface
    fun chatJson(requestJson: String): String = DshPetHostBridge.chatJson(frame.context, requestJson)

    // ── dsh ctx 三个 AI 座位（2026-11-25，阶段 C，与面板桥同名同签名）──

    /** `ctx.agentDefaultModel.currentSelection()` → `{provider,model}`。 */
    @JavascriptInterface
    fun currentSelectionJson(): String = DshCtxServiceBridge.currentSelectionJson(frame.context)

    /** `ctx.credentials.resolve(ref)` → `{value,source}` 或 `null`。 */
    @JavascriptInterface
    fun resolveCredentialJson(refEnv: String): String =
        DshCtxServiceBridge.resolveCredentialJson(frame.context, refEnv)

    /** `ctx.llm.stream(options)` → 标准 StreamChunk 数组串（收束式）。 */
    @JavascriptInterface
    fun llmStreamJson(optionsJson: String): String = DshCtxServiceBridge.llmStreamJson(frame.context, optionsJson)

    /** popupSelect 选项回传（C3）：按 requestId 找回发起方回调。 */
    @JavascriptInterface
    fun onCommandOptions(requestId: String, json: String) {
        DshCommandDispatch.deliverOptions(requestId, json)
    }

    @JavascriptInterface
    fun themeGet(): String = DshThemeBridge.getThemeJson()

    @JavascriptInterface
    fun themeSet(id: String): String = DshThemeBridge.setTheme(id).orEmpty()

    @JavascriptInterface
    fun themeRegister(definitionJson: String): String =
        DshThemeBridge.register(ownerPluginId(), definitionJson).fold(
            onSuccess = { "{\"handle\":${DshPluginHostLogic.jsQuote(it)}}" },
            onFailure = { "{\"error\":${DshPluginHostLogic.jsQuote(it.message ?: "register failed")}}" },
        )

    @JavascriptInterface
    fun themeOverride(source: String, tokensJson: String): String =
        DshThemeBridge.override(ownerPluginId(), source, tokensJson).fold(
            onSuccess = { "{\"handle\":${DshPluginHostLogic.jsQuote(it)}}" },
            onFailure = { "{\"error\":${DshPluginHostLogic.jsQuote(it.message ?: "override failed")}}" },
        )

    @JavascriptInterface
    fun themeDispose(handle: String) {
        DshThemeBridge.dispose(handle)
    }

    @JavascriptInterface
    fun themeInspect(): String = DshThemeBridge.inspectJson()

    /** 插件身份：槽位台账里本表面最新报告的 pluginId（运行时可得），查不到用表面名。 */
    private fun ownerPluginId(): String =
        DshSlotLedger.pluginIdOf(DSH_SURFACE_OVERLAY) ?: DSH_SURFACE_OVERLAY
}

/**
 * 宠物覆盖层：开关开启且有可运行 client 时挂在聊天页内容之上。
 * 取数顺序（T2，2026-11-23）：激活皮肤的 jsPath（桌宠插件包自带 client.js）优先，
 * 回落侧栏可运行插件（DshPetOverlayState.clientPath）。两者都是 snapshot state，
 * 换肤/切插件即时生效。client.js 一次性读盘注入（与 DshPluginPanel 同款流程）。
 */
@Composable
internal fun DshPetOverlay(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { DshPetOverlayState.sync(ctx) }
    val activeSkin = PetSkinStore.activeSkin
    val clientPath = activeSkin?.jsPath ?: DshPetOverlayState.clientPath
    // 皮肤切换：旧宿主必须停，新宿主按需起（动态↔静态来回切换的根因修复）
    // 逻辑：用 remember 记住上一个皮肤 id，LaunchedEffect 重启时先 stop 旧的再 start 新的。
    // 动态→静态（jsPath 变 null）也要 stop 旧的——否则 host 进程泄漏、占端口、新皮肤拿不到。
    val skinId = activeSkin?.id
    var lastSkinId by remember { mutableStateOf<String?>(null) }
    // ① 清理侧：旧 skin → 新 skin / 无 overlay 都要停掉宿主进程（泄漏 + 端口冲突是切肤之痛）
    LaunchedEffect(skinId) {
        val prev = lastSkinId
        if (prev != null && prev != skinId) {
            DshPetHostRuntime.stop(ctx, prev)
            Log.i(TAG, "切肤：停止旧宿主 $prev")
        }
        lastSkinId = skinId
    }
    if (clientPath == null) return
    var clientJs by remember(clientPath) { mutableStateOf<String?>(null) }
    var hostProxyPort by remember(clientPath) { mutableStateOf<Int?>(null) }
    // ② 启动侧：有 jsPath 才起宿主端（纯素材皮肤走 ChatPet 原生渲染，不起 Node）
    LaunchedEffect(clientPath) {
        clientJs = withContext(Dispatchers.IO) {
            runCatching { File(clientPath).readText() }.getOrNull()
        }
        hostProxyPort = if (skinId != null) withContext(Dispatchers.IO) {
            DshPetHostRuntime.ensureStarted(ctx, skinId).getOrNull()
        } else null
        DshPetOverlayState.proxyPort = hostProxyPort
        Log.i(TAG, "宿主端代理：skin=$skinId port=$hostProxyPort")
    }
    // ③ 看门狗（2026-11-26）：宿主 Node 会自行崩溃（proot 里实测 double free →
    //   signal 6 退出）。崩溃后前端所有 fetch 都失败、且没有任何路径会重启它 ——
    //   用户看到的就是「点动作没反应」。这里每 3s 探活，死了就重启。
    //   端口按皮肤稳定（DshPetHostRuntime.allocPort），正常重启后端口不变，
    //   WebView 无需重载，点动作立刻恢复；只有极端情况端口变了才走 reloadKey 重载。
    LaunchedEffect(skinId, clientPath) {
        if (skinId == null) return@LaunchedEffect
        while (true) {
            delay(3000)
            val port = withContext(Dispatchers.IO) { DshPetHostRuntime.reviveIfDead(ctx, skinId) }
            if (port == null) {
                delay(4000) // 启动失败（缺文件/端口耗尽）不要打满 CPU 地重试
                continue
            }
            if (port != hostProxyPort) {
                Log.i(TAG, "宿主端重启后端口变化：$hostProxyPort -> $port")
                hostProxyPort = port
                DshPetOverlayState.proxyPort = port
            }
        }
    }
    // 阶段 B 时序修复（2026-11-25 真机）：clientJs 先就位会触发重组、在端口启动前就
    // loadClient（URL 无 proxyPort）；随后端口就位但 tag 仍等于 clientPath ⇒ 永不重载。
    // 把端口纳入 reloadKey，端口从 null→实值时会再触发一次 loadClient 带上 proxyPort。
    //
    // 🚨 2026-12-09 再修：**有皮肤时必须等端口就绪才允许加载**。日志实证——
    // 端口未就绪就 loadUrl 会让插件 `fetch file:///dsh-pet-7340/config` 直接失败
    // （URL scheme "file" is not supported → 「配置加载失败」），插件随即画出加载/失败
    // 画面，3 秒后带端口重载才恢复正常。那 3 秒的加载画面就是用户反馈的"闪一个花背景"。
    // 等端口再装载：WebView 保持空白 + alpha=0，用户只看到原生 ChatPet 兜底，无闪烁。
    // 无皮肤（侧栏插件）不需要宿主端，照旧直接加载。
    val reloadKey = overlayReloadKey(clientPath, hostProxyPort)
    val canLoad = clientJs != null && (skinId == null || hostProxyPort != null)
    AndroidView(
        modifier = modifier,
        factory = { appCtx -> PetOverlayFrame(appCtx) },
        update = { frame ->
            val js = clientJs
            if (canLoad && js != null && frame.tag != reloadKey) {
                frame.tag = reloadKey
                frame.loadClient(js, hostProxyPort)
            }
        },
    )
}
