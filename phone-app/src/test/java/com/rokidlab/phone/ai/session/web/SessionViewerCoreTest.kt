package com.rokidlab.phone.ai.session.web

import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.TurnEndReason
import com.rokidlab.phone.ai.session.TurnStart
import com.rokidlab.phone.ai.session.UserMessage
import com.rokidlab.phone.ai.session.ToolCall
import com.rokidlab.phone.ai.session.ToolResult
import com.rokidlab.phone.ai.session.AssistantMessage
import com.rokidlab.phone.ai.session.TurnEnd
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SessionViewerCore] 的路由/认证/分页单测（4c-1，纯 JVM）。
 *
 * 记录编码用真 [SessionLog.encode]（companion 纯函数，org.json 单测有真实现）——
 * 断言的是「Web 出的 JSON 与落盘 wire 格式同源」这个不变式，而不是 mock 一份形状。
 */
class SessionViewerCoreTest {

    private class FakeSource(
        private val sessions: List<SessionViewerCore.SessionInfo>,
        private val byId: Map<String, List<SessionRecord>>,
    ) : SessionViewerCore.SessionViewerSource {
        override fun listSessions(): List<SessionViewerCore.SessionInfo> = sessions
        override fun records(sessionId: String): List<SessionRecord> = byId[sessionId].orEmpty()
    }

    private val token = "tok123"

    private lateinit var records: List<SessionRecord>
    private lateinit var core: SessionViewerCore

    /** 便捷 GET：path 里的 `?a=b` 自动拆进 query map（核心层约定 path 不含 query） */
    private fun get(path: String, vararg query: Pair<String, String>): SessionViewerCore.Response {
        val params = HashMap<String, String>()
        path.substringAfter('?', "").split('&').forEach { pair ->
            if (pair.isNotEmpty()) {
                val kv = pair.split('=', limit = 2)
                params[kv[0]] = kv.getOrElse(1) { "" }
            }
        }
        query.forEach { params[it.first] = it.second }
        return core.handle("GET", path.substringBefore('?'), params)
    }

    @Before
    fun setup() {
        // 两轮对话：turn1 带 2 次工具循环，turn2 直接回复（含压缩前的完整形状）
        var seq = 0L
        var ts = 1000L
        fun next(e: com.rokidlab.phone.ai.session.SessionEvent): SessionRecord =
            SessionRecord(++seq, ts++, e)

        records = listOf(
            next(TurnStart(turn = 1)),
            next(UserMessage(turn = 1, text = "北京今天天气如何？")),
            next(ToolCall(turn = 1, callId = "c1", name = "get_weather", args = "{\"city\":\"北京\"}")),
            next(ToolResult(turn = 1, callId = "c1", name = "get_weather", content = "晴 25 度")),
            next(AssistantMessage(turn = 1, text = "北京今天晴，25 度。")),
            next(TurnEnd(turn = 1, reason = TurnEndReason.COMPLETED, promptTokens = 100, completionTokens = 20, modelCalls = 2)),
            next(TurnStart(turn = 2)),
            next(UserMessage(turn = 2, text = "谢谢")),
            next(AssistantMessage(turn = 2, text = "不客气")),
            next(TurnEnd(turn = 2, reason = TurnEndReason.COMPLETED)),
        )
        core = SessionViewerCore(
            token = token,
            source = FakeSource(
                sessions = listOf(
                    SessionViewerCore.SessionInfo("s1", "测试会话", 1234, 5000L),
                    SessionViewerCore.SessionInfo("s2", "", 100, 4000L),
                ),
                byId = mapOf("s1" to records),
            ),
        )
    }

    // ═══════════════════════ 认证 ═══════════════════════

    @Test
    fun `missing token is forbidden`() {
        val r = core.handle("GET", "/sessions", emptyMap())
        assertTrue(r.status.startsWith("403"))
        assertTrue(JSONObject(r.body).has("error"))
    }

    @Test
    fun `wrong token is forbidden`() {
        val r = get("/sessions", "token" to "nope")
        assertTrue(r.status.startsWith("403"))
    }

    @Test
    fun `correct token passes`() {
        val r = get("/sessions", "token" to token)
        assertTrue(r.status.startsWith("200"))
    }

    // ═══════════════════════ 路由判定 ═══════════════════════

    @Test
    fun `non GET is 501`() {
        val r = core.handle("POST", "/sessions", mapOf("token" to token))
        assertTrue(r.status.startsWith("501"))
    }

    @Test
    fun `unknown route is 404`() {
        val r = get("/whatever", "token" to token)
        assertTrue(r.status.startsWith("404"))
    }

    @Test
    fun `path traversal session id is 400`() {
        // `.` `%` `/` 都进不了白名单 —— id 里的任何字符都带不出文件路径
        val r = core.handle("GET", "/session/..%2Fsecret/events", mapOf("token" to token))
        assertTrue(r.status.startsWith("400"))
    }

    @Test
    fun `unknown session events is 404`() {
        val r = get("/session/ghost/events", "token" to token)
        assertTrue(r.status.startsWith("404"))
    }

    @Test
    fun `unknown session view is 404`() {
        val r = get("/session/ghost/view", "token" to token)
        assertTrue(r.status.startsWith("404"))
    }

    // ═══════════════════════ 会话清单 ═══════════════════════

    @Test
    fun `sessions listing shape`() {
        val j = JSONObject(get("/sessions", "token" to token).body)
        val arr = j.getJSONArray("sessions")
        assertEquals(2, arr.length())
        val first = arr.getJSONObject(0)
        assertEquals("s1", first.getString("id"))
        assertEquals("测试会话", first.getString("title"))
        assertEquals(1234L, first.getLong("sizeBytes"))
        assertEquals(5000L, first.getLong("mtimeMs"))
        assertTrue(j.has("serverTime"))
    }

    // ═══════════════════════ 事件分页 ═══════════════════════

    @Test
    fun `events first page has hasMore and lastSeq cursor`() {
        val j = JSONObject(get("/session/s1/events?limit=4", "token" to token).body)
        assertEquals(4, j.getJSONArray("records").length())
        assertTrue(j.getBoolean("hasMore"))
        assertEquals(4L, j.getLong("lastSeq"))
        assertEquals(10, j.getInt("total"))
        // 记录 JSON 与落盘 wire 格式同源（SessionLog.encode 产地）
        val first = j.getJSONArray("records").getJSONObject(0)
        assertEquals("turn_start", first.getString("type"))
        assertEquals(1L, first.getLong("seq"))
    }

    @Test
    fun `events afterSeq cursor continues and ends with hasMore false`() {
        val page1 = JSONObject(get("/session/s1/events?limit=6", "token" to token).body)
        assertTrue(page1.getBoolean("hasMore"))
        val page2 = JSONObject(
            get("/session/s1/events?limit=6&afterSeq=" + page1.getLong("lastSeq"), "token" to token).body,
        )
        assertEquals(4, page2.getJSONArray("records").length())
        assertFalse(page2.getBoolean("hasMore"))
        assertEquals(10L, page2.getLong("lastSeq"))
        // 游标不重不漏：两页 seq 拼起来 = 全量
        val seqs = page1.getJSONArray("records").let { a -> (0 until a.length()).map { a.getJSONObject(it).getLong("seq") } } +
            page2.getJSONArray("records").let { a -> (0 until a.length()).map { a.getJSONObject(it).getLong("seq") } }
        assertEquals((1L..10L).toList(), seqs)
    }

    @Test
    fun `events limit is capped at MAX_PAGE`() {
        val j = JSONObject(get("/session/s1/events?limit=99999", "token" to token).body)
        assertEquals(10, j.getJSONArray("records").length())
        assertFalse(j.getBoolean("hasMore"))
    }

    @Test
    fun `empty session file still answers events if listed`() {
        // 空会话（有文件无记录）不该被误判 404
        val j = JSONObject(get("/session/s2/events", "token" to token).body)
        assertEquals(0, j.getJSONArray("records").length())
        assertFalse(j.getBoolean("hasMore"))
        assertEquals(0L, j.getLong("lastSeq"))
    }

    @Test
    fun `tool call record carries wire fields`() {
        val j = JSONObject(get("/session/s1/events?limit=10", "token" to token).body)
        val arr = j.getJSONArray("records")
        val recs = (0 until arr.length()).map { arr.getJSONObject(it) }
        val rec = recs.first { it.optString("type") == "tool_call" }
        assertEquals("get_weather", rec.getString("name"))
        assertEquals("c1", rec.getString("callId"))
        // 工具返回的 content 也在同一条 wire 格式里
        val result = recs.first { it.optString("type") == "tool_result" }
        assertEquals("晴 25 度", result.getString("content"))
    }

    // ═══════════════════════ 投影视图 ═══════════════════════

    @Test
    fun `view exposes model visible history pairing`() {
        val j = JSONObject(get("/session/s1/view", "token" to token).body)
        val history = j.getJSONArray("history")
        // user / assistant / user / assistant —— 工具事件不进模型历史
        assertEquals(4, history.length())
        assertEquals("user", history.getJSONObject(0).getString("role"))
        assertEquals("北京今天天气如何？", history.getJSONObject(0).getString("text"))
        assertEquals("assistant", history.getJSONObject(1).getString("role"))
    }

    @Test
    fun `view exposes per turn usage`() {
        val j = JSONObject(get("/session/s1/view", "token" to token).body)
        val turns = j.getJSONArray("turns")
        assertEquals(2, turns.length())
        val t1 = turns.getJSONObject(0)
        assertEquals(1, t1.getInt("turn"))
        assertEquals(100, t1.getInt("promptTokens"))
        assertEquals(20, t1.getInt("completionTokens"))
        assertEquals(2, t1.getInt("modelCalls"))
        assertEquals("completed", t1.getString("reason"))
        // turn2 没有用量数字 —— "没有这个字段" 而不是 "0"
        val t2 = turns.getJSONObject(1)
        assertFalse(t2.has("promptTokens"))
        assertEquals(10, j.getInt("totalRecords"))
    }

    // ═══════════════════════ SSE 跟随路由（4c-2） ═══════════════════════

    @Test
    fun `follow without token is forbidden`() {
        val o = core.route("GET", "/follow", emptyMap())
        o as SessionViewerCore.Outcome.Handled
        assertTrue(o.response.status.startsWith("403"))
    }

    @Test
    fun `follow parses session and afterSeq`() {
        val o = core.route("GET", "/follow", mapOf("token" to token, "session" to "s1", "afterSeq" to "7"))
        assertEquals(SessionViewerCore.Outcome.Follow("s1", 7L), o)
    }

    @Test
    fun `follow afterSeq defaults to zero and invalid falls back`() {
        val missing = core.route("GET", "/follow", mapOf("token" to token, "session" to "s1"))
        assertEquals(SessionViewerCore.Outcome.Follow("s1", 0L), missing)
        val invalid = core.route("GET", "/follow", mapOf("token" to token, "session" to "s1", "afterSeq" to "abc"))
        assertEquals(SessionViewerCore.Outcome.Follow("s1", 0L), invalid)
    }

    @Test
    fun `follow rejects invalid session id`() {
        val o = core.route("GET", "/follow", mapOf("token" to token, "session" to "../evil"))
        o as SessionViewerCore.Outcome.Handled
        assertTrue(o.response.status.startsWith("400"))
    }

    @Test
    fun `follow rejects missing session param`() {
        val o = core.route("GET", "/follow", mapOf("token" to token))
        o as SessionViewerCore.Outcome.Handled
        assertTrue(o.response.status.startsWith("400"))
    }

    @Test
    fun `follow via handle falls back to 501`() {
        // handle 的"一次请求一次响应"形状给不了流式；socket 层必须走 route
        val r = get("/follow", "token" to token, "session" to "s1")
        assertTrue(r.status.startsWith("501"))
    }

    // ═══════════════════════ 远程驱动路由（4c-3） ═══════════════════════

    /** 便捷 POST：body 原样传给 route */
    private fun post(path: String, body: String?, vararg query: Pair<String, String>): SessionViewerCore.Outcome =
        core.route("POST", path.substringBefore('?'), HashMap(query.toMap()) + mapOf("token" to token), body)

    @Test
    fun `run parses text from json body`() {
        val o = post("/run", "{\"text\":\"查一下天气\"}")
        // 原样携带（trim 由 server 侧回调前做）；会话选择交给 UI 泳道，核心不认 sessionId
        assertEquals(SessionViewerCore.Outcome.Run("查一下天气"), o)
    }

    @Test
    fun `run without token is forbidden`() {
        val o = core.route("POST", "/run", emptyMap(), "{\"text\":\"hi\"}")
        o as SessionViewerCore.Outcome.Handled
        assertTrue(o.response.status.startsWith("403"))
    }

    @Test
    fun `run via GET is not found`() {
        // /run 只在 POST 面存在；GET 面没有这个路由（404 而非 501 —— "没这路由"比"方法不对"更准确）
        val o = core.route("GET", "/run", mapOf("token" to token))
        o as SessionViewerCore.Outcome.Handled
        assertTrue(o.response.status.startsWith("404"))
    }

    @Test
    fun `run rejects missing blank or malformed body`() {
        val missing = post("/run", null)
        missing as SessionViewerCore.Outcome.Handled
        assertTrue(missing.response.status.startsWith("400"))

        val blank = post("/run", "{\"text\":\"   \"}")
        blank as SessionViewerCore.Outcome.Handled
        assertTrue(blank.response.status.startsWith("400"))

        val noField = post("/run", "{\"cmd\":\"hi\"}")
        noField as SessionViewerCore.Outcome.Handled
        assertTrue(noField.response.status.startsWith("400"))

        val malformed = post("/run", "{not json")
        malformed as SessionViewerCore.Outcome.Handled
        assertTrue(malformed.response.status.startsWith("400"))
    }

    @Test
    fun `run via handle without body channel degrades to 400`() {
        // handle 没有 body 通道（兼容入口），POST /run 到它这里拿不到 text → 400；
        // 真正的 Run 分派只有走 route（带 body）的 socket 层能触发
        val r = core.handle("POST", "/run", mapOf("token" to token))
        assertTrue(r.status.startsWith("400"))
    }

    // ═══════════════════════ HTML 页 ═══════════════════════

    @Test
    fun `ui route serves html without token leak`() {
        val r = get("/ui", "token" to token)
        assertTrue(r.status.startsWith("200"))
        assertTrue(r.contentType.contains("text/html"))
        assertTrue(r.body.contains("会话事件流"))
        // token 只经 query 传递，页面本身不应嵌入它（页面 JS 从 location.search 取）
        assertFalse(r.body.contains(token))
    }
}
