package com.rokidlab.phone.ai.dsh

import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * 图片取色（2026-11-27，用户自制主题）：从用户给的图片里提取一组代表色，
 * 作为 [CustomThemeBuilder.Seeds.accents] 的种子。
 *
 * 算法刻意保持简单、确定性、无外部依赖（不加 androidx.palette）：
 * 1. 缩到 64×64，跳过透明像素；
 * 2. 每通道 5 bit 量化（32³ 桶）统计频次与通道和；
 * 3. 按 `频次 × (0.5 + 饱和度)` 排序——鲜艳色优先，避免大片白背景垄断色板；
 * 4. 过滤近纯白/近纯黑桶（图中这类像素往往只是背景/文字，不是"颜色"）。
 *
 * 失败（空图/全透明）如实返回空列表，由 UI 提示用户改给颜色，不伪造色板。
 */
object ImagePaletteExtractor {

    data class Result(
        /** 最多 [limit] 个 #RRGGBB，按"频次×鲜艳度"降序；首个是主色 */
        val accents: List<String>,
        /** 出现频次最高的桶（可能是白/黑背景），供 UI 回显"这张图的主色调" */
        val dominant: String?,
    )

    fun extract(bitmap: Bitmap, limit: Int = 8): Result {
        if (bitmap.width <= 0 || bitmap.height <= 0 || limit <= 0) return Result(emptyList(), null)
        val small = runCatching {
            Bitmap.createScaledBitmap(bitmap, 64, 64, true)
        }.getOrNull() ?: return Result(emptyList(), null)

        val bins = HashMap<Int, Bin>()
        try {
            for (y in 0 until small.height) {
                for (x in 0 until small.width) {
                    val c = small.getPixel(x, y)
                    if ((c ushr 24) < 128) continue // 透明像素不参与取色
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val key = ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
                    val bin = bins[key] ?: Bin().also { bins[key] = it }
                    bin.count++
                    bin.r += r
                    bin.g += g
                    bin.b += b
                }
            }
        } finally {
            if (small !== bitmap) small.recycle()
        }

        val all = bins.values.map { it.toColor() }
        if (all.isEmpty()) return Result(emptyList(), null)
        val dominant = all.maxByOrNull { it.count }?.hex()

        val accents = all.filterNot { it.isNearMono() }
            .ifEmpty { all } // 纯灰图（黑白照片）也给出色，不空手而归
            .sortedByDescending { it.count * (0.5 + it.saturation) }
            .take(limit)
            .map { it.hex() }
        return Result(accents = accents, dominant = dominant)
    }

    private class Bin {
        var count: Int = 0
        var r: Int = 0
        var g: Int = 0
        var b: Int = 0

        fun toColor(): Candidate {
            val n = count.coerceAtLeast(1)
            val ar = CustomThemeBuilder.pack(
                (r.toDouble() / n).roundToInt(),
                (g.toDouble() / n).roundToInt(),
                (b.toDouble() / n).roundToInt(),
            )
            val (_, s, l) = CustomThemeBuilder.rgbToHsl(ar)
            return Candidate(count, ar, s, l)
        }
    }

    private data class Candidate(
        val count: Int,
        val color: Long,
        val saturation: Double,
        val lightness: Double,
    ) {
        fun isNearMono(): Boolean = (lightness > 0.97 || lightness < 0.03) && saturation < 0.15
        fun hex(): String = CustomThemeBuilder.hex(color)
    }
}
