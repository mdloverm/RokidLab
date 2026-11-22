package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ll_discover` 引导失败日志的可观测性回归（2026-11-06 第六/七轮真机取证驱动）。
 *
 * 真机 headless 恢复时 8 分钟刷了 20 条一模一样的 `not delivered`，既分不清原因、
 * 又淹没有效信息。这里锁住两条不变式：
 * ① 同一原因只打一条（去掉节流就红）；
 * ② 原因变化 / 恢复后重新可见，不能因为节流把新故障吞掉。
 */
class ProvisionFailureLoggerTest {

    @Test
    fun `same reason is logged once and repeats are only counted`() {
        val logs = ArrayList<String>()
        val logger = ProvisionFailureLogger { logs.add(it) }

        repeat(20) { logger.onFailure(DiscoverReasons.LINK_DOWN) }

        assertEquals("去掉同原因节流就会变成 20 条刷屏", 1, logs.size)
        assertTrue(logs[0].contains(DiscoverReasons.LINK_DOWN))
        assertEquals(19L, logger.suppressedCount())
    }

    @Test
    fun `reason change is logged immediately with the suppressed tail`() {
        val logs = ArrayList<String>()
        val logger = ProvisionFailureLogger { logs.add(it) }

        repeat(5) { logger.onFailure(DiscoverReasons.LINK_DOWN) }
        logger.onFailure(DiscoverReasons.NO_CLIENT)

        assertEquals(2, logs.size)
        assertTrue(logs[1].contains(DiscoverReasons.NO_CLIENT))
        assertTrue(
            "上一条被抑制的次数必须随原因变化带出来，实际=${logs[1]}",
            logs[1].contains("previous=${DiscoverReasons.LINK_DOWN}") && logs[1].contains("4 repeats"),
        )
        assertEquals(0L, logger.suppressedCount())
    }

    @Test
    fun `recovery is logged once and the same reason can be reported again`() {
        val logs = ArrayList<String>()
        val logger = ProvisionFailureLogger { logs.add(it) }

        logger.onFailure(DiscoverReasons.NO_LINK)
        logger.onSuccess()
        assertEquals(2, logs.size)
        assertTrue(logs[1].contains("resuming connect"))
        assertTrue(logs[1].contains(DiscoverReasons.NO_LINK))

        logger.onSuccess()
        assertEquals("没有失败历史时不该刷恢复日志", 2, logs.size)

        logger.onFailure(DiscoverReasons.NO_LINK)
        assertEquals("恢复后同一原因再次故障必须重新可见", 3, logs.size)
        assertTrue(logs[2].contains(DiscoverReasons.NO_LINK))
    }

    @Test
    fun `send rejection and exception produce distinct reasons`() {
        val rejected = DiscoverReasons.sendRejected(-1)
        val threw = DiscoverReasons.sendThrew("lateinit property cxrL")
        assertTrue(rejected.contains("code=-1"))
        assertTrue(threw.contains("lateinit property cxrL"))
        assertTrue("两种失败必须可区分", rejected != threw)
    }
}
