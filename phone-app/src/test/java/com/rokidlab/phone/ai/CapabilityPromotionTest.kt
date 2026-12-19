package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ① 晋级/覆盖出口 与 ② 模板清单注入 的纯函数契约单测（2026-12-18）：
 * - 晋级门 [CapabilityGate.promote]：只覆盖"自动产物 + 内容有变 + 样本够 + 现版偏弱"
 * - 内容门 [CapabilityGate.checkContent]：不查重名，但格式/越权仍是硬门
 * - [WorkflowTemplateStore.renderPromptList]：模板清单注入文本
 * - [WorkflowTemplateStore.parseStepsFromSnapshot]：回滚快照 → 步骤
 * - [CapabilityAutoTrigger.autoKindOf]：多步自动炼工作流、短序列炼技能
 * - [OpenAiService.buildContextTailMessage]：模板清单进尾消息 `<workflow_templates>` 段
 */
class CapabilityPromotionTest {

    private val known = setOf("search_web", "send_ai_text", "load_skill")

    private fun skill(name: String = "天气播报", body: String = "1. 调用 search_web 查询天气") =
        CapabilityCandidate(
            kind = CapabilityCandidate.Kind.SKILL,
            name = name,
            description = "查询天气并播报",
            body = body,
        )

    // ─────────────────── ① 晋级门 ───────────────────

    @Test
    fun `晋级门 拒绝覆盖非自动产物`() {
        val v = CapabilityGate.promote("aiui-dev", isAuto = false, identical = false, avgAfter = 50.0, nAfter = 10)
        assertFalse(v.ok)
        assertTrue(v.reason.contains("不是自动炼出"))
    }

    @Test
    fun `晋级门 内容一致时不覆盖`() {
        val v = CapabilityGate.promote("天气播报", isAuto = true, identical = true, avgAfter = 50.0, nAfter = 10)
        assertFalse(v.ok)
        assertTrue(v.reason.contains("一致"))
    }

    @Test
    fun `晋级门 现版样本不足不覆盖`() {
        val v = CapabilityGate.promote("天气播报", isAuto = true, identical = false, avgAfter = 40.0, nAfter = 3)
        assertFalse(v.ok)
        assertTrue(v.reason.contains("样本不足"))
    }

    @Test
    fun `晋级门 现版质量良好不覆盖`() {
        val v = CapabilityGate.promote("天气播报", isAuto = true, identical = false, avgAfter = 95.0, nAfter = 8)
        assertFalse(v.ok)
        assertTrue(v.reason.contains("质量良好"))
        // 恰好等于门槛也不覆盖（>=）
        assertFalse(CapabilityGate.promote("x", true, false, CapabilityGate.PROMOTE_QUALITY_FLOOR, 5).ok)
    }

    @Test
    fun `晋级门 自动产物样本够且现版偏弱时放行覆盖`() {
        val v = CapabilityGate.promote("天气播报", isAuto = true, identical = false, avgAfter = 70.0, nAfter = 5)
        assertTrue(v.ok)
        assertTrue(v.reason.isEmpty())
        // 刚好低于门槛也放行
        assertTrue(
            CapabilityGate.promote("x", true, false, CapabilityGate.PROMOTE_QUALITY_FLOOR - 0.1, 5).ok
        )
    }

    @Test
    fun `内容门 不查重名但格式与越权仍是硬门`() {
        // 同名能力也能过内容门（重名由晋级门另行判）；技能名须满足技能目录名规则
        assertTrue(CapabilityGate.checkContent(skill(name = "weather-broadcast"), known).ok)
        // 格式不过仍拒
        assertFalse(CapabilityGate.checkContent(skill(name = "bad name!"), known).ok)
        // 技能名不合法（驼峰/中文——installFromMarkdown 会失败）在门里前置拒绝
        val badName = CapabilityGate.checkContent(skill(name = "PhoneStatusAndTimeCheck"), known)
        assertFalse(badName.ok)
        assertTrue(badName.reason.contains("小写字母"))
        assertFalse(CapabilityGate.checkContent(skill(name = "天气播报"), known).ok)
        // 引用白名单外动作仍拒（即使通过了格式）
        val badRef = skill(name = "weather-broadcast", body = "1. 调用 delete_everything 删除全部数据")
        assertFalse(CapabilityGate.checkContent(badRef, known).ok)
    }

    @Test
    fun `技能名规范化 合法名原样返回`() {
        assertEquals("phone-status", CapabilityGate.normalizeSkillName("phone-status"))
        assertEquals("aiui-dev", CapabilityGate.normalizeSkillName("aiui-dev"))
        assertEquals("w2", CapabilityGate.normalizeSkillName("w2"))
    }

    @Test
    fun `技能名规范化 驼峰中文转合法 slug`() {
        assertEquals("phone-status-and-time-check", CapabilityGate.normalizeSkillName("PhoneStatusAndTimeCheck"))
        assertEquals("get-phone-status", CapabilityGate.normalizeSkillName("getPhoneStatus"))
        assertEquals("my-skill", CapabilityGate.normalizeSkillName("my_skill"))
        // 中英混排只留英文部分
        assertEquals("weather", CapabilityGate.normalizeSkillName("weather天气"))
        // 归一化结果必须过技能名规则，且幂等/确定性
        listOf("PhoneStatusAndTimeCheck", "天气播报", "123abc", "A".repeat(50)).forEach { raw ->
            val once = CapabilityGate.normalizeSkillName(raw)
            assertNull("应合法: $raw -> $once", SkillMarkdown.validateName(once))
            assertEquals("应幂等: $raw", once, CapabilityGate.normalizeSkillName(once))
            assertEquals("应确定: $raw", once, CapabilityGate.normalizeSkillName(raw))
        }
    }

    @Test
    fun `技能名规范化 纯中文或数字开头用兜底`() {
        val zh = CapabilityGate.normalizeSkillName("天气播报")
        assertTrue(zh.startsWith("skill-"))
        assertNull(SkillMarkdown.validateName(zh))
        val digit = CapabilityGate.normalizeSkillName("123abc")
        assertTrue(digit.startsWith("s-"))
        assertNull(SkillMarkdown.validateName(digit))
        val long = CapabilityGate.normalizeSkillName("a".repeat(50))
        assertEquals(32, long.length)
        assertNull(SkillMarkdown.validateName(long))
    }

    // ─────────────────── ② 模板清单注入 ───────────────────

    @Test
    fun `模板清单空列表不注入`() {
        assertNull(WorkflowTemplateStore.renderPromptList(emptyList()))
    }

    @Test
    fun `模板清单渲染名字用途步数且不泄露步骤正文`() {
        val list = listOf(
            WorkflowTemplateStore.Template(
                name = "晨间简报",
                description = "每天早上的例行简报",
                steps = listOf(
                    WorkflowTemplateStore.Step("查天气"),
                    WorkflowTemplateStore.Step("查日程"),
                    WorkflowTemplateStore.Step("汇总播报", listOf(0, 1)),
                ),
                createdAt = 1L,
            )
        )
        val text = WorkflowTemplateStore.renderPromptList(list)
        assertNotNull(text)
        assertTrue(text!!.contains("apply_workflow_template"))
        assertTrue(text.contains("- 晨间简报: 每天早上的例行简报（3 步）"))
        assertFalse(text.contains("查天气"))   // 渐进披露：清单不塞步骤正文
    }

    @Test
    fun `回滚快照可还原步骤与依赖`() {
        val steps = listOf(
            WorkflowTemplateStore.Step("查天气"),
            WorkflowTemplateStore.Step("查日程", listOf(0)),
            WorkflowTemplateStore.Step("播报", listOf(0, 1)),
        )
        val snap = WorkflowTemplateStore.buildPlanArguments(steps)
        val back = WorkflowTemplateStore.parseStepsFromSnapshot(snap)
        assertEquals(steps, back)
    }

    @Test
    fun `坏快照或空步骤返回 null`() {
        assertNull(WorkflowTemplateStore.parseStepsFromSnapshot("not json"))
        assertNull(WorkflowTemplateStore.parseStepsFromSnapshot("{}"))
        assertNull(WorkflowTemplateStore.parseStepsFromSnapshot("""{"steps":[{"title":""}]}"""))
    }

    @Test
    fun `自动提炼选形 多步炼工作流 短序列炼技能`() {
        val short = CapabilityAutoTrigger.Trace(listOf("search_web", "send_ai_text"), listOf("q", "text"))
        assertEquals(CapabilityCandidate.Kind.SKILL, CapabilityAutoTrigger.autoKindOf(short))

        val long = CapabilityAutoTrigger.Trace(
            listOf("search_web", "read_url", "send_ai_text"),
            listOf("q", "url", "text"),
        )
        assertEquals(CapabilityCandidate.Kind.WORKFLOW, CapabilityAutoTrigger.autoKindOf(long))
    }

    @Test
    fun `自动提炼选形 忽略控制工具且重复调用不凑数`() {
        // ask_user / update_plan 是控制工具，不算"做法"；search_web 重复两次也只算 1 个
        val trace = CapabilityAutoTrigger.Trace(
            listOf("ask_user", "search_web", "update_plan", "search_web", "send_ai_text"),
            listOf("", "q", "", "q2", "text"),
        )
        assertEquals(CapabilityCandidate.Kind.SKILL, CapabilityAutoTrigger.autoKindOf(trace))
    }

    // ─────────────────── 工作流命名（2026-12-18）───────────────────

    @Test
    fun `工作流名允许英文空格 技能名仍不允许`() {
        val en = CapabilityCandidate(
            kind = CapabilityCandidate.Kind.WORKFLOW,
            name = "Phone Status Check",
            description = "Check phone status",
            body = "1. Get time\n2. Get status",
            steps = listOf(
                WorkflowTemplateStore.Step("Get current time"),
                WorkflowTemplateStore.Step("Get phone status"),
            ),
        )
        assertTrue(CapabilityGate.format(en).ok)
        // 工作流带其它标点仍拒
        assertFalse(CapabilityGate.format(en.copy(name = "Phone Status!")).ok)
        // 技能仍不允许空格
        assertFalse(CapabilityGate.format(en.copy(kind = CapabilityCandidate.Kind.SKILL)).ok)
    }

    @Test
    fun `工作流命名指令按应用语言给简短功能名`() {
        val zh = CapabilityDistiller.distillInstructions(
            CapabilityCandidate.Kind.WORKFLOW, known, langCode = "zh",
        )
        assertTrue(zh.contains("简短中文功能名"))
        assertTrue(zh.contains("简体中文"))
        assertFalse(zh.contains("short plain English"))

        val en = CapabilityDistiller.distillInstructions(
            CapabilityCandidate.Kind.WORKFLOW, known, langCode = "en",
        )
        assertTrue(en.contains("short plain English feature name"))
        assertTrue(en.contains("English"))
        // 技能仍是英文 kebab（不受界面语言影响）
        val skEn = CapabilityDistiller.distillInstructions(
            CapabilityCandidate.Kind.SKILL, known, langCode = "en",
        )
        assertTrue(skEn.contains("kebab"))
    }

    @Test
    fun `同名不同功能判定 按步骤标题相似度`() {
        val status = listOf(
            WorkflowTemplateStore.Step("获取当前时间"),
            WorkflowTemplateStore.Step("查询手机状态"),
            WorkflowTemplateStore.Step("列出已安装应用"),
        )
        val status2 = listOf(
            WorkflowTemplateStore.Step("查询当前时间"),
            WorkflowTemplateStore.Step("查询手机状态信息"),
            WorkflowTemplateStore.Step("列出已安装应用"),
        )
        val weather = listOf(
            WorkflowTemplateStore.Step("查今天天气"),
            WorkflowTemplateStore.Step("播报穿衣建议"),
        )
        // 措辞微调（获取/查询）仍判同一功能
        assertTrue(CapabilityGate.sameWorkflowFunction(status, status2))
        // 不同功能判不同（即便名字撞了也不该覆盖）
        assertFalse(CapabilityGate.sameWorkflowFunction(status, weather))
        // 空步骤不算同一功能（保守：走另存而不是覆盖）
        assertFalse(CapabilityGate.sameWorkflowFunction(emptyList(), status))
        assertFalse(CapabilityGate.sameWorkflowFunction(status, emptyList()))
    }

    @Test
    fun `同名不同功能另起名 依次加后缀且不超长`() {
        assertEquals("手机状态速览-2", CapabilityGate.nextWorkflowName("手机状态速览", setOf("手机状态速览")))
        assertEquals(
            "手机状态速览-3",
            CapabilityGate.nextWorkflowName("手机状态速览", setOf("手机状态速览", "手机状态速览-2")),
        )
        // 没被占用原样返回
        assertEquals("手机状态速览", CapabilityGate.nextWorkflowName("手机状态速览", emptySet()))
        // 原名字已顶到 40 字：截断 base 后加后缀仍 ≤ 40
        val longName = "a".repeat(CapabilityCandidate.MAX_NAME_CHARS)
        val next = CapabilityGate.nextWorkflowName(longName, setOf(longName))!!
        assertTrue(next.length <= CapabilityCandidate.MAX_NAME_CHARS)
        assertTrue(next.endsWith("-2"))
        // 极端：全部被占返回 null（调用方拒掉本次）
        assertNull(CapabilityGate.nextWorkflowName("x", (0..99).map { if (it == 0) "x" else "x-$it" }.toSet(), maxTries = 3))
    }

    @Test
    fun `模板清单作为尾消息 workflow_templates 段下发`() {
        val service = OpenAiService(apiKey = "test-key")
        val plain = service.buildContextTailMessage()
        assertNull(plain)
        val msg = service.buildContextTailMessage(workflowTemplates = "以下是工作流模板清单\n- 晨间简报: 每天早上的例行简报（3 步）")
        assertNotNull(msg)
        val content = msg!!.getString("content")
        assertTrue(content.contains("<workflow_templates>"))
        assertTrue(content.contains("- 晨间简报: 每天早上的例行简报（3 步）"))
        assertTrue(content.contains("</workflow_templates>"))
        // 与技能段并存时两段都在，且各司其段
        val both = service.buildContextTailMessage(skills = "技能清单", workflowTemplates = "模板清单")!!
        assertEquals(true, both.getString("content").contains("<skills>\n技能清单\n</skills>"))
        assertEquals(true, both.getString("content").contains("<workflow_templates>\n模板清单\n</workflow_templates>"))
    }
}
