package com.rokidlab.phone.ai.dsh

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 用户自制主题：种子色 → Lab 17 槽位色板（2026-11-27）。
 *
 * 边界（纯 JVM、无 Android/Compose 依赖，可单测）：
 * - 输入是用户给的 1~N 个 `#RRGGBB` 种子色（图提取的色或手输的色），**不是** DSH 包 CSS；
 * - 产出复用 [CssThemeParser.mapTheme] 同一套确定性推导（底色 shift / 文字混色 / 对比度兜底），
 *   保证「自制主题」与「导入主题」在渲染端走同一条色板契约，不另造第二套配色规则；
 * - 一个种子色也要出 8 个互不相同的模块色——用 HSL 色相偏移派生协调色，
 *   否则 8 个模块全同色，界面失去模块区分。
 *
 * 🚨 眼镜端：本类只产色板，**不推送**。推送接口见 [ThemePalettePush]，
 * 彩色眼镜上线后注册 sink 即可，无需改这里。
 */
object CustomThemeBuilder {

    /** 用户输入的种子色。 */
    data class Seeds(
        /** 1~8 个强调色种子，#RRGGBB（或不带 #）；首个视为主色 */
        val accents: List<String>,
        /** 可选底色；不给则按主色明暗推导（亮主色→深底，暗主色→浅底） */
        val background: String? = null,
        /** 可选正文色；不给则由 mapTheme 按对比度在黑/白里对挑 */
        val text: String? = null,
    )

    /** 结果：17 槽位色板 + 实际采用的主色/底色（供 UI 回显）。 */
    data class Built(
        val slots: Map<String, String>,
        val primary: String,
        val background: String,
    )

    /** 生成色板；种子里一个合法颜色都没有 → null（UI 提示而不是静默换色）。 */
    fun build(seeds: Seeds): Built? {
        val accents = seeds.accents.mapNotNull { parseHex(it) }.distinct()
        if (accents.isEmpty()) return null

        val bg = seeds.background?.let { parseHex(it) } ?: inferBackground(accents.first())
        val expanded = expandAccents(accents)

        val vars = LinkedHashMap<String, String>()
        vars["bg"] = hex(bg)
        // 用户显式文字色才给；空着让 mapTheme 走对比度兜底（暗底白字/亮底黑字）
        seeds.text?.let { parseHex(it) }?.let { vars["text"] = hex(it) }
        // "accent-N" 命中 ACCENT_KEYS 的 "accent"（rank 0），且不碰 BG/PANEL/TEXT 排除词
        expanded.forEachIndexed { i, c -> vars["accent-$i"] = hex(c) }

        val slots = CssThemeParser.mapTheme(vars)?.slots ?: return null
        return Built(slots = slots, primary = hex(accents.first()), background = hex(bg))
    }

    /** 8 个模块色：先放用户种子（最多 8），不足则从主色按 HSL 色相偏移补齐。 */
    private fun expandAccents(input: List<Long>): List<Long> {
        val out = LinkedHashSet<Long>()
        input.take(8).forEach { out.add(it) }
        if (out.size >= 8) return out.take(8)

        val base = input.first()
        val (h, s, l) = rgbToHsl(base)
        // 偏移序列：先邻近（协调）再远距（区分），顺序固定保证同种子出同色板
        val offsets = listOf(28, -28, 56, -56, 96, 140, 180, 84)
        for (off in offsets) {
            if (out.size >= 8) break
            val light = (l + if (off > 0) -0.06 else 0.06).coerceIn(0.32, 0.72)
            val sat = (s * 0.92).coerceIn(0.22, 0.95)
            out.add(hslToRgb(((h + off) % 360 + 360) % 360, sat, light))
        }
        return out.take(8)
    }

    /** 没给底色时：亮主色配深底、暗主色配浅底；底色保留主色色相但降到近乎中性。 */
    private fun inferBackground(seed: Long): Long {
        val (h, s, _) = rgbToHsl(seed)
        val l = luminance(seed)
        return if (l > 0.55) {
            hslToRgb(h, (s * 0.28).coerceIn(0.10, 0.35), 0.11)
        } else {
            hslToRgb(h, (s * 0.22).coerceIn(0.06, 0.30), 0.95)
        }
    }

    // ── 颜色工具（纯 JVM；与 CssThemeParser 同语义但保持本文件自洽）──

    /** 支持 #RGB / #RRGGBB / RRGGBB；其他（rgb()/命名色/渐变）一律 null。 */
    fun parseHex(raw: String): Long? {
        val h = raw.trim().removePrefix("#")
        if (h.isEmpty() || h.length !in setOf(3, 6)) return null
        val digits = h.map { Character.digit(it, 16) }
        if (digits.any { it < 0 }) return null
        val (r, g, b) = if (digits.size == 3) {
            Triple((digits[0] * 17).toLong(), (digits[1] * 17).toLong(), (digits[2] * 17).toLong())
        } else {
            Triple(
                digits[0] * 16L + digits[1], digits[2] * 16L + digits[3], digits[4] * 16L + digits[5],
            )
        }
        return 0xFF000000L or (r shl 16) or (g shl 8) or b
    }

    /** 给 Compose 用的 #RRGGBB（大写，与 CssThemeParser.hex 同形态）。 */
    fun hex(color: Long): String = String.format("#%06X", color and 0xFFFFFF)

    private fun lum(c: Long): Double =
        (0.299 * red(c) + 0.587 * green(c) + 0.114 * blue(c)) / 255.0

    private fun luminance(c: Long): Double = lum(c)

    private fun red(c: Long) = (c shr 16) and 0xFF
    private fun green(c: Long) = (c shr 8) and 0xFF
    private fun blue(c: Long) = c and 0xFF

    internal fun pack(r: Int, g: Int, b: Int): Long =
        0xFF000000L or ((r.coerceIn(0, 255)) shl 16).toLong() or
            ((g.coerceIn(0, 255)) shl 8).toLong() or b.coerceIn(0, 255).toLong()

    /** RGB(ARGB Long) → HSL；h ∈ [0,360)，s/l ∈ [0,1]。灰度色 h=0。 */
    fun rgbToHsl(c: Long): Triple<Double, Double, Double> {
        val r = red(c) / 255.0
        val g = green(c) / 255.0
        val b = blue(c) / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        val l = (mx + mn) / 2.0
        if (d == 0.0) return Triple(0.0, 0.0, l)
        val s = d / (1.0 - abs(2.0 * l - 1.0))
        val h = when (mx) {
            r -> ((g - b) / d) % 6.0
            g -> (b - r) / d + 2.0
            else -> (r - g) / d + 4.0
        } * 60.0
        return Triple((h + 360.0) % 360.0, s, l)
    }

    /** HSL → ARGB Long；h 任意实数（内部取模），s/l 钳到 [0,1]。 */
    fun hslToRgb(hIn: Double, sIn: Double, lIn: Double): Long {
        val h = ((hIn % 360.0) + 360.0) % 360.0
        val s = sIn.coerceIn(0.0, 1.0)
        val l = lIn.coerceIn(0.0, 1.0)
        val c = (1.0 - abs(2.0 * l - 1.0)) * s
        val hp = h / 60.0
        val x = c * (1.0 - abs(hp % 2.0 - 1.0))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val m = l - c / 2.0
        fun q(v: Double) = ((v + m) * 255.0).roundToInt().coerceIn(0, 255)
        return pack(q(r1), q(g1), q(b1))
    }
}
