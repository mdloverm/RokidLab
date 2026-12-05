package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 官方 aiui-dev 链接改写（SkillFetcher.rewriteUpstreamLinks）。
 *
 * 背景：上游 2026-11 把 references/ 拆成子目录树且文档互引，本地是平铺改名布局；
 * 改写错一条，模型按 SKILL.md 链接找参考手册就落空。用例全部来自同步真实文件时
 * 出现过的形态（不是想象的）。
 */
class SkillFetcherLinkRewriteTest {

    @Test
    fun `SKILL_md 里 references 前缀链接映射到本地扁平名`() {
        val body = "Read [framework.md](./references/framework.md) and [APIs index](./references/apis/index.md), then [media](./references/apis/media.md#recording-source-and-microphone-mode)."
        val out = SkillFetcher.rewriteUpstreamLinks("SKILL.md", body)
        assertTrue(out.contains("](./framework.md)"))
        assertTrue(out.contains("](./apis.md)"))
        // 锚点 fragment 必须保留
        assertTrue(out.contains("](./apis-media.md#recording-source-and-microphone-mode)"))
        // 不允许残留未改写的上游路径链接
        assertTrue(!out.contains("](./references/"))
    }

    @Test
    fun `design 子目录改名文件映射正确`() {
        val body = "- Monochrome: [green](./references/design/monochrome-green.md) Color: [full](./references/design/full-color.md)"
        val out = SkillFetcher.rewriteUpstreamLinks("SKILL.md", body)
        assertTrue(out.contains("](./design-system-green.md)"))
        assertTrue(out.contains("](./design-full-color.md)"))
    }

    @Test
    fun `apis 分册内部兄弟链接按源目录解析`() {
        // navigator.md 在 references/apis/ 下，它的 ./media.md 指的是 references/apis/media.md
        val body = "See [media](./media.md), [geo](./geo/maps.md) and up [framework](../framework.md)."
        val out = SkillFetcher.rewriteUpstreamLinks("references/apis/navigator.md", body)
        assertTrue(out.contains("](./apis-media.md)"))
        assertTrue(out.contains("](./apis-geo-maps.md)"))
        assertTrue(out.contains("](./framework.md)"))
    }

    @Test
    fun `geo 分册内部链接与向上引用`() {
        // geo/index.md 的真实引用形态：同目录 ./maps.md、向上 ../../checklist.md
        val body = "Nav: [maps](./maps.md), positioning: [geo](./geolocation.md), [checklist](../../checklist.md)."
        val out = SkillFetcher.rewriteUpstreamLinks("references/apis/geo/index.md", body)
        assertTrue(out.contains("](./apis-geo-maps.md)"))
        assertTrue(out.contains("](./apis-geo-geolocation.md)"))
        assertTrue(out.contains("](./checklist.md)"))
    }

    @Test
    fun `components 分册互引映射为 components 前缀`() {
        val body = "Use [text](./text.md) inside [view](./view.md)."
        val out = SkillFetcher.rewriteUpstreamLinks("references/components/view.md", body)
        assertTrue(out.contains("](./components-text.md)"))
        assertTrue(out.contains("](./components-view.md)"))
    }

    @Test
    fun `官方 assets 样例链接降级为纯文本说明`() {
        val body = "Start from [minimal Page](./assets/minimal-page.ink) or [worker](./assets/minimal-agent-worker.js)."
        val out = SkillFetcher.rewriteUpstreamLinks("SKILL.md", body)
        assertTrue(out.contains("[minimal Page]（官方样例 assets/minimal-page.ink，本地未同步）"))
        assertTrue(out.contains("[worker]（官方样例 assets/minimal-agent-worker.js，本地未同步）"))
        assertTrue(!out.contains("](./assets/"))
    }

    @Test
    fun `外链与锚点原样保留`() {
        val body = "[web](https://example.com/x.md) [anchor](#section) [mail](mailto:a@b.c) [unknown](./references/not-listed.md)"
        val out = SkillFetcher.rewriteUpstreamLinks("SKILL.md", body)
        assertEquals(body, out)
    }

    @Test
    fun `路径归一化折叠点段`() {
        assertEquals("references/apis/geo/maps.md", SkillFetcher.normalizeUpstreamPath("references/apis/../apis/geo/./maps.md"))
        // ".." 只弹一级：references/apis/geo/.. → references/apis
        assertEquals("references/apis/checklist.md", SkillFetcher.normalizeUpstreamPath("references/apis/geo/../checklist.md"))
        assertEquals("", SkillFetcher.normalizeUpstreamPath("../.."))
    }

    @Test
    fun `映射表双向完备且本地名无冲突`() {
        // ① 本地名不重复（落盘会互相覆盖）
        val locals = SkillFetcher.officialAiuiDevLocalNames()
        assertEquals(locals.size, locals.toSet().size)
        // ② 官方 SKILL.md 正文引用的每个 references/ 路径都在映射表的上游侧
        //    （新增官方文档而忘扩映射表 = 在线同步后链接全部落空）
        val upstream = SkillFetcher.officialAiuiDevUpstreamPaths()
        val referenced = setOf(
            "references/framework.md", "references/events.md", "references/components.md",
            "references/animation.md", "references/wxss.md", "references/checklist.md",
            "references/design/monochrome-green.md", "references/design/full-color.md",
            "references/apis/index.md", "references/apis/media.md", "references/apis/widget.md",
            "references/apis/agent-worker.md",
            // 2026-12 官方新增：OPFS / Agent 会话（apis.md 与 framework.md 已引用）
            "references/apis/opfs.md", "references/apis/agent-session.md",
        )
        assertTrue("映射表缺官方引用路径: " + referenced.filter { !upstream.contains(it) },
            upstream.containsAll(referenced))
    }
}
