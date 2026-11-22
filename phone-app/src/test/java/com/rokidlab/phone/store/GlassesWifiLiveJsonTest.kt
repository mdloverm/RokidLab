package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GlassesWifiLive.fromJson 行为断言（2026-11-17 状态文件兜底通道）。
 *
 * 两条来源共用同一解析：MARKER_GLASSES_WIFI 推送载荷（无 ts）与
 * glasses_wifi.json 状态文件（含 ts）。脏数据必须返回 null（调用方保留既有状态），
 * 不能抛异常也不能产出半截对象。
 */
class GlassesWifiLiveJsonTest {

    @Test
    fun `推送载荷（无ts）完整解析`() {
        val live = GlassesWifiLive.fromJson("""{"connected":true,"ssid":"home-5g","ssidKnown":true}""")
        assertTrue(live != null)
        assertTrue(live!!.connected)
        assertEquals("home-5g", live.ssid)
        assertTrue(live.ssidKnown)
    }

    @Test
    fun `状态文件载荷（含ts）解析并忽略ts`() {
        val live = GlassesWifiLive.fromJson("""{"ts":1731828000000,"connected":false,"ssid":null,"ssidKnown":false}""")
        assertTrue(live != null)
        assertFalse(live!!.connected)
        assertNull(live.ssid)
        assertFalse(live.ssidKnown)
    }

    @Test
    fun `无定位权限时ssid为null但connected仍可信`() {
        val live = GlassesWifiLive.fromJson("""{"ts":1,"connected":true,"ssid":null,"ssidKnown":false}""")
        assertTrue(live != null)
        assertTrue(live!!.connected)
        assertNull(live.ssid)
        assertFalse(live.ssidKnown)
    }

    @Test
    fun `ssid字段为字符串null时归一化为null`() {
        val live = GlassesWifiLive.fromJson("""{"connected":true,"ssid":"null","ssidKnown":false}""")
        assertTrue(live != null)
        assertNull(live!!.ssid)
    }

    @Test
    fun `脏数据返回null不抛异常`() {
        assertNull(GlassesWifiLive.fromJson("not json at all"))
        assertNull(GlassesWifiLive.fromJson(""))
    }

    @Test
    fun `connected类型错误时防御性回退为false而非崩溃`() {
        // org.json 对非布尔 connected 回退默认值 false：不会产出半截对象、不会崩，
        // 最坏情况 = 把异常载荷当成「未连接」显示一次，下次真实上报会纠正
        val live = GlassesWifiLive.fromJson("""{"connected":"yes"}""")
        assertTrue(live != null)
        assertFalse(live!!.connected)
    }
}
