package com.rokidlab.phone.connection

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// ══════════════════════════════════════════════════════════════
//  WiFi 线路 HTTP 回环中继（修「眼镜连了 WiFi 但流量全走蓝牙」）
// ══════════════════════════════════════════════════════════════

/**
 * 在手机侧开 127.0.0.1:relayPort → 眼镜WiFiIp:targetPort 的 TCP 中继。
 *
 * ## 为什么需要中继（2026-10-31 用户报障根因，别改回去）
 *
 * `res/xml/network_security_config.xml` 只对 `127.0.0.1`（+ 两个固定眼镜地址）放行
 * 明文 HTTP。而眼镜 IP 是眼镜**自报**的（CXR TOPIC_GLASSES_IP），几乎不可能是
 * 白名单里的 192.168.1.168 → HttpURLConnection 直连真实 IP 必抛 CleartextNotPermitted。
 * 与此同时，选路探测走 raw socket 探 adbd(5555)，不受明文策略管 → [ConnectionRouteManager.resolve]
 * **永远乐观选中 WiFi**，随后第一个 HTTP 请求被 NSC 拒 → 降级蓝牙隧道 + noteWifiFailure
 * → 下一次 resolve 又乐观选 WiFi → 又被拒……死循环。用户看到的就是
 * 「WiFi 明明连着，流量全走蓝牙」。
 *
 * 解法：让 HTTP 消费方连 127.0.0.1（NSC 白名单内），由本类转发到眼镜真实 IP。
 * 既打通 WiFi 路径，又不放宽明文边界——非回环地址仍被 NSC 全量拒绝。
 *
 * 转发模式与 [BtTunnelClient] 同款：每目标端口一个 ServerSocket、
 * 每连接独立线程双向透传、带空闲超时防半开连接钉死线程。
 */
class WifiHttpRelay {
    companion object {
        private const val TAG = "WifiRelay"

        /**
         * 本地端口由内核分配（bind 0）：不与蓝牙隧道区段（5556 起）和任何本机服务抢号，
         * 也没有「目标端口大 → 固定映射端口溢出 65535」的坑（固定映射在 targetPort
         * 接近 65535 时必然越界，已废弃）。眼镜 IP 变化时重绑换新端口：消费方每次
         * 操作都现调 resolveHttpEndpoint 拿当前端口；仍在飞的旧连接收到 connection
         * reset → 现成的「降级蓝牙重试」兜底接住，自愈。
         */
        private const val UPSTREAM_CONNECT_TIMEOUT_MS = 5000

        /** 单条中继连接的空闲超时（客户端半开兜底，同 BtTunnelClient 的取值理由） */
        private const val RELAY_IDLE_TIMEOUT_MS = 60_000

        private const val IO_BUF = 8192
    }

    private data class Relay(val targetIp: String, val server: ServerSocket)

    /** key = 眼镜端目标端口 */
    private val relays = ConcurrentHashMap<Int, Relay>()
    private val acceptThreads = ConcurrentHashMap<Int, Thread>()

    /**
     * 返回眼镜端 [targetPort] 在手机侧的回环中继端口；需要时启动/换址重绑。
     *
     * @param wifiIp 眼镜当前自报的真实 WiFi IP
     * @param targetPort 眼镜端目标端口（如 8848=WebServer）
     */
    @Synchronized
    fun endpointFor(wifiIp: String, targetPort: Int): Int {
        relays[targetPort]?.let { existing ->
            if (existing.targetIp == wifiIp && !existing.server.isClosed) {
                return existing.server.localPort
            }
            Log.i(TAG, "Rebinding relay for :$targetPort → $wifiIp (was ${existing.targetIp})")
            runCatching { existing.server.close() }
            relays.remove(targetPort)
        }
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", 0))
        }
        val relayPort = server.localPort
        relays[targetPort] = Relay(wifiIp, server)
        Log.i(TAG, "Relay 127.0.0.1:$relayPort → $wifiIp:$targetPort listening")

        val acceptThread = Thread {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break // server 已关闭
                }
                Thread { pump(client, wifiIp, targetPort) }
                    .apply { name = "wifi-relay-$targetPort-conn"; isDaemon = true; start() }
            }
        }.apply { name = "wifi-relay-$targetPort-accept"; isDaemon = true; start() }
        acceptThreads[targetPort] = acceptThread
        return relayPort
    }

    /**
     * 一条中继连接：上游 TCP 连接 + 双向透传。
     *
     * 上游 connect 放在 accept 之后：眼镜不可达（离网/端口没监听）时快速失败并
     * 关闭客户端 socket，HttpURLConnection 侧表现为 IOException——调用方已有的
     * 「WiFi 失败降级蓝牙隧道重试」兜底语义不变。
     */
    private fun pump(client: Socket, wifiIp: String, targetPort: Int) {
        var upstream: Socket? = null
        try {
            client.soTimeout = RELAY_IDLE_TIMEOUT_MS
            val up = Socket()
            up.connect(InetSocketAddress(wifiIp, targetPort), UPSTREAM_CONNECT_TIMEOUT_MS)
            up.tcpNoDelay = true
            client.tcpNoDelay = true
            upstream = up

            val upstreamIn = up.getInputStream()
            val upstreamOut = up.getOutputStream()
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()
            val done = AtomicBoolean(false)

            // 客户端 → 眼镜
            val t1 = Thread {
                try {
                    val buf = ByteArray(IO_BUF)
                    while (!done.get()) {
                        val n = clientIn.read(buf)
                        if (n == -1) break
                        upstreamOut.write(buf, 0, n)
                        upstreamOut.flush()
                    }
                } catch (_: IOException) {} // catch-ok: 正常退出路径（对端关闭/soTimeout），由 done+对端线程收尾
                done.set(true)
                runCatching { up.close() }
            }.apply { name = "wifi-relay-$targetPort-c2u"; isDaemon = true }

            // 眼镜 → 客户端
            val t2 = Thread {
                try {
                    val buf = ByteArray(IO_BUF)
                    while (!done.get()) {
                        val n = upstreamIn.read(buf)
                        if (n == -1) break
                        clientOut.write(buf, 0, n)
                        clientOut.flush()
                    }
                } catch (_: IOException) {} // catch-ok: 同上，反向读线程退出路径
                done.set(true)
                runCatching { client.close() }
            }.apply { name = "wifi-relay-$targetPort-u2c"; isDaemon = true }

            t1.start()
            t2.start()
            t1.join()
            t2.join(2000)
        } catch (e: Exception) {
            Log.w(TAG, "relay to $wifiIp:$targetPort failed: ${e.message}")
            runCatching { client.close() }
            runCatching { upstream?.close() }
        } finally {
            runCatching { client.close() }
            runCatching { upstream?.close() }
        }
    }

    /** 全部停止（随 ConnectionRouteManager 整体停机调用） */
    fun stopAll() {
        relays.values.forEach { runCatching { it.server.close() } } // catch-ok: 收尾路径，关闭失败无补救
        relays.clear()
        acceptThreads.values.forEach { it.interrupt() }
        acceptThreads.clear()
    }
}
