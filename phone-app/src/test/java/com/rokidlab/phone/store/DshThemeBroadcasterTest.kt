package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DshThemeBroadcaster 纯逻辑单测（2026-11-24 阶段 A 第二批）。
 * 假目标替代 WebView——断言的是注册/剔除/广播计数契约，不依赖 Android。
 */
class DshThemeBroadcasterTest {

    private class Target {
        val received = ArrayList<String>()
    }

    /** push 直写 received、不抛错。显式标 Unit：ArrayList.add 返回 Boolean，避免推断歧义。 */
    private val simplePush: (Target, String) -> Unit = { t, s -> t.received.add(s) }

    @Test
    fun `注册后广播能到达，注销后不再到达`() {
        val b = DshThemeBroadcaster(push = simplePush)
        val t1 = Target()
        val t2 = Target()
        assertTrue(b.register(t1))
        assertTrue(b.register(t2))
        assertEquals(2, b.targetCount())

        assertEquals(2, b.broadcast("s1"))
        assertEquals(listOf("s1"), t1.received)
        assertEquals(listOf("s1"), t2.received)

        b.unregister(t1)
        assertEquals(1, b.broadcast("s2"))
        assertEquals(listOf("s1"), t1.received) // 未再收到
        assertEquals(listOf("s1", "s2"), t2.received)
    }

    @Test
    fun `重复注册同一实例幂等，只投递一份`() {
        val b = DshThemeBroadcaster(push = simplePush)
        val t = Target()
        assertTrue(b.register(t))
        assertTrue(!b.register(t)) // 幂等：返回 false
        assertEquals(1, b.targetCount())
        assertEquals(1, b.broadcast("s"))
        assertEquals(listOf("s"), t.received)
    }

    @Test
    fun `注销未注册目标是 no-op`() {
        val b = DshThemeBroadcaster(push = simplePush)
        b.unregister(Target()) // 不抛错
        assertEquals(0, b.targetCount())
    }

    @Test
    fun `死亡目标广播前剔除，不参与投递`() {
        val b = DshThemeBroadcaster(push = simplePush, dead = { it.received.contains("dead") })
        val dead = Target().also { it.received.add("dead") } // 立即视为死亡
        val alive = Target()
        b.register(dead)
        b.register(alive)
        assertEquals(1, b.broadcast("s"))
        assertEquals(listOf("dead"), dead.received) // 死目标没收到脚本
        assertEquals(1, b.targetCount()) // 死目标已剔除，存活目标还在
    }

    @Test
    fun `push 抛错的目标当场剔除，其余目标继续收到`() {
        val b = DshThemeBroadcaster(push = simplePush)
        val broken = Target()
        val good = Target()
        b.register(broken)
        b.register(good)
        // 换成会抛错的 push：只对 broken 生效
        val b2 = DshThemeBroadcaster<Target>(
            push = { t, s ->
                if (t === broken) throw IllegalStateException("gone")
                t.received.add(s)
            },
        )
        b2.register(broken)
        b2.register(good)
        assertEquals(1, b2.broadcast("s")) // 只有 good 成功
        assertEquals(0, broken.received.size)
        assertEquals(listOf("s"), good.received)
        assertEquals(1, b2.targetCount()) // broken 已剔除
        // 下次广播不再尝试 broken
        assertEquals(1, b2.broadcast("s2"))
        assertEquals(listOf("s", "s2"), good.received)
    }

    @Test
    fun `空注册表广播返回 0 不抛错`() {
        val b = DshThemeBroadcaster(push = simplePush)
        assertEquals(0, b.broadcast("s"))
    }
}
