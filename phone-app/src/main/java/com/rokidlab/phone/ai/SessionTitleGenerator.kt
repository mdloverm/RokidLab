package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.llm.LlmRegistry
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.AI_PREFS
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_API_KEY
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_BASE_URL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_MODEL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_USE_LOCAL
import com.rokidlab.phone.domain.AiConfig
import com.rokidlab.phone.util.SecretStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 会话标题的 **AI 生成器**——对齐 dsh 的 `dsh-experimental-session-titles-bundle`。
 *
 * ## 它补的是什么
 * Lab 原本的标题是 [com.rokidlab.phone.store.ChatSessionStore.titleFrom]（首条用户消息截断 18 字），
 * 经常得到"帮我查一下这个""这个问题怎么处理"这种看不出主题的标题。dsh 在同位置做的是
 * **首轮对话后用轻量模型生成一个精准短标题**。这里用同一思路：把首轮的 user/assistant
 * 喂给 DIGEST 轻量档，让它产出一个不超过 [TITLE_MAX] 字的主题标题。
 *
 * ## 为什么复用 [LlmDigestRefiner] 的模式而不是新造调用
 * - 配置读同一份 prefs 键（单一数据源在 `CxrLHiRokidSession.Companion`），换模型即时生效；
 * - 走 `LlmRegistry.Profile.DIGEST` 轻量档（摘要/标题这类后处理共用），不占用主对话档；
 * - **失败语义相同**：任何失败返回 null，上层保留截断标题——标题是锦上添花，绝不能成为故障点。
 *
 * ## 边界
 * - 本地模型跳过（小窗口 + 数秒级首字延迟，标题这点收益盖不住开销）。
 * - 只吃首轮的有限文本（输入截断到 [INPUT_MAX]），不让标题生成背上整段会话成本。
 */
internal object SessionTitleGenerator {
    private const val TAG = "SessionTitleGenerator"

    /** 标题最大字数（与列表卡片一行放得下的尺度一致） */
    const val TITLE_MAX = 18

    /** 喂给模型的输入上限：首轮对话足够定主题，且不让后处理成本失控 */
    private const val INPUT_MAX = 900

    /**
     * 生成标题；任何失败（含本地模型/无 key/空回复/异常）都返回 null。
     * 调用方据此决定"保留原截断标题"。
     */
    fun generate(context: Context, userText: String, assistantText: String): String? {
        val prefs = context.getSharedPreferences(AI_PREFS, 0)
        if (prefs.getBoolean(KEY_AI_USE_LOCAL, false)) return null
        val cfg = AiConfig(
            baseUrl = prefs.getString(KEY_AI_BASE_URL, "").orEmpty().ifBlank { "https://api.deepseek.com" },
            apiKey = SecretStore.get(prefs, KEY_AI_API_KEY).orEmpty(),
            model = prefs.getString(KEY_AI_MODEL, "").orEmpty().ifBlank { "deepseek-chat" },
        )
        if (cfg.apiKey.isBlank() && !cfg.baseUrl.contains("127.0.0.1") && !cfg.baseUrl.contains("localhost")) {
            return null
        }
        return runCatching {
            val service = LlmRegistry.newService(cfg, LlmRegistry.Profile.DIGEST)
            val messages = JSONArray().put(
                JSONObject().put("role", "user").put("content", buildPrompt(userText, assistantText)),
            )
            val out = service.chatTurn(messages).content?.trim().orEmpty()
            clean(out)
        }.onFailure {
            Log.w(TAG, "title generation failed, keep truncated title", it)
        }.getOrNull()
    }

    /**
     * 清洗模型输出：只取第一行、剥掉引号/围栏/常见前缀，截断到 [TITLE_MAX]。
     * **纯函数**——抽出来是为了单测（见 SessionTitleGeneratorTest）。
     */
    internal fun clean(raw: String): String? {
        // 取第一条"有内容且不是纯围栏"的行——模型偶尔把标题包在 ``` 代码块里，
        // 第一行会是裸 "```"，直接 removePrefix 会得到空串而丢掉真正的标题。
        var s = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { line -> line.isNotBlank() && line != "```" && line != "~~~" }
            ?.removePrefix("```")
            ?.removeSuffix("```")
            ?.trim()
            ?: return null
        // 剥掉「标题：」「Title:」这类前缀和包裹引号
        s = s.removePrefix("标题：").removePrefix("标题:").removePrefix("Title:").trim()
        if (s.length >= 2 && s.first() == '"' && s.last() == '"') s = s.drop(1).dropLast(1).trim()
        if (s.isEmpty() || s == DEFAULT_TITLE_MARK) return null
        return if (s.length > TITLE_MAX) s.take(TITLE_MAX - 1) + "…" else s
    }

    private const val DEFAULT_TITLE_MARK = "新对话"

    /**
     * Prompt 构造：**纯函数**（可单测）。输入先截断，防标题成本失控；
     * 明确要求"不要开场白/引号/ Markdown"，让 [clean] 的解析稳定。
     */
    internal fun buildPrompt(userText: String, assistantText: String): String {
        val u = userText.trim().take(INPUT_MAX)
        val a = assistantText.trim().take(INPUT_MAX)
        return buildString {
            append("为下面这段对话生成一个简短标题，让人一眼看出主题。\n")
            append("要求：只输出标题本身，不超过 ").append(TITLE_MAX).append(" 个汉字；")
            append("不要引号、不要「标题：」前缀、不要解释、不要 Markdown。\n\n")
            append("用户：").append(u).append('\n')
            append("AI：").append(a)
        }
    }
}
