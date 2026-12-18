package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.glasses.CxrLHiRokidSession
import com.rokidlab.phone.glasses.GlassesProcessBridge
import com.rokidlab.phone.store.ChatStateHolder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 计划模式 ↔ 眼镜过程卡桥（2026-12-17 改造：**并入过程时间线，不再单开 ink 卡片页**）。
 *
 * ## 为什么推翻 ink 方案
 * 旧实现（`PlanCardBridge` + `apps/plan-card/index.ink`）会另起 `AiuiLinkActivity` 独立页面：
 * ① 独立 Activity + WebView 常驻费电；② 抢官方助手的语音输入焦点（计划模式下官方助手
 * 本就会引导用户语音输入）；③ 过程卡自 2026-12-11 起已与确认交互合一（AWAITING_CONFIRM
 * 暗绿卡 + 手势/按键应答），再开一张卡是重复造面。现在全部改为**过程卡的两种形态**：
 *  - 单行：进/退计划模式、「待批准」之类的状态行；
 *  - 多行清单：`update_plan` 的计划步骤（[GlassesProcessBridge.encodePlanLines]），
 *    条数超过 5 行由眼镜端自动滚动（节奏见 `ProcessTimelineController`）。
 *
 * ## 交互链路（全部复用既有通道，零新增协议）
 *  - 计划生成中：`AiMainLoopRunner` 发 `AgentStep.plan` → `GlassesProcessBridge.forward`
 *    （PLAN 自本次起放行）→ 眼镜多行帧（同 key `plan:auto` 原地覆盖）。
 *  - 一轮结束（`LabApplication` onFinish 钩子 [onTurnFinished]）：计划模式中且计划已落盘 →
 *    投 `AWAITING_CONFIRM` 帧（清单 + `[点头]批准  [摇头]放弃`）→
 *    [GlassToolConfirmChannel.confirmPlan] 复用 TTS/IMU 手势租约/30s 窗口/按键应答。
 *      * 允许 → [performApprove]：退模式 + TTS「已批准，开始执行」+ 注入「按计划执行」继续跑；
 *      * 放弃（摇头/双击/长按）→ [performDiscard]：退模式 + TTS「已放弃计划，退出计划模式」；
 *      * 超时（眼镜 30s / 手机 35s）≠ 放弃 → 回常驻帧「执行计划 · 待批准」（清单继续可滚），
 *        用户可再点头/语音/手机横幅批准。
 *  - 语音指令（[com.rokidlab.phone.domain.AiConversationService.dispatchGlassesAsrText]）：
 *    「批准执行/执行计划」→ [onVoiceApprove]、「放弃计划」→ [onVoiceDiscard]。
 *
 * 状态源：`ChatStateHolder`（模式位/生成中）+ `AgentTaskStore.readCard`（计划清单）。
 * 眼镜离线 / 旧版（无 PROCESS_TIMELINE Cap）一律静默降级：过程桥自身门禁兜底，
 * 手机横幅始终可用。
 */
object PlanModeGlassesBridge {

    private const val TAG = "PlanGlasses"

    /** 待批准帧的覆盖键（AWAITING_CONFIRM 与常驻「待批准」共用，原地覆盖不闪） */
    private const val KEY_AWAIT = "plan:await"

    /** 计划模式状态行（进模式 / 退出提示）的覆盖键 */
    private const val KEY_MODE = "plan:mode"

    /** 计划批准确认等待上限（手机侧 > 眼镜端 30s 窗口，让眼镜超时回执先到） */
    private const val PLAN_CONFIRM_WAIT_MS = 35_000L

    /** 批准/放弃动作防抖窗口（语音+手势可能同时到达） */
    private const val ACTION_DEBOUNCE_MS = 1_500L

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "plan-glasses").apply { isDaemon = true }
    }

    /** 动作互斥（防抖用时间戳 + 原子位双保险） */
    private val acting = AtomicBoolean(false)
    @Volatile private var lastActionAt = 0L

    /**
     * 已提示过确认的计划版本（[AgentTaskStore.TaskCard.updatedAt]）：
     * 同一份计划只在落盘后的第一轮结束时弹一次确认，之后回到「待批准」常驻帧不再打扰；
     * 退出/重进计划模式清零。
     */
    @Volatile private var promptedPlanAt = 0L

    /** 批准流程中：抑制 [onPlanModeChanged] (false) 投「已退出计划模式」瞬态帧 */
    @Volatile private var exitingForApprove = false

    private fun session(): CxrLHiRokidSession? =
        GlassToolConfirmChannel.global.liveSession()
            ?: runCatching { GlassToolConfirmChannel.appSessionProvider?.invoke() }.getOrNull()

    // ──────────────────────────────────────────────
    //  计划模式位变化 / 计划落盘
    // ──────────────────────────────────────────────

    /** 计划模式位变化（[ChatStateHolder.setSessionPlanMode] 调用，主线程） */
    @JvmStatic
    fun onPlanModeChanged(enabled: Boolean) {
        promptedPlanAt = 0L
        if (!enabled) {
            // 退出：撤掉任何等待中的计划确认（不当作"用户放弃"）
            GlassToolConfirmChannel.global.dismissPlanConfirm()
            if (exitingForApprove) return
            worker.execute {
                val c = ctx() ?: return@execute
                // 瞬态提示：投帧后立刻发 done，眼镜端展示 3s 自动收起
                GlassesProcessBridge.showPlanFrame(
                    key = KEY_MODE,
                    label = c.getString(R.string.glasses_plan_label_execute),
                    detail = c.getString(R.string.glasses_plan_detail_exited),
                    state = AgentStep.State.OK.name,
                    lines = "",
                    dismissDelayMs = 0L,
                )
            }
            return
        }
        // 进入计划模式：过程卡单行「计划模式 · 请说出你的任务」（已有计划则带清单）
        // ⚠️ 文案必须是「等你说任务」的等待态，不能是「只读调研中」——后者会被读成
        //    已经开跑了却不动（真机 15:52 用户反馈「任务计划卡住」）。
        worker.execute {
            val c = ctx() ?: return@execute
            val lines = AgentTaskStore.readCard(c, com.rokidlab.phone.store.ChatStateHolder.currentSessionId)
                ?.let { linesOfCard(c, it) }.orEmpty()
            GlassesProcessBridge.showPlanFrame(
                key = KEY_MODE,
                label = c.getString(R.string.glasses_plan_label_mode),
                detail = c.getString(R.string.glasses_plan_detail_await_task),
                state = AgentStep.State.RUNNING.name,
                lines = lines,
            )
        }
    }

    /**
     * 计划模式的眼镜语音回执（2026-12-17 修「开启后眼镜不进入等待语音」）：
     * **文字帧 + 终态播报成对下发**，缺一不可。
     *
     * - 文字帧（[CxrLHiRokidSession.sendGlassReplyText] → `TTS_Result` 带 Lab 标记）：
     *   眼镜官方对话框靠它显示正文 —— 只发 `tts_play` 只有声音没文字（真机 15:52 实证）；
     * - 播报（`tts_play`，`isFinal=true`）：播完眼镜端才请求续听
     *   （上行 [LinkProtocol.MARKER_CONTINUE_DIALOG] → 手机下发 `TTS_AudioFinished`
     *   → 官方 `startNewTalk` 重开拾音），用户无需再喊唤醒词，直接说任务即可。
     *
     * 旧实现只 `sendTtsToGlass(isFinal=false)`：无可视正文、播完也不重开麦，
     * 于是「开启计划模式」之后用户接着说任务没人听，过程卡停在原地像卡死。
     */
    @JvmStatic
    fun replyOnGlasses(s: CxrLHiRokidSession, text: String) {
        s.sendGlassReplyText(text)
        s.sendTtsToGlass(text, isFinal = true)
    }

    /**
     * ⚠️ 计划落盘时不再单独投帧：本轮进行中由 `GlassesProcessBridge.forward(PLAN)` 逐帧
     * 覆盖显示（两路同时投帧会打架），一轮结束后由 [onTurnFinished] 统一投待批准状态。
     */

    // ──────────────────────────────────────────────
    //  轮次结束 → 待批准
    // ──────────────────────────────────────────────

    /**
     * 一轮结束（`LabApplication` onFinish 钩子，紧跟 `GlassesProcessBridge.finish` 之后调用）。
     *
     * 失败/被打断（failed=true）：不弹批准（本轮调研没跑完），只撤掉遗留的待确认。
     * 成功且在计划模式：计划有更新 → 弹批准确认；同一份计划已提示过 → 只刷新常驻「待批准」帧。
     */
    @JvmStatic
    fun onTurnFinished(failed: Boolean) {
        if (failed) {
            GlassToolConfirmChannel.global.dismissPlanConfirm()
            return
        }
        if (!ChatStateHolder.currentSessionPlanMode()) return
        val s = session() ?: return
        worker.execute {
            try {
                val c = s.appContext
                if (!ChatStateHolder.currentSessionPlanMode()) return@execute
                val card = AgentTaskStore.readCard(c, com.rokidlab.phone.store.ChatStateHolder.currentSessionId)
                    ?: return@execute
                if (card.steps.isEmpty()) return@execute
                if (card.updatedAt > promptedPlanAt) {
                    promptedPlanAt = card.updatedAt
                    promptApproval(s, card)
                } else {
                    showWaitingFrame(c, card)
                }
            } catch (e: Exception) {
                Log.w(TAG, "onTurnFinished failed: ${e.message}")
            }
        }
    }

    /**
     * 弹批准确认（阻塞在 worker 线程，最长 35s）：
     * AWAITING_CONFIRM 过程帧（清单 + 提示行）→ 确认通道（TTS/手势/按键）→ 三分支处理。
     */
    private fun promptApproval(s: CxrLHiRokidSession, card: AgentTaskStore.TaskCard) {
        val c = s.appContext
        val label = c.getString(R.string.glasses_plan_label_execute)
        val lines = linesOfCard(c, card)
        Log.i(TAG, "promptApproval: steps=${card.steps.size} updatedAt=${card.updatedAt}")
        GlassesProcessBridge.showPlanFrame(
            key = KEY_AWAIT,
            label = label,
            detail = c.getString(R.string.glasses_plan_detail_waiting),
            state = AgentStep.State.AWAITING_CONFIRM.name,
            lines = lines,
            hint = c.getString(R.string.glasses_plan_hint_confirm),
        )
        val summary = c.getString(R.string.glasses_plan_confirm_summary)
        val outcome = GlassToolConfirmChannel.global.confirmPlan(
            prompt = summary,
            maxWaitMs = PLAN_CONFIRM_WAIT_MS,
            glassSummary = summary,
        )
        Log.i(TAG, "promptApproval outcome: allowed=${outcome.allowed} cancelled=${outcome.cancelled} aborted=${outcome.aborted}")
        if (outcome.aborted) return
        if (outcome.allowed) {
            performApprove(s)
            return
        }
        if (outcome.cancelled) {
            performDiscard(s)
            return
        }
        // 超时 / 通道不可用：不放弃，回到常驻「待批准」帧（清单继续可滚）
        showWaitingFrame(c, card)
    }

    /** 常驻待批准帧（单行详情「待批准」+ 多行清单，无模态、无 TTS） */
    private fun showWaitingFrame(c: Context, card: AgentTaskStore.TaskCard) {
        GlassesProcessBridge.showPlanFrame(
            key = KEY_AWAIT,
            label = c.getString(R.string.glasses_plan_label_execute),
            detail = c.getString(R.string.glasses_plan_detail_waiting),
            state = AgentStep.State.RUNNING.name,
            lines = linesOfCard(c, card),
        )
    }

    // ──────────────────────────────────────────────
    //  语音 / 程序化入口
    // ──────────────────────────────────────────────

    /**
     * 新回合开始（`AiConversationService.sendAiTextMessage` 抢占代际后调用）：
     * 有等待中的计划确认则中性撤销 —— 否则 CONFIRM 显示闸门会一直压着新一轮的过程帧。
     */
    @JvmStatic
    fun onNewTurnStarting() {
        GlassToolConfirmChannel.global.dismissPlanConfirm()
    }

    /**
     * 语音「批准执行 / 执行计划」。有等待中的确认 → 程序化应答（走同一结果分支）；
     * 没有 → 直接走批准（须计划已生成且当前没在生成）。
     */
    @JvmStatic
    fun onVoiceApprove(s: CxrLHiRokidSession) {
        if (!ChatStateHolder.currentSessionPlanMode()) return
        if (GlassToolConfirmChannel.global.hasPendingPlanConfirm()) {
            Log.i(TAG, "onVoiceApprove: resolve pending confirm")
            GlassToolConfirmChannel.global.resolvePlanConfirm(true)
            return
        }
        val c = s.appContext
        if (!planReady(c)) {
            replyOnGlasses(s, c.getString(R.string.glasses_plan_tts_not_ready))
            return
        }
        if (ChatStateHolder.isGenerating()) {
            replyOnGlasses(s, c.getString(R.string.glasses_plan_tts_busy))
            return
        }
        worker.execute { performApprove(s) }
    }

    /** 语音「放弃计划 / 放弃执行」 */
    @JvmStatic
    fun onVoiceDiscard(s: CxrLHiRokidSession) {
        if (!ChatStateHolder.currentSessionPlanMode()) return
        if (GlassToolConfirmChannel.global.hasPendingPlanConfirm()) {
            Log.i(TAG, "onVoiceDiscard: resolve pending confirm")
            GlassToolConfirmChannel.global.resolvePlanConfirm(false)
            return
        }
        worker.execute { performDiscard(s) }
    }

    // ──────────────────────────────────────────────
    //  动作
    // ──────────────────────────────────────────────

    /** 批准：退模式 + TTS + 注入「按计划执行」继续跑（与手机横幅同语义） */
    private fun performApprove(s: CxrLHiRokidSession) {
        if (!tryEnterAction()) return
        try {
            val c = s.appContext
            if (!ChatStateHolder.currentSessionPlanMode()) return
            if (!planReady(c)) {
                replyOnGlasses(s, c.getString(R.string.glasses_plan_tts_not_ready))
                return
            }
            if (ChatStateHolder.isGenerating()) {
                replyOnGlasses(s, c.getString(R.string.glasses_plan_tts_busy))
                return
            }
            val sid = ChatStateHolder.currentSessionId
            exitingForApprove = true
            try {
                ChatStateHolder.setSessionPlanMode(sid, false)
            } finally {
                exitingForApprove = false
            }
            // ⚠️ 这一句保持 isFinal=false：紧接着就会派发新一轮（新轮自己会走
            // TTS_Result/tts_play 收尾）；若这里 isFinal=true，播完触发的续听会与
            // 新轮的下行序列抢链路（startNewTalk 打断正在进行的轮次）。
            s.sendTtsToGlass(c.getString(R.string.glasses_plan_tts_approved))
            val prompt = c.getString(R.string.chat_plan_mode_approve_prompt)
            s.aiConversation.pushGlassesUserText(prompt)
            // sendAiTextMessage 会阻塞到整轮生成结束 —— 放到独立线程，别堵住 worker 队列
            // （否则后续 onTurnFinished / onNewTurnStarting 全部排队到这一轮结束）
            Thread({ s.sendAiTextMessage(prompt) }, "plan-approve-turn").apply {
                isDaemon = true
            }.start()
            Log.i(TAG, "approve: plan mode off, prompt dispatched")
        } catch (e: Exception) {
            Log.w(TAG, "approve failed: ${e.message}")
        }
    }

    /** 放弃：退模式 + TTS（眼镜端由 onPlanModeChanged(false) 投瞬态提示帧并 3s 收起） */
    private fun performDiscard(s: CxrLHiRokidSession) {
        if (!tryEnterAction()) return
        try {
            if (!ChatStateHolder.currentSessionPlanMode()) return
            val sid = ChatStateHolder.currentSessionId
            ChatStateHolder.setSessionPlanMode(sid, false)
            replyOnGlasses(s, s.appContext.getString(R.string.glasses_plan_tts_discarded))
            Log.i(TAG, "discard: plan mode off")
        } catch (e: Exception) {
            Log.w(TAG, "discard failed: ${e.message}")
        }
    }

    private fun tryEnterAction(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastActionAt < ACTION_DEBOUNCE_MS) {
            Log.i(TAG, "action debounced (${now - lastActionAt}ms)")
            return false
        }
        if (!acting.compareAndSet(false, true)) return false
        lastActionAt = now
        // 动作本身很快（置位/退模式/TTS/派发），不长期占 acting；留 1.5s 防抖由时间戳兜
        acting.set(false)
        return true
    }

    // ──────────────────────────────────────────────
    //  工具
    // ──────────────────────────────────────────────

    private fun ctx(): Context? = session()?.appContext

    private fun planReady(c: Context): Boolean =
        runCatching {
            AgentTaskStore.readCard(c, com.rokidlab.phone.store.ChatStateHolder.currentSessionId)
                ?.steps?.isNotEmpty() == true
        }.getOrDefault(false)

    /**
     * 计划卡片 → 多行清单载荷（与 `update_plan` 同一编码：`状态|标题`）。
     * 超过可见上限（[AgentStep.MAX_PLAN_STEPS_VISIBLE]）时补一行「还有 N 步未显示」占位。
     */
    private fun linesOfCard(c: Context, card: AgentTaskStore.TaskCard): String {
        val all = card.steps
        if (all.isEmpty()) return ""
        val visible = all.take(AgentStep.MAX_PLAN_STEPS_VISIBLE).map { (title, mark) ->
            AgentPlan.PlanStep(
                title = title,
                status = when (mark) {
                    "\u2713" -> "done"
                    "\u2192" -> "in_progress"
                    else -> "pending"
                },
            )
        }.toMutableList()
        val hidden = all.size - visible.size
        if (hidden > 0) {
            visible.add(
                AgentPlan.PlanStep(
                    title = String.format(c.getString(R.string.trace_plan_hidden_steps), hidden, all.size),
                    status = "pending",
                ),
            )
        }
        return GlassesProcessBridge.encodePlanLines(visible)
    }
}
