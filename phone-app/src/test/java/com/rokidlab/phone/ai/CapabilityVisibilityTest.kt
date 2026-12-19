package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ③ 提示词归因键解析 与 ④ 可观测中心纯函数契约单测（2026-12-18）：
 * - [CapabilityExperiment.parsePromptKey]：`prompt:session:<id>` / `prompt:group:<id>` 解析
 * - [EvolutionCenter.kindOf]：四类 key 前缀归类
 * - [EvolutionCenter.qualityLabel]：无样本不装成 0 分
 * - [EvolutionCenter.Snapshot]：计数派生属性
 */
class CapabilityVisibilityTest {

    // ─────────────────── parsePromptKey ───────────────────

    @Test
    fun `提示词键 解析会话与分组`() {
        assertEquals("session" to "s-123", CapabilityExperiment.parsePromptKey("prompt:session:s-123"))
        assertEquals("group" to "g-9", CapabilityExperiment.parsePromptKey("prompt:group:g-9"))
    }

    @Test
    fun `提示词键 前后空白被裁剪`() {
        assertEquals("session" to "abc", CapabilityExperiment.parsePromptKey("prompt:session:  abc  "))
    }

    @Test
    fun `提示词键 非提示词或未知作用域返回空`() {
        assertNull(CapabilityExperiment.parsePromptKey("skill:天气播报"))
        assertNull(CapabilityExperiment.parsePromptKey("prompt:other:x"))
        assertNull(CapabilityExperiment.parsePromptKey("prompt:session:"))
        assertNull(CapabilityExperiment.parsePromptKey("prompt:session:   "))
        assertNull(CapabilityExperiment.parsePromptKey(""))
    }

    // ─────────────────── kindOf ───────────────────

    @Test
    fun `kindOf 四类资产归类`() {
        assertEquals("skill", EvolutionCenter.kindOf("skill:天气播报"))
        assertEquals("tool", EvolutionCenter.kindOf("tool:auto__weather"))
        assertEquals("workflow", EvolutionCenter.kindOf("workflow:晨间简报"))
        assertEquals("prompt", EvolutionCenter.kindOf("prompt:session:s1"))
    }

    @Test
    fun `kindOf 未知前缀返回空串`() {
        assertEquals("", EvolutionCenter.kindOf("foo:bar"))
        assertEquals("", EvolutionCenter.kindOf(""))
        assertEquals("", EvolutionCenter.kindOf("skillish:x"))
    }

    // ─────────────────── qualityLabel ───────────────────

    @Test
    fun `质量文案 无样本不装成0分`() {
        assertEquals("暂无质量样本", EvolutionCenter.qualityLabel(0.0, 0))
        assertEquals("暂无质量样本", EvolutionCenter.qualityLabel(88.8, -1))
    }

    @Test
    fun `质量文案 有样本保留一位小数`() {
        assertEquals("均分 87.5（4 次）", EvolutionCenter.qualityLabel(87.5, 4))
        assertEquals("均分 100.0（1 次）", EvolutionCenter.qualityLabel(100.0, 1))
    }

    // ─────────────────── Snapshot 计数 ───────────────────

    private fun cap(key: String, kind: String, versions: Int) = EvolutionCenter.CapabilityView(
        key = key,
        kind = kind,
        name = key.substringAfter(':'),
        summary = "",
        hits = 0,
        avgScore = 0.0,
        sampleCount = 0,
        versions = (1..versions).map { EvolutionCenter.VersionView(it, it * 1000L, "", it == versions) },
        deletable = kind == "skill" || kind == "tool",
    )

    @Test
    fun `快照计数 按类别与版本数派生`() {
        val snap = EvolutionCenter.Snapshot(
            capabilities = listOf(
                cap("skill:a", "skill", 2),
                cap("skill:b", "skill", 1),
                cap("tool:auto__a", "tool", 3),
                cap("workflow:w", "workflow", 2),
                cap("prompt:session:s", "prompt", 1),
            ),
            signatures = emptyList(),
            patches = emptyList(),
        )
        assertEquals(2, snap.autoSkillCount)
        assertEquals(1, snap.autoToolCount)
        assertEquals(1, snap.workflowCount)
        assertEquals(1, snap.promptCount)
        assertEquals(3, snap.versionedCount)
    }

    // ─────────────────── PTC 轨迹口径（run_code 是容器，不是做法） ───────────────────

    private fun trace(vararg names: String) =
        CapabilityAutoTrigger.Trace(names.toList(), List(names.size) { "" })

    @Test
    fun `PTC 轮 run_code 不算有效工具 嵌套工具才算`() {
        // 外层只有 run_code 且内部只调了一个工具：有效工具 1 个，不炼
        assertFalse(
            CapabilityAutoTrigger.shouldForge(
                com.rokidlab.phone.ai.session.TurnEndReason.COMPLETED, false, false,
                trace("run_code", "get_current_time"),
            )
        )
        // 外层 run_code + 内部两个嵌套派发：有效工具 2 个，可炼
        assertTrue(
            CapabilityAutoTrigger.shouldForge(
                com.rokidlab.phone.ai.session.TurnEndReason.COMPLETED, false, false,
                trace("run_code", "get_current_time", "get_phone_status"),
            )
        )
        // 只有 bare run_code：0 个有效工具
        assertFalse(
            CapabilityAutoTrigger.shouldForge(
                com.rokidlab.phone.ai.session.TurnEndReason.COMPLETED, false, false, trace("run_code"),
            )
        )
    }

    @Test
    fun `PTC 轮签名剔除 run_code 与直接调用同签名`() {
        assertEquals(
            "get_current_time→get_phone_status",
            CapabilityAutoTrigger.signatureOf(listOf("run_code", "get_current_time", "get_phone_status")),
        )
        // 与不经 PTC 的直接调用口径一致
        assertEquals(
            CapabilityAutoTrigger.signatureOf(listOf("get_current_time", "get_phone_status")),
            CapabilityAutoTrigger.signatureOf(listOf("run_code", "get_current_time", "get_phone_status")),
        )
    }

    @Test
    fun `PTC 轮选形按嵌套工具数 三工具成工作流`() {
        assertEquals(
            CapabilityCandidate.Kind.SKILL,
            CapabilityAutoTrigger.autoKindOf(trace("run_code", "get_current_time", "get_phone_status")),
        )
        assertEquals(
            CapabilityCandidate.Kind.WORKFLOW,
            CapabilityAutoTrigger.autoKindOf(
                trace("run_code", "get_current_time", "get_phone_status", "list_phone_apps")
            ),
        )
    }

    @Test
    fun `PTC 轮骨架不含 run_code 只有嵌套工具`() {
        val sk = CapabilityAutoTrigger.buildSkeleton(trace("run_code", "get_current_time", "get_phone_status"))
        assertFalse(sk.contains("run_code"))
        assertTrue(sk.contains("get_current_time()"))
        assertTrue(sk.contains("get_phone_status()"))
    }
}
