package com.rokidlab.phone.ai

import com.rokidlab.phone.util.HttpStatusException
import org.json.JSONObject

/**
 * 上游失败的统一分类（2026-11-29 抄 DSH `classifyUpstreamFailure` 的判据，不是照搬代码）。
 *
 * ## 为什么必须有这一层
 * 改造前「能不能重试」散在 `chatTurnStream` 的 catch 里靠 HTTP 状态码硬判：
 * `4xx 且非 408/429 = hopeless`。这对多数端点够用，但对**业务码藏在响应体里**的上游会失效——
 * 典型如 14018（积分耗尽，无重置时间）与 6004（额度上限，有重置时间）下游语义都是 quota，
 * 却可能被当成普通 4xx 白重试一次；11140 更是一码三义（审核拦截 / 限流 / 账号受限）。
 *
 * ## 三条不可退让的判据
 * 1. **结构化读码，不做子串匹配**：只从 JSON 的 `error.code` / `code` / `error_code` 取值。
 *    `requestId` 里恰好含 "11140" 是真实踩过的坑——子串匹配会把普通错误误判成限流并换号。
 * 2. **一码多义看措辞**：只有**已经拿到码**之后才用正文细分同一码的语义；
 *    拿不到码时只用 HTTP 状态兜底，绝不从正文里"捞"一个码出来。
 * 3. **确定性失败不重试**：额度/鉴权/模型不存在/上下文溢出/渠道拒绝/策略拦截一律
 *    `retryable=false`——重试不会让结果变好，只会多花一次额度与一段等待。
 *
 * 输出是 `{kind, retryable, action}` 三元组：`action` 是给**用户**的可操作下一步，
 * 不是日志里的错误码。纯函数、无 Android 依赖，JVM 单测直接锁。
 */
internal enum class FailureKind {
    /** 429 / 6003 / 15001 / 14003：稍后重试有意义 */
    RATE_LIMIT,
    /** 402 / 14018 / 6004 / 6008：额度或积分耗尽，充值/换模型才有用 */
    QUOTA,
    /** 401：密钥或登录态失效 */
    AUTH,
    /** 404 / 11102 / 11158：模型不存在或已下架 */
    MODEL_NOT_FOUND,
    /** 上下文超窗口：清空历史或换长窗口模型 */
    CONTEXT_OVERFLOW,
    /** 11128：渠道校验被拒（身份头/token 不匹配） */
    CHANNEL_REJECTED,
    /** 11140 含审核/拦截措辞 */
    POLICY_BLOCKED,
    /** 11140 其余语义 / 6000 账号级：账号受限 */
    ACCOUNT_RESTRICTED,
    /** 11133 / 11151 / 11101：请求参数或会话状态不合法 */
    PARAMETER,
    /** 5xx：服务端临时故障 */
    SERVER,
    /** 连接/读超时等传输层失败 */
    TRANSPORT,
    UNKNOWN,
}

internal data class FailureInfo(
    val kind: FailureKind,
    val retryable: Boolean,
    /** 给用户的可操作建议；null=没有比"稍后再试"更有用的说法 */
    val action: String? = null,
    /** 上游业务码（结构化取到的），仅用于日志与诊断 */
    val code: String? = null,
)

/** 流内 `event:error` / `data:{"error":...}` 帧——携带上游业务码，交给 [ErrorClassifier] 归一。 */
internal class StreamUpstreamException(
    val code: String?,
    message: String?,
) : Exception(message)

internal object ErrorClassifier {

    /** 确定性失败：重试不会改变结果，只会多花额度。 */
    private val NO_RETRY = setOf(
        FailureKind.QUOTA,
        FailureKind.AUTH,
        FailureKind.MODEL_NOT_FOUND,
        FailureKind.CONTEXT_OVERFLOW,
        FailureKind.CHANNEL_REJECTED,
        FailureKind.POLICY_BLOCKED,
        FailureKind.ACCOUNT_RESTRICTED,
        FailureKind.PARAMETER,
    )

    fun classify(t: Throwable): FailureInfo = when (t) {
        is StreamUpstreamException -> classifyCode(t.code, t.message.orEmpty())
        is HttpStatusException -> classifyHttp(t.code, t.body)
        // 传输层（连接失败/读超时/EOF）通常值得重试一次；调用方的重放安全闸门另行把关
        else -> FailureInfo(FailureKind.TRANSPORT, true)
    }

    fun classifyHttp(status: Int, body: String): FailureInfo {
        val code = extractCode(body)
        return classifyCode(code, body, status)
    }

    /**
     * 从响应体**结构化**取业务码。取不到就是取不到——不扫正文找数字。
     * `error` 既可能是对象也可能是字符串，两种都处理（字符串时无结构化码）。
     */
    internal fun extractCode(body: String): String? {
        if (body.isBlank()) return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val raw = when {
            json.has("error") && json.optJSONObject("error") != null ->
                json.optJSONObject("error")?.opt("code")
            json.has("code") -> json.opt("code")
            json.has("error_code") -> json.opt("error_code")
            else -> null
        } ?: return null
        return when (raw) {
            is Number -> raw.toLong().toString()
            is String -> raw.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    fun classifyCode(code: String?, text: String, status: Int? = null): FailureInfo {
        // 一码多义：11140 三种含义按措辞分（必须先有码，text 只做同码细分）
        if (code == "11140") {
            return when {
                containsAny(text, "审核", "拦截", "敏感", "policy", "blocked") ->
                    FailureInfo(
                        FailureKind.POLICY_BLOCKED, false,
                        "内容被安全策略拦截，请修改提问措辞", code,
                    )
                containsAny(text, "rate", "limit", "频繁", "限流") ->
                    FailureInfo(FailureKind.RATE_LIMIT, true, "请求过于频繁，稍后重试", code)
                else ->
                    FailureInfo(
                        FailureKind.ACCOUNT_RESTRICTED, false,
                        "账号访问受限，请检查账号状态", code,
                    )
            }
        }
        // 6000 同样一码多义：措辞指向"切换模型"=模型级，否则账号级
        if (code == "6000") {
            return if (containsAny(text, "切换其他模型", "切换模型", "switch model")) {
                FailureInfo(
                    FailureKind.MODEL_NOT_FOUND, false,
                    "当前模型不可用，请在设置里换一个模型", code,
                )
            } else {
                FailureInfo(
                    FailureKind.ACCOUNT_RESTRICTED, false,
                    "账号访问受限，请检查账号状态", code,
                )
            }
        }

        val kind = when (code) {
            "11102", "11158" -> FailureKind.MODEL_NOT_FOUND
            "11128" -> FailureKind.CHANNEL_REJECTED
            "11133", "11151", "11101" -> FailureKind.PARAMETER
            "6004", "6008", "14018" -> FailureKind.QUOTA
            "6003", "15001", "14003" -> FailureKind.RATE_LIMIT
            "12153" -> FailureKind.PARAMETER
            else -> when (status) {
                401 -> FailureKind.AUTH
                402 -> FailureKind.QUOTA
                403 -> FailureKind.ACCOUNT_RESTRICTED
                404 -> FailureKind.MODEL_NOT_FOUND
                408, 429 -> FailureKind.RATE_LIMIT
                in 400..499 -> if (containsAny(text, "context", "上下文", "too long", "length")) {
                    FailureKind.CONTEXT_OVERFLOW
                } else {
                    FailureKind.PARAMETER
                }
                in 500..599 -> FailureKind.SERVER
                else -> if (containsAny(text, "context_length_exceeded", "上下文过长")) {
                    FailureKind.CONTEXT_OVERFLOW
                } else {
                    FailureKind.UNKNOWN
                }
            }
        }
        val action = when (kind) {
            FailureKind.QUOTA -> "额度或积分已用尽，请充值或切换模型"
            FailureKind.AUTH -> "登录态已失效，请重新登录"
            FailureKind.MODEL_NOT_FOUND -> "模型不存在或已下架，请在设置里换一个模型"
            FailureKind.CONTEXT_OVERFLOW -> "上下文过长，请清空对话或换一个更长窗口的模型"
            FailureKind.CHANNEL_REJECTED -> "渠道校验失败，请重新登录并检查 account 配置"
            FailureKind.PARAMETER -> null // 参数类由上层精确提示（哪个字段被拒）
            FailureKind.RATE_LIMIT -> "请求过于频繁，稍后重试"
            FailureKind.SERVER -> null
            else -> null
        }
        return FailureInfo(kind, kind !in NO_RETRY, action, code)
    }

    /** 大小写不敏感的子串匹配——只在"已经有业务码、需要同码细分"时使用。 */
    private fun containsAny(text: String, vararg needles: String): Boolean {
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        return needles.any { it.lowercase() in lower }
    }
}
