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
    fun `自动档只依据轮型启发式（旧布尔仅参与迁移不恒开）`() {
        // 2026-12-02 修：旧布尔 true 不再让 auto 无条件开思考（否则与"自动＝按任务判断"不符）；
        // 它只剩 normalize() 的迁移职责（缺 mode 键时 true→deep）
        val legacy = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_AUTO, legacyEnabled = true,
            autoThinkEligible = false, prefersThinking = false,
            model = "deepseek-chat", baseUrl = direct,
        )
        assertFalse(legacy.thinkingEnabled)
        assertNull(legacy.effort)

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

    // ═══════════════ 2a：阶段自适应 + 天花板钳制（2026-12-01）═══════════════

    /** ceiling 归一化：四档白名单原样；null/非法 → high（不钳） */
    @Test
    fun `normalizeCeiling 非法值回落 high`() {
        assertEquals("low", ThinkingPolicy.normalizeCeiling("low"))
        assertEquals("high", ThinkingPolicy.normalizeCeiling(null))
        assertEquals("high", ThinkingPolicy.normalizeCeiling("ultra"))
        assertEquals("high", ThinkingPolicy.normalizeCeiling(""))
    }

    /** 钳制只压高出天花板的档位；低于/等于天花板原样放行；null desired 原样返回 */
    @Test
    fun `clampEffort 只压超上限的档位`() {
        assertEquals("medium", ThinkingPolicy.clampEffort("medium", "medium"))
        assertEquals("low", ThinkingPolicy.clampEffort("medium", "low"))
        assertEquals("minimal", ThinkingPolicy.clampEffort("high", "minimal"))
        // ceiling=high（默认）= 不钳
        assertEquals("high", ThinkingPolicy.clampEffort("high", "high"))
        assertEquals("high", ThinkingPolicy.clampEffort("high", null))
        // null desired（off 档/不发档位）原样返回
        assertNull(ThinkingPolicy.clampEffort(null, "low"))
        // 未知档位（端点私有取值）不参与钳制，原样放行
        assertEquals("turbo", ThinkingPolicy.clampEffort("turbo", "low"))
    }

    /** ★ 三档语义升级的核心契约：off 短路 / auto 阶段自适应 / deep 硬地板 */
    @Test
    fun `phaseEffort 三档语义`() {
        val allPhases = listOf(
            ThinkingPolicy.Phase.PROBE,
            ThinkingPolicy.Phase.EXECUTE,
            ThinkingPolicy.Phase.SUMMARY,
            ThinkingPolicy.Phase.CONTINUE,
        )
        // off 短路：恒 null —— 任何阶段都不发档位，后续升档机制结构上碰不到 off
        allPhases.forEach { phase ->
            assertNull(
                "off 档在 $phase 必须短路",
                ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_OFF, phase),
            )
        }
        // auto 阶段自适应：探测/执行/续做 medium；收尾总结降 low
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.PROBE),
        )
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.EXECUTE),
        )
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.CONTINUE),
        )
        assertEquals(
            "low",
            ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.SUMMARY),
        )
        // deep 硬地板：任何阶段恒 high，绝不降档
        allPhases.forEach { phase ->
            assertEquals(
                "deep 档在 $phase 必须恒 high（硬地板）",
                "high",
                ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_DEEP, phase),
            )
        }
    }

    /** 阶段自适应输出也经天花板钳制：收尾 low 在 minimal 天花板下降为 minimal */
    @Test
    fun `phaseEffort 受天花板钳制`() {
        assertEquals(
            "minimal",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.SUMMARY, "minimal",
            ),
        )
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.EXECUTE, "medium",
            ),
        )
        // deep 的 high 也被用户钳制压住（用户显式约束 > 档位语义）
        assertEquals(
            "low",
            ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_DEEP, ThinkingPolicy.Phase.EXECUTE, "low"),
        )
        // ceiling=high 不改变任何输出
        assertEquals(
            "high",
            ThinkingPolicy.phaseEffort(ThinkingPolicy.MODE_DEEP, ThinkingPolicy.Phase.SUMMARY, "high"),
        )
    }

    /** decide 出口同样受钳：deep 档请求 high、天花板 low 时落 low */
    @Test
    fun `decide 受天花板钳制`() {
        val d = ThinkingPolicy.decide(
            mode = ThinkingPolicy.MODE_DEEP, legacyEnabled = false,
            autoThinkEligible = false, prefersThinking = true,
            model = "deepseek-flash", baseUrl = direct, ceiling = "low",
        )
        assertTrue(d.thinkingEnabled)
        assertEquals("low", d.effort)
    }

    // ═══════════════ 2b：complexityHint 升档（同源消费 ComplexityHint）═══════════════

    /** ★ 2b 核心契约：复杂任务的执行/续做轮升 high；探测/收尾轮不升；off 不受影响 */
    @Test
    fun `复杂任务升档只发生在执行与续做轮`() {
        val c = ComplexityHint.Hint.COMPLEX
        // auto + 执行/续做轮 + 复杂任务 → high
        assertEquals(
            "high",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.EXECUTE, null, c,
            ),
        )
        assertEquals(
            "high",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.CONTINUE, null, c,
            ),
        )
        // 探测/收尾轮不升：点名与总结不吃深思考的收益
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.PROBE, null, c,
            ),
        )
        assertEquals(
            "low",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.SUMMARY, null, c,
            ),
        )
        // NORMAL/LIGHT 任务保持 medium（默认行为不变）
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.EXECUTE, null,
                ComplexityHint.Hint.NORMAL,
            ),
        )
        // deep 硬地板不受复杂度影响（本就恒 high）；off 短路不受影响
        assertEquals(
            "high",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_DEEP, ThinkingPolicy.Phase.EXECUTE, null, c,
            ),
        )
        assertNull(
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_OFF, ThinkingPolicy.Phase.EXECUTE, null, c,
            ),
        )
    }

    /** 复杂度升档仍受天花板钳制：complex 想升 high、天花板 medium 时落 medium */
    @Test
    fun `复杂任务升档受天花板钳制`() {
        assertEquals(
            "medium",
            ThinkingPolicy.phaseEffort(
                ThinkingPolicy.MODE_AUTO, ThinkingPolicy.Phase.EXECUTE, "medium",
                ComplexityHint.Hint.COMPLEX,
            ),
        )
    }
}
