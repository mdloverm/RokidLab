package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 生成式 HUD：text 原子 + bind 数据绑定护栏（docs/hud-dsl.md「数据绑定」）。
 *
 * 锁定契约：
 *  1. text：content/bind 必有其一；内容 ≤20 字符；content/size/align 仅 text 支持；
 *  2. bind.key 只认白名单；as 按元素类型推断（arc→sweep / dot→count / text→text / 其他→enum）；
 *  3. as ↔ 元素类型 ↔ key 类型三方校验（sweep/count←percent、enum←enum、text←任意）；
 *  4. 单场景 bind 元素 ≤ 8；
 *  5. HudBind 解释纯函数：percent→"NN%"、timer 本地走秒、enum→ON/OFF、IDLE/BUSY，无数据"--"；
 *  5b. bindOn v2：两段 enum 相等 + 三段 "数值键:op:值" 阈值比较（matchOn 纯函数；无数据/非数值→隐藏）；
 *  6. AiChannel hud_data 编解码 roundtrip + 坏载荷整体拒绝。
 */
class HudBindDslTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    // ── text 原子 ──

    @Test
    fun `text 带 content 可解析`() {
        val scene = parse("""{"type":"text","zone":"C","x":34,"y":600,"content":"ONLINE"}""")
        assertEquals("text", scene.elements.single().type)
    }

    @Test
    fun `text 缺 content 与 bind 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10}""")
        }
    }

    @Test
    fun `text 内容超 20 字符拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"content":"123456789012345678901"}""")
        }
        parse("""{"type":"text","x":10,"y":10,"content":"12345678901234567890"}""")
    }

    @Test
    fun `content 字段仅 text 支持`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":5,"content":"x"}""")
        }
    }

    // ── bind 解析护栏 ──

    @Test
    fun `bind key 不在白名单拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"battery_car"}}""")
        }
    }

    @Test
    fun `bind as 按元素类型推断`() {
        val arc = parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"battery_phone"}}""").elements.single()
        assertEquals("battery_phone", arc.bindKey)
        assertEquals("sweep", arc.bindAs)
        val dot = parse("""{"type":"dot","x":10,"y":10,"bind":{"key":"battery_phone"}}""").elements.single()
        assertEquals("count", dot.bindAs)
        val txt = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"timer"}}""").elements.single()
        assertEquals("text", txt.bindAs)
        // 未知类型 → enum
        val ring = parse("""{"type":"circle","x":10,"y":10,"r":20,"bind":{"key":"link"}}""").elements.single()
        assertEquals("enum", ring.bindAs)
    }

    @Test
    fun `bind as sweep 仅 arc`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bind":{"key":"battery_phone","as":"sweep"}}""")
        }
    }

    @Test
    fun `bind as count 仅 dot`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"battery_phone","as":"count"}}""")
        }
    }

    @Test
    fun `bind as text 仅 text 元素（by design，探针 P11 结论更正）`() {
        // 2026-12-04 探针 P11 曾把「rect 不支持 as:text」记为缺口；核实为刻意白名单：
        // 文本替换对无文本内容的元素无语义，形态映射按元素族收窄是有意设计。
        // 钉住：拒绝 + 报错列出全部可用形态（错误消息即说明书）。
        val e = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":40,"h":20,"bind":{"key":"ext.mood","as":"text"}}""")
        }
        assertTrue("报错应列出可选形态：${e.message}", e.message!!.contains("enum→任意图形"))
    }

    @Test
    fun `bind as sweep 拒绝 enum 键`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"link","as":"sweep"}}""")
        }
    }

    @Test
    fun `bind as enum 拒绝 percent 键`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bind":{"key":"battery_phone","as":"enum"}}""")
        }
    }

    @Test
    fun `bind as 未知值拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"battery_phone","as":"color"}}""")
        }
    }

    @Test
    fun `bind 弧可省略静态 sweep`() {
        // sweep=0 的 bind 弧合法（静态值不再必需）
        parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"battery_phone"}}""")
    }

    @Test
    fun `bind 元素单场景上限 8`() {
        fun scene(n: Int): String = (1..n).joinToString(",") {
            """{"type":"dot","x":10,"y":$it,"bind":{"key":"battery_phone","as":"count"}}"""
        }.let { """{"v":1,"scene":[$it]}""" }
        assertThrows(IllegalArgumentException::class.java) { HudDsl.parse(scene(9)) }
        HudDsl.parse(scene(8))
    }

    @Test
    fun `bind count 点阵容量按区域右缘算`() {
        val el = parse("""{"type":"dot","x":10,"y":10,"bind":{"key":"battery_phone"}}""").elements.single()
        assertEquals("count", el.bindAs)
        // full 区右缘 480；x=10 是中心原点偏移 ⇒ 画布 250；step 默认 48 → 容量 (480-250)/48 = 4
        assertEquals(4, el.maxDots)
    }

    // ── HudBind 取值解释 ──

    @Test
    fun `displayText percent`() {
        assertEquals("87%", HudDsl.HudBind.displayText("battery_phone", "87.0", 0, 0))
        assertEquals("0%", HudDsl.HudBind.displayText("battery_phone", "-5", 0, 0))
        assertEquals("100%", HudDsl.HudBind.displayText("battery_phone", "120", 0, 0))
    }

    @Test
    fun `displayText timer 本地走秒且停在 0`() {
        // 剩余 65s，锚点后 5s → 01:00
        assertEquals("01:00", HudDsl.HudBind.displayText("timer", "65", 10_000, 15_000))
        assertEquals("00:00", HudDsl.HudBind.displayText("timer", "65", 10_000, 100_000))
    }

    @Test
    fun `displayText enum`() {
        assertEquals("ON", HudDsl.HudBind.displayText("link", "connected", 0, 0))
        assertEquals("OFF", HudDsl.HudBind.displayText("link", "disconnected", 0, 0))
        assertEquals("BUSY", HudDsl.HudBind.displayText("ai_state", "busy", 0, 0))
        assertEquals("IDLE", HudDsl.HudBind.displayText("ai_state", "idle", 0, 0))
    }

    @Test
    fun `displayText 无数据一律 --`() {
        assertEquals("--", HudDsl.HudBind.displayText("battery_phone", null, 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("battery_phone", "", 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("battery_phone", "abc", 0, 0))
    }

    @Test
    fun `numeric 仅数值键可解析`() {
        assertEquals(87.0, HudDsl.HudBind.numeric("battery_phone", "87")!!, 1e-9)
        assertEquals(65.0, HudDsl.HudBind.numeric("timer", "65")!!, 1e-9)
        assertNull(HudDsl.HudBind.numeric("link", "connected"))
        assertNull(HudDsl.HudBind.numeric("battery_phone", null))
    }

    @Test
    fun `isOn 枚举映射`() {
        assertEquals(true, HudDsl.HudBind.isOn("link", "connected"))
        assertEquals(false, HudDsl.HudBind.isOn("link", "disconnected"))
        assertEquals(false, HudDsl.HudBind.isOn("ai_state", "idle"))
        assertNull(HudDsl.HudBind.isOn("battery_phone", "80"))
        assertNull(HudDsl.HudBind.isOn("link", null))
    }

    // ── AiChannel hud_data 编解码 ──

    @Test
    fun `hud_data roundtrip 无损`() {
        val entries = listOf("battery_phone" to "87", "link" to "connected")
        val fields = AiChannel.encodeHudData(entries)
        assertEquals(
            listOf(AiChannel.CMD_HUD_DATA, AiChannel.SCHEMA_VERSION.toString(), "2", "battery_phone", "87", "link", "connected"),
            fields,
        )
        assertEquals(entries.toMap(), AiChannel.decodeHudData(fields))
    }

    @Test
    fun `hud_data 坏载荷整体拒绝`() {
        val fields = AiChannel.encodeHudData(listOf("a" to "1"))
        assertNull(AiChannel.decodeHudData(emptyList()))
        assertNull(AiChannel.decodeHudData(listOf("wrong", "1", "1", "a", "1")))
        assertNull(AiChannel.decodeHudData(fields.dropLast(1))) // 字段数不足
        // 空 key 跳过、value 允许空串（清数据语义）
        assertEquals(mapOf("a" to ""), AiChannel.decodeHudData(listOf(AiChannel.CMD_HUD_DATA, "1", "2", "", "x", "a", "")))
    }

    // ── Scene.hasTickingBind ──

    @Test
    fun `hasTickingBind 仅走秒键置真`() {
        val timer = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"timer"}}""")
        org.junit.Assert.assertTrue(timer.hasTickingBind)
        org.junit.Assert.assertFalse(timer.hasAnim)
        val calendar = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"calendar_next"}}""")
        org.junit.Assert.assertTrue(calendar.hasTickingBind)
        val no = parse("""{"type":"text","x":10,"y":10,"content":"X"}""")
        org.junit.Assert.assertFalse(no.hasTickingBind)
        // unread 不走秒
        val unread = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"unread"}}""")
        org.junit.Assert.assertFalse(unread.hasTickingBind)
    }

    // ── 第二批数据键：calendar_next / unread / tool_result ──

    @Test
    fun `新 number 键 as=text 可绑定`() {
        val cal = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"calendar_next"}}""").elements.single()
        assertEquals("calendar_next", cal.bindKey)
        assertEquals("text", cal.bindAs)
        val unread = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"unread"}}""").elements.single()
        assertEquals("unread", unread.bindKey)
    }

    @Test
    fun `tool_result text 键仅 as=text`() {
        val ok = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"tool_result"}}""").elements.single()
        assertEquals("tool_result", ok.bindKey)
        assertEquals("text", ok.bindAs)
        // sweep/count ← percent、enum ← enum：text 类键一律拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"tool_result","as":"sweep"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bind":{"key":"tool_result","as":"enum"}}""")
        }
    }

    @Test
    fun `displayText calendar_next 本地走秒`() {
        // 剩余 2700s（45min），锚点后 0s → 45m
        assertEquals("45m", HudDsl.HudBind.displayText("calendar_next", "2700", 0, 0))
        // 锚点后 60s → 44m
        assertEquals("44m", HudDsl.HudBind.displayText("calendar_next", "2700", 0, 60_000))
        // ≥1h → 1h05（3900s）
        assertEquals("1h05", HudDsl.HudBind.displayText("calendar_next", "3900", 0, 0))
        // 走到 0 停住
        assertEquals("0m", HudDsl.HudBind.displayText("calendar_next", "30", 0, 60_000))
    }

    @Test
    fun `displayText unread 与 tool_result`() {
        assertEquals("3", HudDsl.HudBind.displayText("unread", "3", 0, 0))
        assertEquals("0", HudDsl.HudBind.displayText("unread", "0", 0, 0))
        assertEquals("READY", HudDsl.HudBind.displayText("tool_result", "READY", 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("tool_result", "", 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("unread", "abc", 0, 0))
    }

    @Test
    fun `numeric 覆盖新 number 键`() {
        assertEquals(2700.0, HudDsl.HudBind.numeric("calendar_next", "2700")!!, 1e-9)
        assertEquals(3.0, HudDsl.HudBind.numeric("unread", "3")!!, 1e-9)
        assertNull(HudDsl.HudBind.numeric("tool_result", "READY"))
        assertNull(HudDsl.HudBind.isOn("tool_result", "READY"))
    }

    // ── 动画 v1.1：组合动画 / scale / glow / dashFlow / phase ──

    @Test
    fun `anim 单对象兼容解析`() {
        val el = parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"spin","period":8}}""").elements.single()
        assertEquals(1, el.anims.size)
        assertEquals("spin", el.anims[0].type)
        assertEquals(8f, el.anims[0].period, 1e-6f)
    }

    @Test
    fun `anim 数组组合动画可解析且 hasAnim 置真`() {
        val scene = parse(
            """{"type":"circle","x":10,"y":10,"r":20,"anim":[{"type":"spin","period":8},{"type":"glow","amp":0.6}]}""",
        )
        val el = scene.elements.single()
        assertEquals(2, el.anims.size)
        assertEquals("spin", el.anims[0].type)
        assertEquals("glow", el.anims[1].type)
        org.junit.Assert.assertTrue(scene.hasAnim)
    }

    @Test
    fun `anim 数组超 2 个拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":[{"type":"spin"},{"type":"glow"},{"type":"pulse"}]}""")
        }
    }

    @Test
    fun `anim 同元素重复类型拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":[{"type":"spin"},{"type":"spin"}]}""")
        }
    }

    @Test
    fun `未知动画拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"wiggle"}}""")
        }
    }

    @Test
    fun `scale 仅限 circle rect dot polygon`() {
        parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"scale"}}""")
        parse("""{"type":"rect","x":10,"y":10,"w":40,"h":30,"anim":{"type":"scale"}}""")
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"line","x":10,"y":10,"x2":50,"y2":50,"anim":{"type":"scale"}}""")
        }
    }

    @Test
    fun `dashFlow 需要 dash 且仅描边图形`() {
        // 无 dash 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"dashFlow"}}""")
        }
        // 有 dash 的描边图形合法
        parse("""{"type":"circle","x":10,"y":10,"r":20,"dash":[6,4],"anim":{"type":"dashFlow","speed":40}}""")
        // dot 恒填充、text/ping 独立分支 → 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":10,"y":10,"r":4,"dash":[6,4],"anim":{"type":"dashFlow"}}""")
        }
    }

    @Test
    fun `amp 与 phase 越界钳制`() {
        val hi = parse(
            """{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"scale","amp":5,"phase":500}}""",
        ).elements.single()
        assertEquals(0.9f, hi.anims[0].amp, 1e-6f)
        assertEquals(360f, hi.anims[0].phase, 1e-6f)
        val lo = parse(
            """{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"glow","amp":-1,"phase":-5}}""",
        ).elements.single()
        assertEquals(0f, lo.anims[0].amp, 1e-6f)
        assertEquals(0f, lo.anims[0].phase, 1e-6f)
    }

    @Test
    fun `scale amp 默认 0_3 glow 默认 0_5`() {
        val s = parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"scale"}}""").elements.single()
        assertEquals(0.3f, s.anims[0].amp, 1e-6f)
        val g = parse("""{"type":"circle","x":10,"y":10,"r":20,"anim":{"type":"glow"}}""").elements.single()
        assertEquals(0.5f, g.anims[0].amp, 1e-6f)
    }

    @Test
    fun `glow 不适用于 ping`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"ping","x":10,"y":10,"r":60,"anim":{"type":"glow"}}""")
        }
    }

    // ── 几何 v1.1：椭圆 / 圆角 / use 组变换 / bindOn ──

    @Test
    fun `circle rx ry 椭圆字段`() {
        val el = parse("""{"type":"circle","x":10,"y":10,"r":20,"rx":30,"ry":18}""").elements.single()
        assertEquals(30f, el.rx, 1e-6f)
        assertEquals(18f, el.ry, 1e-6f)
        // 缺省 rx/ry = 0（绘制端回退 r）
        val fallback = parse("""{"type":"circle","x":10,"y":10,"r":20}""").elements.single()
        assertEquals(0f, fallback.rx, 1e-6f)
        // rx/ry 仅 circle
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":10,"y":10,"r":5,"rx":10}""")
        }
    }

    @Test
    fun `rect radius 圆角钳到短边一半`() {
        val el = parse("""{"type":"rect","x":10,"y":10,"w":40,"h":30,"radius":100}""").elements.single()
        assertEquals(15f, el.radius, 1e-6f)
        // radius 仅 rect
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":5,"radius":3}""")
        }
    }

    @Test
    fun `use rot mirror 传播到宏内部件`() {
        val scene = HudDsl.parse(
            """{"v":1,"macros":{"m":[{"type":"dot","x":5,"y":5,"r":2}]},""" +
                """"scene":[{"type":"use","use":"m","zone":"full","x":100,"y":50,"rot":45,"mirror":true}]}""",
        )
        val el = scene.elements.single()
        assertEquals(45f, el.useRot, 1e-6f)
        org.junit.Assert.assertTrue(el.useMirror)
        // 锚点 = use 所在 zone 中心(full=240,320) + use x/y（2026-10-21 中心原点）
        assertEquals(340f, el.pivX, 1e-6f)
        assertEquals(370f, el.pivY, 1e-6f)
    }

    @Test
    fun `use rot 嵌套拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse(
                """{"v":1,"macros":{""" +
                    """"inner":[{"type":"use","use":"leaf","rot":10}],""" +
                    """"leaf":[{"type":"dot","x":1,"y":1,"r":2}]},""" +
                    """"scene":[{"type":"use","use":"inner","rot":20}]}""",
            )
        }
    }

    @Test
    fun `bindOn 解析与白名单`() {
        val on = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"link:connected"}""").elements.single()
        assertEquals("link:connected", on.bindOn)
        // 反状态合法
        val off = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"ai_state:idle"}""").elements.single()
        assertEquals("ai_state:idle", off.bindOn)
        // 非 enum 键拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"battery_phone:80"}""")
        }
        // 缺值/坏格式拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"link"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":":connected"}""")
        }
    }

    // ── image 元素（hud_image 两步式，docs/hud-dsl.md「图片主视觉」）──

    @Test
    fun `image 合法解析与 w h 钳制`() {
        val el = parse("""{"type":"image","id":"img1","x":100,"y":200,"w":120,"h":90}""").elements.single()
        assertEquals("image", el.type)
        assertEquals("img1", el.imageId)
        assertEquals(120f, el.w, 1e-6f)
        assertEquals(90f, el.h, 1e-6f)
        // 过小钳到 8，过大钳到屏宽/高
        val clamped = parse("""{"type":"image","id":"img1","x":0,"y":0,"w":2,"h":9999}""").elements.single()
        assertEquals(8f, clamped.w, 1e-6f)
        assertEquals(HudDsl.SCREEN_H.toFloat(), clamped.h, 1e-6f)
    }

    @Test
    fun `image 缺 id 或 w h 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","x":0,"y":0,"w":10,"h":10}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","id":"img1","x":0,"y":0,"h":10}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","id":"img1","x":0,"y":0,"w":10}""")
        }
    }

    @Test
    fun `image 未登记 id 校验且空表跳过`() {
        val json = """{"v":1,"scene":[{"type":"image","id":"img9","x":0,"y":0,"w":10,"h":10}]}"""
        // 空登记表（主题库等离线场景）跳过校验
        HudDsl.parse(json)
        // 非空登记表：未登记 id 拒绝，已登记放行
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse(json, registeredImages = setOf("img1"))
        }
        HudDsl.parse(json, registeredImages = setOf("img1", "img9"))
    }

    @Test
    fun `image 超上限 4 拒绝`() {
        // 2026-10-26：上限 2→4（主视觉+底图+素材层；三处容量同步见 HudDsl.MAX_IMAGES 注释）
        val json = """{"v":1,"scene":[""" +
            (1..5).joinToString(",") {
                """{"type":"image","id":"img$it","x":0,"y":0,"w":10,"h":10}"""
            } + """]}"""
        assertThrows(IllegalArgumentException::class.java) {
            HudDsl.parse(json, registeredImages = setOf("img1", "img2", "img3", "img4", "img5"))
        }
    }

    @Test
    fun `image 拒绝墨线字段与 orbit dashFlow 且 id 仅 image`() {
        fun image(extra: String) = """{"type":"image","id":"img1","x":0,"y":0,"w":10,"h":10,$extra}"""
        // 墨线体系仅矢量元素
        listOf(""""stroke":1""", """"fillInk":1""", """"width":2""", """"dash":[6,4]""").forEach { f ->
            assertThrows(IllegalArgumentException::class.java) { parse(image(f)) }
        }
        // orbit 会以圆点替代元素本体、dashFlow 是描边流动 —— 对位图均无意义
        assertThrows(IllegalArgumentException::class.java) { parse(image(""""anim":{"type":"orbit"}""")) }
        assertThrows(IllegalArgumentException::class.java) { parse(image(""""anim":{"type":"dashFlow"}""")) }
        // id 字段仅 image 支持（其他元素引用登记 id 无意义）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"id":"img1"}""")
        }
    }

    @Test
    fun `image 兼容组合动画与 bindOn`() {
        val el = parse(
            """{"type":"image","id":"img1","x":0,"y":0,"w":60,"h":60,""" +
                """"anim":[{"type":"spin","period":8},{"type":"pulse","period":3}],"bindOn":"link:connected"}""",
        ).elements.single()
        assertEquals(2, el.anims.size)
        assertEquals("link:connected", el.bindOn)
    }

    // ── image 蒙版与混合（2026-10-25 P1-3：mask=circle / blend=screen，仅 image）──

    @Test
    fun `image mask blend 白名单解析`() {
        val el = parse(
            """{"type":"image","id":"img1","x":0,"y":0,"w":60,"h":60,"mask":"circle","blend":"screen"}""",
        ).elements.single()
        assertEquals("circle", el.mask)
        assertEquals("screen", el.blend)
        // 缺省 = 不裁不混（null）
        val plain = parse("""{"type":"image","id":"img1","x":0,"y":0,"w":60,"h":60}""").elements.single()
        assertNull(plain.mask)
        assertNull(plain.blend)
    }

    @Test
    fun `image mask blend 白名单外值与非 image 拒绝`() {
        // 值白名单（写错解析期拒绝，错误消息回给模型自修正）
        val badMask = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","id":"img1","x":0,"y":0,"w":60,"h":60,"mask":"square"}""")
        }
        assertTrue(badMask.message!!.contains("circle"))
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"image","id":"img1","x":0,"y":0,"w":60,"h":60,"blend":"overlay"}""")
        }
        // 仅 image 支持：矢量元素写即拒
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"mask":"circle"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":40,"h":30,"blend":"screen"}""")
        }
    }

    // ── bindOn v2：数值阈值比较（2026-10-25 P0-1；三段 "数值键:op:值"）──

    @Test
    fun `bindOn 三段阈值解析出 key op 值`() {
        val t = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"timer:<300"}""").elements.single()
        assertEquals("timer:<300", t.bindOn)
        assertEquals("timer", t.bindOnKey)
        assertEquals("<", t.bindOnOp)
        assertEquals(300f, t.bindOnCmp, 1e-6f)
        assertNull(t.bindOnVal)
        // 比较符 <= 与阈值 20（battery_phone 是 percent 键）
        val neg = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"battery_phone:<=20"}""").elements.single()
        assertEquals("<=", neg.bindOnOp)
        assertEquals(20f, neg.bindOnCmp, 1e-6f)
    }

    @Test
    fun `bindOn 两段 enum 相等保持旧语义`() {
        val on = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"link:connected"}""").elements.single()
        assertEquals("link", on.bindOnKey)
        assertNull(on.bindOnOp)
        assertEquals("connected", on.bindOnVal)
    }

    @Test
    fun `matchOn 六种比较符语义`() {
        // op=null（enum 相等）
        assertEquals(true, HudDsl.HudBind.matchOn("link", null, 0f, "connected", "connected"))
        assertEquals(false, HudDsl.HudBind.matchOn("link", null, 0f, "connected", "disconnected"))
        // 数值阈值：timer=100 vs 阈值 300
        assertEquals(true, HudDsl.HudBind.matchOn("timer", "<", 300f, null, "100"))
        assertEquals(false, HudDsl.HudBind.matchOn("timer", "<", 300f, null, "300"))
        assertEquals(true, HudDsl.HudBind.matchOn("timer", "<=", 300f, null, "300"))
        assertEquals(true, HudDsl.HudBind.matchOn("battery_phone", ">", 20f, null, "21"))
        assertEquals(false, HudDsl.HudBind.matchOn("battery_phone", ">", 20f, null, "20"))
        assertEquals(true, HudDsl.HudBind.matchOn("battery_phone", ">=", 20f, null, "20"))
        assertEquals(true, HudDsl.HudBind.matchOn("unread", "==", 3f, null, "3"))
        assertEquals(true, HudDsl.HudBind.matchOn("unread", "!=", 3f, null, "4"))
    }

    @Test
    fun `matchOn 无数据或非数值一律隐藏`() {
        // 阈值比较：无数据/空串/非数值 → false（隐藏；与"数据未到达也隐藏"的旧 enum 语义一致）
        assertEquals(false, HudDsl.HudBind.matchOn("timer", "<", 300f, null, null))
        assertEquals(false, HudDsl.HudBind.matchOn("timer", "<", 300f, null, ""))
        assertEquals(false, HudDsl.HudBind.matchOn("timer", "<", 300f, null, "abc"))
        // enum 相等：无数据 ≠ 指定值
        assertEquals(false, HudDsl.HudBind.matchOn("link", null, 0f, "connected", null))
    }

    @Test
    fun `bindOn 数值键写相等拒绝且提示阈值写法`() {
        // timer:300（相等比较）→ 定向提示 "key:比较符值" 写法
        val ex = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"timer:300"}""")
        }
        assertTrue(ex.message!!.contains("比较符值"))
        assertTrue(ex.message!!.contains("timer:<300"))
        // 比较符后缺数字
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"timer:<"}""")
        }
    }

    @Test
    fun `bindOn enum 键写阈值与坏阈值拒绝`() {
        // enum 键不接受阈值比较
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"link:<300"}""")
        }
        // 阈值非数字（含误写两个冒号 timer:<:300）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"timer:<:300"}""")
        }
        // 四段及以上格式错误
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"timer:<300:300"}""")
        }
    }

    // ── as=bar / as=progress 比例映射（2026-10-25 P0-2）──

    @Test
    fun `as=bar 仅 rect 且不接受 enum text 键`() {
        val bar = parse(
            """{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"battery_phone","as":"bar"}}""",
        ).elements.single()
        assertEquals("bar", bar.bindAs)
        // percent 键比例映射满量程恒 100（P1-2：渲染端除数是 bindMax 不是硬编码 100）
        assertEquals(100f, bar.bindMax, 1e-6f)
        // rect 缺省 as 仍是 enum（bar 必须显式写）
        val rect = parse(
            """{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"link"}}""",
        ).elements.single()
        assertEquals("enum", rect.bindAs)
        // bar 不接受其他元素类型
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"bind":{"key":"battery_phone","as":"bar"}}""")
        }
        // bar 不接受 enum 键（number 键配 max 合法，见 P1-2 专测）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"link","as":"bar"}}""")
        }
    }

    @Test
    fun `as=progress 仅 line 且不接受 enum text 键`() {
        val p = parse(
            """{"type":"line","x":0,"y":0,"x2":100,"y2":0,"bind":{"key":"battery_phone","as":"progress"}}""",
        ).elements.single()
        assertEquals("progress", p.bindAs)
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"battery_phone","as":"progress"}}""")
        }
        // enum / text 键不做比例
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"line","x":0,"y":0,"x2":100,"y2":0,"bind":{"key":"link","as":"progress"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"line","x":0,"y":0,"x2":100,"y2":0,"bind":{"key":"tool_result","as":"progress"}}""")
        }
    }

    @Test
    fun `barFill 解析钳制且仅 as=bar rect`() {
        val el = parse(
            """{"type":"rect","x":10,"y":10,"w":100,"h":8,"barFill":1,"bind":{"key":"battery_phone","as":"bar"}}""",
        ).elements.single()
        assertEquals(1, el.barFill)
        // 缺省 3（亮绿）
        val d = parse(
            """{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"battery_phone","as":"bar"}}""",
        ).elements.single()
        assertEquals(3, d.barFill)
        // 越界钳到 0..3
        val hi = parse(
            """{"type":"rect","x":10,"y":10,"w":100,"h":8,"barFill":9,"bind":{"key":"battery_phone","as":"bar"}}""",
        ).elements.single()
        assertEquals(3, hi.barFill)
        // 非 as=bar 的 rect / 其他类型 → 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"barFill":1,"bind":{"key":"link"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":10,"y":10,"r":20,"barFill":1,"bind":{"key":"battery_phone","as":"bar"}}""")
        }
    }

    // ── text 多行（2026-10-25 P1-1：\n 显式换行，≤4 行，每行 ≤20 字符，中文可用）──

    @Test
    fun `text content 支持换行与中文`() {
        val el = parse("""{"type":"text","x":10,"y":10,"content":"心率 142\n配速 5:30"}""").elements.single()
        assertEquals("心率 142\n配速 5:30", el.text)
        // 中文单行短句（绿屏美学从 ASCII 短词扩为短句；字形以眼镜端系统字体为准）
        val zh = parse("""{"type":"text","x":10,"y":10,"content":"夜间模式"}""").elements.single()
        assertEquals("夜间模式", zh.text)
        // 4 行合法
        parse("""{"type":"text","x":10,"y":10,"content":"a\nb\nc\nd"}""")
        // bind 文本仍走 displayText（单行值，不受多行影响）
        val bound = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"timer"}}""").elements.single()
        assertNull(bound.text)
    }

    @Test
    fun `text 多行护栏`() {
        // 超 4 行拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"content":"a\nb\nc\nd\ne"}""")
        }
        // 单行超 20 字符拒绝（旧契约保持）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"content":"123456789012345678901"}""")
        }
        // 多行中某行超 20 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"content":"a\n123456789012345678901"}""")
        }
        // dir:down 纵排 + \n 拒绝（纵排本身逐字符下排，语义冲突）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"content":"a\nb","dir":"down"}""")
        }
    }

    // ── 采集键 gps_speed/gps_bearing/steps/music（2026-10-25 P1-2）──

    @Test
    fun `number 键比例映射必须显式 max`() {
        // 缺 max 拒绝（量程各异，猜不得）
        val ex = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"gps_speed","as":"bar"}}""")
        }
        assertTrue(ex.message!!.contains("bind.max"))
        assertTrue(ex.message!!.contains("as=text"))
        // 显式 max 放行并落字段（数字与数字串两种写法都吃）
        val bar = parse(
            """{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"gps_speed","as":"bar","max":120}}""",
        ).elements.single()
        assertEquals(120f, bar.bindMax, 1e-6f)
        val arc = parse(
            """{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"steps","as":"sweep","max":"10000"}}""",
        ).elements.single()
        assertEquals(10000f, arc.bindMax, 1e-6f)
    }

    @Test
    fun `bind max 护栏 越界与非比例映射拒绝`() {
        // percent 键恒 100：显式 max 拒绝（冗余且误导）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"battery_phone","as":"bar","max":100}}""")
        }
        // 量程 2..999999
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"steps","as":"bar","max":1}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"steps","as":"bar","max":1000000}}""")
        }
        // 非数字（含把 max 写成对象）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":10,"y":10,"w":100,"h":8,"bind":{"key":"steps","as":"bar","max":"abc"}}""")
        }
        // as=text 不按比例：给 max 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"gps_speed","max":120}}""")
        }
    }

    @Test
    fun `采集键 as=text 原值显示且不带 max`() {
        val speed = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"gps_speed"}}""").elements.single()
        assertEquals("text", speed.bindAs)
        assertEquals(0f, speed.bindMax, 1e-6f) // 非比例映射 = 0
        val music = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"music"}}""").elements.single()
        assertEquals("music", music.bindKey)
        val ring = parse("""{"type":"circle","x":10,"y":10,"r":20,"bind":{"key":"music"}}""").elements.single()
        assertEquals("enum", ring.bindAs)
    }

    @Test
    fun `displayText 采集键`() {
        // gps_speed：km/h 取整、负值钳 0
        assertEquals("12", HudDsl.HudBind.displayText("gps_speed", "12.7", 0, 0))
        assertEquals("0", HudDsl.HudBind.displayText("gps_speed", "-3", 0, 0))
        // gps_bearing：八方位缩写（22.5° 一档）
        assertEquals("N", HudDsl.HudBind.displayText("gps_bearing", "0", 0, 0))
        assertEquals("N", HudDsl.HudBind.displayText("gps_bearing", "22", 0, 0))
        assertEquals("NE", HudDsl.HudBind.displayText("gps_bearing", "23", 0, 0))
        assertEquals("NE", HudDsl.HudBind.displayText("gps_bearing", "45", 0, 0))
        assertEquals("E", HudDsl.HudBind.displayText("gps_bearing", "90", 0, 0))
        assertEquals("S", HudDsl.HudBind.displayText("gps_bearing", "180", 0, 0))
        assertEquals("W", HudDsl.HudBind.displayText("gps_bearing", "270", 0, 0))
        assertEquals("NW", HudDsl.HudBind.displayText("gps_bearing", "337", 0, 0))
        assertEquals("N", HudDsl.HudBind.displayText("gps_bearing", "338", 0, 0))
        assertEquals("N", HudDsl.HudBind.displayText("gps_bearing", "359", 0, 0))
        // steps：整数
        assertEquals("5432", HudDsl.HudBind.displayText("steps", "5432", 0, 0))
        // music：PLAY/PAUSE
        assertEquals("PLAY", HudDsl.HudBind.displayText("music", "playing", 0, 0))
        assertEquals("PAUSE", HudDsl.HudBind.displayText("music", "paused", 0, 0))
        // 无数据/非数值 → "--"
        assertEquals("--", HudDsl.HudBind.displayText("gps_speed", null, 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("gps_bearing", "abc", 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("steps", "", 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("music", null, 0, 0))
    }

    @Test
    fun `isOn 与 numeric 覆盖 music 与采集键`() {
        assertEquals(true, HudDsl.HudBind.isOn("music", "playing"))
        assertEquals(false, HudDsl.HudBind.isOn("music", "paused"))
        assertNull(HudDsl.HudBind.isOn("gps_speed", "12"))
        assertEquals(12.5, HudDsl.HudBind.numeric("gps_speed", "12.5")!!, 1e-9)
        assertEquals(270.0, HudDsl.HudBind.numeric("gps_bearing", "270")!!, 1e-9)
        assertEquals(5432.0, HudDsl.HudBind.numeric("steps", "5432")!!, 1e-9)
        assertNull(HudDsl.HudBind.numeric("music", "playing"))
    }

    @Test
    fun `bindOn 新数值键阈值与 music 枚举相等`() {
        // gps_speed 三段阈值（超速才显示）
        val t = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"gps_speed:>60"}""").elements.single()
        assertEquals("gps_speed", t.bindOnKey)
        assertEquals(">", t.bindOnOp)
        assertEquals(60f, t.bindOnCmp, 1e-6f)
        // steps 阈值
        val s = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"steps:>=8000"}""").elements.single()
        assertEquals(">=", s.bindOnOp)
        assertEquals(8000f, s.bindOnCmp, 1e-6f)
        // music 两段枚举相等
        val m = parse("""{"type":"circle","x":10,"y":10,"r":20,"bindOn":"music:playing"}""").elements.single()
        assertEquals("music", m.bindOnKey)
        assertNull(m.bindOnOp)
        assertEquals("playing", m.bindOnVal)
        // matchOn：阈值 + enum 两条路径都通
        assertEquals(true, HudDsl.HudBind.matchOn("gps_speed", ">", 60f, null, "72"))
        assertEquals(false, HudDsl.HudBind.matchOn("gps_speed", ">", 60f, null, null))
        assertEquals(true, HudDsl.HudBind.matchOn("music", null, 0f, "playing", "playing"))
    }

    // ── bind.format 显示模板（2026-10-26）──

    @Test
    fun `format 合法解析`() {
        val el = parse(
            """{"type":"text","x":10,"y":10,"bind":{"key":"gps_speed","as":"text","format":"{v} km/h"}}""",
        ).elements.single()
        assertEquals("{v} km/h", el.bindFormat)
    }

    @Test
    fun `format 缺占位符拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"gps_speed","as":"text","format":"km/h"}}""")
        }
    }

    @Test
    fun `format 多余花括号拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"gps_speed","as":"text","format":"{v} {x}"}}""")
        }
    }

    @Test
    fun `format 仅 as=text 支持`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse(
                """{"type":"arc","x":10,"y":10,"r":20,"sweep":90,"bind":{"key":"gps_speed","as":"sweep","max":120,"format":"{v}"}}""",
            )
        }
    }

    @Test
    fun `format 超长拒绝`() {
        val f = "x".repeat(21) + "{v}"
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"gps_speed","as":"text","format":"$f"}}""")
        }
    }

    /** applyFormat 纯函数：替换、空态替换、超长截断、无模板原样返回 */
    @Test
    fun `applyFormat 替换与截断`() {
        val f = HudDsl.HudBind::applyFormat
        assertEquals("72 km/h", f("{v} km/h", "72"))
        assertEquals("速度:--", f("速度:{v}", "--")) // 空态也替换（标签保持可见）
        assertEquals("72", f(null, "72")) // 无模板原样返回
        // 替换后超 20 字符截断（v 12 字符 + 模板尾巴 ≥ 20 → 掐到 20）
        val long = f("{v} m/s m/s", "123456789012")
        assertEquals(20, long.length)
        assertTrue(long.startsWith("123456789012"))
    }

    // ── as=offset 数据位移 + head IMU 键（2026-10-26 眼动/视差）──

    @Test
    fun `offset 解析与字段落位`() {
        val el = parse(
            """{"type":"dot","x":0,"y":0,"r":6,"bind":{""" +
                """"key":"head_yaw","as":"offset","axis":"x","max":90,"amp":18,"key2":"head_pitch"}}""",
        ).elements.single()
        assertEquals("head_yaw", el.bindKey)
        assertEquals("offset", el.bindAs)
        assertEquals("x", el.bindAxis)
        assertEquals(90f, el.bindMax, 1e-6f)
        assertEquals(18f, el.bindAmp, 1e-6f)
        assertEquals("head_pitch", el.bindKey2)
        // axis 缺省 = x
        val def = parse(
            """{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":90,"amp":18}}""",
        ).elements.single()
        assertEquals("x", def.bindAxis)
        assertEquals(null, def.bindKey2)
    }

    @Test
    fun `offset amp 护栏`() {
        // 缺 amp 拒绝
        val ex = assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":90}}""")
        }
        assertTrue(ex.message!!.contains("bind.amp"))
        // |amp| 越界（0.5 / 200）拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":90,"amp":0.5}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":90,"amp":200}}""")
        }
        // 负 amp = 反向，合法且落原值
        val neg = parse(
            """{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":90,"amp":-18}}""",
        ).elements.single()
        assertEquals(-18f, neg.bindAmp, 1e-6f)
    }

    @Test
    fun `offset axis key2 护栏`() {
        // axis 非 x/y 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":90,"amp":18,"axis":"z"}}""")
        }
        // key2 == key 拒绝（两轴须绑不同键）
        assertThrows(IllegalArgumentException::class.java) {
            parse(
                """{"type":"dot","x":0,"y":0,"r":6,"bind":{""" +
                    """"key":"head_yaw","as":"offset","max":90,"amp":18,"key2":"head_yaw"}}""",
            )
        }
        // key2 非数值键拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse(
                """{"type":"dot","x":0,"y":0,"r":6,"bind":{""" +
                    """"key":"head_yaw","as":"offset","max":90,"amp":18,"key2":"link"}}""",
            )
        }
        // axis/amp/key2 出现在非 offset 映射上拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":0,"y":0,"w":10,"h":8,"bind":{"key":"gps_speed","as":"bar","max":120,"amp":18}}""")
        }
        // number 键 offset 缺 max 拒绝（与比例映射同规则）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","amp":18}}""")
        }
    }

    /** offsetPx 纯函数：比例、钳制、负 amp 反向、退化输入零位移 */
    @Test
    fun `offsetPx 比例钳制与反向`() {
        val f = HudDsl.HudBind::offsetPx
        assertEquals(9f, f(45f, 90f, 18f), 1e-4f)        // 45°/90° × 18px
        assertEquals(-9f, f(-45f, 90f, 18f), 1e-4f)      // 左转 → 负位移
        assertEquals(18f, f(120f, 90f, 18f), 1e-4f)      // 超满量程钳 +amp
        assertEquals(-18f, f(-120f, 90f, 18f), 1e-4f)    // 钳 -amp
        assertEquals(-9f, f(45f, 90f, -18f), 1e-4f)      // 负 amp = 反向
        assertEquals(0f, f(45f, 0f, 18f))                // bindMax 缺失 → 零位移
        assertEquals(0f, f(Float.NaN, 90f, 18f))         // NaN → 零位移
        assertEquals(0f, f(45f, 90f, 0f))                // amp=0 → 零位移
    }

    /** head 键归 number 类：numeric 认、percent 语义（恒 100 满量程）不适用 */
    @Test
    fun `head 键数值化`() {
        assertEquals(45.5, HudDsl.HudBind.numeric("head_yaw", "45.5"))
        assertEquals(-12.0, HudDsl.HudBind.numeric("head_pitch", "-12"))
        assertEquals(null, HudDsl.HudBind.numeric("head_yaw", null))
        // percent 键显式 max 对 head 键不适用（head 是 number 类，须显式 max 且 2..999999）
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":6,"bind":{"key":"head_yaw","as":"offset","max":1,"amp":18}}""")
        }
    }

    // ── as=spark 历史趋势（2026-10-27）──

    @Test
    fun `spark 绑 line 合法`() {
        val s = parse("""{"type":"line","x":-40,"y":100,"x2":40,"y2":60,"stroke":3,"bind":{"key":"gps_speed","as":"spark"}}""")
        assertEquals("spark", s.elements[0].bindAs)
        assertEquals("gps_speed", s.elements[0].bindKey)
    }

    @Test
    fun `spark 非 line 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"rect","x":0,"y":0,"w":80,"h":40,"bind":{"key":"gps_speed","as":"spark"}}""")
        }
    }

    @Test
    fun `spark enum 键拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"line","x":-40,"y":100,"x2":40,"y2":60,"bind":{"key":"music","as":"spark"}}""")
        }
    }

    /** spark 窗口内自动 min/max 归一化，bind.max 语义不适用 → 拒绝 */
    @Test
    fun `spark 拒绝 max`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"line","x":-40,"y":100,"x2":40,"y2":60,"bind":{"key":"gps_speed","as":"spark","max":120}}""")
        }
    }

    /** spark 不需要 max（与 sweep/bar 等比例映射的「number 必须给 max」不同） */
    @Test
    fun `spark number 键免 max`() {
        parse("""{"type":"line","x":-40,"y":100,"x2":40,"y2":60,"bind":{"key":"steps","as":"spark"}}""")
    }

    /** SparkBuf：首帧即采、1s 节流、环形覆盖、NaN 缺口、旧→新遍历 */
    @Test
    fun `SparkBuf 采样与环形语义`() {
        val b = SparkBuf()
        b.sample(0L, 10.0)
        b.sample(500L, 20.0)   // 未到 1s：节流跳过
        b.sample(1000L, 20.0)
        b.sample(2000L, 30.0)
        b.sample(3000L, null)  // 缺数据 → NaN 缺口
        b.sample(4000L, 50.0)
        val got = mutableListOf<Float>()
        b.forEach { _, v -> got.add(v) }
        assertEquals(listOf(10f, 20f, 30f, Float.NaN, 50f), got)
        assertEquals(5, b.size())
    }

    /** SparkBuf：超过 32 点环形覆盖最旧；同毫秒重复采样不重复计数 */
    @Test
    fun `SparkBuf 环形覆盖最旧`() {
        val b = SparkBuf()
        for (i in 0 until 40) b.sample(i * 1000L, i.toDouble())
        assertEquals(SparkBuf.POINTS, b.size())
        val got = mutableListOf<Float>()
        b.forEach { _, v -> got.add(v) }
        assertEquals(8f, got.first(), 1e-4f)  // 最旧 0..7 已被覆盖
        assertEquals(39f, got.last(), 1e-4f)
    }

    // ── ext.* 动态数据键（2026-10-27 P1-2 插件数据生态入口）──

    @Test
    fun `isExtKey 键名规则`() {
        assertTrue(HudDsl.isExtKey("ext.mood"))
        assertTrue(HudDsl.isExtKey("ext.focus_min2"))
        assertTrue(HudDsl.isExtKey("ext.a_b_c"))
        // 后缀非法：大写/数字开头/空/超长/含点
        org.junit.Assert.assertFalse(HudDsl.isExtKey("ext.Mood"))
        org.junit.Assert.assertFalse(HudDsl.isExtKey("ext.9bad"))
        org.junit.Assert.assertFalse(HudDsl.isExtKey("ext."))
        org.junit.Assert.assertFalse(HudDsl.isExtKey("ext.abcdefghijklmnopq")) // 17 字符 > 16
        org.junit.Assert.assertFalse(HudDsl.isExtKey("ext.a.b"))
        org.junit.Assert.assertFalse(HudDsl.isExtKey("mood"))
        org.junit.Assert.assertFalse(HudDsl.isExtKey("tool_result"))
    }

    @Test
    fun `bind key ext 文本与数值映射可解析`() {
        // as=text 显示原值（数值/文本都行）
        val txt = parse("""{"type":"text","x":10,"y":10,"bind":{"key":"ext.mood","as":"text"}}""").elements.single()
        assertEquals("ext.mood", txt.bindKey)
        assertEquals("text", txt.bindAs)
        // 比例映射归 number 语义：须显式 max
        val arc = parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"ext.focus_min","as":"sweep","max":60}}""")
            .elements.single()
        assertEquals(60f, arc.bindMax, 1e-4f)
        // 缺 max 拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"arc","x":10,"y":10,"r":20,"bind":{"key":"ext.focus_min","as":"sweep"}}""")
        }
    }

    @Test
    fun `bind key ext 名字非法拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"ext.Mood","as":"text"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"text","x":10,"y":10,"bind":{"key":"ext.9bad","as":"text"}}""")
        }
    }

    @Test
    fun `displayText ext 显示原文`() {
        assertEquals("calm", HudDsl.HudBind.displayText("ext.mood", "calm", 0, 0))
        assertEquals("25", HudDsl.HudBind.displayText("ext.focus_min", "25", 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("ext.mood", null, 0, 0))
        assertEquals("--", HudDsl.HudBind.displayText("ext.mood", "", 0, 0))
    }

    @Test
    fun `numeric ext 数值化`() {
        assertEquals(25.0, HudDsl.HudBind.numeric("ext.focus_min", "25")!!, 1e-9)
        assertNull(HudDsl.HudBind.numeric("ext.mood", "calm")) // 非数值 ext 文本 = null（空态）
        assertNull(HudDsl.HudBind.numeric("ext.focus_min", null))
    }

    @Test
    fun `bindOn ext 相等与阈值比较`() {
        // 两段相等
        val c1 = HudDsl.HudBind.parseCond("ext.mood:calm")
        assertNull(c1.op)
        assertEquals("ext.mood", c1.key)
        assertEquals("calm", c1.valStr)
        assertTrue(c1.match("calm"))
        org.junit.Assert.assertFalse(c1.match("busy"))
        // 三段阈值
        val c2 = HudDsl.HudBind.parseCond("ext.focus_min:<10")
        assertEquals("<", c2.op)
        assertEquals(10f, c2.cmp, 1e-4f)
        assertTrue(c2.match("5"))
        org.junit.Assert.assertFalse(c2.match("15"))
        org.junit.Assert.assertFalse(c2.match(null)) // 无数据 → 隐藏
        // 非法键名拒绝
        assertThrows(IllegalArgumentException::class.java) { HudDsl.HudBind.parseCond("ext.Bad:x") }
    }

    @Test
    fun `bind offset key2 接受 ext 键`() {
        val el = parse(
            """{"type":"dot","x":0,"y":0,"r":4,"bind":{"key":"ext.head_x","as":"offset","max":100,"amp":20,"key2":"ext.head_y"}}""",
        ).elements.single()
        assertEquals("ext.head_y", el.bindKey2)
        // key2 非法名拒绝
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"dot","x":0,"y":0,"r":4,"bind":{"key":"ext.head_x","as":"offset","max":100,"amp":20,"key2":"ext.Bad"}}""")
        }
    }
}
