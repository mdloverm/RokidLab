package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宿主半插件安装器纯逻辑单测（P2 第 2 步 B，2026-12-17）：
 * 插件目录 id 规则（满足运行时 SAFE_ID）、包内校验（挂载声明/挂载行/宿主入口）。
 */
class DshHostTarballInstallerTest {

    private val safeId = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    private fun manifest(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        pairs.forEach { (k, v) -> o.put(k, v) }
        return o
    }

    // ══════════ 目录 id ══════════

    @Test
    fun `pluginId 稳定且满足运行时 SAFE_ID（含 scoped 包名）`() {
        val id = DshHostTarballInstaller.pluginId("dsh-tool-image-gen")
        assertEquals(id, DshHostTarballInstaller.pluginId("dsh-tool-image-gen"))
        assertTrue(id, safeId.matches(id))

        val scoped = DshHostTarballInstaller.pluginId("@scope/dsh-weird")
        assertTrue(scoped, safeId.matches(scoped))
        assertFalse("scoped 包名不能原样带 @ / 斜杠", scoped.contains('/') || scoped.contains('@'))

        // 不同包名不同 id
        assertTrue(DshHostTarballInstaller.pluginId("a") != DshHostTarballInstaller.pluginId("b"))
    }

    @Test
    fun `safeRel 拒绝穿越与绝对路径`() {
        assertEquals("lib/index.js", DshHostTarballInstaller.safeRel("./lib/index.js"))
        assertEquals("lib/index.js", DshHostTarballInstaller.safeRel("lib\\index.js"))
        assertNull(DshHostTarballInstaller.safeRel("../evil.js"))
        assertNull(DshHostTarballInstaller.safeRel("lib/../../evil.js"))
        assertNull(DshHostTarballInstaller.safeRel("/etc/passwd"))
        assertNull(DshHostTarballInstaller.safeRel("  "))
        assertNull(DshHostTarballInstaller.safeRel(null))
    }

    // ══════════ 包内校验 ══════════

    private val goodManifest = manifest(
        "name" to "dsh-tool-image-gen",
        "main" to "lib/index.js",
        "dsh" to JSONObject().put("bundle", JSONObject().put("patch", "./cordis.patch.yml")),
    )

    @Test
    fun `合法宿主半包校验通过`() {
        val problem = DshHostTarballInstaller.validateHostPackage(
            goodManifest,
            setOf("package.json", "cordis.patch.yml", "lib/index.js"),
            "- insert:\n    - id: image-gen\n      name: dsh-tool-image-gen",
        )
        assertNull(problem)
    }

    @Test
    fun `exports 条件导出的 default 也能定宿主入口`() {
        val m = manifest(
            "name" to "dsh-x",
            "exports" to JSONObject().put(
                ".",
                JSONObject().put("types", "./lib/index.d.ts").put("default", "./lib/index.js"),
            ),
            "dsh" to JSONObject().put("bundle", JSONObject().put("patch", "cordis.patch.yml")),
        )
        assertNull(
            DshHostTarballInstaller.validateHostPackage(
                m,
                setOf("package.json", "cordis.patch.yml", "lib/index.js"),
                "- insert:\n    - id: x\n      name: dsh-x",
            ),
        )
    }

    @Test
    fun `缺 dsh bundle patch 声明时拒绝`() {
        val m = manifest("name" to "plain-lib", "main" to "index.js")
        assertEquals(
            "no host entry in package",
            DshHostTarballInstaller.validateHostPackage(m, setOf("package.json", "index.js"), null),
        )
    }

    @Test
    fun `patch 文件不在包内时拒绝`() {
        assertEquals(
            "host patch file missing in package",
            DshHostTarballInstaller.validateHostPackage(
                goodManifest,
                setOf("package.json", "lib/index.js"),
                "- insert:\n    - id: x\n      name: dsh-tool-image-gen",
            ),
        )
    }

    @Test
    fun `空 patch 或纯注释 patch 被拒绝（装上也没有可运行挂载行）`() {
        val files = setOf("package.json", "cordis.patch.yml", "lib/index.js")
        assertEquals(
            "host patch has no mount rows",
            DshHostTarballInstaller.validateHostPackage(goodManifest, files, "# Empty on purpose\n[]\n"),
        )
        assertEquals(
            "host patch has no mount rows",
            DshHostTarballInstaller.validateHostPackage(goodManifest, files, "# only comments\n"),
        )
        assertEquals(
            "host patch has no mount rows",
            DshHostTarballInstaller.validateHostPackage(goodManifest, files, null),
        )
    }

    @Test
    fun `宿主入口文件未随包落盘时拒绝`() {
        assertEquals(
            "entry missing in package: lib/index.js",
            DshHostTarballInstaller.validateHostPackage(
                goodManifest,
                setOf("package.json", "cordis.patch.yml"),
                "- insert:\n    - id: x\n      name: dsh-tool-image-gen",
            ),
        )
    }

    @Test
    fun `patch 路径含穿越时拒绝而不是去读外部文件`() {
        val m = manifest(
            "name" to "dsh-x",
            "main" to "index.js",
            "dsh" to JSONObject().put("bundle", JSONObject().put("patch", "../cordis.patch.yml")),
        )
        assertEquals(
            "no host entry in package",
            DshHostTarballInstaller.validateHostPackage(
                m,
                setOf("package.json", "index.js", "cordis.patch.yml"),
                "- insert:\n    - id: x",
            ),
        )
    }
}
