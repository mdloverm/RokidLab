package com.rokidlab.phone.glasses

import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.pow

/**
 * 数字人口型数据面（2026-11-19）：把「正在播报的语音」变成 HUD bind 键 `mouth`
 * （口型开合度 0-100），供 HUD 场景的矢量嘴部元素 `expr` 引用（`ry:"expr:1+v/12"`），
 * 实现「代码人」说话时嘴随语音张合的能量级口型。
 *
 * 两条语音链路两种供数方式：
 *  - 云萌音色（PCM 在手机端内存里完整存在）：[MouthEnvelope.fromPcm] 预计算振幅包络，
 *    tick 按播放头（AudioTrack playbackHeadPosition）查表 —— 真·音画同步；
 *  - 眼镜端离线 TTS（手机只有文本）：[MouthEnvelope.synthetic] 按音节节奏生成伪包络
 *    （音节 ~180ms 鼓包、标点停顿），观感可信但非逐帧精确。
 *
 * 生命周期：**自_expire_**——包络时长走完自动 stop 清零，语音入口只需一行 start；
 * 打断路径（stopSpeak/VoiceBroadcast.cancel）显式 [stop] 立即闭嘴。
 *
 * 发包节奏：33ms tick 读包络，变化 ≥3 或「开口/闭口瞬间」才发，最小间隔 80ms
 * （≈12 包/秒），经 [HudDataHub.updateMouth] 快车道直发（绕过 400ms 合并节流）。
 */
object MouthHudFeed {
    private const val TAG = "MouthHudFeed"

    /** tick 周期 ≈30Hz：与包络窗宽（32ms）同量级，查表不跳档 */
    private const val TICK_MS = 33L

    /** 最小发包间隔（ms）：~12 包/秒，眼镜端逐包重绘够顺滑、CX 链路无压力 */
    private const val MIN_SEND_INTERVAL_MS = 80L

    /** 发送变化阈值：开合度差 ≥3 才发包（同值/微抖不动） */
    private const val SEND_DELTA = 3

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mouth-hud-feed").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private var future: ScheduledFuture<*>? = null

    /** 当前包络与时间基准（仅 executor 线程读写；start/stop 已串行在同一线程） */
    private var env: FloatArray = FloatArray(0)
    private var windowMs: Int = MouthEnvelope.WINDOW_MS
    private var startAt: Long = 0L
    private var headProvider: (() -> Long)? = null
    private var durationMs: Long = 0L

    @Volatile private var lastSent = -1
    @Volatile private var lastSendAt = 0L

    /**
     * 云萌 PCM 链路：预计算振幅包络，按 [headPositionMs]（播放头 ms）查表推 mouth。
     * 在播放线程调用（AudioTrack 已 build）；provider 读 playbackHeadPosition。
     */
    fun startPcm(pcm: ByteArray, headPositionMs: () -> Long) {
        startInternal(MouthEnvelope.fromPcm(pcm), MouthEnvelope.WINDOW_MS, headPositionMs)
    }

    /**
     * 眼镜端离线 TTS 链路：手机只有文本，按音节节奏生成伪包络播 [durationMs]。
     * [durationMs] 由调用方估算（≈字数×220ms+500ms 缓冲）；实际播完早于此也不影响
     * ——包络走完自动 stop，迟到只是多动几百毫秒（眼镜端 TTS 时长本就不可知）。
     */
    fun startSynthetic(text: String, durationMs: Long) {
        startInternal(MouthEnvelope.synthetic(text, durationMs), MouthEnvelope.WINDOW_MS, null)
    }

    /** 立即闭嘴并停 tick（打断/播完路径；幂等） */
    fun stop() {
        future?.cancel(false)
        future = null
        running.set(false)
        lastSent = -1
        if (env.isNotEmpty()) {
            env = FloatArray(0)
            runCatching { HudDataHub.updateMouth("") }
        }
    }

    private fun startInternal(envelope: FloatArray, winMs: Int, head: (() -> Long)?) {
        // scheduleWithFixedDelay 遇未捕获异常会静默停摆 —— tick 必须 runCatching 包住
        if (envelope.isEmpty()) return
        synchronized(this) {
            env = envelope
            windowMs = winMs
            headProvider = head
            startAt = SystemClockCompat.elapsedRealtime()
            durationMs = envelope.size.toLong() * winMs
        }
        lastSent = -1
        if (running.compareAndSet(false, true)) {
            future = executor.scheduleWithFixedDelay(
                { runCatching { tick() }.onFailure { Log.w(TAG, "tick failed: ${it.message}") } },
                TICK_MS, TICK_MS, TimeUnit.MILLISECONDS,
            )
        }
    }

    internal fun tick() {
        if (!running.get()) return
        val (e, win, head, startedAt, dur) = synchronized(this) {
            Tx(env, windowMs, headProvider, startAt, durationMs)
        }
        if (e.isEmpty()) return
        val pos = head?.invoke() ?: (SystemClockCompat.elapsedRealtime() - startedAt)
        if (pos >= dur) {
            stop() // 包络走完：自动闭嘴（含 updateMouth("")）
            return
        }
        val v = MouthEnvelope.sampleAt(e, pos, win)
        val now = SystemClockCompat.elapsedRealtime()
        val boundary = (v == 0) != (lastSent == 0) // 开口/闭口瞬间必发（阈值卡住的边界值也要过）
        if (v == lastSent || (!boundary && abs(v - lastSent) < SEND_DELTA)) return
        if (now - lastSendAt < MIN_SEND_INTERVAL_MS) return
        lastSent = v
        lastSendAt = now
        HudDataHub.updateMouth(v.toString())
    }

    private data class Tx(
        val env: FloatArray,
        val windowMs: Int,
        val head: (() -> Long)?,
        val startAt: Long,
        val durationMs: Long,
    )
}

/** SystemClock.elapsedRealtime 的可测替身（JVM 单测注入假时钟） */
internal object SystemClockCompat {
    @Volatile var nowMs: (() -> Long)? = null
    fun elapsedRealtime(): Long = nowMs?.invoke() ?: android.os.SystemClock.elapsedRealtime()
}

/**
 * 口型包络（纯函数，JVM 单测共用；不依赖任何 Android 类型）：
 * 时间轴按 [WINDOW_MS] 窗离散化，每个窗一个开合度 0.0–1.0。
 */
object MouthEnvelope {
    /** 包络窗宽 ms：32ms ≈ 30Hz，口型动画的最低平滑档 */
    const val WINDOW_MS = 32

    /** 16bit PCM 振幅→开合度：噪声地板/响度天花板（16k 语音短窗 RMS 经验值） */
    private const val RMS_FLOOR = 250f
    private const val RMS_CEIL = 8000f

    /** gamma <1 提亮低幅段：轻声字也要张嘴（纯线性会「只在大声时动」） */
    private const val GAMMA = 0.6f

    /** 静音平滑窗（移动平均）：去 RMS 窗间硬跳 */
    private const val SMOOTH = 3

    /** 合成音节节奏：一个音节鼓包时长 / 鼓包内起音占比 / 收音占比 */
    private const val SYLLABLE_MS = 180
    private const val ATTACK_FRAC = 0.25f
    private const val RELEASE_FRAC = 0.30f
    /** 标点停顿 */
    private const val PAUSE_MS = 140

    /**
     * PCM（16bit 小端，16k mono）→ 振幅包络。静音段=0，响段趋近 1。
     * 尾部不足一窗的余数忽略（播放头最多走到最后完整窗）。
     */
    fun fromPcm(pcm: ByteArray, windowMs: Int = WINDOW_MS, sampleRate: Int = 16000): FloatArray {
        val samplesPerWin = sampleRate * windowMs / 1000
        if (samplesPerWin <= 0 || pcm.size < 2) return FloatArray(0)
        val nWin = pcm.size / 2 / samplesPerWin
        if (nWin <= 0) return FloatArray(0)
        val raw = FloatArray(nWin)
        var off = 0
        for (w in 0 until nWin) {
            var sum = 0.0
            repeat(samplesPerWin) {
                val lo = pcm[off].toInt() and 0xFF
                val hi = pcm[off + 1].toInt()
                val s = (hi shl 8) or lo // 小端 16bit
                sum += s.toDouble() * s
                off += 2
            }
            val rms = kotlin.math.sqrt(sum / samplesPerWin).toFloat()
            raw[w] = normalize(rms)
        }
        return smooth(raw)
    }

    /**
     * 文本伪包络（眼镜端 TTS：手机无 PCM）：按音节节奏铺鼓包，标点铺停顿。
     * [durationMs] = 预估播报时长（超出部分补 0）；文本耗尽后补 0 到时长尾。
     */
    fun synthetic(text: String, durationMs: Long, windowMs: Int = WINDOW_MS): FloatArray {
        if (durationMs <= 0) return FloatArray(0)
        val nWin = ((durationMs + windowMs - 1) / windowMs).toInt().coerceAtLeast(1)
        val raw = FloatArray(nWin)
        var t = 0L
        var seed = 0x9E3779B9L
        for (ch in text) {
            if (t >= durationMs) break
            val isPause = ch in "，。？！、,.!?;；：:…—\"\"''（）()[]{}"
            val isSpeak = !isPause && !ch.isWhitespace()
            when {
                isPause -> t += PAUSE_MS
                isSpeak -> {
                    // 字符码点驱动的伪随机峰值（确定性：同文本同包络，测试可复现）
                    seed = seed * 31 + ch.code
                    val peak = 0.55f + ((seed ushr 16) and 0xFF) / 255f * 0.45f
                    val end = minOf(t + SYLLABLE_MS, durationMs)
                    fillHump(raw, t, end, windowMs, peak)
                    t = end
                }
                else -> t += windowMs.toLong() // 空白：静一小窗
            }
        }
        return smooth(raw)
    }

    /** 鼓包：起音-稳态-收音，铺进 [from,to) 区间的窗 */
    private fun fillHump(raw: FloatArray, fromMs: Long, toMs: Long, windowMs: Int, peak: Float) {
        val dur = (toMs - fromMs).coerceAtLeast(1)
        var w = (fromMs / windowMs).toInt()
        while (w < raw.size) {
            val winStart = w.toLong() * windowMs
            if (winStart >= toMs) break
            val u = ((winStart + windowMs / 2 - fromMs).toFloat() / dur).coerceIn(0f, 1f)
            val shape = when {
                u < ATTACK_FRAC -> u / ATTACK_FRAC
                u > 1f - RELEASE_FRAC -> (1f - u) / RELEASE_FRAC
                else -> 1f
            }
            raw[w] = maxOf(raw[w], peak * shape)
            w++
        }
    }

    /** RMS → 开合度：地板/天花板钳位 + gamma 提亮 */
    private fun normalize(rms: Float): Float {
        if (rms <= RMS_FLOOR) return 0f
        val v = ((rms - RMS_FLOOR) / (RMS_CEIL - RMS_FLOOR)).coerceIn(0f, 1f)
        return v.pow(GAMMA)
    }

    /** 移动平均平滑（窗 [SMOOTH]）：RMS 窗间硬跳 → 口型不抽搐 */
    private fun smooth(raw: FloatArray): FloatArray {
        if (raw.size < SMOOTH) return raw
        val out = FloatArray(raw.size)
        for (i in raw.indices) {
            var sum = 0f
            var n = 0
            for (d in 0 until SMOOTH) {
                val j = i - d
                if (j >= 0) { sum += raw[j]; n++ }
            }
            out[i] = sum / n
        }
        return out
    }

    /** 播放头位置 → 开合度 0-100（越界=0：播完/未开始都是闭嘴） */
    fun sampleAt(env: FloatArray, posMs: Long, windowMs: Int = WINDOW_MS): Int {
        if (env.isEmpty() || posMs < 0) return 0
        val idx = (posMs / windowMs).toInt()
        if (idx >= env.size) return 0
        return (env[idx] * 100 + 0.5f).toInt().coerceIn(0, 100)
    }

    /** 包络时长 ms（startSynthetic 的默认时长推手） */
    fun durationMs(env: FloatArray, windowMs: Int = WINDOW_MS): Long = env.size.toLong() * windowMs

    /** 语音时长估算（眼镜端 TTS 链路：≈220ms/字 + 500ms 缓冲，钳 1–60s） */
    fun estimateDurationMs(text: String): Long =
        (text.length * 220L + 500L).coerceIn(1000L, 60_000L)
}
