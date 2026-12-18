package com.rokidlab.phone.ai.session

import com.rokidlab.phone.ai.GroupToolScope

/**
 * **本轮会话上下文**（阶段四 4a-2，2026-12-01）。
 *
 * 北极星（2026-12-01 拍板）：agent 内核与渲染面解耦（4a-1 的 [AgentTurnSurface]
 * 收敛了**输出**侧）；本类收敛**输入**侧 —— 内核原本从全局单例
 * `store.ChatStateHolder` 读「本轮属于哪个会话 / 哪个分组」：
 *
 *  - `currentSessionId`：inbox 排队键 / 插话消费 / 重复调用检测隔离键 ×7 处；
 *  - `currentGroupToolScope` / `currentGroupDisabledSkills`：装配侧与工具执行侧
 *    的分组收窄 ×3 处 + 两个子代理各 1 处；
 *  - `combineGroupPrompt`：入口的分组+会话提示词合并 ×1 处。
 *
 * 这些读点在 UI 泳道读的是「当前 UI 会话」——正确；但 headless 泳道（4a-3 的
 * HeadlessAgentRunner，无 UI 会话）没有「当前会话」可言，读全局单例会把
 * headless 轮的排队/隔离/收窄错挂到 UI 会话上。调用方注入本上下文后，内核
 * 读点一律改经**本轮上下文解析**；不传（null）时回退全局单例 —— UI 泳道
 * 行为逐字不变。
 *
 * ## 范围边界（4a-2 刻意不做）
 *
 * 事件流（`AgentSessionManager`）仍是**单例绑定**会话：本轮上下文不重绑事件流。
 * 现行 headless 路径（`TimerScheduler.requestAgentReply`）`recordHistory=false`
 * —— 不 beginTurn、历史不注入、事件流零写入，所以不需要绑。独立会话的事件流
 * 归属（headless 对话要有多轮记忆）留到 4a-3，由 Runner 按其会话策略决策
 * （bind/restore 需要独占保证，UI 会话切换门禁 `blockedByGenerating` 只看
 * UI 泳道的 generating 标志，headless 轮不拦它，直接换绑有写穿风险）。
 *
 * 纯 JVM：只有数据与纯函数，不碰 Android API —— 可单测。
 */
class AgentTurnContext(

    /**
     * 本轮绑定的会话 id：inbox 排队 / 插话提升 / 重复调用检测 等「本轮归属」的键。
     * headless 调用方自拟（如 `headless-<task>`）；不要求存在于 `ChatStateHolder`
     * 的会话索引里 —— 它只是隔离键，不是 UI 会话。
     */
    val sessionId: String,

    /**
     * 本轮分组的工具收窄范围（null = 无收窄）。语义与
     * `ChatStateHolder.currentGroupToolScope()` 同一份数据（[GroupToolScope]），
     * 装配侧（ToolRegistry 的 groupScope）与执行侧（SkillRegistry 排除表 /
     * 子代理 Schema 收窄）从本轮上下文取，不再读全局单例。
     */
    val groupToolScope: GroupToolScope? = null,

    /** 本轮分组排除的技能名集合（空集 = 不收窄） */
    val groupDisabledSkills: Set<String> = emptySet(),

    /** 本轮分组人设（null = 没设）。与调用方的 sessionPrompt 在入口合并（见 [combinePrompts]） */
    val groupPrompt: String? = null,

    /**
     * **本轮是否处于计划模式**（只读期，2026-12-16 v12）：装配侧（工具面收窄 / 提示词段）
     * 与执行侧（`PlanModeGuard`）同吃这一位 —— 轮首冻结，整轮不变。
     *
     * headless 轮默认 false（自主任务没有"计划模式"这个会话状态）；UI 泳道传 null 上下文时
     * 由 `turnPlanMode(null)` 回退 `ChatStateHolder.currentSessionPlanMode()`。
     */
    val planMode: Boolean = false,
) {
    companion object {

        /**
         * 分组提示词 + 会话提示词**合并**成一条追加段（分组在前、会话在后）。
         *
         * 原实现内嵌在 `ChatStateHolder.combineGroupPrompt`（读全局单例的当前分组）；
         * 下沉为纯函数后两侧共用同一合并点：
         *  - UI 泳道：`ChatStateHolder.combineGroupPrompt` 委托到这里（分组取当前会话的）；
         *  - headless 泳道：入口直接用 [AgentTurnContext.groupPrompt] 合并。
         *
         * 逻辑与原实现逐字一致：group 侧不做 trim（`currentGroupPrompt()` 已保证
         * 非 blank）、session 侧 trim 后判 blank。
         */
        fun combinePrompts(groupPrompt: String?, sessionPrompt: String?): String? {
            val g = groupPrompt?.takeIf { it.isNotBlank() }
            val s = sessionPrompt?.trim()?.takeIf { it.isNotBlank() }
            return when {
                g != null && s != null -> "$g\n\n$s"
                g != null -> g
                else -> s
            }
        }
    }
}
