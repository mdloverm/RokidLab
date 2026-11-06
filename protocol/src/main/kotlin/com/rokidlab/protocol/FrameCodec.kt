package com.rokidlab.protocol

import java.io.OutputStream

/**
 * 帧编解码：写入走 [FrameCodec.encode]（直接写 OutputStream）；
 * 读取走 [FrameParser]（缓冲式解析，带重同步扫描）。
 *
 * 重同步策略：yamux 12B 头无魔数，靠「版本/类型/标志/长度合法性」校验失败时
 * 逐字节滑动扫描恢复。校验规则即帧的硬不变量：
 *   version==0 · type≤EXT · flags 落在 KNOWN_MASK 内 · length ≤ MAX_FRAME_PAYLOAD
 *   （GoAway/Ping/WindowUpdate 的 StreamID 必须 = 0）
 */
object FrameCodec {

    fun encode(frame: Frame, out: OutputStream) {
        val header = ByteArray(Frame.HEADER_SIZE)
        header[0] = Frame.VERSION.toByte()
        header[1] = frame.type.toByte()
        header[2] = (frame.flags shr 8).toByte()
        header[3] = frame.flags.toByte()
        writeU32(header, 4, frame.streamId)
        writeU32(header, 8, frame.length)
        out.write(header)
        if (frame.payload.isNotEmpty()) {
            out.write(frame.payload)
        }
    }

    fun encode(frame: Frame): ByteArray {
        val buf = java.io.ByteArrayOutputStream(Frame.HEADER_SIZE + frame.payload.size)
        encode(frame, buf)
        return buf.toByteArray()
    }

    fun writeU32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    fun readU32(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    /** 头部合法性校验；不合法返回 false（调用方触发重同步） */
    fun validate(version: Int, type: Int, flags: Int, streamId: Int, length: Int): Boolean {
        if (version != Frame.VERSION) return false
        if (type > FrameType.EXT) return false
        if (flags and FrameFlags.KNOWN_MASK.inv() != 0) return false
        // Length 域语义随 Type 变化：只有 DATA 的 length 是 payload 长度，受上限约束；
        // PING opaque / WINDOW_UPDATE delta / GO_AWAY code 复用该域，不受 payload 上限约束
        if (type == FrameType.DATA && (length < 0 || length > LinkTiming.MAX_FRAME_PAYLOAD)) return false
        // 仅会话级帧（PING/GO_AWAY）强制 StreamID=0；WINDOW_UPDATE/DATA 面向具体流
        if ((type == FrameType.PING || type == FrameType.GO_AWAY) && streamId != 0) return false
        if (type == FrameType.GO_AWAY && length > 2) return false
        return true
    }
}

/**
 * 缓冲式帧解析器：feed 任意长度字节块，产出完整帧。
 * 半帧驻留缓冲；头部非法时逐字节滑动（重同步），[resyncCount] 供 METRIC 计数。
 *
 * 线程模型：非线程安全，调用方（读线程）单线程持有。
 */
class FrameParser(private val maxBuffer: Int = LinkTiming.MAX_FRAME_PAYLOAD + Frame.HEADER_SIZE + 1024) {

    private var buffer = ByteArray(8 * 1024)
    private var len = 0

    /** 重同步发生次数（丢弃了无效字节） */
    var resyncCount = 0
        private set

    /** 协议错误（长度违反缓冲上限等不可恢复情形）；收口经 [fail] 写入 */
    var fatal: String? = null
        private set

    /** 标记不可恢复的协议错误（调用方：会话引擎） */
    fun fail(message: String) {
        if (fatal == null) fatal = message
    }

    private val out = ArrayDeque<Frame>()

    fun feed(chunk: ByteArray, offset: Int = 0, count: Int = chunk.size - offset) {
        if (len + count > buffer.size) {
            buffer = buffer.copyOf(maxOf(buffer.size * 2, len + count))
        }
        System.arraycopy(chunk, offset, buffer, len, count)
        len += count
        parse()
    }

    /** 取出所有已完整解析的帧 */
    fun drain(): List<Frame> {
        val result = out.toList()
        out.clear()
        return result
    }

    private fun parse() {
        while (len >= Frame.HEADER_SIZE && fatal == null) {
            val version = buffer[0].toInt() and 0xFF
            val type = buffer[1].toInt() and 0xFF
            val flags = ((buffer[2].toInt() and 0xFF) shl 8) or (buffer[3].toInt() and 0xFF)
            val streamId = FrameCodec.readU32(buffer, 4)
            val length = FrameCodec.readU32(buffer, 8)
            if (!FrameCodec.validate(version, type, flags, streamId, length)) {
                // 重同步：丢掉最旧 1 字节，滑动窗口前移
                System.arraycopy(buffer, 1, buffer, 0, len - 1)
                len--
                resyncCount++
                continue
            }
            // 非 DATA 帧（PING/GO_AWAY/WINDOW_UPDATE）的 Length 是值域，不是 payload 长度
            val payloadBytes = if (type == FrameType.DATA) length else 0
            if (len < Frame.HEADER_SIZE + payloadBytes) return // 半帧，等待更多数据
            val payload =
                if (payloadBytes > 0) buffer.copyOfRange(Frame.HEADER_SIZE, Frame.HEADER_SIZE + payloadBytes) else Frame.EMPTY
            out.addLast(Frame(type, flags, streamId, length, payload))
            val consumed = Frame.HEADER_SIZE + payloadBytes
            if (len > consumed) {
                System.arraycopy(buffer, consumed, buffer, 0, len - consumed)
            }
            len -= consumed
        }
        if (len > maxBuffer) {
            fail("parser buffer overflow: $len > $maxBuffer")
        }
    }
}
