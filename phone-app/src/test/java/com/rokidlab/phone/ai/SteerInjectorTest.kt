package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.session.AgentSessionStore
import com.rokidlab.phone.ai.session.AgentTurn
import com.rokidlab.phone.ai.session.MessageSource
import com.rokidlab.phone.ai.session.SessionLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * [SteerInjector] 的不变式（2026-11-22 插话链路：忙时弹窗第三项「插话，不打断」）。
 *
 * 组件纯 JVM，依赖经参数注入 —— 这里用真实的 [AgentSessionStore]（临时目录事件流）
 * 当 [AgentTurn] 工厂，顺手锁住与事件流的接缝形状（评审决策①②的落点）：
 *
 *  1. 落盘形态 = 独立轮的 TurnStart(INTERJECT) + UserMessage(INTERJECT)，
 *     轮号由事件流分配（UI 侧不领号）；
 *  2. 开关关 / 会话未绑定 = 什么都不发生（不落盘、不 trace）—— 插话不假装注入了；
 *  3. `historyForRequest(在飞轮)` 包含插话轮、连续两条轮号递增 —— 插话不打断在飞回合，
 *     但下一轮请求装配能自动带上（评审决策③的消费语义）。
 */
class SteerInjectorTest {

    private lateinit var dir: File
    private lateinit var file: File
    private var now = 1_000_000L
    private val traces = mutableListOf<AgentStep>()

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "steer-injector-test-${System.nanoTime()}")
        dir.mkdirs()
        file = File(dir, "s.jsonl")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun newStore(): AgentSessionStore = AgentSessionStore(SessionLog(file) { now })

    /** 直接从事件流文件读全部事件（wire 往返视角，绕开 store 的派生视图） */
    private fun fileEvents() = SessionLog(file) { now }.read().map { it.event }

    /** 生产侧同款工厂：beginTurn(INTERJECT) 包成句柄（AgentSessionManager 的内部形态） */
    private fun startTurnOf(store: AgentSessionStore): () -> AgentTurn? = {
        AgentTurn(store, store.beginTurn(MessageSource.INTERJECT), MessageSource.INTERJECT)
    }

    @Test
    fun `落盘成独立轮 - TurnStart 与 UserMessage 都是 INTERJECT 且 trace 留痕`() {
        val store = newStore()
        val turn = SteerInjector.persist(
            startTurn = startTurnOf(store),
            text = "顺便把按钮改成蓝色",
            enabled = true,
            onTrace = { traces.add(it) },
        )
        // 轮号由事件流分配（首个 turn = 1），UI 气泡 turn=null 不与此冲突
        assertEquals(1, turn)
        val events = fileEvents()
        val turnStart = events.filterIsInstance<com.rokidlab.phone.ai.session.TurnStart>().single()
        assertEquals(MessageSource.INTERJECT, turnStart.source)
        val user = events.filterIsInstance<com.rokidlab.phone.ai.session.UserMessage>().single()
        assertEquals("顺便把按钮改成蓝色", user.text)
        assertEquals(MessageSource.INTERJECT, user.source)
        // trace：框架行、带轮号 key（多条插话互不覆盖）
        assertEquals(1, traces.size)
        assertEquals(AgentStep.Kind.FRAMEWORK, traces[0].kind)
        assertEquals("fw:interject_1", traces[0].key)
    }

    @Test
    fun `记忆关闭时不落盘也不 trace`() {
        val store = newStore()
        val turn = SteerInjector.persist(
            startTurn = startTurnOf(store),
            text = "不该出现",
            enabled = false,
            onTrace = { traces.add(it) },
        )
        assertNull(turn)
        assertTrue(fileEvents().isEmpty())
        assertTrue(traces.isEmpty())
    }

    @Test
    fun `会话未绑定时返回 null 且不 trace`() {
        val turn = SteerInjector.persist(
            startTurn = { null },
            text = "落不进去",
            enabled = true,
            onTrace = { traces.add(it) },
        )
        assertNull(turn)
        assertTrue(traces.isEmpty())
    }

    @Test
    fun `historyForRequest 排除在飞轮但包含插话轮 - 连续两条轮号递增`() {
        val store = newStore()
        // 第 1 轮：正常完成
        now += 1
        val t1 = AgentTurn(store, store.beginTurn(MessageSource.TEXT), MessageSource.TEXT)
        t1.userMessage("帮我写个网站")
        t1.finish(com.rokidlab.phone.ai.session.TurnEndReason.COMPLETED, "好的")
        // 第 2 轮：在飞（只落了 user 原话，还没回复）
        val t2 = AgentTurn(store, store.beginTurn(MessageSource.TEXT), MessageSource.TEXT)
        t2.userMessage("用深色主题")
        // 生成期间用户插话 → 独立成第 3 轮（不打断第 2 轮、不抢它的号）
        val t3 = SteerInjector.persist(
            startTurn = startTurnOf(store),
            text = "对了导航栏要固定在顶部",
            enabled = true,
        )
        assertEquals(3, t3)
        assertEquals(2, t2.turn)
        assertTrue(t3!! > t2.turn)
        // 请求装配（在飞轮被排除）：插话轮在、在飞轮的 user 原话不在 —— 插话不打断也不丢
        val history = store.historyForRequest(excludeTurn = t2.turn)
        val texts = history.map { it.content }
        assertTrue(texts.contains("帮我写个网站"))
        assertTrue(texts.contains("对了导航栏要固定在顶部"))
        assertTrue(!texts.contains("用深色主题"))
    }

    @Test
    fun `多条插话逐条落盘轮号递增`() {
        val store = newStore()
        val a = SteerInjector.persist(startTurn = startTurnOf(store), text = "第一条", enabled = true)
        val b = SteerInjector.persist(startTurn = startTurnOf(store), text = "第二条", enabled = true)
        assertEquals(1, a)
        assertEquals(2, b)
    }

    @Test
    fun `插话轮跨重启重建 - wire 往返保持 INTERJECT`() {
        // 写入后立刻释放（同落盘生产路径：事件流是唯一事实源）
        newStore().let { store ->
            SteerInjector.persist(startTurn = startTurnOf(store), text = "重启后还在", enabled = true)
        }
        // 同一文件重开 = 模拟重启：形状必须经 SessionLog 解析往返后原样保留
        val events = fileEvents()
        val turnStart = events.filterIsInstance<com.rokidlab.phone.ai.session.TurnStart>().single()
        val user = events.filterIsInstance<com.rokidlab.phone.ai.session.UserMessage>().single()
        assertEquals(MessageSource.INTERJECT, turnStart.source)
        assertEquals(MessageSource.INTERJECT, user.source)
        assertEquals("重启后还在", user.text)
        // 重建后请求装配仍带得上（进程被杀不丢插话）
        assertTrue(newStore().historyForRequest(excludeTurn = 0).any { it.content == "重启后还在" })
    }
}
