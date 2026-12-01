package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.session.AssistantMessage
import com.rokidlab.phone.ai.session.ProjectionRegistry
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.TurnEnd
import com.rokidlab.phone.ai.session.TurnEndReason
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * native status adapter 单测（阶段 B 第一批，2026-11-24）。
 *
 * 判据来自官方 token-meter 源码（HEAD 4b399c39）：tokenUsage 4 桶不相交、同轮采样
 * 替换不叠加（addReplacing）、contextPressure 独立 last-wins 槽位；Lab 的摊平启发式
 * 与采样完整性规则见 DshStatusProjections 文件头差异声明。
 */
class DshStatusProjectionsTest {

    private var seqCounter = 0L

    private fun end(
        turn: Int,
        prompt: Int?,
        completion: Int? = null,
        cacheHit: Int? = null,
        calls: Int? = null,
    ) = SessionRecord(
        // 真实 SessionLog 的 seq 全会话唯一单调——同轮重复 TurnEnd 也是不同 seq
        //（用 turn*10 合成会让"同轮替换"用例撞上假 seq 冲突，第一次写错在这里）
        seq = ++seqCounter,
        ts = 0L,
        event = TurnEnd(
            turn = turn,
            reason = TurnEndReason.COMPLETED,
            promptTokens = prompt,
            completionTokens = completion,
            promptCacheHitTokens = cacheHit,
            modelCalls = calls,
        ),
    )

    private fun other() = SessionRecord(++seqCounter, 0L, AssistantMessage(turn = 1, text = "hi"))

    private fun totalsJson(json: String): JSONObject = JSONObject(json)

    // ── tokenUsage 折叠 ──────────────────────────────────────

    @Test
    fun `complete sample folds into four disjoint buckets`() {
        val driver = newDriver()
        // prompt 1000，其中 400 命中缓存 → 未命中 600；输出 200；cacheWrite 恒 0
        driver.onRecord("s", end(1, 1000, 200, 400, 1))
        val totals = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_TOKEN_USAGE }.second)
        assertEquals(600, totals.getInt("uncachedInputTokens"))
        assertEquals(200, totals.getInt("outputTokens"))
        assertEquals(400, totals.getInt("cacheReadTokens"))
        assertEquals(0, totals.getInt("cacheWriteTokens"))
    }

    @Test
    fun `cache hit above prompt clamps uncached at zero`() {
        val driver = newDriver()
        driver.onRecord("s", end(1, 100, 50, 500, 1))
        val totals = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_TOKEN_USAGE }.second)
        assertEquals(0, totals.getInt("uncachedInputTokens"))
        assertEquals(500, totals.getInt("cacheReadTokens"))
    }

    @Test
    fun `incomplete sample is ignored entirely`() {
        val reg = ProjectionRegistry<SessionRecord> { it.seq }
        val h = reg.register(DshStatusProjections.tokenUsage())
        val before = h.stateOf("s")
        // prompt 有、completion 缺 → 服务端没给全 → 整轮不计（不兜 0）
        reg.drive("s", end(1, 1000, null, null, 1))
        assertSame(before, h.stateOf("s"))
        // 反向：completion 有、prompt 缺同样不计
        reg.drive("s", end(1, null, 50, null, 1))
        assertSame(before, h.stateOf("s"))
    }

    @Test
    fun `non turn-end events are ignored with same reference`() {
        val reg = ProjectionRegistry<SessionRecord> { it.seq }
        val h = reg.register(DshStatusProjections.tokenUsage())
        val before = h.stateOf("s")
        reg.drive("s", other())
        reg.drive("s", other())
        assertSame(before, h.stateOf("s"))
    }

    @Test
    fun `same turn re-report replaces not accumulates`() {
        val driver = newDriver()
        // 官方 addReplacing：同 (turn) 的重复 TurnEnd（中断补记等路径）替换旧采样
        driver.onRecord("s", end(1, 1000, 200, 0, 1))
        driver.onRecord("s", end(1, 2000, 300, 0, 1))
        val totals = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_TOKEN_USAGE }.second)
        assertEquals(2000, totals.getInt("uncachedInputTokens"))
        assertEquals(300, totals.getInt("outputTokens"))
    }

    @Test
    fun `different turns accumulate`() {
        val driver = newDriver()
        driver.onRecord("s", end(1, 1000, 200, 100, 1))
        driver.onRecord("s", end(2, 800, 100, 0, 1))
        val totals = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_TOKEN_USAGE }.second)
        assertEquals(1000 - 100 + 800, totals.getInt("uncachedInputTokens"))
        assertEquals(300, totals.getInt("outputTokens"))
        assertEquals(100, totals.getInt("cacheReadTokens"))
    }

    // ── contextPressure 折叠 ─────────────────────────────────

    @Test
    fun `single call pressure equals prompt tokens exactly`() {
        val driver = newDriver()
        driver.onRecord("s", end(1, 9000, 100, null, 1))
        val view = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_CONTEXT_PRESSURE }.second)
        assertEquals(9000, view.getInt("pressureTokens"))
    }

    @Test
    fun `multi call turn averages prompt per call`() {
        val driver = newDriver()
        // 轮合计 9100 / 2 次调用 → 4550（官方口径是最近一次请求，Lab 只有轮合计，摊平）
        driver.onRecord("s", end(1, 9100, 100, null, 2))
        val view = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_CONTEXT_PRESSURE }.second)
        assertEquals(4550, view.getInt("pressureTokens"))
    }

    @Test
    fun `pressure is last wins across turns`() {
        val driver = newDriver()
        driver.onRecord("s", end(1, 9000, 100, null, 1))
        driver.onRecord("s", end(2, 5000, 100, null, 1))
        val view = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_CONTEXT_PRESSURE }.second)
        assertEquals(5000, view.getInt("pressureTokens"))
        // official contextPressure summary=false：不出现在摘要键集
        val reg = ProjectionRegistry<SessionRecord> { it.seq }
        reg.register(DshStatusProjections.contextPressure())
        assertFalse(reg.summaryKeys().contains(DshStatusProjections.KEY_CONTEXT_PRESSURE))
    }

    @Test
    fun `pressure without usage stays untouched`() {
        val reg = ProjectionRegistry<SessionRecord> { it.seq }
        val h = reg.register(DshStatusProjections.contextPressure())
        reg.drive("s", end(1, null, null, null, null))
        assertNull((h.stateOf("s") as Map<*, *>)["pressureTokens"])
        // view JSON 初始为空对象（官方：可选字段缺席）
        assertEquals("{}", DshStatusProjections.viewJson(h.stateOf("s")))
    }

    @Test
    fun `viewJson 展示序列化永不抛（重放旧 schema 软失败）`() {
        // P1-6：presenter display-only 纪律——自定义 Map 的 toString() 抛错时
        // 降级成空对象，不许把整条历史重放打断。
        val evil = object : AbstractMap<String, Any>() {
            override val entries: Set<Map.Entry<String, Any>>
                get() = throw RuntimeException("legacy schema (unreadable entries)")
        }
        assertEquals("{}", DshStatusProjections.viewJson(evil))
        assertEquals("{}", DshStatusProjections.viewJson(null))
        assertEquals("{}", DshStatusProjections.viewJson("not a map"))
    }

    // ── 引用稳定性（官方发布抑制的判据） ────────────────────

    @Test
    fun `view reference is stable across ignored events`() {
        val reg = ProjectionRegistry<SessionRecord> { it.seq }
        reg.register(DshStatusProjections.tokenUsage())
        reg.register(DshStatusProjections.contextPressure())
        reg.drive("s", end(1, 1000, 200, 0, 1))
        val before = reg.snapshot("s")
        reg.drive("s", other())
        val after = reg.snapshot("s")
        assertSame(before.values[DshStatusProjections.KEY_TOKEN_USAGE], after.values[DshStatusProjections.KEY_TOKEN_USAGE])
        assertSame(before.values[DshStatusProjections.KEY_CONTEXT_PRESSURE], after.values[DshStatusProjections.KEY_CONTEXT_PRESSURE])
    }

    // ── 驱动：冷重放 / 增量 / checkpoint / 广告 ─────────────

    private val pushes = ArrayList<Triple<String, String, Long>>()
    private val saved = ArrayList<Pair<String, Map<String, ProjectionRegistry.CheckpointRow>>>()
    private val histories = HashMap<String, List<SessionRecord>>()

    private fun newDriver(): DshStatusDriver {
        pushes.clear()
        saved.clear()
        return DshStatusDriver(
            push = { key, json, seq -> pushes.add(Triple(key, json, seq)) },
            saveCheckpoint = { sid, rows -> saved.add(sid to rows) },
            loadHistory = { sid -> histories[sid] ?: emptyList() },
        )
    }

    @Test
    fun `cold replay pushes final views once not per event`() {
        val trigger = end(2, 800, 100, 0, 1)
        histories["s"] = listOf(end(1, 1000, 200, 0, 1), other(), trigger)
        val driver = newDriver()
        // 触发记录与历史最后一条同实例（真实语义：append 先落盘后派发，read 必含它）
        driver.onRecord("s", trigger)
        val usagePushes = pushes.filter { it.first == DshStatusProjections.KEY_TOKEN_USAGE }
        val pressurePushes = pushes.filter { it.first == DshStatusProjections.KEY_CONTEXT_PRESSURE }
        // 重放期间静默：每个键只在重放结束时推一次终值
        assertEquals(1, usagePushes.size)
        assertEquals(1, pressurePushes.size)
        val totals = totalsJson(usagePushes[0].second)
        assertEquals(1800, totals.getInt("uncachedInputTokens"))
        val pressure = totalsJson(pressurePushes[0].second)
        // last-wins：turn2 的 800 盖过 turn1 的 1000
        assertEquals(800, pressure.getInt("pressureTokens"))
        // checkpoint 写回包含两个键
        val rows = saved.last().second
        assertTrue(rows.containsKey(DshStatusProjections.KEY_TOKEN_USAGE))
        assertTrue(rows.containsKey(DshStatusProjections.KEY_CONTEXT_PRESSURE))
    }

    @Test
    fun `incremental records push only changed keys with monotonic seq`() {
        val driver = newDriver()
        driver.onRecord("s", end(1, 1000, 200, 0, 1))
        pushes.clear()
        driver.onRecord("s", end(2, 900, 100, 0, 1))
        val keys = pushes.map { it.first }
        assertTrue(keys.contains(DshStatusProjections.KEY_TOKEN_USAGE))
        assertTrue(keys.contains(DshStatusProjections.KEY_CONTEXT_PRESSURE))
        assertFalse(keys.contains(DshStatusProjections.KEY_LAB_CONTEXT_WINDOW))
        // 每键 seq 单调
        for (key in keys.toSet()) {
            val seqs = pushes.filter { it.first == key }.map { it.third }
            assertEquals(seqs.sorted(), seqs)
        }
        // 忽略事件（非 TurnEnd）不产生任何推送
        pushes.clear()
        driver.onRecord("s", other())
        assertTrue(pushes.isEmpty())
    }

    @Test
    fun `session switch replays the new session from scratch`() {
        val driver = newDriver()
        driver.onRecord("s1", end(1, 1000, 200, 0, 1))
        val trigger = end(1, 5000, 500, 0, 1)
        histories["s2"] = listOf(trigger)
        driver.onRecord("s2", trigger)
        // 新会话的终值是 s2 的，不带 s1 的残留
        val totals = totalsJson(pushes.last { it.first == DshStatusProjections.KEY_TOKEN_USAGE }.second)
        assertEquals(5000, totals.getInt("uncachedInputTokens"))
        // 两个会话各自写回 checkpoint
        assertEquals(listOf("s1", "s2"), saved.map { it.first })
    }

    @Test
    fun `context window advertisement dedupes and publishes unknown`() {
        val driver = newDriver()
        driver.advertiseContextWindow(8000)
        driver.advertiseContextWindow(8000)
        assertEquals(1, pushes.size)
        assertEquals(8000, totalsJson(pushes[0].second).getInt("contextWindow"))
        driver.advertiseContextWindow(4000)
        assertEquals(2, pushes.size)
        driver.advertiseContextWindow(null)
        assertEquals(3, pushes.size)
        assertEquals("{}", pushes[2].second)
        // seq 按键单调
        val seqs = pushes.map { it.third }
        assertEquals(seqs.sorted(), seqs)
    }

    @Test
    fun `checkpoint rows roundtrip through restore`() {
        val reg = ProjectionRegistry<SessionRecord> { it.seq }
        reg.register(DshStatusProjections.tokenUsage())
        reg.register(DshStatusProjections.contextPressure())
        val record = end(1, 1000, 200, 400, 1)
        reg.drive("s", record)
        val rows = reg.checkpoint("s")
        // 官方 restore 语义：events = 从 baseSeq 起的连续尾部；checkpoint 行 seq=10，
        // 尾部日志 [seq10] 从 baseSeq=1 起 → 行可用（seq ≤ endSeq），无需重折
        val restored = reg.restore(rows, listOf(record), baseSeq = 1L)
        val totals = restored.snapshot.values[DshStatusProjections.KEY_TOKEN_USAGE] as Map<*, *>
        assertEquals(600, (totals["uncachedInputTokens"] as Number).toInt())
        val pressure = restored.snapshot.values[DshStatusProjections.KEY_CONTEXT_PRESSURE] as Map<*, *>
        assertEquals(1000, (pressure["pressureTokens"] as Number).toInt())
    }

    @Test
    fun `checkpoint rejects garbage state rows`() {
        // parseState 的守卫：坏行返回 null（restore 时整行丢弃重折，不把垃圾当现值）
        val def = DshStatusProjections.tokenUsage()
        assertNull(def.parseState?.invoke(mapOf("totals" to mapOf("uncachedInputTokens" to "not-a-number"))))
        val pressureDef = DshStatusProjections.contextPressure()
        assertNull(pressureDef.parseState?.invoke(mapOf("pressureTokens" to -1)))
    }
}
