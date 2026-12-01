package com.rokidlab.phone.ai

import com.rokidlab.phone.util.HttpStatusException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 统一错误归因单测：锁住"结构化读码 / 一码多义 / 确定性不重试"三条判据。 */
class ErrorClassifierTest {

    @Test
    fun `结构化读码不从 requestId 子串捞码`() {
        // requestId 里含 11140 是真实踩过的坑：子串匹配会把普通错误误判成限流并换号
        assertNull(
            ErrorClassifier.extractCode("{\"request_id\":\"req-11140-abc\",\"message\":\"ok\"}"),
        )
        assertEquals(
            "11140",
            ErrorClassifier.extractCode("{\"error\":{\"code\":11140,\"message\":\"限制\"}}"),
        )
        assertEquals("14018", ErrorClassifier.extractCode("{\"code\":\"14018\"}"))
        assertNull(ErrorClassifier.extractCode("not a json with 11140 inside"))
    }

    @Test
    fun `11140 一码三义按措辞分`() {
        val blocked = ErrorClassifier.classifyCode("11140", "内容审核拦截")
        assertEquals(FailureKind.POLICY_BLOCKED, blocked.kind)
        assertFalse(blocked.retryable)

        val limited = ErrorClassifier.classifyCode("11140", "rate limit exceeded")
        assertEquals(FailureKind.RATE_LIMIT, limited.kind)
        assertTrue(limited.retryable)

        val account = ErrorClassifier.classifyCode("11140", "账号受限")
        assertEquals(FailureKind.ACCOUNT_RESTRICTED, account.kind)
        assertFalse(account.retryable)
    }

    @Test
    fun `6000 按措辞区分模型级与账号级`() {
        val model = ErrorClassifier.classifyCode("6000", "请切换其他模型重试")
        assertEquals(FailureKind.MODEL_NOT_FOUND, model.kind)
        assertEquals("当前模型不可用，请在设置里换一个模型", model.action)

        val account = ErrorClassifier.classifyCode("6000", "账号被限制")
        assertEquals(FailureKind.ACCOUNT_RESTRICTED, account.kind)
    }

    @Test
    fun `确定性失败一律不重试且给可操作文案`() {
        for (code in listOf("11102", "11128", "14018", "6004")) {
            val info = ErrorClassifier.classifyCode(code, "")
            assertFalse("$code 不该重试", info.retryable)
            assertTrue("$code 该给可操作建议", info.action != null)
        }
        // 参数类由上层精确提示（哪个字段被拒），不在这里给笼统文案
        assertNull(ErrorClassifier.classifyCode("11133", "").action)
    }

    @Test
    fun `流内错误帧经分类器归一`() {
        val info = ErrorClassifier.classify(StreamUpstreamException("11128", "channel rejected"))
        assertEquals(FailureKind.CHANNEL_REJECTED, info.kind)
        assertFalse(info.retryable)
    }

    @Test
    fun `429 与 5xx 仍可重试`() {
        val limited = ErrorClassifier.classify(
            HttpStatusException(429, "slow down", mapOf("retry-after" to "1")),
        )
        assertEquals(FailureKind.RATE_LIMIT, limited.kind)
        assertTrue(limited.retryable)

        val server = ErrorClassifier.classifyCode(null, "internal error", 503)
        assertEquals(FailureKind.SERVER, server.kind)
        assertTrue(server.retryable)
    }

    @Test
    fun `业务码优先于 HTTP 状态`() {
        // 402 通常是余额，但上游明确给了 14018（积分耗尽）时按积分处理，文案才对得上
        val info = ErrorClassifier.classify(HttpStatusException(400, "{\"code\":14018}"))
        assertEquals(FailureKind.QUOTA, info.kind)
        assertFalse(info.retryable)
    }
}
