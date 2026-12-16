// Rokid SDK 的 sendCustomCmd 自带「注意 Caps 体积」的废弃标记，
// 但这是当前唯一的下行通道，短期内不可能替换，故整文件抑制该告警。
@file:Suppress("DEPRECATION")

package com.rokidlab.phone.glasses

import android.content.Context
import android.util.Log
import com.rokid.cxr.Caps
import com.rokid.cxr.link.CXRLink
import com.rokidlab.phone.ai.MusicPlayerController
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.util.LogCollector
import com.rokidlab.phone.util.namedThread
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.ControlMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * ASR 桥接协调器（从 CxrLHiRokidSession 拆出）。
 *
 * 职责：
 *  - ASR 文字双通道接收：AsrPushClient（第二 RFCOMM 长连接，主通道）+ ADB 文件轮询（兜底）；
 *  - 双通道去重（3s 内相同文字只处理一次）；
 *  - RFCOMM 控制标记分发（中止 AI / 停音乐 / 拍照答题 / ASR 就绪）；
 *  - 下行存活探测 ping（驱动眼镜端 RokidLink 断线路由自愈）。
 *
 * 生命周期：连接建立时 start()，断开/清理时 stop()，由会话编排层驱动。
 */
internal class AsrBridgeCoordinator(
    private val appContext: Context,
    private val appScope: CoroutineScope,
    private val linkProvider: () -> CXRLink?,
    /** CXR-L 链路是否已连接（下行 ping 仅在存活期发送） */
    private val linkAlive: () -> Boolean,
    /** 与下行主链路（KeyDown/open/ASR/TTS）共用的按条串行锁 */
    private val cmdLock: Any,
    /** 去重后的 ASR 文字回调（切到会话的 AI 对话分发核心）。
     *  注意：名字不得与下方 [onAsrText] 方法同名，否则方法体内 this 引用会解析为递归调用自身导致栈溢出。 */
    private val asrDeliver: (String) -> Unit,
    /** 收到「用户关闭助手」中止标记：停眼镜端播报 + 取消运行中的 Lab 模型请求 */
    private val onAbortAi: () -> Unit,
    /** 收到「拍照答题」标记：启动拍照问答流程 */
    private val onPhotoAsk: () -> Unit,
    /** 收到 AIUI 页面工具调用（TOOL_CALL_PREFIX + JSON 载荷）：交 ToolGateway 执行并回传结果 */
    private val onToolCall: (String) -> Unit,
    /**
     * 收到「连续对话续听」标记（[LinkProtocol.MARKER_CONTINUE_DIALOG]）：
     * 眼镜端 Lab 回复的 TTS 已真正播完，请手机端经 CXR `Ai` 频道下发 `TTS_AudioFinished`，
     * 触发官方 `AudioFinishedHandler → aiAudioFinishWake → startNewTalk` 重开拾音。
     *
     * 为什么必须绕这么一圈：该帧只有**入站**（手机→眼镜）才被官方分发器处理，
     * 眼镜端本机 `sendAi` 是出站帧、官方收不到（真机 trace 实测，详见
     * [AiConversationService.requestGlassesContinueDialog]）。
     */
    private val onContinueDialog: () -> Unit = {},
    /**
     * 收到「回复播完空闲退出」标记（[LinkProtocol.MARKER_REPLY_IDLE_EXIT]）：
     * 连续对话开关关闭时，眼镜端 Lab 回复 TTS 播完 1.5s 无新一轮播报即上行本标记；
     * 手机端下发官方 `Ai_OnLineInstruct control_screen=off`（先 exitAI 退出助手、
     * 再息屏）——与续听标记同理只有入站帧才进官方分发器（见 [onContinueDialog] 注释）。
     */
    private val onReplyIdleExit: () -> Unit = {},
    /**
     * 收到「眼镜 WiFi 真实状态上报」（[LinkProtocol.MARKER_GLASSES_WIFI] 前缀 + JSON 载荷）：
     * 眼镜端 GlassesWifiReporter 在网络变化 / 收到 wifi_query / 推送链路建立时上行。
     * 载荷 `{"connected":bool,"ssid":"X"|null,"ssidKnown":bool}`，交设置卡显示实时状态
     * （2026-11-17 修「设置卡 WiFi 状态不真实」——本地只存"配过一次"的记录）。
     */
    private val onGlassesWifiReport: (String) -> Unit = {},
    /**
     * 收到「打开 AI 助手」标记（[LinkProtocol.MARKER_OPEN_AI]）：
     * 抬头唤醒命中（action=assistant）时由眼镜端推送。2026-11-01 12:xx 终版＝双帧下发：
     * ① `KeyDown_Client`（官方自开场景+麦克风）② +400ms `KeyDown`（武装 AIUI 识别器）。
     * 详见 [AiConversationService.requestGlassesOpenAi] 注释（含两类残缺方案的实测失败模式）。
     */
    private val onOpenAi: () -> Unit = {},
    /**
     * 收到「环境音转写」帧（[LinkProtocol.MARKER_AMBIENT_TEXT] 前缀 + JSON 载荷）：
     * 眼镜端订阅官方字幕频道拿到远场环境音 ASR 结果，活跃会话期间经推送通道上行。
     * 由 AmbientListenCoordinator.onAmbientFrame 消费（收集句子/触发尾窗停止）。
     */
    private val onAmbientText: (String) -> Unit = {},
    /**
     * 收到「镜腿折叠/展开」上报（[ControlMessage.wearReport]，LabLink ctl 流）。
     * 眼镜端 WearStatusReporter 读系统 property（P-sensor 硬件直出）经专用蓝牙隧道上报，
     * 不依赖 CXR SDK 佩戴回调 / WiFi。交 session 的佩戴统一入口处理（切本机模式/自动切回）。
     */
    private val onWearingReport: (Boolean) -> Unit = {},
    /**
     * 收到「环境音回复播完」标记（[LinkProtocol.MARKER_AMBIENT_TTS_DONE]）：
     * 眼镜端 Lab 回复 TTS 真正播完时上行，AmbientListenCoordinator 据此把静默自动停
     * 定时器对表回 10s —— AI 回合（生成+播报）期间远场字幕帧被眼镜端硬闸全丢，
     * 按「提问后 10s」计时会在第一轮答完前误判静默自动停（只能对话一轮的根因）。
     */
    private val onAmbientTtsDone: () -> Unit = {},
    /**
     * 全 App 共享的 ADB 会话提供者（= `app.cxrL::getAdbShellClient`）。
     *
     * 兜底轮询**必须**复用它，绝不能自建会话：手机侧蓝牙栈对「同一设备 + 同一 SCN」
     * 只允许一条客户端 RFCOMM 通道，自建的第二条会把用户正在用的 ADB 工具 / 屏幕镜像 /
     * 手机投屏会话挤断（实测：自建会话成功建链后 1.5s 内，对端 Tunnel connection closed）。
     */
    private val adbClientProvider: () -> com.rokidlab.phone.adb.AdbShellClient? = { null },
) {
    companion object {
        private const val TAG = "AsrBridgeCoordinator"

        /** AI 文字轮询间隔：主通道为 RFCOMM 推送（毫秒级），文件轮询仅作推送断开时的兜底。
         *  蓝牙隧道（RFCOMM）仅支持单串行连接，高频打隧道会令 5556 等本地端口接收积压溢出被拒，
         *  因此推送通道健康时跳过轮询，断开时才以兜底间隔读取。 */
        private const val AI_ASR_POLL_INTERVAL_MS = 5000L
        /** 隧道异常退避上限：轮询连接失败时指数退避，避免推送断开期间持续打隧道导致 5556 报错 */
        private const val AI_ASR_BACKOFF_MAX_MS = 30_000L
        /** 下行存活探测周期：连接存活期间每 5s 下发一条 ping（AiChannel.TOPIC_PING）。
         *  眼镜端 RokidLink 断线重连后 cxr-service 分发路由可能 stale（订阅返回 0 但实际不投递，
         *  ai_config/tts/show_main 全部静默丢失，仅进程重启可恢复）——RokidLink 以「重连后
         *  150s 内是否收到过任意下行（含本 ping）」判定路由失效并自杀重启。
         *  2026-11-26 省电：间隔由 60s 收紧到 5s —— 眼镜端 IdleExitGuard 15s 无下行即判定
         *  手机已退出并自动停 HUD/退进程，必须保证 Lab 存活期间下行足够密（漏 3 次才误判）。 */
        private const val DOWNLINK_PING_INTERVAL_MS = 5_000L

        /**
         * 「SDK client not ready」升级阈值（tick 数，12 × 5s = 60s，M3）：
         * 重连早期的 NPE 是预期内瞬态（降 D + 计数、不进 LogCollector），
         * 但连续这么久仍未恢复 = 链路真的坏了 —— 打一条 W + 上报 LogCollector 一次，
         * 让长期断链不再静默。
         */
        private const val SDK_NOT_READY_ESCALATE_TICKS = 12L

        /** 远程踢活眼镜推送服务的最小间隔（秒断风暴下防止反复重启眼镜监听） */
        private const val PUSH_RESTART_THROTTLE_MS = 60_000L
        /** 「WiFi 恢复自动切换」踢断防抖窗（眼镜网络震荡连续上报时不形成踢断风暴） */
        private const val WIFI_KICK_DEBOUNCE_MS = 60_000L
        /** ASR 文字文件通道：眼镜端把 ASR_TEXT 追加写入该文件，手机端轮询 tail 读取。
         *  logcat 缓冲会被眼镜高频系统日志数秒内冲掉，文件通道保证可靠读到 */
        private const val GLASSES_ASR_FILE = "/sdcard/Android/data/com.rokidlab.rokidlink/files/ai_asr.log"

        /** 眼镜端 RokidLink external files 目录（与 GLASSES_ASR_FILE 同目录，shell 可写）。
         *  ADB 文件交接引导（sendLabDiscover 兜底）：不经 CXR，空闲期 LabLink 也能引导建连 */
        private const val GLASSES_EXT_FILES_DIR = "/sdcard/Android/data/com.rokidlab.rokidlink/files"
        private const val GLASSES_TOKEN_FILE = "$GLASSES_EXT_FILES_DIR/lablink_token.txt"
        private const val GLASSES_TOKEN_OK_FILE = "$GLASSES_EXT_FILES_DIR/lablink_token_ok.txt"

        /**
         * 写完交接文件后眼镜端轮询周期 2s（LabTokenProvisioner.POLL_MS）：等待引导完成
         * 再放行 AUTH，否则「文件刚写、眼镜还没轮询」的 AUTH 会被拒并触发 60s 拉黑。
         */
        private const val TOKEN_PROVISION_WAIT_MS = 3_000L
        private const val KEY_LAST_ASR_TS = "ai_asr_last_ts"

        /** 眼镜端「双击退出对话窗口」时经 RFCOMM 推送通道上行到手机的音乐停止标记 */
        private val MUSIC_STOP_MARKER = LinkProtocol.MARKER_MUSIC_STOP
        /**
         * 眼镜端「用户关闭助手/退出对话」时经 RFCOMM 推送通道上行到手机的中止标记：
         * 手机收到后停止音乐、下发 tts_stop 停眼镜端播报，并取消正在运行的 Lab 模型请求
         * （bump aiGenSeq 让 deepSeekThread 在检查点自弃），避免退出后模型继续生成、
         * 跑完又下行 tts_play 造成"关了助手语音还复活"。
         */
        private val ABORT_AI_MARKER = LinkProtocol.MARKER_ABORT_AI
        /**
         * 眼镜端「按键拍照答题」控制指令：经 RFCOMM 推送通道（AsrPushServer）上行，
         * 独立于 AI App 网关（custom cmd 的 rokidlab_photo_ask 可能被网关过滤收不到），
         * 且与 Sys_App_Resume_Change 不同——仅按键才发送，可严格区分「拍照意图」。
         */
        private val PHOTO_ASK_MARKER = LinkProtocol.MARKER_PHOTO_ASK
        /** ASR 识别完成信号（眼镜端 AsrPushServer.CTRL_ASR_READY，经 RFCOMM 通道推送） */
        /** AIUI 页面工具调用上行：本前缀 + JSON 载荷 {cbId,name,args}。
         *  与其他标记不同，它是【前缀】而非整条相等 —— 后面跟着工具参数。 */
        private val TOOL_CALL_PREFIX = LinkProtocol.MARKER_TOOL_CALL
        /** ink 0.20 配套：页面工具结果上行前缀（与 RokidLink LinkProtocol 双端同源） */
        private val PAGE_TOOL_RESULT_PREFIX = LinkProtocol.MARKER_PAGE_TOOL_RESULT
        private val ASR_READY_MARKER = LinkProtocol.MARKER_ASR_READY
        /**
         * 连续对话续听标记（眼镜端 → 手机端）：眼镜端 Lab 回复 TTS 播完后推送，
         * 手机端据此下发 `TTS_AudioFinished` 让官方重开拾音（详见
         * [LinkProtocol.MARKER_CONTINUE_DIALOG] 与 [onContinueDialog]）。
         */
        private val CONTINUE_DIALOG_MARKER = LinkProtocol.MARKER_CONTINUE_DIALOG
        /** 回复播完空闲退出标记（连续对话关，整条相等，见 [onReplyIdleExit]） */
        private val REPLY_IDLE_EXIT_MARKER = LinkProtocol.MARKER_REPLY_IDLE_EXIT
        /** 眼镜 WiFi 真实状态上报（前缀 + JSON，见 [onGlassesWifiReport]） */
        private val GLASSES_WIFI_MARKER = LinkProtocol.MARKER_GLASSES_WIFI
        /** 抬头唤醒「打开 AI 助手」标记（眼镜端 → 手机端，见 [onOpenAi]） */
        private val OPEN_AI_MARKER = LinkProtocol.MARKER_OPEN_AI
        /**
         * 环境音转写上行（眼镜端 → 手机端）：前缀 + JSON 载荷 {content, final, number}。
         * 与 TOOL_CALL 一样是【前缀】而非整条相等。
         */
        private val AMBIENT_TEXT_PREFIX = LinkProtocol.MARKER_AMBIENT_TEXT
        /** 环境音回复播完标记（整条相等，见 [onAmbientTtsDone]） */
        private val AMBIENT_TTS_DONE_MARKER = LinkProtocol.MARKER_AMBIENT_TTS_DONE

        /**
         * 相同文字的「回声抑制」窗口（毫秒）。
         *
         * 只用于抑制双通道（RFCOMM 推送 + ADB 文件轮询）对【同一次识别】的重复上报，
         * 不再作为丢弃用户重复指令的依据：用户连说两次「停止播放」应当执行两次。
         * 真正的「上一条还没处理完」判定交由 [asrHandlingSince]（见 [onAsrText]）。
         */
        private const val ASR_DUP_ECHO_MS = 1500L

        /**
         * 「上一条 ASR 仍在处理中」的最长判定时间（毫秒）。
         * 处理中又来了完全相同的文字才丢弃（避免并发触发两次 AI 下行加剧链路竞态）；
         * 加超时上限是防止异常路径下标志卡死，导致该指令被永久吞掉。
         */
        private const val ASR_HANDLING_MAX_MS = 90_000L

        /**
         * 「上一条同文刚处理完」的回声抑制窗（毫秒）。
         *
         * 覆盖「同一次语音经不同入口重复到达、且上一次已处理完」的场景：
         * 手机端输入与眼镜 ASR 推送同文并发（2026-09-21 实测：手机 07.96 处理完成，
         * 眼镜对同一次识别的推送被 RFCOMM 下行拥塞缓冲 3.5s，11.43 才送达 —— 仅隔 160ms，
         * 旧的「处理中」判定与 1500ms 接收回声窗全部失效，导致同一句出现两轮问答）。
         * 上条同文刚答完 [ASR_DONE_ECHO_MS] 内又来同文按回声丢弃；
         * 用户真实重试（同指令再说一遍）通常间隔更久或发生在上条无响应时（已被
         * asrHandling 判定覆盖），不受影响。
         */
        private const val ASR_DONE_ECHO_MS = 5_000L

        /** start() 重入防抖窗口：连接建立期 onConnected 与显式调用会连着调两次 start()，
         *  两次都会新建 AsrPushClient 抢同一条 RFCOMM 通道，反而把通道搞断。 */
        private const val START_DEBOUNCE_MS = 1500L

        /** 兜底轮询退避期间的分片唤醒粒度（毫秒）：推送恢复时最多等这么久就补读一次 */
        private const val POLL_WAKE_STEP_MS = 500L
    }

    private var pollJob: Job? = null
    private var pushClient: AsrPushClient? = null

    /** 上次「WiFi 恢复自动切换通道」踢断时刻（防 GLASSES_WIFI 帧风暴：60s 内只踢一次） */
    @Volatile private var lastWifiKickAt = 0L

    /**
     * LabLink 客户端（v3.1 重构旁路）：与旧推送通道并行新建、旧路不删。
     * 会话活跃时眼镜端把上行消息改走 asr 流（AsrPushServer 内的分流缝），
     * 本类经同一 [handlePushText] 分发 —— 上层无感知、无重复投递。
     */
    private var labLinkClient: LabLinkClient? = null

    /** 能力通告重试（会话建立后白名单迟迟不到时重发 TOPICS?，见 [scheduleTopicsRetry]） */
    private var topicsProbeJob: Job? = null

    private var pingJob: Job? = null
    private var lastAsrText = ""
    private var lastAsrTextAt = 0L

    /**
     * ASR 文字单消费者串行队列 + 去重判定锁。
     *
     * 三路入口（RFCOMM 推送 / ADB 文件补读 / CXR 全局指令）原先各自 `Thread{}.start()`
     * 或 `appScope.launch{}` 裸投递：既无排序（后发先至），又让「检查 lastAsrText → 写入
     * lastAsrText」的 check-then-act 在多线程下竞态（同一句话可触发两次 AI 下行）。
     * 现在全部经 [onAsrText] 入队到本单线程，严格 FIFO 且去重判定天然串行。
     */
    private val asrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "asr-text-consumer").apply { isDaemon = true }
    }
    private val dedupeLock = Any()

    /** 是否处于可接收状态（start→true / stop→false）：stop 后丢弃队列中未处理的陈旧文字 */
    @Volatile private var accepting = false

    /** 上一条 ASR 是否仍在由会话层处理（AI 下行耗时数秒）：处理中又来同文才吞 */
    @Volatile private var asrHandling = false
    @Volatile private var asrHandlingSince = 0L

    /** 上一条 ASR 处理结束时刻（[ASR_DONE_ECHO_MS] 同文回声抑制窗的起点） */
    @Volatile private var lastHandledAtMs = 0L

    /** start() 防抖：记录上次真正执行 start 的时刻 */
    private var lastStartAtMs = 0L

    /** 推送通道上一次是否处于断连态：用于检测「断连→恢复」以触发兜底补读 */
    @Volatile private var pushWasDown = false

    /** 推送恢复时置位，打破兜底轮询退避，立刻补读一次积压文件 */
    @Volatile private var catchUpRequested = false

    /** 上次远程踢活眼镜推送服务的时刻（节流，避免秒断风暴下反复重启眼镜端监听） */
    @Volatile private var lastPushRestartAtMs = 0L

    /**
     * ASR 文字入口（三路共用：push 推送 / 文件轮询 / CXR 全局指令监听）。
     *
     * 仅做入队（非阻塞）：三路可能来自 RFCOMM 读线程、轮询协程、SDK binder 线程，
     * 统一投递到 [asrExecutor] 单消费者串行执行 —— 保证严格 FIFO（不再后发先至），
     * 并让去重判定与下游触发在同一线程串行（消除 check-then-act 竞态）。
     */
    fun onAsrText(text: String) {
        if (!accepting) {
            Log.i(TAG, "onAsrText: dropped (bridge not accepting)")
            return
        }
        asrExecutor.execute { processAsrText(text) }
    }

    /**
     * 单消费者线程内执行：去重判定 + 交下游。
     *
     * 丢弃判定（与原 3s 硬窗口语义不同）：仅当「文字与上次相同 **且** 上一条仍在处理中」
     * 才丢弃——防止同一句话被双通道（push+文件）或链路回声重复触发两次 AI 下行、加剧链路竞态。
     * 上一条已处理完（或已超时保护）时，用户连说两遍同一指令（如「停止播放」「停止播放」）
     * 应当执行两遍，不再被当成重复指令吞掉。
     */
    private fun processAsrText(text: String) {
        try {
            if (!accepting) return
            synchronized(dedupeLock) {
                val now = System.currentTimeMillis()
                val stillHandling = asrHandling && (now - asrHandlingSince) < ASR_HANDLING_MAX_MS
                if (text == lastAsrText && stillHandling) {
                    Log.i(TAG, "onAsrText: same text while previous still handling, skip (last=${lastAsrTextAt})")
                    return
                }
                // 处理完成后的同文回声抑制：上条同文刚答完数秒内又到同文，
                // 是同一次识别经拥塞缓冲/其他入口的迟到回声，不是用户的新指令
                if (text == lastAsrText && lastHandledAtMs > 0 && (now - lastHandledAtMs) < ASR_DONE_ECHO_MS) {
                    Log.i(TAG, "onAsrText: same text ${now - lastHandledAtMs}ms after previous handled, skip as echo")
                    lastAsrTextAt = now
                    return
                }
                lastAsrText = text
                lastAsrTextAt = now
            }
            // 交给真正的下游处理器（会话的 AI 对话分发核心）。切勿写成 onAsrText(text)——
            // 那会递归调用本方法自身导致 StackOverflow。
            asrDeliver(text)
        } catch (e: Exception) {
            Log.e(TAG, "onAsrText error", e)
            LogCollector.e(TAG, "ASR 文字分发失败（下游异常，该条已丢弃）: ${text.take(60)}", e)
        }
    }

    /**
     * 由会话层在处理开始/结束时调用，标记当前 ASR 是否仍在处理。
     * 据此决定后续相同文字是否丢弃（见 [onAsrText]）。
     */
    fun markAsrHandling(busy: Boolean) {
        asrHandling = busy
        if (busy) {
            asrHandlingSince = System.currentTimeMillis()
        } else {
            lastHandledAtMs = System.currentTimeMillis()
        }
    }

    /**
     * 启动 ASR 桥接（文件轮询兜底 + RFCOMM 推送主通道 + 下行存活 ping）。
     *
     * 重入防抖：连接建立期 [onConnected] 回调与显式调用可能连着两次进入（间隔 <
     * [START_DEBOUNCE_MS]），第二次直接忽略——避免重复创建 [AsrPushClient] 抢同一条
     * RFCOMM 通道把通道搞断（实测 21:28:46 两个 push client 争相连接致 read failed）。
     * 注意：cleanup/stop 会把 lastStartAtMs 归零，因此「stop 后重新 start」不受防抖影响。
     */
    /**
     * 链路就绪 / 本端刚下发过 AI 序列时调用：推送长连接未连通则立刻重连一次。
     *
     * 真机实测（2026-11-26 22:04）：推送通道未连通时眼镜端 `pushControl(__LAB_ASR_READY__)`
     * 返回 NO_CLIENT、ASR 文字只能走文件兜底 → 表现为「必须在手机发一条消息，语音才通」。
     * 内部退避最长 30s，链路就绪时应立即重连（复用同一 client，满足单连接约束）。
     */
    fun ensurePushUp() {
        // 下行 ping 存活兜底：探针周期（60s）兜一次，防止 ping job 因 stop/重启竞态丢失后
        // 眼镜端 IdleExitGuard 误判手机已退出（15s 无下行即退进程）
        if (pingJob?.isActive != true) {
            Log.i(TAG, "ensurePushUp: downlink ping job missing, restart")
            startDownlinkPing()
        }
        if (pushClient?.isConnected == true) return
        if (pushClient == null) {
            Log.i(TAG, "ensurePushUp: no push client, start bridge")
            start()
            return
        }
        Log.i(TAG, "ensurePushUp: push channel down, kick reconnect")
        pushClient?.kickReconnect()
    }

    /**
     * 使用中 WiFi 恢复自动切换通道（修复2，2026-11-27 需求）。
     *
     * 眼镜端 GlassesWifiReporter 上报「已连上 WiFi」且当前推送通道还挂在蓝牙 RFCOMM 上时，
     * 踢断当前连接 → 3s 后重连 → openChannel 优先探测 WiFi 直连（7660）自动完成切换。
     *
     * 三道护栏：
     *  - 桥未在跑 / 推送未建链：不踢（退避重连每次都会重探 WiFi，踢了也没增益）；
     *  - 已在 WiFi 上：不踢（GLASSES_WIFI 帧在 WiFi 通道上也会周期到达）；
     *  - 60s 防抖：眼镜端网络震荡时连续上报不形成踢断风暴（每次踢断推送闪断 1~2s）。
     */
    fun onGlassesWifiLive(connected: Boolean) {
        if (!connected) return
        val pc = pushClient ?: return
        if (!pc.isConnected || pc.isOnWifi) return
        val now = System.currentTimeMillis()
        if (now - lastWifiKickAt < WIFI_KICK_DEBOUNCE_MS) return
        lastWifiKickAt = now
        Log.i(TAG, "glasses WiFi live, kick push channel switch RFCOMM -> WiFi")
        pc.kickChannelSwitch()
    }

    fun start() {
        val now = System.currentTimeMillis()
        if (now - lastStartAtMs < START_DEBOUNCE_MS) {
            Log.w(TAG, "start: ignored re-entrant call within ${START_DEBOUNCE_MS}ms (last ${now - lastStartAtMs}ms ago)")
            return
        }
        lastStartAtMs = now
        accepting = true
        pollJob?.cancel()
        pollJob = appScope.launch(Dispatchers.IO) {
            val prefs = appContext.getSharedPreferences("adb_prefs", 0)
            var lastTs = prefs.getLong(KEY_LAST_ASR_TS, 0L)
            // 隧道异常退避：连接失败时逐步拉大间隔（5s→10s→…→30s），
            // 推送断开期间不再固定 5s 打一次隧道，避免 5556 本地端口积压溢出
            var backoffMs = AI_ASR_POLL_INTERVAL_MS
            // 分片退避：catchUpRequested 置位（推送恢复）时立刻跳出，不等满退避
            suspend fun delayInterruptible(ms: Long) {
                var left = ms
                while (left > 0 && isActive && !catchUpRequested) {
                    val step = POLL_WAKE_STEP_MS.coerceAtMost(left)
                    delay(step)
                    left -= step
                }
            }
            while (isActive) {
                try {
                    val pushUp = pushClient?.isConnected == true
                    // 断连→恢复：断连期间眼镜端写入文件的 ASR 文字积压在文件里无人读，
                    // 恢复后必须立刻补读一次，否则这些文字永久丢失（眼镜已显示提问却等不到回复）。
                    if (!pushUp || catchUpRequested) {
                        catchUpRequested = false
                        val r = readAiAsrBridgeTextOnce(lastTs)
                        if (r != null) {
                            if (r.tunnelOk) {
                                backoffMs = AI_ASR_POLL_INTERVAL_MS
                            } else {
                                backoffMs = (backoffMs * 2).coerceAtMost(AI_ASR_BACKOFF_MAX_MS)
                                Log.w(TAG, "ASR tunnel unavailable, backoff to ${backoffMs}ms")
                            }
                            r.texts.forEach { (ts, text) ->
                                lastTs = ts
                                prefs.edit().putLong(KEY_LAST_ASR_TS, ts).apply()
                                Log.i(TAG, "ASR via ADB bridge (fallback${if (!pushUp) "/catch-up" else ""}): $text")
                                // 入队到 ASR 单消费者串行队列（严格 FIFO）：下游含下行 sleep + DeepSeek join
                                // 耗时数秒，放队列既避免阻塞轮询线程，又保证积压多条按序处理
                                onAsrText(text)
                            }
                        }
                    } else {
                        // 推送健康：复位退避
                        backoffMs = AI_ASR_POLL_INTERVAL_MS
                    }
                    // 刷新断连态游标（供下一次循环判断恢复）
                    pushWasDown = !pushUp
                } catch (e: Exception) {
                    Log.e(TAG, "aiAsrBridge poll error", e)
                    LogCollector.e(TAG, "ASR 文件兜底轮询异常", e)
                    backoffMs = (backoffMs * 2).coerceAtMost(AI_ASR_BACKOFF_MAX_MS)
                }
                delayInterruptible(backoffMs)
            }
        }
        // 推送通道：WiFi 直连优先、第二 RFCOMM 兜底的长连接，毫秒级实时接收眼镜端推送（正常主通道）。
        // 眼镜端推送成功时不会写文件，轮询自然无新数据；推送失败才写文件由轮询兜底。
        // onConnected 在每次建链/重连成功时回调：置 catchUpRequested 让兜底轮询立刻补读
        // 断连期间积压的文件文字（替代旧实现「推送恢复就放心不再读文件」导致的丢字）。
        pushClient?.stop()
        // 推送文本分发逻辑抽成方法 dispatchPushText：旧 AsrPushClient 与 LabLink asr 流共用同一入口
        pushClient = AsrPushClient(appContext, { text -> dispatchPushText(text) },
        // WiFi 直连所需的眼镜 IP：每次重连都重新取（眼镜 IP 是上线后才上报的）。
        // 取不到（空串）时 AsrPushClient 直接走 RFCOMM，行为与旧版一致。
        wifiIpProvider = { (appContext as? LabApplication)?.glassesIp.orEmpty() },
        // RFCOMM 推送监听假死（连续秒断）：经仍健康的 CXR 通道远程踢活眼镜端 AsrPushServer
        onChannelDead = { requestGlassesPushRestart() },
    ) {
        // 推送建链/重连成功：唤醒兜底轮询补读积压文字
        catchUpRequested = true
    }
        pushClient?.start()
        // ── LabLink 客户端（v3.1 数据面）──
        // 令牌先经 CXR ll_discover 引导（sendLabDiscover），再 WiFi 直连/蓝牙隧道兜底建连。
        // 上行：眼镜端 AsrPushServer 检测到会话后把 ASR/标记改走 asr 流，回到本类
        //       dispatchPushText —— 上层零改动。
        // 下行：建连后在 ctl 流请求眼镜端通告「可迁移 topic」，LabDownlinkRouter 只对
        //       这些 topic 把 rawSendCustomCmd 改道；会话死亡即清空白名单自动回落 CXR。
        labLinkClient?.let { old ->
            old.stop()
            LabDownlinkRouter.unbind(old)
        }
        val newClient = LabLinkClient(
            wifiIpProvider = { (appContext as? LabApplication)?.glassesIp.orEmpty() },
            // 持久化令牌：生成一次全程复用（Prefs）。空闲期 CXR 链路不在时无需重新引导，
            // LabLink 断线重连直接 AUTH —— 独立蓝牙线路（佩戴上报）空闲可用的前提。
            tokenOverrideB64 = (appContext as? LabApplication)?.labLinkTokenB64
                ?.takeIf { it.isNotBlank() },
            rfcommLocalPortProvider = {
                // 专用 SCN：不与 5556/7660/8849 抢同一条 RFCOMM 客户端通道
                (appContext as? LabApplication)?.routeManager?.tunnelToLabLink()
            },
            provisionSession = { sendLabDiscover() },
            onMessage = { streamId, payload ->
                when (streamId) {
                    com.rokidlab.protocol.Channels.ASR -> {
                        val text = String(payload, Charsets.UTF_8)
                        Log.i(TAG, "ASR via LabLink: $text")
                        dispatchPushText(text)
                    }
                    Channels.CTL -> {
                        // 能力通告：眼镜端订阅表是下行路由白名单的唯一真值来源
                        ControlMessage.parseTopics(payload)?.let { LabDownlinkRouter.onTopics(it) }
                        // 镜腿折叠/展开：眼镜端 WearStatusReporter 经专用蓝牙隧道上报。
                        // 严格整串匹配（parseWear），不会误吃 topic 通告；重复态由 session 幂等吞掉。
                        ControlMessage.parseWear(payload)?.let { wearing ->
                            Log.i(TAG, "wear report via LabLink: wearing=$wearing")
                            onWearingReport(wearing)
                        }
                    }
                }
            },
            onSessionUp = {
                // 断连期间眼镜端可能积压（推送失败写文件）：与旧推送通道同款补读语义
                catchUpRequested = true
                // 每次建连都重新请求白名单（重连后绝不继承上一轮，防陈旧路由）
                val ok = labLinkClient?.send(
                    Channels.CTL,
                    ControlMessage.topicsRequest(),
                ) == true
                Log.i(TAG, "LabLink topics request sent: $ok")
                // 首次请求可能撞上「反向链路刚断/通告帧被吞」：白名单为空时 2s 后重发，
                // 最多 3 次；仍不到就显式告警，不再让「下行 100% 回落 CXR」静默假绿。
                scheduleTopicsRetry()
            },
            onSessionDown = { reason ->
                topicsProbeJob?.cancel()
                LabDownlinkRouter.clearTopics()
                // 窗口结算：把「本会话改道了多少帧」在断链瞬间打出来，
                // 与眼镜端 onSessionDown 的 delivered 收尾日志直接对账。
                LabDownlinkRouter.logWindowEnd(reason)
                Log.i(TAG, "LabLink session down ($reason) — downlink falls back to CXR")
            },
            logFn = { Log.i(TAG, it) },
            provisionFailureReason = { lastDiscoverFailure },
            // 眼镜端 APK 经眼镜 RokidLink 的 LabToolProvider 发来的工具调用流由本客户端执行
            context = appContext,
        )
        labLinkClient = newClient
        LabDownlinkRouter.bind(newClient)
        newClient.start()
        Log.i(TAG, "start: started (push + file fallback + lablink)")
        // 连接期启动下行存活探测（链接断开/清理时随 stop() 一起停止）
        startDownlinkPing()
    }

    /**
     * @param keepLabLink 折叠自动切本机模式时为 true：保留 LabLink 客户端（专用蓝牙隧道），
     *   否则展开事件（WearStatusReporter 经 ctl 流上报）收不到、自动切回无从触发。
     *   此时只停推送长连接 + 文件轮询，下行路由白名单随会话死亡自动回落 CXR；
     *   用户手动切本机模式用默认值 false —— 完全停桥，行为不变。
     */
    fun stop(keepLabLink: Boolean = false) {
        accepting = false
        pollJob?.cancel()
        pollJob = null
        topicsProbeJob?.cancel()
        topicsProbeJob = null
        pushClient?.stop()
        pushClient = null
        if (!keepLabLink) {
            labLinkClient?.stop()
            labLinkClient?.let { LabDownlinkRouter.unbind(it) }
            labLinkClient = null
            LabDownlinkRouter.clearTopics() // 双保险：stop 路径也必须让下行立刻回落 CXR
            stopDownlinkPing()
        }
        pushWasDown = false
        catchUpRequested = false
        asrHandling = false
        lastStartAtMs = 0L
    }

    /**
     * 能力通告重试 + 缺失告警（2026-11-06 真机第二轮验证驱动）。
     *
     * 真机现象：眼镜端三次发出 25 个 topic 的通告，手机端零次收到，会话仍显示 ACTIVE、
     * 功能全走 CXR，日志里没有任何异常 —— 「零容忍指标全 0」其实是零覆盖的静默假绿。
     * 现在白名单为空时每 2s 重发一次 TOPICS?（最多 3 次），通告一旦到达立即停止；
     * 三轮仍为空则显式告警，让「下行根本没走 LabLink」在日志里可见。
     */
    private fun scheduleTopicsRetry() {
        topicsProbeJob?.cancel()
        topicsProbeJob = appScope.launch {
            var attempt = 0
            while (attempt < 3 && isActive) {
                delay(2_000)
                if (!isActive) return@launch
                val client = labLinkClient ?: return@launch
                if (!client.hasActiveSession || LabDownlinkRouter.hasTopics()) return@launch
                attempt++
                val ok = client.send(Channels.CTL, ControlMessage.topicsRequest()) == true
                Log.i(TAG, "LabLink topics request retry #$attempt sent: $ok (${client.snapshot()})")
            }
            if (labLinkClient?.hasActiveSession == true && !LabDownlinkRouter.hasTopics()) {
                Log.w(TAG, "LabLink topics announce missing after 3 retries — downlink stays on CXR (no LabLink traffic)")
            }
        }
    }

    /**
     * 经 CXR `ll_discover` 下发 LabLink 会话令牌（幂等；随官方配对链路分发 ⇒
     * 同网段任意主机拿不到 ⇒ 无法挤占 LabLink 数据面，docs §5）。
     * 返回 false = 链路不可用/发送失败，LabLinkClient 本轮跳过建连
     * （避免对着未引导令牌的端点白吃 AUTH 失败拉黑）。
     *
     * ⚠️ 每个早退分支都必须写 [lastDiscoverFailure]：原实现三处静默 return false，
     * headless（CXR 未连接）时外部只看到每轮一条 `not delivered`，分不清是
     * 「没链路 / 没连上 / 客户端没起来」。日志统一由 LabLinkClient 里的
     * ProvisionFailureLogger 打（同原因节流），这里只负责给出准确原因。
     */
    @Volatile
    private var lastDiscoverFailure: String? = null

    private fun sendLabDiscover(): Boolean {
        val link = linkProvider()
        val client = labLinkClient ?: return discoverBlocked(DiscoverReasons.NO_CLIENT)
        if (link != null && linkAlive()) {
            val fields = AiChannel.encodeLabDiscover(client.sessionTokenB64, LabLinkClient.GLASSES_PORT)
            val caps = Caps().also { c -> fields.forEach { c.write(it) } }
            try {
                // 按条加锁与下行主链路（KeyDown/open/ASR/TTS/ping）串行，避免插进指令序列中间
                val r = synchronized(cmdLock) { link.sendCustomCmd(AiChannel.TOPIC_LAB_DISCOVER, caps) }
                if (r == 0) {
                    lastDiscoverFailure = null
                    Log.d(TAG, "ll_discover sent (token=${client.sessionTokenB64.take(8)}…, port=${LabLinkClient.GLASSES_PORT})")
                    return true
                }
                Log.w(TAG, "ll_discover sendCustomCmd -> $r")
            } catch (e: Exception) {
                Log.w(TAG, "ll_discover send failed: ${e.message}")
            }
        } else {
            lastDiscoverFailure = if (link == null) DiscoverReasons.NO_LINK else DiscoverReasons.LINK_DOWN
        }
        // CXR 链路不可用/发送失败：ADB 文件交接兜底（2026-12-02 独立蓝牙线路）。
        // 手机把令牌写进 RokidLink external files（同一 ADB 通道已在读 ai_asr.log），
        // 眼镜端 LabTokenProvisioner 轮询就地 provisionToken —— 不经 CXR，空闲期可用。
        return adbFallbackProvision(client.sessionTokenB64)
    }

    private fun adbFallbackProvision(tokenB64: String): Boolean {
        val adb = runCatching { adbClientProvider() }.getOrNull()
        if (adb == null) {
            return discoverBlocked("adb unavailable (no shared session)")
        }
        return try {
            // 已引导回执：眼镜端已 provision 同值令牌，直接放行 AUTH，不重写不空等
            val ok = adb.executeShellCommand("cat $GLASSES_TOKEN_OK_FILE 2>/dev/null", 5_000).trim()
            if (ok == tokenB64) return true
            val writeCmd = "mkdir -p $GLASSES_EXT_FILES_DIR && printf '%s' '$tokenB64' > $GLASSES_TOKEN_FILE"
            adb.executeShellCommand(writeCmd, 10_000)
            // printf 失败不报错：cat 回读比对确认真的写进去了
            val readback = adb.executeShellCommand("cat $GLASSES_TOKEN_FILE 2>/dev/null", 5_000).trim()
            if (readback != tokenB64) {
                return discoverBlocked("adb token file write mismatch")
            }
            Log.i(TAG, "lab token handed off via ADB file, waiting glasses poll (${TOKEN_PROVISION_WAIT_MS}ms)")
            Thread.sleep(TOKEN_PROVISION_WAIT_MS)
            true
        } catch (e: Exception) {
            discoverBlocked("adb fallback failed: ${e.message}")
        }
    }

    private fun discoverBlocked(reason: String): Boolean {
        lastDiscoverFailure = reason
        return false
    }

    /**
     * 推送文本分发（旧 AsrPushClient 与 LabLink asr 流共用同一入口）。
     * 方法体由 start() 中的内联 lambda 迁出：分发体较长且含标记分流，方法形态下
     * `return` 合法（lambda 赋值上下文禁止带标签 return，编译实证）。
     * 运行线程：旧推送读线程 / LabLink 读线程 —— 耗时分支自行切后台线程（保持原纪律）。
     */
    private fun dispatchPushText(text: String) {
        try {
            // AIUI 页面工具调用（前缀 + JSON 载荷）：不是 ASR 文字，必须最先分流，
            // 否则会被当成用户提问送进对话链路。
            if (text.startsWith(TOOL_CALL_PREFIX)) {
                val payload = text.substring(TOOL_CALL_PREFIX.length)
                Log.i(TAG, "AIUI tool call via push channel: ${payload.take(160)}")
                // 工具可能走外网耗时数秒，切后台线程，避免阻塞 RFCOMM 读线程
                namedThread("asr-tool-call", daemon = true, start = true) { onToolCall(payload) }
                return
            }
            // ink 0.20 配套：页面工具执行结果上行（call_page_tool 工具的应答帧）。
            // 直接同线程唤醒等待者（AiuiPageToolBridge.onResult 只是入队，无 IO），
            // 语义与 TOOL_CALL 分流同级：不能漏进 ASR 文字链路。
            if (text.startsWith(PAGE_TOOL_RESULT_PREFIX)) {
                val payload = text.substring(PAGE_TOOL_RESULT_PREFIX.length)
                Log.i(TAG, "AIUI page tool result via push channel: ${payload.take(160)}")
                AiuiPageToolBridge.onResult(payload)
                return
            }
            // 眼镜 WiFi 真实状态上报（设置卡实时显示用）：轻量回调无 IO，同线程直调即可。
            if (text.startsWith(GLASSES_WIFI_MARKER)) {
                val payload = text.substring(GLASSES_WIFI_MARKER.length)
                Log.i(TAG, "glasses wifi report via push channel: ${payload.take(160)}")
                runCatching { onGlassesWifiReport(payload) }
                    .onFailure { Log.w(TAG, "onGlassesWifiReport failed: ${it.message}") }
                return
            }
            // 用户关闭助手标记（眼镜端双击退出对话窗口时推送，新版）：
            // 停止音乐 + 停眼镜端播报 + 取消运行中的 Lab 模型请求
            if (text == ABORT_AI_MARKER) {
                Log.i(TAG, "Abort-AI marker received from glasses (assistant closed by user)")
                MusicPlayerController.stop()
                onAbortAi()
                return
            }
            // 音乐停止标记：眼镜端双击退出对话窗口时推送，收到后停止手机端音乐播放
            if (text == MUSIC_STOP_MARKER) {
                Log.i(TAG, "Music stop marker received from glasses (conversation exited)")
                MusicPlayerController.stop()
                return
            }
            // 拍照答题标记：眼镜端镜腿按键时经 RFCOMM 通道推送（可靠区分按键意图，
            // 不依赖 AI App 网关，也不会被真实 resume 事件误触发）
            if (text == PHOTO_ASK_MARKER) {
                Log.i(TAG, "Photo-ask marker received via RFCOMM push channel")
                // 拍照+OCR+AI 全流程耗时数秒，切后台线程执行，避免阻塞 RFCOMM 读线程。
                // 该线程是未捕获异常的终点：外层 catch 只覆盖 RFCOMM 读线程，捕不到这里抛出的
                // 异常（子线程异常走默认 UncaughtExceptionHandler → 直接崩进程），必须自己兜住；
                // 同时设为 daemon，避免拍照流程阻塞时拖住进程退出。
                Thread {
                    try {
                        onPhotoAsk()
                    } catch (e: Throwable) {
                        Log.e(TAG, "onPhotoAsk failed", e)
                        LogCollector.e(TAG, "拍照答题流程异常", e)
                    }
                }.apply { name = "photo-ask"; isDaemon = true }.start()
                return
            }
            // ASR 识别完成信号：眼镜端收到官方 ASR_End 后推送，此刻官方识别已完成。
            // 眼镜端 KeyButtonService 已同步本地接管（interruptOfficialLocally + openAiSession +
            // showAiUserText 显示提问），此处只记录不再重复打断——若再发 Ai/open（startNewTalk）
            // 会与眼镜端本地 open 竞态，重置官方会话导致后续 TTS_Result 回复文字不显示
            // （语音正常但文字丢失，实测 12:03 双 open 竞态）。
            if (text == ASR_READY_MARKER) {
                Log.i(TAG, "ASR_READY received via RFCOMM push (glasses already took over, skip interrupt)")
                return
            }
            // 连续对话续听标记：眼镜端 Lab 回复 TTS 播完 → 由手机端下发 TTS_AudioFinished，
            // 让官方 AudioFinishedHandler 重开拾音（眼镜本机发这帧官方收不到，见常量注释）。
            // 必须切后台线程：sendCustomCmd 在链路半开时可能阻塞到超时，
            // 同步执行会卡死 RFCOMM 读线程导致后续 ASR 文字全部丢失。
            if (text == CONTINUE_DIALOG_MARKER) {
                Log.i(TAG, "continue-dialog marker received via RFCOMM push (TTS playback finished)")
                Thread {
                    try {
                        onContinueDialog()
                    } catch (e: Throwable) {
                        Log.e(TAG, "onContinueDialog failed", e)
                    }
                }.apply { name = "continue-dialog"; isDaemon = true }.start()
                return
            }
            // 回复播完空闲退出标记（连续对话关）：手机端下发官方 control_screen=off
            // （先 exitAI 退出助手、再息屏）。切后台线程，避免 sendCustomCmd 在链路
            // 半开时阻塞 RFCOMM 读线程把后续 ASR 文字全丢掉。
            if (text == REPLY_IDLE_EXIT_MARKER) {
                Log.i(TAG, "reply-idle-exit marker received via RFCOMM push (screen off + exit assistant)")
                Thread {
                    try {
                        onReplyIdleExit()
                    } catch (e: Throwable) {
                        Log.e(TAG, "onReplyIdleExit failed", e)
                    }
                }.apply { name = "reply-idle-exit"; isDaemon = true }.start()
                return
            }
            // 抬头唤醒「打开 AI 助手」标记：眼镜端只负责检测，实际开界面由手机端下发入站帧完成
            // （出站帧进不了官方分发器，见常量注释）。切后台线程，避免 sendCustomCmd
            // 在链路半开时阻塞住 RFCOMM 读线程、把后续 ASR 文字全丢掉。
            if (text == OPEN_AI_MARKER) {
                Log.i(TAG, "open-ai marker received via RFCOMM push (head-up wake)")
                Thread {
                    try {
                        onOpenAi()
                    } catch (e: Throwable) {
                        Log.e(TAG, "onOpenAi failed", e)
                    }
                }.apply { name = "headup-open-ai"; isDaemon = true }.start()
                return
            }
            // 环境音回复播完标记：眼镜端 Lab 回复 TTS 真正播完时上行，
            // 手机端把聆听模式静默定时对表回 10s（切后台线程，不阻塞 RFCOMM 读线程）。
            if (text == AMBIENT_TTS_DONE_MARKER) {
                Log.i(TAG, "ambient tts-done marker received via RFCOMM push (re-arm silence timer)")
                Thread {
                    try {
                        onAmbientTtsDone()
                    } catch (e: Throwable) {
                        Log.e(TAG, "onAmbientTtsDone failed", e)
                    }
                }.apply { name = "ambient-tts-done"; isDaemon = true }.start()
                return
            }
            // 环境音转写帧：眼镜端官方字幕链路的结果（前缀 + JSON）。切后台线程：
            // onAmbientFrame 做 JSON 解析，且不能阻塞 RFCOMM 读线程。
            if (text.startsWith(AMBIENT_TEXT_PREFIX)) {
                val payload = text.substring(AMBIENT_TEXT_PREFIX.length)
                Thread {
                    try {
                        onAmbientText(payload)
                    } catch (e: Throwable) {
                        Log.e(TAG, "onAmbientText failed", e)
                    }
                }.apply { name = "ambient-text"; isDaemon = true }.start()
                return
            }
            // 更新去重游标：推送文字无真实时间戳，用接收时刻作为游标，
            // 防止轮询兜底读到同一条文字重复处理（眼镜端推送失败写文件的场景）。
            val prefs = appContext.getSharedPreferences("adb_prefs", 0)
            prefs.edit().putLong(KEY_LAST_ASR_TS, System.currentTimeMillis()).apply()
            Log.i(TAG, "ASR via push channel: $text")
            onAsrText(text)
        } catch (e: Exception) {
            Log.e(TAG, "asr push handle error", e)
            LogCollector.e(TAG, "ASR 推送通道消息处理异常", e)
        }
    }

    // ──────────────────────────────────────────────
    //  下行存活探测（ping）：驱动眼镜端 RokidLink 断线自愈
    // ──────────────────────────────────────────────

    /** 启动下行存活探测：连接存活期间每 DOWNLINK_PING_INTERVAL_MS（60s）下发一条
     *  AiChannel.TOPIC_PING 空消息。眼镜端 RokidLink 收到即刷新下行活性；
     *  断线重连后若分发路由 stale（收不到任何下行）则在观察窗口到期后自杀重启。 */
    private fun startDownlinkPing() {
        pingJob?.cancel()
        pingJob = appScope.launch(Dispatchers.IO) {
            Log.i(TAG, "downlink ping job started (every ${DOWNLINK_PING_INTERVAL_MS}ms)")
            var tick = 0L
            // 首拨失败聚合：重连后底层 SDK client 尚未就绪时 sendCustomCmd 会抛 NPE，
            // 5s 后下一轮自然恢复（无需人工干预）。这类**预期内瞬态**不当故障上报：
            // 不写 LogCollector（否则堆栈污染 AI 的 read_recent_logs 上下文），日志也降为 D。
            var sdkNotReadyCount = 0L
            while (isActive) {
                try {
                    val link = linkProvider()
                    // 只要求 link 存在：cxrlConnected 在建链早期/重连后会短暂滞后为 false，
                    // 用它做门禁会让 ping 长时间一条都不发 → 眼镜端 IdleExitGuard 误判手机退出。
                    // 未连通时 sendCustomCmd 返回非 0 或抛 NPE，但无副作用，下一轮（5s）自然补上。
                    if (link != null) {
                        // 按条加锁与下行主链路（KeyDown/open/ASR/TTS）串行，避免插入指令序列中间
                        val caps = Caps().also { it.write("ping") }
                        val r = synchronized(cmdLock) { link.sendCustomCmd(AiChannel.TOPIC_PING, caps) }
                        tick++
                        if (sdkNotReadyCount > 0) {
                            // 恢复首发：报一次聚合，便于事后统计「重连首拨失败」频率
                            Log.i(TAG, "downlink ping recovered after $sdkNotReadyCount not-ready tick(s)")
                            sdkNotReadyCount = 0
                        }
                        if (r == 0) {
                            // ⚠️ r==0 只代表**本地发送调用成功**，不代表眼镜端收到 —— 2026-09-24 实测：
                            // 眼镜端 cxr-service 分发路由 stale 时，手机这侧照样每分钟"sent"成功，
                            // 而眼镜端 `Received ping` 一条都没有（下行整段静默 27 分钟）。
                            // 判链路是否真通，**必须看眼镜端有没有 `Received ping — downlink route healthy`**，
                            // 别用这条日志当证据。5s 一发会刷屏，故每 12 次（≈60s）打一条。
                            if (tick % 12L == 0L) Log.d(TAG, "downlink ping sent (${AiChannel.TOPIC_PING}) [write ok, delivery unverified]")
                        } else if (tick % 12L == 0L) {
                            Log.w(TAG, "downlink ping sendCustomCmd(${AiChannel.TOPIC_PING}) -> $r")
                        }
                    }
                } catch (e: NullPointerException) {
                    // SDK 内部（ExternalAppClient.sendCustomCmd）在重连早期的 NPE：
                    // link 对象已注入但底层 client 尚未绑定。预期内瞬态，下一轮自愈——
                    // 降级为 D + 计数，不进 LogCollector（避免堆栈污染 AI 日志上下文）。
                    // 超过阈值仍未恢复 = 不是瞬态 → 升级上报一次（只一次，靠 == 判断），
                    // 连续长期断链不再静默（M3）。
                    sdkNotReadyCount++
                    if (sdkNotReadyCount == SDK_NOT_READY_ESCALATE_TICKS) {
                        val waitedSec = sdkNotReadyCount * DOWNLINK_PING_INTERVAL_MS / 1000L
                        Log.w(
                            TAG,
                            "downlink ping: SDK client not ready for ${waitedSec}s — link likely broken",
                        )
                        LogCollector.w(TAG, "下行 ping 持续 ${waitedSec}s SDK client not ready，链路可能已断")
                    }
                    Log.d(TAG, "downlink ping: SDK client not ready (n=$sdkNotReadyCount), retry in ${DOWNLINK_PING_INTERVAL_MS}ms")
                } catch (e: Exception) {
                    Log.w(TAG, "downlink ping error", e)
                    LogCollector.w(TAG, "下行存活 ping 失败", e)
                }
                delay(DOWNLINK_PING_INTERVAL_MS)
            }
        }
    }

    private fun stopDownlinkPing() {
        pingJob?.cancel()
        pingJob = null
    }

    /**
     * 远程踢活眼镜端 ASR 推送服务。
     *
     * 触发：[AsrPushClient] 检测到 RFCOMM 连续 3 次「建链后 2.5s 内秒断」——
     * 即眼镜端 AsrPushServer 监听已假死（SDP 残留/SCN 无人 accept）。
     * 手段：经 CXR 自定义频道（系统 cxr-service 托管，推送通道死了它仍可达）下发
     * [AiChannel.TOPIC_PUSH_RESTART]，眼镜端 stop+start 整个推送服务，强制蓝牙栈
     * 重新分配 RFCOMM 资源。60s 节流：即便客户端秒断循环持续，也不会反复重启眼镜监听。
     */
    private fun requestGlassesPushRestart() {
        val now = System.currentTimeMillis()
        if (now - lastPushRestartAtMs < PUSH_RESTART_THROTTLE_MS) {
            Log.i(TAG, "push restart requested but throttled (last ${now - lastPushRestartAtMs}ms ago)")
            return
        }
        val link = linkProvider()
        if (link == null || !linkAlive()) {
            Log.w(TAG, "push restart skipped: CXR link not ready, glasses-side self-heal will retry")
            return
        }
        lastPushRestartAtMs = now
        appScope.launch(Dispatchers.IO) {
            try {
                val caps = Caps().also { it.write("push_restart") }
                val r = synchronized(cmdLock) { link.sendCustomCmd(AiChannel.TOPIC_PUSH_RESTART, caps) }
                Log.w(TAG, "push restart kick sent via CXR (${AiChannel.TOPIC_PUSH_RESTART}) -> $r")
            } catch (e: Exception) {
                Log.e(TAG, "push restart kick failed", e)
            }
        }
    }

    // ──────────────────────────────────────────────
    //  ADB 文件通道（兜底读取）
    // ──────────────────────────────────────────────

    /**
     * 取得全 App 共享的 ADB 会话（由 [adbClientProvider] 提供）。
     *
     * 历史教训：这里原先会 `AdbShellClient(...)` 自建一条「一次性短连接」。设计意图是
     * "避免后台轮询长连接独占蓝牙隧道"，但实际效果相反 —— 每次自建都等于在同一条
     * RFCOMM SCN 上抢一条客户端通道，**把用户正在用的会话挤断**，于是出现
     * 「打开镜像正常，但 ADB 工具 / 投屏用着用着就不行了，切走再回来又好了」。
     *
     * 现在只复用共享会话；拿不到就返回 null，由调用方退避，等下一拍再试。
     * 必须在后台线程调用（同步阻塞握手）。
     */
    private fun sharedAdbClient(): com.rokidlab.phone.adb.AdbShellClient? =
        // catch-ok: 拿不到共享会话属正常退避路径（轮询每拍都调），落日志会刷屏；
        // 真因由 readAiAsrBridgeTextOnce 的 catch 落面板，此处不再重复
        runCatching { adbClientProvider() }.getOrNull()

    /** 文件通道轮询单次结果：texts=按时间升序的新文本（可能为空）；tunnelOk=隧道连接是否成功 */
    private data class AsrBridgeRead(val texts: List<Pair<Long, String>>, val tunnelOk: Boolean)

    /**
     * 通过 ADB 读取眼镜端 ai_asr.log 中时间戳大于 lastTs 的**全部**新 ASR_TEXT，按行序（时间升序）返回。
     * 返回 AsrBridgeRead：tunnelOk=false 表示隧道不可用（调用方应退避，避免持续打隧道），
     * texts 为空表示隧道正常但无新文本。
     *
     * 为什么返回全部而不是最后一条：推送断开 → 退避最长 30s，期间眼镜端写入的多条文字会积压，
     * 若只取最后一条并把游标直推最新，前面的积压将被永久跳过（用户已提问却永远等不到回复）。
     *
     * 注意：共享会话由 [com.rokidlab.phone.glasses.CxrLHiRokidSession.getAdbShellClient]
     * 统一管理生命周期，本次读取**不得** disconnect（否则会掐断其它消费者正在用的会话）。
     */
    private fun readAiAsrBridgeTextOnce(lastTs: Long): AsrBridgeRead? {
        val client = sharedAdbClient() ?: return AsrBridgeRead(emptyList(), false)
        return try {
            val out = runCatching {
                client.executeShellCommand("tail -n 20 $GLASSES_ASR_FILE 2>/dev/null", 10_000)
            }.getOrNull()
            if (out == null) return AsrBridgeRead(emptyList(), false)
            // 文件为追加写，行序即时间序；首行可能是 tail 截断的半行（正则不匹配）自然被丢弃
            val fresh = out.lineSequence()
                .mapNotNull { line ->
                    // 每行格式：[epochMs] text；解析失败（半行/脏数据）则忽略
                    val m = Regex("""\[(\d+)\] (.*)""").matchEntire(line.trim()) ?: return@mapNotNull null
                    val ts = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                    val text = m.groupValues[2].trim()
                    if (text.isEmpty()) null else ts to text
                }
                .filter { it.first > lastTs }
                .distinctBy { it.first }
                .toList()
            // 隧道连接成功；fresh 可能为空（无新数据）
            AsrBridgeRead(fresh, true)
        } catch (e: Exception) {
            // 原先此处完全静默：ASR 丢字时日志里只剩上游一句「tunnel unavailable」，
            // 看不到真因（读取超时 / 会话已死 / 命令被拒）。补落 App 内日志面板。
            LogCollector.w(TAG, "读取眼镜端 ASR 文件失败（隧道不可用语义）", e)
            AsrBridgeRead(emptyList(), false)
        }
    }
}
