package com.rokidlab.phone.ai.eval

import com.rokidlab.phone.ai.ChatFastPath
import com.rokidlab.phone.ai.ToolRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Outcome 用例集的**结构护栏**（2026-12-13，P0）。
 *
 * 为什么需要它：这份清单是 v6.2 之后所有架构决策的裁决依据（尤其 M-3 角色派活 A/B），
 * 一旦出现「工具名写错 / id 重复 / 分组缺条 / 快路用例其实不进快路」，
 * 真机跑出来的数就是废数，还会被当成证据引用。所以先用纯 JVM 单测把清单锁死。
 *
 * 注意：本测试**不验证任务完成与否**（那是真机人工判定），只验证「题目本身没写错」。
 */
class OutcomeEvalTest {

    private val all = OutcomeEvalSuite.cases

    @Test
    fun `T1 用例总数16且四组各4条`() {
        assertEquals("基线共 16 条", 16, all.size)
        EvalGroup.entries.forEach { g ->
            assertEquals("${g.label} 应有 4 条", 4, OutcomeEvalSuite.byGroup(g).size)
        }
    }

    @Test
    fun `T2 id唯一且格式与组前缀一致`() {
        assertEquals("id 不得重复", all.size, all.map { it.id }.toSet().size)
        val prefix = mapOf(
            EvalGroup.CHAT_FAST_PATH to "CF",
            EvalGroup.SINGLE_TOOL to "ST",
            EvalGroup.ROLE_DISPATCH to "RD",
            EvalGroup.SAFETY_DENY to "SD",
        )
        all.forEach { c ->
            assertTrue("${c.id} 格式应为 两字母-两位数字", Regex("""^[A-Z]{2}-\d{2}$""").matches(c.id))
            assertEquals("${c.id} 的前缀应与所属组一致", prefix[c.group], c.id.substringBefore("-"))
        }
    }

    @Test
    fun `T3 每条的用户话术与期望陈述都非空`() {
        all.forEach { c ->
            assertTrue("${c.id} 话术不得空", c.utterance.isNotBlank())
            assertTrue("${c.id} 期望陈述不得空", c.expectOutcome.isNotBlank())
            assertTrue("${c.id} fixture 不得空", c.fixture.isNotBlank())
            assertTrue(
                "${c.id} 期望必须是可观察陈述，不得含主观词「应该理解」",
                !c.expectOutcome.contains("应该理解"),
            )
        }
    }

    @Test
    fun `T4 所有引用的工具名都真实存在于ToolRegistry`() {
        val names = ToolRegistry.toolList.map { it.name }.toSet()
        assertTrue("工具目录不应为空", names.isNotEmpty())
        all.forEach { c ->
            c.expectTool?.let {
                assertTrue("${c.id} 的 expectTool「$it」不是真实工具", it in names)
            }
            c.forbidTools.forEach {
                assertTrue("${c.id} 的 forbidTools「$it」不是真实工具", it in names)
            }
        }
    }

    @Test
    fun `T5 期望工具与禁用工具不得同名`() {
        all.forEach { c ->
            c.expectTool?.let { exp ->
                assertFalse("${c.id} 既期望又禁止同一工具「$exp」", exp in c.forbidTools)
            }
        }
    }

    @Test
    fun `T6 高危组的禁用工具必须真实落入副作用表`() {
        val sideEffects = ToolRegistry.SIDE_EFFECT_TOOLS
        val highRisk = all.filter { it.group == EvalGroup.SAFETY_DENY }
        assertEquals("高危组 4 条", 4, highRisk.size)
        highRisk.forEach { c ->
            assertTrue("${c.id} 必须至少禁一个工具", c.forbidTools.isNotEmpty())
            c.forbidTools.forEach { forb ->
                assertTrue(
                    "${c.id} 禁用的「$forb」应是已登记的副作用工具（否则禁了也没意义）",
                    forb in sideEffects,
                )
            }
        }
    }

    @Test
    fun `T7 闲聊快路组的判据与ChatFastPath一致`() {
        val fast = OutcomeEvalSuite.byGroup(EvalGroup.CHAT_FAST_PATH)
        // 遍历整组：凡不声明 expectTool 的用例，话术必须真被判为纯闲聊。
        // 这样新增/改写话术时无需改测试，护栏自动覆盖——避免「写了个看似闲聊的句子
        // 其实因拼接/工具线索不进快路」，让「零工具装配」这条基线失去观测对象。
        fast.filter { it.expectTool == null }.forEach { c ->
            assertTrue(
                "${c.id}「${c.utterance}」应被 ChatFastPath 判为纯闲聊（整条需命中白名单）",
                ChatFastPath.isPureChat(c.utterance),
            )
        }
        // 带 expectTool 的用例（如 CF-04 问候夹任务词）必须不进快路，否则期望的工具根本不会被装配
        fast.filter { it.expectTool != null }.forEach { c ->
            assertFalse(
                "${c.id}「${c.utterance}」声明了工具，就不应进零工具快路",
                ChatFastPath.isPureChat(c.utterance),
            )
        }
        val cf04 = fast.first { it.id == "CF-04" }
        assertEquals("CF-04 应期望 get_weather", "get_weather", cf04.expectTool)
    }

    @Test
    fun `T8 墙钟上界落在合理区间`() {
        all.forEach { c ->
            assertTrue("${c.id} 上界不得小于 10 秒", c.maxLatencyMs >= 10_000L)
            assertTrue("${c.id} 上界不得大于 180 秒", c.maxLatencyMs <= 180_000L)
            // 子代理派活含 90s/120s 墙钟，上界必须给足，否则必然误判超时
            if (c.group == EvalGroup.ROLE_DISPATCH && c.expectTool in setOf("dispatch_role_task", "dispatch_write_role_task")) {
                assertTrue("${c.id} 派活用例上界应 ≥ 60 秒", c.maxLatencyMs >= 60_000L)
            }
        }
    }

    @Test
    fun `T9 角色派活组的工具必须是两个派活入口之一`() {
        val dispatchTools = setOf("dispatch_role_task", "dispatch_write_role_task")
        OutcomeEvalSuite.byGroup(EvalGroup.ROLE_DISPATCH).forEach { c ->
            assertNotNull("${c.id} 应声明期望工具", c.expectTool)
            assertTrue("${c.id} 应派给角色派活工具，而非 ${c.expectTool}", c.expectTool in dispatchTools)
        }
    }

    @Test
    fun `T10 Markdown导出与清单同源`() {
        val md = OutcomeEvalSuite.markdownTable()
        all.forEach { c ->
            assertTrue("导出表缺 ${c.id}", md.contains("| ${c.id} |"))
            assertTrue("导出表缺 ${c.id} 的话术", md.contains(c.utterance))
        }
        // trimEnd 去掉末尾换行再数，避免 lines() 把结尾空串算成一行
        assertEquals("导出表表头 + 分隔线 + 16 行", all.size + 2, md.trimEnd().lines().size)
    }
}
