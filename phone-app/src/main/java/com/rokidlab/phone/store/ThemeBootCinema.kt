package com.rokidlab.phone.store

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.dsh.ThemeProfile
import com.rokidlab.phone.ai.dsh.ThemeStore
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewSuccess
import com.rokidlab.phone.design.BrewWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.File
import java.util.Locale
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

// ── DSH cinema 时间轴（复刻 nerv-base/dsh-theme-eva v0.3.0 的 scene.js/index.js 剧本）──
// 以下各值原样取自主题包源码，是「这段动画」的定义本身（同 bootTitle 等主题自带文案，
// 属主题复刻数据而非 UI chrome——ja 为原文台词、en 为 HUD 技术术语，均不走语言包）。
private const val BOOT_INSERT_END = 3.3     // 插入栓到位
private const val BOOT_LOCK_END = 6.0       // 固定完成
private const val BOOT_LCL_START = 8.4      // LCL 注水开始
private const val BOOT_LCL_END = 12.4       // LCL 注水结束
private const val BOOT_ELECTRIC = 11.6      // LCL 電化（CAUTION 闪烁段）
private const val BOOT_ELECTRIC_END = 12.9
private const val BOOT_POWER = 13.1         // 主电源接续（电源行切换内部供电）
private const val BOOT_SYNC_START = 20.6    // シンクロ開始（切同步画面）
private const val BOOT_GATE_AT = 25.4       // 同步率冻结 → 确认门
private const val BOOT_RAMP_DUR = 0.9       // 确认后 0.9s 冲到 100%
private const val BOOT_TITLE_AT = 2.2       // 确认后到标题卡的偏移
private const val BOOT_TITLE_DUR = 2.9      // 标题卡停留
private const val BOOT_SYNC_DEFAULT = 99.2  // 主题没定义 syncStop 时的冻结值

/** 一句 cue 台词：时间点 + 双语字幕 + 语音 + 音效（台词/语音为 DSH 剧本原文，主题复刻数据） */
private class BootCue(
    val t: Double,
    val ja: String,
    val en: String,
    val voice: String,
    val sfx: BootSfx.Kind?,
)

/** 9 步起动剧本（DSH units.js SCRIPT，各单位共享） */
private val BOOT_CUES = listOf(
    BootCue(0.6, "エントリープラグ、挿入", "ENTRY PLUG INSERTION", "エントリープラグ、挿入。", BootSfx.Kind.CLANK),
    BootCue(4.4, "プラグ固定、第一次接続開始", "PLUG LOCKED — PRIMARY CONTACT", "プラグ固定、第一次接続、開始。", BootSfx.Kind.SERVO),
    BootCue(8.4, "LCL 注水", "LCL INJECTION", "エルシーエル、注水。", BootSfx.Kind.LIQUID),
    BootCue(11.6, "LCL 電化", "ELECTRIFYING LCL", "エルシーエル、電化。", BootSfx.Kind.ZAP),
    BootCue(13.1, "主電源接続、全回路動力伝達", "MAIN POWER CONNECTED — ALL CIRCUITS LIVE", "主電源、接続。", BootSfx.Kind.POWER_UP),
    BootCue(15.6, "第二次接続開始", "SECONDARY CONTACT", "第二次接続、開始。", BootSfx.Kind.BEEP),
    BootCue(17.4, "A10 神経接続、異常なし", "A10 NERVE CONNECTION — NOMINAL", "エーテン神経接続、異常なし。", BootSfx.Kind.CHIRP),
    BootCue(19.3, "双方向回線、開きます", "OPENING BIDIRECTIONAL CIRCUIT", "双方向回線、開きます。", BootSfx.Kind.WHOOSH),
    BootCue(BOOT_SYNC_START, "シンクロ開始", "SYNCHRONIZATION START", "シンクロ、開始。", BootSfx.Kind.SYNC_TONE),
)

/** 播放阶段：RUN（起动序列）→ GATE（确认门，冻结等待）→ CONFIRMED（冲 100% + 白闪）→ TITLE（标题卡） */
private enum class BootStage { RUN, GATE, CONFIRMED, TITLE }

/** 主题开机动画「进程内只播一次」标记（会话语义 = 进程生命周期，2026-11-23） */
private var themeBootPlayed = false

/**
 * 开机动画宿主（2026-11-24 从 ChatModule 整体抽出）：ChatScreenKt.ChatModule 已顶到
 * ART 校验器的方法体上限（VerifyError 教训），触发逻辑一律放独立文件——
 * 进聊天页且激活整套主题时播一次，进程内只播一次，无激活主题不播。
 */
@Composable
internal fun ThemeBootHost() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf<ThemeProfile?>(null) }
    LaunchedEffect(Unit) {
        if (themeBootPlayed) return@LaunchedEffect
        val themes = withContext(Dispatchers.IO) {
            runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList())
        }
        val active = themes.firstOrNull { it.id == com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId }
            ?: return@LaunchedEffect
        themeBootPlayed = true
        profile = active
        show = true
    }
    if (show) {
        val p = profile
        // ── 原版动画通道（2026-11-24）：主题包自带 cinema bundle + unit.json 全在 → WebView
        // 原样加载主题自己的动画代码；任一缺失（包没带/解析失败）→ 原生复刻动画兜底。
        val cinemaOk = p != null && p.cinemaPath != null && p.unitJsonPath != null &&
            File(p.cinemaPath!!).isFile && File(p.unitJsonPath!!).isFile
        if (cinemaOk) {
            var useNative by remember(p!!.id) { mutableStateOf(false) }
            if (useNative) {
                ThemeBootOverlay(themeName = p.name, profile = p, onDone = { show = false })
            } else {
                DshCinemaBootHost(
                    profile = p,
                    onDone = { show = false },
                    onFallback = { useNative = true },
                )
            }
        } else {
            ThemeBootOverlay(
                themeName = profile?.name.orEmpty(),
                profile = profile,
                onDone = { show = false },
            )
        }
    }
}

/**
 * 主题开机动画（2026-11-24 完整复刻 DSH nerv-base/dsh-theme-eva v0.3.0 的 cinema 剧本）：
 * 单帧驱动的 HUD 监视器风格——时钟/电源状态/9 步起动清单/四路读数条/双语 cue 字幕/
 * 同步率三线波形/HARMONICS/CAUTION 闪烁，20.6s 切同步画面爬升到主题冻结值（99.2/99.6），
 * 25.4s 冻结进确认门（PILOT AUTHENTICATION），点 CONFIRM 后 0.9s 冲 100% + 白闪 →
 * 最终台词 → 2.2s 后标题卡（mark 徽章 + 主题 title 文案）→ 淡出。
 * 音效 = [BootSfx] 程序化合成（零资产）；台词 = 系统 TTS 尽力播（无日语音色就静音）。
 * 长按任意位置 1.2s 跳过。确认门主文案/最终台词/标题文案优先主题自带（confirm/final/title），
 * 没定义回落语言包通用文案（所有主题都完整可播）。全屏覆盖层走原始 Dialog（豁免，RULES 弹窗规范）。
 */
@Composable
internal fun ThemeBootOverlay(
    themeName: String,
    profile: ThemeProfile?,
    onDone: () -> Unit,
) {
    Dialog(
        onDismissRequest = { /* 确认门/硬切序列不响应点外关闭；跳过只走长按 */ },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val ctx = LocalContext.current
        // ── 主题色板：强调池槽位（accent 落在 chat 等模块槽位）→ Boot 颜色，回落 Brew 常量 ──
        fun slot(key: String, fallback: Color): Color =
            profile?.colors?.get(key)
                ?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
                ?: fallback
        val accent = slot("chat", BrewChat)
        val marking = slot("adbTools", accent)
        val okGreen = slot("mirror", BrewSuccess)
        val warnC = slot("fileManager", BrewWarning)
        val dangerC = slot("store", BrewRed)
        val track = Color.White.copy(alpha = 0.12f)
        val dim = Color.White.copy(alpha = 0.45f)

        val syncStopValue = profile?.bootSyncStop ?: BOOT_SYNC_DEFAULT
        val confirmJa = profile?.bootConfirmJa
        val confirmEn = profile?.bootConfirmEn
        val finalJa = profile?.bootFinalJa
        val finalEn = profile?.bootFinalEn
        val unitLabel = profile?.brandTitle ?: profile?.brandTag ?: "UNIT"

        // ── 状态 ──
        var stage by remember { mutableStateOf(BootStage.RUN) }
        var t by remember { mutableStateOf(0.0) }          // RUN 阶段经过时间（秒，GATE 冻结）
        var confirmT by remember { mutableStateOf(0.0) }   // 确认后经过时间（秒）
        var skipProgress by remember { mutableStateOf(0f) }
        val fade = remember { Animatable(1f) }
        val gateIn = remember { Animatable(0f) }
        // 标题卡 mark 徽章：markPath → iconPath 降采样解码（失败不画，不影响序列）
        var markBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
        val markPath = profile?.markPath ?: profile?.iconPath
        LaunchedEffect(markPath) {
            markBmp = withContext(Dispatchers.IO) {
                runCatching { markPath?.let { ThemeStore.decodeIcon(it, 192) } }.getOrNull()
            }
        }

        // ── TTS：一个引擎全程复用，各 cue 台词到点 speak（失败静音，不阻塞动画）──
        var tts by remember { mutableStateOf<android.speech.tts.TextToSpeech?>(null) }
        var ttsReady by remember { mutableStateOf(false) }
        DisposableEffect(Unit) {
            runCatching {
                tts = android.speech.tts.TextToSpeech(ctx) { status ->
                    ttsReady = status == android.speech.tts.TextToSpeech.SUCCESS
                    if (ttsReady) runCatching { tts?.language = Locale.JAPAN }
                }
            }
            onDispose {
                runCatching { tts?.stop(); tts?.shutdown() }
                tts = null
            }
        }
        val speak: (String?) -> Unit = { line ->
            if (!line.isNullOrBlank() && ttsReady) {
                runCatching { tts?.speak(line, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "themeBootCinema") }
            }
        }

        // ── 程序化音效 ──
        val sfx = remember { BootSfx() }
        DisposableEffect(Unit) {
            onDispose { sfx.stop() }
        }
        LaunchedEffect(Unit) {
            sfx.start()
            // RUN 主循环：逐帧推进 t，cue 到点触发音效 + TTS
            val t0 = withFrameNanos { System.nanoTime() }
            while (true) {
                withFrameNanos { }
                val el = (System.nanoTime() - t0) / 1e9
                for (cue in BOOT_CUES) {
                    if (cue.t > t && cue.t <= el) {
                        cue.sfx?.let { sfx.fire(it) }
                        speak(cue.voice)
                    }
                }
                t = el
                if (el >= BOOT_GATE_AT) {
                    t = BOOT_GATE_AT
                    stage = BootStage.GATE
                    sfx.fire(BootSfx.Kind.BEEP)
                    speak(profile?.bootConfirmVoice)
                    break
                }
            }
        }
        // 确认后 / 标题卡序列
        LaunchedEffect(stage) {
            when (stage) {
                BootStage.CONFIRMED -> {
                    sfx.fire(BootSfx.Kind.POWER_UP)
                    speak(profile?.bootFinalVoice)
                    val t0 = withFrameNanos { System.nanoTime() }
                    while (confirmT < BOOT_TITLE_AT) {
                        withFrameNanos { }
                        confirmT = (System.nanoTime() - t0) / 1e9
                    }
                    stage = BootStage.TITLE
                }
                BootStage.TITLE -> {
                    sfx.fire(BootSfx.Kind.POWER_UP)
                    speak(profile?.bootVoice)
                    delay((BOOT_TITLE_DUR * 1000).toLong())
                    fade.animateTo(0f, tween(600))
                    onDone()
                }
                else -> {}
            }
        }
        LaunchedEffect(stage) {
            if (stage == BootStage.GATE) gateIn.animateTo(1f, tween(280))
        }

        // ── 派生量（每帧按 t 重算）──
        val syncShown: Double = when (stage) {
            BootStage.RUN -> {
                val x = ((t - BOOT_SYNC_START) / (BOOT_GATE_AT - BOOT_SYNC_START)).coerceIn(0.0, 1.0)
                val base = syncStopValue * (1.0 - (1.0 - x).pow(2.4)) // easeOut 2.4 次幂爬升
                val jitter = 0.6 * (1.0 - x) * sin(t * 9.0)           // sin 抖动，越接近收敛越小
                (base + jitter).coerceIn(0.0, syncStopValue)
            }
            BootStage.GATE -> syncStopValue
            BootStage.CONFIRMED -> syncStopValue + (100.0 - syncStopValue) *
                (confirmT / BOOT_RAMP_DUR).coerceIn(0.0, 1.0)
            BootStage.TITLE -> 100.0
        }
        val flashAlpha = if (stage == BootStage.CONFIRMED) (exp(-confirmT * 5.0) * 0.5).toFloat() else 0f
        val clockCs = (t * 100).toInt()
        val clock = "%02d:%02d:%02d".format(
            Locale.US, clockCs / 6000, (clockCs / 100) % 60, clockCs % 100,
        )
        val internalPower = t >= BOOT_POWER
        val cautionFlash = t >= BOOT_ELECTRIC && t < BOOT_ELECTRIC_END && sin(t * 30.0) > 0
        // 字幕：确认后=最终台词 → 最近 cue → 待机（DSH gate 文案）
        val cue = BOOT_CUES.lastOrNull { it.t <= t }
        val confirmed = stage == BootStage.CONFIRMED || stage == BootStage.TITLE
        val subMain = when {
            confirmed -> finalJa ?: stringResource(R.string.boot_final)
            cue != null -> cue.ja
            else -> "接続待機"
        }
        val subSub = when {
            confirmed -> finalEn?.takeIf { it != (finalJa ?: "") }
            cue != null -> cue.en
            else -> "ENTRY PLUG — STANDBY"
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    // 长按 1.2s 跳过（松开回退），任一阶段可用
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        val t0 = System.nanoTime()
                        var skip = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val elapsed = (System.nanoTime() - t0) / 1_000_000f
                            skipProgress = (elapsed / 1200f).coerceAtMost(1f)
                            if (elapsed >= 1200f) {
                                skip = true
                                break
                            }
                            if (event.changes.all { !it.pressed }) break
                        }
                        skipProgress = 0f
                        if (skip) onDone()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // ── HUD 监视器主体 ──
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = fade.value }
                    .padding(horizontal = 18.dp),
            ) {
                Spacer(Modifier.height(52.dp))
                // 顶行：时钟 + 电源状态
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = clock,
                        color = accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = if (internalPower) stringResource(R.string.boot_power_internal)
                        else stringResource(R.string.boot_power_external),
                        color = if (internalPower) okGreen else marking,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (cautionFlash) {
                    Text(
                        text = "CAUTION",
                        color = dangerC,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 8.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (stage == BootStage.RUN && t < BOOT_SYNC_START) {
                    // ── 起动段：9 步清单（编号 + 台词 + 状态）──
                    Column(Modifier.weight(1f)) {
                        Spacer(Modifier.height(10.dp))
                        BOOT_CUES.forEachIndexed { i, c ->
                            val next = BOOT_CUES.getOrNull(i + 1)
                            val done = next != null && t >= next.t
                            val running = !done && t >= c.t
                            val statusColor = when {
                                done -> okGreen
                                running -> accent
                                else -> dim
                            }
                            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "%02d".format(Locale.US, i + 1),
                                    color = dim,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(end = 8.dp),
                                )
                                Text(
                                    text = c.ja,
                                    color = statusColor,
                                    fontSize = 12.sp,
                                    fontWeight = if (running) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = when {
                                        done -> "OK"
                                        running -> "RUN"
                                        else -> "—"
                                    },
                                    color = statusColor,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                } else {
                    // ── 同步段：同步率大字 + 三线波形 + 标签 ──
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.weight(1f),
                    ) {
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.boot_sync_rate),
                            color = dim,
                            fontSize = 12.sp,
                            letterSpacing = 6.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "%.1f%%".format(Locale.US, syncShown),
                            color = accent,
                            fontSize = 54.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.height(12.dp))
                        BootSyncWaveform(
                            t = t,
                            sync = syncShown,
                            accent = accent,
                            marking = marking,
                            okGreen = okGreen,
                            modifier = Modifier.fillMaxWidth().height(104.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.boot_wave_pilot),
                                color = accent, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = unitLabel,
                                color = marking, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = stringResource(R.string.boot_wave_harmonics) +
                                    " ±%.2f".format(Locale.US, (100.0 - syncShown) * 0.12),
                                color = okGreen, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                                textAlign = TextAlign.End,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                // ── 四路读数条 ──
                val plugFrac = (t / BOOT_LOCK_END).coerceIn(0.0, 1.0).toFloat()
                val lclF = ((t - BOOT_LCL_START) / (BOOT_LCL_END - BOOT_LCL_START)).coerceIn(0.0, 1.0)
                val lclPress = lclF * 0.42 + (if (t >= BOOT_ELECTRIC) 0.08 else 0.0)
                val a10u = ((t - 17.4) / 1.2)
                BootReadoutRow(
                    label = stringResource(R.string.boot_readout_plug),
                    value = "%.1f m".format(Locale.US, plugFrac * 4.8),
                    frac = plugFrac, barColor = accent, track = track,
                )
                BootReadoutRow(
                    label = stringResource(R.string.boot_readout_lcl),
                    value = "%.0f%%".format(Locale.US, lclF * 100),
                    frac = lclF.toFloat(), barColor = marking, track = track,
                )
                BootReadoutRow(
                    label = stringResource(R.string.boot_readout_press),
                    value = "%.2f MPa".format(Locale.US, lclPress),
                    frac = (lclPress / 0.5).coerceIn(0.0, 1.0).toFloat(), barColor = warnC, track = track,
                )
                val a10Color = when {
                    t < 17.4 -> dim
                    a10u < 1.0 -> marking
                    else -> okGreen
                }
                val a10Text = when {
                    t < 17.4 -> stringResource(R.string.boot_a10_offline)
                    a10u < 1.0 -> stringResource(R.string.boot_a10_linking, (a10u * 100).toInt())
                    else -> stringResource(R.string.boot_a10_nominal)
                }
                BootReadoutRow(
                    label = stringResource(R.string.boot_readout_a10),
                    value = a10Text,
                    frac = a10u.coerceIn(0.0, 1.0).toFloat(), barColor = a10Color, track = track,
                )
                Spacer(Modifier.height(10.dp))
                // ── 双语字幕（当前 cue / 最终台词 / 待机）──
                Text(
                    text = subMain,
                    color = accent,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                if (subSub != null && subSub != subMain) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = subSub,
                        color = dim,
                        fontSize = 10.sp,
                        letterSpacing = 2.sp,
                        textAlign = TextAlign.Center,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(Modifier.height(64.dp))
            }

            // ── 确认门（冻结面板 + CONFIRM）──
            if (stage == BootStage.GATE || stage == BootStage.CONFIRMED) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = if (stage == BootStage.GATE) gateIn.value else 1f }
                        .background(Color.Black.copy(alpha = 0.78f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .widthIn(max = 320.dp)
                            .border(1.5.dp, accent)
                            .background(Color.Black)
                            .padding(horizontal = 22.dp, vertical = 24.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.boot_gate_auth),
                            color = dim,
                            fontSize = 10.sp,
                            letterSpacing = 5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "%.1f%%".format(Locale.US, syncShown),
                            color = accent,
                            fontSize = 44.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.height(14.dp))
                        Box(Modifier.widthIn(max = 120.dp).height(2.dp).background(accent))
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = confirmJa ?: stringResource(R.string.boot_gate_confirm),
                            color = accent,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                        )
                        if (confirmEn != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = confirmEn,
                                color = dim,
                                fontSize = 10.sp,
                                letterSpacing = 2.sp,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Spacer(Modifier.height(18.dp))
                        Box(
                            modifier = Modifier
                                .clickable { stage = BootStage.CONFIRMED }
                                .background(accent)
                                .padding(horizontal = 30.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.boot_confirm),
                                color = Color.Black,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 4.sp,
                            )
                        }
                    }
                }
            }

            // ── 标题卡（确认后 2.2s 硬切入场）──
            if (stage == BootStage.TITLE) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = fade.value }
                        .background(Color.Black),
                    verticalArrangement = Arrangement.Center,
                ) {
                    markBmp?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier
                                .size(88.dp)
                                .padding(bottom = 14.dp),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    Text(
                        text = profile?.bootTitle ?: stringResource(R.string.boot_activate, themeName),
                        color = accent,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                    profile?.bootSubtitle?.let { sub ->
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = sub,
                            color = dim,
                            fontSize = 11.sp,
                            letterSpacing = 3.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Box(Modifier.widthIn(min = 120.dp).height(2.dp).background(accent))
                }
            }

            // ── 确认白闪（exp 衰减）──
            if (flashAlpha > 0f) {
                Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = flashAlpha)))
            }

            // 全程警示压边（EVA 监视器意象）：不随 fade 退场
            BootHazardStripe(
                accent.copy(alpha = 0.55f),
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 22.dp),
            )
            BootHazardStripe(
                accent.copy(alpha = 0.55f),
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 46.dp),
            )
            // 长按跳过进度条
            if (skipProgress > 0f) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 28.dp)
                        .fillMaxWidth(0.6f)
                        .height(3.dp)
                        .background(track),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(skipProgress)
                            .fillMaxHeight()
                            .background(accent),
                    )
                }
            }
            Text(
                text = stringResource(R.string.boot_skip_hint),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp),
            )
        }
    }
}

/** 开机动画警告斜纹条：黑底上等距 accent 斜块，充满宽度（modifier 可外定位压边）。 */
@Composable
private fun BootHazardStripe(accent: Color, modifier: Modifier = Modifier) {
    Canvas(
        modifier
            .fillMaxWidth(0.7f)
            .height(8.dp),
    ) {
        val band = 14.dp.toPx()
        val h = size.height
        var x = -h
        while (x < size.width + h) {
            drawPath(
                path = Path().apply {
                    moveTo(x, h)
                    lineTo(x + h, 0f)
                    lineTo(x + h + band, 0f)
                    lineTo(x + band, h)
                    close()
                },
                color = accent,
            )
            x += (h + band) * 2f
        }
    }
}

/** 同步率三线波形：PILOT / UNIT / HARMONICS 正弦波，振幅随同步率收敛（DSH monitor 意象）。 */
@Composable
private fun BootSyncWaveform(
    t: Double,
    sync: Double,
    accent: Color,
    marking: Color,
    okGreen: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val conv = (1.0 - sync / 100.0).coerceIn(0.0, 1.0)
        val harm = ((100.0 - sync) * 0.12).coerceAtLeast(0.05)
        fun wave(y0: Float, freq: Double, phase: Double, amp: Double, color: Color) {
            val path = Path()
            for (i in 0..96) {
                val fx = i / 96f
                val yy = y0 + amp * conv * sin(t * freq + phase + fx * 6.283) * (h * 0.16f)
                if (i == 0) path.moveTo(fx * w, yy.toFloat()) else path.lineTo(fx * w, yy.toFloat())
            }
            drawPath(path, color, style = Stroke(2.dp.toPx()))
        }
        wave(h * 0.22f, 7.0, 0.0, 1.0, accent)
        wave(h * 0.5f, 9.0, 1.7, 0.8, marking)
        wave(h * 0.78f, 11.0, 3.1, harm * 8.0, okGreen)
    }
}

/** 单路读数：左标签右数值 + 细进度条（HUD 监视器意象）。 */
@Composable
private fun BootReadoutRow(
    label: String,
    value: String,
    frac: Float,
    barColor: Color,
    track: Color,
) {
    Column(Modifier.padding(vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                color = Color.White.copy(alpha = 0.45f),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = value,
                color = barColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }
        Spacer(Modifier.height(3.dp))
        Box(Modifier.fillMaxWidth().height(3.dp).background(track)) {
            Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).fillMaxHeight().background(barColor))
        }
    }
}

/**
 * 开机动画程序化音效（2026-11-24 完整复刻 DSH cinema 音效层）：
 * 全部用 AudioTrack 静态缓冲现场合成（16-bit 单声道 PCM，零资产依赖）——
 * hum 常驻低鸣（循环缓冲，start 后全程在），其余一次性短音按 cue 触发。
 * 播放失败静默（音效是装饰，不阻塞动画）；stop 全量释放。
 */
internal class BootSfx {

    enum class Kind { CLANK, SERVO, LIQUID, ZAP, POWER_UP, BEEP, CHIRP, WHOOSH, SYNC_TONE, BOOM }

    private val sampleRate = 22050
    private val tracks = ArrayList<AudioTrack>()
    private var hum: AudioTrack? = null

    fun start() {
        if (hum != null) return
        runCatching {
            val pcm = render(HUM_MS) { t, _ ->
                val env = env(t, HUM_MS / 1000.0, a = 0.4, r = 0.4)
                (0.5 * sin(2 * Math.PI * 55 * t) + 0.3 * sin(2 * Math.PI * 110 * t) +
                    0.08 * (Math.random() * 2 - 1)) * env * 0.5
            }
            hum = newTrack(pcm, loop = true)
        }
    }

    fun fire(kind: Kind) {
        if (hum == null) return // 未启动（已跳过/已结束）不响
        runCatching {
            val pcm = when (kind) {
                // 金属撞击：噪声冲击 + 低频衰减正弦
                Kind.CLANK -> render(240) { t, _ ->
                    (0.55 * exp(-t * 28) * (Math.random() * 2 - 1) +
                        0.5 * exp(-t * 14) * sin(2 * Math.PI * 170 * t)) * env(t, 0.24, r = 0.15)
                }
                // 伺服机构：频率上扫
                Kind.SERVO -> render(260) { t, _ ->
                    val f0 = 380.0; val f1 = 920.0; val d = 0.26
                    0.4 * sin(2 * Math.PI * (f0 * t + (f1 - f0) / (2 * d) * t * t)) * env(t, d)
                }
                // 注水：噪声涌动 + 气泡调频
                Kind.LIQUID -> render(900) { t, _ ->
                    val e = env(t, 0.9, a = 0.15, r = 0.3)
                    (0.3 * (Math.random() * 2 - 1) * (0.5 + 0.5 * sin(t * 40)) +
                        0.25 * sin(2 * Math.PI * (280 + 60 * sin(t * 11)) * t)) * e
                }
                // 电击：高频下扫
                Kind.ZAP -> render(200) { t, _ ->
                    val f0 = 1900.0; val f1 = 180.0; val d = 0.2
                    0.45 * sin(2 * Math.PI * (f0 * t + (f1 - f0) / (2 * d) * t * t)) * env(t, d)
                }
                // 主电源：低频上扫 + 颤音
                Kind.POWER_UP -> render(900) { t, _ ->
                    val f0 = 110.0; val f1 = 520.0; val d = 0.9
                    val trem = 0.75 + 0.25 * sin(t * 30)
                    0.5 * sin(2 * Math.PI * (f0 * t + (f1 - f0) / (2 * d) * t * t)) * trem * env(t, d)
                }
                Kind.BEEP -> render(120) { t, _ ->
                    0.4 * sin(2 * Math.PI * 880 * t) * env(t, 0.12, a = 0.005, r = 0.03)
                }
                Kind.CHIRP -> render(180) { t, _ ->
                    val f0 = 1200.0; val f1 = 2400.0; val d = 0.18
                    0.35 * sin(2 * Math.PI * (f0 * t + (f1 - f0) / (2 * d) * t * t)) * env(t, d)
                }
                // 通气/线缆：白噪声呼吸包络
                Kind.WHOOSH -> render(600) { t, _ ->
                    0.35 * (Math.random() * 2 - 1) * sin(Math.PI * t / 0.6)
                }
                // 同步爬升：长音缓慢上扫
                Kind.SYNC_TONE -> render(4800) { t, _ ->
                    val f0 = 220.0; val f1 = 880.0; val d = 4.8
                    0.22 * sin(2 * Math.PI * (f0 * t + (f1 - f0) / (2 * d) * t * t)) *
                        env(t, d, a = 0.5, r = 0.8)
                }
                // 闷响：超低频衰减 + 冲击噪声
                Kind.BOOM -> render(700) { t, _ ->
                    (0.7 * exp(-t * 7) * sin(2 * Math.PI * 58 * t) +
                        0.2 * exp(-t * 20) * (Math.random() * 2 - 1)) * env(t, 0.7, r = 0.4)
                }
            }
            val tr = newTrack(pcm, loop = false)
            tracks.add(tr)
            if (tracks.size > 24) tracks.removeAt(0).release()
        }
    }

    fun stop() {
        runCatching { hum?.pause(); hum?.release() }
        hum = null
        tracks.forEach { runCatching { it.release() } }
        tracks.clear()
    }

    private fun newTrack(pcm: ByteArray, loop: Boolean): AudioTrack {
        val tr = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size)
            .build()
        tr.write(pcm, 0, pcm.size)
        if (loop) tr.setLoopPoints(0, pcm.size / 2, -1)
        tr.play()
        return tr
    }

    /** 生成 ms 毫秒 16-bit 小端 PCM，gen(t 秒) 返回 [-1,1] 采样。 */
    private inline fun render(ms: Int, gen: (t: Double, i: Int) -> Double): ByteArray {
        val n = sampleRate * ms / 1000
        val buf = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(n) { i ->
            val t = i.toDouble() / sampleRate
            buf.putShort((gen(t, i).coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort())
        }
        return buf.array()
    }

    /** 攻击/释放包络（秒）：前 a 秒线性起、后 r 秒线性落。 */
    private fun env(t: Double, dur: Double, a: Double = 0.01, r: Double = 0.08): Double = when {
        t < a -> t / a
        t > dur - r -> ((dur - t) / r).coerceIn(0.0, 1.0)
        else -> 1.0
    }

    private companion object {
        const val HUM_MS = 2000
    }
}
