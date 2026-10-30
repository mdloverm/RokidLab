package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * 2026-10-30 HUD 三件扩容的契约锁定：
 *  1. 本地时钟键（clock_h/m/s/clock_hm/date_short/weekday）：不走数据通道、渲染端现取；
 *     clockText 纯函数格式固定（双端一致），clock 数值键经 HudBind.numeric 现取设备时钟；
 *  2. music_pos：BIND_NUMBER_KEYS 系统键（LyricHudFeed 自动推送，非 ext 名额）；
 *  3. expr v 变量：env[6] = bind 键数值化值（数据×时间混合表达）；
 *  4. 方案 A color：token/hex 解析、非法拒绝、单绿亮度降级映射（HudInk.lumInk）；
 *  5. text hollow：解析 + 非 text 元素拒绝。
 */
class HudColorClockTest {

    /** 单元素场景快捷解析 */
    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    // ── 1. 本地时钟键 ──

    /** 固定时钟：2026-10-30（周五）14:30:05 */
    private fun cal(): Calendar = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.OCTOBER, 30, 14, 30, 5)
    }

    @Test
    fun `clockText 三键格式固定`() {
        assertEquals("14:30", HudDsl.HudBind.clockText("clock_hm", cal()))
        assertEquals("10-30", HudDsl.HudBind.clockText("date_short", cal()))
        assertEquals("周五", HudDsl.HudBind.clockText("weekday", cal()))
        assertEquals("周日", HudDsl.HudBind.clockText("weekday", cal().apply { set(2026, Calendar.OCTOBER, 25) }))
        assertEquals("--", HudDsl.HudBind.clockText("unknown_key", cal()))
    }

    @Test
    fun `clock 键在白名单且归类正确`() {
        for (k in listOf("clock_h", "clock_m", "clock_s")) {
            assertTrue(k in HudDsl.BIND_NUMBER_KEYS)
            assertTrue(k in HudDsl.LOCAL_CLOCK_KEYS)
        }
        for (k in listOf("clock_hm", "date_short", "weekday")) {
            assertTrue(k in HudDsl.BIND_TEXT_KEYS)
            assertTrue(k in HudDsl.LOCAL_CLOCK_KEYS)
        }
        // 本地时钟键全部计入走秒重绘（无动画场景也要每秒刷）
        val scene = parse(
            """{"type":"text","zone":"C","y":10,"content":"","bind":{"key":"clock_hm","as":"text"}}""",
        )
        assertTrue(scene.hasTickingBind)
    }

    @Test
    fun `numeric 对 clock 键现取设备时钟`() {
        // 只锁「不为 null 且在合法域」，具体值随测试机时钟（不锁绝对值避免时区脆断）
        val h = HudDsl.HudBind.numeric("clock_h", null)
        val m = HudDsl.HudBind.numeric("clock_m", null)
        val s = HudDsl.HudBind.numeric("clock_s", null)
        assertTrue((h ?: -1.0) in 0.0..23.0)
        assertTrue((m ?: -1.0) in 0.0..59.0)
        assertTrue((s ?: -1.0) in 0.0..59.0)
    }

    @Test
    fun `displayText 本地时钟键优先于空态`() {
        // value 恒空（本地键不走数据通道）——特判必须在空态判定之前，且不落 "--"
        val out = HudDsl.HudBind.displayText("clock_hm", null, 0L, 0L)
        assertTrue("本地时钟键不应落空态: $out", out != "--" && Regex("\\d{2}:\\d{2}").matches(out))
    }

    // ── 2. music_pos ──

    @Test
    fun `music_pos 是系统 number 键`() {
        assertTrue("music_pos" in HudDsl.BIND_NUMBER_KEYS)
        assertFalse(HudDsl.isExtKey("music_pos")) // 不占 ext 名额
    }

    // ── 3. expr v 变量 ──

    @Test
    fun `v 变量取 env 下标 6`() {
        val node = HudExpr.compile("v*2")
        val env = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 7f)
        assertEquals(14f, HudExpr.eval(node, env), 1e-4f)
    }

    @Test
    fun `表达式解析接受 v`() {
        // 不抛 = 通过（旧版本此处抛「未知标识符」）
        HudExpr.compile("v*6")
    }

    // ── 4. 方案 A color ──

    @Test
    fun `color token 与 hex 解析`() {
        assertEquals(HudDsl.HudInk.TOKENS["ok"], HudDsl.HudInk.parse("ok"))
        assertEquals(HudDsl.HudInk.TOKENS["ok"], HudDsl.HudInk.parse("OK")) // 大小写不敏感
        assertEquals(0xFF123456.toInt(), HudDsl.HudInk.parse("#123456"))
        assertNull(HudDsl.HudInk.parse("#12345")) // 非 6 位 hex
        assertNull(HudDsl.HudInk.parse("nope"))
        assertNull(HudDsl.HudInk.parse(""))
    }

    @Test
    fun `lumInk 亮度降级映射 0-3 档`() {
        assertEquals(0, HudDsl.HudInk.lumInk(0xFF000000.toInt()))
        assertEquals(3, HudDsl.HudInk.lumInk(0xFFFFFFFF.toInt()))
        assertEquals(1, HudDsl.HudInk.lumInk(0xFF404040.toInt()))
        assertEquals(2, HudDsl.HudInk.lumInk(0xFF808080.toInt()))
        // token 色落档锁定（当前色板值下的行为契约；改色板需同步此测试）
        assertEquals(2, HudDsl.HudInk.lumInk(HudDsl.HudInk.TOKENS["ok"]!!))
        assertEquals(2, HudDsl.HudInk.lumInk(HudDsl.HudInk.TOKENS["danger"]!!))
        assertEquals(3, HudDsl.HudInk.lumInk(HudDsl.HudInk.TOKENS["accent4"]!!))
        assertEquals(3, HudDsl.HudInk.lumInk(HudDsl.HudInk.TOKENS["accent3"]!!))
    }

    @Test
    fun `场景解析接受 color token 与 hex`() {
        val s1 = parse("""{"type":"circle","zone":"A","x":10,"y":10,"r":20,"color":"warn"}""")
        assertEquals(HudDsl.HudInk.TOKENS["warn"], s1.elements[0].color)
        val s2 = parse("""{"type":"line","zone":"C","x":0,"y":0,"x2":10,"y2":0,"color":"#4FC3F7"}""")
        assertEquals(0xFF4FC3F7.toInt(), s2.elements[0].color)
        // 未设 color = -1（老主题零影响）
        val s3 = parse("""{"type":"circle","zone":"A","x":10,"y":10,"r":20}""")
        assertEquals(-1, s3.elements[0].color)
    }

    @Test
    fun `非法 color 解析期拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","zone":"A","x":10,"y":10,"r":20,"color":"red"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","zone":"A","x":10,"y":10,"r":20,"color":"#GGGGGG"}""")
        }
    }

    // ── 5. text hollow ──

    @Test
    fun `hollow 仅 text 支持且默认 false`() {
        val s1 = parse("""{"type":"text","zone":"C","y":10,"content":"12:30","hollow":true}""")
        assertTrue(s1.elements[0].hollow)
        val s2 = parse("""{"type":"text","zone":"C","y":10,"content":"12:30"}""")
        assertFalse(s2.elements[0].hollow)
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","zone":"A","x":10,"y":10,"r":20,"hollow":true}""")
        }
    }
}
