package com.rokidlab.phone.ai

import org.json.JSONArray

/**
 * 服务端前缀缓存的会话指纹（2026-11-29 抄 DSH `resolveConversationId` 的核心判据）。
 *
 * ## 为什么值得做
 * 多轮工具循环里，每轮都把完整 `system + 历史 + tools` 重发给上游。支持前缀缓存的网关
 * （WorkBuddy 这类）靠一个稳定的会话标识分配缓存槽：**只发 header 不发 body** 时命中率
 * 长期为 0 —— DSH 实测命中/未命中成本差 26 倍、首字 14.8s → 5.9s。
 *
 * ## 指纹口径
 * `SHA256(system + '\u0000' + 第一个 user + '\u0000' + model)` 取前 32 位 hex。
 * - 必须是**会话内稳定**的内容：system 与首 user 在多轮里逐字不变，模型名不变；
 *   后续轮新增的历史 / 工具结果一律不参与，否则每轮指纹都变、缓存永远冷。
 * - 缺 system 或首 user（比如纯续写请求）时返回 null —— **不编指纹**。
 *   宁可这一轮不命中缓存，也不能给服务端一个随机值把它当新会话。
 *
 * 纯函数、无 Android 依赖，JVM 单测直接锁稳定性与分离性。
 */
internal object ConversationFingerprint {

    /** 取前 32 位 hex（128 bit）：够唯一，又不会给 header/body 加无谓长度。 */
    private const val FINGERPRINT_CHARS = 32

    fun of(messages: JSONArray, model: String): String? {
        var system: String? = null
        var firstUser: String? = null
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role")
            when {
                role == "system" && system == null -> {
                    // optString 对数组型 content（多模态）不会给出可用文本；
                    // 那种场景直接放弃指纹，比给一个不稳定的值安全。
                    system = msg.optString("content").takeIf { it.isNotBlank() }
                }
                role == "user" && firstUser == null -> {
                    firstUser = msg.optString("content").takeIf { it.isNotBlank() }
                }
            }
            if (system != null && firstUser != null) break
        }
        val s = system ?: return null
        val u = firstUser ?: return null
        if (model.isBlank()) return null
        val raw = s + '\u0000' + u + '\u0000' + model
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return buildString {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append(HEX[v ushr 4])
                append(HEX[v and 0x0f])
            }
        }.take(FINGERPRINT_CHARS)
    }

    private const val HEX = "0123456789abcdef"
}
