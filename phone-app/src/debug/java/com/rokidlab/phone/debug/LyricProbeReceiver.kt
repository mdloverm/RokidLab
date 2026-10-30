package com.rokidlab.phone.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.app.LabApplication
import org.json.JSONObject

/**
 * 眼镜端「双行 / 整首滚动歌词」能力的最小验证探针（仅 debug 构建存在，
 * 注册见 src/debug/AndroidManifest.xml，release 包不含）。
 *
 * ```
 * adb shell am broadcast -a com.rokidlab.phone.debug.LYRIC_PROBE
 * adb shell am broadcast -a com.rokidlab.phone.debug.LYRIC_PROBE --es mode gate
 * adb shell am broadcast -a com.rokidlab.phone.debug.LYRIC_PROBE --es mode lyrics
 * ```
 *
 * ## 为什么要发两条消息（顺序不能反）
 *
 * 反编译眼镜端 `PhoneA2dpManager` 得到的真实数据契约（2026-10-28 取证）：
 *
 * 1. `cmd="Music"`, `caps[0]="Music_QPlayState"`, `caps[1]={"auth_status":0,"play_status":1}`
 *    → 眼镜端把两值写进实例字段（**注意 auth 语义是反的**，见下），
 *      并立刻回调 `toLauncherQQMusicPlayStatus()` 向 Launcher 下发 `{"status":...,"playStatus":...}`
 *      —— 这一步只开门禁，不带歌词。
 * 2. `cmd="Music"`, `caps[0]="Music_FullLyrics"`, `caps[1]={"text":"<LRC 原文>",...}`
 *    → 眼镜端读上面那两个字段**重新组装** `{"lyrics":"<caps[1] 原文>","status":isAuthQQMusic,
 *      "playStatus":isPlayQQMusic}` 再转给 Launcher。
 *
 * 因为第 2 步的 `status`/`playStatus` 直接取自第 1 步写入的字段，**顺序反了就是 false/false**，
 * Launcher 的 `isQqMusicMode()` 不成立，歌词会被丢进「只显示歌名 - 歌手」的普通分支。
 *
 * ## 两步的字段换算（反编译字节码原文，2026-10-28 实测确认）
 *
 * ```
 * isAuthQQMusic = (auth_status == 0)     // ⚠️ 反直觉：0 才是「已授权」
 * isPlayQQMusic = (play_status == 1)
 * ```
 *
 * 首轮探针发 `auth_status=1` 时眼镜端 Launcher 收到 `{"status":false,"playStatus":true}`，
 * 门禁未开（`isQqMusicMode()` 不成立），歌词被丢弃 —— 故默认值定为 `0 / 1`。
 *
 * ## 眼镜端后续链路（用于对照日志）
 *
 * ```
 * PhoneA2dpManager.received → ServerToLauncherUtils.sendMusicLyricsInfo
 *   → cmd_bluetooth_music_lyrics → Launcher AssistManager
 *   → MusicStatusManager.parseServerMusicLyrics
 *       status     → isSingingAuthMode   (=true)
 *       playStatus → isSingingPlayMode   (=true)  ⇒ isQqMusicMode()==true
 *       lyrics     → 二次解析取 "text" → parseLrc → setMLyricList
 *   → LyricViewHolder.renderQqLyric(当前行, 下一行) / MusicPageActivity.showQQLyrics
 * ```
 *
 * ## 判定成功的关键日志（眼镜端 logcat）
 *
 * - `PhoneA2dpManager: resolveData  jsonObject: {...}`  ← 说明 Caps 到达并解析成功
 * - `MusicStatusManager: parseServerMusicLyrics lyrics ->: ...` ← 说明转发到 Launcher
 * - `MusicStatusManager: parseServerMusicLyrics lyricsInfo -> ...` ← 说明拿到歌词体
 * - `BaseViewHolder: qq lyric current=... next=...` ← **决定性**：双行渲染已生效
 *
 * ⚠️ 本类只做验证，不改任何生产逻辑；通过 AVRCP 推送歌词的
 * [com.rokidlab.phone.platform.AvrcpLyricBridge] 保持原状（它负责歌名/歌手/播放态）。
 */
class LyricProbeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? LabApplication ?: run {
            Log.w(TAG, "application is not LabApplication")
            return
        }
        val session = runCatching { app.cxrL }.getOrNull() ?: run {
            Log.w(TAG, "cxrL session not initialized yet (先确保 Lab 与眼镜已连上)")
            return
        }
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_ALL
        val lrc = intent.getStringExtra(EXTRA_LRC) ?: DEFAULT_LRC
        // 门禁两值可覆盖（默认 0/1 = 放行，见下方 auth_status 语义说明）
        val authStatus = intent.getStringExtra(EXTRA_AUTH)?.toIntOrNull() ?: AUTH_OK
        val playStatus = intent.getStringExtra(EXTRA_PLAY)?.toIntOrNull() ?: PLAY_OK

        // onReceive 在主线程：真发与等待都挪到后台，避免 ANR
        Thread({
            sendProbe(session, mode, lrc, authStatus, playStatus)
        }, "lyric-probe").start()
    }

    private fun sendProbe(
        session: com.rokidlab.phone.glasses.CxrLHiRokidSession,
        mode: String,
        lrc: String,
        authStatus: Int,
        playStatus: Int,
    ) {
        val link = session.cxrLink ?: run {
            Log.w(TAG, "cxrLink is null（CXR 链路未建立，先确认眼镜在线）")
            return
        }
        Log.i(TAG, "probe start: mode=$mode lrcLines=${lrc.count { it == '\n' } + 1}")

        // ── 第 1 步：开门禁（auth_status / play_status） ──
        if (mode == MODE_ALL || mode == MODE_GATE) {
            val gate = JSONObject()
                .put("auth_status", authStatus)
                .put("play_status", playStatus)
                .toString()
            val r = sendGate(session, link, gate)
            Log.i(TAG, "step1 Music_QPlayState -> sendCustomCmd=$r (auth=$authStatus play=$playStatus)")
            // 给眼镜端处理留出时间；两步之间必须有序
            Thread.sleep(GAP_MS)
        }

        // ── 第 2 步：下发整首歌词 ──
        if (mode == MODE_ALL || mode == MODE_LYRICS) {
            // caps[1] 会被眼镜端原样当作 "lyrics" 字段转给 Launcher，
            // Launcher 再从中取 "text" 走 parseLrc —— 所以这里必须是含 text 的 JSON。
            val lyrics = JSONObject()
                .put("text", lrc)
                .put("startTime", 0)
                .put("totalTime", estimateTotalMs(lrc))
                .toString()
            val r = sendLyrics(session, link, lyrics)
            Log.i(TAG, "step2 Music_FullLyrics -> sendCustomCmd=$r (0=已受理)")
        }

        Log.i(TAG, "probe done; 眼镜端看 logcat: resolveData jsonObject / qq lyric current=")
    }

    /** 发 [CMD_GATE] 分支：只设 isAuthQQMusic / isPlayQQMusic 两个字段。 */
    private fun sendGate(
        session: com.rokidlab.phone.glasses.CxrLHiRokidSession,
        link: com.rokid.cxr.link.CXRLink,
        json: String,
    ): Int {
        val caps = Caps()
        caps.write(KIND_GATE)
        caps.write(json)
        return runCatching { session.rawSendCustomCmd(link, CHANNEL, caps) }
            .onFailure { Log.e(TAG, "sendGate failed: ${it.message}", it) }
            .getOrDefault(Int.MIN_VALUE)
    }

    /** 发 [KIND_LYRICS] 分支：整首 LRC 文本，眼镜端 parseLrc 后逐行滚动。 */
    private fun sendLyrics(
        session: com.rokidlab.phone.glasses.CxrLHiRokidSession,
        link: com.rokid.cxr.link.CXRLink,
        json: String,
    ): Int {
        val caps = Caps()
        caps.write(KIND_LYRICS)
        caps.write(json)
        return runCatching { session.rawSendCustomCmd(link, CHANNEL, caps) }
            .onFailure { Log.e(TAG, "sendLyrics failed: ${it.message}", it) }
            .getOrDefault(Int.MIN_VALUE)
    }

    /** 按 LRC 最后一行时间戳估总时长（+5s 收尾），供眼镜端算滚动比例用。 */
    private fun estimateTotalMs(lrc: String): Long {
        val last = lrc.lineSequence()
            .mapNotNull { LRC_TIME.find(it)?.groupValues?.getOrNull(1) }
            .lastOrNull() ?: return 180_000L
        val parts = last.split(':')
        val min = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val sec = parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0
        return ((min * 60 + sec) * 1000).toLong() + 5_000L
    }

    private companion object {
        const val TAG = "LyricProbe"

        /** CXR 通道名（眼镜端 CmdRegistry 按此路由到 PhoneA2dpManager）。 */
        const val CHANNEL = "Music"

        /** 分支 1：设门禁字段（不直接显示）。 */
        const val KIND_GATE = "Music_QPlayState"

        /** 分支 2：整首 LRC → 逐行滚动 / 双行高亮。 */
        const val KIND_LYRICS = "Music_FullLyrics"

        const val EXTRA_MODE = "mode"
        const val EXTRA_LRC = "lrc"
        const val EXTRA_AUTH = "auth"
        const val EXTRA_PLAY = "play"
        const val MODE_ALL = "all"
        const val MODE_GATE = "gate"
        const val MODE_LYRICS = "lyrics"

        /** `auth_status` 放行值：**0 = 已授权**（字节码 `isAuthQQMusic = (auth_status == 0)`）。 */
        const val AUTH_OK = 0

        /** `play_status` 放行值：1 = 正在播放。 */
        const val PLAY_OK = 1

        /** 两条消息之间的间隔：眼镜端第 1 步要先把字段写进单例再回调 Launcher。 */
        const val GAP_MS = 400L

        val LRC_TIME = Regex("""\[(\d{1,2}:\d{1,2}(?:\.\d+)?)]""")

        /**
         * 默认探针歌词：6 行、每 3 秒一句。
         *
         * 用连续编号 + 显眼差异，便于一眼确认「当前行 / 下一行」是否正确滚动，
         * 而不是只看到一句静止文本。
         */
        const val DEFAULT_LRC = "[00:00.00]探针第一句 当前行\n" +
            "[00:03.00]探针第二句 下一行\n" +
            "[00:06.00]探针第三句 下下行\n" +
            "[00:09.00]探针第四句\n" +
            "[00:12.00]探针第五句\n" +
            "[00:15.00]探针第六句 结束"
    }
}
