package com.rokidlab.rokidlink

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Lab 回复播完后的收尾决策（AiTakeoverCoordinator.postReplyDecision）。
 *
 * 背景：2026-11-17 用户报告——关闭连续对话后，回复播完助手页常驻、不自动退出也不息屏
 *（旧实现「开关关 → 直接 return」，什么都不做）。终版：开关关 → 空闲退出
 *（推 MARKER_REPLY_IDLE_EXIT，手机端下发官方 control_screen=off：exitAI + 息屏）。
 */
class AiTakeoverPostReplyDecisionTest {

    @Test
    fun `连续对话开 播完走自动续听`() {
        assertEquals(AiTakeoverCoordinator.DECISION_CONTINUE, AiTakeoverCoordinator.postReplyDecision(true))
    }

    @Test
    fun `连续对话关 播完走空闲退出息屏`() {
        assertEquals(AiTakeoverCoordinator.DECISION_IDLE_EXIT, AiTakeoverCoordinator.postReplyDecision(false))
    }

    @Test
    fun `两种决策取值不冲突`() {
        assertEquals(true, AiTakeoverCoordinator.DECISION_CONTINUE != AiTakeoverCoordinator.DECISION_IDLE_EXIT)
    }
}
