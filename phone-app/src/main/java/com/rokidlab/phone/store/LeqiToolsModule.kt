package com.rokidlab.phone.store

import android.Manifest
import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.rokidlab.phone.R
import com.rokidlab.phone.adb.AdbShellClient
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.demo.DemoRecordManager
import com.rokidlab.phone.design.*
import com.rokidlab.phone.guide.TourKey
import com.rokidlab.phone.permission.AppPermission
import com.svenjacobs.reveal.RevealShape
import com.svenjacobs.reveal.RevealState
import com.svenjacobs.reveal.revealable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 乐奇工具模块
 *
 * 把原「双向投屏」「文件管理」「ADB 工具」三个独立页面合并为一页，减少底部导航项：
 *   - 投屏：屏幕镜像（眼镜 → 手机）/ 手机投屏（手机 → 眼镜，切换为"停止投屏"）
 *   - 文件：打开文件管理器 / 安装本地 APK
 *   - ADB：系统信息 / 应用管理 / 定时 / 按键 / Shell（内嵌 AdbToolsScreen）
 *
 * IP 输入框一律不显示：眼镜 IP 由 RokidLink 连 WiFi 后经 CXR 自动上报，
 * 写入 LabApplication 单一数据源，各工具内部按需自行读取。
 *
 * ADB 会话一律复用全 App 共享会话（`app.cxrL.getAdbShellClient()`），本页不自建：
 * 手机侧蓝牙栈对「同一设备 + 同一 SCN」只允许一条客户端 RFCOMM 通道，
 * 多开会互相挤断（详见 [getOrConnect] 注释）。
 */
@Composable
internal fun LeqiToolsModule(
    state: StoreUiState,
    actions: StoreActions,
    app: LabApplication,
    revealState: RevealState,
) {
    val ctx = LocalContext.current
    val isCasting = state.phoneMirrorState.isMirroring
    val scope = rememberCoroutineScope()
    // 眼镜 WiFi 就绪判据（redesign 2026-10-24）：glassesIpConfirmed 不是 Compose state，
    // 借订阅 glassesIpState 覆盖"IP 上报到达"时刻（setGlassesIp 内先写 confirmed 再写 state，
    // 重组时读到的必是同步后的值）；未就绪 = 眼镜没连 WiFi，投屏/文件管理/ADB 都会失败
    val glassesIp by app.glassesIpState
    val glassesWifiReady = app.glassesIpConfirmed && glassesIp.isNotBlank()

    /**
     * 取得 ADB 会话 —— 复用全 App 唯一共享会话（`app.cxrL.getAdbShellClient()`）。
     *
     * ⚠️ 本页**不再自建会话，也不再缓存 client**，原因有二：
     *  1) 手机侧蓝牙栈对「同一设备 + 同一 SCN」只允许一条客户端 RFCOMM 通道。
     *     屏幕镜像 / 文件管理 / 手机投屏 / ASR 兜底轮询 / 定时任务全都挤在这条 SCN 上，
     *     谁后开谁把先开的挤断（实测：新会话建链成功后 1.5s 内，对端 Tunnel connection
     *     closed）。本页自建会话既会挤断它们，也会被它们挤断 —— 这正是
     *     「打开镜像正常，但 ADB 工具 / 投屏用着用着就不行了」的成因。
     *  2) 旧实现只在 `remember` 里存了 `client` + `connected` 布尔，用的时候从不校验存活。
     *     会话被挤死后，弹窗仍判定"已连接"直接进入就绪态，于是所有命令静默失效；
     *     只有离开本页（DisposableEffect 丢弃缓存）再回来才会重新建链 ——
     *     也就是「切到其他页面再退回来就好了」。
     *     共享会话自带 `isConnected()` 校验与失效自动重建，这两个问题一并消失。
     */
    fun getOrConnect(onConnected: (AdbShellClient?) -> Unit) {
        // getAdbShellClient() 内含同步阻塞握手，必须放后台线程
        scope.launch(Dispatchers.IO) {
            val c = runCatching {
                if (app.hasCxrL()) app.cxrL.getAdbShellClient() else null
            }.getOrNull()
            withContext(Dispatchers.Main) { onConnected(c) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        ModuleHeader(
            title = ctx.getString(R.string.leqi_tools_title),
            subtitle = ctx.getString(R.string.leqi_tools_subtitle),
            color = BrewTeal,
        )
        Spacer(modifier = Modifier.height(24.dp))

        // WiFi 未就绪内联入口（redesign 2026-10-24）：投屏 / 文件管理 / ADB 全走 WiFi 直连，
        // 眼镜没连网时与其让用户对着"连接失败"猜原因，不如直接给配置入口
        if (!glassesWifiReady) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(BrewWarning.copy(alpha = 0.12f))
                    .border(width = 1.dp, color = BrewWarning, shape = RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = ctx.getString(R.string.glasses_wifi_needed_hint),
                    color = BrewText.copy(alpha = 0.8f),
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = ctx.getString(R.string.glasses_wifi_needed_action),
                    color = BrewWarning,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { actions.onOpenGlassesWifiConfig?.invoke() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        // ────────── 投屏 ──────────
        SectionLabel(ctx.getString(R.string.section_mirror), BrewCyan)

        // 屏幕镜像：进入子 Activity 全屏，按 ← / 返回键退出；子 Activity 期间该模块不可见
        Box(
            Modifier
                .fillMaxWidth()
                .revealable(
                    TourKey.TOOLS_MIRROR, revealState,
                    RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
                ),
        ) {
            BrutalButton(
                label = ctx.getString(R.string.start_mirror),
                color = BrewCyan,
                onClick = actions.onScreenMirrorStart,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        // 手机投屏：onPhoneMirrorStart 已是 toggle（点 1 次开始 / 再点 1 次停止）
        Box(
            Modifier
                .fillMaxWidth()
                .revealable(
                    TourKey.TOOLS_CAST, revealState,
                    RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
                ),
        ) {
            BrutalButton(
                label = if (isCasting) "■ ${ctx.getString(R.string.stop_mirror)}"
                        else ctx.getString(R.string.start_cast),
                color = if (isCasting) BrewRed else BrewPurple,
                onClick = actions.onPhoneMirrorStart,
            )
        }
        if (isCasting && state.phoneMirrorState.connectionStatus.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = state.phoneMirrorState.connectionStatus,
                color = BrewMuted,
                fontSize = 12.sp,
            )
        }

        // 双端录像：眼镜 screenrecord + 手机录屏同录，合成「左眼镜 / 右手机」拼屏视频
        Spacer(modifier = Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .revealable(
                    TourKey.TOOLS_RECORD, revealState,
                    RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
                ),
        ) {
            DemoRecordButton(ctx)
        }

        Spacer(modifier = Modifier.height(24.dp))

        // ────────── 文件 ──────────
        SectionLabel(ctx.getString(R.string.section_file), BrewAmber)

        Column(
            Modifier
                .fillMaxWidth()
                .revealable(
                    TourKey.TOOLS_FILES, revealState,
                    RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
                ),
        ) {
            BrutalButton(
                label = ctx.getString(R.string.open_file_manager),
                color = BrewAmber,
                onClick = actions.onFileManagerConnect,
            )
            Spacer(modifier = Modifier.height(8.dp))

            BrutalButton(
                label = if (state.isInstallingLocalApk) {
                    when {
                        state.localApkInstallProgress > 0 -> ctx.getString(R.string.installing_with_progress, state.localApkInstallProgress)
                        state.localApkInstallStatus.isNotEmpty() -> state.localApkInstallStatus
                        else -> ctx.getString(R.string.installing_apk)
                    }
                } else {
                    ctx.getString(R.string.install_local_apk)
                },
                color = if (state.isInstallingLocalApk) BrewCoral else BrewInfo,
                onClick = actions.onInstallApk,
                enabled = !state.isInstallingLocalApk,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // ────────── ADB 工具 ──────────
        SectionLabel(ctx.getString(R.string.section_adb), BrewTeal)

        Box(
            Modifier
                .fillMaxWidth()
                .revealable(
                    TourKey.TOOLS_ADB, revealState,
                    RevealShape.RoundRect(12.dp), PaddingValues(3.dp),
                ),
        ) {
            com.rokidlab.phone.adb.ui.AdbToolsScreen(
                // 不在本页缓存 client：每次打开弹窗都走共享会话（存活时是本地即时校验，无额外耗时）
                client = null,
                connected = false,
                scope = scope,
                getOrConnect = { cb -> getOrConnect(cb) },
                onDisconnect = { },
                onLaunchAppViaSdk = actions.onLaunchGlassAppViaSdk,
                onSendKeyButtonConfig = actions.onSendKeyButtonConfig,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

/** 分组小标题（投屏 / 文件 / ADB 工具） */
@Composable
private fun SectionLabel(text: String, color: Color) {
    Text(
        text = text,
        color = color,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(bottom = 10.dp),
    )
}

/**
 * 双端录像按钮：眼镜 screenrecord + 手机录屏同录，合成「左眼镜 / 右手机」拼屏视频（含手机麦克风音轨）。
 *
 * 单按钮贯穿全流程，文案随状态切换：
 *   空闲「双端录像」→ 录制中「停止录制」→ 完成「保存视频」（存入相册后复位为「双端录像」）。
 * 录制时长固定 175s（[DemoRecordManager.RECORD_SEC]，单段不拼接的上限），到时自动停，
 * 也可点「停止录制」提前结束；合成耗时与录制时长相当。
 * 链路细节见 [DemoRecordManager] / [com.rokidlab.phone.demo.SideBySideCompositor]。
 */
@Composable
private fun DemoRecordButton(ctx: Context) {
    var state by remember { mutableStateOf(DemoRecordManager.state) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Manager 状态回调来自后台协程：snapshot state 写入线程安全，重组发生在主线程
    DisposableEffect(Unit) {
        val listener: (DemoRecordManager.State) -> Unit = { state = it }
        DemoRecordManager.addListener(listener)
        onDispose { DemoRecordManager.removeListener(listener) }
    }

    // 录制期间保持手机屏幕常亮：熄屏后 MediaProjection 停止出帧，成片会出现长定格空洞
    val keepScreenOn = state is DemoRecordManager.State.Recording ||
        state is DemoRecordManager.State.Preparing ||
        state is DemoRecordManager.State.Stopping
    DisposableEffect(keepScreenOn) {
        val window = (ctx as? Activity)?.window
        if (keepScreenOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // MediaProjection 授权 → 起录（每次录制都要弹一次：targetSdk 34 的系统限制）
    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            DemoRecordManager.start(ctx, result.resultCode, result.data!!)
        }
    }
    // 麦克风权限（拼屏视频的手机音轨）
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) {
            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }
    }

    fun requestStart() {
        if (AppPermission.isGranted(ctx, AppPermission.MIC)) {
            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            micLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    // 存入系统相册（拷贝整个 mp4，放 IO 线程）；成功后 Manager 复位，按钮变回「双端录像」
    fun save(file: File) {
        saving = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { DemoRecordManager.saveToGallery(ctx, file) }
            saving = false
            Toast.makeText(
                ctx,
                ctx.getString(if (ok) R.string.demo_save_ok else R.string.demo_save_failed),
                Toast.LENGTH_SHORT,
            ).show()
            if (ok) DemoRecordManager.reset()
        }
    }

    // 单一按钮：文案 / 颜色 / 动作随状态切换（表达式 when：sealed 编译期穷尽）
    val s = state
    val btn = when (s) {
        is DemoRecordManager.State.Idle ->
            DemoButtonUi(ctx.getString(R.string.demo_record_title), BrewMagenta) { requestStart() }
        is DemoRecordManager.State.Preparing ->
            DemoButtonUi(ctx.getString(R.string.demo_state_preparing), BrewMagenta)
        is DemoRecordManager.State.Recording ->
            DemoButtonUi(ctx.getString(R.string.demo_btn_stop), BrewRed) { DemoRecordManager.stop() }
        is DemoRecordManager.State.Stopping ->
            DemoButtonUi(ctx.getString(R.string.demo_state_stopping), BrewMagenta)
        is DemoRecordManager.State.Pulling ->
            DemoButtonUi(ctx.getString(R.string.demo_state_pulling, (s.progress * 100).toInt()), BrewMagenta)
        is DemoRecordManager.State.Composing ->
            DemoButtonUi(ctx.getString(R.string.demo_state_composing, (s.progress * 100).toInt()), BrewMagenta)
        is DemoRecordManager.State.Done ->
            DemoButtonUi(
                if (saving) ctx.getString(R.string.demo_state_saving) else ctx.getString(R.string.demo_btn_save),
                BrewSuccess,
                if (saving) null else ({ save(s.output) }),
            )
        is DemoRecordManager.State.Failed ->
            DemoButtonUi(ctx.getString(R.string.demo_state_failed, s.reason), BrewWarning) { requestStart() }
    }
    BrutalButton(
        label = btn.label,
        color = btn.color,
        enabled = btn.action != null,
        onClick = { btn.action?.invoke() },
    )
}

/** 双端录像按钮的瞬时外观：文案 + 颜色 + 点击动作（null = 禁用） */
private class DemoButtonUi(
    val label: String,
    val color: Color,
    val action: (() -> Unit)? = null,
)
