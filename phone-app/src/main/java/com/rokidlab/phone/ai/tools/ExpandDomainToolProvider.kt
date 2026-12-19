package com.rokidlab.phone.ai.tools

import android.content.Context
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import org.json.JSONObject

/**
 * ExpandDomainToolProvider —— P1-2 最小版（2026-11-30）：按需展开工具域的**元工具**。
 *
 * ## 解决什么
 *
 * 会话冻结面（P1-1）确立后，冻结轮只有 Tier0 ∪ 累计集；清单外能力的唯一逃生舱是
 * `[NEED_TOOLS]`（挂全量 ~120 个 schema，又慢又贵）。本工具给模型一条**廉价中间档**：
 * 调 `expand_domain(domain=…)` 只展开需要的那个域（十几个 schema），展开结果经
 * 域标记（`domain:<域>`）写进会话累计集 —— 后续轮常驻、只升不降（与点名/路由并入
 * 同一条冻结语义，见 AiConversationService.pickedToolHistory）。
 *
 * ## 怎么做到「不占缓存、不占容量」
 *  - 域标记不占 [AiConversationService 的 MAX_PICKED_HISTORY 工具容量]（域数 ≤ 18 天然有界）；
 *  - 展开发生在模型**调过工具之后**：本轮后续模型调用当场带上新面（主循环 hook 重装），
 *    后续轮由 residentNames() 按注册表现算展开 —— 设置页禁用的工具不会被展开进来。
 *
 * ## 描述即使用说明（Anthropic Tool Search 模式）
 * 模型看不到全量清单，域目录全写在下方 description 里 —— 这是模型判断「该开哪个域」
 * 的唯一依据，**改目录 = 改行为**（DSH 提案自认的风险：搜索质量取决于描述质量）。
 */
internal object ExpandDomainToolProvider : ToolProvider {

    const val TOOL_NAME = "expand_domain"

    /** 域标记前缀（写进会话累计集的形态），主循环与 residentNames() 共用此字面量语义 */
    const val DOMAIN_MARKER_PREFIX = "domain:"

    override val toolNames = setOf(TOOL_NAME)

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = TOOL_NAME,
            group = ToolRegistry.DOMAIN_INFO,
            displayNameRes = R.string.ai_tool_expand_domain_name,
            descriptionRes = R.string.ai_tool_expand_domain_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在展开工具域…",
            schema = toolSchema(
                name = TOOL_NAME,
                description = "按需展开一个工具域：把 <domain> 域的全部工具 schema 注入本会话" +
                    "（只升不降，后续轮常驻；重复展开同一域幂等）。当现有工具面不够用时**先调本工具**，" +
                    "而不是回 [NEED_TOOLS]（那会挂全量表，又慢又贵）。拿不准哪个域就选最接近的，" +
                    "展开后本域所有工具可直接调用。domain 取值与能力概览：" +
                    "info=时间/计算/设备状态/主动性开关（get_current_time/calculate/get_phone_status）｜" +
                    "knowledge=知识库检索与管理（search_knowledge_base）｜" +
                    "glasses=眼镜设备：电量/文件/应用/投屏/截屏（get_glasses_status/list_glasses_files/launch_glasses_app/look_at_view）｜" +
                    "timer=定时提醒与自主任务（manage_timer/schedule_agent_task）｜" +
                    "goal=目标管理（create_goal）｜" +
                    "media=音乐播放/歌词/封面（control_music/get_now_playing）｜" +
                    "display=手机端展示图片/图表（show_image/push_chart_to_glasses）｜" +
                    "web=联网搜索/读网页/HTTP/下载（search_web/fetch_webpage/http_request/download_file）｜" +
                    "files=文件工作区：列/读/搜/改/删/移/压缩/文档解析（list_files/read_text_file/edit_text_file）｜" +
                    "aiui=AIUI 智能体应用：生成/安装/打开/管理（save_code_file/install_aiui_project/open_aiui_app）｜" +
                    "phone=手机操作：拨号/短信/闹钟/日历/应用/音量/通知（call_phone/send_sms/set_phone_alarm）｜" +
                    "research=只读子助手调研（research_subtask）｜" +
                    "vision=拍照看图/截屏（look_at_view/capture_screen）｜" +
                    "hearing=环境音听取（listen_ambient）｜" +
                    "shell=Linux 容器与脚本（run_shell/install_packages/save_script）｜" +
                    "mcp=第三方 MCP 工具（list_mcp_servers/uninstall_mcp_server）｜" +
                    "dsh=DSH 插件与扩展：插件搜索/安装/卸载、主题与壁纸管理（search_dsh_plugins/install_dsh_plugin/manage_dsh_theme/manage_dsh_wallpaper）｜" +
                    "browser=App 内网页浏览操作（browser_snapshot/browser_click）｜" +
                    "screen=无障碍屏幕操作（tap_screen/type_text）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "domain" to mapOf(
                            "type" to "string",
                            "enum" to ToolRegistry.DOMAIN_ALL.sorted(),
                            "description" to "要展开的域名（见描述里的域目录）",
                        ),
                    ),
                    "required" to listOf("domain"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        val domain = args.optString("domain").trim()
        if (domain.isEmpty()) {
            return "缺少 domain 参数。可选域：${ToolRegistry.DOMAIN_ALL.sorted().joinToString("、")}"
        }
        if (domain !in ToolRegistry.DOMAIN_ALL) {
            return "未知域「$domain」。可选域：${ToolRegistry.DOMAIN_ALL.sorted().joinToString("、")}"
        }
        val tools = ToolRegistry.entriesInDomain(domain)
        if (tools.isEmpty()) {
            return "域「$domain」当前没有可用工具（可能全部被设置页禁用）。如需其他能力请换一个域或如实告知用户。"
        }
        val lines = tools.joinToString("\n") { "- ${it.name}：${context.getString(it.descriptionRes)}" }
        return "已展开 $domain 域（${tools.size} 个工具），已注入本会话常驻面，后续轮直接可用，无需重复展开：\n$lines"
    }
}
