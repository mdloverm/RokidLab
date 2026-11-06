package com.rokidlab.protocol

/**
 * LabLink 下行业务消息（docs/lablink-protocol-design.md §6 消息层）。
 *
 * 设计要点：**不改旧业务载荷**。手机端原本通过 CXR `sendCustomCmd(cmd, caps.serialize())`
 * 下发一条指令；迁入 LabLink 后把「cmd + caps 字节」整体塞进一条流上消息，
 * 眼镜端用 `Caps.fromBytes()` 还原成同一个 `Caps` 对象，直接调用原来那个
 * `CXRServiceBridge.MsgCallback` —— AiChannel 编解码、31 个 handler、全部副作用
 * （markDownlink / wakeIfAsleep / 主线程 post）一行都不用改。
 *
 * 帧格式（payload 内）：`[4B 大端 topicLen][topic UTF-8][caps.serialize() 原始字节]`
 * 与 [ControlMessage] 用首字节区分：本格式首字节恒为 0x00（topicLen ≤ 255），
 * 而控制消息以 ASCII 'L' 开头。
 */
object DownlinkMessage {

    /** topic 名字长度上限；现有 topic 最长约 32B，留足余量 */
    const val MAX_TOPIC_LEN = 255

    /** 拼一条下行消息。capsBytes 允许为空（如 tts_stop / hello_req 用空 Caps）。 */
    fun encode(topic: String, capsBytes: ByteArray): ByteArray {
        val topicBytes = topic.toByteArray(Charsets.UTF_8)
        require(topicBytes.isNotEmpty() && topicBytes.size <= MAX_TOPIC_LEN) {
            "topic length out of range: ${topicBytes.size}"
        }
        val out = ByteArray(4 + topicBytes.size + capsBytes.size)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = topicBytes.size.toByte()
        System.arraycopy(topicBytes, 0, out, 4, topicBytes.size)
        System.arraycopy(capsBytes, 0, out, 4 + topicBytes.size, capsBytes.size)
        return out
    }

    /**
     * 解一条下行消息；格式非法返回 null（调用方记日志丢弃，不终结会话 ——
     * 单条坏消息不应打掉整条连接）。
     */
    fun decode(payload: ByteArray): Pair<String, ByteArray>? {
        if (payload.size < 5) return null
        // 高 3 字节必须为 0：既是长度合法性，也是与控制消息（'L' 开头）的硬隔离
        if (payload[0].toInt() != 0 || payload[1].toInt() != 0 || payload[2].toInt() != 0) return null
        val topicLen = payload[3].toInt() and 0xFF
        if (topicLen == 0 || topicLen > MAX_TOPIC_LEN) return null
        if (payload.size < 4 + topicLen) return null
        val topic = String(payload, 4, topicLen, Charsets.UTF_8)
        val capsBytes = payload.copyOfRange(4 + topicLen, payload.size)
        return topic to capsBytes
    }
}
