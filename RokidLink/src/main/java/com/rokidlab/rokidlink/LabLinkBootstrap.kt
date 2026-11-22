package com.rokidlab.rokidlink

import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.ControlMessage
import com.rokidlab.protocol.DownlinkMessage

/**
 * LabLink 服务端进程级自举（v3.1，2026-11-06 真机首轮验证后修复）。
 *
 * ⚠️ 原实现把启动只挂在 [BtTunnelService.onCreate]，且幂等判据写成
 *    `if (labLinkServer?.boundPort != -1) return` —— 字段初值为 null，
 *    Kotlin 里 `null != -1` 恒为 true ⇒ 首次调用直接 return，服务端从未创建。
 *    真机表现：7700 无监听、RFCOMM 转发 ECONNREFUSED、ll_discover 恒报
 *    "LabLinkServer not running"；业务侧因白名单为空 100% 回落 CXR（看似功能全正常）。
 *
 * 现在改为「进程级幂等 + 三入口自愈」，三者共用本对象同一把锁，任何时序下
 * 都只有一个 [LabLinkServer] 在监听：
 *  1. BtTunnelService.onCreate / onStartCommand —— 常规启动；
 *  2. BtTunnelService 30s 健康巡检 —— listen socket 意外死亡后重建；
 *  3. CXR ll_discover 回调 —— 服务被停 / 进程重启后，由手机端自举帧就地拉起。
 *
 * ⚠️ 只有 start() 成功（真在 listen）才 setActive：不能把「绑定失败的死实例」
 *    暴露给 provisionToken / AsrPushServer.hasActiveSession，否则又变成静默不可达。
 *
 * 与传输无关：本对象不依赖 Service 实例，KeyButtonService 侧也能安全调用；
 * RFCOMM 兜底转发仍由 BtTunnelServer 负责，服务不在时 WiFi 直连照常可达。
 */
internal object LabLinkBootstrap {
    private const val TAG = "LabLinkBootstrap"

    private val lock = Any()

    /** 生产默认 7700；测试注入 port=0 的临时端口（JVM 单测不占用真机端口） */
    internal var serverFactory: () -> LabLinkServer = {
        LabLinkServer(logFn = { Log.i("LabLinkServer", it) })
    }

    /**
     * 确保在监听，返回可立即 provisionToken 的实例。
     * null = 本次绑定失败（端口占用/权限），下一轮 ll_discover 或 30s 巡检会重试；
     * 手机端本轮拿不到会话，按既有护栏回落 CXR，不影响功能。
     */
    fun ensureStarted(reason: String): LabLinkServer? = synchronized(lock) {
        val current = LabLinkServer.active
        if (current != null) {
            if (current.isListening) return@synchronized current
            Log.w(TAG, "LabLink listen lost, rebuilding (reason=$reason, oldPort=${current.boundPort})")
            current.stop()
            LabLinkServer.setActive(null)
        }
        val server = serverFactory()
        server.listener = DownlinkListener(server)
        if (!server.start()) {
            Log.e(TAG, "LabLink listen FAILED (reason=$reason, port=${server.boundPort}, err=${server.lastStartError})")
            server.stop() // 释放半开的 listen socket，避免下轮重复占用
            return@synchronized null
        }
        LabLinkServer.setActive(server)
        Log.i(TAG, "LabLinkServer started: port=${server.boundPort} (reason=$reason)")
        server
    }

    /** 随 BtTunnelService.onDestroy 释放；后续 ll_discover / 巡检会按需重建 */
    fun stop() = synchronized(lock) {
        LabLinkServer.active?.stop()
        LabLinkServer.setActive(null)
    }

    /**
     * 下行入站接线（原 BtTunnelService.startLabLink 内逻辑，逐字搬迁）：
     * ctl 流回应能力通告；其余消息还原 Caps 后复用 CXR 订阅的同一个 MsgCallback。
     * 手机端只对「本端通告过的 topic」改道，因此这里收到的每条消息都必然有 handler。
     */
    private class DownlinkListener(private val server: LabLinkServer) : LabLinkServer.Listener {
        /** 上次周期性到达日志的计数，避免长会话期间完全看不到新链路流量 */
        private var lastLoggedDelivered = 0L

        /** 与手机端 `prevWindowRouted` 共用「能力通告」这个窗口边界 */
        private val window = LabDownlinkDispatcher.WindowLedger()

        override fun onMessage(streamId: Int, payload: ByteArray) {
            if (ControlMessage.isTopicsRequest(payload)) {
                val topics = LabDownlinkDispatcher.registeredTopics()
                val delivered = LabDownlinkDispatcher.deliveredCount()
                val sinceLastAnnounce = window.onAnnounce(delivered)
                val accepted = server.sendUp(Channels.CTL, ControlMessage.topicsAnnounce(topics))
                // ⚠️ 旧日志无条件打「已通告」，但 sendUp 只是「提交给写执行器」，
                // 返回 false / 流未开 / 写失败时手机端根本收不到。带上结果、帧计数、
                // delivered 累计与本窗口增量，才能与手机端 prevWindowRouted / routed
                // 直接对账，一眼区分「没发」与「发了没到」。
                Log.i(
                    TAG,
                    "LabLink topics announced (${topics.size} migratable, accepted=$accepted, " +
                        "delivered=$delivered, sinceLastAnnounce=$sinceLastAnnounce, ${server.snapshot()})",
                )
                return
            }
            val decoded = DownlinkMessage.decode(payload) ?: run {
                Log.w(TAG, "LabLink downlink malformed (stream=$streamId, ${payload.size}B)")
                return
            }
            // Caps 序列化格式与 CXR sendCustomCmd 完全相同（同一 SDK），
            // fromBytes 还原后交给原 MsgCallback —— AiChannel 编解码与 handler 零改动。
            val caps = if (decoded.second.isEmpty()) {
                runCatching { Caps() }.getOrNull()
            } else {
                runCatching { Caps.fromBytes(decoded.second) }.getOrNull()
            }
            if (caps == null) {
                Log.w(TAG, "LabLink downlink caps decode failed: ${decoded.first}")
                return
            }
            if (!LabDownlinkDispatcher.dispatch(decoded.first, caps)) {
                Log.w(TAG, "LabLink downlink no handler: ${decoded.first}")
            } else {
                // 通告只在会话边界出现；长会话期间每 DELIVERED_LOG_STRIDE 帧补一条
                // 到达数（原 50 帧阈值在真机短会话里一条都打不出来），
                // 免得「改道是否还在跑」又要靠 CXR 侧缺席去反推。
                val delivered = LabDownlinkDispatcher.deliveredCount()
                if (LabDownlinkDispatcher.shouldLogDelivered(delivered, lastLoggedDelivered)) {
                    lastLoggedDelivered = delivered
                    Log.i(
                        TAG,
                        "LabLink downlink delivered=$delivered " +
                            "sinceLastAnnounce=${window.sinceAnnounce(delivered)} " +
                            "(last topic=${decoded.first})",
                    )
                }
            }
        }

        /** 会话死亡收尾：与手机端 `LabLink downlink window closed` 成对，断链瞬间即可对账 */
        override fun onSessionDown(reason: String) {
            val delivered = LabDownlinkDispatcher.deliveredCount()
            Log.i(
                TAG,
                "LabLink downlink window closed ($reason): delivered=$delivered " +
                    "sinceLastAnnounce=${window.sinceAnnounce(delivered)}",
            )
        }
    }
}
