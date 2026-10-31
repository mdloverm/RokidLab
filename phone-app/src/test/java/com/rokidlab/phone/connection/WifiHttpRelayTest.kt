package com.rokidlab.phone.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * WiFi HTTP 回环中继（2026-10-31 修复「眼镜连了 WiFi 但流量全走蓝牙」）的行为锁定。
 *
 * 根因背景见 [WifiHttpRelay] 类注释：NSC 明文白名单只放回环，眼镜自报真实 IP 直连
 * 必被 CleartextNotPermitted 打回蓝牙。本测试在纯 JVM 上验证中继的真实转发语义
 * （优化结果 == 未优化结果：走中继的字节流必须与直连等价）。
 */
class WifiHttpRelayTest {

    /** 起一个逐字节回显服务，返回监听端口；随测试结束自动关闭 */
    private fun startEchoServer(): ServerSocket =
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { server ->
            Thread {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        return@Thread
                    }
                    Thread {
                        try {
                            val input = client.getInputStream()
                            val output = client.getOutputStream()
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                output.write(buf, 0, n)
                                output.flush()
                            }
                        } catch (_: IOException) {
                        } finally {
                            runCatching { client.close() }
                        }
                    }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

    @Test
    fun `relay forwards bytes end to end like a direct connection`() {
        val echo = startEchoServer()
        val relay = WifiHttpRelay()
        try {
            val relayPort = relay.endpointFor("127.0.0.1", echo.localPort)

            val payload = "POST /server/upload HTTP-fake-body-20261031".toByteArray(Charsets.UTF_8)
            val client = Socket(InetAddress.getLoopbackAddress(), relayPort)
            client.soTimeout = 10_000
            client.getOutputStream().apply { write(payload); flush() }
            val received = ByteArray(payload.size)
            var off = 0
            while (off < payload.size) {
                val n = client.getInputStream().read(received, off, payload.size - off)
                assertTrue("中继提前断流：已收 $off/${payload.size}", n > 0)
                off += n
            }
            assertEquals("经中继转发的字节流必须与直连完全等价", String(payload), String(received))
            client.close()
        } finally {
            runCatching { echo.close() }
            relay.stopAll()
        }
    }

    @Test
    fun `upstream refused surfaces as closed connection for fast fallback`() {
        // 找一个"没人监听"的端口：临时监听拿号后立刻释放（存在竞态，实际碰撞概率极低）
        val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val relay = WifiHttpRelay()
        try {
            val relayPort = relay.endpointFor("127.0.0.1", deadPort)
            // 回环 accept 永远立即成功（NSC 视角"连上了"），上游拒绝必须在客户端侧表现为
            // 读到 EOF 或异常 —— 这正是 AiuiProject「降级蓝牙隧道重试」兜底的触发前提。
            val client = Socket(InetAddress.getLoopbackAddress(), relayPort)
            client.soTimeout = 10_000
            runCatching {
                client.getOutputStream().write('X'.code)
                client.getOutputStream().flush()
            } // 上游拒绝时泵线程可能先关客户端，写入失败属正常路径
            val outcome = runCatching { client.getInputStream().read() }
            assertTrue(
                "上游拒绝时应返回 EOF(-1) 或抛 IOException，实际 outcome=$outcome",
                outcome.getOrDefault(-1) == -1 || outcome.exceptionOrNull() is IOException,
            )
            client.close()
        } finally {
            relay.stopAll()
        }
    }

    @Test
    fun `same target and ip reuses the same endpoint`() {
        val relay = WifiHttpRelay()
        try {
            val first = relay.endpointFor("10.0.0.1", 8848)
            val second = relay.endpointFor("10.0.0.1", 8848)
            assertEquals("同一目标端口的重复解析必须复用同一监听（不泄漏 ServerSocket）", first, second)
        } finally {
            relay.stopAll()
        }
    }

    @Test
    fun `stopAll closes listeners so later connections fail`() {
        val echo = startEchoServer()
        val relay = WifiHttpRelay()
        val relayPort = relay.endpointFor("127.0.0.1", echo.localPort)
        relay.stopAll()
        // 监听已关：新建连接必须失败（而不是挂到已死的端口上）
        val outcome = runCatching {
            Socket(InetAddress.getLoopbackAddress(), relayPort).close()
        }
        assertTrue("stopAll 后新连接应被拒绝", outcome.isFailure)
        runCatching { echo.close() }
    }
}
