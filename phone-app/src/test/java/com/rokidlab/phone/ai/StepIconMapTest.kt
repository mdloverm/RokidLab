package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 过程卡片图标映射（[StepIconMap]）契约测试。
 *
 * ⚠️ 双端同源：本测试钉住 iconId 契约集合（= RokidLink `ProcessTimelineController.STEP_ICONS`
 * 键集合）。改 [StepIconMap] 的任何图标都必须**两端同步**——眼镜端少了对应
 * `ic_step_*.xml` 会静默丢图标，多了没有下发的图标则是死资源。
 */
class StepIconMapTest {

    // 与 RokidLink AiChannelProtocolTest 里的 contract 集合**逐字一致**（改任一端必须同步）
    private val glassesContract = setOf(
        "auto_awesome", "menu_book", "build", "compress", "checklist",
        "check_circle", "settings", "storage", "report",
        "search", "web", "folder_open", "terminal", "music_note",
        "alarm", "visibility", "smartphone", "image", "photo_camera",
        "mic", "science", "smart_toy", "track_changes", "info",
        "cast", "extension",
    )

    @Test
    fun `iconId 契约集合与眼镜端 STEP_ICONS 键集合一致`() {
        assertEquals(glassesContract, StepIconMap.ALL_IDS)
        // 每个 iconId 都对应眼镜端一个 ic_step_<id>.xml 资源（命名约定即契约）
        StepIconMap.ALL_IDS.forEach { id ->
            assertTrue("眼镜端缺 res/drawable/ic_step_$id.xml", glassesContract.contains(id))
        }
    }

    @Test
    fun `全部 Kind 的 iconId 都在契约集合内`() {
        AgentStep.Kind.values().forEach { kind ->
            val id = StepIconMap.iconIdOf(kind, toolName = null)
            assertTrue("kind=$kind 推出表外 iconId=$id", StepIconMap.ALL_IDS.contains(id))
        }
    }

    @Test
    fun `全部 Kind 的图标互不相同（TOOL 域细分除外）`() {
        // TOOL 的兜底是 build；其余 kind 各一个图标，否则两类步骤等于没区分
        val icons = AgentStep.Kind.values()
            .filter { it != AgentStep.Kind.TOOL }
            .map { StepIconMap.iconIdOf(it, toolName = null) }
        assertEquals(icons.size, icons.toSet().size)
        // 非 TOOL kind 不该占用扳手兜底（build 是 TOOL 的语义位）
        assertTrue("build", !icons.contains("build"))
    }

    @Test
    fun `TOOL 按域细分 未知工具兜底扳手`() {
        // 已知静态工具 → 按域出图标
        assertEquals(StepIconMap.ID_SEARCH, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "search_web"))
        assertEquals(StepIconMap.ID_TERMINAL, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "run_shell"))
        assertEquals(StepIconMap.ID_FOLDER_OPEN, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "read_text_file"))
        assertEquals(StepIconMap.ID_MUSIC_NOTE, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "control_music"))
        assertEquals(StepIconMap.ID_ALARM, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "manage_timer"))
        assertEquals(StepIconMap.ID_SCIENCE, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "research_subtask"))
        // 伪工具/MCP 工具/未知工具 → 各自的兜底，绝不返回空串
        assertEquals(StepIconMap.ID_EXTENSION, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "mcp__srv__anything"))
        assertEquals(StepIconMap.ID_BUILD, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, "not_a_real_tool"))
        assertEquals(StepIconMap.ID_BUILD, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, ""))
        assertEquals(StepIconMap.ID_BUILD, StepIconMap.iconIdOf(AgentStep.Kind.TOOL, null))
    }

    @Test
    fun `iconOf 与 iconIdOf 同源（同一映射两份输出）`() {
        // 同一 kind+工具名下两个函数都不能为空（ImageVector / iconId 来自同一张表）
        AgentStep.Kind.values().forEach { kind ->
            assertNotNull("kind=$kind iconOf 为空", StepIconMap.iconOf(kind, "search_web"))
            assertTrue("kind=$kind iconIdOf 出表", StepIconMap.ALL_IDS.contains(StepIconMap.iconIdOf(kind, "search_web")))
        }
    }
}
