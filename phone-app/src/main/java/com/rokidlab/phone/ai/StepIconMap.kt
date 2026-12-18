package com.rokidlab.phone.ai

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TrackChanges
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.Web
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * 过程卡片图标映射（单测钉住的唯一产地；ChatBubble 与 GlassesProcessBridge 共用）。
 *
 * ## 结构：Kind 一级 + TOOL 域二级
 * 对标大厂（ChatGPT 任务卡 / Claude / Kimi / 豆包）的两条规律：
 * 1. **思考 = 星芒**（THINKING → AutoAwesome），星芒已是行业通用符号；
 * 2. **工具按域细分** —— 18 个工具域、40+ 工具不再共用一把扳手，
 *    `Kind.TOOL` 分支内按 [ToolRegistry.domainOfOrNull] 做二级映射，扳手只做兜底。
 *
 * ## 双端同源契约（改这里必须同步改眼镜端）
 * [iconIdOf] 返回的字符串对应 RokidLink `res/drawable/ic_step_<iconId>.xml`，
 * 与 `ProcessTimelineController.STEP_ICONS` 的**键集合逐项一致**——
 * 两端各有一份字面量集合的单测（[StepIconMapTest] / `AiChannelProtocolTest`），
 * 改任何一端都必须同步改另一端，否则眼镜端画出豆腐块或静默丢图标。
 *
 * 历史背景：眼镜端 v4.9 起用 9 字形子集字体（`mat_step_icons.ttf`）渲染 kind 图标，
 * v4.10 换成「手机端下发 iconId + 眼镜端 VectorDrawable」——手机端加图标不再需要
 * 重新子集化字体，眼镜端加一个 XML 即可。
 */
object StepIconMap {

    // ── iconId 契约（= 眼镜端 STEP_ICONS 键集合，两端单测各钉一份）──
    const val ID_AUTO_AWESOME = "auto_awesome"
    const val ID_MENU_BOOK = "menu_book"
    const val ID_BUILD = "build"
    const val ID_COMPRESS = "compress"
    const val ID_CHECKLIST = "checklist"
    const val ID_CHECK_CIRCLE = "check_circle"
    const val ID_SETTINGS = "settings"
    const val ID_STORAGE = "storage"
    const val ID_REPORT = "report"
    const val ID_SEARCH = "search"
    const val ID_WEB = "web"
    const val ID_FOLDER_OPEN = "folder_open"
    const val ID_TERMINAL = "terminal"
    const val ID_MUSIC_NOTE = "music_note"
    const val ID_ALARM = "alarm"
    const val ID_VISIBILITY = "visibility"
    const val ID_SMARTPHONE = "smartphone"
    const val ID_IMAGE = "image"
    const val ID_PHOTO_CAMERA = "photo_camera"
    const val ID_MIC = "mic"
    const val ID_SCIENCE = "science"
    const val ID_SMART_TOY = "smart_toy"
    const val ID_TRACK_CHANGES = "track_changes"
    const val ID_INFO = "info"
    const val ID_CAST = "cast"
    const val ID_EXTENSION = "extension"

    /** 全部合法 iconId（供单测断言与眼镜端契约集合同源） */
    internal val ALL_IDS: Set<String> = setOf(
        ID_AUTO_AWESOME, ID_MENU_BOOK, ID_BUILD, ID_COMPRESS, ID_CHECKLIST,
        ID_CHECK_CIRCLE, ID_SETTINGS, ID_STORAGE, ID_REPORT,
        ID_SEARCH, ID_WEB, ID_FOLDER_OPEN, ID_TERMINAL, ID_MUSIC_NOTE,
        ID_ALARM, ID_VISIBILITY, ID_SMARTPHONE, ID_IMAGE, ID_PHOTO_CAMERA,
        ID_MIC, ID_SCIENCE, ID_SMART_TOY, ID_TRACK_CHANGES, ID_INFO,
        ID_CAST, ID_EXTENSION,
    )

    /** 工具域 → (iconId, ImageVector)。**唯一产地**：域取自 ToolRegistry 的 DOMAIN_* 常量。 */
    private val DOMAIN_ICONS: Map<String, Pair<String, ImageVector>> = mapOf(
        ToolRegistry.DOMAIN_WEB to (ID_SEARCH to Icons.Outlined.Search),
        ToolRegistry.DOMAIN_BROWSER to (ID_WEB to Icons.Outlined.Web),
        ToolRegistry.DOMAIN_FILES to (ID_FOLDER_OPEN to Icons.Outlined.FolderOpen),
        ToolRegistry.DOMAIN_SHELL to (ID_TERMINAL to Icons.Outlined.Terminal),
        ToolRegistry.DOMAIN_MEDIA to (ID_MUSIC_NOTE to Icons.Outlined.MusicNote),
        ToolRegistry.DOMAIN_TIMER to (ID_ALARM to Icons.Outlined.Alarm),
        ToolRegistry.DOMAIN_GLASSES to (ID_VISIBILITY to Icons.Outlined.Visibility),
        ToolRegistry.DOMAIN_PHONE to (ID_SMARTPHONE to Icons.Outlined.Smartphone),
        ToolRegistry.DOMAIN_DISPLAY to (ID_IMAGE to Icons.Outlined.Image),
        ToolRegistry.DOMAIN_VISION to (ID_PHOTO_CAMERA to Icons.Outlined.PhotoCamera),
        ToolRegistry.DOMAIN_HEARING to (ID_MIC to Icons.Outlined.Mic),
        ToolRegistry.DOMAIN_RESEARCH to (ID_SCIENCE to Icons.Outlined.Science),
        ToolRegistry.DOMAIN_AIUI to (ID_SMART_TOY to Icons.Outlined.SmartToy),
        ToolRegistry.DOMAIN_GOAL to (ID_TRACK_CHANGES to Icons.Outlined.TrackChanges),
        ToolRegistry.DOMAIN_INFO to (ID_INFO to Icons.Outlined.Info),
        ToolRegistry.DOMAIN_SCREEN to (ID_CAST to Icons.Outlined.Cast),
        ToolRegistry.DOMAIN_MCP to (ID_EXTENSION to Icons.Outlined.Extension),
        // DSH 宿主插件工具：与 MCP 同类（外部作者提供的扩展工具），复用扩展图标
        ToolRegistry.DOMAIN_DSH to (ID_EXTENSION to Icons.Outlined.Extension),
        ToolRegistry.DOMAIN_KNOWLEDGE to (ID_MENU_BOOK to Icons.AutoMirrored.Outlined.MenuBook),
    )

    private val BUILD_ICON = ID_BUILD to Icons.Outlined.Build

    /**
     * 过程卡片图标（ChatBubble 渲染用）。
     *
     * - TOOL：按工具域二级映射，未知工具/未知域 → 扳手兜底（宁可是通用工具也不留空）；
     * - 其余 Kind 恒定。
     */
    fun iconOf(kind: AgentStep.Kind, toolName: String?): ImageVector = when (kind) {
        // 思考：星芒 —— 大厂通用符号（ChatGPT/Claude/豆包思考态），替代原大脑图标
        AgentStep.Kind.THINKING -> Icons.Outlined.AutoAwesome
        // 知识库检索：书 —— 区分"模型调了工具"和"App 自己先查了你的文档"
        AgentStep.Kind.KNOWLEDGE -> Icons.AutoMirrored.Outlined.MenuBook
        AgentStep.Kind.TOOL -> toolIcon(toolName).second
        // 压缩历史：压缩 —— 区分"它在想" vs"框架改了我的上下文"
        AgentStep.Kind.COMPRESS -> Icons.Outlined.Compress
        // 计划：清单（PlanChip 入口另见 ChatBubble）
        AgentStep.Kind.PLAN -> Icons.Outlined.Checklist
        // 收尾：对勾圆 —— "框架在补跑落盘"完成态，比旗子更"收完了"
        AgentStep.Kind.SUMMARY -> Icons.Outlined.CheckCircle
        // 框架行为：齿轮 —— 重试/降载是框架决定的，不是模型
        AgentStep.Kind.FRAMEWORK -> Icons.Outlined.Settings
        // 上下文注入：数据库 —— 回答"它凭什么知道这些"
        AgentStep.Kind.MEMORY -> Icons.Outlined.Storage
        // 自省：报表 —— "框架发现它自己有问题"，必须显眼
        AgentStep.Kind.REFLECT -> Icons.Outlined.Report
    }

    /**
     * 眼镜端 iconId（协议 process_step 第 8 字段，尾部可选）。
     *
     * 与 [iconOf] **同一张表**（同一函数族、同一映射），保证两端显示永远一致；
     * 眼镜端收到未知 iconId（版本差）时按 kind 兜底，见 ProcessTimelineController.stepIconId。
     */
    fun iconIdOf(kind: AgentStep.Kind, toolName: String?): String = when (kind) {
        AgentStep.Kind.THINKING -> ID_AUTO_AWESOME
        AgentStep.Kind.KNOWLEDGE -> ID_MENU_BOOK
        AgentStep.Kind.TOOL -> toolIcon(toolName).first
        AgentStep.Kind.COMPRESS -> ID_COMPRESS
        AgentStep.Kind.PLAN -> ID_CHECKLIST
        AgentStep.Kind.SUMMARY -> ID_CHECK_CIRCLE
        AgentStep.Kind.FRAMEWORK -> ID_SETTINGS
        AgentStep.Kind.MEMORY -> ID_STORAGE
        AgentStep.Kind.REFLECT -> ID_REPORT
    }

    /** 工具名 → 图标：域查 ToolRegistry（唯一产地），未知/查不到 → 扳手兜底。 */
    private fun toolIcon(toolName: String?): Pair<String, ImageVector> {
        if (!toolName.isNullOrBlank()) {
            val domain = ToolRegistry.domainOfOrNull(toolName)
            if (domain != null) DOMAIN_ICONS[domain]?.let { return it }
            // MCP 动态工具的 entryByName 理论上必有域；判据兜底仅防运行时装配间隙
            if (ToolRegistry.isMcpTool(toolName) || ToolRegistry.isDshHostTool(toolName)) {
                return ID_EXTENSION to Icons.Outlined.Extension
            }
        }
        return BUILD_ICON
    }
}
