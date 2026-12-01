package com.rokidlab.phone.ai.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DSH 式通道思考控制矩阵（2026-11-30）契约测试。
 *
 * 判据全部来自 DSH `workbuddy-bridge.mjs` REASONING_EFFORTS_BY_MODEL 实测表
 * （2026-10-12 批次，copilot 网关真打），不是家族名猜测。
 */
class ReasoningEffortMatrixTest {

    // ── 通道网关判定 ─────────────────────────────────────────────

    @Test
    fun `WorkBuddy 与 Trae 端点都算通道网关`() {
        assertTrue(ReasoningEffortMatrix.isChannelGateway("https://copilot.tencent.com"))
        assertTrue(ReasoningEffortMatrix.isChannelGateway("https://workbuddy.cn"))
        assertTrue(ReasoningEffortMatrix.isChannelGateway("https://trae-api-cn.mchost.guru/api/agent/v3"))
    }

    @Test
    fun `直连端点不算通道网关`() {
        assertTrue(!ReasoningEffortMatrix.isChannelGateway("https://api.deepseek.com"))
        assertTrue(!ReasoningEffortMatrix.isChannelGateway("http://127.0.0.1:11434"))
        assertTrue(!ReasoningEffortMatrix.isChannelGateway("https://api.openai.com/v1"))
    }

    // ── 关思考 minimal 下发 ───────────────────────────────────────

    @Test
    fun `DSH 实测全档收 minimal 的通道模型照发`() {
        // glm-5.3-flash：DSH 实测六档全收（workbuddy-bridge.mjs L872）
        assertEquals(
            "minimal",
            ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", "glm-5.3-flash"),
        )
        assertEquals(
            "minimal",
            ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", "deepseek-v4.1-flash"),
        )
    }

    @Test
    fun `Trae 通道默认尝试 minimal（零配置 + 退避兜底）`() {
        assertEquals(
            "minimal",
            ReasoningEffortMatrix.minimalEffortFor("https://trae-api-cn.mchost.guru/api/agent/v3", "glm-5.2"),
        )
    }

    @Test
    fun `DSH 实测不收 minimal 的模型不发`() {
        // gpt-5.6 系与 gpt-5.3-codex/5.4/5.5：实测档位表里没有 minimal（L845-853）
        for (m in listOf(
            "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
            "gpt-5.3-codex", "gpt-5.4", "gpt-5.5", "primary-model",
        )) {
            assertNull("NO_MINIMAL 应挡住 $m", ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", m))
        }
    }

    @Test
    fun `DSH 实测完全不接 reasoning_effort 的模型不发`() {
        for (m in listOf(
            "claude-haiku-4.5", "claude-opus-4.8",
            "glm-4.6", "glm-4.6v", "glm-4.7", "glm-5.0",
            "hy4-preview-x", "kimi-k2-thinking", "minimax-m2.5",
        )) {
            assertNull("NO_EFFORT_AT_ALL 应挡住 $m", ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", m))
        }
    }

    @Test
    fun `带版本后缀的变体同样命中负名单`() {
        assertNull(
            ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", "gpt-5.6-sol-20261012"),
        )
        assertNull(
            ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", "GLM-4.6-0814"),
        )
    }

    @Test
    fun `直连端点一律不发（矩阵不跨网关移植）`() {
        assertNull(
            ReasoningEffortMatrix.minimalEffortFor("https://api.deepseek.com", "glm-5.3-flash"),
        )
    }

    @Test
    fun `大小写与空白容忍`() {
        assertEquals(
            "minimal",
            ReasoningEffortMatrix.minimalEffortFor("https://copilot.tencent.com", " GLM-5.3-Flash "),
        )
    }

    // ── 字段本身是否支持（medium/high 档用） ──────────────────────

    @Test
    fun `完全不接字段的模型连 high 也不发`() {
        assertFalse(ReasoningEffortMatrix.supportsEffort("https://copilot.tencent.com", "glm-4.6"))
        assertFalse(ReasoningEffortMatrix.supportsEffort("https://copilot.tencent.com", "kimi-k2-thinking"))
    }

    @Test
    fun `只不收 minimal 的模型仍支持 high`() {
        assertTrue(ReasoningEffortMatrix.supportsEffort("https://copilot.tencent.com", "gpt-5.6-sol"))
        assertTrue(ReasoningEffortMatrix.supportsEffort("https://copilot.tencent.com", "glm-5.3-flash"))
    }

    @Test
    fun `矩阵不跨网关移植`() {
        assertTrue(ReasoningEffortMatrix.supportsEffort("https://api.deepseek.com", "glm-4.6"))
        assertTrue(ReasoningEffortMatrix.supportsEffort("http://127.0.0.1:11434", "qwen3:7b"))
    }
}
