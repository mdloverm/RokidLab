package com.rokidlab.phone.ai.tools

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolConfirmPolicy
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.dsh.DshHostTarballInstaller
import com.rokidlab.phone.ai.dsh.DshIndexCache
import com.rokidlab.phone.ai.dsh.DshIndexSourceStore
import com.rokidlab.phone.ai.dsh.DshPetSkinImporter
import com.rokidlab.phone.ai.dsh.DshPluginCenterSupport
import com.rokidlab.phone.ai.dsh.DshPluginIndex
import com.rokidlab.phone.ai.dsh.DshPluginMetaCache
import com.rokidlab.phone.ai.dsh.DshSidePanelImporter
import com.rokidlab.phone.ai.dsh.DshSkillTarballInstaller
import com.rokidlab.phone.ai.dsh.DshThemeImporter
import com.rokidlab.phone.ai.dsh.DshWallpaperImporter
import com.rokidlab.phone.ai.dsh.McpTarballInstaller
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.dsh.PluginClassifier
import com.rokidlab.phone.ai.dsh.SidePanelSectionStore
import com.rokidlab.phone.ai.dsh.ThemeImportResult
import com.rokidlab.phone.ai.dsh.ThemeProfile
import com.rokidlab.phone.ai.dsh.ThemeStore
import com.rokidlab.phone.ai.dsh.Wallpaper
import com.rokidlab.phone.ai.dsh.WallpaperImportResult
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.ai.mcp.McpOAuth
import com.rokidlab.phone.ai.mcp.McpRegistry
import com.rokidlab.phone.ai.mcp.McpServerStore
import com.rokidlab.phone.design.theme.BrewThemeManager
import com.rokidlab.phone.util.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * DSH 插件管理域——search/install/uninstall/list 四件套。
 *
 * ⚠️ **安装流水线与插件中心 UI 完全同口径**，不重写规则：
 *  名字格式校验 → 加载索引（DshIndexCache + etag 协商） → 精确/模糊查找插件 →
 *  npm 清单补全（DshPluginMetaCache） → supportOf 唯一入口判定 →
 *  compatInfo 兼容性闸门 → recommended 版本 → 七通道分派 → Installer/Importer。
 *
 *  任何口径差异 = bug。
 */
internal object DshPluginToolProvider : ToolProvider {

    private const val TAG = "DshPluginToolProvider"

    override val toolNames = setOf(
        "search_dsh_plugins",
        "install_dsh_plugin",
        "uninstall_dsh_plugin",
        "list_installed_dsh_plugins",
        "manage_dsh_theme",
        "delete_dsh_theme",
        "manage_dsh_wallpaper",
        "delete_dsh_wallpaper",
        "uninstall_mcp_server",
    )

    override fun tools(): List<ToolEntry> = listOf(

        ToolEntry(
            name = "search_dsh_plugins",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_search_dsh_plugins_name,
            descriptionRes = R.string.ai_tool_search_dsh_plugins_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
            statusText = "正在搜索 DSH 插件…",
            schema = toolSchema(
                name = "search_dsh_plugins",
                description = "从 dsh 插件市场按关键词搜索可用插件。返回插件名称、标题、作者、推荐版本、类型（MCP/技能/桌宠/壁纸/主题/侧栏/宿主）和兼容性状态。当用户说「帮我找一个 XX 插件」「有没有 XX 相关的 DSH 插件」「搜一下 dsh-xxx」时调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "keyword" to mapOf(
                            "type" to "string",
                            "description" to "搜索关键词：插件名片段（如 pet、mcp、wallpaper）、英文标题、或分类关键词。多关键词用空格分隔取 AND。",
                        ),
                        "target_type" to mapOf(
                            "type" to "string",
                            "enum" to listOf("mcp", "skill", "pet_skin", "wallpaper", "theme", "sidebar", "host"),
                            "description" to "可选，只搜某类插件：mcp=MCP server、skill=技能、pet_skin=桌宠皮肤、wallpaper=壁纸、theme=配色主题、sidebar=侧边栏面板、host=宿主半插件。默认不限类型。",
                        ),
                        "limit" to mapOf(
                            "type" to "integer",
                            "description" to "最多返回多少条结果。默认 10，建议 5~20 之间。",
                        ),
                    ),
                    "required" to listOf("keyword"),
                ),
            ),
        ),

        ToolEntry(
            name = "install_dsh_plugin",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_install_dsh_plugin_name,
            descriptionRes = R.string.ai_tool_install_dsh_plugin_desc,
            // 外部副作用：从 dsh 市场下载 npm/git 包并安装——需要明确的用户确认才能执行，
            // 风险档对齐 send_sms / uninstall_phone_app（EXTERNAL + BLOCK，无人值守时绝不偷偷装）。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
            statusText = "正在安装 DSH 插件…",
            summarize = { args ->
                val name = args.optString("name").ifBlank { args.optString("plugin_name") }
                if (name.isNotBlank()) "安装 DSH 插件 $name" else "安装 DSH 插件"
            },
            schema = toolSchema(
                name = "install_dsh_plugin",
                description = "从 dsh 插件市场安装指定插件。必须给插件名（如 dsh-pet、dsh-arknights-theme）。内部会走完整安装流水线：名字格式校验 → 索引查找 → 通道判定 → 兼容性检查 → 七通道分派 → 安装。不兼容或无法支持时会如实说明理由，不会强行安装。当用户说「安装 dsh-pet」「帮我装一下 arknights 主题」「装上 wallpaper 插件」时调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "插件在 dsh 市场的注册名（npm 包名，小写、用 - 分隔），如 dsh-pet、@scope/plugin-name、dsh-arknights-theme。精确匹配；若只有模糊关键词请先用 search_dsh_plugins 找到全名再传。",
                        ),
                    ),
                    "required" to listOf("name"),
                ),
            ),
        ),

        ToolEntry(
            name = "uninstall_dsh_plugin",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_uninstall_dsh_plugin_name,
            descriptionRes = R.string.ai_tool_uninstall_dsh_plugin_desc,
            // 外部副作用：删除已装插件是不可逆操作，风险档对齐 uninstall_phone_app（EXTERNAL + BLOCK）。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            statusText = "正在卸载 DSH 插件…",
            summarize = { args ->
                val name = args.optString("name")
                if (name.isNotBlank()) "卸载 DSH 插件 $name" else "卸载 DSH 插件"
            },
            schema = toolSchema(
                name = "uninstall_dsh_plugin",
                description = "卸载已安装的 DSH 插件（任意通道：MCP / 技能 / 桌宠皮肤 / 壁纸 / 主题 / 侧栏面板 / 宿主半插件）。内部按插件名查找并分派到对应通道的卸载器。卸载前请确认插件名——可用 list_installed_dsh_plugins 先查已装清单。当用户说「卸载 dsh-pet」「把那个桌宠插件删掉」时调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "要卸载的插件名（dsh 市场注册名，如 dsh-pet）",
                        ),
                    ),
                    "required" to listOf("name"),
                ),
            ),
        ),

        ToolEntry(
            name = "list_installed_dsh_plugins",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_list_installed_dsh_plugins_name,
            descriptionRes = R.string.ai_tool_list_installed_dsh_plugins_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在列出已装 DSH 插件…",
            schema = toolSchema(
                name = "list_installed_dsh_plugins",
                description = "列出当前 Lab 里通过 DSH 插件通道已安装的所有插件（七通道全查：MCP server / 技能 / 桌宠皮肤 / 壁纸 / 主题 / 侧栏面板 / 宿主半插件）。返回每个插件的名称、版本、通道和启用状态。当用户说「我装了哪些 DSH 插件」「列出已装插件」时有需要调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to emptyMap<String, Any>(),
                ),
            ),
        ),

        ToolEntry(
            name = "manage_dsh_theme",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_manage_dsh_theme_name,
            descriptionRes = R.string.ai_tool_manage_dsh_theme_desc,
            // 本机配色状态切换（可随时切回/恢复默认）—— LOCAL_SIDE_EFFECT，不走外部确认；
            // 仍标记 sideEffect 保证串行。
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在管理 DSH 主题…",
            schema = toolSchema(
                name = "manage_dsh_theme",
                description = "管理已导入的 DSH 配色主题（整套主题：配色 + 配套壁纸/桌宠立绘）。action=list 列出全部主题并标出当前使用中的一项；action=activate 切换主题（name 传 id 或名称），配套资产一并生效；action=restore_default 恢复默认配色并卸下主题附带资产。当用户说「有哪些主题」「换成 EVA 主题」「恢复默认配色」时调用。删除主题请用 delete_dsh_theme；安装新主题用 install_dsh_plugin。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("list", "activate", "restore_default"),
                            "description" to "list=列出主题；activate=切换主题；restore_default=恢复默认配色。默认 list。",
                        ),
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "action=activate 时必填：主题 id 或展示名称（可先 action=list 查看）。",
                        ),
                    ),
                ),
            ),
        ),

        ToolEntry(
            name = "delete_dsh_theme",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_delete_dsh_theme_name,
            descriptionRes = R.string.ai_tool_delete_dsh_theme_desc,
            // 删除导入的主题（连同配套壁纸/立绘整组清理）不可恢复 ⇒ EXTERNAL + BLOCK。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            statusText = "正在删除 DSH 主题…",
            summarize = { args ->
                val target = args.optString("name").ifBlank { args.optString("id") }
                if (target.isNotBlank()) "删除主题「$target」（不可恢复）" else "删除 DSH 主题"
            },
            schema = toolSchema(
                name = "delete_dsh_theme",
                description = "删除一个已导入的 DSH 配色主题（同源多皮肤整组一起删除，附带的主题壁纸/桌宠立绘一并清理；若删的是当前主题则回默认配色）。不可恢复，调用前请先用 manage_dsh_theme action=list 核对名称。当用户说「把 EVA 主题删掉」「删除那个配色主题」时调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "要删除的主题 id 或展示名称（可先用 manage_dsh_theme action=list 查看）",
                        ),
                    ),
                    "required" to listOf("name"),
                ),
            ),
        ),

        ToolEntry(
            name = "manage_dsh_wallpaper",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_manage_dsh_wallpaper_name,
            descriptionRes = R.string.ai_tool_manage_dsh_wallpaper_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            statusText = "正在管理 DSH 壁纸…",
            schema = toolSchema(
                name = "manage_dsh_wallpaper",
                description = "管理已导入的聊天背景壁纸（用户可见壁纸；主题附带的隐藏壁纸随主题管理）。action=list 列出全部壁纸并标出当前使用中的一张；action=activate 切换壁纸（name 传 id 或名称）；action=restore_default 恢复默认纯色背景。当用户说「有哪些壁纸」「换张背景」「把背景恢复默认」时调用。删除壁纸请用 delete_dsh_wallpaper；安装新壁纸用 install_dsh_plugin。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("list", "activate", "restore_default"),
                            "description" to "list=列出壁纸；activate=切换壁纸；restore_default=恢复默认纯色背景。默认 list。",
                        ),
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "action=activate 时必填：壁纸 id 或展示名称（可先 action=list 查看）。",
                        ),
                    ),
                ),
            ),
        ),

        ToolEntry(
            name = "delete_dsh_wallpaper",
            group = ToolRegistry.DOMAIN_DSH,
            displayNameRes = R.string.ai_tool_delete_dsh_wallpaper_name,
            descriptionRes = R.string.ai_tool_delete_dsh_wallpaper_desc,
            // 删除已导入壁纸不可恢复 ⇒ EXTERNAL + BLOCK。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            statusText = "正在删除 DSH 壁纸…",
            summarize = { args ->
                val target = args.optString("name").ifBlank { args.optString("id") }
                if (target.isNotBlank()) "删除壁纸「$target」（不可恢复）" else "删除 DSH 壁纸"
            },
            schema = toolSchema(
                name = "delete_dsh_wallpaper",
                description = "删除一张已导入的聊天背景壁纸（若删的是当前背景则回默认纯色背景）。不可恢复，调用前请先用 manage_dsh_wallpaper action=list 核对名称。当用户说「把那张壁纸删掉」时调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "要删除的壁纸 id 或展示名称（可先用 manage_dsh_wallpaper action=list 查看）",
                        ),
                    ),
                    "required" to listOf("name"),
                ),
            ),
        ),

        ToolEntry(
            name = "uninstall_mcp_server",
            group = ToolRegistry.DOMAIN_MCP,
            displayNameRes = R.string.ai_tool_uninstall_mcp_server_name,
            descriptionRes = R.string.ai_tool_uninstall_mcp_server_desc,
            // 删除 MCP server 配置及其全部工具（不可恢复）⇒ EXTERNAL + BLOCK。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            statusText = "正在卸载 MCP server…",
            summarize = { args ->
                val target = args.optString("name").ifBlank { args.optString("id") }
                if (target.isNotBlank()) "卸载 MCP server「$target」（不可恢复）" else "卸载 MCP server"
            },
            schema = toolSchema(
                name = "uninstall_mcp_server",
                description = "卸载一个已配置的 MCP server（外部工具服务器）：删除配置、断开连接、清掉它的全部工具与授权凭证。name 可传 server id 或显示名（可先用 list_installed_dsh_plugins 查看当前已装 MCP servers）。当用户说「卸载那个 MCP 服务器」「删掉 xxx-mcp」时调用。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "要卸载的 MCP server 的 id 或显示名（可先用 list_installed_dsh_plugins 查看）",
                        ),
                    ),
                    "required" to listOf("name"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "search_dsh_plugins" -> runBlocking(Dispatchers.IO) { executeSearch(context, args) }
            "install_dsh_plugin" -> runBlocking(Dispatchers.IO) { executeInstall(context, args) }
            "uninstall_dsh_plugin" -> runBlocking(Dispatchers.IO) { executeUninstall(context, args) }
            "list_installed_dsh_plugins" -> executeListInstalled(context)
            "manage_dsh_theme" -> executeManageTheme(context, args)
            "delete_dsh_theme" -> executeDeleteTheme(context, args)
            "manage_dsh_wallpaper" -> executeManageWallpaper(context, args)
            "delete_dsh_wallpaper" -> executeDeleteWallpaper(context, args)
            "uninstall_mcp_server" -> executeUninstallMcpServer(context, args)
            else -> throw IllegalArgumentException("Unknown tool: $name")
        }
    }

    // ─────────────────────────────── search ────────────────────────────────

    private suspend fun executeSearch(ctx: Context, args: JSONObject): String {
        val keyword = args.optString("keyword").trim()
        val targetTypeStr = args.optString("target_type").takeIf { it.isNotBlank() }
        val limit = args.optInt("limit").takeIf { it > 0 } ?: 10

        if (keyword.isBlank()) return "搜索关键词不能为空。请提供插件名片段或分类关键词，如 pet、mcp、wallpaper。"

        val result = loadIndex(ctx)
        val index = result.first
        if (index == null) {
            return when (val err = result.second) {
                null -> "插件市场目前没有可用索引，请稍后再试。"
                else -> "插件市场索引加载失败：$err"
            }
        }

        val target = targetTypeStr?.let { typeFromAlias(it) }
        val kwLower = keyword.lowercase()
        val tokens = kwLower.split(' ', ',').map { it.trim() }.filter { it.isNotBlank() }

        val scored = index.plugins.mapNotNull { p ->
            val meta = DshPluginMetaCache.cached(ctx, p.name)
            val support = DshPluginCenterSupport.supportOf(p, meta)
            val compat = DshPluginCenterSupport.compatInfo(p)
            val targetLabel = targetFromTarget(support.route.target)

            // 类型过滤
            if (target != null && support.route.target != target) return@mapNotNull null
            // 非可安装通道（DESKTOP_ONLY/UNKNOWN）默认不进搜索结果
            if (!support.supported) return@mapNotNull null

            // 关键词匹配：name/title/description/label/category/descriptionHint
            val haystack = listOfNotNull(
                p.name,
                p.title?.display()?.lowercase(),
                p.description?.display()?.lowercase(),
                meta?.description?.lowercase(),
                p.category,
                p.labels.joinToString(" ").lowercase(),
            ).joinToString(" ")
            if (tokens.any { it !in haystack }) return@mapNotNull null

            val rec = DshPluginIndex.recommended(p)
            val score = when {
                p.name.lowercase() == kwLower -> 100
                p.name.lowercase().startsWith(kwLower) -> 80
                p.name.lowercase().contains(kwLower) -> 60
                else -> 30
            }
            Triple(score, p, Triple(targetLabel, support, compat to rec))
        }.sortedByDescending { it.first }.take(limit)

        if (scored.isEmpty()) {
            val msg = buildString {
                append("没有找到匹配「$keyword」的 DSH 插件")
                if (target != null) append("（限定类型：${targetFromTarget(target)}）")
                append("。")
                // 小提示：也许市场索引没拉到或关键词太窄
                if (index.plugins.isEmpty()) append(" 插件市场索引为空，请确认网络通畅后重试。")
                else append(" 可以试试换个更短的关键词，如只搜 pet、mcp、skin。")
            }
            return msg
        }

        val sb = StringBuilder()
        sb.appendLine("找到 ${scored.size} 个匹配的 DSH 插件：")
        for ((_, p, info) in scored) {
            val (channelLabel, _, compatRec) = info
            val (compat, rec) = compatRec
            val title = p.title?.display()?.takeIf { it.isNotBlank() } ?: p.name
            val desc = p.description?.display()?.takeIf { it.isNotBlank() }
                ?: "(插件市场暂无描述)"
            val version = rec?.version ?: "(无版本)"
            val compatStr = when {
                compat == null -> "未知"
                compat.state == DshPluginCenterSupport.CompatState.COMPATIBLE -> "✓ 兼容"
                compat.state == DshPluginCenterSupport.CompatState.INCOMPATIBLE -> "✗ 不兼容 (${compat.detail ?: compat.evidence.name.lowercase()})"
                else -> "⚠ 未验证"
            }
            sb.appendLine()
            sb.appendLine("• ${p.name}  ($title)")
            sb.appendLine("  通道: $channelLabel  |  版本: $version  |  兼容: $compatStr")
            if (!desc.isNullOrBlank()) sb.appendLine("  简述: ${desc.take(120)}${if (desc.length > 120) "…" else ""}")
            if (!p.author.isNullOrBlank()) sb.appendLine("  作者: ${p.author}")
        }
        return sb.toString()
    }

    // ─────────────────────────────── install ────────────────────────────────

    private suspend fun executeInstall(ctx: Context, args: JSONObject): String {
        val rawName = args.optString("name").trim()
        if (rawName.isBlank()) return "请提供要安装的插件名，如 dsh-pet、@scope/plugin-name。"

        // ① 名字格式校验（npm 包名规范）
        val nameValidation = validateNpmName(rawName)
        if (nameValidation != null) {
            return "插件名格式不合法：$nameValidation\n" +
                "DSH 插件名必须符合 npm 包名规范——全部小写字母、数字或短横线(-)，" +
                "scoped 包形如 @scope/plugin-name。例如：dsh-pet、dsh-arknights-theme。"
        }
        val pluginName = rawName

        // ② 加载索引
        val loadResult = loadIndex(ctx)
        val index = loadResult.first
        if (index == null) {
            val err = loadResult.second
            return "插件市场索引加载失败：${err ?: "索引为空"}\n请确认网络通畅后重试。"
        }

        // ③ 精确匹配 + 模糊兜底查找
        val plugin = index.plugins.firstOrNull { it.name == pluginName }
            ?: index.plugins.firstOrNull { it.name.lowercase() == pluginName.lowercase() }
            ?: index.plugins.firstOrNull { pluginName.lowercase() in it.name.lowercase() }

        if (plugin == null) {
            // 给个模糊搜索建议
            val close = index.plugins.filter {
                it.name.lowercase().contains(pluginName.lowercase().take(6))
            }.take(5)
            val hint = if (close.isNotEmpty()) {
                "\n你可能想安装的是：\n" + close.joinToString("\n") { "  • ${it.name}" }
            } else "\n也可以先调用 search_dsh_plugins 搜索全名再安装。"
            return "插件市场中未找到名为「$pluginName」的插件。$hint"
        }

        // ④ 查 npm 清单补全描述（DshPluginMetaCache 有缓存优先）
        val meta = DshPluginMetaCache.cached(ctx, plugin.name)

        // ⑤ supportOf 唯一入口判定
        val support = DshPluginCenterSupport.supportOf(plugin, meta)
        if (!support.supported) {
            val reason = support.route.reason
            return buildString {
                append("插件「${plugin.name}」无法安装到当前 Lab：\n")
                append("原因：$reason\n")
                val target = support.route.target
                if (target == PluginClassifier.Target.DESKTOP_ONLY) {
                    append("这类插件需要 DSH 桌面端宿主（Cordis web 面板），在 Lab 手机/眼镜端没有等价插座。")
                } else if (target == PluginClassifier.Target.UNKNOWN) {
                    append("市场索引里的线索不足以判断插件类型，建议先在插件中心 UI 里点进详情确认后再装。")
                } else if (target == PluginClassifier.Target.GUARD_MAPPING) {
                    append("hook/策略类插件需要人工映射成 ToolGuard，暂不支持自动安装。")
                }
            }
        }

        val route = support.route
        val displayName = plugin.title?.display()?.takeIf { it.isNotBlank() } ?: plugin.name

        // ⑥ 兼容性检查
        val compat = DshPluginCenterSupport.compatInfo(plugin)
        if (compat != null && compat.state == DshPluginCenterSupport.CompatState.INCOMPATIBLE) {
            val detail = compat.detail ?: "引擎版本不匹配（需要 dsh ${compat.version}，当前基线 Lab v${compat.baseline}）"
            return buildString {
                append("⚠️ 插件「${plugin.name}」兼容性检测结果为**不兼容**，不建议安装。\n")
                append("理由：$detail\n")
                append("你可以仍执意安装（将绕过兼容性闸门），但插件可能无法正常工作。\n")
                append("若确需安装，请告诉我「强制安装 ${plugin.name}」。")
            }
        }

        // ⑦ 推荐版本
        val rec = DshPluginIndex.recommended(plugin)
        val version = rec?.version ?: ""
        val source = rec?.source

        // ⑧ 通道分派安装
        val channelLabel = targetFromTarget(route.target)
        Log.i(TAG, "install_dsh_plugin: ${plugin.name} target=${route.target} conf=${route.confidence} ver=$version")

        val result = when (route.target) {
            PluginClassifier.Target.MCP -> {
                McpTarballInstaller.install(ctx, plugin.name, version, source, displayName)
            }
            PluginClassifier.Target.SKILL -> {
                DshSkillTarballInstaller.install(ctx, plugin.name, version, source)
            }
            PluginClassifier.Target.PET_SKIN -> {
                DshPetSkinImporter.importFromNpm(ctx, plugin.name, version, source, displayName)
            }
            PluginClassifier.Target.SIDEBAR -> {
                DshSidePanelImporter.importFromNpm(
                    ctx, plugin.name, version, source, displayName,
                    slotLineLabel = { slots -> ctx.getString(R.string.dsh_side_slots_line, slots) },
                    noteLine = ctx.getString(R.string.dsh_side_note),
                    runnableNote = ctx.getString(R.string.dsh_side_note_runnable),
                )
            }
            PluginClassifier.Target.WALLPAPER -> {
                DshWallpaperImporter.importFromNpm(ctx, plugin.name, version, source, displayName)
            }
            PluginClassifier.Target.THEME -> {
                DshThemeImporter.importFromNpm(ctx, plugin.name, version, source, displayName)
            }
            PluginClassifier.Target.HOST -> {
                DshHostTarballInstaller.install(ctx, plugin.name, version, source, displayName)
            }
            else -> {
                return "插件「${plugin.name}」无法自动分派安装通道（目标=${route.target}，理由=${route.reason}）。"
            }
        }

        // ⑨ 结果格式化
        val compatStr = when {
            compat == null -> "（兼容性未验证）"
            compat.state == DshPluginCenterSupport.CompatState.COMPATIBLE -> "（兼容 ✓）"
            compat.state == DshPluginCenterSupport.CompatState.UNVERIFIED -> "（兼容性未验证 ⚠）"
            else -> "（标记为不兼容，但仍安装了 ✗）"
        }
        val basisLabel = when (support.basis) {
            DshPluginCenterSupport.Basis.MANIFEST -> "（按清单事实判定）"
            DshPluginCenterSupport.Basis.INDEX -> "（按索引线索判定）"
        }

        return when (result) {
            is McpTarballInstaller.InstallResult.Ok -> buildString {
                appendLine("✓ MCP server 插件安装成功！")
                appendLine("  名称: ${result.config.name}")
                appendLine("  版本: $version")
                appendLine("  通道: $channelLabel $basisLabel")
                append("  $compatStr")
            }
            is McpTarballInstaller.InstallResult.Fail -> buildString {
                appendLine("✗ MCP server 插件安装失败：${localizeInstallFail(ctx, result.reason)}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            is DshSkillTarballInstaller.InstallResult.Ok -> {
                val sb = StringBuilder()
                sb.appendLine("✓ 技能插件安装成功！")
                sb.appendLine("  已装技能: ${result.skillName}（${result.installedCount} 个）")
                if (result.failedCount > 0) {
                    sb.appendLine("  部分失败: ${result.failedCount} 个技能未能安装")
                }
                sb.appendLine("  插件: ${plugin.name}@$version")
                sb.appendLine("  通道: $channelLabel $basisLabel")
                sb.append("  $compatStr")
                sb.toString()
            }
            is DshSkillTarballInstaller.InstallResult.Fail -> buildString {
                appendLine("✗ 技能插件安装失败：${localizeInstallFail(ctx, result.reason)}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            is PetSkinStore.ImportResult.Ok -> buildString {
                appendLine("✓ 桌宠皮肤插件安装成功！")
                appendLine("  皮肤 ID: ${result.skin.id}")
                appendLine("  插件: ${plugin.name}@$version")
                appendLine("  通道: $channelLabel $basisLabel")
                append("  $compatStr")
            }
            is PetSkinStore.ImportResult.Fail -> buildString {
                appendLine("✗ 桌宠皮肤安装失败：${result.reason}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            is WallpaperImportResult.Ok -> buildString {
                appendLine("✓ 壁纸插件安装成功！")
                appendLine("  插件: ${plugin.name}@$version")
                appendLine("  通道: $channelLabel $basisLabel")
                append("  $compatStr")
            }
            is WallpaperImportResult.Fail -> buildString {
                appendLine("✗ 壁纸安装失败：${result.reason}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            is ThemeImportResult.Ok -> buildString {
                appendLine("✓ 配色主题插件安装成功！")
                appendLine("  主题名: ${result.name}")
                appendLine("  插件: ${plugin.name}@$version")
                appendLine("  通道: $channelLabel $basisLabel")
                append("  $compatStr")
            }
            is ThemeImportResult.Fail -> buildString {
                appendLine("✗ 主题安装失败：${result.reason}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            is SidePanelSectionStore.ImportResult.Ok -> buildString {
                appendLine("✓ 侧边栏面板插件安装成功！")
                appendLine("  插件: ${plugin.name}@$version")
                appendLine("  通道: $channelLabel $basisLabel")
                append("  $compatStr")
            }
            is SidePanelSectionStore.ImportResult.Fail -> buildString {
                appendLine("✗ 侧边栏面板安装失败：${result.reason}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            is DshHostTarballInstaller.InstallResult.Ok -> buildString {
                appendLine("✓ 宿主半插件安装成功！")
                appendLine("  版本: $version")
                appendLine("  插件: ${plugin.name}")
                appendLine("  通道: $channelLabel $basisLabel")
                append("  $compatStr")
            }
            is DshHostTarballInstaller.InstallResult.Fail -> buildString {
                appendLine("✗ 宿主插件安装失败：${localizeInstallFail(ctx, result.reason)}")
                appendLine("  插件: ${plugin.name}@$version")
            }
            else -> buildString {
                appendLine("✗ 安装结果无法识别，插件 ${plugin.name}@$version 未完成安装。")
            }
        }
    }

    // ──────────────────────────── uninstall ─────────────────────────────────

    private suspend fun executeUninstall(ctx: Context, args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isBlank()) return "请提供要卸载的插件名。"

        val sb = StringBuilder()
        var didUninstall = false

        // ① 桌宠皮肤通道（DshPetSkinImporter.uninstall 公开 API）
        //    皮肤 id 即 DSH 包名（PetSkinStore.ImportResult.Ok.skin.id = pkgName）
        runCatching {
            val ok = DshPetSkinImporter.uninstall(ctx, name)
            if (ok) {
                sb.appendLine("✓ 桌宠皮肤「$name」已卸载。")
                didUninstall = true
            }
        }

        // ② 宿主插件（DshHostTarballInstaller.uninstall 公开 API，需要先算 pluginId）
        runCatching {
            val hostId = DshHostTarballInstaller.pluginId(name)
            DshHostTarballInstaller.uninstall(ctx, hostId)
            sb.appendLine("✓ 宿主半插件「$name」($hostId) 已卸载。")
            didUninstall = true
        }

        // ③ MCP server 通道（McpServerStore + McpRegistry.disconnect + McpOAuth.clear，与设置页同口径）
        runCatching { tryUninstallMcp(ctx, name) }.getOrNull()?.let { msg ->
            sb.appendLine(msg)
            didUninstall = true
        }

        // ④ 技能 / 壁纸 / 主题 / 侧栏面板：主题与壁纸用各自专用工具（delete_dsh_theme /
        //    delete_dsh_wallpaper）；技能与侧栏面板目前只有设置页卸载入口，没有导出的 uninstall API。
        return if (didUninstall) {
            sb.toString().trimEnd()
        } else {
            buildString {
                append("对话通道暂时无法卸载「$name」。当前对话卸载器覆盖：MCP server、桌宠皮肤、宿主半插件。\n")
                append("主题请用 delete_dsh_theme，壁纸请用 delete_dsh_wallpaper；技能与侧栏面板请前往设置页 → DSH 插件中心卸载。\n")
                append("你可以先用 list_installed_dsh_plugins 确认插件的通道归属。")
            }
        }
    }

    // ────────────────────────── 主题 / 壁纸管理 ─────────────────────────────

    private fun findTheme(ctx: Context, target: String): ThemeProfile? {
        val themes = ThemeStore.list(ctx)
        return themes.firstOrNull { it.id == target }
            ?: themes.firstOrNull { it.id.equals(target, ignoreCase = true) }
            ?: themes.firstOrNull { it.name == target }
            ?: themes.firstOrNull { it.name.contains(target, ignoreCase = true) }
    }

    private fun findWallpaper(ctx: Context, target: String): Wallpaper? {
        val walls = WallpaperStore.list(ctx)
        return walls.firstOrNull { it.id == target }
            ?: walls.firstOrNull { it.id.equals(target, ignoreCase = true) }
            ?: walls.firstOrNull { it.name == target }
            ?: walls.firstOrNull { it.name.contains(target, ignoreCase = true) }
    }

    private fun executeManageTheme(ctx: Context, args: JSONObject): String {
        val action = args.optString("action").trim().lowercase().ifEmpty { "list" }
        val target = args.optString("name").trim()
        return when (action) {
            "list" -> {
                val themes = ThemeStore.list(ctx)
                if (themes.isEmpty()) {
                    return "当前还没有导入任何 DSH 配色主题。可以在插件中心安装主题类插件，或告诉我「安装 dsh-xxx 主题」。"
                }
                val activeId = BrewThemeManager.activeCustomId
                val sb = StringBuilder("已导入 ${themes.size} 个配色主题：\n")
                for (t in themes) {
                    val mark = if (t.id == activeId) "● 使用中" else "○"
                    sb.appendLine("• $mark ${t.name}  [id=${t.id}]  来源: ${t.source.ifBlank { "未知" }}")
                }
                sb.append("\n切换主题用 action=activate + name=<id 或名称>；恢复默认用 action=restore_default。")
                sb.toString().trimEnd()
            }
            "activate" -> {
                if (target.isBlank()) return "action=activate 需要 name（主题 id 或名称，可先用 action=list 查看）。"
                val profile = findTheme(ctx, target)
                    ?: return "没有找到主题「$target」。可先用 manage_dsh_theme action=list 查看已导入主题。"
                ThemeStore.activateBundle(ctx, profile)
                "✓ 已切换主题「${profile.name}」(${profile.id})。配套壁纸/桌宠立绘（若有）已一并通过主题生效。"
            }
            "restore_default" -> {
                ThemeStore.restoreBundleDefault(ctx)
                "✓ 已恢复默认配色；主题附带的壁纸/桌宠立绘（若有）也已卸下。"
            }
            else -> "action 只支持 list / activate / restore_default（收到「$action」）。"
        }
    }

    private fun executeDeleteTheme(ctx: Context, args: JSONObject): String {
        val target = args.optString("id").trim().ifBlank { args.optString("name").trim() }
        if (target.isBlank()) return "请提供要删除的主题 id 或名称（可先用 manage_dsh_theme action=list 查看）。"
        val profile = findTheme(ctx, target)
            ?: return "没有找到主题「$target」。可先用 manage_dsh_theme action=list 查看已导入主题。"
        ThemeStore.removeBundle(ctx, profile)
        return "✓ 已删除主题「${profile.name}」(${profile.id}) 及其配套壁纸/立绘（若有）；若它是当前主题，已回默认配色。"
    }

    private fun executeManageWallpaper(ctx: Context, args: JSONObject): String {
        val action = args.optString("action").trim().lowercase().ifEmpty { "list" }
        val target = args.optString("name").trim()
        return when (action) {
            "list" -> {
                val walls = WallpaperStore.list(ctx)
                if (walls.isEmpty()) return "当前还没有导入任何聊天背景壁纸。"
                val activeId = WallpaperStore.activeWallpaper?.id
                val sb = StringBuilder("已导入 ${walls.size} 张壁纸：\n")
                for (w in walls) {
                    val mark = if (w.id == activeId) "● 使用中" else "○"
                    sb.appendLine("• $mark ${w.name}  [id=${w.id}]  来源: ${w.source.ifBlank { "未知" }}")
                }
                sb.append("\n切换壁纸用 action=activate + name=<id 或名称>；恢复默认背景用 action=restore_default。")
                sb.toString().trimEnd()
            }
            "activate" -> {
                if (target.isBlank()) return "action=activate 需要 name（壁纸 id 或名称，可先用 action=list 查看）。"
                val wall = findWallpaper(ctx, target)
                    ?: return "没有找到壁纸「$target」。可先用 manage_dsh_wallpaper action=list 查看。"
                WallpaperStore.setActive(ctx, wall.id)
                "✓ 已切换聊天背景壁纸「${wall.name}」(${wall.id})。"
            }
            "restore_default" -> {
                WallpaperStore.setActive(ctx, null)
                "✓ 已恢复默认聊天背景（纯色）。"
            }
            else -> "action 只支持 list / activate / restore_default（收到「$action」）。"
        }
    }

    private fun executeDeleteWallpaper(ctx: Context, args: JSONObject): String {
        val target = args.optString("id").trim().ifBlank { args.optString("name").trim() }
        if (target.isBlank()) return "请提供要删除的壁纸 id 或名称（可先用 manage_dsh_wallpaper action=list 查看）。"
        val wall = findWallpaper(ctx, target)
            ?: return "没有找到壁纸「$target」。可先用 manage_dsh_wallpaper action=list 查看。"
        WallpaperStore.remove(ctx, wall.id)
        return "✓ 已删除壁纸「${wall.name}」(${wall.id})；若它是当前背景，已回默认背景。"
    }

    // ─────────────────────────── MCP 卸载 ──────────────────────────────────

    private fun executeUninstallMcpServer(ctx: Context, args: JSONObject): String {
        val target = args.optString("name").trim().ifBlank { args.optString("id").trim() }
        if (target.isBlank()) return "请提供要卸载的 MCP server 的 id 或显示名（可先用 list_installed_dsh_plugins 查看）。"
        val msg = tryUninstallMcp(ctx, target)
        if (msg != null) return msg
        val known = runCatching { McpServerStore.load(ctx) }.getOrDefault(emptyList())
        return if (known.isEmpty()) {
            "当前没有配置任何 MCP server。"
        } else {
            "没有找到名为「$target」的 MCP server。当前已配置：${known.joinToString("、") { "${it.name}(${it.id})" }}"
        }
    }

    /**
     * 按 id / 显示名 / dsh 包名哈希匹配并卸载一个 MCP server，与设置页删除流程同口径：
     * 删配置 → 断开连接（工具立即从模型清单消失）→ 清 OAuth 凭证 → 清解包目录。
     * 返回卸载成功说明；未命中返回 null。
     */
    private fun tryUninstallMcp(ctx: Context, target: String): String? {
        if (target.isBlank()) return null
        val configs = runCatching { McpServerStore.load(ctx) }.getOrDefault(emptyList())
        val pkgId = runCatching { McpTarballInstaller.serverId(target) }.getOrNull()
        val matched = configs.firstOrNull { it.id == target }
            ?: configs.firstOrNull { pkgId != null && it.id == pkgId }
            ?: configs.firstOrNull { it.name == target }
            ?: configs.firstOrNull { it.name.contains(target, ignoreCase = true) && target.length >= 2 }
            ?: return null
        McpServerStore.remove(ctx, matched.id)
        runCatching { McpRegistry.disconnect(ctx, matched.id) }
        runCatching { McpOAuth.clear(ctx, matched.id) }
        runCatching { File(File(ctx.filesDir, "dsh_mcp"), matched.id).deleteRecursively() }
        return "✓ MCP server「${matched.name}」(${matched.id}) 已卸载，相关工具已从清单移除。"
    }

    // ───────────────────────── list installed ───────────────────────────────

    private fun executeListInstalled(ctx: Context): String {
        val sb = StringBuilder()
        var totalCount = 0

        // ① MCP servers（McpRegistry.allStates 公开 API）
        val mcpStates = runCatching { McpRegistry.allStates() }.getOrDefault(emptyList())
        sb.appendLine("【MCP Servers】(${mcpStates.size})")
        for (state in mcpStates) {
            totalCount++
            val id = state.config.id
            val ver = McpTarballInstaller.installedVersion(ctx, id) ?: "(未知)"
            val status = when {
                state.connected -> "已连接"
                state.error != null -> "错误: ${state.error.take(40)}"
                else -> "待连接"
            }
            sb.appendLine("  • $id  v$ver  [$status]")
        }
        sb.appendLine()

        // 其余通道（宿主/桌宠/壁纸/主题/侧栏/技能）：这些通道的 store 没有公开 list API，
        // 对话通道暂无法自动枚举。如实告知用户。
        val unsupportedNote = buildString {
            appendLine("【宿主半插件 / 桌宠皮肤 / 壁纸 / 主题 / 侧栏 / 技能】")
            appendLine("  这些通道的已装清单请前往设置页 → DSH 插件中心查看。")
        }

        if (totalCount == 0) {
            return buildString {
                appendLine("当前通过对话可见的 DSH 插件（MCP servers）数量为 0。")
                appendLine()
                append(unsupportedNote)
                appendLine()
                append("你可以试试 search_dsh_plugins 搜索感兴趣的插件，或去设置→DSH 插件中心浏览市场。")
            }
        }

        sb.insert(0, "当前已通过 DSH 通道安装 $totalCount 个 MCP server：\n\n")
        sb.appendLine()
        sb.append(unsupportedNote)
        return sb.toString().trimEnd()
    }

    // ──────────────────────────── 辅助方法 ─────────────────────────────────

    /**
     * 加载插件索引（复用插件中心的 DshIndexCache + etag 协商逻辑，不走 UI 组件）。
     * 返回 Pair(index?, errorMessage?) —— index null 表示加载失败或空市场。
     */
    private suspend fun loadIndex(ctx: Context): Pair<DshPluginIndex.Index?, String?> =
        withContext(Dispatchers.IO) {
            val sources = DshIndexSourceStore.load(ctx)
            if (sources.isEmpty()) {
                return@withContext null to "没有配置插件市场源"
            }
            // 取第一个源（默认 cdn.dsh.so），与 PluginCenterPage 的「主源优先」逻辑对齐
            val src = sources.first()
            val url = src.url
            var cached = DshIndexCache.readBody(ctx, url)
            var etag = DshIndexCache.readEtag(ctx, url)
            // 坏正文清掉 etag，强制全量重拉
            if (etag != null && cached != null && DshPluginIndex.parse(cached) is DshPluginIndex.Result.Invalid) {
                DshIndexCache.purge(ctx, url)
                cached = null; etag = null
            }
            val decision = DshIndexCache.decide(
                System.currentTimeMillis(), src.lastLoadedAt, cached, etag,
            )
            when (decision) {
                is DshIndexCache.Decision.Cache -> {
                    val r = DshPluginIndex.parse(decision.body)
                    (r as? DshPluginIndex.Result.Ok)?.index to null
                }
                DshIndexCache.Decision.Network -> {
                    val raw = runCatching {
                        HttpClient.getStringRaw(
                            url,
                            headers = buildMap {
                                put("User-Agent", "RokidLab/1.0 (DshPluginToolProvider)")
                                etag?.let { put("If-None-Match", it) }
                            },
                        )
                    }.getOrNull()
                    when {
                        raw?.code == 304 && cached != null -> {
                            val r = DshPluginIndex.parse(cached)
                            (r as? DshPluginIndex.Result.Ok)?.index to null
                        }
                        raw?.code == 404 -> {
                            DshIndexCache.purge(ctx, url)
                            null to "索引源已清空（404）"
                        }
                        raw != null && raw.ok -> {
                            val parsed = DshPluginIndex.parse(raw.body)
                            if (parsed !is DshPluginIndex.Result.Invalid) {
                                DshIndexCache.write(ctx, url, raw.headers["etag"], raw.body)
                            } else {
                                DshIndexCache.purge(ctx, url)
                            }
                            when (parsed) {
                                is DshPluginIndex.Result.Ok -> parsed.index to null
                                is DshPluginIndex.Result.Invalid -> null to "${parsed.jsonPath}: ${parsed.reason}"
                                is DshPluginIndex.Result.Empty -> null to "索引为空（404 或源无内容）"
                            }
                        }
                        cached != null -> {
                            val r = DshPluginIndex.parse(cached)
                            val idx = (r as? DshPluginIndex.Result.Ok)?.index
                            idx to ctx.getString(R.string.plugin_center_index_cached)
                        }
                        else -> {
                            null to ctx.getString(R.string.plugin_center_index_unreachable)
                        }
                    }
                }
            }
        }

    /** npm 包名规范校验。返回 null = 合法；非 null = 错误描述。 */
    private fun validateNpmName(name: String): String? {
        if (name.isEmpty()) return "插件名不能为空"
        if (name.length > 214) return "插件名过长（最多 214 字符）"
        if (name.endsWith(".")) return "插件名不能以点号结尾"
        // scoped 包: @scope/name
        val regex = Regex("""^(@[a-z0-9][a-z0-9\-_.]*/)?[a-z0-9][a-z0-9\-_.]*$""")
        if (!regex.matches(name)) {
            return "不符合 npm 包名规范——只能包含小写字母、数字、短横线(-)、下划线(_)和点(.)；scoped 包形如 @scope/name"
        }
        return null
    }

    /** 用户给的通道别名 → PluginClassifier.Target */
    private fun typeFromAlias(s: String): PluginClassifier.Target? = when (s.lowercase()) {
        "mcp" -> PluginClassifier.Target.MCP
        "skill", "skills", "技能" -> PluginClassifier.Target.SKILL
        "pet_skin", "petskin", "pet", "skin", "桌宠" -> PluginClassifier.Target.PET_SKIN
        "wallpaper", "wallpapers", "壁纸" -> PluginClassifier.Target.WALLPAPER
        "theme", "themes", "主题", "配色" -> PluginClassifier.Target.THEME
        "sidebar", "sidepanel", "side_panel", "侧栏" -> PluginClassifier.Target.SIDEBAR
        "host", "宿主" -> PluginClassifier.Target.HOST
        else -> null
    }

    private fun targetFromTarget(t: PluginClassifier.Target): String = when (t) {
        PluginClassifier.Target.MCP -> "MCP Server"
        PluginClassifier.Target.SKILL -> "技能"
        PluginClassifier.Target.PET_SKIN -> "桌宠皮肤"
        PluginClassifier.Target.SIDEBAR -> "侧边栏面板"
        PluginClassifier.Target.WALLPAPER -> "壁纸"
        PluginClassifier.Target.THEME -> "配色主题"
        PluginClassifier.Target.HOST -> "宿主半插件"
        PluginClassifier.Target.GUARD_MAPPING -> "hook/策略映射"
        PluginClassifier.Target.DESKTOP_ONLY -> "仅桌面端"
        PluginClassifier.Target.UNKNOWN -> "未知/线索不足"
    }

    private fun localizeInstallFail(ctx: Context, reason: String): String {
        // 简单本地化——Installer 返回的 reason 是英文/技术描述。
        return when {
            reason.contains("download", true) -> "下载失败：$reason"
            reason.contains("unpack", true) || reason.contains("extract", true) -> "解包失败：$reason"
            reason.contains("network", true) -> "网络不通：$reason"
            reason.contains("manifest", true) || reason.contains("package.json", true) -> "包内缺少必需清单：$reason"
            reason.contains("invalid", true) -> "包内容不合法：$reason"
            reason.isBlank() -> "未知错误"
            else -> reason
        }
    }
}
