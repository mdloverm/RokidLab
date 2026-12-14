package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * MCP tarball 一键装的纯逻辑回归钉（2026-11-22）：
 * 入口解析（bin > main > index.js）、顶层前缀剥离、路径过滤与穿越拒绝、
 * 稳定 id（与旧「预填空命令」流程同源，重装覆盖同一条）。
 */
class McpTarballInstallerTest {

    // ── entryRelPath：bin > main > index.js ───────────────────

    @Test
    fun `bin 字符串优先`() {
        val m = JSONObject().put("bin", "cli.js").put("main", "server.js")
        assertEquals("cli.js", McpTarballInstaller.entryRelPath(m))
    }

    @Test
    fun `bin 对象取首值`() {
        val bin = JSONObject().put("mcp-server", "dist/start.js")
        val m = JSONObject().put("bin", bin).put("main", "server.js")
        assertEquals("dist/start.js", McpTarballInstaller.entryRelPath(m))
    }

    @Test
    fun `无 bin 时用 main`() {
        val m = JSONObject().put("main", "lib/server.js")
        assertEquals("lib/server.js", McpTarballInstaller.entryRelPath(m))
    }

    @Test
    fun `两者皆缺兜底 index-js`() {
        assertEquals("index.js", McpTarballInstaller.entryRelPath(JSONObject()))
    }

    @Test
    fun `入口路径穿越与绝对路径拒绝`() {
        assertNull(McpTarballInstaller.entryRelPath(JSONObject().put("main", "../evil.js")))
        assertNull(McpTarballInstaller.entryRelPath(JSONObject().put("main", "/abs/path.js")))
    }

    @Test
    fun `bin 空串与缺省一致兜底 index-js`() {
        assertEquals("index.js", McpTarballInstaller.entryRelPath(JSONObject().put("bin", "")))
        assertEquals("index.js", McpTarballInstaller.entryRelPath(JSONObject().put("bin", JSONObject())))
    }

    @Test
    fun `入口去点斜前缀`() {
        assertEquals("dist/index.js", McpTarballInstaller.entryRelPath(JSONObject().put("main", "./dist/index.js")))
    }

    // ── stripRoot / commonRoot：npm 与 git tar 两种布局 ─────────

    @Test
    fun `npm 布局剥 package 前缀`() {
        val paths = listOf("package/package.json", "package/dist/index.js")
        val root = McpTarballInstaller.commonRoot(paths)
        assertEquals("package", root)
        assertEquals("package.json", McpTarballInstaller.stripRoot(paths[0], root))
        assertEquals("dist/index.js", McpTarballInstaller.stripRoot(paths[1], root))
    }

    @Test
    fun `git tarball 布局剥 repo-sha 前缀`() {
        val paths = listOf("dsh-abc123/package.json", "dsh-abc123/src/main.js")
        val root = McpTarballInstaller.commonRoot(paths)
        assertEquals("dsh-abc123", root)
        assertEquals("package.json", McpTarballInstaller.stripRoot(paths[0], root))
    }

    @Test
    fun `前缀不一致时判 null 且原样返回`() {
        val paths = listOf("a/one.js", "b/two.js")
        assertNull(McpTarballInstaller.commonRoot(paths))
        assertEquals("a/one.js", McpTarballInstaller.stripRoot("a/one.js", null))
    }

    @Test
    fun `剥前缀后为空的条目判 null`() {
        assertNull(McpTarballInstaller.stripRoot("package", "package"))
    }

    // ── isPackageEntry：隐藏路径段剔除，node_modules 保留 ───────

    @Test
    fun `隐藏段剔除 node_modules 保留`() {
        assertTrue(McpTarballInstaller.isPackageEntry("package/dist/index.js"))
        assertTrue(McpTarballInstaller.isPackageEntry("package/node_modules/dep/lib.js"))
        assertFalse(McpTarballInstaller.isPackageEntry("package/.git/config"))
        assertFalse(McpTarballInstaller.isPackageEntry("package/.npmrc"))
    }

    // ── serverId：与包名（非版本）绑定，重装覆盖同一条 ──────────

    @Test
    fun `id 只随包名稳定`() {
        assertEquals(McpTarballInstaller.serverId("some-mcp"), McpTarballInstaller.serverId("some-mcp"))
        assertTrue(McpTarballInstaller.serverId("some-mcp").startsWith("mcp-dsh-"))
    }

    // ── swapDirectories：重装失败不得让旧包消失 ───────────────

    @Test
    fun `换入成功后旧目录被替换且 backup 不残留`() {
        val root = File(System.getProperty("java.io.tmpdir"), "mcp-swap-ok-${System.nanoTime()}")
        root.mkdirs()
        try {
            val target = File(root, "installed").apply { mkdirs() }
            File(target, "old.txt").writeText("old")
            val stage = File(root, "stage").apply { mkdirs() }
            File(stage, "new.txt").writeText("new")
            val backup = File(root, "backup")

            assertTrue(McpTarballInstaller.swapDirectories(stage, target, backup))
            assertTrue(File(target, "new.txt").isFile)
            assertFalse(File(target, "old.txt").exists())
            assertFalse(stage.exists())
            assertFalse(backup.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `换入失败时保留 staging 不破坏目标目录`() {
        val root = File(System.getProperty("java.io.tmpdir"), "mcp-swap-fail-${System.nanoTime()}")
        root.mkdirs()
        try {
            val stage = File(root, "stage").apply { mkdirs() }
            File(stage, "new.txt").writeText("new")
            // 目标父目录不存在 ⇒ rename 必失败，且旧目标（此处为缺失）不能被凭空造出来
            val target = File(root, "missing-parent/installed")
            val backup = File(root, "backup")

            assertFalse(McpTarballInstaller.swapDirectories(stage, target, backup))
            assertTrue(stage.isDirectory)
            assertFalse(target.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
