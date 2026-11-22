package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AiuiPageToolBridge 的纯 JVM 回归测试（ink 0.20 配套，2026-11-17）。
 *
 * 等待表是 call_page_tool 工具的请求-应答中枢：出错的用户可见表现是
 * 「agent 调用页面工具永远超时」——等待者没被唤醒（onResult 未命中 cbId）、
 * 帧重复入队（offer 失败被吞）、超时语义含糊，全都会造成同一个静默挂起。
 * 把这三条语义钉在测试里（同 [AiuiHostBridgeTest] 的判据：静默失败只能靠单测钉住）。
 */
class AiuiPageToolBridgeTest {

    @Test
    fun `onResult 唤醒等待者并返回结果帧`() {
        // 等待者先注册（真实链路：先下发 pagetool 再等结果）
        val t = Thread {
            Thread.sleep(150)
            AiuiPageToolBridge.onResult("""{"cbId":"t1","ok":true,"result":"done"}""")
        }
        t.isDaemon = true
        t.start()
        val frame = AiuiPageToolBridge.await("t1", 5_000)
        assertEquals("""{"cbId":"t1","ok":true,"result":"done"}""", frame)
        t.join(5_000)
    }

    @Test
    fun `无等待者的结果帧直接丢弃不崩溃`() {
        // 诊断残留/迟到帧：不能抛异常（AsrBridgeCoordinator 读线程是未捕获异常终点）
        AiuiPageToolBridge.onResult("""{"cbId":"nobody","ok":true,"result":"orphan"}""")
        // 且不能污染后续同 cbId 的等待（帧已丢，再次等待应超时而非拿到旧帧）
        assertNull(AiuiPageToolBridge.await("nobody", 200))
    }

    @Test
    fun `超时返回 null 且不残留状态`() {
        assertNull(AiuiPageToolBridge.await("t2", 200))
        // 超时后再来的帧属于无等待者（等待表已语义失效），应被丢弃而不是留下脏状态
        AiuiPageToolBridge.onResult("""{"cbId":"t2","ok":false,"error":"late"}""")
        assertNull(AiuiPageToolBridge.await("t2", 200))
    }

    @Test
    fun `结果帧先于await到达也能取到（prepare消除竞态窗口）`() {
        // 真实调用序：callPageTool 先 prepare 建等待表再下发 —— 上行帧（读线程）
        // 与发起线程并发，预建队列必须兜住这帧，await 立即返回而不是等到超时
        AiuiPageToolBridge.prepare("t3")
        AiuiPageToolBridge.onResult("""{"cbId":"t3","ok":true,"result":"early"}""")
        val frame = AiuiPageToolBridge.await("t3", 5_000)
        assertTrue(frame != null && frame.contains("early"))
    }

    @Test
    fun `未prepare直接await时早到的帧会被丢弃（语义如设计）`() {
        // 无 prepare = 无等待者，帧按孤儿丢弃；await 超时返回 null 而非挂死
        AiuiPageToolBridge.onResult("""{"cbId":"t4","ok":true,"result":"early"}""")
        assertNull(AiuiPageToolBridge.await("t4", 200))
    }
}
