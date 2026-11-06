package com.rokidlab.protocol

import java.io.IOException

/**
 * 一条复用逻辑流（yamux stream 语义）。
 *
 * 读：拉模型 —— 对端数据进 [recvChunks] 缓冲，应用 [read] 阻塞取走；
 * 消费量回调会话发 WindowUpdate，实现逐流背压（发送方窗口耗尽自动暂停）。
 * 写：经会话 [MuxSession.write]，受发送窗口与 DRR 队列约束。
 *
 * 关闭语义：[close] 发 FIN（半关闭）；对端 FIN 到达且本地已关 → 流释放；
 * [reset] 发 RST 立即终结双向。
 */
class MuxStream internal constructor(
    val id: Int,
    val priority: Int,
    private val session: MuxSession,
) {
    private val lock = Object()
    private val recvChunks = ArrayDeque<ByteArray>()
    private var recvBytes = 0
    private var remoteClosed = false
    private var localClosed = false
    private var reset = false

    /** 对端是否已声明半关闭 */
    val isRemoteClosed: Boolean get() = synchronized(lock) { remoteClosed }
    val isClosed: Boolean get() = synchronized(lock) { localClosed && remoteClosed }

    /**
     * 阻塞读取至多 [dest] 剩余空间字节；返回实际读取数；
     * 对端 FIN 且缓冲已空返回 -1（EOF）；流被 RST 抛 [IOException]。
     */
    fun read(dest: ByteArray): Int {
        synchronized(lock) {
            while (true) {
                if (recvBytes > 0) {
                    val n = minOf(dest.size, recvBytes)
                    var copied = 0
                    while (copied < n) {
                        val chunk = recvChunks.first()
                        val take = minOf(chunk.size, n - copied)
                        System.arraycopy(chunk, 0, dest, copied, take)
                        copied += take
                        if (take == chunk.size) {
                            recvChunks.removeFirst()
                        } else {
                            recvChunks[0] = chunk.copyOfRange(take, chunk.size)
                        }
                    }
                    recvBytes -= copied
                    session.onConsumed(id, copied)
                    return copied
                }
                if (reset) throw IOException("stream $id reset by peer")
                if (remoteClosed) return -1
                lock.wait()
            }
        }
    }

    /** 写数据。latest=true 标记可合并丢弃的最新状态帧（media 状态型流量用）。 */
    fun write(data: ByteArray, latest: Boolean = false, fin: Boolean = false) {
        session.write(id, data, latest, fin)
    }

    /** 本端半关闭（发 FIN）。 */
    fun close() {
        synchronized(lock) { localClosed = true }
        session.closeStream(id)
    }

    /** 异常复位（发 RST），双向立即终结。 */
    fun reset() {
        synchronized(lock) { reset = true; lock.notifyAll() }
        session.resetStream(id)
    }

    internal fun deliverRemoteFin() {
        synchronized(lock) { remoteClosed = true; lock.notifyAll() }
    }

    internal fun deliverReset() {
        synchronized(lock) { reset = true; lock.notifyAll() }
    }

    internal fun deliver(payload: ByteArray) {
        synchronized(lock) {
            recvChunks.addLast(payload)
            recvBytes += payload.size
            lock.notifyAll()
        }
    }

    internal fun freeResources() {
        synchronized(lock) {
            recvChunks.clear()
            recvBytes = 0
        }
    }

    /** 当前未消费缓冲字节数（会话级接收缓冲计数用） */
    internal fun bufferedBytes(): Int = synchronized(lock) { recvBytes }
}
