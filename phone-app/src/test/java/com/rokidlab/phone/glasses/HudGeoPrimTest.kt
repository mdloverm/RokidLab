package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1 几何原语（2026-10-30）：polygon 任意顶点 pts + path A 椭圆弧。
 *
 * 评测缺口第 2 项（docs/hud-dsl-framework.md 实施路线「原子补齐」）：
 *  - polygon 原先只有 r+sides 正多边形，写不出任意凸/凹多边形（箭头、切角框、星形骨架）；
 *  - path 原先只有 M/L/H/V/C/Q/Z，画不出正圆/椭圆/弧段（C 三次贝塞尔近似圆要 4 段还失真）。
 *
 * 语法契约（docs/hud-dsl.md「元素」表 v2.1 注）：
 *  1. polygon.pts = "x,y x,y ..."，3–16 个顶点，局部坐标以元素 x,y 为原点（与 path.d 同语义）；
 *  2. pts 与 sides 二选一；pts 仅 polygon 支持；正多边形行为不变（回归）；
 *  3. path 支持 A rx ry rot large-arc sweep x y（SVG 端点式全语义，rot 任意角度），
 *     large-arc/sweep 严格 0/1，参数个数解析期校验（渲染期 bad 兜底双保险）。
 *
 * 两端同源：眼镜端 RokidLink HudOverlayController 的 parsePts/validatePath/buildPath/svgArcTo
 * 为逐行镜像（该模块无解析单测，靠本文件锁定契约 + 双端注释互指）。
 */
class HudGeoPrimTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    // ── 1. polygon.pts 契约 ──

    @Test
    fun `polygon pts 解析为局部顶点对`() {
        val el = parse("""{"type":"polygon","pts":"-40,-20 40,-20 0,30"}""").elements.single()
        assertEquals(240f, el.x, 0.01f) // 缺省 x/y = 区域中心（pts 原点）
        assertEquals(320f, el.y, 0.01f)
        assertTrue(el.pts!!.contentEquals(floatArrayOf(-40f, -20f, 40f, -20f, 0f, 30f)))
        assertEquals(0, el.sides)
    }

    @Test
    fun `polygon pts 原点跟随 x y 定位点`() {
        val el = parse("""{"type":"polygon","x":-100,"y":50,"pts":"0,0 10,0 10,10"}""").elements.single()
        assertEquals(140f, el.x, 0.01f) // 240-100
        assertEquals(370f, el.y, 0.01f) // 320+50
        assertTrue(el.pts!!.contentEquals(floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f)))
    }

    @Test
    fun `polygon sides 正多边形行为不变（回归）`() {
        val el = parse("""{"type":"polygon","r":50,"sides":6}""").elements.single()
        assertNull(el.pts)
        assertEquals(6, el.sides)
    }

    @Test
    fun `polygon pts 与 sides 同时给拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon","r":50,"sides":5,"pts":"0,0 10,0 10,10"}""")
        }
    }

    @Test
    fun `polygon sides 与 pts 都缺拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon"}""")
        }
    }

    @Test
    fun `polygon pts 少于 3 个顶点拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon","pts":"0,0 10,0"}""")
        }
    }

    @Test
    fun `polygon pts 超过 16 个顶点拒绝`() {
        val pts = (0 until 17).joinToString(" ") { "$it,0" }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon","pts":"$pts"}""")
        }
    }

    @Test
    fun `polygon pts 恰好 16 个顶点可用（护栏边界）`() {
        val pts = (0 until 16).joinToString(" ") { "$it,0" }
        val el = parse("""{"type":"polygon","pts":"$pts"}""").elements.single()
        assertEquals(32, el.pts!!.size)
    }

    @Test
    fun `polygon pts 格式错误逐顶点报错`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon","pts":"0,0 10,0,5 10,10"}""") // 第 2 点三段
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon","pts":"0,0 10,abc 10,10"}""") // 第 2 点非数字
        }
    }

    @Test
    fun `polygon pts 用在非 polygon 元素拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","r":10,"pts":"0,0 10,0 10,10"}""")
        }
    }

    @Test
    fun `polygon pts 不支持 expr 前缀（结构字段）`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"polygon","pts":"expr:t"}""")
        }
    }

    // ── 2. path A 椭圆弧契约 ──

    @Test
    fun `path A 半圆标准写法可解析`() {
        // 半径 50，从 (0,0) 到 (100,0) 的半圆（sweep=1 顺时针下半）
        val el = parse("""{"type":"path","d":"M 0 0 A 50 50 0 0 1 100 0"}""").elements.single()
        assertEquals("M 0 0 A 50 50 0 0 1 100 0", el.pathData)
        assertEquals(240f, el.pathDx, 0.01f) // d 原点 = 元素定位点（缺省区域中心）
        assertEquals(320f, el.pathDy, 0.01f)
    }

    @Test
    fun `path A rot 非 0 接受（全语义）`() {
        val el = parse("""{"type":"path","d":"M 0 0 A 60 30 30 1 0 100 0"}""").elements.single()
        assertEquals("M 0 0 A 60 30 30 1 0 100 0", el.pathData)
    }

    @Test
    fun `path A 标志非 0 或 1 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"path","d":"M 0 0 A 50 50 0 2 1 100 0"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"path","d":"M 0 0 A 50 50 0 0 -1 100 0"}""")
        }
    }

    @Test
    fun `path A 参数不足拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"path","d":"M 0 0 A 50 50 0 1 100 0"}""") // 6 个参数
        }
    }

    @Test
    fun `path A 与 C Q Z 组合可解析`() {
        val el = parse(
            """{"type":"path","d":"M 0 0 A 40 40 0 0 1 80 0 Q 100 20 80 40 Z"}""",
        ).elements.single()
        assertTrue(el.pathData!!.contains('A'))
    }

    @Test
    fun `path 小写 a 仍拒绝（相对指令不支持，回归）`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"path","d":"M 0 0 a 50 50 0 0 1 100 0"}""")
        }
    }

    @Test
    fun `path 旧指令行为不变（回归）`() {
        val el = parse("""{"type":"path","d":"M -10 10 L 10 10 C 20 -10 30 -10 40 10 Q 45 15 50 10 H 60 V -10 Z"}""")
            .elements.single()
        assertEquals(0, el.sides)
    }

    // ── 3. 坐标钳制对齐（2026-10-30 修复：静态 x/x2 钳 [-50,530]，与文档护栏表/expr 求值一致）──
    // 修复前静态 x 沿用 clampCoord 放宽到 690，与文档「[-50,530]×[-50,690]」和 expr 钳制不一致。

    @Test
    fun `静态 x 超界钳到 530 而 y 钳到 690`() {
        val el = parse("""{"type":"dot","x":1000,"y":1000,"r":4}""").elements.single()
        assertEquals(530f, el.x, 0.01f) // clampX(240+1000)：full 中心 240 + 偏移 → x 上限 530
        assertEquals(690f, el.y, 0.01f) // clampCoord(320+1000)：y 上限仍 690
    }

    @Test
    fun `静态 x 负向钳到 -50（y 相同）`() {
        val el = parse("""{"type":"dot","x":-1000,"y":-1000,"r":4}""").elements.single()
        assertEquals(-50f, el.x, 0.01f)
        assertEquals(-50f, el.y, 0.01f)
    }

    @Test
    fun `x2 同样钳到 530（line 端点）`() {
        val el = parse("""{"type":"line","x":-200,"y":0,"x2":1000,"y2":0}""").elements.single()
        assertEquals(40f, el.x, 0.01f) // 240-200
        assertEquals(530f, el.x2, 0.01f)
    }
}
