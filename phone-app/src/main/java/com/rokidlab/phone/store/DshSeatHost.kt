package com.rokidlab.phone.store

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.rokidlab.phone.BuildConfig
import com.rokidlab.phone.ai.dsh.DshSandbox
import com.rokidlab.phone.ai.dsh.DshSeat
import com.rokidlab.phone.ai.dsh.DshSlotLedger
import com.rokidlab.phone.ai.dsh.DshThemeTokens
import com.rokidlab.phone.ai.dsh.PetSkinStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder

private const val TAG = "DshSeatHost"

/**
 * Compose seat 宿主（2026-11-24，阶段 B 第二批：动态 slot 桥的渲染半边）。
 *
 * 机制（对齐官方 ui-layout SlotMap 的 seat 心智，见 DshSeatMap KDoc）：
 * 1. 全量 client 在面板/覆盖层 WebView 真跑着（唯一占位信息来源——seat 表面不上报，
 *    防「自证占位」死循环，见 DshSlotLedger KDoc）；
 * 2. host.js notifySlots 把注册面全量上报进 DshSlotLedger（report-all，按表面整表替换）；
 * 3. 本文件按 seat 占位把同一 client.js 再挂一个 **seat 过滤 WebView**
 *    （`host.html?seat=<槽名>`，host.js 只渲染精确命中该槽名的条目），插进 Compose
 *    布局的对应位置；
 * 4. 插件重载/卸载：host.js LIFO 回收 → notifySlots 报空 → 台账清占位 → seat 重组回落
 *    原生 Spacer/空态——dispose 回收链闭环（B2 验收项）。
 *
 * 取数顺序：激活皮肤 jsPath 优先，回落侧栏可运行插件——即「当前活跃 web 插件」。
 * 侧栏来源走 [DshPetOverlayState.sidePanelClientPath]（2026-12-14 从覆盖层专用 clientPath
 * 拆出，避免 12-13「覆盖层只认 JS 皮肤」修复把 seat 回落一起打断）。它没注册 seat 槽 →
 * seat 永远空座，零成本。
 */

/** 当前活跃 web 插件的 client.js 路径（皮肤 JS 优先，回落侧栏可运行插件）。 */
private fun activeClientPath(): String? =
    PetSkinStore.activeSkin?.jsPath ?: DshPetOverlayState.sidePanelClientPath

/**
 * 当前活跃插件声明的能力（沙箱策略输入）。
 *
 * 取数顺序与 [activeClientPath] 严格同源（第十五批，2026-11-25 收口）：皮肤 JS 在跑 →
 * 读皮肤 meta 的 capabilities（安装时从包内 package.json 抄进 meta，第十五批收口前的
 * 「皮肤恒零授权」不对称就此解除）；回落侧栏 section 的能力声明。
 * 统一走 [DshPetOverlayState.activeCaps]（snapshot state 调用时实时取——换肤入口不经过
 * [DshPetOverlayState.sync]，快照会让授权滞留在错误的运行代码上）。
 *
 * ⚠️ 刻意不做"按 clientPath 反查 section"：section 列表是 IO 读盘的，在组合里同步读
 * 会卡帧。改用一次性的进程内缓存（[DshPetOverlayState.sidePanelClientPath] 与 section 同源装载）。
 */
private fun activeCapabilities(): List<String> = DshPetOverlayState.activeCaps().toList()

/**
 * 输入区 dock seat（`conversation.input.dock` 族）：插在文字输入与工具行之间。
 * **原行改写锚点**（ChatModule ART 体积红线，净行数必须为零）：空座 = 原
 * `Spacer(Modifier.height(8.dp))`，布局零变化；占位 = dock WebView（96dp 上限）+ 分隔。
 * EVA 的 sync plate（真实上下文占用条）就落这里——消费第七批 tokenUsage/contextPressure 投影。
 */
@Composable
internal fun ChatInputDockSeat() {
    val occupied = DshSlotLedger.isOccupied(DshSeat.INPUT_DOCK)
    val clientPath = activeClientPath()
    val slotName = DshSlotLedger.firstSlotOf(DshSeat.INPUT_DOCK)
    if (!occupied || clientPath == null || slotName == null) {
        Spacer(Modifier.height(8.dp))
        return
    }
    Column {
        DshSeatWebView(
            clientPath = clientPath,
            slotName = slotName,
            seatCapabilities = activeCapabilities(),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 96.dp),
        )
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * 会话顶栏 utilities seat（`conversation.session.header.utilities`，B3 2026-11-24）。
 *
 * 官方是 **single** 型：占位者占据该座位（不是并排）。Lab 的对应位置是 ChatHeader 的
 * 标题区之后、本机模式按钮之前——插件在这里放自己的顶栏控件（EVA 的驾驶员开关即此类）。
 * 空座 = 零宽（Composable 不进布局），**不改动现有四个图标按钮**：single 语义下若插件
 * 占位仍要保留 Lab 原生控件（否则用户失去设置入口），Lab 的处理是"座位让位但不夺权"，
 * 这是与官方 single 替换语义的**已知差异**，如实记录。
 */
@Composable
internal fun ChatHeaderUtilitiesSeat() {
    DshSeatSlot(DshSeat.HEADER_UTILITIES, Modifier.fillMaxHeight())
}

/**
 * 品牌位 seat（`sidebar.brand.mark`，B3 2026-11-24）。
 *
 * 官方 `sidebar.brand.mark` 是 single：占位者替换品牌标识。Lab 的对应位置是侧栏版头
 * 的 mark 徽章——这本来就是"可替换的识别物"（主题包也能换它），替换语义落地无损。
 * 占位时插件渲染面**取代** mark 图；空座 = 调用方保持原样（[occupied] 判据）。
 */
@Composable
internal fun SidebarBrandMarkSeat(modifier: Modifier = Modifier) {
    DshSeatSlot(DshSeat.BRAND, modifier, preferredSlots = listOf("sidebar.brand.mark"))
}

/**
 * 通用 seat 槽：占位判定 → 渲染 ≤96dp 高（宽度由调用方给）的过滤 WebView。
 * [preferredSlots] 让同一 seat 下的多个官方槽名有稳定优先级（BRAND 同时收
 * `sidebar.brand.mark` / `sidebar.brand.name` / `conversation.hero.brand.mark`，
 * 品牌位只应取 mark）。
 */
@Composable
private fun DshSeatSlot(
    seat: DshSeat,
    modifier: Modifier = Modifier,
    preferredSlots: List<String>? = null,
) {
    val occupied = DshSlotLedger.isOccupied(seat)
    val clientPath = activeClientPath()
    val slotName = if (preferredSlots != null) {
        preferredSlots.firstOrNull { DshSlotLedger.hasSlot(it) }
    } else {
        DshSlotLedger.firstSlotOf(seat)
    }
    if (!occupied || clientPath == null || slotName == null) return
    DshSeatWebView(
        clientPath = clientPath,
        slotName = slotName,
        seatCapabilities = activeCapabilities(),
        modifier = modifier.heightIn(max = 96.dp),
    )
}
/**
 * 会话体内一轮回答的**尾部特性位**（`conversation.chat.turnTail`，第十二批 2026-11-24）。
 *
 * 官方 **list** 型：`owner props = {turn, seq, openFile}`，语义是「一轮完成后、标准动作行
 * 之前的特性条目」，新 id 加一条、没内容的条目返回 null。
 *
 * ## 🚨 Lab 限额（必须知道的设计约束）
 * 官方在同一个 JS 运行时里轻量挂 N 条；Lab 每个 seat 是一个 **WebView**（重量单位）。
 * 30 轮对话挂 30 个 WebView 必然 OOM + 滚动卡死。所以 Lab **只给最新一轮完成的 AI 消息**
 * 渲染（[isLatestTurn]），历史消息不挂。
 *
 * 这不是"偷懒"，是"要么限额、要么整批做不了"——25 轮的历史里插件尾巴几乎没人看，
 * 而"刚完成这一轮"才是插件真正想接的时刻（EVA 的同步完成条、用量统计都属此类）。
 *
 * ## 空座
 * 未占位 / 不是最新轮 / 正在流式 ⇒ 零高（不占布局，观感与改造前完全一致）。
 */
@Composable
internal fun ChatTurnTailSeat(isLatestTurn: Boolean) {
    if (!isLatestTurn) return
    val occupied = DshSlotLedger.isOccupied(DshSeat.TURN_TAIL)
    val clientPath = activeClientPath()
    val slotName = DshSlotLedger.firstSlotOf(DshSeat.TURN_TAIL)
    if (!occupied || clientPath == null || slotName == null) return
    Spacer(Modifier.height(6.dp))
    DshSeatWebView(
        clientPath = clientPath,
        slotName = slotName,
        seatCapabilities = activeCapabilities(),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 120.dp),
    )
}

/**
 * 代码块接管位（`conversation.chat.markdown.fence`，第十二批 2026-11-24）。
 *
 * 官方 **hoc** 型：围绕一个 Markdown 代码块的层，内容是纯 code block。
 * Lab 的接入点是 `ChatMarkdownBody` 的 `is MdBlock.Code` 分支。
 *
 * ## 两条限额（与 turnTail 同源：WebView 是重量单位）
 * 1. **按语言**：插件必须在 def 里声明 `language`/`languages`（`DshSeatMeta`），
 *    未声明 = 一个块都不接管（fail-closed）。Lab 无法执行插件的判断函数，只能读静态声明。
 * 2. **按条数**：单条消息最多接管**一个**代码块（调用方传 `claim=true` 的那个），
 *    其余回落原生 `CodeBlockCard`。避免一条长回答里多个代码块各起一个 WebView。
 *
 * ## 兜底
 * [fallback] 是原生渲染；插件 WebView 创建/加载失败时**必须回落**它——
 * 宁可显示普通代码块，也不能给用户一个空白的洞。
 */
@Composable
internal fun ChatMarkdownFenceSeat(
    language: String,
    /** 本块是否被选中接管（调用方按「语言匹配 + 该消息内第一个」判定） */
    claim: Boolean,
    /** 原生代码块渲染（接管失败/未接管时用） */
    fallback: @Composable () -> Unit,
) {
    val occupied = DshSlotLedger.isOccupied(DshSeat.MARKDOWN_FENCE)
    val clientPath = activeClientPath()
    val slotName = DshSlotLedger.firstSlotOf(DshSeat.MARKDOWN_FENCE)
    if (!occupied || !claim || clientPath == null || slotName == null) {
        fallback()
        return
    }
    val langs = DshSlotLedger.fenceLanguages()
    if (language.lowercase() !in langs) {
        fallback()
        return
    }
    // 超时兜底（与 WebRenderCard 同款纪律）：WebView 起不来 / 插件没画出内容，
    // 到点就**一次性**回落原生块，之后不再重试（否则每次重组都重起一个 WebView）。
    // ⚠️ 不做"预载 0 高度"那套：Android 上 0 高 WebView 不测量、脚本常常不执行，
    // 会变成"永远等不到 loaded"的死等。
    var failed by remember(clientPath, slotName, language) { mutableStateOf(false) }
    var loaded by remember(clientPath, slotName, language) { mutableStateOf(false) }
    LaunchedEffect(clientPath, slotName, language) {
        kotlinx.coroutines.delay(FENCE_LOAD_TIMEOUT_MS)
        if (!loaded) failed = true
    }
    if (failed) {
        fallback()
        return
    }
    DshSeatWebView(
        clientPath = clientPath,
        slotName = slotName,
        seatCapabilities = activeCapabilities(),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp, max = 240.dp),
        onLoaded = { loaded = true },
    )
}

/** fence WebView 的装载超时（超过即回落原生代码块，不再重试）。 */
private const val FENCE_LOAD_TIMEOUT_MS = 6_000L

/**
 * seat 过滤 WebView：加载 `host.html?seat=<槽名>` + 活跃插件的 client.js。
 * 与 DshPluginWebView 同款安全边界（assets 宿主页 + filesDir client，外链交系统浏览器）；
 * 差异点：①URL 带 seat 参数；②桥不报槽位（surfaceId = null，seat 不自证占位）；
 * ③主题令牌照常注入（阶段 A 注册表）——EVA sync plate 的配色随 Lab 主题走。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DshSeatWebView(
    clientPath: String,
    slotName: String,
    /** 插件声明的能力（沙箱策略输入，[DshSandbox.seatPolicy]）；空 = 保守档 */
    seatCapabilities: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    /** 页面就绪 + client 已注入后的回调（fence 用它做"装载成功"判据，超时则回落原生块）。 */
    onLoaded: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    var clientJs by remember(clientPath) { mutableStateOf<String?>(null) }
    LaunchedEffect(clientPath) {
        clientJs = withContext(Dispatchers.IO) {
            runCatching { File(clientPath).readText() }.getOrNull()
        }
    }
    val js = clientJs ?: return
    // ⚠️ 必须用 key(clientPath) 包一层：AndroidView 的 factory 只跑一次，闭包会把
    // clientPath 首值焊死在 WebView 里——换插件/换皮肤时旧 client 会残留在 seat 中
    // （旧槽位还挂着、新插件不生效）。key 变化 = 旧 AndroidView 走 onRelease、
    // 新 factory 建新 WebView，与「注册表按表面整表替换」的语义对齐。
    key(clientPath, slotName, seatCapabilities) {
        AndroidView(
            modifier = modifier,
            factory = { appCtx ->
                WebView(appCtx).apply {
                    // 阶段 C/D（2026-11-24）：seat 与面板同档（同一插件的另一渲染面），
                    // 出站按能力声明、调试仅 Debug、file:// 互读恒关。
                    val policy = DshSandbox.seatPolicy(seatCapabilities, BuildConfig.DEBUG)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = policy.fileAccess
                    settings.allowUniversalAccessFromFileURLs = policy.networkEgress
                    settings.allowFileAccessFromFileURLs = false
                    settings.allowContentAccess = false
                    setBackgroundColor(Color.TRANSPARENT)
                    // seat 表面不报槽位（surfaceId = null）：占位判定只认面板/覆盖层
                    addJavascriptInterface(DshHostBridge(appCtx, null, seatCapabilities.toSet()), "LabHost")
                    if (policy.debuggable) WebView.setWebContentsDebuggingEnabled(true)
                    DshThemePush.register(this)
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                            Log.i(TAG, "js[${m.messageLevel()}] ${m.message()}")
                            return true
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            view.evaluateJavascript(
                                DshPluginHostLogic.buildLoaderScript(
                                    js,
                                    DshThemeTokens.Default.snapshot(),
                                ),
                            ) { onLoaded?.invoke() }
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            Log.e(TAG, "seat render process gone: $slotName")
                            DshThemePush.unregister(view)
                            (view.parent as? android.view.ViewGroup)?.removeView(view)
                            view.destroy()
                            return true
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean {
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
                    val seatParam = URLEncoder.encode(slotName, "UTF-8")
                    loadUrl("file:///android_asset/dsh_host/host.html?seat=$seatParam")
                }
            },
            onRelease = { DshThemePush.unregister(it) },
        )
    }
}
