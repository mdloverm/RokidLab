package com.rokidlab.phone.store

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
}
