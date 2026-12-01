package com.rokidlab.phone.ai.trae

import com.rokidlab.phone.ai.ChatProtocolAdapter
import com.rokidlab.phone.ai.UpstreamProtocolException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Trae SOLO 私有协议适配器（2026-11-29）。
 *
 * 协议来源：`azmiao/trae2api-web`（Go，基于 Sliverkiss/traework2api 二次开发）的
 * `internal/upstream/{payload.go, sse_test.go}` 与其 `docs/RESEARCH.md` 实测笔记。
 * 关键事实（勿凭空改）：
 *  - 聊天端点：`POST {agent}/api/agent/v3/llm_utils_chat`，`function` 固定 `solo_work_lite`；
 *  - 上游只走**流式**（强制 `stream:true`），非流式由 Lab 侧聚合（见 [OpenAiService]）；
 *  - `messages[].content` 必须是 `[{type:"text",text:…}]` 数组；
 *  - `tools[].function.parameters` 必须是 **JSON 字符串**（上游 Go struct 是 string 类型）；
 *  - 响应 SSE：`event:output` 的 `data` 里 `response`/`reasoning_content`/`tool_calls`，
 *    `event:token_usage` 给用量，`event:done` 给 finish_reason，`event:error` 报错。
 *
 * ⚠️ 本类**无状态跨请求**：`pendingEvent` 是单次流内的跨行状态，每次请求 new 一个实例。
 */
class TraeProtocolAdapter : ChatProtocolAdapter {

    /** 上一个 `event:` 声明的类型（SSE 是「event 行 + data 行」成对出现） */
    private var pendingEvent: String = ""

    override fun endpoint(baseUrl: String): String {
        val base = baseUrl.trimEnd('/')
        return if (base.endsWith("/llm_utils_chat")) base else "$base/llm_utils_chat"
    }

    // ═══════════════════ 请求体改写（照搬 payload.go PrepareBody）═══════════════════

    override fun rewriteRequestBody(body: JSONObject): JSONObject {
        val obj = JSONObject(body.toString()) // 深拷贝，绝不原地改调用方的对象
        obj.put("stream", true)
        obj.put("function", FUNCTION)

        // ① messages[].content 字符串 → [{type:text,text}]；assistant 的 tool_calls 转 function_call
        obj.optJSONArray("messages")?.let { msgs ->
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                val role = m.optString("role")

                // assistant 消息回传 tool_calls：OpenAI function{} → 上游 function_call{}
                if (role == "assistant") {
                    m.optJSONArray("tool_calls")?.let { tcs ->
                        val kept = JSONArray()
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(j) ?: continue
                            tc.optJSONObject("function")?.let { fn ->
                                tc.put("function_call", fn)
                                tc.remove("function")
                            }
                            // 上游要求 FunctionCall.Name 必填：无 name 的剔除（否则整请求解析失败）
                            val name = tc.optJSONObject("function_call")?.optString("name").orEmpty()
                            if (name.isBlank()) continue
                            kept.put(tc)
                        }
                        if (kept.length() == 0) m.remove("tool_calls") else m.put("tool_calls", kept)
                    }
                }

                // content：字符串转数组；已是数组（多模态）就透传；缺键/null 跳过
                if (!m.has("content") || m.isNull("content")) continue
                val raw = m.opt("content")
                if (raw is String) {
                    m.put("content", JSONArray().put(JSONObject().put("type", "text").put("text", raw)))
                }
            }
        }

        // ② model → config_name + model（上游两个字段都要，缺一个 4001）
        val model = obj.optString("model").trim().ifBlank { DEFAULT_MODEL }
        obj.put("config_name", model)
        obj.put("model", model)

        normalizeToolChoice(obj)
        normalizeTools(obj)
        clampMaxTokens(obj)
        return obj
    }

    /**
     * 🚨 **输出预算封顶，防静默 5× 计费**（2026-11-29，社区实测陷阱）。
     *
     * 上游判「要不要开 Max 模式」的规则是 `max_tokens > 该模型在当前 function 下的 dev 窗口`，
     * 一旦越界就**静默开 Max、按约 5 倍倍率扣积分**（实测 glm-5.3 x0.46 → x2.3），
     * 而界面上没有任何提示——表现为「额度掉得莫名奇妙快」。
     *
     * Trae CN 目录里模型的 `prompt_max_tokens` 存的是 **Max 模式下的值**（≈936000），
     * 真实 dev 窗口只有 116000~200000。所以不能拿目录里的数字当预算。
     * Lab 自己的预算（默认 8192 / 思考 32000 / 续做 64000）本就低于 116000，
     * 这里再兜一道：任何情况下都不超过 [MAX_SAFE_MAX_TOKENS]，杜绝越界开 Max。
     */
    private fun clampMaxTokens(obj: JSONObject) {
        if (!obj.has("max_tokens")) return
        val v = obj.optInt("max_tokens", 0)
        if (v > MAX_SAFE_MAX_TOKENS) obj.put("max_tokens", MAX_SAFE_MAX_TOKENS)
    }

    /**
     * tool_choice 归一化：上游字段是**字符串**类型，不认 OpenAI 的对象形态。
     *  - `none`/`{type:none}` → 删 tool_choice + 删 tools/functions
     *  - `{type:auto|required}` → 字符串
     *  - `{type:function, function:{name}}` → 字符串 name
     *  - 其他 → 删除（不猜）
     */
    private fun normalizeToolChoice(obj: JSONObject) {
        if (!obj.has("tool_choice")) return
        when (val tc = obj.opt("tool_choice")) {
            is String -> if (tc.equals("none", ignoreCase = true)) {
                obj.remove("tool_choice")
                obj.remove("tools")
                obj.remove("functions")
            }
            is JSONObject -> when (tc.optString("type").lowercase()) {
                "none" -> {
                    obj.remove("tool_choice")
                    obj.remove("tools")
                    obj.remove("functions")
                }
                "auto", "required" -> obj.put("tool_choice", tc.optString("type").lowercase())
                "function" -> {
                    val name = tc.optJSONObject("function")?.optString("name").orEmpty()
                        .ifBlank { tc.optString("name") }
                    obj.put("tool_choice", name.ifBlank { "auto" })
                }
                else -> obj.remove("tool_choice")
            }
            else -> obj.remove("tool_choice")
        }
    }

    /**
     * tools 归一化：`function.parameters` 对象 → JSON 字符串（上游 Go struct 是 string）；
     * 非 map 或缺 function 的条目整条剔除（否则上游反序列化整体失败）。
     */
    private fun normalizeTools(obj: JSONObject) {
        val list = obj.optJSONArray("tools") ?: return
        if (list.length() == 0) return
        val out = JSONArray()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: continue
            if (fn.has("parameters") && !fn.isNull("parameters")) {
                fn.optJSONObject("parameters")?.let { params ->
                    fn.put("parameters", params.toString())
                }
            }
            out.put(t)
        }
        if (out.length() == 0) obj.remove("tools") else obj.put("tools", out)
    }

    // ═══════════════════ SSE 翻译（Trae event/data → OpenAI data:）═══════════════════

    override fun translateSseLine(line: String): List<String> {
        // 空行是 SSE 的事件分隔符，无内容可翻
        if (line.isBlank()) return emptyList()

        if (line.startsWith("event:")) {
            pendingEvent = line.removePrefix("event:").trim()
            return emptyList()
        }
        if (!line.startsWith("data:")) return emptyList() // id:/retry: 等忽略

        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") {
            return if (payload == "[DONE]") listOf(DONE) else emptyList()
        }
        val json = try {
            JSONObject(payload)
        } catch (_: Exception) {
            return emptyList() // 非 JSON 的 data 行直接丢（上游偶发心跳）
        }

        return when (pendingEvent) {
            "output" -> translateOutput(json)
            // ⚠️ extra_info **必须丢弃**：它重复推送与 output 相同的 reasoning_content
            //   （真实样例里 output 帧已带"让我想想"，extra_info 又推一遍）。转发会让
            //   累积器的思考内容翻倍，多轮回传时污染上下文。
            "extra_info" -> emptyList()
            "token_usage" -> listOf("data: " + JSONObject().put("usage", usageOf(json)))
            "done" -> {
                val fr = json.optString("finish_reason").ifBlank { "stop" }
                listOf(
                    "data: " + JSONObject().put(
                        "choices",
                        JSONArray().put(
                            JSONObject().put("delta", JSONObject()).put("finish_reason", fr),
                        ),
                    ),
                    DONE,
                )
            }
            "error" -> throw UpstreamProtocolException(
                code = json.optInt("code", 0),
                message = json.optString("message").ifBlank { payload.take(200) },
            )
            // metadata / timing_cost / 未知事件：无正文价值，丢弃
            else -> emptyList()
        }
    }

    /**
     * `event:output` → content / reasoning / tool_calls 三种增量（可同帧并存）。
     *
     * 🚨 tool_calls 必须**翻译**不能透传（2026-11-30 真机原始帧实锤）：上游条目形状是
     * `{"index":0,"id":"call_…","type":"function","function_call":{"name","arguments"},
     *   "partial_arguments":null,"namespace":null}` —— 用的是 **`function_call` 键**
     * （与请求方向 assistant 回传的形状对称，见 rewriteRequestBody ①）；而
     * `SseStreamAccumulator` 只认 OpenAI 的 `function` 键，透传的条目会在
     * `optJSONObject("function") ?: continue` 处被**静默丢弃** —— 表现为
     * 「模型明明每次都调了 get_weather+get_location（原始帧 358 个 tool_calls 帧），
     *   App 侧却 toolCalls=0、content=null → 逃生舱升全量 → 连空 → 兜底话术」。
     * arguments 仍是分片增量（首帧 name+`{"`，续帧 id 为空串只带 arguments 余量），
     * index 分段拼接语义与 OpenAI 一致，累积器原样可用。
     */
    private fun translateOutput(json: JSONObject): List<String> {
        val out = mutableListOf<String>()

        val reasoning = if (json.isNull("reasoning_content")) "" else json.optString("reasoning_content")
        if (reasoning.isNotEmpty()) {
            out += "data: " + chunkOf(delta = JSONObject().put("reasoning_content", reasoning))
        }
        val content = if (json.isNull("response")) "" else json.optString("response")
        if (content.isNotEmpty()) {
            out += "data: " + chunkOf(delta = JSONObject().put("content", content))
        }
        val tcs = json.optJSONArray("tool_calls")
        if (tcs != null && tcs.length() > 0) {
            val converted = JSONArray()
            for (i in 0 until tcs.length()) {
                val tc = tcs.optJSONObject(i) ?: continue
                tc.optJSONObject("function_call")?.let { fc ->
                    tc.put(
                        "function",
                        JSONObject()
                            .put("name", if (fc.isNull("name")) "" else fc.optString("name"))
                            .put("arguments", if (fc.isNull("arguments")) "" else fc.optString("arguments")),
                    )
                    tc.remove("function_call")
                }
                // 上游私有键对累积器无意义，剥掉防下游误读（partial_arguments 从未见到非 null）
                tc.remove("partial_arguments")
                tc.remove("namespace")
                converted.put(tc)
            }
            if (converted.length() > 0) {
                out += "data: " + chunkOf(delta = JSONObject().put("tool_calls", converted))
            }
        }
        return out
    }

    private fun chunkOf(delta: JSONObject): JSONObject = JSONObject().put(
        "choices",
        JSONArray().put(JSONObject().put("delta", delta)),
    )

    /** Trae 用量字段名与 OpenAI 一致，只补 total/reasoning */
    private fun usageOf(json: JSONObject): JSONObject {
        val prompt = json.optInt("prompt_tokens", 0)
        val completion = json.optInt("completion_tokens", 0)
        return JSONObject()
            .put("prompt_tokens", prompt)
            .put("completion_tokens", completion)
            .put("total_tokens", json.optInt("total_tokens", prompt + completion))
    }

    companion object {
        /** 上游端点 host（国内版；`mchost.guru` 是 Trae 的 API 网关域名） */
        const val AGENT_HOST = "https://trae-api-cn.mchost.guru"

        /** 写进 AiConfig.baseUrl（适配器再拼 /llm_utils_chat） */
        const val CHAT_BASE_URL = "$AGENT_HOST/api/agent/v3"

        /**
         * 推理用的 function。
         *
         * 🚨 **必须是 `solo_agent`，不是 `solo_work_lite`**（2026-11-29 真机纠正）：
         * `solo_work_lite` 是**旧 TRAE SOLO 客户端**的分组名；SOLO 已于 2026-10-11 并入
         * Trae CN IDE，现役桌面版的分组是 `solo_agent` / `chat_v3` / `builder_v3`。
         * 旧名虽然"还能推理"（同 appId），但：
         *  - 它的模型桶与桌面选择器**不是同一批** ⇒ 列表跟桌面版对不上（真机实测症状）；
         *  - 档位/上下文窗口按 (模型 × 分组) 配对，查不到 `solo_work_lite` 键 ⇒
         *    思考档位静默失效、窗口退回兜底值。
         */
        const val FUNCTION = "solo_agent"

        /**
         * 模型选择器的唯一数据源 = **`solo_agent`** 单组（2026-11-29 桌面缓存实证）。
         *
         * 🚨 纠正：早前误判为「solo_agent + chat_v3 + builder_v3 三组并集」，那是错的——
         * 桌面 Trae CN 的 state.vscdb 里 `<uid>:AI.agent.model.model_list_map` 中，
         * 用户实际看到的选择器就是 `solo_agent` 一组（24 个模型，如 GLM-5.4 / Kimi-K3.1）。
         * `chat_v3` / `builder_v3` 是另一台机器上不同 profile 的桶（`config_name` 为 null、
         * display_name 只有短名），并进来会重复展示同一批模型。故只查 [FUNCTION] 单组。
         */
        val CATALOG_FUNCTIONS = listOf(FUNCTION)

        /** 默认模型（上游 config_name） */
        const val DEFAULT_MODEL = "glm-5.2"

        /**
         * 输出预算安全上限 = Trae CN 目录里**最小 dev 窗口**（116000）再留余量。
         * 超过它上游会静默开 Max 模式按 ~5× 扣积分（见 [clampMaxTokens]）。
         */
        const val MAX_SAFE_MAX_TOKENS = 100_000

        private const val DONE = "data: [DONE]"
    }
}
