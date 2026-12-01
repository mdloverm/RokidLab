package com.rokidlab.rokidlink

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

/**
 * 视频帧灰度映射单测（2026-11-26）：HUD 画布内播 webm 的核心 —— 绿屏按亮度映射，
 * Y 平面直接转 R=G=B、A=255；webm 透明区 Y=0 → 黑 → 不发光（视觉透明）。
 */
class VideoFrameDecoderTest {

    private fun argb(lum: Int): Int = (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum

    @Test
    fun `全黑 Y 平面产出全黑不透明像素`() {
        // 透明视频背景解码后 Y=0；绿屏上黑＝不发光＝视觉透明
        val buf = ByteBuffer.allocateDirect(2 * 2)
        val px = VideoFrameDecoder.grayPixels(buf, rowStride = 2, pixelStride = 1, w = 2, h = 2)
        assertEquals(4, px.size)
        px.forEach { assertEquals(argb(0), it) }
    }

    @Test
    fun `全白 Y 平面产出全白像素`() {
        val buf = ByteBuffer.allocateDirect(4)
        repeat(4) { buf.put(0xFF.toByte()) }
        val px = VideoFrameDecoder.grayPixels(buf, rowStride = 2, pixelStride = 1, w = 2, h = 2)
        px.forEach { assertEquals(argb(255), it) }
    }

    @Test
    fun `行对齐 stride 不串位`() {
        // 真实 ImageReader 的 Y 平面常带行对齐填充（w=2 但 rowStride=4）
        // 第 0 行 = [10, 20, 填充, 填充]，第 1 行 = [30, 40, 填充, 填充]
        val buf = ByteBuffer.allocateDirect(8)
        byteArrayOf(10, 20, 99, 99, 30, 40, 99, 99).forEach { buf.put(it.toByte()) }
        val px = VideoFrameDecoder.grayPixels(buf, rowStride = 4, pixelStride = 1, w = 2, h = 2)
        assertEquals(argb(10), px[0])
        assertEquals(argb(20), px[1])
        assertEquals(argb(30), px[2])
        assertEquals(argb(40), px[3])
    }

    @Test
    fun `pixelStride 大于一时只取 Y 分量`() {
        // YUV420 半平面 Y 通常 pixelStride=1，但 defensive 支持 >1（跳过 U/V 交错位）
        // rowStride=6, pixelStride=2: [Y0,U,Y1,V,...]
        val buf = ByteBuffer.allocateDirect(12)
        intArrayOf(
            100, 88, 150, 77, 0, 0,
            200, 88,  50, 77, 0, 0,
        ).forEach { buf.put(it.toByte()) }
        val px = VideoFrameDecoder.grayPixels(buf, rowStride = 6, pixelStride = 2, w = 2, h = 2)
        assertEquals(argb(100), px[0])
        assertEquals(argb(150), px[1])
        assertEquals(argb(200), px[2])
        assertEquals(argb(50), px[3])
    }

    @Test
    fun `高级值按无符号字节读取`() {
        // byte 有符号，必须 and 0xFF —— 128..255 不能变负数
        val buf = ByteBuffer.allocateDirect(1)
        buf.put(0xFF.toByte()) // -1 as signed byte
        val px = VideoFrameDecoder.grayPixels(buf, rowStride = 1, pixelStride = 1, w = 1, h = 1)
        assertEquals(argb(255), px[0])
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun `白底透明区被置黑角色彩色保留`() {
        // 16×16 全白(255)背景，中心 4×4 是彩色角色(红 R=200,G=60,B=60)
        val w = 16; val h = 16
        val px = IntArray(w * h) { argb(255, 255, 255) }
        for (y in 6 until 10) for (x in 6 until 10) px[y * w + x] = argb(200, 60, 60)
        VideoFrameDecoder.suppressBackground(px, w, h)
        // 四角白 → 置黑（绿屏视觉透明）
        assertEquals(argb(0, 0, 0), px[0])
        assertEquals(argb(0, 0, 0), px[15])
        assertEquals(argb(0, 0, 0), px[15 * w + 15])
        // 角色彩色保留（spread 大，不被当中性填充色误杀）
        assertEquals(argb(200, 60, 60), px[7 * w + 7])
    }

    @Test
    fun `灰色透明填充按采样基准去除`() {
        val w = 16; val h = 16
        // 填充色是中性灰 230（不是纯白），四角取样应识别为基准
        val px = IntArray(w * h) { argb(230, 230, 230) }
        for (y in 7 until 9) for (x in 7 until 9) px[y * w + x] = argb(30, 180, 90) // 绿色角色
        VideoFrameDecoder.suppressBackground(px, w, h, tol = 26)
        assertEquals(argb(0, 0, 0), px[0])
        assertEquals(argb(30, 180, 90), px[7 * w + 7])
    }

    @Test
    fun `四角全彩色时不动画面`() {
        // 角色贴满四角、无法判定背景 → 宁可原样保留，也不能乱抹
        val w = 8; val h = 8
        val px = IntArray(w * h) { argb(180, 40, 90) }
        val before = px.clone()
        VideoFrameDecoder.suppressBackground(px, w, h)
        assertEquals(before.toList(), px.toList())
    }

    @Test
    fun `基准太暗时不处理避免误杀暗色角色`() {
        // 整帧均匀的暗色（20）：中心与四角一致 = 没有主体，动它只会整屏抹黑
        val w = 8; val h = 8
        val px = IntArray(w * h) { argb(20, 20, 20) }
        val before = px.clone()
        VideoFrameDecoder.suppressBackground(px, w, h)
        assertEquals(before.toList(), px.toList())
    }

    @Test
    fun `暗色底被连通填充抹黑角色内部同亮细节保留`() {
        // 真机场景（2026-11-26）：VP9 alpha 丢失后透明区填成 Y≈16 的暗灰，
        // 窗口 alpha 0.8 叠加后在绿屏上就是可见的「暗色方块」。
        val w = 32; val h = 32
        val px = IntArray(w * h) { argb(16, 16, 16) }
        // 角色主体：中心 8×8 亮块（亮度 200）
        for (y in 16 until 24) for (x in 16 until 24) px[y * w + x] = argb(200, 200, 200)
        // 角色内部的暗细节（与底色同亮度 16，但被亮块包住）
        px[20 * w + 20] = argb(16, 16, 16)
        VideoFrameDecoder.suppressBackground(px, w, h)
        // 边框连通的底色 → 全黑（绿屏不发光）
        assertEquals(argb(0, 0, 0), px[0])
        assertEquals(argb(0, 0, 0), px[31 * w + 31])
        // 角色本体保留
        assertEquals(argb(200, 200, 200), px[16 * w + 16])
        // 被包住的暗细节不因「与底色同亮度」被误抹
        assertEquals(argb(16, 16, 16), px[20 * w + 20])
    }
}
