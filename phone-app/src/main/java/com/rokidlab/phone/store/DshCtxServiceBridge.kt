package com.rokidlab.phone.store

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.OpenAiService
import com.rokidlab.phone.ai.llm.LlmRegistry
import com.rokidlab.phone.ai.llm.ProviderCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * dsh ctx 三个 AI 服务座位的宿主实现（2026-11-25，阶段 C「像 dsh 一样通吃」）。
 *
 * ## 为什么是这一层
 * 官方契约里插件不自己实现 AI，只调三个座位：
 * - `ctx.agentDefaultModel.currentSelection()` → `{provider, model, reasoningEffort?}`（同步）；
 * - `ctx.credentials.resolve(ref)` → `{value, source}` 或 undefined（Promise）；
 * - `ctx.llm.stream(options)` → `AsyncIterable<StreamChunk>`。
 *
 * host.js 之前把这三个座位留给通用 stub（UNVERIFIED），所以任何按 dsh 契约消费 ctx 的插件
 * 都拿不到 Lab 的模型/凭证。本类把它们接成真实现——**能力注册在服务契约层，而不是按某个
 * 插件的 HTTP 路由打补丁**，因此所有走 ctx 契约的插件都自动受益。
 *
 * ## 三条座位的具体口径
 * - **agentDefaultModel**：当前在线配置的 provider id + model；本地模型档 provider = `local`。
 * - **credentials**：只解析「当前 provider 的 key 引用」（形如 `DEEPSEEK_API_KEY`），其余
 *   ref 返回 undefined。用户已拍板「不用考虑安全问题」，本类直接回传 value；但 key 仍只经
 *   bridge 到达 JS 门面，不写日志、不落盘、不进台账。
 * - **llm**：收束式。同步跑完一次 [OpenAiService.chatTurn]，再按官方 [StreamChunk] 形状
 *   重放成 `block-start → text-delta → block-end → finish`；失败产出终止
 *   `finish{reason:{kind:"error",failure}}`（对齐官方「adapter 抛错归一化为 error finish」）。
 *   ⚠️ 这不是真流式：跨 WebView bridge 没有 AsyncIterable 对应物，JS 门面负责把数组包装成
 *   async iterator。`signal` / `tools` / `temperature` 等不跨桥（见 [toChatMessages] 说明）。
 *
 * ## 线程
 * llm 调用阻塞（DIGEST 档读超时 15s），在 JavaBridge 线程经 worker + [CountDownLatch] 桥接，
 * 总预算 [BRIDGE_TIMEOUT_MS]；另两个座位是纯配置读，直接同步返回。
 */
internal object DshCtxServiceBridge {

    private const val TAG = "DshCtxServiceBridge"

    /** 走 [LlmRegistry.petChat] 的 CHAT 档（30s×2 次）+ 凭证刷新余量（2026-11-30）。 */
    private const val BRIDGE_TIMEOUT_MS = 95_000L

    /** 收尾 chunk 的 block 索引——收束式只有一条文本块。 */
    private const val TEXT_BLOCK_INDEX = 0

    // ── ① agentDefaultModel.currentSelection() ────────────────

    /**
     * 同步返回 `{"provider":"deepseek","model":"deepseek-chat"}`；reasoningEffort 有则带上。
     * 本地模型档 provider = `local`、model = 配置里的模型名。
     *
     * ★ 2026-12-13 修两处：
     * ① 配置来源改用 [DshPetHostBridge.chatConfig] —— 旧实现走 `onlineConfig`，
     *    本地模型档被整段判成"未配置"，开 Ollama 的插件拿到的永远是 unknown；
     * ② provider 标注：旧实现 `preset?.id ?: "local"` 把**目录里没有的自定义端点**
     *    也标成 `local`（那是"本地 Ollama"的专用值，语义被污染）。现在三态分开：
     *    本地端点 → `local`；目录命中的供应商 → 它的 id；其余 → `custom`。
     */
    fun currentSelectionJson(ctx: Context): String {
        val cfg = DshPetHostBridge.chatConfig(ctx)
        // 无可用配置时 fail-closed：给 "unknown" 而不是猜一个 provider 名
        val provider = selectionProvider(
            baseUrl = cfg?.baseUrl.orEmpty(),
            presetId = cfg?.let { ProviderCatalog.matchBaseUrl(it.baseUrl)?.id },
            hasConfig = cfg != null,
        )
        return selectionJson(
            provider = provider,
            model = cfg?.model?.takeIf { it.isNotBlank() } ?: "unknown",
        )
    }

    /**
     * provider 标注口径（纯函数，JVM 可测）。
     *
     * 这三个值的含义必须互不重叠，否则插件侧无法据此选协议适配器：
     * - `local` = 本机 Ollama（无 key、OpenAI 兼容但能力面不同）；
     * - `custom` = 用户自填端点（目录未收录）——**它不是本地**，旧实现把它错标成 local；
     * - `unknown` = 根本没有可用配置（fail-closed，不猜）。
     */
    internal fun selectionProvider(baseUrl: String, presetId: String?, hasConfig: Boolean): String = when {
        !hasConfig -> "unknown"
        com.rokidlab.phone.ai.llm.LlmRegistry.isLocalBase(baseUrl) -> "local"
        presetId != null -> presetId
        else -> "custom"
    }

    // ── ② credentials.resolve(ref) ────────────────────────────

    /**
     * @param refEnv 形如 `DEEPSEEK_API_KEY` 的凭证引用（官方 CredentialRef = 环境变量名）。
     * @return `{"value":"sk-…","source":"lab"}`；ref 不属于当前 provider 或未配置 key → `null`。
     *
     * 本地模型档：没有 key 可给（Ollama 不需要凭证）⇒ 恒 null。
     */
    fun resolveCredentialJson(ctx: Context, refEnv: String): String {
        val cfg = DshPetHostBridge.chatConfig(ctx) ?: return "null"
        if (cfg.apiKey.isBlank()) return "null"
        val preset = ProviderCatalog.matchBaseUrl(cfg.baseUrl) ?: return "null"
        if (!credentialRefMatches(refEnv, preset.id)) return "null"
        return JSONObject()
            .put("value", cfg.apiKey)
            .put("source", "lab")
            .toString()
    }

    // ── ③ llm.stream(options) ─────────────────────────────────

    /**
     * 收束式 stream：一次 chatTurn，重放成标准 StreamChunk JSON 数组串。
     * @param optionsJson 官方 GenerateOptions 的 JSON（messages/system/tools/…）。
     * @return JSON 数组字符串；调用方（host.js）包装成 AsyncIterable。
     */
    fun llmStreamJson(ctx: Context, optionsJson: String): String = callBlocking {
        val options = runCatching { JSONObject(optionsJson) }
            .getOrElse { return@callBlocking errorChunks("bad-options", "invalid GenerateOptions") }

        val cfg = DshPetHostBridge.chatConfig(ctx)
            ?: return@callBlocking errorChunks(
                "config-error",
                "no usable chat model: set an API key in AI settings, or enable a local model",
            )

        val messages = toChatMessages(options)
        if (messages.length() == 0) {
            return@callBlocking errorChunks("bad-options", "no messages in GenerateOptions")
        }

        // 与右键菜单对话共用同一入口：凭证保鲜 + CHAT 档超时 + 2 次尝试。
        val turn = LlmRegistry.petChat(ctx, cfg, messages)
            ?: return@callBlocking errorChunks(
                "credential-expired",
                "provider credential expired, please sign in again",
            )
        val text = turn.content.orEmpty()
        if (text.isBlank()) {
            return@callBlocking errorChunks("empty-reply", "model returned empty content")
        }
        successChunks(text)
    }

    // ── worker + latch ────────────────────────────────────────

    private inline fun callBlocking(crossinline work: () -> String): String {
        var out: String? = null
        val latch = CountDownLatch(1)
        val worker = Thread({
            try {
                out = work()
            } catch (t: Throwable) {
                Log.w(TAG, "llm stream call failed", t)
                out = errorChunks("stream-failed", t.message ?: "stream failed")
            } finally {
                latch.countDown()
            }
        }, "dsh-ctx-llm").apply { isDaemon = true }
        worker.start()
        if (!latch.await(BRIDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            // 不 interrupt：网络 IO 可能不可中断
            return errorChunks("timeout", "timeout after ${BRIDGE_TIMEOUT_MS / 1000}s")
        }
        return out ?: errorChunks("empty-response", "empty bridge response")
    }

    // ── 纯函数（JVM 单测）──────────────────────────────────────

    internal fun selectionJson(provider: String, model: String): String = JSONObject()
        .put("provider", provider)
        .put("model", model)
        .toString()

    /**
     * ref 是否指向当前 provider 的 key：允许 `<PROVIDER>_API_KEY`（provider 大写、非字母数字折成 `_`），
     * 也允许通用 `LLM_API_KEY` / `API_KEY`。其余引用一律不解析——避免把 DeepSeek key 交给
     * 声明要别的 provider key 的插件。
     */
    internal fun credentialRefMatches(refEnv: String, providerId: String): Boolean {
        val ref = refEnv.trim()
        if (ref.isEmpty()) return false
        val canonical = providerId.uppercase().replace(Regex("[^A-Z0-9]"), "_") + "_API_KEY"
        return ref == canonical || ref == "LLM_API_KEY" || ref == "API_KEY"
    }

    /**
     * 把官方 GenerateOptions 转成 Lab chatTurn 能吃的 messages 数组。
     * - `messages[]`：每条形如 `{role,content}`；content 是 ContentBlock[]（取 `type=text` 的 `text`），
     *   兼容 content 直接是字符串的非标准调用。只保留 system/user/assistant 三种角色：
     *   `developer` 折成 `system`，`tool` 与未知 role 跳过（DIGEST 档不接工具，塞进去只会 400）。
     * - 顶层 `system`：前置成 system 消息（one-shot 用法；loop 请求通常自带 system 消息且不传此字段）。
     * - 不跨桥字段：`tools`（DIGEST 档不接工具）、`temperature`/`maxTokens`/`stop`（chatTurn 无对应形参）、
     *   `signal`（AbortSignal 无法序列化）、`sessionId`/`purpose`（路由元数据，Lab 无对应语义）。
     */
    internal fun toChatMessages(options: JSONObject): JSONArray {
        val out = JSONArray()
        val system = options.optString("system", "").trim()
        if (system.isNotEmpty()) {
            out.put(JSONObject().put("role", "system").put("content", system))
        }
        val messages = options.optJSONArray("messages") ?: return out
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = when (m.optString("role", "")) {
                "developer" -> "system" // OpenAI 兼容端点普遍把 developer 当 system
                else -> m.optString("role", "")
            }
            // 只放 Lab 能正确表达的角色：tool 消息带 tool_call_id 而 DIGEST 档不接工具，
            // 放进去只会让请求 400；未知 role 同理不进上下文（fail-closed）。
            if (role !in setOf("system", "user", "assistant")) continue
            val content = flattenContent(m.opt("content")) ?: continue
            out.put(JSONObject().put("role", role).put("content", content))
        }
        return out
    }

    /** ContentBlock[] → 纯文本；只取 `type=text`（reasoning/image/tool 不进 Lab 文本上下文）。 */
    internal fun flattenContent(raw: Any?): String? = when (raw) {
        is String -> raw.trim().takeIf { it.isNotEmpty() }
        is JSONArray -> buildString {
            for (i in 0 until raw.length()) {
                val block = raw.optJSONObject(i) ?: continue
                if (block.optString("type", "") == "text") {
                    val t = block.optString("text", "")
                    if (t.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(t)
                    }
                }
            }
        }.trim().takeIf { it.isNotEmpty() }
        else -> null
    }

    /** 成功序列：block-start(text) → text-delta → block-end(含完整块) → finish(stop)。 */
    internal fun successChunks(text: String): String = JSONArray()
        .put(JSONObject().put("type", "block-start").put("index", TEXT_BLOCK_INDEX).put("blockType", "text"))
        .put(JSONObject().put("type", "text-delta").put("index", TEXT_BLOCK_INDEX).put("text", text))
        .put(
            JSONObject().put("type", "block-end").put("index", TEXT_BLOCK_INDEX).put(
                "block", JSONObject().put("type", "text").put("text", text),
            ),
        )
        .put(JSONObject().put("type", "finish").put("reason", JSONObject().put("kind", "stop")))
        .toString()

    /** 失败序列：终止 finish(error)，failure 带机器码 + 人类可读消息（对齐官方 LlmFailure）。 */
    internal fun errorChunks(code: String, message: String): String = JSONArray()
        .put(
            JSONObject().put("type", "finish").put(
                "reason", JSONObject().put("kind", "error").put(
                    "failure", JSONObject().put("code", code).put("message", message),
                ),
            ),
        )
        .toString()
}
