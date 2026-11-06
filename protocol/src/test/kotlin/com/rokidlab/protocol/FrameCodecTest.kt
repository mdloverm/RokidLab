package com.rokidlab.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 帧层黄金向量 + 校验规则 + 重同步（docs §5；yamux spec 兼容） */
class FrameCodecTest {

    @Test
    fun `12B header golden vector - DATA frame bytes are big-endian and exact`() {
        val f = Frame.data(5, "hello".toByteArray(), latest = false)
        val bytes = FrameCodec.encode(f)
        val expected = byteArrayOf(
            0x03, // version（魔数锚点）
            0x00, // type DATA
            0x00, 0x00, // flags 0
            0x00, 0x00, 0x00, 0x05, // streamId 5 (BE)
            0x00, 0x00, 0x00, 0x05, // length 5 (BE)
            'h'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'l'.code.toByte(), 'o'.code.toByte(),
        )
        assertArrayEquals(expected, bytes)
    }

    @Test
    fun `SYN flag golden vector`() {
        val f = Frame(FrameType.DATA, FrameFlags.SYN, 1, 0)
        val bytes = FrameCodec.encode(f)
        assertEquals(0x00, bytes[2].toInt() and 0xFF) // flags 高字节（大端）
        assertEquals(0x01, bytes[3].toInt() and 0xFF) // flags 低字节 = SYN
        assertEquals(Frame.HEADER_SIZE, bytes.size)
    }

    @Test
    fun `roundtrip through FrameParser for all frame kinds`() {
        val frames = listOf(
            Frame.data(Channels.CTL, "ctl-payload".toByteArray(), latest = false, syn = true),
            Frame.windowUpdate(Channels.MEDIA, 4096),
            Frame.ping(0x11223344),
            Frame.goAway(GoAwayCode.NORMAL),
            Frame(FrameType.DATA, FrameFlags.RST, Channels.BULK, 0),
        )
        val parser = FrameParser()
        for (f in frames) parser.feed(FrameCodec.encode(f))
        val decoded = parser.drain()
        assertEquals(frames.size, decoded.size)
        for (i in frames.indices) {
            assertEquals(frames[i].type, decoded[i].type)
            assertEquals(frames[i].flags, decoded[i].flags)
            assertEquals(frames[i].streamId, decoded[i].streamId)
            assertArrayEquals(frames[i].payload, decoded[i].payload)
        }
    }

    @Test
    fun `chunked feed across header-body boundary parses correctly`() {
        val bytes = FrameCodec.encode(Frame.data(7, "0123456789".toByteArray(), latest = false))
        val parser = FrameParser()
        parser.feed(bytes, 0, 5) // 半个头
        assertTrue(parser.drain().isEmpty())
        parser.feed(bytes, 5, 7) // 头尾 + 半个 payload
        assertTrue(parser.drain().isEmpty())
        parser.feed(bytes, 12, bytes.size - 12)
        val frames = parser.drain()
        assertEquals(1, frames.size)
        assertArrayEquals("0123456789".toByteArray(), frames[0].payload)
    }

    @Test
    fun `resync scan recovers frame buried in garbage`() {
        val good = FrameCodec.encode(Frame.data(3, "found".toByteArray(), latest = false))
        val garbage = byteArrayOf(0x51, 0x7F, 0x02, (0xFF).toByte(), 0x00, 0x00, 0x00, 0x01, 0x7F, 0x7F, 0x7F, 0x7F)
        val parser = FrameParser()
        parser.feed(garbage)
        parser.feed(good)
        val frames = parser.drain()
        assertEquals(1, frames.size)
        assertArrayEquals("found".toByteArray(), frames[0].payload)
        assertTrue(parser.resyncCount > 0)
        assertNull(parser.fatal)
    }

    @Test
    fun `validate rejects malformed headers`() {
        assertFalse(FrameCodec.validate(0, 0x05, 0, 1, 0)) // 未知 type
        assertFalse(FrameCodec.validate(1, FrameType.DATA, 0, 1, 0)) // version 非 0
        assertFalse(FrameCodec.validate(0, FrameType.DATA, 0x40, 1, 0)) // 未知 flag
        assertFalse(FrameCodec.validate(0, FrameType.DATA, 0, 1, LinkTiming.MAX_FRAME_PAYLOAD + 1)) // 超长
        assertFalse(FrameCodec.validate(0, FrameType.PING, 0, 7, 0)) // PING 必须 streamId=0
        assertFalse(FrameCodec.validate(0, FrameType.GO_AWAY, 0, 0, 3)) // 错误码越界
        assertFalse(FrameCodec.validate(0, FrameType.DATA, 0, 1, -1))
    }

    @Test
    fun `validate accepts per-stream WindowUpdate with nonzero streamId`() {
        // 关键回归：WINDOW_UPDATE 面向具体流；误判非法会让解析器把合法帧当垃圾重同步
        assertTrue(FrameCodec.validate(Frame.VERSION, FrameType.WINDOW_UPDATE, 0, Channels.MEDIA, 4096))
        // PING opaque 走 Length 值域，不受 payload 上限约束
        assertTrue(FrameCodec.validate(Frame.VERSION, FrameType.PING, 0, 0, 0x11223344))
        assertTrue(FrameCodec.validate(Frame.VERSION, FrameType.PING, 0, 0, 123))
        assertTrue(FrameCodec.validate(Frame.VERSION, FrameType.GO_AWAY, 0, 0, 1))
    }

    @Test
    fun `frame length field above maximum triggers resync not crash`() {
        val evil = ByteArray(Frame.HEADER_SIZE)
        evil[1] = FrameType.DATA.toByte()
        FrameCodec.writeU32(evil, 8, Int.MAX_VALUE) // 长度爆炸
        val parser = FrameParser()
        parser.feed(evil)
        parser.feed(FrameCodec.encode(Frame.data(1, "ok".toByteArray(), latest = false)))
        val frames = parser.drain()
        assertEquals(1, frames.size)
        assertArrayEquals("ok".toByteArray(), frames[0].payload)
    }
}
