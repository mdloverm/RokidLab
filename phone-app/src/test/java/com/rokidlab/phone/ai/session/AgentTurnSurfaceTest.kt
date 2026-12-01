package com.rokidlab.phone.ai.session

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

/**
 * [AgentTurnSurface] 本轮渲染面端口契约（阶段四 4a-1，2026-12-01）。
 *
 * 内核对 UI 状态持有器（`store.ChatStateHolder`）的直写点收敛于此：
 * UI 泳道的默认装配在 AiConversationService 内（依赖 Android 单例，不可 JVM 测），
 * 这里锁的是端口本身的契约 —— headless 泳道（4a-2/4a-3 接入）依赖的两条：
 * ① QUIET 全通道 null（`?.invoke` 天然静默，不抛异常）；
 * ② 自有实现按构造逐通道可达。
 */
class AgentTurnSurfaceTest {

    @Test
    fun `QUIET 全通道为 null 静默语义`() {
        // headless 泳道的核心语义：所有通道为 null，调用点 ?.invoke 天然跳过。
        // 逐通道显式 invoke 验证"静默"不是"抛异常被吞"。
        AgentTurnSurface.QUIET.onTokenCap?.invoke(123_000)
        AgentTurnSurface.QUIET.onTokenTotal?.invoke(null)
        AgentTurnSurface.QUIET.onTokenTotal?.invoke(456)
        AgentTurnSurface.QUIET.onArtifactFile?.invoke("snake", "app/index.html", File("m"))
        assertNull(AgentTurnSurface.QUIET.onTokenCap)
        assertNull(AgentTurnSurface.QUIET.onTokenTotal)
        assertNull(AgentTurnSurface.QUIET.onArtifactFile)
    }

    @Test
    fun `自有实现逐通道可达`() {
        var cap: Int? = null
        var total: Int? = null
        var artifact: Triple<String, String, File>? = null
        val surface = AgentTurnSurface(
            onTokenCap = { cap = it },
            onTokenTotal = { total = it },
            onArtifactFile = { p, rel, mirror -> artifact = Triple(p, rel, mirror) },
        )
        surface.onTokenCap?.invoke(300_000)
        surface.onTokenTotal?.invoke(1_234)
        surface.onTokenTotal?.invoke(null) // 轮首清零语义
        val mirror = File("aiui_projects/snake/app/index.html")
        surface.onArtifactFile?.invoke("snake", "app/index.html", mirror)
        assertEquals(300_000, cap)
        assertNull(total)
        assertEquals("snake", artifact?.first)
        assertEquals("app/index.html", artifact?.second)
        assertSame(mirror, artifact?.third)
    }

    private fun assertEquals(expected: Any?, actual: Any?) {
        org.junit.Assert.assertEquals(expected, actual)
    }
}
