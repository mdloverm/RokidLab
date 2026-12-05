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
}
