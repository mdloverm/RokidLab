package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.approval.ApprovalGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 手机端确认通道（[PhoneToolConfirmChannel]）的**纯 JVM 可测部分**回归测试。
 *
 * ## 为什么只能测这一小块
 * 这个通道真正的行为（拉 `Activity`、等 `CountDownLatch`、读链路/悬浮窗状态）必须要有真实
 * 的 `Context` 与主线程消息循环，本项目单测**没有** Robolectric（`build.gradle.kts` 只有
 * `unitTests.isReturnDefaultValues = true` + 真实 `org.json`）。因此这里只锁两件事：
 *  1. **审计标识**：两条通道的 `channelId` 必须不同（否则日志里分不清"问到谁了"，
 *     而"这次到底问的是眼镜还是手机"正是排查确认链路的第一个问题）；
 *  2. **未初始化时的诚实**：`isAvailable()` / `confirm()` 必须返回 false，**绝不假装问过**。
 *
 * ★ 第 2 条不是形式主义：如果未注入 Context 时 `confirm()` 返回 true，闸门会认为
 * "用户同意了"，于是一个需要确认的动作被**静默执行** —— 而用户什么都没看到。
 * 那是比"拒绝"坏得多的一种失败（用户以为没人问、系统以为问过了）。
 *
 * ⚠️ 通道**选择**逻辑（App 前台时手机优先，否则眼镜优先、手机兜底）不在这里测 —— 它在
 * [com.rokidlab.phone.ai.approval.ApprovalGate.resolveAsk] 里，用例是
 * `ApprovalGateTest.F9` / `F10` / `F11`。这里不重复造一份"通道选择"的假实现。
 */
class PhoneToolConfirmChannelTest {

    @Test
    fun `通道标识与眼镜通道不同 便于日志归因`() {
        assertEquals("phone", PhoneToolConfirmChannel.channelId)
        assertEquals("glass", GlassToolConfirmChannel.global.channelId)
        assertNotEquals(
            "两个通道的 channelId 若相同，审计日志里就无法区分「问到谁了」",
            GlassToolConfirmChannel.global.channelId,
            PhoneToolConfirmChannel.channelId,
        )
    }

    @Test
    fun `未注入 Context 时如实报不可用 不假装能拉起界面`() {
        // 单测环境从不调 init()，appContext 恒为 null ⇒ 必须走"不可用"分支。
        // 若这里返回 true，闸门会把一个注定拉不起来的通道当成可用，白等 40s 才超时。
        assertFalse(PhoneToolConfirmChannel.isAvailable())
    }

    @Test
    fun `未注入 Context 时 confirm 返回 false 不假装问过`() {
        // ★ 安全关键：返回 true = "用户同意了"。未初始化时必须 false，
        // 让闸门按「问不到」处理（再由工具声明的 ToolConfirmPolicy 分流），
        // 而不是让一个需要点头的动作被静默执行。
        assertFalse(PhoneToolConfirmChannel.confirm("send_sms", "发送短信给 10086"))
    }

    @Test
    fun `未注入 Context 时 confirmOutcome 报 NOT_ANSWERED 而非 CANCELLED`() {
        // ★ 区分「用户取消了」与「没问到」是审批链的安全底线：
        // 误报 CANCELLED 会让不该拒的工具被拒；误报 ALLOWED 会让副作用静默执行。
        assertEquals(
            ApprovalGate.ConfirmOutcome.NOT_ANSWERED,
            PhoneToolConfirmChannel.confirmOutcome("send_sms", "发送短信给 10086", 40_000L),
        )
    }

    @Test
    fun `眼镜提示只用短工具名 不念 wire name 也不铺屏`() {
        // 2026-12-04：眼镜确认曾把完整命令原文铺满小屏（ShellStageGuard 把
        // reviewSummary 拼进 prompt）。现在眼镜端只下发一句「执行「X」」，
        // 这里锁住那句话里的 X：必须有显示名、不能是 wire name、且长度封顶。
        assertEquals(
            "删除文件",
            GlassToolConfirmChannel.global.glassesLabel("delete_file", "删除文件"),
        )
        assertNull(
            "查不到显示名时 displayNameOf 原样返回 wire name，不该念出来",
            GlassToolConfirmChannel.global.glassesLabel("mcp__abc__do_thing", "mcp__abc__do_thing"),
        )
        assertNull(
            "null 显示名走兜底",
            GlassToolConfirmChannel.global.glassesLabel("run_shell", null),
        )
        assertEquals(
            "长显示名必须截断，否则又会在眼镜小屏铺开",
            20,
            GlassToolConfirmChannel.global.glassesLabel("x", "一个".repeat(30))?.length,
        )
    }

    @Test
    fun `abortAll 在无等待者时是幂等的空操作`() {
        // 连接流程重启 / 被切到后台时会无差别调用它，不能因为"没有等待者"抛异常，
        // 也不能把通道状态改成别的（它只该清空等待者，不该影响可用性判定）
        PhoneToolConfirmChannel.abortAll()
        PhoneToolConfirmChannel.abortAll()
        assertFalse("abortAll 不该把通道变成「可用」", PhoneToolConfirmChannel.isAvailable())
    }

    // ── 眼镜手势应答手机通道（2026-12-11）──

    @Test
    fun `无手机确认挂起时 眼镜手势应答返回false不误触发`() {
        // 安全边界：平时（没有确认窗口）用户的点头/摇头绝不能被当成"批准了某个副作用"。
        // 单测环境从未 confirm()（无 Context），pending 恒空 ⇒ 手势必须被判为"无效果"。
        PhoneToolConfirmChannel.abortAll()
        assertFalse("无挂起确认时 approvalPending 必须为 false", PhoneToolConfirmChannel.approvalPending())
        assertFalse("无挂起确认时点头不得认领", PhoneToolConfirmChannel.resolveByMotion(true))
        assertFalse("无挂起确认时摇头不得认领", PhoneToolConfirmChannel.resolveByMotion(false))
    }

    // ── P1 ask_user 眼镜作答（2026-12-04）──

    @Test
    fun `眼镜选择题点头选A摇头选B`() {
        val options = "牛肉面" to "轻食沙拉"
        assertEquals("点头=A", "牛肉面", AskUserChannel.choiceLabel(options, true))
        assertEquals("摇头=B", "轻食沙拉", AskUserChannel.choiceLabel(options, false))
    }

    @Test
    fun `眼镜选择题无映射时返回null不猜答案`() {
        assertNull("无映射不得臆测选项", AskUserChannel.choiceLabel(null, true))
        assertNull("无映射不得臆测选项", AskUserChannel.choiceLabel(null, false))
    }

    @Test
    fun `眼镜选择题文案截断防止小屏铺屏`() {
        assertEquals("短文案原样", "中午吃什么", AskUserChannel.glassesLabel("  中午吃什么  "))
        assertEquals(
            "长选项必须截断到 20 字，否则又铺满眼镜小屏",
            AskUserChannel.MAX_GLASSES_CHOICE_CHARS,
            AskUserChannel.glassesLabel("一个".repeat(30)).length,
        )
    }
}
