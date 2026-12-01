package com.rokidlab.rokidlink

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * 眼镜端按键映射常驻后台服务（门面层，v3.9 重构）。
 *
 * 本类只负责 Service 生命周期装配，业务逻辑已拆分到以下协调器：
 *  - [KeepAliveManager]：前台服务、WakeLock、心跳、自愈重启、权限兜底
 *  - [KeyRouteCoordinator]：按键广播分发、拍照答题、答题屏幕保亮
 *  - [CxrBridgeCoordinator]：CXR-S 桥接、订阅注册、断线自愈、协议握手
 *  - [AiTakeoverCoordinator]：Ai 频道消息处理、ASR 拦截、连续对话
 *  - [ToolConfirmController]：工具执行前的用户确认窗口
 *  - [GlassesOverlayController]：歌词/图片悬浮层
 *  - [GlassesIpReporter]：眼镜 WiFi IP 上行
 *  - [AiuiHostController]：AIUI 自托管宿主接收与控制
 *  - [ConfigHandlers]：各类配置持久化与杂项指令
 *
 * 职责历史（v3.9 前全部集中在 2344 行的本类内，现已拆完）：
 *  1. 作为 Foreground Service（START_STICKY）保持进程常驻
 *  2. 动态注册按键广播接收器（priority=100 + abortBroadcast）
 *  3. 收到按键事件后，直接启动目标应用
 *  4. 通过 CXR-S SDK 订阅手机端下发的按键配置
 *  5. 持有 PARTIAL_WAKE_LOCK 防止休眠后按键失效
 *  6. 监听 SCREEN_ON 广播，屏幕亮起时校验 receiver 存活状态
 *
 * ★ 不持有任何常驻可见 Activity（历史上有 KeyButtonBridgeActivity 透明保活层，已移除）：
 * 透明 Activity 会成为眼镜的顶层 resumed/焦点应用，导致官方 Launcher 退居后台，
 * 表现为「双端一连上，眼镜自身的触摸板/官方乐奇就失灵，必须在眼镜上做一次退出操作
 * （HOME）把透明层任务踢到后台才能恢复」（2026-09-15 真机复现：mFocusedApp=KeyButtonBridge）。
 * 后台 startActivity 改由 SYSTEM_ALERT_WINDOW（BAL 法定豁免，手机端经 ADB appops 授予）
 * + FGS 保证；保活靠本服务 + WakeLock + 电池优化白名单。
 */
class KeyButtonService : Service() {

    /** 共享上下文（各协调器依赖） */
    private lateinit var core: KeyServiceCore
    private lateinit var keepAlive: KeepAliveManager
    private lateinit var overlays: GlassesOverlayController
    private lateinit var chartViewer: ChartViewerController
    private lateinit var toolConfirm: ToolConfirmController
    /** 过程时间线 overlay（v4.7：AgentStep 步骤流上眼镜，见 ProcessTimelineController） */
    private lateinit var processTimeline: ProcessTimelineController
    /** 生成式 HUD 悬浮层（v1：对话经 glass_hud 工具下发场景 DSL，见 HudOverlayController） */
    private lateinit var hud: HudOverlayController
    private lateinit var keyRoutes: KeyRouteCoordinator
    private lateinit var aiTakeover: AiTakeoverCoordinator
    private lateinit var ipReporter: GlassesIpReporter
    private lateinit var aiuiHost: AiuiHostController
    private lateinit var configHandlers: ConfigHandlers
    private lateinit var cxrBridge: CxrBridgeCoordinator
    /** IMU 头动采集（v1 查询层数据源；internal：CxrBridgeCoordinator 收到控制指令后直达） */
    internal lateinit var headImu: HeadImuService
    /** 抬头唤醒（2026-10-28）：息屏低帧率姿态检测 → 亮屏/开助手/开应用 */
    internal lateinit var headUp: HeadUpController

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 按依赖顺序装配协调器（见类注释拆分说明）
        core = KeyServiceCore(this)
        overlays = GlassesOverlayController(this, core)
        chartViewer = ChartViewerController(this, core)
        toolConfirm = ToolConfirmController(this, core, overlays)
        processTimeline = ProcessTimelineController(this, core)
        hud = HudOverlayController(this, core)
        keyRoutes = KeyRouteCoordinator(this, core, toolConfirm, chartViewer)
        aiTakeover = AiTakeoverCoordinator(this, core)
        ipReporter = GlassesIpReporter(this, core)
        aiuiHost = AiuiHostController(this, core)
        configHandlers = ConfigHandlers(this, core)
        headImu = HeadImuService(this, core)
        // 抬头唤醒：构造即按「开关 + 当前屏幕态」自行决定是否挂传感器（见 HeadUpController 类注释）
        headUp = HeadUpController(this, core)
        cxrBridge = CxrBridgeCoordinator(this, core, aiTakeover, keyRoutes, toolConfirm, overlays, chartViewer, ipReporter, aiuiHost, configHandlers, processTimeline, hud)
        // HUD 与图片/图表层互斥（2026-10-20）：图片层挂在 top-center 与 HUD 重叠、图表查看器
        // 全屏不透明 —— 这两类层显示时挂起 HUD，收起时恢复。回调源都在主线程，挂起/恢复内部再 post。
        overlays.onImageVisibilityChanged = { shown -> hud.suspendForOverlays(shown) }
        chartViewer.onViewerVisibilityChanged = { shown -> hud.suspendForOverlays(shown) }
        // 装配连续对话开关关闭时撤销回调
        configHandlers.continueDialogCanceller = { aiTakeover.cancelPendingPostReplyTask() }

        keepAlive = KeepAliveManager(this, core, keyRoutes)
        keepAlive.markStart()
        Log.i(TAG, "Service creating")
        keepAlive.startForegroundService()
        // 手机失联自动退出（省电，2026-11-26）：连续 15s 收不到手机任何下行即停服务并退进程，
        // 避免「Lab 已关闭但桌宠 HUD 继续解码渲染」把眼镜 CPU 打满（详见 IdleExitGuard 类注释）
        IdleExitGuard.arm(this)
        // 拉起蓝牙隧道服务（ADB / 文件 / 投屏的服务端宿主）。两者互不依赖，只有 MainActivity 会同时启动，
        // 而眼镜端被官方 AssistServer 以 ThirdAppScene 强杀后，手机端的自愈路径是
        // `am start-foreground-service KeyButtonService`（phone-app ToolRegistry.ensureGlassesLinkRunning），
        // 此处若不补拉起，BtTunnelServer 的 RFCOMM SCN 无人注册，隧道就再也回不来——表现为
        // 提取/ADB 工具全部卡在「建链」（2026-09-13 真机坐实）。BtTunnelService.start 幂等。
        runCatching { BtTunnelService.start(this) }
            .onFailure { Log.e(TAG, "Failed to start BtTunnelService", it) }
        // 不启动任何常驻可见 Activity（透明保活层会抢走眼镜顶层 resumed 身份，导致官方控制
        // 失灵，见类注释）。后台启动页面由 SYSTEM_ALERT_WINDOW 豁免 BAL。
        keyRoutes.registerKeyReceiver()
        // 蓝牙运行时权限缺失（典型：CXR-L 重装眼镜端后授权被清空）时拉起 MainActivity 申请。
        // Service 自己不能弹运行时权限框；只在本进程存活期内未提示过时尝试一次，避免反复跳页。
        keepAlive.ensureBluetoothPermissionOrPrompt()
        keepAlive.registerScreenStateReceiver()
        // ⚠️ 必须在 registerScreenStateReceiver 之后显式重放一次：ScreenStateHub.initState 是
        // **静默**写入（刻意不触发回调，避免组件半初始化时被通知），而 headUp 在上面就已构造、
        // 构造时读到的还是默认的「屏幕亮」。若服务恰好在息屏中被拉起（watchdog / 手机端
        // ensureGlassesLinkRunning 是常态路径），不补这一下，抬头唤醒会一直不激活，
        // 直到下一次真实的灭屏广播 —— 表现为「刚被拉起来时怎么抬头都没反应」。
        if (::headUp.isInitialized) {
            headUp.applyConfig()
        }
        keepAlive.acquireWakeLock()
        keepAlive.startHeartbeat()
        // 常驻服务周期心跳（Alarm，5min）：进程被 LMK 回收 / app idle 停服务后自我恢复。
        // 与上面 30s 的 startHeartbeat 是两回事 —— 那个是 Handler 心跳，只在本进程存活期间
        // 修 receiver/WakeLock/TTS 绑定；本行是**跨进程死亡**的恢复链（Alarm 由 system_server 持有）。
        keepAlive.startWatchdogHeartbeat()
        cxrBridge.init()
        // AIUI .aix 接收服务常驻：等手机端推包即可拉起自托管宿主渲染
        aiuiHost.startPackageServer()
        // 预热绑定系统 TTS 服务，避免首次「拍照问 AI」回复要等异步绑定
        TtsPlaybackHelper.ensureBound(this)
        // 监听 WiFi 变化并上行眼镜 IP，手机端免手动输入自动填充
        ipReporter.register()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 手机端或本应用组件可通过 startService(ACTION_QUIZ_PHOTO_ASK) 触发拍照答题上行
        if (intent?.action == ACTION_QUIZ_PHOTO_ASK) {
            Log.i(TAG, "Quiz photo ask triggered via startService")
            keyRoutes.sendPhotoAskToPhone()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 压测直推入口（HudDebugReceiver 调用）：解析 DSL 直接上屏，绕过 CXR 桥与手机端。
     * 用于 scripts/hud_stress.py 硬件摸底；act 语义与 hud_ctrl 协议一致。
     */
    internal fun debugApplyHud(dsl: String, act: String) {
        if (!::hud.isInitialized) {
            Log.w(TAG, "debugApplyHud: hud not initialized (service still creating?)")
            return
        }
        hud.debugApply(dsl, act)
    }

    /** HUD 当前是否展示持续内容（歌词/视频/桌宠）；供播完息屏决策读取（2026-11-26） */
    internal fun hudHasPersistentContent(): Boolean =
        ::hud.isInitialized && hud.hasPersistentContent()

    // ── 抬头唤醒（HeadUpController 装配顺序兜底）──
    // 手机端配置可能早于 headUp 初始化到达（onCreate 里 configHandlers 先于 headUp 构造），
    // 故对外只暴露这三个带 isInitialized 守卫的入口，调用方不直接碰 lateinit 字段。

    /** headUp 是否已装配完成 */
    internal fun isHeadUpReady(): Boolean = ::headUp.isInitialized

    /** 配置落盘后重放（按当前屏幕态决定传感器注册与否） */
    internal fun applyHeadUpConfig() {
        if (!::headUp.isInitialized) return
        headUp.applyConfig()
    }

    /** 触发一次零点校准（眼镜端自己采样，手机端只下指令） */
    internal fun calibrateHeadUp() {
        if (!::headUp.isInitialized) return
        headUp.calibrate()
    }

    /**
     * 请求打开官方 AI 助手（抬头唤醒 action=assistant 的实际执行体）。
     *
     * ⚠️ 2026-11-01 终版认知（12:41 双帧实测证伪「入站 KeyDown 可武装」）：武装识别会话
     * 的 `KeyDown` 帧是**出站**帧——assistserver `aiWake(1)` 经 CXRServiceManager 发给
     * **手机官方 aiapp**（眼镜无网络，AIUI 云识别在手机上跑）。从手机发**入站** `KeyDown`
     * 会被 AssistServer 的 AiMessageDispatcher 丢弃（"Unhandled key: KeyDown"），aiapp
     * 永远收不到 ⇒ 那版实测 round 开了、麦开了、零 ASR。
     *
     * 终版：推 [LinkProtocol.MARKER_OPEN_AI] 上行，手机端下发两帧：
     * ① 入站 `KeyDown_Client` → AIPhoneOpenHandler → openAIFunction(1,3) → aiWake(2)
     *    （官方自己开麦 + 开场景，真机多次实证 openAudioRecord2 出现）；
     * ② +600ms 入站 `TTS_AudioFinished`（= 连续对话同款帧）→ AudioFinishedHandler →
     *    aiWake(1) → assistserver **自己**发出站 `KeyDown` 给手机 aiapp ⇒ 武装识别。
     * 本端只负责推送标记，不做本地唤醒。
     */
    internal fun requestOpenAiAssistant() {
        val ok = AsrPushServer.pushControl(LinkProtocol.MARKER_OPEN_AI)
        if (ok) {
            Log.i(TAG, "assistant open requested -> phone will send KeyDown_Client + TTS_AudioFinished(arm)")
        } else {
            Log.w(TAG, "assistant open FAILED: RFCOMM push unavailable (phone not connected?) — only screen was woken")
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "Service destroying")
        instance = null
        core.mainHandler.removeCallbacksAndMessages(null)
        // 显式置空待执行的自动续听引用（removeCallbacksAndMessages 已撤掉队列，这里同步清状态）
        aiTakeover.onDestroy()
        // 停 AIUI 接收服务（自愈重启后会在新实例 onCreate 重新拉起）
        aiuiHost.onDestroy()
        // 解绑系统 TtsService：避免 ServiceConnection 泄漏（服务重建时旧连接残留）
        runCatching { TtsPlaybackHelper.unbind(this) }
        // 停止本地接管执行器（openAiSession 等含 sleep 的任务不再继续）
        core.shutdown()
        keyRoutes.unregisterKeyReceiver()
        keepAlive.unregisterScreenStateReceiver()
        keepAlive.releaseWakeLock()
        keyRoutes.releaseQuizWakeLocks()
        overlays.release()
        chartViewer.release()
        processTimeline.release()
        hud.release()
        ipReporter.unregister()
        headImu.onDestroy()
        headUp.release()
        cxrBridge.onDestroy()
        // 崩溃/异常销毁自愈：经 AlarmManager 排一次补拉（**不是** Handler.postDelayed）。
        // START_STICKY 在 startRequested=false（服务被 stop）时不生效，需要主动重启；
        // 眼镜 ROM 在 app idle 时也可能停服务，且后台 FGS 启动受限，因此需要多次重试直到成功。
        // ⚠️ 重试必须由系统 Alarm 驱动：Handler 延时任务随本进程一起消亡，
        //    而本方法的一个典型触发场景正是「进程即将不复存在」。
        //
        // ⚠️ 短命销毁防护：若服务启动后 <60s 就被销毁，说明是「启动即失败」（典型如 bridge
        // JNI 初始化崩溃），此时反复重启只会形成无限循环、持续空转耗尽电量与系统资源。
        // 计数必须用 SharedPreferences 持久化——重试计数是方法局部的，每轮 onDestroy 都会
        // 从 0 重新开始，永远触发不到上限。连续 5 次短命销毁后放弃自愈，等待用户手动拉起。
        keepAlive.handleDestroyed()
        core.mainHandler.post { toolConfirm.clear() }
        super.onDestroy()
    }

    companion object {
        internal const val TAG = "KeyButtonService"

        /**
         * 进程内单例引用（HudDebugReceiver 等外部入口直达本服务；销毁即清，防泄漏）。
         * 只在本进程内存里有效，不跨进程——广播接收器与本服务同进程，够用。
         */
        @Volatile
        internal var instance: KeyButtonService? = null

        /** 短命销毁计数持久化键：服务启动后短时间内反复被销毁时累加 */
        private const val KEY_SHORT_LIVED_DESTROY_COUNT = "short_lived_destroy_count"

        /** 下行过滤窗口：收到 Lab 下行标志后，窗口内 ASR 视为重发忽略 */
        internal const val DOWNLINK_FILTER_MS = 2_000L

        /** ASR 文字 logcat 输出 tag：手机端经 ADB（蓝牙隧道）读取（CXR 上行被 AI App 过滤，改用 logcat） */
        internal const val AI_ASR_BRIDGE_TAG = "AiAsrBridge"
        internal const val PREFS_NAME = "key_button_config"
        internal const val KEY_SHORT_PKG = "short_pkg"
        internal const val KEY_SHORT_ACT = "short_act"
        internal const val KEY_LONG_PKG = "long_pkg"
        internal const val KEY_LONG_ACT = "long_act"
        internal const val TOPIC = "rokidlab_key_config"
        /**
         * 已废弃：WiFi 配置实际走官方 "Wifi" 频道（Wifi_Connect），手机端已无发送方，
         * 本订阅仅作历史兜底保留，勿再新增发送侧。
         */
        @Deprecated("wifi_config 通道已废弃：WiFi 配置走官方 Wifi 频道（Wifi_Connect）")
        internal const val WIFI_TOPIC = "wifi_config"
        internal const val TTS_TOPIC = "tts_play"
        /** 停止 TTS 播报下行通道（手机端 → 眼镜端）：退出对话/打断播报时手机端主动下发，眼镜端立即停本地 TTS */
        internal const val TTS_STOP_TOPIC = "tts_stop"
        /** 「按键答题」开关下发通道（手机端 → 眼镜端） */
        internal const val QUIZ_TOPIC = "rokidlab_key_quiz"
        /** 「连续对话（多轮免唤醒）」开关下发通道（手机端 → 眼镜端）：见 [KEY_CONTINUE_DIALOG] */
        internal const val CONTINUE_TOPIC = "rokidlab_chat_continue"
        /** 拍照问AI 指令上行通道（眼镜端 → 手机端） */
        internal const val PHOTO_ASK_TOPIC = "rokidlab_photo_ask"
        /** 语音转文字结果上行通道（眼镜端 → 手机端）：唤醒词+语音的 ASR 文字转给 Lab 回复 */
        internal const val AI_ASR_TOPIC = "rokidlab_ai_asr"
        /** 双击退出对话窗口时经 RFCOMM 推送通道上行的音乐停止标记（与手机端保持一致） */
        internal const val MUSIC_STOP_MARKER = LinkProtocol.MARKER_MUSIC_STOP
        /**
         * 用户关闭助手/退出对话时经 RFCOMM 推送通道上行的中止标记（与手机端保持一致）：
         * 手机收到后停音乐 + 下发 tts_stop 停眼镜播报 + 取消运行中的 Lab 模型请求
         */
        internal const val ABORT_AI_MARKER = LinkProtocol.MARKER_ABORT_AI
        /** AI 频道（手机端 → 眼镜端，AssistServer 全局订阅） */
        internal const val AI_TOPIC = LinkProtocol.CXR_CHANNEL_AI
        /** 显示状态页指令通道（手机端 → 眼镜端）：用户点「打开 RokidLink」后，MainActivity 带 EXTRA_SHOW_UI 显示 IP 状态页 */
        internal const val SHOW_MAIN_TOPIC = "rokidlab_show_main"
        /** AI 配置下发通道（手机端 → 眼镜端）：baseUrl/apiKey/model，供眼镜端直接调用模型 */
        internal const val AI_CONFIG_TOPIC = "rokidlab_ai_config"
        /**
         * AIUI 自托管宿主控制通道（手机端 → 眼镜端）：
         * 载荷 [cmd, arg]，cmd ∈ open / close / msg
         *  - open [open, fileName?]：打开 filesDir/aiui_host/<fileName>.aix（缺省用最近推送包）渲染于本宿主
         *  - close：关闭正在渲染的 AIUI 宿主
         *  - msg  [msg, json]：把 JSON 以 onMessage 协议注入页面（伪交互补充通道）
         */
        internal const val AIUI_HOST_TOPIC = "rokidlab_aiui_host"
        /** AI 配置持久化 key */
        internal const val KEY_AI_BASE_URL = "ai_base_url"
        internal const val KEY_AI_API_KEY = "ai_api_key"
        internal const val KEY_AI_MODEL = "ai_model"
        /** 对话模型模式持久化 key：custom = Lab 拦截回复；official = 官方乐奇 */
        internal const val KEY_AI_MODE = "ai_mode"
        // 模型模式值统一引用 AiChannel.AI_MODE_OFFICIAL / AiChannel.AI_MODE_CUSTOM（协议规范单源）
        /** 「按键答题」开关存储 key */
        internal const val KEY_QUIZ_ENABLED = "key_quiz_enabled"
        /** 「连续对话（多轮免唤醒）」开关存储 key：true = 每轮 Lab 回复的本地 TTS 播完后自动重开官方 AI 会话 */
        internal const val KEY_CONTINUE_DIALOG = "chat_continue_dialog"

        /** 抬头唤醒配置下发通道（手机端 → 眼镜端）：见 [HeadUpController]。topic 字面量归协议层单源 */
        internal const val HEADUP_TOPIC = AiChannel.TOPIC_HEADUP_CFG
        /** 抬头唤醒开关 */
        internal const val KEY_HEADUP_ENABLED = "headup_enabled"
        /** 抬头命中后的动作：wake / assistant / app（取值见 HeadUpController.ACTION_*） */
        internal const val KEY_HEADUP_ACTION = "headup_action"
        /** action=app 时的目标包名（眼镜端已安装应用） */
        internal const val KEY_HEADUP_PKG = "headup_pkg"
        /** 触发角度阈值（度） */
        internal const val KEY_HEADUP_ANGLE = "headup_angle"
        /** 校准零点 pitch（度）：抬头角 = offset - 当前 pitch，见 HeadUpController */
        internal const val KEY_HEADUP_OFFSET = "headup_offset"
        /**
         * 零点是否已确立（隐含零点或用户校准都算）。
         * 单独用布尔而不用「offset != 0」判断：校准值恰为 0.0° 是完全合法的，
         * 拿 0 当哨兵会让那次校准被下一次采样当成「未校准」重新覆盖。
         */
        internal const val KEY_HEADUP_ZERO_SET = "headup_zero_set"
        /** 外部（如手机端 ADB am startservice）触发拍照答题时通知 Service 的 action */
        internal const val ACTION_QUIZ_PHOTO_ASK = "rokidlab.action.QUIZ_PHOTO_ASK"
        /** 断线重连后下行路由 stale 的自愈：Alarm 拉活广播 action（SelfRestartReceiver 处理） */
        internal const val ACTION_SELF_HEAL_RESTART = "com.rokidlab.rokidlink.SELF_HEAL_RESTART"
        /** 自愈兜底拉起广播 action：自杀后若粘性重启失败，Alarm 在新进程显式拉起服务 */
        internal const val ACTION_SELF_HEAL_BOOTSTRAP = "com.rokidlab.rokidlink.SELF_HEAL_BOOTSTRAP"

        /** 按键按下时间戳 */
        @Volatile
        internal var downTimeMs: Long = 0L

        /** 「按键答题」开关是否开启（供 BridgeActivity 与 Service 共用） */
        @JvmStatic
        fun isKeyQuizEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS_NAME, 0).getBoolean(KEY_QUIZ_ENABLED, false)

        /**
         * 「连续对话（多轮免唤醒）」开关是否开启，默认 **true**。
         *
         * 开启时：每轮 Lab 回复的本地 TTS 播完后，[KeyButtonService] 自动重开一次官方
         * ai_assist 会话（等价于用户再喊一次唤醒词），用户可以直接接着说下一句。
         * 用户可在手机端「乐奇聊天 → 设置 → 连续对话」关闭。
         */
        @JvmStatic
        fun isContinueDialogEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS_NAME, 0).getBoolean(KEY_CONTINUE_DIALOG, true)

        /** 启动此服务 */
        fun start(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(Intent(ctx, KeyButtonService::class.java))
            } else {
                ctx.startService(Intent(ctx, KeyButtonService::class.java))
            }
        }
    }
}
