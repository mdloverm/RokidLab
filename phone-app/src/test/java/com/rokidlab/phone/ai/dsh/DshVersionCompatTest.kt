package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A0 版本适配层判据（2026-11-24）：对齐官方
 * `packages/boot/app-boot/src/plugin-compatibility.ts` 与 dsh-doc `dsh-version.md`。
 * 全部零 Android 依赖。重点锁住 prerelease 的反直觉边界与「判不出来≠兼容」的反向不变式。
 */
class DshVersionCompatTest {

    private val c = DshVersionCompat

    // ── 官方 dsh-version.md 明写的判据 ──

    @Test
    fun `caret with stable bound rejects prerelease of same version`() {
        // 官方原话：running 0.2.2-alpha.2, `^0.2.2` rejects it
        assertFalse(c.satisfies("^0.2.2", "0.2.2-alpha.2"))
        assertFalse(c.satisfies("^0.2.2", "0.2.2-rc.1"))
        assertTrue(c.satisfies("^0.2.2", "0.2.2"))
    }

    @Test
    fun `caret with prerelease bound accepts later prereleases and stable`() {
        // 官方原话：^0.2.2-alpha.2 接受 0.2.2-rc.1 / 0.2.2 / 0.2.9，拒绝 0.3.0
        assertTrue(c.satisfies("^0.2.2-alpha.2", "0.2.2-alpha.2"))
        assertTrue(c.satisfies("^0.2.2-alpha.2", "0.2.2-rc.1"))
        assertTrue(c.satisfies("^0.2.2-alpha.2", "0.2.2"))
        assertTrue(c.satisfies("^0.2.2-alpha.2", "0.2.9"))
        assertFalse(c.satisfies("^0.2.2-alpha.2", "0.3.0"))
        // 下界之前也不行
        assertFalse(c.satisfies("^0.2.2-alpha.2", "0.2.2-alpha.1"))
    }

    @Test
    fun `no engines declaration accepts any runtime`() {
        assertTrue(c.satisfies(null, "0.2.3-alpha.2"))
        assertTrue(c.satisfies(null, "9.9.9"))
    }

    @Test
    fun `empty or workspace range rejects every runtime`() {
        for (r in listOf("", "   ", "workspace:", "workspace:^", "workspace:*")) {
            assertFalse("range=$r", c.satisfies(r, "0.2.3-alpha.2"))
            val v = c.check(r, "0.2.3-alpha.2")
            assertTrue("range=$r should be Incompatible", v is DshVersionCompat.Verdict.Incompatible)
        }
    }

    // ── 官方 plugin-compatibility.ts 的 includePrerelease 语义 ──

    @Test
    fun `prerelease participates in matching via includePrerelease`() {
        // semver.satisfies(runtime, range, {includePrerelease:true})
        assertTrue(c.satisfies(">=0.2.0-rc.2", "0.3.0-beta.1"))
        assertTrue(c.satisfies(">=0.2.0-rc.2", "0.2.0-rc.2"))
        assertFalse(c.satisfies(">=0.2.0-rc.2", "0.2.0-rc.1"))
    }

    @Test
    fun `prerelease ordering numeric identifier less than alphabetic`() {
        // semver spec 11：数字段 < 字母段
        assertTrue(c.satisfies(">=0.2.2-alpha.1", "0.2.2-beta.1"))
        assertFalse(c.satisfies(">=0.2.2-beta.1", "0.2.2-alpha.99"))
        // 数值比较而非字典：rc.10 > rc.2（朴素字典序会误判）
        assertTrue(c.satisfies(">=0.2.2-rc.2", "0.2.2-rc.10"))
    }

    // ── 支持的 range 子集 ──

    @Test
    fun `tilde caret comparators bare and and-or`() {
        assertTrue(c.satisfies("~0.2.2", "0.2.9"))
        assertFalse(c.satisfies("~0.2.2", "0.3.0"))
        assertTrue(c.satisfies("1.2.3", "1.2.3"))
        assertFalse(c.satisfies("1.2.3", "1.2.4"))
        assertTrue(c.satisfies(">=0.2.0 <0.3.0", "0.2.9"))
        assertFalse(c.satisfies(">=0.2.0 <0.3.0", "0.3.0"))
        assertTrue(c.satisfies("^0.1.0 || ^0.2.0", "0.2.5"))
        assertFalse(c.satisfies("^0.1.0 || ^0.2.0", "0.3.0"))
    }

    @Test
    fun `caret upper bound by leftmost non-zero`() {
        assertTrue(c.satisfies("^1.2.3", "1.9.9"))
        assertFalse(c.satisfies("^1.2.3", "2.0.0"))
        // ^0.0.3 的最左非零位是 patch → 上界 <0.0.4，0.0.9 / 0.1.0 都不满足
        assertFalse(c.satisfies("^0.0.3", "0.0.9"))
        assertFalse(c.satisfies("^0.0.3", "0.1.0"))
    }

    @Test
    fun `build metadata ignored per semver spec`() {
        assertTrue(c.satisfies(">=0.2.2", "0.2.3+build.5"))
        assertTrue(c.satisfies("^0.2.2-alpha.2", "0.2.2+meta"))
    }

    // ── 反向不变式：判不出来不能当兼容 ──

    @Test
    fun `wildcards are valid per official spec`() {
        // 官方 spec: runtime=0.1.7-alpha.1 被 `*` / `0.1.x` / `>=0.1.0 <0.2.0` 接受
        assertTrue(c.satisfies("*", "0.1.7-alpha.1"))
        assertTrue(c.satisfies("0.1.x", "0.1.7-alpha.1"))
        assertTrue(c.satisfies("0.1.*", "0.1.9"))
        assertFalse(c.satisfies("0.1.x", "0.2.0"))
        assertTrue(c.satisfies("1.x", "1.9.0"))
        assertFalse(c.satisfies("1.x", "2.0.0"))
    }

    @Test
    fun `unsupported range syntax is Unverified not Compatible`() {
        // partial 版本（0.2）/ 连字符区间 / 带运算符通配 / 非 semver 词 都不在子集内
        for (r in listOf("0.2", ">=0.2.0 - <0.3.0", ">=1.x", "latest", "file:../dsh", "npm:dsh@*")) {
            val v = c.check(r, "0.2.3-alpha.2")
            assertTrue("range=$r should be Unverified, got $v", v is DshVersionCompat.Verdict.Unverified)
            assertFalse("range=$r must not be treated as compatible", c.satisfies(r, "0.2.3-alpha.2"))
        }
    }

    @Test
    fun `invalid runtime never matches`() {
        assertFalse(c.satisfies("^0.2.2", "not-a-version"))
        assertFalse(c.satisfies(null, "not-a-version"))
        // null 走的是「无声明任意版本」语义，但非法 runtime 仍应判不兼容
        val v = c.check("^0.2.2", "not-a-version")
        assertTrue(v is DshVersionCompat.Verdict.Incompatible)
    }

    @Test
    fun `baseline evidence is static contract not runtime probe`() {
        // Lab 无真实 DSH runtime——基线必须诚实标注为静态契约级（报告 §7.1 证据纪律）
        assertEquals(DshVersionCompat.Evidence.STATIC_CONTRACT, c.LAB_BASELINE.evidence)
        assertTrue(c.LAB_BASELINE.version.startsWith("0.2."))
    }
}
