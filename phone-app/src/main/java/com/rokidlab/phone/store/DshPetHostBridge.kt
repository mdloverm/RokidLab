package com.rokidlab.phone.store

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.llm.LlmRegistry
import com.rokidlab.phone.ai.llm.ProviderCatalog
import com.rokidlab.phone.domain.AiConfigResolver
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 桌宠「右键菜单三功能」接桥（2026-11-25）：把 Lab 自身的余额查询与对话能力，经
 * [com.rokidlab.phone.store.PetOverlayBridge] 暴露给 host.js 的 fetch 垫片，替代
 * dsh-pet 独立宿主端（`lib/standalone.js`）里刻意留空的 ctx stub。
 *
 * ## 为什么需要这一层
 * dsh-pet 客户端的菜单动作全走 HTTP：`/state`（余额/对话回复/碎碎念文案）、`/chat`、
 * `/whisper`。独立宿主端跑在 proot Node 里，其 ctx 是空壳：
 * `agentDefaultModel.currentSelection()` 硬编码 `standalone`、`credentials.resolve()` 空、
 * `llm.stream()` 直接抛「独立模式未接入模型」。所以 `/state` 的 balance 永远是
 * `{ok:false,reason:"unsupported"}`，`/chat`/`/whisper` 即使 ack 了也吐不出内容。
 *
 * **这不是 Lab 桥的故障，而是 standalone 模式的设计降级。** 与其改第三方 standalone.js
 * （重打包 + 跨进程 RPC + node 生命周期三个大坑），不如在 WebView 侧的 fetch 垫片直接把
 * 这三个端点接管：key 与模型配置留在主进程（本类），JS 只拿到「余额金额」「回复文本」
 * 两个能力结果，不接触明文凭证。
 *
 * ## 线程模型（与 [ToolBridge] 同款）
 * 两个方法都是阻塞调用（余额 GET 8s；对话 15s 档），在 `@JavascriptInterface` 的
 * JavaBridge 线程上经 worker + [CountDownLatch] 桥接，总预算 [BRIDGE_TIMEOUT_MS]。
 * 超时不 interrupt（IO 可能不可中断），返回明确失败而不是让插件无限挂起。
 *
 * ## 边界
 * - 本地模型档（Ollama）：跳过（小窗口 + 无余额端点，收益盖不住开销），返回不支持。
 * - 无 key / 余额端点不支持 / 解析失败 → 如实返回 fail，绝不编金额。
 * - 对话失败 → 返回 fail，client 端 host.js 回 `{ok:false,reason:"generate-error"}`。
 */
internal object DshPetHostBridge {

    private const val TAG = "DshPetHostBridge"

    /**
     * 单次桥调用总预算（2026-11-30）：走 [LlmRegistry.petChat] 的 CHAT 档（30s 读超时）
     * + attempts=2，最坏 60s；再加 OAuth 刷新一次的网络时间留余量。
     * 旧值 25s 是按 DIGEST 15s 定的，换档后必须同步放大，否则模型还没回桥就先超时。
     */
    private const val BRIDGE_TIMEOUT_MS = 95_000L

    /** 桌宠碎碎念/对话的输出上限——气泡文案，不是长文回答。 */
    private const val REPLY_MAX = 160

    /**
     * 查询当前在线配置账户余额，返回 client 可直接塞进 `sections.balance` 的 **leaf.data** JSON：
     * - 成功：`{"ok":true,"provider":"lab","shape":"money","manual":false,"data":{"currency":"CNY","total":"110.00"}}`
     * - 不支持/无凭证/失败：`{"ok":false,"provider":"lab","reason":"fetch-error","message":"…"}`
     *
     * dsh-pet client 的 `toBalanceState`（dsh-client.js:135）读 `ok/shape/data.total/currency`，
     * money 形态要求 `total` 是 **string**、`currency` 只有 "USD" 才显示 $、其余 ¥。
     */
    fun queryBalanceJson(ctx: Context): String = callBlocking {
        // 本地模型档：没有余额这个概念（Ollama 也没有余额端点）。
        // ★ 2026-12-13 修复：旧实现把本地档也归进"online model not configured"，
        //   于是开了 Ollama 的用户被告知"没配在线模型"，被引去填一个他根本不需要的 key。
        //   余额确实查不到，但原因不同 —— 报清楚原因，别让用户修错地方。
        //   判据基于**与对话同源**的有效配置（分组也可能把模型换成本地档）。
        if (com.rokidlab.phone.ai.llm.LlmRegistry.isLocalBase(
                AiConfigResolver.effectiveForCurrentSession(ctx).baseUrl,
            )
        ) {
            return@callBlocking failBalance("unsupported", "local model has no balance endpoint")
        }
        val cfg = balanceConfig(ctx)
            ?: return@callBlocking failBalance("credential-missing", "online model not configured")
        if (ProviderCatalog.matchBaseUrl(cfg.baseUrl)?.supportsBalance != true) {
            return@callBlocking failBalance("unsupported", "provider has no balance endpoint")
        }
        val formatted = ProviderCatalog.queryBalance(cfg.baseUrl, cfg.apiKey)
            ?: return@callBlocking failBalance("fetch-error", "balance query failed")
        // WorkBuddy/Trae 的余额是「N 积分」不是钱：原样按 text 透传，绝不塞进 money
        // 的 total/currency（那会显示成 ¥715，是编金额）。
        if (isPointsBalance(formatted)) {
            return@callBlocking JSONObject().apply {
                put("ok", true)
                put("provider", "lab")
                put("shape", "text")
                put("manual", false)
                put("data", JSONObject().put("text", formatted.trim()))
            }.toString()
        }
        val (currency, total) = parseBalance(formatted)
            ?: return@callBlocking failBalance("fetch-error", "unparsable balance: $formatted")
        JSONObject().apply {
            put("ok", true)
            put("provider", "lab")
            put("shape", "money")
            put("manual", false)
            put("data", JSONObject().put("currency", currency).put("total", total))
        }.toString()
    }

    /**
     * 桌宠一句话回复（对话 / 碎碎念共用）。返回：
     * - 成功：`{"ok":true,"reply":"…"}`
     * - 失败：`{"ok":false,"reason":"generate-error"|"config-error","message":"…"}`
     *
     * @param textJson 形如 `{"text":"用户输入","whisper":false}`；whisper=true 时 text 可空。
     */
    fun chatJson(ctx: Context, textJson: String): String = callBlocking {
        val req = runCatching { JSONObject(textJson) }.getOrElse {
            return@callBlocking failChat("config-error", "bad request")
        }
        val whisper = req.optBoolean("whisper", false)
        val userText = req.optString("text", "").trim()
        val cfg = chatConfig(ctx)
            ?: return@callBlocking failChat(
                "config-error",
                "no usable chat model: set an API key in AI settings, or enable a local model",
            )
        val messages = buildPetMessages(whisper, userText)
        // 统一入口：凭证保鲜 + CHAT 档超时 + 2 次尝试（所有宠物皮肤共用）。
        val turn = LlmRegistry.petChat(ctx, cfg, messages)
            ?: return@callBlocking failChat(
                "credential-expired",
                "provider credential expired, please sign in again",
            )
        val reply = cleanPetReply(turn.content.orEmpty())
            ?: return@callBlocking failChat("generate-error", "empty reply")
        JSONObject().put("ok", true).put("reply", reply).toString()
    }

    // ── worker + latch 阻塞桥 ────────────────────────────────

    private inline fun callBlocking(crossinline work: () -> String): String {
        var out: String? = null
        val latch = CountDownLatch(1)
        val worker = Thread({
            try {
                out = work()
            } catch (t: Throwable) {
                Log.w(TAG, "pet host call failed", t)
                out = """{"ok":false,"reason":"generate-error","message":${JSONObject.quote(t.message ?: "call failed")}}"""
            } finally {
                latch.countDown()
            }
        }, "dsh-pet-host").apply { isDaemon = true }
        worker.start()
        if (!latch.await(BRIDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            // 不 interrupt：网络 IO 可能不可中断，超时只是「这次没等到」
            return """{"ok":false,"reason":"generate-error","message":"timeout after ${BRIDGE_TIMEOUT_MS / 1000}s"}"""
        }
        return out ?: """{"ok":false,"reason":"generate-error","message":"empty response"}"""
    }

    /**
     * **对话/碎碎念**用配置：与主对话完全同源（分组专属模型 ?: 全局），允许本地 Ollama 档。
     *
     * ★ 2026-12-13 两处修复：
     * ① **跟随分组**：旧实现（`onlineConfig`）只读全局槽位。用户在「写作」分组换成智谱、
     *    回到桌面点桌宠，它还在用 DeepSeek —— 观感就是"设置没生效"。桌宠虽是全局悬浮窗、
     *    没有自己的会话，但它**替谁说话**在用户心智里就是"我正在用的那个模型"（即
     *    `currentSessionId` 指向的会话所属分组）。故改走
     *    [AiConfigResolver.effectiveForCurrentSession]，与主循环 `getEffectiveChatAiConfig`
     *    是同一个实现，不可能再分裂。
     * ② **允许本地档**：旧实现见 `useLocal=true` 直接返回 null，理由是"小窗口、没有余额
     *    端点，收益盖不住开销"——**那只对余额成立**。碎碎念/一句话回复恰恰最适合本地
     *    小模型（短、无工具、无长文），却被整段拒绝并报"没配在线模型"，把用户引去填
     *    一个他根本不需要的 key。
     *
     * 判定只关心"这份配置能不能发请求"：本地端点不需要 key，在线端点必须有 key。
     */
    fun chatConfig(ctx: Context): com.rokidlab.phone.domain.AiConfig? {
        val cfg = AiConfigResolver.effectiveForCurrentSession(ctx)
        return cfg.takeIf { AiConfigResolver.isChatUsable(it.baseUrl, it.apiKey) }
    }

    /**
     * **余额查询**用配置：与 [chatConfig] 同源（同样跟随分组），但只接受**在线**端点。
     *
     * 为什么要跟分组：余额属于"这个账户还剩多少钱"。分组用智谱、这里却显示 DeepSeek 的
     * 余额，是一条**错误的事实**（比不显示更糟）。分组把模型换到另一家时，余额必须跟着换。
     *
     * 与 [chatConfig] 仍分两个函数，因为可用条件本来就不同：本地端点能聊天但没有余额。
     * 把它们合成一个，就会出现旧版那种"本地档整段不可用"的过度拒绝。
     */
    fun balanceConfig(ctx: Context): com.rokidlab.phone.domain.AiConfig? {
        val cfg = AiConfigResolver.effectiveForCurrentSession(ctx)
        if (com.rokidlab.phone.ai.llm.LlmRegistry.isLocalBase(cfg.baseUrl)) return null
        return cfg.takeIf { it.apiKey.isNotBlank() }
    }

    // ── 纯函数（抽出来单测）──────────────────────────────────

    /**
     * 是否为积分余额串（WorkBuddy/Trae：`"715 积分"`、Trae 同款）。
     *
     * 判据放在独立纯函数里而不是塞进 [parseBalance]：积分**不是钱**，币种分支解析出来的
     * 数字一旦进了 `money.total` 就会被 client 渲染成 ¥715 —— 这是编造金额，比不显示更糟。
     * 识别后走 `shape:"text"` 把原文交给 client 自行展示。
     */
    internal fun isPointsBalance(formatted: String): Boolean {
        val s = formatted.trim()
        return s.length > 2 && s.endsWith("积分") && s.dropLast(2).trim().let { number ->
            number.isNotEmpty() && number.all { it.isDigit() || it == ',' || it == '.' }
        }
    }

    /**
     * 把展示串 "¥110.00" / "$12.30" / "110.00 CNY" 拆成 client 需要的 (currency, total)。
     * client 的 money 分支：currency=="USD"→$，其余→¥；total 必须是数字字符串。
     */
    internal fun parseBalance(formatted: String): Pair<String, String>? {
        val s = formatted.trim()
        if (s.isEmpty()) return null
        val (currency, number) = when {
            s.first() == '¥' -> "CNY" to s.drop(1)
            s.first() == '$' -> "USD" to s.drop(1)
            s.endsWith(" CNY", ignoreCase = true) -> "CNY" to s.dropLast(4)
            s.endsWith(" USD", ignoreCase = true) -> "USD" to s.dropLast(4)
            else -> "CNY" to s
        }
        val total = number.trim()
        // 只接受纯数字串（可带千分位逗号/小数点），否则不伪冒
        if (total.isEmpty() || !total.matches(Regex("[0-9,]+(?:\\.[0-9]+)?"))) return null
        return currency to total.replace(",", "")
    }

    /** 桌宠 system 人设：短句、口语、不夹带工具/标记——气泡文案而非主对话。 */
    private const val PET_SYSTEM = "你是桌面宠物。用中文说一句简短、自然、有温度的话（不超过60字）。" +
        "只输出这句话本身，不要解释、不要引号、不要任何标记。"

    internal fun buildPetMessages(whisper: Boolean, userText: String): JSONArray {
        val user = if (whisper) {
            "随机说一句碎碎念：今天的一件小事、一个念头，或一句俏皮话。"
        } else {
            "用户对桌宠说：$userText\n用一句话自然回应。"
        }
        return JSONArray()
            .put(JSONObject().put("role", "system").put("content", PET_SYSTEM))
            .put(JSONObject().put("role", "user").put("content", user))
    }

    /** 清洗模型输出：取第一行有效内容、剥引号/围栏，截到 [REPLY_MAX]。 */
    internal fun cleanPetReply(raw: String): String? {
        var s = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && it != "```" && it != "~~~" }
            ?.removePrefix("```")?.removeSuffix("```")?.trim()
            ?: return null
        if (s.length >= 2 && s.first() == '"' && s.last() == '"') s = s.drop(1).dropLast(1).trim()
        if (s.isEmpty()) return null
        return if (s.length > REPLY_MAX) s.take(REPLY_MAX - 1) + "…" else s
    }

    private fun failBalance(reason: String, message: String): String =
        JSONObject().apply {
            put("ok", false)
            put("provider", "lab")
            put("reason", reason)
            put("message", message)
        }.toString()

    private fun failChat(reason: String, message: String): String =
        JSONObject().put("ok", false).put("reason", reason).put("message", message).toString()
}
