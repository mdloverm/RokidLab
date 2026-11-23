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
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.dsh.SidePanelSectionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "DshPetOverlay"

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
        clientPath = runCatching {
            SidePanelSectionStore.list(ctx).firstOrNull { it.clientPath != null }?.clientPath
        }.getOrNull()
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
        addView(
            webView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildWebView(context: Context): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        addJavascriptInterface(PetOverlayBridge(this@PetOverlayFrame), "LabHost")
        WebView.setWebContentsDebuggingEnabled(true)
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                Log.i(TAG, "js[${m.messageLevel()}] ${m.message()} @${m.sourceId()}:${m.lineNumber()}")
                return true
            }
        }
    }

    /** 注入插件 client（宿主页就绪后 evaluateJavascript，与 DshPluginPanel 同款）。 */
    fun loadClient(clientJs: String) {
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                Log.i(TAG, "overlay host ready: $url")
                view.evaluateJavascript(
                    DshPluginHostLogic.buildLoaderScript(clientJs),
                    null,
                )
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.e(TAG, "overlay render process gone")
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                return true
            }
        }
        webView.loadUrl("file:///android_asset/dsh_host/host.html?mode=overlay")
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

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val rect = petRect ?: return false
        if (rect.contains(ev.x.toInt(), ev.y.toInt())) {
            return webView.dispatchTouchEvent(ev)
        }
        return false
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
        }.onFailure { Log.w(TAG, "setPetRect: ${it.message}") }
    }

    /** host.js 每 1s 拉取：Lab AI 状态（running=发送中 / waiting=等确认 / failed=上轮失败）灌 sessions 快照。 */
    @JavascriptInterface
    fun getLabAgentState(): String =
        """{"running":${DshPetOverlayState.labBusy},"waiting":${DshPetOverlayState.labWaiting},"failed":${!DshPetOverlayState.labOk}}"""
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
    val clientPath = PetSkinStore.activeSkin?.jsPath ?: DshPetOverlayState.clientPath ?: return
    var clientJs by remember(clientPath) { mutableStateOf<String?>(null) }
    LaunchedEffect(clientPath) {
        clientJs = withContext(Dispatchers.IO) {
            runCatching { File(clientPath).readText() }.getOrNull()
        }
    }
    AndroidView(
        modifier = modifier,
        factory = { appCtx -> PetOverlayFrame(appCtx) },
        update = { frame ->
            val js = clientJs
            if (js != null && frame.tag != clientPath) {
                frame.tag = clientPath
                frame.loadClient(js)
            }
        },
    )
}
