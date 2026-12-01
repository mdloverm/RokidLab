package com.rokidlab.phone.ai.trae

import com.rokidlab.phone.ai.SseStreamAccumulator
import com.rokidlab.phone.ai.UpstreamProtocolException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Trae 协议单测（2026-11-29）。
 *
 * 值钱的是**端到端**用例：把上游真实 SSE fixture（照抄 trae2api-web
 * `internal/upstream/sse_test.go` 的 soloSSEFixture）逐行喂给
 * [TraeProtocolAdapter] → 翻译结果喂 [SseStreamAccumulator] → 断言最终 ChatTurn。
 * 这条链路只要有一环错（事件名、字段名、[DONE] 时机），真机上就是"能连上但不出字"。
 */
class TraeAuthTest {

    // ═══════════════ 登录 URL / 回调解析 ═══════════════

    @Test
    fun `buildLoginUrl 带齐回调与设备参数`() {
        val url = TraeAuth.buildLoginUrl("m".repeat(32), "d".repeat(32), "http://127.0.0.1:17864/authorize")
        assertTrue(url.startsWith("https://www.trae.cn/authorization?"))
        // 上游缺这些参数会卡在登录页/回调不回本机
        assertTrue(url.contains("client_id=en1oxy7wnw8j9n"))
        assertTrue(url.contains("auth_from=solo"))
        assertTrue(url.contains("login_channel=native_ide"))
        assertTrue(url.contains("auth_callback_url=http%3A%2F%2F127.0.0.1%3A17864%2Fauthorize"))
        assertTrue(url.contains("machine_id=${"m".repeat(32)}"))
        assertTrue(url.contains("device_id=${"d".repeat(32)}"))
        // 版本号决定模型可用性，必须带（CN IDE 3.4.2，不是旧 SOLO 的 0.1.52）
        assertTrue(url.contains("x_app_version=3.4.2"))
    }

    @Test
    fun `traceId 取拼接尾部16位`() {
        assertEquals("cdefghijklmnopqr", TraeAuth.traceId("abcd", "efghijklmnopqr"))
        assertEquals("0000000000000001", TraeAuth.traceId("", "1"))
    }

    @Test
    fun `parseCallback 取 refreshToken 与 userInfo`() {
        val userInfo = """{"UserID":"12345","ScreenName":"老王","TenantID":"ent-1"}"""
        val url = "http://127.0.0.1:17864/authorize?refreshToken=RT-abc" +
            "&userInfo=" + java.net.URLEncoder.encode(userInfo, "UTF-8")
        val info = TraeAuth.parseCallback(url)
        assertNotNull(info)
        assertEquals("RT-abc", info!!.refreshToken)
        assertEquals("12345", info.uid)
        assertEquals("老王", info.nickname)
        // ⚠️ 回调字段名是 TenantID，不是 enterpriseId
        assertEquals("ent-1", info.enterpriseId)
    }

    @Test
    fun `parseCallback 解双重编码的 userInfo`() {
        val userInfo = """{"UserID":"9","ScreenName":"张三"}"""
        val once = java.net.URLEncoder.encode(userInfo, "UTF-8")
        val twice = java.net.URLEncoder.encode(once, "UTF-8")
        val info = TraeAuth.parseCallback("http://127.0.0.1:1/authorize?refreshToken=R&userInfo=$twice")
        assertEquals("9", info?.uid)
    }

    @Test
    fun `parseCallback 缺 refreshToken 时回退 userJwt`() {
        val userJwt = """{"Token":"AT-1","RefreshToken":"RT-2","TokenExpireAt":1786847930141}"""
        val info = TraeAuth.parseCallback(
            "http://127.0.0.1:1/authorize?userJwt=" + java.net.URLEncoder.encode(userJwt, "UTF-8"),
        )
        assertEquals("RT-2", info?.refreshToken)
        assertEquals("", info?.accessToken) // 有 refresh 就不走 userJwt.Token 兜底
    }

    @Test
    fun `parseCallback 无 refresh 也无 userJwt 返回 null`() {
        assertNull(TraeAuth.parseCallback("http://127.0.0.1:1/authorize"))
    }

    @Test
    fun `normalizeExpire 毫秒转秒`() {
        assertEquals(1786847930L, TraeAuth.normalizeExpire(1786847930141L))
        assertEquals(1786847930L, TraeAuth.normalizeExpire(1786847930L))
    }

    // ═══════════════ 模型目录 / 积分 ═══════════════

    @Test
    fun `parseModels 取 config_name 与显示名且保序`() {
        val json = """
            {"config_info_list":[
              {"config_name":"glm-5.4","display_config":{"display_name":"GLM-5.4"}},
              {"config_name":"lite","display_config":{"display_name":"Lite"}},
              {"display_config":{"display_name":"无ID"}}
            ]}
        """.trimIndent()
        val list = TraeAuth.parseModels(json)
        assertEquals(2, list.size) // 无 config_name 的条目丢弃
        assertEquals("glm-5.4", list[0].id)
        assertEquals("GLM-5.4", list[0].name)
        assertEquals("lite", list[1].id)
    }

    @Test
    fun `parseModels 兼容顶层 display_name（桌面缓存结构）`() {
        // 桌面 state.vscdb / 部分上游响应把显示名放顶层，不是 display_config.display_name
        val json = """
            {"config_info_list":[
              {"config_name":"glm-5.4","display_name":"GLM-5.4"},
              {"config_name":"kimi-k3","display_name":"Kimi-K3","display_config":{"display_name":"内层优先"}}
            ]}
        """.trimIndent()
        val list = TraeAuth.parseModels(json)
        assertEquals(2, list.size)
        assertEquals("GLM-5.4", list[0].name) // 顶层生效
        assertEquals("内层优先", list[1].name) // 两处都有时内层优先
    }

    // ═══════════════ 积分倍率（各平台自己的优惠体系，字段在 JSON 字符串里）═══════════════

    @Test
    fun `rateOf 从 features 字符串取国内版倍率`() {
        // 国内版：features（JSON 字符串）→ consumption_rate.data.rate
        val row = JSONObject().put(
            "features",
            """{"consumption_rate":{"data":{"rate":0.8}}}""",
        )
        assertEquals(0.8, TraeAuth.rateOf(row)!!, 0.0001)
    }

    @Test
    fun `rateOf 兼容 features 直接给对象`() {
        val row = JSONObject().put(
            "features",
            JSONObject().put(
                "consumption_rate",
                JSONObject().put("data", JSONObject().put("rate", 0.06)),
            ),
        )
        assertEquals(0.06, TraeAuth.rateOf(row)!!, 0.0001)
    }

    @Test
    fun `rateOf 从 cost manual_usage 取国际版倍率`() {
        // 国际版实测：cost.data.manual_usage（1 = 原价）
        val row = JSONObject().put(
            "display_contact_config",
            """{"cost":{"data":{"manual_usage":1}}}""",
        )
        assertEquals(1.0, TraeAuth.rateOf(row)!!, 0.0001)
    }

    @Test
    fun `rateOf 未声明返回 null 且 0 是合法倍率`() {
        // 上游没声明 ⇒ null（调用方不得补 1 或猜值：「未声明」≠「×1」）
        assertNull(TraeAuth.rateOf(JSONObject()))
        assertNull(TraeAuth.rateOf(JSONObject().put("features", """{"other":1}""")))
        // 坏 JSON 也不抛
        assertNull(TraeAuth.rateOf(JSONObject().put("features", "{broken")))
        // rate=0 表示免费，是有效值，不能被当成"缺失"
        assertEquals(0.0, TraeAuth.rateOf(JSONObject().put(
            "features",
            """{"consumption_rate":{"data":{"rate":0}}}""",
        ))!!, 0.0001)
    }

    @Test
    fun `parseModels 每行带上倍率`() {
        val json = """
            {"config_info_list":[
              {"config_name":"k3","features":"{\"consumption_rate\":{\"data\":{\"rate\":1.83}}}"},
              {"config_name":"glm-flash","features":"{\"consumption_rate\":{\"data\":{\"rate\":0.06}}}"},
              {"config_name":"unknown"}
            ]}
        """.trimIndent()
        val list = TraeAuth.parseModels(json)
        assertEquals(1.83, list[0].rate!!, 0.0001)
        assertEquals(0.06, list[1].rate!!, 0.0001)
        assertNull(list[2].rate) // 未声明
    }

    @Test
    fun `fmtRate 去掉尾随零且最多两位`() {
        // 各平台官方写法不同（WB x0.11 / Trae 0.8x），统一丢尾随 0 后两边都能原样对上
        assertEquals("0.15", com.rokidlab.phone.store.fmtRate(0.15))
        assertEquals("0.5", com.rokidlab.phone.store.fmtRate(0.50))
        assertEquals("0.8", com.rokidlab.phone.store.fmtRate(0.8))
        assertEquals("1", com.rokidlab.phone.store.fmtRate(1.0))
        assertEquals("1.83", com.rokidlab.phone.store.fmtRate(1.83))
        assertEquals("0", com.rokidlab.phone.store.fmtRate(0.0))
    }

    @Test
    fun `parseCredits 聚合 limit 减 used 且负数归零`() {
        val json = """
            {"user_entitlement_pack_list":[
              {"entitlement_base_info":{"quota":{"credits_limit":2000}},"usage":{"credits_amount":300}},
              {"entitlement_base_info":{"quota":{"credits_limit":100}},"usage":{"credits_amount":150}},
              {"entitlement_base_info":{"quota":{"credits_limit":0}},"usage":{"credits_amount":5}}
            ]}
        """.trimIndent()
        // 2000-300=1700，100-150 归 0，limit=0 那条跳过
        assertEquals(1700, TraeAuth.parseCredits(json))
    }

    @Test
    fun `parseCredits 无权益包返回 null`() {
        assertNull(TraeAuth.parseCredits("""{"user_entitlement_pack_list":[]}"""))
        assertNull(TraeAuth.parseCredits("{broken"))
    }

    // ═══════════════ 请求体改写（照搬 payload.go 语义）═══════════════

    private fun rewrite(src: String): JSONObject =
        TraeProtocolAdapter().rewriteRequestBody(JSONObject(src))

    @Test
    fun `rewrite 强制 stream 与 function`() {
        val out = rewrite("""{"model":"glm-5.2","messages":[{"role":"user","content":"hi"}]}""")
        assertEquals(true, out.getBoolean("stream"))
        // 🚨 必须是 solo_agent（CN 桌面版现役分组），不是旧 SOLO 的 solo_work_lite
        assertEquals("solo_agent", out.getString("function"))
        // 上游两个字段都要，缺一个 4001
        assertEquals("glm-5.2", out.getString("config_name"))
        assertEquals("glm-5.2", out.getString("model"))
    }

    @Test
    fun `目录只查 solo_agent 单组（桌面缓存实证，防重复）`() {
        // 桌面 state.vscdb 里 <uid>:AI.agent.model.model_list_map 的 solo_agent 数组
        // 就是用户看到的选择器（24 项）；chat_v3/builder_v3 是别的 profile 的桶，
        // 并进来会让同一批模型重复显示。故目录只查单组。
        assertEquals(listOf("solo_agent"), TraeProtocolAdapter.CATALOG_FUNCTIONS)
        // 推理用的 function 必须在目录分组里（否则目录里选的模型在推理时查不到档位/窗口）
        assertTrue(TraeProtocolAdapter.FUNCTION in TraeProtocolAdapter.CATALOG_FUNCTIONS)
    }

    @Test
    fun `目录以桌面快照为白名单 上游多返回的模型不进面板`() {
        // 用户反馈"除了显示的还有 50 多个"：上游 get_detail_param 返回全量配置，
        // 桌面 UI 二次过滤才显示 24 个。列表必须以桌面快照为准，上游只刷新倍率/显示名。
        val live = listOf(
            TraeAuth.ModelEntry("glm-5.4", "上游改名", 0.99),   // 白名单内：刷新
            TraeAuth.ModelEntry("internal-tiny-model", "内部小模型", 0.01), // 白名单外：丢弃
            TraeAuth.ModelEntry("chat_v3-only-model", "别的分组", 0.5),      // 白名单外：丢弃
        )
        val merged = TraeAuth.mergeWithSnapshot(live)
        // 数量恒等于桌面快照 24，上游多返回的不进来
        assertEquals(24, merged.size)
        assertTrue(merged.none { it.id == "internal-tiny-model" || it.id == "chat_v3-only-model" })
        // 白名单内：倍率与显示名被上游刷新
        val glm = merged.first { it.id == "glm-5.4" }
        assertEquals(0.99, glm.rate!!, 0.0001)
        assertEquals("上游改名", glm.name)
        // 白名单内但上游没返回的：保持快照值不变
        val seed = merged.first { it.id == "Doubao-Seed-2.1-Turbo" }
        assertEquals(0.2, seed.rate!!, 0.0001)
        assertEquals("Seed-2.1-Turbo", seed.name)
    }

    @Test
    fun `Remote目录只取solo_agent组 显示名与倍率来自features字符串`() {
        // 桌面选择器真正的数据源 = solo.trae.cn/api/remote/v1/models 的 solo_agent 组。
        // get_detail_param 是 Wire 全量 84 个（多出 50+ 的根因），不能用。
        val json = """
            {"code":0,"data":{"list":[
              {"function":"solo_agent","models":[
                {"name":"glm-5.4","display_name":"GLM-5.4","features":"{\"consumption_rate\":{\"enable\":true,\"data\":{\"rate\":0.78}}}"},
                {"name":"no-rate","display_name":"无倍率","features":"{}"}
              ]},
              {"function":"builder_v3","models":[
                {"name":"internal","display_name":"内部模型","features":"{}"}
              ]}
            ]}}
        """.trimIndent()
        val list = TraeAuth.parseRemoteModels(json)
        assertEquals(2, list.size) // 只取 solo_agent 组，builder_v3 的 internal 被排除
        assertEquals("glm-5.4", list[0].id)
        assertEquals("GLM-5.4", list[0].name)
        assertEquals(0.78, list[0].rate!!, 0.0001)
        assertEquals(null, list[1].rate) // 未声明倍率不补 1
    }

    @Test
    fun `max_tokens 超上限被压回防静默开Max多倍计费`() {
        // 社区实测：max_tokens > dev 窗口 ⇒ 上游静默开 Max、按 ~5 倍扣积分且无提示
        val out = rewrite("""{"model":"m","messages":[],"max_tokens":936000}""")
        assertEquals(TraeProtocolAdapter.MAX_SAFE_MAX_TOKENS, out.getInt("max_tokens"))

        // 正常预算原样保留（8192/32000/64000 都低于上限，不该被动）
        assertEquals(64000, rewrite("""{"model":"m","messages":[],"max_tokens":64000}""").getInt("max_tokens"))
        // 没带这个字段就不凭空加
        assertTrue(!rewrite("""{"model":"m","messages":[]}""").has("max_tokens"))
    }

    @Test
    fun `rewrite content 字符串转数组 已是数组则透传`() {
        val out = rewrite(
            """{"model":"m","messages":[
              {"role":"user","content":"hi"},
              {"role":"user","content":[{"type":"text","text":"already"}]}
            ]}""",
        )
        val msgs = out.getJSONArray("messages")
        val c0 = msgs.getJSONObject(0).getJSONArray("content")
        assertEquals("text", c0.getJSONObject(0).getString("type"))
        assertEquals("hi", c0.getJSONObject(0).getString("text"))
        // 已是数组：仍是一个元素数组，不被二次包裹
        val c1 = msgs.getJSONObject(1).getJSONArray("content")
        assertEquals(1, c1.length())
        assertEquals("already", c1.getJSONObject(0).getString("text"))
    }

    @Test
    fun `rewrite tools parameters 转字符串`() {
        val out = rewrite(
            """{"model":"m","messages":[],"tools":[
              {"type":"function","function":{"name":"f","parameters":{"type":"object","properties":{}}}}
            ]}""",
        )
        val fn = out.getJSONArray("tools").getJSONObject(0).getJSONObject("function")
        // 上游 Go struct 是 string 类型：必须是字符串，不能是对象
        assertTrue(fn.get("parameters") is String)
        assertTrue(fn.getString("parameters").contains("\"type\":\"object\""))
    }

    @Test
    fun `rewrite assistant tool_calls 转 function_call 并剔除无名`() {
        val out = rewrite(
            """{"model":"m","messages":[{"role":"assistant","content":null,"tool_calls":[
              {"id":"c1","type":"function","function":{"name":"f","arguments":"{}"}},
              {"id":"c2","type":"function","function":{"arguments":"{}"}}
            ]}]}""",
        )
        val tcs = out.getJSONArray("messages").getJSONObject(0).getJSONArray("tool_calls")
        assertEquals(1, tcs.length()) // 无名的那条被剔除
        val tc = tcs.getJSONObject(0)
        assertTrue(tc.has("function_call"))
        assertTrue(!tc.has("function"))
        assertEquals("f", tc.getJSONObject("function_call").getString("name"))
    }

    @Test
    fun `rewrite tool_choice 归一化为字符串`() {
        val fnChoice = rewrite(
            """{"model":"m","messages":[{"role":"user","content":"x"}],
               "tool_choice":{"type":"function","function":{"name":"get_weather"}},
               "tools":[{"type":"function","function":{"name":"get_weather"}}]}""",
        )
        assertEquals("get_weather", fnChoice.getString("tool_choice"))
        assertTrue(fnChoice.has("tools"))

        val none = rewrite(
            """{"model":"m","messages":[],"tool_choice":"none","tools":[{"type":"function","function":{"name":"f"}}]}""",
        )
        assertTrue(!none.has("tool_choice"))
        assertTrue(!none.has("tools")) // none 时 tools 一并撤掉
    }

    @Test
    fun `rewrite 不改调用方原对象`() {
        val src = JSONObject("""{"model":"m","messages":[{"role":"user","content":"hi"}]}""")
        TraeProtocolAdapter().rewriteRequestBody(src)
        // 深拷贝：原对象仍是字符串 content、没有 function 字段
        assertEquals("hi", src.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertTrue(!src.has("function"))
    }

    // ═══════════════ SSE 翻译：端到端（最值钱）═══════════════

    /** 上游真实结构（照抄 Go soloSSEFixture，token 无） */
    private val soloFixture = listOf(
        "id:1", "event:metadata", """data:{"model":"","session_id":"897f0f3f","prompt_completion_id":0}""", "",
        "id:2", "event:timing_cost", """data:{"name":"llm_raw_chat_v2","preprocess_timing":71}""", "",
        "event:output", """data:{"response":"中国","reasoning_content":"让我想想","tool_calls":null}""", "",
        "event:output", """data:{"response":"的首都是北京。","reasoning_content":"","tool_calls":null}""", "",
        "event:extra_info", """data:{"reasoning_content":"让我想想"}""", "",
        "event:token_usage", """data:{"prompt_tokens":21,"completion_tokens":142,"total_tokens":163,"reasoning_tokens":135}""", "",
        "event:done", """data:{"finish_reason":"stop"}""", "",
    )

    private fun runThrough(lines: List<String>): com.rokidlab.phone.ai.ChatTurn {
        val adapter = TraeProtocolAdapter()
        val acc = SseStreamAccumulator()
        for (line in lines) {
            for (translated in adapter.translateSseLine(line)) {
                if (!acc.onSseLine(translated)) break
            }
        }
        return acc.build()
    }

    @Test
    fun `端到端 真实流能出正文与思考`() {
        val turn = runThrough(soloFixture)
        assertEquals("中国的首都是北京。", turn.content)
        // ⚠️ extra_info 若被转发，这里会变成"让我想想让我想想"
        assertEquals("让我想想", turn.reasoning)
        assertEquals("stop", turn.finishReason)
        assertEquals(163, turn.usage?.totalTokens)
    }

    @Test
    fun `端到端 tool_calls 能解析（2026-11-30 真机原始帧实锤 function_call 形状）`() {
        // 🚨 真机实锤：上游 tool_calls 条目用 `function_call` 键（与请求方向 assistant 回传形状对称），
        //   不是 OpenAI 的 `function` 键。此前 fixture 想当然写成 OpenAI 形状 → 翻译层透传 →
        //   SseStreamAccumulator 静默丢弃 → 「模型每次都调了工具、App 侧 toolCalls=0」
        //   → 逃生舱升全量 117 工具连空三轮 → 兜底话术（2026-11-30 上午真机复现）。
        //   arguments 是分片增量：首帧 name+半截，续帧 id 为空串只带余量（index 分段拼接）。
        val turn = runThrough(
            listOf(
                "event:output",
                """data:{"response":"","reasoning_content":"The user asks about weather","tool_calls":null,"multimodal_contents":null,"phase":null}""",
                "",
                "event:output",
                """data:{"response":"","reasoning_content":"","tool_calls":[{"index":0,"id":"call_8efc2ecef3f6474ca7fb91c5","type":"function","function_call":{"name":"get_weather","arguments":"{\""},"partial_arguments":null,"namespace":null}],"multimodal_contents":null,"phase":null}""",
                "",
                "event:output",
                """data:{"response":"","reasoning_content":"","tool_calls":[{"index":0,"id":"","type":"function","function_call":{"name":"","arguments":"date\":\"all\"}"},"partial_arguments":null,"namespace":null},{"index":1,"id":"call_f148644666364e688c1e89a3","type":"function","function_call":{"name":"get_location","arguments":"{}"},"partial_arguments":null,"namespace":null}],"multimodal_contents":null,"phase":null}""",
                "",
                "event:done",
                """data:{"finish_reason":"tool_calls"}""",
            ),
        )
        assertEquals(2, turn.toolCalls.size)
        assertEquals("get_weather", turn.toolCalls[0].name)
        assertEquals("""{"date":"all"}""", turn.toolCalls[0].arguments)
        assertEquals("get_location", turn.toolCalls[1].name)
        assertEquals("{}", turn.toolCalls[1].arguments)
        assertEquals("tool_calls", turn.finishReason)
    }

    @Test
    fun `端到端 tool_calls 兼容 OpenAI function 形状（容错不回退）`() {
        val turn = runThrough(
            listOf(
                "event:output",
                """data:{"response":"","reasoning_content":"","tool_calls":[{"id":"call_a","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"北京\"}"},"index":0}]}""",
                "",
                "event:done",
                """data:{"finish_reason":"tool_calls"}""",
            ),
        )
        assertEquals(1, turn.toolCalls.size)
        assertEquals("get_weather", turn.toolCalls[0].name)
        assertEquals("""{"city":"北京"}""", turn.toolCalls[0].arguments)
        assertEquals("tool_calls", turn.finishReason)
    }

    @Test
    fun `error 事件抛带 code 的异常`() {
        val adapter = TraeProtocolAdapter()
        adapter.translateSseLine("event:error")
        try {
            adapter.translateSseLine("""data:{"code":4001,"message":"The param is invalid."}""")
            fail("应当抛 UpstreamProtocolException")
        } catch (e: UpstreamProtocolException) {
            assertEquals(4001, e.code)
            assertTrue(e.message!!.contains("param is invalid"))
        }
    }

    @Test
    fun `未知事件与心跳行不产出任何行`() {
        val adapter = TraeProtocolAdapter()
        assertTrue(adapter.translateSseLine("").isEmpty())
        assertTrue(adapter.translateSseLine("id:9").isEmpty())
        adapter.translateSseLine("event:metadata")
        assertTrue(adapter.translateSseLine("""data:{"session_id":"x"}""").isEmpty())
        // 非 JSON 的 data 行直接丢
        adapter.translateSseLine("event:output")
        assertTrue(adapter.translateSseLine("data:not-json").isEmpty())
    }

    @Test
    fun `endpoint 拼 llm_utils_chat 且幂等`() {
        val a = TraeProtocolAdapter()
        assertEquals(
            "https://trae-api-cn.mchost.guru/api/agent/v3/llm_utils_chat",
            a.endpoint("https://trae-api-cn.mchost.guru/api/agent/v3"),
        )
        // 已经带全路径时不重复拼
        assertEquals(
            "https://trae-api-cn.mchost.guru/api/agent/v3/llm_utils_chat",
            a.endpoint("https://trae-api-cn.mchost.guru/api/agent/v3/llm_utils_chat"),
        )
    }

    @Test
    fun `chatHeaders 用 Cloud-IDE-JWT 而非 Bearer`() {
        val c = TraeAuth.Credential(
            access = "AT", refresh = "RT", uid = "u1",
            machineId = "m1", deviceId = "d1", expiresAtMs = 0L,
        )
        val h = TraeAuth.chatHeaders(c)
        // ⚠️ Trae 上游只认 Cloud-IDE-JWT scheme；Bearer 被拒
        assertEquals("Cloud-IDE-JWT AT", h["Authorization"])
        assertEquals("AT", h["X-Cloudide-Token"])
        assertEquals("u1", h["X-Uid"])
        assertEquals("3.4.2", h["X-Ide-Version"])
        // buildId 是倍率注册表的筛选键，用错产品会回空壳
        assertEquals("1238630385922", h["X-Ide-Version-Code"])
        assertEquals("m1", h["X-Machine-Id"])
        assertEquals("d1", h["X-Device-Id"])
    }

    @Test
    fun `chunk 输出都是合法 OpenAI data 行`() {
        val adapter = TraeProtocolAdapter()
        adapter.translateSseLine("event:output")
        val lines = adapter.translateSseLine("""data:{"response":"hi","reasoning_content":""}""")
        assertEquals(1, lines.size)
        assertTrue(lines[0].startsWith("data: "))
        val body = JSONObject(lines[0].removePrefix("data: "))
        val delta = body.getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        assertEquals("hi", delta.getString("content"))
        // reasoning 为空时不应产出 reasoning 增量（否则 UI 会闪空思考块）
        assertTrue(!delta.has("reasoning_content"))
    }

    @Test
    fun `JSONArray 顺序在 翻译中不被重排`() {
        // 防 org.json 顺序敏感的隐式依赖：tool_calls 原样透传，下标不变
        val adapter = TraeProtocolAdapter()
        adapter.translateSseLine("event:output")
        val tcs = JSONArray()
            .put(JSONObject().put("id", "a").put("index", 0).put("function", JSONObject().put("name", "f1")))
            .put(JSONObject().put("id", "b").put("index", 1).put("function", JSONObject().put("name", "f2")))
        val lines = adapter.translateSseLine(
            JSONObject().put("response", "").put("tool_calls", tcs).toString().let { "data:$it" },
        )
        val delta = JSONObject(lines[0].removePrefix("data: "))
            .getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        val out = delta.getJSONArray("tool_calls")
        assertEquals("a", out.getJSONObject(0).getString("id"))
        assertEquals("b", out.getJSONObject(1).getString("id"))
    }

    @Test
    fun `parseQuery 处理空值与编码`() {
        val q = TraeAuth.parseQuery("a=1&b=&c=x%20y&&")
        assertEquals("1", q["a"])
        assertEquals("", q["b"])
        assertEquals("x y", q["c"])
    }
}
