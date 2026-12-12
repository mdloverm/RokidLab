package com.rokidlab.phone.domain

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.util.Log
import com.rokid.cxr.Caps
import com.rokid.cxr.link.CXRLink
import com.rokid.cxr.link.callbacks.IGlassAppCbk
import com.rokid.cxr.link.utils.CxrDefs
import com.rokidlab.phone.R
import com.rokidlab.phone.design.RokidHostApp
import com.rokidlab.phone.design.displayName
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.AUTH_PACKAGE_EXTRA
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.AUTH_TOKEN_EXTRA
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.MEDIA_SERVICE_ACTION
import com.rokidlab.phone.glasses.FullCXRLinkCallback
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.LinkVersionGate
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一次 CUSTOMAPP 会话操作的描述（原 `CxrLHiRokidSession` 私有嵌套类，Phase 3 迁至 domain 顶层）。
 */
internal data class CxrAppOperation(
    val packageName: String,
    val timeoutMillis: Long,
    val timeoutMessage: String,
    val configureFailureMessage: String,
    val bindFailureMessage: String,
    val bindMessage: String? = null,
    val showConnectionStatus: Boolean = false,
    val onReady: (CXRLink) -> Unit,
    val onFailure: () -> Unit,
    val onBindFailure: () -> Unit = onFailure,
    /**
     * `onReady` 执行后是否立即结束本次「连接操作」、撤掉超时定时器。
     *
     * 默认 false：绝大多数操作在 onReady 里发出 SDK 调用后**还要等回调**
     * （安装/卸载/启动/停止/查询/拍照），超时是回调不来的必要兜底，必须保留。
     *
     * true 只给「onReady 即启动一个与链路无关的本地长任务」的场景 —— 目前仅 AI 文字发送：
     * onReady 里 launch 的是本地模型生成（多轮工具循环可达几十秒~分钟），
     * 它不依赖任何眼镜 SDK 回调，连接操作本身在 onReady 那一刻就已完成。
     * 若保留超时，timeoutJob 会在生成中途触发 onFailure → `session.cleanup()` →
     * `abortCurrentAi()` 把在途生成 cancel（2026-12-01 真机：连接已成功、
     * cxrlConnected=true，15s 超时仍误杀第二轮模型请求 → 整条消息无回复）。
     */
    val completeOnReady: Boolean = false,
)

/**
 * L3 domain/ConnectionService —— Phase 3 拆 `CxrLHiRokidSession` 的连接编排域服务。
 *
 * 职责：connectAnd* 应用操作家族（安装/启动/停止/卸载/查询/自定义指令）、
 * pending 操作调度与超时、Rokid 主机 App 服务绑定（bind/unbind 反射）、
 * cmd 黑名单绕过。
 *
 * 依赖：L2 会话状态（cxrLink / 连接标志 / 操作状态字段经 session 句柄访问，
 * 字段本体保留在 Session 以维持 cleanup 的单一清理入口）；
 * 指令监听注册（registerGlobalCmdListener）仍由 Session 持有。
 */
class ConnectionService(private val session: com.rokidlab.phone.glasses.CxrLHiRokidSession) {
    private companion object { const val TAG = "ConnectionService" }

    /** 缓存反射获取的 ServiceConnection 字段，避免每次操作都反射遍历 */
    @Volatile
    private var cachedServiceConnectionField: java.lang.reflect.Field? = null

    /**
     * 佩戴状态轮询只启动一次（会话级单例）。跟随 [com.rokidlab.phone.glasses.CxrLHiRokidSession.cxrLink]
     * 当前值，不绑某条链路实例——App 启动阶段有多次短命探测链路（查安装状态/已装 app），
     * 每条 onConnected 都会触发，探测完 cleanup() 把链路置 null，绑实例的循环会永久退出。
     */
    @Volatile
    private var wearPollStarted = false

    /**
     * 周期调用 getGlassDeviceInfo()，SDK 回传的 GlassInfo.wearingStatus 经 onDeviceInfo 处理。
     * 单例启动、每轮读 session.cxrLink 当前值；链路断开（null）时跳过、下条链路连上自然恢复。
     * 折叠时 keepCxrLink 保留链路，展开事件能被继续查到。
     */
    private fun ensureWearStatusPoll() {
        if (wearPollStarted) return
        val shouldStart = synchronized(this) {
            if (wearPollStarted) false else { wearPollStarted = true; true }
        }
        if (!shouldStart) return
        session.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(1500L)
            while (true) {
                val current = session.cxrLink
                if (current != null && session.cxrlConnected) {
                    runCatching { current.getGlassDeviceInfo() }
                        .onFailure { Log.w(TAG, "wear-status poll failed: ${it.message}") }
                }
                kotlinx.coroutines.delay(3000L)
            }
        }
    }

    /** 已 bind 的 Rokid 主机 App ServiceConnection（cleanup 时统一 unbind，防泄漏） */
    private val boundConnections = java.util.concurrent.CopyOnWriteArrayList<ServiceConnection>()

    internal fun connectAndUpload(
        authToken: String,
        targetHostApp: RokidHostApp,
        packageName: String,
        apkFile: File,
        onInstallResult: ((Boolean) -> Unit)?,
        expectedVersionCode: Long = -1L,
    ) {
        // ── 「装成功却报失败」误判兜底的复核上下文（2026-12-09）──
        // verifyStartAt 作 hello 时间窗下界：装 RokidLink 会重启承载 RFCOMM 隧道的服务，
        // 复核若只用 adbd 会撞进通道重建窗口（15:19:30–59 持续 channel busy）；而眼镜端
        // 新包会通过 CXR 主链路上报 hello linkVersion（不依赖 adbd）。记录本轮安装起点，
        // 只认安装开始后刷新的新 hello，避免被旧进程的握手骗过。
        val verifyStartAt = System.currentTimeMillis()
        val isLinkPkg = packageName == "com.rokidlab.rokidlink"
        val localVersionName = runCatching {
            @Suppress("DEPRECATION")
            session.appContext.packageManager
                .getPackageArchiveInfo(apkFile.absolutePath, 0)?.versionName
        }.getOrNull()
        // 用 lateinit 让 lambda 可以捕获自身构造完成后的引用
        lateinit var myOp: CxrAppOperation
        myOp = CxrAppOperation(
            packageName = packageName,
            // 180s：APK（RokidLink ≈12.8MB）经蓝牙通道上传，冷启动链路实测远慢于热路径
            //（2026-12-01 真机：首次上传 90s 内无任何进度回调被杀，重试后 17~22s 即返回）。
            // 上传期间 SDK 无进度回调，超时只能干等——放宽到 180s 换取冷启动余量。
            timeoutMillis = 180_000,
            timeoutMessage = session.appContext.getString(R.string.waiting_install_result, targetHostApp.displayName(session.appContext)),
            bindMessage = session.appContext.getString(R.string.binding_service, targetHostApp.displayName(session.appContext)),
            configureFailureMessage = session.appContext.getString(R.string.cxrl_config_failed),
            bindFailureMessage = session.appContext.getString(R.string.service_bind_failed, targetHostApp.displayName(session.appContext), targetHostApp.displayName(session.appContext)),
            showConnectionStatus = true,
            onReady = { link ->
                android.util.Log.i("CxrLInstall", "connectAndUpload: onReady! Starting appUploadAndInstall...")
                session.onStatus(session.appContext.getString(R.string.cxrl_ready_installing))
                // 投递最终判定：身份校验 + 状态收尾 + 回执。只调用一次，避免孤儿保护被绕过。
                fun deliver(success: Boolean) {
                    // 身份校验收尾：pendingOperation 被后续操作替换时本回调是迟到孤儿，
                    // 状态绝不能碰（completeActiveOperation(myOp) 返回 false 跳过）；
                    // 但结果必须透传 onInstallResult——否则调用方（引导页/设置页）永远
                    // 等不到回执、updateBusy 不复位，界面卡死转圈（2026-12-01 真机）。
                    val completed = completeActiveOperation(myOp)
                    if (!completed) {
                        android.util.Log.w("CxrLInstall", "connectAndUpload: onInstall orphan (pendingOp replaced), deliver result=$success only")
                    } else {
                        session.onStatus(if (success) session.appContext.getString(R.string.glasses_install_success) else session.appContext.getString(R.string.glasses_install_failed))
                        session.onBusyChanged(false)
                    }
                    onInstallResult?.invoke(success)
                }

                link.appUploadAndInstall(apkFile.absolutePath, glassAppCallback(
                    onInstall = { success ->
                        // 眼镜 AssistServer 的 SilentInstaller 把状态码 1(STATUS_SUCCESS) 误判为失败、
                        // 上报 Sys_Apk_Install_Failed → SDK 透传 false，但包其实已落地（2026-12-09
                        // RokidLink + 眼镜商店 dm40 两次实证）。收到 false 时用系统 adbd 复核眼镜端
                        // versionCode；确认已装目标版本则纠正为成功。复核是阻塞 IO，切后台线程；
                        // 完成后回主线程投递，保持原有孤儿保护 / busy / 回执时序不变。
                        if (!success && (expectedVersionCode > 0 || isLinkPkg)) {
                            android.util.Log.i("CxrLInstall", "connectAndUpload: SDK reported false, verifying (pkg=$packageName expectedVC=$expectedVersionCode isLink=$isLinkPkg)")
                            session.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                // 装 RokidLink 重启 RFCOMM 隧道 ⇒ adbd 通道在回调后数秒内可能一直
                                // channel busy；改为多轮重试，并用「装后新 hello linkVersion」作第二判据
                                // （走 CXR 主链路，不受 adbd 争抢影响）。任一判据确认即纠正为成功。
                                var resolved = false
                                // ── 判据 C（首选，2026-12-09 新增）：SDK appIsInstalled ──
                                // 走 CXR 主链路 binder，和误报 caps 是同一条通道，不依赖 RokidLink 进程、
                                // 也不依赖 adbd 隧道。17:41 实测：装后新 RokidLink 没拉起、RFCOMM/adbd 断、
                                // hello 一个没来——原 A/B 双判据同时失效；唯一活着的就是这条 binder 通道。
                                // 只问「包在不在」这个客观事实，不看被 SilentInstaller 污染的 success boolean。
                                val sdkInstalled = queryInstalledBySdk(link, packageName)
                                android.util.Log.i("CxrLInstall", "connectAndUpload: appIsInstalled=$sdkInstalled (pkg=$packageName)")
                                if (sdkInstalled == true) {
                                    resolved = true
                                } else {
                                    // ── 判据 C 答 false / 超时都进复核循环（2026-12-12 修正）──
                                    // 原来 false 被当成「确定失败」直接落盘：但 SilentInstaller 的 false
                                    // 可能在 PackageManager 提交完成之前就到达（装包已落盘、查询还是旧快照），
                                    // 且 packageName 若走文件名兜底（getPackageArchiveInfo 返 null），查询必答 false。
                                    // 两种都是假失败，故 false 也复核，只是轮数少（3 轮≈6s）避免真空转。
                                    val rounds = if (sdkInstalled == false) 3 else 10
                                    verifyLoop@ for (attempt in 0 until rounds) {
                                        if (attempt > 0) {
                                            delay(2_000L)
                                            // 判据 C'：重查 SDK，包可能刚提交完成（比 adbd 快且不占通道）
                                            if (queryInstalledBySdk(link, packageName, 3_000L) == true) {
                                                resolved = true
                                                break@verifyLoop
                                            }
                                        }

                                        // 判据 B（先查，瞬时无阻塞）：装 RokidLink 后，眼镜新进程经 CXR 主链路
                                        // 上报的 hello 时间晚于本轮安装起点，且版本不低于本地 APK ⇒ 新包已在运行。
                                        var helloOk = false
                                        if (isLinkPkg && !localVersionName.isNullOrBlank()) {
                                            val helloAt = GlassesHandshake.lastHelloAtMs
                                            val glassesVer = GlassesHandshake.linkVersion
                                            helloOk = helloAt > verifyStartAt && glassesVer != null &&
                                                LinkVersionGate.compare(glassesVer, localVersionName) >= 0
                                            android.util.Log.i("CxrLInstall", "connectAndUpload: verify attempt=$attempt helloAt=$helloAt (>start=${helloAt > verifyStartAt}) glassesVer=$glassesVer local=$localVersionName → helloOk=$helloOk")
                                        }

                                        // 判据 A（可能阻塞）：adbd 读眼镜端 versionCode（第三方包主用；RokidLink 通道恢复后也命中）
                                        var adbOk = false
                                        if (!helloOk && expectedVersionCode > 0) {
                                            val verified = session.verifyGlassesApkVersion(packageName, expectedVersionCode)
                                            adbOk = verified == true
                                            android.util.Log.i("CxrLInstall", "connectAndUpload: verify attempt=$attempt adbd=$verified")
                                        }

                                        if (adbOk || helloOk) {
                                            resolved = true
                                            break@verifyLoop
                                        }
                                    }
                                }
                                android.util.Log.i("CxrLInstall", "connectAndUpload: final resolvedSuccess=$resolved (pkg=$packageName)")
                                session.mainHandler.post { deliver(resolved) }
                            }
                        } else {
                            deliver(success)
                        }
                    },
                ))
            },
            onFailure = {
                if (session.pendingOperation === myOp) session.cleanup()
                session.onBusyChanged(false)
                onInstallResult?.invoke(false)
            },
        )
        connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = myOp,
        )
    }

    internal fun queryNext(authToken: String, targetHostApp: RokidHostApp) {
        val packageName = session.queryQueue.pollFirst()
        if (packageName == null) {
            finishQueries()
            return
        }
        connectAndQuery(authToken, targetHostApp, packageName)
    }

    internal fun connectAndQuery(authToken: String, targetHostApp: RokidHostApp, packageName: String) {
        lateinit var myOp: CxrAppOperation
        myOp = CxrAppOperation(
            packageName = packageName,
            timeoutMillis = 30_000,
            timeoutMessage = session.appContext.getString(R.string.query_timeout, packageName),
            configureFailureMessage = session.appContext.getString(R.string.query_config_failed, packageName),
            bindFailureMessage = session.appContext.getString(R.string.service_bind_failed, targetHostApp.displayName(session.appContext), targetHostApp.displayName(session.appContext)),
            onReady = { link ->
                link.appIsInstalled(glassAppCallback(
                    onQuery = { installed ->
                        if (session.pendingOperation !== myOp) {
                            android.util.Log.w("CxrLInstall", "connectAndQuery: onQuery skipped (orphan, pendingOp replaced)")
                            return@glassAppCallback
                        }
                        completeActiveOperation(myOp)
                        session.onQueryResult?.invoke(packageName, installed)
                        queryNext(authToken, targetHostApp)
                    },
                ))
            },
            onFailure = {
                // 查询失败 ≠ 未安装：上报 null（状态未知），由调用方决定保守策略。
                // 绝不能伪造成 false —— 否则眼镜端残留的旧包（如 debug 签名旧版）会被误判为
                // "未安装"而跳过卸载，直接覆盖安装时眼镜端 pm install 报
                // INSTALL_FAILED_UPDATE_INCOMPATIBLE（用户可见的"系统报错"）。
                session.onQueryResult?.invoke(packageName, null)
                queryNext(authToken, targetHostApp)
            },
            onBindFailure = {
                finishQueries()
            },
        )
        connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = myOp,
        )
    }

    internal fun connectAndUninstall(
        authToken: String,
        targetHostApp: RokidHostApp,
        packageName: String,
        onUninstallResult: ((Boolean) -> Unit)?,
    ) {
        lateinit var myOp: CxrAppOperation
        myOp = CxrAppOperation(
            packageName = packageName,
            timeoutMillis = 60_000,
            timeoutMessage = session.appContext.getString(R.string.uninstall_timeout, packageName),
            bindMessage = session.appContext.getString(R.string.binding_service, targetHostApp.displayName(session.appContext)),
            configureFailureMessage = session.appContext.getString(R.string.uninstall_config_failed, packageName),
            bindFailureMessage = session.appContext.getString(R.string.service_bind_failed, targetHostApp.displayName(session.appContext), targetHostApp.displayName(session.appContext)),
            showConnectionStatus = true,
            onReady = { link ->
                session.onStatus(session.appContext.getString(R.string.cxrl_ready_uninstalling, packageName))
                link.appUninstall(glassAppCallback(
                    onUninstall = { success ->
                        val completed = completeActiveOperation(myOp)
                        if (!completed) {
                            android.util.Log.w("CxrLInstall", "connectAndUninstall: onUninstall orphan (pendingOp replaced), deliver result=$success only")
                        } else {
                            session.onStatus(if (success) session.appContext.getString(R.string.glasses_uninstall_success) else session.appContext.getString(R.string.glasses_uninstall_failed))
                            session.onBusyChanged(false)
                        }
                        onUninstallResult?.invoke(success)
                    },
                ))
            },
            onFailure = {
                if (session.pendingOperation === myOp) session.cleanup()
                session.onBusyChanged(false)
                onUninstallResult?.invoke(false)
            },
        )
        connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = myOp,
        )
    }

    internal fun connectAndLaunch(
        authToken: String,
        targetHostApp: RokidHostApp,
        packageName: String,
        activityClass: String,
        sendCmdAfterLaunch: String?,
        onLaunchResult: ((Boolean) -> Unit)?,
    ) {
        lateinit var myOp: CxrAppOperation
        myOp = CxrAppOperation(
            packageName = packageName,
            timeoutMillis = 30_000,
            timeoutMessage = session.appContext.getString(R.string.launch_timeout, packageName),
            bindMessage = session.appContext.getString(R.string.binding_service, targetHostApp.displayName(session.appContext)),
            configureFailureMessage = session.appContext.getString(R.string.launch_config_failed, packageName),
            bindFailureMessage = session.appContext.getString(R.string.service_bind_failed, targetHostApp.displayName(session.appContext), targetHostApp.displayName(session.appContext)),
            showConnectionStatus = true,
            onReady = { link ->
                session.onStatus(session.appContext.getString(R.string.cxrl_ready_launching, packageName))
                // 文档要求 appStart 使用 "${packageName}${activityClassName}" 格式
                val entryUri = "$packageName$activityClass"
                link.appStart(entryUri, object : IGlassAppCbk {
                    override fun onInstallAppResult(success: Boolean) = Unit
                    override fun onUnInstallAppResult(success: Boolean) = Unit
                    override fun onOpenAppResult(success: Boolean) {
                        val completed = completeActiveOperation(myOp)
                        if (!completed) {
                            android.util.Log.w("CxrLInstall", "connectAndLaunch: onOpenAppResult orphan (pendingOp replaced), deliver result=$success only")
                            onLaunchResult?.invoke(success)
                            return
                        }
                        if (success) {
                            // 置一次性冷却标志：appStart 后眼镜端 RokidLink 会真实 resume，
                            // 触发 Sys_App_Resume_Change 上行，消费该 resume 避免误触发拍照答题
                            session.quizResumeCooling = true
                            session.appScope.launch {
                                delay(3000)
                                session.quizResumeCooling = false
                            }
                            // SDK 的 appStart 内部会用传入 cbk 覆盖 setCXRGlassAppCbk，
                            // 重新注册以恢复 onGlassAppResume 回调（按键答题 + ASR 打断信号都依赖它）
                            session.registerKeyQuizResumeListener(link)
                            if (sendCmdAfterLaunch != null) {
                                // 眼镜端已启动，发送自定义命令触发自动操作
                                val cmdResult = link.sendCustomCmd(sendCmdAfterLaunch, Caps())
                                session.onStatus(session.appContext.getString(R.string.cmd_result, sendCmdAfterLaunch, cmdResult))
                            }
                        }
                        session.onStatus(if (success) session.appContext.getString(R.string.glasses_launch_success, packageName) else session.appContext.getString(R.string.glasses_launch_failed, packageName))
                        session.onBusyChanged(false)
                        onLaunchResult?.invoke(success)
                    }
                    override fun onStopAppResult(success: Boolean) = Unit
                    override fun onGlassAppResume(resumed: Boolean) = Unit
                    override fun onQueryAppResult(installed: Boolean) = Unit
                })
            },
            onFailure = {
                if (session.pendingOperation === myOp) session.cleanup()
                session.onBusyChanged(false)
                onLaunchResult?.invoke(false)
            },
        )
        connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = myOp,
        )
    }

    internal fun connectAndStop(
        authToken: String,
        targetHostApp: RokidHostApp,
        packageName: String,
        onStopResult: ((Boolean) -> Unit)?,
    ) {
        lateinit var myOp: CxrAppOperation
        myOp = CxrAppOperation(
            packageName = packageName,
            timeoutMillis = 30_000,
            timeoutMessage = session.appContext.getString(R.string.stop_timeout, packageName),
            bindMessage = session.appContext.getString(R.string.binding_service, targetHostApp.displayName(session.appContext)),
            configureFailureMessage = session.appContext.getString(R.string.stop_config_failed, packageName),
            bindFailureMessage = session.appContext.getString(R.string.service_bind_failed, targetHostApp.displayName(session.appContext), targetHostApp.displayName(session.appContext)),
            showConnectionStatus = true,
            onReady = { link ->
                session.onStatus(session.appContext.getString(R.string.cxrl_ready_stopping, packageName))
                link.appStop(object : IGlassAppCbk {
                    override fun onInstallAppResult(success: Boolean) = Unit
                    override fun onUnInstallAppResult(success: Boolean) = Unit
                    override fun onOpenAppResult(success: Boolean) = Unit
                    override fun onStopAppResult(success: Boolean) {
                        val completed = completeActiveOperation(myOp)
                        if (!completed) {
                            android.util.Log.w("CxrLInstall", "connectAndStop: onStopAppResult orphan (pendingOp replaced), deliver result=$success only")
                        } else {
                            session.onStatus(if (success) session.appContext.getString(R.string.glasses_stop_success, packageName) else session.appContext.getString(R.string.glasses_stop_failed, packageName))
                            session.onBusyChanged(false)
                        }
                        onStopResult?.invoke(success)
                    }
                    override fun onGlassAppResume(resumed: Boolean) = Unit
                    override fun onQueryAppResult(installed: Boolean) = Unit
                })
            },
            onFailure = {
                if (session.pendingOperation === myOp) session.cleanup()
                session.onBusyChanged(false)
                onStopResult?.invoke(false)
            },
        )
        connectAndRunCustomAppOperation(
            authToken = authToken,
            targetHostApp = targetHostApp,
            operation = myOp,
        )
    }

    internal fun connectAndRunCustomAppOperation(
        authToken: String,
        targetHostApp: RokidHostApp,
        operation: CxrAppOperation,
    ) {
        // abortInFlightAi=false：这里拆旧会话是为「建立新会话」服务，发起方自己的请求（如 AI 慢速路径
        // 的 sendAiTextMessage）必须存活到 onReady；抢占代际会把它的代际顶掉导致入口校验失败。
        // 真正需要打断旧请求的场景由调用方（新请求入口）自行抢占代际，或被替换掉的 link 身份兜底。
        session.cleanup(abortInFlightAi = false)
        // 重建链路 = 眼镜重新可用：清掉上一次折叠留下的佩戴态。
        // 不能放在 cleanup() 里 —— 折叠→本机模式的 cleanup 之后还要继续显示「镜腿已折叠」。
        session.glassesWearing = true

        // 佩戴状态处理见 session.applyGlassesWearing —— SDK 通道与 LabLink 蓝牙通道共用同一入口。

        val link = CXRLink(session.appContext).also { newLink ->
            // 反射绕过 CXR-L SDK 的 cmd 黑名单（一次到位：连接建立时清理，
            // 避免过去在 sendAiTextViaLink 每条 AI 消息下行都重复反射一次的开销）
            bypassCmdBlacklist(newLink)
            newLink.setCXRLinkCbk(FullCXRLinkCallback(
                onConnected = { connected ->
                    session.mainHandler.post {
                        session.cxrlConnected = connected
                        // ★ 登记确认通道：本方法开头会调 session.cleanup()（其中 unbind 摘掉会话），
                        //   而 bind 只在构造器 init 里跑过一次 → 重连后登记表永久为空，
                        //   导致 liveSession() 返回 null（现象：capSupport=true 但 session=false，
                        //   图片下发被当成"眼镜未连接"丢弃）。故每次 connected=true 都重新登记。
                        if (connected) com.rokidlab.phone.ai.GlassToolConfirmChannel.bind(session)
                        if (operation.showConnectionStatus) session.onStatus(session.appContext.getString(R.string.cxrl_service_connected, connected.toString()))
                        if (connected) {
                            session.asrBridge.start()
                            // 环境音录入不自动恢复：默认关、由用户显式开启（顶栏耳朵按钮/工具）
                            // 周期查询设备信息拿佩戴状态：单例轮询跟随当前链路，不绑本条 newLink。
                            // （旧的绑实例写法在启动阶段短命探测链路 cleanup 后永久退出，真机只查到一次）
                            ensureWearStatusPoll()
                        }
                        // connected=false 不再停 ASR 桥（2026-11-27）：推送通道独立于 CXR 链路，
                        // CXR 断开/重连窗口里推送可能仍然健康 —— 停桥会让眼镜端 IdleExitGuard
                        // 失去判活主信号，15s 后误退进程（Lab 还开着）。桥的启停收敛到
                        // MainActivity（会话替换 / 真退出），此处只随链路状态启停 ping 由
                        // start() 内部管理（link 为 null 时 ping 自行跳过，不会误发）。
                        session.notifyConnectionChanged()
                        maybeRunPendingOperation()
                    }
                },
                onBtConnected = { connected ->
                    session.mainHandler.post {
                        session.glassBtConnected = connected
                        if (operation.showConnectionStatus) session.onStatus(session.appContext.getString(R.string.bluetooth_connected_status, connected.toString()))
                        session.notifyConnectionChanged()
                        maybeRunPendingOperation()
                    }
                },
                // 设备信息通道：SDK 收到 onDeviceInfoNotifiy 时解析出 GlassInfo.wearingStatus
                // （系统层折叠/展开时稳定下发 {"wearingStatus":"0"/"1"}）。这条路只检查
                // DEVICE_MANAGE（已补），不受 getWearingSwitch 闸门影响，是本机主用判据。
                onDeviceInfo = { info ->
                    val raw = info.wearingStatus
                    android.util.Log.i(TAG, "onGlassDeviceInfo: wearingStatus=$raw")
                    // SDK GlassInfo.wearingStatus 是 String，实测回传 "true"/"false"（SDK 1.1.2），
                    // 系统层 Dev 通知是 "0"/"1"。两种都认，兼容不同 SDK 版本。
                    when (raw?.lowercase()) {
                        "false", "0" -> session.applyGlassesWearing(false, "deviceInfo")
                        "true", "1" -> session.applyGlassesWearing(true, "deviceInfo")
                    }
                },
                // 镜腿折叠/展开（SDK 佩戴回调）：部分设备开关打开时仍能收到，作为兜底通道。
                // 两路都汇入 applyGlassesWearing，重复信号被幂等吃掉。
                onWearingStatus = { wearing ->
                    session.applyGlassesWearing(wearing, "wearCallback")
                },
                // 眼镜 AI 助手场景开关（Ai_SceneStatus 上行）：下行文字链路据此保证
                // ASR_Result 不早于场景打开发送（冷启动首条丢文字竞态，详见 waitAiSceneOpen）。
                // setAiSceneOpen 内部自带同步，可在 binder 回调线程直接调用。
                onAiAssistStart = {
                    android.util.Log.i(TAG, "onGlassAiAssistStart: ai_assist scene opened")
                    session.setAiSceneOpen(true)
                },
                onAiAssistStop = {
                    android.util.Log.i(TAG, "onGlassAiAssistStop: ai_assist scene closed")
                    session.setAiSceneOpen(false)
                    // 眼镜退出 AI 场景 = 用户不想再听了：立刻停掉手机/眼镜两端播报。
                    // 此前只复位场景开关，播报中途退出会一路念到自然结束（真机复现）。
                    // sendCustomCmd 是跨进程调用，放 appScope(Default) 执行，不阻塞 binder 回调线程。
                    // 取舍：这里只闭麦、不 bump 代际 —— 场景可能在工具流程中短暂关闭，
                    // abortCurrentAi() 会误杀在途请求；代价是「生成中退出」时晚到的回复仍会起播，
                    // 若真机复现该场景，再在此改调 abortCurrentAi()。
                    session.appScope.launch { session.stopSpeak() }
                },
                onAiInterrupt = { interrupted ->
                    // onGlassAiInterrupt 来自 SDK 的 onInterruptAiWake：true 表示本次唤醒/播报被打断，
                    // 与场景退出同语义闭麦；false 不处理（避免误停）。
                    if (interrupted) {
                        android.util.Log.i(TAG, "onGlassAiInterrupt: interrupted -> stop speech")
                        session.appScope.launch { session.stopSpeak() }
                    }
                }
            ))
            session.cxrLink = newLink
            newLink
        }

        session.pendingOperation = operation
        session.cxrlConnected = false
        session.glassBtConnected = false
        session.operationStarted = false
        session.operationCompleted = false
        session.timeoutJob = session.appScope.launch {
            delay(operation.timeoutMillis)
            // 使用同步锁检查操作是否已完成，防止竞态条件
            synchronized(session.operationLock) {
                if (session.pendingOperation === operation && !session.operationCompleted) {
                    android.util.Log.e("CxrLInstall", "connectAndRun: TIMEOUT after ${operation.timeoutMillis}ms, session.cxrlConnected=${session.cxrlConnected}, session.glassBtConnected=${session.glassBtConnected}")
                    session.pendingOperation = null
                    session.operationStarted = false
                    session.onStatus(operation.timeoutMessage)
                    operation.onFailure()
                }
            }
        }

        val configured = link.configCXRSession(
            CxrDefs.CXRSession(CxrDefs.CXRSessionType.CUSTOMAPP, operation.packageName),
        )
        if (!configured) {
            android.util.Log.e("CxrLInstall", "connectAndRun: configCXRSession FAILED (package=${operation.packageName})")
            session.pendingOperation = null
            session.operationStarted = false
            session.operationCompleted = true
            session.onStatus(operation.configureFailureMessage)
            operation.onFailure()
            session.cleanup()
            return
        }

        operation.bindMessage?.let(session.onStatus)
        if (!bindRokidHostService(link, targetHostApp, authToken)) {
            android.util.Log.e("CxrLInstall", "connectAndRun: bindRokidHostService FAILED (session.hostApp=$targetHostApp)")
            session.pendingOperation = null
            session.operationStarted = false
            session.onStatus(operation.bindFailureMessage)
            operation.onBindFailure()
            session.cleanup()
        }
        android.util.Log.i("CxrLInstall", "connectAndRun: bindRokidHostService OK, waiting for connected+btConnected...")
        // 直接启动 AI 文字轮询（不依赖 onCXRLConnected：实测该回调在部分会话中不触发）
        session.asrBridge.start()
        // 环境音录入不自动恢复：默认关、由用户显式开启（顶栏耳朵按钮/工具）
        // 连接建立后补发一次 AI 配置到眼镜端（setAiConfig 时可能尚未连接）
        session.aiConfig.pushAiConfigToGlass(session.getAiConfig())
    }

    internal fun maybeRunPendingOperation() {
        synchronized(session.operationLock) {
            val operation = session.pendingOperation ?: return
            if (session.operationStarted || !session.glassesReady) return
            val link = session.cxrLink ?: return
            session.operationStarted = true
            session.operationCompleted = false
            // 注册统一指令监听（眼镜按键拍照问AI / WiFi 连接状态等），再执行具体操作
            session.registerGlobalCmdListener(link)
            operation.onReady(link)
            // 「onReady 即启动本地长任务」的操作（AI 文字发送）：连接操作到这就完成了，
            // 立刻撤掉超时定时器——否则 timeoutJob 会在生成中途误判连接失败、触发
            // onFailure → cleanup → abortCurrentAi 把在途生成 cancel（2026-12-01 真机）。
            // 注意在 operationLock 同步块内调用：completeActiveOperation 会取消 timeoutJob
            // 并清 pendingOperation，与超时回调同一把锁，避免超时协程刚好并发进入。
            if (operation.completeOnReady) {
                android.util.Log.i(TAG, "maybeRunPendingOperation: completeOnReady -> cancel timeout for ${operation.timeoutMessage}")
                completeActiveOperation(operation)
            }
        }
    }

    /**
     * 结束当前在途操作（清状态 + 取消超时定时器）。
     *
     * @param op 操作身份。带身份时在锁内校验 `pendingOperation === op`：
     *   不匹配说明本回调是迟到孤儿（pendingOperation 已被后续操作替换），
     *   返回 false 且**绝不清状态**——否则会把新操作的 timeoutJob/pendingOperation
     *   也清掉，导致新操作永远等不到 onReady/结果（2026-12-01 真机：query 链路
     *   finishQueries 的收尾与紧接其后的 install 注册竞态，install 的结果回调
     *   被误判孤儿，引导页永远转圈）。
     *   返回值语义：true = 本操作被本次调用完成；false = 孤儿跳过（状态属于别的操作）。
     *   无参调用保持旧语义（完成「当前」操作），供发起方同步收尾场景使用。
     */
    internal fun completeActiveOperation(op: CxrAppOperation? = null): Boolean {
        android.util.Log.i("CxrLInstall", "completeActiveOperation() called${if (op != null) " (with op identity)" else ""}")
        synchronized(session.operationLock) {
            // 代际保护：如果 pendingOperation 已被 cleanup() 清成 null，说明当前操作
            // 已被后一个 connectAndRunCustomAppOperation 淘汰，本回调是迟到的孤儿回调，
            // 绝不能再清状态——否则会把新操作的 timeoutJob/pendingOperation 也清掉，
            // 导致新操作永远等不到 onReady 执行，isInstallingRokidLink 永远卡 true。
            // （触发场景：reinstallRokidLinkOnGlasses 里 uninstall 的 SDK 回调在 cleanup 后
            //  迟到到达 → 调 completeActiveOperation → 把紧接其后的 install 操作的状态清了）
            if (session.pendingOperation == null) {
                android.util.Log.w("CxrLInstall", "completeActiveOperation: pendingOperation already null (orphan late callback), skip")
                return false
            }
            if (op != null && session.pendingOperation !== op) {
                android.util.Log.w("CxrLInstall", "completeActiveOperation: pendingOperation is another op (orphan late callback), skip")
                return false
            }
            session.operationCompleted = true
            session.timeoutJob?.cancel()
            session.timeoutJob = null
            session.pendingOperation = null
            session.operationStarted = false
            return true
        }
    }

    /**
     * 判据 C：经 SDK `appIsInstalled` 查询眼镜端是否真的装了目标包（2026-12-09）。
     *
     * 走 CXR 主链路 binder（与 10ms 上报误报 caps 同一条通道），**不依赖 RokidLink 进程、
     * 也不依赖 adbd 隧道**——刚好补上「装 RokidLink 后新进程未拉起 + adbd 断」这个双判据全失效的场景。
     * 只问「包在不在」这个客观事实，不看被 SilentInstaller 误判的 success boolean。
     *
     * @return true=已安装 / false=未安装 / null=超时或异常（结果未知，调用方退回 A/B 兜底）
     */
    private suspend fun queryInstalledBySdk(link: CXRLink, packageName: String, timeoutMs: Long = 5_000L): Boolean? {
        val deferred = CompletableDeferred<Boolean>()
        val called = runCatching {
            link.appIsInstalled(glassAppCallback(
                onQuery = { installed ->
                    android.util.Log.i("CxrLInstall", "queryInstalledBySdk: onQueryAppResult(installed=$installed) pkg=$packageName")
                    if (deferred.isActive) deferred.complete(installed)
                }
            ))
        }
        if (called.isFailure) {
            android.util.Log.w("CxrLInstall", "queryInstalledBySdk: appIsInstalled threw: ${called.exceptionOrNull()?.message}")
            // SDK 调用抛异常前可能已覆盖全局 cbk，稳妥起见恢复一次
            session.mainHandler.post { session.registerKeyQuizResumeListener(link) }
            return null
        }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (result == null) {
            android.util.Log.w("CxrLInstall", "queryInstalledBySdk: timeout after ${timeoutMs}ms pkg=$packageName")
        }
        // ⚠️ SDK 的 appIsInstalled 会用传入 cbk 覆盖全局 setCXRGlassAppCbk，
        // 必须恢复 onGlassAppResume 监听，否则按键答题 / ASR 打断信号丢失。
        // 放到主线程：与 registerKeyQuizResumeListener 历史上的调用线程一致。
        session.mainHandler.post { session.registerKeyQuizResumeListener(link) }
        return result
    }

    internal fun glassAppCallback(
        onInstall: (Boolean) -> Unit = {},
        onUninstall: (Boolean) -> Unit = {},
        onQuery: (Boolean) -> Unit = {},
        onStart: (Boolean) -> Unit = {},
    ): IGlassAppCbk = object : IGlassAppCbk {
        override fun onInstallAppResult(success: Boolean) {
            android.util.Log.i("CxrLInstall", "glassAppCallback: onInstallAppResult(success=$success)")
            session.mainHandler.post { onInstall(success) }
        }

        override fun onUnInstallAppResult(success: Boolean) {
            session.mainHandler.post { onUninstall(success) }
        }

        override fun onOpenAppResult(success: Boolean) {
            session.mainHandler.post { onStart(success) }
        }
        override fun onStopAppResult(success: Boolean) = Unit
        override fun onGlassAppResume(resumed: Boolean) = Unit

        override fun onQueryAppResult(installed: Boolean) {
            session.mainHandler.post { onQuery(installed) }
        }
    }

    internal fun finishQueries() {
        val complete = session.onQueryComplete
        // 后台安装状态查询收尾（含超时 onFailure → queryNext → finishQueries）：
        // 眼镜离线时每 15~30s 触发一次，旧实现走默认 cleanup() → abortCurrentAi()
        // → cancel 生成协程，手机本地的 run_shell 在 ProcessBuilder.start() 当场
        // InterruptedException（2026-11-29 真机第二次复现，代际 bump 日志实锤）。
        // 查状态不是用户叫停 AI，查询收尾只拆连接、不 bump 代际。
        session.cleanup(abortInFlightAi = false)
        session.queryQueue.clear()
        session.onQueryResult = null
        session.onQueryComplete = null
        session.onBusyChanged(false)
        complete?.invoke()
    }

    internal fun bindRokidHostService(link: CXRLink, targetHostApp: RokidHostApp, authToken: String): Boolean {
        val conn = findServiceConnection(link) ?: return false
        val ok = runCatching {
            val intent = Intent(MEDIA_SERVICE_ACTION)
                .setPackage(targetHostApp.packageName)
                .putExtra(AUTH_TOKEN_EXTRA, authToken)
                .putExtra(AUTH_PACKAGE_EXTRA, session.appContext.packageName)
            // 注意：applicationContext 绑定的连接不会随 Activity 销毁自动解绑，
            // 必须登记并在 session.cleanup() 统一 unbind，否则 ServiceConnection 泄漏
            session.appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (ok) boundConnections.add(conn)
        return ok
    }

    /**
     * 反射清空 CXR-L SDK 的 cmd 黑名单字段（混淆名 "d"，String[] 类型）。
     * 仅在 CXRLink 创建时调用一次；SDK 升级导致字段名变化时静默失败并记日志，
     * 不影响主链路（与旧实现每条消息重试的行为等价——字段名变了旧代码同样每条失败）。
     */
    internal fun bypassCmdBlacklist(link: CXRLink) {
        try {
            val field = link.javaClass.superclass.getDeclaredField("d")
            field.isAccessible = true
            field.set(link, arrayOf<String>())
            Log.i(TAG, "CXR-L cmd blacklist bypassed (cleared at link creation)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bypass CXR-L cmd blacklist", e)
        }
    }

    /** 统一解除所有已登记的服务绑定 */
    internal fun unbindAllHostServices() {
        if (boundConnections.isEmpty()) return
        // SDK 若已自行解绑，重复 unbind 会抛 IllegalArgumentException，逐个容错
        boundConnections.forEach { conn ->
            runCatching { session.appContext.unbindService(conn) }
                .onFailure { Log.w(TAG, "unbindService failed (may already be unbound): ${it.message}") }
        }
        boundConnections.clear()
    }

    internal fun findServiceConnection(link: CXRLink): ServiceConnection? {
        // 优先使用缓存的字段
        cachedServiceConnectionField?.let { field ->
            try {
                field.isAccessible = true
                return (field.get(link) as ServiceConnection?)
            } catch (e: Exception) {
                Log.w(TAG, "Cached ServiceConnection field access failed, re-scanning: ${e.message}")
                cachedServiceConnectionField = null
            }
        }
        // 缓存未命中，遍历查找
        var type: Class<*>? = link.javaClass
        while (type != null) {
            try {
                val field = type.declaredFields.firstOrNull { ServiceConnection::class.java.isAssignableFrom(it.type) }
                if (field != null) {
                    field.isAccessible = true
                    cachedServiceConnectionField = field
                    return field.get(link) as ServiceConnection
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to find ServiceConnection in ${type?.name}: ${e.message}")
            }
            type = type.superclass
        }
        Log.e(TAG, "CXR-L ServiceConnection field not found, CXR-L SDK version may be incompatible")
        return null
    }
}
