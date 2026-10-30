package com.rokidlab.phone.glasses

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3 表达力扩展行为测试（2026-10-30 三批）：
 * anim.ease 缓动 / text.arcR 弧排 / image.rot 自转 / frames 帧序列 / font 自定义字体。
 * 渲染端行为由 PARSE-SYNC(ease)/(arctext) 门禁保证双端一致，此处测解析面契约。
 */
class HudV3Test {

    private fun parse(json: String): HudDsl.Scene = HudDsl.parse(json)

    private fun el(scene: HudDsl.Scene, idx: Int = 0): HudDsl.El = scene.elements[idx]

    // ── 1. anim.ease ──

    @Test
    fun `ease 合法值通过且写入 Anim`() {
        val s = parse("""{"v":1,"scene":[{"type":"dot","r":3,"anim":{"type":"pulse","ease":"out"}}]}""")
        assertEquals("out", el(s).anims.single().ease)
        // 缺省 = linear（历史行为零变化）
        val s2 = parse("""{"v":1,"scene":[{"type":"dot","r":3,"anim":{"type":"pulse"}}]}""")
        assertEquals("linear", el(s2).anims.single().ease)
    }

    @Test
    fun `ease 未知值拒绝`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"dot","r":3,"anim":{"type":"pulse","ease":"snap"}}]}""")
        }
        assertTrue(e.message!!.contains("linear/in/out/inout/back"))
    }

    @Test
    fun `ease 流动动画一律拒绝`() {
        for (t in listOf("fall", "marquee", "dashFlow")) {
            val json = when (t) {
                "fall" -> """{"type":"dot","r":3,"anim":{"type":"fall","ease":"out"}}"""
                "marquee" -> """{"type":"text","content":"hi","x":0,"y":0,"anim":{"type":"marquee","ease":"out"}}"""
                else -> """{"type":"circle","r":10,"dash":[4,3],"anim":{"type":"dashFlow","ease":"out"}}"""
            }
            assertThrows("flow anim $t should reject ease", IllegalArgumentException::class.java) {
                parse("""{"v":1,"scene":[$json]}""")
            }
        }
    }

    @Test
    fun `ease 旋转类须配 once`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"rect","w":10,"h":10,"anim":{"type":"spin","ease":"back"}}]}""")
        }
        // 配了 once 通过
        val s = parse(
            """{"v":1,"scene":[{"type":"rect","w":10,"h":10,"anim":{"type":"spin","ease":"back","once":true}}]}""",
        )
        assertEquals("back", el(s).anims.single().ease)
        assertTrue(el(s).anims.single().once)
    }

    @Test
    fun `ease 可被宏参数化`() {
        val s = parse(
            """{"v":1,"macros":{"m":[{"type":"dot","r":3,"anim":{"type":"pulse","ease":"p.e|out"}}]}, """ +
                "\"scene\":[{\"type\":\"use\",\"use\":\"m\",\"p\":{\"e\":\"inout\"}}]}",
        )
        assertEquals("inout", el(s).anims.single().ease)
    }

    // ── 2. text.arcR 弧排 ──

    @Test
    fun `arcR 合法值通过`() {
        val s = parse("""{"v":1,"scene":[{"type":"text","content":"ABC","x":0,"y":0,"arcR":80}]}""")
        assertEquals(80f, el(s).arcR, 0.001f)
        // 底弧（负值）
        val s2 = parse("""{"v":1,"scene":[{"type":"text","content":"ABC","x":0,"y":0,"arcR":-80}]}""")
        assertEquals(-80f, el(s2).arcR, 0.001f)
    }

    @Test
    fun `arcR 半径过小与互斥拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"text","content":"A","x":0,"y":0,"arcR":10}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"text","content":"A","x":0,"y":0,"arcR":60,"dir":"down"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"text","content":"A","x":0,"y":0,"arcR":60,"anim":{"type":"marquee"}}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"text","content":"A","x":0,"y":0,"arcR":60,"anim":{"type":"fall"}}]}""")
        }
    }

    // ── 3. image.rot 自转 ──

    @Test
    fun `image rot 通过并钳制`() {
        val s = parse("""{"v":1,"scene":[{"type":"image","id":"a","w":40,"h":40,"rot":45}]}""")
        assertEquals(45f, el(s).imgRot, 0.001f)
        // 超界钳到 ±360
        val s2 = parse("""{"v":1,"scene":[{"type":"image","id":"a","w":40,"h":40,"rot":400}]}""")
        assertEquals(360f, el(s2).imgRot, 0.001f)
    }

    // ── 4. frames 帧序列 ──

    @Test
    fun `frames 合法通过且 frameMs 钳制`() {
        val s = parse(
            """{"v":1,"scene":[{"type":"image","frames":["a","b","c"],"w":40,"h":40,"frameMs":120}]}""",
        )
        assertEquals(listOf("a", "b", "c"), el(s).frames)
        assertEquals(120f, el(s).frameMs, 0.001f)
        // frameMs 超界钳制
        val s2 = parse("""{"v":1,"scene":[{"type":"image","frames":["a","b"],"w":40,"h":40,"frameMs":10}]}""")
        assertEquals(60f, el(s2).frameMs, 0.001f)
    }

    @Test
    fun `frames 数量与互斥拒绝`() {
        // 1 帧拒
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"image","frames":["a"],"w":40,"h":40}]}""")
        }
        // 5 帧拒
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"image","frames":["a","b","c","d","e"],"w":40,"h":40}]}""")
        }
        // 与 id 同现拒
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"image","id":"a","frames":["a","b"],"w":40,"h":40}]}""")
        }
        // frameMs 无 frames 拒
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"image","id":"a","w":40,"h":40,"frameMs":250}]}""")
        }
    }

    @Test
    fun `不同资源 id 总数超 4 拒绝`() {
        // 2 个 frames 元素 × 3 帧各 = 6 个不同 id > 4（元素数 2 ≤ 4 但驻留 id 超）
        val json = """{"v":1,"scene":[""" +
            """{"type":"image","frames":["a","b","c"],"w":40,"h":40},""" +
            """{"type":"image","frames":["d","e","f"],"w":40,"h":40}]}"""
        assertThrows(IllegalArgumentException::class.java) { parse(json) }
        // 复用 id 不超：2 个 frames 元素共享同 3 id
        val ok = """{"v":1,"scene":[""" +
            """{"type":"image","frames":["a","b","c"],"w":40,"h":40},""" +
            """{"type":"image","frames":["a","b","c"],"w":40,"h":40}]}"""
        parse(ok)
    }

    // ── 5. font 自定义字体 ──

    @Test
    fun `font 自定义引用通过且名字非法拒绝`() {
        val s = parse("""{"v":1,"scene":[{"type":"text","content":"hi","x":0,"y":0,"font":"font:zcool_kuaile"}]}""")
        assertEquals("font:zcool_kuaile", el(s).font)
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"text","content":"hi","x":0,"y":0,"font":"font:Bad"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"v":1,"scene":[{"type":"text","content":"hi","x":0,"y":0,"font":"serif"}]}""")
        }
    }
}
