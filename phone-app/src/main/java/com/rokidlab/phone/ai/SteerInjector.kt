package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.session.AgentTurn
import com.rokidlab.phone.ai.session.MessageSource

/**
 * 用户**插话**的落盘组件（2026-11-22，忙时弹窗第三项「插话，不打断」）。
 *
 * ## 链路位置
 *
 * `ChatScreen` 忙时弹窗 → `AiConversationService.interject(text)`（登记回声标记 +
 * `AgentInbox.enqueueStep`，**绝不 bump 代际**）→ 消费点执行本组件的 [persist]：
 *  - **round 顶部**（主循环 `takeStepSteering`）：轮边界逐条落盘；
 *  - **回合落地兜底**（`TurnSettleGuard` settle 块 → `AgentInbox.promoteOrphanSteer`）：
 *    快路轮 / 最终回复段没有 round loop，STEP 残留提升为 TURN 后经 `drainInbox` 走到这里。
 *
 * 落盘形态：一个独立轮（[MessageSource.INTERJECT]）的 [TurnStart] + [UserMessage]。
 * 插话轮没有自己的 assistant 回复 —— 当前生成结束后它保持"未回答"形态，
 * 下一轮 `buildMessages()` 经 `historyForRequest` 自动带上（只排除在飞轮号）。
 *
 * ## 为什么是 object + 依赖经参数注入
 *
 * 落盘动作本身只有一个分支（能落 → 落齐两件事 + 留痕），但它的两个消费点分属
 * 生成线程与 settle 回调，且"记忆开关"是 Android 侧状态 —— 把开关与轮句柄工厂
 * 都收进参数，本类保持**零 Android 依赖**，与 `AgentInbox` 同一套 JVM 单测纪律。
 *
 * trace 文案沿用既有框架行的 hardcoded 中文先例（「任务已中断，进度已保存；…」同款）。
 */
internal object SteerInjector {

    /** 「过程」面板的框架行文案（Kind.FRAMEWORK，同 key 覆盖） */
    private const val TRACE_NOTE = "用户插话已注入：不打断当前回复，下轮一并考虑"

    /** 「过程」框架行的覆盖键前缀（带轮号，多条插话互不覆盖） */
    private const val TRACE_KEY_PREFIX = "interject_"

    /**
     * 把一句插话落盘成独立轮。
     *
     * @param startTurn 轮句柄工厂（生产侧传 `AgentSessionManager.beginTurn(INTERJECT)`；
     *   返回 null = 会话未绑定，视为无法落盘）
     * @param text 插话正文（调用方已 trim 非空）
     * @param enabled 会话记忆开关（关闭 = 不落盘 —— 插话不进事件流，模型自然看不到；
     *   UI 气泡仍上屏，那是对用户的即时反馈，与记忆无关）
     * @param onTrace 「过程」汇聚点（可空；落盘成功才发，失败/跳过不假装注入了）
     * @return 落盘轮号；未落盘（开关关 / 会话未绑定）返回 null
     */
    fun persist(
        startTurn: () -> AgentTurn?,
        text: String,
        enabled: Boolean,
        onTrace: ((AgentStep) -> Unit)? = null,
    ): Int? {
        if (!enabled) return null
        val turn = startTurn() ?: return null
        turn.userMessage(text)
        onTrace?.invoke(AgentStep.framework(TRACE_NOTE, id = "$TRACE_KEY_PREFIX${turn.turn}"))
        return turn.turn
    }
}
