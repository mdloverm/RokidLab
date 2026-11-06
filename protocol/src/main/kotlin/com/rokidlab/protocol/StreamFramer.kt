package com.rokidlab.protocol

import java.io.ByteArrayOutputStream

/**
 * 流上消息分帧（docs §6：mux 流是字节流，业务消息需要边界）。
 *
 * 帧格式：4 字节大端长度 + payload —— 有意沿用旧 AsrPush 通道的帧语义，
 * 迁移期同一业务载荷（UTF-8 文本/JSON）可原样搬进 LabLink，双端解析代码零改动。
 *
 * 用法：发送方 [frame] 拼帧后整段写入流；接收方把流上读到的任意切分字节
 * feed 进 [Accumulator]，按消息边界取回完整 payload。
 */
object StreamFramer {

    /**
     * 单条消息上限 4MB（与会话级接收缓冲同一量级）：
     * 文本/JSON/HUD 增量远小于此；大文件走 bulk 流的分块+md5（不使用本分帧）。
     * 超限即协议错误（对端实现 bug），丢弃缓冲防内存膨胀。
     */
    const val MAX_MESSAGE = 4 * 1024 * 1024

    /** 拼一帧：4 字节大端长度头 + payload。 */
    fun frame(payload: ByteArray): ByteArray {
        val out = ByteArray(4 + payload.size)
        out[0] = (payload.size ushr 24).toByte()
        out[1] = (payload.size ushr 16 and 0xFF).toByte()
        out[2] = (payload.size ushr 8 and 0xFF).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    /**
     * 接收侧累积器：feed 任意切分的字节，产出完整消息。
     * 非线程安全 —— 每条流的读循环独享一个实例（读循环本身单线程）。
     */
    class Accumulator {
        private val buf = ByteArrayOutputStream(4096)
        private var expectLen = -1

        /**
         * 喂入流上读到的字节段，返回本次凑齐的完整消息（0~N 条，保序）。
         * @throws IllegalStateException 长度头非法（超 [MAX_MESSAGE]）——调用方应终结会话
         */
        fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<ByteArray> {
            val messages = ArrayList<ByteArray>(1)
            var pos = offset
            val end = offset + length
            while (pos < end) {
                if (expectLen < 0) {
                    // 头部可能跨段：凑满 4 字节再解析
                    while (expectLen < 0 && buf.size() < 4) {
                        buf.write(bytes[pos++].toInt())
                        if (pos >= end) break
                    }
                    if (buf.size() >= 4) {
                        val header = buf.toByteArray()
                        expectLen = readU32(header, 0)
                        buf.reset()
                        if (expectLen < 0 || expectLen > MAX_MESSAGE) {
                            expectLen = -1
                            buf.reset()
                            throw IllegalStateException("framer: illegal message length $expectLen")
                        }
                        if (expectLen == 0) {
                            messages.add(ByteArray(0))
                            expectLen = -1
                        }
                    }
                } else {
                    val remaining = expectLen - buf.size()
                    val take = minOf(remaining, end - pos)
                    buf.write(bytes, pos, take)
                    pos += take
                    if (buf.size() == expectLen) {
                        messages.add(buf.toByteArray())
                        buf.reset()
                        expectLen = -1
                    }
                }
            }
            return messages
        }

        private fun readU32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)
    }
}
