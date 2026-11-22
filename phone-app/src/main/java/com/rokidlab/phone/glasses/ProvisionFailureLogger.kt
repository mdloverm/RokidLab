package com.rokidlab.phone.glasses

/**
 * `ll_discover` 引导失败的**原因字典 + 单一日志出口**（2026-11-06 第六/七轮真机取证驱动）。
 *
 * 真机现象：手机端 headless 恢复（`HudDataHub link=disconnected`）时 [AsrBridgeCoordinator]
 * 的 `sendLabDiscover()` 在 `linkProvider()==null` / `!linkAlive()` / `labLinkClient==null`
 * 三处**静默** return false，外部只能看到每轮一条
 * `ll_discover not delivered, skip connect this round`（15:23→15:30 共 20 条），
 * 完全分不清「链路为空」「未连接」「客户端没起来」。正撞项目审计判据 ⑬：
 * 「故障时能否区分『没发』与『发了没到』」。
 *
 * 现在每个早退分支写入 [DiscoverReasons] 里的具体原因，[ProvisionFailureLogger]
 * 对同一原因只打一条、重复次数累计进 suppressed，原因变化或恢复时再打总结：
 * 既不刷屏，也不丢「失败持续多久、最后停在哪个原因」。
 *
 * ⚠️ 日志只在 [LabLinkClient.connectLoop] 单线程产生，故本类不做同步；
 * 将来若有多线程调用方，需要自己串行化（别顺手加 synchronized 锁进 IO 路径）。
 */
internal object DiscoverReasons {
    const val NO_LINK = "CXR link null (headless / not bound)"
    const val LINK_DOWN = "CXR link not connected"
    const val NO_CLIENT = "LabLinkClient not started"
    const val UNKNOWN = "unknown (provision returned false without a reason)"

    /** sendCustomCmd 的返回值是平台可空类型：null 本身也是一种失败，别用 -1 冒充 */
    fun sendRejected(code: Int?): String = "sendCustomCmd rejected (code=${code ?: "null"})"

    fun sendThrew(message: String?): String = "sendCustomCmd threw (${message ?: "no message"})"
}

/**
 * 把「引导失败」压缩成状态变化日志。
 *
 * - 同原因重复：只累加 [suppressedCount]，不打日志；
 * - 原因变化：立刻打一条，并带上一条原因被抑制了多少次；
 * - 引导恢复：打一条 recovery（含此前原因与抑制次数），并允许同一原因再次打首条。
 */
internal class ProvisionFailureLogger(private val logFn: (String) -> Unit) {

    private var lastReason: String? = null
    private var suppressed = 0L

    fun onFailure(reason: String) {
        if (reason == lastReason) {
            suppressed++
            return
        }
        val prev = lastReason
        val tail = if (prev != null && suppressed > 0) {
            " [previous=$prev, suppressed $suppressed repeats]"
        } else {
            ""
        }
        logFn("ll_discover not delivered ($reason), skip connect this round$tail")
        lastReason = reason
        suppressed = 0
    }

    fun onSuccess() {
        val prev = lastReason ?: return
        logFn("ll_discover delivered, resuming connect (was=$prev, suppressed $suppressed repeats)")
        lastReason = null
        suppressed = 0
    }

    /** 测试读口：当前被抑制的重复次数 */
    fun suppressedCount(): Long = suppressed
}
