package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * marquee 跑马灯（2026-10-30 v2.3）：评测缺口第 4 项（docs/hud-dsl-framework.md 实施路线「原子补齐」）。
 *
 * 语法契约（docs/hud-dsl.md「marquee 跑马灯」节）：
 *  1. anim 新 type "marquee"：仅 text，水平循环滚动；speed = px/s 钳 [10,300] 缺省 60，
 *     reverse:true 左→右（缺省右→左）；忽略 period/phase，delay/once 可用；
 *  2. text 新可选字段 mw（裁剪窗口宽，钳 40..480；缺省 0 = 滚到有效区域右缘）——
 *     仅 marquee 消费，非 marquee 带 mw 拒绝；可宏参数化（P_SUBST_KEYS）；
 *  3. 互斥拒绝：marquee + dir:"down"、marquee + \n 多行、marquee + fall 同元素；
 *  4. 字符上限：带 marquee 的 text 单行 ≤ MAX_MARQUEE_CHARS(60)，非 marquee 仍 ≤ 20。
 *
 * 两端同源：眼镜端 RokidLink HudSceneParser 的 hasAnimType/mw/互斥校验与 HudView marquee
 * 绘制段为逐行镜像（该模块无解析单测，靠本文件锁定契约 + 双端注释互指）。
 */
class HudMarqueeDslTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    // ── 1. 解析契约 ──

    @Test
    fun `marquee 解析 speed 缺省 60 右到左`() {
        val el = parse("""{"type":"text","content":"滚动公告","anim":{"type":"marquee"}}""").elements.single()
        val a = el.anims.single()
        assertEquals("marquee", a.type)
        assertEquals(60f, a.speed, 0.01f)
        assertEquals(false, a.reverse)
        assertEquals(0f, el.mw, 0.01f) // mw 缺省 0 = 滚到区域右缘
    }

    @Test
    fun `marquee speed 钳 10-300 reverse 存入`() {
        val el = parse(
            """{"type":"text","content":"Hi","anim":{"type":"marquee","speed":9999,"reverse":true}}""",
        ).elements.single()
        val a = el.anims.single()
        assertEquals(300f, a.speed, 0.01f)
        assertTrue(a.reverse)
        val el2 = parse("""{"type":"text","content":"Hi","anim":{"type":"marquee","speed":1}}""")
            .elements.single()
        assertEquals(10f, el2.anims.single().speed, 0.01f)
    }

    @Test
    fun `marquee 与 glow 组合合法（数组形式）`() {
        val el = parse(
            """{"type":"text","content":"Hi","anim":[{"type":"marquee"},{"type":"glow"}]}""",
        ).elements.single()
        assertEquals(listOf("marquee", "glow"), el.anims.map { it.type })
    }

    @Test
    fun `marquee + mw 解析并钳 40-480`() {
        val el = parse(
            """{"type":"text","content":"Hi","mw":200,"anim":{"type":"marquee"}}""",
        ).elements.single()
        assertEquals(200f, el.mw, 0.01f)
        // 下限钳 40：窗口太窄字都出不来
        val el2 = parse("""{"type":"text","content":"Hi","mw":10,"anim":{"type":"marquee"}}""")
            .elements.single()
        assertEquals(40f, el2.mw, 0.01f)
        // 上限钳 480
        val el3 = parse("""{"type":"text","content":"Hi","mw":9999,"anim":{"type":"marquee"}}""")
            .elements.single()
        assertEquals(480f, el3.mw, 0.01f)
    }

    @Test
    fun `marquee 60 字符单行通过`() {
        val long = "长".repeat(60)
        val el = parse("""{"type":"text","content":"$long","anim":{"type":"marquee"}}""").elements.single()
        assertEquals(60, el.text!!.length)
    }

    @Test
    fun `marquee 随宏 use 展开 mw 可宏参数化`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"m":[{"type":"text","content":"Hi","mw":"p.w|200","anim":{"type":"marquee"}}]},""" +
                """"scene":[{"type":"use","use":"m"},{"type":"use","use":"m","p":{"w":300}}]}""",
        )
        assertEquals(2, scene.elements.size)
        assertEquals(200f, scene.elements[0].mw, 0.01f) // 缺省注入
        assertEquals(300f, scene.elements[1].mw, 0.01f) // 实例注入
        scene.elements.forEach { assertEquals("marquee", it.anims.single().type) }
    }

    // ── 2. 拒绝契约 ──

    @Test
    fun `marquee 用于非 text 逐个拒绝`() {
        val bodies = listOf(
            """{"type":"circle","r":10,"anim":{"type":"marquee"}}""",
            """{"type":"rect","w":10,"h":10,"anim":{"type":"marquee"}}""",
            """{"type":"image","id":"x","w":10,"h":10,"anim":{"type":"marquee"}}""",
        )
        for (b in bodies) {
            assertThrows(IllegalArgumentException::class.java) {
                HudDsl.parse("""{"v":1,"scene":[$b]}""")
            }
        }
    }

    @Test
    fun `marquee 与 dir down 互斥拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"Hi","dir":"down","anim":{"type":"marquee"}}""")
        }
    }

    @Test
    fun `marquee 与换行多行互斥拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"第一行\n第二行","anim":{"type":"marquee"}}""")
        }
    }

    @Test
    fun `marquee 与 fall 同元素互斥拒绝（两种顺序）`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"Hi","anim":[{"type":"fall"},{"type":"marquee"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"Hi","anim":[{"type":"marquee"},{"type":"fall"}]}""")
        }
    }

    @Test
    fun `非 marquee 带 mw 拒绝`() {
        // mw 仅 marquee 消费：没有 marquee 的 text 带 mw = 笔误
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"Hi","mw":200}""")
        }
        // 非 text 元素带 mw 也拒绝（text 专属字段白名单）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"mw":200}""")
        }
    }

    // ── 3. 字符上限放宽回归 ──

    @Test
    fun `非 marquee 单行仍限 20 字符（回归）`() {
        parse("""{"type":"text","content":"${"字".repeat(20)}"}""") // 20 通过
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"${"字".repeat(21)}"}""")
        }
    }

    @Test
    fun `marquee 单行 61 字符拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"${"长".repeat(61)}","anim":{"type":"marquee"}}""")
        }
    }

    // ── 4. 无 marquee 回归（老主题零影响）──

    @Test
    fun `无 anim 与其他 anim 的 text 行为不变（回归）`() {
        val el = parse("""{"type":"text","content":"Hi"}""").elements.single()
        assertTrue(el.anims.isEmpty())
        assertEquals(0f, el.mw, 0.01f)
        val el2 = parse("""{"type":"text","content":"Hi","anim":{"type":"fall","speed":90}}""")
            .elements.single()
        assertEquals("fall", el2.anims.single().type)
    }
}
