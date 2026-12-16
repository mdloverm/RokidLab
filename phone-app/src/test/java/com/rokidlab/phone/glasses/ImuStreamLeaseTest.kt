package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ImuStreamLease] 单测：时钟/发送器注入，零 real sleep。
 * 断言全部指向生产类本身（不是测试里复制一份实现），锁住 lease 的关键不变量。
 */
class ImuStreamLeaseTest {

    private class Clock(var now: Long = 1_000L) : () -> Long {
        override fun invoke(): Long = now
        fun advance(ms: Long) { now += ms }
    }

    /** 记录每次下发 (start, keepAlive)，并可设失败码。 */
    private class Sender : (Boolean, Boolean) -> Int {
        val calls = mutableListOf<Pair<Boolean, Boolean>>()
        var nextCode = 0
        override fun invoke(start: Boolean, keep: Boolean): Int {
            calls += start to keep
            return nextCode
        }
        val last: Pair<Boolean, Boolean>? get() = calls.lastOrNull()
    }

    private fun newLease(clock: Clock, sender: Sender) = ImuStreamLease(sender, clock)

    // ── 1. 单 owner：acquire 发一次 start，release 发一次 stop ──
    @Test
    fun `single owner acquires then releases`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        val a = lease.acquire("interaction:query", ImuStreamLease.Kind.INTERACTION, 10_000)
        assertTrue(a.sent); assertTrue(a.start); assertFalse(a.keepAlive)
        assertEquals(1, sender.calls.size)

        val r = lease.release("interaction:query")
        assertTrue(r.sent); assertFalse(r.start)
        assertEquals(listOf(true to false, false to false), sender.calls)
    }

    // ── 2. 幂等：重复 acquire 同一 owner 只续租、不重复发 ──
    @Test
    fun `repeated acquire of same owner is idempotent`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquire("interaction:confirm", ImuStreamLease.Kind.INTERACTION, 40_000)
        clock.advance(10_000)
        val again = lease.acquire("interaction:confirm", ImuStreamLease.Kind.INTERACTION, 40_000)

        assertEquals("re-arm must not re-send", ImuStreamLease.Decision.Reason.NO_CHANGE, again.reason)
        assertEquals("still one start", 1, sender.calls.size)
        assertEquals(1, lease.activeCount())
    }

    // ── 3. 多 owner：任意 release 不停流，最后一个 release 才停 ──
    @Test
    fun `stream stops only when last owner releases`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquire("a", ImuStreamLease.Kind.INTERACTION, 100_000)
        lease.acquire("b", ImuStreamLease.Kind.INTERACTION, 100_000)
        lease.acquire("c", ImuStreamLease.Kind.INTERACTION, 100_000)
        assertEquals("only one start for three owners", 1, sender.calls.size)

        lease.release("a"); lease.release("b")
        assertEquals("still running while c holds", 1, sender.calls.size)
        assertTrue("still running", lease.hasActive())

        val last = lease.release("c")
        assertTrue(last.sent); assertFalse(last.start)
        assertEquals(2, sender.calls.size)
        assertFalse("no owners left", lease.hasActive())
    }

    // ── 4. keepAlive = 任意 RESIDENT 租约；INTERACTION 单独不保活 ──
    @Test
    fun `keepAlive is true if any resident lease active`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquire("interaction:query", ImuStreamLease.Kind.INTERACTION, 10_000)
        assertFalse("interaction alone must not keep alive", sender.last!!.second)

        val res = lease.acquire("resident:headup", ImuStreamLease.Kind.RESIDENT, 0)
        assertTrue("resident joins -> keepAlive true", res.keepAlive)
        assertEquals(true to true, sender.last)

        // RESIDENT 归还后只剩 INTERACTION → keepAlive 回落 false，但流继续
        val after = lease.release("resident:headup")
        assertTrue(after.sent); assertTrue(after.start); assertFalse(after.keepAlive)
        assertEquals(true to false, sender.last)
    }

    // ── 5. TTL 到期自动归还并停流 ──
    @Test
    fun `expired lease is pruned and stream stops`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquire("interaction:query", ImuStreamLease.Kind.INTERACTION, 10_000)
        clock.advance(9_999)
        val before = lease.reconcile()
        assertEquals("not expired 1ms before", ImuStreamLease.Decision.Reason.NO_CHANGE, before.reason)
        assertEquals(1, lease.activeCount())

        clock.advance(1)
        val d = lease.reconcile()
        assertTrue("expiry triggers stop", d.sent); assertFalse(d.start)
        assertEquals(0, lease.activeCount())
        assertEquals(false to false, sender.last)
    }

    // ── 6. 发送失败不记账 → 下次 reconcile 自动重试 ──
    @Test
    fun `failed send is not recorded and retries next reconcile`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)
        sender.nextCode = -2 // 链路未就绪

        val fail = lease.acquire("a", ImuStreamLease.Kind.INTERACTION, 100_000)
        assertEquals(ImuStreamLease.Decision.Reason.SEND_FAILED, fail.reason)

        sender.nextCode = 0
        val retry = lease.reconcile()
        assertTrue("retry succeeds", retry.sent); assertTrue(retry.start)
        assertEquals("two send attempts", 2, sender.calls.size)
    }

    // ── 7. force 补发 start（probe re-arm），但无常驻时 probe 无停流权 ──
    @Test
    fun `force re-arms start but never stops when no lease`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquire("interaction:confirm", ImuStreamLease.Kind.INTERACTION, 40_000)
        val forced = lease.reconcile(force = true)
        assertEquals(ImuStreamLease.Decision.Reason.FORCED, forced.reason)
        assertTrue(forced.sent); assertTrue(forced.start)
        assertEquals("force re-sent start", 2, sender.calls.size)

        // 无租约时 force 不发 stop —— 停流权只在 release/TTL
        lease.release("interaction:confirm")
        val n = sender.calls.size
        val forcedEmpty = lease.reconcile(force = true)
        assertEquals(ImuStreamLease.Decision.Reason.NO_CHANGE, forcedEmpty.reason)
        assertEquals("force with no lease must not send", n, sender.calls.size)
    }

    // ── 8. H1 回归护栏：确认租约期内，probe 的 reconcile 不掐流 ──
    @Test
    fun `probe cannot stop stream while confirmation lease active`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        // 用户占据确认窗：租约在，流在跑
        lease.acquire("interaction:confirm", ImuStreamLease.Kind.INTERACTION, 40_000)
        val n = sender.calls.size

        // 确认窗内 probe 跑 reconcile（租约 TTL=40s，窗口内推进 3×10s=30s 尚有效）
        // 旧设计里 probe 会把「手势产生的新鲜数据」误判成「无常驻消费者」而发 stop。
        repeat(3) {
            clock.advance(10_000)
            val d = lease.reconcile() // 租约在 → 期望态不变 → 零发送
            assertEquals(ImuStreamLease.Decision.Reason.NO_CHANGE, d.reason)
        }
        assertEquals("probe must never send anything while confirm lease holds", n, sender.calls.size)
        assertTrue("stream still running", sender.last!!.first)

        // 确认结束归还 → 此时才停
        lease.release("interaction:confirm")
        assertFalse(sender.last!!.first)
    }

    // ── 9. snapshot 只读且输出稳定 ──
    @Test
    fun `snapshot is sorted and read-only`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)
        assertEquals("none", lease.snapshot())

        lease.acquire("resident:rules", ImuStreamLease.Kind.RESIDENT, 0)
        lease.acquire("interaction:choice", ImuStreamLease.Kind.INTERACTION, 125_000)
        val n = sender.calls.size
        val snap = lease.snapshot()
        assertEquals("interaction:choice:I125000ms,resident:rules:R∞", snap)
        assertEquals("snapshot must not send", n, sender.calls.size)
    }

    // ── 10. P2 常驻开关映射：三判据各自独立，keepAlive 取并集 ──
    @Test
    fun `syncResident maps three switches independently`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        // 仅开规则：start + keepAlive=true（RESIDENT）
        assertTrue(lease.syncResident(rulesArmed = true, shakeArmed = false, headUpArmed = false))
        assertEquals(true to true, sender.last)

        // 加开抬头：期望态仍 (run=true, keep=true) → 幂等零发送
        val n = sender.calls.size
        assertFalse("adding another resident is idempotent", lease.syncResident(true, false, true))
        assertEquals(n, sender.calls.size)
        assertEquals("rules + headup active (shake off)", 2, lease.activeCount())

        // 全关：三个 RESIDENT 归还 → 最后一个 release 发 stop
        lease.syncResident(false, false, false)
        assertEquals(false to false, sender.last)
        assertEquals(0, lease.activeCount())
    }

    // ── 11. P2 关键不变量：常驻全关时，交互租约仍在 → 不误停流 ──
    @Test
    fun `closing all resident switches does not stop interaction-held stream`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.syncResident(true, false, false) // 常驻开，流在跑
        lease.acquire("interaction:confirm", ImuStreamLease.Kind.INTERACTION, 40_000)

        // 用户关掉所有常驻开关：常驻租约全归还，但确认手势租约还在 → 流必须继续。
        // keepAlive 从 true 降为 false（无 RESIDENT 了）是合法的一次 start 重发，
        // 绝不是 stop —— 这正是「不误停交互手势」的核心不变量。
        lease.syncResident(false, false, false)
        assertEquals(1, lease.activeCount())
        assertEquals("stream continues with keepAlive demoted, never stopped", true to false, sender.last)

        // 确认结束归还 → 此时才停
        lease.release("interaction:confirm")
        assertFalse(sender.last!!.first)
    }

    // ══════════════ P3 交互租约 ══════════════

    // ── 12. P3 核心：并发两个 confirm 按 id 隔离，先归还的不掐断另一个 ──
    @Test
    fun `concurrent confirms are isolated by id`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquireConfirm("pc-1")
        lease.acquireConfirm("tc-2") // 两级泳道并发的第二个确认
        assertEquals(2, lease.activeCount())
        assertEquals(true to false, sender.last) // 非交互无 RESIDENT → keepAlive false

        // 手机通道先结束：还有眼镜通道在等 → 流必须继续（这正是共用单一 owner 会踩的坑）
        val n = sender.calls.size
        lease.releaseConfirm("pc-1")
        assertEquals(n, sender.calls.size)
        assertEquals("glass confirm still waiting", 1, lease.activeCount())
        assertTrue(sender.last!!.first)

        // 眼镜通道也结束 → 此时才停
        lease.releaseConfirm("tc-2")
        assertFalse(sender.last!!.first)
        assertEquals(0, lease.activeCount())
    }

    // ── 13. 分级 TTL：不同交互 owner 到期时间各异，到期自动清理 ──
    @Test
    fun `interaction TTL tiers expire independently`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquireConfirm("c")   // 40s
        lease.acquireChoice("q")    // 125s
        lease.acquireQuery()        // 10s
        assertEquals(3, lease.activeCount())

        // 推进 41s：confirm(40s) 与 query(10s) 都过期，只剩 choice(125s)
        clock.advance(41_000)
        lease.reconcile()
        assertEquals("confirm+query expired, only choice alive", 1, lease.activeCount())
        assertFalse(lease.snapshot().contains(ImuStreamLease.confirmOwner("c")))
        assertFalse(lease.snapshot().contains(ImuStreamLease.OWNER_QUERY))

        // 再推进 85s（累计 126s）：choice(125s) 也过期 → 全清 → stop
        clock.advance(85_000)
        lease.reconcile()
        assertEquals(0, lease.activeCount())
        assertFalse("all TTLs expired -> stop", sender.last!!.first)
    }

    // ── 14. query 短租约：拿数据即归还，无常驻时秒停 ──
    @Test
    fun `query lease stops immediately on release with no resident`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquireQuery()
        assertTrue(sender.last!!.first) // acquire 触发 start
        lease.releaseQuery()
        assertFalse("sync query releases immediately", sender.last!!.first)
    }

    // ── 15. query 叠在常驻上：归还 query 不误停常驻流 ──
    @Test
    fun `query release keeps resident stream alive`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.syncResident(true, false, false) // 常驻在，keepAlive=true
        lease.acquireQuery() // 期望态未变（run=true keep=true）→ 零发送
        val n = sender.calls.size
        lease.releaseQuery()
        assertEquals("query over resident is a no-op on stream", n, sender.calls.size)
        assertTrue(sender.last!!.first)
        assertTrue(sender.last!!.second) // keepAlive 仍 true
    }

    // ── 16. headmotion 多订阅者：最后一个退订才停上游流 ──
    @Test
    fun `headmotion multi-subscriber release`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquireHeadMotion("page-a")
        lease.acquireHeadMotion("page-b")
        assertEquals(2, lease.activeCount())
        val n = sender.calls.size
        lease.releaseHeadMotion("page-a")
        assertEquals(n, sender.calls.size) // 幂等，仍有订阅者
        lease.releaseHeadMotion("page-b")
        assertFalse("last subscriber gone -> stop", sender.last!!.first)
    }

    // ── 17. 混合 owner：常驻 + 两个 confirm + headmotion，逐个归还直到全空 ──
    @Test
    fun `mixed owners stop only after last release`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.syncResident(true, false, false) // 常驻
        lease.acquireConfirm("pc-1")
        lease.acquireConfirm("tc-2")
        lease.acquireHeadMotion("page")
        assertEquals(4, lease.activeCount())

        lease.syncResident(false, false, false)
        lease.releaseConfirm("pc-1")
        lease.releaseConfirm("tc-2")
        assertTrue("headmotion still holds", sender.last!!.first)
        lease.releaseHeadMotion("page")
        assertFalse("now truly empty -> stop", sender.last!!.first)
        assertEquals(0, lease.activeCount())
    }

    // ══════════════ P4 probe 门禁 ══════════════

    // ── 18. probe hasActive 门禁：交互租约在即视为活跃，无论常驻开关 ──
    @Test
    fun `probe hasActive true for interaction-only lease`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        assertFalse("no lease at boot", lease.hasActive())
        // 常驻三开关全关，仅有一个确认手势租约（P4 前旧逻辑会因 hasResidentConsumer=false
        // 把「新鲜数据」误判成该停流）——probe 门禁必须认出交互租约。
        lease.acquireConfirm("pc-1")
        assertTrue("interaction-only lease counts as active", lease.hasActive())
        assertEquals(1, lease.activeCount())
    }

    // ── 19. P4 H1 完整回归：确认窗内多轮 probe force，流绝不中断 ──
    @Test
    fun `probe force during confirm never stops stream`() {
        val clock = Clock(); val sender = Sender(); val lease = newLease(clock, sender)

        lease.acquireConfirm("tc-1") // 眼镜端确认，常驻全关
        assertTrue(lease.hasActive())
        val afterAcquire = sender.calls.size

        // probe 每轮：hasActive=true → init/start 引擎；stale 时 reconcile(force=true)。
        // 无论 force 多少次，keepAlive 从 RESIDENT 算= false 但流持续 start，绝不发 stop。
        repeat(4) {
            clock.advance(8_000) // 累计 32s < confirm TTL 40s，租约仍有效
            val d = lease.reconcile(force = true)
            assertTrue("probe re-arm sends start", d.sent)
            assertTrue("stream stays on", d.start)
            assertFalse("never keepAlive for interaction-only", d.keepAlive)
        }
        assertTrue("still active inside TTL", lease.hasActive())
        // 确认结束归还 → 此时才停
        lease.releaseConfirm("tc-1")
        assertFalse(sender.last!!.first)
        assertTrue(afterAcquire >= 1)
    }
}
