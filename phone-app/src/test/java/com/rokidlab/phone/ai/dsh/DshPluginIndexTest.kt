package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * dsh 插件索引解析 + 路由判定单测。
 *
 * 样本来自官方文档 `docs/user/guide/plugin-market.md` 的「minimal index」原文，
 * 加畸形输入验证「整份索引拒绝」语义。全程纯 JVM，不联网、不执行插件代码。
 */
class DshPluginIndexTest {

    private val officialSample = """
    {
      "format": 1,
      "title": { "en": "Team plugins", "zh": "团队插件" },
      "plugins": [
        {
          "name": "dsh-plugin-foo",
          "title": "Foo",
          "description": "Adds the foo tool",
          "icon": "icons/foo.svg",
          "author": "Jane Doe",
          "homepage": "https://github.com/jane/dsh-plugin-foo#readme",
          "repository": { "url": "https://github.com/jane/dsh-plugin-foo" },
          "versions": [
            { "version": "1.1.0", "publishTimestamp": 1790476800, "source": { "type": "npm" }, "engines": { "dsh": ">=0.2.0-rc.2" } },
            { "version": "1.0.0", "publishTimestamp": 1788000000, "source": { "type": "npm" } }
          ]
        },
        {
          "name": "@team/dsh-bar",
          "versions": [
            {
              "version": "0.3.0",
              "publishTimestamp": 1789000000,
              "source": {
                "type": "git",
                "url": "https://gitlab.example.com/team/dsh-plugins",
                "commit": "3f9c2e1d8a4b6c0e7f1a2b3c4d5e6f708192a3b4",
                "path": "packages/bar"
              }
            }
          ]
        }
      ]
    }
    """.trimIndent()

    // ═══════════════════ 官方样本 ═══════════════════

    @Test
    fun `官方 minimal index 解析成功且保留发布顺序`() {
        val r = DshPluginIndex.parse(officialSample)
        assertTrue("解析失败: $r", r is DshPluginIndex.Result.Ok)
        val index = (r as DshPluginIndex.Result.Ok).index
        assertEquals(1, index.format)
        assertEquals("团队插件", index.title.display())
        assertEquals(2, index.plugins.size)
        assertEquals("dsh-plugin-foo", index.plugins[0].name)
        assertEquals("@team/dsh-bar", index.plugins[1].name)
    }

    @Test
    fun `空字符串 title 等价于没有 title（渲染回退包名）`() {
        // 审计索引 13832 条 title 全是 ""——此前包成非空 LocalizedText，
        // `title?.display() ?: name` 兜底不触发，MCP 分类的插件名渲染成空白
        val sample = """
        {
          "format": 1,
          "title": { "en": "Audit" },
          "plugins": [
            {
              "name": "dsh-mcp-foo",
              "title": "",
              "description": "",
              "versions": [
                { "version": "1.0.0", "publishTimestamp": 1790476800, "source": { "type": "npm" } }
              ]
            }
          ]
        }
        """.trimIndent()
        val index = (DshPluginIndex.parse(sample) as DshPluginIndex.Result.Ok).index
        assertNull(index.plugins[0].title)
        assertNull(index.plugins[0].description)
    }

    @Test
    fun `LocalizedText 字符串与对象两种形态都解析`() {
        val index = (DshPluginIndex.parse(officialSample) as DshPluginIndex.Result.Ok).index
        // foo 的 title 是纯字符串
        assertEquals("Foo", index.plugins[0].title?.display())
        // 索引 title 是 {en, zh} 对象，display 默认取 zh
        assertEquals("团队插件", index.title.display("zh"))
        assertEquals("Team plugins", index.title.display("en"))
    }

    @Test
    fun `git source 的 40 位 commit 与 path 都保留`() {
        val index = (DshPluginIndex.parse(officialSample) as DshPluginIndex.Result.Ok).index
        val src = index.plugins[1].versions[0].source as DshPluginIndex.Source.Git
        assertEquals("3f9c2e1d8a4b6c0e7f1a2b3c4d5e6f708192a3b4", src.commit)
        assertEquals("packages/bar", src.path)
    }

    @Test
    fun `推荐版本优先非预发布的最高版本`() {
        val index = (DshPluginIndex.parse(officialSample) as DshPluginIndex.Result.Ok).index
        assertEquals("1.1.0", DshPluginIndex.recommended(index.plugins[0])?.version)
    }

    @Test
    fun `全为预发布时取最高预发布`() {
        val json = """
        {"format":1,"title":"t","plugins":[{"name":"p","versions":[
          {"version":"0.2.0-rc.1","publishTimestamp":1,"source":{"type":"npm"}},
          {"version":"0.2.0-rc.3","publishTimestamp":2,"source":{"type":"npm"}}
        ]}]}
        """
        val index = (DshPluginIndex.parse(json) as DshPluginIndex.Result.Ok).index
        assertEquals("0.2.0-rc.3", DshPluginIndex.recommended(index.plugins[0])?.version)
    }

    // ═══════════════════ 文档自相矛盾的两版 repository ═══════════════════

    @Test
    fun `repository 参考表写法 directory 能解析`() {
        val json = """
        {"format":1,"title":"t","plugins":[{"name":"p",
          "repository":{"url":"https://github.com/o/r","directory":"packages/x"},
          "versions":[{"version":"1.0.0","publishTimestamp":1,"source":{"type":"npm"}}]}]}
        """
        val r = DshPluginIndex.parse(json)
        assertTrue(r is DshPluginIndex.Result.Ok)
        val repo = (r as DshPluginIndex.Result.Ok).index.plugins[0].repository
        assertNotNull(repo)
        assertEquals("packages/x", repo!!.directory)
        assertNull(repo.legacyPath)
    }

    @Test
    fun `repository 官方示例写法 commit path 也能解析`() {
        val json = """
        {"format":1,"title":"t","plugins":[{"name":"p",
          "repository":{"url":"https://github.com/o/r","commit":"abc","path":"packages/y"},
          "versions":[{"version":"1.0.0","publishTimestamp":1,"source":{"type":"npm"}}]}]}
        """
        val r = DshPluginIndex.parse(json)
        assertTrue(r is DshPluginIndex.Result.Ok)
        val repo = (r as DshPluginIndex.Result.Ok).index.plugins[0].repository
        assertNotNull(repo)
        assertEquals("packages/y", repo!!.legacyPath)
    }

    // ═══════════════════ 整份拒绝 + JSON path ═══════════════════

    @Test
    fun `format 不是 1 整份拒绝并带 path`() {
        val r = DshPluginIndex.parse("""{"format":2,"title":"t","plugins":[]}""")
        assertTrue(r is DshPluginIndex.Result.Invalid)
        assertEquals("$.format", (r as DshPluginIndex.Result.Invalid).jsonPath)
    }

    @Test
    fun `LocalizedText 对象缺 en 整份拒绝`() {
        val r = DshPluginIndex.parse("""{"format":1,"title":{"zh":"只有中文"},"plugins":[]}""")
        assertTrue(r is DshPluginIndex.Result.Invalid)
        assertEquals("$.title", (r as DshPluginIndex.Result.Invalid).jsonPath)
    }

    @Test
    fun `git commit 非 40 位整份拒绝并给出精确 path`() {
        val json = """
        {"format":1,"title":"t","plugins":[{"name":"p","versions":[
          {"version":"1.0.0","publishTimestamp":1,"source":{"type":"git","url":"https://x.com/r","commit":"short"}}
        ]}]}
        """
        val r = DshPluginIndex.parse(json)
        assertTrue(r is DshPluginIndex.Result.Invalid)
        assertEquals("\$.plugins[0].versions[0].source.commit", (r as DshPluginIndex.Result.Invalid).jsonPath)
    }

    @Test
    fun `publishTimestamp 缺失不会被 optLong 的默认值 0 蒙混过去`() {
        val json = """
        {"format":1,"title":"t","plugins":[{"name":"p","versions":[
          {"version":"1.0.0","source":{"type":"npm"}}
        ]}]}
        """
        val r = DshPluginIndex.parse(json)
        assertTrue(r is DshPluginIndex.Result.Invalid)
        assertTrue((r as DshPluginIndex.Result.Invalid).jsonPath.contains("publishTimestamp"))
    }

    @Test
    fun `重复插件名整份拒绝`() {
        val v = """{"version":"1.0.0","publishTimestamp":1,"source":{"type":"npm"}}"""
        val json = """{"format":1,"title":"t","plugins":[
            {"name":"dup","versions":[$v]},{"name":"dup","versions":[$v]}]}"""
        val r = DshPluginIndex.parse(json)
        assertTrue(r is DshPluginIndex.Result.Invalid)
        assertTrue((r as DshPluginIndex.Result.Invalid).reason.contains("duplicate"))
    }

    @Test
    fun `坏 JSON 与空输入返回 Invalid 而非抛异常`() {
        assertTrue(DshPluginIndex.parse("") is DshPluginIndex.Result.Invalid)
        assertTrue(DshPluginIndex.parse("not json") is DshPluginIndex.Result.Invalid)
    }

    @Test
    fun `未知字段被忽略而不影响解析`() {
        val json = """
        {"format":1,"title":"t","futureField":123,"plugins":[
          {"name":"p","weird":true,"versions":[
            {"version":"1.0.0","publishTimestamp":1,"source":{"type":"npm","newKey":"x"}}
          ]}]}
        """
        assertTrue(DshPluginIndex.parse(json) is DshPluginIndex.Result.Ok)
    }

    // ═══════════════════ 并发：错误原因不串台（审计判据 §7） ═══════════════════

    @Test
    fun `并发解析的错误原因不串到别的调用`() {
        val badJson = """{"format":9,"title":"x","plugins":[]}"""
        val threads = (0 until 8).map { i ->
            Thread {
                repeat(60) {
                    val r = DshPluginIndex.parse(if (i % 2 == 0) badJson else officialSample)
                    if (i % 2 == 0) {
                        assertTrue(r is DshPluginIndex.Result.Invalid)
                        assertEquals("\$.format", (r as DshPluginIndex.Result.Invalid).jsonPath)
                    } else {
                        assertTrue("good sample mis-parsed: $r", r is DshPluginIndex.Result.Ok)
                    }
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
    }
}
