package com.rokidlab.phone.ai.dsh

/**
 * 插件中心的纯逻辑支撑（2026-11-22，借鉴 dsh-Go 插件市场的五条落地项里不碰 UI 的部分）：
 *
 * - [trustTier]：信任徽章三档（官方/社区/未验证）——🚨 全部是**本地推导的线索**，
 *   不依赖索引扩展字段。author/repository 都是发布者自填的，与 [PluginClassifier] 的
 *   「线索级置信度」哲学同源：给用户参考，不给担保。
 * - [installedState]：已装状态匹配。匹配依据与各通道落盘格式一一对应：
 *   MCP 用 [McpTarballInstaller.serverId]（哈希于包名，与版本无关）；
 *   桌宠皮肤 / 侧栏区块落盘 source = `pkg@ver`（DshPetSkinImporter / DshSidePanelImporter）。
 * - [compareSemver]：宽松 SemVer 比较，只用于「索引推荐版本 > 已装版本」的更新提示。
 * - [featured] / [categoryChips]：精选榜单条目与分类 chips 的纯推导，UI 只做展示。
 */
internal object DshPluginCenterSupport {

    // ══════════ ⑤ 信任徽章 ══════════

    /** 三档信任线索：官方 > 社区 > 未验证。全部线索级，UI 不承诺任何担保。 */
    enum class TrustTier { OFFICIAL, COMMUNITY, UNVERIFIED }

    /**
     * dsh 官方 org：索引权威文档托管在 `deepseek-ai/deepseek-harness`，
     * 只有 author / 仓库 owner 命中这个 org 才给「官方」档。
     * （2026-11-22 实测 top-rank 1200 条：无一条来自官方 org，全部落入「社区」档——
     * 这正是预期行为，官方档是给未来可能出现的官方插件预留的。）
     */
    private val OFFICIAL_ORGS = setOf("deepseek-ai")

    fun trustTier(p: DshPluginIndex.Plugin): TrustTier {
        if (p.author?.lowercase() in OFFICIAL_ORGS) return TrustTier.OFFICIAL
        if (repoOwner(p.repository?.url)?.lowercase() in OFFICIAL_ORGS) return TrustTier.OFFICIAL
        // 有可核验坐标（https 仓库 + 作者署名）→ 社区；缺一 → 未验证
        return if (p.repository != null && !p.author.isNullOrBlank()) {
            TrustTier.COMMUNITY
        } else {
            TrustTier.UNVERIFIED
        }
    }

    /** `https://github.com/<owner>/<repo>` → `owner`；非 https（索引已强制 https）或没有仓库路径 → null */
    internal fun repoOwner(url: String?): String? {
        if (url == null || !url.startsWith("https://")) return null
        val path = url.removePrefix("https://").substringAfter('/', "")
        val seg = path.substringBefore('/').substringBefore('?')
        return seg.takeIf { it.isNotBlank() }
    }

    // ══════════ ④ 已装状态 ══════════

    // 角色词前缀（dsh-theme-holo / dsh-wallpaper-x / dsh-pet-skin-y …）——剥掉一层，别把中间的词误伤
    private val ROLE_PREFIXES = listOf("theme-", "wallpaper-", "wall-", "pet-skin-", "pet-", "skin-", "sidebar-", "skill-")

    /**
     * npm 包名 → 友好显示名（2026-11-24 用户反馈：索引标题全空的审计索引落盘名
     * 是 `@1015677515/dsh-theme-holo` 这种，侧栏三组里全是丑包名）：
     * 剥 `@scope/` 与 `dsh-` 前缀 → 剥一层角色词前缀 → 连字符转空格 → 逐词首字母大写。
     * 纯函数可测；剥完为空回落原名。
     */
    fun prettyPkgName(raw: String): String {
        val trimmed = raw.trim()
        var s = trimmed.removePrefix("@").substringAfter('/', trimmed.removePrefix("@"))
        if (s.startsWith("dsh-")) s = s.removePrefix("dsh-")
        ROLE_PREFIXES.firstOrNull { s.startsWith(it) }?.let { s = s.removePrefix(it) }
        val pretty = s.split('-', '_', ' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        return pretty.ifBlank { trimmed }
    }

    /**
     * 一个插件在 Lab 侧的已装状态。[version] 为 null 表示通道里有它但没记版本（如 MCP 只落 id）；
     * [updateAvailable] = 索引推荐版本严格大于已装版本。
     */
    data class InstalledState(val version: String?, val updateAvailable: Boolean)

    /**
     * 匹配一个索引插件是否已装（纯函数，JVM 可单测）。
     * [mcpVersionById]：id → 已装版本（读解包目录 package.json，读不到为 null）。
     * [pkgSources]：桌宠皮肤/侧栏区块落盘的 source 集合（`pkg@ver`）。
     */
    fun installedState(
        pkgName: String,
        recommendedVersion: String?,
        mcpIds: Set<String>,
        mcpVersionById: Map<String, String?>,
        pkgSources: Set<String>,
    ): InstalledState? {
        val mcpId = McpTarballInstaller.serverId(pkgName)
        // 命中通道即「已装」：MCP 版本可能读不到（package.json 缺失）——已装但无更新提示
        val pkgInstalled = pkgSources.firstOrNull { it.startsWith("$pkgName@") }
            ?.let { it.substringAfterLast('@').takeIf(String::isNotBlank) }
        val installed = when {
            mcpId in mcpIds -> mcpVersionById[mcpId] ?: ""
            pkgInstalled != null -> pkgInstalled
            else -> return null
        }
        val update = installed.isNotBlank() &&
            recommendedVersion != null &&
            compareSemver(recommendedVersion, installed) > 0
        return InstalledState(installed.ifBlank { null }, update)
    }

    /**
     * 宽松 SemVer 比较（>0 = a 更新）：
     * 核心段逐段数字比较（缺段补 0）；同核心时正式版 > 预发布，预发布段按字典序。
     * ⚠️ 只用于更新提示，不参与任何安装决策——dsh 索引已强制精确 SemVer，无需完整规范实现。
     */
    internal fun compareSemver(a: String, b: String): Int {
        val (ac, ap) = splitPre(a)
        val (bc, bp) = splitPre(b)
        val core = compareCore(ac, bc)
        if (core != 0) return core
        return when {
            ap == null && bp == null -> 0
            ap == null -> 1
            bp == null -> -1
            else -> ap.compareTo(bp)
        }
    }

    private fun splitPre(v: String): Pair<String, String?> {
        val i = v.indexOf('-')
        return if (i < 0) v to null else v.substring(0, i) to v.substring(i + 1)
    }

    private fun compareCore(a: String, b: String): Int {
        val aParts = a.split('.')
        val bParts = b.split('.')
        for (i in 0 until maxOf(aParts.size, bParts.size)) {
            val x = aParts.getOrNull(i)?.toLongOrNull() ?: 0L
            val y = bParts.getOrNull(i)?.toLongOrNull() ?: 0L
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    // ══════════ ③ 精选榜单（dsh.so top-rank） ══════════

    /**
     * dsh.so 精选榜单索引（2026-11-22 实测：`format:1` 标准索引，六张榜 × 200 条共 1200 条，
     * 与主索引相互独立可同时添加）。本身就是合法索引，直接用 [DshPluginIndex.parse] 解析，
     * 无需新数据结构。
     */
    const val TOP_RANK_URL = "https://cdn.dsh.so/market/top-rank.json"

    /**
     * 精选卡条目：[board] 是该条目录入的榜单分类的本地化标题（活跃榜/Star 总榜…）；
     * [boardKey] 是榜单原始 key（stars/star-gain/npm-total/npm-week/active/new-arrivals，
     * 2026-11-23 新增——top-rank 索引的 metadata.category 就是榜单名而非功能分类，
     * UI 用它挑榜单专属图标）。
     */
    data class FeaturedEntry(val plugin: DshPluginIndex.Plugin, val board: String, val boardKey: String = board)

    /**
     * 精选卡数据：保持榜单顺序（榜优先级 + 名次），只取能进 Lab 受管通道的条目，
     * 截前 [limit] 条——LazyRow 懒渲染不组合全部节点，但卡片数据集本身收口在几十条。
     */
    fun featured(
        index: DshPluginIndex.Index,
        isInstallable: (DshPluginIndex.Plugin) -> Boolean,
        limit: Int = 60,
    ): List<FeaturedEntry> {
        val out = ArrayList<FeaturedEntry>(limit)
        for (p in index.plugins) {
            if (!isInstallable(p)) continue
            val boardKey = p.category.orEmpty()
            val board = boardKey.takeIf { it.isNotEmpty() }
                ?.let { index.categories[it]?.display("zh") } ?: boardKey
            out += FeaturedEntry(p, board, boardKey)
            if (out.size >= limit) break
        }
        return out
    }

    // ══════════ ① 分类 chips ══════════

    /** 分类筛选 chip：[key] 是索引里的原始 category 值，[title] 是本地化显示名。 */
    data class CategoryChip(val key: String, val title: String, val count: Int)

    /**
     * 聚合多份索引里实际被插件使用的分类（去重 + 计数），按条数降序排列。
     * 只算一遍（调用方 remember 收口），全索引线性扫描。
     */
    fun categoryChips(indexes: List<DshPluginIndex.Index>): List<CategoryChip> {
        val count = HashMap<String, Int>()
        val titles = HashMap<String, String>()
        for (ix in indexes) {
            for (p in ix.plugins) {
                val c = p.category ?: continue
                count.merge(c, 1, Int::plus)
                titles.putIfAbsent(c, ix.categories[c]?.display("zh") ?: c)
            }
        }
        return count.entries
            .map { CategoryChip(it.key, titles[it.key] ?: it.key, it.value) }
            .sortedWith(compareByDescending<CategoryChip> { it.count }.thenBy { it.title })
    }
}
