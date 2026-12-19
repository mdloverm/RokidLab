package com.rokidlab.phone.ai

/**
 * 能力进化·度量底座：把"这次改动是变好还是变坏"变成一个**可计算、可对照**的量。
 *
 * ## 为什么需要它（进化的地基，2026-12-18）
 * 一/二期的进化引擎（提炼→门控→注册→检索→淘汰）只吃一个二值信号：**工具跑通没跑通**。
 * 这对技能/工具够用（成败客观），但对提示词/工作流不够——质量是连续的，
 * 没有评估器就只能"盲改"：改完无法证明变好，坏了也无法归因。
 *
 * DSPy / TextGrad / SkillOpt / ADAS 的内核全是同一条公式：
 *   收集轨迹 → 生成候选 → **评估器打分** → 对照门禁 → 才合入。
 * 本文件就是那个"评估器 + 门禁"，且刻意做成**纯函数**（无 Context、无 IO），JVM 可直接单测。
 *
 * ## 设计纪律
 * 1. **不读模型回复语义**——只用框架硬信号（终态/工具失败/用户纠正/token），与
 *    [CapabilityAutoTrigger] 的"框架判成功"同款口径，避免让 LLM 给自己打分（会漂移）。
 * 2. **不知道 ≠ 0**——服务端没给 usage 时 token 项**不参与**计分（对齐 [AgentTurn] 的
 *    "usageSeen" 纪律），编一个 0 会系统性低估没能拿 usage 的端点。
 * 3. **用户纠正是最强负反馈**——重生成/编辑重发（`dropLastTurn`）说明这次回复用户不要，
 *    这是比"工具失败"更直接的质量信号，权重最高。
 * 4. **对照而非绝对阈值**——"60 分算好吗"没有答案；真正可靠的是候选在**同一批样本**上
 *    比基线高还是低（[promotionVerdict]），这才是验证集门禁。
 */
internal object CapabilityEvaluator {

    /** 一次回合的质量样本。字段全是框架可观测的硬信号，无模型语义。 */
    data class Sample(
        val reason: com.rokidlab.phone.ai.session.TurnEndReason,
        val hadFailedTool: Boolean = false,
        /** 用户是否重生成/编辑重发（dropLastTurn）——最强负反馈 */
        val userRegenerated: Boolean = false,
        /** 服务端是否给过 usage；false 时 token 项不参与计分 */
        val usageSeen: Boolean = false,
        val modelCalls: Int = 0,
        val promptTokens: Long = 0,
        val cacheHitTokens: Long = 0,
    )

    /** 质量分（0..100）。纯函数，输入一份样本，输出分数与理由（供面板/日志解释）。 */
    data class Score(val value: Int, val reasons: List<String>)

    // 分桶基准：一次干净完成是 100 的起点，各类异常往下扣。
    private const val BASE_COMPLETED = 100
    private const val PENALTY_INTERRUPTED = 45
    private const val PENALTY_FAILED = 60
    private const val PENALTY_BUDGET = 35
    private const val PENALTY_MAX_TOKENS = 25
    private const val PENALTY_TOOL_FAILURE = 15
    private const val PENALTY_REGENERATED = 30
    /** 工具轮次数超过这个数开始扣分（原地打转的信号），每超一次扣一点 */
    private const val FREE_MODEL_CALLS = 4
    private const val PENALTY_PER_EXTRA_CALL = 4

    fun score(s: Sample): Score {
        var v = BASE_COMPLETED
        val why = mutableListOf<String>()

        when (s.reason) {
            com.rokidlab.phone.ai.session.TurnEndReason.COMPLETED -> why.add("正常完成")
            com.rokidlab.phone.ai.session.TurnEndReason.INTERRUPTED -> {
                v -= PENALTY_INTERRUPTED; why.add("被中断")
            }
            com.rokidlab.phone.ai.session.TurnEndReason.FAILED -> {
                v -= PENALTY_FAILED; why.add("失败")
            }
            com.rokidlab.phone.ai.session.TurnEndReason.BUDGET_EXHAUSTED,
            com.rokidlab.phone.ai.session.TurnEndReason.BUDGET_TOKEN -> {
                v -= PENALTY_BUDGET; why.add("预算触顶")
            }
            com.rokidlab.phone.ai.session.TurnEndReason.MAX_TOKENS -> {
                v -= PENALTY_MAX_TOKENS; why.add("输出被截断")
            }
        }
        if (s.hadFailedTool) {
            v -= PENALTY_TOOL_FAILURE; why.add("工具失败")
        }
        if (s.userRegenerated) {
            v -= PENALTY_REGENERATED; why.add("用户重生成")
        }
        // 模型调用轮数：拿不到 usage 时 modelCalls 仍是我们自己的事实，可放心用。
        val extraCalls = (s.modelCalls - FREE_MODEL_CALLS).coerceAtLeast(0)
        if (extraCalls > 0) {
            v -= extraCalls * PENALTY_PER_EXTRA_CALL
            why.add("多轮打转 x$extraCalls")
        }
        // 缓存命中率：只有 usageSeen 才算（不知道不猜）。高命中是健康信号，给小加分。
        if (s.usageSeen && s.promptTokens > 0) {
            val hitRate = s.cacheHitTokens.toDouble() / s.promptTokens
            if (hitRate >= 0.5) {
                v = (v + 3).coerceAtMost(100)
                why.add("缓存命中 ${(hitRate * 100).toInt()}%")
            }
        }
        return Score(v.coerceIn(0, 100), why)
    }

    /** 做法签名 → 存储 key 的安全化（纯函数，单测锁住稳定性）。与 [AssetVersionStore.sanitize] 同纪律。 */
    internal fun sanitizeSig(signature: String): String =
        signature.trim().take(128).map { c ->
            if (c.isLetterOrDigit() || c in "-_.@→") c else '_'
        }.joinToString("")

    /** 晋级判据：候选是否可以在验证样本上替换基线。纯函数。 */
    data class Verdict(
        val promote: Boolean,
        val delta: Int,
        val reason: String,
    )

    /**
     * 对照门禁：候选在**同一批**样本上的均分必须显著高于基线才晋级。
     *
     * @param candidate 候选资产的逐样本质量分
     * @param baseline  当前资产的逐样本质量分（同批样本、同序）
     * @param minSamples 样本太少不判（防小样本噪声把烂改动放进来）
     * @param minDelta   最小提升分差（防 1 分的偶然波动触发晋级）
     * @param maxRegressions 允许的最多"单样本倒退"数；超过即否决（防平均变好但个别场景崩掉）
     */
    fun promotionVerdict(
        candidate: List<Int>,
        baseline: List<Int>,
        minSamples: Int = 5,
        minDelta: Int = 3,
        maxRegressions: Int = 1,
    ): Verdict {
        if (candidate.size != baseline.size) {
            return Verdict(false, 0, "样本数不一致（候选 ${candidate.size} / 基线 ${baseline.size}）")
        }
        if (candidate.size < minSamples) {
            return Verdict(false, 0, "样本不足 ${minSamples}（当前 ${candidate.size}）")
        }
        val candAvg = candidate.sum().toDouble() / candidate.size
        val baseAvg = baseline.sum().toDouble() / baseline.size
        val delta = (candAvg - baseAvg).toInt()
        if (delta < minDelta) {
            return Verdict(false, delta, "提升不足 $minDelta（实际 $delta）")
        }
        val regressions = candidate.zip(baseline).count { (c, b) -> c < b }
        if (regressions > maxRegressions) {
            return Verdict(false, delta, "倒退样本过多（$regressions 个 > $maxRegressions）")
        }
        return Verdict(true, delta, "晋级（+${delta} 分，倒退 $regressions）")
    }
}
