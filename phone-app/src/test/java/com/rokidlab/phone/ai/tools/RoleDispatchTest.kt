package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.store.ChatGroupMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色派活（[RoleDispatch]）解析语义单测 —— 只锁**纯函数**（[RoleDispatch.roleOptions] /
 * [RoleDispatch.resolve] / [RoleDispatch.notFoundMessage]），不碰 Android 侧。
 *
 * 为什么值得钉：派单按**角色名**匹配，解析错就是"派错人干活"——比工具报错更糟，
 * 因为结论看起来正常、只是出自错误的角色。三级匹配（精确 → 忽略大小写 → 相互包含）
 * 与"包含命中必须唯一"的口径都写死在这里。
 */
class RoleDispatchTest {

    private fun group(
        id: String,
        name: String,
        prompt: String = "",
        base: String = "",
        key: String = "",
        model: String = "",
    ) = ChatGroupMeta(
        id = id, name = name, createdAt = 1L,
        systemPrompt = prompt,
        modelBaseUrl = base, modelApiKey = key, modelName = model,
    )

    private val options = RoleDispatch.roleOptions(
        listOf(
            group("g1", "财经分析", prompt = "你是财经分析师"),
            group("g2", "Code Review", base = "https://x", key = "k", model = "m"),
            // 两样都没有：不是角色，不进清单
            group("g3", "闲聊"),
        )
    )

    @Test
    fun `只有人设或专属模型的分组才算角色`() {
        assertEquals(2, options.size)
        assertEquals(listOf("财经分析", "Code Review"), options.map { it.name })
        assertTrue(options[0].personaExcerpt.isNotBlank())
        assertFalse(options[0].hasOwnModel)
        assertTrue(options[1].hasOwnModel)
    }

    @Test
    fun `选择式配了专属模型的分组也算角色`() {
        val opts = RoleDispatch.roleOptions(
            listOf(
                ChatGroupMeta(
                    id = "g9", name = "Choice", createdAt = 1L,
                    modelProviderId = "deepseek", modelName = "deepseek-chat",
                )
            )
        )
        assertEquals(1, opts.size)
        assertTrue(opts[0].hasOwnModel)
    }

    @Test
    fun `精确命中优先`() {
        val r = RoleDispatch.resolve(options, "财经分析")
        assertTrue(r is RoleDispatch.Resolution.Found)
        assertEquals("g1", (r as RoleDispatch.Resolution.Found).groupId)
    }

    @Test
    fun `忽略大小写命中`() {
        val r = RoleDispatch.resolve(options, "code review")
        assertTrue(r is RoleDispatch.Resolution.Found)
        assertEquals("g2", (r as RoleDispatch.Resolution.Found).groupId)
    }

    @Test
    fun `包含命中唯一时放行`() {
        val r = RoleDispatch.resolve(options, "财经")
        assertTrue(r is RoleDispatch.Resolution.Found)
        assertEquals("g1", (r as RoleDispatch.Resolution.Found).groupId)
    }

    @Test
    fun `多个相近候选按没找到处理_不猜`() {
        // ⚠️ 两个候选都必须"算角色"（有人设/模型）——roleOptions 会过滤掉空分组
        val ambiguous = RoleDispatch.roleOptions(
            listOf(
                group("a", "财经", prompt = "宏观快评"),
                group("b", "财经分析", prompt = "深度研报"),
            )
        )
        // 「财经分」与两个候选都互相包含（财经⊂query⊂财经分析）⇒ 拒绝猜。
        // 注意不能用「财经」当 query：它精确命中第一个角色，走不到歧义分支；
        // 也不能指望「写作强 ⊂ 写作增强」这类伪包含——子串必须逐字连续
        val r = RoleDispatch.resolve(ambiguous, "财经分")
        assertTrue("期望 NotFound，实际=$r", r is RoleDispatch.Resolution.NotFound)
        assertTrue((r as RoleDispatch.Resolution.NotFound).message.contains("相近"))
    }

    @Test
    fun `没找到时兜底文案带完整名单`() {
        val r = RoleDispatch.resolve(options, "不存在的角色")
        assertTrue(r is RoleDispatch.Resolution.NotFound)
        val msg = (r as RoleDispatch.Resolution.NotFound).message
        assertTrue(msg.contains("财经分析"))
        assertTrue(msg.contains("Code Review"))
        assertTrue(msg.contains("专属模型"))
        assertTrue("兜底要给出路（原样选一个重试）", msg.contains("重试"))
    }

    @Test
    fun `role 为空串也走兜底而不是异常`() {
        val r = RoleDispatch.resolve(options, "")
        assertTrue(r is RoleDispatch.Resolution.NotFound)
    }

    @Test
    fun `没有任何角色时兜底教模型去哪配置`() {
        val msg = RoleDispatch.notFoundMessage(emptyList(), "没有叫「x」的角色")
        assertTrue(msg.contains("分组"))
        assertTrue(msg.contains("没有可用角色"))
    }

    @Test
    fun `人设摘录截断到上限`() {
        val long = RoleDispatch.roleOptions(
            listOf(group("g", "长人设", prompt = "啊".repeat(200)))
        )
        assertTrue(long[0].personaExcerpt.length <= RoleDispatch.PERSONA_EXCERPT_CHARS)
    }
}
