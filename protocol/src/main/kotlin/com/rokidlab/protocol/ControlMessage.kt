package com.rokidlab.protocol

/**
 * LabLink ctl 流控制消息（docs/lablink-protocol-design.md §6/§7）。
 *
 * 目前只有一组交互：**能力通告**。手机端建连后发 `TOPICS?` 请求，眼镜端回复
 * `TOPICS <逗号分隔>`，列出「本端已注册且允许迁入 LabLink」的下行 topic。
 *
 * 为什么用「对端通告」而不是双端硬编码白名单：
 * - 眼镜端 `CxrBridgeCoordinator` 的订阅表是唯一真值来源，杜绝两端白名单漂移；
 * - 官方频道（`Ai`/`Sys`/`Jsai`/`Settings`…）与自举/保活 topic 不在通告里 ⇒
 *   天然永远走 CXR，不可能被误迁；
 * - 老眼镜端没有 LabLink 会话 ⇒ 手机端收不到通告 ⇒ 全部回落 CXR，无需灰度开关；
 * - 会话断开即清空白名单 ⇒ 自动回落，不依赖任何看门狗。
 *
 * 线格式：`LABCTL/1 <VERB>[ <args>]`，UTF-8 单行文本，便于 logcat / 抓包直接读。
 * 首字节 'L' 与 [DownlinkMessage] 的 0x00 首字节互斥，可在同一 ctl 流上共存。
 */
object ControlMessage {

    private const val MAGIC = "LABCTL/1 "
    private const val REQ_TOPICS = "TOPICS?"
    private const val ANN_TOPICS = "TOPICS "

    /**
     * 眼镜 → 手机：镜腿折叠/展开上报（`WEAR 0`=折叠摘下，`WEAR 1`=展开佩戴）。
     *
     * 数据源是眼镜系统 `vendor.rkd.glasses.is_spread` property（P-sensor 硬件直出），
     * 走 LabLink 专用蓝牙 SCN 隧道上报——不依赖 CXR SDK 佩戴回调（眼镜侧
     * getWearingSwitch 闸门 + DEVICE_MANAGE 双重拦截真机上收不到），也不依赖 WiFi
     * （折叠时 disableWifiWithTakeOff 会关 WiFi）。
     *
     * 🚨 与普通下行控制消息共用 ctl 流（5 条静态流之一）：首字节 'L' 与
     * [DownlinkMessage] 的 0x00 互斥，[parseWear] 严格校验前缀，不会误吃 topic 通告。
     */
    private const val WEAR_PREFIX = "WEAR "

    /** 手机 → 眼镜：请求对端通告可迁移 topic 列表 */
    fun topicsRequest(): ByteArray = (MAGIC + REQ_TOPICS).toByteArray(Charsets.UTF_8)

    fun isTopicsRequest(payload: ByteArray): Boolean =
        payload.size == (MAGIC + REQ_TOPICS).toByteArray(Charsets.UTF_8).size &&
            String(payload, Charsets.UTF_8) == MAGIC + REQ_TOPICS

    /** 眼镜 → 手机：通告可迁移 topic 列表（顺序无关，接收方转 Set） */
    fun topicsAnnounce(topics: Collection<String>): ByteArray {
        require(topics.none { it.isEmpty() || it.contains(',') || it.contains(' ') }) {
            "topic must be non-empty and contain no comma/space"
        }
        return (MAGIC + ANN_TOPICS + topics.sorted().joinToString(",")).toByteArray(Charsets.UTF_8)
    }

    /**
     * 解析通告；非通告/格式非法返回 null。空列表是合法结果（眼镜端明确表示
     * 「无可迁移 topic」），与「不是通告」必须区分开。
     */
    fun parseTopics(payload: ByteArray): Set<String>? {
        if (payload.isEmpty() || payload.size > StreamFramer.MAX_MESSAGE) return null
        val text = String(payload, Charsets.UTF_8)
        if (!text.startsWith(MAGIC + ANN_TOPICS)) return null
        val body = text.substring((MAGIC + ANN_TOPICS).length)
        if (body.isEmpty()) return emptySet()
        val parts = body.split(',')
        if (parts.any { it.isEmpty() }) return null
        return parts.toHashSet()
    }

    /** 眼镜 → 手机：上报佩戴状态（true=展开佩戴，false=折叠摘下） */
    fun wearReport(wearing: Boolean): ByteArray =
        (MAGIC + WEAR_PREFIX + if (wearing) "1" else "0").toByteArray(Charsets.UTF_8)

    /**
     * 解析佩戴上报；非佩戴消息/格式非法返回 null。
     * 严格匹配整串（不接受尾随内容），避免与 `TOPICS ...` 等其它 LABCTL 动词混淆。
     */
    fun parseWear(payload: ByteArray): Boolean? {
        if (payload.isEmpty() || payload.size > StreamFramer.MAX_MESSAGE) return null
        val text = String(payload, Charsets.UTF_8)
        return when (text) {
            MAGIC + WEAR_PREFIX + "1" -> true
            MAGIC + WEAR_PREFIX + "0" -> false
            else -> null
        }
    }
}
