package com.rokidlab.phone.ai

/**
 * 实时执行视图的**头条判定**（纯 JVM，2026-11-22 用户拍板「过程卡片流」方案）。
 *
 * ## 解决什么
 *
 * Agent 跑长任务时，「过程」区块长在消息气泡里 —— 要往上滚才看得见现在跑到哪了。
 * 执行卡（输入栏上方常驻的一条）让用户不滚屏就知道：**正在干什么、等不等你点头、
 * 跑了多久、花了多少 token**。
 *
 * ## 数据源与分工
 *
 * - 步骤序列来自 [ChatStateHolder.liveSteps]（本轮 trace 的实时快照，upsert 即发布）；
 * - 本组件只做**判定**：从（可能十几条的）步骤里折叠出"一句话头条"；
 * - 文案与显示名在 Android 侧映射（[AgentStep.title] 存的是工具**标识符**不是显示名，
 *   且 THINKING/PLAN 的标题恒空 —— 本地化本来就该在 UI 层）。
 *
 * ## 折叠口径（[headline]）
 *
 * 从**最新**往回扫，取第一条仍处于进行中（RUNNING / AWAITING_CONFIRM）的步骤：
 *  - [AgentStep.Kind.TOOL] → [Headline.Tool]（手机端用 `ToolRegistry.displayNameOf` 换显示名）；
 *  - [AgentStep.Kind.PLAN] → [Headline.Plan]（done/total，UI 渲染进度）；
 *  - [AgentStep.Kind.THINKING] → [Headline.Thinking]；
 *  - 其余框架类（FRAMEWORK/SUMMARY/MEMORY/REFLECT）**不抢头条** —— 它们是瞬时的
 *    框架动作，执行卡头条应该稳定指向"主线在干什么"；继续往回扫。
 *  - 全都没有进行中步骤 → `null`（本轮没有可展示的执行状态，卡不显示）。
 */
object LiveExecCard {

    /** 头条类别（文案/显示名映射在 Android 侧） */
    sealed interface Headline {
        /** 工具执行中（[toolName] 是标识符，显示名由 UI 层换算） */
        data class Tool(val toolName: String, val awaitingConfirm: Boolean) : Headline

        /** 计划推进中（done/total 来自 update_plan 的结构化步骤） */
        data class Plan(val done: Int, val total: Int) : Headline

        /** 思考/生成中（THINKING 步骤运行即落到这里 —— 它的标题恒空） */
        object Thinking : Headline
    }

    /** 从步骤序列折叠执行卡头条（口径见类文档）；null = 无进行中步骤，不显示卡 */
    fun headline(steps: List<AgentStep>): Headline? {
        for (step in steps.asReversed()) {
            val pending = step.state == AgentStep.State.RUNNING ||
                step.state == AgentStep.State.AWAITING_CONFIRM
            if (!pending) continue
            val h = when (step.kind) {
                AgentStep.Kind.TOOL ->
                    Headline.Tool(step.title, step.state == AgentStep.State.AWAITING_CONFIRM)
                AgentStep.Kind.PLAN -> {
                    // PlanStep.status 是字符串（"done"/"in_progress"/"pending"，AgentPlan.parseSteps 归一）
                    val done = step.planSteps.count { it.status == "done" }
                    Headline.Plan(done, step.planSteps.size)
                }
                AgentStep.Kind.THINKING -> Headline.Thinking
                // 框架类瞬时动作不抢头条，继续往回扫主线
                else -> null
            }
            if (h != null) return h
        }
        return null
    }
}
