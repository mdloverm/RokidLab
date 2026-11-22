package com.rokidlab.phone.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SummaryNudgePolicy] 语义锁定（收尾阶段请求侧纯策略）。
 * 改策略实现前先改这里 —— 断言全部指向生产代码，非同义反复。
 *
 * ⚠️ 单测环境 org.json 键序无契约（Android 保插入序、单测 HashMap）：所有断言
 * 只依赖单条消息的 role/content 取值，不依赖跨消息字段顺序。
 */
class SummaryNudgePolicyTest {

    // ---------- compose：三档措辞 ----------

    @Test
    fun `只读模式恒给只读引导语，且优先级高于续轮升级与预算说明`() {
        val r0 = SummaryNudgePolicy.compose(readOnlyTools = true, retry = 0, budgetExhausted = false)
        val r2 = SummaryNudgePolicy.compose(readOnlyTools = true, retry = 2, budgetExhausted = true)
        val expected = "请直接收尾：不要再调用任何工具，用一两句中文给出最终结论。"
        assertEquals(expected, r0)
        assertEquals(expected, r2)
        assertFalse(r2.contains("save_code_file")) // 无人值守场景不存在落盘，不许幻觉引导
        assertFalse(r2.contains("注意"))            // 没人接话，不需要"说继续"
    }

    @Test
    fun `首轮未触顶只有落盘放行引导，不含预算说明`() {
        val nudge = SummaryNudgePolicy.compose(readOnlyTools = false, retry = 0, budgetExhausted = false)
        assertTrue(nudge.startsWith("请收尾："))
        assertTrue(nudge.contains("save_code_file"))
        assertFalse(nudge.contains("注意"))
    }

    @Test
    fun `首轮触顶追加如实交代未完成部分的预算说明`() {
        val base = SummaryNudgePolicy.compose(readOnlyTools = false, retry = 0, budgetExhausted = false)
        val withBudget = SummaryNudgePolicy.compose(readOnlyTools = false, retry = 0, budgetExhausted = true)
        // 触顶版 = 基础版前缀 + 预算说明（拼接序锁定：说明接在尾部）
        assertTrue(withBudget.startsWith(base))
        assertTrue(withBudget.contains("注意：本次工具调用轮次预算已经用尽"))
        assertTrue(withBudget.contains("「继续」"))
    }

    @Test
    fun `续轮升级为禁止措辞`() {
        val nudge = SummaryNudgePolicy.compose(readOnlyTools = false, retry = 1, budgetExhausted = false)
        assertTrue(nudge.contains("你上一次仍没有给出结论"))
        assertTrue(nudge.contains("禁止"))
    }

    // ---------- mergeIntoTail：就地合并规则 ----------

    private fun userMsg(content: String): JSONObject = JSONObject().apply {
        put("role", "user")
        put("content", content)
    }

    @Test
    fun `tail是真实用户消息时保留原文合并，不整条替换`() {
        val messages = JSONArray().put(userMsg("帮我把数据导出"))
        val nudge = "请收尾：直接给结论。"
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = null, nudge = nudge)
        assertEquals(1, messages.length())
        assertEquals("帮我把数据导出\n\n$nudge", messages.getJSONObject(0).optString("content"))
    }

    @Test
    fun `tail以上一轮引导语结尾时先剥旧再并新`() {
        val old = "上一轮的引导语。"
        val messages = JSONArray().put(userMsg("帮我导出数据\n\n$old"))
        val nudge = "你上一次仍没有给出结论，请立刻给最终结论。"
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = old, nudge = nudge)
        assertEquals(1, messages.length())
        // 旧引导语被剥掉且 trimEnd，只留真实正文 + 新引导语；不出现连续两条 user
        assertEquals("帮我导出数据\n\n$nudge", messages.getJSONObject(0).optString("content"))
    }

    @Test
    fun `真实消息恰好以上一轮引导语相似文本结尾但不完整时按原文保留`() {
        val old = "上一轮的引导语。"
        // 不以 old 结尾（用户后来说了别的话）⇒ 不能误剥
        val messages = JSONArray().put(userMsg("等一下，先别收尾。上一轮的引导"))
        val nudge = "新引导语。"
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = old, nudge = nudge)
        assertEquals("等一下，先别收尾。上一轮的引导\n\n$nudge", messages.getJSONObject(0).optString("content"))
    }

    @Test
    fun `剥旧后正文为空时直接写新引导语不残留空行`() {
        val old = "上一轮的引导语。"
        val messages = JSONArray().put(userMsg(old)) // 上一轮只有引导语、没有真实正文
        val nudge = "新引导语。"
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = old, nudge = nudge)
        assertEquals(nudge, messages.getJSONObject(0).optString("content"))
    }

    @Test
    fun `tail是assistant时追加新user消息且原消息不动`() {
        val messages = JSONArray().put(JSONObject().apply {
            put("role", "assistant")
            put("content", JSONObject.NULL)
        })
        val nudge = "请收尾：直接给结论。"
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = null, nudge = nudge)
        assertEquals(2, messages.length())
        assertEquals("assistant", messages.getJSONObject(0).optString("role"))
        assertEquals("user", messages.getJSONObject(1).optString("role"))
        assertEquals(nudge, messages.getJSONObject(1).optString("content"))
    }

    @Test
    fun `空消息序列时追加一条user`() {
        val messages = JSONArray()
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = null, nudge = "n")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).optString("role"))
        assertEquals("n", messages.getJSONObject(0).optString("content"))
    }

    @Test
    fun `连续两轮注入不产生连续user消息`() {
        // 端到端同型：模拟收尾阶段第 0、1 轮连续注入 —— 消息条数恒 1（真实正文轮）
        val messages = JSONArray().put(userMsg("把首页写出来"))
        val n0 = SummaryNudgePolicy.compose(readOnlyTools = false, retry = 0, budgetExhausted = true)
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = null, nudge = n0)
        val n1 = SummaryNudgePolicy.compose(readOnlyTools = false, retry = 1, budgetExhausted = true)
        SummaryNudgePolicy.mergeIntoTail(messages, previousNudge = n0, nudge = n1)
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).optString("role"))
        val content = messages.getJSONObject(0).optString("content")
        assertTrue(content.startsWith("把首页写出来"))
        assertTrue(content.contains("你上一次仍没有给出结论"))
        assertFalse(content.contains("请收尾：")) // 旧引导语已剥净
    }
}
