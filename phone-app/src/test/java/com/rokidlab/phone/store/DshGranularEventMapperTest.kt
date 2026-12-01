package com.rokidlab.phone.store

import com.rokidlab.phone.ai.session.AssistantMessage
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.ToolCall
import com.rokidlab.phone.ai.session.ToolResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C-M5：官方粒度 durable 事件映射测试。
 * payload 断言解析成 JSON 后比对（不只比字符串）；content 含引号/换行验证转义。
 */
class DshGranularEventMapperTest {

    private val mapper = DshGranularEventMapper()

    private fun rec(seq: Long, event: com.rokidlab.phone.ai.session.SessionEvent) =
        SessionRecord(seq, ts = 0L, event = event)

    @Test
    fun `assistant message maps to official event name and payload shape`() {
        val (name, payload) =
            mapper.map(rec(9, AssistantMessage(turn = 2, step = 1, text = "done", partial = false)))!!
        assertEquals("assistant/message", name)
        assertEquals(2, payload.getInt("turn"))
        assertEquals(1, payload.getInt("step"))
        val message = payload.getJSONObject("message")
        assertEquals("assistant", message.getString("role"))
        assertEquals("done", message.getString("text"))
        assertFalse(message.getBoolean("partial"))
    }

    @Test
    fun `assistant message without step omits the step key`() {
        val (_, payload) =
            mapper.map(rec(1, AssistantMessage(turn = 3, text = "half", partial = true)))!!
        assertEquals(3, payload.getInt("turn"))
        assertFalse(payload.has("step")) // 官方 step 可空：Lab 用键缺席表达
        assertTrue(payload.getJSONObject("message").getBoolean("partial"))
    }

    @Test
    fun `tool result maps with callId name content and truncation flag`() {
        val content = "line1\n\"quoted\" ⑨ 中文"
        val (name, payload) = mapper.map(
            rec(5, ToolResult(turn = 4, step = 2, callId = "c-1", name = "read_text_file", content = content, truncated = true)),
        )!!
        assertEquals("tool/result", name)
        assertEquals(4, payload.getInt("turn"))
        assertEquals(2, payload.getInt("step"))
        val message = payload.getJSONObject("message")
        assertEquals("tool", message.getString("role"))
        assertEquals("c-1", message.getString("callId"))
        assertEquals("read_text_file", message.getString("name"))
        assertEquals(content, message.getString("content")) // 任意文本经 JSON 转义后原样还原
        assertTrue(message.getBoolean("truncated"))
    }

    @Test
    fun `tool result has no error field because lab events carry no failure flag`() {
        val (_, payload) = mapper.map(
            rec(2, ToolResult(turn = 1, callId = "c", name = "n", content = "boom")),
        )!!
        assertFalse(payload.getJSONObject("message").has("error")) // 官方 error? 需显式 isError，Lab 无标志位不伪造
    }

    @Test
    fun `other event kinds map to nothing`() {
        assertNull(mapper.map(rec(3, ToolCall(turn = 1, callId = "c", name = "n", args = "{}"))))
    }
}
