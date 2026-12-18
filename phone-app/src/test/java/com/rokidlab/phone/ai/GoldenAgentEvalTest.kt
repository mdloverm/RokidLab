package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.session.AgentSessionStore
import com.rokidlab.phone.ai.session.MessageSource
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.TurnEndReason
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Agent 工具管线金标评测（纯 JVM，无网络/无模型）。
 *
 * 三类用例锁定「用户输入 → 工具被正确选中并执行」链路上所有确定性环节，防提示词/注册/解析回归：
 *   A. SSE 断线重连的重放安全语义（hasEmittedContent 判定是重连不发重复输出的关键）
 *   B. 工具声明完整性（新增工具忘写描述/漏 required/域未注册 → 立即红）
 *   C. 系统提示词路由准则（模型选工具的依据；条款被误删 → 立即红）
 */
class GoldenAgentEvalTest {

    private fun sse(json: String) = "data: $json"

    // ═══════════ A. SSE 重放安全语义（断线重连） ═══════════

    @Test
    fun `A1 工具增量已累积但 content 为空时可安全重放`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(sse("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"get_curr","arguments":"{\"q\""}}]}}]}"""))
        assertTrue("工具增量已开始", acc.hasStarted())
        assertFalse("content 未推送 UI，重放安全", acc.hasEmittedContent())
    }

    @Test
    fun `A2 content 增量一旦出现即不可安全重放`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(sse("""{"choices":[{"delta":{"content":"你"}}]}"""))
        assertTrue(acc.hasEmittedContent())
    }

    @Test
    fun `A3 reasoning_content 累积不影响重放安全性判定`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(sse("""{"choices":[{"delta":{"reasoning_content":"思考过程很长"}}]}"""))
        acc.onSseLine(sse("""{"choices":[{"delta":{"reasoning_content":"继续思考"}}]}"""))
        assertEquals(10, acc.reasoningChars)
        assertFalse("推理过程不推给 UI，重放安全", acc.hasEmittedContent())
    }

    @Test
    fun `A4 空转开始前 hasStarted 为 false`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(": keep-alive 注释行")
        acc.onSseLine(sse("""{"choices":[{"delta":{}}]}"""))
        assertFalse(acc.hasStarted())
        assertFalse(acc.hasEmittedContent())
    }

    @Test
    fun `A5 tool_call id 只在首帧出现也能关联到结果`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(sse("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_x","function":{"name":"control_music"}}]}}]}"""))
        // 后续分片不带 id（真实协议常见），仍应归并到 call_x
        acc.onSseLine(sse("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"songName\":\"晴天\"}"}}]}}]}"""))
        acc.onSseLine(sse("""data: [DONE]"""))
        val turn = acc.build()
        assertEquals(1, turn.toolCalls.size)
        assertEquals("call_x", turn.toolCalls[0].id)
        assertEquals("control_music", turn.toolCalls[0].name)
        assertEquals("""{"songName":"晴天"}""", turn.toolCalls[0].arguments)
    }

    @Test
    fun `A6 finish_reason length 截断可被诊断捕获`() {
        val acc = SseStreamAccumulator()
        acc.onSseLine(sse("""{"choices":[{"delta":{"content":"部分"},"finish_reason":null}]}"""))
        acc.onSseLine(sse("""{"choices":[{"delta":{},"finish_reason":"length"}]}"""))
        acc.onSseLine(sse("""data: [DONE]"""))
        assertEquals("length", acc.finishReason)
    }

    // ═══════════ B. 工具声明完整性 ═══════════

    @Test
    fun `B1 全部工具名唯一`() {
        val names = ToolRegistry.toolList.map { it.name }
        assertEquals("工具名重复会使命中/回填错乱", names.size, names.toSet().size)
    }

    @Test
    fun `B2 全部工具 schema 描述非兜底文案`() {
        // buildSchema 走兜底分支（"执行 X 工具"）= 新工具忘写声明，模型几乎不可能选中它
        ToolRegistry.toolList.forEach { meta ->
            val schema = ToolRegistry.buildSchema(meta)
            val desc = schema.getJSONObject("function").getString("description")
            assertTrue(
                "工具 ${meta.name} 的描述是兜底文案（忘写声明）",
                desc.isNotBlank() && !desc.startsWith("执行 ") || desc.length > 40,
            )
        }
    }

    @Test
    fun `B3 statusText 覆盖全部工具无兜底`() {
        ToolRegistry.toolList.forEach { meta ->
            val text = ToolRegistry.statusText(meta.name)
            assertNotEquals("工具 ${meta.name} 缺少进度文案（掉进兜底）", "正在执行 ${meta.name}…", text)
        }
    }

    @Test
    fun `B4 全部工具域均注册在 DOMAIN_ALL`() {
        ToolRegistry.toolList.forEach { meta ->
            assertTrue("工具 ${meta.name} 的域 ${meta.group} 未注册进 DOMAIN_ALL", meta.group in ToolRegistry.DOMAIN_ALL)
        }
    }

    @Test
    fun `B5 AIUI 会话域仅含 aiui files info web knowledge shell vision`() {
        // 排除项才是这个子集的意义：眼镜管理(timer/media/display)/手机域/research/mcp
        // 都是"这份活干不上"的域，每轮少发十几个 Schema。
        // web + knowledge 是**输入侧素材**（只读），页面生成常以"把这份资料做成页面"开头，
        // 砍掉它们会让切换到子集后的下一轮突然失去素材来源，模型只能凭印象编数据。
        // shell 是 2026-10-01 补进来的（save_code_file 准则要求落盘后用 start_web_preview /
        // run_shell 验证，见 ToolRegistry.SESSION_AIUI_DOMAINS 的 KDoc）—— 本金标此前漏更新。
        // vision 是 2026-10-12 补进来的（真机缺口：save_code_file 一落盘子集生效，
        // capture_screen 随 vision 域消失 ⇒ 模型只能拿 http_request"验证"，而白屏时
        // HTTP 照样 200 —— 渲染判据必须靠截屏目视，见 ToolRegistry KDoc）。
        assertEquals(
            setOf(
                ToolRegistry.DOMAIN_AIUI,
                ToolRegistry.DOMAIN_FILES,
                ToolRegistry.DOMAIN_INFO,
                ToolRegistry.DOMAIN_WEB,
                ToolRegistry.DOMAIN_KNOWLEDGE,
                ToolRegistry.DOMAIN_SHELL,
                ToolRegistry.DOMAIN_VISION,
            ),
            ToolRegistry.SESSION_AIUI_DOMAINS,
        )
    }

    @Test
    fun `B6 本地轻量会话域为空集`() {
        assertTrue("本地小模型不应装配任何工具", ToolRegistry.SESSION_LOCAL_DOMAINS.isEmpty())
    }

    @Test
    fun `B7 核心工具的 required 参数声明完整`() {
        fun requiredOf(name: String): List<String> {
            val meta = ToolRegistry.toolList.first { it.name == name }
            val params = ToolRegistry.buildSchema(meta).getJSONObject("function").getJSONObject("parameters")
            return params.optJSONArray("required")?.let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            } ?: emptyList()
        }
        assertTrue(requiredOf("search_knowledge_base").contains("query"))
        assertTrue(requiredOf("search_web").contains("query"))
        assertTrue(requiredOf("fetch_webpage").contains("url"))
        // action 型工具（合并后）只能声明 action 必填 —— play 需要的 songName、
        // create 需要的 time/content 都依赖 action 取值，JSON Schema 无条件必填无法表达，
        // 改由 schema description + 执行侧兜底报错保证（见 ToolSchemas / Provider）
        assertTrue(requiredOf("control_music").contains("action"))
        assertTrue(requiredOf("manage_timer").contains("action"))
        assertTrue(requiredOf(ToolRegistry.TOOL_CODE_FILE).containsAll(listOf("project", "file", "content")))
        assertTrue(requiredOf("launch_glasses_app").contains("appName"))
    }

    // ═══════════ C. 系统提示词路由准则 ═══════════

    private val service = OpenAiService(apiKey = "test-key")

    @Test
    fun `C1 在线模式包含工具使用准则与禁止编造条款`() {
        val sys = service.buildSystemMessage().getString("content")
        assertTrue(sys.contains("【工具使用准则】"))
        assertTrue("必须禁止编造工具结果", sys.contains("严禁编造"))
        assertTrue("必须支持多工具连续调用", sys.contains("连续调用多个工具"))
        assertTrue("失败必须如实告知", sys.contains("如实告知"))
    }

    @Test
    fun `C2 在线模式包含长期记忆指令`() {
        val sys = service.buildSystemMessage().getString("content")
        assertTrue("缺 manage_memory 指令（模型不会主动记忆用户偏好）", sys.contains("manage_memory"))
    }

    @Test
    fun `C3 在线模式包含代码落盘纪律`() {
        val sys = service.buildSystemMessage().getString("content")
        assertTrue("缺 save_code_file 落盘指令", sys.contains("save_code_file"))
        // ★ 2026-09-23 契约变更：原先这里断言的是"严禁把大段代码原文直接当作回复"。
        // 手机端改为富文本（能渲染 Markdown 围栏代码块）后，产品策略变成**分流**：
        //   ① 「想看一眼这段代码」→ 就在正文用围栏代码块给出，不动 save_code_file；
        //   ② 「生成项目/多文件/要保存」→ 走 save_code_file 落盘，**且正文不再复述源码**。
        // 所以断言随之改成锁新契约的两端：分流要说明白，落盘场景仍要禁止复述一遍源码
        // （否则模型会既写文件又在气泡里贴全文，眼镜端还会把源码念出来）。
        assertTrue(
            "缺「落盘后正文里不要再贴源码」约束",
            sys.contains("正文里不要再贴源码"),
        )
        assertTrue(
            "缺「想看代码就在正文用围栏代码块给」的分流说明",
            sys.contains("围栏代码块"),
        )
        // ★ 2026-10-12 目视验证判据（真机缺口：白屏时 HTTP 照样 200，
        //   http_request 不能代替截屏目视）—— 与 capture_screen 随 vision 域补进
        //   SESSION_AIUI_DOMAINS 配套，缺一条渲染验证闭环就断在最后一环。
        assertTrue(
            "缺 capture_screen 目视验证判据",
            sys.contains("capture_screen"),
        )
        assertTrue(
            "缺「http 200 不能代替渲染验证」判据",
            sys.contains("证明不了页面能渲染"),
        )
    }

    @Test
    fun `C4 本地模式包含能力禁令与切换建议`() {
        val sys = service.buildSystemMessage(localMode = true).getString("content")
        assertTrue("缺本地模式禁令", sys.contains("本地轻量模式"))
        assertTrue("缺禁止编造要求", sys.contains("不要编造"))
        assertTrue("缺切回在线建议", sys.contains("切换到联网"))
        assertFalse("本地模式不得出现工具准则", sys.contains("【工具使用准则】"))
    }

    @Test
    fun `C9 可选能力条款随本轮真实下发的工具收窄`() {
        // 装配侧会按场景裁剪工具：无人值守只发只读∪媒体白名单、技能总开关关掉就不发技能三件套、
        // 长期记忆关掉就不发 manage_memory。静态提示若不跟着裁剪，模型会照着提示去调一个
        // **压根不在 tools 里**的工具 —— 白耗一轮 + 拿回一句"未知工具"。
        val full = service.buildSystemMessage().getString("content")
        assertTrue("全量装配时应带长期记忆指令", full.contains("manage_memory"))
        assertTrue("全量装配时应带代码落盘纪律", full.contains("save_code_file"))

        val slim = service.buildSystemMessage(availableTools = setOf(ToolRegistry.TOOL_CODE_FILE)).getString("content")
        assertFalse("不在本轮装配里的能力不得在提示词里点名", slim.contains("manage_memory"))
        assertTrue("仍在装配里的能力条款必须保留", slim.contains(ToolRegistry.TOOL_CODE_FILE))
        assertTrue("通用工具准则不随装配收窄", slim.contains("【工具使用准则】"))
    }

    @Test
    fun `C5 memories 段按需注入（在轮变尾随消息里）`() {
        // 2026-09-26 P0：memories 每轮按检索变化，已从稳定 system 头拆到 buildContextTailMessage
        val with = service.buildContextTailMessage(memories = "用户喜欢周杰伦")!!.getString("content")
        assertTrue(with.contains("<memories>"))
        assertTrue(with.contains("用户喜欢周杰伦"))
        val without = service.buildContextTailMessage()
        assertNull("无记忆时不下发空尾随消息", without)
    }

    @Test
    fun `C6 skills 与知识库资料按需注入（在轮变尾随消息里）`() {
        val with = service.buildContextTailMessage(
            contextText = "知识库资料：xxx",
            skills = "skill: demo",
        )!!.getString("content")
        assertTrue(with.contains("<skills>"))
        assertTrue(with.contains("知识库中检索到的参考资料"))
        val without = service.buildContextTailMessage()
        assertNull(without)
    }

    @Test
    fun `C7 答题指令按需注入（在轮变尾随消息里）`() {
        val with = service.buildContextTailMessage(instruction = "只给出最终答案")!!.getString("content")
        assertTrue(with.contains("只给出最终答案"))
        val without = service.buildContextTailMessage()
        assertNull(without)
    }

    @Test
    fun `C11 稳定 system 头不掺轮变内容（前缀缓存前提）`() {
        // ★ P0 契约（2026-09-26）：buildSystemMessage 的输出必须逐字节稳定 —— DeepSeek/OpenAI
        //   服务端按请求前缀自动 prompt caching（DeepSeek 命中价 ≈ miss 价 2%），而 messages[0]
        //   是前缀的起点。记忆/RAG/答题指令/会话要求这些每轮都变的内容一旦混回来，
        //   system+history 的缓存就全部作废。回归表现 = 面板「缓存命中」长期为 0。
        val sys = service.buildSystemMessage().getString("content")
        assertFalse(sys.contains("<memories>"))
        assertFalse(sys.contains("<lessons>"))
        assertFalse(sys.contains("<skills>"))
        assertFalse(sys.contains("知识库中检索到的参考资料"))
        assertFalse(sys.contains("请遵守以下答题要求"))
        assertFalse(sys.contains("【本会话的附加要求】"))
        // 尾随消息携带这些轮变内容，且角色也是 system（保持"系统消息=可信指令源"的判定）
        val tail = service.buildContextTailMessage(
            memories = "m", lessons = "l", skills = "s", contextText = "c",
            instruction = "i", budget = "b", sessionPrompt = "p",
        )!!
        assertEquals("system", tail.getString("role"))
        assertTrue(tail.getString("content").contains("【本会话的附加要求】"))
    }

    @Test
    fun `C12 lessons 尾句的 manage_memory 提示随装配收窄`() {
        val with = service.buildContextTailMessage(
            lessons = "别用旧参数",
            availableTools = setOf("manage_memory"),
        )!!.getString("content")
        assertTrue(with.contains("可用 manage_memory 更新或删除"))
        val without = service.buildContextTailMessage(
            lessons = "别用旧参数",
            availableTools = setOf(ToolRegistry.TOOL_CODE_FILE),
        )!!.getString("content")
        assertFalse("未装配 manage_memory 时不得点名", without.contains("可用 manage_memory 更新或删除"))
        assertTrue(without.contains("不要重复已经失败过的做法"))
    }

    @Test
    fun `C13 行动授权总则在位且 run_shell 条款按闸门收窄`() {
        // 2026-10-23 虚拟推演诊断后落地：准则区此前只有"警惕型"条款（防编造/防注入/必须
        // 编译验证），缺"授权干活"基调 ⇒ 模型行为保守（出建议不动手、逐个调原子工具
        // 不做批量组合、干完加免责尾巴）。四条总则把基调掰成"警惕 + 负责"。
        val full = service.buildSystemMessage().getString("content")
        assertTrue("缺行动授权总则", full.contains("【把任务干完，别只出建议】"))
        assertTrue("缺可逆放权条款", full.contains("【可逆的放手做】"))
        assertTrue("缺批量组合纪律", full.contains("【批量活组合着干】"))
        assertTrue("缺干净收尾条款", full.contains("【干完了直接汇报】"))

        // 批量组合条款点名 run_shell ⇒ 必须挂闸门：没下发就不能引导模型去调它（白耗一轮）
        val slim = service.buildSystemMessage(availableTools = setOf(ToolRegistry.TOOL_CODE_FILE)).getString("content")
        assertFalse("run_shell 未下发时不得点名引导", slim.contains("【批量活组合着干】"))
        assertTrue("通用授权总则不随装配收窄", slim.contains("【把任务干完，别只出建议】"))

        // 探测轮（中间档人设）也要有轻量授权 —— 推演显示探测轮正是"放不开"高发地
        val probe = service.buildMenuProbeSystemMessage().getString("content")
        assertTrue("探测轮人设缺行动授权", probe.contains("优先用手头工具直接开做"))

        // 本地模式无工具，不得出现任何授权条款（else 分支外，天然隔离，这里锁住）
        val local = service.buildSystemMessage(localMode = true).getString("content")
        assertFalse("本地模式不得出现行动授权", local.contains("【把任务干完"))
    }

    @Test
    fun `C8 历史消息按序组装进 messages`() {
        // chatTurn(userMessage, history) 的组装顺序：system → history → user。
        // 改造前这里直接驱动 AgentSessionHistory；现在事件流是唯一权威，
        // 改由 AgentSessionStore 驱动 —— 锁定的仍是同一条契约：投影出来的历史顺序 = 记录顺序。
        val tmp = File.createTempFile("golden-agent-eval", ".jsonl")
        tmp.deleteOnExit()
        val store = AgentSessionStore(SessionLog(tmp) { 1000L })
        val turn = store.beginTurn(MessageSource.TEXT)
        store.appendUserMessage(turn, "第一问", MessageSource.TEXT)
        store.finishTurn(turn, "第一答", TurnEndReason.COMPLETED)

        val h = store.history()
        assertEquals("user", h[0].role)
        assertEquals("第一问", h[0].content)
        assertEquals("assistant", h[1].role)
        assertEquals("第一答", h[1].content)
    }

    // ═══════════ 附加：RAG 评分与记忆检索纯逻辑 ═══════════

    @Test
    fun `C9 金标多工具序列 search_web 后接 fetch_webpage 完整解析`() {
        // 典型两步检索链路的完整 SSE 轨迹金标：模型一轮返回 2 个工具调用，
        // 解析器必须产出按序、参数完整的 ToolCallInfo 列表供循环执行
        val acc = SseStreamAccumulator()
        acc.onSseLine(sse("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"search_web","arguments":"{\"quer"}}]}}]}"""))
        acc.onSseLine(sse("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"y\":\"Rokid 评测\"}"}}]}}]}"""))
        acc.onSseLine(sse("""{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"c2","function":{"name":"fetch_webpage","arguments":"{\"url\":\"https://e.com/a\"}"}}]}}]}"""))
        acc.onSseLine(sse("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""))
        acc.onSseLine("""data: [DONE]""")
        val turn = acc.build()
        assertEquals(2, turn.toolCalls.size)
        assertEquals("search_web", turn.toolCalls[0].name)
        assertEquals("""{"query":"Rokid 评测"}""", turn.toolCalls[0].arguments)
        assertEquals("fetch_webpage", turn.toolCalls[1].name)
        assertEquals("https://e.com/a", JSONObject(turn.toolCalls[1].arguments).getString("url"))
        assertEquals("tool_calls", acc.finishReason)
    }

    @Test
    fun `C10 工具输出截断保护上下文`() {
        val long = "x".repeat(5000)
        // 3b：截断升级为「头+尾预览 + 全文存档」——预览仍小于 2000，全文保留在 fullText
        val checkpoint = ToolOutputCheckpoint.prepare(long, "dumpsys", seq = 1)!!
        assertTrue(checkpoint.message.length < 2000)
        assertTrue(checkpoint.message.contains("已截断"))
        assertEquals("存档全文逐字节一致", long, checkpoint.fullText)
        assertTrue("短输出原样返回", ToolOutputCheckpoint.prepare("ok", "dumpsys", seq = 2) == null)
    }

    @Test
    fun `C14 save_script 自主沉淀判据在位且严格挂自己的闸门`() {
        // 2026-12-16：从「用户明说」升级为「模型自主判断 + 轻量确认」，锁三件事：
        // ① 模型有判据自己判断何时值得沉淀（不再等用户开口）；
        // ② 必须先问用户确认，不许静默写（脚本进 list_scripts 会被反复调用，存错污染大）；
        // ③ 老防线不能破：save_script 未下发时整段引导都不出现（2026-10-06 事故）。
        val full = service.buildSystemMessage().getString("content")
        assertTrue("缺自主判据：同一串命令第二次重拼", full.contains("第二次要重拼"))
        assertTrue("缺自主判据：多步 shell 流水线跑通", full.contains("多步 shell 流水线"))
        assertTrue("缺轻量确认环节", full.contains("得到用户确认才存"))
        assertTrue("缺禁止静默落盘约束", full.contains("不要静默落盘"))
        assertTrue("原有纪律丢失：存之前仍须真的跑通", full.contains("先确认真的跑通"))

        val slim = service.buildSystemMessage(
            availableTools = setOf(ToolRegistry.TOOL_CODE_FILE),
        ).getString("content")
        assertFalse("save_script 未下发时不得点名工具", slim.contains("save_script"))
        assertFalse("save_script 未下发时自主判据也不得出现", slim.contains("第二次要重拼"))

        // 脚本三件套开关独立：只下发 save/run/list，delete_script 条款不得串出
        val noDelete = service.buildSystemMessage(
            availableTools = setOf("save_script", "run_script", "list_scripts"),
        ).getString("content")
        assertTrue("save_script 已下发时其条款应保留", noDelete.contains("save_script"))
        assertFalse("delete_script 未下发时不得点名", noDelete.contains("delete_script"))
    }

    @Test
    fun `C15 元认知总则双向在位且不挂工具闸门`() {
        // 2026-12-16：对标 Claude Code 补两条通用总则（诚实报告双向 + 失败先诊断），锁四件事：
        // ① 双向对称（禁虚报 + 禁"已验证还自降 partial/堆防御性免责"）；
        // ② 自查只在心里过，不把自省过程讲进回复（守"过程归过程、结果归对话"）；
        // ③ 通用总则不点名工具、不挂 has() ⇒ 极窄装配下仍在（与 C13 授权总则同纪律）；
        // ④ 本地模式（else 分支）天然隔离，不出现。
        val full = service.buildSystemMessage().getString("content")
        assertTrue("缺诚实报告总则", full.contains("【如实报告，别虚报也别过度免责】"))
        assertTrue("缺禁虚报半句", full.contains("没验证的就明说"))
        assertTrue("缺禁把查到说成做到", full.contains("说成「做到了」"))
        assertTrue("缺反向禁过度免责", full.contains("不要自降成「部分完成」"))
        assertTrue("缺禁防御性尾巴", full.contains("防御性尾巴"))
        assertTrue("自查过程不得讲进回复", full.contains("这份自查只在心里过"))

        assertTrue("缺诊断后换招总则", full.contains("【失败先诊断，别盲目重试】"))
        assertTrue("缺读错误/查假设步骤", full.contains("先读错误信息"))
        assertTrue("缺检查假设", full.contains("检查自己的假设"))
        assertTrue("缺聚焦修正", full.contains("聚焦修正"))
        assertTrue("缺禁盲目重试", full.contains("原样重发"))
        assertTrue("缺禁一次失败就放弃", full.contains("一次失败就换方向或放弃"))

        val slim = service.buildSystemMessage(
            availableTools = setOf(ToolRegistry.TOOL_CODE_FILE),
        ).getString("content")
        assertTrue("诚实报告总则不该挂工具闸门", slim.contains("【如实报告，别虚报也别过度免责】"))
        assertTrue("诊断总则不该挂工具闸门", slim.contains("【失败先诊断，别盲目重试】"))

        val local = service.buildSystemMessage(localMode = true).getString("content")
        assertFalse("本地模式不得出现诚实报告总则", local.contains("【如实报告"))
        assertFalse("本地模式不得出现诊断总则", local.contains("【失败先诊断"))
    }

    @Test
    fun `C16 协作者意识在位且与授权条款边界清晰`() {
        // 2026-12-16：对标 Claude Code "You're a collaborator, not just an executor"。
        // Lab 此前只有授权型条款（别只出建议/不要每步请示/不要反复追问），缺"看到问题要
        // 开口"的反向总则。锁四件事：① 纠偏判据在位（认知偏差 + 相邻隐患）；
        // ② 边界清晰（不是遇事反问、需求清楚直接做）——防止和授权条款打架让模型困惑；
        // ③ 原有授权条款没被覆盖/删除；④ 不点名工具 ⇒ 极窄装配仍在、本地模式不出现。
        val full = service.buildSystemMessage().getString("content")
        assertTrue("缺协作者意识总则", full.contains("【看出问题要讲，你是协作者不是执行机器】"))
        assertTrue("缺认知偏差判据", full.contains("认知偏差"))
        assertTrue("缺相邻隐患判据", full.contains("相邻的隐患"))
        assertTrue("缺禁闷头按错误前提做完", full.contains("不要闷头按错误前提做完再交差"))
        assertTrue("缺边界：不是遇事反问", full.contains("这不是让你遇事反问"))
        assertTrue("授权条款被协作者意识覆盖：需求清楚就不该直接做", full.contains("需求清楚就直接做"))

        // 三条授权型条款必须仍在（互补而非互斥；冲突会让模型不知道该不该开口）
        assertTrue("行动授权总则被覆盖", full.contains("【把任务干完，别只出建议】"))
        assertTrue("可逆放权条款被覆盖", full.contains("【可逆的放手做】"))
        assertTrue("不要反复追问边界被覆盖", full.contains("用户已经说得足够清楚时不要反复追问"))

        val slim = service.buildSystemMessage(
            availableTools = setOf(ToolRegistry.TOOL_CODE_FILE),
        ).getString("content")
        assertTrue("协作者意识不该挂工具闸门", slim.contains("【看出问题要讲，你是协作者不是执行机器】"))

        val local = service.buildSystemMessage(localMode = true).getString("content")
        assertFalse("本地模式不得出现协作者意识", local.contains("【看出问题要讲"))
    }

    @Test
    fun `C17 选择场景强制弹选项卡且 schema 逃逸口已收窄`() {
        // 2026-12-16：用户实测反馈"需要选择时模型在文本里列 A/B/C 让用户打字选，选项卡白做"。
        // 根因=授权条款压制 + schema description 留了"你自己能定的细节直接回复"逃逸口。
        // 锁五件事：① 强制判据在位；② 禁文本列选项；③ 与授权条款边界划清且授权条款未被覆盖；
        // ④ schema description 已收窄（强制弹卡在、逃逸口不在）；⑤ ask_user 未下发时不出现。
        val full = service.buildSystemMessage().getString("content")
        assertTrue("缺选择卡强制判据", full.contains("【要用户选就弹选项卡，别用文字列选项】"))
        assertTrue("缺禁文本列 A/B/C", full.contains("不要在回复里写"))
        assertTrue("缺边界说明：执行动作 vs 决策点", full.contains("决策点"))
        // 三条授权条款必须仍在（边界划清 = 互补而非互斥）
        assertTrue("可逆放权条款被覆盖", full.contains("【可逆的放手做】"))
        assertTrue("不要反复追问边界被覆盖", full.contains("用户已经说得足够清楚时不要反复追问"))

        val slim = service.buildSystemMessage(
            availableTools = setOf(ToolRegistry.TOOL_CODE_FILE),
        ).getString("content")
        assertFalse("ask_user 未下发时不得出现强制判据", slim.contains("【要用户选就弹选项卡"))

        // schema description：强制弹卡的措辞在，旧的"你自己能定的细节直接在回复里问"逃逸口不在
        val desc = AskUser.schema().getJSONObject("function").getString("description")
        assertTrue("schema 缺强制弹选项卡说明", desc.contains("必须用本工具弹选项卡"))
        assertTrue("schema 缺禁文本列选项说明", desc.contains("不要在文字回复里列"))
        assertFalse("schema 逃逸口未收窄：仍写着'你自己能定的细节'", desc.contains("你自己能定的细节"))
        assertTrue("纯信息性追问的合理例外应保留", desc.contains("纯信息性追问"))
    }
}
