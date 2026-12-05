package com.rokidlab.phone.ai.tools

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `reverse_geocode` 的 format 分流回归测试。
 *
 * 背景：ink 页面 host.js 的 geolocation.reverseGeocode 钩子传 `format:"json"` 并做 JSON.parse，
 * 但工具执行体此前无条件返回人话 → 页面永远拿不到地址。修复后必须与 get_location 同一契约：
 * json = 结构化对象，缺省/text = 原文案不变。
 *
 * [reverseGeocodeByFormat] 是 execute 里唯一的分流点；这里用记录型 lambda 验证它
 * 只走一条分支、且经纬度原样透传（JVM 单测没有真 Context，不碰 LocationTools 的执行体）。
 */
class ReverseGeocodeFormatTest {

    private class Recorder {
        var called: String? = null
        var lat = Double.NaN
        var lon = Double.NaN
        val text: (Double, Double) -> String = { a, b ->
            called = "text"; lat = a; lon = b; "坐标 ($a, $b) 对应地址：测试路"
        }
        val json: (Double, Double) -> String = { a, b ->
            called = "json"; lat = a; lon = b; """{"ok":true,"formattedAddress":"测试路","latitude":$a,"longitude":$b}"""
        }
    }

    private fun run(format: String? = null): Recorder {
        val r = Recorder()
        val args = JSONObject().apply {
            put("latitude", 30.25)
            put("longitude", 120.16)
            if (format != null) put("format", format)
        }
        reverseGeocodeByFormat(args, r.text, r.json)
        return r
    }

    @Test
    fun `format_json_走结构化分支`() {
        val r = run("json")
        assertEquals("json", r.called)
        assertEquals(30.25, r.lat, 0.0)
        assertEquals(120.16, r.lon, 0.0)
    }

    @Test
    fun `format_json_大小写不敏感`() {
        assertEquals("json", run("JSON").called)
        assertEquals("json", run("Json").called)
    }

    @Test
    fun `缺省_format_走人话分支且文案不变`() {
        assertEquals("text", run().called)
    }

    @Test
    fun `format_text_与缺省一致`() {
        assertEquals("text", run("text").called)
        assertEquals("text", run("TEXT").called)
    }

    @Test
    fun `未知_format_回退人话分支`() {
        assertEquals("text", run("xml").called)
    }

    @Test
    fun `工具_schema_声明了_format_可选参数`() {
        val entry = InfoToolProvider.tools().first { it.name == "reverse_geocode" }
        val params = entry.schema.getJSONObject("function").getJSONObject("parameters")
        val props = params.getJSONObject("properties")
        assertTrue(props.has("format"))
        assertEquals("string", props.getJSONObject("format").getString("type"))
        // format 是可选的：模型/页面不传时仍走 text
        val required = params.optJSONArray("required")
        assertTrue(required == null ||
            (0 until required.length()).none { required.optString(it) == "format" })
    }
}
