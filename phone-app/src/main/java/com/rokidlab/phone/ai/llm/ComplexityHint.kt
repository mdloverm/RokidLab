package com.rokidlab.phone.ai.llm

/**
 * **任务复杂度评估**（阶段二 2b，2026-12-01）：effort 升档与预算放宽的**同源信号**。
 *
 * ## 为什么必须是唯一纯函数
 *
 * 改造前不存在这个概念：effort 档位只看用户三档选择（[ThinkingPolicy]），
 * 轮次预算只看固定常量（`MAX_ACTION_ROUNDS`/`MAX_READONLY_ROUNDS`）——
 * 「这是个复杂任务」这个判断**没有任何载体**，升档与放宽各做各的迟早漂出
 * 两套启发式（正是 [TokenBudget] KDoc 里"说的与做的对不上"教训的同类）。
 *
 * 2b 定稿：**评估只在这里发生一次**，两个消费点（effort 升档 / 轮次预算放宽）
 * 以及 2c 的计划驱动预算、2d 的 token 总闸都只读这里的结果，不允许自己再判。
 *
 * ## 启发式判据（本地、确定性、零成本）
 *
 * 刻意**不**用模型判断复杂度（那要一次额外请求，得不偿失）：
 *  - **动作动词** ≥ 2：写/改/生成/修复/部署…多动作并列是复杂任务的最强信号
 *  - **衔接词** ≥ 2：然后/再/接着/最后…——用户在描述一个流程
 *  - **列表信号**：多行条目（`-`/`1.` 开头 ≥ 2 行）——用户已经替模型列了步骤
 *  - **文本长度** ≥ 80 字符：中文长指令几乎总是多步骤
 *  - **计划步骤** ≥ 3：update_plan 落了多步（2c 计划驱动预算接入的输入）
 *
 * 任一命中 → COMPLEX；全部不命中且文本极短（≤6 字符）且零动作信号 → LIGHT
 * （2b 无行为差异，语义预留：2c 计划驱动预算的「每步骤 2 轮」下限、2d 轻任务
 * 收窄 token 总闸）；其余 → NORMAL。
 *
 * ⚠️ 只升不降的保守面：判不准一律 NORMAL（默认行为不变）；LIGHT 是**显式**的
 * 极短信号而不是"没判出 COMPLEX"的兜底 —— 升档可以错（天花板钳着），降档
 * 错了直接伤能力。
 */
object ComplexityHint {

    enum class Hint { LIGHT, NORMAL, COMPLEX }

    /**
     * 复杂任务的**分账预算放宽系数**（COMPLEX 专用）。
     *
     * 取 1.5 而不是 2：动作 12→18、只读 10→15，单项放宽已经覆盖「多文件 + 验证
     * 修正闭环」的实测需求（见 MAX_ACTION_ROUNDS 6→12 的历史教训）；再大就会把
     * 轮次异常检测器常态化顶穿 —— 硬顶的意义是拦住失控，不是被正常任务顶穿。
     */
    const val BUDGET_MULTIPLIER_COMPLEX = 1.5

    /**
     * 计划驱动的**每步骤轮数**（2c，2026-12-01）：剩余步骤 × 3 = 该计划的轮次额度。
     * 取 3（roadmap「每步骤 2~3 轮」上限）：一步经常 = 读文档 + 落盘 + 验证修正，
     * 2 轮不够；有轮次异常检测器兜底、2d token 总闸兜钱，3 轮是安全的上限。
     */
    const val ROUNDS_PER_PLAN_STEP = 3

    /**
     * 计划驱动额度的**有界上限**（2c）：8 步以上的计划不再按步骤线性放大
     * （8×3=24 封顶）——计划写得太长不等于预算可以无限；封顶后靠自动续做
     * （MAX_AUTO_CONTINUES）分段推进。
     */
    const val PLAN_ROUND_CAP = 24

    /**
     * 计划驱动的分账额度（2c）：活跃计划剩余步骤 × 3，封顶 24；无计划返回 0
     * （= 无计划驱动，额度回落到复杂度 cap）。
     */
    fun planDrivenCap(planSteps: Int): Int =
        if (planSteps <= 0) 0 else minOf(planSteps * ROUNDS_PER_PLAN_STEP, PLAN_ROUND_CAP)

    /** 动作动词表：出现即计一次（去重按词，同一动词反复出现只计一次 —— 防复读刷分） */
    private val ACTION_VERBS = listOf(
        "写", "改", "修复", "生成", "创建", "删除", "部署", "安装", "卸载", "更新",
        "迁移", "重构", "实现", "添加", "集成", "上传", "下载", "转换", "复制", "移动",
        "解析", "提取", "爬取", "翻译", "压缩", "解压", "克隆", "编译", "打包", "发布",
    )

    /** 流程衔接词：用户在描述多步骤（⚠️ 不收单字「再」——「再说/不再/一次」误伤太多） */
    private val SEQUENCERS = listOf("然后", "接着", "最后", "其次", "首先", "第一步", "第二步")

    /** evaluate 的输入上限（防御）：超长文本截断后评估，判据不受影响 */
    private const val EVAL_INPUT_MAX = 2000

    /**
     * 评估任务复杂度（纯函数，无副作用）。
     *
     * @param text 本轮用户输入（原话）
     * @param planSteps 活跃计划的剩余步骤数（2c 接入；2b 固定传 0）
     */
    fun evaluate(text: String, planSteps: Int = 0): Hint {
        val t = text.take(EVAL_INPUT_MAX)
        // 计划步骤信号：update_plan 落了多步
        if (planSteps >= 3) return Hint.COMPLEX
        val verbCount = ACTION_VERBS.count { t.contains(it) }
        val seqCount = SEQUENCERS.count { t.contains(it) }
        // 动作动词 ≥ 2：多动作并列
        if (verbCount >= 2) return Hint.COMPLEX
        // 衔接词 ≥ 2：描述的是流程
        if (seqCount >= 2) return Hint.COMPLEX
        // 列表信号：多行条目（- 或 1. 开头，≥ 2 行）
        val listLines = t.lines().count { it.trimStart().startsWith("-") || it.trimStart().matches(Regex("\\d+[.、].*")) }
        if (listLines >= 2) return Hint.COMPLEX
        // 文本长度：中文长指令几乎总是多步骤
        if (t.length >= 80) return Hint.COMPLEX
        // LIGHT：**极**短 + 零动作信号（纯寒暄/「几点了」级）。阈值 6 而不是 12：
        // 「查一下天气」（10 字）这种短查询也在 12 内，但它是有真实动作的请求 ——
        // 误判 LIGHT 会让 2c/2d 的轻任务收窄砍到它头上，判不准就 NORMAL 的保守面优先。
        if (t.isNotBlank() && t.length <= 6 && verbCount == 0 && seqCount == 0) return Hint.LIGHT
        return Hint.NORMAL
    }

    /**
     * 只读轮分账上限（同源放宽）：max(复杂度 cap, 计划驱动 cap)。
     * 调用方必须传**基准常量本身**（MAX_READONLY_ROUNDS），不许自己另算。
     *
     * @param planSteps 2c：活跃计划剩余步骤数（AgentTaskStore.remainingSteps）——
     *   与 [evaluate] 的 planSteps 同源，一次读取两处消费
     */
    fun readonlyRoundCap(base: Int, hint: Hint, planSteps: Int = 0): Int =
        maxOf(capped(base, hint), planDrivenCap(planSteps))

    /** 动作轮分账上限（同源放宽，语义同 [readonlyRoundCap]） */
    fun actionRoundCap(base: Int, hint: Hint, planSteps: Int = 0): Int =
        maxOf(capped(base, hint), planDrivenCap(planSteps))

    private fun capped(base: Int, hint: Hint): Int = when (hint) {
        Hint.COMPLEX -> (base * BUDGET_MULTIPLIER_COMPLEX).toInt()
        else -> base
    }
}
