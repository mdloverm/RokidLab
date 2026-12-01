package com.rokidlab.phone.store

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.rokidlab.phone.ai.dsh.DshCommandLedger
import java.util.concurrent.atomic.AtomicLong

/**
 * 插件命令派发（2026-11-24；第十一批补官方 `CommandUiSpec` 消费）。
 *
 * ## 官方契约（ui-commands/src/client/contract.ts @ 4b399c39）
 * `CommandUiSpec = PopupSelectSpec | ActionSpec`：
 * - **action** `{kind:'action', run(session)}` —— 裸调用跑客户端回调，**纯客户端执行**；
 * - **popupSelect** `{kind:'popupSelect', options(session, signal): Promise<SelectOption[]>,
 *   onSelect(option, session)}` —— 先拉选项、用户选一项再执行。
 *
 * 🚨 这是官方**真实执行通路**。第十批只做了 Lab 自定的 `command/execute` 事件约定；
 * 本批把官方 ui spec 提到优先（插件给了 spec 走 spec，没给才回落事件约定）。
 *
 * ## 三步协议（跨桥只能传字符串，不能传函数/对象）
 * 1. `prepare` → `__dshPrepareCommand(name)` → `{"kind":"action"|"popupSelect"|""}`；
 * 2. popupSelect：`requestOptions` → `__dshRequestOptions(name, requestId)` → JS 异步拉 →
 *    `bridge.onCommandOptions(requestId, json)` → [deliverOptions] 按 requestId 分发；
 * 3. `run` → `__dshRunCommand(name, optionId)` → 处理者数（0 = 无人处理）。
 *
 * ## 线程与生命周期
 * 全部折到主线程（evaluateJavascript 要求）。WebView 引用只在派发瞬间取快照；
 * 表面销毁由接入点 [unregister]（面板 onRelease / 覆盖层 onDetachedFromWindow / seat onRelease）。
 * 选项拉取带超时（插件不 settle 不该让 UI 永久等）。
 */
internal object DshCommandDispatch {

    private val main = Handler(Looper.getMainLooper())

    /** 选项拉取超时：插件 `options()` 可能永不 settle，超时按空列表交付。 */
    private const val OPTIONS_TIMEOUT_MS = 8_000L

    /** surface → WebView（同一表面只留最新一个；换插件即替换）。 */
    private val views = HashMap<String, WebView>()

    /** requestId → 选项回调（JS 经 bridge.onCommandOptions 回传）。 */
    private val pendingOptions = HashMap<String, (List<CommandOption>) -> Unit>()

    private val requestSeq = AtomicLong(0)

    /** popupSelect 的一项（官方 SelectOption 的 Lab 子集：id/label/description）。 */
    data class CommandOption(val id: String, val label: String, val description: String)

    fun register(surface: String, view: WebView) {
        main.post { views[surface] = view }
    }

    fun unregister(surface: String, view: WebView) {
        main.post { if (views[surface] === view) views.remove(surface) }
    }

    /** 某个表面是否在线（诊断/测试用）。 */
    fun isLive(surface: String): Boolean = views[surface]?.isAttachedToWindow == true

    /**
     * 第一步：问插件这条命令的 UI 规格。
     * [onKind] 收 `"action"` / `"popupSelect"` / `""`（无 spec，走事件约定）。
     * 表面不在线或求值失败 → `""`。
     */
    fun prepare(surface: String, name: String, onKind: (String) -> Unit) {
        val script = "(function(){try{if(window.__dshPrepareCommand)return window.__dshPrepareCommand(" +
            DshPluginHostLogic.jsQuote(name) + ");}catch(e){/*lab*/}return '{\"kind\":\"\"}';})();"
        onMain {
            val wv = views[surface]
            if (wv == null || !wv.isAttachedToWindow) {
                onKind("")
                return@onMain
            }
            runCatching {
                wv.evaluateJavascript(script) { raw ->
                    val kind = runCatching {
                        org.json.JSONObject(unquoteJsString(raw)).optString("kind")
                    }.getOrDefault("")
                    onKind(kind)
                }
            }.onFailure { onKind("") }
        }
    }

    /**
     * 第二步（popupSelect）：拉选项。
     * [onOptions] 收列表（空 = 插件返回空/抛错/超时）；调用方据此渲染选择器。
     */
    fun requestOptions(surface: String, name: String, onOptions: (List<CommandOption>) -> Unit) {
        val requestId = "opt-" + requestSeq.incrementAndGet()
        pendingOptions[requestId] = onOptions
        val script = "(function(){try{if(window.__dshRequestOptions)return window.__dshRequestOptions(" +
            DshPluginHostLogic.jsQuote(name) + "," + DshPluginHostLogic.jsQuote(requestId) +
            ");}catch(e){/*lab*/}return 0;})();"
        var sent = false
        onMain {
            val wv = views[surface]
            if (wv != null && wv.isAttachedToWindow) {
                runCatching { wv.evaluateJavascript(script, null) }.onSuccess { sent = true }
            }
        }
        // 超时兜底（也覆盖"表面不在线"——sent=false 时同样 8s 后交付空列表，
        // 但那条路径 UI 侧不该干等，所以这里直接短路）
        if (!sent && views[surface] == null) {
            pendingOptions.remove(requestId)?.invoke(emptyList())
            return
        }
        main.postDelayed({ pendingOptions.remove(requestId)?.invoke(emptyList()) }, OPTIONS_TIMEOUT_MS)
    }

    /**
     * JS 桥回调（`bridge.onCommandOptions(requestId, json)`）：按 requestId 找回 UI 回调。
     * JavaBridge 线程 → 折主线程。
     */
    fun deliverOptions(requestId: String, json: String) {
        val options = runCatching {
            val arr = org.json.JSONObject(json).optJSONArray("options") ?: org.json.JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isEmpty()) null
                else CommandOption(id, o.optString("label").ifBlank { id }, o.optString("description"))
            }
        }.getOrDefault(emptyList())
        main.post { pendingOptions.remove(requestId)?.invoke(options) }
    }

    /**
     * 第三步：执行。
     *
     * [optionId] popupSelect 的选中项（action / 事件约定传空串）。
     * [onHandled] 处理者数：>0 = 插件真的执行了；0 = 无处理者（调用方回落"填进输入框"）。
     */
    fun run(surface: String, name: String, optionId: String = "", onHandled: (Int) -> Unit = {}) {
        val script = "(function(){try{if(window.__dshRunCommand)return window.__dshRunCommand(" +
            DshPluginHostLogic.jsQuote(name) + "," + DshPluginHostLogic.jsQuote(optionId) +
            ");}catch(e){/*lab*/}return 0;})();"
        onMain {
            val wv = views[surface]
            if (wv == null || !wv.isAttachedToWindow) {
                onHandled(0)
                return@onMain
            }
            runCatching {
                wv.evaluateJavascript(script) { result ->
                    onHandled(result?.trim()?.trim('"')?.toIntOrNull() ?: 0)
                }
            }.onFailure { onHandled(0) }
        }
    }

    /**
     * `/` 菜单要展示的插件命令（按名排序）。台账不是 Compose 状态，
     * 调用方在菜单展开时读一次即可（命令注册发生在插件加载时，非高频变化）。
     */
    fun menuCommands(): List<DshCommandLedger.Command> = DshCommandLedger.list()

    // ── 内部 ────────────────────────────────────────────────

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    /**
     * `evaluateJavascript` 的 result 是 **JS 转义过的 JSON 字面量**
     * （形如 `"{\"kind\":\"action\"}"`）——外层引号 + 反斜杠，不能直接当 JSON 解。
     * 这里按 JS 字符串字面量反转义。
     */
    internal fun unquoteJsString(raw: String?): String {
        if (raw == null) return ""
        val t = raw.trim()
        if (t.isEmpty() || t == "null") return ""
        if (!t.startsWith("\"") || !t.endsWith("\"") || t.length < 2) return t
        val body = t.substring(1, t.length - 1)
        val sb = StringBuilder(body.length)
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (ch != '\\' || i == body.length - 1) {
                sb.append(ch)
                i++
                continue
            }
            i++
            when (val esc = body[i]) {
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                'u' -> {
                    if (i + 4 < body.length) {
                        val hex = body.substring(i + 1, i + 5)
                        sb.append(hex.toIntOrNull(16)?.toChar() ?: ' ')
                        i += 4
                    }
                }
                else -> sb.append(esc)
            }
            i++
        }
        return sb.toString()
    }
}
