package com.rokidlab.phone.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 眼镜 ASR 计划语音指令归一化（2026-12-17 真机修）。
 *
 * 真机原话「嗯，开启计划模式。」旧实现只 trim 尾部标点 ⇒ 整句等值匹配失败，
 * 指令被当作普通聊天发给模型。这里钉住"去噪声但绝不改语义"的边界。
 */
class GlassesVoiceCommandTest {

    @Test
    fun `语气词与标点剥离后命中开启`() {
        assertEquals("开启计划模式", normalizeGlassesVoiceCommand("嗯，开启计划模式。"))
        assertEquals("开启计划模式", normalizeGlassesVoiceCommand("嗯，开启计划模式"))
        assertEquals("开启计划模式", normalizeGlassesVoiceCommand("好的！开启计划模式？"))
        assertEquals("进入计划模式", normalizeGlassesVoiceCommand("好的！进入计划模式？"))
        assertEquals("开启计划模式", normalizeGlassesVoiceCommand("请帮我开启计划模式。"))
        assertEquals("进入计划模式", normalizeGlassesVoiceCommand("那个，进入计划模式。"))
    }

    @Test
    fun `其余四条指令同样归一化`() {
        assertEquals("退出计划模式", normalizeGlassesVoiceCommand("嗯，退出计划模式！"))
        assertEquals("批准执行", normalizeGlassesVoiceCommand("好，批准执行。"))
        assertEquals("执行计划", normalizeGlassesVoiceCommand("请执行计划"))
        assertEquals("放弃计划", normalizeGlassesVoiceCommand("呃，放弃计划。"))
        assertEquals("放弃执行", normalizeGlassesVoiceCommand("好的，放弃执行。"))
    }

    @Test
    fun `否定句与普通问句绝不误命中`() {
        // 剥离表不含否定词 ⇒ 归一化后仍不等于任何指令，会照常进对话链路
        assertEquals("不要开启计划模式", normalizeGlassesVoiceCommand("嗯，不要开启计划模式。"))
        assertEquals("我怎么开启计划模式", normalizeGlassesVoiceCommand("我怎么开启计划模式？"))
        assertEquals("退出计划模式吗", normalizeGlassesVoiceCommand("退出计划模式吗？"))
    }

    @Test
    fun `空文本与纯噪声保持为空`() {
        assertEquals("", normalizeGlassesVoiceCommand(""))
        assertEquals("", normalizeGlassesVoiceCommand("嗯，。"))
        assertEquals("", normalizeGlassesVoiceCommand("　，"))
    }
}
