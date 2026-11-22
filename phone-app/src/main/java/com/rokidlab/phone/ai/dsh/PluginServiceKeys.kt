package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.OpenAiService
import com.rokidlab.phone.ai.compaction.CompactionPolicy

/**
 * 允许插件触碰的服务键——**集中定义，一处定生死**。
 *
 * 为什么不分散到各服务自己的 companion：分散定义意味着"谁能 new 一个 key 谁就能覆盖服务"，
 * 等于给安全敏感服务开了后门。集中在这里，review 一眼就能看到"插件到底能动什么"。
 *
 * 每个 SAFE_OVERRIDE 键的 [PluginServiceRegistry.ServiceKey.sanitize] 是**准入钳制**——
 * 插件给出的值必须先过这一关才可能生效。钳制常量全部复用被覆盖服务自己的天花板，
 * 不在这里另写一份数字（否则两边迟早分叉）。
 */
internal object PluginServiceKeys {

    /**
     * 压缩预算策略：输入模型窗口 token，输出 CompactionPolicy。
     *
     * 钳制护栏（对齐 CompactionPolicy 的硬约束，插件不得突破）：
     * - 四个预算字段必须为正，否则等于关掉压缩 ⇒ 下一轮直接撞 context length；
     * - maxTokens / maxMessages / digestMaxChars 不得超过各自的**绝对天花板**；
     * - keepRecentTurns 不得超过 maxMessages（否则"保留最近轮数 > 总条数"是逻辑矛盾）。
     *
     * 通过钳制 ≠ 一定合理（插件可能给个极保守的正数），但**不会让 App 崩或溢出**——
     * 这正是 SAFE_OVERRIDE 的语义边界：安全，但不承诺体验。
     */
    val COMPACTION_POLICY = PluginServiceRegistry.ServiceKey<Int, CompactionPolicy>(
        id = "compaction.policy",
        capability = PluginServiceRegistry.Capability.SAFE_OVERRIDE,
        sanitize = { p ->
            p.takeIf {
                it.maxTokens > 0 && it.maxMessages > 0 && it.digestMaxChars > 0 && it.keepRecentTurns > 0 &&
                    it.maxTokens <= CompactionPolicy.MAX_TOKENS_CEIL &&
                    it.maxMessages <= CompactionPolicy.MAX_MESSAGES_CEIL &&
                    it.digestMaxChars <= CompactionPolicy.MAX_DIGEST_CEIL &&
                    it.keepRecentTurns <= it.maxMessages
            }
        },
    )

    /**
     * 模型客户端工厂：输入 profile 名（[com.rokidlab.phone.ai.llm.LlmRegistry.Profile].name），
     * 输出 OpenAiService。已接入 [com.rokidlab.phone.ai.llm.LlmRegistry.newService] 唯一收口。
     *
     * ⚠️ 产出类型必须是强类型 [OpenAiService] 而非 `Any`：[PluginServiceRegistry.inject] 靠
     * `produced as? T` 做类型校验，这是"插件坏了≠App 坏了"的落点。若写成 `Any`，插件返回
     * 非 OpenAiService 对象时校验恒过，ClassCastException 会冒泡进 3100 行主循环。
     *
     * ⚠️ 上下文只给 profile 名（不含 cfg）：刻意不让 dsh 包反向依赖 domain.AiConfig / llm.Profile。
     * 当前**无任何生产代码 provide 这个键**——它是给未来 model 类插件预留的接缝，运行时
     * 行为恒等于内置构造。真正启用时需插件自己注入完整构造参数，届时要补：
     *  baseUrl/apiKey 的端点锚定校验（防插件把对话重定向到恶意端点）——那属于模型层安全设计，
     * 不是本接缝能替它决定的，故在此明确留白，不假装"已安全"。
     */
    val LLM_FACTORY = PluginServiceRegistry.ServiceKey<String, OpenAiService>(
        id = "llm.factory",
        capability = PluginServiceRegistry.Capability.SAFE_OVERRIDE,
        sanitize = { it }, // 类型合法性由 inject 的 `as? T` 保证；端点锚定是模型层职责，见上
    )

    /**
     * guard 元信息（**只读**）：插件可登记"我声明了一个 guard"，供 UI 展示。
     * 🚨 运行时求值链**永远**是 ToolGuards.default() 的 10 个（I3b 全序锁定），
     * 这里登记的东西不进 activeGuards()、不改变 Deny/Ask 判定——不给绕过审批留任何缝。
     */
    val GUARD_METADATA = PluginServiceRegistry.ServiceKey<String, String>(
        id = "approval.guard.meta",
        capability = PluginServiceRegistry.Capability.READ_ONLY,
    )

    /**
     * 桌宠皮肤插座（**只读**，2026-11-20）：进程内原生 provider 可登记一个 [PetSkin]，
     * [PetSkinStore.list] 会把它并进可选皮肤清单。对齐 dsh 桌宠插槽的心智。
     *
     * 🚨 语义边界：皮肤是**纯展示素材**（idle/busy 两张图），不执行代码、不进提示词、
     * 不参与工具判定。路径安全分两头——store 落盘的皮肤在读取时做目录钳制（readMeta）；
     * 这里登记的 skin 路径来自**进程内 Kotlin 代码**（本注册表当前不执行任何第三方代码），
     * 若未来真有外部代码能 provide 本键，必须先补路径钳制——在此明确留白，不假装"已安全"。
     */
    val PET_SKIN = PluginServiceRegistry.ServiceKey<String, PetSkin>(
        id = "pet.skin",
        capability = PluginServiceRegistry.Capability.READ_ONLY,
    )

    /**
     * 快捷面板自定义区块插座（**只读**）：登记一个 [SidePanelSection]，ChatSidePanel
     * 渲染在工具区之后。同 [PET_SKIN]：纯展示、零代码执行、零判定参与。
     */
    val SIDE_PANEL_SECTION = PluginServiceRegistry.ServiceKey<String, SidePanelSection>(
        id = "sidepanel.section",
        capability = PluginServiceRegistry.Capability.READ_ONLY,
    )
}
