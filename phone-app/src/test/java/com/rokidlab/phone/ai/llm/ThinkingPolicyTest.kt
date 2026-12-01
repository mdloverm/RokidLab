package com.rokidlab.phone.ai.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考三档语义契约（2026-11-30）。
 *
 * 这组测试存在的理由：改造前 `ai_think_mode` 只有 UI 读写、没有下游消费点，
 * 「关闭」与「自动」在请求层完全等价 —— 而当时的单测全绿。这里把「三档必须
 * 真正改变决策」钉成可失败的断言，避免再次出现有开关没接线的假实现。
 */
class ThinkingPolicyTest {

    private val gateway = "https://copilot.tencent.com"
    private val direct = "https://api.deepseek.com"

    @Test
    fun `normalize 旧布尔迁移且非法值回落 auto`() {
        assertEquals(ThinkingPolicy.MODE_AUTO, ThinkingPolicy.normalize(null, false))
        assertEquals(ThinkingPolicy.MODE_DEEP, ThinkingPolicy.normalize(null, true))
        assertEquals(ThinkingPolicy.MODE_OFF, ThinkingPolicy.normalize("off", true))
        assertEquals(ThinkingPolicy.MODE_AUTO, ThinkingPolicy.normalize("nonsense", false))
    }

    @Test
    fun `关闭档强制关思考且禁掉自动开思考`() {
        val d = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_OFF,
            legacyEnabled = false,
            autoThinkEligible = true,
            prefersThinking = true,
            model = "deepseek-flash",
            baseUrl = direct,
        )
        assertFalse("用户选关闭时不能被 autoThink 重新打开", d.thinkingEnabled)
        assertNull(d.effort)
        assertEquals(ThinkingPolicy.MODE_OFF, d.mode)
    }

    @Test
    fun `深度思考档强制开并落到 high`() {
        val d = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_DEEP,
            legacyEnabled = false,
            autoThinkEligible = false,
            prefersThinking = false,
            model = "deepseek-flash",
            baseUrl = direct,
        )
        assertTrue(d.thinkingEnabled)
        assertEquals("high", d.effort)
    }

    @Test
    fun `自动档沿用旧布尔与轮型启发式`() {
        val legacy = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_AUTO, legacyEnabled = true,
            autoThinkEligible = false, prefersThinking = false,
            model = "deepseek-chat", baseUrl = direct,
        )
        assertTrue(legacy.thinkingEnabled)
        assertEquals("medium", legacy.effort)

        val task = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_AUTO, legacyEnabled = false,
            autoThinkEligible = true, prefersThinking = true,
            model = "deepseek-flash", baseUrl = direct,
        )
        assertTrue(task.thinkingEnabled)

        val chitChat = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_AUTO, legacyEnabled = false,
            autoThinkEligible = false, prefersThinking = true,
            model = "deepseek-flash", baseUrl = direct,
        )
        assertFalse(chitChat.thinkingEnabled)
        assertNull(chitChat.effort)
    }

    @Test
    fun `模型级能力不支持时档位回落为不发字段`() {
        // 通道网关：DSH 实测完全不接 reasoning_effort 的模型，deep 也只开思考不带档位
        val noEffort = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_DEEP, legacyEnabled = false,
            autoThinkEligible = false, prefersThinking = true,
            model = "glm-4.6", baseUrl = gateway,
        )
        assertTrue(noEffort.thinkingEnabled)
        assertNull(noEffort.effort)

        // NO_MINIMAL 只挡最小档，high 不受影响
        val noMinimal = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_DEEP, legacyEnabled = false,
            autoThinkEligible = false, prefersThinking = true,
            model = "gpt-5.6-sol", baseUrl = gateway,
        )
        assertEquals("high", noMinimal.effort)

        // 直连：纯推理模型不发档位（与 supportsThinkingDisabled 同判据）
        val reasoner = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_DEEP, legacyEnabled = false,
            autoThinkEligible = false, prefersThinking = true,
            model = "deepseek-reasoner", baseUrl = direct,
        )
        assertNull(reasoner.effort)
    }

    @Test
    fun `reasoning 回灌闸门默认关只对明确要求的模型开`() {
        assertTrue(ThinkingPolicy.shouldReplayReasoning("deepseek-v4.1-flash", gateway))
        assertTrue(ThinkingPolicy.shouldReplayReasoning("deepseek-reasoner", direct))
        assertFalse(ThinkingPolicy.shouldReplayReasoning("glm-5.3-flash", gateway))
        assertFalse(ThinkingPolicy.shouldReplayReasoning("deepseek-chat", direct))
        assertFalse(ThinkingPolicy.shouldReplayReasoning("qwen3:7b", "http://127.0.0.1:11434"))
    }
}
