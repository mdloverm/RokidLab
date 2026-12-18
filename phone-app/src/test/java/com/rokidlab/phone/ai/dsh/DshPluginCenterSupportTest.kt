package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 插件中心纯逻辑单测（2026-11-22）：信任徽章推导 / 已装状态匹配 / SemVer 比较 /
 * 分类 chips 聚合 / 精选榜单截取。全部零 Android 依赖。
 */
class DshPluginCenterSupportTest {

    private fun plugin(
        name: String = "test-pkg",
        author: String? = "someone",
        repoUrl: String? = "https://github.com/someone/test-pkg",
        category: String? = null,
        sortValues: Map<String, Double?> = emptyMap(),
        description: String? = null,
    ): DshPluginIndex.Plugin = DshPluginIndex.Plugin(
        name = name,
        title = null,
        description = description?.let { DshPluginIndex.LocalizedText(it, mapOf("en" to it)) },
        icon = null,
        author = author,
        homepage = null,
        repository = repoUrl?.let { DshPluginIndex.RepositoryRef(it) },
        category = category,
        labels = emptyList(),
        sortValues = sortValues,
        versions = listOf(
            DshPluginIndex.Version("1.0.0", 1L, DshPluginIndex.Source.Npm(null), null),
        ),
    )

    private fun index(
        plugins: List<DshPluginIndex.Plugin>,
        categories: Map<String, DshPluginIndex.LocalizedText> = emptyMap(),
    ): DshPluginIndex.Index = DshPluginIndex.Index(
        format = 1,
        title = DshPluginIndex.LocalizedText("t", mapOf("en" to "t")),
        description = null,
        categories = categories,
        labels = emptyMap(),
        sortKeys = emptyMap(),
        plugins = plugins,
    )

    // ══════════ ⑤ 信任徽章 ══════════

    @Test
    fun `trust official by author case-insensitive`() {
        assertEquals(
            DshPluginCenterSupport.TrustTier.OFFICIAL,
            DshPluginCenterSupport.trustTier(plugin(author = "DeepSeek-AI")),
        )
    }

    @Test
    fun `trust official by repository owner`() {
        assertEquals(
            DshPluginCenterSupport.TrustTier.OFFICIAL,
            DshPluginCenterSupport.trustTier(
                plugin(author = "anyone", repoUrl = "https://github.com/deepseek-ai/whatever"),
            ),
        )
    }

    @Test
    fun `trust community when repo and author present`() {
        assertEquals(
            DshPluginCenterSupport.TrustTier.COMMUNITY,
            DshPluginCenterSupport.trustTier(plugin()),
        )
    }

    @Test
    fun `trust unverified when repo missing or author blank`() {
        assertEquals(
            DshPluginCenterSupport.TrustTier.UNVERIFIED,
            DshPluginCenterSupport.trustTier(plugin(repoUrl = null)),
        )
        assertEquals(
            DshPluginCenterSupport.TrustTier.UNVERIFIED,
            DshPluginCenterSupport.trustTier(plugin(author = null)),
        )
    }

    @Test
    fun `repoOwner parses first path segment only`() {
        assertEquals("owner", DshPluginCenterSupport.repoOwner("https://github.com/owner/repo"))
        assertEquals("owner", DshPluginCenterSupport.repoOwner("https://gitlab.com/owner/sub/group"))
        assertNull(DshPluginCenterSupport.repoOwner("https://github.com"))
        assertNull(DshPluginCenterSupport.repoOwner(null))
        assertNull(DshPluginCenterSupport.repoOwner("http://github.com/owner/repo"))
    }

    // ══════════ SemVer 比较 ══════════

    @Test
    fun `semver equal`() {
        assertEquals(0, DshPluginCenterSupport.compareSemver("1.2.3", "1.2.3"))
        assertEquals(0, DshPluginCenterSupport.compareSemver("1.0", "1.0.0"))
    }

    @Test
    fun `semver numeric segment compare`() {
        assertTrue(DshPluginCenterSupport.compareSemver("1.10.0", "1.9.0") > 0)
        assertTrue(DshPluginCenterSupport.compareSemver("2.0.0", "1.99.99") > 0)
        assertTrue(DshPluginCenterSupport.compareSemver("1.2.3", "1.2.4") < 0)
    }

    @Test
    fun `semver prerelease below release`() {
        assertTrue(DshPluginCenterSupport.compareSemver("1.0.0", "1.0.0-alpha") > 0)
        assertTrue(DshPluginCenterSupport.compareSemver("1.0.0-rc.1", "1.0.0") < 0)
    }

    // ══════════ ④ 已装状态 ══════════

    @Test
    fun `installed state via mcp serverId with update hint`() {
        val id = McpTarballInstaller.serverId("test-pkg")
        val st = DshPluginCenterSupport.installedState(
            "test-pkg", "2.0.0", setOf(id), mapOf(id to "1.0.0"), emptySet(),
        )
        assertEquals("1.0.0", st?.version)
        assertEquals(true, st?.updateAvailable)
    }

    @Test
    fun `installed state mcp without recorded version still counts as installed`() {
        val id = McpTarballInstaller.serverId("test-pkg")
        val st = DshPluginCenterSupport.installedState(
            "test-pkg", "2.0.0", setOf(id), emptyMap(), emptySet(),
        )
        assertEquals(null, st?.version)
        assertEquals(false, st?.updateAvailable)
    }

    @Test
    fun `installed state via pkg@ver source (pet skin or sidebar)`() {
        val st = DshPluginCenterSupport.installedState(
            "test-pkg", "2.0.0", emptySet(), emptyMap(), setOf("test-pkg@1.5.0"),
        )
        assertEquals("1.5.0", st?.version)
        assertEquals(true, st?.updateAvailable)
    }

    @Test
    fun `installed state matches scoped npm name by last @`() {
        val st = DshPluginCenterSupport.installedState(
            "@scope/pkg", "1.2.3", emptySet(), emptyMap(), setOf("@scope/pkg@1.2.3"),
        )
        assertEquals("1.2.3", st?.version)
        assertEquals(false, st?.updateAvailable)
    }

    @Test
    fun `installed state null when no channel has it`() {
        assertNull(
            DshPluginCenterSupport.installedState("test-pkg", "1.0.0", emptySet(), emptyMap(), setOf("other@1.0.0")),
        )
    }

    @Test
    fun `installed state via host plugin ledger with update hint`() {
        val st = DshPluginCenterSupport.installedState(
            "dsh-tool-image-gen", "2.0.0", emptySet(), emptyMap(), emptySet(),
            hostVersions = mapOf("dsh-tool-image-gen" to "1.0.0"),
        )
        assertEquals("1.0.0", st?.version)
        assertEquals(true, st?.updateAvailable)
        // 已装但版本读不到：仍算已装，无更新提示
        val noVer = DshPluginCenterSupport.installedState(
            "dsh-tool-image-gen", "2.0.0", emptySet(), emptyMap(), emptySet(),
            hostVersions = mapOf("dsh-tool-image-gen" to null),
        )
        assertEquals(null, noVer?.version)
        assertEquals(false, noVer?.updateAvailable)
    }

    // ══════════ ③ 精选榜单 ══════════

    @Test
    fun `featured keeps order filters installable and caps limit`() {
        val ix = index(
            listOf(
                plugin(name = "a", category = "stars"),
                plugin(name = "b", category = "stars"),
                plugin(name = "c", category = null),
            ),
            categories = mapOf("stars" to DshPluginIndex.LocalizedText("s", mapOf("zh" to "Star 总榜"))),
        )
        val out = DshPluginCenterSupport.featured(ix, { it.name != "b" }, limit = 10)
        assertEquals(listOf("a", "c"), out.map { it.plugin.name })
        assertEquals("Star 总榜", out[0].board)
        assertEquals("", out[1].board)
    }

    @Test
    fun `featured stops at limit`() {
        val ix = index((1..20).map { plugin(name = "p$it") })
        val out = DshPluginCenterSupport.featured(ix, { true }, limit = 5)
        assertEquals(5, out.size)
    }

    // ══════════ ① 分类 chips ══════════

    @Test
    fun `category chips aggregate count and sort by count desc`() {
        val ix = index(
            listOf(
                plugin(name = "a", category = "stars"),
                plugin(name = "b", category = "stars"),
                plugin(name = "c", category = "new-arrivals"),
                plugin(name = "d", category = null),
            ),
            categories = mapOf(
                "stars" to DshPluginIndex.LocalizedText("s", mapOf("zh" to "Star 总榜")),
                "new-arrivals" to DshPluginIndex.LocalizedText("n", mapOf("zh" to "新上架榜")),
            ),
        )
        val chips = DshPluginCenterSupport.categoryChips(listOf(ix))
        assertEquals(2, chips.size)
        assertEquals("stars", chips[0].key)
        assertEquals(2, chips[0].count)
        assertEquals("Star 总榜", chips[0].title)
        assertEquals(1, chips[1].count)
    }

    @Test
    fun `category chips fall back to raw key when no localized title`() {
        val ix = index(listOf(plugin(name = "a", category = "weird")))
        val chips = DshPluginCenterSupport.categoryChips(listOf(ix))
        assertEquals("weird", chips.single().title)
    }

    // ══════════ ② 包名美化（2026-11-24 用户反馈：审计索引落盘名是丑包名）══════════

    @Test
    fun `pretty pkg name strips scope and role prefixes`() {
        assertEquals("Holo", DshPluginCenterSupport.prettyPkgName("@1015677515/dsh-theme-holo"))
        assertEquals("Sunset", DshPluginCenterSupport.prettyPkgName("dsh-theme-sunset"))
        assertEquals("Whale Pet", DshPluginCenterSupport.prettyPkgName("dsh-whale-pet"))
        assertEquals("Neon Wall", DshPluginCenterSupport.prettyPkgName("@x/dsh-wall-neon-wall"))
        assertEquals("Plain Pkg", DshPluginCenterSupport.prettyPkgName("plain_pkg"))
    }

    @Test
    fun `pretty pkg name falls back to raw when nothing left`() {
        assertEquals("", DshPluginCenterSupport.prettyPkgName(""))
        assertEquals("Dsh", DshPluginCenterSupport.prettyPkgName("dsh"))
    }

    // ══════════ ⑥ 版本兼容（A0）══════════

    private fun pluginWithEngines(engine: String?): DshPluginIndex.Plugin = DshPluginIndex.Plugin(
        name = "compat-pkg", title = null, description = null, icon = null,
        author = "someone", homepage = null, repository = null, category = null,
        labels = emptyList(), sortValues = emptyMap(),
        versions = listOf(
            DshPluginIndex.Version("1.0.0", 1L, DshPluginIndex.Source.Npm(null), engine),
        ),
    )

    @Test
    fun `version compat consumes engines dsh of recommended version`() {
        // LAB_BASELINE=0.2.3-alpha.2：^0.2.2 容纳它（alpha.2 > 0.2.2 的下界判断见版本层单测）
        val ok = DshPluginCenterSupport.versionCompat(pluginWithEngines("^0.2.2"))
        assertTrue(ok!!.ok)
        assertEquals("1.0.0", ok.version)
        assertEquals(DshVersionCompat.Evidence.STATIC_CONTRACT, ok.evidence)

        val bad = DshPluginCenterSupport.versionCompat(pluginWithEngines("^0.3.0"))
        assertTrue(!bad!!.ok)
        assertEquals(DshVersionCompat.Evidence.STATIC_CONTRACT, bad.evidence)
        assertTrue(bad.detail!!.contains("not in range"))
    }

    @Test
    fun `version compat marks unverified range and no declaration`() {
        val unverified = DshPluginCenterSupport.versionCompat(pluginWithEngines("latest"))
        assertTrue(!unverified!!.ok)
        assertEquals(DshVersionCompat.Evidence.UNVERIFIED, unverified.evidence)

        val none = DshPluginCenterSupport.versionCompat(pluginWithEngines(null))
        assertTrue(none!!.ok) // 无声明 → 任意版本
    }

    @Test
    fun `compat info suppresses compatible badge but keeps detail evidence`() {
        val info = DshPluginCenterSupport.compatInfo(pluginWithEngines("^0.2.2"))!!
        assertEquals(DshPluginCenterSupport.CompatState.COMPATIBLE, info.state)
        assertEquals(DshVersionCompat.Evidence.STATIC_CONTRACT, info.evidence)
        assertEquals("0.2.3-alpha.2", info.baseline)
        assertFalse(DshPluginCenterSupport.showCompatBadge(info))
    }

    @Test
    fun `compat info shows incompatible and unverified on card`() {
        val bad = DshPluginCenterSupport.compatInfo(pluginWithEngines("^0.3.0"))!!
        assertEquals(DshPluginCenterSupport.CompatState.INCOMPATIBLE, bad.state)
        assertTrue(DshPluginCenterSupport.showCompatBadge(bad))

        val unknown = DshPluginCenterSupport.compatInfo(pluginWithEngines("latest"))!!
        assertEquals(DshPluginCenterSupport.CompatState.UNVERIFIED, unknown.state)
        assertEquals(DshVersionCompat.Evidence.UNVERIFIED, unknown.evidence)
        assertTrue(DshPluginCenterSupport.showCompatBadge(unknown))
    }

    @Test
    fun `compat info null when no recommended version`() {
        val noVersions = pluginWithEngines("^0.2.2").copy(versions = emptyList())
        assertNull(DshPluginCenterSupport.compatInfo(noVersions))
        assertFalse(DshPluginCenterSupport.showCompatBadge(null))
    }

    // ══════════ ⑦ 运行时诊断快照（C，2026-11-24） ══════════

    @Test
    fun `runtime diagnostics aggregates three ledgers`() {
        val surfaces = mapOf(
            "panel" to DshSlotLedger.SurfaceReport(
                "eva",
                listOf("conversation.input.dock", "sidebar.brand.mark", "settings.general.item"),
            ),
            "overlay" to DshSlotLedger.SurfaceReport("eva", listOf("shell.overlay")),
        )
        val services = listOf(
            DshServiceBus.UnifiedRow("compaction.policy", "eva", listOf("eva"), emptyList(), emptyList()),
            DshServiceBus.UnifiedRow("sessions", null, emptyList(), listOf("eva"), emptyList()),
            DshServiceBus.UnifiedRow("module:x", null, emptyList(), emptyList(), listOf("eva")),
            DshServiceBus.UnifiedRow("uiWorkspace", null, emptyList(), emptyList(), emptyList(), listOf("eva")),
        )
        val commands = listOf(
            DshCommandLedger.Command("sync", "Sync", "", "eva", "panel"),
        )
        val d = DshPluginCenterSupport.runtimeDiagnostics(surfaces, services, commands)
        assertEquals(2, d.surfaceCount)
        assertEquals(
            "三个 seat（dock/brand/settings）+ overlay = 4",
            4,
            d.occupiedSeats.size,
        )
        assertTrue(d.occupiedSeats.contains(DshSeat.SHELL_OVERLAY))
        assertEquals(1, d.hostedServiceCount)
        assertEquals("有 stub 消费者的服务数（可信度指标）", 1, d.stubServiceCount)
        assertEquals("P1：明确拒绝的服务单独计数，不混进 stub", 1, d.unsupportedServiceCount)
        assertEquals(1, d.commandCount)
        assertTrue(d.summary.contains("stub=1"))
        assertTrue(d.summary.contains("refused=1"))
    }

    @Test
    fun `runtime diagnostics of empty runtime is all zero`() {
        val d = DshPluginCenterSupport.runtimeDiagnostics(emptyMap(), emptyList(), emptyList())
        assertEquals(0, d.surfaceCount)
        assertTrue(d.occupiedSeats.isEmpty())
        assertEquals(0, d.hostedServiceCount)
        assertEquals(0, d.stubServiceCount)
        assertEquals(0, d.unsupportedServiceCount)
        assertEquals(0, d.commandCount)
    }

    @Test
    fun `runtime diagnostics ignores unknown slot names`() {
        val surfaces = mapOf(
            "panel" to DshSlotLedger.SurfaceReport("eva", listOf("conversation.chat.node")),
        )
        val d = DshPluginCenterSupport.runtimeDiagnostics(surfaces, emptyList(), emptyList())
        assertEquals(1, d.surfaceCount)
        assertTrue("未收编的官方槽不产生 seat 占位", d.occupiedSeats.isEmpty())
    }

    @Test
    fun `安装入口必须过版本兼容闸门而非只在详情页展示`() {
        val root = findSourceSet()
        val src = File(root, "java/com/rokidlab/phone/store/PluginCenterPage.kt").readText(Charsets.UTF_8)
        val start = src.indexOf("fun requestInstall(")
        assertTrue("找不到 requestInstall 闸门", start >= 0)
        val end = src.indexOf("\n    }", start)
        assertTrue("找不到 requestInstall 函数体结束", end > start)
        val helper = src.substring(start, end)
        assertTrue("闸门必须消费 compatInfo", helper.contains("DshPluginCenterSupport.compatInfo(plugin)"))
        assertTrue("闸门内部才允许 confirm = plugin to route", helper.contains("confirm = plugin to route"))
        val outside = src.removeRange(start, end)
        assertFalse("闸门之外不得直接 confirm= 旁路", outside.contains("confirm = plugin to route"))
        assertTrue("三个 onInstall 必须共用 requestInstall", src.contains("requestInstall(plugin, route)"))
    }

    // ══════════ ⑨ 支持判定（P0 L0 清单翻译，2026-12-16） ══════════

    private fun meta(pkg: String?, desc: String? = null) =
        DshPluginMetaCache.Meta(description = desc, packageJson = pkg)

    @Test
    fun `有清单时按清单字段判定 side bar 插件支持`() {
        val p = plugin(name = "dsh-better-sidebar")
        val s = DshPluginCenterSupport.supportOf(
            p,
            meta(
                """{"name":"dsh-better-sidebar","main":"lib/index.js",
                    "exports":{".":"./lib/index.js","./client":"./lib/client.js"},
                    "dsh":{"bundle":{"patch":"./cordis.patch.yml"},
                           "client":{"inject":["@deepseek-ai/dsh-client-ui-sidebar-right"],"platform":"web"}}}""",
            ),
        )
        assertTrue(s.supported)
        assertEquals(DshPluginCenterSupport.Basis.MANIFEST, s.basis)
        assertEquals(PluginClassifier.Target.SIDEBAR, s.route.target)
    }

    @Test
    fun `有清单但只是通用客户端插件 不支持`() {
        val s = DshPluginCenterSupport.supportOf(
            plugin(name = "dsh-cost-meter"),
            meta(
                """{"name":"dsh-cost-meter","description":"cost meter for sessions","keywords":["cost","usage"],
                    "main":"lib/bootstrap.js",
                    "exports":{".":"./lib/bootstrap.js","./client":"./lib/client.js"},
                    "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web"}}}""",
            ),
        )
        assertFalse(s.supported)
        assertEquals(DshPluginCenterSupport.Basis.MANIFEST, s.basis)
        assertTrue(s.route.reason.contains("未命中"))
    }

    @Test
    fun `清单优先于索引线索 索引像主题包但清单是通用插件`() {
        // 索引描述里带 wallpaper 词会诱导 fromIndex 判成 WALLPAPER；
        // 有清单时以清单为准——清单没声明壁纸信号就判不支持，不猜
        val p = plugin(name = "dsh-quick-switch", description = "switch dark theme and wallpaper quickly")
        // 先确认「如果没清单」确实会被索引线索判成可装（否则本用例证明不了清单优先）
        val byIndex = DshPluginCenterSupport.supportOf(p, meta(null, "switch dark theme and wallpaper quickly"))
        assertTrue(byIndex.supported)
        assertEquals(PluginClassifier.Target.WALLPAPER, byIndex.route.target)

        val s = DshPluginCenterSupport.supportOf(
            p,
            meta(
                """{"name":"dsh-quick-switch","description":"quick switch for harness views",
                    "main":"lib/index.js",
                    "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web"}},
                    "exports":{".":"./lib/index.js","./client":"./lib/client.js"}}""",
                "switch dark theme and wallpaper quickly",
            ),
        )
        // 清单没有 theme/wallpaper 信号 → 不支持（索引描述与 hint 都不作数）
        assertFalse(s.supported)
        assertEquals(DshPluginCenterSupport.Basis.MANIFEST, s.basis)
        assertEquals(PluginClassifier.Target.UNKNOWN, s.route.target)
    }

    @Test
    fun `清单仅宿主半且有 bundle patch 时走宿主通道并支持安装`() {
        val s = DshPluginCenterSupport.supportOf(
            plugin(name = "dsh-tool-image-gen"),
            meta(
                """{"name":"dsh-tool-image-gen","main":"lib/index.js",
                    "exports":{".":{"types":"./lib/types/index.d.ts","default":"./lib/index.js"}},
                    "dsh":{"bundle":{"patch":"./cordis.patch.yml"}}}""",
            ),
        )
        assertTrue("宿主通道属于可装通道之一", s.supported)
        assertEquals(DshPluginCenterSupport.Basis.MANIFEST, s.basis)
        assertEquals(PluginClassifier.Target.HOST, s.route.target)
        assertEquals(DshPluginCenterSupport.isInstallableTarget(PluginClassifier.Target.HOST), s.supported)
    }

    @Test
    fun `宿主通道加入可装目标 但未知与仅桌面仍不可装`() {
        assertTrue(DshPluginCenterSupport.isInstallableTarget(PluginClassifier.Target.HOST))
        assertFalse(DshPluginCenterSupport.isInstallableTarget(PluginClassifier.Target.UNKNOWN))
        assertFalse(DshPluginCenterSupport.isInstallableTarget(PluginClassifier.Target.DESKTOP_ONLY))
        assertFalse(DshPluginCenterSupport.isInstallableTarget(PluginClassifier.Target.GUARD_MAPPING))
    }

    @Test
    fun `没有清单时退回索引线索`() {
        val sidebar = DshPluginCenterSupport.supportOf(plugin(name = "dsh-sidebar"), null)
        assertTrue(sidebar.supported)
        assertEquals(DshPluginCenterSupport.Basis.INDEX, sidebar.basis)

        val unknown = DshPluginCenterSupport.supportOf(plugin(name = "dsh-plugin-foo"), null)
        assertFalse(unknown.supported)
        assertEquals(DshPluginCenterSupport.Basis.INDEX, unknown.basis)
    }

    @Test
    fun `非法清单 JSON 退回索引线索而不是当成无信号`() {
        val s = DshPluginCenterSupport.supportOf(plugin(name = "dsh-sidebar"), meta("{not json"))
        assertTrue(s.supported)
        assertEquals(DshPluginCenterSupport.Basis.INDEX, s.basis)
    }

    @Test
    fun `清单事实按实例缓存 同串复用 新串重解析`() {
        val pkg = """{"name":"x","keywords":["wallpaper"]}"""
        val a = DshPluginCenterSupport.factsOf("x", pkg)
        val b = DshPluginCenterSupport.factsOf("x", pkg)
        assertTrue(a != null)
        assertTrue("同一实例应命中缓存", a === b)
        val c = DshPluginCenterSupport.factsOf("x", String(pkg.toCharArray()))
        assertEquals(a, c)
    }

    @Test
    fun `七通道判据只有一份 且列表过滤走 supportOf`() {
        // 单测守三条不变式：七条通道集合只定义一次；页面里不再有「显示全部」开关；
        // 列表过滤与详情页都用 supportOf（不再各自列 target 白名单）。
        val root = findSourceSet()
        val supportSrc = File(root, "java/com/rokidlab/phone/ai/dsh/DshPluginCenterSupport.kt")
            .readText(Charsets.UTF_8)
        assertEquals(
            "INSTALLABLE_TARGETS 只应在 support 里定义一次",
            1,
            Regex("INSTALLABLE_TARGETS\\s*=").findAll(supportSrc).count(),
        )
        val page = File(root, "java/com/rokidlab/phone/store/PluginCenterPage.kt").readText(Charsets.UTF_8)
        assertFalse("「显示全部」开关必须已撤下", page.contains("showUninstallable"))
        // 2026-12-18 分类改版：列表过滤不再逐条调 supportOf，而是查**通道归属表**
        // （channelByName）——那张表本身就是用 supportOf 逐条算出来的（同一判定入口）。
        assertTrue("通道归属表必须由 supportOf 产出", page.contains("supportOf(p)"))
        assertTrue("列表过滤必须走通道归属表", page.contains("channelByName"))
        assertFalse(
            "不允许再在页面里手写七通道目标白名单",
            page.contains("PluginClassifier.Target.META") ||
                (Regex("route\\.target == PluginClassifier\\.Target\\.MCP").containsMatchIn(page)),
        )
    }

    @Test
    fun `一级分类维度是 Lab 通道而不是 dsh 官方十六类`() {
        // 2026-12-18 分类改版的守卫：官方 16 类（knowledge/office/…）回答的是
        // 「属于哪类业务」，对「能装到 Lab 哪儿」零信息量，已降级为卡片 meta 行副标签。
        // 一级分类必须走七通道。
        val root = findSourceSet()
        val page = File(root, "java/com/rokidlab/phone/store/PluginCenterPage.kt").readText(Charsets.UTF_8)
        assertTrue("一级分类状态必须是通道类型", page.contains("selectedChannel"))
        assertFalse("一级分类不得再按官方 category 过滤", page.contains("selectedCategory"))
        assertTrue("通道 chips 组件必须存在", page.contains("ChannelChipRow"))
        assertFalse("旧分类 chips 组件不得再被使用", page.contains("CategoryChipRow"))
        // 官方分类信息不丢：仍作为卡片 meta 行的副标签
        assertTrue("官方 16 类应降级为卡片副标签", page.contains("DshCategorySupport.labelRes"))
    }

    private fun findSourceSet(): File {
        val anchor = "java/com/rokidlab/phone/store/PluginCenterPage.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, anchor).isFile) return dir
            if (File(dir, "phone-app/src/main/$anchor").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $anchor from ${System.getProperty("user.dir") ?: "."}")
    }
}
