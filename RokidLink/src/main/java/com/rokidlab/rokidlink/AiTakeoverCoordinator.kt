package com.rokidlab.rokidlink

import android.os.SystemClock
import android.util.Log
import com.rokid.cxr.Caps
import java.io.File

/**
 * KeyButtonService 的 Ai 频道协调器（v3.9 拆分自 KeyButtonService）。
 *
 * 职责：
 *  1. 处理 "Ai" 频道消息（官方 AI 链路）：ASR 流式文字累积、ASR_End 拦截与本地接管、
 *     TTS_Result 来源区分（LinkProtocol.AI_REPLY_MARK）、下行过滤窗口
 *  2. 打断次数限制（滑动窗口，连续对话用更宽配额）
 *  3. ASR 文字双通道暴露（logcat + RFCOMM 推送 + 文件兜底）
 *  4. 连续对话（多轮免唤醒）：TTS 播完 → 请手机端下发 TTS_AudioFinished → 补回上一轮回复
 */
internal class AiTakeoverCoordinator(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 下行过滤窗口：收到 Lab 下行标志后，窗口内 ASR 视为重发忽略。
         *  仅 KeyDown_Client 触发（Lab 完整下行序列 KeyDown_Client→open→ASR_Result→ASR_End 约 1s）。
         *  手机端打断官方用的「Ai/open」（interruptOfficialAi）不再触发过滤，避免误吞用户真实提问。 */
        private const val DOWNLINK_FILTER_MS = 2_000L
        /** 打断次数限制滑动窗口与上限 */
        private const val INTERRUPT_WINDOW_MS = 20_000L
        private const val INTERRUPT_MAX = 3
        /**
         * 连续对话（多轮免唤醒）模式下的打断限流：原 20s / 3 次是「异常自反馈循环」的保险，
         * 但连续对话时每一轮用户说话都要消耗一次额度（这才是正常用法），实测说到第 4 句
         * （间隔均 < 20s）就会被拒绝，表现为「前三句正常、之后喊了没反应」。
         * 连续对话开启时改用 60s / 12 次：仍然是硬上限（异常循环最多多跑 9 轮就自停），
         * 但不影响正常的多轮对话节奏。
         */
        private const val INTERRUPT_WINDOW_CONTINUOUS_MS = 60_000L
        private const val INTERRUPT_MAX_CONTINUOUS = 12
        /**
         * 本地打断官方后的诊断时间戳窗口。
         * **已不参与来源判定** —— 来源区分改用 [LinkProtocol.AI_REPLY_MARK]。
         */
        private const val OFFICIAL_ECHO_WINDOW_MS = 800L
        /**
         * 自动续听延时：Lab 回复本地 TTS 播完 → 重开官方 AI 会话的等待时间。
         * 需要缓冲是因为停播瞬间扬声器仍有尾音，立即开麦会把尾音喂成一次误识别；
         * 400ms 与 [TtsPlaybackHelper] 内部的块间稳定延时同量级。
         */
        private const val CONTINUE_DIALOG_DELAY_MS = 400L
        /** 播完息屏前提示（Toast「即将息屏」）到实际下发指令的缓冲：够看清提示又不拖沓 */
        private const val IDLE_EXIT_HINT_LINGER_MS = 900L
        /** 播完收尾决策：自动续听（连续对话开） */
        internal const val DECISION_CONTINUE = 1
        /** 播完收尾决策：空闲退出息屏（连续对话关，2026-11-17 用户报告的缺口） */
        internal const val DECISION_IDLE_EXIT = 2
        /** 播完收尾决策：什么都不做（连续对话关 + 有持续展示内容，2026-11-26） */
        internal const val DECISION_KEEP = 3

        /** 播完收尾决策（纯函数，[AiTakeoverPostReplyDecisionTest] 守护）：
         *  连续对话开关开 → 自动续听；关 → 空闲退出息屏（2026-11-17 用户报告的缺口）。 */
        internal fun postReplyDecision(continueDialogEnabled: Boolean): Int =
            if (continueDialogEnabled) DECISION_CONTINUE else DECISION_IDLE_EXIT

        /**
         * 播完收尾完整决策（纯函数，[AiTakeoverPostReplyDecisionTest] 守护，2026-11-26）。
         * 在 [postReplyDecision] 基础上叠加「持续展示内容」门控：
         * 路径 B 的 control_screen=off 是无差别强制灭屏，保亮 flag 挡不住；唯一正解是在决策点
         * 判断「当前有没有正在给用户看的内容」。连续对话关 + 有歌词/视频/桌宠 → [DECISION_KEEP]，
         * 否则用户说一句「显示歌词」→ Lab 回「好的」→ TTS 播完 2.4s 就黑屏。
         * 连续对话开时优先续听（内容门控不干扰多轮对话）。
         */
        internal fun fullReplyDecision(continueDialogEnabled: Boolean, persistentHudContent: Boolean): Int =
            when {
                continueDialogEnabled -> DECISION_CONTINUE
                persistentHudContent -> DECISION_KEEP
                else -> DECISION_IDLE_EXIT
            }
        /** 环境音 TTS 硬闸播完后的尾音窗：覆盖扬声器余音 + 云端 ASR 已起流那半句的收尾 */
        private const val TTS_SHIELD_TAIL_MS = 1_500L
        /**
         * 回复播完空闲退出延时（2026-11-17，用户指定 1.5s）：连续对话开关关闭时，
         * Lab 回复 TTS 播完 → 若此窗口内没有新一轮播报（新 tts_play 会撤掉本任务），
         * 推 [LinkProtocol.MARKER_REPLY_IDLE_EXIT] 请手机端下发官方
         * `Ai_OnLineInstruct control_screen=off`（先 exitAI 退出助手、再息屏）。
         * 1.5s 与 [TTS_SHIELD_TAIL_MS] 尾音窗同值：既给用户读完最后一眼的缓冲，
         * 又不会黑得太突兀。
         */
        private const val REPLY_IDLE_EXIT_DELAY_MS = 1_500L
        /**
         * tts_play 同帧双投递去重窗口（2026-11-01 真机实锤）：
         * cxr-service→flora 链路对 `tts_play` 存在**同毫秒双投递**——同一订阅同一线程
         * 连收两条 `onFloraInstantCallback: tts_play`（对照：官方 `tts_stop`/`tts_pcm_ctrl`
         * 均单条）。不去重则 [TtsPlaybackHelper.play] 起两遍 ⇒ 用户听到两遍回复语音。
         * 上游是官方 cxr-service，无法在发送侧修；在此按「同文本 + 窗口内」幂等丢弃。
         * 窗口取 1.5s：真实重复提问的轮次间隔（ASR→LLM→TTS 全链路）远大于此，不会误伤。
         * ⚠️ 2026-12-15 起这只是**旧手机端（载荷无 seq）的兜底**：新手机端每条 tts_play
         * 带单调 seq（第 5 字段），按 seq 精确去重 —— 避免「过程话与最终回复同文本且
         * 相隔 <1.5s」时把最终回复误当重复帧丢弃（M1）。
         */
        private const val TTS_PLAY_DEDUPE_WINDOW_MS = 1_500L
        /**
         * 官方 startNewTalk 生效延时：眼镜端推续听标记后，要经
         * 手机端（RFCOMM 上行 → CXR 下行）再交官方 `AudioFinishedHandler →
         * aiAudioFinishWake → startNewTalk` 才真正重开拾音，期间 `showAudioFinishUI`
         * 会更新会话列表（追加一条新气泡）。等它走完再把 Lab 回复补回界面。
         *
         * 比本机直发多一个来回（眼镜→手机→眼镜），故取 700ms：真机 trace 里官方
         * 从收帧到 `startNewTalk` 仅 15ms，余量留给 RFCOMM/CXR 往返与线程调度。
         */
        private const val CONTINUE_LISTEN_SETTLE_MS = 700L
    }

    /** 唤醒词+语音的 ASR 流式文字（覆盖式累积，ASR_End 时取最后一条） */
    private var pendingAiText: String? = null

    /** 打断次数限制：滑动窗口内打断/写文件次数达到上限后暂停拦截，让官方自然完成回复 */
    @Volatile
    private var lastInterruptMs = 0L
    @Volatile
    private var interruptCount = 0

    /**
     * 最近一次下发的 Lab 回复正文。
     * 自动续听时会重开官方会话（界面被重置），用它把刚展示过的回复补回官方界面，
     * 让用户既能接着说下一句、又能看着上一轮的答案。仅内存持有，不落盘。
     */
    @Volatile
    private var lastLabReply: String? = null

    /** 上一条真正接受的 tts_play 文本与到达时刻（旧手机端无 seq 载荷的兜底去重，见 TTS_PLAY_DEDUPE_WINDOW_MS） */
    @Volatile
    private var lastPlayText: String? = null
    @Volatile
    private var lastPlayAtMs = 0L

    /** 上一条真正接受的 tts_play 序号（新手机端载荷第 5 字段的精确去重键） */
    @Volatile
    private var lastTtsPlaySeq: Int = Int.MIN_VALUE

    /** 待执行的「播完收尾」延时任务（自动续听 或 空闲退出息屏）；null = 当前没有排队中的任务 */
    @Volatile
    private var pendingPostReplyTask: Runnable? = null

    /**
     * 处理 "Ai" 频道消息（官方 AI 链路，手机端 → 眼镜端）。
     *
     * 流程：
     *   ASR_Result（流式文字）→ 覆盖式累积
     *   ASR_End → 上行 Exit 关闭官方会话（停止乐奇显示/播报）+ 上行文字给手机 Lab 回复
     */
    // args 声明为可空：Caps 来自 Java 层，理论上可能被传 null，
    // 写成非空类型时 `args == null` 恒假（编译器已指出），防御分支永远不会走到。
    fun handleAiChannel(args: Caps?) {
        try {
            if (args == null || args.size() < 1 || args.at(0) == null) return
            val cmd = args.at(0).getString() ?: return
            when (cmd) {
                "ASR_Result" -> {
                    // ★ 2026-12-17：手机在最终回复前补发的 ASR_Result/ASR_End（caps[2] = Lab 标记）
                    // 只为让官方 AIModeManager 重建 activeTtsItemId（长任务期间官方可能提前
                    // startNewTalk 重置对话框）。它不是用户新语音，绝不能写进 pendingAiText
                    // 或触发本地打断/重开——那会再次 startNewTalk 把刚恢复的 TTS item 清掉。
                    if (isLabReArmFrame(args)) {
                        Log.d(TAG, "AI ASR_Result re-arm (Lab mark) ignored")
                        return
                    }
                    // 下行过滤：Lab 回复下行序列中的 ASR_Result 不做拦截逻辑（避免自反馈），
                    // 但必须**本机重放**给官方界面 —— 手机下行的 Ai 只到我们，官方收不到（见 relayAiToOfficial）
                    if (System.currentTimeMillis() < core.downlinkUntilMs) {
                        val t = args.at(1)
                            ?.takeIf { it.type() == Caps.Value.TYPE_STRING }?.getString()
                        if (!t.isNullOrBlank()) relayAiToOfficial("ASR_Result", t)
                        Log.d(TAG, "AI ASR_Result (downlink) -> relayed: ${t?.take(30)}")
                        return
                    }
                    if (args.size() > 1 && args.at(1) != null &&
                        args.at(1).type() == Caps.Value.TYPE_STRING
                    ) {
                        pendingAiText = args.at(1).getString()
                        Log.i(TAG, "AI ASR stream: ${pendingAiText?.take(40)}")
                    }
                }
                "ASR_End" -> {
                    // 同上：带 Lab 标记的补发 ASR_End 只给官方重建 TTS item，不能当新语音接管。
                    if (isLabReArmFrame(args)) {
                        Log.d(TAG, "AI ASR_End re-arm (Lab mark) ignored")
                        return
                    }
                    // 下行过滤：Lab 回复下行序列中的 ASR_End 不做拦截逻辑，但本机重放给官方界面
                    if (System.currentTimeMillis() < core.downlinkUntilMs) {
                        relayAiToOfficial("ASR_End")
                        Log.d(TAG, "AI ASR_End (downlink) -> relayed")
                        return
                    }
                    // 官方模式：放行官方乐奇，不拦截不写文件
                    if (!core.isCustomAiMode()) {
                        Log.d(TAG, "AI ASR_End pass-through (official mode)")
                        return
                    }
                    val finalText = pendingAiText?.trim().orEmpty()
                    pendingAiText = null
                    // 空文本不消耗打断次数（先把提取/判空前置）
                    if (finalText.isBlank()) {
                        Log.w(TAG, "AI ASR_End with empty text")
                        return
                    }
                    Log.i(TAG, "AI ASR complete: $finalText")
                    // 用户已开口（能走到这里说明不是 Lab 下行重发——那些已被 downlinkUntilMs 拦掉）：
                    // 撤掉排队中的播完收尾任务（自动续听 / 空闲退出），避免它稍后插进来把这新一轮抢掉
                    cancelPendingPostReplyTask()

                    // 所有命令统一接管（含歌词命令）：
                    // 之前对"歌词"命令放行官方（期望官方打开 music_word 歌词场景），
                    // 实测官方 AI 处理"歌词"命令会打开歌词场景并 Force stop RokidLink
                    // （third_app 场景清理），进程死亡后隧道/ASR/按键全断（15:47、16:01
                    // 两次实测均强杀）。歌词显示不依赖官方 music_word 场景——手机端把歌词
                    // 写入 MediaSession 后经蓝牙 AVRCP 直接到眼镜系统 MusicPageActivity。
                    // 因此歌词命令也必须打断官方，让官方 AI 不进入命令处理逻辑，才不会被强杀。
                    // 打断次数限制：窗口内达到上限则暂停拦截，让官方自然完成回复（打破循环）
                    if (!allowInterrupt()) {
                        Log.w(TAG, "AI ASR_End ignored (interrupt limit reached)")
                        return
                    }
                    // 官方 ASR_End 后约 1 秒内即开始 TTS 播报（离线问候语），
                    // 手机端 ADB 极速轮询也需 ~0.5s+。先尝试眼镜端本地立即打断（实测返回码）。
                    interruptOfficialLocally()
                    // 本地接管显示：官方会话被打断后界面会残留"思考中"等待（约 3s 直到手机端轮询+下行重开会话）。
                    // 这里立即本地重开会话并显示提问，官方界面立刻切到 Lab 会话等待（第二次思考中，可接受），
                    // 手机端读到文字后只需下行 DeepSeek 回复（TTS_Result），不再重发会话序列。
                    // 串行执行器：连续提问时避免多个接管任务并发导致指令交错
                    // execute 前必须查 isShutdown：onDestroy 已 shutdownNow，此后 CXR 回调
                    // 仍在途中时 execute 会抛 RejectedExecutionException —— 它在 execute 调用处
                    // （不在传入的 lambda 里）抛出，执行线程是 CXR 回调线程，未捕获即崩进程。
                    if (core.takeoverExecutor.isShutdown) {
                        Log.w(TAG, "local takeover skipped: executor already shutdown")
                    } else {
                        runCatching {
                            core.takeoverExecutor.execute {
                                try {
                                    openAiSession()
                                    showAiUserText(finalText)
                                } catch (e: Exception) {
                                    Log.e(TAG, "local takeover error", e)
                                }
                            }
                        }.onFailure { Log.w(TAG, "local takeover rejected: ${it.message}") }
                    }
                    // ASR 文字双通道暴露：
                    //   1) logcat（AiAsrBridge tag）——诊断用
                    //   2) RFCOMM 推送通道（AsrPushServer 长连接，毫秒级）——主通道
                    //   3) 文件（app 私有外部目录）——推送失败时的兜底（手机端轮询读取）
                    Log.i(KeyButtonService.AI_ASR_BRIDGE_TAG, "ASR_TEXT:$finalText")
                    // 先推送「ASR 识别完成」信号：官方已识别完并下发 ASR_End（此刻打断官方安全），
                    // 手机端收到该信号才打断官方 AI（替代 onGlassAppResume 固定 800ms 的提前打断，
                    // 消除官方识别未完成就被掐断导致 ASR_End 永不产生的竞态）。
                    // 再推文字（主通道）+ 文件兜底。两帧顺序：信号在前、文字在后，手机端按序消费。
                    AsrPushServer.pushControl(AsrPushServer.CTRL_ASR_READY)
                    if (!AsrPushServer.push(finalText)) {
                        Log.w(TAG, "ASR push channel unavailable, fallback to file")
                        appendAiAsrToFile(finalText)
                    }
                }
                "TTS_Result" -> {
                    // Lab/AI 回复正文：本机注入回**官方对话界面**（v3.0 `c2484b2` 的既有做法）。
                    // 手机下行的这帧只到本应用、官方 AssistServer 收不到 —— 这就是「有声音没文字」的根因。
                    //
                    // ⚠️ 该频道是**广播式**的：官方 App 自己的回复正文也从这里经过
                    //（我们订阅 `Ai` 本就是为拦截官方 ASR，见 CxrBridgeCoordinator）。
                    // ⇒ 必须区分来源：官方在 `Exit` 后仍会回流它自己的正文，若被我们当作 Lab
                    //   回复注入官方界面，就会渲染成「官方的字」。
                    //
                    // 判据 = caps[2] 是否等于 [LinkProtocol.AI_REPLY_MARK]（手机端下发 Lab 回复时写入）。
                    // ⚠️ 不要退回「时间窗口」方案：官方 TTS 回流发生在 ASR_End 之后约 1 秒，
                    //    而窗口只有 800ms，**首轮经常落在窗口外**，于是首条回复就漏出官方的字
                    //    （用户实测反馈：「第一次回消息又把官方的信息显示了」）。
                    val t = args.at(1)
                        ?.takeIf { it.type() == Caps.Value.TYPE_STRING }?.getString()
                    val fromLab = runCatching {
                        args.at(2)?.takeIf { it.type() == Caps.Value.TYPE_STRING }?.getString()
                    }.getOrNull() == LinkProtocol.AI_REPLY_MARK
                    if (t.isNullOrBlank()) {
                        Log.d(TAG, "TTS_Result without text payload")
                    } else if (fromLab) {
                        showAiReply(t)
                    } else {
                        // 官方回声（只带 2 个元素）。echoWindowActive 仅作诊断：恒 false 说明
                        // 官方回流本就落在窗口外 —— 这正是必须改用显式标记的原因。
                        Log.w(
                            TAG,
                            "TTS_Result dropped (not from Lab, argc=${args.size()} " +
                                "echoWindowActive=${System.currentTimeMillis() < core.officialEchoUntilMs}): ${t.take(40)}"
                        )
                    }
                }
                "TTS_AudioFinished", "Ai_Heartbeat" -> {
                    // 官方乐奇收尾/心跳：忽略（界面即将被 Exit 关闭）
                }
                "KeyDown_Client" -> {
                    // Lab 回复完整下行序列（KeyDown_Client→open→ASR_Result→ASR_End）的标志：
                    // 开启下行过滤窗口，过滤其中的重发 ASR_Result/ASR_End。
                    // 注意：单独的「Ai/open」（手机端 interruptOfficialAi 打断官方）不触发过滤，
                    // 否则会误吞用户紧随其后的真实提问（open 后 1~2s 官方 ASR_End 到达）。
                    core.downlinkUntilMs = System.currentTimeMillis() + DOWNLINK_FILTER_MS
                    Log.d(TAG, "Downlink flag: $cmd, filter until ${core.downlinkUntilMs}")
                    // 本机重放：官方对话界面的打开依赖本机注入（手机下行到不了官方）
                    relayAiToOfficial("KeyDown_Client", "{\"privacy_level\":2}")
                }
                // 官方 AI 会话打开：手机端 interruptOfficialAi / 下行序列中的 open。
                // 本机重放 open：官方对话界面由此打开（本应用已无常驻 Activity，不存在 third_app 强杀问题）。
                "open" -> {
                    Log.i(TAG, "AI channel open — relay to official")
                    relayAiToOfficial("open")
                }
                // 官方 AI 会话结束（手机端下行 Exit 关闭官方会话）：无需处理。
                "Exit" -> {
                    Log.d(TAG, "AI channel Exit")
                }
                else -> Log.d(TAG, "AI channel ignored: $cmd")
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleAiChannel error", e)
        }
    }

    /**
     * 打断次数控制：滑动窗口（INTERRUPT_WINDOW_MS）内拦截/打断次数达到 INTERRUPT_MAX 后
     * 拒绝继续拦截（让官方自然完成回复，打破任何异常循环）；窗口滚动后自动清零恢复。
     */
    private fun allowInterrupt(): Boolean {
        val now = System.currentTimeMillis()
        // 连续对话时每一轮用户说话都要消耗一次打断额度（这是正常用法，不是异常循环）：
        // 沿用 20s/3 会让第 4 句起被静默拒绝（现象：「前三句正常，之后喊了没反应」），
        // 故开启时换用更宽的 60s/12。它仍是硬上限 —— 异常自反馈循环最多多跑 9 轮即自停。
        val continuous = KeyButtonService.isContinueDialogEnabled(service)
        val windowMs = if (continuous) INTERRUPT_WINDOW_CONTINUOUS_MS else INTERRUPT_WINDOW_MS
        val maxCount = if (continuous) INTERRUPT_MAX_CONTINUOUS else INTERRUPT_MAX
        if (now - lastInterruptMs > windowMs) {
            interruptCount = 0
        }
        lastInterruptMs = now
        interruptCount++
        val allowed = interruptCount <= maxCount
        if (!allowed) {
            Log.w(TAG, "allowInterrupt denied: $interruptCount > $maxCount in ${windowMs}ms (continuous=$continuous)")
        }
        return allowed
    }

    /**
     * 将 ASR 文字追加写入 app 私有外部目录文件（ai_asr.log），
     * 供手机端经 ADB（蓝牙隧道）轮询读取。logcat 缓冲会被高频系统日志数秒内冲掉，
     * 必须落盘才能保证手机端可靠读到。每行格式：[epochMs] text
     * 在后台线程执行：该函数由 CXR 订阅回调线程触发，全量读写文件会阻塞回调链路。
     */
    /**
     * ASR 日志的**单写线程**（2026-10-17 审计修）：本方法原先每次回调都 `Thread{...}.start()`，
     * 连续两句 ASR 就是两个线程同时写同一文件 —— 线程 A 正在截断（writeText("")）时
     * 线程 B 在追加，轻则丢行、重则半行交错，手机端读到的 ASR 文本缺字/乱序。
     * 改为单线程 executor：所有写在同一个线程上串行，天然免锁。
     */
    private val asrLogExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ai-asr-file").apply { isDaemon = true }
    }

    private fun appendAiAsrToFile(text: String) {
        asrLogExecutor.execute {
            try {
                val dir = service.getExternalFilesDir(null) ?: return@execute
                val f = File(dir, "ai_asr.log")
                // 截断防膨胀：超过 64KB 时只保留最近 5 行（蓝牙传输带宽有限，避免每次 cat 过慢）
                if (f.exists() && f.length() > 64 * 1024) {
                    val last = f.readLines().takeLast(5)
                    val kept = if (last.isEmpty()) "" else last.joinToString("\n") + "\n"
                    // 原子截断：先写临时文件再 rename 覆盖 —— 旧实现 writeText("") 与回填
                    // 之间存在「文件为空」的窗口，手机端恰好此刻 cat 会读到空文件，
                    // 误判「没有新 ASR」丢一轮输入。rename 失败退回就地写，不比旧行为差。
                    val tmp = File(dir, "ai_asr.log.tmp")
                    runCatching {
                        tmp.writeText(kept)
                        if (!tmp.renameTo(f)) {
                            f.writeText(kept)
                            tmp.delete()
                        }
                    }.onFailure {
                        tmp.delete()
                        f.writeText(kept)
                    }
                }
                f.appendText("[${System.currentTimeMillis()}] $text\n")
            } catch (e: Exception) {
                Log.e(TAG, "appendAiAsrToFile error", e)
            }
        }
    }

    /**
     * 眼镜端本地打断官方 AI 的**尽力而为**尝试。
     *
     * ⚠️ 2026-09-17 真机取证：这两条**都不能真正打断官方**——
     * 1) `sendAi("Exit")` = `bridge.sendMessage(AI_TOPIC, …)`，是 **CXR 上行帧**（眼镜→手机）；
     *    官方 AssistServer 的 AI 分发器只处理**入站（手机→眼镜）帧**，所以官方收不到。
     * 2) `am broadcast ACTION_SPRITE_BUTTON_DOUBLE_CLICK` 是 protected 广播，第三方 uid 被拒。
     *
     * ⚠️ 同日二次取证：**手机下发的入站 `Exit` 也不清空官方内容** —— 官方只走
     * `AIExitHandler.handle`，全程没有 `AiDialogManager dismissAiDialog` / `AiAdapter clearData`
     * （直到 25s 后官方 `RokidAIController.exit` 自身超时才清）。而且它会把官方置为「已退出」态，
     * 导致随后 Lab 的 `TTS_Result` 只出声、不再进 UI（`TtsResultHandler` 有日志但无
     * `showUpdateTTSUI`）⇒ 用户「有声音没文字」。**故该帧已从眼镜语音链路移除。**
     * 想在显示前清掉官方自己的答案，必须另找手段（例如自绘悬浮层），别再用 Exit。
     */
    private fun interruptOfficialLocally() {
        // 只记录诊断时间戳：真正的来源区分已由 [LinkProtocol.AI_REPLY_MARK] 承担
        // （官方的 TTS_Result 只带 2 个元素，在 TTS_Result 分支被直接丢弃，不再依赖时间窗口）。
        core.officialEchoUntilMs = System.currentTimeMillis() + OFFICIAL_ECHO_WINDOW_MS
        // 1) 尝试 CXR 上行 Ai/Exit（0ms 起，300ms 重试一次）
        val r1 = core.sendAi("Exit")
        Log.i(TAG, "interruptOfficialLocally: sendAi(Exit) -> $r1")
        if (r1 != 0) {
            core.mainHandler.postDelayed({
                val r2 = core.sendAi("Exit")
                Log.i(TAG, "interruptOfficialLocally: sendAi(Exit) retry -> $r2")
            }, 300)
        }
        // 2) 尝试系统双击广播：独立线程 + 超时销毁。
        //    不能同步执行：am broadcast 在 ASR_End 回调线程偶发挂起（readText 等待子进程 EOF），
        //    会卡死后继的 push/文件兜底，导致 ASR 文字整条丢失（实测"显示歌词"卡死于此）。
        Thread {
            try {
                // shell 内用 2>&1 合并 stderr 到 stdout，只读单流：先读 stdout 再读 stderr 可能因管道缓冲占满而死锁
                val p = Runtime.getRuntime().exec(arrayOf(
                    "sh", "-c",
                    "am broadcast -a com.android.action.ACTION_SPRITE_BUTTON_DOUBLE_CLICK 2>&1"
                ))
                if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    val out = p.inputStream.bufferedReader().use { it.readText() }
                    Log.i(TAG, "interruptOfficialLocally: am broadcast -> ${out.trim().take(120)}")
                } else {
                    Log.w(TAG, "interruptOfficialLocally: am broadcast timeout, destroying")
                    p.destroy()
                }
            } catch (e: Exception) {
                Log.e(TAG, "interruptOfficialLocally am error", e)
            }
        }.apply { name = "am-broadcast-dblclick"; isDaemon = true; start() }
    }

    /**
     * 打开 AI 对话界面：KeyDown_Client(privacy_level=2) → open（手机端已验证该序列可打开 ai_assist 场景）。
     *
     * ⚠️ 内部有两次 sleep（1200 + 800ms），**必须在后台线程调用**
     * （本类既有调用点走 `core.takeoverExecutor`；抬头唤醒走 `KeyButtonService.openAiAssistantScene`）。
     * 在传感器回调 / 主线程直接调会卡住 UI 与按键分发。
     *
     * internal 而非 private：抬头唤醒（[HeadUpController] 的 assistant 动作）复用它 ——
     * 这是"打开官方 AI 助手"的唯一正确路径。**不可**用 startActivity 打开
     * `com.rokid.os.sprite.launcher/.main.SpriteMainActivity`：那是桌面（launcher 默认入口，
     * `resolve-activity --brief` 实证 isDefault=true），2026-10-28 真机实测「抬头后毫无反应」
     * 就是因为拿它当助手页。
     */
    internal fun openAiSession() {
        val r1 = core.sendAi("KeyDown_Client", "{\"privacy_level\":2}")
        Log.i(TAG, "openAiSession KeyDown_Client -> $r1")
        Thread.sleep(1200)
        val r2 = core.sendAi("open")
        Log.i(TAG, "openAiSession open -> $r2")
        Thread.sleep(800)
    }

    /** 在官方聊天界面显示用户识别出的问题（ASR_Result + ASR_End） */
    private fun showAiUserText(text: String) {
        val r1 = core.sendAi("ASR_Result", text)
        val r2 = core.sendAi("ASR_End")
        Log.i(TAG, "showAiUserText: ASR_Result=$r1 ASR_End=$r2 text=$text")
    }

    /**
     * 在**官方聊天界面**显示 Lab 回复正文（`TTS_Result` 本机注入）。
     *
     * 这是 v3.0 (`c2484b2`) 的既有做法；v3.1 移除后改成"手机回 `TTS_Result`"，
     * 但手机下行的 `Ai` 消息在眼镜上只投递到本应用（拦截订阅），官方 AssistServer 收不到，
     * 于是退化成「有声音、没文字」。这里恢复本机注入：与 [showAiUserText] 同一机制即可显示。
     *
     * 注意：**不在这里播 TTS** —— 播报由手机端下发的 `tts_play` 负责，避免重复播报。
     */
    private fun showAiReply(reply: String) {
        val r = core.sendAi("TTS_Result", reply)
        Log.i(TAG, "showAiReply: TTS_Result=$r text=${reply.take(40)}")
    }

    /**
     * 把手机端下行的官方协议指令**本机重放**给官方对话界面。
     *
     * 手机 → 眼镜的 CXR `Ai` 消息只投递到本应用（我们订阅它是为了拦截官方 ASR），
     * 官方 AssistServer 收不到；而眼镜本机 `sendAi()` 能进官方链路（v3.0 已验证）。
     * 所以要显示在官方界面的内容，都必须由我们本机再发一次。
     */
    /**
     * 手机在最终回复前补发的 ASR_Result/ASR_End 是否带 Lab 标记（2026-12-17）。
     *
     * 与 [LinkProtocol.AI_REPLY_MARK] 同源判据（见 TTS_Result 分支的 fromLab）：
     * 这类帧只用于让官方 AIModeManager 重建 activeTtsItemId，不是用户语音。
     */
    private fun isLabReArmFrame(args: Caps): Boolean = runCatching {
        args.size() > 2 && args.at(2)
            ?.takeIf { it.type() == Caps.Value.TYPE_STRING }?.getString() == LinkProtocol.AI_REPLY_MARK
    }.getOrDefault(false)

    private fun relayAiToOfficial(cmd: String, vararg values: String): Int {
        val r = core.sendAi(cmd, *values)
        Log.i(TAG, "relay($cmd) -> $r${values.firstOrNull()?.let { " (${it.take(24)})" } ?: ""}")
        return r
    }

    /** 服务销毁：撤销排队中的播完收尾任务（自动续听 / 空闲退出） */
    fun onDestroy() {
        pendingPostReplyTask = null
    }

    // ──────────────────────────────────────────────
    //  连续对话（多轮免唤醒）
    // ──────────────────────────────────────────────

    /** 收到手机端文字消息后，调用眼镜本地 TTS 播放语音（AiChannel v1 编解码，兼容 v0） */
    fun handleTtsPlay(args: Caps) {
        try {
            val fields = capsToStrings(args)
            val text = AiChannel.decodeTtsPlay(fields) ?: run {
                Log.w(TAG, "handleTtsPlay: rejected invalid/unsupported payload (size=${args.size()})")
                return
            }
            // 是否一轮对话的最终回复（2026-12-15）：false = 过程话/独立播报，播完不做收尾。
            // 缺省 true 兼容旧端旧载荷。详见 AiChannel.decodeTtsPlayFinal 注释。
            val isFinal = AiChannel.decodeTtsPlayFinal(fields)
            val seq = AiChannel.decodeTtsPlaySeq(fields)
            // 🚨 同帧双投递去重：新手机端带单调 seq（第 5 字段）→ 按 seq 精确去重
            // （seq == 上一条已接受的即重复；不依赖文本，过程话与最终回复同文本也不会被误吞）。
            // 旧手机端载荷无 seq → 回退「同文本 + 时间窗」兜底（见 TTS_PLAY_DEDUPE_WINDOW_MS）。
            // 必须在一切副作用（撤续听任务、TTS 硬闸、play）之前丢弃，否则第二帧会把
            // 刚起的播报再起一遍。last* 只在真正接受播报时更新。
            val now = SystemClock.elapsedRealtime()
            val duplicate = if (seq != null) {
                seq == lastTtsPlaySeq
            } else {
                text.isNotBlank() && text == lastPlayText && now - lastPlayAtMs < TTS_PLAY_DEDUPE_WINDOW_MS
            }
            if (duplicate) {
                Log.w(TAG, "handleTtsPlay: duplicate frame dropped (seq=${seq ?: "-"}, ${now - lastPlayAtMs}ms since last accepted)")
                return
            }
            Log.i(TAG, "Received tts_play (final=$isFinal, seq=${seq ?: "-"}): ${text.take(40)}...")
            if (text.isNotBlank()) {
                lastPlayText = text
                lastPlayAtMs = now
                if (seq != null) lastTtsPlaySeq = seq
                // 新一轮播报覆盖上一轮：先撤掉上一轮遗留的播完收尾任务
                //（自动续听 / 空闲退出息屏；本轮播完会按当时开关状态重新调度）
                // 仅最终回复需要重置收尾；过程话播完本就不安排收尾，避免误撤最终回复的任务。
                if (isFinal) cancelPendingPostReplyTask()
                lastLabReply = text
                // 环境音 TTS 硬闸：播报期间远场麦必拾到自己的声音，字幕帧一律丢弃
                AmbientListenController.ttsPlaying = true
                armTtsShieldReset(text.length)
                // 播完回调 = 连续对话（多轮免唤醒）的触发点，见 [onLabReplyPlaybackFinished]
                // isFinal=false 时回调内只复位硬闸、不做续听/息屏收尾。
                TtsPlaybackHelper.play(service, text) { onLabReplyPlaybackFinished(isFinal) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleTtsPlay error", e)
        }
    }

    /**
     * TTS 硬闸兜底复位：真实播完回调（[onLabReplyPlaybackFinished]）若因 TTS 引擎异常
     * 未触发，硬闸会永远卡死环境音 —— 按字数保守估时强制解除（450ms/字 + 6s 余量，
     * 远大于正常语速 3~5 字/秒）。真实回调先到也无害（幂等置 false）。
     */
    private fun armTtsShieldReset(textLen: Int) {
        val task = Runnable { AmbientListenController.ttsPlaying = false }
        core.mainHandler.postDelayed(task, textLen * 450L + 6_000L)
    }

    /**
     * Lab 回复的本地 TTS「真正播完」回调（TtsPlaybackHelper 在最后一块收到 ITtsListener.onTtsStop
     * 之后触发，不是按时长估算）。
     *
     * 这是「连续对话（多轮免唤醒）」的触发点：播完即代表本轮双端文字都已显示、语音已播放完毕，
     * 此刻请手机端让官方重开拾音，用户不用再喊唤醒词，直接说下一句即可。
     *
     * 决策放在眼镜端（只有它拿得到真实播放结束时刻；手机端下发 `tts_play` 后没有播放进度），
     * 但**执行**必须由手机端完成 —— 详见 [requestOfficialContinueListening]。
     *
     * 为什么还要延时 [CONTINUE_DIALOG_DELAY_MS]：停播瞬间扬声器仍有尾音，
     * 立刻开麦会被自己的尾音喂进一次误识别。
     */
    private fun onLabReplyPlaybackFinished(isFinal: Boolean = true) {
        // TTS 硬闸解除延后一个尾音窗：停播瞬间扬声器仍有尾音，立即解锁会被
        // 远场字幕麦拾进一次误识别（与 CONTINUE_DIALOG_DELAY_MS 同理）。
        // 过程话播完同样要解除硬闸（否则后续远场字幕一直被屏蔽）。
        core.mainHandler.postDelayed(
            { AmbientListenController.ttsPlaying = false },
            TTS_SHIELD_TAIL_MS,
        )
        // 聆听模式（环境音持续录入）进行中：下一句入口是远场麦，绝不能走 startNewTalk ——
        // 官方 AIUI_SpeechLease 会占住语音租约，10s 无唤醒词即 round=closed 并连带
        // stopRecord(subtitle) 把远场拾音掐掉（2026-09-28 实证）。只上行「播完」标记，
        // 让手机端把静默自动停定时器对表到真实播完时刻（否则第一轮答完就被 10s 静默停误关）。
        // 该对表对过程话也生效（避免最后一段过程话后 10s 静默停误关拾音）。
        if (AmbientListenController.sessionActive) {
            val ok = AsrPushServer.pushControl(LinkProtocol.MARKER_AMBIENT_TTS_DONE)
            Log.i(TAG, "ambient tts-done marker -> $ok (phone re-arms silence timer)")
            return
        }
        // 🚨 核心门禁（2026-12-15）：只有「最终回复」播完才做对话收尾（续听/息屏）。
        // 过程话（"资料查完了"/"这一步完成了"/开场白等）播完若也走收尾，每段都会触发
        // 官方 startNewTalk → itemId 一路自增 → 最后一轮后官方超时 Exit（对话被关掉）。
        if (!isFinal) {
            Log.i(TAG, "post-reply skipped: interim TTS (not final reply)")
            return
        }
        if (!core.isCustomAiMode()) {
            Log.i(TAG, "continue dialog: skipped (official ai mode)")
            return
        }
        when (fullReplyDecision(
            KeyButtonService.isContinueDialogEnabled(service),
            service.hudHasPersistentContent(),
        )) {
            DECISION_CONTINUE -> scheduleContinueDialog()
            DECISION_IDLE_EXIT -> scheduleReplyIdleExit()
            // 2026-11-26：有持续展示内容（歌词/视频/桌宠）时不发播完息屏——
            // 否则用户正看着就黑屏（真凶是这条 Lab 主动熄屏，不是系统 inactivity）。
            DECISION_KEEP -> Log.i(TAG, "reply idle exit skipped: persistent HUD content showing (lyric/video)")
        }
    }

    private fun scheduleContinueDialog() {
        cancelPendingPostReplyTask()
        val task = Runnable { runContinueDialog() }
        pendingPostReplyTask = task
        core.mainHandler.postDelayed(task, CONTINUE_DIALOG_DELAY_MS)
        Log.i(TAG, "continue dialog: scheduled in ${CONTINUE_DIALOG_DELAY_MS}ms")
    }

    /**
     * 连续对话开关**关闭**时的收尾：延时 [REPLY_IDLE_EXIT_DELAY_MS]（1.5s）内没有新一轮
     * 播报 / 用户开口 / 开关切换（都会经 [cancelPendingPostReplyTask] 撤销本任务），
     * 推 [LinkProtocol.MARKER_REPLY_IDLE_EXIT] 请手机端下发官方
     * `Ai_OnLineInstruct control_screen=off` —— 官方指令一条完成两件事：先 `exitAI()`
     * 退出助手、200ms 后 `screenSleep()` 息屏（见手机端 DeviceControlService.sendControlScreenOff）。
     * 修复 2026-11-17 用户报告：关连续对话后回复完助手页常驻、不自动息屏。
     */
    private fun scheduleReplyIdleExit() {
        cancelPendingPostReplyTask()
        val task = Runnable {
            // 2026-11-17 体验补齐 ⑤：息屏突兀（说黑就黑）——先 Toast 一句，稍缓 900ms
            // 再发指令，让用户来得及看到"为什么黑了"。第二段任务仍存 pendingPostReplyTask：
            // 这 900ms 里用户开口/新一轮播报/开关切换照旧能整体取消，不会出现"提示了还是灭"。
            runCatching {
                android.widget.Toast.makeText(
                    core.service,
                    "无后续对话，即将息屏",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            val sendTask = Runnable {
                // 执行点二次校验（2026-11-26）：决策后 2.4s 内若推了歌词/视频场景，
                // 此刻仍不熄屏；反之若场景已撤，则照常发。与决策点同一判据，幂等。
                if (fullReplyDecision(false, service.hudHasPersistentContent()) == DECISION_KEEP) {
                    Log.i(TAG, "reply idle exit suppressed at send: persistent HUD content showing")
                } else {
                    val ok = AsrPushServer.pushControl(LinkProtocol.MARKER_REPLY_IDLE_EXIT)
                    Log.i(TAG, "reply idle exit marker -> $ok (phone will send official control_screen=off)")
                }
            }
            pendingPostReplyTask = sendTask
            core.mainHandler.postDelayed(sendTask, IDLE_EXIT_HINT_LINGER_MS)
        }
        pendingPostReplyTask = task
        core.mainHandler.postDelayed(task, REPLY_IDLE_EXIT_DELAY_MS)
        Log.i(TAG, "reply idle exit: scheduled in ${REPLY_IDLE_EXIT_DELAY_MS}ms")
    }

    /** 撤销尚未执行的播完收尾任务（自动续听 / 空闲退出；用户已开口 / 新一轮播报覆盖 / 开关切换 / 服务销毁） */
    fun cancelPendingPostReplyTask() {
        pendingPostReplyTask?.let { core.mainHandler.removeCallbacks(it) }
        pendingPostReplyTask = null
    }

    /**
     * 让官方重新开始拾音 —— 连续对话能成立的**关键一步**。由**手机端**代发（见下）。
     *
     * ⚠️ 只重开界面是不够的：`openAiSession()`（KeyDown_Client + open）只把 ai_assist
     * 场景/对话界面拉起来，**麦克风并不会开始拾音**。用户实测「等 lab 显示并播放完
     * 我在说话 没反应」，日志里重开之后再没出现过任何 `AI ASR stream` —— 人说了，没人听。
     *
     * 官方自己的续听链路是（`_g_proto_trace.md` 真机实测）：
     *   `TTS_AudioFinished` → AssistServer `AudioFinishedHandler` → `aiAudioFinishWake`
     *   → `AIModeManager.startNewTalk`（重新开始拾音）
     * 而手机端为了让刚显示的 Lab 回复不被清屏，一直传 `skipTtsAudioFinished=true`
     * **主动放弃了**它（见 `AiConversationService.sendAiTextViaLink` 注释）。
     *
     * ⚠️⚠️ **这一帧绝不能在眼镜端本机 `sendAi` 发出**（v1 试过，实测 21:07:32 官方毫无反应）：
     * 真机 trace 显示 `AudioFinishedHandler` 只被 `[wire] recv cmd=Ai`（**入站**：手机→眼镜）
     * 触发；眼镜本机 `sendAi` 是**出站**帧，走 `[wire] cmd=Ai caps=...`，官方自己的分发器
     * 收不到（同理 `KeyDown_Client`/`open` 等本机 sendAi 也不会进官方链路）。
     * 所以本方法改为：**推 RFCOMM 控制标记上行给手机**，由手机经 CXR `Ai` 频道下发
     * `TTS_AudioFinished`（对眼镜而言是入站 → 官方必然走 `AudioFinishedHandler`）。
     *
     * 为什么仍由眼镜端决定「何时」：只有它拿得到 TTS 真实播放结束时刻
     *（`TtsPlaybackHelper` 的 `onFinished` ← `ITtsListener.onTtsStop`），
     * 手机端下发 `tts_play` 后只有「已发出」，没有播放进度。
     */
    private fun requestOfficialContinueListening() {
        val ok = AsrPushServer.pushControl(LinkProtocol.MARKER_CONTINUE_DIALOG)
        Log.i(TAG, "continue dialog: continue-dialog marker -> $ok (phone will send TTS_AudioFinished)")
    }

    /**
     * 执行自动续听：请手机端下发 `TTS_AudioFinished` 让官方重开麦，并把上一轮回复文字补回界面。
     *
     * 执行前重查一遍开关与链路状态——排队期间用户可能已手动唤醒并开始说话
     *（那条路径的 ASR_End 拦截会 cancel 本任务），这里是双保险。
     */
    private fun runContinueDialog() {
        pendingPostReplyTask = null
        if (!core.isCustomAiMode() || !KeyButtonService.isContinueDialogEnabled(service)) return
        // 手机端下行序列（KeyDown_Client→open→…→TTS_Result）仍在途中时不要抢链路，
        // 让本轮下行自然走完（下一次播完还会再调度）。
        if (System.currentTimeMillis() < core.downlinkUntilMs) {
            Log.i(TAG, "continue dialog: postponed (downlink in progress)")
            return
        }
        if (core.takeoverExecutor.isShutdown) {
            Log.w(TAG, "continue dialog skipped: executor already shutdown")
            return
        }
        runCatching {
            // 复用本地接管的串行执行器：下面含 sleep，
            // 与 ASR_End 的本地接管互斥排队，避免两条会话序列指令交错。
            core.takeoverExecutor.execute {
                try {
                    Log.i(TAG, "continue dialog: asking phone to reopen mic for next turn")
                    // 关键：让**手机端**下发 TTS_AudioFinished，触发官方续听链路（重开拾音）。
                    // 本机 sendAi 发这帧官方收不到（出站帧），实测无效，见方法注释。
                    requestOfficialContinueListening()
                    // 手机端要经 RFCOMM 上行 + CXR 下行一个来回，官方才走完
                    // startNewTalk/showAudioFinishUI，等它落定再补文字（见常量注释）。
                    Thread.sleep(CONTINUE_LISTEN_SETTLE_MS)
                    // 安全：TTS_Result 在官方侧只负责显示，播报由手机端 tts_play 驱动，不会二次发声。
                    lastLabReply?.takeIf { it.isNotBlank() }?.let { showAiReply(it) }
                    Log.i(TAG, "continue dialog: reopen requested via phone, waiting for user speech")
                } catch (e: Exception) {
                    Log.e(TAG, "continue dialog error", e)
                }
            }
        }.onFailure { Log.w(TAG, "continue dialog rejected: ${it.message}") }
    }
}
