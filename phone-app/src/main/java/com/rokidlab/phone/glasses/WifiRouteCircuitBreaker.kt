package com.rokidlab.phone.glasses

/**
 * WiFi 传输路由熔断状态机（2026-12-15，LabLink 会话重建优化）。
 *
 * 背景：眼镜 WiFi IP 持久化在 [LabApplication.glassesIp]，即使实际只走蓝牙隧道，
 * 每次断链重连仍先 connect(WiFi) 白等 2s 超时才回落蓝牙。真机对话 5 次 churn
 * 白等 10s，且这段时间下行全回落 CXR、AI 回复可能卡住。
 *
 * 策略：连续 [failTrip] 次 WiFi 失败即熔断，[cooldownMs] 内 [shouldTryWifi] 返回
 * false（跳过 WiFi 直接走蓝牙）；冷却到期自动放一次探测。任一 WiFi 成功
 * [onSuccess] 立即清零，容忍偶发抖动、且 WiFi 真恢复时能自动切回。
 *
 * 纯 JVM 无 Android 依赖（时钟通过 [clock] 注入），便于单测。
 * 非线程安全：仅由 LabLinkClient 的 connectLoop 单线程调用。
 *
 * ⚠️ 定性（2026-12-15）：churn 的根因在底层 RFCOMM 批量断连，**App 层不可解**；
 * 本熔断只是缓解（把每次重建的 WiFi 白等 2s 压到 ~0.13s），**不是根治**，
 * 不要记为已修复。对外/官方侧口径见 docs/lablink-protocol-design.md §14.15。
 */
internal class WifiRouteCircuitBreaker(
    private val failTrip: Int = 2,
    private val cooldownMs: Long = 300_000L,
    private val clock: () -> Long,
) {
    private var failStreak = 0
    private var cooldownUntilMs = 0L

    /** 本轮是否允许尝试 WiFi。冷却期内为 false（探测轮除外——冷却到期自然为 true）。 */
    fun shouldTryWifi(): Boolean = clock() >= cooldownUntilMs

    /** WiFi 建连+AUTH 全程成功：清零失败计数与冷却。 */
    fun onSuccess() {
        failStreak = 0
        cooldownUntilMs = 0L
    }

    /**
     * WiFi 失败一次。返回 true 表示「本次失败刚好触发熔断」（供调用方打一条聚合日志）。
     * 熔断后即使失败次数继续涨也不重复置位冷却起点——每次探测失败都重新冷却
     * [cooldownMs]，这是期望行为（探测本身就是一次 onFailure）。
     */
    fun onFailure(): Boolean {
        failStreak++
        if (failStreak >= failTrip) {
            cooldownUntilMs = clock() + cooldownMs
            return true
        }
        return false
    }

    /** 剩余冷却毫秒数（日志对账用），已到期返回 0。 */
    fun cooldownRemainingMs(): Long = (cooldownUntilMs - clock()).coerceAtLeast(0L)
}
