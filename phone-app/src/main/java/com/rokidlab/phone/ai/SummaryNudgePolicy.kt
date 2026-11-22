package com.rokidlab.phone.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * 收尾阶段（summary rounds）的**请求侧纯策略**：每轮注入的收尾引导语怎么写、
 * 写到消息序列的哪里。从 [AiConversationService] 主循环抽出的接缝 ——
 * 抽出理由：这两段有真实事故先例与语义内容（见下），却藏在 4700 行主函数里
 * 无法单测；且它们只依赖入参，天然可纯 JVM 测试。
 *
 * 语义来源：AiConversationService 收尾阶段（2026-10-18 复审修）。
 * 行为契约由 [SummaryNudgePolicyTest] 锁定 —— 改这里先改测试。
 */
object SummaryNudgePolicy {

    /**
     * 构造收尾第 `retry` 轮（0 起）要注入的引导语。
     *
     * 为什么每轮都注入：实测模型会把总结轮额度继续花在「再读一个文件」上，
     * 三轮 content 全空、最后 reply 落到固定兜底文案，用户被告知"无法处理"，
     * 而文件其实已经落盘。
     *
     * 三档措辞：
     *  - 只读模式（定时自主任务）：本轮不存在 save_code_file，别按"还能落盘"引导，
     *    直接要求给结论；也不需要"预算用尽让用户说继续"（无人值守没人接话）。
     *  - 首轮（retry==0）：只放行 save_code_file —— 收尾阶段唯一必要的工作是落盘，
     *    其余读取类调用纯属浪费轮次。触顶是"预算用完"而非"任务做完"：必须让模型在
     *    结论里如实交代未完成部分，而不是让用户以为任务已结束（旧行为是静默截断）。
     *  - 续轮（retry>0）：上一轮仍没给结论，措辞升级为「禁止」。
     *
     * ⚠️ 优先级：readOnlyTools 胜过续轮升级 —— 只读任务不存在落盘工具，
     *    续轮的"除必要的 save_code_file 外"措辞对它是幻觉引导。
     */
    fun compose(readOnlyTools: Boolean, retry: Int, budgetExhausted: Boolean): String {
        if (readOnlyTools) {
            return "请直接收尾：不要再调用任何工具，用一两句中文给出最终结论。"
        }
        return if (retry == 0) {
            "请收尾：如果还有文件没落盘，只允许再调用 save_code_file 写入（一次一个文件）；" +
                "除此之外不要再调用任何工具，直接用一两句中文给出最终结论。" +
                if (budgetExhausted) {
                    "注意：本次工具调用轮次预算已经用尽，因此请在结论中如实说明还剩哪些步骤没做，" +
                        "并提示用户说「继续」以便接着完成。"
                } else {
                    ""
                }
        } else {
            "你上一次仍没有给出结论。现在除必要的 save_code_file 落盘外禁止再调用任何工具，" +
                "请立刻用一两句中文给出最终结论。"
        }
    }

    /**
     * 把第 `nudge` 轮引导语合并进 `messages`（就地修改）。
     *
     * 合并规则：主循环空轮退出时末尾已是一条 user 引导语 —— 在原消息上**就地合并**
     * 而非追加：连续两条 user 消息会被部分服务端直接 400，把整个收尾阶段打掉。
     *
     * ★ 2026-10-18 复审修：若 tail 是上一轮注入的引导语（以 `previousNudge` 结尾）
     *   先剥旧再并新；tail 是用户真实消息（预算即刻耗尽直进收尾等）时保留原文合并，
     *   不整条替换。剥旧后 base 为空（上一轮只有引导语、没有真实正文）时直接写入
     *   新引导语，不产生空行前缀。
     *
     * tail 不是 user（assistant/tool 结尾）或序列为空 → 追加一条新 user 消息。
     */
    fun mergeIntoTail(messages: JSONArray, previousNudge: String?, nudge: String) {
        val tail = messages.optJSONObject(messages.length() - 1)
        if (tail != null && tail.optString("role") == "user") {
            val prev = tail.optString("content")
            val base = previousNudge?.let { ln ->
                if (prev.endsWith(ln)) prev.removeSuffix(ln).trimEnd() else prev
            } ?: prev
            tail.put("content", if (base.isBlank()) nudge else "$base\n\n$nudge")
        } else {
            messages.put(JSONObject().apply {
                put("role", "user")
                put("content", nudge)
            })
        }
    }
}
