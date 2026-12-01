package com.rokidlab.phone.ai

/**
 * 工具的**过程卡展示契约**（P1-5，2026-11-29）。
 *
 * 改造前，"过程卡该显示什么"由 `AgentStep` 里 4 张按工具名硬编码的表决定
 * （`CONTENT_ARG_TARGET_KEYS` / `COMMAND_TOOLS` / `SHELL_OUTPUT_TOOLS` / `BULK_RESULT_TOOLS`）：
 * 新增一个内容类或命令类工具时漏登记**不编译错、不抛异常**，只是正文漏进过程行、
 * 或命令退化成普通工具行（2026-10-10 真机反馈过两次）。这与 `ToolEntry` 把 6 张表收敛为
 * "工具完整自声明"的方向相反。
 *
 * 本类型把展示意图搬到工具自己的声明里（[com.rokidlab.phone.ai.tools.ToolEntry.presentation]），
 * 由 [com.rokidlab.phone.ai.ToolRegistry.presentationOf] 按需查询，主循环装配 `AgentStep` 时传入。
 * 新增工具只需在自己的 provider 里写一条声明，UI 侧的硬编码表不再需要改。
 *
 * **兼容兜底**：[LEGACY_FALLBACKS] 保留改造前 4 张表的等价语义，专供尚未声明的工具
 * （含运行时 MCP 工具与伪工具）—— 它们的行为逐字节不变。这不是"白名单仍在"，而是
 * 迁移期的安全网：所有内置高频工具已在本文件与各自 provider 中显式声明，
 * 兼容表只覆盖这些工具以外的情况。
 *
 * 纯数据，无 Android 依赖，`AgentStep` 与 JVM 单测均可直接引用。
 */
data class ToolPresentation(
    /**
     * 参数里**只允许**这些键进过程卡；null = 走通用标量提取（不设白名单）。
     *
     * 内容键（`content` / `code` / `diff` / `patch` / `script` / `body`）任何工具都不显示 ——
     * 这是跨工具的通用兜底，不归本字段管（见 `AgentStep.CONTENT_ARG_KEYS`）。
     */
    val presentArgKeys: List<String>? = null,
    /** 调用行的渲染形态：普通行 / 命令卡（monospace 命令 + 状态徽标 + 可展开输出）。 */
    val callStyle: CallStyle = CallStyle.NORMAL,
    /** 结果在过程行 detail 里的形态：整段 / 只留首行（批量回显、日志）。 */
    val resultStyle: ResultStyle = ResultStyle.FULL,
    /** 命令卡的可展开输出副本形态：无 / 整段命令输出（先摘提示段）/ 只留状态首行。 */
    val outputStyle: OutputStyle = OutputStyle.NONE,
    /**
     * 执行中在参数摘要后追加"正在写入 N KB"的**内容来源键**；null = 不追加。
     * 只用于写文件类工具，避免把正文搬进过程卡的同时让用户知道写了多大。
     */
    val sizeNoteKey: String? = null,
) {
    companion object {
        /** 未声明工具的历史等价语义（迁移安全网，新工具不要再往这里加）。 */
        val LEGACY_FALLBACKS: Map<String, ToolPresentation> = mapOf(
            // —— 参数带正文：只按白名单提取目标键 ——
            "save_code_file" to ToolPresentation(
                presentArgKeys = listOf("project", "file"),
                sizeNoteKey = "content",
            ),
            "edit_text_file" to ToolPresentation(presentArgKeys = listOf("path", "file")),
            "apply_patch" to ToolPresentation(presentArgKeys = listOf("path", "file")),
            "restore_file" to ToolPresentation(presentArgKeys = listOf("path", "file")),
            // —— 命令类：命令卡 + 目标键 + 输出副本 ——
            "run_shell" to ToolPresentation(
                presentArgKeys = listOf("command"),
                callStyle = CallStyle.COMMAND,
                resultStyle = ResultStyle.FIRST_LINE,
                outputStyle = OutputStyle.SHELL_OUTPUT,
            ),
            "start_web_preview" to ToolPresentation(
                presentArgKeys = listOf("command"),
                callStyle = CallStyle.COMMAND,
                resultStyle = ResultStyle.FIRST_LINE,
                outputStyle = OutputStyle.STATUS_LINE,
            ),
            "run_script" to ToolPresentation(
                presentArgKeys = listOf("name"),
                callStyle = CallStyle.COMMAND,
                outputStyle = OutputStyle.SHELL_OUTPUT,
            ),
        )

        /**
         * 把"工具声明"与兼容兜底合并成一份确定值。
         * 声明优先；未声明时查 [LEGACY_FALLBACKS]；都没有则用全默认（普通行 + 通用提取）。
         */
        fun resolve(name: String, declared: ToolPresentation?): ToolPresentation =
            declared ?: LEGACY_FALLBACKS[name] ?: ToolPresentation()
    }
}

enum class CallStyle { NORMAL, COMMAND }

enum class ResultStyle { FULL, FIRST_LINE }

enum class OutputStyle { NONE, SHELL_OUTPUT, STATUS_LINE }
