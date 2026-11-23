package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.R

/**
 * dsh 索引分类的图标 + 本地化名映射（2026-11-23 插件中心「分类图标」改版）。
 *
 * 背景：真实索引里 icon 字段≈不存在（10.6MB 大索引仅 2 个空值），但 dshfind 官方
 * 分类体系非常规整——13152 条全部落在 16 个固定 category key 里（实测分布见
 * docs 会话记录）。给每类配一个 emoji 图标 + 中文名，插件行 100% 有图标、
 * 一眼看清功能，不依赖插件自带图标（覆盖率仅 ~25%）。
 *
 * key 是索引 `metadata.category` 原始值；未收录的新 key 兜底 🔷 + 原文展示。
 * 纯 JVM 可测（R 常量引用在 unit test classpath 可用，同 SidePanelTabs 纪律）。
 */
internal object DshCategorySupport {

    /** 16 个官方分类 key → emoji 图标（顺序按真实条数降序，便于人工核对）。 */
    private val ICONS: Map<String, String> = mapOf(
        "knowledge" to "📚", // 知识库 2021
        "office" to "📊", // 办公 1435
        "appearance" to "🎨", // 外观 1348
        "files" to "📁", // 文件 1290
        "web" to "🌐", // 网络 1195
        "connect" to "🔌", // 连接 1109
        "ai" to "🤖", // AI 1020
        "dev" to "💻", // 开发 1014
        "creator" to "✍️", // 创作 721
        "runtime" to "⚙️", // 运行时 490
        "security" to "🛡️", // 安全 393
        "finance" to "💰", // 财务 358
        "interface" to "🧩", // 界面 325
        "client" to "📱", // 客户端 208
        "life" to "🏠", // 生活 156
        "desktop" to "🖥️", // 桌面 69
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

    const val FALLBACK_ICON = "🔷"

    /**
     * top-rank 榜单原始 key → 榜单图标（2026-11-23）。
     * ⚠️ top-rank 索引的 metadata.category 是榜单名（stars/npm-week/…），不是功能分类——
     * 精选卡图标先按包名从功能索引反查 16 类，查不到再用这里的榜单图标兜底。
     */
    private val TOP_RANK_ICONS: Map<String, String> = mapOf(
        "stars" to "⭐", // Star 总榜
        "star-gain" to "📈", // 涨星榜
        "npm-total" to "📦", // 下载总榜
        "npm-week" to "🗓️", // 周下载榜
        "active" to "🔥", // 活跃榜
        "new-arrivals" to "🆕", // 新上架
    )

    /** 榜单专属图标；未知榜单 key 兜底 null（调用方再往首字符兜底）。 */
    fun topRankIcon(boardKey: String?): String? = boardKey?.let { TOP_RANK_ICONS[it] }

    /** 分类 emoji；未知 key 兜底 🔷。 */
    fun icon(key: String?): String = key?.let { ICONS[it] } ?: FALLBACK_ICON

    /** 分类名资源；未知 key 返回 null（调用方回退索引自带名/原始 key）。 */
    fun labelRes(key: String?): Int? = key?.let { LABELS[it] }

    /** 是否为收录的官方分类（unknown key 的 chip 仍显示，只是无专属图标）。 */
    fun isKnown(key: String): Boolean = ICONS.containsKey(key)
}
