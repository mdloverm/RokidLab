package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 触摸目标锁定回归（2026-11-25 真机「只有点击、拖拽无效」）：
 * 旧逻辑每个事件都重判「触点是否在矩形内」，拖拽时手指滑出初始矩形 ⇒ MOVE/UP 被拦截
 * ⇒ WebView 收不到 ⇒ 拖拽断裂。修复＝DOWN 命中即锁定，锁定期间无条件续传。
 */
class DshPetTouchLockTest {

    private val down = 0
    private val up = 1
    private val move = 2
    private val cancel = 3

    @Test
    fun `click - down in rect then up in rect`() {
        val d1 = decidePetTouch(down, false, inRect = true)
        assertEquals(PetTouchDecision(true, true), d1)
        val d2 = decidePetTouch(up, d1.locked, inRect = true)
        assertEquals(PetTouchDecision(true, false), d2)
    }

    @Test
    fun `drag - move out of rect still forwarded while locked`() {
        val d1 = decidePetTouch(down, false, inRect = true)
        // 手指滑出初始矩形：inRect=false，但已锁定 ⇒ 必须续传且保持锁定
        val d2 = decidePetTouch(move, d1.locked, inRect = false)
        assertEquals(PetTouchDecision(true, true), d2)
        val d3 = decidePetTouch(move, d2.locked, inRect = false)
        assertEquals(PetTouchDecision(true, true), d3)
        // UP 即使落在矩形外也要交给 WebView 以正确结束手势，然后解锁
        val d4 = decidePetTouch(up, d3.locked, inRect = false)
        assertEquals(PetTouchDecision(true, false), d4)
    }

    @Test
    fun `outside down passes through and does not lock`() {
        val d1 = decidePetTouch(down, false, inRect = false)
        assertEquals(PetTouchDecision(false, false), d1)
        val d2 = decidePetTouch(move, d1.locked, inRect = true)
        assertEquals("未锁定时 MOVE 不应被截获", PetTouchDecision(false, false), d2)
    }

    @Test
    fun `no rect - down passes through`() {
        assertEquals(PetTouchDecision(false, false), decidePetTouch(down, false, inRect = false))
    }

    @Test
    fun `cancel releases lock`() {
        val d1 = decidePetTouch(down, false, inRect = true)
        val d2 = decidePetTouch(cancel, d1.locked, inRect = false)
        assertEquals(PetTouchDecision(true, false), d2)
        // 解锁后 MOVE 不再截获
        assertEquals(PetTouchDecision(false, false), decidePetTouch(move, d2.locked, inRect = false))
    }

    @Test
    fun `multi finger during lock is forwarded`() {
        val d1 = decidePetTouch(down, false, inRect = true)
        val pointerDown = 5
        assertEquals(PetTouchDecision(true, true), decidePetTouch(pointerDown, d1.locked, inRect = false))
    }
}
