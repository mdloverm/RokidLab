package com.rokidlab.phone.ai.llm

/**
 * DSH 式通道思考控制矩阵（2026-11-30）。
 *
 * ## 为什么需要它
 *
 * Lab 关思考的手段历来只有 `thinking:{"type":"disabled"}` 一个字段，但它在两条
 * 通道网关上的兼容性都不可靠（2026-11-30 真机实证）：
 *  - **Trae**：字段透传**未被拒**（原始帧铁证）但**被忽略**——glm-5.3-flash reasoning
 *    照常输出，思考成本照烧；
 *  - **WorkBuddy（copilot 网关）**：DSH 实测笔记明确「上游只认 `reasoning_effort`，
 *    塞 thinking 会 400」——虽然 Lab 实测 glm-5.3-flash 未被拒，但没有理由相信所有
 *    模型都宽容。
 *
 * DSH（`workbuddy-bridge.mjs` REASONING_EFFORTS_BY_MODEL，2026-10-12 批次）的解法是
 * **逐模型真打网关实测**：对实测全档收 minimal 的模型直接用 `reasoning_effort:"minimal"`
 * 控思考；实测不收 minimal / 完全不接 reasoning_effort 的模型如实记录、不发参数。
 *
 * ## 与 Lab 既有机制的关系
 *
 *  - **只作用于通道网关**（[isChannelGateway]）。直连端点（DeepSeek/火山/Ollama…）
 *    继续 `thinking:disabled` 负名单语义（2026-11-30 反转定案），不受本矩阵影响——
 *    DSH 矩阵是 copilot 网关的实测产物，搬到别的网关就是家族名猜测（用户已否掉）。
 *  - **负名单是实测背书的**，不是家族名猜测：只挡 DSH 实测「不收 minimal」与
 *    「完全不接 reasoning_effort」的模型；矩阵外的通道模型默认尝试（零配置），
 *    被拒由既有退避兜底（[com.rokidlab.phone.ai.OpenAiService] 的
 *    reasoningEffortRejected，按「模型@端点」记住不再带）。
 */
object ReasoningEffortMatrix {

    /**
     * DSH 实测**不收 minimal** 的模型（copilot 网关；minimal 会确定性 400）。
     * 出处：workbuddy-bridge.mjs L845-853 注释（「gpt-5.6 系不收 minimal」「这四个
     * 连 max 都不收」——四档里没有 minimal）。
     */
    private val NO_MINIMAL = setOf(
        "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
        "gpt-5.3-codex", "gpt-5.4", "gpt-5.5", "primary-model",
    )

    /**
     * DSH 实测网关**完全不接 reasoning_effort** 的模型（连不带档位的对照请求都 400，
     * 是可用性问题不是档位问题）。出处：workbuddy-bridge.mjs L886-899（显式空数组）。
     */
    private val NO_EFFORT_AT_ALL = setOf(
        "claude-haiku-4.5", "claude-opus-4.8",
        "glm-4.6", "glm-4.6v", "glm-4.7", "glm-5.0",
        "hy4-preview-x", "kimi-k2-thinking", "minimax-m2.5",
    )

    /** 是否通道网关端点（WorkBuddy / Trae）；只有这两类端点适用本矩阵 */
    fun isChannelGateway(baseUrl: String): Boolean =
        LlmRegistry.isWorkBuddyBase(baseUrl) || LlmRegistry.isTraeBase(baseUrl)

    /**
     * 关思考时通道网关应补发的 `reasoning_effort` 值；`null` = 不发（非通道端点、
     * 或模型实测不收 minimal / 完全不接该字段）。
     *
     * 矩阵外的通道模型返回 "minimal"（零配置 + 退避兜底，与 thinking 字段的
     * 负名单语义同一哲学：新模型不接头一次 400 往返）。
     */
    fun minimalEffortFor(baseUrl: String, model: String): String? {
        if (!isChannelGateway(baseUrl)) return null
        val m = model.lowercase().trim()
        if (matchAny(m, NO_EFFORT_AT_ALL) || matchAny(m, NO_MINIMAL)) return null
        return "minimal"
    }

    /**
     * 该通道模型是否接受 `reasoning_effort` 字段本身（与档位取值无关）。
     *
     * [NO_MINIMAL] 只挡「最小档」，medium/high 仍可下发；[NO_EFFORT_AT_ALL] 才是
     * 整个字段都不接。非通道端点不适用本矩阵，返回 true —— 直连端点的能力声明
     * 由 [ThinkingPolicy] 的模型级规则负责，不能把 copilot 实测结论跨网关移植。
     */
    fun supportsEffort(baseUrl: String, model: String): Boolean {
        if (!isChannelGateway(baseUrl)) return true
        return !matchAny(model.lowercase().trim(), NO_EFFORT_AT_ALL)
    }

    /** 精确 id 或带版本后缀（如 `glm-4.6-0814`）都算命中；前缀必须落在 `-` 边界上防误伤 */
    private fun matchAny(model: String, ids: Set<String>): Boolean =
        ids.any { model == it || model.startsWith("$it-") }
}
