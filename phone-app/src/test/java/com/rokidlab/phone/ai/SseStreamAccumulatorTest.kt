package com.rokidlab.phone.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OpenAiService.SseStreamAccumulator（SSE 流式累积状态机）单测。
 *
 * 锁定历史上出过错的行为：content 增量拼接、tool_calls 按 index 跨 chunk
 * 分片拼接（name/arguments 增量式下发）、[DONE] 终止、非法行跳过。
 */
class SseStreamAccumulatorTest {

    // ── content 纯文本流 ──

    @Test
    fun `content 增量逐片拼接`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}")
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"，乐奇\"}}]}")
        val turn = acc.build()
        assertEquals("你好，乐奇", turn.content)
        assertTrue(turn.toolCalls.isEmpty())
    }

    @Test
    fun `onDelta 每次增量回调`() {
        val deltas = mutableListOf<String>()
        val acc = SseStreamAccumulator(onDelta = { deltas.add(it) })
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"A\"}}]}")
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"B\"}}]}")
        assertEquals(listOf("A", "B"), deltas)
    }

    @Test
    fun `DONE 终止后不再解析`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"前半\"}}]}")
        val cont = acc.onSseLine("data: [DONE]")
        assertFalse("收到 [DONE] 后应停止读取", cont)
        assertTrue(acc.hasFinished())
        // 终止后喂入的新行被忽略
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"不该进来\"}}]}")
        assertEquals("前半", acc.build().content)
    }

    @Test
    fun `非 data 行与非法 JSON 跳过不崩溃`() {
        val acc = SseStreamAccumulator()
        assertEquals(true, acc.onSseLine(": keep-alive"))
        assertEquals(true, acc.onSseLine(""))
        assertEquals(true, acc.onSseLine("data: not-json{{{"))
        assertEquals(true, acc.onSseLine("data: {\"choices\":[]}"))
        assertEquals(true, acc.onSseLine("data: {\"no\":\"choices\"}"))
        assertNull(acc.build().content)
        assertTrue(acc.build().toolCalls.isEmpty())
    }

    // ── tool_calls 增量拼接 ──

    @Test
    fun `tool_calls name arguments 跨 chunk 拼接`() {
        val acc = SseStreamAccumulator()
        // chunk1：只有 id + name 前缀
        acc.onSseLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":" +
                "[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"get_current_\",\"arguments\":\"{\\\"scope\\\":\\\"time\"}}]}}]}",
        )
        // chunk2：name 后缀 + arguments 增量
        acc.onSseLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":" +
                "[{\"index\":0,\"function\":{\"name\":\"time\",\"arguments\":\"\\\"}\"}}]}}]}",
        )
        val turn = acc.build()
        assertNull(turn.content)
        assertEquals(1, turn.toolCalls.size)
        val tc = turn.toolCalls[0]
        assertEquals("call_1", tc.id)
        assertEquals("get_current_time", tc.name)
        assertEquals("{\"scope\":\"time\"}", tc.arguments)
    }

    @Test
    fun `多个 tool_call 按 index 升序合并`() {
        val acc = SseStreamAccumulator()
        // index 1 先到，index 0 后到 → build 后按 index 升序
        acc.onSseLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":" +
                "[{\"index\":1,\"id\":\"call_b\",\"function\":{\"name\":\"tool_b\",\"arguments\":\"{}\"}}]}}]}",
        )
        acc.onSseLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":" +
                "[{\"index\":0,\"id\":\"call_a\",\"function\":{\"name\":\"tool_a\",\"arguments\":\"{}\"}}]}}]}",
        )
        val calls = acc.build().toolCalls
        assertEquals(listOf("tool_a", "tool_b"), calls.map { it.name })
        assertEquals(listOf("call_a", "call_b"), calls.map { it.id })
    }

    @Test
    fun `content 与 tool_calls 混流互不干扰`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"我先查一下\"}}]}")
        acc.onSseLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":" +
                "[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"get_time\",\"arguments\":\"{}\"}}]}}]}",
        )
        val turn = acc.build()
        assertEquals("我先查一下", turn.content)
        assertEquals(1, turn.toolCalls.size)
    }

    // ── onToolArgs（工具参数流式进度）──

    /** 用 org.json 拼一条 tool_calls 的 SSE 行：手写转义极易出错，这里交给库 */
    private fun toolCallLine(
        index: Int,
        id: String? = null,
        name: String? = null,
        args: String? = null,
    ): String {
        val fn = JSONObject()
        if (name != null) fn.put("name", name)
        if (args != null) fn.put("arguments", args)
        val tc = JSONObject().put("index", index).put("function", fn)
        if (id != null) tc.put("id", id)
        val delta = JSONObject().put("tool_calls", JSONArray().put(tc))
        return "data: " + JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("delta", delta)))
            .toString()
    }

    @Test
    fun `onToolArgs 报工具名与累计参数长度`() {
        // 上游拿「累计长度」直接展示("写到多大了")，因此契约是**累积**而不是本帧增量
        val events = mutableListOf<Pair<String, Int>>()
        val acc = SseStreamAccumulator(onToolArgs = { n, len -> events.add(n to len) })
        acc.onSseLine(toolCallLine(0, id = "c1", name = "save_code_file", args = "{\"file\":"))
        acc.onSseLine(toolCallLine(0, args = "\"app.js\","))
        assertEquals(listOf("save_code_file", "save_code_file"), events.map { it.first })
        assertEquals("{\"file\":".length, events[0].second)
        assertEquals("{\"file\":".length + "\"app.js\",".length, events[1].second)
    }

    @Test
    fun `工具名未到时不回调 onToolArgs`() {
        // name 与 arguments 可能分在不同 chunk（本帧只有 arguments）：上游要靠名字选文案，
        // 无名回调只会给它一个无从展示的数字
        val events = mutableListOf<Pair<String, Int>>()
        val acc = SseStreamAccumulator(onToolArgs = { n, len -> events.add(n to len) })
        acc.onSseLine(toolCallLine(0, args = "{\"a\":1}"))
        assertTrue("工具名未知时不该回调", events.isEmpty())
    }

    // ── 流完整性与流内错误帧（2026-11-29）──

    @Test
    fun `流内 error 帧立即终止并记录业务码`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine("data: {\"choices\":[{\"delta\":{\"content\":\"前半\"}}]}")
        val keep = acc.onSseLine(
            "data: {\"error\":{\"code\":11128,\"message\":\"channel rejected\"}}",
        )
        assertFalse("错误帧必须停止读取", keep)
        assertEquals("11128", acc.streamError?.code)
        assertEquals("channel rejected", acc.streamError?.message)
        assertFalse("错误帧不算正常终止", acc.isStreamComplete())
        assertEquals("前半", acc.build().content) // 已推送的部分保留，不伪造成功
    }

    @Test
    fun `finish_reason 与 DONE 都算终止信号`() {
        val byReason = SseStreamAccumulator()
        byReason.onSseLine(
            "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}",
        )
        assertTrue(byReason.isStreamComplete())

        val byDone = SseStreamAccumulator()
        byDone.onSseLine("data: [DONE]")
        assertTrue(byDone.isStreamComplete())

        // 干净半关：零产出且无任何终止信号 → 上层据此判静默失败
        val halfClosed = SseStreamAccumulator()
        halfClosed.onSseLine("data: {\"choices\":[]}")
        assertFalse(halfClosed.isStreamComplete())
    }

    /** 带 finish_reason 的 tool_call 行：截断场景必须用 org.json 拼，手写转义易错 */
    private fun truncatedToolLine(args: String, finish: String): String {
        val fn = JSONObject().put("name", "save_file").put("arguments", args)
        val tc = JSONObject().put("index", 0).put("id", "c1").put("function", fn)
        val choice = JSONObject()
            .put("delta", JSONObject().put("tool_calls", JSONArray().put(tc)))
            .put("finish_reason", finish)
        return "data: " + JSONObject().put("choices", JSONArray().put(choice)).toString()
    }

    @Test
    fun `max_tokens 截断的参数先自愈再保留调用`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(truncatedToolLine("{\"a\":1", "length"))
        val calls = acc.build().toolCalls
        assertEquals(1, calls.size)
        assertEquals("{\"a\":1}", calls[0].arguments)
    }

    @Test
    fun `max_tokens 截断且无法自愈的调用被丢弃`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(truncatedToolLine("not-json", "length"))
        assertTrue("不可执行的半截调用不该下发", acc.build().toolCalls.isEmpty())
    }

    @Test
    fun `非 length 结束不触发截断修复保持原行为`() {
        // 等价性：没被 max_tokens 截断时，参数原样保留（即使看起来不完整）
        val acc = SseStreamAccumulator()
        acc.onSseLine(truncatedToolLine("{\"a\":1", "stop"))
        assertEquals("{\"a\":1", acc.build().toolCalls[0].arguments)
    }

    // ── token 成本口径（2026-11-29）──

    @Test
    fun `缓存命中多字段取最大且不把缺失编成0`() {
        val both = JSONObject(
            """{"usage":{"prompt_tokens":100,"completion_tokens":10,
               "prompt_cache_hit_tokens":30,"prompt_tokens_details":{"cached_tokens":50}}}""",
        )
        assertEquals(50, parseTokenUsage(both)?.promptCacheHitTokens)

        val onlyDeepSeek = JSONObject(
            """{"usage":{"prompt_tokens":100,"prompt_cache_hit_tokens":30}}""",
        )
        assertEquals(30, parseTokenUsage(onlyDeepSeek)?.promptCacheHitTokens)

        // 上游没给该字段 = null，不是 0（0 是"确实没命中"，两者面板上必须分开）
        val none = JSONObject("""{"usage":{"prompt_tokens":100}}""")
        assertNull(parseTokenUsage(none)?.promptCacheHitTokens)
    }

    @Test
    fun `max_tokens 按窗口收敛且未知窗口不动`() {
        assertEquals(8192, OpenAiService.capByWindow(8192, 0))       // 未知窗口：零改动
        assertEquals(8192, OpenAiService.capByWindow(8192, 128000))  // 大窗口：不收敛
        assertEquals(2048, OpenAiService.capByWindow(8192, 4096))    // 小窗口：砍半
        assertEquals(16000, OpenAiService.capByWindow(32000, 32000))
        assertEquals(1024, OpenAiService.capByWindow(8192, 1024))    // 下限兜底
    }

    // ── 响应侧不许静默丢（2026-11-30 抄 DSH 流完整性契约）──

    /** 构造一条 delta.tool_calls 里带指定形状条目的标准 SSE 行 */
    private fun rawToolLine(tc: JSONObject): String {
        val choice = JSONObject().put("delta", JSONObject().put("tool_calls", JSONArray().put(tc)))
        return "data: " + JSONObject().put("choices", JSONArray().put(choice)).toString()
    }

    @Test
    fun `缺 function 键的工具调用条目被计数不静默`() {
        // 2026-11-30 Trae 真机事故形状：私有 function_call 键未被翻译层处理的漏网条目
        val acc = SseStreamAccumulator()
        acc.onSseLine(
            rawToolLine(
                JSONObject().put("index", 0).put("id", "call_x")
                    .put("function_call", JSONObject().put("name", "get_weather").put("arguments", "{\"")),
            ),
        )
        val turn = acc.build()
        assertTrue("形状未翻译 ⇒ 无法产出可执行调用", turn.toolCalls.isEmpty())
        assertEquals("必须留下丢弃计数（不许静默消失）", 1, acc.droppedToolCallFrames)
    }

    @Test
    fun `纯垃圾空帧不误报计数`() {
        // 三样全无（无 id / 无 function_call / 无 name）才算可安全忽略的空帧
        val acc = SseStreamAccumulator()
        acc.onSseLine(rawToolLine(JSONObject().put("index", 3)))
        acc.build()
        assertEquals(0, acc.droppedToolCallFrames)
    }

    @Test
    fun `正常形状不计数`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(
            rawToolLine(
                JSONObject().put("index", 0).put("id", "c1")
                    .put("function", JSONObject().put("name", "get_weather").put("arguments", "{}")),
            ),
        )
        assertEquals(1, acc.build().toolCalls.size)
        assertEquals(0, acc.droppedToolCallFrames)
    }
}
