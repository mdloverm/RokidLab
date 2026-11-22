package com.rokidlab.phone.ai.verify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test

/**
 * glass_hud 效果核验纯 JVM 单测：主题声明三态 + 10-26「说常驻却没保存」事故 golden case。
 *
 * 断言全部指向生产代码（GlassHudEffectChecker / verifyThemeClaim / EffectVerifiers），
 * 不在测试里复制实现；HudThemeStore 真实读盘是 Android 依赖，经 themeStateProbe
 * 接缝注入假状态（生产探针在字段初始化时捕获、@After 恢复——object 跨用例串状态教训）。
 */
class GlassHudEffectCheckerTest {

    /** 探测接缝只吃 Context 不触碰它，ContextWrapper(null) 零依赖传递 */
    private val ctx: android.content.Context = android.content.ContextWrapper(null)

    /** 生产探针在字段初始化时捕获（早于任何测试改写），@After 恢复它 */
    private val realProbe = GlassHudEffectChecker.themeStateProbe

    private fun probe(themeId: String?, activeId: String?) =
        { _: android.content.Context, _: String -> HudThemeState(themeId, activeId) }

    @After
    fun resetProbe() {
        GlassHudEffectChecker.themeStateProbe = realProbe
    }

    private fun check(args: String, toolResult: String): String =
        EffectVerifiers.decorate(ctx, "glass_hud", JSONObject(args), toolResult)

    // ─────────────── verifyThemeClaim：三态纯函数 ───────────────

    @Test
    fun `主题声明-库中无此主题判Failed`() {
        val v = verifyThemeClaim("晨间", HudThemeState(null, null), requireResident = false)
        assertTrue(v is EffectVerification.Failed && v.reason.contains("主题库中找不到"))
    }

    @Test
    fun `主题声明-要求常驻但activeId不指向判Failed`() {
        val v = verifyThemeClaim("晨间", HudThemeState("t1", "t2"), requireResident = true)
        assertTrue(v is EffectVerification.Failed && v.reason.contains("常驻状态未指向"))
    }

    @Test
    fun `主题声明-入库且常驻指向判Verified`() {
        val v = verifyThemeClaim("晨间", HudThemeState("t1", "t1"), requireResident = true)
        assertTrue(v is EffectVerification.Verified && v.note.contains("常驻"))
    }

    @Test
    fun `主题声明-只入库不要求常驻时activeId无关判Verified`() {
        val v = verifyThemeClaim("晨间", HudThemeState("t1", null), requireResident = false)
        assertTrue(v is EffectVerification.Verified && !v.note.contains("常驻状态"))
    }

    // ─────────────── save 分派 ───────────────

    @Test
    fun `save成功声明加主题在库时Verified且不附加文本`() {
        GlassHudEffectChecker.themeStateProbe = probe("t1", null)
        val raw = "主题「晨间」已保存（1 个主题）。用户可在 设置→HUD 主题管理 查看/应用/分享。"
        assertEquals(raw, check("""{"action":"save","name":"晨间"}""", raw))
    }

    @Test
    fun `save成功声明加库中找不到时纠正模型（golden case：说保存了但磁盘没有）`() {
        GlassHudEffectChecker.themeStateProbe = probe(null, null)
        val out = check(
            """{"action":"save","name":"晨间"}""",
            "主题「晨间」已保存（3 个主题）。用户可在 设置→HUD 主题管理 查看/应用/分享。",
        )
        assertTrue("必须标核验失败", out.contains(EffectVerifiers.PREFIX))
        assertTrue(out.contains("主题库中找不到"))
        assertTrue("必须要求如实告知", out.contains("如实告知用户"))
    }

    @Test
    fun `save失败文本不重复核验（保存失败已诚实）`() {
        val raw = "保存失败：场景 DSL 不能为空"
        assertEquals(raw, check("""{"action":"save","name":"晨间"}""", raw))
    }

    @Test
    fun `save缺name文本不重复核验`() {
        val raw = "缺 name 字段（主题名）"
        assertEquals(raw, check("""{"action":"save"}""", raw))
    }

    @Test
    fun `save缺scene文本不重复核验`() {
        val raw = "缺 scene 字段（要保存的场景 DSL）。想保存上一次的设计就直接不传 scene"
        assertEquals(raw, check("""{"action":"save","name":"晨间"}""", raw))
    }

    // ─────────────── apply 分派 ───────────────

    @Test
    fun `apply带name入库成功声明加状态一致时Verified`() {
        GlassHudEffectChecker.themeStateProbe = probe("t1", "t1")
        val raw = "HUD 已常驻显示在眼镜上，已存为主题「晨间」。"
        assertEquals(raw, check("""{"action":"apply","name":"晨间"}""", raw))
    }

    @Test
    fun `apply带name入库失败声明不重复核验（工具已诚实回报）`() {
        val raw = "HUD 已常驻显示在眼镜上；⚠️ 主题入库失败：场景 DSL 不能为空"
        assertEquals(raw, check("""{"action":"apply","name":"晨间"}""", raw))
    }

    @Test
    fun `apply无name纯显示声明不核验（克制判据r==0已是机制内全部可确认）`() {
        val raw = "HUD 已常驻显示在眼镜上。"
        assertEquals(raw, check("""{"action":"apply"}""", raw))
    }

    @Test
    fun `apply下发失败文本不重复核验`() {
        val raw = "手机端预览卡已生成；下发眼镜端失败，请重试。"
        assertEquals(raw, check("""{"action":"apply","name":"晨间"}""", raw))
    }

    // ─────────────── use 分派 ───────────────

    @Test
    fun `use成功声明加常驻状态指向判Verified`() {
        GlassHudEffectChecker.themeStateProbe = probe("t9", "t9")
        val raw = "主题「晨间」已常驻显示在眼镜上。"
        assertEquals(raw, check("""{"action":"use","name":"晨间"}""", raw))
    }

    @Test
    fun `use成功声明加常驻状态不指向时纠正模型（说常驻却没保存同型）`() {
        GlassHudEffectChecker.themeStateProbe = probe("t9", null)
        val out = check("""{"action":"use","name":"晨间"}""", "主题「晨间」已常驻显示在眼镜上。")
        assertTrue(out.contains(EffectVerifiers.PREFIX))
        assertTrue(out.contains("常驻状态未指向"))
    }

    @Test
    fun `use成功声明加主题不存在时纠正模型`() {
        GlassHudEffectChecker.themeStateProbe = probe(null, "t9")
        val out = check("""{"action":"use","name":"晨间"}""", "主题「晨间」已常驻显示在眼镜上。")
        assertTrue(out.contains("主题库中找不到"))
    }

    @Test
    fun `use失败文本不重复核验（没有叫X的主题）`() {
        val raw = "没有叫「晨间」的主题。用 action=list 查看已有主题，或先 action=save 保存。"
        assertEquals(raw, check("""{"action":"use","name":"晨间"}""", raw))
    }

    // ─────────────── 其他 action / try：不适用 ───────────────

    @Test
    fun `try成功声明不核验（下发无回执可探测）`() {
        val raw = "已推到眼镜试戴（60 秒后自动收起）。满意就回复确认，我会用 apply 常驻。"
        assertEquals(raw, check("""{"action":"try"}""", raw))
    }

    @Test
    fun `preview-look-edit等本地动作不适用核验`() {
        GlassHudEffectChecker.themeStateProbe = probe(null, null)
        assertEquals("x", check("""{"action":"preview"}""", "x"))
        assertEquals("y", check("""{"action":"look"}""", "y"))
        assertEquals("z", check("""{"action":"edit"}""", "z"))
    }
}
