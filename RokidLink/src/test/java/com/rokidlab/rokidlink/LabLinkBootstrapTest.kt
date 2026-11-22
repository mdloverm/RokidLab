package com.rokidlab.rokidlink

import com.rokid.cxr.CXRServiceBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.Socket

/**
 * LabLinkBootstrap 进程级自举回归测试。
 *
 * 2026-11-06 真机首轮验证失败的根因：BtTunnelService.startLabLink() 首行
 * `if (labLinkServer?.boundPort != -1) return` 在字段为 null 时恒真 ⇒ 服务端从未创建，
 * 而整套 :protocol 单测全绿（测的是 LabLinkServer 自身，没人测「谁把它启动」）。
 * 本文件专门锁住「冷启动真的在 listen」这一层宿主语义。
 */
class LabLinkBootstrapTest {

    private lateinit var originalFactory: () -> LabLinkServer

    @Before
    fun setUp() {
        originalFactory = LabLinkBootstrap.serverFactory
        LabLinkBootstrap.stop() // 清掉其它测试可能留下的 active
        // JVM 单测用临时端口，绝不占用真机 7700
        LabLinkBootstrap.serverFactory = { LabLinkServer(port = 0, logFn = { }) }
    }

    @After
    fun tearDown() {
        LabLinkBootstrap.stop()
        LabLinkBootstrap.serverFactory = originalFactory
    }

    /** 原 bug 直击：active == null 时必须创建并真的 bind，而不是「幂等」地空转返回。 */
    @Test
    fun `cold start creates a real listening server`() {
        assertNull("precondition: no active server", LabLinkServer.active)

        val server = LabLinkBootstrap.ensureStarted("test-cold")

        assertNotNull("冷启动必须创建服务端（原实现在这里直接 return）", server)
        assertSame(server, LabLinkServer.active)
        assertTrue("must be listening, not just instantiated", server!!.isListening)
        assertTrue("ephemeral port expected", server.boundPort > 0)
        // 真 TCP 握手：能连上才说明 listen 生效（AUTH 必然被拒，但三次握手先于 AUTH）
        Socket("127.0.0.1", server.boundPort).use { }
    }

    @Test
    fun `repeated ensureStarted is idempotent`() {
        val first = LabLinkBootstrap.ensureStarted("first")
        val second = LabLinkBootstrap.ensureStarted("second")
        assertNotNull(first)
        assertSame(first, second)
        assertSame(first, LabLinkServer.active)
        assertEquals(0L, first!!.sessionsOpened.get())
    }

    /** 服务 onDestroy 后进程仍存活：active 清空，下轮 ll_discover 必须能重建。 */
    @Test
    fun `stop clears active and next ensure restarts`() {
        val first = LabLinkBootstrap.ensureStarted("first")!!
        LabLinkBootstrap.stop()

        assertNull(LabLinkServer.active)
        assertFalse(first.isListening)

        val second = LabLinkBootstrap.ensureStarted("after-stop")
        assertNotNull(second)
        assertNotSame(first, second)
        assertSame(second, LabLinkServer.active)
        assertTrue(second!!.isListening)
    }

    /** accept 线程意外死亡但 active 未被清理：巡检/自举帧必须识别并重建，不能把令牌发给死实例。 */
    @Test
    fun `stale active instance with dead listen socket is rebuilt`() {
        val stale = LabLinkBootstrap.ensureStarted("stale")!!
        stale.stop() // 只停实例，故意不清 active —— 模拟半死状态
        assertFalse(stale.isListening)
        assertSame(stale, LabLinkServer.active)

        val fresh = LabLinkBootstrap.ensureStarted("rebuild")
        assertNotNull(fresh)
        assertNotSame(stale, fresh)
        assertSame(fresh, LabLinkServer.active)
        assertTrue(fresh!!.isListening)
    }

    /** 绑定失败不能把死实例挂到 active 上（否则 provisionToken 与在场判据全部静默失效）。 */
    @Test
    fun `bind failure leaves no active zombie and recovers next round`() {
        var created: LabLinkServer? = null
        // IllegalArgumentException: port out of range:-1 —— 稳定且无需占用真实端口
        LabLinkBootstrap.serverFactory = {
            LabLinkServer(port = -1, logFn = { }).also { created = it }
        }

        val failed = LabLinkBootstrap.ensureStarted("bad-port")
        assertNull(failed)
        assertNull(LabLinkServer.active)
        assertTrue(
            "失败原因必须可定位，实际=${created?.lastStartError}",
            created?.lastStartError?.contains("IllegalArgumentException") == true,
        )

        LabLinkBootstrap.serverFactory = { LabLinkServer(port = 0, logFn = { }) }
        val recovered = LabLinkBootstrap.ensureStarted("recover")
        assertNotNull(recovered)
        assertSame(recovered, LabLinkServer.active)
        assertTrue(recovered!!.isListening)
        assertNull("成功后必须清掉上一次的失败原因", recovered.lastStartError)
    }

    /** 眼镜端到达数必须只统计「真的分发到 handler」的帧，才能与手机端 routed 对账。 */
    @Test
    fun `delivered counter counts only frames actually dispatched to a handler`() {
        LabDownlinkDispatcher.clear()
        LabDownlinkDispatcher.resetDeliveredForTest()
        try {
            LabDownlinkDispatcher.register(
                "test_topic",
                CXRServiceBridge.MsgCallback { _, _, _ -> },
            )
            assertTrue(LabDownlinkDispatcher.dispatch("test_topic", null))
            assertEquals(1L, LabDownlinkDispatcher.deliveredCount())
            assertFalse(LabDownlinkDispatcher.dispatch("unregistered", null))
            assertEquals(
                "missing handler must not be counted as delivered",
                1L,
                LabDownlinkDispatcher.deliveredCount(),
            )
        } finally {
            LabDownlinkDispatcher.clear()
            LabDownlinkDispatcher.resetDeliveredForTest()
        }
    }

    /** 第七轮真机：50 帧阈值下短会话一条 `downlink delivered` 都打不出来，计数等于没生效。 */
    @Test
    fun `delivered progress threshold fires within a short real session`() {
        assertEquals(10L, LabDownlinkDispatcher.DELIVERED_LOG_STRIDE)
        assertFalse("9 帧不该刷日志", LabDownlinkDispatcher.shouldLogDelivered(9, 0))
        assertTrue(
            "10 帧必须打（阈值退回 50 时这里会红）",
            LabDownlinkDispatcher.shouldLogDelivered(10, 0),
        )
        assertFalse("上次已打到 10，19 帧不该重复打", LabDownlinkDispatcher.shouldLogDelivered(19, 10))
        assertTrue(LabDownlinkDispatcher.shouldLogDelivered(20, 10))
    }

    /** 通告窗口增量与手机端 prevWindowRouted 共用「通告」边界；断链收尾不能吞掉增量。 */
    @Test
    fun `announce window ledger reports deltas and keeps them after session down`() {
        val ledger = LabDownlinkDispatcher.WindowLedger()
        assertEquals(0L, ledger.onAnnounce(0))
        assertEquals(7L, ledger.onAnnounce(7))
        assertEquals(3L, ledger.sinceAnnounce(10))
        assertEquals(
            "断链收尾只查询、不能推进边界，否则下次通告会丢掉这 3 帧",
            3L,
            ledger.onAnnounce(10),
        )
        assertEquals(0L, ledger.sinceAnnounce(10))
    }
}
