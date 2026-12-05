package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.glasses.HudDsl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * glass_hud 视觉闭环「动态帧条」采样决策（2026-12-04）。
 *
 * 动态自查的前提是模型能看到运动：单帧只有 t=3s 一个时刻，轨迹打架/节奏错位/
 * 相位重叠无从谈起。[GlassHudToolProvider.motionStripTimes] 决定帧条取哪些时刻——
 * 有 anim 取最慢周期四等分（覆盖完整周期的四个相位），仅 expr/ping 驱动用固定窗，
 * 静态场景返回 null（走原单帧路径，不烧 token）。
 *
 * 本测试钉住采样语义（纯函数，org.json HashMap 键序无契约，断言走解析后的 Scene）。
 */
class HudLookStripTest {

    private fun scene(vararg els: String): HudDsl.Scene =
        HudDsl.parse("""{"v":1,"scene":[${els.joinToString(",")}]}""")

    // ── 静态/动态判定 ─────────────────────────────────────────

    @Test
    fun `静态场景返回 null 走单帧路径`() {
        val s = scene("""{"type":"circle","x":10,"y":10,"r":5}""")
        assertNull(GlassHudToolProvider.motionStripTimes(s))
    }

    @Test
    fun `text 无动画也是静态`() {
        val s = scene("""{"type":"text","content":"12:30","x":10,"y":10,"size":14}""")
        assertNull(GlassHudToolProvider.motionStripTimes(s))
    }

    // ── 有 anim：最慢周期四等分 ────────────────────────────────

    @Test
    fun `有动画取最慢周期四等分`() {
        val s = scene("""{"type":"circle","x":10,"y":10,"r":5,"anim":{"type":"pulse","period":8}}""")
        assertEquals(listOf(0f, 2f, 4f, 6f), GlassHudToolProvider.motionStripTimes(s))
    }

    @Test
    fun `多动画取最慢的周期`() {
        val s = scene(
            """{"type":"circle","x":10,"y":10,"r":5,"anim":{"type":"pulse","period":3}}""",
            """{"type":"rect","x":10,"y":10,"w":20,"h":20,"anim":{"type":"pulse","period":8}}""",
        )
        assertEquals(listOf(0f, 2f, 4f, 6f), GlassHudToolProvider.motionStripTimes(s))
    }

    @Test
    fun `长周期钳到 60s 避免四帧跨度过大`() {
        val s = scene("""{"type":"circle","x":10,"y":10,"r":5,"anim":{"type":"pulse","period":300}}""")
        assertEquals(listOf(0f, 15f, 30f, 45f), GlassHudToolProvider.motionStripTimes(s))
    }

    @Test
    fun `短周期钳到 1s 下限`() {
        val s = scene("""{"type":"circle","x":10,"y":10,"r":5,"anim":{"type":"pulse","period":1}}""")
        assertEquals(listOf(0f, 0.25f, 0.5f, 0.75f), GlassHudToolProvider.motionStripTimes(s))
    }

    // ── 无周期信息：expr / ping 驱动 ───────────────────────────

    @Test
    fun `仅 expr 驱动用固定窗 0 到 3s`() {
        val s = scene("""{"type":"dot","x":"expr:t*10","y":10,"r":3}""")
        assertEquals(listOf(0f, 1f, 2f, 3f), GlassHudToolProvider.motionStripTimes(s))
    }

    @Test
    fun `仅 ping 驱动用固定窗 0 到 3s`() {
        val s = scene("""{"type":"ping","x":100,"y":100,"r":5}""")
        assertEquals(listOf(0f, 1f, 2f, 3f), GlassHudToolProvider.motionStripTimes(s))
    }

    // ── 采样点性质 ────────────────────────────────────────────

    @Test
    fun `采样点恒为四个且时间递增非负`() {
        val candidates = listOf(
            """{"type":"circle","x":10,"y":10,"r":5,"anim":{"type":"pulse","period":1.5}}""",
            """{"type":"circle","x":10,"y":10,"r":5,"anim":{"type":"pulse","period":47}}""",
            """{"type":"dot","x":"expr:t*10","y":10,"r":3}""",
        )
        for (el in candidates) {
            val times = GlassHudToolProvider.motionStripTimes(scene(el))
                ?: throw AssertionError("动态场景不应返回 null: $el")
            assertEquals(4, times.size)
            assertEquals(times, times.sorted())
            assertTrue(times.all { it >= 0f })
            assertTrue(times.first() == 0f)
        }
    }
}
