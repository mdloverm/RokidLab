package com.rokidlab.phone.ai.llm

/**
 * 思考模式统一策略（2026-11-30，借 DSH 的状态模型，不接 DSH 引擎）。
 *
 * ## 为什么需要它
 *
 * 改造前 UI 上的 `auto/deep/off` 三档只写进 `ai_think_mode`，下游却只读旧的
 * `ai_thinking` 布尔：`off` 与 `auto` 都落 `false`，用户点「关闭」后推理模型照常思考
 * （`autoThink` 仍会打开），`deep` 也只是布尔 true、档位仍是默认 `medium`。
 * 三档在请求层塌缩，是典型的「有开关、没接线」。
 *
 * ## 本文件的职责
 *
 * 1. [decide]：把三档 + 旧布尔 + 轮型启发式收敛成**一次**决策（每轮开头算一次，
 *    工具循环内所有步骤复用同一个结果 —— 对应 DSH 的「步骤内冻结」）。
 * 2. [supportedEffort]：档位模型级能力声明。通道网关沿用 DSH 实测负名单，直连端点
 *    只排除设计上不支持 `reasoning_effort` 的纯推理模型；不支持时返回 null，
 *    由 `LlmRegistry` 回落到服务端默认档（仍然开思考）。
 * 3. [shouldReplayReasoning]：reasoning 跨用户轮回灌的**能力闸门**。默认关，只对
 *    明确要求多轮回传 `reasoning_content` 的 DeepSeek V4/flash/reasoner/r1 族打开。
 *    不靠「服务端大概会接受」的猜测 —— 那正是家族名猜测的债。
 *
 * 传输层的兼容性退避（字段被拒撤掉重试并记住）仍留在 `OpenAiService`，本文件不重复。
 */
internal object ThinkingPolicy {
    const val MODE_AUTO = "auto"
    const val MODE_DEEP = "deep"
    const val MODE_OFF = "off"

    /** 旧版本只有布尔键时：true 迁移为 deep、false 迁移为 auto（行为不变） */
    fun normalize(raw: String?, legacyEnabled: Boolean = false): String = when (raw) {
        MODE_AUTO, MODE_DEEP, MODE_OFF -> raw
        else -> if (legacyEnabled) MODE_DEEP else MODE_AUTO
    }

    /** 一轮内冻结的思考决策；工具循环内所有步骤只读它。 */
    data class Decision(
        val mode: String,
        val thinkingEnabled: Boolean,
        /** null = 不发 `reasoning_effort`，由服务端决定档位 */
        val effort: String?,
        /** 诊断用：为什么这么定（写到日志，别让决策变成黑盒） */
        val reason: String,
    )

    /**
     * @param mode 用户选择的档位（已 normalize）
     * @param legacyEnabled 旧 `ai_thinking` 布尔；只在 auto 档参与（deep/off 由档位本身决定）
     * @param autoThinkEligible 当前轮是否允许自动开思考（无图、无答题指令、非闲聊、非高置信路由）
     * @param prefersThinking 当前模型是否属于思考系家族（见 [ModelPresets.prefersThinking]）
     */
    fun decide(
        mode: String,
        legacyEnabled: Boolean,
        autoThinkEligible: Boolean,
        prefersThinking: Boolean,
        model: String,
        baseUrl: String,
    ): Decision {
        val normalized = normalize(mode, legacyEnabled)
        val enabled = when (normalized) {
            MODE_DEEP -> true
            MODE_OFF -> false
            else -> legacyEnabled || (autoThinkEligible && prefersThinking)
        }
        val effort = if (!enabled) {
            null
        } else {
            supportedEffort(model, baseUrl, if (normalized == MODE_DEEP) "high" else "medium")
        }
        val reason = when (normalized) {
            MODE_DEEP -> "用户选择深度思考"
            MODE_OFF -> "用户选择关闭思考"
            else -> when {
                legacyEnabled -> "旧布尔开关开启"
                enabled -> "auto：思考系模型任务轮"
                else -> "auto：闲聊/路由/图片轮或普通模型"
            }
        }
        return Decision(normalized, enabled, effort, reason)
    }

    /** 该模型@端点是否接受指定的思考档位；不接受时返回 null（服务端默认档） */
    fun supportedEffort(model: String, baseUrl: String, desired: String): String? =
        if (effortSupported(model, baseUrl)) desired else null

    private fun effortSupported(model: String, baseUrl: String): Boolean {
        val m = model.lowercase().trim()
        // 通道网关：DSH 逐模型实测「完全不接 reasoning_effort」的家族不发。
        // NO_MINIMAL 只挡最小档，medium/high 不受影响。
        if (ReasoningEffortMatrix.isChannelGateway(baseUrl) && !ReasoningEffortMatrix.supportsEffort(baseUrl, m)) {
            return false
        }
        // 直连端点：纯推理模型设计上不吃思考档位参数（与 supportsThinkingDisabled 同一判据）。
        return !ModelPresets.isPureReasoningModel(m)
    }

    /**
     * 跨用户轮是否把 `reasoning_content` 投影回模型历史。
     *
     * 默认关：绝大多数端点不接受历史 assistant 消息里凭空出现 reasoning_content；
     * 只有 DeepSeek V4/flash/reasoner/r1 族明确要求「思考开启时原样回传，否则后续请求 400」。
     * 与同轮工具循环的回传（那份由 `ChatTurn.reasoning` 决定）是两条独立路径，别合并。
     */
    fun shouldReplayReasoning(model: String, baseUrl: String): Boolean {
        val m = model.lowercase().trim()
        return m.contains("deepseek") && (
            m.contains("v4") || m.contains("flash") || m.contains("reasoner") || m.contains("r1")
            )
    }
}
