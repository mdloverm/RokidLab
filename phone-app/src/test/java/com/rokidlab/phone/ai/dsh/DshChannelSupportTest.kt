package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lab 七通道分类（2026-12-18 插件中心分类改版）的纯逻辑单测。
 *
 * 覆盖三件事：
 * 1. 通道 → 图标/名映射齐全且互不相同（UI 一眼能区分）；
 * 2. 通道 chips 的**固定语义顺序**（不随条数搬家）；
 * 3. [DshPluginCenterSupport.ChannelChip.exact] 的口径：只有全部条目由**清单核验**
 *    才是定论，含索引线索猜测就只是下限。
 */
class DshChannelSupportTest {

    // ══════════ 通道映射 ══════════

    @Test
    fun `seven channels all have icons and labels`() {
        DshChannelSupport.ORDER.forEach { target ->
            assertTrue("[$target] 应有专属图标", DshChannelSupport.icon(target) != null)
            assertTrue("[$target] 应有本地化名", DshChannelSupport.labelRes(target) != null)
            assertTrue("[$target] 应被识别为通道", DshChannelSupport.isChannel(target))
        }
    }

    @Test
    fun `order covers exactly the seven installable channels`() {
        assertEquals(7, DshChannelSupport.ORDER.size)
        assertEquals(
            setOf(
                PluginClassifier.Target.WALLPAPER,
                PluginClassifier.Target.THEME,
                PluginClassifier.Target.PET_SKIN,
                PluginClassifier.Target.SIDEBAR,
                PluginClassifier.Target.SKILL,
                PluginClassifier.Target.MCP,
                PluginClassifier.Target.HOST,
            ),
            DshChannelSupport.ORDER.toSet(),
        )
    }

    @Test
    fun `non channel targets have no icon or label`() {
        listOf(
            PluginClassifier.Target.UNKNOWN,
            PluginClassifier.Target.DESKTOP_ONLY,
            PluginClassifier.Target.GUARD_MAPPING,
        ).forEach { t ->
            assertNull("[$t] 不是通道，不应有图标", DshChannelSupport.icon(t))
            assertNull("[$t] 不是通道，不应有名字", DshChannelSupport.labelRes(t))
            assertFalse(DshChannelSupport.isChannel(t))
        }
        assertNull(DshChannelSupport.icon(null))
        assertNull(DshChannelSupport.labelRes(null))
    }

    @Test
    fun `all seven channel icons are distinct`() {
        val icons = DshChannelSupport.ORDER.mapNotNull { DshChannelSupport.icon(it) }
        assertEquals(7, icons.size)
        assertEquals(7, icons.toSet().size)
    }

    // ══════════ 通道 chips 聚合 ══════════

    private fun assignment(
        target: PluginClassifier.Target,
        basis: DshPluginCenterSupport.Basis = DshPluginCenterSupport.Basis.MANIFEST,
    ) = DshPluginCenterSupport.ChannelAssignment(target, basis)

    @Test
    fun `channel chips count per channel and keep fixed semantic order`() {
        val chips = DshPluginCenterSupport.channelChips(
            listOf(
                assignment(PluginClassifier.Target.SKILL),
                assignment(PluginClassifier.Target.WALLPAPER),
                assignment(PluginClassifier.Target.SKILL),
                assignment(PluginClassifier.Target.SIDEBAR),
            ),
        )
        // 顺序必须是语义序（壁纸→主题→桌宠→侧栏→技能→MCP→宿主），不是条数序
        assertEquals(
            listOf(
                PluginClassifier.Target.WALLPAPER,
                PluginClassifier.Target.SIDEBAR,
                PluginClassifier.Target.SKILL,
            ),
            chips.map { it.target },
        )
        assertEquals(1, chips[0].count)
        assertEquals(1, chips[1].count)
        assertEquals(2, chips[2].count)
    }

    @Test
    fun `channel chips keep order even when counts are reversed`() {
        // 技能 5 条、壁纸 1 条：若按条数排，壁纸会被挤到后面——顺序必须是稳定的语义序
        val chips = DshPluginCenterSupport.channelChips(
            List(5) { assignment(PluginClassifier.Target.SKILL) } +
                listOf(assignment(PluginClassifier.Target.WALLPAPER)),
        )
        assertEquals(
            listOf(PluginClassifier.Target.WALLPAPER, PluginClassifier.Target.SKILL),
            chips.map { it.target },
        )
        assertEquals(1, chips[0].count)
        assertEquals(5, chips[1].count)
    }

    @Test
    fun `exact only when every entry was verified by manifest`() {
        val allManifest = DshPluginCenterSupport.channelChips(
            listOf(
                assignment(PluginClassifier.Target.SIDEBAR),
                assignment(PluginClassifier.Target.SIDEBAR),
            ),
        )
        assertTrue("全部清单核验 ⇒ 计数定论", allManifest.single().exact)

        val withIndexHint = DshPluginCenterSupport.channelChips(
            listOf(
                assignment(PluginClassifier.Target.SIDEBAR),
                assignment(PluginClassifier.Target.SIDEBAR, DshPluginCenterSupport.Basis.INDEX),
            ),
        )
        assertFalse("含索引线索猜测 ⇒ 只是下限", withIndexHint.single().exact)
    }

    @Test
    fun `channel assignments keep only installable channel targets`() {
        val supports = listOf(
            support(target = PluginClassifier.Target.SIDEBAR, supported = true),
            support(target = PluginClassifier.Target.UNKNOWN, supported = false),
            support(target = PluginClassifier.Target.DESKTOP_ONLY, supported = false),
            support(target = PluginClassifier.Target.HOST, supported = true),
        )
        val assignments = DshPluginCenterSupport.channelAssignments(supports)
        assertEquals(2, assignments.size)
        assertEquals(PluginClassifier.Target.SIDEBAR, assignments[0].target)
        assertEquals(PluginClassifier.Target.HOST, assignments[1].target)
    }

    @Test
    fun `channel chips empty when nothing is installable`() {
        assertTrue(DshPluginCenterSupport.channelChips(emptyList()).isEmpty())
    }

    private fun support(
        target: PluginClassifier.Target,
        supported: Boolean,
    ): DshPluginCenterSupport.Support {
        val route = PluginClassifier.Route(
            target = target,
            confidence = PluginClassifier.Confidence.MEDIUM,
            reason = "test",
        )
        return DshPluginCenterSupport.Support(
            supported = supported,
            route = route,
            basis = DshPluginCenterSupport.Basis.INDEX,
        )
    }
}
