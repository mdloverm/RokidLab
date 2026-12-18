package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.approval.PseudoTools

/**
 * 计划模式（plan mode，2026-12-16 v12）：**只读调研期 + 用户批准后才动手**的会话级模式位。
 *
 * 对标大厂 agent 的 plan mode（先调研出计划、经用户审阅批准再执行）。与既有 `/plan`
 * 斜杠指令的区别：那条只是**提示词级**约定（「暂时不要执行任何工具」），模型不听就没有
 * 任何硬约束；本对象是**硬闸门**的判定核心 —— 装配侧按它把非只读工具从 Schema/菜单里摘掉，
 * 执行侧（`PlanModeGuard`）按同一判据拒绝，两侧同源 ⇒「看不到」与「调不动」不可能分裂。
 *
 * 判据主条：**风险档是否为 [ToolRisk.READ_ONLY]**（伪工具优先，见 [riskOf]）。
 *  - 放行：全部只读真实工具 + 只读伪工具（`update_plan` / `load_skill` /
 *    `load_skill_section` / `list_skills`）—— 调研与出计划所需的能力都在；
 *  - 拒绝：本机副作用与外部副作用工具，以及 `manage_memory` / `install_skill` /
 *    `delete_skill` / `run_code` 这些会改状态的伪工具；
 *  - 未知名：`ToolRiskMap.riskOf` 的保守兜底 = EXTERNAL ⇒ 拒绝（fail-closed）。
 *
 * **例外（2026-12-17 真机反馈）：`ask_user` 虽是只读档，但计划模式明确排除** ——
 * 它会弹全屏选择卡打断用户。只读期的约定是「不打扰」：模型自己做合理假设出计划，
 * 假设写进步骤里，用户审计划时一并纠正；批量提问发生在批准执行之后。
 *
 * 新增工具只要在 `ToolEntry.risk` 或 [PseudoTools] 里**正确登记风险档**，就自动归位，
 * 无需回来改这里 —— 与分组预设（`GroupToolPresets`）同一条纪律。
 */
object PlanMode {

    /**
     * 工具风险档（伪工具优先，未知名字走 [ToolRiskMap.riskOf] 的最保守兜底）。
     *
     * ⚠️ 与 `ApprovalGate.riskOf` 逐字同义（那里也是先问 [PseudoTools] 再问 `ToolRiskMap`）——
     * 装配侧（纯 JVM，不想依赖 approval 包里的 Android 日志）自己算一遍，
     * 单测 `PlanModeTest.与审批风险表同源` 锁住两者对全量工具名等价。
     */
    fun riskOf(name: String): ToolRisk = PseudoTools.riskOf(name) ?: ToolRiskMap.riskOf(name)

    /**
     * 计划模式下该工具是否放行：只读档**且不是 ask_user**。
     *
     * ask_user 风险档是 READ_ONLY（弹卡本身不改状态），但它在计划模式被明确排除：
     * 只读期弹全屏问题卡打断用户，正是 2026-12-17 真机反馈「都没批准执行，
     * 为啥还一直问我」的根源 —— 计划模式的体验契约是「安静调研、一次出计划」，
     * 提问权留给用户审计划那一步。装配侧与执行侧（[com.rokidlab.phone.ai.approval.PlanModeGuard]）
     * 都吃这一条，两侧同源。
     */
    fun allows(name: String): Boolean =
        name != com.rokidlab.phone.ai.AskUser.TOOL_NAME && riskOf(name) == ToolRisk.READ_ONLY

    /**
     * 计划模式的系统提示词段（模型视角）。
     *
     * 由 `AiTurnPreparation` 经 `OpenAiService.buildContextTailMessage(planModeNote = …)`
     * 追加在**上下文尾消息**（历史之后、本轮输入之前），不放进逐字节稳定的 system 头部：
     * 模式开关是会切的（每切一次就废掉一次缓存前缀），而尾消息本来就逐轮变化 ——
     * 与 P0 缓存纪律一致。写的是「为什么被拒 + 该怎么做 + 怎么退出」，避免模型把
     * 闸门拒绝当成工具故障而反复重试。
     */
    val SYSTEM_SECTION: String = buildString {
        append("【计划模式（只读期）】\n")
        append("你当前处于「计划模式」：这一阶段只允许只读调研与制定计划。")
        append("任何会改变设备、文件、网络外部状态或长期记忆的工具，系统都会直接拒绝——")
        append("被拒不是工具坏了，不要换个工具名重试，也不要声称已经执行。\n")
        append("流程：\n")
        append("1. 先用只读工具把情况查清楚（读文件、搜索网页、查看设备/应用状态、加载技能文档等）；\n")
        append("2. 用 update_plan 列出 2~6 条可执行的步骤（每条一句话、可验证）；\n")
        append("3. 把计划和关键取舍简要告诉用户，请用户审阅。\n")
        append("   ★ 计划模式里不要调用 ask_user，也不要用文字向用户提问（系统已禁用问询工具）：")
        append("信息不足就基于最合理的假设出计划，并把每条假设写进对应步骤的说明里，")
        append("用户审阅计划时会一并纠正——提问和拍板都发生在批准执行之后；\n")
        append("4. 用户批准前不要尝试任何写操作。用户若直接要求执行，告诉用户当前是计划模式，")
        append("在输入框上方横幅点「批准执行」或「退出」后再继续。")
    }
}
