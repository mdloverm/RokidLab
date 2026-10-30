package com.rokidlab.phone.glasses

import android.util.Log
import com.rokidlab.phone.ai.KuwoMusicApi
import com.rokidlab.phone.ai.MusicPlayerController
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 歌词逐字数据流（2026-10-29，HUD 数据面 A 路线）：把正在播放歌曲的歌词拉平成一条
 * 全局字符流，按 250ms tick 把「滚动窗口 8 个字」推进 HUD 数据键 ——
 * `ext.lc0`=最新字 … `ext.lc7`=最老字（[HudDataHub.updateLyricSlot]）。
 *
 * 特效本体（位置随机/槽位排布/淡出）由 agent 主题负责：主题把 8 个 text 元素分别
 * `bind:{key:"ext.lcN", as:"text", fadeMs:…}`，配合键值变化锚点即得
 * 「新字进、老字淡出」的真·歌词逐字特效。本类只负责数据面：字的内容跟播放进度走
 * （行内按时间均分推进、跳过空白字符，见 [LyricCursor]）。
 *
 * 生命周期：App 级 [attach] 一次（LabApplication，与 HudDataHub.attach 同点），常驻
 * tick —— 空闲分支只读两个 volatile 字段，开销可忽略；暂停/停止推一次全空槽清屏
 * （update 同值幂等，不产生下行包）。
 *
 * 取舍记账：lc0~lc7 是系统预留键，不占 updateExt 的 MAX_EXT_KEYS 模型名额
 * （HudDataHub 已排除）；HUD 场景未绑这些键时数据静默躺在 dataMap（8×≤20 字符）。
 * 250ms tick 与手机端 400ms 合并节流叠加后，下行峰值 ≈2.5 包/秒（蓝牙串行纪律内）。
 */
object LyricHudFeed {
    private const val TAG = "LyricHudFeed"

    /** tick 周期：与 agent 摸底的 HUD 特效节拍一致（250ms） */
    private const val TICK_MS = 250L

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lyric-hud-feed").apply { isDaemon = true }
    }
    private val started = AtomicBoolean(false)

    /** 空闲清屏只做一次的标记（仅 tick 线程读写） */
    private var idleCleared = false

    /** music_pos 推送节拍计数（仅 tick 线程读写；8 拍 = 2s 节流，进度 0-100 档 2s 一推足够平滑） */
    private var posTick = 0

    /** 拉平缓存（仅 tick 线程读写）：歌词列表引用没换就不重建（换歌才重算一次） */
    private var cacheSrc: List<KuwoMusicApi.LyricLine>? = null
    private var cacheFlat: LyricCursor.Flat? = null

    /** App 级注册一次（LabApplication，与 HudDataHub.attach 同点） */
    fun attach() {
        if (started.compareAndSet(false, true)) {
            // scheduleWithFixedDelay 遇未捕获异常会静默停摆 —— tick 必须 runCatching 包住
            executor.scheduleWithFixedDelay(
                { runCatching { tick() }.onFailure { Log.w(TAG, "tick failed: ${it.message}") } },
                TICK_MS, TICK_MS, TimeUnit.MILLISECONDS,
            )
            Log.i(TAG, "lyric hud feed started (${TICK_MS}ms tick)")
        }
    }

    internal fun tick() {
        val playing = MusicPlayerController.isPlaying()
        val lyrics = MusicPlayerController.currentLyrics
        if (!playing || lyrics.isEmpty()) {
            if (!idleCleared) {
                for (i in 0 until HudDataHub.LYRIC_SLOTS) HudDataHub.updateLyricSlot(i, "")
                HudDataHub.updateMusicPos("")
                idleCleared = true
            }
            return
        }
        idleCleared = false
        var flat = cacheFlat
        if (flat == null || cacheSrc !== lyrics) {
            flat = LyricCursor.flatten(lyrics.map { it.timeMs to it.text })
            cacheSrc = lyrics
            cacheFlat = flat
        }
        val cursor = LyricCursor.cursorAt(flat, MusicPlayerController.currentPositionMs)
        val window = LyricCursor.window(flat, cursor, HudDataHub.LYRIC_SLOTS)
        for (i in window.indices) HudDataHub.updateLyricSlot(i, window[i])
        // music_pos（2026-10-30）：播放进度 0-100，2s 节流（进度环/条 as=sweep/bind.max=100 直接绑）
        if (++posTick >= 8) {
            posTick = 0
            val dur = MusicPlayerController.currentDurationMs
            if (dur > 0) {
                HudDataHub.updateMusicPos(
                    ((MusicPlayerController.currentPositionMs * 100 / dur).coerceIn(0, 100)).toString(),
                )
            }
        }
    }
}

/**
 * 歌词逐字游标（纯函数，JVM 单测共用；不依赖任何 Android 类型）：
 * 把「行级时间戳歌词」拉平成一条连续字符流（跳过空白、跨行无缝、按时间排序），
 * 再按播放进度定位全局字符游标 —— 窗口函数从游标往回取 N 个字即滚动窗口。
 */
object LyricCursor {
    /** 最后一行没有下一行时间戳可比时按此时长走字（ms，≈一句 5 秒的均值） */
    const val LAST_LINE_FALLBACK_MS = 5_000L

    /**
     * 拉平结果：[chars] = 去空白后的全局字符流（每个元素 = 一个字，按码点切，
     * 不会劈开 surrogate pair）；[lines] = 每行在流中的区间与时间窗。
     */
    class Flat(val chars: List<String>, val lines: List<Line>) {
        /** startMs = 行开始；durMs = 行时间窗（走字速度 = charCount/durMs）；firstIdx = 行首在 chars 的下标 */
        data class Line(val startMs: Long, val durMs: Long, val firstIdx: Int, val charCount: Int)
    }

    /** 拉平：[lines] = (timeMs, text) 列表（乱序会先按时间稳定排序） */
    fun flatten(lines: List<Pair<Long, String>>): Flat {
        val sorted = lines.sortedBy { it.first }
        val chars = ArrayList<String>(256)
        val out = ArrayList<Flat.Line>(sorted.size)
        for ((i, l) in sorted.withIndex()) {
            val firstIdx = chars.size
            val text = l.second
            var idx = 0
            while (idx < text.length) {
                val cp = text.codePointAt(idx)
                idx += Character.charCount(cp)
                if (Character.isWhitespace(cp)) continue
                chars.add(String(Character.toChars(cp)))
            }
            val startMs = l.first
            val nextMs = sorted.getOrNull(i + 1)?.first
            val durMs = if (nextMs != null && nextMs > startMs) nextMs - startMs else LAST_LINE_FALLBACK_MS
            out.add(Flat.Line(startMs, durMs, firstIdx, chars.size - firstIdx))
        }
        return Flat(chars, out)
    }

    /**
     * [posMs] 时刻的全局字符游标（= 当前应高亮的字在 chars 的下标；首行前 = -1）。
     * 行内按时间均分推进（LRC 无逐字时间戳，均分是唯一无外部依赖的近似）；
     * 行间空窗/超出行窗钳到行尾最后一个字（间奏不空窗，窗口保持末句尾部）。
     */
    fun cursorAt(flat: Flat, posMs: Long): Int {
        var cur: Flat.Line? = null
        for (l in flat.lines) {
            if (posMs >= l.startMs) cur = l else break
        }
        val line = cur ?: return -1
        if (line.charCount <= 0) return line.firstIdx - 1
        val progress = ((posMs - line.startMs).toDouble() / line.durMs).coerceIn(0.0, 1.0)
        val within = (progress * line.charCount).toInt().coerceIn(0, line.charCount - 1)
        return line.firstIdx + within
    }

    /** 滚动窗口：out[0]=游标字（最新）… out[slots-1]=往回第 slots 个字（越界=""） */
    fun window(flat: Flat, cursor: Int, slots: Int): List<String> {
        val out = ArrayList<String>(slots)
        for (i in 0 until slots) {
            val idx = cursor - i
            out.add(if (idx >= 0 && idx < flat.chars.size) flat.chars[idx] else "")
        }
        return out
    }
}
