package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 线性渐变 grad（2026-10-30）：评测缺口第 3 项（docs/hud-dsl-framework.md 实施路线「原子补齐」）。
 *
 * 语法契约（docs/hud-dsl.md「线性渐变」节）：
 *  1. grad = {"from":端点色,"to":端点色,"angle":度}；端点色 = 墨档"0"-"3" | token | #RRGGBB；
 *  2. 解析期经 HudInk 定型为 ARGB 对（渲染端零解析），angle 归一化 0..360，缺省 90（上→下）；
 *  3. grad 存在即启用填充（覆盖 fillInk 平涂，描边不变）；仅 rect/circle/dot/polygon/path，
 *     其余类型解析期拒绝；不支持宏参数 p.*（不在 P_SUBST_KEYS）。
 *
 * 两端同源：眼镜端 RokidLink HudSceneParser 的 grad 解析/gradInk/gradShader 为逐行镜像
 * （该模块无解析单测，靠本文件锁定契约 + 双端注释互指）。
 */
class HudGradDslTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    // ── 1. 解析定型契约 ──

    @Test
    fun `grad 解析定型为 ARGB 对 缺省 angle 90`() {
        val el = parse("""{"type":"rect","w":100,"h":50,"grad":{"from":"ok","to":"#204060"}}""")
            .elements.single()
        assertEquals(HudDsl.HudInk.TOKENS["ok"]!!, el.gradFrom)
        assertEquals(0xFF204060.toInt(), el.gradTo)
        assertEquals(90f, el.gradAngle, 0.01f)
    }

    @Test
    fun `grad 墨档写法 0-3 定型为 INK ARGB`() {
        val el = parse("""{"type":"circle","r":40,"grad":{"from":"0","to":"3"}}""").elements.single()
        assertEquals(HudDsl.HudInk.INK[0], el.gradFrom)
        assertEquals(HudDsl.HudInk.INK[3], el.gradTo)
    }

    @Test
    fun `grad angle 自定义 0 与 540 归一化为 180`() {
        val el = parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok","to":"warn","angle":0}}""")
            .elements.single()
        assertEquals(0f, el.gradAngle, 0.01f)
        // 540 ≡ 180（mod 360），静默归一比拒绝友好
        val el2 = parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok","to":"warn","angle":540}}""")
            .elements.single()
        assertEquals(180f, el2.gradAngle, 0.01f)
    }

    @Test
    fun `grad 五种可填充类型全通过`() {
        val bodies = listOf(
            """{"type":"rect","w":10,"h":10,"grad":{"from":"0","to":"3"}}""",
            """{"type":"circle","r":10,"grad":{"from":"0","to":"3"}}""",
            """{"type":"dot","r":4,"grad":{"from":"0","to":"3"}}""",
            """{"type":"polygon","r":10,"sides":3,"grad":{"from":"0","to":"3"}}""",
            """{"type":"path","d":"M 0 0 L 10 0 L 10 10 Z","grad":{"from":"0","to":"3"}}""",
        )
        for (b in bodies) HudDsl.parse("""{"v":1,"scene":[$b]}""")
    }

    // ── 2. 拒绝契约 ──

    @Test
    fun `grad 用于不可填充类型逐个拒绝`() {
        val bodies = listOf(
            """{"type":"line","x2":10,"grad":{"from":"0","to":"3"}}""",
            """{"type":"arc","r":10,"sweep":90,"grad":{"from":"0","to":"3"}}""",
            """{"type":"brackets","grad":{"from":"0","to":"3"}}""",
            """{"type":"ruler","w":100,"grad":{"from":"0","to":"3"}}""",
            """{"type":"ping","r":10,"grad":{"from":"0","to":"3"}}""",
            """{"type":"text","content":"HI","grad":{"from":"0","to":"3"}}""",
            """{"type":"image","w":10,"h":10,"grad":{"from":"0","to":"3"}}""",
        )
        for (b in bodies) {
            assertThrows(IllegalArgumentException::class.java) {
                HudDsl.parse("""{"v":1,"scene":[$b]}""")
            }
        }
    }

    @Test
    fun `grad 非对象值拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"grad":123}""")
        }
    }

    @Test
    fun `grad 缺 to 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok"}}""")
        }
    }

    @Test
    fun `grad 非法端点色拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok","to":"red"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok","to":"#12345"}}""")
        }
        // 墨档只有 0-3，"4" 不是合法端点色
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok","to":"4"}}""")
        }
    }

    @Test
    fun `grad 整体字符串被宏参数检查拒绝（不支持 p 星号）`() {
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse(
                """{"v":1,"macros":{"g":[{"type":"rect","w":100,"h":50,"grad":"p.c"}]},""" +
                    """"scene":[{"type":"use","use":"g"}]}""",
            )
        }
    }

    @Test
    fun `grad 对象内宏参数可参数化（v2_4 字符串域）`() {
        val el = HudDsl.parse(
            """{"v":1,"macros":{"g":[{"type":"rect","w":100,"h":50,"grad":{"from":"p.c|ok","to":"0"}}]},"scene":[{"type":"use","use":"g"}]}""",
        ).elements.single()
        val direct = parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"ok","to":"0"}}""").elements.single()
        assertEquals(direct.gradFrom, el.gradFrom)
        assertEquals(direct.gradTo, el.gradTo)
    }

    // ── 3. fillInk 语义回归 ──

    @Test
    fun `grad 与 fillInk 并存合法 grad 覆盖平涂`() {
        val el = parse("""{"type":"rect","w":10,"h":10,"fillInk":2,"grad":{"from":"0","to":"3"}}""")
            .elements.single()
        assertEquals(2, el.fillInk)
        assertNotEquals(-1, el.gradFrom)
    }

    @Test
    fun `无 grad 时 fillInk 行为不变（回归）`() {
        val el = parse("""{"type":"rect","w":10,"h":10,"fillInk":1}""").elements.single()
        assertEquals(1, el.fillInk)
        assertEquals(-1, el.gradFrom)
        assertEquals(90f, el.gradAngle, 0.01f)
    }

    @Test
    fun `grad 随宏 use 展开保留`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"g":[{"type":"rect","w":100,"h":50,"grad":{"from":"ok","to":"0"}}]},""" +
                """"scene":[{"type":"use","use":"g"},{"type":"use","use":"g","dx":10}]}""",
        )
        assertEquals(2, scene.elements.size)
        scene.elements.forEach { assertTrue(it.gradFrom != -1) }
    }
}
