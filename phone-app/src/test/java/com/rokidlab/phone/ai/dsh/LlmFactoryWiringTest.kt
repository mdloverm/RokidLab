package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.OpenAiService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * llm.factory 接入单测：验证「插件坏了≠App 坏了」在模型层这条最敏感的链路上成立。
 *
 * 接入点 LlmRegistry.newService 是 5 处调用的唯一收口，这里直接测 registry 的 inject 语义
 * （newService 只是把它包了一层 trailing lambda，无覆盖时 builtIn 逐字等于原构造）。
 *
 * ⚠️ 断言策略：产出类型是强类型 OpenAiService，`got is OpenAiService` 是编译期恒真（无意义）。
 * 所以内置工厂返回**预建单例**，用引用相等断言「是否真的回落到内置」——这是行为断言，
 * 类型守卫一旦失效（产出类型退回 Any）就会红。
 */
class LlmFactoryWiringTest {

    @After
    fun tearDown() = PluginServiceRegistry.clearAllForTest()

    private val builtInSingleton = OpenAiService(apiKey = "built-in-key", model = "built-in-model")
    private val builtIn: (String) -> OpenAiService = { builtInSingleton }

    @Test
    fun `无覆盖时返回内置实例`() {
        assertSame(builtInSingleton, PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "CHAT", builtIn))
    }

    @Test
    fun `合法覆盖生效并拿到 profile 上下文`() {
        val pluginSvc = OpenAiService(apiKey = "plugin-key")
        var seenProfile: String? = null
        PluginServiceRegistry.provide(PluginServiceKeys.LLM_FACTORY, "p1") { profile: String ->
            seenProfile = profile
            pluginSvc
        }
        assertSame(pluginSvc, PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "SUBAGENT", builtIn))
        assertEquals("SUBAGENT", seenProfile)
    }

    @Test
    fun `插件抛异常时回落内置而非冒泡`() {
        PluginServiceRegistry.provide(PluginServiceKeys.LLM_FACTORY, "p1") { _: String ->
            throw RuntimeException("plugin bug in model factory")
        }
        assertSame(builtInSingleton, PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "CHAT", builtIn))
    }

    /**
     * 核心护栏：产出类型是强类型 OpenAiService 时，插件返回错类型会在 registry 内部的
     * `produced as? T` 被拦下并回落。若产出类型退回 Any，inject 会把这个 String 当合法产出
     * 返回，下面的 assertSame 就会红——所以这条测试真的能守住类型收紧这件事。
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `插件返回错类型被挡在 registry 内部并回落内置`() {
        val evilProvider = { _: String -> "I am not a service" } as (String) -> OpenAiService
        PluginServiceRegistry.provide(PluginServiceKeys.LLM_FACTORY, "p1", evilProvider)
        assertSame(builtInSingleton, PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "CHAT", builtIn))
    }

    @Test
    fun `dispose 后模型工厂精确回落内置`() {
        val pluginSvc = OpenAiService(apiKey = "plugin-key")
        PluginServiceRegistry.provide(PluginServiceKeys.LLM_FACTORY, "p1") { pluginSvc }
        assertSame(pluginSvc, PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "CHAT", builtIn))
        assertEquals(1, PluginServiceRegistry.dispose("p1"))
        assertSame(builtInSingleton, PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "CHAT", builtIn))
    }

    @Test
    fun `契约只靠 profile 名字符串 不依赖具体配置类型`() {
        // 防止有人把 key 的 C 改成 AiConfig/Profile（会让 dsh 包反向依赖 domain/llm，形成环）。
        // 任意字符串都能 inject 且能原样透传给 builtIn，证明契约就是纯字符串 profile 名。
        var seen: String? = null
        val probe: (String) -> OpenAiService = { seen = it; builtInSingleton }
        PluginServiceRegistry.inject(PluginServiceKeys.LLM_FACTORY, "ANY_PROFILE", probe)
        assertEquals("ANY_PROFILE", seen)
    }
}
