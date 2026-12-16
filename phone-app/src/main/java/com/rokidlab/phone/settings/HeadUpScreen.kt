package com.rokidlab.phone.settings

import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.ai.tools.MotionToolProvider
import com.rokidlab.phone.design.*
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.HeadUpConfig
import com.rokidlab.phone.glasses.ShakeToSleepDetector
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 抬头唤醒（抬头显）设置页（2026-10-28）。
 *
 * 用户可配置：开关 / 抬头后做什么（亮屏、打开 AI 助手、打开指定已安装应用）/ 触发角度 / 校准零点。
 *
 * ## 交互设计上的两个刻意选择
 *
 * 1. **校准按钮独立于「保存」**：用户必须保持平视点校准，所以它是即时动作（点完立刻下发
 *    `headup_cal`，眼镜端采样 1.5s）。若绑进保存流程，用户会以为"保存时顺便校准"，
 *    在低头看手机的状态下点保存，把零点校准成低头姿态。
 * 2. **改任何一项都即时下发**（不需要额外点保存）：与设置页其它开关一致；同时本地先落盘，
 *    眼镜端离线时选择也不丢，下次连上由 HELLO 世代补推。
 *
 * ## 为什么角度滑块用整数度
 * 0.1° 精度对这种人体动作毫无意义，且浮点尾差会让「同步签名比对」每轮都判脏、反复重推。
 */
@Composable
internal fun HeadUpScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val labApp = ctx.applicationContext as LabApplication
    val scope = rememberCoroutineScope()

    BackHandler(onBack = onBack)

    var cfg by remember { mutableStateOf(HeadUpConfig.load(ctx)) }
    var statusText by remember { mutableStateOf("") }
    var statusOk by remember { mutableStateOf(true) }

    // 应用列表（懒加载：只有用户选到「打开应用」才去连 ADB 拉包名）
    var apps by remember { mutableStateOf<List<String>>(emptyList()) }
    var appsLoading by remember { mutableStateOf(false) }
    var appsLoaded by remember { mutableStateOf(false) }
    var showAppPicker by remember { mutableStateOf(false) }

    // 摇头息屏配置（手机端本地驱动，不向眼镜下发配置）
    var shakeCfg by remember { mutableStateOf(HeadUpConfig.loadShakeSleep(ctx)) }

    fun report(r: Int, okMsg: String) {
        statusOk = r == 0
        statusText = if (r == 0) okMsg else ctx.getString(R.string.headup_send_failed, r)
    }

    /** 下发当前配置（空 command = 仅保存） */
    fun push(next: HeadUpConfig.Config, command: String = "", okMsg: String? = null) {
        cfg = next
        // 本地先落盘：眼镜离线时用户的选择也要记住（下次 HELLO 世代补推）
        HeadUpConfig.save(ctx, next)
        val session = GlassToolConfirmChannel.global.liveSession()
        if (session == null) {
            statusOk = false
            statusText = ctx.getString(R.string.headup_not_connected)
            return
        }
        session.sendHeadUpConfig(next, command) { r ->
            if (okMsg != null) report(r, okMsg) else report(r, ctx.getString(R.string.headup_saved))
        }
        // 抬头唤醒开关变化 → 立即重算 IMU 武装态与 keepAlive（不等探测周期；关闭时顺带停流回收）
        runCatching { MotionToolProvider.syncImuStreamWithRules(ctx) }
            .onFailure { Log.w("HeadUpScreen", "sync imu for headup failed: ${it.message}") }
    }

    /**
     * 保存摇头息屏配置（纯本地，不向眼镜下发任何配置）。
     * 保存后：① 驱动检测器按最新开关启停；② 重算 IMU 流武装态（开启时检测器需要 yaw 数据）。
     * 与抬头唤醒不同，本功能检测与熄屏指令都在手机端，故没有 glasses 往返、只报「已保存」。
     */
    fun pushShake(next: HeadUpConfig.ShakeSleepConfig) {
        shakeCfg = next
        HeadUpConfig.saveShakeSleep(ctx, next)
        ShakeToSleepDetector.applyConfig(ctx)
        runCatching { MotionToolProvider.syncImuStreamWithRules(ctx) }
            .onFailure { Log.w("HeadUpScreen", "sync imu for shake failed: ${it.message}") }
        statusOk = true
        statusText = ctx.getString(R.string.shake_sleep_saved)
    }

    /** 仅切换开关 */
    fun pushShakeEnabled(on: Boolean) = pushShake(shakeCfg.copy(enabled = on))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BrewBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        ModuleHeader(
            title = ctx.getString(R.string.headup_title),
            subtitle = ctx.getString(R.string.headup_subtitle),
            color = BrewAmber,
        )
        Spacer(modifier = Modifier.height(16.dp))

        // ── 总开关 ──
        ToggleRow(
            title = ctx.getString(R.string.headup_enable),
            subtitle = ctx.getString(R.string.headup_enable_desc),
            checked = cfg.enabled,
            onCheckedChange = { on -> push(cfg.copy(enabled = on)) },
        )
        Spacer(modifier = Modifier.height(16.dp))

        // ── 动作选择 ──
        Text(
            text = ctx.getString(R.string.headup_action).uppercase(),
            color = BrewMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 3.sp,
        )
        Spacer(modifier = Modifier.height(8.dp))
        ChoiceRow(
            label = ctx.getString(R.string.headup_action_wake),
            selected = cfg.action == AiChannel.HEADUP_ACTION_WAKE,
            enabled = cfg.enabled,
            onClick = { push(cfg.copy(action = AiChannel.HEADUP_ACTION_WAKE)) },
        )
        Spacer(modifier = Modifier.height(8.dp))
        ChoiceRow(
            label = ctx.getString(R.string.headup_action_assistant),
            selected = cfg.action == AiChannel.HEADUP_ACTION_ASSISTANT,
            enabled = cfg.enabled,
            onClick = { push(cfg.copy(action = AiChannel.HEADUP_ACTION_ASSISTANT)) },
        )
        Spacer(modifier = Modifier.height(8.dp))
        ChoiceRow(
            label = if (cfg.targetPkg.isBlank()) {
                ctx.getString(R.string.headup_action_app)
            } else {
                ctx.getString(R.string.headup_action_app_named, cfg.targetPkg)
            },
            selected = cfg.action == AiChannel.HEADUP_ACTION_APP,
            enabled = cfg.enabled,
            onClick = {
                // 选应用前先确保列表已加载；加载失败也要进选择页（那里会显示原因）
                if (!appsLoaded && !appsLoading) {
                    appsLoading = true
                    scope.launch {
                        val list = withContext(Dispatchers.IO) { HeadUpConfig.loadGlassesApps(ctx) }
                        apps = list
                        appsLoading = false
                        appsLoaded = true
                        showAppPicker = true
                    }
                } else {
                    showAppPicker = true
                }
            },
        )
        Spacer(modifier = Modifier.height(16.dp))

        // ── 角度 ──
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(BrewShapeStandard)
                .background(BrewPanel)
                .border(1.dp, BrewBorder, BrewShapeStandard)
                .padding(16.dp),
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = ctx.getString(R.string.headup_angle).uppercase(),
                        color = BrewMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 3.sp,
                    )
                    Text(
                        text = ctx.getString(R.string.headup_angle_value, cfg.angle.roundToInt()),
                        color = if (cfg.enabled) BrewAmber else BrewMuted,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Slider(
                    value = cfg.angle,
                    onValueChange = { v ->
                        // 拖动期间只改本地显示，不逐帧下发（否则一次拖动会打几十个包）
                        cfg = cfg.copy(angle = v.roundToInt().toFloat())
                    },
                    onValueChangeFinished = {
                        push(cfg.copy(angle = cfg.angle.roundToInt().toFloat()))
                    },
                    valueRange = AiChannel.HEADUP_ANGLE_MIN..AiChannel.HEADUP_ANGLE_MAX,
                    steps = (AiChannel.HEADUP_ANGLE_MAX - AiChannel.HEADUP_ANGLE_MIN).roundToInt() - 1,
                    enabled = cfg.enabled,
                    colors = SliderDefaults.colors(
                        thumbColor = BrewAmber,
                        activeTrackColor = BrewAmber,
                        inactiveTrackColor = BrewBorder,
                    ),
                )
                Text(
                    text = ctx.getString(R.string.headup_angle_desc),
                    color = BrewMuted,
                    fontSize = 12.sp,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))

        // ── 校准 ──
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(BrewShapeStandard)
                .background(BrewPanel)
                .border(1.dp, BrewBorder, BrewShapeStandard)
                .padding(16.dp),
        ) {
            Column {
                Text(
                    text = ctx.getString(R.string.headup_calibrate).uppercase(),
                    color = BrewMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 3.sp,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = ctx.getString(R.string.headup_calibrate_desc),
                    color = BrewMuted,
                    fontSize = 12.sp,
                )
                Spacer(modifier = Modifier.height(12.dp))
                ChoiceRow(
                    label = ctx.getString(R.string.headup_calibrate_now),
                    selected = false,
                    enabled = true,
                    alwaysBordered = true,
                    onClick = {
                        val session = GlassToolConfirmChannel.global.liveSession()
                        if (session == null) {
                            statusOk = false
                            statusText = ctx.getString(R.string.headup_not_connected)
                            return@ChoiceRow
                        }
                        session.calibrateHeadUp { r ->
                            report(r, ctx.getString(R.string.headup_calibrate_sent))
                        }
                    },
                )
            }
        }

        // ── 摇头息屏 ──
        ModuleHeader(
            title = ctx.getString(R.string.shake_sleep_title),
            subtitle = ctx.getString(R.string.shake_sleep_subtitle),
            color = BrewAmber,
        )
        Spacer(modifier = Modifier.height(16.dp))
        ToggleRow(
            title = ctx.getString(R.string.shake_sleep_enable),
            subtitle = ctx.getString(R.string.shake_sleep_enable_desc),
            checked = shakeCfg.enabled,
            onCheckedChange = { on -> pushShakeEnabled(on) },
        )

        // ── 状态行 ──
        if (statusText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = statusText,
                color = if (statusOk) BrewSuccess else BrewWarning,
                fontSize = 13.sp,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = ctx.getString(R.string.headup_power_note),
            color = BrewMuted,
            fontSize = 12.sp,
        )
        Spacer(modifier = Modifier.height(48.dp))
    }

    // ── 应用选择弹层 ──
    if (showAppPicker) {
        AppPickerDialog(
            apps = apps,
            loading = appsLoading,
            onPick = { pkg ->
                showAppPicker = false
                push(
                    cfg.copy(action = AiChannel.HEADUP_ACTION_APP, targetPkg = pkg),
                    okMsg = ctx.getString(R.string.headup_action_app_named, pkg),
                )
            },
            onDismiss = { showAppPicker = false },
        )
    }
}

/** 单选行：选中态用模块色描边，未选中走中性边框 */
@Composable
private fun ChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    alwaysBordered: Boolean = false,
    onClick: () -> Unit,
) {
    val color = if (selected) BrewAmber else BrewBorder
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BrewShapeMedium)
            .background(if (selected) BrewPanelHi else BrewPanel)
            .border(1.dp, color, BrewShapeMedium)
            .then(
                if (enabled || alwaysBordered) Modifier.clickable { onClick() } else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = when {
                    !enabled && !alwaysBordered -> BrewMuted.copy(alpha = 0.5f)
                    selected -> BrewAmber
                    else -> BrewText
                },
                fontSize = 15.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            )
            if (selected) {
                Text(text = "✓", color = BrewAmber, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** 开关行（Compose 原生 Switch 在暗色主题下配色不受 Brew 控制，故自绘） */
@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BrewShapeStandard)
            .background(BrewPanel)
            .border(1.dp, if (checked) BrewAmber else BrewBorder, BrewShapeStandard)
            .clickable { onCheckedChange(!checked) }
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = if (checked) BrewAmber else BrewText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = subtitle, color = BrewMuted, fontSize = 12.sp)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Box(
                modifier = Modifier
                    .width(44.dp)
                    .height(26.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(if (checked) BrewAmber else BrewBorder),
            ) {
                Box(
                    modifier = Modifier
                        .align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(horizontal = 3.dp)
                        .size(20.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(BrewBg),
                )
            }
        }
    }
}

/**
 * 眼镜端已安装应用选择器。
 *
 * 列表为空时**必须区分两种原因**（ADB 不可用 / 眼镜真没装第三方应用）——
 * 否则用户会以为眼镜上什么都没装，转而怀疑功能坏了。
 */
@Composable
private fun AppPickerDialog(
    apps: List<String>,
    loading: Boolean,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(BrewShapeLarge)
                .background(BrewPanel)
                .border(1.dp, BrewAmber, BrewShapeLarge)
                .padding(16.dp),
        ) {
            Column {
                Text(
                    text = ctx.getString(R.string.headup_pick_app),
                    color = BrewAmber,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(modifier = Modifier.height(12.dp))
                when {
                    loading -> Text(
                        text = ctx.getString(R.string.headup_pick_app_loading),
                        color = BrewMuted,
                        fontSize = 14.sp,
                    )
                    apps.isEmpty() -> Text(
                        text = ctx.getString(R.string.headup_pick_app_empty),
                        color = BrewWarning,
                        fontSize = 14.sp,
                    )
                    else -> Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        apps.forEach { pkg ->
                            Text(
                                text = pkg,
                                color = BrewText,
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(pkg) }
                                    .padding(vertical = 12.dp),
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = ctx.getString(R.string.cancel),
                    color = BrewMuted,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onDismiss() }
                        .padding(vertical = 8.dp),
                )
            }
        }
    }
}
