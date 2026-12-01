package com.rokidlab.phone.ai.llm

import java.util.concurrent.Semaphore

/**
 * **并行工具的有界滚动池**（阶段三 3a，2026-12-01，对齐 DSH `agent-loop/tool-calls.ts`
 * 的 rolling pool：`DEFAULT_MAX_PARALLEL_TOOL_CALLS` 有界并发 + model-order 有序提交）。
 *
 * ## 解决什么
 *
 * 改造前并行泳道把一轮里全部无副作用工具**一次性全部发射**，每个工具一根专属线程：
 * 模型一轮点名 15 个读工具就同时爆 15 根线程（网络、相机、子代理各自占栈），
 * 并发面完全由模型的一句话决定，没有任何闸门。
 *
 * 3a 后：提交者按 **model order** 逐个拿空位、拿到才发射；某个工具跑完释放空位后，
 * 队列里**下一个**（即模型顺序中的下一个）工具才起跑 —— 滚动池语义，
 * 与 DSH `fillPool`（inFlight < cap 时继续启动）一致。
 *
 * ## 两条不变式（与既有泳道纪律同源）
 *
 *  1. **结果顺序不受池影响**：调用方仍用 `results[idx]` 按索引回填 ——
 *     完成顺序任意，messages 顺序始终与模型预期一致（model-order 回填）；
 *  2. **被抢占不占并发位**：提交者发现代际已被取代（superseded）时跳过该工具
 *     （不 acquire、不发射），由调用方补合成 result —— 对齐 DSH
 *     "中止 → 未起跑的补 synthetic skipped、已起跑的排空"。
 *
 * 线程纪律：`submitOrdered` 必须**单一提交者**独占调用（一个协程/线程从头跑到尾），
 * 只有它一个 acquirer，空位顺序才确定性地等于 model order。
 *
 * 纯 JVM 组件：无 Android 依赖，配套单元测试锁定并发上界与提交顺序。
 */
class BoundedToolPool(cap: Int) {

    private val slots = Semaphore(cap.coerceAtLeast(1))

    companion object {
        /**
         * 并行池默认并发上限（手机端口径）。
         *
         * 取 6 而不是 DSH 默认的 10：① 实测模型一轮并发的读工具典型 2~5 个，
         * 6 覆盖典型轮**不排队**（行为与改造前一致）；② ask_user（READ_ONLY 伪工具）
         * 会占住一个空位最长 120s，6 留出 5 个空位给读批滚动；③ 手机端每条泳道
         * 一根专属线程 + 网络栈，10 根并发的内存/线程压力没有必要。
         */
        const val DEFAULT_CAP = 6
    }

    /**
     * 按 model order 有序提交 `[0, count)` 的任务（阻塞直到全部处理完）。
     *
     * @param shouldSkip 返回 true 的位置不发射、不占空位，直接走 [onSkipped]
     *   （3a 用途：代际已被取代 → 剩余未起跑工具全部跳过）
     * @param onSkipped 跳过位置的回调（调用方负责补合成 result 与 countDown）
     * @param launch 真正的发射动作；**任务完成时必须调用 [releaseSlot]** 归还空位
     *   （建议放在任务自己的 finally 里，与 countDown 同点），否则池会慢慢漏干。
     */
    fun submitOrdered(
        count: Int,
        shouldSkip: (Int) -> Boolean = { false },
        onSkipped: (Int) -> Unit = {},
        launch: (Int) -> Unit,
    ) {
        for (pos in 0 until count) {
            if (shouldSkip(pos)) {
                onSkipped(pos)
                continue
            }
            slots.acquire()
            launch(pos)
        }
    }

    /** 归还一个空位（任务完成时调用；幂等性由调用方保证与 acquire 一一配对） */
    fun releaseSlot() {
        slots.release()
    }

    /** 当前空闲空位数（观测用；竞态下只是瞬时值，仅日志/测试使用） */
    fun availableSlots(): Int = slots.availablePermits()
}
