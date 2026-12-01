package com.rokidlab.phone.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌宠随机轮播抽取逻辑单测（2026-11-26）：手机端大脑，从中文动作池按权重随机抽，
 * 不重复上一个动作；低权重拍只待机。
 */
class PetAutoPlayTest {

    private val pool = listOf("优雅女仆舞", "蓝鲸现世", "东张西望", "写代码", "三球抛接")

    @Test
    fun `低权重拍只待机不抽动作`() {
        // roll < 25 → 本拍纯待机，哪怕池里有动作
        assertNull(GlassHudToolProvider.pickPetActionName(pool, null, roll = 0, pick = 0))
        assertNull(GlassHudToolProvider.pickPetActionName(pool, null, roll = 24, pick = 3))
    }

    @Test
    fun `高权重拍抽到池内动作`() {
        val a = GlassHudToolProvider.pickPetActionName(pool, null, roll = 25, pick = 0)
        assertTrue(a in pool)
    }

    @Test
    fun `排除上一个动作避免连续重复`() {
        // 上一拍是「优雅女仆舞」，无论 pick 取何值都不会再抽到它
        repeat(50) { pick ->
            val a = GlassHudToolProvider.pickPetActionName(pool, "优雅女仆舞", roll = 99, pick = pick)
            assertTrue(a != null && a != "优雅女仆舞")
        }
    }

    @Test
    fun `pick取模均匀分布覆盖整池`() {
        // 排除 last 后池剩 4 个，pick=0..3 应各抽到不同动作（floorMod 正确）
        val seen = (0..3).map { GlassHudToolProvider.pickPetActionName(pool, "优雅女仆舞", 50, it) }.toSet()
        assertEquals(4, seen.size)
    }

    @Test
    fun `只有一个动作且是上一个时本拍待机`() {
        assertNull(GlassHudToolProvider.pickPetActionName(listOf("东张西望"), "东张西望", 80, 0))
    }

    @Test
    fun `空动画池返回空`() {
        assertNull(GlassHudToolProvider.pickPetActionName(emptyList(), null, 90, 0))
    }

    @Test
    fun `只有一个动作时高权重可抽到`() {
        assertEquals(
            "东张西望",
            GlassHudToolProvider.pickPetActionName(listOf("东张西望"), null, 90, 7),
        )
    }
}
