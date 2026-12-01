package com.rokidlab.phone.feature

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.rokidlab.phone.R
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.app.MainActivity
import com.rokidlab.phone.model.BrewIndex
import com.rokidlab.phone.model.GuideStep
import com.rokidlab.phone.store.GlassesWifiLive
import com.rokidlab.phone.store.StoreActions
import com.rokidlab.phone.util.LocalizationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 商店页动作装配（Phase 5 三轮：从 MainActivity 逐字迁出）。
 *
 * 以扩展函数形式保留对宿主成员的裸引用（接收者即 MainActivity），
 * 与迁移前逻辑逐字一致；MainActivity 仅保留 `actions = buildStoreActions()`。
 * 需要宿主成员可见性为 internal（见 MainActivity 中同批翻转）。
 */
internal fun MainActivity.buildStoreActions(): StoreActions = StoreActions(
        onRefresh = { refreshStoreIndex(manual = true) },
        onHostAppSelected = ::selectRokidHostApp,
        onGoToGuideStep1 = { goToGuideStep1() },
        // 授权按钮必须直接调 requestAuthorization()，不可用 runWithPrerequisites 包装：
        // 包装会导致授权成功后死循环拉起授权页（主页已按此修复，此处为引导入口同规收敛）
        onAuthorize = { cxrL.requestAuthorization() },
        onInstall = { app, target ->
            if (target == "glasses") {
                runWithPrerequisites { installArtifact(app, target) }
            } else {
                installArtifact(app, target)
            }
        },
        onCheckGlassesInstall = ::checkGlassesInstallStateIfNeeded,
        onUninstall = { app, target ->
            if (target == "glasses") {
                runWithPrerequisites { uninstallArtifact(app, target) }
            } else {
                uninstallArtifact(app, target)
            }
        },
        onSelfUpdate = { performSelfUpdate() },
        onSwitchMirror = { showMirrorDialog = true },
        onInstallApk = { apkPickerLauncher.launch("application/vnd.android.package-archive") },
        onLaunch = { app, target -> launchApp(app, target) },
        onSelectMirrorSource = { showMirrorDialog = true },
        onMirrorSelected = { index ->
            switchMirror(index)
            showMirrorDialog = false
        },
        onDismissMirrorDialog = { showMirrorDialog = false },
        onScreenMirrorIpChange = { (application as LabApplication).screenMirrorIp = it },
        onScreenMirrorConnect = { startScreenMirror() },
        onScreenMirrorStart = { startScreenMirror() },
        onScreenMirrorStop = { stopRokidLinkOnGlasses() },
        onScreenMirrorInstallRokidLink = { reinstallRokidLinkOnGlasses() },
        onScreenMirrorOpenRokidLink = { openRokidLinkOnGlasses() },
        onScreenMirrorRetry = { },
        onScreenMirrorBack = { },
        onPhoneMirrorIpChange = { (application as LabApplication).phoneMirrorIp = it },
        onPhoneMirrorPortChange = { (application as LabApplication).setPhoneMirrorPort(it) },
        onPhoneMirrorConnect = { startPhoneMirror() },
        onPhoneMirrorStart = { 
            if (phoneMirrorState.isMirroring) stopPhoneMirror() else startPhoneMirror()
        },
        onPhoneMirrorStop = { stopRokidLinkOnGlasses() },
        onPhoneMirrorInstallRokidLink = { reinstallRokidLinkOnGlasses() },
        onPhoneMirrorOpenRokidLink = { openRokidLinkOnGlasses() },
        onPhoneMirrorRetry = { },
        onPhoneMirrorBack = { },
        onFileManagerIpChange = { (application as LabApplication).fileManagerIp = it },
        onFileManagerConnect = { startFileManager() },
        onFileManagerDisconnect = { },
        onFileManagerStop = { stopRokidLinkOnGlasses() },
        onFileManagerInstallRokidLink = { reinstallRokidLinkOnGlasses() },
        onFileManagerOpenRokidLink = { openRokidLinkOnGlasses() },
        onFileManagerRetry = { },
        onFileManagerBack = { },
        onFileManagerNavigateTo = { },
        onFileManagerRefresh = { },
        onFileManagerUploadFile = { },
        onFileManagerDownloadFile = { },
        onFileManagerDeleteFile = { },
        onFileManagerCreateFolder = { },
        onFileManagerRenameFile = { _, _ -> },
        onCancelDownload = { key -> cancelDownload(key) },
        onExitApp = { finishAndRemoveTask() },
        onSettingsReinstallRokidLink = { reinstallRokidLinkOnGlasses() },
        // 排障入口：主动拉眼镜端状态页（WiFi IP / ADB）。常规流程不弹。
        onSettingsOpenGlassesStatus = { openRokidLinkOnGlasses() },
        onExportLog = { showExportLogDialog() },
        onExportCompatDiagnostics = { exportCompatDiagnostics() },
        onToggleKeepAlive = { toggleKeepAlive() },
        onLaunchGlassAppViaSdk = { pkg, activity ->
            // 放 IO：launchApp 首段 session.cleanup() 为阻塞 IO，主线程同步调用会 ANR
            lifecycleScope.launch(Dispatchers.IO) {
                cxrL.launchApp(
                    packageName = pkg,
                    activityClass = activity,
                    onLaunchResult = { success ->
                        runOnUiThread {
                            log(getString(if (success) R.string.log_glass_app_launch_ok else R.string.log_glass_app_launch_fail, pkg))
                        }
                    }
                )
            }
        },
        onSendKeyButtonConfig = { shortPkg, shortActivity, longPkg, longActivity, onDone ->
            // 放 IO：sendKeyButtonConfig 首段 session.cleanup() 为阻塞 IO，主线程同步调用会 ANR
            lifecycleScope.launch(Dispatchers.IO) {
                cxrL.sendKeyButtonConfig(
                    shortPkg = shortPkg,
                    shortActivity = shortActivity,
                    longPkg = longPkg,
                    longActivity = longActivity,
                    onResult = { success ->
                        runOnUiThread {
                            log(getString(if (success) R.string.log_key_config_sent else R.string.log_key_config_send_failed))
                            onDone(success)
                        }
                    },
                )
            }
        },
        onSwitchLanguage = { code ->
            com.rokidlab.phone.util.LocalizationManager.setLocale(this, code)
            // Recreate activity to apply language
            recreate()
        },
        // 眼镜端 RokidLink 更新（redesign 2026-10-24）：主页横幅 / 设置页警示态共用。
        // 与设置页「重装」的差别只在于入口语义（这里是"版本落后提醒"），安装链路同款。
        onUpdateRokidLink = { reinstallRokidLinkOnGlasses() },
        // 设置页 RokidLink 卡显示「未安装」时强制重查（绕过运行时缓存；SDK 误报由 ADB pm 交叉核验兜底）
        onCheckRokidLinkInstall = { rokidLinkController.checkRokidLinkInstallation(force = true) },
        // 「眼镜 WiFi 配置」浮层（设置页卡 + 乐奇工具页按需入口共用）
        onOpenGlassesWifiConfig = { showGlassesWifiConfig = true },
        onCloseGlassesWifiConfig = { showGlassesWifiConfig = false },
        // 查询眼镜 WiFi 真实状态：①轻量信令（眼镜端 force 重写状态文件+推送实时态）
        // ②ADB 拉状态文件兜底——实测推送通道断开期间上报全部 NO_CLIENT 丢失，
        //   设置卡会永远回落「已配置」旧记录冒充实时状态，文件通道不依赖推送长连接。
        onQueryGlassesWifi = {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { cxrL.sendWifiQuery() }
                // 给眼镜端处理窗口：CXR 订阅回调 → 读系统 WiFi → 落文件/推送
                kotlinx.coroutines.delay(1_500)
                val json = cxrL.pullGlassesWifiStateJson() ?: return@launch
                var live = GlassesWifiLive.fromJson(json) ?: return@launch
                // 2026-11-17「网络名不可见」兜底：眼镜端无定位权限 ⇒ GlassesWifiReporter 只能报
                // ssidKnown:false（WifiManager 恒 "<unknown ssid>"），但 connected 可信。
                // 经共享 ADB 会话 dumpsys wifi 补真名（shell uid 不受 Android 10+ 限制）；拿不到就如实显示未知。
                if (live.connected && !live.ssidKnown) {
                    cxrL.pullGlassesWifiSsidViaDumpsys()?.let { ssid ->
                        live = live.copy(ssid = ssid, ssidKnown = true)
                    }
                }
                applyGlassesWifiLive(live)
            }
        },
        onSendWifiConfig = { ssid, password, onDone ->
            // 放 IO：sendWifiConfig 首段是 session.cleanup()（拆 ADB 会话 / 断 CXR 链路，阻塞 IO），
            // 而本回调由「眼镜 WiFi 配置」页的「连接」按钮在主线程同步调用 —— 眼镜离线时主线程
            // 会卡在建链上超过 5s → 页面无响应（redesign 后该页从启动引导迁出为按需入口）
            lifecycleScope.launch(Dispatchers.IO) {
                cxrL.sendWifiConfig(ssid, password) { success, errorMsg ->
                    runOnUiThread {
                        if (success) {
                            markGlassesWifiConfigured(ssid)
                            // 与旧引导末步同规：配网成功后确保眼镜端 RokidLink 在跑（配置即时生效）。
                            // 2026-11-17 澄清：用户要的是「保留自动拉起、不要自动更新」——
                            // 更新/重装仍只走手动入口（主页横幅、设置页重装），拉起保持自动。
                            autoStartRokidLink()
                        }
                        onDone(success, errorMsg)
                    }
                }
            }
        },
        onInstallLink = { onDone ->
            // 与其他「装到眼镜」的入口对齐（商店 onInstall / installRokidLinkToGlasses /
            // reinstallRokidLinkOnGlasses 都走 runWithPrerequisites）：引导页这条此前是唯一
            // 绕过权限/蓝牙前置的安装入口，缺蓝牙运行时权限时不会拉起请求框而直接硬跑。
            runWithPrerequisites {
                installRokidLinkForGuide { success ->
                    if (success) {
                        markRokidLinkInstalled()
                    }
                    onDone(success)
                }
            }
        },
        onSkipGuideStep = {
            when (prerequisitesState.currentGuideStep) {
                GuideStep.PERMISSIONS -> {
                    // 与「安装」步同规：允许先过，缺的权限可随时在设置里补
                    prerequisitesState = prerequisitesState.copy(permissionsReady = true)
                }
                GuideStep.INSTALL_LINK -> {
                    // 2026-11-27 需求4：跳过 = 本会话不再拦截 + 自动切本机模式
                    // （旧实现只 markRokidLinkInstalled，运行时缓存未写，
                    //   眼镜一连上就被探测翻回 INSTALL_LINK，跳过多少次都会再弹）
                    skipRokidLinkInstallStep()
                }
                else -> {
                    // 其他步骤不支持跳过（CONFIGURE_WIFI 已于 2026-10-24 redesign 退役出启动链路）
                }
            }
        },
)
