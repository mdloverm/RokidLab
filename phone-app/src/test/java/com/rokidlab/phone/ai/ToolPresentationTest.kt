package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolPresentation] 契约回归（P1-5）。
 *
 * 钉两件事：
 * 1. **声明优先于兼容兜底** —— provider 显式声明的展示策略真的被 `AgentStep` 用上，
 *    不是"声明了但没人读"（那是这次改造最容易静默失效的接缝）。
 * 2. **未声明工具行为逐字节不变** —— 旧 4 张表的语义完整搬到 [ToolPresentation.LEGACY_FALLBACKS]，
 *    MCP 动态工具/伪工具不受影响。
 */
class ToolPresentationTest {

    @Test
    fun `显式声明覆盖兼容兜底的参数白名单`() {
        // 兜底里 run_shell 只显示 command；显式声明改成 name 后必须按声明走。
        val declared = ToolPresentation(presentArgKeys = listOf("name"))
        val step = AgentStep.tool(
            callId = "c1",
            name = "run_shell",
            state = AgentStep.State.RUNNING,
            argsRaw = "{\"command\":\"python3 - <<'EOF'\",\"name\":\"demo\"}",
            presentation = declared,
        )
        assertEquals("声明的参数键必须生效", "demo", step.detail)
    }

    @Test
    fun `显式声明的命令卡风格生效而兜底不冲突`() {
        val declared = ToolPresentation(
            presentArgKeys = listOf("cmd"),
            callStyle = CallStyle.COMMAND,
            outputStyle = OutputStyle.SHELL_OUTPUT,
        )
        val step = AgentStep.tool(
            callId = "c2",
            name = "some_new_command_tool",
            state = AgentStep.State.OK,
            argsRaw = "{\"cmd\":\"echo hi\",\"content\":\"SECRET_BODY\"}",
            result = "退出码 0\n\n[标准输出]\nhi",
            presentation = declared,
        )
        assertEquals("命令卡字段必须来自声明", "echo hi", step.command)
        assertEquals("内容键任何工具都不显示", "", step.detail)
        assertTrue("SHELL_OUTPUT 必须产出展开副本", !step.output.isNullOrBlank())
        assertTrue("真实命令输出段应保留", step.output!!.contains("hi"))
        assertTrue("内容键正文不得进过程卡任何位置", !step.output!!.contains("SECRET_BODY"))
    }

    @Test
    fun `未声明工具走兼容兜底行为不变`() {
        // run_shell 不传 presentation ⇒ 兼容兜底仍按 command 显示，且是命令卡。
        val step = AgentStep.tool(
            callId = "c3",
            name = "run_shell",
            state = AgentStep.State.RUNNING,
            argsRaw = "{\"command\":\"ls -la\",\"cwd\":\"/tmp\"}",
        )
        // 命令卡工具的 detail 设计上恒为空（命令放 command 字段），这里核对 command。
        assertEquals("兼容兜底必须保留命令卡", "ls -la", step.command)
        assertNull("非命令工具默认没有命令字段", AgentStep.tool("c4", "get_time", AgentStep.State.RUNNING).command)
    }

    @Test
    fun `LEGACY_FALLBACKS 覆盖改造前四张表的全部工具`() {
        // 旧表：CONTENT_ARG_TARGET_KEYS 7 个 + COMMAND_TOOLS 3 个 + SHELL_OUTPUT_TOOLS 2 个
        //      + BULK_RESULT_TOOLS 2 个。并集正好是 7 个工具。
        val expected = setOf(
            "save_code_file", "edit_text_file", "apply_patch", "restore_file",
            "run_shell", "start_web_preview", "run_script",
        )
        assertEquals("兼容兜底漏一个工具就等于静默回归", expected, ToolPresentation.LEGACY_FALLBACKS.keys)

        // 每个工具的语义逐项钉死，防止"表还在但值被改错"。
        assertEquals(
            listOf("project", "file"),
            ToolPresentation.LEGACY_FALLBACKS["save_code_file"]!!.presentArgKeys,
        )
        assertEquals("content", ToolPresentation.LEGACY_FALLBACKS["save_code_file"]!!.sizeNoteKey)
        assertEquals(CallStyle.COMMAND, ToolPresentation.LEGACY_FALLBACKS["run_shell"]!!.callStyle)
        assertEquals(ResultStyle.FIRST_LINE, ToolPresentation.LEGACY_FALLBACKS["run_shell"]!!.resultStyle)
        assertEquals(OutputStyle.SHELL_OUTPUT, ToolPresentation.LEGACY_FALLBACKS["run_shell"]!!.outputStyle)
        assertEquals(OutputStyle.STATUS_LINE, ToolPresentation.LEGACY_FALLBACKS["start_web_preview"]!!.outputStyle)
        assertEquals(listOf("name"), ToolPresentation.LEGACY_FALLBACKS["run_script"]!!.presentArgKeys)
    }

    @Test
    fun `resolve 声明为空时返回兜底未知工具返回全默认`() {
        assertEquals(
            ToolPresentation.LEGACY_FALLBACKS["run_shell"],
            ToolPresentation.resolve("run_shell", null),
        )
        val unknown = ToolPresentation.resolve("brand_new_mcp_tool", null)
        assertEquals(ToolPresentation(), unknown)
        assertNull(unknown.presentArgKeys)
        assertEquals(CallStyle.NORMAL, unknown.callStyle)
    }

    @Test
    fun `sizeNoteKey 来自声明而不是硬编码工具名`() {
        // 新工具声明了 sizeNoteKey 也能得到「正在写入 N KB」；旧实现只认 save_code_file。
        val step = AgentStep.tool(
            callId = "c5",
            name = "archive_dump",
            state = AgentStep.State.RUNNING,
            argsRaw = "{\"target\":\"demo.zip\",\"content\":\"" + "x".repeat(2048) + "\"}",
            presentation = ToolPresentation(presentArgKeys = listOf("target"), sizeNoteKey = "content"),
        )
        assertTrue("必须追加体积提示", step.detail.contains("正在写入"))
        assertTrue("必须显示 KB", step.detail.contains("KB"))
        assertFalseContains(step.detail, "xxxx")
    }

    private fun assertFalseContains(s: String, fragment: String) {
        assertTrue("正文不得进过程卡（含 $fragment）", !s.contains(fragment))
    }
}
