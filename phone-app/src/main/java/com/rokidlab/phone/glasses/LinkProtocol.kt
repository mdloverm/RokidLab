package com.rokidlab.phone.glasses

/**
 * Lab 双端通信协议常量收敛（双端同源副本，必须同步修改；由 checkProtocolSynced 守护）。
 *
 * 把散落在各业务文件里的「裸 CXR 频道名」与「__LAB_* 控制帧标记」集中到这里，
 * 避免改一端漏一端，且构建期能被 [checkProtocolSynced] 守护（与 [AiChannel] 同一机制）。
 *
 * 历史问题：此前这些字面量直接写在 CxrLHiRokidSession / AiuiFrontendController /
 * AsrBridgeCoordinator（手机端）与 KeyButtonService / AsrPushServer（眼镜端）里，
 * 改一端漏一端时构建不会拦（checkProtocolSynced 只守护 AiChannel.kt），
 * 造成跨端信令错位。本文件把这类「双端都要一致」的常量统一收口。
 */
object LinkProtocol {
    // ── CXR 自定义指令频道名（sendCustomCmd 第一参数）──
    const val CXR_CHANNEL_AI = "Ai"
    const val CXR_CHANNEL_SYS = "Sys"
    const val CXR_CHANNEL_WIFI = "Wifi"
    const val CXR_CHANNEL_JSAI = "Jsai"
    const val CXR_CHANNEL_AI_RENDER = "Ai_RenderPayload"

    /**
     * 屏幕控制频道：手机端经此向眼镜 `cxr-service` 下发 `Settings_Update`
     * （息屏 / 屏显时间 / 常亮），绕过 CXR-L SDK 的保留 cmd 黑名单。
     * 逆向自官方 APP（com.rokid.sprite.aiapp）屏控实现，真机实证：
     * `cmd:Settings` / `Settings_Update` / 载荷 `[{"key":"settings_screen_offTimeout","value":"<秒>"}]`。
     */
    const val CXR_CHANNEL_SETTINGS = "Settings"

    /**
     * 官方字幕（远场环境音 ASR）频道：官方 AssistServer 用它向 cxr-service 下发
     * 开/关指令（caps = `Accessibility_start` / `Accessibility_end`），cxr-service 收到
     * start 后打开远场麦（denoise → opus → 云端 ASR），识别结果再从同一频道广播回来
     * （JSON：`{audio_path, content, final, number, role}`）。真机 logcat 已实证，
     * Lab 作为普通 CXR 客户端订阅该频道即可白嫖整条字幕链路。
     */
    const val CXR_CHANNEL_ACCESSIBILITY = "Accessibility"

    /**
     * Lab 回复来源标记：`Ai` 频道 `TTS_Result` 帧的**第 3 个元素**（caps[2]）。
     *
     * 为什么需要它：`Ai` 频道是**广播式**的 —— 官方 App 自己的回复正文（TTS_Result）
     * 也从这里经过，而 onReceive 拿不到来源，无法从帧本身区分「Lab 的回复」与
     * 「官方仍在途的回声」。原先只能靠 interruptOfficialLocally() 开一个 800ms
     * 时间窗口去猜，而官方 TTS 回流发生在 ASR_End 之后约 1 秒 —— **首轮经常落在
     * 窗口之外**，于是被当成 Lab 回复注入官方界面，用户就看到「官方的字」。
     *
     * 现在改为显式标记：手机端下发 Lab 回复时额外写一个本标记，眼镜端**只接受
     * 带标记的 TTS_Result**，官方帧（只有 2 个元素）一律丢弃。官方只按索引读
     * caps[0]/caps[1]，多一个元素会被忽略，向后兼容。
     */
    const val AI_REPLY_MARK = "__LAB_AI_REPLY__"

    // ── __LAB_* 控制帧标记（ASR 推送 / 工具调用桥 等跨端控制信令）──
    const val MARKER_MUSIC_STOP = "__LAB_MUSIC_STOP__"
    const val MARKER_ABORT_AI = "__LAB_ABORT_AI__"
    const val MARKER_PHOTO_ASK = "__LAB_PHOTO_ASK__"
    const val MARKER_TOOL_CALL = "__LAB_TOOL__"
    /**
     * 页面工具结果上行（ink 0.20 配套）：眼镜 AIUI 页面经 view.modelContext 注册的工具
     * 被手机端（call_page_tool 工具）调用后，执行结果以前缀 + JSON 载荷推回手机：
     * `{"cbId":"...","ok":true,"result":"..."|"error":"..."}`。
     * ⚠️ 双端同源常量（本文件双端各存一份副本，改动请双改保持逐字一致）。
     */
    const val MARKER_PAGE_TOOL_RESULT = "__LAB_PAGE_TOOL_RESULT__"
    const val MARKER_ASR_READY = "__LAB_ASR_READY__"

    /**
     * 打开官方 AI 助手界面（眼镜端 → 手机端，抬头唤醒 action=assistant）。
     *
     * 为什么必须绕到手机端执行：`Ai` 频道里"开界面"的那两帧（`KeyDown_Client` / `open`）
     * 只有**入站**（手机→眼镜）才会进官方链路；眼镜本机 `sendAi` 是出站帧，
     * 官方分发器收不到（真机实测 21:07:32 毫无反应，详见
     * `AiTakeoverCoordinator.requestOfficialContinueListening` 的注释）。
     * 故眼镜端只负责"检测到抬头"并推本标记，由手机端下发入站 `KeyDown_Client`
     * → 官方 `AIPhoneOpenHandler` 自开 `ai_assist` 场景。
     *
     * ⚠️ 与 [MARKER_CONTINUE_DIALOG] 分开：那个语义是"播完了继续听"（发 `TTS_AudioFinished`
     * 重开拾音），复用过来会带入不需要的播报结束语义。
     */
    const val MARKER_OPEN_AI = "__LAB_OPEN_AI__"

    /**
     * 环境音转写文字上行（眼镜端 → 手机端）：**前缀** + JSON 载荷 `{content, final, number}`。
     * 眼镜端订阅官方字幕频道（[CXR_CHANNEL_ACCESSIBILITY]）拿到识别结果后，
     * 活跃会话期间经 AsrPushServer 推送通道上行；手机端 AmbientListenCoordinator 按前缀分流。
     */
    const val MARKER_AMBIENT_TEXT = "__LAB_AMBIENT_TEXT__"

    /**
     * 环境音回复播完上行（眼镜端 → 手机端）：Lab 回复的 TTS **真正播完**时推送。
     * 手机端 AmbientListenCoordinator 据此把静默自动停定时器对表回 10s ——
     * AI 回合（生成+播报）期间远场字幕帧被眼镜端硬闸全丢，若仍按「提问后 10s」计时
     * 会在第一轮答完前误判静默自动停，表现为聆听模式只能对话一轮。
     */
    const val MARKER_AMBIENT_TTS_DONE = "__LAB_AMBIENT_TTS_DONE__"

    // ── 环境音监听控制（手机端 → 眼镜端）──
    /** 控制下行：caps[0] = "start" / "stop"。眼镜端据此开/关官方字幕链路（远场麦）。 */
    const val TOPIC_AMBIENT_CTRL = "rokidlab_ambient_ctrl"

    // ── 眼镜摄像头录像控制（手机端 → 眼镜端）──
    /** 控制下行：caps[0] = "start" / "stop" / "status"。眼镜端 CameraRecordingController 响应。 */
    const val TOPIC_RECORD_CTRL = "rokidlab_record_ctrl"

    /**
     * 结果上行（眼镜端 → 手机端）：caps = [事件, JSON 载荷]。
     * 事件 "started" / "stopped" / "error" / "status"；载荷 JSON：path（眼镜端文件绝对路径，
     * stop 成功时必有）、durationSec、bytes、error（失败原因）。
     * stop 成功后手机端凭 path 走 ADB 把 mp4 拉回「下载/Lab」。
     */
    const val TOPIC_RECORD_RESULT = "rokidlab_record_result"

    // ── 离线 TTS PCM 流（手机端 → 眼镜端，B 方案）──
    /**
     * PCM 音频数据下行：caps[0] = 16k/mono/16bit PCM 原始字节（TYPE_BYTES），流式分块
     * （每块约 100ms / 4KB）。眼镜端 PcmStreamPlayer 用 AudioTrack 播放。
     */
    const val TOPIC_TTS_PCM = "rokidlab_tts_pcm"

    /** PCM 流控制下行：caps = ["start", 采样率] / ["end"] / ["stop"]（打断立即静音）。 */
    const val TOPIC_TTS_PCM_CTRL = "rokidlab_tts_pcm_ctrl"

    /**
     * 连续对话（多轮免唤醒）续听请求：**眼镜端 → 手机端**，经 RFCOMM 推送通道上行。
     *
     * 为什么必须由眼镜端发起、却由手机端执行：官方 AssistServer 的 `AudioFinishedHandler`
     * 只处理**入站**（手机→眼镜）的 `Ai` 帧（真机 `_g_proto_trace.md` 实测：`[wire] recv
     * cmd=Ai` → `AudioFinishedHandler handle` → `aiAudioFinishWake` → `startNewTalk`）。
     * 眼镜本机 `sendAi("TTS_AudioFinished")` 是**出站**帧，官方自己的分发器收不到，
     * 实测（21:07:32）发完官方侧毫无反应 → 麦克风不会重开。
     *
     * 而「何时算播完」只有眼镜端知道（手机端下发 `tts_play` 后拿不到播放进度）。
     * 所以：眼镜端在 TTS 真正播完的时刻推本标记，手机端收到后经 CXR `Ai` 频道下发
     * `TTS_AudioFinished`（入站 → 官方重开拾音）。
     */
    const val MARKER_CONTINUE_DIALOG = "__LAB_CONTINUE_DIALOG__"

    /**
     * 回复播完空闲退出：**眼镜端 → 手机端**，经 RFCOMM 推送通道上行（2026-11-17）。
     *
     * 语义：连续对话开关**关闭**时，眼镜端 Lab 回复 TTS 播完且 1.5s 内无新一轮播报
     * （AiTakeoverCoordinator.REPLY_IDLE_EXIT_DELAY_MS），眼镜端推本标记；
     * 手机端收到后经 CXR `Ai` 频道下发官方 `Ai_OnLineInstruct control_screen=off`
     * → 官方 AssistServer 先 `exitAI()` 退出助手、200ms 后 `screenSleep()` 息屏。
     *
     * 为什么仍由手机端执行：`Ai_OnLineInstruct` 与 `TTS_AudioFinished` 同理只有
     * **入站**（手机→眼镜）帧才进官方分发器，眼镜本机 sendAi 出站帧官方收不到。
     * 连续对话开关开启时眼镜端走 MARKER_CONTINUE_DIALOG 续听，不发本标记。
     */
    const val MARKER_REPLY_IDLE_EXIT = "__LAB_REPLY_IDLE_EXIT__"

    /**
     * 眼镜端 WiFi 真实状态上行（2026-11-17 修「设置卡 WiFi 状态不真实」）：
     * 眼镜端在网络变化 / 收到 `rokidlab_wifi_query` / 推送链路
     * 建立时，以前缀 + JSON 载荷主动上报当前 WiFi 连接状态：
     * `{"connected":true,"ssid":"X","ssidKnown":true}`（ssidKnown=false = 无定位权限拿不到 SSID）。
     * ⚠️ 双端同源常量：改动请双改。
     */
    const val MARKER_GLASSES_WIFI = "__LAB_GLASSES_WIFI__"

    // ── ASR 推送通道 WiFi 握手（防同网段主机挤占）──
    /**
     * ASR 推送通道（眼镜端 [AsrPushServer] 的 7660 TCP 监听）WiFi 建链握手令牌。
     *
     * 为什么需要：眼镜端该监听绑 `0.0.0.0`，且接入语义是「替换式单客户端」——同网段任意
     * 主机连上 7660 就能挤掉真手机的推送连接（表现为眼镜上 AI 回答文字停更），
     * 并可读取本通道下发的 ASR 文本。手机端建链后立即写入本令牌，眼镜端校验通过才接入；
     * 超时或内容不符则直接关闭连接，不再成为「当前客户端」。
     *
     * RFCOMM 通道不做校验：蓝牙 SPP 建链本身已由配对链路鉴权，无同网段暴露面。
     *
     * 兼容性：旧版眼镜端会把这几个字节当「上行垃圾数据」丢弃（本通道原本就只下行），
     * 因此「新手机端 + 旧眼镜端」不受影响；反向组合需两端同步升级（双端版本本就要求一致）。
     */
    val ASR_PUSH_HANDSHAKE: ByteArray = "ROKIDPUSH1".toByteArray(Charsets.UTF_8)

    // ── 工具确认通道（Phase 4：call_phone 等副作用工具执行前的眼镜端用户确认）──
    /**
     * 确认请求下行（手机端 → 眼镜端）：
     * caps = [requestId, 工具名, 摘要文案] —— 旧二值放行（点头=允许 / 摇头=取消）
     * caps = [requestId, 工具名, 摘要文案, mode, optA, optB] —— 2026-12-04 选择题扩展：
     *   mode="choice" 时眼镜显示「点头=A / 摇头=B」，回执 yes=选A、no=选B。
     *   第 4~6 字段是**尾部可选**：旧手机端不下发 ⇒ 眼镜端走二值放行，零改动兼容。
     */
    const val TOPIC_TOOL_CONFIRM = "rokidlab_tool_confirm"
    /**
     * 确认模式：absent/"" = 二值放行；"choice" = 二值选择题（历史口径：点头=A、摇头=B）。
     *
     * 2026-12-17 决策交互统一范式（尾部追加，旧端读不到 mode 扩展 → 退化成二值放行，零改动兼容）：
     * - "choice_list"：3~6 项单选，前后滑移高亮、点头提交当前项；
     * - "multi"：多选项，前后滑移高亮、单击打钩/取消、点头提交整组；
     * - "category"：分类选择，左右滑切类、前后滑类内移、单击打钩、点头一次提交。
     *
     * ★ 统一口径（最高优先级，所有模式恒定）：滑动=选择、单击=打钩、点头=最终确认、
     *   摇头=放弃整题、说话=自由文本作答。历史 "choice" 仍按老口径（点头=A/摇头=B）
     *   以兼容现网；新下发的选择题一律用 choice_list/multi/category 走统一口径。
     * 双端同源常量（改动请双改，逐字一致）。
     */
    const val CONFIRM_MODE_CHOICE = "choice"
    const val CONFIRM_MODE_CHOICE_LIST = "choice_list"
    const val CONFIRM_MODE_MULTI = "multi"
    const val CONFIRM_MODE_CATEGORY = "category"
    /** 确认结果上行（眼镜端 → 手机端）：caps = [requestId, "yes"/"no"/"timeout"] */
    const val TOPIC_TOOL_CONFIRM_RESULT = "rokidlab_tool_confirm_result"
    /** 确认窗口关闭下行（手机端 → 眼镜端）：点头/摇头手势在手机端应答后，通知眼镜端清掉悬浮窗。caps = [requestId] */
    const val TOPIC_TOOL_CONFIRM_CLOSE = "rokidlab_tool_confirm_close"

    /**
     * 决策输入上行（眼镜端 → 手机端，2026-12-17 四类决策统一范式）：
     * 状态真相源在手机端 AskUserChannel（它持有 pending waiter + 选项原文），
     * 眼镜端只负责采集触摸板输入并上报，由手机端更新高亮/勾选态后回投决策面板帧。
     * caps = [requestId, action, value]：
     * - action="move"，value="+1"/"-1"（前后滑=类内移高亮）；
     * - action="category"，value="+1"/"-1"（左右滑=切类）；
     * - action="toggle"，value=空（单击=打钩/取消当前项）；
     * 点头=提交 / 摇头=放弃仍走手机端 IMU（[TOPIC_TOOL_CONFIRM_RESULT] 的 yes/no）。
     */
    const val TOPIC_DECISION_INPUT = "rokidlab_decision_input"

    // ── 协议版本与能力握手（插播 B · LinkProtocol v2）──
    /** 当前协议版本。手机端据此判断眼镜端能力，不再靠 try-and-catch 探测。 */
    const val PROTOCOL_VERSION = 2
    /** v1：仅基础频道 + __LAB_* 标记，无能力协商（旧眼镜端） */
    const val PROTOCOL_VERSION_V1 = 1

    /** 眼镜端能力位（bit flags，随握手上报）。手机端用 [Cap] 判断某特性是否可用。 */
    object Cap {
        const val NONE = 0
        /** 支持工具确认窗口（[TOPIC_TOOL_CONFIRM] / [TOPIC_TOOL_CONFIRM_RESULT]） */
        const val TOOL_CONFIRM = 1 shl 0
        /** 支持眼镜端悬浮歌词层（Link 通道歌词） */
        const val LYRIC_OVERLAY = 1 shl 1
        /** 支持 AIUI 自托管宿主（open / close / msg） */
        const val AIUI_HOST = 1 shl 2
        /** 支持下行存活探测 ping（断线重连路由 stale 自愈） */
        const val SELF_HEAL_PING = 1 shl 3
        /** 支持在眼镜端显示手机端下发的图片（[AiChannel.TOPIC_SHOW_IMAGE]） */
        const val SHOW_IMAGE = 1 shl 4
        /** 支持按手机端指令拉起眼镜端页面（[AiChannel.TOPIC_OPEN_APP]，如系统音乐页/歌词页） */
        const val OPEN_APP = 1 shl 5
        /** 支持环境音监听（[TOPIC_AMBIENT_CTRL] + 官方字幕链路白嫖，[CXR_CHANNEL_ACCESSIBILITY]） */
        const val AMBIENT_LISTEN = 1 shl 6
        /** 支持手机端离线 TTS PCM 流播放（[AiChannel.TOPIC_TTS_PCM] / [AiChannel.TOPIC_TTS_PCM_CTRL]） */
        const val TTS_PCM = 1 shl 7
        /** 支持图表全屏查看器（[AiChannel.TOPIC_CHART_PUSH] / [AiChannel.TOPIC_CHART_RESEND]，滑动切换/单击重发/双击退出） */
        const val CHART_VIEW = 1 shl 8
        /** 支持过程时间线 overlay（AgentStep 步骤流，见 [AiChannel.TOPIC_PROCESS_STEP] / [AiChannel.TOPIC_PROCESS_DONE]） */
        const val PROCESS_TIMELINE = 1 shl 9
        /** 支持生成式 HUD 悬浮层（[AiChannel.TOPIC_HUD_CTRL]，场景 DSL 解释渲染） */
        const val HUD = 1 shl 10
        /** 支持眼镜摄像头录像（[TOPIC_RECORD_CTRL] / [TOPIC_RECORD_RESULT]） */
        const val RECORD = 1 shl 11
        /** 当前版本眼镜端默认能力全集 */
        const val ALL = TOOL_CONFIRM or LYRIC_OVERLAY or AIUI_HOST or SELF_HEAL_PING or SHOW_IMAGE or OPEN_APP or AMBIENT_LISTEN or TTS_PCM or CHART_VIEW or PROCESS_TIMELINE or HUD or RECORD
    }

    /**
     * 握手通告（眼镜端 → 手机端）。caps = [version, capsBitmask, linkVersion, processStartAt]。
     * 眼镜端服务就绪时主动上报一次，并对 [TOPIC_HELLO_REQ] 再应答。
     *
     * 第 4 字段 processStartAt（elapsedRealtime 字符串，2026-10-24 新增，旧版眼镜端不带上）：
     * 眼镜端进程启动标记，进程内稳定、重启/重装即变。手机端据此识别「眼镜端服务
     * 换过一个进程世代」→ 重推行为类开关（连续对话/按键答题真值在手机端，
     * 眼镜端 prefs 可能已随重装被清）。解析不到（null/旧版）时按「未知世代」处理，
     * 只影响这一次补推，不阻断其他逻辑。
     */
    const val TOPIC_HELLO = "rokidlab_hello"

    /** 握手请求（手机端 → 眼镜端）。手机端连接建立后主动询问，覆盖「眼镜先启动」场景。 */
    const val TOPIC_HELLO_REQ = "rokidlab_hello_req"
}
