package com.rokidlab.phone.ai.llm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 复杂度评估契约（2b，2026-12-01）：effort 升档与预算放宽的**同源信号**。
 *
 * 契约核心：评估只在这里发生一次（唯一纯函数），判不准一律 NORMAL
 * （默认行为不变）；LIGHT 必须是显式极短信号而不是兜底 —— 升档可以错
 * （天花板钳着），降档错了直接伤能力。
 */
class ComplexityHintTest {

    @Test
    fun `多动作并列判复杂`() {
        assertEquals(
            ComplexityHint.Hint.COMPLEX,
            ComplexityHint.evaluate("帮我写一个贪吃蛇游戏，然后生成网页版本并部署到本地服务器"),
        )
        assertEquals(
            ComplexityHint.Hint.COMPLEX,
            ComplexityHint.evaluate("把项目里的旧接口删掉，再添加新的分页实现"),
        )
    }

    @Test
    fun `流程衔接词判复杂`() {
        assertEquals(
            ComplexityHint.Hint.COMPLEX,
            ComplexityHint.evaluate("先查一下天气，然后提醒我出门，最后发短信给妈妈"),
        )
        // 单个衔接词 + 零动作动词：不足以判复杂（保守面）
        assertEquals(ComplexityHint.Hint.NORMAL, ComplexityHint.evaluate("吃个饭然后再睡个觉"))
    }

    @Test
    fun `列表条目判复杂`() {
        val listed = "任务清单：\n- 下载文件\n- 解压到目标目录\n- 运行验证"
        assertEquals(ComplexityHint.Hint.COMPLEX, ComplexityHint.evaluate(listed))
    }

    @Test
    fun `长文本与计划步骤判复杂`() {
        assertEquals(
            ComplexityHint.Hint.COMPLEX,
            ComplexityHint.evaluate(
                "我想让你帮我处理一下上个月的那个项目，具体来说就是把里面的代码全部整理一遍，" +
                    "把过时的依赖升级到最新版本，顺便把文档也更新一下，最好能补充一些使用示例进去，" +
                    "再把整个目录结构重新组织一遍。",
            ),
        )
        // planSteps ≥ 3（2c 接入的输入）直接判复杂
        assertEquals(
            ComplexityHint.Hint.COMPLEX,
            ComplexityHint.evaluate("接着做", planSteps = 4),
        )
    }

    @Test
    fun `极短纯问句判轻任务`() {
        assertEquals(ComplexityHint.Hint.LIGHT, ComplexityHint.evaluate("几点了？"))
        assertEquals(ComplexityHint.Hint.LIGHT, ComplexityHint.evaluate("你好"))
        // 极短但含动作动词：不降档（LIGHT 必须显式，防降档伤能力）
        assertEquals(ComplexityHint.Hint.NORMAL, ComplexityHint.evaluate("写首诗"))
    }

    @Test
    fun `普通单动作任务保持 normal`() {
        assertEquals(ComplexityHint.Hint.NORMAL, ComplexityHint.evaluate("查一下北京今天的天气"))
        assertEquals(ComplexityHint.Hint.NORMAL, ComplexityHint.evaluate("帮我看看这个报错是什么意思"))
        // 判不准（空串）也 NORMAL，绝不 LIGHT
        assertEquals(ComplexityHint.Hint.NORMAL, ComplexityHint.evaluate(""))
    }

    /** 预算放宽只对 COMPLEX 生效且 ×1.5 有界；NORMAL/LIGHT 原样 */
    @Test
    fun `分账上限同源放宽`() {
        assertEquals(12, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.NORMAL))
        assertEquals(10, ComplexityHint.readonlyRoundCap(10, ComplexityHint.Hint.LIGHT))
        assertEquals(18, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.COMPLEX))
        assertEquals(15, ComplexityHint.readonlyRoundCap(10, ComplexityHint.Hint.COMPLEX))
    }

    // ═══════════════ 2c：计划驱动预算（2026-12-01）═══════════════

    /** 计划驱动额度 = 剩余步骤 × 3，封顶 24；无计划/空 plan = 0 */
    @Test
    fun `计划驱动额度按步骤线性封顶24`() {
        assertEquals(0, ComplexityHint.planDrivenCap(0))
        assertEquals(0, ComplexityHint.planDrivenCap(-1))
        assertEquals(3, ComplexityHint.planDrivenCap(1))
        assertEquals(9, ComplexityHint.planDrivenCap(3))
        assertEquals(24, ComplexityHint.planDrivenCap(8))
        // 8 步以上不再线性放大（封顶后靠自动续做分段推进）
        assertEquals(24, ComplexityHint.planDrivenCap(12))
        assertEquals(24, ComplexityHint.planDrivenCap(30))
    }

    /** 合成 cap = max(复杂度 cap, 计划驱动 cap)：计划小于复杂度放宽时回落复杂度值 */
    @Test
    fun `合成cap取两者较大值`() {
        // 无计划：回落 2b 复杂度 cap（默认参兼容）
        assertEquals(12, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.NORMAL, 0))
        assertEquals(18, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.COMPLEX, 0))
        // 小计划（2 步 = 6 轮）< 复杂度 cap：仍取复杂度值
        assertEquals(12, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.NORMAL, 2))
        // 大计划（5 步 = 15 轮）> NORMAL cap：计划驱动生效
        assertEquals(15, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.NORMAL, 5))
        assertEquals(15, ComplexityHint.readonlyRoundCap(10, ComplexityHint.Hint.NORMAL, 5))
        // 大计划但复杂度放宽更大：取复杂度值（COMPLEX 18 > 5 步 15）
        assertEquals(18, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.COMPLEX, 5))
        // 封顶对合成同样有效：12 步计划 → 24
        assertEquals(24, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.NORMAL, 12))
    }

    /** 默认参（2b 调用形态不受 2c 签名扩展影响） */
    @Test
    fun `默认参兼容2b调用形态`() {
        assertEquals(18, ComplexityHint.actionRoundCap(12, ComplexityHint.Hint.COMPLEX))
        assertEquals(15, ComplexityHint.readonlyRoundCap(10, ComplexityHint.Hint.COMPLEX))
    }
}
