package com.rokidlab.phone.ai.session.web

import com.rokidlab.phone.ai.session.SessionEvent
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.TurnStart
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [SessionFollowStream] 的单测（4c-2，纯 JVM）。
 *
 * 记录编码用真 [SessionLog.encode]（与落盘 wire 格式同源）；会话身份借
 * [SessionLog.sessionId]（只读文件名，不落盘的日志实例即可造）。
 * 实时路径需要后台线程跑 run、主线程投喂事件 —— 用小的 heartbeatMs + await 轮询
 * 控制时长，不引入额外的并发框架。
 */
class SessionFollowStreamTest {

    private var seq = 0L
    private var ts = 1000L

    private fun record(event: SessionEvent = TurnStart(turn = 1)) =
        SessionRecord(++seq, ts++, event)

    /** 不落盘的日志实例：sessionId() 只读文件名，观察者路径用不到文件本身 */
    private fun log(name: String) = SessionLog(File("unused", "$name.jsonl"))

    /** 无观察动作的订阅源（回填-only 用例） */
    private fun noopSubscribe(h: (SessionLog, SessionRecord) -> Unit): () -> Unit = { }

    /** 测试用订阅源：存下 handler 手动投喂；记录退订是否执行 */
    private class FakeBus {
        @Volatile var handler: ((SessionLog, SessionRecord) -> Unit)? = null
        @Volatile var unsubscribed = false

        fun subscribe(h: (SessionLog, SessionRecord) -> Unit): () -> Unit {
            handler = h
            return {
                unsubscribed = true
                handler = null
            }
        }

        fun emit(l: SessionLog, r: SessionRecord) = handler?.invoke(l, r)
    }

    /** 轮询等待条件成立（毫秒级超时）；失败直接断言 */
    private fun await(timeoutMs: Long = 2000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) {
                assertTrue("await timeout", false)
            }
            Thread.sleep(5)
        }
    }

    // ═══════════════════════ 回填 ═══════════════════════

    @Test
    fun `backfill emits records after cursor in seq order`() {
        val r1 = record(); val r2 = record(); val r3 = record()
        val out = mutableListOf<String>()
        // 乱序给 —— 回填输出必须 seq 升序
        SessionFollowStream(
            backfill = { listOf(r3, r1, r2) },
            subscribe = ::noopSubscribe,
        ).run("s1", 0L, { out.add(it) }, stopped = { true })

        assertEquals(3, out.size)
        val seqs = out.map { JSONObject(it.removePrefix("data: ").trim()).getLong("seq") }
        assertEquals(listOf(1L, 2L, 3L), seqs)
        // SSE 帧形状：data 前缀 + 空行结尾
        assertTrue(out[0].startsWith("data: {"))
        assertTrue(out[0].endsWith("\n\n"))
    }

    @Test
    fun `backfill skips records at or below cursor`() {
        val r1 = record(); val r2 = record(); val r3 = record()
        val out = mutableListOf<String>()
        SessionFollowStream(
            backfill = { listOf(r1, r2, r3) },
            subscribe = ::noopSubscribe,
        ).run("s1", afterSeq = 2L, write = { out.add(it) }, stopped = { true })

        assertEquals(1, out.size)
        assertEquals(3L, JSONObject(out[0].removePrefix("data: ").trim()).getLong("seq"))
    }

    @Test
    fun `backfill wire format matches session log encode`() {
        val r = record(TurnStart(turn = 7))
        val out = mutableListOf<String>()
        SessionFollowStream(
            backfill = { listOf(r) },
            subscribe = ::noopSubscribe,
        ).run("s1", 0L, { out.add(it) }, stopped = { true })

        // 流出的 JSON 与落盘编码逐字节同源（含 SSE data 前缀）
        assertEquals("data: " + SessionLog.encode(r) + "\n\n", out[0])
        assertEquals(7, JSONObject(out[0].removePrefix("data: ").trim()).getInt("turn"))
    }

    // ═══════════════════════ 实时推送 ═══════════════════════

    @Test
    fun `realtime records are pushed after backfill`() {
        val bus = FakeBus()
        val r1 = record()
        val out = mutableListOf<String>()
        val stop = AtomicBoolean(false)
        val stream = SessionFollowStream(
            backfill = { listOf(r1) },
            subscribe = bus::subscribe,
            heartbeatMs = 60_000L,
        )
        val t = Thread { stream.run("s1", 0L, { out.add(it) }, { stop.get() }) }
        t.start()
        try {
            await { bus.handler != null }
            val r2 = record()
            bus.emit(log("s1"), r2)
            await { out.size >= 2 }
            assertEquals(2L, JSONObject(out[1].removePrefix("data: ").trim()).getLong("seq"))
        } finally {
            stop.set(true)
            t.join(2000)
        }
    }

    @Test
    fun `records from other sessions are filtered out`() {
        val bus = FakeBus()
        val out = mutableListOf<String>()
        val stop = AtomicBoolean(false)
        val stream = SessionFollowStream(
            backfill = { emptyList() },
            subscribe = bus::subscribe,
            heartbeatMs = 60_000L,
        )
        val t = Thread { stream.run("s1", 0L, { out.add(it) }, { stop.get() }) }
        t.start()
        try {
            await { bus.handler != null }
            bus.emit(log("s2"), record()) // 别的会话在写
            bus.emit(log("s1"), record()) // 本会话
            await { out.size >= 1 }
            Thread.sleep(50) // 给"多出的s2事件"一个该出现而未出现的机会
            assertEquals(1, out.size)
            assertEquals(2L, JSONObject(out[0].removePrefix("data: ").trim()).getLong("seq"))
        } finally {
            stop.set(true)
            t.join(2000)
        }
    }

    @Test
    fun `duplicate seq is not re-emitted after backfill`() {
        // 竞态形状：订阅先注册，事件先入队；回填又把它带了一遍 —— seq 过滤兜底
        val bus = FakeBus()
        val r1 = record()
        val out = mutableListOf<String>()
        val stop = AtomicBoolean(false)
        val stream = SessionFollowStream(
            backfill = { listOf(r1) },
            subscribe = bus::subscribe,
            heartbeatMs = 60_000L,
        )
        val t = Thread { stream.run("s1", 0L, { out.add(it) }, { stop.get() }) }
        t.start()
        try {
            await { bus.handler != null }
            bus.emit(log("s1"), r1) // 与回填重复
            await { out.size >= 1 }
            Thread.sleep(50)
            assertEquals(1, out.size) // 只剩回填那份
        } finally {
            stop.set(true)
            t.join(2000)
        }
    }

    // ═══════════════════════ 心跳与退出 ═══════════════════════

    @Test
    fun `heartbeat ping is emitted when idle`() {
        val bus = FakeBus()
        val out = mutableListOf<String>()
        val stop = AtomicBoolean(false)
        val stream = SessionFollowStream(
            backfill = { emptyList() },
            subscribe = bus::subscribe,
            heartbeatMs = 30L,
        )
        val t = Thread { stream.run("s1", 0L, { out.add(it) }, { stop.get() }) }
        t.start()
        try {
            await { out.isNotEmpty() }
            assertEquals(": ping\n\n", out[0])
        } finally {
            stop.set(true)
            t.join(2000)
        }
    }

    @Test
    fun `stopped flag terminates and unsubscribes`() {
        val bus = FakeBus()
        val out = mutableListOf<String>()
        SessionFollowStream(
            backfill = { emptyList() },
            subscribe = bus::subscribe,
        ).run("s1", 0L, { out.add(it) }, stopped = { true })
        assertTrue(out.isEmpty())
        assertTrue(bus.unsubscribed)
        assertNull(bus.handler)
    }

    @Test
    fun `write failure terminates run and unsubscribes`() {
        val bus = FakeBus()
        val r1 = record()
        val out = mutableListOf<String>()
        val stop = AtomicBoolean(false)
        val stream = SessionFollowStream(
            backfill = { listOf(r1) },
            subscribe = bus::subscribe,
            heartbeatMs = 60_000L,
        )
        val t = Thread {
            stream.run("s1", 0L, { chunk ->
                out.add(chunk)
                if (out.size >= 2) throw java.io.IOException("client gone")
            }, { stop.get() })
        }
        t.start()
        try {
            await { bus.handler != null }
            bus.emit(log("s1"), record()) // 第二次写出时抛断连
            t.join(2000)
            assertTrue(!t.isAlive)
        } finally {
            stop.set(true)
            t.join(500)
        }
        assertTrue(bus.unsubscribed)
    }

    // ═══════════════════════ 订阅顺序 ═══════════════════════

    @Test
    fun `event written during backfill is not lost`() {
        // 订阅先于回填注册：回填读取期间恰好落盘的事件先入队，drain 时照常发出 —— 不丢
        val bus = FakeBus()
        val during = record() // seq 1
        val emitted = CountDownLatch(1)
        val stop = AtomicBoolean(false)
        val out = mutableListOf<String>()
        val stream = SessionFollowStream(
            backfill = {
                bus.handler?.invoke(log("s1"), during) // 模拟"回填读取期间恰好落盘"
                emptyList()
            },
            subscribe = bus::subscribe,
            heartbeatMs = 60_000L,
        )
        val t = Thread {
            stream.run("s1", 0L, { chunk ->
                out.add(chunk)
                emitted.countDown()
            }, { stop.get() })
        }
        t.start()
        try {
            assertTrue(emitted.await(2, TimeUnit.SECONDS))
            assertEquals(1L, JSONObject(out[0].removePrefix("data: ").trim()).getLong("seq"))
        } finally {
            stop.set(true)
            t.join(2000)
        }
    }
}
