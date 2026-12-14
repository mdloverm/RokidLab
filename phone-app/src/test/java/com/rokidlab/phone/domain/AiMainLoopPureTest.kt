package com.rokidlab.phone.domain

import com.rokidlab.phone.ai.AiToolParamRepair
import com.rokidlab.phone.ai.ToolCallInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AiMainLoopPure] 的行为回归（Step 1 外提，2026-12-05）。
 *
 * 覆盖两个**无需 Android Context** 的函数：`neutralizeMenuTail`（原局部 fun，
 * 捕获 messages/activeTools/日志）与 `codeFileTargetOf`（原一行包装）。
 * 前者是 P0-2 防回退的关键分支：菜单后续轮升级到全量时若漏撤旧指令，
 * 模型会照旧喊 `[NEED_TOOLS]`，每轮白烧 2 次模型调用（gps-live 案）。
 *
 * ⚠️ `artifactBaseDirOf` / `saveCodeArtifact` 依赖 `session.appContext`，
 * 本工程单测只有 junit + org.json（无 Robolectric / mock 框架），造不出 Context，
 * 所以它们的搬运正确性由 [AiMainLoopContractTest] 的结构不变量 + 编译保证，
 * 行为验证仍属真机那一环 —— 不在本测试里造假 Context 假装测过。
 */
class AiMainLoopPureTest {

    // ── codeFileTargetOf：一行包装，钉住"包装没写歪" ──

    @Test
    fun `codeFileTargetOf 提取 project 与 file 并去掉空白`() {
        val tc = ToolCallInfo(
            "call-1",
            "save_code_file",
            """{"project":"  demo  ","file":" app.json "}""",
        )
        assertEquals("demo" to "app.json", AiMainLoopPure.codeFileTargetOf(tc))
    }

    @Test
    fun `codeFileTargetOf 缺 project 或 file 返回 null`() {
        assertNull(AiMainLoopPure.codeFileTargetOf(tc("""{"project":"demo"}""")))
        assertNull(AiMainLoopPure.codeFileTargetOf(tc("""{"file":"app.json"}""")))
    }

    @Test
    fun `codeFileTargetOf 非法 JSON 返回 null 不抛`() {
        assertNull(AiMainLoopPure.codeFileTargetOf(tc("{broken")))
    }

    @Test
    fun `codeFileTargetOf 与原实现结果逐例一致`() {
        val cases = listOf(
            """{"project":"p","file":"f"}""",
            """{"project":"","file":"f"}""",
            """{"project":"p","file":"  "}""",
            """{"project":"p"}""",
            "not json",
        )
        cases.forEach { args ->
            val expected = AiToolParamRepair.codeFileTarget(args)
            assertEquals("args=$args", expected, AiMainLoopPure.codeFileTargetOf(tc(args)))
        }
    }

    // ── neutralizeMenuTail：P0-2 覆盖指令的幂等与角色过滤 ──

    @Test
    fun `菜单 system 指令被追加覆盖且工具数透传`() {
        val messages = JSONArray().put(system("<tool_menu>不够用时回复标记"))
        val logs = ArrayList<String>()
        AiMainLoopPure.neutralizeMenuTail(messages, 7) { logs.add(it) }

        val content = messages.getJSONObject(0).getString("content")
        assertTrue("必须追加覆盖标记", content.contains("【已挂载全量工具】"))
        assertTrue("工具数必须透传到覆盖文案", content.contains("全部 7 个工具"))
        assertTrue("旧菜单原文保留", content.contains("<tool_menu>"))
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("msg[0]"))
        assertTrue(logs[0].contains("tools=7"))
    }

    @Test
    fun `已覆盖的 system 指令不再重复追加 日志也不再记`() {
        val original = "<tool_menu>旧约定\n\n【已挂载全量工具】本轮已挂载"
        val messages = JSONArray().put(system(original))
        val logs = ArrayList<String>()
        AiMainLoopPure.neutralizeMenuTail(messages, 9) { logs.add(it) }

        assertEquals("幂等：已撤过必须原样不动", original, messages.getJSONObject(0).getString("content"))
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `非 system 消息即使带菜单标记也不动`() {
        val original = "<tool_menu>不够用时回复标记"
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", original))
        val logs = ArrayList<String>()
        AiMainLoopPure.neutralizeMenuTail(messages, 7) { logs.add(it) }

        assertEquals(original, messages.getJSONObject(0).getString("content"))
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `无菜单标记的 system 消息不被改写`() {
        val original = "你是一个助手"
        val messages = JSONArray().put(system(original))
        val logs = ArrayList<String>()
        AiMainLoopPure.neutralizeMenuTail(messages, 7) { logs.add(it) }

        assertEquals(original, messages.getJSONObject(0).getString("content"))
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `空消息数组与缺 content 字段不抛异常`() {
        val logs = ArrayList<String>()
        AiMainLoopPure.neutralizeMenuTail(JSONArray(), 7) { logs.add(it) }
        AiMainLoopPure.neutralizeMenuTail(
            JSONArray().put(JSONObject().put("role", "system")),
            7,
        ) { logs.add(it) }
        assertTrue(logs.isEmpty())
    }

    private fun tc(args: String) = ToolCallInfo("call-1", "save_code_file", args)

    private fun system(content: String) = JSONObject().put("role", "system").put("content", content)

    // ═══════════ 终态定稿（Step 3a/3b 外提，2026-12-13）═══════════

    // ═══ 3b finalizeTurnReply：模型可见文本的唯一出口（链序不得重排）═══

    @Test
    fun `finalizeTurnReply 正常正文直通且无泄漏`() {
        val (reply, leaked) = AiMainLoopPure.finalizeTurnReply(
            rawReply = "今天天气不错",
            budgetExhausted = false, tokenExhausted = false, taskTokenExhausted = false,
            markerLeakSeenBefore = false,
            stopNoteProvider = { error("未触顶不得调用 stopNoteProvider") },
            log = {},
        )
        assertEquals("今天天气不错", reply)
        assertFalse(leaked)
    }

    @Test
    fun `finalizeTurnReply 标记泄漏轮走如实兜底且回传泄漏位`() {
        val logs = ArrayList<String>()
        // 整条只有内部标记 ⇒ strip 后为空 ⇒ 走"标记轮"兜底（不是"换个说法"）
        val (reply, leaked) = AiMainLoopPure.finalizeTurnReply(
            rawReply = "[NEED_TOOLS]",
            budgetExhausted = false, tokenExhausted = false, taskTokenExhausted = false,
            markerLeakSeenBefore = false,
            stopNoteProvider = { error("未触顶不得调用 stopNoteProvider") },
            log = { logs.add(it) },
        )
        assertTrue(leaked)
        assertEquals(
            "抱歉，这次我没能完成。我已经拿到了需要的工具但仍没给出结论，请再说一次，或把要求拆小一点。",
            reply,
        )
        assertTrue("泄漏必须留观测日志", logs.any { it.contains("internal marker") })
    }

    @Test
    fun `finalizeTurnReply 主循环累计泄漏位参与兜底判定但不回传`() {
        // markerLeakSeenBefore=true（主循环内 ：4088 置位抄回）+ 本轮最终回复无标记泄漏：
        // 空兜底走"标记轮"文案（累计值），second=false（本轮未新增泄漏）
        val (reply, leaked) = AiMainLoopPure.finalizeTurnReply(
            rawReply = "<answer></answer>",
            budgetExhausted = false, tokenExhausted = false, taskTokenExhausted = false,
            markerLeakSeenBefore = true,
            stopNoteProvider = { error("未触顶不得调用 stopNoteProvider") },
            log = {},
        )
        assertFalse("本轮 strip 后泄漏不成立", leaked)
        assertEquals(
            "累计泄漏位必须参与兜底文案选择（与改造前 markerLeakSeen 语义一致）",
            "抱歉，这次我没能完成。我已经拿到了需要的工具但仍没给出结论，请再说一次，或把要求拆小一点。",
            reply,
        )
    }

    @Test
    fun `finalizeTurnReply 空包裹先 sanitize 再兜底（链序锚点）`() {
        // 整段空包裹：sanitize 返回 "" ⇒ 兜底"换个说法"（不是泄漏轮文案）
        // —— 2026-10-17 审计修的锚点：sanitize 在空兜底之前
        val (reply, leaked) = AiMainLoopPure.finalizeTurnReply(
            rawReply = "<answer></answer>",
            budgetExhausted = false, tokenExhausted = false, taskTokenExhausted = false,
            markerLeakSeenBefore = false,
            stopNoteProvider = { error("未触顶不得调用 stopNoteProvider") },
            log = {},
        )
        assertFalse(leaked)
        assertEquals("抱歉，我暂时无法处理这个问题，请换个说法再试一次。", reply)
    }

    @Test
    fun `finalizeTurnReply 预算触顶追加停做说明且不重排清洗`() {
        val (reply, leaked) = AiMainLoopPure.finalizeTurnReply(
            rawReply = "做了一半，文件还没写",
            budgetExhausted = true, tokenExhausted = false, taskTokenExhausted = false,
            markerLeakSeenBefore = false,
            stopNoteProvider = { "（本轮工具轮次预算用尽，先做到这里。）" },
            log = {},
        )
        assertFalse(leaked)
        assertEquals(
            "停做说明必须以空行拼在正文之后（框架拼，不走清洗器）",
            "做了一半，文件还没写\n\n（本轮工具轮次预算用尽，先做到这里。）",
            reply,
        )
    }

    // ═══ 3a finalizeCodeGenTurn：codeGen 收敛（空 map 时纯 JVM 可测）═══

    @Test
    fun `finalizeCodeGenTurn 零落盘且回复形似代码时给失败结论不放假成功`() {
        val reply = AiMainLoopPure.finalizeCodeGenTurn(
            // 形似代码的回复（带围栏）才会被收敛成权威结论 —— 正常散文原样放行是
            // finalizeCodeGenReply 的既有语义（本外提逐字保真，不顺手改）
            reply = "```html\n<button>点我</button>\n```",
            genFilesByProject = LinkedHashMap(),
            appContext = null,
            onArtifactFile = null,
            log = {},
        )
        assertEquals(
            "一次 save_code_file 都没成功时必须如实报败（2026-10 审计：落兜底=假成功）",
            "抱歉，这次没能成功生成文件，生成被中断了。请再说一次，或把需求拆小一点（比如先只做首页）。",
            reply,
        )
    }

    @Test
    fun `finalizeCodeGenTurn 正常散文回复原样放行（既有语义）`() {
        val reply = AiMainLoopPure.finalizeCodeGenTurn(
            reply = "已经帮你把首页写好了",
            genFilesByProject = LinkedHashMap(),
            appContext = null,
            onArtifactFile = null,
            log = {},
        )
        assertEquals("已经帮你把首页写好了", reply)
    }

    @Test
    fun `finalizeCodeGenTurn 空回复收敛为已生成结论`() {
        val files = LinkedHashMap<String, MutableSet<String>>()
        files["2048"] = mutableSetOf("index.html")
        val reply = AiMainLoopPure.finalizeCodeGenTurn(
            reply = "",
            genFilesByProject = files,
            appContext = null,
            onArtifactFile = null,
            log = {},
        )
        assertEquals("已生成 1 个文件，保存在手机下载目录的“2048”项目。", reply)
    }
}
