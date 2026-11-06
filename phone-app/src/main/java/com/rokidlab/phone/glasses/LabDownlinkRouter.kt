package com.rokidlab.phone.glasses

import android.util.Log
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.DownlinkMessage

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
 * [Sender] 是刻意做的最小依赖倒置：生产绑 [LabLinkClient]，JVM 单测注入假发送器，
 * 才能对「白名单 / 回落 / 一键开关」这些稳定性护栏写出真正会红的断言。
 */
object LabDownlinkRouter {

    private const val TAG = "LabDownlinkRouter"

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
        Log.i(TAG, "unbound (route cleared)")
    }

    /** 眼镜端 ctl 流 TOPICS 通告到达 */
    fun onTopics(topics: Set<String>) {
        val s = sender
        if (s == null || !s.isActive()) {
            Log.w(TAG, "topics announce ignored (no live session)")
            return
        }
        migratableTopics = topics - ALWAYS_CXR
        Log.i(TAG, "topics announced: ${topics.size}, routable=${migratableTopics.size}")
    }

    /** 会话死亡 / 通告过期：立刻回落 CXR（保留 sender，等重连后重新通告） */
    fun clearTopics() {
        migratableTopics = emptySet()
    }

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
        if (!accepts(topic)) return false
        val s = sender ?: return false
        return try {
            val streamId = when (topic) {
                in CONFIRM_TOPICS -> Channels.CONFIRM
                in MEDIA_TOPICS -> Channels.MEDIA
                else -> Channels.CTL
            }
            val sent = s.send(streamId, DownlinkMessage.encode(topic, capsBytes))
            if (!sent) clearTopics() // 队列满/会话刚断：立即回落，别让关键帧排队等死
            sent
        } catch (e: Exception) {
            Log.w(TAG, "route failed for $topic, fallback CXR: ${e.message}")
            false
        }
    }

    /** 测试夹具重置（object 单例跨用例会串状态；生产不调用） */
    internal fun resetForTest() {
        enabled = true
        clearBinding()
    }

    /** 诊断快照（日志/链路健康卡用） */
    fun snapshot(): String =
        "lablink-route{enabled=$enabled up=${sender?.isActive() == true} " +
            "topics=${migratableTopics.size} alwaysCxr=${ALWAYS_CXR.size}}"
}
