package com.rokidlab.phone.ai.verify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * send_sms 效果核验纯 JVM 单测：「宣称发送的内容 = 用户请求的内容」等号 + 防漂移。
 *
 * 断言全部指向生产代码（SmsEffectChecker / verifySmsClaim / EffectVerifiers），
 * 不在测试里复制实现。send_sms 的成功声明由 provider 同步等系统回执（RESULT_OK）
 * 才产生——核验层守的是回执文本与请求参数的一致性；被审批门拒绝的调用到不了
 * 核验层（Deny 在 executeToolWithApproval 提前返回），无需也无法在此测试。
 */
class SmsEffectCheckerTest {

    private val ctx: android.content.Context = android.content.ContextWrapper(null)

    private fun check(args: String, toolResult: String): String =
        EffectVerifiers.decorate(ctx, "send_sms", JSONObject(args), toolResult)

    // ─────────────── verifySmsClaim：三态纯函数 ───────────────

    @Test
    fun `短信声明-正文与号码都一致判Verified`() {
        val v = verifySmsClaim("今晚七点吃饭", "13800138000", "已发送短信给 13800138000（13800138000）：今晚七点吃饭")
        assertTrue(v is EffectVerification.Verified)
    }

    @Test
    fun `短信声明-回执正文与请求不符判Failed（golden case：宣称发原文实际发的是别的）`() {
        val v = verifySmsClaim("今晚七点吃饭", "13800138000", "已发送短信给 13800138000（13800138000）：今晚八点吃饭")
        assertTrue(v is EffectVerification.Failed && v.reason.contains("正文与请求不符"))
    }

    @Test
    fun `短信声明-号码收件人回执不含归一化号码判Failed`() {
        val v = verifySmsClaim("你好", "138 0013 8000", "已发送短信给 13900139000（13900139000）：你好")
        assertTrue(v is EffectVerification.Failed && v.reason.contains("号码"))
    }

    @Test
    fun `短信声明-姓名收件人只断言正文（号码解析在通讯录层够不到）`() {
        val v = verifySmsClaim("开会提醒", "张三", "已发送短信给 张三（13800138000）：开会提醒")
        assertTrue(v is EffectVerification.Verified)
    }

    @Test
    fun `短信声明-正文带前后空格时trim后匹配`() {
        val v = verifySmsClaim("  你好  ", "13800138000", "已发送短信给 13800138000（13800138000）：你好")
        assertTrue(v is EffectVerification.Verified)
    }

    @Test
    fun `短信声明-空message防御路径不误判`() {
        val v = verifySmsClaim("", "13800138000", "已发送短信给 13800138000（13800138000）：x")
        assertTrue(v is EffectVerification.Verified)
    }

    // ─────────────── decorate 端到端 ───────────────

    @Test
    fun `send_sms成功且一致时不附加任何文本（系统回执已是本机最强确认）`() {
        val raw = "已发送短信给 13800138000（13800138000）：今晚七点吃饭"
        assertEquals(raw, check("""{"to":"13800138000","message":"今晚七点吃饭"}""", raw))
    }

    @Test
    fun `send_sms回执正文漂移时纠正模型（不可逆副作用没有错了再改）`() {
        val out = check(
            """{"to":"13800138000","message":"今晚七点吃饭"}""",
            "已发送短信给 13800138000（13800138000）：今晚八点吃饭",
        )
        assertTrue("必须标核验失败", out.contains(EffectVerifiers.PREFIX))
        assertTrue(out.contains("正文与请求不符"))
        assertTrue("必须要求如实告知", out.contains("如实告知用户"))
    }

    @Test
    fun `send_sms回执号码漂移时纠正模型`() {
        val out = check(
            """{"to":"138 0013 8000","message":"你好"}""",
            "已发送短信给 13900139000（13900139000）：你好",
        )
        assertTrue(out.contains(EffectVerifiers.PREFIX))
        assertTrue(out.contains("13800138000"))
    }

    // ─────────────── 不适用路径（provider 已诚实）───────────────

    @Test
    fun `send_sms超时文本不重复核验（已明确要求用户确认）`() {
        val raw = "已把短信提交给系统发送给 张三（13800138000），但 20 秒内没收到回执（可能信号较弱），请在手机上确认"
        assertEquals(raw, check("""{"to":"张三","message":"你好"}""", raw))
    }

    @Test
    fun `send_sms发送失败文本不重复核验`() {
        val raw = "短信发送给 13800138000（13800138000）失败：飞行模式已开启"
        assertEquals(raw, check("""{"to":"13800138000","message":"你好"}""", raw))
    }

    @Test
    fun `send_sms缺参文本不重复核验`() {
        assertEquals("请提供短信接收人（姓名或手机号）", check("""{"message":"你好"}""", "请提供短信接收人（姓名或手机号）"))
        assertEquals("请提供短信内容", check("""{"to":"13800138000"}""", "请提供短信内容"))
    }

    @Test
    fun `send_sms异常文本不重复核验`() {
        val raw = "发送短信失败：没有可用的短信服务"
        assertEquals(raw, check("""{"to":"13800138000","message":"你好"}""", raw))
    }
}
