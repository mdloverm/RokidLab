package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.json.JSONObject

/**
 * C-M4 durable 事件映射单测。payload 断言解析成 JSON 后比对（不只比字符串），
 * 并用官方形状钉死：turn/start `{turn}`、turn/end `{turn, reason:{kind}}`
 * （deepseek-harness @4b399c39 core/session/types.ts TurnEndReasonMap）。
 */
class DshTurnEventMapperTest {

    @Test
    fun `busy rising edge emits turn start with incrementing turn number`() {
        val m = DshTurnEventMapper()
        val e1 = m.onBusy(true)!!
        assertEquals(DshTurnEventMapper.TURN_START, e1.first)
        assertEquals(1, JSONObject(e1.second).getInt("turn"))
        val e2 = m.onBusy(false)
        val e3 = m.onBusy(true)!!
        assertNull(e2) // 下降沿不产事件：完成信号由 turn/end 承担
        assertEquals(2, JSONObject(e3.second).getInt("turn"))
    }

    @Test
    fun `repeated same busy value emits nothing`() {
        val m = DshTurnEventMapper()
        assertNotNull(m.onBusy(true)) // 首次上升沿发 start
        assertNull(m.onBusy(true)) // 重复 true 无事件
        assertNull(m.onBusy(false)) // 下降沿无事件
    }

    @Test
    fun `report ok emits turn end completed with current turn`() {
        val m = DshTurnEventMapper()
        m.onBusy(true)
        val (name, payload) = m.onReport(ok = true)
        assertEquals(DshTurnEventMapper.TURN_END, name)
        val o = JSONObject(payload)
        assertEquals(1, o.getInt("turn"))
        assertEquals("completed", o.getJSONObject("reason").getString("kind"))
    }

    @Test
    fun `report failed emits turn end error with flattened unknown failure`() {
        val m = DshTurnEventMapper()
        m.onBusy(true)
        val (_, payload) = m.onReport(ok = false)
        val o = JSONObject(payload)
        val reason = o.getJSONObject("reason")
        assertEquals("error", reason.getString("kind"))
        val err = reason.getJSONObject("error")
        assertEquals("UNKNOWN", err.getString("code"))
        assertFalse(err.optString("message").isNullOrEmpty())
    }

    @Test
    fun `orphan end without start forms its own turn keeping numbers monotonic`() {
        val m = DshTurnEventMapper()
        // 眼镜语音等入口不经过 sending：没有 start 直接收尾
        val (n1, p1) = m.onReport(ok = true)
        assertEquals(DshTurnEventMapper.TURN_END, n1)
        assertEquals(1, JSONObject(p1).getInt("turn"))
        // 之后的正常轮从 2 开始，序号单调
        assertEquals(2, JSONObject(m.onBusy(true)!!.second).getInt("turn"))
        assertEquals(2, JSONObject(m.onReport(false).second).getInt("turn"))
    }

    @Test
    fun `start after report without busy drop still monotonic`() {
        val m = DshTurnEventMapper()
        m.onBusy(true)
        m.onReport(true) // lastBusy 归 false
        val (n, p) = m.onBusy(true)!!
        assertEquals(DshTurnEventMapper.TURN_START, n)
        assertEquals(2, JSONObject(p).getInt("turn"))
    }
}
