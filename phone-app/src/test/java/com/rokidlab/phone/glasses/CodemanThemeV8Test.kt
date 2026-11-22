package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.ZipFile

/**
 * 2026-11-20 代码人主题 v8（位图底图 + 矢量动效）：
 * v1-v7 用矢量 DSL 手绘还原 1024px 霓虹渐变原图全部失败——根因：DSL 只有 4 档墨色，
 * 表达不了像素级连续辉光。v8 改为 image 元素直接 drawBitmap 原图（眼镜端不降级），
 * 矢量只叠加「动」的部分（嘴部试管内均衡器竖条 / 眼部呼吸光晕 / 上眼睑眨眼线）。
 * 契约：底图在场景首位（最底层）、包内带 image_codeman.jpg、version=8 触发重导入、
 * 动态层 bind 口型求值正确、护栏内。
 */
class CodemanThemeV8Test {

    private fun openZip(): ZipFile = ZipFile(java.io.File("src/main/assets/hud_presets/codeman.hudtheme"))
    private fun loadSceneJson(): String = openZip().use { z ->
        z.getInputStream(z.getEntry("scene.json")).bufferedReader().readText()
    }

    @Test
    fun `随包主题：底图在首位且包内带 jpg 副本`() {
        openZip().use { z ->
            assertTrue("包内应有 image_codeman.jpg", z.getEntry("image_codeman.jpg") != null)
            val jpg = z.getInputStream(z.getEntry("image_codeman.jpg")).readBytes()
            assertTrue("底图非占位：JPEG SOI", jpg[0] == 0xFF.toByte() && jpg[1] == 0xD8.toByte())
            assertTrue("底图体积合理 < 120KB", jpg.size < 120 * 1024)
        }
        val scene = HudDsl.parse(loadSceneJson())
        assertEquals("7 元素", 7, scene.elements.size)
        assertEquals("底图在最底层（首位）", "image", scene.elements.first().type)
        assertEquals("codeman", (scene.elements.first() as HudDsl.El).imageId)
        assertEquals(1, scene.elements.count { it.type == "image" })
    }

    @Test
    fun `护栏内：bind ≤ 8、表达式 ≤ 48、动画 ≤ 48`() {
        val scene = HudDsl.parse(loadSceneJson())
        assertTrue("bind 元素数", scene.elements.count { it.bindKey != null } <= 8)
        assertTrue("expr 总数", scene.elements.sumOf { it.exprs.size } <= 48)
        assertTrue("anim 实例数", scene.elements.sumOf { it.anims.size } <= 48)
    }

    @Test
    fun `嘴部行为求值：试管内 3 根竖条随 mouth 从存根伸长`() {
        val scene = HudDsl.parse(loadSceneJson())
        val bars = scene.elements.filter { it.type == "rect" && it.bindKey == "mouth" && it.exprs.containsKey("h") }
        assertEquals(3, bars.size)
        val env = FloatArray(7)
        fun ev(el: HudDsl.El, key: String, v: Float): Float {
            env[6] = v; return HudExpr.eval(el.exprs[key]!!, env)
        }
        assertEquals(1f, ev(bars[0], "h", 0f), 1e-3f)   // 闭嘴 = 1px 存根
        assertTrue("满口伸长 > 40px", ev(bars[0], "h", 100f) > 40f)
        // 顶端固定：y = 202.3 + (1+v*44.4/100)/2（不引用 env.h——那个是 zone 高 640 不是元素高）
        assertEquals(202.3f + 1f / 2, ev(bars[0], "y", 0f), 1e-2f)
        assertEquals(202.3f + ev(bars[0], "h", 100f) / 2, ev(bars[0], "y", 100f), 1e-2f)
        // 解析后 El.x = zone 绝对坐标（中心原点 +240）；竖条应在脸部中线附近
        assertTrue("竖条在中线附近: ${bars.map { it.x }}", bars.all { it.x > 225f && it.x < 260f })
    }

    @Test
    fun `眼部呼吸光晕就位、越界 glow 钳 0到12`() {
        val scene = HudDsl.parse(loadSceneJson())
        val glowing = scene.elements.filter { it.glow > 0f }
        assertTrue("双眼+额头光晕 ≥ 3", glowing.size >= 3)
        val el = HudDsl.parse("""{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2,"glow":99}]}""").elements.single()
        assertEquals(12f, el.glow, 1e-3f)
        val off = HudDsl.parse("""{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":2}]}""").elements.single()
        assertEquals(0f, off.glow, 1e-3f)
    }

    @Test
    fun `安装器版本提取：从 zip 包内读 manifest version=8`() {
        val bytes = java.io.File("src/main/assets/hud_presets/codeman.hudtheme").readBytes()
        assertEquals(8, HudPresetInstaller.readVersionFromZip(bytes))
    }

    @Test
    fun `安装器版本提取：垃圾字节兜底返回 1`() {
        assertEquals(1, HudPresetInstaller.readVersionFromZip("not a zip".toByteArray()))
    }
}
