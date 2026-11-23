package com.rokidlab.phone.design.theme

import androidx.compose.ui.graphics.Color

/**
 * 第三方配色主题的 [BrewColors] 实现（2026-11-24，配色通道）：
 * 槽位名 → #RRGGBB（来自 dsh 主题包 CSS 变量映射，见 ai/dsh/CssThemeParser）。
 *
 * 槽位缺失或值非法时回退 [fallback]（默认冰蓝）——第三方包永远给不齐 17 色，
 * 兜底保证换色后所有页面仍然完整可用。
 */
class CustomBrewColors(
    private val colorsHex: Map<String, String>,
    private val fallback: BrewColors = CoolBlueColors,
) : BrewColors {

    private fun col(key: String, fb: Color): Color {
        val h = colorsHex[key] ?: return fb
        val argb = runCatching { h.removePrefix("#").toLong(16) }.getOrNull() ?: return fb
        return Color(0xFF000000L or (argb and 0xFFFFFFL))
    }

    // 底色系统
    override val bg: Color = col("bg", fallback.bg)
    override val panel: Color = col("panel", fallback.panel)
    override val panelAlt: Color = col("panelAlt", fallback.panelAlt)
    override val panelHi: Color = col("panelHi", fallback.panelHi)

    // 文字系统
    override val textBright: Color = col("textBright", fallback.textBright)
    override val text: Color = col("text", fallback.text)
    override val muted: Color = col("muted", fallback.muted)
    override val dim: Color = col("dim", fallback.dim)

    // 边框
    override val border: Color = col("border", fallback.border)

    // 八模块八色
    override val store: Color = col("store", fallback.store)
    override val chat: Color = col("chat", fallback.chat)
    override val mirror: Color = col("mirror", fallback.mirror)
    override val projection: Color = col("projection", fallback.projection)
    override val fileManager: Color = col("fileManager", fallback.fileManager)
    override val adbTools: Color = col("adbTools", fallback.adbTools)
    override val hidGamepad: Color = col("hidGamepad", fallback.hidGamepad)
    override val settings: Color = col("settings", fallback.settings)
}
