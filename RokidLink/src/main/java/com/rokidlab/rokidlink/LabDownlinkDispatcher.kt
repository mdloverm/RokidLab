package com.rokidlab.rokidlink

import android.util.Log
import com.rokid.cxr.Caps
import com.rokid.cxr.CXRServiceBridge
import com.rokidlab.protocol.TopicRateCounter
import java.util.concurrent.atomic.AtomicLong

/**
 * 眼镜端下行业务分发表（docs/lablink-protocol-design.md §6，任务 #4）。
 *
 * 解决的问题：眼镜端原本有 31 个 `CXRServiceBridge.subscribe(topic, MsgCallback)`，
 * 每个回调体直接调各自 handler，全仓没有「收到一条指令 → 分发」的统一入口。
 * 若为新数据面另写一套 when(topic) 分发，必然与旧逻辑漂移（漏掉
 * `markDownlink()` / `wakeIfAsleep` / 主线程 post 等实测副作用）。
 *
 * 做法：**注册即复用同一个回调对象**。[CxrBridgeCoordinator] 的订阅统一走
 * `subscribeTopic()` 包装，包装里把 `MsgCallback` 原样登记到本表；LabLink 收到
 * 下行消息后按 topic 查表，用 `Caps.fromBytes()` 还原出同一个 `Caps`，直接调用
 * 原回调 —— 业务载荷、handler、副作用全部零改动，两条链路共用一份分发逻辑。
 *
 * [registeredTopics] 是手机端路由白名单的唯一真值来源（经 ctl 流通告），
 * 因此不存在「两端白名单各写一份然后漂移」的可能。
 *
 * 线程模型：CXR 回调原本跑在 binder 线程，现在多一个 LabLink 读线程。
 * [dispatch] 用同一把锁串行化，保持「下行回调互不并发」的原有语义。
 *
 * 可观测性：[dispatch] 是 LabLink 下行的唯一入口（CXR 侧不经过这里），因此
 * [deliveredCount] 就是「新链路实际到达并成功分发」的累计帧数，可与手机端
 * `LabDownlinkRouter.routedCount()` 对账，区分「没发」与「发了没到」。
 */
object LabDownlinkDispatcher {

    private const val TAG = "LabDownlinkDispatcher"

    /**
     * 周期性到达日志的帧间隔（2026-11-06 第七轮真机修正）。
     * 原值 50：真机一个会话只跑几十帧，整段日志里 `downlink delivered` 0 条，
     * §14.11 加的计数等于没生效。降到 10 才能在短会话也看到增长；
     * 阈值只在此定义一次，[shouldLogDelivered] 供 Bootstrap 与单测共用。
     */
    internal const val DELIVERED_LOG_STRIDE = 10L

    /**
     * 永不迁入 LabLink 的 topic —— 即使本端已订阅：
     * - 自举类：LabLink 自己要靠 CXR 下发令牌/握手，不能自举自己；
     * - 保活/自愈类：ping 驱动眼镜端「CXR 路由是否 stale」的判据，改道会让
     *   `checkDownlinkHealth()` 误判并反复 Alarm 自杀重启（实测教训）；
     * - 官方频道：`Ai` 的 `KeyDown_Client` 等必须经 cxr-service 官方分发器入站，
     *   socket 数据面不进那条分发链（见 KeyButtonService 抬头唤醒注释）；
     * - PCM/字幕：依赖 `value` 原始字节语义，当前下行消息只承载 Caps。
     */
    private val NON_MIGRATABLE = setOf(
        AiChannel.TOPIC_LAB_DISCOVER,
        AiChannel.TOPIC_PING,
        AiChannel.TOPIC_PUSH_RESTART,
        LinkProtocol.TOPIC_HELLO_REQ,
        LinkProtocol.TOPIC_TTS_PCM,
        LinkProtocol.TOPIC_TTS_PCM_CTRL,
        LinkProtocol.CXR_CHANNEL_ACCESSIBILITY,
        KeyButtonService.AI_TOPIC,
    )

    private val lock = Any()
    private val handlers = HashMap<String, CXRServiceBridge.MsgCallback>()

    /** LabLink 下行实际到达并成功分发的帧数（进程级累计，跨会话保留用于对账） */
    private val deliveredFrames = AtomicLong(0)

    // ── 全量下行入站速率计数（2026-12-15 耗电诊断）──
    // 与 deliveredFrames 的口径区别：deliveredFrames 只统计 LabLink 路径（dispatch），
    // inboundRate 统计「本进程收到的全部下行」——回调包装点在 CxrBridgeCoordinator
    // .subscribeTopic（CXR 订阅与 LabLink 分发共用同一包装回调，双路径恰好各计一次）。
    // 回答「息屏态眼镜端在收谁」：与手机端 noteOutbound 两端对照，速率应基本相等，
    // 差值即传输途中（RFCOMM 隧道/mux）的消耗或丢失。
    val inboundRate = TopicRateCounter(
        log = { Log.i(TAG, "downlink inbound rate: $it") },
    )

    /** 由 CxrBridgeCoordinator.subscribeTopic() 调用；重连重订阅时同 topic 覆盖即可。 */
    fun register(topic: String, callback: CXRServiceBridge.MsgCallback) {
        synchronized(lock) { handlers[topic] = callback }
    }

    /** 手机端可迁入 LabLink 的 topic 全集（顺序无关）。 */
    fun registeredTopics(): Set<String> = synchronized(lock) {
        handlers.keys.toHashSet() - NON_MIGRATABLE
    }

    /** 已注册 topic 总数（含不可迁移项，诊断用）。 */
    fun registeredCount(): Int = synchronized(lock) { handlers.size }

    /** LabLink 下行到达数；与手机端改道数对照，差值即链路中途丢失的帧。 */
    fun deliveredCount(): Long = deliveredFrames.get()

    /** 每 [DELIVERED_LOG_STRIDE] 帧补一条到达数；集中判定便于纯 JVM 回归。 */
    internal fun shouldLogDelivered(delivered: Long, lastLogged: Long): Boolean =
        delivered - lastLogged >= DELIVERED_LOG_STRIDE

    /**
     * 通告窗口账本（每个 DownlinkListener 一份，即每个 server 实例一份）。
     *
     * 手机端 `prevWindowRouted` 的窗口边界也是「能力通告」时刻，因此本账本用
     * 同一边界输出 `sinceLastAnnounce`：两端增量才具备可比性（旧日志只有进程级
     * 累计 delivered，跨会话对账只能靠人工做减法）。
     *
     * [sinceAnnounce] 只查询、不推进边界：断链后下一次通告仍要结算完整上一窗口，
     * 否则断链瞬间的到达数会从对账里凭空消失。
     */
    internal class WindowLedger {
        private var lastAnnounce = 0L

        fun onAnnounce(delivered: Long): Long {
            val delta = delivered - lastAnnounce
            lastAnnounce = delivered
            return delta
        }

        fun sinceAnnounce(delivered: Long): Long = delivered - lastAnnounce
    }

    /** 仅供进程级重建/测试使用；正常运行不下线（重订阅是覆盖式，计数保留）。 */
    fun resetDeliveredForTest() {
        deliveredFrames.set(0)
    }

    /**
     * 分发一条来自 LabLink 的下行消息。
     * @return true = 找到回调并已调用；false = 未注册（调用方应记为协议异常）
     */
    fun dispatch(topic: String, caps: Caps?, value: ByteArray? = null): Boolean = synchronized(lock) {
        // 查表与调用在同一把锁内：保持与 CXR binder 回调相同的「下行回调串行」语义，
        // 也避免 clear/重订阅与分发并发造成半更新状态
        val callback = handlers[topic] ?: return@synchronized false
        try {
            callback.onReceive(topic, caps, value)
            deliveredFrames.incrementAndGet()
            true
        } catch (e: Exception) {
            // 单个 handler 抛异常不得打掉 LabLink 读循环（CXR 侧也是各回调独立）
            Log.e(TAG, "downlink handler failed for $topic", e)
            false
        }
    }

    /** 仅供进程级重建/测试使用；正常运行不下线（重订阅是覆盖式）。 */
    fun clear() {
        synchronized(lock) { handlers.clear() }
    }
}
