package com.rokidlab.phone.store

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.ToolGateway
import com.rokidlab.phone.ai.approval.ToolSource
import com.rokidlab.phone.ai.dsh.DshToolScope
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 插件 → 宿主工具的**阻塞封装**（2026-11-25，阶段 D 落地）。
 *
 * ## 为什么需要这一层
 * `@JavascriptInterface` 的方法是**同步返回**的：JS 侧 `LabHost.callTool(...)` 期待一个
 * 立即拿到的字符串。而工具执行（网络 / 文件 / proot shell / 用户确认）是慢的。
 *
 * 三条可选做法：
 * 1. 在桥线程直接跑 → 期间 WebView 的 JS 线程被占，**插件整个界面僵住**（不可接受）；
 * 2. JS 侧回调式（`callbackId` + 宿主 active 回推）—— AIUI 页面走的就是这套，但它要求
 *    插件代码配合改造，而 dsh 插件的代码是**第三方写好的、不认识 Lab 协议**；
 * 3. **本类**：桥线程起 worker → 主线程不让位 → `CountDownLatch` 等结果（有总预算）。
 *
 * 选 3 的理由：dsh 插件对 `callTool` 的唯一期待就是"像同步函数一样用"。
 * 插件作者不需要学回调协议，`const r = LabHost.callTool("read_text_file", {...})` 就能用。
 *
 * ## 代价（必须知道）
 * 桥线程被阻塞到工具返回或超时。WebView 的 `@JavascriptInterface` 调用发生在
 * WebView 自己的 JavaBridge 线程上（**不是** UI 主线程），所以阻塞它不会冻结 UI；
 * 但**同一个 WebView 里的其它桥调用会排队**（如并发读设置）。
 * 因此预算不能长：[BRIDGE_TIMEOUT_MS] 是硬上限，超时返回明确错误而不是让插件无限等。
 *
 * ## 审批链照旧
 * 一切都在 [ToolGateway.call] 里：域白名单 + 黑名单 + 能力授权 + 限流 + shell 分阶段 +
 * 副作用确认，**一条都不跳过**。插件拿到的结果与页面/对话路径同源。
 */
internal object ToolBridge {

    private const val TAG = "DshToolBridge"

    /**
     * 单次桥调用的总预算。
     *
     * 取值依据：`ApprovalGate` 的页面确认等待已压到 18s（见 ToolGateway 注释），
     * 再留一点余量。**不设更长的理由**：插件界面等 25s 用户已经当它卡死了；
     * 要跑长任务本该用 `run_shell background=true` 拿 runId 轮询，而不是阻塞一次调用。
     */
    private const val BRIDGE_TIMEOUT_MS = 25_000L

    /**
     * 同步执行一个工具并返回 JSON 串。
     *
     * 返回形态（跨桥只能传字符串）：
     * - 成功：`{"ok":true,"result":"…"}`
     * - 失败：`{"ok":false,"error":"…"}`
     * - 超时：`{"ok":false,"error":"timeout after 25s","timeout":true}`
     *
     * ⚠️ 不要在 UI 主线程调（会 ANR）。
     */
    fun callBlocking(
        ctx: Context,
        toolName: String,
        argsJson: String,
        capabilities: Set<String>,
    ): String {
        val allowlist = DshToolScope.allowedTools(capabilities)
        if (toolName.isBlank()) return fail("empty tool name")
        if (toolName !in allowlist) {
            // 双重保险：即使有人绕过 ToolGateway 直接调本方法，也在入口拦一次。
            // 文案带"该工具属于哪条能力"，方便插件作者改声明而不是反复试。
            val need = DshToolScope.capabilityFor(toolName)
            return fail(
                if (need != null) "tool $toolName requires capability $need"
                else "tool $toolName is not available to plugins",
            )
        }
        val appContext = ctx.applicationContext
        var out: String? = null
        var err: String? = null
        val latch = CountDownLatch(1)
        val worker = Thread({
            try {
                val r = ToolGateway.call(
                    context = appContext,
                    name = toolName,
                    arguments = argsJson.ifBlank { "{}" },
                    cbId = "", // 插件路径不做 cbId 幂等（它没有重试协议；重复调用=用户意图）
                    source = ToolSource.DSH_PLUGIN,
                    dshCapabilities = capabilities,
                    capabilityAllowlist = allowlist,
                )
                if (r.ok) out = r.result ?: "" else err = r.error ?: "tool failed"
            } catch (t: Throwable) {
                // 堆栈留 App 内日志：回给插件的只有 message，否则"工具失败"无真因可查
                Log.w(TAG, "plugin tool $toolName failed", t)
                err = t.message ?: t.javaClass.simpleName
            } finally {
                latch.countDown()
            }
        }, "dsh-plugin-tool").apply { isDaemon = true }
        worker.start()
        if (!latch.await(BRIDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            // 不 interrupt：工具可能正处在不可中断的 IO（proot/网络），强杀会让状态半残。
            // 超时只是"这一次调用没等到"，worker 会自然跑完并释放。
            return "{\"ok\":false,\"error\":\"timeout after ${BRIDGE_TIMEOUT_MS / 1000}s\",\"timeout\":true}"
        }
        val e = err
        return if (e != null) fail(e) else ok(out ?: "")
    }

    /**
     * 能力发现：只列该插件被授权的工具（与 [callBlocking] 同一份白名单）。
     * 返回 `{"tools":[{"name":"…","description":"…"}]}`。
     */
    fun listJson(ctx: Context, capabilities: Set<String>): String {
        val allowlist = DshToolScope.allowedTools(capabilities)
        if (allowlist.isEmpty()) return "{\"tools\":[]}"
        return runCatching {
            // 复用网关的清单实现（域/黑名单/hidden 口径与调用准入同一份），只加一层收窄
            ToolGateway.listAllowedJson(ctx.applicationContext, allowlist)
        }.getOrElse {
            Log.w(TAG, "listJson failed", it)
            "{\"tools\":[]}"
        }
    }

    // ── JSON 拼装 ────────────────────────────────────────────

    private fun ok(result: String): String =
        "{\"ok\":true,\"result\":${JSONObject.quote(result)}}"

    private fun fail(msg: String): String =
        "{\"ok\":false,\"error\":${JSONObject.quote(msg)}}"
}
