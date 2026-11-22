package com.rokidlab.phone.glasses

import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.DownlinkMessage
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 下行路由的稳定性护栏（任务 #4）。
 *
 * 这些断言盯的不是「能不能发出去」，而是**「什么时候必须不发」**：
 * 未通告 / 会话死 / 官方频道 / 自举保活 / 全局开关关 / 发送失败 ——
 * 任一情形都必须回落 CXR。这是「保证现有功能不退化」的底线。
 */
class LabDownlinkRouterTest {

    private class FakeSender(
        @Volatile var active: Boolean = true,
        @Volatile var result: Boolean = true,
    ) : LabDownlinkRouter.Sender {
        val sent = ArrayList<Pair<Int, ByteArray>>()

        override fun isActive(): Boolean = active

        override fun send(streamId: Int, payload: ByteArray): Boolean {
            if (result) sent.add(streamId to payload)
            return result
        }
    }

    private lateinit var fake: FakeSender
    private val progressLogs = ArrayList<String>()

    /** 固定时钟：由用例自己推进，才能确定性断言「20 帧 / 15s」两个进度阈值 */
    private var fakeNowMs = 1_000_000L

    @Before
    fun setUp() {
        LabDownlinkRouter.resetForTest()
        progressLogs.clear()
        fakeNowMs = 1_000_000L
        LabDownlinkRouter.progressClock = { fakeNowMs }
        LabDownlinkRouter.progressLog = { progressLogs.add(it) }
        fake = FakeSender()
        LabDownlinkRouter.bindSender(fake)
    }

    @After
    fun tearDown() {
        LabDownlinkRouter.resetForTest()
    }

    @Test
    fun `without a topics announce every command stays on CXR`() {
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun `only topics announced by the glasses are routed`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE, LinkProtocol.TOPIC_TOOL_CONFIRM))
        assertTrue(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        assertTrue(LabDownlinkRouter.accepts(LinkProtocol.TOPIC_TOOL_CONFIRM))
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_HUD_CTRL))
    }

    @Test
    fun `always-CXR topics are rejected even if a broken peer announces them`() {
        // 纵深防御：自举/保活/官方频道绝不改道，哪怕对端通告错了
        val dangerous = setOf(
            AiChannel.TOPIC_LAB_DISCOVER,
            AiChannel.TOPIC_PING,
            AiChannel.TOPIC_PUSH_RESTART,
            LinkProtocol.TOPIC_HELLO_REQ,
            LinkProtocol.CXR_CHANNEL_AI,
            LinkProtocol.TOPIC_TTS_PCM,
        )
        LabDownlinkRouter.onTopics(dangerous + AiChannel.TOPIC_SHOW_IMAGE)
        dangerous.forEach { assertFalse("$it must stay on CXR", LabDownlinkRouter.accepts(it)) }
        assertTrue(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
    }

    @Test
    fun `session down clears the whitelist so commands fall back`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertTrue(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        LabDownlinkRouter.clearTopics()
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
    }

    @Test
    fun `announce is ignored when the session is not active`() {
        fake.active = false
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        fake.active = true
        assertFalse("late announce must not resurrect routing", LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
    }

    @Test
    fun `inactive session never routes even with a valid whitelist`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        fake.active = false
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
    }

    @Test
    fun `global kill switch falls everything back to CXR`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        LabDownlinkRouter.enabled = false
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
    }

    @Test
    fun `route picks the right stream and preserves topic plus caps bytes`() {
        LabDownlinkRouter.onTopics(
            setOf(
                AiChannel.TOPIC_SHOW_IMAGE,
                LinkProtocol.TOPIC_TOOL_CONFIRM,
                AiChannel.TOPIC_IMU_CTRL,
            )
        )
        val caps = byteArrayOf(0, 9, 0xFF.toByte(), 3)
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, caps))
        assertTrue(LabDownlinkRouter.route(LinkProtocol.TOPIC_TOOL_CONFIRM, caps))
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_IMU_CTRL, caps))
        assertEquals(3, fake.sent.size)
        assertEquals(Channels.MEDIA, fake.sent[0].first)
        assertEquals(Channels.CONFIRM, fake.sent[1].first)
        assertEquals(Channels.CTL, fake.sent[2].first)
        fake.sent.forEach { (_, payload) ->
            val decoded = DownlinkMessage.decode(payload)
            assertTrue("payload must decode", decoded != null)
            assertArrayEquals(caps, decoded!!.second)
        }
        assertEquals(AiChannel.TOPIC_SHOW_IMAGE, DownlinkMessage.decode(fake.sent[0].second)?.first)
    }

    @Test
    fun `send failure immediately disables routing so callers fall back to CXR`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        fake.result = false
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertFalse("failed route must clear whitelist", LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
    }

    @Test
    fun `rebinding a new client never inherits the previous whitelist`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        val next = FakeSender()
        LabDownlinkRouter.bindSender(next)
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
    }

    @Test
    fun `stale unbind cannot clear a newer binding`() {
        val stale = fake
        val next = FakeSender()
        LabDownlinkRouter.bindSender(next)
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        LabDownlinkRouter.unbindSender(stale)
        assertTrue("new binding must survive stale unbind", LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
    }

    @Test
    fun `unbinding the active sender clears all routing state`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        LabDownlinkRouter.unbindSender(fake)
        assertFalse(LabDownlinkRouter.accepts(AiChannel.TOPIC_SHOW_IMAGE))
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
    }

    @Test
    fun `snapshot reports the routing state`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertTrue(LabDownlinkRouter.snapshot().contains("topics=1"))
    }

    // ── 改道计数：真机第五轮后补，「没发 / 发了没到」要靠数字而不是反推 ──

    @Test
    fun `successful routes are counted with bytes and exposed in snapshot`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertEquals(0L, LabDownlinkRouter.routedCount())
        val caps = byteArrayOf(1, 2, 3)
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, caps))
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, caps))
        assertEquals(2L, LabDownlinkRouter.routedCount())
        assertEquals(2L, LabDownlinkRouter.windowRoutedCount())
        assertEquals(
            fake.sent.fold(0L) { acc, p -> acc + p.second.size },
            LabDownlinkRouter.routedByteCount(),
        )
        assertEquals(0L, LabDownlinkRouter.failureCount())
        assertTrue(LabDownlinkRouter.snapshot().contains("routed=2"))
    }

    @Test
    fun `send failure is counted separately and never counted as routed`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        fake.result = false
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertEquals(1L, LabDownlinkRouter.failureCount())
        assertEquals(0L, LabDownlinkRouter.routedCount())
        assertTrue(LabDownlinkRouter.snapshot().contains("failed=1"))
    }

    @Test
    fun `each announce closes the accounting window but keeps cumulative counters`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1))
        LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1))
        assertEquals(2L, LabDownlinkRouter.windowRoutedCount())
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertEquals("window must reset at each announce", 0L, LabDownlinkRouter.windowRoutedCount())
        assertEquals("cumulative counters must survive re-announce", 2L, LabDownlinkRouter.routedCount())
    }

    @Test
    fun `commands that stay on CXR by design are not counted as failures`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertFalse(LabDownlinkRouter.route(AiChannel.TOPIC_PING, byteArrayOf(1)))
        assertFalse(LabDownlinkRouter.route("never_announced", byteArrayOf(1)))
        assertEquals(0L, LabDownlinkRouter.routedCount())
        assertEquals(0L, LabDownlinkRouter.failureCount())
    }

    // ── 进度/收尾日志：第七轮真机「整段会话只看到通告时刻的 routed=0」修复 ──

    @Test
    fun `progress snapshot appears once the frame stride is reached`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        repeat(19) { assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1))) }
        assertTrue("19 帧不该打进度日志", progressLogs.isEmpty())
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertEquals("去掉 route 成功路径的进度日志就会红", 1, progressLogs.size)
        assertTrue(progressLogs[0].contains("routed=20"))
        assertTrue(progressLogs[0].contains("windowRouted=20"))
    }

    @Test
    fun `low traffic still reports progress after the time window`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertTrue("刚通告完且只有 1 帧时不该刷日志", progressLogs.isEmpty())
        fakeNowMs += LabDownlinkRouter.PROGRESS_INTERVAL_MS
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertEquals(1, progressLogs.size)
        assertTrue(progressLogs[0].contains("+2 routed=2"))
    }

    @Test
    fun `progress log reports incremental deltas instead of repeating totals`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        repeat(20) { assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1))) }
        repeat(19) { assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1))) }
        assertEquals("每帧都打日志会退化成刷屏", 1, progressLogs.size)
        fakeNowMs += LabDownlinkRouter.PROGRESS_INTERVAL_MS
        assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1)))
        assertEquals(2, progressLogs.size)
        assertTrue("第二条应按增量对账，实际=${progressLogs[1]}", progressLogs[1].contains("+20 routed=40"))
    }

    @Test
    fun `window end snapshot reports how many frames were routed before disconnect`() {
        LabDownlinkRouter.onTopics(setOf(AiChannel.TOPIC_SHOW_IMAGE))
        repeat(3) { assertTrue(LabDownlinkRouter.route(AiChannel.TOPIC_SHOW_IMAGE, byteArrayOf(1))) }
        LabDownlinkRouter.logWindowEnd("transport EOF")
        assertEquals(1, progressLogs.size)
        assertTrue(progressLogs[0].contains("transport EOF"))
        assertTrue(progressLogs[0].contains("windowRouted=3"))
        assertEquals("收尾快照不能清窗口，下一条通告还要结算", 3L, LabDownlinkRouter.windowRoutedCount())
    }
}
