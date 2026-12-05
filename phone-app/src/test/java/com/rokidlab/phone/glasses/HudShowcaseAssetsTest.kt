package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * showcase 资产可解析性回归（2026-12-04）。
 *
 * 存在的理由：`glass-theme` 里由外部工具链产出的精细资产（生图矢量化）此前**从未在
 * Lab 解析器上跑过**——只在玻璃主题项目的 Python 预览器里渲染过。两端语义一旦漂移
 * （如 sway 多实例、group children、131072 字符上限），资产在真机导入时才爆，
 * 而那时已经跨仓库、跨设备，定位成本极高。
 *
 * 这里把真实资产当测试样本，钉住三件事：
 *  1. 大场景能过 [HudDsl.MAX_JSON_CHARS] 护栏（131072；精细资产 100KB+ 是常态）
 *  2. `group` 展开正确（norse2 的符文环 = 3 个 children 的 path 组）
 *  3. `sway` 多实例不触发「同元素动画类型重复」——它是唯一豁免该禁令的类型
 *     （逐实例求和，dx/dy 异周期叠李萨如轨迹；双鸦各挂 2 个）
 */
class HudShowcaseAssetsTest {

    private fun asset(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("hud/$name")) {
            "测试资源缺失：hud/$name"
        }.bufferedReader().readText()

    @Test
    fun `norse2 精细资产可解析（group + sway 多实例 + 大场景）`() {
        val json = asset("norse2.json")
        assertTrue(
            "资产 ${json.length} 字符应在 131072 护栏内",
            json.length <= HudDsl.MAX_JSON_CHARS,
        )

        // 顶层元素数 vs 解析后元素数：group 会展开成 N 个 children
        val topLevel = org.json.JSONObject(json).getJSONArray("scene").length()
        val groupChildren = org.json.JSONObject(json).getJSONArray("scene").let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.takeIf { it.optString("type") == "group" }
                    ?.optJSONArray("children")?.length()
            }.sum()
        }
        val groupCount = org.json.JSONObject(json).getJSONArray("scene").let { arr ->
            (0 until arr.length()).count { arr.optJSONObject(it)?.optString("type") == "group" }
        }

        val scene = HudDsl.parse(json)

        // group 展开：每个 group 替换为其 children 数量
        assertEquals(
            "group 应完全展开（顶层 $topLevel，$groupCount 个 group / $groupChildren 个 children）",
            topLevel - groupCount + groupChildren,
            scene.elements.size,
        )

        // sway 多实例：双鸦各 2 个，合计 4
        val swayCount = scene.elements.sumOf { el -> el.anims.count { it.type == "sway" } }
        assertEquals("sway 实例数（双鸦各 2）", 4, swayCount)

        // 多实例求和语义：两个 sway 都保留且振幅各自独立（不是只留第一个）
        val raven = scene.elements.first { el -> el.anims.count { it.type == "sway" } == 2 }
        assertTrue("双实例 sway 必须都被保留（firstOrNull 只吃一个会丢轨迹）", raven.anims.size >= 2)

        // 护栏：元素/动画实例
        assertTrue(
            "元素 ${scene.elements.size} 应 <= ${HudDsl.MAX_ELEMENTS}",
            scene.elements.size <= HudDsl.MAX_ELEMENTS,
        )
        val animTotal = scene.elements.sumOf { it.anims.size }
        assertTrue(
            "动画实例 $animTotal 应 <= ${HudDsl.MAX_ANIMS}",
            animTotal <= HudDsl.MAX_ANIMS,
        )
    }

    @Test
    fun `wl_unified 纯 v3 资产可解析（眼镜兼容场景）`() {
        val json = asset("wl_unified.json")
        val scene = HudDsl.parse(json)
        assertTrue("应有元素展开", scene.elements.isNotEmpty())

        // 纯 v3 校准：不含 v4 语法（眼镜端不认识 group/sway/window）
        assertEquals("纯 v3 资产不应出现 group", 0, scene.elements.count { it.grpAnims.isNotEmpty() })
        assertEquals("纯 v3 资产不应出现 sway", 0,
            scene.elements.sumOf { el -> el.anims.count { it.type == "sway" } })
    }
}
