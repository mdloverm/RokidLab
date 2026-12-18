package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * git 源清单经 jsDelivr 镜像获取（2026-12-18）：URL 拼接必须确定、无歧义。
 * 全量 9718 条 git 源实测都是 github.com + commit + 无子路径，但 path 非空的源
 * 也仍要拼对（不能多出 `//`——jsDelivr 会 301，客户端拿到的是重定向空体）。
 */
class DshPluginMetaCacheJsdelivrTest {

    private fun git(url: String, commit: String, path: String? = null) =
        DshPluginIndex.Source.Git(url = url, commit = commit, path = path)

    @Test
    fun `普通 github 源拼接正确`() {
        val url = DshPluginMetaCache.jsdelivrUrl(
            git("https://github.com/uckkk/dsh-ad-roi", "d6598f00f6b108f3fa1ac74752cf72d05eb0a37f"),
        )
        assertEquals(
            "https://cdn.jsdelivr.net/gh/uckkk/dsh-ad-roi@d6598f00f6b108f3fa1ac74752cf72d05eb0a37f/package.json",
            url,
        )
    }

    @Test
    fun `带子目录的源不会拼出双斜杠`() {
        val url = DshPluginMetaCache.jsdelivrUrl(
            git("https://github.com/owner/repo/", "abc123", "packages/dsh-plugin"),
        )
        assertEquals(
            "https://cdn.jsdelivr.net/gh/owner/repo@abc123/packages/dsh-plugin/package.json",
            url,
        )
    }

    @Test
    fun `子路径首尾斜杠被规整`() {
        val url = DshPluginMetaCache.jsdelivrUrl(
            git("https://github.com/owner/repo", "abc123", "/sub/"),
        )
        assertEquals(
            "https://cdn.jsdelivr.net/gh/owner/repo@abc123/sub/package.json",
            url,
        )
    }

    @Test
    fun `非 github 源或缺 commit 返回 null`() {
        assertNull(DshPluginMetaCache.jsdelivrUrl(git("https://gitlab.com/owner/repo", "abc123")))
        assertNull(DshPluginMetaCache.jsdelivrUrl(git("https://github.com/owner/repo", "")))
        assertNull(DshPluginMetaCache.jsdelivrUrl(git("https://github.com/onlyowner", "abc123")))
    }
}
