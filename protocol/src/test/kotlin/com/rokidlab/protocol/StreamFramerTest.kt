package com.rokidlab.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StreamFramer 一致性测试：4B 大端长度头 + payload 的分帧/重组。
 * 核心不变式：任意切分方式 feed 进来，消息按序完整还原（边界跨段是常态而非异常）。
 */
class StreamFramerTest {

    @Test
    fun `frame roundtrip single message`() {
        val payload = "你好，LabLink".toByteArray(Charsets.UTF_8)
        val framed = StreamFramer.frame(payload)
        assertEquals(4 + payload.size, framed.size)
        val acc = StreamFramer.Accumulator()
        val messages = acc.feed(framed)
        assertEquals(1, messages.size)
        assertTrue(payload.contentEquals(messages[0]))
    }

    @Test
    fun `byte-by-byte feed reassembles message across boundaries`() {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val framed = StreamFramer.frame(payload)
        val acc = StreamFramer.Accumulator()
        val messages = ArrayList<ByteArray>()
        for (b in framed) {
            messages.addAll(acc.feed(byteArrayOf(b)))
        }
        assertEquals(1, messages.size)
        assertTrue(payload.contentEquals(messages[0]))
    }

    @Test
    fun `multiple messages in one feed come out in order`() {
        val a = "alpha".toByteArray()
        val b = ByteArray(5000) { 0x42 }
        val c = ByteArray(0)
        val combined = StreamFramer.frame(a) + StreamFramer.frame(b) + StreamFramer.frame(c)
        val acc = StreamFramer.Accumulator()
        val messages = acc.feed(combined)
        assertEquals(3, messages.size)
        assertTrue(a.contentEquals(messages[0]))
        assertTrue(b.contentEquals(messages[1]))
        assertEquals(0, messages[2].size)
    }

    @Test
    fun `partial message is held until complete`() {
        val payload = ByteArray(100) { 0x11 }
        val framed = StreamFramer.frame(payload)
        val acc = StreamFramer.Accumulator()
        // 先喂一半（含头部）
        assertTrue(acc.feed(framed.copyOfRange(0, framed.size / 2)).isEmpty())
        // 再喂剩余
        val messages = acc.feed(framed.copyOfRange(framed.size / 2, framed.size))
        assertEquals(1, messages.size)
        assertTrue(payload.contentEquals(messages[0]))
    }

    @Test(expected = IllegalStateException::class)
    fun `oversize length header is rejected`() {
        val framed = ByteArray(4)
        framed[0] = 0x7F // ~2GB，远超 MAX_MESSAGE
        framed[1] = 0xFF.toByte()
        framed[2] = 0xFF.toByte()
        framed[3] = 0xFF.toByte()
        StreamFramer.Accumulator().feed(framed)
    }

    @Test(expected = IllegalStateException::class)
    fun `negative length header (high bit set) is rejected`() {
        val framed = ByteArray(4)
        framed[0] = 0x80.toByte() // 符号位 → readU32 结果为负
        framed[1] = 0x00
        framed[2] = 0x00
        framed[3] = 0x01
        StreamFramer.Accumulator().feed(framed)
    }
}
