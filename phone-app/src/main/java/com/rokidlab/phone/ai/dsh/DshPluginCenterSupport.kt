package com.rokidlab.phone.ai.dsh

import java.util.concurrent.ConcurrentHashMap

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
     * [hostVersions]：宿主插件台账（[DshHostPluginStore]）里 `pkgName → 已装版本`；
     * 省略即不查宿主通道（既有调用方语义不变）。
     */
    fun installedState(
        pkgName: String,
        recommendedVersion: String?,
        mcpIds: Set<String>,
        mcpVersionById: Map<String, String?>,
        pkgSources: Set<String>,
        hostVersions: Map<String, String?> = emptyMap(),
    ): InstalledState? {
        val mcpId = McpTarballInstaller.serverId(pkgName)
        // 命中通道即「已装」：MCP 版本可能读不到（package.json 缺失）——已装但无更新提示
        val pkgInstalled = pkgSources.firstOrNull { it.startsWith("$pkgName@") }
            ?.let { it.substringAfterLast('@').takeIf(String::isNotBlank) }
        val installed = when {
            mcpId in mcpIds -> mcpVersionById[mcpId] ?: ""
            pkgInstalled != null -> pkgInstalled
            hostVersions.containsKey(pkgName) -> hostVersions[pkgName] ?: ""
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

    // ══════════ ⑥ 版本兼容（A0，2026-11-24） ══════════

    /**
     * 一个插件的「推荐版本」是否兼容 Lab 对齐的 DSH 基线。
     *
     * 与 [DshPluginIndex.recommended] 分工：那边只选「最高非预发布版本」，**不判兼容性**
     * （索引版本元数据的 engines.dsh 由本函数消费）。两者刻意分离——推荐是「装哪个」，
     * 兼容是「能不能装」，混淆会让 UI 把不兼容版本当可装推荐（A0 要补的正是这个缺口）。
     *
     * 返回 null 表示无推荐版本；否则给出判定与证据级别（报告 §7.1）。
     * 纯函数零 Android 依赖，可 JVM 单测。
     */
    fun versionCompat(plugin: DshPluginIndex.Plugin): VersionCompat? {
        val rec = DshPluginIndex.recommended(plugin) ?: return null
        return when (val verdict = DshVersionCompat.check(rec.enginesDsh)) {
            DshVersionCompat.Verdict.Compatible -> VersionCompat(
                version = rec.version,
                ok = true,
                evidence = DshVersionCompat.LAB_BASELINE.evidence,
                detail = null,
            )
            is DshVersionCompat.Verdict.Incompatible -> VersionCompat(
                version = rec.version,
                ok = false,
                evidence = DshVersionCompat.LAB_BASELINE.evidence,
                detail = verdict.reason,
            )
            is DshVersionCompat.Verdict.Unverified -> VersionCompat(
                version = rec.version,
                ok = false,
                evidence = DshVersionCompat.Evidence.UNVERIFIED,
                detail = verdict.reason,
            )
        }
    }

    /** 推荐版本的兼容性结论。[evidence]=UNVERIFIED 时 UI 必须标注「未验证」而非当作兼容。 */
    data class VersionCompat(
        val version: String,
        val ok: Boolean,
        val evidence: DshVersionCompat.Evidence,
        val detail: String?,
    )

    /** UI 用的三态（把 ok + evidence 收敛成一个互斥判据，避免各调用点各写一套 when 漏掉 UNVERIFIED）。 */
    enum class CompatState { COMPATIBLE, INCOMPATIBLE, UNVERIFIED }

    /**
     * [versionCompat] 的展示态投影。[baseline] 一并带出，详情页显示判定基线，
     * 让「兼容/不兼容」不是无根结论（报告 §7.1：判据必须带证据级别）。
     */
    data class CompatInfo(
        val state: CompatState,
        val version: String,
        val evidence: DshVersionCompat.Evidence,
        val detail: String?,
        val baseline: String = DshVersionCompat.LAB_BASELINE.version,
    )

    /** null = 连推荐版本都没有，不展示任何兼容结论（不是「未验证」）。 */
    fun compatInfo(plugin: DshPluginIndex.Plugin): CompatInfo? {
        val v = versionCompat(plugin) ?: return null
        // 证据优先：判不出来的即便 ok=false 也不能冒充「明确不兼容」。
        val state = when {
            v.evidence == DshVersionCompat.Evidence.UNVERIFIED -> CompatState.UNVERIFIED
            v.ok -> CompatState.COMPATIBLE
            else -> CompatState.INCOMPATIBLE
        }
        return CompatInfo(state, v.version, v.evidence, v.detail)
    }

    /**
     * 卡片徽标仅在异常态出现：兼容态静默（2026-11-23 用户已撤下「社区/官方」信任徽章——
     * 每张卡都显示同一个「兼容」同样是零信息量噪音）。详情页始终展示结论，信息无损。
     */
    fun showCompatBadge(info: CompatInfo?): Boolean =
        info != null && info.state != CompatState.COMPATIBLE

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

    /**
     * 分类筛选 chip：[key] 是索引里的原始 category 值，[title] 是本地化显示名。
     *
     * @deprecated 2026-12-18：官方 16 类已被「Lab 七通道」取代（见 [channelChips]）。
     * 保留本函数是因为**官方分类仍是有效的副信息**——卡片 meta 行仍展示它，
     * 用户能知道插件在 dsh 生态里属于哪类业务。
     */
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

    // ══════════ ①' 通道分类 chips（2026-12-18 分类改版）══════════

    /**
     * 一个插件的通道归属 + 判定依据。
     *
     * [basis] 是关键：MANIFEST = 读到了插件自己 `package.json` 里的**作者声明字段**
     * （`dsh.client.inject` / `dsh.bundle.patch` / `exports['./client']`…），
     * INDEX = 只能按索引元数据推断（**线索**，不是结论）。
     */
    data class ChannelAssignment(val target: PluginClassifier.Target, val basis: Basis)

    /**
     * 一条 Lab 安装通道的分类 chip。
     *
     * [count] = 该通道下的插件数（**当前已知**）。
     * [exact] = 该通道下的条目**是否全部**由清单核验（BASIS=MANIFEST）。
     * false ⇒ 计数里有靠索引线索猜出来的部分，或还有插件没核验完 ⇒ 只是下限。
     *
     * 补全口径（2026-12-18）：npm 源走 registry、git 源走 jsDelivr 镜像
     * （见 [DshPluginMetaCache.jsdelivrUrl]），两条都拿真清单；但补全是渐进的，
     * 且少量 git 仓库本身 404，所以补全完成前计数一直带 `~` 下限标记。
     */
    data class ChannelChip(
        val target: PluginClassifier.Target,
        val count: Int,
        val exact: Boolean,
    )

    /** 从支持判定结果里提取通道归属（只保留七条通道里的，且只保留可装的）。 */
    fun channelAssignments(supports: List<Support>): List<ChannelAssignment> =
        supports
            .filter { it.supported && DshChannelSupport.isChannel(it.route.target) }
            .map { ChannelAssignment(it.route.target, it.basis) }

    /**
     * 聚合成通道 chip。
     *
     * 顺序固定（[DshChannelSupport.ORDER] 的语义序），**不按条数排**——条数会随清单补全
     * 一路增长，动态排序会让用户点着点着 chip 就搬了家。
     */
    fun channelChips(assignments: List<ChannelAssignment>): List<ChannelChip> {
        val byTarget = HashMap<PluginClassifier.Target, MutableList<ChannelAssignment>>()
        for (a in assignments) {
            byTarget.getOrPut(a.target) { ArrayList() }.add(a)
        }
        return DshChannelSupport.ORDER.mapNotNull { target ->
            val list = byTarget[target] ?: return@mapNotNull null
            ChannelChip(target, list.size, list.all { it.basis == Basis.MANIFEST })
        }
    }

    // ══════════ ⑦ 运行时诊断快照（C，2026-11-24） ══════════

    /**
     * 三条台账（槽位 / 服务 / 命令）的统一诊断快照。
     *
     * 存在意义：C1 的目标是「两套服务面收敛成同一真相源」——收敛的验收物就是这一个
     * 函数：**一次调用能看到插件在当前运行时到底占了多少座位、用了哪些服务、注册了
     * 什么命令**，而不是三个地方各查各的。纯函数（只读台账），JVM 可测。
     *
     * @param surfaces 槽位台账快照（[DshSlotLedger.snapshot]）
     * @param services 服务统一视图（[DshServiceBus.unifiedSnapshot]）
     * @param commands 命令台账（[DshCommandLedger.list]）
     */
    fun runtimeDiagnostics(
        surfaces: Map<String, DshSlotLedger.SurfaceReport> = DshSlotLedger.snapshot(),
        services: List<DshServiceBus.UnifiedRow> = DshServiceBus.unifiedSnapshot(),
        commands: List<DshCommandLedger.Command> = DshCommandLedger.list(),
    ): RuntimeDiagnostics = RuntimeDiagnostics(
        surfaceCount = surfaces.size,
        occupiedSeats = surfaces.values
            .flatMap { it.slots }
            .mapNotNull { DshSeat.seatOf(it) }
            .distinct()
            .sortedBy { it.name },
        hostedServiceCount = services.count { it.hosted },
        stubServiceCount = services.count { it.stubConsumers.isNotEmpty() },
        unsupportedServiceCount = services.count { it.unsupportedConsumers.isNotEmpty() },
        commandCount = commands.size,
    )

    /**
     * 诊断结论。[stubServiceCount] 是**可信度关键指标**：>0 说明有插件在消费 Lab 没有真实现
     * 的服务（走的是防崩垫片），这类插件的行为不可当作已验证（A0 证据纪律）。
     * [unsupportedServiceCount]（P1，2026-12-16）是**明确拒绝面**：插件调了 Lab 体系里
     * 根本不存在的服务（`uiWorkspace` / `workspaces`），调用会 reject——不是「未验证」，
     * 是「知道且明确不给」，诊断上单独计一列，不再混进 stub。
     */
    data class RuntimeDiagnostics(
        val surfaceCount: Int,
        val occupiedSeats: List<DshSeat>,
        val hostedServiceCount: Int,
        val stubServiceCount: Int,
        val commandCount: Int,
        val unsupportedServiceCount: Int = 0,
    ) {
        /** 一句话摘要（日志/详情页用）。 */
        val summary: String
            get() = "surfaces=$surfaceCount seats=${occupiedSeats.size} " +
                "hosted=$hostedServiceCount stub=$stubServiceCount refused=$unsupportedServiceCount " +
                "cmds=$commandCount"

        /** 是否有任何运行时活动（全零 = 当前没有插件在跑东西，UI 显示"无活动"）。 */
        val idle: Boolean
            get() = surfaceCount == 0 && hostedServiceCount == 0 &&
                stubServiceCount == 0 && unsupportedServiceCount == 0 && commandCount == 0
    }

    // ══════════ ⑧ 能力声明（阶段 D，2026-11-24） ══════════

    /**
     * 从插件 package.json 原文解析能力声明并给出 Lab 授予结论。
     *
     * [packageJson] 来自 [DshPluginMetaCache]（`Meta.packageJson`，npm registry /latest 的
     * manifest 原文）；null = 还没探测到 ⇒ 返回 null（不表态，不是"无能力"）。
     * 解析到空数组 = 插件确实没声明能力 ⇒ 返回 0 条结论的 Summary（可展示"未声明"）。
     */
    fun capabilitySummary(packageJson: String?): DshCapabilities.Summary? {
        if (packageJson == null) return null
        return DshCapabilities.summarize(DshCapabilities.parseFromPackageJson(packageJson))
    }

    // ══════════ ⑨ 支持判定（P0 L0 清单翻译，2026-12-16） ══════════

    /**
     * 能落到 Lab 受管通道的七个目标（MCP / 技能 / 桌宠皮肤 / 侧栏面板 / 壁纸 / 主题 / 宿主插件）。
     * 过滤列表、卡片安装钮、详情页安装钮、精选榜单**共用这一个集合**——
     * 不允许再在 UI 里各列一份 `target == … || target == …`，那正是漏改的来源。
     * （宿主插件 = 2026-12-17 第 2 步 B：由内置翻译器在 proot 里运行，见 DshHostTarballInstaller）
     */
    private val INSTALLABLE_TARGETS = setOf(
        PluginClassifier.Target.MCP,
        PluginClassifier.Target.SKILL,
        PluginClassifier.Target.PET_SKIN,
        PluginClassifier.Target.SIDEBAR,
        PluginClassifier.Target.WALLPAPER,
        PluginClassifier.Target.THEME,
        PluginClassifier.Target.HOST,
    )

    fun isInstallableTarget(t: PluginClassifier.Target): Boolean = t in INSTALLABLE_TARGETS

    /** 判定依据：清单字段（结构化）还是索引线索（猜测）。展示在详情页，让结论有根。 */
    enum class Basis { MANIFEST, INDEX }

    /**
     * 一个插件在 Lab 里「能不能装/用」的判定结果。
     * [supported] = 有真实安装出口（七通道之一）；[route] 同时给出目标与理由供 UI 展示。
     */
    data class Support(
        val supported: Boolean,
        val route: PluginClassifier.Route,
        val basis: Basis,
    )

    /**
     * 清单事实解析缓存：列表过滤在 `metaTick` 每次推进时会对全量索引重算一遍
     * （补全进度每 50 条推一次 → 1.5 万条索引会重算几十轮），逐条重新 JSONObject 解析
     * 太贵。按「同一份 packageJson 实例」（identity + 长度）缓存，Meta 更新换新实例时自然失效。
     */
    private val factsMemo = ConcurrentHashMap<String, Pair<Int, DshManifest.Facts>>()

    /** 取（并缓存）插件的清单事实；无清单 / 非法 JSON → null（= 无清单，不是无信号）。 */
    fun factsOf(pluginName: String, packageJson: String?): DshManifest.Facts? {
        if (packageJson == null) return null
        val key = (System.identityHashCode(packageJson) shl 8) xor packageJson.length
        factsMemo[pluginName]?.let { if (it.first == key) return it.second }
        val facts = DshManifest.parse(packageJson) ?: return null
        if (factsMemo.size > 8192) factsMemo.clear()
        factsMemo[pluginName] = key to facts
        return facts
    }

    /**
     * 插件中心「支持判定」的**唯一入口**。
     *
     * - 有清单（npm 源已补全 `Meta.packageJson`）→ 走 [PluginClassifier.fromManifestWithFacts]：
     *   只读结构化字段（keywords / dsh.client / bin / dependencies / files），不猜名；
     * - 没清单（git 源或还没补全）→ 退回 [PluginClassifier.fromIndex] 的索引线索。
     *
     * 不支持的插件在插件中心**不展示**（2026-12-16 用户拍板）；这里只负责判定，不做展示策略。
     */
    fun supportOf(plugin: DshPluginIndex.Plugin, meta: DshPluginMetaCache.Meta?): Support {
        val pkg = meta?.packageJson
        if (pkg != null) {
            val facts = factsOf(plugin.name, pkg)
            if (facts != null) {
                val r = PluginClassifier.fromManifestWithFacts(
                    plugin, facts, descriptionHint = meta.description,
                )
                return Support(isInstallableTarget(r.target), r, Basis.MANIFEST)
            }
        }
        val r = PluginClassifier.fromIndex(plugin, meta?.description)
        return Support(isInstallableTarget(r.target), r, Basis.INDEX)
    }
}
