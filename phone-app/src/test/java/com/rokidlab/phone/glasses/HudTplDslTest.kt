package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.4 原子补齐（2026-10-30，评测缺口 1/2/3/4）：字符串域 expr、宏参数字符串化、text.font、
 * image 的 mask/blend 扩展。契约见 docs/hud-dsl.md「content 插值」「宏实例参数」「图片主视觉」。
 *
 * 两端同源：眼镜端 RokidLink HudSceneParser/HudView 为逐行镜像（该模块无解析单测），
 * 本文件锁定手机端解析契约，双端一致性靠注释互指 + EXPR-SYNC 逐字节门禁。
 */
class HudTplDslTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    /** env = [t, i, w, h, sw, sh, v]（与 HudExpr.eval 契约对齐；zone 默认 full 480x640） */
    private fun env(t: Float = 0f) = floatArrayOf(t, 0f, 480f, 640f, 480f, 640f, 0f)

    // ── 1. content 插值（字符串域 expr）──

    @Test
    fun `content 插值解析为字面量段加表达式段并逐帧可求值`() {
        val el = parse("""{"type":"text","content":"FPS {expr:t*10} OK"}""").elements.single()
        assertEquals("FPS {expr:t*10} OK", el.text) // 原文保留（静态缩略图/调试可见）
        assertEquals(listOf("FPS ", " OK"), el.tplLits)
        assertEquals(1, el.tplNodes!!.size)
        // 渲染期拼接规则：lits[k] + fmt(eval(nodes[k]))，末段 lits.last()
        val v = HudExpr.eval(el.tplNodes!![0]!!, env(t = 3f))
        assertEquals("FPS 30 OK", el.tplLits!![0] + HudExpr.fmt(v) + el.tplLits!![1])
    }

    @Test
    fun `content 插值上限 4 段通过且段数正确`() {
        val el = parse(
            """{"type":"text","content":"{expr:t}{expr:1+1}{expr:2+2}{expr:3+3}"}""",
        ).elements.single()
        assertEquals(4, el.tplNodes!!.size)
        assertEquals(5, el.tplLits!!.size) // n+1 个字面量段（此处全空）
        assertEquals(4, HudDsl.MAX_TPL_SEGMENTS)
        assertEquals(40, HudDsl.MAX_TPL_CHARS)
    }

    @Test
    fun `content 插值第 5 段拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"{expr:t}{expr:t}{expr:t}{expr:t}{expr:t}"}""")
        }
    }

    @Test
    fun `content 插值缺少右花括号拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"X {expr:t"}""")
        }
    }

    @Test
    fun `content 插值源文超 40 字符拒绝`() {
        val src = "字".repeat(34) + "{expr:t}" // 34 + 8 = 42 > 40
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"$src"}""")
        }
    }

    @Test
    fun `content 插值与换行互斥拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"A {expr:t}\nB"}""")
        }
    }

    @Test
    fun `content 插值与 bind as text 互斥拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"A {expr:t}","bind":{"key":"unread","as":"text"}}""")
        }
    }

    @Test
    fun `content 插值与 marquee 互斥拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"A {expr:t}","anim":{"type":"marquee"}}""")
        }
    }

    @Test
    fun `content 插值算式语法错误解析期拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"{expr:t*}"}""")
        }
    }

    @Test
    fun `无插值的 text 不产生 tpl 段（回归）`() {
        val el = parse("""{"type":"text","content":"HELLO"}""").elements.single()
        assertNull(el.tplLits)
        assertNull(el.tplNodes)
        assertEquals("HELLO", el.text)
    }

    @Test
    fun `插值可与 font 和 dir down 组合`() {
        val el = parse("""{"type":"text","content":"{expr:t}","font":"mono","dir":"down"}""")
            .elements.single()
        assertEquals("mono", el.font)
        assertTrue(el.dirDown)
        assertEquals(1, el.tplNodes!!.size)
    }

    // ── 2. HudExpr.fmt 格式化规则（双端同源）──

    @Test
    fun `fmt 整数原样 非整数保留一位小数`() {
        assertEquals("3", HudExpr.fmt(3f))
        assertEquals("2", HudExpr.fmt(2.0f))
        assertEquals("0", HudExpr.fmt(0f))
        assertEquals("1.3", HudExpr.fmt(1.25f)) // Math.round 半入
        assertEquals("-1.2", HudExpr.fmt(-1.25f)) // Math.round 向正无穷取整
    }

    @Test
    fun `fmt NaN 与 Inf 归零`() {
        assertEquals("0", HudExpr.fmt(Float.NaN))
        assertEquals("0", HudExpr.fmt(Float.POSITIVE_INFINITY))
        assertEquals("0", HudExpr.fmt(Float.NEGATIVE_INFINITY))
    }

    // ── 3. text.font（只做样式不做族名）──

    @Test
    fun `font 四种样式合法落值`() {
        for (f in listOf("mono", "bold", "italic", "bolditalic")) {
            val el = parse("""{"type":"text","content":"Hi","font":"$f"}""").elements.single()
            assertEquals(f, el.font)
        }
    }

    @Test
    fun `font 非法值与字体族拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","content":"Hi","font":"serif"}""")
        }
    }

    @Test
    fun `font 仅 text 支持`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"font":"mono"}""")
        }
    }

    // ── 4. image mask/blend 扩展 ──

    @Test
    fun `image mask round 与 circle 合法落值`() {
        val r = parse("""{"type":"image","id":"img1","w":100,"h":80,"mask":"round"}""")
            .elements.single()
        assertEquals("round", r.mask)
        val c = parse("""{"type":"image","id":"img1","w":100,"h":80,"mask":"circle"}""")
            .elements.single()
        assertEquals("circle", c.mask)
    }

    @Test
    fun `image blend add 与 multiply 合法落值`() {
        for (b in listOf("screen", "add", "multiply")) {
            val el = parse("""{"type":"image","id":"img1","w":10,"h":10,"blend":"$b"}""")
                .elements.single()
            assertEquals(b, el.blend)
        }
    }

    @Test
    fun `image mask 与 blend 非法值拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","id":"img1","w":10,"h":10,"mask":"blur"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","id":"img1","w":10,"h":10,"blend":"overlay"}""")
        }
    }

    @Test
    fun `mask 与 blend 仅 image 支持`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"mask":"round"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","w":10,"h":10,"blend":"add"}""")
        }
    }

    // ── 5. 宏参数字符串化 ──

    @Test
    fun `宏参数可传颜色字符串 缺省与实例注入都生效`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"m":[{"type":"circle","r":10,"color":"p.c|info"}]},"scene":[{"type":"use","use":"m"},{"type":"use","use":"m","p":{"c":"warn"}}]}""",
        )
        assertEquals(HudDsl.HudInk.parse("info")!!, scene.elements[0].color)
        assertEquals(HudDsl.HudInk.parse("warn")!!, scene.elements[1].color)
    }

    @Test
    fun `宏参数可传字体与蒙版字符串`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"t":[{"type":"text","content":"Hi","font":"p.f|mono"}],"i":[{"type":"image","id":"img1","w":10,"h":10,"mask":"p.m|circle"}]},"scene":[{"type":"use","use":"t","p":{"f":"bold"}},{"type":"use","use":"i","p":{"m":"round"}}]}""",
        )
        assertEquals("bold", scene.elements[0].font)
        assertEquals("round", scene.elements[1].mask)
    }

    @Test
    fun `宏参数 grad from to 可参数化`() {
        val direct = parse("""{"type":"rect","w":10,"h":10,"grad":{"from":"1","to":"3"}}""")
            .elements.single()
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"m":[{"type":"rect","w":10,"h":10,"grad":{"from":"p.a|1","to":"p.b|3"}}]},"scene":[{"type":"use","use":"m"}]}""",
        )
        val el = scene.elements.single()
        assertEquals(direct.gradFrom, el.gradFrom)
        assertEquals(direct.gradTo, el.gradTo)
    }

    @Test
    fun `数值字段传字符串参数拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse(
                """{"v":1,"macros":{"m":[{"type":"circle","r":"p.w"}]},"scene":[{"type":"use","p":{"w":"abc"}}]}""",
            )
        }
    }

    @Test
    fun `expr 内引用字符串参数拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse(
                """{"v":1,"macros":{"m":[{"type":"circle","r":10,"x":"expr:t*p.n"}]},"scene":[{"type":"use","p":{"n":"abc"}}]}""",
            )
        }
    }
}
