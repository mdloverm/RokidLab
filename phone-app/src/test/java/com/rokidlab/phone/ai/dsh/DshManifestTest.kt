package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L0 清单翻译单测（2026-12-16）：`package.json` 结构化事实的归一化。
 * 样例取自 npm registry 真实 dsh 插件（dsh-pet / dsh-better-sidebar / dsh-arknights-theme）的字段形状。
 */
class DshManifestTest {

    @Test
    fun `真实 dsh-pet 清单读成结构化事实`() {
        val json = """
            {
              "name": "dsh-pet",
              "version": "0.4.14",
              "description": "a desktop pet for DeepSeek Harness",
              "type": "module",
              "main": "lib/index.js",
              "bin": {"dsh-pet-standalone": "lib/standalone.js"},
              "keywords": ["dsh", "desktop-pet", "pet"],
              "exports": {
                ".": {"types": "./lib/types/index.d.ts", "default": "./lib/index.js"},
                "./client": {"types": "./lib/types/client.d.ts", "default": "./lib/client.js"},
                "./package.json": "./package.json"
              },
              "dsh": {
                "bundle": {"patch": "./cordis.patch.yml"},
                "client": {"inject": ["@deepseek-ai/dsh-client-connection"], "platform": "web"},
                "compatibility": {"dshReleases": {"0.2.2-rc.1": "compatible", "0.2.2-rc.5": "compatible"}}
              },
              "peerDependencies": {
                "react": "^18.0.0",
                "@deepseek-ai/cordis": "*",
                "@deepseek-ai/dsh-llm": "*",
                "@deepseek-ai/dsh-client-connection": "*"
              }
            }
        """.trimIndent()
        val f = DshManifest.parse(json)!!
        assertEquals("dsh-pet", f.name)
        assertEquals("a desktop pet for DeepSeek Harness", f.description)
        assertTrue(f.keywords.contains("desktop-pet"))
        assertEquals("lib/index.js", f.main)
        assertEquals("./lib/client.js", f.exports["./client"])
        assertEquals("./lib/index.js", f.exports["."])
        assertTrue(f.bundlePatch)
        assertTrue(f.clientDeclared)
        assertTrue(f.hasClientEntry)
        assertTrue(f.hasHostEntry)
        assertEquals(listOf("web"), f.clientPlatforms)
        assertEquals(listOf("@deepseek-ai/dsh-client-connection"), f.clientInject)
        assertTrue(f.isWebClient)
        assertEquals(listOf("dsh-pet-standalone"), f.binNames)
        // JSONObject.keys() 不保证顺序（单测用的 org.json 实现也是），按集合比
        assertEquals(setOf("0.2.2-rc.1", "0.2.2-rc.5"), f.dshReleases.toSet())
        // 宿主模块：只算 @deepseek-ai/* / dsh-*，react 与自身不算
        assertEquals(3, f.hostModules.size)
        assertFalse(f.skillFileDeclared)
        assertFalse(f.usesMcpSdk)
    }

    @Test
    fun `exports 字符串写法与缺 client 入口的宿主半插件`() {
        val web = DshManifest.parse(
            """{"name":"dsh-plugin-wallpaper-engine","main":"lib/index.js","exports":{".":"./lib/index.js","./client":"./lib/client.js"}}""",
        )!!
        assertTrue(web.hasClientEntry)
        assertEquals("./lib/client.js", web.exports["./client"])

        val hostOnly = DshManifest.parse("""{"name":"dsh-whale-widget","main":"lib/index.js"}""")!!
        assertFalse(hostOnly.hasClientEntry)
        assertTrue(hostOnly.hasHostEntry)
    }

    @Test
    fun `exports 整体是字符串时等价于点路径`() {
        val f = DshManifest.parse("""{"name":"x","exports":"./index.js"}""")!!
        assertEquals("./index.js", f.exports["."])
        assertTrue(f.hasHostEntry)
        assertFalse(f.hasClientEntry)
    }

    @Test
    fun `dsh_client_platform 支持数组写法 未写 platform 时按 web 处理`() {
        val arr = DshManifest.parse("""{"name":"x","dsh":{"client":{"platform":["Web","Node"],"inject":"@deepseek-ai/dsh-client-connection"}}}""")!!
        assertEquals(listOf("web", "node"), arr.clientPlatforms)
        assertEquals(listOf("@deepseek-ai/dsh-client-connection"), arr.clientInject) // 单字符串也收
        assertTrue(arr.clientDeclared)
        assertTrue(arr.isWebClient)

        val noPlatform = DshManifest.parse("""{"name":"y","dsh":{"client":{}}}""")!!
        assertTrue(noPlatform.clientDeclared)
        assertEquals(emptyList<String>(), noPlatform.clientPlatforms)
        assertTrue(noPlatform.isWebClient)
    }

    @Test
    fun `bin 为字符串时按 npm 语义取包名`() {
        val f = DshManifest.parse("""{"name":"@scope/dsh-cli","bin":"./cli.js"}""")!!
        assertEquals(listOf("dsh-cli"), f.binNames)
    }

    @Test
    fun `SKILL_md 与 MCP SDK 的硬证据`() {
        val skill = DshManifest.parse("""{"name":"weather","files":["SKILL.md","README.md"]}""")!!
        assertTrue(skill.skillFileDeclared)

        val mcp = DshManifest.parse("""{"name":"dsh-fetch","dependencies":{"@modelcontextprotocol/sdk":"^1.0.0"}}""")!!
        assertTrue(mcp.usesMcpSdk)
    }

    @Test
    fun `能力声明复用 DshCapabilities 解析`() {
        val f = DshManifest.parse("""{"name":"x","dsh":{"capabilities":["fs:read","network:egress"]}}""")!!
        assertEquals(listOf("fs:read", "network:egress"), f.capabilities)
    }

    @Test
    fun `非法或空清单返回 null 按无清单处理`() {
        assertNull(DshManifest.parse(null))
        assertNull(DshManifest.parse(""))
        assertNull(DshManifest.parse("not-json"))
        assertNull(DshManifest.parse("[1,2,3]"))
    }
}
