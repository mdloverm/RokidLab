package com.rokidlab.protocol

/**
 * LabLink 全部时序与缓冲常量的唯一产地（docs/lablink-protocol-design.md §8）。
 *
 * keepalive 默认值对齐 smux（KeepAliveInterval 10s / KeepAliveTimeout 30s）；
 * 流窗口对齐 yamux 默认 256KB；会话接收缓冲对齐 smux MaxReceiveBuffer 4MB。
 * 任何调参只改这里，双端随模块同步生效。
 */
object LinkTiming {
    /** keepalive PING 周期（smux 默认） */
    const val PING_INTERVAL_MS = 10_000L

    /** 该时长内未收到对端任何帧（PING 或 DATA）即判死（smux 默认 = 3×interval） */
    const val DEAD_AFTER_MS = 30_000L

    /** AUTH 握手超时 */
    const val AUTH_TIMEOUT_MS = 5_000L

    /** WiFi 直连尝试上限，超时切 RFCOMM 兜底 */
    const val WIFI_CONNECT_MS = 2_000L

    /** 重连退避基数（×2 递增，封顶 30s，±20% 抖动） */
    const val RECONNECT_BACKOFF_MS = 1_000L

    /** 重连退避上限 */
    const val RECONNECT_BACKOFF_MAX_MS = 30_000L

    /** 应用层 requestId 应答超时（业务侧重试，属业务语义非传输重传） */
    const val CONFIRM_TIMEOUT_MS = 2_000L

    /** 单帧 payload 上限（分片单位） */
    const val MAX_FRAME_PAYLOAD = 32_768

    /** 每流发送窗口（yamux 默认 256KB） */
    const val STREAM_WINDOW = 262_144

    /** 会话级接收缓冲上限（smux MaxReceiveBuffer 语义，防内存爆炸） */
    const val SESSION_RECV_BUFFER = 4_194_304

    /** 每流发送队列高水位（超出后 LATEST 合并丢弃 / 非 LATEST 暂停入队） */
    const val QUEUE_HIGH_WATER = 65_536

    /** 每流发送队列低水位（恢复入队） */
    const val QUEUE_LOW_WATER = 16_384

    /** AUTH 魔数 */
    const val AUTH_MAGIC = "LL3A"

    /** 当前协议主版本 */
    const val PROTOCOL_VERSION = 3
}
