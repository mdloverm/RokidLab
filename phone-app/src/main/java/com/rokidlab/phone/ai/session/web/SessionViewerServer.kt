package com.rokidlab.phone.ai.session.web

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.AgentSessionManager
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.store.ChatStateHolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/**
 * 会话事件流 Web 查看器的 **socket 接线层**（4c-1；4c-2 加入 SSE 跟随）。
 *
 * 职责只剩三件事：监听、拆 HTTP 请求、把响应写出去 —— 全部业务判定（路由/认证/分页/
 * 投影）在 [SessionViewerCore]（纯 JVM，单测覆盖）。HTTP 解析沿 [com.rokidlab.phone.ai.AiuiProject]
 * 的 AixHttpServer 先例（手写极简 server；⚠️ 整个请求只建一个 BufferedReader）。
 * 4c-2：每连接一个线程（SSE 长连接不能占 accept 循环），`/follow` 转给
 * [SessionFollowStream]（回填 + 实时推送 + 心跳，纯 JVM 可单测）。
 *
 * ## 安全边界（4c-1 定案）
 *  - **只绑 127.0.0.1**：局域网内其它设备不可达，PC 经 `adb forward tcp:<port> tcp:<port>` 访问；
 *  - **随机 token**（每次启动重生成，32 位十六进制）：防同机其它进程扫描端口后白嫖读取；
 *  - **只读**：核心层没有任何写路由（见 SessionViewerCore 类注释）。
 *
 * ## 生命周期
 * 用户显式开/关（执行轨迹弹窗的「Web 查看」按钮），**不随 App 常驻** —— 长期监听的
 * 端口即使只有 localhost，也是一个不该默默存在的攻击面。`stop()` 后端口释放，
 * 重开会拿到**新的** token（旧 URL 立即失效，logcat 重新打印完整地址）。
 */
object SessionViewerServer {

    private const val TAG = "SessionViewer"

    private val server = AtomicReference<Server?>(null)

    /** 是否在监听 */
    val isRunning: Boolean get() = server.get() != null

    /** 当前访问地址（含 token；未启动 = null）。用户可见的 URL，剪贴板/日志都从这里拿 */
    val url: String? get() = server.get()?.url

    /**
     * 启动监听并返回访问地址。已在运行时**幂等**返回现有地址（不重启、不换 token）。
     * 端口被占/启动失败返回 null（调用方给失败提示）。
     */
    fun start(context: Context): String? {
        server.get()?.let { return it.url }
        val app = context.applicationContext
        return try {
            val s = Server(app)
            server.set(s)
            s.start()
            Log.i(TAG, "viewer started: ${s.url} (use: adb forward tcp:${s.port} tcp:${s.port})")
            s.url
        } catch (e: Exception) {
            Log.e(TAG, "viewer start failed", e)
            null
        }
    }

    /** 停止监听；未启动时无害 */
    fun stop() {
        val s = server.getAndSet(null) ?: return
        s.stop()
        Log.i(TAG, "viewer stopped")
    }

    /** 把当前访问地址复制到剪贴板（启动入口的配套动作：URL 太长，Toast 里读不清） */
    fun copyUrl(context: Context): Boolean {
        val u = url ?: return false
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("session viewer", u))
        return true
    }

    // ═══════════════════════ 监听实现 ═══════════════════════

    private class Server(private val app: Context) {

        private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort

        /** 32 位十六进制随机 token（每次启动重生成） */
        private val token: String = newToken()

        val url: String get() = "http://127.0.0.1:$port/ui?token=$token"

        private val running = AtomicReference(false)

        private val core = SessionViewerCore(
            token = token,
            source = object : SessionViewerCore.SessionViewerSource {
                override fun listSessions(): List<SessionViewerCore.SessionInfo> {
                    val titles = runCatching { currentTitles() }.getOrElse { emptyMap() }
                    return AgentSessionManager.sessionFiles(app).map {
                        SessionViewerCore.SessionInfo(it.id, titles[it.id].orEmpty(), it.sizeBytes, it.mtimeMs)
                    }
                }

                override fun records(sessionId: String): List<com.rokidlab.phone.ai.session.SessionRecord> =
                    AgentSessionManager.recordsOf(app, sessionId)
            },
        )

        /** 会话标题（UI 聊天层的状态；读不到 = 用 id 兜底，不影响事件流本身） */
        private fun currentTitles(): Map<String, String> =
            ChatStateHolder.sessions.associate { it.id to it.title }

        private val thread = Thread {
            running.set(true)
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    if (running.get()) Log.e(TAG, "accept error", e)
                    break
                }
                // 4c-2：per-connection 线程。SSE 跟随（/follow）是长连接——
                // 原串行 accept 循环里直接 handle 会让一条跟随连接堵死所有其它请求
                Thread { handle(client) }.apply {
                    name = "session-viewer-conn"
                    isDaemon = true
                }.start()
            }
        }.apply {
            name = "session-viewer-io"
            isDaemon = true
        }

        fun start() {
            thread.start()
        }

        fun stop() {
            running.set(false)
            runCatching { socket.close() }
        }

        /**
         * 单连接处理：读请求行 + 头 → 拆 path/query → 交给核心路由 → 写响应。
         *
         * 普通路由（[SessionViewerCore.Outcome.Handled]）一次写完即关；
         * `/follow`（[SessionViewerCore.Outcome.Follow]）转 [follow] 流式接管。
         * soTimeout 15s 只约束读请求头阶段，不影响 SSE 的持续写出。
         */
        private fun handle(client: Socket) {
            try {
                client.use { s ->
                    s.soTimeout = 15_000
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine()?.trim() ?: return
                    // 读完剩余请求头（审计修 2026-10-26 同款：复用同一个 reader）
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val parts = requestLine.split(" ")
                    if (parts.size < 2) {
                        write(s, SessionViewerCore.Response("400 Bad Request", "text/plain", "bad request"))
                        return
                    }
                    val method = parts[0]
                    val target = parts[1]
                    val path = target.substringBefore('?').substringBefore('#')
                    val query = parseQuery(target.substringAfter('?', ""))
                    val outcome = runCatching { core.route(method, path, query) }
                        .getOrElse {
                            Log.w(TAG, "request failed: $method $path", it)
                            SessionViewerCore.Outcome.Handled(
                                SessionViewerCore.Response("500 Internal Server Error", "text/plain", "internal error"),
                            )
                        }
                    when (outcome) {
                        is SessionViewerCore.Outcome.Handled -> write(s, outcome.response)
                        is SessionViewerCore.Outcome.Follow -> follow(s, outcome)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "connection error", e)
            }
        }

        /**
         * SSE 跟随连接（4c-2）：写 `text/event-stream` 响应头后把连接交给
         * [SessionFollowStream]（回填 + 实时推送 + 心跳），它返回即连接结束。
         * 订阅接 [SessionLog.addAppendObserver]（全局观察者）；会话过滤/去重在流内。
         */
        private fun follow(client: Socket, target: SessionViewerCore.Outcome.Follow) {
            val out = client.getOutputStream()
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n" +
                    "\r\n").toByteArray(Charsets.UTF_8),
            )
            out.flush()
            Log.i(TAG, "follow start: ${target.sessionId} afterSeq=${target.afterSeq}")
            SessionFollowStream(
                backfill = { AgentSessionManager.recordsOf(app, target.sessionId) },
                subscribe = { handler -> SessionLog.addAppendObserver(handler) },
            ).run(
                sessionId = target.sessionId,
                afterSeq = target.afterSeq,
                write = { chunk ->
                    out.write(chunk.toByteArray(Charsets.UTF_8))
                    out.flush()
                },
                stopped = { !running.get() || client.isClosed },
            )
            Log.i(TAG, "follow ended: ${target.sessionId}")
        }

        private fun parseQuery(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            val map = HashMap<String, String>()
            raw.split('&').forEach { pair ->
                if (pair.isEmpty()) return@forEach
                val kv = pair.split('=', limit = 2)
                val k = runCatching { URLDecoder.decode(kv[0], "UTF-8") }.getOrNull() ?: return@forEach
                val v = if (kv.size == 2) {
                    runCatching { URLDecoder.decode(kv[1], "UTF-8") }.getOrNull().orEmpty()
                } else ""
                map[k] = v
            }
            return map
        }

        private fun write(socket: Socket, r: SessionViewerCore.Response) {
            val bytes = r.body.toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 ${r.status}\r\n" +
                "Content-Type: ${r.contentType}\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            socket.getOutputStream().use { out ->
                out.write(head.toByteArray(Charsets.UTF_8))
                out.write(bytes)
                out.flush()
            }
        }

        private fun newToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val hex = "0123456789abcdef"
            val sb = StringBuilder(32)
            for (b in bytes) {
                sb.append(hex[(b.toInt() shr 4) and 0xf])
                sb.append(hex[b.toInt() and 0xf])
            }
            return sb.toString()
        }
    }
}
