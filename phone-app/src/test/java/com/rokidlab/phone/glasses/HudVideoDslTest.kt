package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HUD DSL `video` 元素解析契约（2026-11-25 新增元素）。
 *
 * 锁定契约（docs/hud-dsl.md video 章节）：
 *  1. id 必填 = hud_video 登记返回的资源 id；w/h 必填（显示尺寸）；
 *  2. x,y = 框中心相对区域中心的偏移（与 image 同语义，缺省 0,0 即居中）；
 *  3. loop 缺省 true（桌宠 idle/busy 循环）；speed 缺省 1，钳 0.25–4；
 *  4. mask/blend 与 image 同语义；rot 同 image（绕框中心自转）；
 *  5. 护栏：单场景 video 元素 ≤ [HudDsl.MAX_VIDEOS]，不同 videoId 数也 ≤ MAX_VIDEOS。
 *
 * 两端同源：眼镜端 RokidLink HudOverlayController 的 video 解析分支为逐行镜像，
 * 该模块无解析单测，靠本文件锁定契约 + 双端注释互指。
 *
 * ⚠️ 辅助 parse(el) 接收**裸元素**（自行包 {"v":1,"scene":[...]}）；
 *   传整份场景文档会双层嵌套（scene[0]=root ⇒「元素缺 type」，2026-11-26 实踩）。
 */
class HudVideoDslTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    @Test
    fun `video 基本解析 id w h 必填且缺省居中`() {
        val el = parse("""{"type":"video","id":"vid1","w":190,"h":120}""").elements.single()
        assertEquals("vid1", el.videoId)
        assertEquals(190f, el.w, 0.01f)
        assertEquals(120f, el.h, 0.01f)
        assertEquals(240f, el.x, 0.01f) // full 区域中心（240+0）
        assertEquals(320f, el.y, 0.01f)
        assertTrue(el.videoLoop) // 缺省循环：桌宠 idle/busy 要循环
        assertEquals(1f, el.videoSpeed, 0.01f)
    }

    @Test
    fun `video loop false 与 speed 变速可显式设置且 speed 被钳制`() {
        val el = parse(
            """{"type":"video","id":"vid2","w":100,"h":80,"loop":false,"speed":10}"""
        ).elements.single()
        assertTrue(!el.videoLoop)
        assertEquals(4f, el.videoSpeed, 0.01f) // 钳到上限 4
        val slow = parse(
            """{"type":"video","id":"vid2","w":100,"h":80,"speed":0.1}"""
        ).elements.single()
        assertEquals(0.25f, slow.videoSpeed, 0.01f) // 钳到下限 0.25
    }

    @Test
    fun `video x y 中心偏移可定位`() {
        val el = parse("""{"type":"video","id":"vid1","w":100,"h":80,"x":-60,"y":40}""").elements.single()
        assertEquals(180f, el.x, 0.01f) // 240-60
        assertEquals(360f, el.y, 0.01f) // 320+40
    }

    @Test
    fun `video 缺 id 或缺 w h 必须拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse("""{"v":1,"scene":[{"type":"video","w":100,"h":80}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse("""{"v":1,"scene":[{"type":"video","id":"vid1","h":80}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse("""{"v":1,"scene":[{"type":"video","id":"vid1","w":100}]}""")
        }
    }

    @Test
    fun `video 支持 mask blend rot 且非法值拒绝`() {
        val el = parse(
            """{"type":"video","id":"vid1","w":100,"h":80,"mask":"round","blend":"screen","rot":90}"""
        ).elements.single()
        assertEquals("round", el.mask)
        assertEquals("screen", el.blend)
        assertEquals(90f, el.imgRot, 0.01f)
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"video","id":"vid1","w":100,"h":80,"mask":"star"}""")
        }
    }

    @Test
    fun `video 元素过多必须拒绝（上限 2）`() {
        val three = (1..3).joinToString(",") {
            """{"type":"video","id":"vid$it","w":100,"h":80}"""
        }
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse("""{"v":1,"scene":[$three]}""")
        }
    }

    @Test
    fun `video 两个不同资源 id 恰好合法（上限边界）`() {
        val two = parse(
            """{"type":"video","id":"vid1","w":100,"h":80,"x":-60},{"type":"video","id":"vid2","w":100,"h":80,"x":60}"""
        )
        assertEquals(2, two.elements.size)
        assertTrue(two.elements.all { it.type == "video" })
        assertEquals(setOf("vid1", "vid2"), two.elements.mapNotNull { it.videoId }.toSet())
    }
}
