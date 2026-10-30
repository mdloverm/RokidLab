package com.rokidlab.phone.platform

import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import com.rokidlab.phone.ai.KuwoMusicApi
import org.json.JSONObject

/**
 * L0 platform/CxrLyricBridge —— 眼镜端**整首歌词 / 下一句**的 CXR 私有通道。
 *
 * ## 为什么需要它（2026-10-28 反编译 + 真机实测结论）
 *
 * 眼镜端有**两条互不相通**的歌词通道：
 *
 * | 通道 | 歌词源 | 内容 | 有下一句吗 |
 * |---|---|---|---|
 * | 蓝牙 AVRCP（[AvrcpLyricBridge]） | 每 tick 的 `METADATA_KEY_TITLE` 累积 | 容量 6 的**历史滑动窗口** | ❌ **结构上不可能** |
 * | CXR 私有协议（本类） | `Music_FullLyrics` 携带的整首 LRC | 完整整首 | ✅ |
 *
 * AVRCP 那条路是**播放历史**：眼镜端 `PhoneA2dpManager.saveMusicInfo` 的字节码是
 * ```java
 * if (lyricArray.size() > 5) lyricArray.remove(0);   // 淘汰最早一句
 * lyricArray.add(currentTitle);                      // 追加当前行
 * ```
 * 数组恒为 `[当前行-5 … 当前行]`，**永远不会包含未来行**。用户看到的
 * "只显示播放过的和当前的"就是这段代码的直接结果，手机侧无论怎么改都绕不过去。
 *
 * 要让眼镜显示"下一句"，唯一办法是把**整首 LRC** 经 CXR 通道送进去，
 * 由眼镜端 `MusicStatusManager.parseLrc` 解析成带时间戳的 `mMLyricList`，
 * 再由 `LyricViewHolder.renderQqLyric(当前行, 下一行)` 渲染。
 *
 * ## 两步发送（顺序不可反）
 *
 * ```
 * ① cmd="Music" caps[0]="Music_QPlayState" caps[1]={"auth_status":0,"play_status":1}
 * ② cmd="Music" caps[0]="Music_FullLyrics" caps[1]={"text":"<LRC>","startTime":..,"totalTime":..}
 * ```
 *
 * ⚠️ **`auth_status` 语义是反的**（眼镜端字节码 `isAuthQQMusic = (auth_status == 0)`）：
 * `0` = 已授权，`1` = 未授权。发错就门禁不开、歌词被丢弃，且没有任何报错。
 *
 * 第 ② 步的 `status` / `playStatus` 由眼镜端从第 ① 步写入的实例字段回读后重组，
 * 所以**必须先 ① 后 ②**；顺序反了就是 `false/false`。
 *
 * ## 代价（用户已确认接受）
 *
 * 门禁打开后眼镜进 `isQqMusicMode()`：
 *  - 播放来源标签由「蓝牙音乐」变为「QQ音乐」
 *  - 桌面中央小卡由「单行歌词 - 歌手」变为整首滚动列表
 *
 * 停止播放时必须 [closeGate] 复位，否则标签会一直停在「QQ音乐」。
 *
 * ## 与 AVRCP 的关系（**不要关掉 AVRCP**）
 *
 * 两条通道各司其职，缺一不可：
 *  - AVRCP 继续推 `PlaybackState.position`（滚动靠它推进）、title/artist/album/时长
 *  - CXR 只负责"歌词列表内容"
 *
 * 关掉 AVRCP 的 position 更新会导致眼镜端无法推进播放进度，歌词同样不滚。
 *
 * ## 实测记录（2026-10-28 真机）
 *
 * - 门禁 + 整首 LRC 下发后，音乐页可显示"当前行 + 后续多行"，6 句 LRC 同时可见
 * - 发送需带组件名：`am broadcast -n <pkg>/.debug.LyricProbeReceiver -a ...`（Android 8+
 *   manifest 静态接收器不收隐式广播；这是调试探针的坑，不影响本类）
 */
object CxrLyricBridge {
    private const val TAG = "CxrLyricBridge"

    /** 眼镜端 `CmdRegistry` 按此通道名路由到 `PhoneA2dpManager`。 */
    private const val CHANNEL = "Music"

    /** 分支 1：设门禁字段（不带歌词）。 */
    private const val KIND_GATE = "Music_QPlayState"

    /** 分支 2：整首 LRC → 逐行滚动 / 当前行+下一行。 */
    private const val KIND_LYRICS = "Music_FullLyrics"

    /** `auth_status` 放行值：**0 = 已授权**（反的！见类注释）。 */
    private const val AUTH_GRANTED = 0

    /** `auth_status` 复位值：1 = 未授权 → 眼镜退回「蓝牙音乐」形态。 */
    private const val AUTH_REVOKED = 1

    /** `play_status` 值：1 = 正在播放（复位时也必须给 1，否则眼镜端不回调 Launcher）。 */
    private const val PLAYING = 1

    /** 门禁当前是否已由本类打开（避免重复发 gate，也用于决定是否需要复位）。 */
    @Volatile
    private var gateOpen = false

    /**
     * 门禁是为**哪条 link** 打开的（对象身份，不是 equals）。
     *
     * ⚠️ 门禁状态活在眼镜端会话里，手机端只是记账：CXR 会话重建（眼镜重启 / 链路重连）后
     * [com.rokidlab.phone.glasses.CxrLHiRokidSession.cxrLink] 是全新对象、眼镜端门禁字段已归零。
     * 旧实现只看 [gateOpen] 布尔，重建后仍判定「已开」而跳过第 ① 步，整首 LRC 发过去就被
     * 眼镜端当未授权丢弃，且没有任何报错（表现为眼镜回退「蓝牙音乐」单行歌词）。
     * 因此开门禁的判据必须是「这条 link 开过」，link 换了就要重开。
     */
    @Volatile
    private var gateLink: com.rokid.cxr.link.CXRLink? = null

    /**
     * 下发整首歌词（必要时先开门禁）。
     *
     * @param lines   带时间戳的歌词（酷我 API 原始结构）
     * @param startMs 播放起点在歌曲内的偏移（通常 0）
     * @param totalMs 歌曲总时长；≤0 时按 LRC 末行时间估算
     * @return true = 两步都已受理（false 不影响 AVRCP 那条路，只是没有下一句）
     */
    fun pushFullLyrics(
        lines: List<KuwoMusicApi.LyricLine>,
        startMs: Long = 0L,
        totalMs: Long = 0L,
    ): Boolean {
        if (lines.isEmpty()) return false
        val session = runCatching { GlassToolConfirmChannel.global.liveSession() }.getOrNull()
        if (session == null) {
            Log.i(TAG, "pushFullLyrics skipped: no live CXR session")
            return false
        }
        val link = session.cxrLink
        if (link == null) {
            Log.i(TAG, "pushFullLyrics skipped: cxrLink null")
            return false
        }

        // ① 开门禁（同一条 link 已开则跳过：整首歌词只需一次，重复发 gate 没有收益）
        //    判据必须带 link 身份：会话重建后 link 变了，门禁要在新会话上重开（见 [gateLink]）
        if (!gateOpen || gateLink !== link) {
            val gate = JSONObject()
                .put("auth_status", AUTH_GRANTED)
                .put("play_status", PLAYING)
                .toString()
            val r = send(session, link, KIND_GATE, gate)
            if (r != 0) {
                Log.w(TAG, "gate rejected: sendCustomCmd=$r（门禁未开，下一句不会显示）")
                return false
            }
            if (gateLink !== link) {
                Log.i(TAG, "lyric gate reopened for new link (auth=0 play=1)")
            } else {
                Log.i(TAG, "lyric gate opened (auth=0 play=1)")
            }
            gateOpen = true
            gateLink = link
        }

        // ② 整首 LRC
        val lrc = buildLrc(lines)
        val total = totalMs.takeIf { it > 0 } ?: estimateTotalMs(lines)
        val payload = JSONObject()
            .put("text", lrc)
            .put("startTime", startMs)
            .put("totalTime", total)
            .toString()
        val r = send(session, link, KIND_LYRICS, payload)
        if (r != 0) {
            Log.w(TAG, "full lyrics rejected: sendCustomCmd=$r")
            return false
        }
        Log.i(TAG, "full lyrics pushed: lines=${lines.size} total=${total}ms")
        return true
    }

    /**
     * 复位门禁 → 眼镜退回「蓝牙音乐」单行形态。
     *
     * 停止播放 / 播放出错时必须调用，否则眼镜会一直停在「QQ音乐」标签。
     * 幂等：未开过门禁时直接返回。
     */
    fun closeGate() {
        if (!gateOpen) return
        gateOpen = false
        // 一并清掉 link 记账：下次 pushFullLyrics 无论复用哪条 link 都会重新开门禁
        gateLink = null
        val session = runCatching { GlassToolConfirmChannel.global.liveSession() }.getOrNull() ?: return
        val link = session.cxrLink ?: return
        val gate = JSONObject()
            .put("auth_status", AUTH_REVOKED)
            .put("play_status", PLAYING)
            .toString()
        val r = send(session, link, KIND_GATE, gate)
        Log.i(TAG, "lyric gate closed (sendCustomCmd=$r)")
    }

    private fun send(
        session: com.rokidlab.phone.glasses.CxrLHiRokidSession,
        link: com.rokid.cxr.link.CXRLink,
        kind: String,
        json: String,
    ): Int = runCatching {
        val caps = Caps()
        caps.write(kind)
        caps.write(json)
        session.rawSendCustomCmd(link, CHANNEL, caps)
    }.onFailure { Log.w(TAG, "send($kind) failed: ${it.message}") }.getOrDefault(Int.MIN_VALUE)

    /**
     * 拼标准 LRC：`[mm:ss.SS]文本`，按行 `\n` 分隔。
     *
     * 眼镜端 `parseLrc` 用 `Regex("\\[(\\d{1,2}:\\d{1,2}(\\.\\d+)?)]")` 取时间戳、
     * 其余部分当文本，故时间格式必须严格两位分钟 + 两位秒。
     */
    private fun buildLrc(lines: List<KuwoMusicApi.LyricLine>): String =
        lines.joinToString("\n") { line ->
            val ms = line.timeMs.coerceAtLeast(0)
            val min = ms / 60_000
            val sec = (ms % 60_000) / 1_000
            val centis = (ms % 1_000) / 10
            "[%02d:%02d.%02d]%s".format(min, sec, centis, line.text)
        }

    /** 末行时间 + 5s 收尾；供眼镜端算滚动比例。 */
    private fun estimateTotalMs(lines: List<KuwoMusicApi.LyricLine>): Long =
        (lines.lastOrNull()?.timeMs ?: 0L) + 5_000L
}
