package com.rokidlab.phone.glasses

import android.util.Log

/**
 * 眼镜显示规格（单一事实源，二代光机适配 2026-11-18）。
 *
 * 硬件背景：一代光机面板 480×640（OS 报 480×640）；二代光机面板 500×380（实际使用 480×380）。
 * 此前代码里约 20 处硬编码 480×640（投屏编码、AIUI 设计基准、图表快照……），二代上会全部错位。
 * 本对象把这些消费点收敛到一处：
 *
 *  - 来源①（权威）：眼镜端 [AiChannel.TOPIC_GLASSES_DISPLAY] 上行真实 displayMetrics
 *    （CxrLHiRokidSession 接收后调 [update]，source="uplink"）；
 *  - 来源②（校验）：投屏解码首帧尺寸回填（ScreenMirrorStateHolder，source="mirror-first-frame"）；
 *  - 回退：未收到任何上报时 = 一代 480×640，行为与历史硬编码完全一致。
 *
 * ⚠️ 语义边界：这是**物理显示规格**。HUD 场景 DSL 的 480×640 是「设计空间」契约
 * （模型提示词/双端解析器/存量主题共用），渲染端按窗口等比适配，不走本对象——
 * 两者分离的理由见 docs/gen2-display-support.md §3。
 */
internal object GlassesDisplaySpec {
    private const val TAG = "GlassesDisplaySpec"

    /** 回退默认 = 一代面板 480×640（未收到上行时的兜底） */
    const val DEFAULT_WIDTH = 480
    const val DEFAULT_HEIGHT = 640

    /** 眼镜物理显示分辨率（真实 buffer，宽×高） */
    @Volatile
    var width: Int = DEFAULT_WIDTH
        private set
    @Volatile
    var height: Int = DEFAULT_HEIGHT
        private set

    /** 是否已收到眼镜端上报（false = 仍是回退默认值，消费方可据此判断可信度） */
    @Volatile
    var confirmed: Boolean = false
        private set

    /** 合理区间护栏：单绿微 OLED 不会低于 100px，也不会超过 4K 单边 */
    private fun valid(v: Int) = v in 100..4096

    /**
     * 更新显示规格（眼镜端上行或投屏首帧回填）。
     * @return true = 值有变化（已更新）；false = 无变化或非法被拒。
     */
    fun update(w: Int, h: Int, source: String): Boolean {
        if (!valid(w) || !valid(h)) {
            Log.w(TAG, "reject implausible display ${w}x${h} (from $source)")
            return false
        }
        if (confirmed && w == width && h == height) return false
        width = w
        height = h
        confirmed = true
        Log.i(TAG, "glasses display = ${w}x${h} (from $source)")
        return true
    }
}
