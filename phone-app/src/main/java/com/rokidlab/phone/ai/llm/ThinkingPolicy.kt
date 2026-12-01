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

    /**
     * 主循环阶段（2a 阶段自适应，2026-12-01）。
     *
     * ★ 为什么是纯请求层概念：阶段只影响 `reasoning_effort` 的取值（auto 档收尾降档省
     *   时省钱），不落盘、不进事件流 —— 它是"这次请求在干哪种活"的瞬时语义，
     *   与 TurnEndReason 那种"轮怎么结束的"持久事实不是一个层级。
     */
    enum class Phase {
        /** 探测/菜单轮（读菜单点名工具）与路由子集轮：点名质量优先 */
        PROBE,

        /** 工具执行轮（主循环主体）：默认档 */
        EXECUTE,

        /** 收尾总结轮（summary phase）：只给结论，不需要深思考 → 降 low 省时省钱 */
        SUMMARY,

        /** 续做轮（自动续做/计划续做）：与执行轮同档 */
        CONTINUE,
    }

    /**
     * effort 档位**天花板钳制**（2a，2026-12-01）。
     *
     * ★ 用户显式约束 > 档位语义：`minimal < low < medium < high` 序，任何路径
     * （decide / phaseEffort / 未来的 complexityHint 升档）下发的 effort 都经
     * [clampEffort] 出口 —— 升档永远不可能越过用户设的上限，账单意外在结构上被关死。
     */
    const val EFFORT_MINIMAL = "minimal"
    const val EFFORT_LOW = "low"
    const val EFFORT_MEDIUM = "medium"
    const val EFFORT_HIGH = "high"

    /** 档位序（低 → 高）；未知值不参与排序 */
    private val EFFORT_ORDER = listOf(EFFORT_MINIMAL, EFFORT_LOW, EFFORT_MEDIUM, EFFORT_HIGH)

    /** 非法 ceiling 输入的退路：high = 不钳（默认档位语义原样生效） */
    const val EFFORT_CEILING_DEFAULT = EFFORT_HIGH

    /** 归一化 ceiling：不在四档白名单里 → 默认 high（读旧数据/被写坏时的确定性退路） */
    fun normalizeCeiling(raw: String?): String =
        if (raw in EFFORT_ORDER) raw!! else EFFORT_CEILING_DEFAULT

    /**
     * 把 [desired] 钳到 [ceiling] 之下。
     * @param ceiling null = 不钳（high 等价）；desired 为 null 原样返回（不发档位）
     */
    fun clampEffort(desired: String?, ceiling: String?): String? {
        if (desired == null) return null
        val cap = normalizeCeiling(ceiling)
        val di = EFFORT_ORDER.indexOf(desired)
        val ci = EFFORT_ORDER.indexOf(cap)
        // 未知档位（端点私有取值）不参与钳制，原样放行 —— 钳制只管四档白名单
        if (di < 0 || ci < 0) return desired
        return if (di > ci) cap else desired
    }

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
     * @param legacyEnabled 旧 `ai_thinking` 布尔；**只用于 [normalize] 的迁移**
     *   （缺 mode 键时 true→deep），不再作为 auto 恒开的来源（2026-12-02 修：
     *   改造前旧用户 auto+legacy=true 会无条件开思考，跳过闲聊/路由判定，
     *   与面板"自动＝按任务判断"的语义不符 —— auto 语义唯一依据轮型启发式）
     * @param autoThinkEligible 当前轮是否允许自动开思考（无图、无答题指令、非闲聊、非高置信路由）
     * @param prefersThinking 当前模型是否属于思考系家族（见 [ModelPresets.prefersThinking]）
     * @param ceiling effort 天花板钳制（2a）：用户可设上限，null = 默认 high（不钳）
     */
    fun decide(
        mode: String,
        legacyEnabled: Boolean,
        autoThinkEligible: Boolean,
        prefersThinking: Boolean,
        model: String,
        baseUrl: String,
        ceiling: String? = null,
    ): Decision {
        val normalized = normalize(mode, legacyEnabled)
        val enabled = when (normalized) {
            MODE_DEEP -> true
            MODE_OFF -> false
            else -> autoThinkEligible && prefersThinking
        }
        val effort = if (!enabled) {
            null
        } else {
            clampEffort(
                supportedEffort(model, baseUrl, if (normalized == MODE_DEEP) EFFORT_HIGH else EFFORT_MEDIUM),
                ceiling,
            )
        }
        val reason = when (normalized) {
            MODE_DEEP -> "用户选择深度思考"
            MODE_OFF -> "用户选择关闭思考"
            else -> if (enabled) "auto：思考系模型任务轮" else "auto：闲聊/路由/图片轮或普通模型"
        }
        return Decision(normalized, enabled, effort, reason)
    }

    /**
     * ★ 2a 三档语义升级（2026-12-01）+ 2b complexityHint 升档（同源，2026-12-01）：
     * 按主循环阶段给出本轮 `reasoning_effort`。
     *
     * - **off 短路**：恒 null —— 思考必关、任何阶段/后续升档机制都不可能碰 off，
     *   通道网关的 minimal 兜底在 OpenAiService 层自行生效；
     * - **auto 阶段自适应**：探测/执行/续做轮 medium（与轮首默认档一致，零行为变化），
     *   **收尾总结轮降 low** —— 收尾只给结论，深思考纯烧钱烧时间（3 轮 × 60s+ 的
     *   常见量级）；autoThinkEligible=false 的轮在 [decide] 就关了思考，不进本函数；
     *   ★ 2b：执行/续做轮遇 COMPLEX 任务升 high —— 复杂任务（[ComplexityHint] 唯一
     *   判定）值得多想；探测/收尾轮**不**升（点名与总结都不吃深思考的收益）；
     * - **deep 硬地板**：恒 high，**任何阶段都不降档**（子代理本就恒 high，同地板）。
     *
     * 所有出口统一经 [clampEffort]：用户设的天花板压过档位语义与复杂度升档。
     * 返回 null = 不覆盖（沿用构造参数档位；off 档即此形态）。
     */
    fun phaseEffort(
        mode: String,
        phase: Phase,
        ceiling: String? = null,
        /** 2b：任务复杂度（ComplexityHint 唯一评估）；null = NORMAL（默认行为不变） */
        complexity: ComplexityHint.Hint? = null,
    ): String? {
        val normalized = normalize(mode)
        if (normalized == MODE_OFF) return null
        val desired = when {
            normalized == MODE_DEEP -> EFFORT_HIGH
            phase == Phase.SUMMARY -> EFFORT_LOW
            phase == Phase.PROBE -> EFFORT_MEDIUM
            // 2b：复杂任务的执行/续做轮升档（唯一评估源 ComplexityHint，同源消费）
            complexity == ComplexityHint.Hint.COMPLEX -> EFFORT_HIGH
            else -> EFFORT_MEDIUM
        }
        return clampEffort(desired, ceiling)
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
