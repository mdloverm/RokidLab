package com.rokidlab.phone.ai.ptc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SDK 工具声明渲染器契约（4b-2，2026-12-01）。
 *
 * 锁三件事：单工具声明形状（DSH tools:sdk 段的数据面）、参数行展开（required 标记）、
 * 超限按条截断（绝不截坏半条声明——模型照着残缺声明调用必然失败）。
 */
class PtcSdkRendererTest {

    /** 与 toolSchema 同构的最小 function schema */
    private fun schema(name: String, description: String, props: Map<String, String> = emptyMap()): JSONObject {
        val parameters = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                props.forEach { (k, v) -> put(k, JSONObject().put("type", v)) }
            })
            if (props.isNotEmpty()) put("required", org.json.JSONArray(listOf(props.keys.first())))
        }
        return JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("description", description)
                put("parameters", parameters)
            })
        }
    }

    @Test
    fun `单工具声明形状——调用形与描述同行、参数独立成行`() {
        val text = PtcSdkRenderer.render(
            listOf(schema("get_time", "获取当前时间")),
        )
        assertTrue(text.contains("await tools.get_time(args)"))
        assertTrue(text.contains("获取当前时间"))
        assertTrue(text.contains("args: 无参（调用时传 {}）"))
    }

    @Test
    fun `参数行展开——类型与必填标记`() {
        val text = PtcSdkRenderer.render(
            listOf(
                schema(
                    "send_sms",
                    "发送短信",
                    linkedMapOf("phone" to "string", "content" to "string", "simSlot" to "number"),
                ),
            ),
        )
        // required 取第一个键（构造函数约定）：phone 必填，其余不标
        assertTrue(text.contains("phone(string, 必填)"))
        assertTrue(text.contains("content(string)"))
        assertTrue(text.contains("simSlot(number)"))
        assertFalse("无参提示不应出现在有参工具上", text.contains("无参"))
    }

    @Test
    fun `空清单给占位且不出现工具声明`() {
        val text = PtcSdkRenderer.render(emptyList())
        assertTrue(text.contains("没有可用的宿主工具声明"))
        assertFalse(text.contains("await tools."))
    }

    @Test
    fun `形状异常的条目跳过不拖垮整段`() {
        val text = PtcSdkRenderer.render(
            listOf(
                JSONObject().put("type", "function"), // 缺 function
                schema("get_time", "获取当前时间"),
                JSONObject().put("function", JSONObject().put("description", "缺名字")),
            ),
        )
        assertTrue(text.contains("get_time"))
        assertFalse(text.contains("缺名字"))
    }

    @Test
    fun `超限按条截断——不出现半条声明且带截断说明`() {
        val schemas = (1..50).map { schema("tool_$it", "工具 $it 的描述文字") }
        // 上限压到只装得下少数几条
        val text = PtcSdkRenderer.render(schemas, maxChars = 400)
        val kept = Regex("await tools\\.tool_(\\d+)\\(args\\)").findAll(text).count()
        assertTrue("至少保住一条完整声明", kept >= 1)
        assertTrue("已保留的声明必须完整（描述行都在）", text.contains("工具 1 的描述文字"))
        assertFalse("被丢弃的条目不得出现半条", text.contains("await tools.tool_50(args)"))
        assertTrue("截断说明必须出现", text.contains("未列出"))
        // 每条块都以完整 args 行收尾——半条声明的特征是缺 args 行
        text.split("\nawait tools.").drop(1).forEach { block ->
            assertTrue("每条声明必须带完整 args 行", block.contains("args:"))
        }
    }
}
