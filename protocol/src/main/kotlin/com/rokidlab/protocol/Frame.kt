package com.rokidlab.protocol

/**
 * LabLink 帧模型 —— yamux 兼容 12B 定长头（docs/lablink-protocol-design.md §5）。
 *
 * 线格式（大端序）：
 *   Version(8)=0 | Type(8) | Flags(16) | StreamID(32) | Length(32)
 *
 * Length 语义随 Type 变化：Data=payload 长度；WindowUpdate=窗口增量字节；
 * Ping=不透明回显值；GoAway=错误码。Version 字段恒为 0（yamux 兼容位），
 * 协议主版本在 AUTH 阶段协商。
 */
object FrameType {
    const val DATA = 0x0
    const val WINDOW_UPDATE = 0x1
    const val PING = 0x2
    const val GO_AWAY = 0x3

    /** 实验帧，必须由 AUTH caps 显式启用，否则按未知帧忽略并计数 */
    const val EXT = 0x4
}

/** 标志位。其余位必须为 0（解析时校验，违例触发重同步扫描）。 */
object FrameFlags {
    /** 开流；允许携带首批 payload */
    const val SYN = 0x1

    /** 对端接受开流（仅作为回执语义，不阻塞发送） */
    const val ACK = 0x2

    /** 本端不再发送（半关闭） */
    const val FIN = 0x4

    /** 异常复位流 */
    const val RST = 0x8

    /** 可合并丢弃的最新状态帧（FORWARD-TSN/mosh 语义；同流新 LATEST 入队即丢旧 LATEST） */
    const val LATEST = 0x10

    const val KNOWN_MASK = SYN or ACK or FIN or RST or LATEST
}

/** GoAway 错误码 */
object GoAwayCode {
    const val NORMAL = 0L
    const val PROTOCOL_ERROR = 1L
    const val INTERNAL_ERROR = 2L
}

/** 静态通道（docs §6.1；StreamID 客户端奇数从 1 起） */
object Channels {
    const val CTL = 1
    const val ASR = 3
    const val CONFIRM = 5
    const val MEDIA = 7
    const val BULK = 9

    /** 动态通道从 11 起步（奇数） */
    const val DYNAMIC_BASE = 11

    /**
     * WFQ 优先级（RFC 8831 档位 128/256/512/1024）。
     * 静态通道优先级双端本地一致；动态通道默认 normal。
     */
    fun priorityOf(streamId: Int): Int = when (streamId) {
        CTL -> 1024
        CONFIRM, ASR -> 512
        MEDIA -> 256
        BULK -> 128
        else -> 256
    }

    fun nameOf(streamId: Int): String = when (streamId) {
        CTL -> "ctl"
        ASR -> "asr"
        CONFIRM -> "confirm"
        MEDIA -> "media"
        BULK -> "bulk"
        else -> "stream$streamId"
    }
}

/** 一条已解码的帧。payload 仅 Data/带 SYN 的帧有内容，其余为空。 */
class Frame(
    val type: Int,
    val flags: Int,
    val streamId: Int,
    val length: Int,
    val payload: ByteArray = EMPTY,
) {
    /** WindowUpdate/Ping/GoAway 的 Length 字段值（即线上的 Length 域） */
    val value: Long get() = length.toLong() and 0xFFFFFFFFL

    companion object {
        val EMPTY = ByteArray(0)
        const val HEADER_SIZE = 12

        /**
         * version 字节 = 线格式版本，兼作重同步魔数锚点（每帧首字节必为 3）。
         * 有意不取 yamux 的恒 0：无魔数的重同步存在「垃圾对齐成合法头」的歧义
         * （FrameCodecTest 两个 resync 用例实证），0x03 锚点把误对齐概率压到 1/256 × 头部全字段校验。
         * 代价：放弃与 Go yamux 的字节级互通——双端都是自有 Kotlin 实现，无此需求。
         */
        const val VERSION = LinkTiming.PROTOCOL_VERSION

        fun data(streamId: Int, payload: ByteArray, latest: Boolean, syn: Boolean = false, fin: Boolean = false): Frame {
            var flags = 0
            if (syn) flags = flags or FrameFlags.SYN
            if (fin) flags = flags or FrameFlags.FIN
            if (latest) flags = flags or FrameFlags.LATEST
            return Frame(FrameType.DATA, flags, streamId, payload.size, payload)
        }

        fun windowUpdate(streamId: Int, delta: Int): Frame =
            Frame(FrameType.WINDOW_UPDATE, 0, streamId, delta)

        /**
         * 会话级 PING（streamId=0）。
         * @param reply true = 应答帧（带 ACK 标志），收到应答的对端**不得再回**，
         *              否则两端互相回显形成无限 PING 乒乓（2026-12-15 实测 2200fps 洪水根因）。
         */
        fun ping(opaque: Int, reply: Boolean = false): Frame =
            Frame(FrameType.PING, if (reply) FrameFlags.ACK else 0, 0, opaque)

        fun goAway(code: Long): Frame =
            Frame(FrameType.GO_AWAY, 0, 0, code.toInt())
    }
}
