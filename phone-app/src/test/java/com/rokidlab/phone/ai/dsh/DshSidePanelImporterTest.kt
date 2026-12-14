package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 侧栏插件信息卡提取器测试（纯函数部分；网络/落盘依赖 Android，不进单测）。
 *
 * fixture 取自真实包 dsh-plugin-example@0.1.5（2026-11-20 npmmirror 下载取证）——
 * 用真样本而不是自造字符串，防「测的是我自己的想象」。
 */
class DshSidePanelImporterTest {

    private fun entry(path: String, content: String) = TarReader.Entry(path, content.toByteArray())

    /** 真实 client.js 的骨架（保留注册结构，截掉样式细节） */
    private val realClientJs = """
        window.__ModuleLoader__.load({
          id: 'dsh-plugin-example',
          factory(require) {
            const React = require('react');
            return {
              inject: ['slots', 'locale'],
              apply(ctx) {
                ctx.inject(['sidebarRightTabs', 'sidebarRight'], (tabCtx) => {
                  tabCtx.effect(() => tabCtx.sidebarRightTabs.register({
                    id: NS,
                    kind: KIND,
                    title: () => t('tabTitle'),
                  }), 'example: tab type');
                  tabCtx.effect(() => tabCtx.slots.inject('sidebar.right.pane.tab', () =>
                    tabCtx.slots.register({ name: 'sidebar.right.pane.tab', key: NS, locale: NS }, Panel)
                  ), 'example: tab body');
                });
              },
            };
          },
        });
    """.trimIndent()

    private val realPkgJson = """
        {
          "name": "dsh-plugin-example",
          "version": "0.1.5",
          "description": "A 70-line DeepSeek Harness plugin: one sidebar tab, one button, one test.",
          "type": "module",
          "exports": { ".": "./index.js", "./client": "./client.js" },
          "homepage": "https://github.com/WJDdidi-1/dsh-plugin-example#readme"
        }
    """.trimIndent()

    private val realReadme = """
        # dsh-plugin-example

        ![badge](https://img.shields.io/badge/example-green)

        A 70-line DeepSeek Harness plugin: one sidebar tab, one button, one test.
        It exists to be read, copied, and installed in one command.

        ## What it shows

        The tab `apply()` → `sidebarRightTabs.register`.
    """.trimIndent()

    // ═══════════════ 指纹检测 ═══════════════

    @Test
    fun `真实 client_js 检出两个插槽指纹`() {
        val slots = DshSidePanelImporter.detectSlots(realClientJs)
        // sidebarRightTabs + sidebar.right.pane.tab（大小写不敏感）
        assertTrue(slots.contains("sidebarrighttabs"))
        assertTrue(slots.contains("sidebar.right.pane.tab"))
        assertEquals(2, slots.size)
    }

    @Test
    fun `无插槽的普通 client_js 检出空列表`() {
        val js = "const React = require('react'); module.exports = { apply(ctx) { ctx.tools.register({}) } };"
        assertEquals(emptyList<String>(), DshSidePanelImporter.detectSlots(js))
    }

    // ═══════════════ client.js 定位 ═══════════════

    @Test
    fun `client_js 在包根与 lib 下都算 隐藏目录与 node_modules 排除`() {
        val entries = listOf(
            entry("package/client.js", realClientJs),
            entry("package/lib/client.js", "// variant"),
            entry("package/node_modules/dep/client.js", "// dependency, excluded"),
            entry("package/.git/client.js", "// not a real path, excluded"),
            entry("package/index.js", "// not client.js"),
        )
        val found = DshSidePanelImporter.findClientEntries(entries)
        assertEquals(listOf("package/client.js", "package/lib/client.js"), found.map { it.path })
    }

    // ═══════════════ README 首段 ═══════════════

    @Test
    fun `README 首段跳过标题徽章取正文`() {
        val intro = DshSidePanelImporter.readmeIntro(realReadme)!!
        assertTrue(intro.startsWith("A 70-line DeepSeek Harness plugin"))
        assertTrue(!intro.contains("badge"))
        assertTrue(!intro.contains("What it shows"))
    }

    @Test
    fun `README 只有标题与空行时返回 null`() {
        assertNull(DshSidePanelImporter.readmeIntro("# Title\n\n## Section\n"))
        assertNull(DshSidePanelImporter.readmeIntro(""))
    }

    @Test
    fun `超长段落截断加省略号`() {
        val long = "x".repeat(1000)
        val intro = DshSidePanelImporter.readmeIntro("# T\n\n$long")!!
        assertTrue(intro.endsWith("…"))
        assertTrue(intro.length <= 400)
    }

    // ═══════════════ extract 全链路（纯函数） ═══════════════

    @Test
    fun `完整包提取出信息卡原料`() {
        val entries = listOf(
            entry("package/package.json", realPkgJson),
            entry("package/client.js", realClientJs),
            entry("package/README.md", realReadme),
        )
        val r = DshSidePanelImporter.extract(entries, "fallback-name")
        assertTrue(r is DshSidePanelImporter.ExtractResult.Ok)
        val e = (r as DshSidePanelImporter.ExtractResult.Ok).extract
        assertEquals("dsh-plugin-example", e.packageName)
        assertEquals("0.1.5", e.version)
        assertEquals(2, e.slots.size)
        assertEquals("https://github.com/WJDdidi-1/dsh-plugin-example#readme", e.homepage)
        assertTrue(e.description!!.startsWith("A 70-line DeepSeek Harness plugin"))
        // README 首段比 description 多一句，保留展示（去重只删完全相同的内容）
        assertTrue(e.readmeIntro!!.contains("It exists to be read"))
    }

    @Test
    fun `多 client_js 时槽位声明与落盘来源同源`() {
        val entries = listOf(
            entry("package/package.json", """{"name":"demo","version":"1.0.0"}"""),
            entry("package/client.js", "// top level client without sidebar slot"),
            entry("package/lib/client.js", realClientJs),
        )
        val r = DshSidePanelImporter.extract(entries, "fallback")
        assertTrue(r is DshSidePanelImporter.ExtractResult.Ok)
        val e = (r as DshSidePanelImporter.ExtractResult.Ok).extract
        assertEquals("package/lib/client.js", e.slotClientPath)
        assertTrue("槽位必须来自实际落盘那份 client", e.slots.contains("sidebar.right.pane.tab"))
    }

    @Test
    fun `client_js 无插槽指纹时硬拒绝（不降级成随便装个说明卡）`() {
        val entries = listOf(
            entry("package/package.json", realPkgJson),
            entry("package/client.js", "// registers a conversation header button only"),
        )
        val r = DshSidePanelImporter.extract(entries, "fallback")
        assertTrue(r is DshSidePanelImporter.ExtractResult.Fail)
    }

    @Test
    fun `没有 client_js 的包直接拒绝`() {
        val entries = listOf(entry("package/package.json", realPkgJson))
        val r = DshSidePanelImporter.extract(entries, "fallback")
        assertTrue(r is DshSidePanelImporter.ExtractResult.Fail)
        assertTrue((r as DshSidePanelImporter.ExtractResult.Fail).reason.contains("client.js"))
    }

    @Test
    fun `坏 package_json 拒绝而不是崩`() {
        val entries = listOf(
            entry("package/package.json", "{not json"),
            entry("package/client.js", realClientJs),
        )
        val r = DshSidePanelImporter.extract(entries, "fallback")
        assertTrue(r is DshSidePanelImporter.ExtractResult.Fail)
    }
}
