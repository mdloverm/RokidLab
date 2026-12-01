package com.rokidlab.phone.ai.verify

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test

/** make_theme 核验器：守住「宣称已换色 ↔ 当前激活配色 id 真是它」的等号。 */
class MakeThemeEffectCheckerTest {

    private val realProbe = MakeThemeEffectChecker.activeIdProbe
    private val realWallpaperProbe = MakeThemeEffectChecker.activeWallpaperIdProbe
    private val ctx = android.content.ContextWrapper(null)

    @After
    fun reset() {
        MakeThemeEffectChecker.activeIdProbe = realProbe
        MakeThemeEffectChecker.activeWallpaperIdProbe = realWallpaperProbe
    }

    @Test
    fun `激活id一致则Verified`() {
        MakeThemeEffectChecker.activeIdProbe = { "custom-ab12" }
        val v = MakeThemeEffectChecker.check(
            ctx, JSONObject(), "主题「X」已生成并应用到手机端（id=custom-ab12）。色板：…",
        )
        assertTrue(v is EffectVerification.Verified)
    }

    @Test
    fun `激活id不符则Failed`() {
        MakeThemeEffectChecker.activeIdProbe = { "custom-9999" }
        val v = MakeThemeEffectChecker.check(
            ctx, JSONObject(), "主题「X」已生成并应用到手机端（id=custom-ab12）。",
        )
        assertTrue(v is EffectVerification.Failed)
        assertTrue((v as EffectVerification.Failed).reason.contains("custom-ab12"))
    }

    @Test
    fun `宣称壁纸已设但激活的不是它则Failed`() {
        MakeThemeEffectChecker.activeIdProbe = { "custom-ab12" }
        MakeThemeEffectChecker.activeWallpaperIdProbe = { null }
        val v = MakeThemeEffectChecker.check(
            ctx,
            JSONObject(),
            "主题「X」已生成并应用到手机端（id=custom-ab12）。聊天背景已设为这张图（壁纸 id=dsh-wall-custom-ab12，随主题切换/删除）。",
        )
        assertTrue(v is EffectVerification.Failed)
        assertTrue((v as EffectVerification.Failed).reason.contains("背景"))
    }

    @Test
    fun `壁纸一致与壁纸失败文本都Verified`() {
        MakeThemeEffectChecker.activeIdProbe = { "custom-ab12" }
        MakeThemeEffectChecker.activeWallpaperIdProbe = { "dsh-wall-custom-ab12" }
        val ok = MakeThemeEffectChecker.check(
            ctx,
            JSONObject(),
            "主题「X」已生成并应用到手机端（id=custom-ab12）。聊天背景已设为这张图（壁纸 id=dsh-wall-custom-ab12）。",
        )
        assertTrue(ok is EffectVerification.Verified)
        // 壁纸失败时文本如实说明、不带壁纸 id ⇒ 核验器不应拦主题本身的成功
        val degraded = MakeThemeEffectChecker.check(
            ctx,
            JSONObject(),
            "主题「X」已生成并应用到手机端（id=custom-ab12）。图片设为壁纸失败：image too large；配色已生效，聊天背景未改变。",
        )
        assertTrue(degraded is EffectVerification.Verified)
    }

    @Test
    fun `失败文本与无id文本不核验`() {
        MakeThemeEffectChecker.activeIdProbe = { null }
        assertTrue(
            MakeThemeEffectChecker.check(ctx, JSONObject(), "主题生成失败：没有可用的颜色种子。") == null,
        )
        assertTrue(
            MakeThemeEffectChecker.check(ctx, JSONObject(), "主题已应用，但文本没带 id。") == null,
        )
    }

    @Test
    fun `核验器key已在注册表（改名时红）`() {
        assertTrue("make_theme" in com.rokidlab.phone.ai.ToolRegistry.allToolNames())
    }
}
