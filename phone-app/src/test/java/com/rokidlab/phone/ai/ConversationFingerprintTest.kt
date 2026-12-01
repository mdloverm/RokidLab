package com.rokidlab.phone.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 会话指纹单测：多轮稳定（能命中缓存）+ 不同会话分离（不串缓存）。 */
class ConversationFingerprintTest {

    private fun messages(system: String, user: String): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content", system))
        .put(JSONObject().put("role", "user").put("content", user))

    @Test
    fun `同一会话指纹稳定且为 32 位 hex`() {
        val a = ConversationFingerprint.of(messages("你是乐奇", "你好"), "deepseek-chat")
        val b = ConversationFingerprint.of(messages("你是乐奇", "你好"), "deepseek-chat")
        assertEquals(a, b)
        assertEquals(32, a!!.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `后续轮追加历史不改变指纹`() {
        // ★ 这是"缓存能命中"的核心：指纹只认 system+首user+模型，不认后续历史
        val base = ConversationFingerprint.of(messages("sys", "first"), "m")
        val grown = messages("sys", "first")
            .put(JSONObject().put("role", "assistant").put("content", "reply"))
            .put(JSONObject().put("role", "user").put("content", "第二轮"))
        assertEquals(base, ConversationFingerprint.of(grown, "m"))
    }

    @Test
    fun `首 user 或模型不同则指纹不同`() {
        val a = ConversationFingerprint.of(messages("sys", "first"), "m")
        assertNotEquals(a, ConversationFingerprint.of(messages("sys", "second"), "m"))
        assertNotEquals(a, ConversationFingerprint.of(messages("sys", "first"), "other-model"))
        assertNotEquals(a, ConversationFingerprint.of(messages("other sys", "first"), "m"))
    }

    @Test
    fun `缺 system 或缺首 user 返回 null 不编指纹`() {
        val noSystem = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        val noUser = JSONArray().put(JSONObject().put("role", "system").put("content", "sys"))
        assertNull(ConversationFingerprint.of(noSystem, "m"))
        assertNull(ConversationFingerprint.of(noUser, "m"))
        assertNull(ConversationFingerprint.of(messages("sys", "hi"), ""))
    }

    private fun assertTrue(v: Boolean) = org.junit.Assert.assertTrue(v)
}
