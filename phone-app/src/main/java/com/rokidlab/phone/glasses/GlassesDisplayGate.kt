package com.rokidlab.phone.glasses

import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 眼镜「显示层」软调度闸门（2026-12-04）。
 *
 * ## 为什么需要
 * 眼镜端有 5 路浮层各自 `addView`、彼此不知道对方存在：确认（复用歌词层）、
 * 过程时间线、图表全屏、图片浮层、HUD。`RokidLink` 的
 * `ProcessTimelineController` 注释明确写着「统一 overlay 调度（优先级+队列）
 * 是已知待办，本期不做」。结果是 AI 一轮里同时推图 + HUD + 过程卡时，几张卡
 * 叠在小屏上；确认窗口也可能被常驻 HUD 盖住，用户看不清自己要批什么。
 *
 * ## 本类做什么 / 不做什么
 * 这是**手机侧的软调度**：不下发新的眼镜 topic、不重新打包 RokidLink，只在
 * 各路**下发前**问一句「此刻轮到我吗」，并在高优先级层登场时调用**已有的**
 * 收起指令（image_hide / hud hide / process_done）清场。眼镜端各浮层仍是独立
 * 窗口，但手机侧保证不会同时点亮两路。
 *
 * - 不做队列/缓冲：被压后的层直接跳过本帧（下一次步骤帧/工具调用会再带上来），
 *   不积压到确认结束后一次性喷出（那会让过程卡"跳回"旧步骤）。
 * - 不做眼镜端改造：收起指令失败（旧版眼镜端未订阅）静默，靠眼镜自身超时兜底。
 *
 * ## 优先级（数值越大越高）
 * - [CONFIRM] 4：工具确认 / ask_user 选择题 —— 用户必须看见并拍板
 * - [PROCESS] 3：过程时间线
 * - [CHART] 2：图表全屏
 * - [IMAGE] 1：图片浮层
 * - [HUD] 0：生成式 HUD / 歌词 —— 常驻的最低
 *
 * ## 不变式（改动前必读）
 * 1. **acquire/release 成对且幂等**：[release] 用 token 校验，防止慢确认的迟到
 *    release 解掉新一轮的占用（实测过代际错配类 bug，见项目 MEMORY）。
 * 2. **永不残留"锁死不显示"**：任何 acquire 的调用方必须在回执 / 超时 / 叫停 /
 *    会话清理路径 release；[clearAll] 供 cleanup 无条件兜底。
 * 3. release 只解除占用，**不主动恢复**被压后的层 —— 由各自下一次下行自然恢复，
 *    避免"补发已被取代的旧内容"。
 */
object GlassesDisplayGate {
    private const val TAG = "GlassesDisplayGate"

    enum class Layer(val level: Int) {
        HUD(0), IMAGE(1), CHART(2), PROCESS(3), CONFIRM(4),
    }

    /**
     * 当前占用者。只有 CONFIRM 会占用（唯一"模态"层），其余层只读 [canShow]。
     * token 防乱序 release：慢确认 A 的 finally 不能解掉快确认 B 的占用。
     */
    private data class Holder(val layer: Layer, val token: Long)

    @Volatile
    private var holder: Holder? = null

    /** 纯逻辑测试用：是否禁用实际下发（避免单测依赖 CXR 会话）。 */
    internal var sendEnabled = true

    private val tokenSeq = AtomicLong(0)

    /**
     * 申请占用。CONFIRM 抵达时抢占一切，并对低优先级层下发已有收起指令清场。
     * @return token（必须原样传给 [release]）；非 CONFIRM 层恒返回 0（它们不占用）
     */
    fun acquire(layer: Layer): Long {
        if (layer != Layer.CONFIRM) return 0L
        val token = tokenSeq.incrementAndGet()
        val prev = holder
        holder = Holder(layer, token)
        if (prev?.layer != Layer.CONFIRM) {
            dismissLowerLayers()
        }
        Log.i(TAG, "acquire CONFIRM token=$token (prev=${prev?.layer})")
        return token
    }

    /**
     * 释放占用。token 不匹配时忽略（防乱序）；幂等。
     */
    fun release(layer: Layer, token: Long) {
        if (layer != Layer.CONFIRM) return
        val cur = holder ?: return
        if (cur.token != token) {
            Log.i(TAG, "release ignored: stale token=$token current=${cur.token}")
            return
        }
        holder = null
        Log.i(TAG, "release CONFIRM token=$token")
    }

    /** 该层此刻能否下发。CONFIRM 在场时压后其它所有层。 */
    fun canShow(layer: Layer): Boolean {
        val h = holder ?: return true
        return layer.level >= h.layer.level
    }

    /** 是否有模态层占用（供过程桥判断是否要延后帧）。 */
    fun isBlocked(): Boolean = holder != null

    /** 无条件清空（会话 cleanup / abortAll 兜底）。clear 后所有层恢复可显示。 */
    fun clearAll(reason: String = "") {
        val had = holder
        holder = null
        if (had != null) Log.w(TAG, "clearAll ($reason): released ${had.layer} token=${had.token}")
    }

    /**
     * 对低优先级层下发已有的收起指令。每条都独立 runCatching —— 旧眼镜端未订阅
     * 某个 topic 时静默失败，不能让它中断其余收起或阻塞确认本身。
     */
    private fun dismissLowerLayers() {
        if (!sendEnabled) return
        dismissImage()
        dismissHud()
    }

    private fun dismissImage() {
        runCatching {
            val s = GlassToolConfirmChannel.global.liveSession() ?: return
            val link = s.cxrLink ?: return
            val caps = Caps()
            AiChannel.encodeImageHide().forEach { caps.write(it) }
            synchronized(s.aiCmdLock) {
                s.rawSendCustomCmd(link, AiChannel.TOPIC_IMAGE_HIDE, caps)
            }
            Log.i(TAG, "dismiss image overlay on confirm acquire")
        }.onFailure { Log.w(TAG, "dismiss image failed: ${it.message}") }
    }

    private fun dismissHud() {
        runCatching {
            val s = GlassToolConfirmChannel.global.liveSession() ?: return
            val link = s.cxrLink ?: return
            val caps = Caps()
            AiChannel.encodeHudCtrl("hide", "").forEach { caps.write(it) }
            synchronized(s.aiCmdLock) {
                s.rawSendCustomCmd(link, AiChannel.TOPIC_HUD_CTRL, caps)
            }
            Log.i(TAG, "dismiss HUD on confirm acquire")
        }.onFailure { Log.w(TAG, "dismiss HUD failed: ${it.message}") }
    }

    /** 仅供单测：读取当前占用者层级（null = 无占用）。 */
    internal fun currentLayerForTest(): Layer? = holder?.layer

    /** 仅供单测：重置全部状态。 */
    internal fun resetForTest() {
        holder = null
        tokenSeq.set(0)
        sendEnabled = true
    }
}
