// Rokid SDK 的 CXRLink.sendCustomCmd 自带「注意 Caps 体积」的废弃标记（DeprecationLevel.WARNING），
// 但这是当前唯一的下行通道（CUSTOMAPP 会话 + IMediaStreamService Binder AIDL），
// 替代 API CxrSession 属新 session 架构，迁移=重写连接层，短期内不可能替换，故整文件抑制该告警。
// （与 CxrLHiRokidSession.kt 同决策；2026-10-24 补：Phase 3 拆域时本文件漏继承。）
@file:Suppress("DEPRECATION")

package com.rokidlab.phone.domain

import android.content.pm.PackageManager
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.R
import com.rokidlab.phone.design.RokidHostApp
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.AI_PREFS
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_KEY_QUIZ_ENABLED
import com.rokidlab.phone.glasses.LinkProtocol
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * L3 domain/DeviceControlService —— Phase 3 拆 `CxrLHiRokidSession` 的设备控制域服务。
 *
 * 职责：眼镜端 TTS/歌词/投屏停止等下行指令、APK 安装/启动/停止/卸载/查询、
 * 按键配置与「按键答题」开关下发、WiFi 凭证下发。
 *
 * 依赖：L3 ConnectionService（connectAnd* 编排，经 session.connection）、
 * L2 会话状态（cxrLink / 授权状态经 session 句柄）。
 * Session 保留同名 public 门面（调用方零改动）。
 */
class DeviceControlService(private val session: com.rokidlab.phone.glasses.CxrLHiRokidSession) {
    private companion object {
        const val TAG = "DeviceControlService"

        /** 等待 CXR 会话恢复的上限：宿主服务崩溃后系统约 21s 重启，留 4s 余量 */
        const val LINK_RECOVER_WAIT_MS = 25_000L
    }

    /** 已知 APK 文件名到包名的映射表（兜底 readPackageName 使用） */
    private val KNOWN_APK_PACKAGES = mapOf(
        "RokidLink" to "com.rokidlab.rokidlink",
    )

    /**
     * 发送文本到眼镜端本地 TTS 语音播报（tts_play 下行通道）。
     * 供定时任务 / AI 工具到点时语音提醒使用（App 退后台后链路仍可用）。
     *
     * @param isFinal 本条是否为「一轮对话的最终回复」。默认 false —— 本入口的所有调用点
     *   （定时提醒 / 节点播报 "资料查完了" / 收尾开场白 / AskUser 提示）都是过程话或独立播报，
     *   播完**不做**对话收尾（续听/息屏）。否则每段过程话都会触发官方 startNewTalk，
     *   一轮任务里 itemId 一路自增、最终被官方超时 Exit —— 用户看到"对话被关掉"。
     *   真正的最终回复走 [AiGlassesDelivery] 的 tts_play，那里传 true。
     * @return 发送结果码（0=成功，非 0=失败）
     */
    fun sendTtsToGlass(text: String, isFinal: Boolean = false): Int {
        if (text.isBlank()) return -1
        val link = session.cxrLink ?: return -2
        // 序号让眼镜端精确识别同帧双投递；重试复用同一序号（若首拨其实已送达，
        // 重试会被眼镜端按 seq 丢弃，避免同句播两遍）。
        val seq = AiChannel.nextTtsPlaySeq()
        return try {
            fun send(): Int? {
                val caps = Caps()
                AiChannel.encodeTtsPlay(text, isFinal, seq).forEach { caps.write(it) }
                val r = link.sendCustomCmd(AiChannel.TOPIC_TTS_PLAY, caps)
                if (r == 0) {
                    // 口型数据面：定时提醒/工具语音也让数字人嘴动（眼镜端 TTS，文本伪包络）
                    com.rokidlab.phone.glasses.MouthHudFeed.startSynthetic(
                        text,
                        com.rokidlab.phone.glasses.MouthEnvelope.estimateDurationMs(text),
                    )
                }
                return r
            }
            var result: Int? = send()
            Log.i(TAG, "sendTtsToGlass(\"${text.take(40)}...\") -> $result")
            if (result != null && result != 0) {
                Thread.sleep(500)
                result = send()
                Log.w(TAG, "retry sendTtsToGlass -> $result")
            }
            result ?: -3
        } catch (e: Exception) {
            Log.e(TAG, "sendTtsToGlass failed", e)
            -1
        }
    }

    /**
     * 通知眼镜端立即停止本地 TTS 播报（tts_stop 下行通道）。
     * 对话退出/打断播报时调用：眼镜端 RokidLink 订阅 tts_stop 后调用
     * TtsPlaybackHelper.stop() 作废排队分块并释放正在等待的分块。
     * @return 发送结果码（0=成功，非 0=失败）
     */
    fun stopTtsOnGlass(): Int {
        val link = session.cxrLink ?: return -2
        return try {
            val caps = Caps()
            caps.write(AiChannel.CMD_TTS_STOP)
            // 与下行主链路串行（session.aiCmdLock），避免打断指令与 TTS_Result/tts_play 序列交错
            val result = synchronized(session.aiCmdLock) {
                link.sendCustomCmd(AiChannel.TOPIC_TTS_STOP, caps)
            }
            Log.i(TAG, "sendCustomCmd(${AiChannel.TOPIC_TTS_STOP}) -> $result")
            result ?: -3
        } catch (e: Exception) {
            Log.e(TAG, "stopTtsOnGlass failed", e)
            -1
        }
    }

    /**
     * 通知眼镜端关闭手机投屏接收页（stop_phone_mirror 下行通道）。
     *
     * 眼镜端 PhoneMirrorActivity 设计为 socket 断开后保持前台等待重连
     * （若退后台，重连成功后画面更新在后台不可见 → 表现为"投屏中但眼镜无画面"），
     * 因此停止投屏必须显式下发关闭指令，否则最后一帧画面会一直残留在眼镜上。
     *
     * 不能用 stopApp 整包杀 RokidLink：前台自动保活会在下一次 onResume 立刻重新拉起，
     * 用户体感就是"停止投屏要按两次"。
     * @return 发送结果码（0=成功，非 0=失败）
     */
    fun stopPhoneMirrorOnGlasses(): Int {
        val link = session.cxrLink ?: return -2
        return try {
            val caps = Caps()
            caps.write(AiChannel.CMD_STOP_PHONE_MIRROR)
            val result = synchronized(session.aiCmdLock) {
                link.sendCustomCmd(AiChannel.TOPIC_STOP_PHONE_MIRROR, caps)
            }
            Log.i(TAG, "sendCustomCmd(${AiChannel.TOPIC_STOP_PHONE_MIRROR}) -> $result")
            result ?: -3
        } catch (e: Exception) {
            Log.e(TAG, "stopPhoneMirrorOnGlasses failed", e)
            -1
        }
    }

    /**
     * 是否需要「等会话恢复」再发起操作 —— 关键是区分 `cxrlConnected=false` 的两种成因：
     *
     * ① **有建链正在进行**（`cxrLink != null`：如 stopApp/uninstallApp 刚发起、宿主服务正在重启）
     *    → 等它把会话拉起来复用即可，值得等；
     * ② **没有任何在建会话**（`cxrLink == null`）→ **必须直接新建会话，绝不能等**。
     *
     * ② 为什么不能等：`cxrlConnected` 只由**新建 link** 的 `onConnected` 回调置位
     * （见 `ConnectionService.connectAndRunCustomAppOperation`），等待期间没人建链
     * ⇒ 空等到超时也永远为 false。典型触发场景是 `queryInstalledApps` 结束时的
     * `finishQueries()`：它**先** `cleanup()`（拆链路、`cxrLink=null`、`cxrlConnected=false`）
     * **再**回调 `onComplete`，而调用方紧接着就发安装请求 —— 旧实现因此**必然**空等 25s 后
     * 报失败，且安装指令根本没发到眼镜。
     * 现象：引导页「安装失败 / 请确保眼镜已通过蓝牙连接，然后重试」、
     * 眼镜端日志只有 `Sys_App_Query`、没有任何安装请求（用户实测反馈）。
     * 而「先下载再安装」的商店路径不经过这段 cleanup 紧邻，所以一直是正常的。
     */
    private fun needSessionRecoveryWait(): Boolean =
        !session.cxrlConnected && session.cxrLink != null

    fun installApk(apkFile: File, onInstallResult: ((Boolean) -> Unit)? = null) {
        // 优先从 APK 头读取包名，兜底用文件名
        val packageName = runCatching { readPackageName(apkFile) }.getOrNull() ?: apkFile.name
        // 委托给指定包名重载，消除代码重复
        installApk(apkFile, packageName, onInstallResult)
    }

    /** 安装 APK（指定包名，绕过 APK 头读取——兼容部分国产手机 getPackageArchiveInfo 返回 null） */
    fun installApk(apkFile: File, packageName: String, onInstallResult: ((Boolean) -> Unit)? = null) {
        // CXR 宿主服务（com.rokid.sprite.aiapp）断开后，系统约 21s 才重启它（实测
        // `ActivityManager: Scheduling restart of crashed service ... in 21000ms`）。
        // 若此刻立刻发起安装，会在未就绪的会话上必然超时失败 —— 眼镜端连安装指令都收不到
        // （表现为「RokidLink 安装失败」，且眼镜 /sdcard/Download 里仍是旧包）。
        // 因此先等会话恢复；等待放后台线程，避免调用方（主线程）ANR。
        // 但**只对「有建链正在进行」这种情况等**（见 needSessionRecoveryWait）：
        // 若链路已被 cleanup 拆干净，等下去永远等不到 onConnected，必须直接新建会话。
        if (needSessionRecoveryWait()) {
            Thread({
                if (!awaitCxrSession()) {
                    session.onStatus("眼镜 CXR 服务未就绪（约需 20 秒重启），请稍后重试")
                    onInstallResult?.invoke(false)
                    return@Thread
                }
                installApk(apkFile, packageName, onInstallResult)
            }, "install-apk-wait-link").apply { isDaemon = true }.start()
            return
        }
        if (!session.cxrlConnected) {
            android.util.Log.i("CxrLInstall", "installApk: 无在建会话（cxrLink=null，多为 query 结束时的 cleanup），跳过恢复等待，直接新建会话安装")
        }
        val targetHostApp = session.hostApp
        // 读本地 APK 的 versionCode，供 SDK 误报 false 时用 adbd 复核眼镜端是否真装上新版本
        // （2026-12-09 SilentInstaller statusCode=1 误判 bug；读不到时传 -1 关闭复核，保持原判定）
        val expectedVersionCode = runCatching {
            @Suppress("DEPRECATION")
            session.appContext.packageManager
                .getPackageArchiveInfo(apkFile.absolutePath, 0)?.longVersionCode ?: -1L
        }.getOrDefault(-1L)
        android.util.Log.i("CxrLInstall", "installApk: session.hostApp=$targetHostApp, packageName=$packageName, apkFile=$apkFile, expectedVersionCode=$expectedVersionCode")
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            android.util.Log.w("CxrLInstall", "installApk: prerequisites check FAILED (wifi=${session.isWifiEnabled()}, tokenBlank=${session.token.isNullOrBlank()})")
            onInstallResult?.invoke(false)
            return
        }
        val authToken = session.token.orEmpty()
        android.util.Log.i("CxrLInstall", "installApk: prerequisites OK, connecting... authToken=${authToken.take(8)}...")

        session.onBusyChanged(true)
        runCatching {
            session.onStatus(session.appContext.getString(R.string.detected_package, packageName))
            session.connection.connectAndUpload(authToken, targetHostApp, packageName, apkFile, onInstallResult, expectedVersionCode)
        }.onFailure { error ->
            android.util.Log.e("CxrLInstall", "installApk: exception: ${error.javaClass.simpleName}: ${error.message}")
            session.onStatus(session.appContext.getString(R.string.cxrl_failed_msg, error.message ?: error.javaClass.simpleName))
            session.onBusyChanged(false)
            onInstallResult?.invoke(false)
        }
    }

    fun launchApp(packageName: String, activityClass: String = ".MainActivity", sendCmdAfterLaunch: String? = null, onLaunchResult: ((Boolean) -> Unit)? = null) {
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            onLaunchResult?.invoke(false)
            return
        }
        val authToken = session.token.orEmpty()

        session.onBusyChanged(true)
        session.connection.connectAndLaunch(authToken, targetHostApp, packageName, activityClass, sendCmdAfterLaunch, onLaunchResult)
    }

    /**
     * 通过 SDK 自定义指令，将按键配置（短按/长按 → 应用包名+Activity）发送到眼镜端。
     * 眼镜端 RokidLink 的 KeyButtonService 接收后处理按键事件。
     */
    fun sendKeyButtonConfig(
        shortPkg: String,
        shortActivity: String,
        longPkg: String,
        longActivity: String,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            onResult?.invoke(false)
            return
        }
        val authToken = session.token.orEmpty()

        session.onBusyChanged(true)
        session.connection.connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = CxrAppOperation(
                packageName = "com.rokidlab.rokidlink",
                timeoutMillis = 10_000,
                timeoutMessage = session.appContext.getString(com.rokidlab.phone.R.string.key_btn_timeout),
                bindMessage = session.appContext.getString(com.rokidlab.phone.R.string.key_btn_binding),
                configureFailureMessage = session.appContext.getString(com.rokidlab.phone.R.string.key_btn_config_failed),
                bindFailureMessage = session.appContext.getString(com.rokidlab.phone.R.string.key_btn_bind_failed),
                showConnectionStatus = false,
                onReady = { link ->
                    // CUSTOMAPP 场景构建完成后 cxr-service 才会把自定义指令路由给眼镜端：
                    // 必须先 appStart 并等待 onOpenAppResult 成功，再 sendCustomCmd（与 sendKeyQuizConfig 一致）
                    val entryUri = "com.rokidlab.rokidlink.MainActivity"
                    link.appStart(entryUri, session.connection.glassAppCallback(
                        onStart = { success ->
                            if (success) {
                                val caps = Caps()
                                AiChannel.encodeKeyConfig(shortPkg, shortActivity, longPkg, longActivity)
                                    .forEach { caps.write(it) }
                                val result = link.sendCustomCmd(AiChannel.TOPIC_KEY_CONFIG, caps)
                                val resultMsg = if (result == 0) "OK" else "error=$result"
                                session.onStatus(session.appContext.getString(com.rokidlab.phone.R.string.key_btn_sent, shortPkg, longPkg, resultMsg))
                                onResult?.invoke(result == 0)
                            } else {
                                Log.w(TAG, "appStart failed, cannot send key config")
                                session.onStatus(session.appContext.getString(com.rokidlab.phone.R.string.key_btn_send_failed))
                                onResult?.invoke(false)
                            }
                            session.connection.completeActiveOperation()
                            session.onBusyChanged(false)
                        }
                    ))
                },
                onFailure = {
                    session.cleanup()
                    session.onBusyChanged(false)
                    onResult?.invoke(false)
                },
            ),
        )
    }

    /**
     * 通过 SDK 自定义指令，将 WiFi 凭证（SSID + 密码）发送到眼镜端。
     * 眼镜端系统服务（AssistServer）接收后自动连接 WiFi。
     * 等待 30 秒获取连接状态回调，支持超时和密码错误处理。
     */
    fun sendWifiConfig(
        ssid: String,
        password: String,
        onResult: ((Boolean, String?) -> Unit)? = null,
    ) {
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            onResult?.invoke(false, "缺少前置条件")
            return
        }
        val authToken = session.token.orEmpty()

        session.onBusyChanged(true)
        session.connection.connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = CxrAppOperation(
                packageName = "com.rokidlab.rokidlink",
                timeoutMillis = 30_000,
                timeoutMessage = session.appContext.getString(com.rokidlab.phone.R.string.wifi_config_timeout),
                bindMessage = session.appContext.getString(com.rokidlab.phone.R.string.key_btn_binding),
                configureFailureMessage = session.appContext.getString(com.rokidlab.phone.R.string.wifi_config_failed),
                bindFailureMessage = session.appContext.getString(com.rokidlab.phone.R.string.key_btn_bind_failed),
                showConnectionStatus = false,
                onReady = { link ->
                    val json = """{"module":"setting","ssid":"$ssid","password":"$password","forceReconnect":true}"""
                    Log.i(TAG, "Sending WiFi config: mode=Wifi_Connect, json=$json")
                    
                    val caps = Caps()
                    caps.write("Wifi_Connect")
                    caps.write(json)

                    // 收尾单次化：官方回执快路径与轮询主路径可能竞争，先到者收尾
                    val settled = java.util.concurrent.atomic.AtomicBoolean(false)
                    fun finish(success: Boolean, errorMsg: String?) {
                        if (!settled.compareAndSet(false, true)) return
                        session.connection.completeActiveOperation()
                        session.onBusyChanged(false)
                        if (success) {
                            session.onStatus(session.appContext.getString(com.rokidlab.phone.R.string.wifi_config_success, ssid))
                            onResult?.invoke(true, null)
                        } else {
                            session.onStatus(session.appContext.getString(com.rokidlab.phone.R.string.wifi_config_failed) + ": $errorMsg")
                            onResult?.invoke(false, errorMsg)
                        }
                    }

                    // 快路径：官方 Wifi_Connect_Status 回执。
                    // ⚠️ 2026-11-17 真机实锤：系统层（CxrController onValueUpdate）收到了回执，
                    // 但 App 层 setCXRCustomCmdCbk **从不**回调 cmd=Wifi/Wifi_Connect_Status
                    // —— 官方回执到不了 App。旧版 5s 超时假成功一直掩盖着这条死路。
                    // 保留监听：若日后 SDK 路由修复，此处抢先收尾。
                    session.wifiStatusCallback = { statusJson ->
                        try {
                            Log.i(TAG, "Received Wifi_Connect_Status: $statusJson")
                            val jsonObj = org.json.JSONObject(statusJson)
                            val code = jsonObj.getInt("code")
                            val status = jsonObj.getString("status")
                            if (code == 0 && status == "CONNECTED") {
                                finish(true, null)
                            } else {
                                finish(false, jsonObj.optString("message", "连接失败，请检查密码"))
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Parse Wifi_Connect_Status failed", e)
                            // 回执解析失败**绝不能报成功**——未知结果当已连接会污染设置卡（假成功）
                            finish(false, "眼镜回执异常，请到眼镜端确认网络是否已连接")
                        }
                    }

                    val result = link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_WIFI, caps)
                    Log.i(TAG, "sendCustomCmd(Wifi) -> $result")

                    if (result != 0) {
                        finish(false, "发送失败")
                    } else {
                        // 主路径：轮询眼镜端**此刻真实** WiFi 状态（2026-11-17）。
                        // 依赖本日新建的三件套：眼镜端 GlassesWifiReporter 落盘
                        // glasses_wifi.json（含 ts）、wifi_query 信令强刷状态文件、
                        // 共享 ADB 会话 cat 拉取。官方回执既到不了，就以真实状态为回执——
                        // 比官方回执更可信（连错网络也能看出来）。
                        val deadline = System.currentTimeMillis() + 20_000
                        session.appScope.launch(Dispatchers.IO) {
                            var lastSsid: String? = null
                            while (!settled.get() && System.currentTimeMillis() < deadline) {
                                kotlinx.coroutines.delay(2_000)
                                runCatching { sendWifiQuery() } // 眼镜端 force 重写状态文件
                                kotlinx.coroutines.delay(800)   // 给眼镜端读系统+落文件的处理窗口
                                val json = session.pullGlassesWifiStateJson() ?: continue
                                val live = com.rokidlab.phone.store.GlassesWifiLive.fromJson(json) ?: continue
                                lastSsid = live.ssid
                                if (live.connected) {
                                    if (live.ssidKnown && !live.ssid.isNullOrBlank() && live.ssid != ssid) {
                                        // 眼镜端拿得到 SSID 且连错了别的网络：如实报失败
                                        finish(false, "眼镜连到了别的网络 ${live.ssid}（目标：$ssid）")
                                    } else {
                                        finish(true, null)
                                    }
                                    return@launch
                                }
                            }
                            if (!settled.get()) {
                                val current = lastSsid?.let { "，当前在 $it" } ?: ""
                                finish(false, "20 秒未确认眼镜连上目标 WiFi（期间状态：未连接$current），请检查密码或信号后重试")
                            }
                        }
                    }
                },
                onFailure = {
                    session.cleanup()
                    session.onBusyChanged(false)
                    onResult?.invoke(false, "连接失败")
                },
            ),
        )
    }

    /**
     * 下发 IMU 头动采集启停到眼镜端（v1 查询层）。
     *
     * 轻量信令：链路就绪时复用现有连接直发（与 [sendKeyQuizConfig] 同一模式），
     * 失败仅返回错误码，**不走全链路重建** —— IMU 开流不值得付出 3~5s 的链路重建代价
     * （重建期间 ASR 推送 + ADB 隧道均不可用）；调用方（工具查询侧）可稍后重试。
     *
     * @param screenOffKeepAlive true = 眼镜端息屏期间保持 5Hz 采样不自动停
     *   （常驻消费者：抬头显/摇头息屏/头动规则；probe re-arm 专用）；false = 既有自动停流行为
     * @return 0=成功；-2=链路未就绪；-3/其他=SDK 发送失败
     */
    fun sendImuControl(start: Boolean, screenOffKeepAlive: Boolean = false): Int {
        val link = session.cxrLink ?: return -2
        if (!session.glassesReady) return -2
        return try {
            val caps = Caps()
            AiChannel.encodeImuControl(start, screenOffKeepAlive).forEach { caps.write(it) }
            // 与 sendKeyQuizConfig 同一发送路径：自定义 topic 名不在 SDK 黑名单内，公网 API 直发
            val r = synchronized(session.aiCmdLock) { link.sendCustomCmd(AiChannel.TOPIC_IMU_CTRL, caps) } ?: -3
            Log.i(TAG, "sendImuControl(start=$start) -> $r")
            r
        } catch (e: Exception) {
            Log.e(TAG, "sendImuControl(start=$start) failed", e)
            -3
        }
    }

    /**
     * 查询眼镜端当前 WiFi 真实状态（[AiChannel.TOPIC_WIFI_QUERY]，2026-11-17 设置卡实时显示）。
     *
     * 与 [sendImuControl] 同一轻量信令模式：链路就绪时复用现有连接直发空载荷，
     * 不走全链路重建；眼镜端收到后经 MARKER_GLASSES_WIFI 上行当前连接状态
     * （AsrBridgeCoordinator.onGlassesWifiReport → 设置卡）。失败返回负数，调用方静默即可——
     * 眼镜端的网络变化常驻上报会兜底补推。
     *
     * @return 0=成功；-2=链路未就绪；-3=SDK 发送失败
     */
    fun sendWifiQuery(): Int {
        val link = session.cxrLink ?: return -2
        if (!session.glassesReady) return -2
        return try {
            val caps = Caps()
            val r = synchronized(session.aiCmdLock) { link.sendCustomCmd(AiChannel.TOPIC_WIFI_QUERY, caps) } ?: -3
            Log.i(TAG, "sendWifiQuery -> $r")
            r
        } catch (e: Exception) {
            Log.e(TAG, "sendWifiQuery failed", e)
            -3
        }
    }

    /**
     * 下发抬头唤醒配置到眼镜端（[AiChannel.TOPIC_HEADUP_CFG]）。
     *
     * 与 [sendImuControl] 同一轻量信令模式：链路就绪时复用现有连接直发，
     * **不走全链路重建**（重建期间 ASR 推送 + ADB 隧道均不可用，改个开关不值得）。
     *
     * 校准零点 offset 刻意不在本接口出现：零点由眼镜端自己的传感器采样得出，
     * 手机端只负责下 [AiChannel.CMD_HEADUP_CAL] 指令。若把手机端记的值发过去，
     * 一次「保存设置」就会把用户刚做的校准抹掉。
     *
     * @param command 空串 = 仅保存配置；[AiChannel.CMD_HEADUP_CAL] = 保存后立即校准
     * @return 0=成功；-1=载荷被当地护栏拒绝（不会发出去）；-2=链路未就绪；-3/其他=SDK 发送失败
     */
    fun sendHeadUpConfig(
        enabled: Boolean,
        action: String,
        targetPkg: String,
        angle: Float,
        command: String = "",
    ): Int {
        // 本地先过一遍与眼镜端同源的护栏：非法载荷不占带宽，也便于 UI 立刻报错
        val fields = AiChannel.encodeHeadUpConfig(enabled, action, targetPkg, angle, command)
        val selfCheck = AiChannel.decodeHeadUpConfig(fields)
            ?: run {
                Log.w(TAG, "sendHeadUpConfig: payload rejected by local guard (action=$action pkg='$targetPkg' angle=$angle)")
                return -1
            }
        val link = session.cxrLink ?: return -2
        if (!session.glassesReady) return -2
        return try {
            val caps = Caps()
            fields.forEach { caps.write(it) }
            val r = synchronized(session.aiCmdLock) {
                link.sendCustomCmd(AiChannel.TOPIC_HEADUP_CFG, caps)
            } ?: -3
            Log.i(
                TAG,
                "sendHeadUpConfig(enabled=${selfCheck.enabled} action=${selfCheck.action} " +
                    "pkg='${selfCheck.targetPkg}' angle=${selfCheck.angle} cmd='${selfCheck.command}') -> $r",
            )
            r
        } catch (e: Exception) {
            Log.e(TAG, "sendHeadUpConfig failed", e)
            -3
        }
    }

    /**
     * 下发屏幕控制指令到眼镜端（摇头息屏核心通道）。
     *
     * 走 [LinkProtocol.CXR_CHANNEL_SETTINGS]（`Settings` 频道），绕过 CXR-L SDK 的保留 cmd
     * 黑名单（`Settings` 在黑名单内，`ExternalAppClient.sendCustomCmd` 会直接返回 -1），
     * 故用 `session.rawSendCustomCmd` 经反射取 `IMediaStreamService` 直发。
     *
     * 载荷与官方 APP（com.rokid.sprite.aiapp）屏控**逐字段一致**（真机 logcat 逆向所得），
     * 眼镜端 `cxr-service` → `assistserver` → `RKSettingsManager.setScreenOffTimeout` →
     * `PowerManagerUtils.goToSleep` 完成**真硬件熄屏**（只有系统 uid 1000 的 assistserver
     * 有权，RokidLink 自身无权限，故必须手机下发、眼镜执行）：
     *   caps[0] = "Settings_Update"
     *   caps[1] = JSON 数组字符串 `[{"key":"settings_screen_offTimeout","value":"<秒>"}]`
     *   其中 value 必须是**字符串**（官方实现如此，改成数字眼镜端解析不到）。
     *
     * 取值含义（官方约定，逆向印证）：0=常关（强制熄屏）/ 5·10·20=秒 / 864000=常亮。
     *
     * ⚠️ 本方法现仅用于「常灭态解锁」一次性迁移（见 ShakeToSleepDetector）：sec=0 会使
     * assistserver 走 screenAlwaysOff() 在驱动层钉死显示，摇头息屏改用 [sendControlScreenOff]。
     * @param sec 目标屏保超时（秒）；发非 0 值可解除 0 带来的常灭态（jbdPowerOn→false+唤醒）
     * @return 0=成功；-1=链路未就绪；-3/其他=SDK 发送失败
     */
    fun sendScreenOffTimeout(sec: Int): Int {
        val link = session.cxrLink ?: return -1
        if (!session.glassesReady) return -1
        val payload = JSONArray()
            .put(JSONObject().put("key", "settings_screen_offTimeout").put("value", sec.toString()))
            .toString()
        return try {
            val caps = Caps()
            caps.write("Settings_Update")
            caps.write(payload)
            val r = synchronized(session.aiCmdLock) {
                session.rawSendCustomCmd(link, LinkProtocol.CXR_CHANNEL_SETTINGS, caps)
            }
            Log.i(TAG, "sendScreenOffTimeout(sec=$sec) -> $r")
            r
        } catch (e: Exception) {
            Log.e(TAG, "sendScreenOffTimeout(sec=$sec) failed", e)
            -3
        }
    }

    /**
     * 官方熄屏指令（**摇头息屏的正确姿势，2026-10-31 逆向 assistserver 实锤**）。
     *
     * 载荷与官方手机 APP「控制屏幕」逐字段一致：
     *   Ai 频道 caps[0] = "Ai_OnLineInstruct"（KEY_BLUETOOTH_AI_ONLINE_FUNCTION）
     *   caps[1] = `{"command":"control_screen","params":{"action":"off"}}`
     * 眼镜端 OnlineFunctionHandler → InstructService → ControlScreenAction：
     * 先 `exitAI()`，200ms 后 `PowerUtils.screenSleep()` =
     * `PowerManager.goToSleep(now, reason=GO_TO_SLEEP_REASON_SLEEP_BUTTON(6), flags=NO_DOZE(1))`。
     * **纯灭屏：不写 screen_offTimeout、不写驱动文件，所有唤醒路径（抬头/按键/语音/文字）
     * 完全不受影响**——与 [sendScreenOffTimeout(0)] 的「驱动级常灭」有本质区别。
     * 副作用：会顺带退出当前 AI 会话（官方如此设计，熄屏语义合理）。
     *
     * @return 0=成功；-1=链路未就绪；-3=SDK 发送失败
     */
    fun sendControlScreenOff(): Int {
        val link = session.cxrLink ?: return -1
        if (!session.glassesReady) return -1
        val payload = JSONObject()
            .put("command", "control_screen")
            .put("params", JSONObject().put("action", "off"))
            .toString()
        return try {
            val caps = Caps()
            caps.write("Ai_OnLineInstruct")
            caps.write(payload)
            val r = synchronized(session.aiCmdLock) {
                session.rawSendCustomCmd(link, LinkProtocol.CXR_CHANNEL_AI, caps)
            }
            Log.i(TAG, "sendControlScreenOff -> $r")
            r
        } catch (e: Exception) {
            Log.e(TAG, "sendControlScreenOff failed", e)
            -3
        }
    }

    /**
     * 下发「按键答题」开关到眼镜端。
     * 开关打开后：短按镜腿按键 = 拍照问AI（覆盖原自定义按键短按），长按不受影响。
     */
    fun sendKeyQuizConfig(
        enabled: Boolean,
        /** false = 轻量模式：只走复用链路直发，不重建会话（语义同 [sendContinueDialogConfig] 同名参数）。
         *  刻意排在 onResult 之前：onResult 必须是最后一个形参，调用方 trailing lambda 才绑得对
         *  （2026-10-24：allowFullReconnect 曾插在 onResult 之后，trailing lambda 被绑到
         *  Boolean 参数上，编译期 Function1 vs Boolean）。 */
        allowFullReconnect: Boolean = true,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        // onResult 防重：超时 onFailure 与迟到的 appStart 回调都可能触发，保证只通知一次
        var resultDelivered = false
        fun deliver(success: Boolean) {
            if (resultDelivered) return
            resultDelivered = true
            onResult?.invoke(success)
        }
        runCatching {
            session.appContext.getSharedPreferences(AI_PREFS, 0).edit()
                .putBoolean(KEY_KEY_QUIZ_ENABLED, enabled)
                .apply()
        }
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            Log.w(TAG, "sendKeyQuizConfig: prerequisites not met, config NOT delivered (enabled=$enabled)")
            deliver(false)
            return
        }
        val authToken = session.token.orEmpty()

        // 轻量配置下发优化：链路已就绪时复用现有连接直接下发自定义指令，
        // 不再走 session.connection.connectAndRunCustomAppOperation 的 session.cleanup() 全链路重建——
        // 重建期间（3~5s）ASR 推送通道与 ADB 隧道均不可用，保存设置后紧接着说话的
        // 第一条语音必然丢失（实测 21:28:46：保存设置→session.cleanup→start 连调两次→通道断开→丢字）。
        val existingLink = session.cxrLink
        if (existingLink != null && session.glassesReady) {
            val caps = Caps()
            AiChannel.encodeQuizConfig(enabled).forEach { caps.write(it) }
            val r = synchronized(session.aiCmdLock) { existingLink.sendCustomCmd(AiChannel.TOPIC_KEY_QUIZ, caps) }
            Log.i(TAG, "sendKeyQuizConfig: reuse existing link, sendCustomCmd(${AiChannel.TOPIC_KEY_QUIZ}, enabled=$enabled) -> $r")
            if (r == 0) {
                deliver(true)
                // 轻量模式（HELLO 补推）不清 busy：此时可能有他人在途操作，
                // 后台同步一条配置不该把别人的忙态抹掉。
                if (allowFullReconnect) session.onBusyChanged(false)
                return
            }
            if (!allowFullReconnect) {
                Log.w(TAG, "sendKeyQuizConfig: light sync only, reuse send failed (r=$r) — give up (will retry on next hello)")
                deliver(false)
                return
            }
            // 复用失败（如 CUSTOMAPP 会话尚未 appStart，自定义指令还路由不到眼镜端）：
            // 退回完整流程重建链路后下发。
            Log.w(TAG, "sendKeyQuizConfig: reuse failed (r=$r), fall back to full connect")
        } else if (!allowFullReconnect) {
            Log.w(TAG, "sendKeyQuizConfig: light sync only, link not ready — give up (will retry on next hello)")
            deliver(false)
            return
        }

        session.onBusyChanged(true)
        session.connection.connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = CxrAppOperation(
                packageName = "com.rokidlab.rokidlink",
                timeoutMillis = 10_000,
                timeoutMessage = "quiz config timeout",
                bindMessage = "Sending quiz config",
                configureFailureMessage = "Configure CXR-L CUSTOMAPP session failed",
                bindFailureMessage = "Bind host service failed",
                showConnectionStatus = false,
                onReady = { link ->
                    // CUSTOMAPP 场景构建完成后 cxr-service 才会把自定义指令路由给眼镜端：
                    // 必须先 appStart 并等待 onOpenAppResult 成功，再 sendCustomCmd（与 launchApp 一致）
                    val entryUri = "com.rokidlab.rokidlink.MainActivity"
                    link.appStart(entryUri, session.connection.glassAppCallback(
                        onStart = { success ->
                            if (success) {
                                // 置一次性冷却标志：appStart 后眼镜端 RokidLink 会真实 resume，
                                // 触发 Sys_App_Resume_Change 上行，需消费该 resume 避免误触发拍照答题。
                                // 用一次性标志而非 3s 时间窗口，避免「开启后 3s 内的第一次按键」被误过滤。
                                session.quizResumeCooling = true
                                session.appScope.launch {
                                    delay(3000)
                                    session.quizResumeCooling = false
                                }
                                // SDK 的 appStart 内部会用传入 cbk 覆盖 setCXRGlassAppCbk，
                                // 这里重新注册「按键答题」的 resume 监听，恢复短按触发拍照答题
                                session.registerKeyQuizResumeListener(link)
                                val caps = Caps()
                                AiChannel.encodeQuizConfig(enabled).forEach { caps.write(it) }
                                val result = link.sendCustomCmd(AiChannel.TOPIC_KEY_QUIZ, caps)
                                Log.i(TAG, "sendCustomCmd(${AiChannel.TOPIC_KEY_QUIZ}, enabled=$enabled) -> $result")
                                deliver(result == 0)
                            } else {
                                Log.w(TAG, "appStart failed, cannot send quiz config")
                                deliver(false)
                            }
                            session.connection.completeActiveOperation()
                            session.onBusyChanged(false)
                        }
                    ))
                },
                onFailure = {
                    session.cleanup()
                    session.onBusyChanged(false)
                    deliver(false)
                },
            ),
        )
    }

    /**
     * 下发「连续对话（多轮免唤醒）」开关到眼镜端。
     *
     * 开关打开后：眼镜端把每条 Lab 回复的本地 TTS「播放结束」当作一轮结束信号，
     * 自动重新开启官方 ai_assist 会话（等价于用户再喊一次唤醒词），用户可直接接着说下一句。
     * 决策点刻意放在眼镜端 —— 只有它拿得到 TTS 真实播完的时刻（ITtsListener.onTtsStop）；
     * 手机端下发 tts_play 后没有播放进度，按文本长度估算会提前开麦，把播报尾音收进麦克风。
     */
    fun sendContinueDialogConfig(
        enabled: Boolean,
        /**
         * false = 轻量模式：只走「复用现有链路直发」，链路不就绪/直发失败即放弃，
         * **不走** connectAndRunCustomAppOperation 全链路重建。
         *
         * 供 HELLO 补推等后台同步用：重建会 session.cleanup() 拆掉在途会话
         * （3~5s 内 ASR 推送通道与 ADB 隧道不可用），后台同步不该有这代价。
         * 用户点击开关仍用默认 true（要可靠送达，宁可重建）。
         *
         * 刻意排在 onResult 之前：onResult 必须是最后一个形参，trailing lambda 才绑得对。
         */
        allowFullReconnect: Boolean = true,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        // onResult 防重：超时 onFailure 与迟到的回调都可能触发，保证只通知一次
        var resultDelivered = false
        fun deliver(success: Boolean) {
            if (resultDelivered) return
            resultDelivered = true
            onResult?.invoke(success)
        }
        // 注：手机端本地持久化不在这里做 —— 由 CxrLHiRokidSession.sendContinueDialogConfig 统一写，
        // 保证「眼镜不在线 / 前置条件不满足」时用户的选择依然被记住（本类只负责下发到眼镜端）。
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            // 2026-10-24：这条路径此前完全静默（无日志、无回执），「开关关了但眼镜端
            // 仍在连续对话」的取证只能靠猜。前置条件不满足 = 配置**没有**下发。
            Log.w(TAG, "sendContinueDialogConfig: prerequisites not met, config NOT delivered (enabled=$enabled)")
            deliver(false)
            return
        }

        // 与 sendKeyQuizConfig 同策略：链路已就绪时复用现有连接直发，不走 connectAndRunCustomAppOperation
        // 的 session.cleanup() 全链路重建（重建期间 3~5s 内 ASR 推送通道与 ADB 隧道均不可用，会丢语音）。
        val existingLink = session.cxrLink
        if (existingLink != null && session.glassesReady) {
            val caps = Caps()
            AiChannel.encodeContinueDialog(enabled).forEach { caps.write(it) }
            val r = synchronized(session.aiCmdLock) {
                existingLink.sendCustomCmd(AiChannel.TOPIC_CONTINUE_DIALOG, caps)
            }
            Log.i(TAG, "sendContinueDialogConfig: reuse existing link, sendCustomCmd(${AiChannel.TOPIC_CONTINUE_DIALOG}, enabled=$enabled) -> $r")
            if (r == 0) {
                deliver(true)
                return
            }
            if (!allowFullReconnect) {
                Log.w(TAG, "sendContinueDialogConfig: light sync only, reuse send failed (r=$r) — give up (will retry on next hello)")
                deliver(false)
                return
            }
            Log.w(TAG, "sendContinueDialogConfig: reuse failed (r=$r), fall back to full connect")
        } else if (!allowFullReconnect) {
            Log.w(TAG, "sendContinueDialogConfig: light sync only, link not ready — give up (will retry on next hello)")
            deliver(false)
            return
        }

        session.onBusyChanged(true)
        session.connection.connectAndRunCustomAppOperation(
            authToken = session.token.orEmpty(),
            targetHostApp = targetHostApp,
            operation = CxrAppOperation(
                packageName = "com.rokidlab.rokidlink",
                timeoutMillis = 10_000,
                timeoutMessage = "continue dialog config timeout",
                bindMessage = "Sending continue dialog config",
                configureFailureMessage = "Configure CXR-L CUSTOMAPP session failed",
                bindFailureMessage = "Bind host service failed",
                showConnectionStatus = false,
                onReady = { link ->
                    // CUSTOMAPP 场景构建完成后 cxr-service 才会把自定义指令路由到眼镜端：
                    // 必须先 appStart 并等 onOpenAppResult 成功，再 sendCustomCmd（与 launchApp / quiz 一致）
                    val entryUri = "com.rokidlab.rokidlink.MainActivity"
                    link.appStart(entryUri, session.connection.glassAppCallback(
                        onStart = { success ->
                            if (success) {
                                // appStart 会让 RokidLink 真实 resume，置一次性冷却消费该 resume，
                                // 避免被误判定为「按键触发的拍照答题」（与 sendKeyQuizConfig 一致）
                                session.quizResumeCooling = true
                                session.appScope.launch {
                                    delay(3000)
                                    session.quizResumeCooling = false
                                }
                                session.registerKeyQuizResumeListener(link)
                                val caps = Caps()
                                AiChannel.encodeContinueDialog(enabled).forEach { caps.write(it) }
                                val result = link.sendCustomCmd(AiChannel.TOPIC_CONTINUE_DIALOG, caps)
                                Log.i(TAG, "sendCustomCmd(${AiChannel.TOPIC_CONTINUE_DIALOG}, enabled=$enabled) -> $result")
                                deliver(result == 0)
                            } else {
                                Log.w(TAG, "appStart failed, cannot send continue dialog config")
                                deliver(false)
                            }
                            session.connection.completeActiveOperation()
                            session.onBusyChanged(false)
                        }
                    ))
                },
                onFailure = {
                    session.cleanup()
                    session.onBusyChanged(false)
                    deliver(false)
                },
            ),
        )
    }

    fun stopApp(packageName: String, onStopResult: ((Boolean) -> Unit)? = null) {
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            onStopResult?.invoke(false)
            return
        }
        val authToken = session.token.orEmpty()

        session.onBusyChanged(true)
        session.connection.connectAndStop(authToken, targetHostApp, packageName, onStopResult)
    }

    /**
     * 等待 CXR 会话恢复（最多 [LINK_RECOVER_WAIT_MS]）。
     * @return true = 已连接；false = 超时仍未恢复
     */
    private fun awaitCxrSession(): Boolean {
        android.util.Log.w("CxrLInstall", "CXR 会话未连接，等待恢复（最多 ${LINK_RECOVER_WAIT_MS}ms）…")
        val deadline = System.currentTimeMillis() + LINK_RECOVER_WAIT_MS
        // 折叠中的眼镜即使链路还在也不可交互：按「未恢复」处理，别空等到超时。
        while (!session.cxrlReady && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        android.util.Log.i("CxrLInstall", "等待结束：cxrlReady=${session.cxrlReady}")
        return session.cxrlReady
    }

    fun uninstallApp(packageName: String, onUninstallResult: ((Boolean) -> Unit)? = null) {
        // 同 installApk：见 needSessionRecoveryWait()（query 结束后的 cleanup 会让
        // cxrlConnected 恒 false，空等 25s 必然失败）
        if (needSessionRecoveryWait()) {
            Thread({
                if (!awaitCxrSession()) {
                    session.onStatus("眼镜 CXR 服务未就绪（约需 20 秒重启），请稍后重试")
                    onUninstallResult?.invoke(false)
                    return@Thread
                }
                uninstallApp(packageName, onUninstallResult)
            }, "uninstall-app-wait-link").apply { isDaemon = true }.start()
            return
        }
        if (!session.cxrlConnected) {
            android.util.Log.i("CxrLInstall", "uninstallApp: 无在建会话（cxrLink=null），跳过恢复等待，直接新建会话卸载")
        }
        val targetHostApp = session.hostApp
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            onUninstallResult?.invoke(false)
            return
        }
        val authToken = session.token.orEmpty()

        session.onBusyChanged(true)
        session.connection.connectAndUninstall(authToken, targetHostApp, packageName, onUninstallResult)
    }

    fun queryInstalledApps(
        packageNames: List<String>,
        onResult: (String, Boolean?) -> Unit,
        onComplete: () -> Unit,
    ) {
        val targetHostApp = session.hostApp
        if (packageNames.isEmpty()) {
            onComplete()
            return
        }
        if (!session.hasGlassesOperationPrerequisites(targetHostApp, requestAuthorizationIfMissing = true)) {
            onComplete()
            return
        }
        val authToken = session.token.orEmpty()

        // 如果已有查询在进行，追加包名并替换回调，不清除已有连接
        if (session.queryQueue.isNotEmpty() && !session.operationStarted) {
            session.queryQueue.addAll(packageNames.filterNot(session.queryQueue::contains))
            session.onQueryResult = onResult
            session.onQueryComplete = onComplete
            return
        }

        // 只读查询绝不能 bump AI 代际：眼镜离线时后台安装检测每 15s 轮询一次，
        // 旧实现走默认 cleanup() → abortCurrentAi() → cancel 生成协程，手机本地
        // run_shell 在 ProcessBuilder.start() 当场 InterruptedException（2026-11-29 真机）。
        // 与 connectAndRunCustomAppOperation 首行同理由：查状态不是用户叫停 AI。
        session.cleanup(abortInFlightAi = false)
        session.queryQueue = java.util.ArrayDeque(packageNames.distinct())
        session.onQueryResult = onResult
        session.onQueryComplete = onComplete
        session.onBusyChanged(true)
        session.connection.queryNext(authToken, targetHostApp)
    }

    internal fun readPackageName(apkFile: File): String {
        // 先尝试从 APK 读取（部分国产手机 getPackageArchiveInfo 可能返回 null）
        @Suppress("DEPRECATION")
        val info = runCatching {
            session.appContext.packageManager.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_ACTIVITIES)
        }.getOrNull()
        val fromApk = info?.packageName?.takeIf { it.isNotBlank() }
        if (fromApk != null) return fromApk
        // 兜底：从文件名推断（已知应用直接查映射表，未知用文件名自身）
        val name = apkFile.nameWithoutExtension
        val mapped = KNOWN_APK_PACKAGES[name] ?: name
        Log.w(TAG, "readPackageName: getPackageArchiveInfo failed, falling back: name=$name → pkg=$mapped")
        return mapped
    }
}
