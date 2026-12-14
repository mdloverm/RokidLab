package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-D：packument 声明的 dist.tarball 必须过主机白名单，不能当 SSRF 跳板。 */
class DshPackageSourceTarballGuardTest {

    private val registry = "registry.npmmirror.com"

    @Test
    fun `已知 registry 的 https tarball 放行`() {
        assertTrue(DshPackageSource.isAllowedTarballUrl(
            "https://registry.npmmirror.com/dsh-pet/-/dsh-pet-0.4.13.tgz", registry))
        assertTrue(DshPackageSource.isAllowedTarballUrl(
            "https://registry.npmjs.org/dsh-pet/-/dsh-pet-0.4.13.tgz", registry))
        assertTrue("声明源自身也要放行", DshPackageSource.isAllowedTarballUrl(
            "https://internal.registry.example/pkg/-/pkg-1.tgz", "internal.registry.example"))
    }

    @Test
    fun `内网 明文 用户info 非标端口 一律拒绝`() {
        assertFalse(DshPackageSource.isAllowedTarballUrl("http://registry.npmjs.org/a.tgz", registry))
        assertFalse(DshPackageSource.isAllowedTarballUrl("http://169.254.169.254/latest/meta-data", registry))
        assertFalse(DshPackageSource.isAllowedTarballUrl("https://127.0.0.1:8443/a.tgz", registry))
        assertFalse(DshPackageSource.isAllowedTarballUrl("https://user:pass@registry.npmjs.org/a.tgz", registry))
        assertFalse(DshPackageSource.isAllowedTarballUrl("https://registry.npmjs.org:8443/a.tgz", registry))
        assertFalse(DshPackageSource.isAllowedTarballUrl("not a url", registry))
    }
}
