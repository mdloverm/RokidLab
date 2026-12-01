package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话自制主题工具（[CustomThemeToolProvider]）的登记与参数归一化回归。
 *
 * 风险不在「色板会不会生成」（[com.rokidlab.phone.ai.dsh.CustomThemeBuilderTest] 已钉死），
 * 而在「图片路径/颜色串解析被悄悄放宽」与「schema 里丢了图片路径提示词」——
 * 后者会让 AI 拿到图却去编造外部 URL（hud_image 2026-10-21 同款事故）。
 */
class CustomThemeToolTest {

    @Test
    fun `toolNames 与 tools 声明双向一致`() {
        val declared = CustomThemeToolProvider.tools().map { it.name }.toSet()
        assertEquals(declared, CustomThemeToolProvider.toolNames)
        assertTrue(CustomThemeToolProvider.TOOL_MAKE_THEME in declared)
    }

    @Test
    fun `登记声明含本地副作用与过程文案`() {
        val e = CustomThemeToolProvider.tools().first { it.name == CustomThemeToolProvider.TOOL_MAKE_THEME }
        assertEquals(ToolRegistry.DOMAIN_DISPLAY, e.group)
        assertEquals(ToolRisk.LOCAL_SIDE_EFFECT, e.risk)
        assertTrue(e.sideEffect)
        assertTrue(e.statusText!!.contains("主题"))
    }

    @Test
    fun `schema 描述必须带 file 路径提示与眼镜未接通约束`() {
        val e = CustomThemeToolProvider.tools().first { it.name == CustomThemeToolProvider.TOOL_MAKE_THEME }
        val f = e.schema.getJSONObject("function")
        assertEquals(CustomThemeToolProvider.TOOL_MAKE_THEME, f.getString("name"))
        val desc = f.getString("description")
        assertTrue("缺少 file:// 路径提示，AI 会编造外部 URL", desc.contains("file://"))
        assertTrue("缺少眼镜未接通约束，AI 会谎称眼镜变色", desc.contains("尚未接通"))
        val props = f.getJSONObject("parameters").getJSONObject("properties")
        assertTrue(props.has("image"))
        assertTrue(props.has("colors"))
        assertTrue(props.has("name"))
        assertTrue("缺少 wallpaper 参数，AI 不知道「图片当壁纸」怎么传", props.has("wallpaper"))
        assertTrue("描述缺少壁纸语义，AI 会把「图片当壁纸」误解成只取色", desc.contains("壁纸"))
    }

    @Test
    fun `壁纸资产按主题id独立成组且隐藏`() {
        val w = CustomThemeToolProvider.wallpaperMetaFor("custom-ab12", "夜色")
        assertEquals("dsh-wall-custom-ab12", w.id)
        assertEquals("custom-ab12", w.source) // removeBundle 按 source 整组删：不能共用 "custom:image"
        assertTrue(w.hidden) // 主题附带资产不进壁纸列表
        assertEquals("", w.imagePath) // 落盘时由 saveImported 覆盖
    }

    @Test
    fun `图片种子优先于手输颜色`() {
        val seeds = CustomThemeToolProvider.normalizeSeeds(
            imageAccents = listOf("#FF0000", "#00FF00"), colorsArg = "#0000FF",
        )
        assertEquals(listOf("#FF0000", "#00FF00"), seeds.accents)
    }

    @Test
    fun `颜色串支持空格逗号与中文顿号分隔`() {
        val seeds = CustomThemeToolProvider.normalizeSeeds(
            imageAccents = emptyList(), colorsArg = " #7C3AED, #00D2D3，#FF5722 ",
        )
        assertEquals(listOf("#7C3AED", "#00D2D3", "#FF5722"), seeds.accents)
    }

    @Test
    fun `空输入不产生种子`() {
        assertTrue(CustomThemeToolProvider.normalizeSeeds(emptyList(), "  , , ").accents.isEmpty())
    }
}
