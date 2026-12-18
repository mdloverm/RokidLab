package com.rokidlab.phone.store

import com.rokidlab.phone.ai.llm.ProviderConfig
import com.rokidlab.phone.domain.AiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分组索引（[ChatGroupStore]）序列化 round-trip 单测 —— 覆盖二期新增的三份收窄集。
 *
 * 为什么值得钉：收窄集是**安全相关配置**（分组把危险工具关掉），序列化丢字段
 * 的表现是"设了没生效"且**完全静默**（丢一个字段不会报错，只是少拦一个工具）。
 * 同时锁两条兼容口径：
 *  - 空集不落盘 ⇒ 一期文件与"没收窄的分组"在磁盘上完全一致；
 *  - 旧文件缺字段 ⇒ 按空集解析（升级用户的分组不会因为多了字段就坏）。
 */
class ChatGroupStoreTest {

    @Test
    fun `三份收窄集 round-trip 后逐个保真`() {
        val groups = listOf(
            ChatGroupMeta(
                id = "g1",
                name = "写代码",
                createdAt = 100L,
                systemPrompt = "你是资深 Kotlin 工程师",
                disabledTools = setOf("run_shell", "call_phone"),
                disabledMcpServers = setOf("srv-a", "srv-b"),
                disabledSkills = setOf("aiui-dev"),
            )
        )
        val parsed = ChatGroupStore.parseGroupsOrNull(ChatGroupStore.toGroupsJson(groups))!!
        assertEquals(1, parsed.size)
        val g = parsed[0]
        assertEquals("g1", g.id)
        assertEquals("写代码", g.name)
        assertEquals("你是资深 Kotlin 工程师", g.systemPrompt)
        assertEquals(setOf("run_shell", "call_phone"), g.disabledTools)
        assertEquals(setOf("srv-a", "srv-b"), g.disabledMcpServers)
        assertEquals(setOf("aiui-dev"), g.disabledSkills)
    }

    @Test
    fun `空收窄集不落盘_磁盘与一期格式一致`() {
        val json = ChatGroupStore.toGroupsJson(
            listOf(ChatGroupMeta(id = "g1", name = "闲聊", createdAt = 1L))
        )
        assertFalse("空集不该落字段", json.contains("disabledTools"))
        assertFalse("空集不该落字段", json.contains("disabledMcpServers"))
        assertFalse("空集不该落字段", json.contains("disabledSkills"))
    }

    @Test
    fun `旧版分组索引缺收窄字段按空集解析`() {
        val legacy = """[{"id":"g1","name":"老分组","createdAt":1,"systemPrompt":"老人设"}]"""
        val parsed = ChatGroupStore.parseGroupsOrNull(legacy)!!
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].disabledTools.isEmpty())
        assertTrue(parsed[0].disabledMcpServers.isEmpty())
        assertTrue(parsed[0].disabledSkills.isEmpty())
        assertEquals("老人设", parsed[0].systemPrompt)
    }

    @Test
    fun `收窄数组里的空串与空白元素被滤掉`() {
        val json =
            """[{"id":"g1","name":"x","createdAt":1,"disabledTools":["run_shell","","  "]}]"""
        val parsed = ChatGroupStore.parseGroupsOrNull(json)!!
        assertEquals(
            "空串元素会污染集合相等性（缓存键与 GroupToolScope.equals 都按内容比）",
            setOf("run_shell"),
            parsed[0].disabledTools,
        )
    }

    @Test
    fun `损坏与缺失仍按既有口径区分`() {
        assertEquals(emptyList<ChatGroupMeta>(), ChatGroupStore.parseGroupsOrNull(""))
        assertEquals(emptyList<ChatGroupMeta>(), ChatGroupStore.parseGroupsOrNull("   "))
        assertEquals(null, ChatGroupStore.parseGroupsOrNull("not-json"))
        assertEquals(null, ChatGroupStore.parseGroupsOrNull("{}"))
    }

    @Test
    fun `缺 id 的条目照旧跳过`() {
        val json = """[{"name":"没有 id","createdAt":1}]"""
        assertTrue(ChatGroupStore.parseGroupsOrNull(json)!!.isEmpty())
    }

    // ── 专属模型（2026-12-12 多角色一期）──

    // ── 专属模型：选择式（2026-12-13）──

    @Test
    fun `选择式只落引用不落密钥`() {
        val groups = listOf(
            ChatGroupMeta(
                id = "g1", name = "财经分析", createdAt = 1L,
                modelProviderId = "deepseek", modelName = "deepseek-chat",
            )
        )
        val json = ChatGroupStore.toGroupsJson(groups)
        assertTrue("providerId 该落盘", json.contains("modelProviderId"))
        assertTrue("模型名该落盘", json.contains("deepseek-chat"))
        assertFalse("key 绝不能明文落盘", json.contains("modelApiKey"))

        val g = ChatGroupStore.parseGroupsOrNull(json)!![0]
        assertTrue("选择式也算配好", g.hasModelOverride())
        assertTrue(g.usesProviderRef())
        assertEquals("deepseek", g.modelProviderId)
        assertEquals("deepseek-chat", g.modelName)
    }

    @Test
    fun `选择式解析用钥匙串的 base和key 加分组的模型名`() {
        val g = ChatGroupMeta(
            id = "g1", name = "x", createdAt = 1L,
            modelProviderId = "deepseek", modelName = "deepseek-chat",
        )
        val provider = ProviderConfig(
            id = "deepseek",
            baseUrl = "https://api.deepseek.com",
            apiKey = "sk-from-keystore",
            model = "deepseek-reasoner", // 供应商默认模型；分组选了 chat，应以分组的为准
        )
        val cfg = ChatGroupStore.resolveModelConfig(g, provider)!!
        assertEquals("https://api.deepseek.com", cfg.baseUrl)
        assertEquals("sk-from-keystore", cfg.apiKey)
        assertEquals("deepseek-chat", cfg.model)
    }

    @Test
    fun `选择式钥匙失效则跟随全局`() {
        val g = ChatGroupMeta(
            id = "g1", name = "x", createdAt = 1L,
            modelProviderId = "deepseek", modelName = "deepseek-chat",
        )
        assertEquals(null, ChatGroupStore.resolveModelConfig(g, null))
        assertEquals(
            null,
            ChatGroupStore.resolveModelConfig(g, ProviderConfig("deepseek", "https://x", "", "m")),
        )
    }

    @Test
    fun `只选供应商没选模型视作未配置`() {
        val g = ChatGroupMeta(id = "g1", name = "x", createdAt = 1L, modelProviderId = "deepseek")
        assertFalse(g.hasModelOverride())
        assertFalse(ChatGroupStore.toGroupsJson(listOf(g)).contains("modelProviderId"))
    }

    // ── 旧版手填：升级兼容（12-13 前的数据照常工作）──

    @Test
    fun `旧版手填三项齐 round-trip 保真且可解析`() {
        val groups = listOf(
            ChatGroupMeta(
                id = "g1", name = "财经分析", createdAt = 1L,
                modelBaseUrl = "https://api.deepseek.com",
                modelApiKey = "sk-legacy",
                modelName = "deepseek-chat",
            )
        )
        val g = ChatGroupStore.parseGroupsOrNull(ChatGroupStore.toGroupsJson(groups))!![0]
        assertTrue(g.hasModelOverride())
        assertTrue(g.usesLegacyModel())
        val cfg = ChatGroupStore.resolveModelConfig(g, provider = null)!!
        assertEquals("https://api.deepseek.com", cfg.baseUrl)
        assertEquals("sk-legacy", cfg.apiKey)
        assertEquals("deepseek-chat", cfg.model)
    }

    @Test
    fun `残缺的手填配置不落盘且不生效`() {
        val groups = listOf(
            ChatGroupMeta(
                id = "g1", name = "半配置", createdAt = 1L,
                modelBaseUrl = "https://api.deepseek.com",
                modelApiKey = "",
                modelName = "deepseek-chat",
            )
        )
        val json = ChatGroupStore.toGroupsJson(groups)
        assertFalse("残缺配置不该落盘", json.contains("modelBaseUrl"))
        assertFalse("残缺配置不该生效", groups[0].hasModelOverride())
    }

    @Test
    fun `旧版分组索引缺模型字段按未配置解析`() {
        val legacy = """[{"id":"g1","name":"老分组","createdAt":1}]"""
        val parsed = ChatGroupStore.parseGroupsOrNull(legacy)!!
        assertFalse(parsed[0].hasModelOverride())
        assertEquals("", parsed[0].modelProviderId)
        assertEquals("", parsed[0].modelBaseUrl)
    }

    // ── 有效对话模型（2026-12-13 修复「分组选了模型但对话仍用普通模型」的核心口径）──

    @Test
    fun `分组模型压全局_三要素全取分组`() {
        val global = AiConfig(baseUrl = "https://api.deepseek.com", apiKey = "sk-global", model = "deepseek-chat")
        val group = AiConfig(baseUrl = "https://open.bigmodel.cn/api/paas/v4", apiKey = "sk-group", model = "glm-5.3")
        val eff = ChatGroupStore.resolveEffective(global, group)
        assertEquals("端点必须取分组", "https://open.bigmodel.cn/api/paas/v4", eff.baseUrl)
        assertEquals("密钥必须取分组", "sk-group", eff.apiKey)
        assertEquals("模型名必须取分组", "glm-5.3", eff.model)
    }

    @Test
    fun `分组没配或残缺时原样跟随全局`() {
        val global = AiConfig(baseUrl = "https://api.deepseek.com", apiKey = "sk-global", model = "deepseek-chat")
        // resolveModelConfig 对"没配 / 选式残缺 / 钥匙失效"一律返回 null ⇒ 这里必须是同一个对象
        assertEquals("null 必须原样回落全局", global, ChatGroupStore.resolveEffective(global, null))
        // 端到端补一条：残缺分组（只选供应商没选模型）解析出来就是 null
        val broken = ChatGroupMeta(id = "g1", name = "半配置", createdAt = 1L, modelProviderId = "deepseek", modelName = "")
        assertFalse("残缺配置必须解析成 null（跟随全局）", broken.hasModelOverride())
    }

    @Test
    fun `分组接管模型但不吞掉全局的拍照答题指令`() {
        val global = AiConfig(
            baseUrl = "https://api.deepseek.com", apiKey = "sk-global",
            model = "deepseek-chat", quizInstruction = "只显示答案",
        )
        val group = AiConfig(baseUrl = "https://api.moonshot.cn/v1", apiKey = "sk-group", model = "kimi-k2")
        assertEquals(
            "答题指令是全局偏好，不属于『用哪个模型』，必须保留",
            "只显示答案",
            ChatGroupStore.resolveEffective(global, group).quizInstruction,
        )
    }

    // ── 记忆作用域（2026-12-17 分组记忆，对齐 Claude Projects 的 Use account memory）──

    @Test
    fun `关闭使用账户记忆 round-trip 后仍为关闭`() {
        val groups = listOf(
            ChatGroupMeta(id = "g1", name = "独立项目", createdAt = 1L, useAccountMemory = false)
        )
        val g = ChatGroupStore.parseGroupsOrNull(ChatGroupStore.toGroupsJson(groups))!![0]
        assertFalse("关了就关着：丢了等于悄悄又看见账户记忆", g.useAccountMemory)
    }

    @Test
    fun `默认开启不落盘_旧文件缺字段按开启解析`() {
        val json = ChatGroupStore.toGroupsJson(listOf(ChatGroupMeta(id = "g1", name = "闲聊", createdAt = 1L)))
        assertFalse("默认值不该落字段（磁盘格式与旧版一致）", json.contains("useAccountMemory"))
        assertEquals(true, ChatGroupMeta(id = "g1", name = "闲聊", createdAt = 1L).useAccountMemory)
        val legacy = """[{"id":"g1","name":"老分组","createdAt":1}]"""
        assertTrue(
            "老分组升级后必须沿用『本组 + 账户』行为，不能突然隔离",
            ChatGroupStore.parseGroupsOrNull(legacy)!![0].useAccountMemory,
        )
    }
}
