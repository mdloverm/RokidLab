package com.rokidlab.phone.ai.dsh

/**
 * 把 dsh 插件路由到 Lab 已有的受管通道。
 *
 * 🚨 **最关键的事实**：dsh 插件索引里**没有「插件类型」字段**（见官方 Index format reference）。
 * 索引只有 name/title/versions/source/engines，真正的类型写在插件包的 `package.json`
 * → `dsh.bundle.patch` → `cordis.patch.yml` 的挂载行里。所以分类必须分两级：
 *
 * 1. [fromIndex]：只看索引元数据，得到的是**线索不是结论**——置信度最高只能到 MEDIUM。
 * 2. [fromManifest]：拿到插件包的 package.json / patch 文本后再定性，才可能到 HIGH。
 *
 * 任何低于 HIGH 的判定都必须经用户确认（[Route.needsConfirmation]），
 * 这是为了不让「猜对了一半」的插件绕过 [com.rokidlab.phone.ai.approval.ApprovalGate]。
 * 本类只产出建议，**不执行安装**。
 */
internal object PluginClassifier {

    /** 路由目标。对应「同款外壳 + 原生内核」的四条落地通道 + 一条不接。 */
    enum class Target {
        /** MCP server 型 → McpRegistry + McpStdioBridge（stdio 走 proot） */
        MCP,
        /** SKILL.md 型 → SkillFetcher / SkillRegistry */
        SKILL,
        /**
         * 桌宠造型型（2026-11-20）：Lab 有原生等价插座（`pet.skin`，见 LabSlots.kt），
         * 可从包内提取静态形象素材注册成 Lab 桌宠皮肤——**形象可搬，动画帧/交互是 Lab 原生**。
         * 与 [DESKTOP_ONLY] 的区别：这类插件的价值不在 Cordis UI 组件，而在素材本身。
         */
        PET_SKIN,
        /**
         * 侧边栏面板型（2026-11-20）：Lab 有原生等价插座（`sidepanel.section`，见 LabSlots.kt），
         * 可提取包内 manifest/README/插槽指纹作为 Lab 快捷面板的**静态信息卡**——
         * 面板身份可搬，实时交互（React 面板 + webServer 路由）需 dsh web 宿主，桥不过来。
         * 与 [DESKTOP_ONLY] 的区别：这类插件至少有一块静态可提取的价值，不装就是纯损失。
         */
        SIDEBAR,
        /**
         * 壁纸资产型（2026-11-23，壁纸通道 P0）：包内含真壁纸图片资产（narrow/full/background
         * 命名的大图），可提取为 Lab 聊天背景（见 DshWallpaperImporter）。
         * 与 [DESKTOP_ONLY] 的区别同 [PET_SKIN]/[SIDEBAR]：价值在资产本身，不在 Cordis UI。
         */
        WALLPAPER,
        /**
         * 配色/主题型（2026-11-24，配色通道）：包内 CSS 变量可映射成 Lab 色板 17 槽位
         * 全局换色（见 CssThemeParser/DshThemeImporter）。形象类皮肤（client-ui-skin）
         * 的 UI 需要 webgui 宿主搬不动，但**配色是纯数据**——同通道提取。
         * 与 [DESKTOP_ONLY] 的区别：价值在色板数据本身，不在 Cordis UI。
         */
        THEME,
        /**
         * 宿主半插件型（2026-12-17，P2 第 2 步 B）：清单声明 cordis 挂载层（`dsh.bundle.patch`）
         * 且无 client 入口 —— 交 Lab 内置翻译器在 proot 里运行（见 DshHostTranslatorRuntime）：
         * `ctx.tools.register` 的工具接进 ToolRegistry（默认关、调用仍过审批），
         * `ctx.systemPrompt.section` 走尾消息注入；未翻译的 `inject` 服务会让该行被跳过。
         * 与 [DESKTOP_ONLY] 的区别：它不需要桌面 UI 宿主，Lab 的翻译器就是它的宿主。
         */
        HOST,
        /** hook/策略型 → 人工映射成 ToolGuard，不自动执行 Cordis 代码 */
        GUARD_MAPPING,
        /** 桌面 UI / 皮肤 / 面板 → 明确标「仅桌面端」，不接 */
        DESKTOP_ONLY,
        /** 线索不足，只展示，不给安装按钮 */
        UNKNOWN,
    }

    data class Route(
        val target: Target,
        val confidence: Confidence,
        val reason: String,
        /** 从索引能推出的 npm/git 坐标，仅用于展示来源，不是安装命令 */
        val sourceHint: String? = null,
    ) {
        /** 低于 HIGH 的一律要用户确认；DESKTOP_ONLY/UNKNOWN 本来就不装。 */
        val needsConfirmation: Boolean
            get() = target != Target.DESKTOP_ONLY && target != Target.UNKNOWN && confidence != Confidence.HIGH
    }

    enum class Confidence { HIGH, MEDIUM, LOW }

    /**
     * 第一级：只看索引。⚠️ 这是启发式，官方索引没有类型字段。
     * 规则刻意保守——名字含 `mcp` 也只给 MEDIUM，因为 npm 上叫 mcp 的包可能是别的东西。
     *
     * [descriptionHint]（2026-11-23 方案 A）：审计索引 title/description 全空，
     * 这里可传入从 npm registry 补全的描述（见 DshPluginMetaCache）参与正信号判定。
     * ⚠️ hint **只用于正信号**（MCP/技能/桌宠），桌面词扫描仍只看索引原文——
     * 描述里出现「面板/桌面」是正常叙述（如"结果显示在侧边栏面板"），
     * 混进桌面词扫描会把大量可装插件错杀成 DESKTOP_ONLY（PC 全量统计实证过该误报率）。
     */
    fun fromIndex(p: DshPluginIndex.Plugin, descriptionHint: String? = null): Route {
        val baseHaystack = listOfNotNull(p.name, p.title?.display(), p.description?.display())
            .joinToString(" ").lowercase()
        val hintLower = descriptionHint?.takeIf { it.isNotBlank() }?.lowercase()
        val haystack = listOfNotNull(baseHaystack, hintLower).joinToString(" ")
        val hint = p.versions.firstOrNull()?.let { sourceHintOf(it.source, p.name) }

        // 桌面独占信号优先：这些在手机上没有宿主（Cordis ctx.slots / forgePanel），装了就是坏的。
        // ⚠️ 桌宠造型要先于桌面判定：包名/描述同时含桌面词和桌宠词（如 "desktop-pet"）时，
        // 它的价值在素材而不在 Cordis UI——走 PET_SKIN（素材提取）而不是 DESKTOP_ONLY。
        // hint 参与桌宠判定（描述提到桌宠是强信号），但不参与桌面词判定（见上）。
        if (isPetSkin(p, haystack)) {
            return Route(
                Target.PET_SKIN, Confidence.MEDIUM,
                "桌宠造型插件：可提取包内素材作为 Lab 桌宠皮肤（形象可搬，动画帧为 Lab 原生）", hint,
            )
        }
        // 侧栏线索必须先于桌面词判定：侧栏插件的描述几乎必含 panel/slot（DESKTOP_WORDS
        // 里都有），先判桌面会把所有侧栏插件错杀成"仅桌面"。
        if (isSidebar(p)) {
            return Route(
                Target.SIDEBAR, Confidence.MEDIUM,
                "侧边栏面板插件：可提取身份/说明为 Lab 侧边栏信息卡（实时交互面板需 dsh web 宿主）", hint,
            )
        }
        // 壁纸线索也必须先于桌面词判定（2026-11-23）：theme/wallpaper 都在 DESKTOP_WORDS 里，
        // 真壁纸资产包（dsh-arknights-theme 等）会被桌面词错杀成"仅桌面"。
        // 排除名含 mcp 的包（wallpaper-mcp 是 MCP 服务器，不是壁纸包）。
        val nameTokens = p.name.lowercase().split('-', '_', '.')
        val nameIsWallpaper = nameTokens.any { it == "wallpaper" || it == "wallpapers" } &&
            !nameTokens.contains("mcp")
        if (nameIsWallpaper) {
            return Route(
                Target.WALLPAPER, Confidence.MEDIUM,
                "包名含壁纸标识：可提取包内图片资产为 Lab 聊天背景（提取时验证真壁纸）", hint,
            )
        }
        // npm 描述里的壁纸正信号（hint 只参与正信号，见上）：描述明说壁纸才给低置信线索。
        if (hintLower != null && containsAny(hintLower, WALLPAPER_HINT_WORDS) &&
            !containsAny(hintLower, MCP_WORDS)
        ) {
            return Route(
                Target.WALLPAPER, Confidence.LOW,
                "npm 描述含壁纸信号：可提取包内图片资产为聊天背景（提取时验证真壁纸）", hint,
            )
        }
        // 配色/主题线索（2026-11-24 配色通道）：包名 token theme/skin → THEME。
        // 必须先于桌面词判定——theme/皮肤 都在 DESKTOP_WORDS 里，主题包会被错杀成"仅桌面"。
        // 排除名含 mcp 的包（theme-mcp 是 MCP 服务器）。skin token 不会误伤桌宠（pet 判定已在前）。
        if (nameTokens.any { it == "theme" || it == "themes" || it == "skin" } &&
            !nameTokens.contains("mcp")
        ) {
            return Route(
                Target.THEME, Confidence.MEDIUM,
                "包名含主题/皮肤标识：可提取包内 CSS 变量为 Lab 全局配色（提取时验证真配色）", hint,
            )
        }
        // npm 描述里的配色正信号（hint 只参与正信号）：明说主题包/皮肤/CSS 配色才给低置信线索。
        if (hintLower != null && containsAny(hintLower, THEME_HINT_WORDS) &&
            !containsAny(hintLower, MCP_WORDS)
        ) {
            return Route(
                Target.THEME, Confidence.LOW,
                "npm 描述含主题/皮肤信号：可提取包内 CSS 变量为全局配色（提取时验证真配色）", hint,
            )
        }
        if (containsAny(baseHaystack, DESKTOP_WORDS)) {
            return Route(Target.DESKTOP_ONLY, Confidence.MEDIUM, "索引描述含桌面 UI/皮肤关键词，Lab 无对应宿主", hint)
        }
        // 名字直接带 mcp → 中等置信线索
        if (containsAny(p.name.lowercase(), listOf("mcp-server", "mcp_server", "dsh-mcp", "-mcp"))) {
            return Route(Target.MCP, Confidence.MEDIUM, "插件名含 MCP 标识；需查包内 dsh.bundle 确认", hint)
        }
        // npm 描述里的 MCP 正信号（2026-11-23 方案 A）：registry 描述比包名可靠，
        // 但裸 "mcp" 不算（MCP 客户端库也会说兼容 MCP）——要求服务端语境词。
        if (hintLower != null && containsAny(
                hintLower,
                listOf("@modelcontextprotocol", "mcp server", "mcp-server", "mcp 服务", "mcp 服务器", "model context protocol"),
            )
        ) {
            return Route(Target.MCP, Confidence.MEDIUM, "npm 描述含 MCP 服务端信号；需查包内 dsh.bundle 确认", hint)
        }
        // 名字带 skill / 仓库路径含 skills/ → 低置信线索
        if (containsAny(p.name.lowercase(), listOf("skill", "skills")) ||
            (p.repository?.directory ?: p.repository?.legacyPath ?: "").contains("skill", ignoreCase = true)
        ) {
            return Route(Target.SKILL, Confidence.LOW, "名字/仓库路径含 skill 线索；需确认包内确有 SKILL.md", hint)
        }
        // npm 描述里的技能正信号：明确说 SKILL.md / 技能包 / skill plugin 才给，
        // 避免"侧栏技能面板"这类叙述误报。
        if (hintLower != null && containsAny(
                hintLower,
                listOf("skill.md", "技能包", "skill 插件", "skill plugin", "skills plugin"),
            )
        ) {
            return Route(Target.SKILL, Confidence.MEDIUM, "npm 描述含技能包信号；需确认包内确有 SKILL.md", hint)
        }
        return Route(Target.UNKNOWN, Confidence.LOW, "索引无类型字段，无法从元数据判断插件能力", hint)
    }

    // ═══════════════════ L0 清单翻译（2026-12-16） ═══════════════════

    /**
     * 用 [DshManifest] 读出的**结构化字段**定性（不扫原文）。
     *
     * 与 [fromIndex] 的分工：索引没有类型字段，只能按名字/描述猜；清单里有作者亲手写的
     * `keywords` / `dsh.client.inject` / `bin` / `dependencies` / `files`，是**声明的证据**。
     * 所以这里只读字段，不再做「索引描述里出现 theme 就算主题包」这类子串扫描——那正是分类
     * 「像编的」的来源（实测描述写 "supports dark theme and light theme" 的插件会被误判成主题包）。
     * 文本短语只用于**清单自己写的 description**（作者声明）；索引描述一律不参与。
     *
     * 判定顺序沿用既有优先级：桌宠 → 侧栏 → 壁纸 → 主题 → MCP → 技能 → 未命中。
     * 两处刻意收紧：
     * - **MCP** 只认 `bin` 带 mcp / 包名以 `-mcp` 结尾或含 `mcp-server` / 依赖
     *   `@modelcontextprotocol/` 系包——`keywords` 里有 "mcp" 不算（`dsh-skill-mcp-market`
     *   这类「MCP 市场」插件就是这样误报的）。
     * - **SKILL** 只认清单里随包声明了 `SKILL.md`（`files` / `exports`）——`keywords: ["skills"]`
     *   是技能管理器的常见写法，不是技能包。
     */
    fun fromFacts(
        plugin: DshPluginIndex.Plugin,
        facts: DshManifest.Facts,
    ): Route {
        val hint = plugin.versions.firstOrNull()?.let { sourceHintOf(it.source, plugin.name) }
        val nameLower = plugin.name.lowercase()
        val tokens = nameLower.split('-', '_', '.', '/', '@').filter { it.isNotBlank() }
        val kws = facts.keywords.map { it.lowercase() }
        val kwTokens = kws.flatMap { k -> k.split('-', '_', '.', ' ').filter { it.isNotBlank() } }
        // 只看**清单自己写的** description（作者声明）；索引描述是聚合站文案（「supports dark theme」），
        // 拿它当证据就回到「按描述猜」的老路——有清单时索引线索一律不作数。
        val desc = facts.description.orEmpty().lowercase()

        fun anyKw(vararg words: String): Boolean =
            kws.any { it in words } || kwTokens.any { it in words }

        val mcpBin = facts.binNames.firstOrNull { it.contains("mcp", ignoreCase = true) }
        val mcpDeclared = nameLower.endsWith("-mcp") ||
            nameLower.contains("mcp-server") || nameLower.contains("mcp_server") ||
            mcpBin != null || facts.usesMcpSdk

        // ① 桌宠（先于一切：desktop-pet 同时含 desktop 词，价值在素材不在 Cordis UI）
        if (tokens.any { it == "pet" || it == "pets" || it == "mascot" } ||
            anyKw("desktop-pet", "pet", "pets", "mascot", "virtual-pet", "桌宠", "电子宠物") ||
            containsAny(desc, PET_PHRASES)
        ) {
            return Route(
                Target.PET_SKIN, Confidence.MEDIUM,
                "清单声明桌宠（包名 token / keywords 命中）：提取包内素材作为 Lab 桌宠皮肤（形象可搬，动画帧为 Lab 原生）", hint,
            )
        }
        // ② 侧栏：dsh.client.inject 依赖侧栏模块是最硬的证据（结构性依赖，不是命名习惯）
        val injectSidebar = facts.clientInject.firstOrNull { it.contains("sidebar", ignoreCase = true) }
        if (injectSidebar != null) {
            return Route(
                Target.SIDEBAR, Confidence.HIGH,
                "清单 dsh.client.inject 依赖侧栏模块（$injectSidebar）：客户端半注册侧栏插槽，可在 Lab WebView 运行", hint,
            )
        }
        if (tokens.any { it == "sidebar" || it == "sidepanel" } ||
            anyKw("sidebar", "side-panel", "sidepanel", "侧栏", "侧边栏")
        ) {
            return Route(
                Target.SIDEBAR, Confidence.MEDIUM,
                "清单声明侧栏（包名 token / keywords 命中）：客户端半可在 Lab WebView 运行，宿主半不运行", hint,
            )
        }
        // ③ 壁纸资产（声明 MCP 的除外——wallpaper 下载型 MCP 服务器比壁纸字样更具体）
        if (!mcpDeclared && (tokens.any { it == "wallpaper" || it == "wallpapers" } ||
                anyKw("wallpaper", "wallpapers", "壁纸")
                || containsAny(desc, WALLPAPER_WORDS))
        ) {
            return Route(
                Target.WALLPAPER, Confidence.MEDIUM,
                "清单声明壁纸资产（包名 token / keywords / 描述命中）：提取包内图片为 Lab 聊天背景（提取时验证真壁纸）", hint,
            )
        }
        // ④ 配色/主题
        if (!mcpDeclared && (tokens.any { it == "theme" || it == "themes" || it == "skin" || it == "skins" } ||
                anyKw("theme", "themes", "skin", "skins", "color-theme", "color-scheme", "主题", "皮肤", "配色")
                || containsAny(desc, THEME_HINT_WORDS))
        ) {
            return Route(
                Target.THEME, Confidence.MEDIUM,
                "清单声明主题/皮肤（包名 token / keywords 命中）：提取 CSS 变量为 Lab 全局配色（提取时验证真配色）", hint,
            )
        }
        // ⑤ MCP 服务端
        if (mcpDeclared) {
            val why = when {
                facts.usesMcpSdk -> "清单依赖 @modelcontextprotocol/*"
                mcpBin != null -> "清单 bin 声明 MCP 可执行入口（$mcpBin）"
                else -> "包名声明 MCP 服务端（-mcp 结尾或含 mcp-server）"
            }
            return Route(Target.MCP, Confidence.MEDIUM, "$why；可在 McpServersPage 手动配置", hint)
        }
        // ⑥ 技能包：只认随包声明的 SKILL.md
        if (facts.skillFileDeclared) {
            return Route(Target.SKILL, Confidence.HIGH, "清单随包声明含 SKILL.md（files/exports）", hint)
        }
        // ⑦ 宿主半插件（2026-12-17 第 2 步 B）：声明 cordis 挂载层且无 client 入口 ⇒ Lab 内置
        // 翻译器可运行宿主半（tools.register / systemPrompt.section，仍受审批与默认关约束）。
        // ⚠️ 只认「无 client 入口」的纯宿主半：同时带 client 的通用插件客户端半跑不了，
        // 装上也是半残（仍是 UNKNOWN，不给安装钮）；confidence 只给 MEDIUM——patch 内容
        // 清单里看不到（npm /latest 只有 manifest），桌面宿主依赖要等 tarball 里 patch 文本
        // 或翻译器 apply 结果才见分晓（安装后 /state 的 failed/skipped 行如实呈现）。
        if (!facts.hasClientEntry && facts.bundlePatch) {
            return Route(
                Target.HOST, Confidence.MEDIUM,
                "仅宿主半（清单声明 dsh.bundle.patch 且无 client 入口）：由 Lab 内置翻译器运行（工具注册 / 提示词段；未翻译的 inject 服务会跳过）",
                hint,
            )
        }
        val reason = if (facts.hasClientEntry) {
            "清单未命中任何 Lab 通道信号（通用客户端插件；Lab 只支持 MCP/技能/侧栏/桌宠/壁纸/主题/宿主插件）"
        } else {
            "清单未命中任何 Lab 通道信号（无 client 入口，也未声明 dsh.bundle.patch 宿主挂载层）"
        }
        return Route(Target.UNKNOWN, Confidence.LOW, reason, hint)
    }

    /**
     * 第二级：拿到包内文本后定性。
     * [packageJson] 是插件的 package.json 原文（含 `dsh.bundle` 声明）；
     * [patchText] 是 `dsh.bundle.patch` 指向的 cordis.patch.yml 原文（可为 null）；
     * [clientText] 是包内 client.js 的原文（可为 null——只有下载过 tarball 的链路才有，
     * 侧栏插槽注册指纹只出现在 client.js 里）。
     *
     * ⚠️ 这里也**不执行任何 JS**，只做关键词/字段判定。真正的 MCP stdio 命令最终由用户在
     * McpServersPage 里确认后填写——第三方插件的启动命令不能由猜测自动生成。
     *
     * 2026-12-16：`packageJson` 不再当原文 haystack 扫描，交 [DshManifest] → [fromFacts]；
     * 只有 `patchText` / `clientText`（tarball 内文件）才继续做文本扫描——
     * 前者是挂载声明，后者是插槽注册指纹，都在 tarball 里、清单里没有。
     */
    fun fromManifest(
        plugin: DshPluginIndex.Plugin,
        packageJson: String?,
        patchText: String?,
        clientText: String? = null,
    ): Route = fromManifestWithFacts(
        plugin,
        packageJson?.let { DshManifest.parse(it) },
        patchText,
        clientText,
    )

    /** [fromManifest] 的结构化版本（[facts] 已解析好时免重复解析，UI 列表逐条判定走这条）。 */
    internal fun fromManifestWithFacts(
        plugin: DshPluginIndex.Plugin,
        facts: DshManifest.Facts?,
        patchText: String? = null,
        clientText: String? = null,
        descriptionHint: String? = null,
    ): Route {
        val hint = plugin.versions.firstOrNull()?.let { sourceHintOf(it.source, plugin.name) }

        // 侧栏插槽指纹必须先于桌面宿主硬否定：侧栏插件本身就经 ctx.slots 注册，
        // 若先判 DESKTOP_SERVICE_WORDS，所有侧栏插件都会被"ctx.slots"错杀成仅桌面。
        // 有指纹 = 确认它是侧栏面板插件（信息卡可提取），不是"装了就坏的桌面 UI"。
        if (clientText != null && containsAny(clientText.lowercase(), SIDEBAR_SLOT_FINGERPRINTS)) {
            return Route(
                Target.SIDEBAR, Confidence.HIGH,
                "client.js 注册侧栏插槽（sidebar.panellist / sidebarRightTabs 等）；可提取为 Lab 侧边栏信息卡", hint,
            )
        }
        // patch 文本（cordis.patch.yml）：组合挂载声明，只扫 patch 本身。
        if (patchText != null) {
            val ptext = patchText.lowercase()
            // 壁纸/主题必须先于桌面宿主硬否定——真壁纸主题包本身就是经 ctx.slots 挂进
            // dsh 桌面的，先判桌面会把整条壁纸通道堵死。同时声明 MCP 的除外。
            if (containsAny(ptext, WALLPAPER_WORDS) && !containsAny(ptext, MCP_WORDS)) {
                return Route(
                    Target.WALLPAPER, Confidence.MEDIUM,
                    "patch 声明壁纸资产线索；提取为聊天背景（提取时验证真壁纸）", hint,
                )
            }
            if (containsAny(ptext, THEME_WORDS) && !containsAny(ptext, MCP_WORDS)) {
                return Route(
                    Target.THEME, Confidence.MEDIUM,
                    "patch 声明主题/皮肤线索；可提取 CSS 变量为 Lab 全局配色（提取时验证真配色）", hint,
                )
            }
            // 桌面宿主服务：命中即为硬否定，不因为同时出现 mcp 而放行。
            if (containsAny(ptext, DESKTOP_SERVICE_WORDS)) {
                return Route(Target.DESKTOP_ONLY, Confidence.HIGH, "patch 声明依赖桌面宿主服务（ctx.slots/forgePanel 等）", hint)
            }
            // Cordis hook/策略型：命中 dsh-base 的守卫/拦截事件，不能直接照搬到 Lab。
            if (containsAny(ptext, GUARD_WORDS)) {
                return Route(Target.GUARD_MAPPING, Confidence.HIGH, "patch 挂载 tools/* 或 agent/* 守卫事件，需人工映射成 ToolGuard", hint)
            }
            if (containsAny(ptext, MCP_WORDS) || plugin.name.lowercase().endsWith("-mcp")) {
                return Route(Target.MCP, Confidence.HIGH, "patch 声明 MCP 服务；可在 McpServersPage 手动配置", hint)
            }
            if (containsAny(ptext, SKILL_WORDS)) {
                return Route(Target.SKILL, Confidence.HIGH, "patch 声明 SKILL.md 载体；可走 SkillFetcher 安装", hint)
            }
        }
        // 清单事实（结构化字段）
        if (facts != null) {
            val r = fromFacts(plugin, facts)
            if (r.target != Target.UNKNOWN) return r
            // 事实未命中：声明了 cordis 字段就是「纯宿主/通用客户端插件」的明确结论，不再猜；
            // 完全不是 cordis 插件的普通 npm 包（无 dsh.*/无 client 入口）才退回索引线索。
            if (facts.bundlePatch || facts.hasClientEntry) return r
        }
        // package.json 声明了 dsh.bundle 但仍无法定性 —— 退回索引判定，保留它原有的置信度。
        // ⚠️ 不要在这里写死 LOW：索引线索本来给的是 MEDIUM（如 mcp-server），
        // manifest 没提供新信息 ≠ 线索变弱了，覆盖它属于「把可用信息弄丢」。
        return fromIndex(plugin, descriptionHint).copy(
            reason = "包内无可识别的 MCP/SKILL/guard/桌面 挂载声明，沿用索引线索",
        )
    }

    /** 供 UI 展示的来源坐标（dsh 安装语义：npm → name@version；git → commit）。 */
    private fun sourceHintOf(source: DshPluginIndex.Source, name: String): String = when (source) {
        is DshPluginIndex.Source.Npm -> source.registry?.let { "$name@registry:$it" } ?: "npm:$name"
        is DshPluginIndex.Source.Git -> "git:${source.url}#${source.commit.take(8)}" +
            (source.path?.let { " path=$it" } ?: "")
    }

    private fun containsAny(text: String, words: List<String>): Boolean = words.any { text.contains(it) }

    /**
     * 桌宠造型判定（收紧词表，防误伤）：
     * - 包名按 token 精确匹配（`-`/`_`/`.` 分词后等于 pet/pets/mascot）——
     *   裸 substring "pet" 会误伤 compete/carpet/petrol 这类包名；
     * - 描述/标题命中更长的固定短语（桌宠 / desktop pet / virtual pet / 电子宠物 / mascot）。
     */
    private fun isPetSkin(p: DshPluginIndex.Plugin, haystack: String): Boolean {
        val tokens = p.name.lowercase().split('-', '_', '.')
        if (tokens.any { it == "pet" || it == "pets" || it == "mascot" }) return true
        return containsAny(haystack, PET_PHRASES)
    }

    /**
     * 侧栏判定（真实索引 15380 条实测后收紧，2026-11-20）：
     * 只认**包名 token**（dsh-sidebar / dsh-better-sidebar / dsh-token-usage-sidebar，160 个）。
     * 🚨 不认描述里的 "sidebar"——实测 1342 个插件描述提到 sidebar，其中绝大多数
     * （dsh-drawai/dsh-kline/主题类）只是"结果显示在侧边栏"，不是侧栏面板插件，
     * 按描述判定会误报 ~90% 的安装按钮。真伪的最终裁判是安装时的 client.js
     * 插槽指纹校验（DshSidePanelImporter.extract 硬拒绝），索引层宁缺勿滥。
     */
    private fun isSidebar(p: DshPluginIndex.Plugin): Boolean {
        val tokens = p.name.lowercase().split('-', '_', '.')
        return tokens.any { it == "sidebar" || it == "sidepanel" }
    }

    private val PET_PHRASES = listOf("桌宠", "desktop pet", "desktop-pet", "virtual pet", "电子宠物", "mascot")

    /** client.js 里侧栏插槽注册的静态指纹（零执行，纯文本扫描；DshSidePanelImporter 同源引用）。 */
    internal val SIDEBAR_SLOT_FINGERPRINTS = listOf(
        "sidebar.panellist",
        "sidebar.right.pane.tab",
        "sidebarrighttabs",
    )

    private val MCP_WORDS = listOf("ctx.mcp", "@modelcontextprotocol", "dsh-mcp", "mcp-server", "mcp_server")
    /** 壁纸正信号：包名 token（wallpaper/wallpapers）或 npm 描述明说壁纸 */
    private val WALLPAPER_HINT_WORDS = listOf("壁纸", "wallpaper", "wallpapers")
    /** manifest 级壁纸线索：package.json/patch 文本提到壁纸（真伪由提取器解包后定性） */
    private val WALLPAPER_WORDS = listOf("wallpaper", "壁纸")
    /** 配色正信号：npm 描述明说主题包/皮肤/CSS 配色（裸 "theme" 太泛不收） */
    private val THEME_HINT_WORDS = listOf("主题包", "皮肤", "theme pack", "css theme", "color theme", "color scheme")
    /** manifest 级配色线索：package.json/patch 文本提到 theme/skin（真伪由提取器解包后定性） */
    private val THEME_WORDS = listOf("theme", "skin", "主题", "皮肤")
    private val SKILL_WORDS = listOf("skill.md", "ctx.skills", "dsh-tool-skill")
    private val GUARD_WORDS = listOf("tools/pre-execute", "tools/post-execute", "agent/turn-stopping", "ctx.guard")
    private val DESKTOP_WORDS = listOf("desktop", "桌宠", "皮肤", "theme", "wallpaper", "slot", "panel")
    private val DESKTOP_SERVICE_WORDS = listOf("ctx.slots", "ctx.forgepanel", "ctx.conversation", "dsh-web-app")
}
