package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * expand_domain 元工具纪律（P1-2 最小版，2026-11-30）。
 *
 * 模型看不到全量工具清单，域目录全写在工具描述里 —— 这是它判断「该开哪个域」的唯一
 * 依据（DSH tool_search 提案自认：搜索质量取决于描述质量）。本测试锁四个不变式：
 * ① 工具已注册且进 Tier0 常驻面；② domain 参数必填；③ 枚举覆盖全部注册域
 * （漏一个 = 那个域永远展不开，模型只能回 [NEED_TOOLS] 全量兜底）；
 * ④ 描述里的域目录提到每个域名（漏写 = 模型不知道那个域存在）。
 */
class ExpandDomainToolTest {

    private fun fn(): org.json.JSONObject {
        val meta = ToolRegistry.toolList.first { it.name == "expand_domain" }
        return ToolRegistry.buildSchema(meta).getJSONObject("function")
    }

    @Test
    fun `expand_domain is registered and resident in tier0`() {
        assertTrue(
            "expand_domain 未注册进工具表（provider 漏登记）",
            ToolRegistry.allToolNames().contains("expand_domain"),
        )
        assertTrue(
            "expand_domain 不在 Tier0 常驻面（冻结轮/探测轮拿不到它，最小版失效）",
            "expand_domain" in ToolIntentRouter.TIER0_CORE_TOOLS,
        )
    }

    @Test
    fun `domain parameter is required and covers every registered domain`() {
        val params = fn().getJSONObject("parameters")
        val required = params.optJSONArray("required")?.let { a ->
            (0 until a.length()).map { a.getString(it) }
        } ?: emptyList()
        assertTrue("domain 必填（模型漏传时应被参数校验拦住）", "domain" in required)
        val enum = params.getJSONObject("properties").getJSONObject("domain").getJSONArray("enum")
            .let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(
            "domain 枚举必须覆盖全部注册域（漏一个 = 那个域永远展不开）",
            ToolRegistry.DOMAIN_ALL,
            enum.toSet(),
        )
    }

    @Test
    fun `description catalog mentions every domain key`() {
        val desc = fn().getString("description")
        val missing = ToolRegistry.DOMAIN_ALL.filter { it !in desc }
        assertTrue(
            "域目录缺域：$missing（模型靠描述判域，缺写的域对它不存在）",
            missing.isEmpty(),
        )
    }
}
