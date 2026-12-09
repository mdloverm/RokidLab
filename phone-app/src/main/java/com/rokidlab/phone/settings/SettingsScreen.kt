package com.rokidlab.phone.settings

import com.rokidlab.phone.R
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.*
import com.rokidlab.phone.design.theme.BrewTheme
import com.rokidlab.phone.design.theme.BrewThemeManager
import com.rokidlab.phone.guide.TourKey
import com.rokidlab.phone.store.*
import com.svenjacobs.reveal.RevealShape
import com.svenjacobs.reveal.RevealState
import com.svenjacobs.reveal.revealable
import com.rokidlab.phone.util.LocalizationManager
import com.rokidlab.phone.util.decodeSampledBitmap
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

@Composable
internal fun SettingsScreen(
    state: StoreUiState,
    actions: StoreActions,
    onStartTour: () -> Unit = {},
    revealState: RevealState,
    tourKey: TourKey? = null,
) {
    val ctx = LocalContext.current
    var showLangDialog by remember { mutableStateOf(false) }
    var showThemeDialog by remember { mutableStateOf(false) }
    var showSponsorDialog by remember { mutableStateOf(false) }
    var showContributorsDialog by remember { mutableStateOf(false) }
    val currentTheme = BrewThemeManager.currentTheme

    // 教学「赞助支持」步：设置页较长，先把卡片滚到可见再定位高亮
    val sponsorRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(tourKey) {
        if (tourKey == TourKey.SETTINGS_SPONSOR) {
            kotlinx.coroutines.delay(250)
            sponsorRequester.bringIntoView()
        }
    }

    // ── 二级页入口 ──
    var showDeveloperMode by remember { mutableStateOf(false) }
    var showLocalExec by remember { mutableStateOf(false) }
    var showHeadUp by remember { mutableStateOf(false) }

    when {
        showHeadUp -> HeadUpScreen(onBack = { showHeadUp = false })
        showLocalExec -> LocalExecScreen(onBack = { showLocalExec = false })
        showDeveloperMode -> DeveloperModeScreen(onBack = { showDeveloperMode = false }, actions = actions)
        else -> Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        ModuleHeader(title = ctx.getString(R.string.nav_settings), subtitle = ctx.getString(R.string.settings_subtitle), color = BrewMagenta)
        Spacer(modifier = Modifier.height(24.dp))

        // ── 基本信息 ──
        SettingsCard(title = ctx.getString(R.string.app_version), content = state.selfUpdateState.currentVersion, color = BrewCoral)
        Spacer(modifier = Modifier.height(12.dp))

        SettingsCard(
            title = ctx.getString(R.string.host_app),
            content = ctx.getString(state.selectedHostApp.displayNameRes),
            color = BrewCyan,
            onClick = { actions.onGoToGuideStep1() },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // Language
        val currentLangName = LocalizationManager.AppLocale.entries
            .find { it.code == state.currentLocale }
            ?.let { "${it.displayName}" } ?: ctx.getString(R.string.language_simple_chinese)
        Box(
            Modifier.fillMaxWidth().revealable(
                TourKey.SETTINGS_LANG, revealState,
                RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
            ),
        ) {
            SettingsCard(
                title = ctx.getString(R.string.language),
                content = currentLangName,
                color = BrewPurple,
                onClick = { showLangDialog = true },
            )
        }
        Spacer(modifier = Modifier.height(12.dp))

        // Theme
        Box(
            Modifier.fillMaxWidth().revealable(
                TourKey.SETTINGS_THEME, revealState,
                RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
            ),
        ) {
            SettingsCard(
                title = ctx.getString(R.string.theme),
                content = ctx.getString(currentTheme.displayNameResId),
                color = BrewAmber,
                onClick = { showThemeDialog = true },
            )
        }
        Spacer(modifier = Modifier.height(12.dp))

        // 使用教学（真实界面聚光灯引导，可重播）
        SettingsCard(
            title = ctx.getString(R.string.tutorial_settings_entry),
            content = ctx.getString(R.string.tutorial_settings_desc),
            color = BrewTeal,
            onClick = onStartTour,
        )
        Spacer(modifier = Modifier.height(12.dp))

        // Update status
        if (state.selfUpdateState.available) {
            SettingsCard(
                title = ctx.getString(R.string.update_status),
                content = ctx.getString(R.string.update_available),
                color = BrewCoral,
                onClick = actions.onSelfUpdate,
            )
        } else {
            SettingsCard(
                title = ctx.getString(R.string.update_status),
                content = ctx.getString(R.string.no_update),
                color = BrewMuted,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))

        // Switch source
        SettingsCard(
            title = ctx.getString(R.string.switch_source),
            content = ctx.getString(R.string.switch_source_desc),
            color = BrewCyan,
            onClick = actions.onSwitchMirror,
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 后台保活开关
        val labApp = ctx.applicationContext as LabApplication
        var keepAliveEnabled by remember { mutableStateOf(labApp.keepAliveEnabled) }
        SettingsCard(
            title = ctx.getString(R.string.keep_alive_enabled),
            content = if (keepAliveEnabled) ctx.getString(R.string.keep_alive_on) else ctx.getString(R.string.keep_alive_off),
            color = if (keepAliveEnabled) BrewSuccess else BrewMuted,
            onClick = {
                actions.onToggleKeepAlive()
                keepAliveEnabled = labApp.keepAliveEnabled
            },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 主动式功能开关已收编进聊天输入栏「主动性」下弹面板（档位 + 功能开关唯一入口）；
        // 陪伴默契统计也已挪为该面板副标题（2026-09-28 用户要求），设置页不再展示。
        Spacer(modifier = Modifier.height(24.dp))

        // ── 眼镜端服务 ──
        SectionTitle(ctx.getString(R.string.glasses_services), BrewMagenta)
        Spacer(modifier = Modifier.height(12.dp))

        // RokidLink 状态卡：版本落后时变警示色（redesign 2026-10-24，此前无版本比对、
        // 只能每次启动都走安装步；现在落后态在这里与主页横幅双入口提醒）
        // 2026-11-17「已装却显示未安装」：SDK 查询自进程启动以来可能因静默早退从未跑过
        // （onCreate 时未授权 → 静默 return，之后再无触发点）⇒ 进入设置页发现未安装态
        // 就强制重查一轮（绕过运行时缓存）；卡片点击也可手动重查。
        LaunchedEffect(Unit) {
            if (state.screenMirrorState.rokidLinkInstalled != true) {
                actions.onCheckRokidLinkInstall?.invoke()
            }
        }
        SettingsCard(
            title = "RokidLink",
            content = when {
                state.screenMirrorState.rokidLinkInstalled != true -> ctx.getString(R.string.not_installed)
                state.linkUpdateAvailable -> ctx.getString(R.string.settings_rokidlink_outdated_hint)
                else -> ctx.getString(R.string.installed)
            },
            color = when {
                state.screenMirrorState.rokidLinkInstalled != true -> BrewWarning
                state.linkUpdateAvailable -> BrewWarning
                else -> BrewCoral
            },
            onClick = when {
                state.linkUpdateAvailable -> ({ actions.onUpdateRokidLink?.invoke() })
                state.screenMirrorState.rokidLinkInstalled != true -> ({ actions.onCheckRokidLinkInstall?.invoke() })
                else -> null
            },
        )
        Spacer(modifier = Modifier.height(12.dp))
        // 眼镜 WiFi 常驻卡（redesign 2026-10-24 从引导步退役迁出）：投屏 / 文件管理 / ADB 都依赖它
        // 2026-11-17 修「状态不真实」：本地只存「配过一次」的 SSID，不代表眼镜当前真实连接
        // ⇒ 优先显示眼镜端 GlassesWifiReporter 主动上报的实时状态；未收到上报（眼镜离线/
        //   旧版眼镜端）才回落到配置记录，并明确标注"状态未知"不冒充实时。卡片出现时发一次
        //   wifi_query 拉最新（眼镜端回 MARKER_GLASSES_WIFI）。
        // 卡片出现即查一次；停留期间每 15s 刷新一轮（拉眼镜端状态文件兜底通道），
        // 保证「当前的 WiFi 状态」是真的当前——断网/重连后卡片跟着变。
        LaunchedEffect(Unit) {
            while (true) {
                actions.onQueryGlassesWifi?.invoke()
                kotlinx.coroutines.delay(15_000)
            }
        }
        val live = state.glassesWifiLive
        val wifiContent = when {
            live != null && live.connected ->
                if (live.ssidKnown && !live.ssid.isNullOrBlank())
                    ctx.getString(R.string.settings_glasses_wifi_live_connected, live.ssid)
                else ctx.getString(R.string.settings_glasses_wifi_live_connected_unknown)
            live != null -> ctx.getString(R.string.settings_glasses_wifi_live_disconnected)
            // 回落：没有任何实时上报，展示"配过一次"的记录并标注未知
            state.glassesWifiSsid != null ->
                ctx.getString(R.string.settings_glasses_wifi_connected, state.glassesWifiSsid)
            else -> ctx.getString(R.string.settings_glasses_wifi_not_configured)
        }
        val wifiColor = when {
            live == null -> BrewCyan // 无实时数据：中性
            live.connected -> BrewSuccess // 真实已连接：绿
            else -> BrewWarning // 真实未连接：警示
        }
        SettingsCard(
            title = ctx.getString(R.string.settings_glasses_wifi_title),
            content = wifiContent,
            color = wifiColor,
            onClick = { actions.onOpenGlassesWifiConfig?.invoke() },
        )
        Spacer(modifier = Modifier.height(12.dp))
        SettingsCard(
            title = ctx.getString(R.string.reinstall_glasses),
            content = if (state.screenMirrorState.isInstallingRokidLink) ctx.getString(R.string.installing_rokid_link) else ctx.getString(R.string.reinstall_glasses_desc),
            color = BrewWarning,
            enabled = !state.screenMirrorState.isInstallingRokidLink,
            onClick = actions.onSettingsReinstallRokidLink,
        )
        Spacer(modifier = Modifier.height(12.dp))

        // ── 更多 ──
        SectionTitle(ctx.getString(R.string.more_section), BrewCoral)
        Spacer(modifier = Modifier.height(12.dp))

        // Developer info
        SettingsCard(
            title = ctx.getString(R.string.developer),
            content = "DLOVER",
            color = BrewCoral,
            onClick = {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://gitee.com/dlover1314/RokidLab"))
                ctx.startActivity(intent)
            },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // Sponsor
        Box(
            Modifier
                .fillMaxWidth()
                .bringIntoViewRequester(sponsorRequester)
                .revealable(
                    TourKey.SETTINGS_SPONSOR, revealState,
                    RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
                ),
        ) {
            SettingsCard(
                title = ctx.getString(R.string.sponsor),
                content = ctx.getString(R.string.sponsor_desc),
                color = BrewAmber,
                onClick = { showSponsorDialog = true },
            )
        }
        Spacer(modifier = Modifier.height(12.dp))

        // Contributors
        SettingsCard(
            title = ctx.getString(R.string.contributors),
            content = ctx.getString(R.string.contributors_desc),
            color = BrewSuccess,
            onClick = { showContributorsDialog = true },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 抬头唤醒（抬头显）：息屏低头态检测 → 亮屏 / 开 AI 助手 / 开指定应用
        SettingsCard(
            title = ctx.getString(R.string.headup_title),
            content = ctx.getString(R.string.headup_subtitle),
            color = BrewAmber,
            onClick = { showHeadUp = true },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 本机执行环境（自持 proot）：可选能力 —— 不装不影响任何其它功能，装了 AI 才能在手机上跑命令
        SettingsCard(
            title = ctx.getString(R.string.settings_local_exec),
            content = ctx.getString(R.string.settings_local_exec_subtitle),
            color = BrewTeal,
            onClick = { showLocalExec = true },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 开发者模式（开发/排障工具二级页：眼镜状态、线路探测、提交应用、日志/诊断导出）
        SettingsCard(
            title = ctx.getString(R.string.settings_developer_mode),
            content = ctx.getString(R.string.settings_developer_mode_subtitle),
            color = BrewInfo,
            onClick = { showDeveloperMode = true },
        )
        Spacer(modifier = Modifier.height(48.dp))
    }
    }

    // Language selection dialog
    if (showLangDialog) {
        LanguageDialog(
            currentCode = state.currentLocale,
            onSelect = { code ->
                actions.onSwitchLanguage(code)
                showLangDialog = false
            },
            onDismiss = { showLangDialog = false },
        )
    }

    if (showThemeDialog) {
        ThemeDialog(
            currentTheme = currentTheme,
            onSelect = { BrewThemeManager.switchTheme(it) },
            onDismiss = { showThemeDialog = false },
        )
    }

    // Sponsor dialog
    if (showSponsorDialog) {
        SponsorDialog(onDismiss = { showSponsorDialog = false })
    }

    // Contributors dialog
    if (showContributorsDialog) {
        ContributorsDialog(onDismiss = { showContributorsDialog = false })
    }
}

/** 社区贡献者条目：作者名（昵称，不翻译）+ 贡献内容（走多语言） */
private data class Contributor(val name: String, val contribution: String)

@Composable
private fun ContributorsDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val contributors = remember {
        listOf(
            Contributor("ft", ctx.getString(R.string.contributors_ft_desc)),
            Contributor("雨宮月見", ctx.getString(R.string.contributors_yueyue_desc)),
        )
    }

    BrewDialog(
        onDismiss = onDismiss,
        title = ctx.getString(R.string.contributors),
        color = BrewSuccess,
    ) {
        BrewDialogContent {
            contributors.forEach { contributor ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(BrewSuccess.copy(alpha = 0.12f))
                        .border(1.dp, BrewSuccess.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 首字母圆形头像（无网络头像资源时的轻量展示）
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(BrewSuccess),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            contributor.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            contributor.name,
                            color = BrewText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            contributor.contribution,
                            color = BrewMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun SponsorDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var sponsors by remember { mutableStateOf<List<SponsorUser>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    // 打开弹窗时获取赞助数据
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            try {
                sponsors = fetchSponsors()
            } catch (e: Exception) {
                errorMsg = e.message
            }
            loading = false
        }
    }

    BrewDialog(
        onDismiss = onDismiss,
        title = ctx.getString(R.string.sponsor),
        color = BrewAmber,
    ) {
        BrewDialogContent {
            // ── 赞助方式 ──
            Text(
                text = ctx.getString(R.string.sponsor_methods),
                color = BrewText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(12.dp))

            // AI Fa Dian
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(BrewAmber.copy(alpha = 0.12f))
                    .border(1.dp, BrewAmber.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                    .clickable {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://ifdian.net/a/rokidlab"))
                        ctx.startActivity(intent)
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(BrewAmber),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("⚡", fontSize = 18.sp)
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(ctx.getString(R.string.sponsor_afdian), color = BrewAmber, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(ctx.getString(R.string.sponsor_afdian_desc), color = BrewMuted, fontSize = 11.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── 赞助用户 ──
            Text(
                text = ctx.getString(R.string.sponsor_list),
                color = BrewText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(12.dp))

            val errorMsgText = errorMsg
            if (loading) {
                Text(
                    // 审计修 2026-10-26：硬编码中文改走语言包
                    text = ctx.getString(R.string.loading),
                    color = BrewDim,
                    fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            } else if (errorMsgText != null) {
                Text(
                    text = errorMsgText,
                    color = BrewWarning,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            } else if (sponsors.isEmpty()) {
                Text(
                    text = ctx.getString(R.string.sponsor_empty),
                    color = BrewDim,
                    fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            } else {
                val rows = sponsors.chunked(4)
                rows.forEach { rowSponsors ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        rowSponsors.forEach { sponsor ->
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(vertical = 8.dp),
                            ) {
                                SponsorAvatar(
                                    avatarUrl = sponsor.avatar,
                                    name = sponsor.name,
                                    size = 48.dp,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    sponsor.name,
                                    color = BrewMuted,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            if (sponsors.isNotEmpty()) {
                Text(
                    text = ctx.getString(R.string.sponsor_more_coming),
                    color = BrewDim,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun LanguageDialog(
    currentCode: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    BrewDialog(onDismiss = onDismiss, title = ctx.getString(R.string.select_language), color = BrewPurple) {
        BrewDialogContent {
            LocalizationManager.AppLocale.entries.forEach { locale ->
                val selected = locale.code == currentCode
                BrewDialogSelectItem(
                    primaryText = locale.displayName,
                    secondaryText = locale.displayNameEnglish,
                    isSelected = selected,
                    onClick = { onSelect(locale.code) },
                    selectedColor = BrewPurple,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun ThemeDialog(
    currentTheme: BrewTheme,
    onSelect: (BrewTheme) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    BrewDialog(onDismiss = onDismiss, title = ctx.getString(R.string.select_theme), color = BrewAmber) {
        BrewDialogContent {
            BrewThemeManager.getAllThemes().forEach { theme ->
                val selected = theme == currentTheme
                BrewDialogSelectItem(
                    primaryText = ctx.getString(theme.displayNameResId),
                    secondaryText = ctx.getString(theme.descriptionResId),
                    isSelected = selected,
                    onClick = { onSelect(theme) },
                    selectedColor = BrewAmber,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
internal fun ModuleHeader(title: String, subtitle: String, color: Color) {
    Column {
        Text(text = title, color = color, fontSize = 32.sp, fontWeight = FontWeight.Black, letterSpacing = 4.sp)
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = subtitle, color = BrewMuted, fontSize = 14.sp)
    }
}

@Composable
private fun SectionTitle(text: String, color: Color) {
    Text(
        text = text.uppercase(),
        color = color.copy(alpha = 0.8f),
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 3.sp,
    )
}

@Composable
internal fun SettingsCard(
    title: String,
    content: String,
    color: Color,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.98f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "card-press",
    )
    val dimAlpha = if (enabled) 1f else 0.45f

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale; alpha = dimAlpha }
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel, RoundedCornerShape(12.dp))
            .border(width = 1.dp, color = BrewBorder, shape = RoundedCornerShape(12.dp))
            .then(
                if (onClick != null && enabled) {
                    Modifier.clickable(interactionSource = interactionSource, indication = null) { onClick() }
                } else Modifier
            )
            .padding(16.dp),
    ) {
        Column {
            Text(
                text = title.uppercase(),
                color = if (enabled) BrewMuted else BrewMuted.copy(alpha = 0.5f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            Box(
                modifier = Modifier
                    .width(32.dp)
                    .height(3.dp)
                    .background(color.copy(alpha = if (enabled) 1f else 0.4f))
                    .padding(bottom = 8.dp),
            )
            Text(
                text = content,
                color = if (enabled) color else color.copy(alpha = 0.5f),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
            )
        }
    }
}

// ── 爱发电 API ──

private data class SponsorUser(
    val name: String,
    val avatar: String,
)

private const val IFDIAN_USER_ID = "76a44eda67c011f1854952540025c377"

/**
 * 爱发电开放平台 token（用于 [fetchSponsors] 的 MD5 签名）。
 *
 * 明文常量：属主（用户）确认本 token 为**官方允许明码**
 * （2026-10-18 拍板，S1 注入方案回退）。已加进
 * `checkNoHardcodedSecrets` 的 `allowedPlaintextTokens` 白名单。
 */
private const val IFDIAN_TOKEN = "Vd7nJXymva9s5xDujfHGCqc4bQW6YEUM"

private fun fetchSponsors(): List<SponsorUser> {
    if (IFDIAN_TOKEN.isBlank()) {
        // 未注入令牌时不要白发一次请求（签名必错、拿回来是 API error），直接空态。
        return emptyList()
    }
    val params = """{"page":1}"""
    val ts = System.currentTimeMillis() / 1000L
    val signStr = IFDIAN_TOKEN + "params" + params + "ts" + ts + "user_id" + IFDIAN_USER_ID
    val sign = MessageDigest.getInstance("MD5").digest(signStr.toByteArray())
        .joinToString("") { "%02x".format(it) }

    val body = JSONObject().apply {
        put("user_id", IFDIAN_USER_ID)
        put("params", params)
        put("ts", ts.toString())
        put("sign", sign)
    }

    val conn = URL("https://ifdian.net/api/open/query-sponsor").openConnection() as HttpURLConnection
    conn.requestMethod = "POST"
    conn.doOutput = true
    conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
    conn.connectTimeout = 10000
    conn.readTimeout = 10000
    try {
        conn.outputStream.use { os ->
            os.write(body.toString().toByteArray(Charsets.UTF_8))
        }
        val code = conn.responseCode
        if (code != 200) throw RuntimeException("HTTP $code")
        val resp = conn.inputStream.bufferedReader().readText()
        val json = JSONObject(resp)
        val ec = json.optInt("ec")
        if (ec != 200) throw RuntimeException("API error: $ec ${json.optString("em")}")
        val data = json.optJSONObject("data") ?: return emptyList()
        val list = data.optJSONArray("list") ?: return emptyList()
        return buildList {
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val user = item.optJSONObject("user") ?: continue
                val name = user.optString("name").takeIf { it.isNotBlank() } ?: continue
                val avatar = user.optString("avatar").takeIf { it.isNotBlank() } ?: ""
                add(SponsorUser(name, avatar))
            }
        }
    } finally {
        conn.disconnect()
    }
}

// ── 赞助商头像加载 ──

@Composable
private fun SponsorAvatar(
    avatarUrl: String,
    name: String,
    size: androidx.compose.ui.unit.Dp,
) {
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(avatarUrl) {
        if (avatarUrl.isBlank()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            try {
                val conn = URL(avatarUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.instanceFollowRedirects = true
                try {
                    conn.connect()
                    val bytes = conn.inputStream.use { input ->
                        val baos = ByteArrayOutputStream()
                        input.copyTo(baos)
                        baos.toByteArray()
                    }
                    // 赞助方头像：远端图可能很大，采样解码到 256（M12）——
                    // 圆形头像显示尺寸只有几十 dp，全量解码纯浪费内存
                    val bmp = decodeSampledBitmap(bytes, 256)
                    if (bmp != null) bitmap = bmp.asImageBitmap()
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                // 加载失败就不显示头像
            }
        }
    }

    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (bitmap != null) Color.Transparent else BrewAmber.copy(alpha = 0.2f))
            .border(
                width = if (bitmap != null) 0.dp else 2.dp,
                color = if (bitmap != null) Color.Transparent else BrewAmber.copy(alpha = 0.5f),
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val resolvedBitmap = bitmap
        if (resolvedBitmap != null) {
            Image(
                bitmap = resolvedBitmap,
                contentDescription = name,
                modifier = Modifier.fillMaxSize().clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text(
                name.take(1),
                color = BrewAmber,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
