package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v4 实验语法单测（2026-12-04，仅 Lab 单端；docs/hud-dsl.md「v4 实验」节）。
 *
 * G1 group 组原语 + G2 时间窗 window / anim.loop 的**解析契约**（渲染语义为 Canvas 级，
 * 由预览/自查帧条真机验证）。⚠️ 眼镜端 HudOverlayController 未同步：含 v4 语法的场景
 * 下发眼镜会被拒绝——这些用例同时是 v4 定稿（M2 spec-first）时双端 conformance 的素材。
 */
class HudGroupWindowTest {

    // ── G1：group 展开与组上下文注入 ──

    @Test
    fun `group 展开为普通元素且子元素坐标相对组定位点`() {
        // full 中心=240,320；group x=80,y=-120 → 组定位点 (320,200)；
        // 子元素 dot x=10,y=5 → 绝对 (330,205)（= 组定位点 + 子偏移）
        val scene = HudDsl.parse(
            """{"v":1,"scene":[
                {"type":"group","x":80,"y":-120,"children":[
                    {"type":"dot","x":10,"y":5,"r":3}
                ]}
            ]}""",
        )
        assertEquals(1, scene.elements.size)
        val el = scene.elements[0]
        assertEquals("dot", el.type)
        assertEquals(330f, el.x, 0.01f)
        assertEquals(205f, el.y, 0.01f)
        // 组上下文缺省：无组动画/变换/窗
        assertTrue(el.grpAnims.isEmpty())
        assertEquals(1f, el.grpScale, 0.001f)
        assertEquals(0f, el.grpRot, 0.001f)
        assertTrue(el.winStart < 0f)
    }

    @Test
    fun `group 组级变换与动画注入到子元素`() {
        val scene = HudDsl.parse(
            """{"v":1,"scene":[
                {"type":"group","x":0,"y":0,"rot":30,"scale":1.5,"mirror":true,
                 "anim":[{"type":"spin","period":6},{"type":"pulse","period":4}],
                 "children":[
                    {"type":"dot","x":10,"y":0,"r":3},
                    {"type":"dot","x":-10,"y":0,"r":3}
                 ]}
            ]}""",
        )
        assertEquals(2, scene.elements.size)
        for (el in scene.elements) {
            assertEquals(30f, el.grpRot, 0.001f)
            assertEquals(1.5f, el.grpScale, 0.001f)
            assertTrue(el.grpMirror)
            assertEquals(2, el.grpAnims.size)
            assertEquals("spin", el.grpAnims[0].type)
            // 组锚点 = 组定位点（full 中心 + 0,0）
            assertEquals(240f, el.grpPivX, 0.01f)
            assertEquals(320f, el.grpPivY, 0.01f)
        }
        // 组动画随 hasAnim 为真（需要 ticker 驱动）
        assertTrue(scene.hasAnim)
    }

    @Test
    fun `group 动画白名单外类型定向拒绝`() {
        val json = """{"v":1,"scene":[{"type":"group","children":[
            {"type":"dot","x":0,"y":0,"r":2}
        ],"anim":{"type":"fall","speed":60}}]}"""
        try {
            HudDsl.parse(json)
            throw AssertionError("group.anim=fall 应被拒绝（元素级语义）")
        } catch (e: IllegalArgumentException) {
            val msg = e.message ?: ""
            assertTrue("拒绝消息应列出组级白名单：$msg", msg.contains("spin/orbit/scale/fade/pulse"))
        }
    }

    @Test
    fun `group 不支持嵌套 group`() {
        val json = """{"v":1,"scene":[{"type":"group","children":[
            {"type":"group","children":[{"type":"dot","x":0,"y":0,"r":2}]}
        ]}]}"""
        try {
            HudDsl.parse(json)
            throw AssertionError("嵌套 group 应被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue("拒绝消息应指向嵌套：${e.message}", (e.message ?: "").contains("嵌套"))
        }
    }

    @Test
    fun `group 未知字段定向报错`() {
        val json = """{"v":1,"scene":[{"type":"group","opacty":0.5,"children":[
            {"type":"dot","x":0,"y":0,"r":2}
        ]}]}"""
        try {
            HudDsl.parse(json)
            throw AssertionError("group 未知字段应被拒绝")
        } catch (e: IllegalArgumentException) {
            val msg = e.message ?: ""
            assertTrue("拒绝消息应点名拼错字段并列出可用清单：$msg", msg.contains("opacty"))
        }
    }

    @Test
    fun `group children 数量护栏`() {
        val dots = (1..17).joinToString(",") { """{"type":"dot","x":0,"y":0,"r":1}""" }
        val json = """{"v":1,"scene":[{"type":"group","children":[$dots]}]}"""
        try {
            HudDsl.parse(json)
            throw AssertionError("children 17 个应被拒绝（上限 ${HudDsl.MAX_GROUP_CHILDREN}）")
        } catch (e: IllegalArgumentException) {
            assertTrue("拒绝消息应指向数量：${e.message}", (e.message ?: "").contains("children"))
        }
    }

    @Test
    fun `group 内 use 宏照常可用（group 不占宏深度）`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"eye":[{"type":"circle","x":0,"y":0,"r":6},{"type":"dot","x":0,"y":0,"r":2}]},
                "scene":[
                {"type":"group","x":0,"y":-50,"children":[
                    {"type":"use","use":"eye","x":0,"y":0}
                ]}
            ]}""",
        )
        assertEquals(2, scene.elements.size)
        // 宏元素落在组定位点（full 中心 + 0,-50 = 240,270）
        assertEquals(240f, scene.elements[0].x, 0.01f)
        assertEquals(270f, scene.elements[0].y, 0.01f)
    }

    @Test
    fun `宏体内 group 照常展开（组在宏里可用）`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"bird":[{"type":"group","children":[
                    {"type":"polygon","x":0,"y":0,"r":5,"sides":3}
                ]}]},
                "scene":[{"type":"use","use":"bird","x":0,"y":0}]}""",
        )
        assertEquals(1, scene.elements.size)
        assertEquals("polygon", scene.elements[0].type)
    }

    // ── G2：window 时间窗 ──

    @Test
    fun `window 元素级解析与组级继承`() {
        val scene = HudDsl.parse(
            """{"v":1,"scene":[
                {"type":"dot","x":-100,"y":0,"r":3,"window":[1,4]},
                {"type":"group","x":100,"y":0,"window":[2,6],"children":[
                    {"type":"dot","x":0,"y":0,"r":3},
                    {"type":"dot","x":10,"y":0,"r":3,"window":[0,2.5]}
                ]}
            ]}""",
        )
        // 元素级 window 直接生效
        assertEquals(1f, scene.elements[0].winStart, 0.001f)
        assertEquals(4f, scene.elements[0].winEnd, 0.001f)
        // 组级 window 继承给无 window 的子元素
        assertEquals(2f, scene.elements[1].winStart, 0.001f)
        assertEquals(6f, scene.elements[1].winEnd, 0.001f)
        // 子元素自带 window 优先于组级
        assertEquals(0f, scene.elements[2].winStart, 0.001f)
        assertEquals(2.5f, scene.elements[2].winEnd, 0.001f)
        // 仅 window（无动画/expr）也需要 ticker
        assertTrue(scene.hasAnim)
    }

    @Test
    fun `window 校验拒绝非法区间`() {
        val cases = listOf(
            """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,"window":[3,3]}]}""", // t1==t0
            """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,"window":[5,2]}]}""", // 倒序
            """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,"window":[-1,4]}]}""", // 负起点
            """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,"window":[0,301]}]}""", // 超上限
        )
        for ((i, json) in cases.withIndex()) {
            try {
                HudDsl.parse(json)
                throw AssertionError("case $i 应被拒绝（0 ≤ t0 < t1 ≤ 300）")
            } catch (e: IllegalArgumentException) {
                assertTrue("拒绝消息应指向 window：${e.message}", (e.message ?: "").contains("window"))
            }
        }
    }

    // ── G2：anim.loop 循环次数 ──

    @Test
    fun `anim loop 合法值解析`() {
        // 第二个 dot 缺省 loop=0 无限循环
        val scene = HudDsl.parse(
            """{"v":1,"scene":[
                {"type":"dot","x":0,"y":0,"r":4,"anim":{"type":"pulse","period":1.5,"loop":3}},
                {"type":"dot","x":20,"y":0,"r":4,"anim":{"type":"pulse","period":2}}
            ]}""",
        )
        assertEquals(3, scene.elements[0].anims[0].loop)
        assertEquals(0, scene.elements[1].anims[0].loop)
    }

    @Test
    fun `anim loop 与 once 互斥`() {
        val json = """{"v":1,"scene":[
            {"type":"dot","x":0,"y":0,"r":2,"anim":{"type":"spin","period":2,"once":true,"loop":2}}
        ]}"""
        try {
            HudDsl.parse(json)
            throw AssertionError("loop 与 once 应互斥")
        } catch (e: IllegalArgumentException) {
            val msg = e.message ?: ""
            assertTrue("拒绝消息应说明等价关系：$msg", msg.contains("once"))
        }
    }

    @Test
    fun `anim loop 超上限拒绝`() {
        val json = """{"v":1,"scene":[
            {"type":"dot","x":0,"y":0,"r":2,"anim":{"type":"pulse","period":1,"loop":61}}
        ]}"""
        try {
            HudDsl.parse(json)
            throw AssertionError("loop=61 应被拒绝（上限 60）")
        } catch (e: IllegalArgumentException) {
            assertTrue("拒绝消息应指向 loop：${e.message}", (e.message ?: "").contains("loop"))
        }
    }

    @Test
    fun `静态场景 hasAnim 不受 v4 字段缺省值影响`() {
        // 无动画无窗无组的场景：hasAnim 必须仍为 false（不因新字段引入误报）
        val scene = HudDsl.parse("""{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":3}]}""")
        assertFalse(scene.hasAnim)
    }
}
