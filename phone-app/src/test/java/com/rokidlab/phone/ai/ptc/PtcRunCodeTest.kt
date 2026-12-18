package com.rokidlab.phone.ai.ptc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * run_code 直调工具契约（4b-2，2026-12-01）。
 *
 * 锁四件事：schema 形状（模型直调面）、参数解析与 timeoutMs 钳制、
 * 结果回填三态（成功/失败/占位）、PTC_ONLY 提示词段的 DSH 语义。
 */
class PtcRunCodeTest {

    // ===== schema =====

    @Test
    fun `schema 形状——唯一具名工具与必填参数`() {
        val fn = PtcRunCode.schema().optJSONObject("function")!!
        assertEquals("run_code", fn.optString("name"))
        val params = fn.optJSONObject("parameters")!!
        val props = params.optJSONObject("properties")!!
        assertEquals(setOf("code", "description"), props.keySet().toSet().intersect(setOf("code", "description")))
        assertTrue("timeoutMs 必须是可选参数", props.has("timeoutMs"))
        val required = params.optJSONArray("required")!!
        assertEquals(2, required.length())
        assertEquals("code", required.optString(0))
        assertEquals("description", required.optString(1))
    }

    // ===== parseArgs =====

    @Test
    fun `正常解析——function_body 与缺省超时`() {
        val parsed = PtcRunCode.parseArgs("""{"code":"return 1","description":"测试"}""")
        val guest = (parsed as PtcRunCode.Parsed.Ok).guest
        assertEquals(PtcFormat.FUNCTION_BODY, guest.format)
        assertEquals("return 1", guest.source)
        assertEquals(PtcGuest.DEFAULT_TIMEOUT_MS, guest.timeoutMs)
    }

    @Test
    fun `timeoutMs 钳制——低于下限抬高、高于上限压回`() {
        fun timeoutOf(json: String): Long =
            (PtcRunCode.parseArgs(json) as PtcRunCode.Parsed.Ok).guest.timeoutMs
        // 低于下限但为正 → 钳到 MIN
        assertEquals(PtcRunCode.MIN_TIMEOUT_MS, timeoutOf("""{"code":"a","description":"d","timeoutMs":100}"""))
        // 0/负数 → 忽略回落引擎缺省（钳到 1s 会让程序秒死；缺省 60s 下超时语义也不会被关闭）
        assertEquals(PtcGuest.DEFAULT_TIMEOUT_MS, timeoutOf("""{"code":"a","description":"d","timeoutMs":0}"""))
        assertEquals(PtcGuest.DEFAULT_TIMEOUT_MS, timeoutOf("""{"code":"a","description":"d","timeoutMs":-5}"""))
        // 高于上限 → 钳到 MAX（轮次预算之外再兜一层）
        assertEquals(PtcRunCode.MAX_TIMEOUT_MS, timeoutOf("""{"code":"a","description":"d","timeoutMs":999999}"""))
        // 合法区间 → 原样
        assertEquals(90_000L, timeoutOf("""{"code":"a","description":"d","timeoutMs":90000}"""))
        // 非数字 / 缺失 → 引擎缺省
        assertEquals(PtcGuest.DEFAULT_TIMEOUT_MS, timeoutOf("""{"code":"a","description":"d","timeoutMs":"很快"}"""))
        assertEquals(PtcGuest.DEFAULT_TIMEOUT_MS, timeoutOf("""{"code":"a","description":"d"}"""))
    }

    @Test
    fun `code 或 description 缺失与空白拒绝`() {
        assertTrue(PtcRunCode.parseArgs("") is PtcRunCode.Parsed.Invalid)
        assertTrue(PtcRunCode.parseArgs("not json") is PtcRunCode.Parsed.Invalid)
        assertTrue(PtcRunCode.parseArgs("""{"description":"测试"}""") is PtcRunCode.Parsed.Invalid)
        assertTrue(PtcRunCode.parseArgs("""{"code":"  ","description":"测试"}""") is PtcRunCode.Parsed.Invalid)
        assertTrue(PtcRunCode.parseArgs("""{"code":"return 1"}""") is PtcRunCode.Parsed.Invalid)
        assertTrue(PtcRunCode.parseArgs("""{"code":"return 1","description":"   "}""") is PtcRunCode.Parsed.Invalid)
    }

    // ===== toolResult =====

    @Test
    fun `成功回填——discardCompletion 只回 logs，return 值不进历史`() {
        val text = PtcRunCode.toolResult(
            PtcEngine.RunOutcome(resultJson = "\"完成\"", error = null, timeout = false, logs = listOf("\"第一步\"", "\"第二步\"")),
        )
        // 4b-3 对齐 DSH discardCompletion：程序 return 值刻意不给模型（体积无约束，
        // 绕过存档纪律；DSH 同款），logs 是唯一通道
        assertEquals("\"第一步\"\n\"第二步\"", text)
    }

    @Test
    fun `成功回填——全空给占位引导`() {
        val text = PtcRunCode.toolResult(
            PtcEngine.RunOutcome(resultJson = "\"有返回值\"", error = null, timeout = false, logs = emptyList()),
        )
        assertTrue("占位必须引导模型产出且点明 return 不回", text.contains("console.log") && text.contains("不会回"))
    }

    @Test
    fun `失败回填——诊断与已捕获输出`() {
        val text = PtcRunCode.toolResult(
            PtcEngine.RunOutcome(resultJson = null, error = "boom at line 3", timeout = false, logs = listOf("\"before\"")),
        )
        assertTrue(text.startsWith("code run failed: boom at line 3"))
        assertTrue(text.contains("Captured output:"))
        assertTrue(text.contains("\"before\""))
    }

    @Test
    fun `超时回填——timeout 标志经 error 诊断表达`() {
        val text = PtcRunCode.toolResult(
            PtcEngine.RunOutcome(resultJson = null, error = "guest evaluation timed out after 60000ms", timeout = true),
        )
        assertTrue(text.contains("code run failed:"))
        assertTrue(text.contains("timed out"))
    }

    // ===== 提示词段与 callId =====

    @Test
    fun `PTC_ONLY 指令——DSH 语义三要素`() {
        val text = PtcRunCode.PTC_ONLY_INSTRUCTION
        assertTrue("点名唯一具名工具", text.contains("run_code"))
        assertTrue("其他直调失败", text.contains("唯一能直接调用") && text.contains("失败"))
        assertTrue("程序内到达 + tools.* 调用形", text.contains("await tools.") && text.contains("程序内"))
        assertTrue("多步任务必须显式 update_plan（2026-12-17 任务单丢失修）", text.contains("tools.update_plan"))
        // 2026-12-17 真机「写诗配图」没建任务单：提示词把「多步」的判据写死 + 要求第一步先建计划，
        // 不再靠模型自己理解「多步」（旧文案只说「多步任务先调用」，模型一次 run_code 做完就跳过）
        assertTrue("多步判据要显式（≥2 个动作/工具配合）", text.contains("两个以上动作") && text.contains("工具配合"))
        assertTrue("必须是第一步", text.contains("第一步") && text.contains("不要跳过计划"))
    }

    @Test
    fun `子派发 callId——DSH 同款格式`() {
        assertEquals("call_1:ptc:3", PtcRunCode.subCallId("call_1", 3))
        assertEquals("call_abc:ptc:1", PtcRunCode.subCallId("call_abc", 1))
    }

    // ===== 程序内限流（4b-3，DSH maxSubCallsPerMinute 同源）=====

    @Test
    fun `maxSubCalls 随程序超时预算伸缩`() {
        assertEquals(1024L, PtcRunCode.maxSubCalls(60_000L))
        assertEquals(2048L, PtcRunCode.maxSubCalls(120_000L))
        // DSH 公式 floor(timeoutMs/60000 × 1024)：1s 预算 = 17 次（短预算配小额度）
        assertEquals(17L, PtcRunCode.maxSubCalls(1_000L))
        // 非整分钟向下取整
        assertEquals(512L, PtcRunCode.maxSubCalls(30_000L))
    }
}
