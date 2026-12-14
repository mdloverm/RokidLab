package com.rokidlab.phone.ai.dsh

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Power
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.ui.graphics.vector.ImageVector
import com.rokidlab.phone.R

/**
 * dsh 索引分类的图标 + 本地化名映射（2026-11-23 插件中心「分类图标」改版；
 * 2026-12-13 图标体系统一：emoji → Material 矢量图标）。
 *
 * 背景：真实索引里 icon 字段≈不存在（10.6MB 大索引仅 2 个空值），但 dshfind 官方
 * 分类体系非常规整——13152 条全部落在 16 个固定 category key 里（实测分布见
 * docs 会话记录）。给每类配一个矢量图标 + 中文名，插件行 100% 有图标、
 * 一眼看清功能，不依赖插件自带图标（覆盖率仅 ~25%）。
 *
 * key 是索引 `metadata.category` 原始值；未收录的新 key 返回 null，
 * 调用方回退「标题首字符」（见 PluginCenterPage 的三级兜底）。
 *
 * 纯 JVM 可测：ImageVector 是纯 Kotlin 对象、Icons.Filled.* 不依赖 Android framework；
 * R 常量引用在 unit test classpath 可用（同 SidePanelTabs 纪律）。
 */
internal object DshCategorySupport {

    /** 16 个官方分类 key → 矢量图标（顺序按真实条数降序，便于人工核对）。 */
    private val ICONS: Map<String, ImageVector> = mapOf(
        "knowledge" to Icons.Filled.MenuBook, // 知识库 2021
        "office" to Icons.Filled.BarChart, // 办公 1435
        "appearance" to Icons.Filled.Palette, // 外观 1348
        "files" to Icons.Filled.Folder, // 文件 1290
        "web" to Icons.Filled.Language, // 网络 1195
        "connect" to Icons.Filled.Power, // 连接 1109
        "ai" to Icons.Filled.SmartToy, // AI 1020
        "dev" to Icons.Filled.Code, // 开发 1014
        "creator" to Icons.Filled.Draw, // 创作 721
        "runtime" to Icons.Filled.Settings, // 运行时 490
        "security" to Icons.Filled.Security, // 安全 393
        "finance" to Icons.Filled.Payments, // 财务 358
        "interface" to Icons.Filled.Extension, // 界面 325
        "client" to Icons.Filled.PhoneAndroid, // 客户端 208
        "life" to Icons.Filled.Home, // 生活 156
        "desktop" to Icons.Filled.Computer, // 桌面 69
    )

    private val LABELS: Map<String, Int> = mapOf(
        "knowledge" to R.string.plugin_cat_knowledge,
        "office" to R.string.plugin_cat_office,
        "appearance" to R.string.plugin_cat_appearance,
        "files" to R.string.plugin_cat_files,
        "web" to R.string.plugin_cat_web,
        "connect" to R.string.plugin_cat_connect,
        "ai" to R.string.plugin_cat_ai,
        "dev" to R.string.plugin_cat_dev,
        "creator" to R.string.plugin_cat_creator,
        "runtime" to R.string.plugin_cat_runtime,
        "security" to R.string.plugin_cat_security,
        "finance" to R.string.plugin_cat_finance,
        "interface" to R.string.plugin_cat_interface,
        "client" to R.string.plugin_cat_client,
        "life" to R.string.plugin_cat_life,
        "desktop" to R.string.plugin_cat_desktop,
    )

    /**
     * top-rank 榜单原始 key → 榜单图标（2026-11-23）。
     * ⚠️ top-rank 索引的 metadata.category 是榜单名（stars/npm-week/…），不是功能分类——
     * 精选卡图标先按包名从功能索引反查 16 类，查不到再用这里的榜单图标兜底。
     */
    private val TOP_RANK_ICONS: Map<String, ImageVector> = mapOf(
        "stars" to Icons.Filled.Star, // Star 总榜
        "star-gain" to Icons.Filled.TrendingUp, // 涨星榜
        "npm-total" to Icons.Filled.Inventory2, // 下载总榜
        "npm-week" to Icons.Filled.CalendarMonth, // 周下载榜
        "active" to Icons.Filled.LocalFireDepartment, // 活跃榜
        "new-arrivals" to Icons.Filled.NewReleases, // 新上架
    )

    /** 榜单专属图标；未知榜单 key 返回 null（调用方再往首字符兜底）。 */
    fun topRankIcon(boardKey: String?): ImageVector? = boardKey?.let { TOP_RANK_ICONS[it] }

    /** 分类矢量图标；未知/缺失 key 返回 null（= 无专属图标，调用方回退首字符）。 */
    fun icon(key: String?): ImageVector? = key?.let { ICONS[it] }

    /** 分类名资源；未知 key 返回 null（调用方回退索引自带名/原始 key）。 */
    fun labelRes(key: String?): Int? = key?.let { LABELS[it] }

    /** 是否为收录的官方分类（unknown key 的 chip 仍显示，只是无专属图标）。 */
    fun isKnown(key: String): Boolean = ICONS.containsKey(key)
}
