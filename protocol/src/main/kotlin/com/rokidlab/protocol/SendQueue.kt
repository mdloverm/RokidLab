package com.rokidlab.protocol

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 发送队列：控制帧 FIFO + 逐流数据 FIFO，跨流按 DRR（ deficit round robin）加权调度。
 *
 * 调度语义（docs §6.1 / RFC 8260）：每流 quantum = priority×256 字节，
 * 每轮至少可发一帧（quantum ≥ MAX_FRAME_PAYLOAD），高权重流插队但不饿死低权重流
 * —— bulk 持续高压时 ctl/confirm 仍按权重分得带宽。
 *
 * LATEST 合并（docs §6.2 / FORWARD-TSN）：同流新 LATEST 帧入队时，丢弃队内全部旧
 * LATEST 帧（过期状态不值得排队），计数供 METRIC。
 *
 * 线程模型：内部锁保护；[takeNext] 阻塞，[wake] 供窗口更新唤醒写线程。
 */
class SendQueue(
    /** 高水位字节（测试可注入放宽；生产恒用 LinkTiming.QUEUE_HIGH_WATER） */
    private val highWaterBytes: Int = LinkTiming.QUEUE_HIGH_WATER,
) {

    /** 流的 eligibility 由会话注入（发送窗口判断），队列本身不感知窗口 */
    interface Host {
        fun canSend(streamId: Int): Boolean
        fun onLatestCoalesced(streamId: Int, dropped: Int)
    }

    private class StreamQueue(val priority: Int) {
        val frames = ArrayDeque<Frame>()
        var localClosed = false
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val control = ArrayDeque<Frame>()
    private val streams = linkedMapOf<Int, StreamQueue>()

    /** DRR 游标：轮转顺序 = streamId 升序；当前访问流与剩余配额 */
    private var rrIndex = 0
    private var visitStream = -1
    private var visitBudget = 0

    /** DRR 访问配额：priority×256 字节。ctl=256KB(8帧)/confirm·asr=128KB(4帧)/media=64KB(2帧)/bulk=32KB(1帧) */
    private fun quantum(priority: Int): Int = priority * 256

    var host: Host? = null

    val controlDepth: Int get() = lock.withLock { control.size }
    val streamCount: Int get() = lock.withLock { streams.size }

    fun pendingBytes(streamId: Int): Int = lock.withLock {
        streams[streamId]?.frames?.sumOf { it.length } ?: 0
    }

    /** 全部流排队字节数（METRIC） */
    fun totalPendingBytes(): Int = lock.withLock {
        streams.values.sumOf { q -> q.frames.sumOf { it.length } }
    }

    fun enqueueControl(frame: Frame) {
        lock.withLock {
            control.addLast(frame)
            notEmpty.signalAll()
        }
    }

    /**
     * 数据帧入队。队列超过高水位时阻塞（背压；LATEST 帧不阻塞——直接合并丢弃旧的）。
     */
    fun enqueueData(frame: Frame, streamId: Int, priority: Int) {
        lock.withLock {
            val q = streams.getOrPut(streamId) { StreamQueue(priority) }
            if (frame.flags and FrameFlags.LATEST != 0) {
                // 合并丢弃同流旧 LATEST 帧
                var dropped = 0
                val it = q.frames.iterator()
                while (it.hasNext()) {
                    if (it.next().flags and FrameFlags.LATEST != 0) {
                        it.remove()
                        dropped++
                    }
                }
                if (dropped > 0) host?.onLatestCoalesced(streamId, dropped)
            } else {
                while (pendingBytesLocked(streamId) > highWaterBytes) {
                    // localClosed 检查必须在 await 之前：closeStream 之后才发起的阻塞入队
                    // 若先 await 会错过 signalAll，永久挂起（测试 closeStream... 实证）
                    if (streams[streamId]?.localClosed == true) return
                    notEmpty.await()
                }
            }
            q.frames.addLast(frame)
            notEmpty.signalAll()
        }
    }

    fun registerStream(streamId: Int, priority: Int) {
        lock.withLock { streams.getOrPut(streamId) { StreamQueue(priority) } }
    }

    fun closeStream(streamId: Int) {
        lock.withLock {
            streams[streamId]?.localClosed = true
            notEmpty.signalAll()
        }
    }

    fun removeStream(streamId: Int) {
        lock.withLock {
            streams.remove(streamId)
            notEmpty.signalAll()
        }
    }

    fun wake() {
        lock.withLock { notEmpty.signalAll() }
    }

    /** 队列是否已无任何可发内容（供 close 时 drain 判断） */
    fun isEmpty(): Boolean = lock.withLock {
        control.isEmpty() && streams.values.all { it.frames.isEmpty() }
    }

    /**
     * 阻塞取下一帧。控制帧绝对优先；数据帧按标准 DRR：每流一次访问最多发
     * quantum 字节，配额耗尽或发送窗口耗尽即轮转下一流（配额不跨调用保留）；
     * 整圈扫完无可发帧才等待 —— 有活干绝不 await（防丢信号死锁）。
     */
    fun takeNext(): Frame {
        lock.withLock {
            while (true) {
                control.removeFirstOrNull()?.let {
                    notEmpty.signalAll() // 取帧改变 pendingBytes：唤醒因高水位阻塞的 enqueueData
                    return it
                }
                if (streams.isNotEmpty()) {
                    val ids = streams.keys.toList()
                    var popped = false
                    for (i in ids.indices) {
                        val idx = (rrIndex + i) % ids.size
                        val id = ids[idx]
                        val q = streams[id] ?: continue
                        if (q.frames.isEmpty()) continue
                        if (visitStream != id) {
                            visitStream = id
                            visitBudget = quantum(q.priority)
                        }
                        val h = host
                        val head = q.frames.first()
                        if (h != null && !h.canSend(id)) {
                            // 发送窗口耗尽：轮转下一流（配额不消耗，下次访问重新计）
                            rrIndex = (idx + 1) % ids.size
                            visitStream = -1
                            continue
                        }
                        if (head.length > visitBudget) {
                            // 配额用尽：轮转下一流 —— DRR 权重公平的关键
                            rrIndex = (idx + 1) % ids.size
                            visitStream = -1
                            continue
                        }
                        q.frames.removeFirstOrNull() ?: continue
                        visitBudget -= head.length
                        if (q.frames.isEmpty() || visitBudget <= 0) {
                            rrIndex = (idx + 1) % ids.size
                            visitStream = -1
                        }
                        notEmpty.signalAll()
                        return head
                    }
                    rrIndex = 0
                    visitStream = -1
                }
                notEmpty.await()
            }
        }
    }

    private fun pendingBytesLocked(streamId: Int): Int =
        streams[streamId]?.frames?.sumOf { it.length } ?: 0
}
