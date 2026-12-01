package com.rokidlab.phone.ai.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 并行工具有界滚动池契约（3a，2026-12-01，对齐 DSH rolling pool）。
 *
 * 契约核心：① 并发不超 cap；② 提交顺序 = model order（单一提交者确定性）；
 * ③ skip 不发射、不占空位；④ 空位释放后队列里下一个才起跑（滚动）。
 */
class BoundedToolPoolTest {

    /**
     * 发射池任务：launch 起真线程（与生产端专属线程同构），任务体完成后归还空位。
     * 返回 (池, 全部任务线程) —— 由各测试自行 join 收口，避免「latch 只等发射」的竞态。
     */
    private fun launchPool(
        cap: Int,
        count: Int,
        shouldSkip: (Int) -> Boolean = { false },
        onSkipped: (MutableList<Int>)? = null,
        taskBody: (Int) -> Unit,
    ): Pair<BoundedToolPool, List<Thread>> {
        val pool = BoundedToolPool(cap)
        val threads = Collections.synchronizedList(mutableListOf<Thread>())
        pool.submitOrdered(
            count = count,
            shouldSkip = shouldSkip,
            onSkipped = { pos -> onSkipped?.add(pos) },
            launch = { pos ->
                Thread {
                    try {
                        taskBody(pos)
                    } finally {
                        pool.releaseSlot()
                    }
                }.apply {
                    start()
                    threads.add(this)
                }
            },
        )
        return pool to threads.toList()
    }

    private fun joinAll(threads: List<Thread>) {
        threads.forEach {
            it.join(10_000)
            // Thread.join(millis) 返回 void：完成与否要用 isAlive 判断
            assertTrue("任务线程未在 10s 内完成（疑似死锁）", !it.isAlive)
        }
    }

    @Test
    fun `并发不超上限_空位全部归还`() {
        val cap = 3
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val (pool, threads) = launchPool(cap, count = 10) { _ ->
            val cur = active.incrementAndGet()
            maxActive.updateAndGet { old -> maxOf(old, cur) }
            Thread.sleep(30)
            active.decrementAndGet()
        }
        joinAll(threads)
        assertEquals("任务全部完成后并发应归零", 0, active.get())
        assertTrue("并发峰值 ${maxActive.get()} 超过上限 $cap", maxActive.get() in 1..cap)
        assertEquals("空位未全部归还", cap, pool.availableSlots())
    }

    @Test
    fun `model_order 提交顺序确定性`() {
        // cap=1：下一个任务必须等上一个归还空位才起跑 ⇒ 起跑序严格等于提交序
        val startOrder = Collections.synchronizedList(mutableListOf<Int>())
        val (_, threads) = launchPool(cap = 1, count = 8) { pos -> startOrder.add(pos) }
        joinAll(threads)
        assertEquals((0 until 8).toList(), startOrder.toList())
    }

    @Test
    fun `skip 不发射不占空位`() {
        val launched = Collections.synchronizedList(mutableListOf<Int>())
        val skipped = Collections.synchronizedList(mutableListOf<Int>())
        val (_, threads) = launchPool(
            cap = 1,
            count = 6,
            shouldSkip = { it % 2 == 0 },
            onSkipped = skipped,
        ) { pos -> launched.add(pos) }
        joinAll(threads)
        // 偶数位全部跳过（不发射），奇数位按 model order 起跑；
        // cap=1 且 3 个 skip 全程不 acquire ⇒ 若 skip 错误占位会在此死锁（join 超时兜底）
        assertEquals(listOf(1, 3, 5), launched.toList())
        assertEquals(listOf(0, 2, 4), skipped.toList())
    }

    @Test
    fun `滚动复用_占满后新任务等空位`() {
        val cap = 2
        val gate = CountDownLatch(1)
        val launched = AtomicInteger()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        // submitOrdered 会阻塞在第三个任务上（无空位）——放到独立提交者线程跑
        val pool = BoundedToolPool(cap)
        val taskThreads = Collections.synchronizedList(mutableListOf<Thread>())
        val submitter = Thread {
            pool.submitOrdered(count = 6) { _ ->
                Thread {
                    try {
                        active.incrementAndGet()
                        maxActive.updateAndGet { old -> maxOf(old, active.get()) }
                        launched.incrementAndGet()
                        gate.await(10, TimeUnit.SECONDS)
                    } finally {
                        active.decrementAndGet()
                        pool.releaseSlot()
                    }
                }.apply {
                    start()
                    taskThreads.add(this)
                }
            }
        }
        submitter.start()
        // 前 cap 个占位进入等待；若第 3 个也起跑 = 上界被破坏
        var waited = 0L
        while (launched.get() < cap && waited < 5_000) { Thread.sleep(20); waited += 20 }
        Thread.sleep(100) // 留出「违规第 3 个起跑」的窗口
        assertEquals("滚动池未在上限处截住后续任务", cap, launched.get())
        gate.countDown() // 放行 → 空位滚动，剩余任务逐个补位
        submitter.join(10_000)
        assertTrue("提交者未在 10s 内收尾", !submitter.isAlive)
        taskThreads.forEach {
            it.join(10_000)
            assertTrue("任务线程未在 10s 内完成", !it.isAlive)
        }
        assertEquals(6, launched.get())
        assertTrue("并发峰值超上限", maxActive.get() <= cap)
        assertEquals("空位未全部归还", cap, pool.availableSlots())
    }

    @Test
    fun `cap 收底到 1 不死锁`() {
        val launched = Collections.synchronizedList(mutableListOf<Int>())
        val (_, threads) = launchPool(cap = 0, count = 4) { pos -> launched.add(pos) }
        joinAll(threads)
        assertEquals((0 until 4).toList(), launched.toList())
    }
}
