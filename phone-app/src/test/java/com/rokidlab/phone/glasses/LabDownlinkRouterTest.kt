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

    @Before
    fun setUp() {
        LabDownlinkRouter.resetForTest()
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
}
