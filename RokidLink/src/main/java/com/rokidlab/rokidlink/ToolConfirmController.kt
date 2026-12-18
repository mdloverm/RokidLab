package com.rokidlab.rokidlink

import android.util.Log
import com.rokid.cxr.Caps

/**
 * KeyButtonService 的工具确认窗口控制器（v3.9 拆分自 KeyButtonService）。
 *
 * 手机端副作用工具（delete_file 等）执行前的用户确认交互：
 * 悬浮层显示操作摘要 + TTS 播报，点头 = 允许、摇头 = 取消（手势识别在手机端
 * MotionRuleEngine，应答后经 TOPIC_TOOL_CONFIRM_CLOSE 通知本端清窗）；
 * 按键仍可用：短按 = 允许，双击/长按 = 取消，30s 无操作超时视为取消。
 * 结果经 [LinkProtocol.TOPIC_TOOL_CONFIRM_RESULT] 上行回手机端。
 */
internal class ToolConfirmController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
    private val overlays: GlassesOverlayController,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 工具确认窗口时长：超时未应答视为取消 */
        private const val TOOL_CONFIRM_WINDOW_MS = 30_000L
        /** 确认应答后的按键吞没窗口（UP/CLICK 连发去重） */
        private const val KEY_SUPPRESS_AFTER_CONFIRM_MS = 1_500L
    }

    /** 进行中的确认请求 id（null = 无等待中的确认） */
    @Volatile
    private var pendingToolConfirmId: String? = null

    /** 确认超时任务（30s 无操作视为取消） */
    private var toolConfirmTimeoutRunnable: Runnable? = null

    /** 应答后的按键吞没窗口截止时间（UP/CLICK 连发时避免误触发启动目标）。
     *  KeyRouteCoordinator 在按键分发前读取。 */
    @Volatile
    var suppressKeyUntilMs = 0L
        private set

    /** 是否有等待中的工具确认（KeyRouteCoordinator 判断按键语义用） */
    val hasPending: Boolean get() = pendingToolConfirmId != null

    /** 当前确认窗的决策模式（"" / "choice" 历史；choice_list / multi / category 统一范式） */
    @Volatile
    var decisionMode: String = ""
        private set

    /**
     * 是否处于「镜腿决策输入态」——扩展模式（滑动选择/单击打钩）或历史 choice。
     * KeyRouteCoordinator 据此把滑动/单击消费给决策而非注入 AIUI 页面 / 走工具确认放行。
     */
    val decisionPending: Boolean get() = pendingToolConfirmId != null && decisionMode.isNotBlank()

    /**
     * 是否「单击=打钩」模式（multi / category）：此时单击不结束确认窗，而是上报 toggle。
     * choice_list 单击仍可打钩但不强制；二值放行/历史 choice 单击=最终确认。
     */
    val isToggleMode: Boolean get() = decisionMode == LinkProtocol.CONFIRM_MODE_MULTI ||
        decisionMode == LinkProtocol.CONFIRM_MODE_CATEGORY

    /** 上报触摸板输入到手机端（手机端是决策状态真相源） */
    fun reportInput(action: String, value: String) {
        val id = pendingToolConfirmId ?: return
        val b = core.bridge ?: return
        runCatching {
            val caps = Caps()
            caps.write(id)
            caps.write(action)
            caps.write(value)
            val r = b.sendMessage(LinkProtocol.TOPIC_DECISION_INPUT, caps)
            Log.i(TAG, "decision input↑ id=$id action=$action value=$value -> $r")
        }.onFailure { Log.e(TAG, "decision input report error", it) }
    }

    /** 接收手机端下发的工具确认请求：悬浮层显示摘要 + TTS 播报 + 超时定时器 */
    fun handleRequest(args: Caps?) {
        try {
            val f = capsToStrings(args)
            val id = f.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return
            val tool = f.getOrNull(1) ?: ""
            val summary = f.getOrNull(2) ?: ""
            // 2026-12-04 选择题 mode="choice"（点头=A/摇头=B）；
            // 2026-12-17 四类决策扩展：choice_list / multi / category（滑动选/单击钩/点头提交）。
            // 尾部可选 —— 旧手机端只发 3 个字段，读到 null 自动走二值放行，零改动兼容。
            val mode = f.getOrNull(3).orEmpty()
            val isChoice = mode == LinkProtocol.CONFIRM_MODE_CHOICE
            val isDecision = mode == LinkProtocol.CONFIRM_MODE_CHOICE_LIST ||
                mode == LinkProtocol.CONFIRM_MODE_MULTI ||
                mode == LinkProtocol.CONFIRM_MODE_CATEGORY
            val optA = f.getOrNull(4).orEmpty()
            val optB = f.getOrNull(5).orEmpty()
            core.mainHandler.post {
                clear()
                pendingToolConfirmId = id
                decisionMode = mode
                // 2026-12-11：二值确认与选择题都不再压 lyric 文字条 —— 过程时间线已有
                // AWAITING_CONFIRM 确认卡（暗绿底 + 完整参数 + 操作提示行）；选择题的
                // 提示行带选项原文（手机端经 process_step 尾部可选 hint 字段下发）。
                // 两条同时显示会让用户以为是两个独立确认（实测反馈"显示两个"）。
                // 这里只保留 TTS 语音提示与按键/手势应答窗口本身。
                if (isDecision) {
                    // 统一口径（所有决策恒定）：滑动=选择、单击=打钩、点头=确认、摇头=放弃、说话=自述。
                    val speak = when (mode) {
                        LinkProtocol.CONFIRM_MODE_CATEGORY ->
                            "$summary。左右滑换类，前后滑选，单击打钩，点头确认，摇头放弃，也可以直接说出你的想法"
                        LinkProtocol.CONFIRM_MODE_MULTI ->
                            "$summary。前后滑选，单击打钩，点头确认，摇头放弃，也可以直接说出你的想法"
                        else ->
                            "$summary。前后滑选，点头确认，摇头放弃，也可以直接说出你的想法"
                    }
                    runCatching { TtsPlaybackHelper.play(service, speak) }
                } else if (isChoice && optA.isNotBlank() && optB.isNotBlank()) {
                    // 历史二值 choice 保留现网口径（点头=A / 摇头=B）
                    runCatching {
                        TtsPlaybackHelper.play(service, "$summary？点头$optA，摇头$optB")
                    }
                } else if (summary.isNotBlank()) {
                    runCatching { TtsPlaybackHelper.play(service, "是否$summary？点头允许，摇头取消") }
                }
                toolConfirmTimeoutRunnable = Runnable {
                    Log.i(TAG, "tool confirm timeout (id=$id) -> deny")
                    respond(false, timeout = true)
                }.also { core.mainHandler.postDelayed(it, TOOL_CONFIRM_WINDOW_MS) }
                Log.i(TAG, "tool confirm pending: id=$id tool=$tool")
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleToolConfirm error", e)
        }
    }

    /** 应答确认结果并清理窗口（confirm/deny/timeout 共用）。 */
    fun respond(allowed: Boolean, timeout: Boolean = false) {
        val id = pendingToolConfirmId ?: return
        clear()
        // UP/CLICK 连发吞没窗口：应答后 1.5s 内的按键广播全部忽略，
        // 避免同一次按压的第二条广播落到「启动配置目标」上
        suppressKeyUntilMs = System.currentTimeMillis() + KEY_SUPPRESS_AFTER_CONFIRM_MS
        val b = core.bridge
        runCatching {
            if (b != null) {
                val caps = Caps()
                caps.write(id)
                // 2026-12-04：超时单独标记为 "timeout"，不再冒充 "no"。
                // 工具确认侧：timeout 与 no 都按"没问到/拒绝"处理（安全）；
                // ask_user 选择题侧：timeout 必须区别于"摇头选B"——否则用户没作答被
                // 臆测成选了 B，违反"不许替用户猜选择"的契约。
                caps.write(if (timeout) "timeout" else if (allowed) "yes" else "no")
                val r = b.sendMessage(LinkProtocol.TOPIC_TOOL_CONFIRM_RESULT, caps)
                Log.i(TAG, "toolConfirm respond(id=$id, allowed=$allowed, timeout=$timeout) -> $r")
            } else {
                Log.w(TAG, "toolConfirm respond(id=$id) dropped: no bridge")
            }
        }.onFailure { Log.e(TAG, "toolConfirm respond error", it) }
    }

    /** 仅清理窗口状态与 UI（不清 suppress 窗口）。 */
    fun clear() {
        toolConfirmTimeoutRunnable?.let { core.mainHandler.removeCallbacks(it) }
        toolConfirmTimeoutRunnable = null
        pendingToolConfirmId = null
        decisionMode = ""
        overlays.hideLyricOverlay()
    }
}
