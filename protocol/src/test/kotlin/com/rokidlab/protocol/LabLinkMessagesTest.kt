package com.rokidlab.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 下行消息 / ctl 控制消息编解码契约（任务 #4）。
 * 断言都盯「不改旧载荷」这条不变式：topic 与 caps 字节必须逐字节往返。
 */
class LabLinkMessagesTest {

    @Test
    fun `downlink roundtrip preserves topic and caps bytes byte-for-byte`() {
        val caps = byteArrayOf(0x00, 0x01, 0xFF.toByte(), 'a'.code.toByte(), 0x00)
        val decoded = DownlinkMessage.decode(
            DownlinkMessage.encode("rokidlab_show_image", caps)
        )
        assertNotNull(decoded)
        assertEquals("rokidlab_show_image", decoded!!.first)
        assertArrayEquals(caps, decoded.second)
    }

    @Test
    fun `downlink supports empty caps used by signal-only commands`() {
        val decoded = DownlinkMessage.decode(DownlinkMessage.encode("tts_stop", ByteArray(0)))
        assertNotNull(decoded)
        assertEquals("tts_stop", decoded!!.first)
        assertEquals(0, decoded.second.size)
    }

    @Test
    fun `downlink roundtrip supports unicode topic`() {
        val topic = "自定义指令"
        val decoded = DownlinkMessage.decode(DownlinkMessage.encode(topic, byteArrayOf(7)))
        assertEquals(topic, decoded?.first)
        assertArrayEquals(byteArrayOf(7), decoded?.second)
    }

    @Test
    fun `downlink decoder never confuses a control message for data`() {
        // 关键不变式：ctl 流复用同一条流，两种消息必须靠首字节硬隔离
        assertNull(DownlinkMessage.decode(ControlMessage.topicsRequest()))
        assertNull(DownlinkMessage.decode(ControlMessage.topicsAnnounce(setOf("a"))))
    }

    @Test
    fun `downlink decoder rejects truncated header zero length and nonzero high bytes`() {
        assertNull(DownlinkMessage.decode(ByteArray(0)))
        assertNull(DownlinkMessage.decode(ByteArray(4)))
        assertNull(DownlinkMessage.decode(byteArrayOf(0, 0, 0, 0))) // topicLen=0
        assertNull(DownlinkMessage.decode(byteArrayOf(0, 0, 0, 5, 'a'.code.toByte()))) // 声明 5B 实到 1B
        assertNull(DownlinkMessage.decode(byteArrayOf(1, 0, 0, 1, 'a'.code.toByte()))) // 高位非 0
    }

    @Test
    fun `downlink encoder rejects empty or oversized topic`() {
        try {
            DownlinkMessage.encode("", ByteArray(0))
            fail("empty topic must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            DownlinkMessage.encode("x".repeat(DownlinkMessage.MAX_TOPIC_LEN + 1), ByteArray(0))
            fail("oversized topic must be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `topics request is recognized and is not mistaken for an announce`() {
        val req = ControlMessage.topicsRequest()
        assertTrue(ControlMessage.isTopicsRequest(req))
        assertNull(ControlMessage.parseTopics(req))
        assertFalse(ControlMessage.isTopicsRequest(ControlMessage.topicsAnnounce(emptySet())))
    }

    @Test
    fun `topics announce roundtrip is order independent`() {
        val topics = setOf("rokidlab_show_image", "rokidlab_hud_ctrl", "rokidlab_tool_confirm")
        val decoded = ControlMessage.parseTopics(ControlMessage.topicsAnnounce(topics))
        assertEquals(topics, decoded)
    }

    @Test
    fun `empty topics announce is a valid result distinct from not-an-announce`() {
        assertEquals(emptySet<String>(), ControlMessage.parseTopics(ControlMessage.topicsAnnounce(emptySet())))
        assertNull(ControlMessage.parseTopics("LABCTL/1 SOMETHING".toByteArray()))
        assertNull(ControlMessage.parseTopics(DownlinkMessage.encode("tts_stop", ByteArray(0))))
    }

    @Test
    fun `topics announce rejects malformed lists and illegal topic names`() {
        assertNull(ControlMessage.parseTopics("LABCTL/1 TOPICS a,,b".toByteArray()))
        assertNull(ControlMessage.parseTopics("LABCTL/1 TOPICS a,".toByteArray()))
        try {
            ControlMessage.topicsAnnounce(setOf("a,b"))
            fail("comma in topic must be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `wear report roundtrip distinguishes folded from worn`() {
        assertEquals(true, ControlMessage.parseWear(ControlMessage.wearReport(true)))
        assertEquals(false, ControlMessage.parseWear(ControlMessage.wearReport(false)))
    }

    @Test
    fun `wear report is isolated from topics announce and downlink data`() {
        // 三条消息共用同一 ctl 流，动词必须靠前缀严格隔离，不能互相误吃
        assertNull(ControlMessage.parseWear(ControlMessage.topicsRequest()))
        assertNull(ControlMessage.parseWear(ControlMessage.topicsAnnounce(setOf("a"))))
        assertNull(ControlMessage.parseTopics(ControlMessage.wearReport(false)))
        assertNull(ControlMessage.parseWear(DownlinkMessage.encode("tts_stop", ByteArray(0))))
        assertNull(DownlinkMessage.decode(ControlMessage.wearReport(false)))
        // 尾随内容必须拒绝（严格整串匹配）
        assertNull(ControlMessage.parseWear("LABCTL/1 WEAR 0x".toByteArray()))
        assertNull(ControlMessage.parseWear("LABCTL/1 WEAR 2".toByteArray()))
        assertNull(ControlMessage.parseWear(ByteArray(0)))
    }
}
