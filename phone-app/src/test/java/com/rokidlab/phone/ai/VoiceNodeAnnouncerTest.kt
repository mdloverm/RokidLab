package com.rokidlab.phone.ai

import com.rokidlab.phone.ai.VoiceNodeAnnouncer.NodeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * [VoiceNodeAnnouncer] 的判定单测（纯 JVM）。
 *
 * 覆盖四道闸（成功/静默/节流/名单）与三类节点的归类；每条用例前重置节流状态。
 */
class VoiceNodeAnnouncerTest {

    @Before
    fun reset() = VoiceNodeAnnouncer.resetForTest()

    @Test
    fun `file saved tool classifies as FILE_SAVED`() {
        val kind = VoiceNodeAnnouncer.onToolDone(
            toolName = ToolRegistry.TOOL_CODE_FILE, ok = true, silent = false,
            durationMs = 1_000, nowMs = 10_000,
        )
        assertEquals(NodeKind.FILE_SAVED, kind)
    }

    @Test
    fun `research tools classify as RESEARCH_DONE`() {
        for (name in VoiceNodeAnnouncer.RESEARCH_TOOLS) {
            VoiceNodeAnnouncer.resetForTest()
            val kind = VoiceNodeAnnouncer.onToolDone(
                toolName = name, ok = true, silent = false,
                durationMs = 1_000, nowMs = 10_000,
            )
            assertEquals(name, NodeKind.RESEARCH_DONE, kind)
        }
    }

    @Test
    fun `long plain tool classifies as LONG_TOOL_DONE`() {
        val kind = VoiceNodeAnnouncer.onToolDone(
            toolName = "http_request", ok = true, silent = false,
            durationMs = VoiceNodeAnnouncer.LONG_TOOL_MS, nowMs = 10_000,
        )
        assertEquals(NodeKind.LONG_TOOL_DONE, kind)
    }

    @Test
    fun `short plain tool does not announce`() {
        assertNull(
            VoiceNodeAnnouncer.onToolDone(
                toolName = "http_request", ok = true, silent = false,
                durationMs = VoiceNodeAnnouncer.LONG_TOOL_MS - 1, nowMs = 10_000,
            )
        )
    }

    @Test
    fun `failed tool does not announce`() {
        assertNull(
            VoiceNodeAnnouncer.onToolDone(
                toolName = ToolRegistry.TOOL_CODE_FILE, ok = false, silent = false,
                durationMs = 5_000, nowMs = 10_000,
            )
        )
    }

    @Test
    fun `silent tool does not announce`() {
        assertNull(
            VoiceNodeAnnouncer.onToolDone(
                toolName = ToolRegistry.TOOL_CODE_FILE, ok = true, silent = true,
                durationMs = 5_000, nowMs = 10_000,
            )
        )
    }

    @Test
    fun `throttle suppresses rapid consecutive announces`() {
        assertEquals(
            NodeKind.RESEARCH_DONE,
            VoiceNodeAnnouncer.onToolDone("search_web", true, false, 1_000, nowMs = 10_000),
        )
        // 间隔不足 MIN_GAP_MS：第二条（哪怕同为关键节点）压掉
        assertNull(
            VoiceNodeAnnouncer.onToolDone(
                ToolRegistry.TOOL_CODE_FILE, true, false, 5_000,
                nowMs = 10_000 + VoiceNodeAnnouncer.MIN_GAP_MS - 1,
            )
        )
    }

    @Test
    fun `announce resumes after gap`() {
        assertEquals(
            NodeKind.RESEARCH_DONE,
            VoiceNodeAnnouncer.onToolDone("search_web", true, false, 1_000, nowMs = 10_000),
        )
        assertEquals(
            NodeKind.FILE_SAVED,
            VoiceNodeAnnouncer.onToolDone(
                ToolRegistry.TOOL_CODE_FILE, true, false, 5_000,
                nowMs = 10_000 + VoiceNodeAnnouncer.MIN_GAP_MS,
            ),
        )
    }
}
