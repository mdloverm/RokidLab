package com.rokidlab.phone.settings

import com.rokidlab.phone.R
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.*
import com.rokidlab.phone.store.StoreActions
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 开发者模式：收纳仅开发/排障用的入口（主设置页保持简洁）。
 *
 * 当前条目：查看眼镜状态、当前线路（WiFi/蓝牙隧道探测）、提交应用到商店
 * （进入 [DeveloperScreen] 表单）、问题反馈（[BugReportScreen]，2026-12-06
 * 合并了原「导出日志」「导出兼容性诊断」两张卡）。
 *
 * ⚠️ 「本机执行环境」曾经长在这里（当时它没有正式入口，而"下载→解压→跑通 python"
 * 这条链必须在真机上验证过才算数）。链路验证通过后已迁到 [LocalExecScreen]，
 * 由 `SettingsScreen` 的「更多」区直达 —— **不要再往这里加用户可见的功能入口**：
 * 这一页的心智是"排障工具"，混进产品功能会让用户以为它是排障功能。
 */
@Composable
internal fun DeveloperModeScreen(
    onBack: () -> Unit,
    actions: StoreActions,
) {
    val ctx = LocalContext.current

    // 二级页：商店应用提交流程（原 DeveloperScreen 表单）
    var showSubmitScreen by remember { mutableStateOf(false) }
    if (showSubmitScreen) {
        DeveloperScreen(onBack = { showSubmitScreen = false })
        return
    }

    // 二级页：统一问题反馈（2026-12-06 合并原「导出日志」+「导出兼容性诊断」）
    var showBugReport by remember { mutableStateOf(false) }
    if (showBugReport) {
        BugReportScreen(onBack = { showBugReport = false })
        return
    }

    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BrewBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        ModuleHeader(
            title = ctx.getString(R.string.settings_developer_mode),
            subtitle = ctx.getString(R.string.settings_developer_mode_subtitle),
            color = BrewInfo,
        )
        Spacer(modifier = Modifier.height(24.dp))

        // 查看眼镜状态（在眼镜上打开 IP/ADB 状态页）
        SettingsCard(
            title = ctx.getString(R.string.view_glasses_status),
            content = ctx.getString(R.string.view_glasses_status_desc),
            color = BrewTeal,
            onClick = actions.onSettingsOpenGlassesStatus,
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 当前线路（WiFi / 蓝牙隧道），点击强制重探
        val labApp = ctx.applicationContext as LabApplication
        val routeScope = rememberCoroutineScope()
        var routeText by remember {
            mutableStateOf(labApp.routeManager.lastRoute?.toString() ?: ctx.getString(R.string.route_unknown))
        }
        var routeProbing by remember { mutableStateOf(false) }
        SettingsCard(
            title = ctx.getString(R.string.route_current),
            content = if (routeProbing) ctx.getString(R.string.route_probing) else routeText,
            color = if (routeText.startsWith("WiFi")) BrewSuccess else BrewTeal,
            enabled = !routeProbing,
            onClick = {
                routeProbing = true
                routeScope.launch {
                    val r = withContext(Dispatchers.IO) {
                        labApp.routeManager.clearRouteCache()
                        labApp.routeManager.resolve(labApp.glassesIp, 5555)
                    }
                    routeText = r.toString()
                    routeProbing = false
                }
            },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 蓝牙 HCI 逐包日志（排障用，默认关闭；2026-12-15 真机排障驱动）：
        // 状态实测 + 一键开关 + 无授权引导。HCI 逐包刷屏会把 logcat 缓冲冲到秒级留存。
        BtHciLogCard()
        Spacer(modifier = Modifier.height(12.dp))

        // 提交应用到商店注册表（表单页）
        SettingsCard(
            title = ctx.getString(R.string.developer_app_submit),
            content = ctx.getString(R.string.developer_subtitle),
            color = BrewCoral,
            onClick = { showSubmitScreen = true },
        )
        Spacer(modifier = Modifier.height(12.dp))

        // 问题反馈（合并原「导出日志」「导出兼容性诊断」：直推 Gitee Issue，
        // 自动附带日志 + 兼容性诊断，支持文字描述 + 可选截图；页内有系统分享兜底）
        SettingsCard(
            title = ctx.getString(R.string.bug_report),
            content = ctx.getString(R.string.bug_report_desc),
            color = BrewMagenta,
            onClick = { showBugReport = true },
        )
        Spacer(modifier = Modifier.height(48.dp))
    }
}
