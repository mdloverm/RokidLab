package com.rokidlab.phone.store

import com.rokidlab.phone.R
import com.rokidlab.phone.adb.*
import com.rokidlab.phone.app.*
import com.rokidlab.phone.design.*
import com.rokidlab.phone.glasses.*
import com.rokidlab.phone.guide.FeatureTourBubble
import com.rokidlab.phone.guide.FeatureTourDriver
import com.rokidlab.phone.guide.TourIntroOverlay
import com.rokidlab.phone.guide.TourKey
import com.rokidlab.phone.guide.TourPrefs
import com.rokidlab.phone.guide.rememberFeatureTourState
import com.rokidlab.phone.model.*
import com.rokidlab.phone.network.*
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.svenjacobs.reveal.Reveal
import com.svenjacobs.reveal.RevealCanvas
import com.svenjacobs.reveal.RevealShape
import com.svenjacobs.reveal.RevealState
import com.svenjacobs.reveal.rememberRevealCanvasState
import com.svenjacobs.reveal.rememberRevealState
import com.svenjacobs.reveal.revealable
import java.util.Locale

// ===== UI 状态 =====
/**
 * 眼镜端 WiFi **真实**连接状态（2026-11-17 修「设置卡 WiFi 状态不真实」）。
 * 来自眼镜端 GlassesWifiReporter 的主动上报（MARKER_GLASSES_WIFI 载荷），
 * 与「配过一次」的本地记录（[StoreUiState.glassesWifiSsid]）语义不同。
 */
internal data class GlassesWifiLive(
    val connected: Boolean,
    /** 眼镜当前连的 SSID；无定位权限/未连接时为 null */
    val ssid: String?,
    /** false = 眼镜端拿不到 SSID（定位权限缺失），connected 仍可信 */
    val ssidKnown: Boolean,
) {
    companion object {
        /**
         * 解析眼镜端 GlassesWifiReporter 的载荷（MARKER_GLASSES_WIFI 推送 与
         * glasses_wifi.json 状态文件共用同一 JSON 结构；文件多一个 ts 字段，此处忽略）。
         * 解析失败返回 null（脏数据不更新状态）。
         */
        fun fromJson(json: String): GlassesWifiLive? = runCatching {
            val o = org.json.JSONObject(json)
            GlassesWifiLive(
                connected = o.optBoolean("connected", false),
                ssid = o.optString("ssid").takeIf { it.isNotBlank() && it != "null" },
                ssidKnown = o.optBoolean("ssidKnown", false),
            )
        }.getOrNull()
    }
}

internal data class StoreUiState(
    val apps: List<BrewApp>,
    val busy: Boolean,
    val refreshing: Boolean,
    val selectedHostApp: RokidHostApp,
    val hostAppInstalled: Boolean,
    val cxrConnection: CxrConnectionState,
    val downloadProgress: Map<String, Int>,
    val phoneInstallStates: Map<String, MainActivity.InstallState>,
    val glassesInstallStates: Map<String, MainActivity.InstallState>,
    val selfUpdateState: BrewSelfUpdateState,
    val prerequisites: PrerequisitesState = PrerequisitesState(),
    val screenMirrorState: ScreenMirrorState = ScreenMirrorState(),
    val phoneMirrorState: PhoneMirrorState = PhoneMirrorState(),
    val fileManagerState: FileManagerState = FileManagerState(),
    val showMirrorDialog: Boolean = false,
    val currentMirrorIndex: Int = 0,
    val currentLocale: String = "en",
    // 本地APK安装状态
    val isInstallingLocalApk: Boolean = false,
    val localApkInstallProgress: Int = 0,
    val localApkInstallStatus: String = "",
    // 眼镜端 RokidLink 版本落后于内置版本（2026-10-24 redesign）→ 主页横幅 + 设置页警示态
    val linkUpdateAvailable: Boolean = false,
    // 「眼镜 WiFi 配置」浮层可见性（设置页卡 / 乐奇工具页按需入口共用）
    val showGlassesWifiConfig: Boolean = false,
    // 眼镜端 WiFi 已配置到的 SSID（null = 未配过；仅设置页卡展示）
    val glassesWifiSsid: String? = null,
    // 眼镜端 WiFi 真实连接状态（眼镜端主动上报；null = 尚未收到上报，回落显示配置记录）
    val glassesWifiLive: GlassesWifiLive? = null,
)

// ===== UI 操作回调 =====
internal data class StoreActions(
    val onRefresh: () -> Unit,
    val onHostAppSelected: (RokidHostApp) -> Unit,
    val onGoToGuideStep1: () -> Unit,
    val onAuthorize: () -> Unit,
    val onInstall: (BrewApp, String) -> Unit,
    val onCheckGlassesInstall: (BrewApp) -> Unit,
    val onUninstall: (BrewApp, String) -> Unit,
    val onSelfUpdate: () -> Unit,
    val onSwitchMirror: () -> Unit,
    val onInstallApk: () -> Unit,
    val onLaunch: (BrewApp, String) -> Unit,
    // 前置条件
    val onSelectMirrorSource: () -> Unit,
    val onMirrorSelected: (Int) -> Unit,
    val onDismissMirrorDialog: () -> Unit,
    // 屏幕镜像
    val onScreenMirrorIpChange: (String) -> Unit,
    val onScreenMirrorConnect: () -> Unit,
    val onScreenMirrorStart: () -> Unit,
    val onScreenMirrorStop: () -> Unit,
    val onScreenMirrorInstallRokidLink: () -> Unit,
    val onScreenMirrorOpenRokidLink: () -> Unit,
    val onScreenMirrorRetry: () -> Unit,
    val onScreenMirrorBack: () -> Unit,
    // 手机投屏
    val onPhoneMirrorIpChange: (String) -> Unit,
    val onPhoneMirrorPortChange: (String) -> Unit,
    val onPhoneMirrorConnect: () -> Unit,
    val onPhoneMirrorStart: () -> Unit,
    val onPhoneMirrorStop: () -> Unit,
    val onPhoneMirrorInstallRokidLink: () -> Unit,
    val onPhoneMirrorOpenRokidLink: () -> Unit,
    val onPhoneMirrorRetry: () -> Unit,
    val onPhoneMirrorBack: () -> Unit,
    // 文件管理
    val onFileManagerIpChange: (String) -> Unit,
    val onFileManagerConnect: () -> Unit,
    val onFileManagerDisconnect: () -> Unit,
    val onFileManagerStop: () -> Unit,
    val onFileManagerInstallRokidLink: () -> Unit,
    val onFileManagerOpenRokidLink: () -> Unit,
    val onFileManagerRetry: () -> Unit,
    val onFileManagerBack: () -> Unit,
    val onFileManagerNavigateTo: (String) -> Unit,
    val onFileManagerRefresh: () -> Unit,
    val onFileManagerUploadFile: () -> Unit,
    val onFileManagerDownloadFile: (FileItem) -> Unit,
    val onFileManagerDeleteFile: (FileItem) -> Unit,
    val onFileManagerCreateFolder: (String) -> Unit,
    val onFileManagerRenameFile: (String, String) -> Unit,
    val onExitApp: () -> Unit,
    val onCancelDownload: (String) -> Unit,
    // 设置页 — 眼镜端服务
    val onSettingsReinstallRokidLink: () -> Unit,
    // 设置页 — 打开眼镜端状态页（WiFi IP / ADB 状态），仅排障用；
    // 常规流程不再主动弹出（IP 已由 RokidLink 自动上报到手机端）。
    val onSettingsOpenGlassesStatus: () -> Unit = {},
    // 设置页 — 语言切换
    val onSwitchLanguage: (String) -> Unit,
    // 设置页 — 后台保活开关
    val onToggleKeepAlive: () -> Unit = {},
    // ADB 工具 — 通过 SDK 启动眼镜端应用（替代 ADB shell）
    val onLaunchGlassAppViaSdk: (String, String) -> Unit = { _, _ -> },
    // ADB 工具 — 通过 SDK 自定义指令发送按键配置到眼镜端
    val onSendKeyButtonConfig: (String, String, String, String, (Boolean) -> Unit) -> Unit = { _, _, _, _, _ -> },
    // 引导 — 发送 WiFi 配置到眼镜
    val onSendWifiConfig: ((String, String, (Boolean, String?) -> Unit) -> Unit)? = null,
    // 眼镜端 RokidLink 更新（redesign 2026-10-24）——主页横幅「立即更新」/ 设置页重装共用
    val onUpdateRokidLink: (() -> Unit)? = null,
    /** 设置页强制重查眼镜端 RokidLink 安装态（SDK 查询绕过运行时缓存；2026-11-17 修「已装却显示未安装」） */
    val onCheckRokidLinkInstall: (() -> Unit)? = null,
    // 「眼镜 WiFi 配置」浮层开/关（设置页卡 + 乐奇工具页按需入口共用）
    val onOpenGlassesWifiConfig: (() -> Unit)? = null,
    val onCloseGlassesWifiConfig: (() -> Unit)? = null,
    /** 查询眼镜端当前 WiFi 真实状态（设置卡出现时触发；眼镜端回 MARKER_GLASSES_WIFI 上报） */
    val onQueryGlassesWifi: (() -> Unit)? = null,
    // 引导 — 安装 RokidLink 到眼镜
    val onInstallLink: ((onComplete: (Boolean) -> Unit) -> Unit)? = null,
    // 引导 — 跳过当前步骤
    val onSkipGuideStep: (() -> Unit)? = null,
)

// ===== 应用入口 =====
@Composable
internal fun BrewPhoneApp(
    state: StoreUiState,
    actions: StoreActions,
    iconLoader: IconLoader,
    mediaLoader: MediaLoader,
    app: LabApplication,
) {
    // 2026-10-27：冷启动默认落在「乐奇聊天」页（用户要求：进 App 即聊天）；
    // rememberSaveable 只影响进程内重建恢复，冷启动无 Bundle 时用此初始值
    var currentPage by rememberSaveable { mutableStateOf(NavPage.CHAT) }
    var selectedApp by remember { mutableStateOf<BrewApp?>(null) }
    var query by remember { mutableStateOf("") }
    var categoryFilter by remember { mutableStateOf<String?>(null) }
    var showingFeaturedList by remember { mutableStateOf(false) }
    var appListExpanded by remember { mutableStateOf(false) }
    var updateSheetVisible by remember { mutableStateOf(false) }
    // 版本更新横幅：会话内可关（下次启动重新出现 —— 温和提醒，不落"已读"）
    var linkBannerDismissed by rememberSaveable { mutableStateOf(false) }
    val ctx = LocalContext.current
    
    val showGuide = !state.prerequisites.canInstallApps

    // 使用教学：首次进入主界面自动播放一次聚光灯引导（设置页可随时重播）
    val tourState = rememberFeatureTourState()
    // 首次进入主界面（引导页完成后）自动播放一次功能介绍；已看过则只保留「设置 → 功能介绍」入口
    LaunchedEffect(showGuide) {
        if (!showGuide && !TourPrefs.seen(ctx)) tourState.start()
    }
    val revealCanvasState = rememberRevealCanvasState()

    // 当前教学步骤：设置页据此把「赞助支持」卡滚动到位
    val tourKey = tourState.current?.key

    // 进入主界面（非引导）时自动刷新商店列表
    val enteredMain = remember { mutableStateOf(false) }
    LaunchedEffect(showGuide) {
        if (!showGuide && !enteredMain.value) {
            enteredMain.value = true
            actions.onRefresh()
        }
    }

    // RevealCanvas 必须是本窗口内最顶层：遮罩绘制在全部内容之上（Dialog 独立窗口除外）
    RevealCanvas(
        revealCanvasState = revealCanvasState,
        modifier = Modifier.fillMaxSize().background(BrewBg),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
        if (showGuide) {
            GuideScreen(
                currentStep = state.prerequisites.currentGuideStep,
                selectedHostApp = state.selectedHostApp,
                authorized = state.prerequisites.authorized,
                hostAppInstalled = state.hostAppInstalled,
                rokidLinkInstalled = state.prerequisites.rokidLinkInstalled,
                onSelectHostApp = actions.onHostAppSelected,
                onSelectMirrorSource = actions.onSelectMirrorSource,
                onAuthorize = actions.onAuthorize,
                onInstallLink = actions.onInstallLink,
                // 权限步的「下一步」与「跳过」是同一个动作：离开本步（逐项拉起已在步内自闭环）
                onPermissionsDone = actions.onSkipGuideStep,
                onSkip = actions.onSkipGuideStep,
            )
        } else {
            val revealState = rememberRevealState()
            Reveal(
                revealCanvasState = revealCanvasState,
                revealState = revealState,
                modifier = Modifier.fillMaxSize(),
                onRevealableClick = { tourState.advance() },
                onOverlayClick = { tourState.advance() },
                overlayContent = { key -> FeatureTourBubble(key, tourState) },
            ) {
                MainInterface(
                    state = state,
                    actions = actions,
                    iconLoader = iconLoader,
                    mediaLoader = mediaLoader,
                    currentPage = currentPage,
                    onPageChange = { currentPage = it },
                    selectedApp = selectedApp,
                    onSelectedAppChange = { selectedApp = it },
                    query = query,
                    onQueryChange = { query = it },
                    categoryFilter = categoryFilter,
                    onCategoryFilterChange = { categoryFilter = it },
                    showingFeaturedList = showingFeaturedList,
                    onShowingFeaturedListChange = { showingFeaturedList = it },
                    appListExpanded = appListExpanded,
                    onAppListExpandedChange = { appListExpanded = it },
                    updateSheetVisible = updateSheetVisible,
                    onUpdateSheetVisibleChange = { updateSheetVisible = it },
                    app = app,
                    linkBannerDismissed = linkBannerDismissed,
                    onLinkBannerDismiss = { linkBannerDismissed = true },
                    revealState = revealState,
                    onStartFeatureTour = { tourState.start() },
                    tourKey = tourKey,
                )
            }
            FeatureTourDriver(
                state = tourState,
                revealState = revealState,
                onNavigate = { currentPage = it },
                onFinished = { TourPrefs.markSeen(ctx) },
            )
            // 页面介绍类步骤（noSpotlight）：只弹介绍卡，不圈控件
            TourIntroOverlay(tourState)
        }
        
    // 「眼镜 WiFi 配置」全屏浮层（2026-10-24 redesign 从引导步抽出）：
    // 设置页常驻卡与乐奇工具页（投屏 / 文件管理）按需入口共用；自带 BackHandler，
    // 注册晚于下方导航 BackHandler（LIFO）⇒ 打开时系统返回先关本层，不误触发退出确认。
    if (state.showGlassesWifiConfig) {
        GlassesWifiConfigScreen(
            onSendWifiConfig = actions.onSendWifiConfig,
            onClose = { actions.onCloseGlassesWifiConfig?.invoke() },
        )
    }

    var showExitDialog by remember { mutableStateOf(false) }
    
    // 退出确认对话框
    if (!showGuide && showExitDialog) {
        BrewDialog(
            onDismiss = { showExitDialog = false },
            title = ctx.getString(R.string.exit_app),
            color = BrewRed,
        ) {
            BrewDialogContent {
                Text(
                    text = ctx.getString(R.string.exit_confirm),
                    color = BrewText,
                    fontSize = 14.sp,
                    letterSpacing = 1.sp,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = ctx.getString(R.string.exit_confirm_desc),
                    color = BrewMuted,
                    fontSize = 12.sp,
                )
            }
            BrewDialogActions(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                BrewDialogButton(text = ctx.getString(R.string.cancel), onClick = { showExitDialog = false })
                BrewDialogButton(text = ctx.getString(R.string.exit), onClick = {
                    showExitDialog = false
                    actions.onExitApp()
                }, color = BrewRed)
            }
        }
    }
    
    if (!showGuide) {
        BackHandler(enabled = true) {
            // WiFi 配置浮层打开时，系统返回先关浮层（与 DetailSheet / UpdateSheet 同规：
            // 外层 BackHandler 显式枚举所有浮层态，不依赖注册顺序）
            if (state.showGlassesWifiConfig) {
                actions.onCloseGlassesWifiConfig?.invoke()
            } else if (currentPage != NavPage.STORE || selectedApp != null || showingFeaturedList || updateSheetVisible) {
                currentPage = NavPage.STORE
                selectedApp = null
                showingFeaturedList = false
                updateSheetVisible = false
            } else {
                showExitDialog = true
            }
        }
    }
    
    if (state.showMirrorDialog) {
            MirrorSourceDialog(
                currentIndex = state.currentMirrorIndex,
                onSelect = actions.onMirrorSelected,
                onDismiss = actions.onDismissMirrorDialog,
            )
        }

        }
    }
}

// ===== 主界面（含底部导航） =====
@Composable
private fun MainInterface(
    state: StoreUiState,
    actions: StoreActions,
    iconLoader: IconLoader,
    mediaLoader: MediaLoader,
    currentPage: NavPage,
    onPageChange: (NavPage) -> Unit,
    selectedApp: BrewApp?,
    onSelectedAppChange: (BrewApp?) -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    categoryFilter: String?,
    onCategoryFilterChange: (String?) -> Unit,
    showingFeaturedList: Boolean,
    onShowingFeaturedListChange: (Boolean) -> Unit,
    appListExpanded: Boolean,
    onAppListExpandedChange: (Boolean) -> Unit,
    updateSheetVisible: Boolean,
    onUpdateSheetVisibleChange: (Boolean) -> Unit,
    app: LabApplication,
    linkBannerDismissed: Boolean = false,
    onLinkBannerDismiss: () -> Unit = {},
    revealState: RevealState,
    onStartFeatureTour: () -> Unit,
    tourKey: TourKey? = null,
) {
    val ctx = LocalContext.current
    val lists = remember(state.apps, query, categoryFilter) {
        val visibleApps = state.apps.filter { a ->
            val matchesQuery = query.isBlank() ||
                a.name.lowercase(Locale.getDefault()).contains(query.lowercase(Locale.getDefault())) ||
                a.description.lowercase(Locale.getDefault()).contains(query.lowercase(Locale.getDefault()))
            val matchesCategory = categoryFilter.isNullOrBlank() ||
                a.category.equals(categoryFilter, ignoreCase = true)
            matchesQuery && matchesCategory
        }
        val categories = state.apps.map { it.category }.distinct().sorted()
        StoreHomeLists(
            featuredApps = state.apps.filter { it.featured }.sortedByDescending { it.featuredRank ?: 0 },
            visibleApps = visibleApps,
            categories = categories,
        )
    }
    
    val listState = rememberLazyListState()
    
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 64.dp),
        ) {
            AnimatedContent(
                targetState = currentPage,
                transitionSpec = {
                    (fadeIn(animationSpec = tween(200)) + slideInHorizontally(animationSpec = tween(200)) { it / 4 }) togetherWith
                    (fadeOut(animationSpec = tween(200)) + slideOutHorizontally(animationSpec = tween(200)) { -it / 4 })
                },
                label = "page-transition",
            ) { page ->
                when (page) {
                    NavPage.STORE -> StoreModule(
                    listState = listState,
                    state = state,
                    actions = actions,
                    query = query,
                    categoryFilter = categoryFilter,
                    showingFeaturedList = showingFeaturedList,
                    appListExpanded = appListExpanded,
                    lists = lists,
                    iconLoader = iconLoader,
                    mediaLoader = mediaLoader,
                    onQueryChange = onQueryChange,
                    onCategoryFilter = { onCategoryFilterChange(it); onAppListExpandedChange(false) },
                    onShowFeaturedList = { onShowingFeaturedListChange(true) },
                    onHideFeaturedList = { onShowingFeaturedListChange(false) },
                    onAppListExpandedChange = onAppListExpandedChange,
                    onSelectApp = onSelectedAppChange,
                    onUpdateOpen = { onUpdateSheetVisibleChange(true) },
                    linkUpdateAvailable = state.linkUpdateAvailable && !linkBannerDismissed,
                    onUpdateRokidLink = { actions.onUpdateRokidLink?.invoke() },
                    onDismissLinkUpdate = onLinkBannerDismiss,
                    revealState = revealState,
                )
                    NavPage.CHAT -> ChatModule(app = app, revealState = revealState)
                    NavPage.LEQI_TOOLS -> LeqiToolsModule(
                        state = state,
                        actions = actions,
                        app = app,
                        revealState = revealState,
                    )
                    NavPage.HID_GAMEPAD -> com.rokidlab.phone.hid.HidGamepadModule(
                        hidManager = (app as com.rokidlab.phone.app.LabApplication).hidManager,
                        revealState = revealState,
                    )
                    NavPage.SETTINGS -> SettingsModule(
                        state = state,
                        actions = actions,
                        onStartTour = onStartFeatureTour,
                        revealState = revealState,
                        tourKey = tourKey,
                    )
                    }
            }
        }
        
        BottomNavigationBar(
            currentPage = currentPage,
            onNavigate = onPageChange,
            revealState = revealState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        
        AnimatedVisibility(
            visible = selectedApp != null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            DetailSheet(
                app = selectedApp,
                busy = state.busy,
                progress = state.downloadProgress,
                iconLoader = iconLoader,
                mediaLoader = mediaLoader,
                phoneInstallStates = state.phoneInstallStates,
                glassesInstallStates = state.glassesInstallStates,
                onDismiss = { onSelectedAppChange(null) },
                onInstall = actions.onInstall,
                onUninstall = actions.onUninstall,
                onLaunch = actions.onLaunch,
            )
        }
        
        AnimatedVisibility(
            visible = updateSheetVisible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            UpdateSheet(
                state = state.selfUpdateState,
                onDismiss = { onUpdateSheetVisibleChange(false) },
                onUpdate = actions.onSelfUpdate,
                onCancelDownload = { actions.onCancelDownload("brew-self-update") },
            )
        }
    }
}

// ===== 底部导航栏 =====
@Composable
private fun BottomNavigationBar(
    currentPage: NavPage,
    onNavigate: (NavPage) -> Unit,
    revealState: RevealState,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel)
            .border(width = 1.dp, color = BrewBorder, shape = RoundedCornerShape(12.dp)),
    ) {
        val scrollState = rememberScrollState()
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .horizontalScroll(scrollState),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val navItems = listOf(
                NavPage.STORE to stringResource(R.string.nav_store),
                NavPage.CHAT to stringResource(R.string.nav_chat),
                NavPage.LEQI_TOOLS to stringResource(R.string.nav_leqi_tools),
                NavPage.HID_GAMEPAD to stringResource(R.string.nav_hid_gamepad),
                NavPage.SETTINGS to stringResource(R.string.nav_settings),
            )

            navItems.forEach { (page, label) ->
                val isSelected = currentPage == page
                val color = when (page) {
                    NavPage.STORE -> BrewCoral
                    NavPage.CHAT -> BrewChat
                    NavPage.LEQI_TOOLS -> BrewTeal
                    NavPage.HID_GAMEPAD -> BrewPink
                    NavPage.SETTINGS -> BrewMagenta
                }
                
                val tourKey = when (page) {
                    NavPage.CHAT -> TourKey.NAV_CHAT
                    NavPage.STORE -> TourKey.NAV_STORE
                    NavPage.LEQI_TOOLS -> TourKey.NAV_TOOLS
                    NavPage.HID_GAMEPAD -> TourKey.NAV_GAMEPAD
                    NavPage.SETTINGS -> TourKey.NAV_SETTINGS
                    else -> null
                }
                Box(
                    modifier = Modifier
                        .width(80.dp)
                        .height(64.dp)
                        .background(if (isSelected) color else BrewPanel)
                        .then(
                            if (tourKey != null) {
                                Modifier.revealable(
                                    key = tourKey,
                                    state = revealState,
                                    shape = RevealShape.RoundRect(0.dp),
                                    padding = PaddingValues(2.dp),
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clickable { onNavigate(page) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (isSelected) {
                            if (color == BrewAmber) BrewBg else BrewTextBright
                        } else BrewMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                    )
                }
            }
        }
    }
}
