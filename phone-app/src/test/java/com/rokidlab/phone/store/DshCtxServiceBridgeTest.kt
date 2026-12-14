package com.rokidlab.phone.store

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [DshCtxServiceBridge] 纯函数单测：不碰 Android/网络，只锁契约形状与 fail-closed 判据。 */
class DshCtxServiceBridgeTest {

    @Test
    fun `selection json matches official shape`() {
        val o = JSONObject(DshCtxServiceBridge.selectionJson("deepseek", "deepseek-chat"))
        assertEquals("deepseek", o.getString("provider"))
        assertEquals("deepseek-chat", o.getString("model"))
        assertFalse(o.has("value")) // 不含凭证
    }

    /**
     * provider 标注三态互不重叠（2026-12-13 修复）。
     *
     * 旧实现 `preset?.id ?: "local"` 把**目录未收录的自定义端点**也标成 `local` ——
     * 而 `local` 是"本机 Ollama"的专用值（无 key、能力面不同）。插件据此选协议适配器，
     * 误标会让它的判断前提从第一步就错。三个值必须各管一摊：
     * local（本机）/ custom（自填端点）/ unknown（无配置，fail-closed 不猜）。
     */
    @Test
    fun `provider label separates local custom and unknown`() {
        // 本机 Ollama：无论 presetId 有没有，local 优先
        assertEquals("local", DshCtxServiceBridge.selectionProvider("http://127.0.0.1:11434/v1", null, true))
        assertEquals("local", DshCtxServiceBridge.selectionProvider("http://localhost:11434/v1", "deepseek", true))
        // 目录命中的供应商 → 它的 id
        assertEquals("deepseek", DshCtxServiceBridge.selectionProvider("https://api.deepseek.com", "deepseek", true))
        // 自填端点（目录未收录）→ custom，**绝不能是 local**
        assertEquals("custom", DshCtxServiceBridge.selectionProvider("https://my-gateway.example.com/v1", null, true))
        // 根本没有可用配置 → unknown（不猜一个 provider 名）
        assertEquals("unknown", DshCtxServiceBridge.selectionProvider("", null, false))
        assertEquals("unknown", DshCtxServiceBridge.selectionProvider("https://api.deepseek.com", "deepseek", false))
    }

    @Test
    fun `credential ref only matches current provider or generic alias`() {
        assertTrue(DshCtxServiceBridge.credentialRefMatches("DEEPSEEK_API_KEY", "deepseek"))
        assertTrue(DshCtxServiceBridge.credentialRefMatches("LLM_API_KEY", "deepseek"))
        assertTrue(DshCtxServiceBridge.credentialRefMatches("API_KEY", "siliconflow"))
        assertTrue(DshCtxServiceBridge.credentialRefMatches("SILICONFLOW_API_KEY", "siliconflow"))
        // provider id 里的连字符/点折成下划线（如 deepseek-official → DEEPSEEK_OFFICIAL_API_KEY）
        assertTrue(DshCtxServiceBridge.credentialRefMatches("DEEPSEEK_OFFICIAL_API_KEY", "deepseek-official"))
        assertFalse(DshCtxServiceBridge.credentialRefMatches("OPENAI_API_KEY", "deepseek"))
        assertFalse(DshCtxServiceBridge.credentialRefMatches("", "deepseek"))
        assertTrue(DshCtxServiceBridge.credentialRefMatches(" DEEPSEEK_API_KEY ", "deepseek")) // trim 容忍
    }

    @Test
    fun `flatten content takes text blocks only`() {
        val blocks = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "你好"))
            .put(JSONObject().put("type", "reasoning").put("text", "不该进上下文"))
            .put(JSONObject().put("type", "text").put("text", "世界"))
            .put(JSONObject().put("type", "image").put("attachment", "x"))
        assertEquals("你好\n世界", DshCtxServiceBridge.flattenContent(blocks))
        assertEquals("裸字符串也接受", DshCtxServiceBridge.flattenContent("裸字符串也接受"))
        assertNull(DshCtxServiceBridge.flattenContent(123))
        assertNull(DshCtxServiceBridge.flattenContent(JSONArray().put(JSONObject().put("type", "image"))))
    }

    @Test
    fun `to chat messages prepends system and maps developer role`() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "developer").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "dev"))))
            .put(JSONObject().put("role", "user").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "hi"))))
            .put(JSONObject().put("role", "assistant").put("content", "plain-string"))
            .put(JSONObject().put("role", "thinking").put("content", "unknown role skipped"))
        val options = JSONObject()
            .put("system", "系统提示")
            .put("messages", messages)
        val out = DshCtxServiceBridge.toChatMessages(options)
        assertEquals(4, out.length()) // system + developer→system + user + assistant
        assertEquals("system", out.getJSONObject(0).getString("role"))
        assertEquals("系统提示", out.getJSONObject(0).getString("content"))
        assertEquals("system", out.getJSONObject(1).getString("role"))
        assertEquals("dev", out.getJSONObject(1).getString("content"))
        assertEquals("hi", out.getJSONObject(2).getString("content"))
        assertEquals("plain-string", out.getJSONObject(3).getString("content"))
    }

    @Test
    fun `to chat messages empty when no messages`() {
        assertEquals(0, DshCtxServiceBridge.toChatMessages(JSONObject()).length())
        assertEquals(0, DshCtxServiceBridge.toChatMessages(JSONObject().put("system", "  ")).length())
    }

    @Test
    fun `success chunks follow official StreamChunk shape`() {
        val arr = JSONArray(DshCtxServiceBridge.successChunks("回复内容"))
        assertEquals(4, arr.length())
        assertEquals("block-start", arr.getJSONObject(0).getString("type"))
        assertEquals("text", arr.getJSONObject(0).getString("blockType"))
        assertEquals(0, arr.getJSONObject(0).getInt("index"))
        assertEquals("text-delta", arr.getJSONObject(1).getString("type"))
        assertEquals("回复内容", arr.getJSONObject(1).getString("text"))
        assertEquals("block-end", arr.getJSONObject(2).getString("type"))
        assertEquals("回复内容", arr.getJSONObject(2).getJSONObject("block").getString("text"))
        assertEquals("finish", arr.getJSONObject(3).getString("type"))
        assertEquals("stop", arr.getJSONObject(3).getJSONObject("reason").getString("kind"))
    }

    @Test
    fun `error chunks normalize to terminal finish with LlmFailure`() {
        val arr = JSONArray(DshCtxServiceBridge.errorChunks("timeout", "too slow"))
        assertEquals(1, arr.length())
        val finish = arr.getJSONObject(0)
        assertEquals("finish", finish.getString("type"))
        val reason = finish.getJSONObject("reason")
        assertEquals("error", reason.getString("kind"))
        assertEquals("timeout", reason.getJSONObject("failure").getString("code"))
        assertEquals("too slow", reason.getJSONObject("failure").getString("message"))
        assertFalse(finish.has("text")) // 失败不吐任何内容
    }
}
