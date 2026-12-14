package com.rokidlab.phone.store

import com.rokidlab.phone.ai.LocalOllamaManager
import com.rokidlab.phone.domain.AiConfigResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌宠接桥纯函数回归（2026-11-25）：[DshPetHostBridge] 的余额串解析、messages 构造、
 * 输出清洗抽成纯函数便于 JVM 单测（真机/网络部分由 scripts/test_dsh_host_pet_api.js 覆盖）。
 */
class DshPetHostBridgeTest {

    @Test
    fun `parse cny balance`() {
        assertEquals("CNY" to "110.00", DshPetHostBridge.parseBalance("¥110.00"))
    }

    @Test
    fun `parse usd balance`() {
        assertEquals("USD" to "12.30", DshPetHostBridge.parseBalance("$12.30"))
    }

    @Test
    fun `parse balance with thousands separator`() {
        assertEquals("CNY" to "1234.56", DshPetHostBridge.parseBalance("¥1,234.56"))
    }

    @Test
    fun `parse suffix currency`() {
        assertEquals("CNY" to "88.00", DshPetHostBridge.parseBalance("88.00 CNY"))
    }

    @Test
    fun `parse balance rejects garbage`() {
        assertNull(DshPetHostBridge.parseBalance(""))
        assertNull(DshPetHostBridge.parseBalance("N/A"))
        assertNull(DshPetHostBridge.parseBalance("余额查询失败"))
    }

    @Test
    fun `points balance is recognized and never parsed as money`() {
        assertTrue(DshPetHostBridge.isPointsBalance("715 积分"))
        assertTrue(DshPetHostBridge.isPointsBalance("  1,204 积分  "))
        assertNull(DshPetHostBridge.parseBalance("715 积分"))
    }

    @Test
    fun `money balance is not mistaken for points`() {
        assertFalse(DshPetHostBridge.isPointsBalance("¥110.00"))
        assertFalse(DshPetHostBridge.isPointsBalance("$12.30"))
        assertFalse(DshPetHostBridge.isPointsBalance("88.00 CNY"))
        assertFalse(DshPetHostBridge.isPointsBalance("积分不足"))
    }

    @Test
    fun `build whisper messages has system and prompt`() {
        val msgs = DshPetHostBridge.buildPetMessages(true, "")
        assertEquals(2, msgs.length())
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        assertTrue(msgs.getJSONObject(1).getString("content").contains("碎碎念"))
    }

    @Test
    fun `build chat messages embeds user text`() {
        val msgs = DshPetHostBridge.buildPetMessages(false, "今天好吗")
        val user = msgs.getJSONObject(1).getString("content")
        assertTrue(user.contains("今天好吗"))
        assertFalse(user.contains("碎碎念"))
    }

    @Test
    fun `clean reply strips fence and quotes`() {
        assertEquals("你好呀", DshPetHostBridge.cleanPetReply("  ```你好呀```  "))
        assertEquals("今天不错", DshPetHostBridge.cleanPetReply("\"今天不错\""))
    }

    @Test
    fun `clean reply takes first meaningful line`() {
        assertEquals("第一句", DshPetHostBridge.cleanPetReply("```\n第一句\n第二句"))
    }

    @Test
    fun `clean reply rejects empty`() {
        assertNull(DshPetHostBridge.cleanPetReply(""))
        assertNull(DshPetHostBridge.cleanPetReply("```\n```"))
    }

    @Test
    fun `clean reply truncates long text`() {
        val long = "字".repeat(300)
        val out = DshPetHostBridge.cleanPetReply(long)
        assertTrue(out != null && out.length <= 160 && out.endsWith("…"))
    }

    /**
     * 「对话可用」不等于「余额可查」（2026-12-13 修复的核心口径）。
     *
     * 事故原型：旧实现 `onlineConfig` 见到 `useLocal=true` 就整体返回 null，
     * 理由是"本地档小窗口、没有余额端点"——**那个理由只对余额成立**，却被用到了对话上，
     * 于是开 Ollama 的用户问桌宠一句话，得到的是"没配在线模型"，被引去填一个不需要的 key。
     *
     * 判据拆成两条后必须互不牵连：
     *  - 本地端点：**能聊天**（不需要 key），不能查余额；
     *  - 在线端点 + 有 key：两者都能；
     *  - 在线端点 + 无 key：两者都不能（拿空 key 硬发只会 401）。
     */
    @Test
    fun `local model is chat-capable but has no balance`() {
        // 本地档：apiKey 恒空，仍算可聊
        assertTrue(AiConfigResolver.isChatUsable("http://127.0.0.1:11434/v1", ""))
        assertTrue(AiConfigResolver.isChatUsable(LocalOllamaManager.CHAT_BASE, ""))
        assertTrue(AiConfigResolver.isChatUsable("http://localhost:11434/v1", ""))
    }

    @Test
    fun `online model needs api key to be chat-capable`() {
        assertTrue(AiConfigResolver.isChatUsable("https://api.deepseek.com", "sk-xxx"))
        // 只有端点没 key：不可用（否则必然 401，再把"密钥无效"当结论暴露给用户）
        assertFalse(AiConfigResolver.isChatUsable("https://api.deepseek.com", ""))
        assertFalse(AiConfigResolver.isChatUsable("https://api.deepseek.com", "   "))
        assertFalse(AiConfigResolver.isChatUsable("https://my-gateway.example.com/v1", ""))
    }
}
