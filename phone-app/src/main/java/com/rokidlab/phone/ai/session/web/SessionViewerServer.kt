package com.rokidlab.phone.ai.session.web

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.AgentSessionManager
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.store.ChatStateHolder
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/**
 * 会话事件流 Web 查看器的 **socket 接线层**（4c-1；4c-2 加入 SSE 跟随；4c-3 加入远程驱动）。
 *
 * 职责只剩三件事：监听、拆 HTTP 请求、把响应写出去 —— 全部业务判定（路由/认证/分页/
 * 投影/驱动参数）在 [SessionViewerCore]（纯 JVM，单测覆盖）。HTTP 解析字节级拆分
 * （头 ASCII + body 按精确字节数，见 handle 注释）。4c-2：每连接一个线程（SSE 长连接
 * 不能占 accept 循环），`/follow` 转给 [SessionFollowStream]（回填 + 实时推送 + 心跳，
 * 纯 JVM 可单测）。4c-3：`POST /run` 经 start() 注册的 onRun 回调进 UI 泳道。
 *
 * ## 安全边界（4c-1 定案；2026-12-05 用户要求改为局域网可达）
 *  - **绑定 0.0.0.0**（所有网卡）：局域网内其它设备可直接访问，URL 里的 host 是手机当前
 *    的局域网 IPv4（WiFi 网卡优先；拿不到局域网地址时回退 127.0.0.1，仅本机可用）；
 *  - **随机 token**（每次启动重生成，32 位十六进制）：是局域网模式下**唯一**的访问防线 ——
 *    URL 含 token 即等于钥匙，不要把带 token 的完整地址发到不可信的群里；
 *  - **只读 + 单条驱动路由**：GET 面只读；唯一写路由是 4c-3 的 `POST /run`
 *    （text 进 UI 泳道，与手打同一条通道，审批/门禁语义原样生效）。
 *    ⚠️ 局域网可达后，任何拿到 token 的设备都能通过 /run 驱动聊天，请知悉。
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
     *
     * `onRun` 是 4c-3 远程驱动的执行回调（POST /run）：text 进 UI 泳道，
     * 返回 false = 忙时拒绝（服务端回 409）。null = 未接驱动通道，/run 回 501。
     */
    fun start(context: Context, onRun: ((String) -> Boolean)? = null): String? {
        server.get()?.let { return it.url }
        val app = context.applicationContext
        return try {
            val s = Server(app, onRun)
            server.set(s)
            s.start()
            Log.i(TAG, "viewer started: ${s.url} (LAN reachable, token required)")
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

    private class Server(private val app: Context, private val runHandler: ((String) -> Boolean)?) {

        /** 绑定所有网卡（2026-12-05 用户要求局域网可达）；防线只剩 URL 里的随机 token */
        private val socket = ServerSocket(0, 4, InetAddress.getByName("0.0.0.0"))
        val port: Int get() = socket.localPort

        /** 32 位十六进制随机 token（每次启动重生成） */
        private val token: String = newToken()

        /**
         * 访问地址（含 token）。host **每次读取时动态解析**当前局域网 IPv4：换网/重连 WiFi
         * 后再复制一次就是新地址（端口与 token 不变，旧地址在换网后可能失效）。
         * 拿不到局域网地址（飞行模式/纯蜂窝）时回退 127.0.0.1，仅本机可用。
         */
        val url: String get() = "http://${lanHost()}:$port/ui?token=$token"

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
         * 单连接处理（4c-3 改**字节级解析**）：读请求行 + 头（ASCII 安全）→
         * 按 Content-Length 精确读 body（UTF-8）→ 交给核心路由 → 分派结果。
         *
         * 为什么不能再靠 BufferedReader：字符流读 body 时"字符数 ≠ 字节数"
         * （中文 JSON 请求体），按字节数读字符会多读或少读。头与 body 分两段、
         * 头用 ASCII 解码、body 按精确字节数读出后整体 UTF-8 解码，边界就闭合了。
         * 普通路由（[SessionViewerCore.Outcome.Handled]）一次写完即关；
         * `/follow`（Follow）转 [follow] 流式接管；`/run`（Run）转 [run]。
         */
        private fun handle(client: Socket) {
            try {
                client.use { s ->
                    s.soTimeout = 15_000
                    val input = s.getInputStream()
                    val head = readHead(input) ?: return
                    val headText = String(head, Charsets.US_ASCII)
                    val lines = headText.split("\r\n")
                    val requestLine = lines.firstOrNull()?.trim() ?: return
                    var contentLength = 0
                    for (line in lines.drop(1)) {
                        val idx = line.indexOf(':')
                        if (idx > 0 &&
                            line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)
                        ) {
                            contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                        }
                    }
                    // body 按声明的精确字节数读（对端异常提前断流时读到多少算多少）
                    val body = if (contentLength > 0) {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(buf, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                        String(buf, 0, read, Charsets.UTF_8)
                    } else ""
                    val parts = requestLine.split(" ")
                    if (parts.size < 2) {
                        write(s, SessionViewerCore.Response("400 Bad Request", "text/plain", "bad request"))
                        return
                    }
                    val method = parts[0]
                    val target = parts[1]
                    val path = target.substringBefore('?').substringBefore('#')
                    val query = parseQuery(target.substringAfter('?', ""))
                    val outcome = runCatching { core.route(method, path, query, body) }
                        .getOrElse {
                            Log.w(TAG, "request failed: $method $path", it)
                            SessionViewerCore.Outcome.Handled(
                                SessionViewerCore.Response("500 Internal Server Error", "text/plain", "internal error"),
                            )
                        }
                    when (outcome) {
                        is SessionViewerCore.Outcome.Handled -> write(s, outcome.response)
                        is SessionViewerCore.Outcome.Follow -> follow(s, outcome)
                        is SessionViewerCore.Outcome.Run -> run(s, outcome)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "connection error", e)
            }
        }

        /** 读到头部结束（连续 CRLFCRLF）为止的原始字节；EOF / 头超 64KB 返回 null */
        private fun readHead(input: java.io.InputStream): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                val arr = out.toByteArray()
                if (arr.size >= 4 &&
                    arr[arr.size - 4] == '\r'.code.toByte() &&
                    arr[arr.size - 3] == '\n'.code.toByte() &&
                    arr[arr.size - 2] == '\r'.code.toByte() &&
                    arr[arr.size - 1] == '\n'.code.toByte()
                ) return arr
                if (out.size() > 64 * 1024) return null
            }
        }

        /**
         * 远程驱动（4c-3）：回调进 UI 泳道（ChatScreen 注册；像用户手打一样出现在
         * 聊天里并正常落事件流），回调返回 false = 忙时拒绝（回 409，不排队 ——
         * 远程驱动方自己决定要不要重试，这与 UI 侧的排队条语义不同源）。
         * 响应先行写回，再执行回调（回调是同步判定 + 内部异步派发，不会阻塞本连接）。
         */
        private fun run(client: Socket, target: SessionViewerCore.Outcome.Run) {
            val handler = runHandler
            if (handler == null) {
                write(
                    client,
                    SessionViewerCore.Response(
                        "501 Not Implemented",
                        "application/json; charset=utf-8",
                        "{\"error\":\"run handler not registered\"}",
                    ),
                )
                return
            }
            val accepted = runCatching { handler(target.text.trim()) }.getOrElse {
                Log.w(TAG, "run handler crashed", it)
                false
            }
            val status = if (accepted) "202 Accepted" else "409 Conflict"
            write(
                client,
                SessionViewerCore.Response(
                    status,
                    "application/json; charset=utf-8",
                    if (accepted) "{\"accepted\":true}" else "{\"accepted\":false,\"error\":\"busy\"}",
                ),
            )
            Log.i(TAG, "remote run ${if (accepted) "accepted" else "rejected (busy)"}: ${target.text.take(60)}")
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

        /**
         * 手机当前局域网 IPv4（纯函数式的探测，无副作用）：WiFi 网卡（wlan/ap 开头）
         * 优先，其次任意已连接网卡的站点内地址；没有则返回 127.0.0.1（本机回退）。
         */
        private fun lanHost(): String = runCatching {
            val candidates = java.net.NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nif ->
                    nif.inetAddresses.asSequence()
                        .filterIsInstance<java.net.Inet4Address>()
                        .filter { it.isSiteLocalAddress }
                        .map { nif.name to it.hostAddress.orEmpty() }
                }
                .filter { (_, addr) -> addr.isNotBlank() }
                .toList()
            val wlan = candidates.firstOrNull { (name, _) -> name.startsWith("wlan") || name.startsWith("ap") }
            (wlan ?: candidates.firstOrNull())?.second
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
    }
}
