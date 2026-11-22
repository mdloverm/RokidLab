package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.SkillMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.ZipInputStream

/**
 * 技能 tarball 直装的纯装配回归钉（2026-11-22）：
 * packSkillZip 的过滤/前缀剥离/git path 子树限定/限额/穿越拒绝——
 * 真正的落盘校验（frontmatter/zipslip/炸弹防护）由 SkillRegistry.installFromZip 承担，
 * 这里只验证「装配产物是 installFromZip 能消化的技能包」。
 */
class DshSkillTarballInstallerTest {

    private fun entry(path: String, text: String) = TarReader.Entry(path, text.toByteArray(Charsets.UTF_8))

    private fun skillMd(name: String, description: String = "测试技能", body: String = "步骤正文。") =
        "---\nname: $name\ndescription: $description\n---\n$body"

    /** 读 zip 字节 → 相对路径集合 + SKILL.md 文本（供断言与 frontmatter 复核） */
    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                out[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        return out
    }

    // ── 正常装配 ───────────────────────────────────────────────

    @Test
    fun `npm 布局剥前缀后进 zip`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("package/skills/foo/SKILL.md", skillMd("foo")),
                entry("package/skills/foo/steps.md", "参考手册"),
                entry("package/skills/foo/run.py", "print(1)"), // 脚本附件：白名单内，保留
                entry("package/img.png", "binary-ish"), // 非技能附件，丢弃
            ),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Ok)
        val files = unzip((pack as DshSkillTarballInstaller.PackResult.Ok).zipBytes)
        // 脚本附件保留（最终经受管 run_shell 执行）；非白名单扩展丢弃
        assertEquals(setOf("skills/foo/SKILL.md", "skills/foo/steps.md", "skills/foo/run.py"), files.keys)
        // frontmatter 复核：装配产物必须能被 SkillMarkdown.parse 消化
        val doc = SkillMarkdown.parse(files["skills/foo/SKILL.md"]!!)
        assertNotNull(doc)
        assertEquals("foo", doc!!.name)
    }

    @Test
    fun `包根平铺 SKILL-md 也能装`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(entry("package/SKILL.md", skillMd("flat")), entry("package/helper.py", "print(1)")),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Ok)
        assertEquals(setOf("SKILL.md", "helper.py"), unzip((pack as DshSkillTarballInstaller.PackResult.Ok).zipBytes).keys)
    }

    // ── git path 子树限定 ──────────────────────────────────────

    @Test
    fun `gitPath 子树内有技能时只装子树`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("repo-abc123/skills/a/SKILL.md", skillMd("a")),
                entry("repo-abc123/skills/b/SKILL.md", skillMd("b")),
            ),
            gitPath = "skills/a",
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Ok)
        val files = unzip((pack as DshSkillTarballInstaller.PackResult.Ok).zipBytes)
        assertEquals(setOf("skills/a/SKILL.md"), files.keys)
    }

    @Test
    fun `gitPath 子树内无技能时回退全包`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("repo-abc123/docs/SKILL.md", skillMd("docs-skill")),
                entry("repo-abc123/src/main.js", "1"),
            ),
            gitPath = "src",
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Ok)
        // js 在附件白名单内（技能可携带脚本），回退全包时一并保留
        assertEquals(
            setOf("docs/SKILL.md", "src/main.js"),
            unzip((pack as DshSkillTarballInstaller.PackResult.Ok).zipBytes).keys,
        )
    }

    // ── 失败语义 ───────────────────────────────────────────────

    @Test
    fun `空条目列表失败`() {
        val pack = DshSkillTarballInstaller.packSkillZip(emptyList(), gitPath = null)
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Fail)
        assertEquals("empty package", (pack as DshSkillTarballInstaller.PackResult.Fail).reason)
    }

    @Test
    fun `无 SKILL-md 如实失败`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(entry("package/README.md", "不是技能"), entry("package/lib.py", "x")),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Fail)
        assertEquals("no SKILL.md in package", (pack as DshSkillTarballInstaller.PackResult.Fail).reason)
    }

    @Test
    fun `全过滤后无文件失败`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(entry("package/client.js", "x"), entry("package/img.png", "x")),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Fail)
        assertEquals("no SKILL.md in package", (pack as DshSkillTarballInstaller.PackResult.Fail).reason)
    }

    // ── 路径不可信 ─────────────────────────────────────────────

    @Test
    fun `穿越路径条目丢弃`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("package/SKILL.md", skillMd("good")),
                entry("package/../evil/SKILL.md", skillMd("evil")),
            ),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Ok)
        assertEquals(setOf("SKILL.md"), unzip((pack as DshSkillTarballInstaller.PackResult.Ok).zipBytes).keys)
    }

    @Test
    fun `绝对路径条目全部丢弃则如实失败`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("/abs/SKILL.md", skillMd("abs")),
                entry("/abs/helper.py", "x"),
            ),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Fail)
        assertEquals("no SKILL.md in package", (pack as DshSkillTarballInstaller.PackResult.Fail).reason)
    }

    // ── 体积限额 ───────────────────────────────────────────────

    @Test
    fun `总量超 1MB 失败`() {
        // 4 × 300KB：每个条目都在 320KB 单文件上限内，但总量超 1MB
        val big = "a".repeat(300 * 1024)
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("package/SKILL.md", skillMd("big")),
                entry("package/a.md", big),
                entry("package/b.md", big),
                entry("package/c.md", big),
                entry("package/d.md", big),
            ),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Fail)
        assertEquals("skill pack oversize", (pack as DshSkillTarballInstaller.PackResult.Fail).reason)
    }

    @Test
    fun `单文件超 320KB 条目跳过`() {
        val pack = DshSkillTarballInstaller.packSkillZip(
            listOf(
                entry("package/SKILL.md", skillMd("ok")),
                entry("package/huge.md", "a".repeat(321 * 1024)),
            ),
            gitPath = null,
        )
        assertTrue(pack is DshSkillTarballInstaller.PackResult.Ok)
        assertEquals(setOf("SKILL.md"), unzip((pack as DshSkillTarballInstaller.PackResult.Ok).zipBytes).keys)
    }
}
