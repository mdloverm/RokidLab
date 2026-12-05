package com.rokidlab.phone.ai.session.web

import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.SessionProjection
import com.rokidlab.phone.ai.session.SessionRecord
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 会话事件流 **Web/CLI 只读查看器**的路由核心（阶段四 4c-1，2026-12-01）。
 *
 * ★ 定位：手机起一个**绑定 0.0.0.0** 的极简 HTTP server（[SessionViewerServer]，
 *   2026-12-05 用户要求改为局域网可达；此前只绑 127.0.0.1 需 adb forward），局域网内
 *   PC 用浏览器/curl 直接消费。这是 DSH
 *   （deepseek-harness）`session-controller` 的「session/events 分页 + 访问控制」
 *   思路的 Kotlin 等价物，裁剪到本项目真正需要的三个面：
 *   - **会话清单**（哪些会话有事件流、多大、多新）；
 *   - **事件流分页读取**（`afterSeq` 游标 + `limit`，对齐 DSH 的 `hasMore/cursor`）；
 *   - **投影视图**（模型可见历史 + 每轮用量 —— 复用 [SessionProjection]，
 *     与 UI 轨迹页/记录图同源，不另造一套折叠逻辑）。
 *
 * ★ **写面只有一条**（4c-3 用户拍板）：`POST /run` 远程驱动一轮（text 经 UI 泳道，
 *   像用户手打一样出现在聊天里并正常落事件流）。除此之外仍是只读：事件流的写路径
 *   （append/压缩/裁剪）不因查看器在线而多出第二个入口 —— "看"绝不变成"改结构"。
 *   通道安全沿 4c-1 口径升级为（0.0.0.0 + token，局域网可达）：token 是唯一访问防线。
 *
 * ★ **纯 JVM**（org.json 在单测里有真实现）：路由、认证、分页、投影全部在本类，
 *   Android 侧只剩 socket 接线（[SessionViewerServer]）与数据源装配。单测直接驱动本类。
 *
 * ## 认证（0.0.0.0 + token；2026-12-05 局域网可达）
 *
 * token 由 server 启动时随机生成，**query 参数携带**（`?token=...`），完整 URL 打进
 * logcat。绑定 0.0.0.0 后局域网内任意设备都可触达本端口，token 是唯一访问防线 ——
 * 比较用 [MessageDigest.isEqual]（常数时间），不因为"有 token"就用 `==` 写习惯。
 *
 * ⚠️ 会话 id 白名单校验在本层做（`[A-Za-z0-9_-]{1,128}`）：id 会拼进文件路径
 * （`SessionLog.fileFor`），不能让 HTTP 请求里的任何字符进到路径里。
 */
internal class SessionViewerCore(
    private val token: String,
    private val source: SessionViewerSource,
) {

    /** 一次 HTTP 处理的结果（socket 层只管把它写出去） */
    data class Response(
        val status: String,
        val contentType: String,
        val body: String,
    )

    /**
     * 一次路由的结果（4c-2）：普通路由包成 [Handled] 由 socket 层一次写完；
     * [Follow] 是 **SSE 长连接**——响应头/心跳/断连都由 socket 层接管，
     * 核心层只回答"跟随哪个会话、从哪个 seq 开始"。
     * [Run] 是 4c-3 的**唯一写路由**：远程驱动一轮，socket 层拿到后转交
     * UI 泳道（像用户手打一样出现在聊天里），核心层只负责把参数校干净。
     */
    sealed class Outcome {
        data class Handled(val response: Response) : Outcome()
        data class Follow(val sessionId: String, val afterSeq: Long) : Outcome()
        data class Run(val text: String) : Outcome()
    }

    /** 事件流文件元信息（Android 侧从 `AgentSessionManager.sessionFiles` 装配） */
    data class SessionInfo(
        val id: String,
        val title: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
    )

    /** 数据源（读面；**没有**写面 —— 只读边界在类型上就封死了） */
    interface SessionViewerSource {
        /** 全部会话清单（按最近修改倒序；失败返回空） */
        fun listSessions(): List<SessionInfo>

        /** 某会话的全部事件记录（按 seq 升序；失败返回空） */
        fun records(sessionId: String): List<SessionRecord>
    }

    companion object {
        /** 会话 id 白名单：与落盘文件名的字符集一致，路径拼接的安全性在这里钉死 */
        private val SESSION_ID = Regex("[A-Za-z0-9_-]{1,128}")

        /** 单页事件条数上限（DSH 的 turnWindow 思路：一页别把几千条全倒给浏览器） */
        private const val MAX_PAGE = 500L
        private const val DEFAULT_PAGE = 200L

        private const val R_FORBIDDEN = "403 Forbidden"
        private const val R_NOT_FOUND = "404 Not Found"
        private const val R_BAD_REQUEST = "400 Bad Request"
        private const val R_NOT_IMPLEMENTED = "501 Not Implemented"
        private const val R_OK = "200 OK"
        private const val CT_JSON = "application/json; charset=utf-8"
        private const val CT_HTML = "text/html; charset=utf-8"
    }

    /**
     * 兼容入口（4c-1 语义不变，单测沿用）：把 [Outcome.Follow] 与 [Outcome.Run]
     * 收口成 501 —— 流式连接与远程驱动都需要 socket 层的接线
     * （SSE 帧写出 / run 处理器回调），本方法"一次请求一次响应"的形状给不了，
     * socket 层必须走 [route]。
     */
    fun handle(method: String, path: String, query: Map<String, String>): Response =
        when (val o = route(method, path, query)) {
            is Outcome.Handled -> o.response
            is Outcome.Follow ->
                Response(R_NOT_IMPLEMENTED, CT_JSON, errJson("follow requires SSE socket handling").toString())
            is Outcome.Run ->
                Response(R_NOT_IMPLEMENTED, CT_JSON, errJson("run requires a registered run handler").toString())
        }

    /**
     * 完整路由（4c-2/4c-3）：普通路由的判定全部收在这里；异常收口成 4xx/5xx 的约定不变，
     * 绝不向 socket 层抛。`path` 已去掉 query（socket 层拆好），`query` 的值已 URL 解码；
     * `body` 是 POST 请求的原始请求体（UTF-8 解码，GET 为 null）。
     */
    fun route(method: String, path: String, query: Map<String, String>, body: String? = null): Outcome {
        if (!tokenMatches(query["token"])) {
            return Outcome.Handled(Response(R_FORBIDDEN, CT_JSON, errJson("bad token").toString()))
        }
        return when {
            method.equals("GET", ignoreCase = true) -> getRoute(path, query)

            // 4c-3：唯一的写路由 —— 远程驱动一轮（UI 泳道，像用户手打一样）
            method.equals("POST", ignoreCase = true) && path == "/run" -> runOutcome(body)

            else -> Outcome.Handled(
                Response(R_NOT_IMPLEMENTED, CT_JSON, errJson("only GET or POST /run is supported").toString()),
            )
        }
    }

    /** GET 路由面（事件流是只读资源；4c-2 起 /follow 由 socket 层流式接管） */
    private fun getRoute(path: String, query: Map<String, String>): Outcome = when {
        path == "/ui" -> Outcome.Handled(Response(R_OK, CT_HTML, SessionViewerPage.html()))
        path == "/sessions" -> Outcome.Handled(Response(R_OK, CT_JSON, sessionsJson().toString()))

        // SSE 跟随（flat 路由，不在 /session/ 下）：会话 id 与游标经 query 传
        path == "/follow" -> followOutcome(query)

        path.startsWith("/session/") && path.endsWith("/events") -> {
            val id = sessionIdOf(path) ?: return Outcome.Handled(badSession(path))
            Outcome.Handled(eventsJson(id, query))
        }

        path.startsWith("/session/") && path.endsWith("/view") -> {
            val id = sessionIdOf(path) ?: return Outcome.Handled(badSession(path))
            Outcome.Handled(viewJson(id))
        }

        else -> Outcome.Handled(Response(R_NOT_FOUND, CT_JSON, errJson("no such route: $path").toString()))
    }

    /** `/follow` 的参数校验：session 白名单（同路径 id 口径）+ afterSeq 游标（缺省/非法都按 0） */
    private fun followOutcome(query: Map<String, String>): Outcome {
        val id = query["session"].orEmpty()
        if (!SESSION_ID.matches(id)) {
            return Outcome.Handled(Response(R_BAD_REQUEST, CT_JSON, errJson("invalid session id").toString()))
        }
        return Outcome.Follow(id, queryLong(query, "afterSeq", 0L))
    }

    /**
     * `POST /run` 的参数校验：body 是 `{"text": "..."}` JSON，text 非空。
     * 会话选择交给 UI 泳道（当前绑定会话），核心层不认 sessionId 参数 ——
     * 远程驱动的语义就是"在手机正开着的会话里跑"，与手打的唯一差别只有输入来源。
     */
    private fun runOutcome(body: String?): Outcome {
        if (body.isNullOrBlank()) {
            return Outcome.Handled(Response(R_BAD_REQUEST, CT_JSON, errJson("run requires a JSON body").toString()))
        }
        val text = runCatching { JSONObject(body).optString("text") }.getOrNull()
        if (text.isNullOrBlank()) {
            return Outcome.Handled(
                Response(R_BAD_REQUEST, CT_JSON, errJson("run requires non-blank \"text\" field").toString()),
            )
        }
        return Outcome.Run(text)
    }

    // ═══════════════════════ 路由实现 ═══════════════════════

    /** token 常数时间比较（null / 空串 / 长度不同都自然落 false 分支） */
    private fun tokenMatches(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8),
        )
    }

    /** `/session/<id>/events` / `/view` 的 id 提取；不合法返回 null（调方回 400） */
    private fun sessionIdOf(path: String): String? {
        // 形如 /session/<id>/events：去掉前缀与后缀后剩 <id>
        val id = path.removePrefix("/session/").substringBeforeLast('/')
        return if (SESSION_ID.matches(id)) id else null
    }

    private fun badSession(path: String) =
        Response(R_BAD_REQUEST, CT_JSON, errJson("invalid session id in path: $path").toString())

    private fun errJson(message: String): JSONObject = JSONObject().put("error", message)

    /** 会话清单：id + 标题 + 体积 + 修改时间（清单不读内容，几千条事件的会话也瞬间返回） */
    private fun sessionsJson(): JSONObject {
        val arr = JSONArray()
        source.listSessions().forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("sizeBytes", s.sizeBytes)
                    .put("mtimeMs", s.mtimeMs),
            )
        }
        return JSONObject()
            .put("sessions", arr)
            .put("serverTime", System.currentTimeMillis())
    }

    /**
     * 事件流分页（对齐 DSH 的 `hasMore/cursor`）：
     * `afterSeq` 游标 + `limit` 单页条数；`hasMore=true` 时客户端拿 `lastSeq` 当下一个游标。
     * 记录 JSON 直接用 [SessionLog.encode] —— 与落盘同源， wire 格式不会分叉。
     */
    private fun eventsJson(sessionId: String, query: Map<String, String>): Response {
        val afterSeq = queryLong(query, "afterSeq", 0L)
        val limit = queryLong(query, "limit", DEFAULT_PAGE).coerceIn(1L, MAX_PAGE).toInt()
        val all = source.records(sessionId)
        if (all.isEmpty() && !sessionExists(sessionId)) {
            return Response(R_NOT_FOUND, CT_JSON, errJson("no such session: $sessionId").toString())
        }
        val page = all.filter { it.seq > afterSeq }.take(limit)
        val records = JSONArray()
        page.forEach { r -> records.put(JSONObject(SessionLog.encode(r))) }
        val body = JSONObject()
            .put("sessionId", sessionId)
            .put("records", records)
            .put("hasMore", page.isNotEmpty() && all.last().seq > page.last().seq)
            .put("lastSeq", page.lastOrNull()?.seq ?: afterSeq)
            .put("total", all.size)
        return Response(R_OK, CT_JSON, body.toString())
    }

    /**
     * 投影视图：模型可见历史 + 每轮用量 + 记录规模。
     *
     * 复用 [SessionProjection]（与 UI 记录图、轨迹页同源）；trace 条目（需 `SessionText`
     * 注入上下文文案）不在这里给 —— 原始事件 `/events` 已经逐条可读，投影视图只补
     * "模型到底看到了什么"这个独特面。
     */
    private fun viewJson(sessionId: String): Response {
        val records = source.records(sessionId)
        if (records.isEmpty()) {
            return Response(R_NOT_FOUND, CT_JSON, errJson("no such session: $sessionId").toString())
        }
        val projection = SessionProjection(records)
        val history = JSONArray()
        projection.history().forEach { m ->
            history.put(
                JSONObject()
                    .put("role", m.role)
                    .put("text", m.content),
            )
        }
        val turns = JSONArray()
        projection.turnStats().forEach { t ->
            val o = JSONObject()
                .put("turn", t.turn)
                .put("replyChars", t.replyChars)
                .put("elapsedMs", t.elapsedMs ?: JSONObject.NULL)
                .put("reason", t.reason?.wire ?: JSONObject.NULL)
            t.promptTokens?.let { o.put("promptTokens", it) }
            t.completionTokens?.let { o.put("completionTokens", it) }
            t.modelCalls?.let { o.put("modelCalls", it) }
            t.promptCacheHitTokens?.let { o.put("cacheHitTokens", it) }
            turns.put(o)
        }
        val body = JSONObject()
            .put("sessionId", sessionId)
            .put("totalRecords", records.size)
            .put("chars", projection.chars())
            .put("hasDigest", projection.hasDigest())
            .put("history", history)
            .put("turns", turns)
        return Response(R_OK, CT_JSON, body.toString())
    }

    // ═══════════════════════ 小工具 ═══════════════════════

    private fun queryLong(query: Map<String, String>, key: String, fallback: Long): Long =
        query[key]?.toLongOrNull() ?: fallback

    /** "空 records 但文件存在"的判定借道清单（读内容前先看一眼目录，避免误 404 空会话） */
    private fun sessionExists(sessionId: String): Boolean =
        source.listSessions().any { it.id == sessionId }
}
