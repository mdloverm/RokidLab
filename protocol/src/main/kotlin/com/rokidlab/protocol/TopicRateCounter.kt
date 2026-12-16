package com.rokidlab.protocol

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 按 topic 的速率计数器（2026-12-15 耗电诊断专用，纯 JVM）。
 *
 * 背景：息屏态实测 RokidLink 单核 32~52%、LabLink 会话 ~200 帧/秒，
 * 但全链路只有总量计数（framesSent/routedFrames/deliveredFrames），
 * 无法回答「这 200 帧/秒是谁发的」。本类在四个链路咽喉处埋点：
 * - 手机端 rawSendCustomCmd（全部下行，CXR+LabLink 双路径）
 * - 眼镜端 subscribeTopic 包装回调（全部下行入站，CXR+LabLink 双路径）
 * - 眼镜端 LabLinkServer.sendUp（LabLink 上行：wear report/ASR 文本/通告）
 * - 眼镜端 KeyServiceCore.sendMessage/sendAi（CXR 上行：IMU/AI 文本）
 *
 * 设计约束：
 * - **只计数不改行为**：note() 零分配路径只有两次 map 取 + 两次 increment；
 * - 窗口日志由流量自身驱动（note 里 CAS 赢家输出）——息屏若无流量则不打日志，
 *   「日志静默」本身就是「下行/上行没流量」的证据；有洪水则每 [intervalMs] 一条；
 * - 每条日志带累计总量与 top-N 明细（按窗口计数降序），两台机 logcat 直接对账。
 *
 * 线程模型：全并发安全（ConcurrentHashMap + AtomicLong + CAS 窗口边界），
 * CAS 输家只丢一次「打日志」机会，计数永不丢。
 */
class TopicRateCounter(
    /** 日志出口（生产传 android.util.Log 包装；JVM 测试可注入捕获） */
    private val log: (String) -> Unit,
    /** 窗口时长：每窗最多一条日志 */
    private val intervalMs: Long = RATE_INTERVAL_MS,
    /** 每条日志最多列出的 topic 数（洪水 topic 很多时防日志爆炸） */
    private val topN: Int = 8,
) {

    companion object {
        /** 默认窗口：10s。息屏态 200 帧/秒 ⇒ 每条日志 ~2000 帧，足够分辨来源 */
        const val RATE_INTERVAL_MS = 10_000L
    }

    /** 累计计数（跨窗口保留，进程生命周期内单调递增） */
    private val totals = ConcurrentHashMap<String, AtomicLong>()

    /** 窗口计数（每窗结算后清零） */
    private val window = ConcurrentHashMap<String, AtomicLong>()

    /** 窗口起点（CAS 推进，赢者结算） */
    private val windowStart = AtomicLong(System.currentTimeMillis())

    /** 记一次。热路径：两次 map get + 两次 increment + 一次 CAS。 */
    fun note(topic: String) {
        totals.getOrPut(topic) { AtomicLong() }.incrementAndGet()
        window.getOrPut(topic) { AtomicLong() }.incrementAndGet()
        val now = System.currentTimeMillis()
        val start = windowStart.get()
        if (now - start >= intervalMs && windowStart.compareAndSet(start, now)) {
            val rows = window.entries.map { it.key to it.value.getAndSet(0) }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }
            if (rows.isEmpty()) return
            val elapsedSec = ((now - start).coerceAtLeast(1)) / 1000.0
            val windowTotal = rows.sumOf { it.second }
            val grandTotal = totals.values.sumOf { it.get() }
            val top = rows.take(topN).joinToString(" ") { "${it.first}=${it.second}" }
            val more = if (rows.size > topN) " (+${rows.size - topN} more)" else ""
            log(
                String.format(
                    "%.1f fps window=%d total=%d | %s%s",
                    windowTotal / elapsedSec, windowTotal, grandTotal, top, more,
                ),
            )
        }
    }

    /** 累计总量读口（诊断快照用） */
    fun totalOf(topic: String): Long = totals[topic]?.get() ?: 0L

    /** 全部累计总量之和（快照用） */
    fun grandTotal(): Long = totals.values.sumOf { it.get() }
}
