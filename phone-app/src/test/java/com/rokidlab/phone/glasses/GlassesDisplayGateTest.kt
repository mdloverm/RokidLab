package com.rokidlab.phone.glasses

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P0 显示调度闸门纯逻辑回归（2026-12-04）。
 *
 * 不测实际下发（sendEnabled=false 关掉 CXR 依赖），只锁住三条不变式：
 * ① CONFIRM 在场压后所有低优先级层；② token 防乱序 release；
 * ③ clearAll / 幂等 release 后所有层恢复，永不残留"锁死不显示"。
 */
class GlassesDisplayGateTest {

    @Before
    fun setUp() {
        GlassesDisplayGate.resetForTest()
        GlassesDisplayGate.sendEnabled = false
    }

    @After
    fun tearDown() {
        GlassesDisplayGate.resetForTest()
    }

    @Test
    fun `无占用时所有层都可显示`() {
        for (layer in GlassesDisplayGate.Layer.values()) {
            assertTrue("$layer 应可显示", GlassesDisplayGate.canShow(layer))
        }
        assertFalse(GlassesDisplayGate.isBlocked())
        assertNull(GlassesDisplayGate.currentLayerForTest())
    }

    @Test
    fun `确认占用后压后其它所有层但确认自身放行`() {
        val token = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        assertTrue("确认自身必须放行", GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.CONFIRM))
        assertFalse("过程被压后", GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.PROCESS))
        assertFalse("图表被压后", GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.CHART))
        assertFalse("图片被压后", GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.IMAGE))
        assertFalse("HUD 被压后", GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.HUD))
        assertTrue(GlassesDisplayGate.isBlocked())
        GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, token)
    }

    @Test
    fun `非确认层申请占用不改变闸门状态`() {
        val token = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.IMAGE)
        assertTrue("非 CONFIRM 层 acquire 恒返回 0", token == 0L)
        assertFalse("非 CONFIRM 层不得占用屏幕", GlassesDisplayGate.isBlocked())
        assertTrue(GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.PROCESS))
    }

    @Test
    fun `乱序 release 不得解掉新一轮占用`() {
        val tokenA = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        // 模拟 A 结束后 B 立刻占用（tokenB 更大）
        val tokenB = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        assertTrue(tokenB > tokenA)
        // A 的迟到 release 到达 —— 必须被忽略
        GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, tokenA)
        assertTrue("旧 token 不得解掉新占用", GlassesDisplayGate.isBlocked())
        assertFalse(GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.HUD))
        // 只有 B 的 release 能解
        GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, tokenB)
        assertFalse(GlassesDisplayGate.isBlocked())
        assertTrue(GlassesDisplayGate.canShow(GlassesDisplayGate.Layer.HUD))
    }

    @Test
    fun `release 幂等且 clearAll 无条件恢复所有层`() {
        val token = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, token)
        GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, token) // 第二次幂等
        assertFalse(GlassesDisplayGate.isBlocked())

        GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        assertTrue(GlassesDisplayGate.isBlocked())
        GlassesDisplayGate.clearAll("test abort")
        assertFalse("clearAll 后必须恢复", GlassesDisplayGate.isBlocked())
        for (layer in GlassesDisplayGate.Layer.values()) {
            assertTrue("$layer 应在 clearAll 后恢复", GlassesDisplayGate.canShow(layer))
        }
    }
}
