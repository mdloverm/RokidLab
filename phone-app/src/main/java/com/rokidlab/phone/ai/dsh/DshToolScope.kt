package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.ToolRegistry

/**
 * dsh 插件的**工具授权面**（2026-11-25）：`dsh.capabilities` 声明 → 允许调用的工具名。
 *
 * ## 为什么是「显式白名单」而不是「按域放行」
 * 域是粗粒度分类（files 域 14 个工具里既有 `read_text_file` 也有 `delete_file`），
 * 按域放行等于把写/删也给了只声明 `fs:read` 的插件。所以这里逐工具列举，
 * 能力声明只认它明确覆盖的那些名字。
 *
 * ## 判据一律 fail-closed
 * - 未声明任何能力（空集）→ **一个工具都不给**（不是"全给"）；
 * - 未收录的能力名 → 不给（[DshCapabilities] 那边也已判 DENIED）；
 * - `network:egress` 是**唯一**不需要工具的声明（它只放开 WebView 出站），
 *   但它也附带 web 域 5 个抓取工具 —— 插件要联网取数据，用宿主工具比自己 fetch 更可控
 *   （有 NetGuard 拦内网/回环，而 WebView 出站没有）。
 *
 * ## 与 PageScope 的关系
 * 本白名单是**上界之内的下界**：先过 [com.rokidlab.phone.ai.approval.PageScope] 的
 * 域/黑名单（第三方制品一律不给会话批量导出、不给自指递归工具），再由本表白名单收窄。
 * 两道都过才执行 —— 任一道拒就是拒。
 */
object DshToolScope {

    /**
     * 只读文件工具：`fs:read` 的全部授权面。
     * ⚠️ 刻意不含 `parse_document`（它读的是用户选中的文档，语义不同）。
     */
    private val FS_READ = listOf(
        "read_text_file",
        "list_files",
        "search_files",
        "read_code_file",
    )

    /**
     * 写文件工具：`fs:write` 的授权面。
     * 含 `restore_file`（撤销上一版）——"能改"必然"能改回来"，这对插件修 bug 是刚需。
     */
    private val FS_WRITE = listOf(
        "save_code_file",
        "save_summary_txt",
        "edit_text_file",
        "apply_patch",
        "move_file",
        "delete_file",
        "restore_file",
        "zip_files",
        "unzip_file",
    )

    /**
     * 子进程工具：`subprocess` 的授权面（真承载是 proot Ubuntu）。
     * ⚠️ `run_shell` 另有 `ShellStageGuard` 按"是否碰 /mnt/lab 真实数据"分档审批，
     * 本表只决定"这个插件允不允许碰 shell"，不替代分阶段审批。
     */
    private val SUBPROCESS = listOf(
        "run_shell",
        "run_script",
        "install_packages",
        "save_script",
        "list_scripts",
        "delete_script",
        "list_runs",
        "read_run_output",
        "write_run_input",
        "stop_run",
        "snapshot_container",
        "restore_container",
        "start_web_preview",
        "stop_web_preview",
        "ffmpeg_probe",
        "ffmpeg_convert",
    )

    /**
     * 会话读取：`sessions:read` 的授权面。
     *
     * 🚨 **刻意只有 `search_past_conversations`**：
     * `list_sessions` / `read_session` / `session_trace` 被 [com.rokidlab.phone.ai.approval.PageScope]
     * 的 `DENY_TOOLS` 挡住，理由是"批量枚举 + 整段事件流导出（含工具参数与返回值）"对
     * **第三方制品**只有代价、没有场景。插件是第三方代码，与 AIUI 页面同一性质，
     * 所以沿用同一条界线。
     *
     * ⇒ 结论：`sessions:read` 在 Lab 里**给的是关键词检索级**的读取，不是全量导出。
     * 这条与 [DshCapabilities] 表里 `sessions:read = BRIDGED` 并不矛盾（确实能读到会话内容），
     * 但**能力边界比表面字面窄**，这里如实写清，不允许 UI 文案说成"能读全部会话"。
     */
    private val SESSIONS_READ = listOf(
        "search_past_conversations",
    )

    /** 联网取数：`network:egress` 附带（走 NetGuard，比 WebView 裸出站可控）。 */
    private val NETWORK = listOf(
        "search_web",
        "fetch_webpage",
        "http_request",
        "download_file",
        "get_weather",
    )

    /** 能力 → 工具名列表。未收录的能力不产生任何授权。 */
    private val BY_CAPABILITY: Map<String, List<String>> = mapOf(
        "fs:read" to FS_READ,
        "fs:write" to FS_WRITE,
        "subprocess" to SUBPROCESS,
        "sessions:read" to SESSIONS_READ,
        "network:egress" to NETWORK,
    )

    /**
     * 一个插件能调用的全部工具名（各声明能力的并集）。
     *
     * @param capabilities 插件 `dsh.capabilities`（[SidePanelSection.capabilities]）
     * @return 允许的工具名集合；**空集 = 一个都不给**（未声明能力的插件只能用 WebView 自身）
     */
    fun allowedTools(capabilities: Collection<String>): Set<String> {
        if (capabilities.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (raw in capabilities) {
            BY_CAPABILITY[raw.trim()]?.let { out.addAll(it) }
        }
        return out
    }

    /** 单条能力授权的工具（诊断/UI 展示"这条能力到底换来什么"）。 */
    fun toolsFor(capability: String): List<String> =
        BY_CAPABILITY[capability.trim()].orEmpty()

    /** 某工具是否被这批能力授权。 */
    fun allows(capabilities: Collection<String>, toolName: String): Boolean =
        toolName in allowedTools(capabilities)

    /**
     * 某工具**本该**归哪条能力管（诊断/拒绝文案用）。
     *
     * 用途：插件被拒时能告诉作者"你要声明 `fs:write`"，而不是只给一句"没权限"。
     * 一个工具可能被多条能力覆盖（如 `download_file` 只在 network 下），取第一条命中的。
     * 返回 null = 这个工具**任何能力都换不来**（如会话批量导出，被 PageScope 长期挡住）。
     */
    fun capabilityFor(toolName: String): String? {
        val name = toolName.trim()
        return BY_CAPABILITY.entries.firstOrNull { name in it.value }?.key
    }

    /**
     * 授权表完整性自检：每个名字都必须是 `ToolRegistry` 里真实存在的工具。
     *
     * 🚨 为什么要有这个：白名单里写错一个名字（拼写、改名）**不会报错**——
     * 插件只会得到"没有权限"，排查时人以为是能力声明问题。单测调本函数，
     * 改名/删工具时立刻红。
     */
    fun unknownToolNames(): List<String> {
        val real = ToolRegistry.toolList.map { it.name }.toSet()
        return BY_CAPABILITY.values.flatten().distinct().filter { it !in real }
    }

    /** 所有被授权过的工具名（测试/诊断用）。 */
    fun allMappedToolNames(): List<String> = BY_CAPABILITY.values.flatten().distinct().sorted()
}
