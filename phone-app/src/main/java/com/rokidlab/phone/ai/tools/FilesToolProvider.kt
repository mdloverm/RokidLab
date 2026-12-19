package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolConfirmPolicy
import com.rokidlab.phone.ai.ToolPresentation
import com.rokidlab.phone.ai.ToolRisk

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.AiuiAppRegistry
import com.rokidlab.phone.ai.AiuiProject
import com.rokidlab.phone.ai.ArchiveTools
import com.rokidlab.phone.ai.Calculator
import com.rokidlab.phone.ai.DocTools
import com.rokidlab.phone.ai.FileWorkspace
import com.rokidlab.phone.ai.KnowledgeBase
import com.rokidlab.phone.ai.KuwoMusicApi
import com.rokidlab.phone.ai.LocationTools
import com.rokidlab.phone.ai.MusicPlayerController
import com.rokidlab.phone.ai.PhoneTools
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.WeatherTools
import com.rokidlab.phone.ai.WebTools
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.adb.ui.TimerAction
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.adb.ui.TimerTask
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * FilesToolProvider —— 文件产出域（总结 txt / AIUI 代码落盘与回读）。
 * Phase 4 从 `ToolRegistry.execute` 迁出的该域工具执行分支（逐字搬运，行为不变）。
 */
internal object FilesToolProvider : ToolProvider {
    private const val TAG = "FilesToolProvider"

    override val toolNames = setOf(
        "save_summary_txt",
        "save_code_file",
        "read_code_file",
        "list_files",
        "read_text_file",
        "search_files",
        "edit_text_file",
        "apply_patch",
        "restore_file",
        "delete_file",
        "move_file",
        "zip_files",
        "unzip_file",
        "parse_document",
    )

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = "save_summary_txt",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_save_summary_txt_name,
            descriptionRes = R.string.ai_tool_save_summary_txt_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = false,
            statusText = "正在生成并保存总结…",
            schema = toolSchema(
                name = "save_summary_txt",
                description = "将总结好的内容保存为 txt 文件：写入手机系统下载目录，并同步导入本地知识库（之后可用 search_knowledge_base 检索）。当用户明确要求“把总结存成 txt/文件”“保存总结”“整理成文档/笔记”时，在完成内容总结后调用。内容应完整、条理清晰，尽量包含核心要点。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "title" to mapOf("type" to "string", "description" to "文档标题（会作为文件名与知识库条目名），简洁概括主题，如“Rokid 眼镜评测总结”"),
                        "content" to mapOf("type" to "string", "description" to "要保存的完整总结正文，包含标题下的具体要点内容，供落盘与知识库检索"),
                    ),
                    "required" to listOf("title", "content"),
                ),
            ),
        ),
        ToolEntry(
            name = "save_code_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_save_code_file_name,
            descriptionRes = R.string.ai_tool_save_code_file_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            // ⚠️ 2026-10-09 补：写盘是真副作用，**原先漏标** ⇒ 进了并行泳道、
            //   瞬时失败还会被重放 3 次（maxAttempts 只对 SIDE_EFFECT_TOOLS 收敛到 1）。
            //   两个写盘工具同时落同一项目是真实竞态（AiConversationService 的串行分账
            //   注释里点名过 save_code_file，正是为此）。
            sideEffect = true,
            statusText = "正在生成代码文件…",
            // P1-5：正文进 content 键，过程卡只显示目标文件参数
            presentation = ToolPresentation(presentArgKeys = listOf("project", "file"), sizeNoteKey = "content"),
            schema = toolSchema(
                name = "save_code_file",
                description = "把生成的一段代码保存为项目文件，写入手机「下载/项目名/」。用户要求写代码/生成页面或应用/创建项目文件时使用。一次调用只写一个文件；多文件逐个调用，同一项目用相同项目名。必须用本工具落盘，不要把整段代码当回复发给用户，回复只简短告知项目名与文件数量。\n" +
                    "⚠️ 写 .ink 页面或调手机端能力前，先用 load_skill 加载 aiui-dev 技能读 lab-runtime.md（SFC 四块结构、Lab.callTool 回调式写法、同步沙箱禁令都在那里）。改已生成的文件先用 read_code_file 读真实内容再改，不要凭印象重编。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "项目文件夹名（下载目录下的一级文件夹名，同一项目的多个文件必须相同），如 aiui-demo"),
                        "file" to mapOf("type" to "string", "description" to "该文件的相对路径（含文件名，可带子目录），如 app.json、pages/index/index.ink"),
                        "content" to mapOf("type" to "string", "description" to "该文件的完整代码内容"),
                    ),
                    "required" to listOf("project", "file", "content"),
                ),
            ),
        ),
        ToolEntry(
            name = "read_code_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_read_code_file_name,
            descriptionRes = R.string.ai_tool_read_code_file_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在读取项目源码…",
            schema = toolSchema(
                name = "read_code_file",
                description = "读取**项目工程源码**的当前内容（只读不改；源码在 Lab 共享盘 aiui_projects/，容器内即 /mnt/lab/aiui_projects/<项目>/，与文件管理器里 下载/Lab/aiui_projects/ 是同一份）。读**眼镜**存储用 read_glasses_file，没说哪端先问一句。「修改/改一下/重做/优化之前生成的代码或 AIUI 应用」必须先调本工具：不确定文件就只传 project（返回文件清单），确定后带 file 读全文，再基于真实源码用 save_code_file 覆盖写回同一 project 同一路径，最后 install_aiui_project 重装（可先 open_aiui_app target=phone 在手机上演示确认）。禁止凭印象整文件重编——必须先读现网源码，只重写受影响的文件。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "项目文件夹名（与写文件时的 project 参数完全一致），如 aiui-demo"),
                        "file" to mapOf("type" to "string", "description" to "可选：要读取文件的相对路径（含文件名，可带子目录），如 app.json、pages/index/index.ink；不传则返回整个项目的文件清单"),
                    ),
                    "required" to listOf("project"),
                ),
            ),
        ),

        // ══════════ 文件工作区（列 / 读 / 搜 / 改 / 删 / 移） ══════════
        // 作用域见 ai/FileWorkspace.kt 的类注释：project = Lab 共享盘工程源码（全部能力），
        // downloads = 系统下载目录（只能列/读/搜/删）。没有全盘权限，边界必须写进 schema，
        // 否则模型会按"能读任意文件"的直觉乱猜路径。
        ToolEntry(
            name = "list_files",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_list_files_name,
            descriptionRes = R.string.ai_tool_list_files_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在查看文件…",
            schema = toolSchema(
                name = "list_files",
                description = "列出**手机本地**文件。scope=\"project\"（默认）列 App 生成过的项目工程目录；" +
                    "scope=\"downloads\" 列下载目录里本 App 生成的文件。project 可选（传项目名只看某项目）；" +
                    "path 可选（project 下子目录，如 pages/index）。用户问「生成过哪些文件」「那个项目里有什么」先用本工具。" +
                    "⚠️ 列**眼镜**存储用 list_glasses_files；没说哪端先问一句「手机还是眼镜？」。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "scope" to mapOf(
                            "type" to "string",
                            "enum" to listOf("project", "downloads"),
                            "description" to "工作区：project=App 项目工程目录（可改），downloads=系统下载目录（只能看/删）。默认 project",
                        ),
                        "project" to mapOf("type" to "string", "description" to "可选，项目名（下载目录作用域下也支持），如 aiui-demo"),
                        "path" to mapOf("type" to "string", "description" to "可选，子目录相对路径（仅 project 作用域下钻），如 pages/index"),
                    ),
                    "required" to emptyList<String>(),
                ),
            ),
        ),
        ToolEntry(
            name = "read_text_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_read_text_file_name,
            descriptionRes = R.string.ai_tool_read_text_file_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在读取文件…",
            schema = toolSchema(
                name = "read_text_file",
                description = "读取**手机本地**文本文件完整内容。scope=\"project\" 读项目工程目录；" +
                    "scope=\"downloads\" 读下载目录（path 传相对路径，如 项目名/app.json 或 xxx.txt）；" +
                    "scope=\"tool_outputs\" 读工具输出的完整存档（超长输出被截断时按消息里给的文件名回读）。" +
                    "不确定路径先 list_files 或 search_files 定位。**不要凭印象回答文件内容**——必须先读。" +
                    "⚠️ 读**眼镜**存储用 read_glasses_file；没说哪端先问一句「手机还是眼镜？」。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "scope" to mapOf(
                            "type" to "string",
                            "enum" to listOf("project", "downloads", "tool_outputs"),
                            "description" to "工作区，默认 project；tool_outputs=超长工具输出的存档目录",
                        ),
                        "project" to mapOf("type" to "string", "description" to "项目名（project 作用域必填；downloads 作用域可省略，会自动取路径首段）"),
                        "path" to mapOf("type" to "string", "description" to "文件相对路径，如 app.json、pages/index/index.ink（downloads 作用域写 项目名/文件名，或直接 文件名）"),
                    ),
                    "required" to listOf("path"),
                ),
            ),
        ),
        ToolEntry(
            name = "search_files",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_search_files_name,
            descriptionRes = R.string.ai_tool_search_files_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在搜索文件…",
            schema = toolSchema(
                name = "search_files",
                description = "按**文件名**关键词搜索（不搜正文）App 项目工程目录与系统下载目录，返回匹配的文件路径。" +
                    "用户说「刚才那个文件叫什么」「找一下 index.ink」时用本工具，比逐个目录列更快。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "keyword" to mapOf("type" to "string", "description" to "文件名关键词，如 index、app.json、总结"),
                        "scope" to mapOf(
                            "type" to "string",
                            "enum" to listOf("all", "project", "downloads"),
                            "description" to "搜索范围，默认 all（两处都搜）",
                        ),
                    ),
                    "required" to listOf("keyword"),
                ),
            ),
        ),
        ToolEntry(
            name = "edit_text_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_edit_text_file_name,
            descriptionRes = R.string.ai_tool_edit_text_file_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在修改文件…",
            presentation = ToolPresentation(presentArgKeys = listOf("path", "file")),
            schema = toolSchema(
                name = "edit_text_file",
                description = "修改**项目工程目录**里已有文本文件（Lab 共享盘工程源码，安装 AIUI 项目读取的源；" +
                    "容器内即 /mnt/lab/aiui_projects/<项目>/，用户在文件管理器里改的就是这份）。" +
                    "mode=\"append\" 追加到末尾（文件须已存在）；mode=\"overwrite\" 整文件替换。" +
                    "⚠️ 只改一小段优先用 apply_patch。改中间几行必须先 read_text_file 读全文，" +
                    "再把**完整内容**用 overwrite 写回——不要凭记忆只写改动片段，会丢掉其余内容。" +
                    "写入自动备份，改坏用 restore_file 退回；同步到下载目录公开副本需重新 save_code_file 或安装 AIUI 项目。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "项目名，如 aiui-demo"),
                        "path" to mapOf("type" to "string", "description" to "文件相对路径，如 pages/index/index.ink"),
                        "mode" to mapOf(
                            "type" to "string",
                            "enum" to listOf("append", "overwrite"),
                            "description" to "append=追加到末尾（文件必须已存在）；overwrite=整文件替换（默认 append）",
                        ),
                        "content" to mapOf("type" to "string", "description" to "要写入的内容（overwrite 时为完整新内容）"),
                    ),
                    "required" to listOf("project", "path", "content"),
                ),
            ),
        ),
        ToolEntry(
            name = "apply_patch",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_apply_patch_name,
            descriptionRes = R.string.ai_tool_apply_patch_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在应用补丁…",
            presentation = ToolPresentation(presentArgKeys = listOf("path", "file")),
            schema = toolSchema(
                name = "apply_patch",
                description = "用**补丁**局部修改项目工程目录里的文件（只改动片段，不必读全文、不必重写整份）——改已有文件的一小段时优先于 edit_text_file 整份覆盖。\n" +
                    "补丁每行开头必须有前缀：` `=上下文行（原样保留）、`-`=删除这一行、`+`=新增这一行、`@@`=片段开头（可写 `@@ 第 42 行` 这类大致位置提示）。\n" +
                    "⚠️ 三个坑：①**空行必须写成单个空格**或 `+`，裸空行会被当成片段结束；②上下文要够独特——同段文字多处出现会**拒绝**并报行号，此时多带几行上下文；③找不到/多处命中时**不会瞎改**，会如实报错，先 read_text_file 确认内容再改。\n" +
                    "每次应用前自动备份，改坏用 restore_file 退回。新建文件用 operation=create（整份内容都用 + 写）。不支持删除文件——删除用 delete_file（带确认闸门）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "项目名，如 aiui-demo"),
                        "path" to mapOf("type" to "string", "description" to "文件相对路径，如 pages/index/index.ink"),
                        "operation" to mapOf(
                            "type" to "string",
                            "enum" to listOf("update", "create"),
                            "description" to "update=改已有文件（默认）；create=新建文件。删除请用 delete_file",
                        ),
                        "patch" to mapOf(
                            "type" to "string",
                            "description" to "补丁文本。例：\"@@\\n-旧的一行\\n+新的一行\\n 保持不变的下一行\"",
                        ),
                        "line_hint" to mapOf(
                            "type" to "integer",
                            "description" to "可选：@@ 里那个大致行号（1 起）。定位优先按上下文匹配，这个只是兜底提示",
                        ),
                    ),
                    "required" to listOf("project", "path", "patch"),
                ),
            ),
        ),
        ToolEntry(
            name = "restore_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_restore_file_name,
            descriptionRes = R.string.ai_tool_restore_file_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在恢复文件…",
            presentation = ToolPresentation(presentArgKeys = listOf("path", "file")),
            schema = toolSchema(
                name = "restore_file",
                description = "把**项目工程目录**里的文件回退到某次修改前的备份。每次「修改文件」自动把原内容存成 `.文件名.时间戳.bak`（新建文件不产生备份）。改坏了文件或想撤销上次改动时用。" +
                    "⚠️ 只传 project+path 即恢复到**最近一个**备份；要更早版本传 backup（格式 `.文件名.时间戳.bak`，不确定就别传）。" +
                    "恢复动作本身也先备份当前内容，恢复错了还能再退回来。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "项目名，如 aiui-demo"),
                        "path" to mapOf("type" to "string", "description" to "文件相对路径，如 pages/index/index.ink"),
                        "backup" to mapOf(
                            "type" to "string",
                            "description" to "备份文件名（留空 = 最近一个）。格式 `.文件名.时间戳.bak`，如 `.index.ink.1757048000000.bak`",
                        ),
                    ),
                    "required" to listOf("project", "path"),
                ),
            ),
        ),
        ToolEntry(
            name = "delete_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_delete_file_name,
            descriptionRes = R.string.ai_tool_delete_file_desc,
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            // 问不到用户时照做（PROCEED）：删的是本机文件（下载目录/工程目录里我们自己的产物），
            // 影响不出本机，且用户当初就说得很明确（"清理一下"也要先 list_files 确认清单，见 schema）。
            // 按 BLOCK 会让本机模式下的删除直接失败 —— 那正是 save_code_file 事故的方向。
            confirmPolicy = ToolConfirmPolicy.PROCEED,
            sideEffect = true,
            statusText = "正在删除文件…",
            summarize = { args ->
                val proj = args.optString("project").trim()
                val path = args.optString("path").trim()
                val scope = args.optString("scope").trim()
                when {
                    path.isBlank() && proj.isNotEmpty() -> "删除整个项目「$proj」（工程镜像 + 下载目录副本）"
                    scope.equals("downloads", ignoreCase = true) -> "从下载目录删除「$path」"
                    proj.isNotEmpty() -> "删除项目「$proj」里的「$path」"
                    else -> "删除文件「$path」"
                }
            },
            schema = toolSchema(
                name = "delete_file",
                description = "删除文件或目录。scope=\"project\"：**path 留空并传 project = 删除整个项目**" +
                    "（连带删下载目录公开副本；若已安装/演示过还会注销登记、删本地 .aix 包并尽力删眼镜端副本，眼镜未连会注明）；" +
                    "否则删项目内 path。scope=\"downloads\"：从系统下载目录删文件。" +
                    "⚠️ project 单文件删除自动备份（restore_file 可找回）；目录、整个项目、下载目录删除**不可恢复**。" +
                    "用户说「清理一下」「不要了」这类含糊表达时，**先用 list_files 确认清单**并告知将删哪些，获确认后再调；不自行扩大范围。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "scope" to mapOf(
                            "type" to "string",
                            "enum" to listOf("project", "downloads"),
                            "description" to "工作区，默认 project",
                        ),
                        "project" to mapOf("type" to "string", "description" to "项目名。project 作用域下 path 留空 = 删除整个项目"),
                        "path" to mapOf(
                            "type" to "string",
                            "description" to "要删除的路径（相对路径）；留空（配合 project）= 删除整个项目。" +
                                "scope=\"downloads\" 时可写 `Lab/文件名`，也接受 `/mnt/lab/文件名`" +
                                "（容器路径，与 ffmpeg/run_shell 的说法一致）或 `Download/Lab/文件名`——" +
                                "三者等价，不要因为「看起来是绝对路径」而改写文件名",
                        ),
                    ),
                    "required" to emptyList<String>(),
                ),
            ),
        ),
        ToolEntry(
            name = "move_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_move_file_name,
            descriptionRes = R.string.ai_tool_move_file_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在移动文件…",
            schema = toolSchema(
                name = "move_file",
                description = "在**项目工程目录内**重命名或移动文件/目录（from → to，都是相对项目根的路径）。" +
                    "目标已存在时会拒绝（不覆盖）。跨项目、跨到下载目录不支持——需要那种操作请说明理由，" +
                    "改用「读取文件」取出内容后「保存代码文件」写到目标位置。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "项目名"),
                        "from" to mapOf("type" to "string", "description" to "源相对路径，如 pages/index/index.ink"),
                        "to" to mapOf("type" to "string", "description" to "目标相对路径，如 pages/home/index.ink"),
                    ),
                    "required" to listOf("project", "from", "to"),
                ),
            ),
        ),

        // ══════════ 压缩 / 解压（作用域与安全闸见 ai/ArchiveTools.kt） ══════════
        ToolEntry(
            name = "zip_files",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_zip_files_name,
            descriptionRes = R.string.ai_tool_zip_files_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在打包文件…",
            schema = toolSchema(
                name = "zip_files",
                description = "把项目工程目录（App 生成的文件所在处）里的文件打包成一个 zip，输出到手机「下载」目录。当用户说「把这些文件打个包」「导出成压缩包」「打包发我」时用它。默认打包整个项目（project 传项目名即可）；只想打包其中一部分时用 paths 传相对路径数组（文件或目录都可，如 [\"pages\",\"app.json\"]）。单个文件上限合计 200MB、条目上限 1000。⚠️ 只能打包项目工程目录里的东西（下载目录里的散文件不能打包——需要的话先把内容写进项目）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "project" to mapOf("type" to "string", "description" to "要打包的项目名（App 生成过的项目，如 aiui-demo）"),
                        "paths" to mapOf(
                            "type" to "array",
                            "items" to mapOf("type" to "string"),
                            "description" to "可选，要打包的相对路径列表（文件或目录）。不传 = 整个项目",
                        ),
                        "zipName" to mapOf("type" to "string", "description" to "可选，压缩包名（不用带 .zip），默认用项目名"),
                    ),
                    "required" to listOf("project"),
                ),
            ),
        ),
        ToolEntry(
            name = "unzip_file",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_unzip_file_name,
            descriptionRes = R.string.ai_tool_unzip_file_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在解压文件…",
            schema = toolSchema(
                name = "unzip_file",
                description = "解压手机「下载」目录里的 zip 到下载目录下子文件夹（默认用包名命名），与 download_file 下载的包正好闭环。zipPath 传相对下载目录的路径，如 app.zip 或 资料/app.zip；不确定先 list_files(scope=\"downloads\")。\n" +
                    "⚠️ 只支持 zip（rar/7z 用 run_shell 在容器里处理）；压缩包里有非法条目名（路径穿越）或条目数/解压体积超限会整包中止。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "zipPath" to mapOf("type" to "string", "description" to "相对下载目录的 zip 路径，如 app.zip、资料/app.zip"),
                        "folder" to mapOf("type" to "string", "description" to "可选，解压到的子目录名（下载目录下），默认取包名"),
                    ),
                    "required" to listOf("zipPath"),
                ),
            ),
        ),
        ToolEntry(
            name = "parse_document",
            group = ToolRegistry.DOMAIN_FILES,
            displayNameRes = R.string.ai_tool_parse_document_name,
            descriptionRes = R.string.ai_tool_parse_document_desc,
            // 只读：不写任何东西，也不上传（PDF 走本机 OCR）→ 可以进无人值守的定时任务
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            // 文档内容来自用户之外（别人发来的文件），可能内含注入话术
            contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
            statusText = "正在解析文档…",
            schema = toolSchema(
                name = "parse_document",
                description = "把手机「下载」目录里的**文档**转成纯文本读出，支持 docx / xlsx / pptx / pdf。用户说「把这个 Word/Excel/PPT/PDF 总结一下」「看看这份报告」「表里第三列是什么」时调用；不确定文件名先 list_files(scope=\"downloads\")。" +
                    "⚠️ 表格按行取回（单元格 | 分隔），PPT/PDF 按页标注；PDF 走本机 OCR 可能错字——拿不准的数字如实说明是识别结果，不要当成原文。" +
                    "纯文本文件（txt/md/csv/json）用 read_text_file，不要用本工具。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "path" to mapOf("type" to "string", "description" to "相对下载目录的文档路径，如 报告.docx、资料/年报.pdf"),
                    ),
                    "required" to listOf("path"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "save_summary_txt" -> WebTools.saveSummary(
                context,
                title = args.optString("title"),
                content = args.optString("content"),
            )

            ToolRegistry.TOOL_CODE_FILE -> WebTools.writeProjectFile(
                context,
                project = args.optString("project"),
                filePath = args.optString("file"),
                content = args.optString("content"),
            )

            ToolRegistry.TOOL_READ_CODE_FILE -> WebTools.readProjectFile(
                context,
                project = args.optString("project"),
                filePath = args.optString("file"),
            )

            // ── 文件工作区（作用域与禁区见 FileWorkspace 的类注释）──
            "list_files" -> FileWorkspace.listFiles(
                context,
                scope = args.optString("scope"),
                project = args.optString("project"),
                path = args.optString("path"),
            )

            "read_text_file" -> FileWorkspace.readTextFile(
                context,
                scope = args.optString("scope"),
                project = args.optString("project"),
                path = args.optString("path"),
            )

            "search_files" -> FileWorkspace.searchFiles(
                context,
                keyword = args.optString("keyword"),
                scope = args.optString("scope"),
            )

            "edit_text_file" -> FileWorkspace.editTextFile(
                context,
                project = args.optString("project"),
                path = args.optString("path"),
                mode = args.optString("mode"),
                content = args.optString("content"),
            )

            "apply_patch" -> FileWorkspace.applyPatch(
                context,
                project = args.optString("project"),
                path = args.optString("path"),
                operation = args.optString("operation"),
                patch = args.optString("patch"),
                lineHint = args.optInt("line_hint", 0),
            )

            "restore_file" -> FileWorkspace.restoreFile(
                context,
                project = args.optString("project"),
                path = args.optString("path"),
                backupName = args.optString("backup"),
            )

            "delete_file" -> FileWorkspace.deleteEntry(
                context,
                scope = args.optString("scope"),
                project = args.optString("project"),
                path = args.optString("path"),
            )

            "move_file" -> FileWorkspace.moveEntry(
                context,
                project = args.optString("project"),
                from = args.optString("from"),
                to = args.optString("to"),
            )

            // ── 压缩 / 解压 ──
            "zip_files" -> ArchiveTools.zipFiles(
                context,
                project = args.optString("project"),
                paths = stringList(args.optJSONArray("paths")),
                zipName = args.optString("zipName"),
            )

            "unzip_file" -> ArchiveTools.unzipFile(
                context,
                zipPath = args.optString("zipPath"),
                folder = args.optString("folder"),
            )

            "parse_document" -> DocTools.parse(context, args.optString("path"))

        else -> throw IllegalArgumentException("未知工具: $name")
        }
    }

    /** 取字符串数组参数（模型偶尔把数组写成字符串，这里只认真正的数组元素；非法元素当没传） */
    private fun stringList(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { (arr.opt(it) as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }
}
