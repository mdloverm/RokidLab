package com.rokidlab.phone.glasses

import android.util.Log
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.DownlinkMessage
import com.rokidlab.protocol.TopicRateCounter
import java.util.concurrent.atomic.AtomicLong

/**
 * 手机端下行路由器（任务 #4，docs/lablink-protocol-design.md §6/§13）。
 *
 * 唯一插入点：[CxrLHiRokidSession.rawSendCustomCmd] —— 该方法覆盖全部下行大流量
 * （图片 / HUD / 图表 / 过程 / 歌词 / 工具确认 / 配置 / HELLO_REQ）。A 路径
 * `link.sendCustomCmd` 的 ~30 处**不动**（其中官方 Ai 频道帧必须走 cxr-service
 * 官方分发器，不可迁移）。
 *
 * 三道护栏决定「这条指令能不能改道」：
 * 1. [enabled] 全局开关（真机异常时一行置 false 即全量回落 CXR）；
 * 2. 会话活跃（[Sender.isActive]）—— 断链/未建连时白名单为空；
 * 3. topic 必须在眼镜端 ctl 流通告的 [migratableTopics] 里，且不在 [ALWAYS_CXR]。
 *    通告来自眼镜端真实的订阅表，杜绝两端白名单漂移；官方频道/自举/保活帧
 *    永远不会被通告，天然留在 CXR。
 *
 * 路由失败（队列满 / 会话刚断 / 序列化异常）一律返回 false，调用方继续走原
 * `sendCustomCmd` —— **不存在「改道后静默丢帧」**。
 *
 * 可观测性（2026-11-06 第五轮真机后补）：[route] 成功路径原先不打任何日志，
 * 「改道是否真的发生」只能靠 CXR 侧缺席 + 对端 handler 到达 + 字节计数三方推断。
 * 现在累计 [routedFrames] / [routedBytes] / [routeFailures]，并按能力通告切窗
 * 统计 [windowRouted]，[snapshot] 与通告日志直接给出数字。
 *
 * 第七轮真机暴露：通告那一刻 `routed=0`，之后成功路径仍不打日志 ⇒ 整段会话
 * 只能看到「0」，数字对账做不成。现在补两条出口：
 * - [maybeLogProgress]：每 20 帧或每 15s（且有新帧）打一条进度快照；
 * - [logWindowEnd]：会话断链瞬间结算本窗口 `windowRouted` 并打最终快照。
 * 与眼镜端通告的 `sinceLastAnnounce` / `onSessionDown` 收尾日志一对照，
 * 就能直接看出「没发」还是「发了没到」。
 *
 * [Sender] 是刻意做的最小依赖倒置：生产绑 [LabLinkClient]，JVM 单测注入假发送器，
 * 才能对「白名单 / 回落 / 一键开关」这些稳定性护栏写出真正会红的断言。
 */
object LabDownlinkRouter {

    private const val TAG = "LabDownlinkRouter"

    /** 进度日志：攒够 20 帧打一条，避免高频状态帧（hud_data 等）把日志打爆 */
    internal const val PROGRESS_FRAME_STRIDE = 20L

    /** 进度日志：低频会话最长 15s 也要能看到一次数字，别又退化成「只有通告时刻的 0」 */
    internal const val PROGRESS_INTERVAL_MS = 15_000L

    /** 最小发送契约（生产 = LabLinkClient 适配器；测试 = 假发送器） */
    interface Sender {
        fun isActive(): Boolean
        fun send(streamId: Int, payload: ByteArray): Boolean
    }

    /**
     * 纵深防御：即使对端（旧版本/异常实现）错误地把这些 topic 通告进来，也不改道。
     * 与眼镜端 LabDownlinkDispatcher.NON_MIGRATABLE 有意重复 —— 安全不变量要放在
     * 「签名就装不下坏数据」的地方，两端各守一道比依赖对端正确性更稳。
     */
    private val ALWAYS_CXR = setOf(
        AiChannel.TOPIC_LAB_DISCOVER,   // LabLink 自举令牌
        AiChannel.TOPIC_PING,           // 下行存活探测（眼镜自愈判据）
        AiChannel.TOPIC_PUSH_RESTART,   // 推送踢活链
        LinkProtocol.TOPIC_HELLO_REQ,   // 协议握手/能力位/进程世代补推
        LinkProtocol.CXR_CHANNEL_AI,    // KeyDown_Client 等官方入站帧
        LinkProtocol.CXR_CHANNEL_SYS,
        LinkProtocol.CXR_CHANNEL_WIFI,
        LinkProtocol.CXR_CHANNEL_JSAI,
        LinkProtocol.CXR_CHANNEL_SETTINGS,
        LinkProtocol.CXR_CHANNEL_AI_RENDER,
        LinkProtocol.TOPIC_TTS_PCM,
        LinkProtocol.TOPIC_TTS_PCM_CTRL,
    )

    /** 大流量/高频状态帧走 media 流（DRR 优先级高于 bulk，低于控制帧） */
    private val MEDIA_TOPICS = setOf(
        AiChannel.TOPIC_SHOW_IMAGE,
        AiChannel.TOPIC_IMAGE_HIDE,
        AiChannel.TOPIC_HUD_CTRL,
        AiChannel.TOPIC_HUD_DATA,
        AiChannel.TOPIC_HUD_IMAGE,
        AiChannel.TOPIC_CHART_PUSH,
        AiChannel.TOPIC_PROCESS_STEP,
        AiChannel.TOPIC_PROCESS_DONE,
    )

    /** 工具确认走 confirm 流：与用户应答相关的关键帧，独立于大流量排队 */
    private val CONFIRM_TOPICS = setOf(
        LinkProtocol.TOPIC_TOOL_CONFIRM,
        LinkProtocol.TOPIC_TOOL_CONFIRM_CLOSE,
    )

    /** 一键回滚开关：置 false 后所有下行立即回到 CXR（无需重新编译协议/删代码） */
    @Volatile
    var enabled: Boolean = true

    @Volatile
    private var sender: Sender? = null

    /** 生产绑定的客户端（供 unbind 做身份判断，防旧客户端 stop 竞态清掉新会话） */
    @Volatile
    private var boundClient: LabLinkClient? = null

    /** 眼镜端通告的可迁移 topic；会话死亡即清空 */
    @Volatile
    private var migratableTopics: Set<String> = emptySet()

    // ── 改道计数（累计不清零，跨会话才有对账价值；仅 resetForTest 清零）──
    /** 已成功提交给 LabLink 的下行帧数。⚠️ 提交成功 ≠ 对端已收到 */
    private val routedFrames = AtomicLong(0)
    private val routedBytes = AtomicLong(0)
    /** 尝试改道但失败、已回落 CXR 的帧数（send 返回 false 或抛异常） */
    private val routeFailures = AtomicLong(0)
    /** 自上次能力通告以来的改道帧数：每次会话重建的通告日志结算上一窗口 */
    private val windowRouted = AtomicLong(0)

    // ── 进度日志时钟/出口：注入点让「20 帧 / 15s」这两个阈值可纯 JVM 断言 ──
    @Volatile
    internal var progressClock: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var progressLog: (String) -> Unit = { Log.i(TAG, it) }

    private val lastProgressAtMs = AtomicLong(0)
    private val lastProgressFrames = AtomicLong(0)

    // ── 全量下行速率计数（2026-12-15 耗电诊断，docs 见 protocol/TopicRateCounter.kt）──
    // 埋点在 rawSendCustomCmd（全部下行唯一咽喉，CXR 与 LabLink 双路径都过）：
    // 回答「息屏态 ~200 帧/秒到底是谁发的」。注意与 routed* 系列的口径区别：
    // routedFrames 只统计「成功改道 LabLink」的帧，本计数统计「手机发出的全部下行」。
    private val outboundRate = TopicRateCounter(
        log = { Log.i(TAG, "downlink outbound rate: $it") },
    )

    /**
     * 记一条下行发送（按 topic）。rawSendCustomCmd 每次调用必经此——改道与否都算，
     * 「息屏却高速率」的 topic 即为后续门禁（HUD 暂停/ping 拉长）的对象。
     */
    fun noteOutbound(topic: String) {
        outboundRate.note(topic)
    }

    /** 累计下行总量读口（诊断快照用） */
    fun outboundGrandTotal(): Long = outboundRate.grandTotal()

    fun bind(client: LabLinkClient) {
        boundClient = client
        sender = object : Sender {
            override fun isActive(): Boolean = client.hasActiveSession
            override fun send(streamId: Int, payload: ByteArray): Boolean = client.send(streamId, payload)
        }
        migratableTopics = emptySet() // 新会话必须重新通告，绝不继承上一轮白名单
        Log.i(TAG, "bound to LabLinkClient")
    }

    /** 仅测试注入用；生产走 [bind]。 */
    internal fun bindSender(testSender: Sender) {
        boundClient = null
        sender = testSender
        migratableTopics = emptySet()
    }

    /** 仅当解绑的正是当前 client 时清空，防止旧客户端 stop 竞态清掉新会话状态 */
    fun unbind(client: LabLinkClient) {
        if (boundClient === client) clearBinding()
    }

    internal fun unbindSender(testSender: Sender) {
        if (sender === testSender) clearBinding()
    }

    private fun clearBinding() {
        boundClient = null
        sender = null
        migratableTopics = emptySet()
        Log.i(TAG, "unbound (route cleared) ${snapshot()}")
    }

    /** 眼镜端 ctl 流 TOPICS 通告到达 */
    fun onTopics(topics: Set<String>) {
        val s = sender
        if (s == null || !s.isActive()) {
            Log.w(TAG, "topics announce ignored (no live session)")
            return
        }
        migratableTopics = topics - ALWAYS_CXR
        // 每次通告都是一次会话窗口边界：结算上一窗口改道了多少帧。
        // 眼镜端同一条通告日志带 delivered 与 sinceLastAnnounce，两端一对照就知道有没有丢。
        val prevWindow = windowRouted.getAndSet(0)
        resetProgressWindow()
        Log.i(
            TAG,
            "topics announced: ${topics.size}, routable=${migratableTopics.size} " +
                "prevWindowRouted=$prevWindow (${snapshot()})",
        )
    }

    /** 会话死亡 / 通告过期：立刻回落 CXR（保留 sender，等重连后重新通告） */
    fun clearTopics() {
        migratableTopics = emptySet()
    }

    /**
     * 会话断链时的窗口结算出口（由 AsrBridgeCoordinator.onSessionDown 调用）。
     * ⚠️ 不清 [windowRouted]：下一次通告的 `prevWindowRouted` 仍要报出上一窗口总量。
     */
    fun logWindowEnd(reason: String) {
        progressLog(
            "LabLink downlink window closed ($reason): windowRouted=${windowRouted.get()} " +
                "(${snapshot()})",
        )
    }

    /** 白名单是否已到达（协调器的通告重试/缺失告警判据；空 = 下行仍在 CXR） */
    fun hasTopics(): Boolean = migratableTopics.isNotEmpty()

    /** 便宜的前置判定：调用方先问这个，命中才做 caps.serialize()（避免无谓 native 调用） */
    fun accepts(topic: String): Boolean {
        if (!enabled || topic in ALWAYS_CXR) return false
        val s = sender ?: return false
        return s.isActive() && topic in migratableTopics
    }

    /**
     * 尝试把一条下行业务消息改道 LabLink。
     * @return true = 已提交发送（调用方应直接返回成功码，不要再走 CXR）；
     *         false = 未改道（调用方继续用原 sendCustomCmd）
     */
    fun route(topic: String, capsBytes: ByteArray): Boolean {
        // accepts=false 是「按设计留在 CXR」，不计入失败
        if (!accepts(topic)) return false
        val s = sender ?: return false
        return try {
            val streamId = when (topic) {
                in CONFIRM_TOPICS -> Channels.CONFIRM
                in MEDIA_TOPICS -> Channels.MEDIA
                else -> Channels.CTL
            }
            val payload = DownlinkMessage.encode(topic, capsBytes)
            val sent = s.send(streamId, payload)
            if (sent) {
                routedFrames.incrementAndGet()
                routedBytes.addAndGet(payload.size.toLong())
                windowRouted.incrementAndGet()
                maybeLogProgress(topic)
            } else {
                routeFailures.incrementAndGet()
                clearTopics() // 队列满/会话刚断：立即回落，别让关键帧排队等死
            }
            sent
        } catch (e: Exception) {
            routeFailures.incrementAndGet()
            Log.w(TAG, "route failed for $topic, fallback CXR: ${e.message}")
            false
        }
    }

    /**
     * 进度快照：有新增帧且（攒够 [PROGRESS_FRAME_STRIDE] 帧 或 距上条 ≥ [PROGRESS_INTERVAL_MS]）
     * 才打。CAS 只让一个并发调用方赢，赢家把计数与时钟一起推进；输家等下一条，不会重复刷。
     */
    private fun maybeLogProgress(topic: String) {
        val total = routedFrames.get()
        val delta = total - lastProgressFrames.get()
        if (delta <= 0) return
        val now = progressClock()
        val lastAt = lastProgressAtMs.get()
        if (delta < PROGRESS_FRAME_STRIDE && now - lastAt < PROGRESS_INTERVAL_MS) return
        if (!lastProgressAtMs.compareAndSet(lastAt, now)) return
        lastProgressFrames.set(total)
        progressLog(
            "LabLink downlink progress +$delta routed=$total " +
                "windowRouted=${windowRouted.get()} lastTopic=$topic (${snapshot()})",
        )
    }

    private fun resetProgressWindow() {
        lastProgressAtMs.set(progressClock())
        lastProgressFrames.set(routedFrames.get())
    }

    /** 测试夹具重置（object 单例跨用例会串状态；生产不调用） */
    internal fun resetForTest() {
        enabled = true
        routedFrames.set(0)
        routedBytes.set(0)
        routeFailures.set(0)
        windowRouted.set(0)
        lastProgressAtMs.set(0)
        lastProgressFrames.set(0)
        progressClock = { System.currentTimeMillis() }
        progressLog = { Log.i(TAG, it) }
        clearBinding()
    }

    // 计数读口：单测与链路健康卡用（不暴露可变状态）
    internal fun routedCount(): Long = routedFrames.get()
    internal fun routedByteCount(): Long = routedBytes.get()
    internal fun failureCount(): Long = routeFailures.get()
    internal fun windowRoutedCount(): Long = windowRouted.get()

    /** 诊断快照（日志/链路健康卡用） */
    fun snapshot(): String =
        "lablink-route{enabled=$enabled up=${sender?.isActive() == true} " +
            "topics=${migratableTopics.size} alwaysCxr=${ALWAYS_CXR.size} " +
            "routed=${routedFrames.get()} routedBytes=${routedBytes.get()} " +
            "failed=${routeFailures.get()}}"
}
