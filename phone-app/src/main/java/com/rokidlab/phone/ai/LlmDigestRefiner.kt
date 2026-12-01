package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_API_KEY
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_BASE_URL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_MODEL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_USE_LOCAL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.AI_PREFS
import com.rokidlab.phone.ai.llm.LlmRegistry
import com.rokidlab.phone.ai.session.AgentSessionStore
import com.rokidlab.phone.domain.AiConfig
import com.rokidlab.phone.util.SecretStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 滚动摘要的 **LLM 精炼器**（`AgentSessionStore.digestRefiner` 的 Android 侧实现）。
 *
 * 为什么读配置不走 `AiConfigService`：那个服务挂在 [com.rokidlab.phone.glasses.CxrLHiRokidSession]
 * 会话实例上，而摘要精炼在**任何会话记录路径**上都会发生（含后台自主任务）。
 * 直接读同一份 prefs（`AI_PREFS`，键常量单一数据源在 `CxrLHiRokidSession.Companion`），
 * 与 `getAiConfig()` 读的是同一批键 —— 不会漂移。
 *
 * 失败语义（与 [AgentSessionStore.DigestRefiner] 契约一致）：**任何**失败都返回 null，
 * 上层保留本地提取的摘要。精炼是锦上添花，绝不能变成新的故障点。
 */
internal object LlmDigestRefiner {
    private const val TAG = "LlmDigestRefiner"

    /** 构造绑定 [context] 的精炼器（每会话存一份 lambda，配置每次调用时现读 —— 换模型即时生效） */
    fun refinerFor(context: Context): AgentSessionStore.DigestRefiner =
        AgentSessionStore.DigestRefiner { turns, budget -> refine(context.applicationContext, turns, budget) }

    private fun refine(context: Context, turns: List<Pair<String, String>>, budget: Int): String? {
        val prefs = context.getSharedPreferences(AI_PREFS, 0)
        // 本地模型不精炼：小窗口 + 数秒级首字延迟，摘要这点收益盖不住开销（本地摘要兜底）
        if (prefs.getBoolean(KEY_AI_USE_LOCAL, false)) return null
        val cfg = AiConfig(
            baseUrl = prefs.getString(KEY_AI_BASE_URL, "").orEmpty().ifBlank { "https://api.deepseek.com" },
            apiKey = SecretStore.get(prefs, KEY_AI_API_KEY).orEmpty(),
            model = prefs.getString(KEY_AI_MODEL, "").orEmpty().ifBlank { "deepseek-chat" },
        )
        val service = LlmRegistry.newService(cfg, LlmRegistry.Profile.DIGEST)
        // P1-7：摘要请求复用原会话前缀 —— turns 本身就是 (role, text) 序列（旧摘要 system+
        // 本轮 user/assistant），原样作为 messages 前缀下发，指令作为最后一条 user 追加。
        // 改造前把所有内容揉进一条裸 user，前缀每次全变、KV cache 命中为零。
        val messages = buildDigestMessages(turns, budget)
        val out = service.chatTurn(messages).content?.trim().orEmpty()
        if (out.isBlank()) return null
        // 剥掉模型偶尔加的围栏与自由文本，只收要点行；实在一行都不合规就收原文（比丢弃强）
        val lines = out.lineSequence()
            .map { it.trim().removePrefix("```").trim() }
            .filter { it.startsWith("·") || it.startsWith("-") || it.startsWith("•") }
            .map { it.removePrefix("·").removePrefix("-").removePrefix("•").trim() }
            .filter { it.isNotBlank() }
            .toList()
        val refined = if (lines.isEmpty()) out else lines.map { "· $it" }.joinToString("\n")
        Log.i(TAG, "digest refined: ${refined.length} chars (budget=$budget, turns=${turns.size})")
        return refined
    }

    /**
     * 精炼 prompt 的构造（**纯函数** —— 抽成独立函数就是为了能单测，见 `LlmDigestRefinerTest`）。
     *
     * ## 八段式 checkpoint（2026-11-29 P1-7，对齐 DSH 结构化压缩）
     *
     * 旧版七段只覆盖"该记什么"，但**已确认的结论与验证状态**散落在 ③⑦ 里，模型常在预算
     * 紧张时把它们当成"过程"精简掉，结果后续对话重复已经验证过的事。第八段把"哪些结论
     * 已经拍板、交付物是否验证过"单列出来。硬性要求 ④⑥ 一条都不能丢、预算不足时优先保它们。
     * 输出格式不变（"· " 行），解析层零改动；本地首句提取层（`BasicCompactionEngine`）也不动。
     *
     * ## 前缀复用（P1-7）
     * [buildDigestMessages] 把 [turns] 原样作为 messages 前缀、指令作为最后一条 user 追加 ——
     * 前缀逐字节稳定，KV cache 可命中。改造前所有内容揉进一条裸 user，前缀每轮全变。
     */
    internal fun buildDigestPrompt(turns: List<Pair<String, String>>, budget: Int): String = buildString {
        append(digestInstructions(budget))
        append("\n对话记录：\n")
        turns.forEach { (role, text) ->
            append(
                when (role) {
                    "user" -> "用户："
                    "assistant" -> "AI："
                    // 其余（含 system）按内容语义标注，不硬套"AI：" ——
                    // 谎报角色比不标更糟：模型会据此误判这段话是谁说的。
                    else -> "【既有摘要】\n"
                }
            ).append(text).append('\n')
        }
    }

    /** 八段指令正文（纯函数；[buildDigestPrompt] 与 [buildDigestMessages] 共用，不重复逻辑）。 */
    internal fun digestInstructions(budget: Int): String = buildString {
        append("以下是更早的一段对话记录。请把它压缩成一份滚动摘要，供助手在后续对话中恢复记忆。\n")
        append("要求：\n")
        append("1. 只输出要点行：每行以「· 」开头，一行一个要点；不要任何开场白、解释或代码围栏。\n")
        append("2. 要点必须落在以下八个侧面之一（续接对话所需信息的最小集合）：\n")
        append("   ① 用户最初要什么（最终目标，不是过程诉求）；\n")
        append("   ② 动过哪些文件或资源（路径 + 改了什么）；\n")
        append("   ③ 踩过的坑与错误（失败的做法与原因，避免重蹈）；\n")
        append("   ④ 还没做完的事（明确待办 —— 用户可能正等着继续）；\n")
        append("   ⑤ 正在做什么（中断点）；\n")
        append("   ⑥ 下一步做什么（最重要：信息不足时也给出最合理的推测，不要留空）；\n")
        append("   ⑦ 关键上下文（容易忘但后续必须依赖的事实：约定、决定、版本、路径）；\n")
        append("   ⑧ 已确认的结论与验证状态（哪些方案已拍板、交付物是否验证通过，避免重复已做完的事）。\n")
        append("3. **待办与下一步一条都不能丢** —— 摘要是后续对话唯一能续接的地方；")
        append("总长不够时优先保 ④⑥，其余侧面可精简措辞。\n")
        append("4. 要点按对话时间排序，总长不超过 ").append(budget).append(" 字。\n")
        // ★ 2026-10-09：输入里可能出现 role="system" 的**既有摘要**（累积性遗忘修复）。
        //   它不是一句"AI 说的话"，标错角色会让模型把它当成对话内容里的一句，
        //   从而当成"这一句是助手说的"而不是"这是此前对话的结论摘要"。
        //   明确标成【既有摘要】并要求**保留其要点**：这一段是本次新增记录里没有的信息，
        //   丢了就等于把更早的结论从摘要里删掉（那正是本次修复的原始 bug）。
        append("5. 若输入开头有【既有摘要】段落，**必须保留其中的要点**（可精简措辞，但不可丢弃信息），")
        append("它代表更早那段对话已经得出的结论，后续记录里不会再出现这些内容；")
        append("新旧摘要要**合并**成一份，不要照抄旧摘要。\n")
        // 前缀复用后会话正文不再嵌在指令里，而是作为独立 messages 下发。
        append("6. 上面的对话记录已按角色分条给出；本条指令是最后一条消息，不要把它当成对话内容复述。")
    }

    /**
     * 构造摘要请求 messages（P1-7 前缀复用）：[turns] 原样作为前缀（每条一个 message），
     * 八段指令作为**最后一条 user** 追加。
     *
     * 前缀逐字节稳定 ⇒ 上游 KV cache 可复用；指令固定在尾部 ⇒ 摘要请求之间只有尾部变化。
     * 无 turns 时退化为单条 user（与旧行为等价，空摘要场景）。
     */
    internal fun buildDigestMessages(turns: List<Pair<String, String>>, budget: Int): JSONArray {
        val messages = JSONArray()
        turns.forEach { (role, text) ->
            // role 原样透传：system（既有摘要）/ user / assistant 都是合法 OpenAI role。
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        messages.put(
            JSONObject().put("role", "user").put("content", digestInstructions(budget)),
        )
        return messages
    }
}
