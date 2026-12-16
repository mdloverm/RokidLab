package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [WifiRouteCircuitBreaker] 状态机单测：时钟可控，零 real sleep。 */
class WifiRouteCircuitBreakerTest {

    private class Clock(var now: Long = 1_000L) : () -> Long {
        override fun invoke(): Long = now
        fun advance(ms: Long) { now += ms }
    }

    @Test
    fun `allows wifi until consecutive failures reach trip`() {
        val clock = Clock()
        val b = WifiRouteCircuitBreaker(failTrip = 2, cooldownMs = 100_000, clock = clock)
        assertTrue(b.shouldTryWifi())
        assertFalse("first fail must not trip", b.onFailure())
        assertTrue("one fail still allows wifi", b.shouldTryWifi())
        assertTrue("second fail trips", b.onFailure())
        assertFalse("tripped -> skip wifi", b.shouldTryWifi())
    }

    @Test
    fun `cooldown expiry lets one probe through and re-failure re-cools`() {
        val clock = Clock()
        val b = WifiRouteCircuitBreaker(failTrip = 2, cooldownMs = 100_000, clock = clock)
        b.onFailure(); b.onFailure() // trip at t=1000, cooldown until 101000
        assertEquals(100_000L, b.cooldownRemainingMs())

        clock.advance(99_999L)
        assertFalse("still cooling 1ms before expiry", b.shouldTryWifi())
        clock.advance(1L)
        assertTrue("expiry allows a probe", b.shouldTryWifi())

        // 探测失败（clock 已在 101000）→ 重新冷却到 201000
        assertTrue("probe fail re-trips", b.onFailure())
        assertEquals(100_000L, b.cooldownRemainingMs())
        clock.advance(100_000L)
        assertTrue("second probe allowed", b.shouldTryWifi())
    }

    @Test
    fun `success resets streak and cooldown immediately`() {
        val clock = Clock()
        val b = WifiRouteCircuitBreaker(failTrip = 2, cooldownMs = 100_000, clock = clock)
        b.onFailure()
        b.onSuccess() // 一次成功即清零计数
        assertFalse("streak cleared: one fail no longer trips", b.onFailure())
        assertTrue(b.shouldTryWifi())

        b.onFailure() // 累计 2 次 → trip
        assertFalse(b.shouldTryWifi())
        b.onSuccess() // 冷却中成功（例如探测连上）→ 立刻解除
        assertTrue("success clears cooldown", b.shouldTryWifi())
        assertEquals(0L, b.cooldownRemainingMs())
    }

    @Test
    fun `non-consecutive failures never trip`() {
        val clock = Clock()
        val b = WifiRouteCircuitBreaker(failTrip = 2, cooldownMs = 100_000, clock = clock)
        repeat(5) {
            b.onFailure()
            b.onSuccess() // 每次失败后夹一次成功：计数永远到不了 2
        }
        assertTrue("alternating fail/success must never trip", b.shouldTryWifi())
        assertEquals(0L, b.cooldownRemainingMs())
    }
}
