package com.rokidlab.phone.glasses

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3 部件积累机制（2026-10-30，docs/hud-dsl-framework.md 决策 1）单测。
 *
 * 语义契约：
 *  1. `{"type":"use","use":"part:名字","p":{...}}` 解析期从部件库展开——宏参数机制
 *     （p 注入/缺省/嵌套深度/组变换）完全通用，部件可套部件（≤MAX_MACRO_DEPTH）；
 *  2. [HudDsl.materializeParts] 产出**自包含** DSL（"手机端展开、眼镜端零感知"）：
 *     部件内联为 "__part_" 宏、引用全树改写，物化结果零 parts 也能 parse；
 *  3. "__part_" 是物化保留前缀，用户宏占用即拒；
 *  4. [HudDsl.validatePart] 做定义级校验（名字/非空/对象/p.* 规则），完整护栏在
 *     场景解析时发生。
 */
class HudPartsDslTest {

    private fun parse(json: String, parts: Map<String, JSONArray> = emptyMap()): HudDsl.Scene =
        HudDsl.parse(json, parts = parts)

    private fun part(vararg elements: String): Map<String, JSONArray> =
        mapOf("rain" to JSONArray("[" + elements.joinToString(",") + "]"))

    // ── 1. part: 引用展开 ──

    @Test
    fun `part 引用从部件库展开且缺省参数生效`() {
        val parts = part("""{"type":"dot","r":3,"x":"p.x|32","y":"expr:(t*p.v)%h"}""")
        val el = parse(
            """{"v":1,"scene":[{"type":"use","use":"part:rain","p":{"v":90}}]}""",
            parts,
        ).elements.single()
        assertEquals("dot", el.type)
        assertEquals(272f, el.x, 0.01f) // zoneCx 240 + 缺省 x 32
        assertTrue(el.exprs.containsKey("y")) // expr 已编译，参数已在 substParams 阶段替换
    }

    @Test
    fun `part 引用 p 注入覆盖缺省`() {
        val parts = part("""{"type":"dot","r":3,"x":"p.x|32"}""")
        val el = parse(
            """{"v":1,"scene":[{"type":"use","use":"part:rain","p":{"x":64}}]}""",
            parts,
        ).elements.single()
        assertEquals(304f, el.x, 0.01f) // 240 + 64（覆盖缺省 32）
    }

    @Test
    fun `part 缺必填参数拒绝（use 未提供且无缺省）`() {
        val parts = part("""{"type":"dot","r":3,"x":"p.x"}""")
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"use","use":"part:rain"}]}""", parts)
        }
    }

    @Test
    fun `未知部件报错并指路`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"use","use":"part:rain"}]}""", emptyMap())
        }
        assertTrue("错误消息应指到 part_save：${e.message}", e.message!!.contains("part_save"))
        assertTrue("空库应说明为空：${e.message}", e.message!!.contains("为空"))
    }

    @Test
    fun `部件名非法拒绝`() {
        val parts = part("""{"type":"dot","r":3}""")
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"use","use":"part:Rain9"}]}""", parts)
        }
    }

    @Test
    fun `部件可套部件（传递展开，深度护栏仍生效）`() {
        val parts = mapOf(
            "inner" to JSONArray("""[{"type":"dot","r":3}]"""),
            "outer" to JSONArray("""[{"type":"use","use":"part:inner","dx":10}]"""),
        )
        val el = parse("""{"v":1,"scene":[{"type":"use","use":"part:outer"}]}""", parts).elements.single()
        assertEquals(250f, el.x, 0.01f) // 240 + dx 10
    }

    @Test
    fun `用户宏与部件物化冲突拒绝（保留前缀覆写即数据丢失）`() {
        // parse 不拦 __part_ 前缀（物化产物本身要能再次 parse）；冲突在物化时检测
        val parts = part("""{"type":"dot","r":3}""")
        val json = """
            {"v":1,"macros":{"__part_rain":[{"type":"dot","r":9}]},
             "scene":[{"type":"use","use":"part:rain"}]}
        """.trimIndent()
        val e = assertThrows(IllegalArgumentException::class.java) {
            HudDsl.materializeParts(json, parts)
        }
        assertTrue("冲突报错应点名宏：${e.message}", e.message!!.contains("__part_rain"))
        // 无引用部件时不物化，同名宏无冲突可正常解析
        val noUse = """
            {"v":1,"macros":{"__part_rain":[{"type":"dot","r":9}]},
             "scene":[{"type":"use","use":"__part_rain"}]}
        """.trimIndent()
        assertEquals(1, HudDsl.parse(noUse).elements.size)
    }

    // ── 2. materializeParts 物化（自包含下发）──

    @Test
    fun `物化后自包含——零 parts 也能解析且结果等价`() {
        val parts = part("""{"type":"dot","r":3,"x":"p.x|32","y":50}""")
        val json = """{"v":1,"scene":[{"type":"use","use":"part:rain","p":{"v":1}}]}"""
        val fromParts = parse(json, parts).elements.single()
        val out = HudDsl.materializeParts(json, parts)
        assertFalse("物化结果不得残留 part: 引用：$out", out.contains("part:"))
        assertTrue("物化结果应含内联宏 __part_rain：$out", out.contains(HudDsl.PART_MACRO_PREFIX + "rain"))
        val standalone = HudDsl.parse(out).elements.single() // 关键：眼镜端视角，零 parts
        assertEquals(fromParts.type, standalone.type)
        assertEquals(fromParts.x, standalone.x, 0.01f)
        assertEquals(fromParts.y, standalone.y, 0.01f)
    }

    @Test
    fun `物化改写宏体内的部件引用`() {
        val parts = part("""{"type":"dot","r":3}""")
        val json = """
            {"v":1,"macros":{"m":[{"type":"use","use":"part:rain"}]},
             "scene":[{"type":"use","use":"m"}]}
        """.trimIndent()
        val out = HudDsl.materializeParts(json, parts)
        assertFalse(out.contains("part:"))
        val scene = HudDsl.parse(out) // 零 parts 可解析 = 眼镜端零感知
        assertEquals(1, scene.elements.size)
    }

    @Test
    fun `物化收集传递闭包与循环引用不死循环`() {
        val parts = mapOf(
            "a" to JSONArray("""[{"type":"use","use":"part:b"}]"""),
            "b" to JSONArray("""[{"type":"dot","r":3},{"type":"use","use":"part:a"}]"""),
        )
        val json = """{"v":1,"scene":[{"type":"use","use":"part:a"}]}"""
        val out = HudDsl.materializeParts(json, parts) // 终止性即断言（parse 会在深度护栏拒绝循环）
        assertTrue(out.contains(HudDsl.PART_MACRO_PREFIX + "a"))
        assertTrue(out.contains(HudDsl.PART_MACRO_PREFIX + "b"))
    }

    @Test
    fun `物化长度护栏——部件体膨胀超限拒绝`() {
        // 部件体 250 个 polygon（顶点坐标 999 拉长字面量；原始 JSON 极小，
        // 物化后 ≈37K > 32K——眼镜端同一护栏会拒，源头先说清；2026-10-30 护栏 16K→32K 后加大部件体）
        val pts = (0 until 16).joinToString(" ") { "999,999" }
        val body = JSONArray(
            (0 until 250).map {
                JSONObject("""{"type":"polygon","pts":"$pts"}""")
            },
        )
        val parts = mapOf("big" to body)
        val json = """{"v":1,"scene":[{"type":"use","use":"part:big"}]}"""
        // 先确认部件本身合法（250 元素 = 展开上限内）
        parse(json, parts)
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.materializeParts(json, parts)
        }
    }

    @Test
    fun `物化未知部件拒绝`() {
        val json = """{"v":1,"scene":[{"type":"use","use":"part:nope"}]}"""
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.materializeParts(json, emptyMap())
        }
    }

    // ── 3. validatePart 定义级校验 ──

    @Test
    fun `validatePart 名字非法与空数组拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.validatePart("Rain9", JSONArray("""[{"type":"dot","r":3}]"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.validatePart("rain", JSONArray("[]"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.validatePart("rain", JSONArray("""[42]"""))
        }
    }

    @Test
    fun `validatePart 接受带缺省参数的定义且 p 引用上限与宏一致`() {
        HudDsl.validatePart("rain", JSONArray("""[{"type":"dot","r":3,"x":"p.x|32"}]"""))
        // 引用超限（MAX_MACRO_PARAM_REFS=12）：13 个数值字段各带一个 p.* 引用
        val fields = listOf("x", "y", "x2", "y2", "r", "rx", "ry", "w", "h", "opacity", "size", "start", "sweep")
            .joinToString(",") { """"$it":"p.v$it|0"""" }
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.validatePart("rain", JSONArray("""[{"type":"dot",$fields}]"""))
        }
    }
}
