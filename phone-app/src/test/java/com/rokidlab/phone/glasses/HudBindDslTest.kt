package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
        // full 区右缘 480，x=10、step 默认 48 → 容量 (480-10)/48 = 9
        assertEquals(9, el.maxDots)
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
}
