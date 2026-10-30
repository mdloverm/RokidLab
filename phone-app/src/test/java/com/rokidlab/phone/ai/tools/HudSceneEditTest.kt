package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.glasses.HudDsl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * glass_hud action=edit 局部更新协议（2026-10-30「修改主题输出被截断」修复）。
 *
 * 根因：修改设计唯一途径是整段重传 scene；护栏放开到 32000 字符/256 元素后，
 * 大主题重传撞模型单轮输出上限，JSON 写到一半被截断（用户实测）。
 * edit 让模型只输出 ops（改动本身），[GlassHudToolProvider.applyEditOps] 在底稿上
 * 依序应用——本测试钉住 ops 语义与错误文案（错误原文回给模型自我修正）。
 *
 * ⚠️ 单测的 org.json 用 HashMap（键序无契约）：断言一律走语义（重新解析取值），
 * 不做字符串相等比较（工程纪律 §4，Android 真机保插入序、单测不保）。
 */
class HudSceneEditTest {

    /** 底稿：两个带 eid 的元素 + 一个无 eid 元素（index 定位仍可用） */
    private val base = """{"v":1,"bg":{"scanline":0.05},"scene":[
        {"type":"circle","eid":"moon","x":-60,"y":-120,"r":60,"opacity":0.8},
        {"type":"dot","x":10,"y":20,"r":3},
        {"type":"text","eid":"seal","content":"印","x":150,"y":200,"size":18}
    ]}"""

    private fun ops(vararg ops: JSONObject): JSONArray = JSONArray().apply { ops.forEach { put(it) } }

    private fun elementsOf(out: String): List<JSONObject> {
        val arr = JSONObject(out).getJSONArray("scene")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun byEid(out: String, eid: String): JSONObject? =
        elementsOf(out).firstOrNull { it.optString("eid") == eid }

    private fun apply(vararg ops: JSONObject): String =
        GlassHudToolProvider.applyEditOps(base, ops(*ops))

    // ── set ──────────────────────────────────────────────────

    @Test
    fun `set 按 eid 合并字段且保留其余字段`() {
        val out = apply(JSONObject("""{"op":"set","id":"moon","fields":{"opacity":0.5,"r":80}}"""))
        val moon = byEid(out, "moon") ?: throw AssertionError("编辑后找不到 eid=moon")
        assertEquals(0.5, moon.getDouble("opacity"), 1e-9)
        assertEquals(80, moon.getInt("r"))
        // 未触碰的字段原样保留
        assertEquals(-60, moon.getInt("x"))
        assertEquals("circle", moon.getString("type"))
        // 其余元素不受影响
        assertEquals("印", byEid(out, "seal")!!.getString("content"))
        assertEquals(3, elementsOf(out).size)
    }

    @Test
    fun `set 按 index 定位`() {
        val out = apply(JSONObject("""{"op":"set","index":1,"fields":{"r":9}}"""))
        val dot = elementsOf(out)[1]
        assertEquals("dot", dot.getString("type"))
        assertEquals(9, dot.getInt("r"))
    }

    @Test
    fun `set 字段值可为 expr 字符串`() {
        val out = apply(JSONObject("""{"op":"set","id":"moon","fields":{"opacity":"expr:0.3+0.2*sin(t)"}}"""))
        assertEquals("expr:0.3+0.2*sin(t)", byEid(out, "moon")!!.getString("opacity"))
    }

    // ── remove / insert / move ───────────────────────────────

    @Test
    fun `remove 按 eid 与按 index`() {
        val out = apply(JSONObject("""{"op":"remove","id":"moon"}"""))
        assertNull(byEid(out, "moon"))
        assertEquals(2, elementsOf(out).size)
        // index=1 是无 eid 的 dot；删掉后剩 moon 和 seal
        val out2 = apply(JSONObject("""{"op":"remove","index":1}"""))
        assertEquals(2, elementsOf(out2).size)
        assertEquals("印", byEid(out2, "seal")!!.getString("content"))
        assertEquals("circle", elementsOf(out2)[0].getString("type"))
    }

    @Test
    fun `insert 缺省追加到末尾`() {
        val out = apply(JSONObject("""{"op":"insert","element":{"type":"dot","eid":"new1","x":0,"y":0,"r":2}}"""))
        val els = elementsOf(out)
        assertEquals(4, els.size)
        assertEquals("new1", els.last().optString("eid"))
    }

    @Test
    fun `insert 指定下标插入到队首`() {
        val out = apply(
            JSONObject("""{"op":"insert","element":{"type":"dot","eid":"top","x":0,"y":0,"r":2},"index":0}"""),
        )
        assertEquals("top", elementsOf(out).first().optString("eid"))
        assertEquals(4, elementsOf(out).size)
    }

    @Test
    fun `move 调整 z 序`() {
        val out = apply(JSONObject("""{"op":"move","id":"seal","to":0}"""))
        val els = elementsOf(out)
        assertEquals("seal", els[0].optString("eid"))
        assertEquals("moon", els[1].optString("eid"))
        assertEquals("dot", els[2].getString("type"))
    }

    // ── bg ───────────────────────────────────────────────────

    @Test
    fun `bg 合并进已有 bg`() {
        val out = apply(JSONObject("""{"op":"bg","fields":{"grid":48,"scanline":0.1}}"""))
        val root = JSONObject(out)
        assertEquals(48, root.getJSONObject("bg").getInt("grid"))
        assertEquals(0.1, root.getJSONObject("bg").getDouble("scanline"), 1e-9)
    }

    @Test
    fun `bg 底稿无 bg 时创建`() {
        val bare = """{"v":1,"scene":[{"type":"dot","x":0,"y":0,"r":3}]}"""
        val out = GlassHudToolProvider.applyEditOps(
            bare,
            ops(JSONObject("""{"op":"bg","fields":{"grid":24}}""")),
        )
        assertEquals(24, JSONObject(out).getJSONObject("bg").getInt("grid"))
    }

    // ── 组合与解析闭环 ────────────────────────────────────────

    @Test
    fun `多操作依序应用`() {
        val out = apply(
            JSONObject("""{"op":"remove","id":"moon"}"""),
            JSONObject("""{"op":"set","index":0,"fields":{"r":9}}"""),
            JSONObject("""{"op":"insert","element":{"type":"dot","eid":"new2","x":1,"y":1,"r":2}}"""),
        )
        val els = elementsOf(out)
        assertEquals(3, els.size)
        assertEquals(9, els[0].getInt("r")) // 原 dot 变 index0 后被 set
        assertEquals("new2", els.last().optString("eid"))
    }

    @Test
    fun `编辑产物可被 HudDsl_parse 接受且元素数不变`() {
        val out = apply(JSONObject("""{"op":"set","id":"moon","fields":{"opacity":0.9}}"""))
        val scene = HudDsl.parse(out)
        assertEquals(3, scene.elements.size)
    }

    // ── 错误路径（文案回给模型自我修正）─────────────────────

    private fun expectError(vararg ops: JSONObject, contains: String) {
        try {
            GlassHudToolProvider.applyEditOps(base, ops(*ops))
            fail("应当抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue("错误文案应含「$contains」：${e.message}", e.message!!.contains(contains))
        }
    }

    @Test
    fun `eid 找不到时报错并提示改用 index`() {
        expectError(JSONObject("""{"op":"set","id":"不存在","fields":{"r":1}}"""), contains = "eid")
        expectError(JSONObject("""{"op":"remove","id":"ghost"}"""), contains = "index")
    }

    @Test
    fun `index 越界报错`() {
        expectError(JSONObject("""{"op":"set","index":3,"fields":{"r":1}}"""), contains = "越界")
        expectError(JSONObject("""{"op":"move","index":0,"to":99}"""), contains = "move.to")
        expectError(JSONObject("""{"op":"insert","element":{"type":"dot"},"index":99}"""), contains = "insert.index")
    }

    @Test
    fun `缺定位与未知 op 报错`() {
        expectError(JSONObject("""{"op":"set","fields":{"r":1}}"""), contains = "缺定位")
        expectError(JSONObject("""{"op":"放大","id":"moon"}"""), contains = "未知")
    }

    @Test
    fun `缺 fields 与空 ops 报错`() {
        expectError(JSONObject("""{"op":"set","id":"moon"}"""), contains = "fields")
        expectError(JSONObject("""{"op":"bg"}"""), contains = "fields")
        try {
            GlassHudToolProvider.applyEditOps(base, JSONArray())
            fail("空 ops 应当报错")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("至少要有一个"))
        }
    }

    @Test
    fun `坏底稿报错且不吞栈`() {
        try {
            GlassHudToolProvider.applyEditOps("{不是JSON", ops(JSONObject("""{"op":"bg","fields":{"grid":1}}""")))
            fail("坏底稿应当报错")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("JSON"))
        }
    }

    @Test
    fun `ops 超上限报错`() {
        val many = (0 until GlassHudToolProvider.MAX_EDIT_OPS + 1).map {
            JSONObject("""{"op":"bg","fields":{"grid":1}}""")
        }
        try {
            GlassHudToolProvider.applyEditOps(base, JSONArray(many))
            fail("超上限应当报错")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("过多"))
        }
    }

    // ── 元素索引表（load 附带，帮模型选目标）──────────────────────

    @Test
    fun `索引表逐元素一行且带下标与类型`() {
        val outline = GlassHudToolProvider.sceneOutline(base)
        val lines = outline.lines()
        assertEquals("一行一个元素", 3, lines.size)
        assertTrue("第一行应带下标 0 与类型", lines[0].startsWith("0 circle"))
        assertTrue("带 eid 要标出来（edit 优先用它定位）", lines[0].contains("eid=moon"))
        assertTrue(lines[1].startsWith("1 dot"))
        assertTrue("text 要显示 content 前几字便于识别", lines[2].contains("印"))
    }

    @Test
    fun `索引表对坏 DSL 与空场景给出可读说明`() {
        assertTrue(GlassHudToolProvider.sceneOutline("{坏").contains("无法解析"))
        assertTrue(GlassHudToolProvider.sceneOutline("""{"v":1,"scene":[]}""").contains("为空"))
        assertTrue(GlassHudToolProvider.sceneOutline("""{"v":1}""").contains("无 scene"))
    }

    @Test
    fun `索引表不泄整段 DSL`() {
        // 索引表是「选目标」用的摘要，不该把整段原文再抄一遍（否则等于没省 token）
        val outline = GlassHudToolProvider.sceneOutline(base)
        assertTrue("索引表不应超过原文长度", outline.length < base.length)
    }

    // ── 部件物化与 index 定位空间（不变式）───────────────────────

    /**
     * edit 的底稿是物化产物（`part:` → `__part_` 宏），而 load 返回给模型的是原文。
     * 两者**必须**保持 scene 数组同序同长，否则模型按 index 数出来的元素会落到别处，
     * 而且静默改错（不报错）——比报错难查得多。这条测试就是那个不变式的护栏：
     * 一旦将来有人在物化里做「展开内联」，这里立刻红。
     */
    @Test
    fun `部件物化不改变 scene 数组的长度与顺序`() {
        val partBody = JSONArray().apply {
            put(JSONObject("""{"type":"dot","x":0,"y":0,"r":2}"""))
            put(JSONObject("""{"type":"dot","x":4,"y":0,"r":2}"""))
        }
        val original = """{"v":1,"scene":[
            {"type":"circle","eid":"moon","x":0,"y":0,"r":40},
            {"type":"use","use":"part:twodots","x":10,"y":10},
            {"type":"text","eid":"seal","content":"印","x":0,"y":0,"size":18}
        ]}"""
        val mat = HudDsl.materializeParts(original, mapOf("twodots" to partBody))
        val before = JSONObject(original).getJSONArray("scene")
        val after = JSONObject(mat).getJSONArray("scene")
        assertEquals("物化后 scene 长度必须不变", before.length(), after.length())
        for (i in 0 until before.length()) {
            assertEquals(
                "第 $i 个元素的 type 必须不变（顺序不能改）",
                before.getJSONObject(i).getString("type"),
                after.getJSONObject(i).getString("type"),
            )
        }
        // use 值被改写成宏名，但位置不变
        assertEquals("__part_twodots", after.getJSONObject(1).getString("use"))
        // 于是 index 定位在两种写法上落到同一个元素
        val edited = GlassHudToolProvider.applyEditOps(
            mat,
            JSONArray().put(JSONObject("""{"op":"set","index":2,"fields":{"size":24}}""")),
        )
        assertEquals(24, JSONObject(edited).getJSONArray("scene").getJSONObject(2).getInt("size"))
    }
}
