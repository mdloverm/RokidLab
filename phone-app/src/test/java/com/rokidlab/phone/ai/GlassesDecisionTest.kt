package com.rokidlab.phone.ai

import com.rokidlab.phone.glasses.LinkProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 眼镜四类决策（2026-12-17 统一范式）的纯逻辑钉子。
 *
 * 钉两件最容易在落地时写错的东西：
 * 1. **文案口径**：滑动=选择、单击=打钩、点头=确认、摇头=放弃、说话=自述；
 *    历史"双击"/"点头=A/摇头=B"在统一范式里绝不出现（出镜即误导用户）。
 * 2. **状态→lines**：高亮/勾选/切类要正确反映到 `状态|标题` 行，供眼镜过程卡渲染。
 */
class GlassesDecisionTest {

    private fun decision(
        mode: String,
        options: List<String>,
        sizes: List<Int> = emptyList(),
        labels: List<String> = emptyList(),
    ) = AskUserChannel.GlassesDecision(
        id = "au-test", mode = mode, question = "选一个", options = options,
        categorySizes = sizes, categoryLabels = labels,
    )

    // ── 文案口径（统一，不随模式变）──

    @Test
    fun `单选一 hint 含滑动选点头确认摇头放弃说话自述且无双击`() {
        val (_, hint) = AskUserChannel.decisionLinesAndHint(
            decision(LinkProtocol.CONFIRM_MODE_CHOICE_LIST, listOf("甲", "乙", "丙")),
        )
        assertTrue(hint.contains("[↑↓]选"))
        assertTrue(hint.contains("[点头]确认"))
        assertTrue(hint.contains("[摇头]放弃"))
        assertTrue(hint.contains("[说话]自述"))
        assertFalse("统一口径不得出现双击", hint.contains("双击"))
        assertFalse("统一口径不得出现点头=A", hint.contains("点头=A"))
    }

    @Test
    fun `多选 hint 含单击打钩`() {
        val (_, hint) = AskUserChannel.decisionLinesAndHint(
            decision(LinkProtocol.CONFIRM_MODE_MULTI, listOf("甲", "乙")),
        )
        assertTrue(hint.contains("[单击]钩"))
    }

    @Test
    fun `分类 hint 含左右滑换类`() {
        val (_, hint) = AskUserChannel.decisionLinesAndHint(
            decision(LinkProtocol.CONFIRM_MODE_CATEGORY, listOf("面", "肉", "房", "车"), listOf(2, 2), listOf("餐饮", "住宿")),
        )
        assertTrue(hint.contains("[←→]换类"))
    }

    // ── 状态 → lines ──

    @Test
    fun `单选一高亮项为 now 其余 todo`() {
        val d = decision(LinkProtocol.CONFIRM_MODE_CHOICE_LIST, listOf("甲", "乙", "丙"))
        d.highlight = 1
        val (lines, _) = AskUserChannel.decisionLinesAndHint(d)
        val rows = lines.split("\n")
        assertEquals("todo|甲", rows[0])
        assertEquals("now|乙", rows[1])
        assertEquals("todo|丙", rows[2])
    }

    @Test
    fun `多选打钩项为 sel`() {
        val d = decision(LinkProtocol.CONFIRM_MODE_MULTI, listOf("甲", "乙", "丙"))
        d.checked.add(0); d.checked.add(2)
        d.highlight = 1   // 高亮落在未勾选项，才显示 now
        val (lines, _) = AskUserChannel.decisionLinesAndHint(d)
        val rows = lines.split("\n")
        assertEquals("sel|甲", rows[0])
        assertEquals("now|乙", rows[1])
        assertEquals("sel|丙", rows[2])
    }

    @Test
    fun `分类当前类内高亮与类边界正确`() {
        val d = decision(LinkProtocol.CONFIRM_MODE_CATEGORY, listOf("面", "肉", "房", "车"), listOf(2, 2), listOf("餐饮", "住宿"))
        d.category = 1
        d.highlight = d.currentCategoryRange().first  // 切到住宿类首项 = 铺平 index 2
        assertTrue("当前类区间应为 index 2..3", d.currentCategoryRange() == 2..3)
        val (lines, _) = AskUserChannel.decisionLinesAndHint(d)
        val rows = lines.split("\n")
        assertEquals("todo|▸ 餐饮", rows[0])
        assertEquals("todo|▸ 住宿 ·当前类", rows[3])
        assertEquals("now|房", rows[4])
    }

    // ── AskUser.parse 分类 ──

    @Test
    fun `分类题解析出各类选项`() {
        val q = AskUser.parse(
            """{"question":"餐饮住宿各挑一个","categories":[
               {"label":"餐饮","options":[{"label":"面"},{"label":"肉"}]},
               {"label":"住宿","options":[{"label":"房"},{"label":"车"}]}]}""",
        )
        assertTrue(q != null)
        assertEquals(2, q!!.categories.size)
        assertEquals("餐饮", q.categories[0].label)
        assertEquals(listOf("面", "肉"), q.categories[0].options.map { it.label })
    }
}
