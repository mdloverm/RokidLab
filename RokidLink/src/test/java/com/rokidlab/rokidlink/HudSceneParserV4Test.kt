package com.rokidlab.rokidlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 眼镜端 v4 语法解析回归（2026-12-04）。
 *
 * 存在的理由：`HudOverlayController.HudSceneParser` 是与玻璃主题引擎、手机端 HudDsl
 * **并列的第三份独立实现**。v4 语法（group/window/anim.loop/fall.dir/sway/p.r）此前
 * 只在另外两份实现里，眼镜端遇到就 `throw IllegalArgumentException("未知元素类型 group")`
 * ——整个场景被拒，屏幕一片空白。两端语义漂移只在「真机下发」这一最贵的环节暴露。
 *
 * 这些用例把真实 showcase 资产当输入，钉住三件事：
 *  1. 大场景（norse2 约 107KB）能过 131072 字符护栏
 *  2. group 展开后被识别（grpAnims 非空 = 走了组渲染通道）
 *  3. sway 多实例被保留（双鸦各 2 个 = 4 个实例）
 *
 * ⚠️ 这里只验**解析**不验渲染：渲染是 Canvas 绘制，纯 JVM 单测没有 Surface。
 */
class HudSceneParserV4Test {

    private fun asset(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("hud/$name")) {
            "测试资源缺失：hud/$name"
        }.bufferedReader().readText()

    @Test
    fun `norse2 精细资产在眼镜端可解析（group + sway + 大场景）`() {
        val json = asset("norse2.json")
        val stats = HudOverlayController.parseStatsForTest(json)

        // group children 数从资产动态读（不硬编码：符文环拆块数随 epsilon/fit 变化）
        val root = org.json.JSONObject(json).getJSONArray("scene")
        var expectedGroupEls = 0
        for (i in 0 until root.length()) {
            val el = root.optJSONObject(i) ?: continue
            if (el.optString("type") == "group") {
                expectedGroupEls += el.optJSONArray("children")?.length() ?: 0
            }
        }
        assertTrue("资产里应有 group", expectedGroupEls > 0)
        assertEquals(
            "group 的 children 应全部展开且都带组上下文",
            expectedGroupEls,
            stats.getValue("groupElements"),
        )

        // sway 多实例：双鸦各 2 → 4（唯一豁免「同类型重复」禁令的动画）
        assertEquals("sway 实例数（双鸦各 2）", 4, stats.getValue("sway"))

        // 展开后元素数应远大于顶层（背景分块 + 组展开）
        assertTrue(
            "展开元素数 ${stats.getValue("elements")} 应 > 40",
            stats.getValue("elements") > 40,
        )
    }

    @Test
    fun `wl_unified 纯 v3 资产在眼镜端可解析且无 v4 语法`() {
        val stats = HudOverlayController.parseStatsForTest(asset("wl_unified.json"))
        assertTrue("应有元素", stats.getValue("elements") > 0)
        assertEquals("纯 v3 不该有 group", 0, stats.getValue("groupElements"))
        assertEquals("纯 v3 不该有 sway", 0, stats.getValue("sway"))
    }

    @Test
    fun `v4 单特性逐项识别`() {
        // window：元素只在 [2,5) 秒可见
        val win = """{"v":1,"scene":[{"type":"circle","x":0,"y":0,"r":10,"window":[2,5]}]}"""
        assertEquals("window 应被识别", 1, HudOverlayController.parseStatsForTest(win).getValue("window"))

        // anim.loop：播 3 周期后冻结
        val loop = """{"v":1,"scene":[{"type":"circle","x":0,"y":0,"r":10,
            "anim":{"type":"pulse","period":2,"loop":3}}]}"""
        assertEquals("loop 应被识别", 1, HudOverlayController.parseStatsForTest(loop).getValue("loopAnims"))

        // fall.dir：非缺省 90 才算识别到
        val dir = """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,
            "anim":{"type":"fall","period":8,"dir":0}}]}"""
        assertEquals("fall.dir=0 应被识别", 1, HudOverlayController.parseStatsForTest(dir).getValue("dirAnims"))

        // sway 单实例
        val sway = """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,
            "anim":{"type":"sway","period":6,"dx":20}}]}"""
        assertEquals("sway 应被识别", 1, HudOverlayController.parseStatsForTest(sway).getValue("sway"))
    }

    @Test
    fun `v4 非法输入按 fail-closed 拒绝`() {
        val bad = listOf(
            "sway 全 0 振幅" to """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,
                "anim":{"type":"sway","period":6}}]}""",
            "group 嵌套 group" to """{"v":1,"scene":[{"type":"group","x":0,"y":0,
                "children":[{"type":"group","x":0,"y":0,"children":[{"type":"dot","x":0,"y":0,"r":1}]}]}]}""",
            "group 字段白名单外的字段" to """{"v":1,"scene":[{"type":"group","x":0,"y":0,"bogus":1,
                "children":[{"type":"dot","x":0,"y":0,"r":1}]}]}""",
            "group 级 fall 动画（元素级语义）" to """{"v":1,"scene":[{"type":"group","x":0,"y":0,
                "anim":{"type":"fall","period":4},
                "children":[{"type":"dot","x":0,"y":0,"r":1}]}]}""",
            "window 越界" to """{"v":1,"scene":[{"type":"circle","x":0,"y":0,"r":10,"window":[5,2]}]}""",
            "loop 与 once 同时给" to """{"v":1,"scene":[{"type":"circle","x":0,"y":0,"r":10,
                "anim":{"type":"pulse","period":2,"loop":2,"once":true}}]}""",
        )
        for ((label, json) in bad) {
            val threw = runCatching { HudOverlayController.parseStatsForTest(json) }.isFailure
            assertTrue("「$label」应被拒绝（fail-closed）", threw)
        }
    }
}
