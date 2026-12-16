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
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import com.rokidlab.phone.ai.dsh.DshSurfaceLifecycle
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

/** P2-E：回环代理单响应上限（图片/font 足够，挡住异常源把 WebView 撑 OOM）。 */
private const val MAX_DSH_FETCH_BYTES = 32 * 1024 * 1024

/** 按上限读流；超限直接抛，调用方按「代理失败」处理而不是返回半截 body。 */
private fun readCapped(src: java.io.InputStream, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = src.read(buf)
        if (n < 0) break
        total += n
        if (total > max) throw java.io.IOException("dshFetch response too large: $total > $max")
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/**
 * dsh 回环 HTTP 原生代理（2026-12-13，2026-12-15 抽公共）：把插件/主题配置页的
 * `/dsh-pet-N/config|models|pic|thumb|font` 等请求从 WebView fetch 改由本进程直连回环，
 * 绕开 standalone 0.4.x 的 `Origin: null` 门禁（详见 [PetOverlayBridge.dshFetch] KDoc）。
 *
 * 安全边界：只允许 127.0.0.1 / localhost；只放行 GET/POST/HEAD；不跟随重定向。
 * 覆盖层与配置页（[com.rokidlab.phone.store.DshHostBridge]）共用同一实现。
 */
internal object DshLoopbackFetch {
    private const val TAG = "DshLoopbackFetch"

    fun fetch(url: String, method: String, body: String, token: String? = null): String {
        return runCatching {
            val u = java.net.URL(url)
            val host = u.host ?: ""
            if (host != "127.0.0.1" && host != "localhost") {
                return "{\"ok\":false,\"error\":\"host not allowed\"}"
            }
            val verb = method.ifBlank { "GET" }.uppercase()
            // P2-E：回环代理只服务于插件的只读/轻量提交，不放行任意 method。
            // 2026-12-15：dsh-pet 配置页保存走 PUT /config，补进白名单。
            if (verb !in setOf("GET", "POST", "PUT", "HEAD")) {
                return "{\"ok\":false,\"error\":\"method not allowed\"}"
            }
            val conn = u.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = verb
            conn.connectTimeout = 5_000
            conn.readTimeout = readTimeoutMs(u)
            conn.useCaches = false
            // P2-E：不允许跟随重定向——否则插件可用回环 URL 跳到任意内网/外网地址，
            // 绕过上面的 host 白名单（SSRF）。3xx 原样回给页面，不当成成功响应解析。
            conn.instanceFollowRedirects = false
            // 刻意不设置 Origin / Sec-Fetch-* —— 正是它们触发了 0.4.x 的 403
            // 写请求（PUT 配置 / POST|DELETE 菜单项）带宿主启动时下发的令牌；GET/HEAD
            // 走 publicRead 不需要令牌（不落盘读文件）。
            if (!token.isNullOrBlank()) {
                conn.setRequestProperty("x-dsh-pet-token", token)
            }
            if (body.isNotEmpty() && conn.requestMethod != "GET") {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val bytes = runCatching {
                (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { readCapped(it, MAX_DSH_FETCH_BYTES) }
            }.getOrNull() ?: ByteArray(0)
            val ct = conn.contentType ?: "application/octet-stream"
            if (status !in 200..299) {
                Log.w(TAG, "dshFetch $status $url")
            }
            "{\"ok\":true,\"status\":$status,\"contentType\":${DshPluginHostLogic.jsQuote(ct)}," +
                "\"bodyBase64\":\"${android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)}\"}"
        }.getOrElse { t ->
            Log.w(TAG, "dshFetch failed: $url → ${t.message}")
            "{\"ok\":false,\"error\":${DshPluginHostLogic.jsQuote(t.message ?: "fetch failed")}}"
        }
    }

    /**
     * 读超时：插件 `/state?since=&timeout=1000` 是长轮询（服务器挂起到状态变化或
     * timeout 才返回），旧的固定 8s 会在超时场景直接掐断且白刷失败日志；带 timeout
     * 参数的请求按 `timeout + 5s` 放宽（上限 65s），其余保持 15s。
     */
    private fun readTimeoutMs(url: java.net.URL): Int {
        val q = url.query ?: return 15_000
        val t = Regex("(?:^|&)timeout=(\\d+)").find(q)?.groupValues?.get(1)?.toIntOrNull()
            ?: return 15_000
        return (t + 5_000).coerceIn(5_000, 65_000)
    }
}

/**
 * 桌宠位置记忆（2026-12-16）：dsh-pet 0.4.14 的拖拽位置 `customPos` 只是 React 内存态
 * （源码实证：不写 localStorage、不落盘），覆盖层 WebView 一旦重建（切页销毁 ChatModule /
 * 退出 App 重进 / 宿主端口变化整页重载）就回到宿主 config 的 position 角落。
 *
 * Lab 侧按皮肤（skinId）持久化宠物本体中心的归一化坐标（0~1，与插件 /position 指令同一口径），
 * 加载后经插件自己的 `POST /dsh-pet-7340/position?pet=` 指令（mode=instant）回放，
 * 让插件把 customPos 恢复成上次位置——不改插件、不碰它的配置文件。
 * 只有用户真正点/拖过宠物（touch down 命中）后才写盘，避免加载初期的默认角落把旧位置冲掉。
 */
internal object DshPetPosStore {

    private const val PREFS = "dsh_pet_overlay_pos"

    fun load(ctx: Context, key: String): Pair<Float, Float>? = runCatching {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains("${key}_rx") || !p.contains("${key}_ry")) return@runCatching null
        val rx = p.getFloat("${key}_rx", Float.NaN)
        val ry = p.getFloat("${key}_ry", Float.NaN)
        if (!rx.isFinite() || !ry.isFinite() || rx !in 0f..1f || ry !in 0f..1f) null else rx to ry
    }.getOrNull()

    fun save(ctx: Context, key: String, rx: Float, ry: Float) {
        if (!rx.isFinite() || !ry.isFinite()) return
        runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putFloat("${key}_rx", rx.coerceIn(0f, 1f))
                .putFloat("${key}_ry", ry.coerceIn(0f, 1f))
                .apply()
        }
    }
}

/**
 * 从宿主 `GET /dsh-pet-N/config` 的代理响应（`{ok,status,bodyBase64}`）解析手机覆盖层
 * 要定位的那只宠物 id：优先 display 为 web/both 的第一只（覆盖层只渲染它们），
 * 其次任意有 id 的宠物。纯函数便于单测。
 */
internal fun resolveOverlayPetId(cfgResponse: String): String? = runCatching {
    val outer = JSONObject(cfgResponse)
    if (!outer.optBoolean("ok")) return@runCatching null
    // java.util.Base64（minSdk 29）：纯 JVM 可用，单测无需 Android 桩
    val bytes = java.util.Base64.getDecoder().decode(outer.optString("bodyBase64"))
    val cfg = JSONObject(String(bytes, Charsets.UTF_8))
    var fallback: String? = null
    val entries = cfg.keys()
    while (entries.hasNext()) {
        val entry = cfg.optJSONObject(entries.next()) ?: continue
        val pets = entry.optJSONArray("pets") ?: continue
        for (i in 0 until pets.length()) {
            val p = pets.optJSONObject(i) ?: continue
            val id = p.optString("id").trim().takeIf { it.isNotEmpty() } ?: continue
            if (fallback == null) fallback = id
            val display = p.optString("display", "both")
            if (display == "web" || display == "both") return@runCatching id
        }
    }
    fallback
}.getOrNull()

/**
 * `/state` 轮询 URL → 插件路由前缀（如 `/dsh-pet-7340`）；非 state 请求返回 null。
 * 用于在首拍基线建立后向同一路由前缀下发 `/position` 位置指令（2026-12-16）。
 */
internal fun stateRoutePrefix(url: String): String? {
    val path = runCatching { java.net.URI(url).path }.getOrNull() ?: return null
    if (!path.endsWith("/state")) return null
    val prefix = path.removeSuffix("/state")
    return prefix.takeIf { it.isNotEmpty() && it.startsWith("/") }
}

/**
 * 把 WebView 在 `file://` 页面上的根相对子资源请求（`file:///dsh-pet-7340/logo?v=1`）
 * 规整成回环代理可直接转发的「路径+查询串」（`/dsh-pet-7340/logo?v=1`）。
 *
 * 为什么需要（2026-12-16 真机）：dsh-pet 的头像 `<img src="/dsh-pet-7340/logo?...">`、
 * 气泡 `@font-face url("/dsh-pet-7340/font/…")`、点击音效 `new Audio("/dsh-pet-7340/sound/…")`、
 * 表情图 `/pic/…` 都是元素/CSS 直接加载的**原生子资源**，不走 `window.fetch` 垫片；
 * WebView 会按 `file:///dsh-pet-7340/...` 去读本地文件必然失败 → 头像/字体/音效全看不到。
 * 由 `shouldInterceptRequest` 拦截后经 [DshLoopbackFetch] 向宿主端取回。
 *
 * 只认插件自己的 `/dsh-<名>-<数字>/...` 路由（与 host.js 的 fetch 垫片同一前缀判定），
 * 宿主页 `/android_asset/...` 与其它路径一律返回 null 不拦截。纯函数便于单测。
 */
internal fun dshLoopbackAssetPath(url: String): String? = runCatching {
    val u = java.net.URI(url)
    if (!u.scheme.equals("file", ignoreCase = true)) return@runCatching null
    val path = u.rawPath ?: return@runCatching null
    if (!Regex("^/dsh-[^/]+-[0-9]+(/.*)?$").matches(path)) return@runCatching null
    val q = u.rawQuery
    if (q.isNullOrEmpty()) path else "$path?$q"
}.getOrNull()

/** 回环代理转发的静态资源（状态码 / content-type / 原始字节）。 */
internal data class DshLoopbackAsset(val status: Int, val contentType: String, val bytes: ByteArray)

/**
 * 解析 [DshLoopbackFetch.fetch] 的外层 JSON（`{ok,status,contentType,bodyBase64}`）。
 * 外层 `ok:false`（网络/白名单失败）返回 null；HTTP 非 2xx 仍返回真实状态码与错误体，
 * 交给 WebView 按响应处理（图片 404 与页面加载失败语义一致）。
 */
internal fun parseLoopbackAsset(responseJson: String): DshLoopbackAsset? = runCatching {
    val o = JSONObject(responseJson)
    if (!o.optBoolean("ok")) return@runCatching null
    val status = o.optInt("status", 0).takeIf { it in 100..599 } ?: return@runCatching null
    val ct = o.optString("contentType").ifBlank { "application/octet-stream" }
    val b64 = o.optString("bodyBase64")
    val bytes = if (b64.isEmpty()) ByteArray(0) else java.util.Base64.getDecoder().decode(b64)
    DshLoopbackAsset(status, ct, bytes)
}.getOrNull()

/**
 * 回环代理响应是否**业务成功**：外层 `{ok:true,status:200}` 只说明 HTTP 通了；
 * 插件路由的业务失败（`failResult`）同样是 HTTP 200 + `{ok:false,reason,message}`。
 * 因此必须解码 `bodyBase64` 再看内层 JSON：内层带 `ok:false` 判失败；
 * 内层不是 JSON（例如配置合并结果里有顶层 `ok` 以外的形状）按成功处理；
 * 解码失败/空体按失败（避免把 404 页面误报成「位置已恢复」）。纯函数便于单测。
 */
internal fun loopbackBusinessOk(responseJson: String): Boolean = runCatching {
    val outer = JSONObject(responseJson)
    if (!outer.optBoolean("ok") || outer.optInt("status", 0) != 200) return@runCatching false
    val b64 = outer.optString("bodyBase64")
    if (b64.isEmpty()) return@runCatching false
    val text = String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8)
    val inner = runCatching { JSONObject(text) }.getOrNull() ?: return@runCatching true
    !(inner.has("ok") && !inner.optBoolean("ok"))
}.getOrDefault(false)

/** 诊断用：把回环代理响应的内层业务体截出来（位置恢复失败时打日志，不刷整段 base64）。 */
internal fun loopbackInnerPreview(responseJson: String, max: Int = 240): String = runCatching {
    val outer = JSONObject(responseJson)
    if (!outer.optBoolean("ok")) return@runCatching responseJson.take(max)
    val b64 = outer.optString("bodyBase64")
    val text = if (b64.isEmpty()) "" else String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8)
    "status=${outer.optInt("status", 0)} body=${text.take(max)}"
}.getOrDefault(responseJson.take(max))

/**
 * 这次回环请求是不是「桌宠配置写操作」：`PUT/POST /dsh-<名>-<数字>/(config|pet-config|pet-avatar)`。
 * 保存成功后 Lab 侧要通知覆盖层重载（插件宿主自己不会重建 WebView 里的宠物列表）。
 * 纯函数便于单测。
 */
internal fun isPetConfigMutation(url: String, method: String): Boolean {
    val verb = method.ifBlank { "GET" }.uppercase()
    if (verb != "PUT" && verb != "POST") return false
    val path = runCatching { java.net.URI(url).rawPath }.getOrNull() ?: return false
    return Regex("^/dsh-[^/]+-[0-9]+/(config|pet-config|pet-avatar)$").matches(path)
}

/**
 * 经回环代理取一个 `/dsh-*` 静态资源并包成 WebView 可直接消费的响应
 * （配置页与覆盖层的 `shouldInterceptRequest` 共用）。端口/解析失败返回 null（让 WebView 自行失败）。
 */
internal fun fetchLoopbackAsset(port: Int, pathAndQuery: String): WebResourceResponse? {
    val raw = DshLoopbackFetch.fetch("http://127.0.0.1:$port$pathAndQuery", "GET", "", null)
    val asset = parseLoopbackAsset(raw) ?: return null
    val mime = asset.contentType.substringBefore(';').trim().ifBlank { "application/octet-stream" }
    val charset = Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE)
        .find(asset.contentType)?.groupValues?.getOrNull(1)?.trim('"')?.takeIf { it.isNotEmpty() }
        ?: if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json")) "utf-8" else null
    val status = asset.status.coerceIn(100, 599)
    return WebResourceResponse(
        mime,
        charset,
        status,
        if (status in 200..299) "OK" else "Not Found",
        emptyMap(),
        java.io.ByteArrayInputStream(asset.bytes),
    )
}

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
     * 侧栏可运行插件的 client.js（2026-12-14）：**仅供 seat 宿主取数**，与覆盖层运行路径分开。
     * 12-13 修复把 [clientPath] 固定为 null（覆盖层只认 JS 皮肤），seat 的侧栏回落分支
     * 因此恒空；这里恢复「当前活跃 web 插件」语义但不重新启用侧栏覆盖层。
     */
    var sidePanelClientPath by mutableStateOf<String?>(null)
        private set

    /**
     * 阶段 B（2026-11-25）：桌宠**宿主端**在 127.0.0.1 上的端口（null = 没在跑/启动失败）。
     * null 时 host.js 的 fetch 垫片不改写相对路径 → 插件请求照旧失败但**不伪冒数据**；
     * 换肤时随新皮肤重算（见 [DshPetOverlay] 的 LaunchedEffect），旧宿主同步停掉。
     */
    var proxyPort by mutableStateOf<Int?>(null)

    /**
     * 覆盖层重载信号（2026-12-16）：配置页保存成功（[isPetConfigMutation]）后 +1，
     * [DshPetOverlay] 把它拼进 reloadKey 触发覆盖层整页重载，重新拉 `/config` ——
     * 否则正在运行的那只宠物仍是启动时那份配置，要退出 Lab 重进才生效。
     */
    var reloadNonce by mutableStateOf(0)
        private set

    /** 请求覆盖层按最新宿主配置重载（任意线程可调；状态改写切主线程）。 */
    fun requestReload() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            reloadNonce += 1
        }
    }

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

    /** 进入聊天页 / 开关切换时同步：prefs → liveEnabled，皮肤装载。
     *
     * ⚠️ 2026-12-13 修复：**不再从侧栏插件拿 clientPath**。
     * 侧栏可以有任何类型插件（生图、翻译、PDF…），拿「第一个有 clientPath 的侧栏插件」
     * 当桌宠候选会导致：非桌宠插件启动桌宠 WebView → 渲染 DOM 被 host.js 当成宠物上报
     * setPetRect → overlayHasContent=true → 原生 ChatPet 被挡（用户反馈静态桌宠不显示）。
     *
     * 现在的规则：**只有激活的 JS 皮肤（activeSkin.jsPath 非空）才启动桌宠 WebView**。
     * 纯素材皮肤（无 jsPath）或无激活皮肤 → DshPetOverlay.clientPath 保持 null →
     * 原生 ChatPet 直接渲染，不受任何侧栏插件影响。
     */
    fun sync(ctx: Context) {
        liveEnabled = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("enabled", true)
        PetSkinStore.loadActive(ctx)
        // clientPath 仍固定 null——只在激活皮肤有 jsPath 时，覆盖层才启动 WebView。
        // 侧栏来源（sidePanelClientPath/activeCapabilities）由 refreshSidePanel 单独 IO 刷新，
        // 不在这里清掉，避免开关桌宠时把 seat 回落源误清成 null。
        clientPath = null
    }

    /** 侧栏可运行区块刷新（IO）：seat 回落取数 + 侧栏能力声明的唯一写入点。 */
    suspend fun refreshSidePanel(ctx: Context) {
        val side = withContext(Dispatchers.IO) {
            runCatching { SidePanelSectionStore.list(ctx).firstOrNull { it.clientPath != null } }
                .getOrNull()
        }
        sidePanelClientPath = side?.clientPath
        activeCapabilities = side?.capabilities.orEmpty()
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

    /** 已释放：dispose/换肤后迟到的 bridge 回调一律忽略，避免旧页面把状态写回全局。 */
    @Volatile
    var released: Boolean = false
        internal set

    private var pageReady = false
    private var hasInjected = false
    private var pendingInject: Pair<String, Int?>? = null
    /** 当前宿主端端口（供回环代理取访问令牌；写请求需要）。 */
    @Volatile
    internal var hostProxyPort: Int? = null
    /** 位置记忆键（当前皮肤 id）；null = 不记忆（也无从恢复）。 */
    @Volatile
    private var skinKey: String? = null
    /** 本次装载时读到的上次位置（null = 没有 / 无需恢复）。 */
    @Volatile
    private var pendingRestore: Pair<Float, Float>? = null
    /** 是否已向宿主下发过位置指令（每次 loadClient 重置，只发一次）。 */
    @Volatile
    private var restoreAttempted = false
    /** 是否已见过首拍 /state（首拍是插件基线，之前写入的位置指令会被基线吞掉）。 */
    @Volatile
    private var statePollSeen = false
    /** 用户本次装载后是否真正碰过宠物（只有碰过才允许写盘，防默认角落覆盖旧位置）。 */
    @Volatile
    private var posSaveArmed = false
    private val posLock = Any()
    private var lastSavedRx = Float.NaN
    private var lastSavedRy = Float.NaN
    /** 最近一次成功 post 给 Compose 状态的 overlayHasContent 值（避免每次矩形抖动都 post 主线程）。 */
    @Volatile
    internal var reportedHasContent = false
    /** 淡入动画进行中（避免每拍上报都重启 animate 拖长淡入）。 */
    @Volatile
    private var revealing = false

    /**
     * 异步桥线程池（2026-12-14 真机「操作非常卡」修复）：JavaBridge 方法跑在 WebView
     * JS 线程上，阻塞式 HTTP / LLM 会把整个页面冻结到返回（/state 是 1s 长轮询 ⇒
     * JS 线程几乎连续冻结 1s）。所有桥请求挪到这里做完，再回调页面 Promise。
     */
    internal val bridgeIo: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "dsh-overlay-bridge").apply { isDaemon = true }
        }

    init {
        webView = buildWebView(context)
        // 阶段 A：挂进主题令牌推送注册表（换配色/覆盖层变更实时到达）
        DshThemePush.register(webView)
        // C3：命令派发表面注册（覆盖层插件注册的命令从 / 菜单派发回本页）
        DshCommandDispatch.register(DSH_SURFACE_OVERLAY, webView)
        // 宿主页（React/host.js）很小，和 proot 宿主端启动并行预载：
        // 端口等客户端注入前经 window.__labProxyPort 动态下发，不再整页重载，
        // 省掉冷启动时「等宿主 → 再 loadUrl → 等 onPageFinished」的串行等待。
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                if (released) return
                pageReady = true
                pendingInject?.let { (js, port) -> inject(js, port) }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.e(TAG, "overlay render process gone")
                release()
                return true
            }

            /**
             * 2026-12-16：宠物样式里的原生子资源（`<img>`/`<video>`/`<audio>`/CSS `url()`/字体）
             * 不走 host.js 的 fetch 垫片，file:// 相对路径必然 404；这里转回环代理取回。
             * 只拦 `/dsh-*` 路由，宿主页/其它本地文件不碰。
             */
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (released) return null
                val path = dshLoopbackAssetPath(request.url.toString()) ?: return null
                val port = hostProxyPort ?: DshPetOverlayState.proxyPort ?: return null
                return fetchLoopbackAsset(port, path)
            }
        }
        webView.loadUrl(overlayHostUrl(null))
        addView(
            webView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    /** 注入客户端：先下发当前宿主端口（动态生效），再执行装载脚本。 */
    private fun inject(clientJs: String, proxyPort: Int?) {
        pendingInject = null
        hasInjected = true
        val portScript = "window.__labProxyPort=${proxyPort ?: "null"};"
        webView.evaluateJavascript(
            portScript + DshPluginHostLogic.buildLoaderScript(
                clientJs,
                DshThemeTokens.Default.snapshot(),
            ),
            null,
        )
    }

    /**
     * 释放本帧：停 WebView（阻止旧页面的轮询/定时器在 detach 后继续跑）、清全局内容标记。
     *
     * 2026-12-14 真机修复：旧实现 onDetachedFromWindow 只注销注册表，**没有 destroy WebView**。
     * 切到静态皮肤（clientPath=null）后旧动态页面仍每 6s 调 dshFetch、定时 setPetRect，
     * 且 overlayHasContent 永远停在 true → 原生静态桌宠被 `!overlayHasContent` 挡死，
     * 用户看到「静态桌宠切不过来 / 切了不显示」。这里一并收口。
     */
    fun release() {
        if (released) return
        released = true
        petRect = null
        pendingInject = null
        reportedHasContent = false
        revealing = false
        DshPetOverlayState.overlayHasContent = false
        DshPetOverlayState.proxyPort = null
        // 覆盖层摘除即注销（强引用防泄漏）；注册进 DshThemePush 时已折到主线程
        runCatching { DshThemePush.unregister(webView) }
        // 覆盖层 WebView 销毁时 JS cleanup 跑不到：按 owner 兜底回收主题句柄（防 registry 泄漏）
        runCatching {
            DshSlotLedger.pluginIdOf(DSH_SURFACE_OVERLAY)?.let {
                com.rokidlab.phone.ai.dsh.DshThemeBridge.disposeOwner(it)
            }
        }
        // B2：槽位台账整面摘除（shell.overlay 占位随覆盖层消失）
        runCatching { DshSurfaceLifecycle.clear(DSH_SURFACE_OVERLAY) }
        runCatching { DshCommandDispatch.unregister(DSH_SURFACE_OVERLAY, webView) }
        runCatching { webView.stopLoading() }
        runCatching { webView.removeJavascriptInterface("LabHost") }
        runCatching { removeAllViews() }
        runCatching { webView.destroy() }
        runCatching { bridgeIo.shutdownNow() }
    }

    /** 异步桥回调：后台线程 → 主线程 → evaluateJavascript 回到页面 Promise。 */
    internal fun deliverBridgeResult(reqId: String, json: String) {
        if (released) return
        post {
            if (released) return@post
            val script = "window.__labBridgeDone && window.__labBridgeDone(" +
                DshPluginHostLogic.jsQuote(reqId) + "," + DshPluginHostLogic.jsQuote(json) + ");"
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildWebView(context: Context): WebView = WebView(context).apply {
        // 阶段 C/D（2026-11-24）+ 分代收口（2026-12-14）：能力与覆盖层实际运行的 client
        // 严格同源（activeCaps：皮肤 meta 声明优先，回落侧栏 section）。
        // 有声明按声明收口（声明 network:egress 才开出站）；历史皮肤无声明保底放开
        // （DshSandbox.overlayPolicy KDoc 记录了这条过渡窗）。调试只在 Debug 开。
        val policy = DshSandbox.overlayPolicy(DshPetOverlayState.activeCaps().toList(), BuildConfig.DEBUG)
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
    fun loadClient(clientJs: String, proxyPort: Int?, skinId: String? = null) {
        if (released) return
        hostProxyPort = proxyPort
        synchronized(posLock) {
            skinKey = skinId
            pendingRestore = skinId?.let { DshPetPosStore.load(context, it) }
            restoreAttempted = false
            statePollSeen = false
            posSaveArmed = false
            lastSavedRx = Float.NaN
            lastSavedRy = Float.NaN
        }
        // 每次（重新）装载都从不可见起步：换肤 / 端口变化会重新装载，同样有首帧空白
        webView.alpha = 0f
        petRect = null
        reportedHasContent = false
        revealing = false
        // 新皮肤/重载尚未内容：先让原生桌宠兜底，等新页面上报非空矩形再切换
        DshPetOverlayState.overlayHasContent = false
        // ⏱ 兜底：迟迟收不到 petRect（插件未上报 / 上报异常）时强制显示，防永远不可见。
        // 判据**不是** onPageFinished——实测 host ready 时插件还在画"加载中/配置失败"，
        // 那一刻显示就会闪加载画面（2026-12-09 日志：host ready 后 60ms 就 config fetch 失败）。
        //
        // 🚨 2026-12-13 真机修正：**从未上报过 petRect 就绝不揭示**。
        // 旧实现无条件 alpha=1 —— 碰上插件配置失败（0.4.x 的 config 403）时，
        // 这块**全屏** WebView 会带着它自己的失败态/底色盖住整个聊天页，
        // 原生 ChatPet 明明已按 `!overlayHasContent` 渲染，用户却什么都看不见。
        // 现在的语义：超时只用来救「上报过一次但后来丢了」的场景；
        // 一次都没报 = 插件没画出来 = 保持透明，把屏幕让给原生宠物。
        webView.postDelayed({
            if (released) return@postDelayed
            if (webView.alpha < 1f) {
                if (petRect == null) {
                    Log.w(TAG, "overlay 10s 内从未上报 petRect：保持透明，由原生宠物兜底")
                } else {
                    Log.w(TAG, "overlay reveal by timeout (petRect 缺失但有历史内容)")
                    webView.alpha = 1f
                }
            }
        }, OVERLAY_REVEAL_TIMEOUT_MS)
        pendingInject = clientJs to proxyPort
        if (pageReady) {
            if (hasInjected) {
                // 换肤 / 宿主端口变化：整页重载，避免旧插件的 React 根与定时器残留
                hasInjected = false
                pageReady = false
                webView.loadUrl(overlayHostUrl(proxyPort))
            } else {
                inject(clientJs, proxyPort)
            }
        }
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
        if (revealing || released) return
        revealing = true
        webView.post {
            if (released) return@post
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
        // 用户真正点到/拖动宠物：从此刻起允许把位置写盘（加载初期不写，防默认角落覆盖旧位置）
        if (ev.actionMasked == ACT_DOWN && decision.locked) posSaveArmed = true
        return if (decision.toWebView) webView.dispatchTouchEvent(ev) else false
    }

    /**
     * 宠物本体中心上报（归一化 0~1，host.js 在 .dsh-pet-root 上取的中心）。
     * 只有用户碰过宠物（[posSaveArmed]）才落盘，避免加载初期/随机走动的默认位置冲掉旧记忆。
     */
    internal fun onPetCenter(rx: Float, ry: Float) {
        if (released || !rx.isFinite() || !ry.isFinite()) return
        if (rx < 0f || rx > 1f || ry < 0f || ry > 1f) return
        synchronized(posLock) {
            if (!posSaveArmed) return
            val key = skinKey ?: return
            if (kotlin.math.abs(rx - lastSavedRx) < 0.002f && kotlin.math.abs(ry - lastSavedRy) < 0.002f) return
            lastSavedRx = rx
            lastSavedRy = ry
            DshPetPosStore.save(context, key, rx, ry)
        }
    }

    /**
     * 插件首拍 `/state` 已返回（基线建立完成）：此时才可安全下发位置指令——
     * 更早写入会被插件首拉当基线吞掉。只在本次装载还没发过、且用户尚未碰宠物时发一次。
     */
    internal fun onFirstStateServed(routePrefix: String) {
        if (released) return
        var target: Pair<Float, Float>? = null
        synchronized(posLock) {
            if (statePollSeen) return
            statePollSeen = true
            if (restoreAttempted || posSaveArmed) return
            val t = pendingRestore ?: return
            restoreAttempted = true
            target = t
        }
        val pos = target ?: return
        bridgeIo.execute {
            runCatching {
                Thread.sleep(80)
                restorePosition(routePrefix, pos.first, pos.second)
            }.onFailure { Log.w(TAG, "位置恢复异常：${it.message}") }
        }
    }

    /**
     * 经插件自己的指令接口恢复位置：
     * `POST {prefix}/position?pet=<id>&surface=any` body `{x,y,mode:"instant"}`。
     *
     * 2026-12-16 真机修正：dsh-pet 0.4.14 的 `/position` 先过 `surfaceBlocked`，`?surface=`
     * 必填（缺省直接业务失败 `bad-request: surface 必填：web / desktop / both / any`）。
     * 旧请求没带 → 永远失败，所以切页/重进都回默认位置。`surface=any` 对任意 display
     * （web/desktop/both/none）都放行，最稳。另外业务失败也是 HTTP 200，必须用
     * [loopbackBusinessOk] 解码内层 body 才能正确判定成功，不再误打「位置已恢复」。
     * 需要宿主令牌（非 GET 写请求）；失败只记日志，不影响宠物显示。
     */
    private fun restorePosition(routePrefix: String, rx: Float, ry: Float) {
        if (released) return
        val port = hostProxyPort ?: return
        val base = "http://127.0.0.1:$port$routePrefix"
        val token = DshPetHostRuntime.tokenByPort(context, port)
        if (token == null) {
            Log.w(TAG, "位置恢复跳过：拿不到宿主令牌（port=$port）")
            return
        }
        val cfgRaw = DshLoopbackFetch.fetch("$base/config", "GET", "", null)
        val petId = resolveOverlayPetId(cfgRaw)
        if (petId == null) {
            Log.w(TAG, "位置恢复跳过：配置里找不到可显示宠物（${cfgRaw.take(160)}）")
            return
        }
        val body = JSONObject()
            .put("x", rx.toDouble())
            .put("y", ry.toDouble())
            .put("mode", "instant")
            .toString()
        val url = "$base/position?pet=" + java.net.URLEncoder.encode(petId, "UTF-8") + "&surface=any"
        val res = DshLoopbackFetch.fetch(url, "POST", body, token)
        if (loopbackBusinessOk(res)) {
            Log.i(TAG, "位置已恢复：pet=$petId rx=$rx ry=$ry")
        } else {
            Log.w(TAG, "位置恢复失败：pet=$petId → ${loopbackInnerPreview(res)}")
        }
    }
}

/** 覆盖层专用 bridge：宿主页（host.js overlay 模式）反向调 Android。 */
private class PetOverlayBridge(private val frame: PetOverlayFrame) {

    /** host.js 周期性上报宠物交互矩形（Android px；空串 = 页面上暂无可交互宠物）。 */
    @JavascriptInterface
    fun setPetRect(json: String) {
        if (frame.released) return
        val rect: Rect? = if (json.isEmpty()) null else runCatching {
            val o = JSONObject(json)
            val x = o.getInt("x")
            val y = o.getInt("y")
            Rect(x, y, x + o.getInt("w"), y + o.getInt("h"))
        }.onFailure { Log.w(TAG, "setPetRect: ${it.message}") }.getOrNull()
        // 非空但解析失败：丢弃这一拍，不把状态改成空（避免闪烁）
        if (json.isNotEmpty() && rect == null) return
        frame.petRect = rect
        // 位置记忆（2026-12-16）：host.js 同时上报宠物本体中心归一化坐标 rx/ry
        if (rect != null) {
            runCatching {
                val o = JSONObject(json)
                val rx = o.optDouble("rx", Double.NaN)
                val ry = o.optDouble("ry", Double.NaN)
                if (rx.isFinite() && ry.isFinite()) frame.onPetCenter(rx.toFloat(), ry.toFloat())
            }
        }
        val wantContent = rect != null
        // 状态没变（例如拖拽/动画导致矩形频繁抖动）：只更新 petRect（触摸命中用），
        // 不再每拍 post 主线程写 Compose 状态——这是操作期卡顿的 Kotlin 侧来源之一。
        if (wantContent == frame.reportedHasContent) {
            if (wantContent) frame.reveal()
            return
        }
        // JavaBridge 线程 → 主线程写 Compose 状态，保证重组观测稳定
        frame.post {
            if (frame.released) return@post
            frame.reportedHasContent = wantContent
            DshPetOverlayState.overlayHasContent = wantContent
            // 宠物真的画出来了 → 此刻才让覆盖层可见（加载态/失败态不会进用户视野）
            if (wantContent) frame.reveal()
        }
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

    /** 异步版余额查询：后台线程执行，完成后回调 `window.__labBridgeDone(reqId, json)`。 */
    @JavascriptInterface
    fun queryBalanceJsonAsync(reqId: String) {
        if (frame.released) return
        frame.bridgeIo.execute {
            val json = runCatching { DshPetHostBridge.queryBalanceJson(frame.context) }
                .getOrElse { t ->
                    "{\"ok\":false,\"provider\":\"lab\",\"reason\":${DshPluginHostLogic.jsQuote(t.message ?: "fetch-error")}}"
                }
            frame.deliverBridgeResult(reqId, json)
        }
    }

    /**
     * 桌宠右键菜单「对话/碎碎念」接桥（2026-11-25）：host.js 拦截 `/chat`/`/whisper`
     * 后调本方法，用 Lab 的在线模型生成一句话回复。
     * @param requestJson `{"text":"…","whisper":false}`
     * @return `{"ok":true,"reply":"…"}` 或 `{"ok":false,"reason":…}`
     */
    @JavascriptInterface
    fun chatJson(requestJson: String): String = DshPetHostBridge.chatJson(frame.context, requestJson)

    /** 异步版对话/碎碎念（LLM 生成可达几十秒）：后台线程执行，完成后回调页面 Promise。 */
    @JavascriptInterface
    fun chatJsonAsync(requestJson: String, reqId: String) {
        if (frame.released) return
        frame.bridgeIo.execute {
            val json = runCatching { DshPetHostBridge.chatJson(frame.context, requestJson) }
                .getOrElse { t ->
                    "{\"ok\":false,\"reason\":${DshPluginHostLogic.jsQuote(t.message ?: "generate-error")}}"
                }
            frame.deliverBridgeResult(reqId, json)
        }
    }

    /**
     * dsh 请求原生代理（2026-12-13）：把插件的 `/dsh-pet-N/config|models|pic|thumb|font`
     * 从 WebView fetch 改由本进程直连回环。
     *
     * 为什么必须绕开 WebView：standalone **0.4.x** 的 `authorize()` 加了一道 Origin 门禁 ——
     * `file://` 页面的跨源请求被 Chromium 强制带上 `Origin: null`，命中「不允许跨站请求」
     * 直接 403（真机现场：`配置加载失败 Error: config HTTP 403`）。而 `/config` 在
     * `publicRead()` 里本来就是免令牌的 GET 只读路径，**是 Origin 门禁先拦掉了它**。
     * 浏览器的 Origin 是 forbidden header 改不了，所以只能不过浏览器：
     * 原生 HttpURLConnection 不带 Origin / Sec-Fetch-*，`origin === void 0` 分支不成立 ⇒ 放行。
     *
     * 安全边界：只允许回环地址（127.0.0.1 / localhost），其余一律拒绝——这条通道不给插件
     * 任何出站能力，它替代的只是「同一台机器上那个已知端口的 HTTP 读」。
     *
     * @param url 完整地址（host.js 用 proxyBase + 插件相对路径拼好）
     * @return `{"ok":true,"status":N,"contentType":"…","bodyBase64":"…"}` 或 `{"ok":false,"error":"…"}`
     */
    /** 写请求带宿主令牌（GET/HEAD 走 publicRead，不读文件）；令牌按端口匹配防旧会话残留。 */
    private fun loopbackToken(method: String): String? {
        val port = frame.hostProxyPort ?: return null
        if (method.uppercase() in setOf("GET", "HEAD")) return null
        return DshPetHostRuntime.tokenByPort(frame.context, port)
    }

    @JavascriptInterface
    fun dshFetch(url: String, method: String, body: String): String =
        DshLoopbackFetch.fetch(url, method, body, loopbackToken(method))

    /**
     * 异步版原生代理（2026-12-14 真机「操作非常卡」修复）：后台线程执行 HTTP，
     * 完成后 `window.__labBridgeDone(reqId, json)` 回调页面 Promise。
     *
     * 为什么必须异步：插件的 `/state` 是 **1s 长轮询**（?since=&timeout=1000），同步
     * JavaBridge 调用把 WebView JS 线程冻结到 HTTP 返回（最长 1s），且循环不断 ⇒
     * rAF/事件/渲染全部停摆，表现就是「操作非常卡、动画很慢、显示也很慢」。
     */
    @JavascriptInterface
    fun dshFetchAsync(url: String, method: String, body: String, reqId: String) {
        if (frame.released) return
        val token = loopbackToken(method)
        val statePrefix = if (method.equals("GET", ignoreCase = true)) stateRoutePrefix(url) else null
        frame.bridgeIo.execute {
            val json = runCatching { DshLoopbackFetch.fetch(url, method, body, token) }.getOrElse { t ->
                "{\"ok\":false,\"error\":${DshPluginHostLogic.jsQuote(t.message ?: "fetch failed")}}"
            }
            frame.deliverBridgeResult(reqId, json)
            // 首拍 /state 已回给页面（插件基线就此建立）→ 触发一次位置恢复下发
            if (statePrefix != null) {
                val ok = runCatching {
                    val o = JSONObject(json)
                    o.optBoolean("ok") && o.optInt("status", 0) == 200
                }.getOrDefault(false)
                if (ok) frame.onFirstStateServed(statePrefix)
            }
        }
    }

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
 * 宠物覆盖层：开关开启且激活的皮肤带 client.js 时挂在聊天页内容之上。
 *
 * ⚠️ 2026-12-13 修复：**只从激活皮肤取 clientPath**（activeSkin.jsPath）。
 * 侧栏插件（生图、翻译、PDF…）不再作为桌宠候选——它们不应该启动桌宠 WebView。
 * 没有激活皮肤或皮肤无 jsPath → clientPath=null → return → 原生 ChatPet 渲染。
 * client.js 一次性读盘注入（与 DshPluginPanel 同款流程）。
 */
@Composable
internal fun DshPetOverlay(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        DshPetOverlayState.sync(ctx)
        DshPetOverlayState.refreshSidePanel(ctx)
        // 覆盖层是新组合（WebView 尚未装载）：上一次会话遗留的「有内容」状态已失效，
        // 先回落原生桌宠兜底，等本页真正上报 petRect 再切换（否则重进聊天页要空等宿主启动）。
        DshPetOverlayState.overlayHasContent = false
        DshPetOverlayState.proxyPort = null
    }
    val activeSkin = PetSkinStore.activeSkin
    val clientPath = activeSkin?.jsPath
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
            // 切到纯素材/默认皮肤（无 jsPath）：覆盖层即将销毁，立刻把内容标记让给原生桌宠
            if (clientPath == null) {
                DshPetOverlayState.overlayHasContent = false
                DshPetOverlayState.proxyPort = null
            }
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
        // 永久失败（宿主端缺失 / Node 未装）的退避：拉到 30s 一次。
        // 为什么不停死（2026-12-13）：看门狗是宿主端唯一的恢复路径——重新导入皮肤后
        // skinId 与 clientPath 都不变，上面那个 LaunchedEffect(clientPath) 不会重跑，
        // 一旦这里 return 掉，就只能靠用户重进聊天页才有救。低频重试让它自己好起来。
        while (true) {
            delay(3000)
            val port = withContext(Dispatchers.IO) { DshPetHostRuntime.reviveIfDead(ctx, skinId) }
            if (port == null) {
                if (DshPetHostRuntime.permanentFailure(skinId) != null) {
                    delay(27_000) // 与上面 3s 合计约 30s 一轮，够省电又不误恢复时机
                    continue
                }
                delay(4000) // 启动失败（端口耗尽等临时原因）不要打满 CPU 地重试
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
    // 配置页保存成功后 reloadNonce +1（2026-12-16）：拼进 reloadKey 触发整页重载，
    // 让正在显示的宠物立刻按新配置（大小/物理/显示模式/开关…）重建，不必退出 Lab 重进。
    val configReloadNonce = DshPetOverlayState.reloadNonce
    val reloadKey = overlayReloadKey(clientPath, hostProxyPort) + "|r$configReloadNonce"
    val canLoad = clientJs != null && (skinId == null || hostProxyPort != null)
    // key(clientPath)：换皮肤时销毁旧帧（停掉旧 WebView 的定时器/请求）并重建预载宿主页，
    // 避免旧插件的 React 根与轮询残留，同时让「动态→动态」切换期间原生桌宠平滑接管。
    key(clientPath) {
        AndroidView(
            modifier = modifier,
            factory = { appCtx -> PetOverlayFrame(appCtx) },
            onRelease = { frame -> frame.release() },
            update = { frame ->
                val js = clientJs
                if (canLoad && js != null && frame.tag != reloadKey) {
                    frame.tag = reloadKey
                    frame.loadClient(js, hostProxyPort, skinId)
                }
            },
        )
    }
}
