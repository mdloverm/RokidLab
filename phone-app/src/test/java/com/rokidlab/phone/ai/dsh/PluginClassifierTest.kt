package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件路由判定单测。
 *
 * 重点验证两件事：
 * 1. 索引元数据只能给出 MEDIUM/LOW 线索（因为官方索引根本没有类型字段）——
 *    这是「测试真的能红」的判据：若哪天有人把 fromIndex 改成 HIGH，这些断言会失败。
 * 2. 桌面宿主服务命中时是硬否定，即使同时含 mcp 关键词也不放行。
 */
class PluginClassifierTest {

    private fun plugin(
        name: String,
        description: String = "",
        dir: String? = null,
        source: DshPluginIndex.Source = DshPluginIndex.Source.Npm(null),
    ) = DshPluginIndex.Plugin(
        name = name,
        title = null,
        description = description.let { DshPluginIndex.LocalizedText(it, mapOf("en" to it)) },
        icon = null,
        author = null,
        homepage = null,
        repository = DshPluginIndex.RepositoryRef("https://github.com/o/r", directory = dir),
        category = null,
        labels = emptyList(),
        sortValues = emptyMap(),
        versions = listOf(DshPluginIndex.Version("1.0.0", 1L, source, null)),
    )

    // ═══════════════════ 第一级：只靠索引 ═══════════════════

    @Test
    fun `索引里的 MCP 线索只能是 MEDIUM 且需要确认`() {
        val r = PluginClassifier.fromIndex(plugin("dsh-mcp-server", "mcp tools"))
        assertEquals(PluginClassifier.Target.MCP, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
        assertTrue(r.needsConfirmation)
    }

    @Test
    fun `索引里的 skill 线索是 LOW 且需要确认`() {
        val r = PluginClassifier.fromIndex(plugin("my-skills", dir = "skills/weather"))
        assertEquals(PluginClassifier.Target.SKILL, r.target)
        assertEquals(PluginClassifier.Confidence.LOW, r.confidence)
        assertTrue(r.needsConfirmation)
    }

    @Test
    fun `索引无类型字段时归 UNKNOWN 且不显示安装按钮`() {
        val r = PluginClassifier.fromIndex(plugin("dsh-plugin-foo", "Adds the foo tool"))
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
        assertEquals(PluginClassifier.Confidence.LOW, r.confidence)
        assertFalse(r.needsConfirmation) // UNKNOWN 本来就不装，无需确认流程
    }

    @Test
    fun `桌宠造型插件走 pet_skin 通道（素材可提取）`() {
        val r = PluginClassifier.fromIndex(plugin("cute-pet", "桌面桌宠 widget"))
        assertEquals(PluginClassifier.Target.PET_SKIN, r.target)
        assertTrue(r.needsConfirmation) // MEDIUM 线索要用户确认
    }

    @Test
    fun `非桌宠的桌面插件仍然拦下`() {
        val r = PluginClassifier.fromIndex(plugin("fancy-widget", "desktop panel widget"))
        assertEquals(PluginClassifier.Target.DESKTOP_ONLY, r.target)
        assertFalse(r.needsConfirmation)
    }

    @Test
    fun `裸 pet 子串不误伤（compete 里也含 pet）`() {
        val r = PluginClassifier.fromIndex(plugin("compete-utils", "competition helper"))
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }

    @Test
    fun `索引里的侧栏线索是 MEDIUM 且需要确认`() {
        val r = PluginClassifier.fromIndex(plugin("dsh-sidebar", "source control sidebar"))
        assertEquals(PluginClassifier.Target.SIDEBAR, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
        assertTrue(r.needsConfirmation)
    }

    @Test
    fun `仅描述提到 sidebar 不给安装路由（索引实测 1342 个误报，真伪由安装时指纹校验裁判）`() {
        // 真实噪声样例形态：dsh-drawai/dsh-kline 这类，描述说"结果显示在侧边栏"，
        // 本体不是侧栏面板插件——按描述判定会误报 ~90% 的按钮。
        val r = PluginClassifier.fromIndex(plugin("dsh-kline", "shows kline charts in the sidebar panel"))
        assertEquals(PluginClassifier.Target.DESKTOP_ONLY, r.target)
        assertFalse(r.needsConfirmation)
    }

    // ═══════════════════ 第二级：包 manifest ═══════════════════

    @Test
    fun `包内声明 MCP 服务升为 HIGH 且免二次确认`() {
        val r = PluginClassifier.fromManifest(
            plugin("dsh-mcp-server"),
            """{"dsh":{"bundle":{"patch":"./cordis.patch.yml"}}}""",
            "- id: mcp\n  name: '@modelcontextprotocol/server-fs'",
        )
        assertEquals(PluginClassifier.Target.MCP, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
        assertFalse(r.needsConfirmation)
    }

    @Test
    fun `包内含 SKILL 文件归 SKILL 且 HIGH`() {
        val r = PluginClassifier.fromManifest(
            plugin("weather"),
            """{"files":["SKILL.md"]}""",
            null,
        )
        assertEquals(PluginClassifier.Target.SKILL, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
    }

    @Test
    fun `桌面宿主服务是硬否定 即使同时含 mcp 关键词`() {
        val r = PluginClassifier.fromManifest(
            plugin("dsh-mcp-ui", "mcp server with panel"),
            """{"dsh":{"bundle":{"patch":"./p.yml"}}}""",
            "- id: ui\n  name: dsh-web-app\n  inject: [ctx.slots]",
        )
        assertEquals(PluginClassifier.Target.DESKTOP_ONLY, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
        assertFalse(r.needsConfirmation)
    }

    @Test
    fun `guard 事件命中走人工映射而不是自动执行`() {
        val r = PluginClassifier.fromManifest(
            plugin("strict-guard"),
            null,
            "- id: g\n  name: '@example/guard'\n  event: tools/pre-execute",
        )
        assertEquals(PluginClassifier.Target.GUARD_MAPPING, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
        assertFalse(r.needsConfirmation)
    }

    @Test
    fun `有 dsh bundle 且仅宿主半时走宿主通道而不是猜其他通道`() {
        // 2026-12-17 第 2 步 B：bundle patch + 无 client 入口 = 宿主半可交内置翻译器运行，
        // 不再是 UNKNOWN；但 patch 文本无可识别声明时不猜成 MCP/SKILL 等已有通道。
        val r = PluginClassifier.fromManifest(
            plugin("mystery"),
            """{"dsh":{"bundle":{"patch":"./p.yml"}}}""",
            "- id: x\n  name: '@example/mystery'",
        )
        assertEquals(PluginClassifier.Target.HOST, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    // ═══════════════════ 来源提示（只展示，不是安装命令） ═══════════════════

    @Test
    fun `npm 与 git 来源都给出可展示坐标`() {
        val npm = PluginClassifier.fromIndex(plugin("foo"))
        assertTrue(npm.sourceHint!!.contains("npm:foo"))

        val gitSource = DshPluginIndex.Source.Git(
            "https://gitlab.example.com/team/plugins",
            "3f9c2e1d8a4b6c0e7f1a2b3c4d5e6f708192a3b4",
            "packages/bar",
        )
        val git = PluginClassifier.fromIndex(plugin("bar", source = gitSource))
        assertTrue(git.sourceHint!!.startsWith("git:https://gitlab.example.com/team/plugins#3f9c2e1d"))
        assertTrue(git.sourceHint!!.contains("path=packages/bar"))
    }

    @Test
    fun `缺少 manifest 时退回索引判定而不是报错`() {
        val r = PluginClassifier.fromManifest(plugin("dsh-mcp-server"), null, null)
        assertEquals(PluginClassifier.Target.MCP, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `client_js 侧栏插槽指纹升 HIGH（指纹先于 ctx_slots 硬否定）`() {
        // 真实样本形态（dsh-plugin-example 0.1.5）：client.js 经 sidebarRightTabs +
        // sidebar.right.pane.tab 注册右侧栏标签页——同文件也出现 ctx.slots，
        // 若先判桌面宿主服务，所有侧栏插件都会被错杀成仅桌面。
        val clientJs = """
            window.__ModuleLoader__.load({ id: 'x', factory(require) {
              ctx.inject(['sidebarRightTabs', 'sidebarRight'], (tabCtx) => {
                tabCtx.effect(() => tabCtx.sidebarRightTabs.register({ id: NS, kind: KIND, title: () => t('tabTitle') }));
                tabCtx.effect(() => tabCtx.slots.inject('sidebar.right.pane.tab', () =>
                  tabCtx.slots.register({ name: 'sidebar.right.pane.tab', key: NS }, Panel)));
              });
            }});
        """.trimIndent()
        val r = PluginClassifier.fromManifest(plugin("skill-center"), null, null, clientText = clientJs)
        assertEquals(PluginClassifier.Target.SIDEBAR, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
        assertFalse(r.needsConfirmation)
    }

    @Test
    fun `client_js 无插槽指纹时 ctx_slots 仍是桌面硬否定`() {
        val r = PluginClassifier.fromManifest(
            plugin("fancy-ui"),
            """{"dsh":{"bundle":{"patch":"./p.yml"}}}""",
            "inject: [ctx.slots]",
            clientText = "const React = require('react'); module.exports = Panel;",
        )
        assertEquals(PluginClassifier.Target.DESKTOP_ONLY, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
    }

    // ═══════════════════ 方案 A：npm 描述补全 hint（2026-11-23） ═══════════════════

    @Test
    fun `npm 描述的 MCP 服务端信号可把 UNKNOWN 拉成 MCP`() {
        val r = PluginClassifier.fromIndex(
            plugin("dsh-plugin-remote-access"),
            "Remote-access plugin: exposes an MCP server on LAN",
        )
        assertEquals(PluginClassifier.Target.MCP, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `npm 描述的技能包信号可把 UNKNOWN 拉成 SKILL`() {
        val r = PluginClassifier.fromIndex(
            plugin("dsh-data-insight"),
            "data-insight skill plugin for dsh",
        )
        assertEquals(PluginClassifier.Target.SKILL, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `裸 mcp 词不算服务端信号`() {
        val r = PluginClassifier.fromIndex(
            plugin("dsh-plugin-configreader"),
            "a client that reads MCP-compatible configs",
        )
        // 描述只有裸 "mcp"（客户端语境），不算服务端 → 仍是 UNKNOWN
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }

    @Test
    fun `补全描述不参与桌面词扫描以免误杀`() {
        // 描述里出现「面板」是正常叙述（结果显示在侧边栏面板）——
        // hint 只进正信号，不进 DESKTOP_WORDS 扫描，否则整批插件被错杀
        val r = PluginClassifier.fromIndex(
            plugin("dsh-usage-reporter"),
            "结果显示在侧边栏面板，支持深色主题与桌面小组件",
        )
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }

    @Test
    fun `索引描述全空时 hint 也能命中桌宠判定`() {
        val r = PluginClassifier.fromIndex(
            plugin("dsh-companion-a"),
            "a cute desktop pet living in your dsh desktop",
        )
        assertEquals(PluginClassifier.Target.PET_SKIN, r.target)
    }

    // ═══════════════════ 壁纸资产通道（2026-11-23 P0）═══════════════════

    @Test
    fun `包名含 wallpaper token 命中 WALLPAPER 且先于桌面词`() {
        // theme/wallpaper 都在 DESKTOP_WORDS 里——壁纸判定必须先于桌面词，
        // 否则 dsh-wallpaper-bg 这类真壁纸包全被错杀成"仅桌面"
        val r = PluginClassifier.fromIndex(plugin("dsh-wallpaper-bg"), "beautiful wallpapers for dsh")
        assertEquals(PluginClassifier.Target.WALLPAPER, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `wallpapers 复数 token 也命中`() {
        val r = PluginClassifier.fromIndex(plugin("dsh-anime-wallpapers"))
        assertEquals(PluginClassifier.Target.WALLPAPER, r.target)
    }

    @Test
    fun `名含 mcp 的 wallpaper 包不判壁纸`() {
        // wallpaper-mcp 不是壁纸包：token 含 mcp 时壁纸判定拒绝（宁可落到桌面判定
        // 也不给错误的提取按钮；MCP 名判定在桌面词之后是既有顺序，此处不越权改）
        val r = PluginClassifier.fromIndex(plugin("dsh-wallpaper-mcp"))
        assertTrue(r.target != PluginClassifier.Target.WALLPAPER)
    }

    @Test
    fun `theme 包的 hint 提壁纸可救回 WALLPAPER`() {
        // dsh-arknights-theme：包名只有 theme token（在桌面词里），npm 描述明说壁纸
        // → LOW 置信壁纸线索，真伪由提取器解包后定性
        val r = PluginClassifier.fromIndex(
            plugin("dsh-arknights-theme"),
            "arknights theme with wallpapers and backgrounds",
        )
        assertEquals(PluginClassifier.Target.WALLPAPER, r.target)
        assertEquals(PluginClassifier.Confidence.LOW, r.confidence)
    }

    @Test
    fun `hint 无壁纸信号时 theme 包判 THEME（配色通道）`() {
        // 2026-11-24 配色通道：theme/skin 包名 token → THEME（配色提取），
        // 不再落到桌面判定——价值在包内 CSS 变量的色板数据
        val r = PluginClassifier.fromIndex(plugin("dsh-dark-theme"), "a dark theme for dsh")
        assertEquals(PluginClassifier.Target.THEME, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `manifest 提壁纸且无 MCP 声明时判 WALLPAPER`() {
        val r = PluginClassifier.fromManifest(
            plugin("dsh-wallpaper-bg"),
            """{"name":"dsh-wallpaper-bg","keywords":["wallpaper","theme"]}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.WALLPAPER, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `manifest 壁纸线索先于桌面宿主硬否定`() {
        // 真壁纸主题包本身经 ctx.slots 挂进 dsh 桌面——壁纸线索必须先判，
        // 否则整条壁纸通道被 ctx.slots 硬否定堵死
        val r = PluginClassifier.fromManifest(
            plugin("dsh-arknights-theme"),
            """{"name":"dsh-arknights-theme","description":"arknights wallpapers"}""",
            patchText = "ctx.slots.register('desktop.wallpaper')",
        )
        assertEquals(PluginClassifier.Target.WALLPAPER, r.target)
    }

    @Test
    fun `manifest 同时声明 MCP 时 MCP 优先于壁纸字样`() {
        val r = PluginClassifier.fromManifest(
            plugin("dsh-wallpaper-mcp"),
            """{"name":"dsh-wallpaper-mcp","description":"fetch wallpapers","dependencies":{"@modelcontextprotocol/sdk":"1.0"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.MCP, r.target)
    }

    // ═══════════════════ L0 清单翻译（2026-12-16）：结构化字段，不扫原文 ═══════════════════

    @Test
    fun `清单 dsh_client_inject 依赖侧栏模块升 HIGH 判 SIDEBAR`() {
        // 真实样本形状（dsh-better-sidebar 0.35.1）：keywords 为空，只有 dsh.client.inject
        // 声明依赖 @deepseek-ai/dsh-client-ui-sidebar-right——结构性依赖，不是命名习惯
        val r = PluginClassifier.fromManifest(
            plugin("dsh-better-sidebar"),
            """{
              "name": "dsh-better-sidebar",
              "main": "lib/index.js",
              "exports": {".": "./lib/index.js", "./client": "./lib/client.js"},
              "dsh": {
                "bundle": {"patch": "./cordis.patch.yml"},
                "client": {"inject": ["@deepseek-ai/dsh-client-ui-sidebar-right"], "platform": "web"}
              }
            }""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.SIDEBAR, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
    }

    @Test
    fun `清单 keywords 含 sidebar 是 MEDIUM 侧栏线索`() {
        val r = PluginClassifier.fromManifest(
            plugin("dsh-posterflow-ai"),
            """{"name":"dsh-posterflow-ai","keywords":["dsh-plugin","sidebar"],
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web"}},
                "exports":{".":"./lib/index.js","./client":"./lib/client.js"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.SIDEBAR, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
    }

    @Test
    fun `描述提到 dark theme 不再误判成主题包`() {
        // 旧版 fromManifest 把 packageJson 原文当 haystack 扫 THEME_WORDS（含裸 "theme"）——
        // 「支持深色主题」这种描述会被判成主题包，正是分类「像编的」的来源
        val r = PluginClassifier.fromManifest(
            plugin("dsh-plugin-foo"),
            """{"name":"dsh-plugin-foo","description":"Adds a floating widget that supports dark theme and light theme",
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web"}},
                "exports":{".":"./lib/index.js","./client":"./lib/client.js"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }

    @Test
    fun `keywords 含 skills 的技能管理器不算技能包`() {
        // 真实形状（@michengai/dsh-skills-manager）：keywords 有 skill/skills，
        // 但它是「技能管理器」不是「技能包」——技能包只认清单里随包的 SKILL.md
        val r = PluginClassifier.fromManifest(
            plugin("@michengai/dsh-skills-manager"),
            """{"name":"@michengai/dsh-skills-manager","keywords":["dsh-plugin","skill","skills","agent-skills"],
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"inject":["@deepseek-ai/dsh-client-ui-slots"],"platform":"web"}},
                "exports":{".":"./lib/index.js","./client":"./lib/client.js"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }

    @Test
    fun `清单 files 声明 SKILL_md 才是技能包`() {
        val r = PluginClassifier.fromManifest(
            plugin("weather"),
            """{"name":"weather","files":["SKILL.md"],"exports":{".":"./index.js"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.SKILL, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
    }

    @Test
    fun `MCP 只认 bin 或依赖或包名 keywords 含 mcp 不算`() {
        // MCP 市场类插件（keywords: mcp/mcp-server）不是 MCP server
        val market = PluginClassifier.fromManifest(
            plugin("dsh-tool-market"),
            """{"name":"dsh-tool-market","keywords":["dsh-plugin","mcp","mcp-server","marketplace"],
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web"}},
                "exports":{".":"./lib/index.js","./client":"./lib/client.js"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.UNKNOWN, market.target)

        val bin = PluginClassifier.fromManifest(
            plugin("dsh-mcp-connector"),
            """{"name":"dsh-mcp-connector","bin":{"dsh-mcp-cli-bridge":"lib/cli.js"}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.MCP, bin.target)
    }

    @Test
    fun `仅宿主半（无 client 入口）走宿主通道而不是猜通道`() {
        // 2026-12-17 第 2 步 B：清单声明 dsh.bundle.patch + 无 client 入口 → HOST（内置翻译器运行）
        val r = PluginClassifier.fromManifest(
            plugin("dsh-whale-widget"),
            """{"name":"dsh-whale-widget","description":"余额小鲸鱼挂件","main":"lib/index.js",
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"}}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.HOST, r.target)
        assertEquals(PluginClassifier.Confidence.MEDIUM, r.confidence)
        assertTrue(r.reason.contains("仅宿主半"))
    }

    @Test
    fun `同时带 client 入口的通用插件不走宿主通道`() {
        // 客户端半跑不了的通用插件装上也是半残 → 仍是 UNKNOWN（不给安装钮）
        val r = PluginClassifier.fromManifest(
            plugin("dsh-cost-meter"),
            """{"name":"dsh-cost-meter","main":"lib/index.js",
                "exports":{".":"./lib/index.js","./client":"./lib/client.js"},
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web"}}}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }

    @Test
    fun `宿主半遇桌面宿主服务仍是硬否定 即使有 bundle patch`() {
        val r = PluginClassifier.fromManifest(
            plugin("dsh-whale-widget"),
            """{"name":"dsh-whale-widget","main":"lib/index.js",
                "dsh":{"bundle":{"patch":"./cordis.patch.yml"}}}""",
            patchText = "- insert:\n    - id: ui\n      name: dsh-web-app\n      inject: [ctx.slots]",
        )
        assertEquals(PluginClassifier.Target.DESKTOP_ONLY, r.target)
        assertEquals(PluginClassifier.Confidence.HIGH, r.confidence)
    }

    @Test
    fun `普通 npm 包无 dsh 声明时不被当成宿主插件`() {
        // 只有 main、无 dsh.bundle.patch 的普通包不能装进翻译器（patch 缺失 → 无挂载行）
        val r = PluginClassifier.fromManifest(
            plugin("plain-lib"),
            """{"name":"plain-lib","main":"index.js"}""",
            patchText = null,
        )
        assertEquals(PluginClassifier.Target.UNKNOWN, r.target)
    }
}
