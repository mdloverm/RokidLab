package com.rokidlab.phone.app

import com.rokidlab.phone.app.*
import com.rokidlab.phone.adb.*
import com.rokidlab.phone.design.theme.BrewThemeManager
import com.rokidlab.phone.design.*
import com.rokidlab.phone.filemanager.*
import com.rokidlab.phone.glasses.*
import com.rokidlab.phone.mirror.*
import com.rokidlab.phone.model.*
import com.rokidlab.phone.network.*
import com.rokidlab.phone.permission.AppPermission
import com.rokidlab.phone.settings.*
import com.rokidlab.phone.store.*
import com.rokidlab.phone.util.*
import com.rokidlab.phone.BuildConfig
import com.rokidlab.phone.R
import com.rokidlab.phone.feature.MainScreen
import com.rokidlab.phone.feature.buildStoreActions
import com.rokidlab.phone.platform.onAvailable
import com.rokidlab.phone.platform.onUnavailable
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.app.Activity
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREFS_NAME = "rokidbrew_preferences"
private const val PREF_ROKID_HOST_APP = "rokid_host_app"
/** 眼镜端 WiFi 已配置过（记录 SSID，仅作"配过一次"的事实，不再作为启动拦截条件） */
private const val PREF_WIFI_CONFIGURED_SSID = "glasses_wifi_configured_ssid"

class MainActivity : AppCompatActivity() {
    private companion object {
        private const val TAG = "MainActivity"
    }

    enum class InstallState { UNKNOWN, NOT_INSTALLED, INSTALLED, INSTALLED_UNKNOWN_VERSION, UPDATE_AVAILABLE }
    internal enum class InstallStateSource { CACHED, VERIFIED }

    internal lateinit var cxrL: CxrLHiRokidSession
    internal lateinit var downloader: ApkDownloader
    internal lateinit var iconLoader: IconLoader
    internal lateinit var mediaLoader: MediaLoader
    internal lateinit var installCache: UserInstallCache

    internal var apps by mutableStateOf(emptyList<BrewApp>())
    internal var busy by mutableStateOf(false)
    internal var refreshing by mutableStateOf(false)
    private var pendingAction: (() -> Unit)? = null
    /** 用户是否在本会话中通过启动按键启动过 RokidLink */
    /** 自动启动链路标记：ensureRokidLinkRunning 成功拉起后置 true，避免每次 onResume 重复 launch */
    /** 是否已对本会话做过 ADB 连通性检测（仅新鲜启动时一次） */
    internal var selfUpdateState by mutableStateOf(
        BrewSelfUpdateState(
            currentVersion = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
        ),
    )
    internal var showUpdatePrompt by mutableStateOf(false)
    internal var selectedHostApp by mutableStateOf(RokidHostApp.DEFAULT)
    internal var cxrConnection by mutableStateOf(CxrConnectionState())
    internal var showMirrorDialog by mutableStateOf(false)
    internal var showRefreshDialog by mutableStateOf(false)
    internal var refreshDialogSuccess by mutableStateOf(false)
    internal var refreshDialogMessage by mutableStateOf("")
    internal var prerequisitesState by mutableStateOf(PrerequisitesState())
    /**
     * 眼镜端 RokidLink 落后于手机端内置版本（2026-10-24 redesign）。
     *
     * true 时主页顶部显示可关闭的更新横幅 + 设置页 RokidLink 卡变警示色；
     * 安装成功 / 版本追平后置 false。三态判定在 [LinkVersionGate]：任一側版本缺失为
     * null（不打扰），这里折叠成"确定落后才 true"。
     */
    internal var linkUpdateAvailable by mutableStateOf(false)
    /** 是否展示「眼镜 WiFi 配置」浮层（设置页卡 + 投屏/文件管理页按需入口共用） */
    internal var showGlassesWifiConfig by mutableStateOf(false)
    /** 眼镜端 WiFi 已配置到的 SSID（null = 未配过）；仅用于设置页卡展示，不参与任何拦截 */
    internal var glassesWifiSsid by mutableStateOf<String?>(null)
    /**
     * 眼镜端 WiFi **真实**连接状态（2026-11-17 修「WiFi 状态不真实」）：
     * 眼镜端 GlassesWifiReporter 经 MARKER_GLASSES_WIFI 主动上报；null = 尚未收到任何上报
     * （眼镜离线/旧版眼镜端）⇒ 设置卡回落显示「已配置/未配置」而非伪造实时态。
     */
    internal var glassesWifiLive by mutableStateOf<GlassesWifiLive?>(null)
    internal var screenMirrorState by mutableStateOf(ScreenMirrorState())
    internal var phoneMirrorState by mutableStateOf(PhoneMirrorState())
    internal var fileManagerState by mutableStateOf(FileManagerState())
    internal var settingsReinstallError: String? = null
    // 日志列表，用于 UI 实时显示（最多保留 100 条）
    private val logMessages = mutableStateListOf<String>()
    // 错误日志导出
    internal var showErrorLogDialog by mutableStateOf(false)
    internal var errorLogContent by mutableStateOf("")
    internal var errorLogSaved by mutableStateOf(false)

    // 本地APK安装状态
    internal var isInstallingLocalApk by mutableStateOf(false)
    internal var localApkInstallProgress by mutableStateOf(0)
    internal var localApkInstallStatus by mutableStateOf("")

    /**
     * 连接眼镜所需的蓝牙权限名 —— 直接取自 [AppPermission] 总表，不再手写一份名单。
     *
     * Android 12 以下 `BLUETOOTH`/`BLUETOOTH_ADMIN` 是 normal 级别、安装即授予，
     * `runtimeNames` 会按 minSdk 过滤成空数组，`all {}` 恒为 true（申请一个不存在的权限
     * 会被系统把整批请求拒掉，所以必须过滤）。
     */
    private val permissions: Array<String>
        get() = AppPermission.runtimeNames(listOf(AppPermission.BLUETOOTH))

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (permissions.all(::hasPermission)) {
                // 权限已就绪，重新评估蓝牙是否也已就绪（避免只过了权限就直接执行）
                proceedIfPrerequisitesReady()
            } else {
                log(getString(R.string.log_bluetooth_permission_denied))
                Toast.makeText(this, this.getString(R.string.bluetooth_permission_denied), Toast.LENGTH_LONG).show()
                // 关键修复(A1)：权限被拒后必须清空 pendingAction，否则首行
                // `if (pendingAction != null) return` 会永久拦截后续所有核心操作
                pendingAction = null
            }
        }

    private val enableBluetoothLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (isBluetoothEnabled()) {
                proceedIfPrerequisitesReady() // 此时权限已就绪，直接执行挂起动作
            } else {
                log(getString(R.string.log_bluetooth_not_enabled))
                // 关键修复(A1)：蓝牙未开启时清空 pendingAction，避免永久死锁
                pendingAction = null
            }
        }

    /** 现代授权 Launcher，替代已废弃的 startActivityForResult + onActivityResult */
    private val authLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            cxrL.handleAuthorizationResult(result.resultCode, result.data)
            if (cxrL.hasAuthorization()) {
                prerequisitesState = prerequisitesState.copy(authorized = true)
            }
        }

    private val phoneInstallStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.getStringExtra(PhoneInstallResultReceiver.EXTRA_MESSAGE)?.let(::log)
            installCheckTick += 1
            refreshPhoneInstallStates()
        }
    }

    internal val apkPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { installLocalApkToGlasses(it) }
    }

    // 手机投屏 - MediaProjection 权限请求
    @Volatile
    private var isStartingPhoneMirror = false

    /**
     * 「截屏」工具的 MediaProjection 授权框。
     *
     * 与投屏那份授权**各是各的**：投屏的 token 归 `PhoneMirrorService` 长期使用，
     * 这里拿到的一次性 token 交给 `ScreenCaptureService` 抓一帧就 `stop()`。
     * 之所以要两块，是因为 targetSdk 34 起一个 MediaProjection 只允许
     * `createVirtualDisplay` 一次（详见 `ScreenCaptureService` 的类注释）。
     */
    private val screenCaptureConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        ScreenCaptureBroker.deliverConsent(result.resultCode, result.data)
    }
    private val phoneMirrorProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // ★ 2026-10-17 二轮审计补：无论授权来自投屏按钮还是 screen_mirror 工具，
        //   结果都要交给 broker 的 mirror 通道 —— 工具线程在闩锁上等的就是它
        //   （按钮路径没人等，多交付一次是幂等空操作）。
        ScreenCaptureBroker.deliverMirrorConsent(result.resultCode, result.data)
        val data = result.data ?: run {
            log(getString(R.string.log_mediaprojection_denied))
            phoneMirrorState = phoneMirrorState.copy(
                isMirroring = false,
                connectionStatus = this@MainActivity.getString(R.string.permission_denied)
            )
            // 眼镜端 RokidLink 已启动，需关闭
            cxrL.stopApp("com.rokidlab.rokidlink")
            phoneMirrorState = phoneMirrorState.copy(rokidLinkRunning = false)
            isStartingPhoneMirror = false
            return@registerForActivityResult
        }
        isStartingPhoneMirror = false
        if (result.resultCode == Activity.RESULT_OK) {
            log(getString(R.string.log_mediaprojection_granted))
            val app = application as LabApplication
            phoneMirrorState = phoneMirrorState.copy(
                isMirroring = true,
                connectionStatus = this@MainActivity.getString(R.string.screen_projection)
            )
            // 异步路由判断：WiFi 可达则直连，否则走蓝牙隧道
            val wifiPort = app.phoneMirrorPort.toIntOrNull() ?: 7654
            namedThread("main-permission-io", start = true) {
                // 首启时眼镜端 IP 上行常晚于本回调：等就绪再探测，否则必然回落到蓝牙隧道
                val wifiIp = app.awaitGlassesIp(2_000L)
                val route = kotlinx.coroutines.runBlocking {
                    app.routeManager.resolve(wifiIp, wifiPort)
                }
                val (targetIp, targetPort, isBT) = when (route) {
                    is com.rokidlab.phone.connection.ConnectionRoute.Wifi -> Triple(route.ip, route.port, false)
                    is com.rokidlab.phone.connection.ConnectionRoute.Bluetooth -> Triple(route.ip, route.localPort, true)
                    is com.rokidlab.phone.connection.ConnectionRoute.None -> {
                        runOnUiThread {
                            log("No route to glasses (WiFi and BT both unavailable)")
                            phoneMirrorState = phoneMirrorState.copy(
                                isMirroring = false,
                                connectionStatus = getString(R.string.mirror_connection_failed)
                            )
                        }
                        return@namedThread
                    }
                }
                Log.i("MainActivity", "PhoneMirror route: $route → $targetIp:$targetPort (BT=$isBT)")
                PhoneMirrorService.startService(
                    this@MainActivity,
                    targetIp,
                    targetPort,
                    result.resultCode,
                    data,
                    isBluetooth = isBT
                )
            }
        } else {
            log(getString(R.string.log_mediaprojection_denied))
            phoneMirrorState = phoneMirrorState.copy(
                isMirroring = false,
                connectionStatus = this@MainActivity.getString(R.string.permission_denied)
            )
            // 眼镜端 RokidLink 已启动，需关闭
            cxrL.stopApp("com.rokidlab.rokidlink")
            phoneMirrorState = phoneMirrorState.copy(rokidLinkRunning = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrewThemeManager.init(this)
        preferHighRefreshRate()
        // 初始化日志收集器（含全局崩溃处理器）
        LogCollector.init(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong())

        BrewIndex.initMirror(this)
        try {
            (application as LabApplication).hidManager.initialize()
        } catch (_: Exception) {
            // 设备不支持蓝牙 HID 时忽略
        }
        downloader = ApkDownloader(this)
        iconLoader = IconLoader(this)
        mediaLoader = MediaLoader(this)
        installCache = UserInstallCache(this)
        selectedHostApp = loadSelectedHostApp()
        // 判断是否为首次启动（SharedPreferences 中无保存的 hostApp id）
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val isFirstRun = prefs.getString(PREF_ROKID_HOST_APP, null) == null
        // 眼镜端 WiFi 历史配置记录（仅展示用，redesign 后不参与启动拦截）
        glassesWifiSsid = prefs.getString(PREF_WIFI_CONFIGURED_SSID, null)?.takeIf { it.isNotBlank() }
        // 初始化前置条件状态：首次用户从步骤1开始，老用户恢复进度
        prerequisitesState = PrerequisitesState(
            hostApp = if (isFirstRun) null else selectedHostApp,
            mirrorSourceSelected = !isFirstRun,
            // 权限步实测：全部已开 → 这一步不出现（老用户不会被引导拦住）；
            // 只要有缺项，就在「安装眼镜端应用」之前先过这一步（AppPermission 是唯一事实来源）
            permissionsReady = AppPermission.missing(this, AppPermission.onboardingPermissions()).isEmpty(),
            // 「安装眼镜端应用」步：2026-10-24 redesign 前每次启动恒 false（刻意不落盘），用户烦；
            // 现在改探测后置位 —— false 才拦截（首次装机），已装/未知都放行；
            // 眼镜端是否落后于内置版本改由主页横幅 + 设置页警示卡提醒（refreshLinkUpdateState）。
            // 初值 null = 探测未完成，按"放行不打扰"处理（老用户冷启动不会被拦在安装步）。
            rokidLinkInstalled = null,
        )
        
        // 检查是否有从FileManagerActivity传来的APK安装请求
        handleIncomingApkInstall(intent = getIntent())
        val app = application as LabApplication
        // 保活残留的旧会话（上次退出未 cleanup）：先释放连接，新会话干净重连。
        // 蓝牙 HID 等系统级能力不受影响（HID 注册与 Activity 无关）。
        if (app.hasCxrL()) {
            // 会话替换：旧会话的 ASR 桥必须显式停掉 —— cleanup() 已不再停桥
            // （桥要跨 CXR 操作周期存活，作为眼镜端判活主信号），若不停，
            // 旧桥的 pushClient 会与新会话的 pushClient 抢同一条 RFCOMM 通道互踢。
            app.cxrL.asrBridge.stop()
            app.cxrL.cleanup()
        }
        cxrL = CxrLHiRokidSession(
            context = this,
            onStatus = ::log,
            onBusyChanged = ::updateBusy,
            onConnectionChanged = { conn ->
                cxrConnection = conn
                // 确保 cxrL 已完成初始化后再调用依赖它的方法
                if (conn.authorized && ::cxrL.isInitialized) {
                    checkRokidLinkInstallation()
                }
                // CXR-L 连接状态变化不影响 running 状态
                // ADB 连通性检测在 onResume 中触发，按键启动后本会话保持已启动
            },
            initialHostApp = selectedHostApp,
            authLauncher = authLauncher::launch,
            // 版本比对联动：眼镜端 HELLO 握手刷新（每次服务就绪都上报）即重算「眼镜端是否落后」
            onGlassesHello = { _ -> refreshLinkUpdateState() },
            // 长驻任务作用域：保活场景下 ASR 推送/轮询不随 Activity 销毁取消
            appScope = (application as LabApplication).appScope,
        )
        (application as LabApplication).setCxrL(cxrL)
        // 眼镜 WiFi 真实状态上报（2026-11-17）：解析载荷写设置卡实时态。回调在推送线程 → 切主。
        cxrL.glassesWifiReportListener = { json ->
            applyGlassesWifiLive(GlassesWifiLive.fromJson(json))
        }
        // 保活开启时启动前台保活服务（通知栏常驻，防系统回收后台能力）；
        // 本机模式下链路已整体断开（需求5），不启动（服务自愈也已被 ensureHeadlessSession 拦截）
        if (!(application as LabApplication).chatLocalOnlyEnabled) {
            (application as LabApplication).startKeepAliveService()
        }
        // 如果之前已授权，同步前置条件状态
        if (cxrL.hasAuthorization()) {
            prerequisitesState = prerequisitesState.copy(authorized = true)
        }
        // 启动时同步 RokidLink 安装状态（含缓存命中 + SDK 查询两种路径）
        checkRokidLinkInstallation()
        // 版本比对：眼镜端握手可能还没到（onGlassesHello 会再刷一次），这里先按已知信息算一轮
        refreshLinkUpdateState()
        apps = runCatching { BrewIndex.loadInitial(this) }.getOrDefault(emptyList())
        log(getString(R.string.log_loaded_apps, apps.size))
        refreshCachedGlassesInstallStates(apps)
        refreshPhoneInstallStates(apps)

        // 检查 PhoneMirrorService 是否正在运行（Activity 重建后恢复状态）
        if (isServiceRunning(this, PhoneMirrorService::class.java)) {
            isStartingPhoneMirror = false
            phoneMirrorState = phoneMirrorState.copy(
                isMirroring = true,
                connectionStatus = getString(R.string.screen_projection)
            )
        }

        // 【安全修复】已移除 TEST_AI_TEXT 广播接收器：
        // 原实现用 RECEIVER_EXPORTED 注册，任意 App 可远程触发 AI 发消息（安全漏洞），
        // 且属于"临时测试"调试残留。AI 链路测试请走应用内对话或 adb 调试通道。

        setContent {
            MainScreen()
        }
        // 仅在非引导模式下启动时自动刷新（引导模式由 LaunchedEffect 在引导完成后处理）
        if (prerequisitesState.canInstallApps) {
            refreshStoreIndex(manual = false)
        }
        // 独立检查 RokidLab 自身更新，不依赖刷新结果或引导状态
        lifecycleScope.launch {
            checkRokidLabUpdate()
        }
        log(getString(R.string.log_ready_authorize, selectedHostApp.displayName))

        // 说明：手机侧权限（蓝牙/通讯录/电话/日历/定位/通知/悬浮窗）与兼容性设置（电池优化/自启动）
        // 一律不在启动期弹窗 —— 全部收敛到引导流程「第四步：开启全部权限」（逐项自动检测 + 点击拉起，
        // 见 GuideScreen.PermissionsStep）。启动期弹窗的历史问题是"同一个权限在多处各弹一次、
        // 且弹完还自动跳设置页"，现在的边界：引导步负责"一次性开齐"，运行期
        // [com.rokidlab.phone.permission.PermissionBridge] 只在工具真的因缺权限失败时兜底拉起 ——
        // 两者都不会重复打扰。
    }

    // ════════════════════════════════════════════════════════════════
    //  生命周期
    // ════════════════════════════════════════════════════════════════
    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(PhoneInstallResultReceiver.ACTION_PHONE_INSTALL_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(phoneInstallStatusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(phoneInstallStatusReceiver, filter)
        }
        // 「截屏」工具的授权框只能由 Activity 弹：挂载窗口 = 界面能弹框的窗口，
        // 挂上之后 AI 工具线程才可能请求到一次系统截屏授权（见 ScreenCaptureBroker）
        ScreenCaptureBroker.attach {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureConsentLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
        // 「投屏」的授权框同样只能由 Activity 弹（2026-10-17 二轮审计补，screen_mirror 工具用）。
        // 与截屏各用一条通道，结果互不串线（见 ScreenCaptureBroker 类注释）。
        ScreenCaptureBroker.attachMirror {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            phoneMirrorProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    override fun onStop() {
        ScreenCaptureBroker.detach()
        ScreenCaptureBroker.detachMirror()
        runCatching { unregisterReceiver(phoneInstallStatusReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        preferHighRefreshRate()
        installCheckTick += 1
        refreshPhoneInstallStates()
        // 不重置 RokidLink 运行状态 - 按键启动后整个会话内保持已启动
        // 每次回到前台尝试触发 ADB 连通性检测（内部保证每会话仅执行一次）
        testAdbOnFreshLaunch()
        // 冷启动/回到前台时确保眼镜端 RokidLink 在运行（2026-10-26 接线：本方法自 v3.5 重构后
        // 一直无调用点，冷启动只探测不拉起 → 眼镜端 Link 不会自动起来）。内部有引导 READY /
        // 已运行去重 / 用户已停止 / 未授权 四道门，未授权场景交给引导流程。
        ensureRokidLinkRunning()
    }

    private fun preferHighRefreshRate() {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return
        val currentMode = display.mode
        val matchingModes = display.supportedModes
            .filter { mode ->
                mode.physicalWidth == currentMode.physicalWidth &&
                    mode.physicalHeight == currentMode.physicalHeight
            }
        val fastestMode = matchingModes.maxByOrNull { it.refreshRate } ?: return
        val preferredMode = if (fastestMode.refreshRate > currentMode.refreshRate) fastestMode else currentMode

        val attributes = window.attributes
        if (
            attributes.preferredDisplayModeId != preferredMode.modeId ||
            attributes.preferredRefreshRate != fastestMode.refreshRate
        ) {
            attributes.preferredDisplayModeId = preferredMode.modeId
            attributes.preferredRefreshRate = fastestMode.refreshRate
            if (Build.VERSION.SDK_INT >= 35) {
                com.rokidlab.phone.platform.RomAdapter.setFrameRatePowerSavingsBalanced(attributes, false)
                    .onUnavailable { Log.w(TAG, "setFrameRatePowerSavingsBalanced: $it") }
            }
            window.attributes = attributes
        }
        if (Build.VERSION.SDK_INT >= 35) {
            com.rokidlab.phone.platform.RomAdapter.requestedFrameRateCategoryHigh()
                .onAvailable { cat ->
                    com.rokidlab.phone.platform.RomAdapter.setRequestedFrameRate(window.decorView, cat)
                        .onUnavailable { Log.w(TAG, "setRequestedFrameRate: $it") }
                }
                .onUnavailable { Log.w(TAG, "setRequestedFrameRate: $it") }
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  商店刷新 / 镜像源切换 / 本地 APK 安装 / 自更新
    // ════════════════════════════════════════════════════════════════
    internal fun refreshStoreIndex(manual: Boolean) {
        if (refreshing) return
        lifecycleScope.launch {
            refreshing = true
            val started = System.currentTimeMillis()
            if (manual) log(getString(R.string.log_refreshing_registry))
            runCatching {
                BrewIndex.refresh(this@MainActivity)
            }.onSuccess { refresh ->
                apps = refresh.apps
                refreshCachedGlassesInstallStates(refresh.apps)
                refreshPhoneInstallStates(refresh.apps)
                installCheckTick += 1
                log(getString(R.string.log_registry_updated, refresh.apps.size))
                if (manual) {
                    showRefreshDialog = true
                    refreshDialogSuccess = true
                    refreshDialogMessage = getString(R.string.refresh_result_ok, refresh.apps.size)
                }
            }.onFailure { error ->
                log(getString(R.string.log_registry_unavailable, error.message ?: error.javaClass.simpleName))
                // 启动自动刷新失败不弹窗，仅后台静默重试；手动刷新失败才弹窗提示用户
                if (manual) {
                    showRefreshDialog = true
                    refreshDialogSuccess = false
                    refreshDialogMessage = getString(R.string.refresh_result_fail, error.message ?: error.javaClass.simpleName)
                }
            }
            val elapsed = System.currentTimeMillis() - started
            if (elapsed < 300) delay(300 - elapsed)
            refreshing = false
        }
    }

    /**
     * 检查 RokidLab 自身更新（固定从 Gitee 获取）
     */
    private suspend fun checkRokidLabUpdate() {
        runCatching {
            BrewIndex.checkSelfUpdate()
        }.onSuccess { update ->
            if (update != null && update.versionCode > BuildConfig.VERSION_CODE && update.apkUrl.isNotBlank()) {
                val wasUpdateAvailable = selfUpdateState.available
                selfUpdateState = selfUpdateState.copy(
                    currentVersion = BuildConfig.VERSION_NAME,
                    currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
                    latestVersion = update.version,
                    latestVersionCode = update.versionCode,
                    apkUrl = update.apkUrl,
                    releaseUrl = update.releaseUrl,
                    notes = update.notes,
                    changes = update.changes,
                    available = true,
                )
                if (!wasUpdateAvailable) showUpdatePrompt = true
                log(getString(R.string.log_update_available, updateVersionLabel(update.version)))
            } else {
                selfUpdateState = selfUpdateState.copy(available = false)
            }
        }.onFailure { error ->
            log(getString(R.string.log_update_check_failed, error.message ?: error.javaClass.simpleName))
        }
    }

    internal fun switchMirror(index: Int) {
        BrewIndex.setMirror(this, index)
        prerequisitesState = prerequisitesState.copy(mirrorSourceSelected = true)
        log(getString(R.string.log_switched_mirror, BrewIndex.getCurrentMirror().name))
        // 只在非引导模式下立即刷新（引导中的刷新由 LaunchedEffect 在引导完成后统一处理）
        if (prerequisitesState.canInstallApps) {
            refreshStoreIndex(manual = true)
        }
    }

    /**
     * L5 应用更新域（Phase 5：本地 APK 安装 + 自助更新迁至 feature/AppUpdateController）。
     */
    internal val updates by lazy { com.rokidlab.phone.feature.AppUpdateController(this) }

    private fun installLocalApkToGlasses(uri: Uri) = updates.installLocalApkToGlasses(uri)
    private fun scheduleClearLocalApkInstallState() = updates.scheduleClearLocalApkInstallState()
    internal fun performSelfUpdate() = updates.performSelfUpdate()


    /**
     * 系统内存压力回调：把图片缓存**连磁盘副本一起**清掉。
     *
     * ## 为什么挂在这里（而不是 onCreate）
     * `MediaLoader.clearCache()` / `IconLoader.clearCache()` 此前是**零调用方**的
     * （只有定义、没有任何调用点 —— 审计里最强的"这段代码从来没有回收路径"信号）：
     * 内存侧已经由 LRU 兜住，但 `cacheDir/registry-media` 与 `cacheDir/registry-icons`
     * 里的图片副本**无限累积**（1080px JPEG 每张约 200KB，逛一天几百 MB），
     * 只有系统清理缓存时才被动回收，用户完全无感知。
     *
     * 📌 挂在 `onTrimMemory` 而不是 `onCreate`：启动时无条件清缓存会让首屏重新下载一遍
     * 全部图标/截图（多花流量与时间，且用户看不出好处）；
     * 而"真的有内存压力了"才是清的正确时机 —— 此时清掉的是**最该回收**的那部分，
     * 且 LRU 本来就会保留最常用的条目，代价可控。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            if (::mediaLoader.isInitialized) mediaLoader.clearCache()
            if (::iconLoader.isInitialized) iconLoader.clearCache()
            Log.i(TAG, "trim memory level=$level: cleared media/icon caches")
        }
    }

    override fun onDestroy() {
        // 退出时清理日志，避免下次打开看到旧日志
        LogCollector.clear()
        if ((application as LabApplication).keepAliveEnabled) {
            // 保活开启：保留 CxrL 蓝牙链路 + 蓝牙 HID 注册，后台能力持续运行。
            // 重开 App 时 onCreate 会对残留旧会话先 cleanup 再建新会话，此处无需断开。
            // 解除会话对本 Activity 的回调引用（防 Activity 被 Application 单例钉住泄漏），
            // 后台链路不受影响，UI 回调降级为纯日志。
            cxrL.detachUiCallbacks()
            Log.i(TAG, "keep-alive enabled: preserving background links on destroy")
        } else {
            // 保活关闭：彻底清理（现状行为）
            if (isFinishing) {
                // 真退出（旋转/配置变更重建不算）：推送长连接是眼镜端 IdleExitGuard
                // 的判活主信号，Lab 真退出必须停桥 —— 否则手机后台进程里的 pushClient
                // 持续重连已死的推送服务，眼镜端也不会按 15s 空闲退出省电。
                cxrL.asrBridge.stop()
            }
            cxrL.cleanup()
            (application as LabApplication).hidManager.destroy()
        }
        // 进程真正退出时关闭眼镜端 RokidLink（isFinishing=false 时为旋转/配置变更重建，跳过）
        if (isFinishing) {
            runCatching { stopRokidLinkNow() }
        }
        super.onDestroy()
    }

    // ── 授权结果由 authLauncher (registerForActivityResult) 处理，无需 onActivityResult ──

    // ════════════════════════════════════════════════════════════════
    //  应用安装状态同步（眼镜 / 手机）—— Phase 5：迁至 feature/StoreInstallStateHolder
    // ════════════════════════════════════════════════════════════════
    internal val storeInstallStates by lazy { com.rokidlab.phone.feature.StoreInstallStateHolder(this) }

    internal var installCheckTick: Int
        get() = storeInstallStates.installCheckTick
        set(value) { storeInstallStates.installCheckTick = value }
    internal val downloadProgress get() = storeInstallStates.downloadProgress
    internal val downloadCancelJobs get() = storeInstallStates.downloadCancelJobs
    internal val phoneInstallStates get() = storeInstallStates.phoneInstallStates
    internal val glassesInstallStates get() = storeInstallStates.glassesInstallStates
    private val glassesInstallStateSources get() = storeInstallStates.glassesInstallStateSources

    internal fun checkGlassesInstallStateIfNeeded(app: BrewApp) = storeInstallStates.checkGlassesInstallStateIfNeeded(app)
    private fun refreshCachedGlassesInstallStates(targetApps: List<BrewApp> = apps) = storeInstallStates.refreshCachedGlassesInstallStates(targetApps)
    private fun refreshGlassesInstallStates(targetApps: List<BrewApp> = apps) = storeInstallStates.refreshGlassesInstallStates(targetApps)
    private fun refreshPhoneInstallStates(targetApps: List<BrewApp> = apps) = storeInstallStates.refreshPhoneInstallStates(targetApps)
    internal fun launchApp(app: BrewApp, target: String) = storeInstallStates.launchApp(app, target)
    internal fun installArtifact(app: BrewApp, target: String) = storeInstallStates.installArtifact(app, target)
    internal fun uninstallArtifact(app: BrewApp, target: String) = storeInstallStates.uninstallArtifact(app, target)
    internal fun cancelDownload(key: String) = storeInstallStates.cancelDownload(key)

    internal fun updateBusy(value: Boolean) = storeInstallStates.updateBusy(value)









    // ════════════════════════════════════════════════════════════════
    //  主机应用与引导 / 日志导出与保活
    // ════════════════════════════════════════════════════════════════
    private fun loadSelectedHostApp(): RokidHostApp {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        return RokidHostApp.fromId(prefs.getString(PREF_ROKID_HOST_APP, null))
    }

    internal fun selectRokidHostApp(hostApp: RokidHostApp) {
        if (selectedHostApp == hostApp) return
        selectedHostApp = hostApp
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(PREF_ROKID_HOST_APP, hostApp.id)
            .apply()
        cxrL.selectHostApp(hostApp)
        glassesInstallStates.clear()
        glassesInstallStateSources.clear()
        installCheckTick += 1
        prerequisitesState = prerequisitesState.copy(hostApp = hostApp, authorized = false)
        log(getString(R.string.log_host_set, hostApp.displayName))
    }

    internal fun goToGuideStep1() {
        // 重置前置条件状态，让用户重新完成引导流程
        // 将 hostApp 和 selectedHostApp 都重置，这样会显示第一步（选择主机应用）
        selectedHostApp = RokidHostApp.DEFAULT
        // 同时清除持久化的 host 选择，确保重启后真的从第一步重来
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .remove(PREF_ROKID_HOST_APP)
            .apply()
        prerequisitesState = prerequisitesState.copy(
            hostApp = null,
            mirrorSourceSelected = false,
            authorized = false,
            permissionsReady = AppPermission.missing(this, AppPermission.onboardingPermissions()).isEmpty(),
            // 安装步改为探测后置位：null = 未知（等 checkRokidLinkInstallation 回执），
            // 眼镜端确认未安装才会拦截在 INSTALL_LINK；不强制重走（redesign 2026-10-24）
            rokidLinkInstalled = null,
        )
        log(getString(R.string.log_guide_step))
        Toast.makeText(this@MainActivity, this@MainActivity.getString(R.string.reset_guide), Toast.LENGTH_SHORT).show()
    }

    /**
     * 眼镜端应用：安装成功 或 用户主动跳过 → 让引导往下走。
     *
     * 2026-10-24 redesign：此前刻意**不落盘**（每次启动都从这一步开始，旧版没人提醒所以宁可勤问）；
     * 现在该步改由探测驱动（眼镜端确认未安装才出现），版本落后改由主页横幅 / 设置页警示卡提醒
     * （[refreshLinkUpdateState]，单一事实来源 = 实时版本比对，不落任何"已确认"状态）。
     */
    internal fun markRokidLinkInstalled() {
        prerequisitesState = prerequisitesState.copy(rokidLinkInstalled = true)
        // 安装的正是内置 APK ⇒ 眼镜端即最新：直接清横幅，不等眼镜端下次 HELLO 重报
        // （装完 RokidLink 未必重启，没有新通告横幅会一直挂到下次握手）
        linkUpdateAvailable = false
    }

    /**
     * 引导安装步「跳过」（2026-11-27 需求4）。
     *
     * 旧实现的 bug：跳过只改 [prerequisitesState]，不写 [LabApplication.rokidLinkInstalled]
     * 运行时缓存 —— 跳过后眼镜端一连上（onConnectionChanged / onCreate）再次
     * checkRokidLinkInstallation，缓存仍是 false → ADB 探测确认未安装 →
     * syncPrerequisitesRokidLink(false) 把引导拦回 INSTALL_LINK，点多少次跳过都会再弹。
     *
     * 现在的语义：
     *  1. 运行时缓存置 true（**不**走 setRokidLinkInstalled —— 那会误写
     *     rokidLinkEverInstalled 持久化"已装过"标记）：此后所有安装探测缓存命中短路，
     *     本会话不再被翻回；本会话结束后缓存随进程消失，下次启动若仍未安装会重新提示；
     *  2. 三个镜像状态同步置已安装（跳过 = 不想被打扰，各功能页不再显示"未安装"卡）；
     *  3. 自动切「本机模式」（LabApplication.setChatLocalOnlyEnabled(true)）——
     *     用户明确表示暂时不用眼镜端，聊天直接走手机侧模型（切回：聊天页眼镜图标）。
     */
    internal fun skipRokidLinkInstallStep() {
        val app = application as LabApplication
        app.rokidLinkInstalled = true
        prerequisitesState = prerequisitesState.copy(rokidLinkInstalled = true)
        linkUpdateAvailable = false
        screenMirrorState = screenMirrorState.copy(rokidLinkInstalled = true)
        phoneMirrorState = phoneMirrorState.copy(rokidLinkInstalled = true)
        fileManagerState = fileManagerState.copy(rokidLinkInstalled = true)
        log(getString(R.string.guide_skip_link_local_only))
        Toast.makeText(this, getString(R.string.guide_skip_link_local_only), Toast.LENGTH_LONG).show()
        // 本机模式切换内部会断开眼镜端链路（需求5）：跳过安装 = 不用眼镜，顺势断干净
        app.setChatLocalOnlyEnabled(true)
    }

    /**
     * 重算「眼镜端 RokidLink 是否落后于手机端内置版本」。
     *
     * 三态判定在 [LinkVersionGate.needsUpdate]：true = 落后（亮横幅）；false = 一致或反超；
     * null = 任一側版本缺失（眼镜离线未握手 / 内置 APK 读不到）⇒ **不打扰**（宁漏勿扰）。
     *
     * 调用时机：onCreate 一轮（握手可能还没到）、每次 HELLO 握手刷新（onGlassesHello，
     *  binder 线程）、安装成功后（markRokidLinkInstalled）。内部切 IO：首次探测要解
     *  APK 读 versionName（assets 拷贝 + getPackageArchiveInfo，此后每进程 memoize）。
     */
    internal fun refreshLinkUpdateState() {
        lifecycleScope.launch {
            val available = withContext(Dispatchers.IO) {
                LinkVersionGate.needsUpdate(
                    LinkVersionGate.bundledVersion(this@MainActivity),
                    GlassesHandshake.linkVersion,
                ) == true
            }
            linkUpdateAvailable = available
        }
    }

    /**
     * 眼镜 WiFi 配置成功：记录 SSID（供设置页卡展示「已连接到 XXX」）。
     *
     * 2026-10-24 redesign：WiFi 从启动引导步退役为按需入口，这里只做事实记录，
     * **不再放行任何引导步**（也不再有"跳过 WiFi"这种语义）。
     */
    internal fun markGlassesWifiConfigured(ssid: String) {
        val trimmed = ssid.trim()
        glassesWifiSsid = trimmed.takeIf { it.isNotEmpty() }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(PREF_WIFI_CONFIGURED_SSID, glassesWifiSsid)
            .apply()
    }

    /**
     * 应用一份眼镜 WiFi 实时状态到设置卡（2026-11-17）。
     *
     * 两条来源汇到这里：
     *  - MARKER_GLASSES_WIFI 推送（眼镜端 GlassesWifiReporter，需推送长连接在线）；
     *  - ADB 拉取眼镜端 glasses_wifi.json 状态文件（推送断开时的兜底，见
     *    [com.rokidlab.phone.feature] onQueryGlassesWifi）。
     * parsed=null（解析失败）不更新，保留既有状态。
     */
    internal fun applyGlassesWifiLive(parsed: GlassesWifiLive?) {
        if (parsed == null) return
        runOnUiThread { glassesWifiLive = parsed }
        // 修复2（2026-11-27 需求）：使用中眼镜连上 WiFi 时，若推送通道还挂在蓝牙 RFCOMM 上
        // 则踢断重连自动切 WiFi（防抖/护栏在 AsrBridgeCoordinator.onGlassesWifiLive 内）。
        runCatching { cxrL.asrBridge.onGlassesWifiLive(parsed.connected) }
    }

    // ════════════════════════════════════════════════════════════════
    // Phase 5 · L5 feature 控制器（RokidLink 生命周期 → feature/RokidLinkController）
    // 门面签名不变，调用点零改动
    // ════════════════════════════════════════════════════════════════
    internal val rokidLinkController by lazy { com.rokidlab.phone.feature.RokidLinkController(this) }

    private fun checkRokidLinkInstallation() = rokidLinkController.checkRokidLinkInstallation()
    private fun testAdbOnFreshLaunch() = rokidLinkController.testAdbOnFreshLaunch()
    private fun installRokidLinkToGlasses(onResult: ((Boolean) -> Unit)? = null) =
        rokidLinkController.installRokidLinkToGlasses(onResult)
    internal fun installRokidLinkForGuide(onResult: (Boolean) -> Unit) =
        rokidLinkController.installRokidLinkForGuide(onResult)
    internal fun openRokidLinkOnGlasses() = rokidLinkController.openRokidLinkOnGlasses()
    internal fun stopRokidLinkOnGlasses() = rokidLinkController.stopRokidLinkOnGlasses()
    internal fun reinstallRokidLinkOnGlasses(onDone: ((Boolean) -> Unit)? = null) =
        rokidLinkController.reinstallRokidLinkOnGlasses(onDone)
    internal fun autoStartRokidLink() = rokidLinkController.autoStartRokidLink()
    private fun ensureRokidLinkRunning() = rokidLinkController.ensureRokidLinkRunning()
    private fun stopRokidLinkNow() = rokidLinkController.stopRokidLinkNow()

    internal fun log(message: String) {
        android.util.Log.d("RokidLab", message)
        LogCollector.i("RokidLab", message)
        runOnUiThread {
            logMessages.add(message)
            if (logMessages.size > 100) logMessages.removeFirst()
        }
    }




    /** 打开错误日志导出对话框 */
    internal fun showExportLogDialog() {
        runOnUiThread {
            errorLogContent = LogCollector.getErrorLogText()
            errorLogSaved = false
            showErrorLogDialog = true
        }
    }

    /** 切换后台保活开关：开启启动前台保活服务（通知栏常驻），关闭停止 */
    internal fun toggleKeepAlive() {
        val app = application as LabApplication
        app.setKeepAliveEnabled(!app.keepAliveEnabled)
        val msg = if (app.keepAliveEnabled) getString(R.string.keep_alive_on) else getString(R.string.keep_alive_off)
        log("${getString(R.string.keep_alive_enabled)}: $msg")
    }

    /** 保存错误日志到文件并分享 */
    internal fun saveErrorLog() {
        runCatching {
            val intent = LogCollector.createShareIntent(this@MainActivity, errorsOnly = true)
            if (intent != null) {
                startActivity(Intent.createChooser(intent, getString(R.string.save_log)))
                errorLogSaved = true
                Toast.makeText(this@MainActivity, getString(R.string.save_log_done), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, getString(R.string.save_log_failed), Toast.LENGTH_SHORT).show()
            }
        }.onFailure {
            Toast.makeText(this@MainActivity, getString(R.string.save_log_failed), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 导出兼容性诊断报告并分享。
     *
     * 与「导出日志」的区别：日志回答「刚才发生了什么」，诊断报告回答「这台机器是什么配置、
     * 走到了哪一档」。投屏黑屏 / 手柄无响应这类问题，后者才是定位所需的输入，
     * 也是把「用户说不行」变成可复现线索的最短路径。
     */
    internal fun exportCompatDiagnostics() {
        runCatching {
            val report = com.rokidlab.phone.util.RomFingerprint.compatReport(this@MainActivity)
            val intent = LogCollector.createTextShareIntent(this@MainActivity, "RokidLab_Compat", report)
            if (intent != null) {
                startActivity(Intent.createChooser(intent, getString(R.string.export_compat_diag)))
                Toast.makeText(this@MainActivity, getString(R.string.save_compat_done), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, getString(R.string.save_compat_failed), Toast.LENGTH_SHORT).show()
            }
        }.onFailure {
            LogCollector.e("RokidLab", "exportCompatDiagnostics failed", it)
            Toast.makeText(this@MainActivity, getString(R.string.save_compat_failed), Toast.LENGTH_SHORT).show()
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  运行前置条件（权限 / 蓝牙 / 待执行操作）
    // ════════════════════════════════════════════════════════════════
    internal fun runWithPrerequisites(action: () -> Unit) {
        if (pendingAction != null) return  // 已有待执行操作，避免竞态覆盖
        pendingAction = action
        proceedIfPrerequisitesReady()
    }

    /**
     * 在权限/蓝牙任一就绪后重新评估前置条件：
     * - 仍缺权限 -> 重新拉起权限请求
     * - 仍缺蓝牙 -> 重新拉起蓝牙开启
     * - 都就绪   -> 执行挂起动作
     * 任一前置被用户拒绝都会清空 pendingAction，避免永久死锁(A1)。
     */
    private fun proceedIfPrerequisitesReady() {
        when {
            !permissions.all(::hasPermission) -> permissionLauncher.launch(permissions)
            !isBluetoothEnabled() -> enableBluetoothLauncher.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
            else -> consumePendingAction()
        }
    }

    private fun consumePendingAction() {
        val action = pendingAction ?: return
        pendingAction = null
        action()
        // 蓝牙权限就绪后重试 HID 注册
        try {
            (application as LabApplication).hidManager.retryRegisterApp()
        } catch (_: Exception) { }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun isBluetoothEnabled(): Boolean {
        val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        return manager.adapter?.isEnabled == true
    }

    // ════════════════════════════════════════════════════════════════
    //  屏幕镜像 / 手机投屏
    // ════════════════════════════════════════════════════════════════
    internal fun startScreenMirror() {
        // 先通过 CXR-L 启动眼镜端的 ScreenMirrorIntentActivity（触发 MediaProjection 权限）
        log(getString(R.string.log_starting_glasses_mirror))
        screenMirrorState = screenMirrorState.copy(connectionStatus = this@MainActivity.getString(R.string.starting_glasses))
        cxrL.launchApp("com.rokidlab.rokidlink", activityClass = ".ScreenMirrorIntentActivity") { launched ->
            if (launched) {
                log(getString(R.string.log_glasses_mirror_started))
                // 立刻进入镜像页：原先这里 `postDelayed(..., 2000)` 写死等 2 秒
                // 「等 CXR-L 蓝牙通信完成」，但此期间本页没有任何反馈，看起来像卡死。
                // 现把「等眼镜端接收页拉起」的宽限挪进 ScreenMirrorActivity ——
                // 那边已打开、界面会显示「正在启动眼镜端...」，并且能与路由解析并行。
                startActivity(ScreenMirrorActivity.createIntent(this@MainActivity))
            } else {
                log(getString(R.string.log_glasses_start_failed))
                screenMirrorState = screenMirrorState.copy(connectionStatus = this@MainActivity.getString(R.string.starting_glasses_failed))
            }
        }
    }

    internal fun startPhoneMirror() {
        if (isStartingPhoneMirror) return
        isStartingPhoneMirror = true
        log(getString(R.string.log_starting_phone_mirror))
        phoneMirrorState = phoneMirrorState.copy(connectionStatus = this@MainActivity.getString(R.string.starting_glasses))
        // 先提示用户权限用途
        Toast.makeText(this@MainActivity, this@MainActivity.getString(R.string.screen_record_permission), Toast.LENGTH_LONG).show()
        
        // 权限不再在这里单开一套弹窗 —— 通知/悬浮窗都已收进引导流程「开启全部权限」步。
        // 这里只做一次只读检查：缺悬浮窗（后台拉起界面的豁免）就直接拦下并说明去哪开，
        // 缺通知只记日志（Android 13+ 前台服务通知没授予也能照常投屏，只是状态栏不显示卡片）。
        val missingMirrorPerms = AppPermission.missing(this, listOf(AppPermission.OVERLAY))
        if (missingMirrorPerms.isNotEmpty()) {
            val labels = AppPermission.labels(this, missingMirrorPerms)
            log(getString(R.string.log_mirror_permission_missing, labels))
            Toast.makeText(this, getString(R.string.permission_need_manual_open, labels), Toast.LENGTH_LONG).show()
            isStartingPhoneMirror = false
            return
        }
        if (!AppPermission.isGranted(this, AppPermission.NOTIFICATION)) {
            log(getString(R.string.log_mirror_notification_missing))
        }

        // 通过 CXR-L 启动眼镜端投屏接收页
        cxrL.launchApp("com.rokidlab.rokidlink", activityClass = ".PhoneMirrorActivity") { launched ->
            if (launched) {
                log(getString(R.string.log_glasses_started_request_permission))
                phoneMirrorState = phoneMirrorState.copy(rokidLinkRunning = true)
                // 请求 MediaProjection 权限，授权后 PhoneMirrorService 直接 Socket 连接
                val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                phoneMirrorProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
            } else {
                isStartingPhoneMirror = false
                log(getString(R.string.log_glasses_start_failed))
                phoneMirrorState = phoneMirrorState.copy(connectionStatus = this@MainActivity.getString(R.string.starting_glasses_failed))
            }
        }
    }

    internal fun stopPhoneMirror() {
        isStartingPhoneMirror = false
        log(getString(R.string.log_stopping_phone_mirror))
        // 停止手机端投屏服务（断 Socket 连接）
        stopService(Intent(this, PhoneMirrorService::class.java))
        phoneMirrorState = phoneMirrorState.copy(
            isMirroring = false,
            connectionStatus = ""
        )
        // 下发 stop_phone_mirror 让眼镜端关闭 PhoneMirrorActivity：
        //   该页设计为 socket 断开后保持前台等重连，不主动关闭则最后一帧画面会残留在眼镜上。
        //   不用 stopApp 整包杀 RokidLink：会被前台自动保活（ensureRokidLinkRunning）立刻重新拉起，
        //   体感就是"按了一次 Stop 却又要按第二次"。
        cxrL.stopPhoneMirrorOnGlasses()
    }

    // ════════════════════════════════════════════════════════════════
    //  本地 APK 安装（FileManager 入口）
    // ════════════════════════════════════════════════════════════════
    // 处理从FileManagerActivity传来的APK安装请求
    private fun handleIncomingApkInstall(intent: Intent?) {
        if (intent?.action == "com.rokidlab.phone.ACTION_INSTALL_APK") {
            val apkFilePath = intent.getStringExtra("apk_file_path")
            if (apkFilePath != null) {
                val apkFile = File(apkFilePath)
                if (apkFile.exists()) {
                    installApkFromFileManager(apkFile)
                }
            }
        }
    }
    
    // 从文件管理器安装APK
    private fun installApkFromFileManager(apkFile: File) {
        lifecycleScope.launch {
            isInstallingLocalApk = true
            localApkInstallProgress = 0
            localApkInstallStatus = getString(R.string.preparing_install)
            updateBusy(true)
            
            runCatching {
                localApkInstallStatus = getString(R.string.installing_apk)
                localApkInstallProgress = 20
                
                cxrL.installApk(apkFile) { installed ->
                    localApkInstallProgress = 90
                    if (installed) {
                        log(getString(R.string.install_completed))
                        localApkInstallStatus = getString(R.string.install_completed)
                        localApkInstallProgress = 100
                        localApkInstallStatus = getString(R.string.apk_install_completed, apkFile.name)
                    } else {
                        log(getString(R.string.install_failed_simple, "Installation failed"))
                        localApkInstallStatus = getString(R.string.install_failed_simple, "Installation failed")
                    }
                    updateBusy(false)
                    
                    scheduleClearLocalApkInstallState()
                }
            }.onFailure { error ->
                log(getString(R.string.apk_install_failed, error.message ?: error.javaClass.simpleName))
                localApkInstallStatus = getString(R.string.apk_install_failed, error.message ?: error.javaClass.simpleName)
                updateBusy(false)
                isInstallingLocalApk = false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingApkInstall(intent)
    }

    internal fun startFileManager() {
        startActivity(FileManagerActivity.createIntent(this, useRealInstall = true))
    }

    // 说明：原先这里有一套「国产手机兼容性设置」启动期引导（电池优化白名单 / 自启动 / vivo 后台限制，
    // 分别在启动后 2s / 5s / 8s 弹 AlertDialog），现已整体移入引导流程「第四步：开启全部权限」——
    // 与权限项同页逐项列出、点哪项拉哪项，不再有多组延迟弹窗。见 GuideScreen.PermissionsStep。
}
