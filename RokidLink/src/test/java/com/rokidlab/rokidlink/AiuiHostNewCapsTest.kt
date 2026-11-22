package com.rokidlab.rokidlink

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ink 0.20 配套功能的**纯逻辑**回归测试（2026-11-17 runtime 升级 0.18.0 → 0.20.0）。
 *
 * 覆盖三块新增能力里可以脱离 Android/WebView 独立验证的策略层：
 *
 *  1. [AiuiLinkActivity.decidePermissions] —— hostCapabilities.permissions.request
 *     的宿主裁决策略（0.20 起无宿主钩子 = 一律拒绝，宿主策略决定页面能拿到什么）
 *  2. [AiuiLinkActivity.clampTtsRate] / [AiuiLinkActivity.clampTtsPitch] ——
 *     hostCapabilities.speech.speak 参数夹取（页面可传任意数值，Java 侧 TextToSpeech
 *     对越界值的行为未定义，必须在宿主边界钉死）
 *
 * 判据：这些策略全部是 fail-closed 方向的 —— 出错时宁可拒绝/回默认值，
 * 绝不给页面放行或把异常值透传给系统服务。
 */
class AiuiHostNewCapsTest {

    // ── decidePermissions：宿主权限裁决（fail-closed）─────────────────

    @Test
    fun `microphone 放行`() {
        val out = JSONArray(AiuiLinkActivity.decidePermissions("""["microphone"]"""))
        assertEquals(1, out.length())
        assertEquals("microphone", out.getJSONObject(0).getString("name"))
        assertTrue(out.getJSONObject(0).getBoolean("granted"))
    }

    @Test
    fun `geolocation 与 camera 一律拒绝`() {
        val out = JSONArray(AiuiLinkActivity.decidePermissions("""["geolocation","camera"]"""))
        assertEquals(2, out.length())
        for (i in 0 until out.length()) {
            assertFalse("${out.getJSONObject(i).getString("name")} 不应放行", out.getJSONObject(i).getBoolean("granted"))
        }
    }

    @Test
    fun `混合请求时只有 microphone 放行`() {
        val out = JSONArray(AiuiLinkActivity.decidePermissions("""["microphone","geolocation","camera"]"""))
        assertEquals(3, out.length())
        assertTrue(out.getJSONObject(0).getBoolean("granted"))
        assertFalse(out.getJSONObject(1).getBoolean("granted"))
        assertFalse(out.getJSONObject(2).getBoolean("granted"))
    }

    @Test
    fun `非法 JSON 全拒（fail-closed）`() {
        assertEquals("[]", AiuiLinkActivity.decidePermissions("not json"))
        assertEquals("[]", AiuiLinkActivity.decidePermissions(""))
        assertEquals("[]", AiuiLinkActivity.decidePermissions("""{"name":"microphone"}"""))
    }

    @Test
    fun `未知权限名按拒绝处理而非崩溃`() {
        val out = JSONArray(AiuiLinkActivity.decidePermissions("""["telepathy"]"""))
        assertEquals(1, out.length())
        assertEquals("telepathy", out.getJSONObject(0).getString("name"))
        assertFalse(out.getJSONObject(0).getBoolean("granted"))
    }

    // ── clampTtsRate / clampTtsPitch：页面传参夹取 ────────────────────

    @Test
    fun `语速正常值原样通过`() {
        assertEquals(1.0, AiuiLinkActivity.clampTtsRate(1.0), 0.0)
        assertEquals(1.5, AiuiLinkActivity.clampTtsRate(1.5), 0.0)
        assertEquals(0.5, AiuiLinkActivity.clampTtsRate(0.5), 0.0)
        assertEquals(3.0, AiuiLinkActivity.clampTtsRate(3.0), 0.0)
    }

    @Test
    fun `语速越界夹取到边界`() {
        assertEquals(0.5, AiuiLinkActivity.clampTtsRate(0.1), 0.0)
        assertEquals(3.0, AiuiLinkActivity.clampTtsRate(99.0), 0.0)
    }

    @Test
    fun `语速非法值回默认 1`() {
        assertEquals(1.0, AiuiLinkActivity.clampTtsRate(0.0), 0.0)
        assertEquals(1.0, AiuiLinkActivity.clampTtsRate(-2.0), 0.0)
        assertEquals(1.0, AiuiLinkActivity.clampTtsRate(Double.NaN), 0.0)
    }

    @Test
    fun `音调正常值原样通过且越界夹取`() {
        assertEquals(1.0, AiuiLinkActivity.clampTtsPitch(1.0), 0.0)
        assertEquals(2.0, AiuiLinkActivity.clampTtsPitch(5.0), 0.0)
        assertEquals(0.5, AiuiLinkActivity.clampTtsPitch(0.2), 0.0)
    }

    @Test
    fun `音调非法值回默认 1`() {
        assertEquals(1.0, AiuiLinkActivity.clampTtsPitch(0.0), 0.0)
        assertEquals(1.0, AiuiLinkActivity.clampTtsPitch(Double.NaN), 0.0)
    }
}
