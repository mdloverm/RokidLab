package com.rokidlab.protocol

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 复用会话引擎（yamux 兼容）：SYN/ACK/FIN/RST 流生命周期 + 逐流窗口流控 + DRR 发送调度。
 *
 * 可靠性声明（docs §4）：L0 传输（TCP/RFCOMM 字节流）保证可靠有序，本层不重传；
 * 唯一丢帧点是发送队列的 LATEST 合并丢弃，计数见 [latestCoalesced]。
 *
 * 线程模型：写线程独占 [output]（encode+flush）；读线程独占 [input]；
 * 业务线程经 [write]/[openStream]/[closeStream] 入队。所有状态迁移通过队列与流锁同步。
 */
class MuxSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val isClient: Boolean,
    private val listener: Listener,
    /** 任意入站帧到达时回调（keepalive lastRx 对表用），读线程上下文 */
    private val activityHook: Runnable? = null,
    /**
     * 帧速率诊断出口（2026-12-15 耗电诊断）：null=完全关闭（默认，测试与生产零开销感知）。
     * 非 null 时按帧类型+方向计数，每 10s 窗口输出一条速率日志（tx:/rx: 前缀 + DATA 带标志明细）。
     * 背景：息屏态实测 7700 mux 上 ~260 帧/秒微型帧洪水（12~36B），烧穿蓝牙协议栈，
     * 但业务层计数全零 —— 需要按帧类型终审洪水成分（PING 回显/WINDOW_UPDATE/小 DATA）。
     */
    private val frameLog: ((String) -> Unit)? = null,
) {

    interface Listener {
        fun onStreamOpened(stream: MuxStream) {}
        fun onStreamClosed(streamId: Int, reason: String) {}
        fun onGoAway(code: Long) {}
        fun onFatal(message: String) {}

        /**
         * 传输层单方向死亡（read EOF / write IOException）。
         *
         * ⚠️ 半开连接是 TCP/RFCOMM 的常态：一端读线程死了，另一端写线程还能继续缓冲写入，
         * 会话表面 ACTIVE，实则业务帧永远到不了对端。必须**立刻**通知宿主拆会话重连，
         * 不能静默等 keepalive 判死（30s 空窗期足够让能力通告/白名单全部失效）。
         * 每个会话只回调一次；主动 close()/GoAway/onDead 路径不回调（已有专门通知）。
         */
        fun onTransportDied(direction: String, cause: String) {}
    }

    private val queue = SendQueue()
    private val streams = ConcurrentHashMap<Int, MuxStream>()
    private val sendWindows = ConcurrentHashMap<Int, Int>()

    /** 接收侧未消费总量（会话级缓冲上限守护） */
    private val recvOutstanding = AtomicLong(0)

    private val writeLock = Any()
    private val parser = FrameParser()
    private val writerThread = AtomicReference<Thread?>()
    private val readerThread = AtomicReference<Thread?>()

    /** 半开传输只通知一次：reader/writer 可能相继死亡，宿主只需拆一次会话 */
    private val transportDeathNotified = AtomicBoolean(false)

    private var autoIdCursor = if (isClient) 1 else 2

    /** 最近应答过的 PING opaque（仅 reader 线程写/读）：防旧端回显同一 opaque 造成乒乓 */
    private var lastRepliedPingOpaque = Int.MIN_VALUE

    @Volatile
    var closed = false
        private set

    var framesSent = AtomicLong(0)
        private set
    var framesReceived = AtomicLong(0)
        private set
    var latestCoalesced = AtomicLong(0)
        private set

    val resyncCount: Int get() = parser.resyncCount
    val pendingBytes: Int get() = queue.totalPendingBytes()

    /** 帧速率计数器（frameLog=null 时恒 null，热路径只有一次可空判） */
    private val frameRate: TopicRateCounter? = frameLog?.let { TopicRateCounter(it) }

    init {
        queue.host = object : SendQueue.Host {
            override fun canSend(streamId: Int): Boolean = (sendWindows[streamId] ?: 0) > 0
            override fun onLatestCoalesced(streamId: Int, dropped: Int) {
                latestCoalesced.addAndGet(dropped.toLong())
            }
        }
    }

    fun start() {
        val w = Thread({ writerLoop() }, "lablink-writer")
        val r = Thread({ readerLoop() }, "lablink-reader")
        writerThread.set(w)
        readerThread.set(r)
        w.isDaemon = true
        r.isDaemon = true
        w.start()
        r.start()
    }

    // ── 业务 API ──

    /**
     * 开流。显式 id 用于静态通道（ctl=1/asr=3/confirm=5/media=7/bulk=9）；
     * 不传 id 自动分配（客户端奇数/服务端偶数，0 保留会话级）。
     * 本地开的流经返回值交付；[Listener.onStreamOpened] 只通知对端发来的入站流。
     */
    fun openStream(id: Int = nextAutoId()): MuxStream {
        check(!closed) { "session closed" }
        check(id > 0) { "stream id 0 reserved for session" }
        val expectEven = !isClient
        check(id % 2 == if (expectEven) 0 else 1) { "stream id parity violation for role" }
        check(!streams.containsKey(id)) { "stream $id already open" }
        val stream = MuxStream(id, Channels.priorityOf(id), this)
        streams[id] = stream
        sendWindows[id] = LinkTiming.STREAM_WINDOW
        queue.registerStream(id, stream.priority)
        queue.enqueueControl(Frame(FrameType.DATA, FrameFlags.SYN, id, 0))
        return stream
    }

    fun stream(id: Int): MuxStream? = streams[id]

    /** 分块写入（>32KB 自动分片），走 DRR 队列；fin=true 时末帧带 FIN。 */
    fun write(streamId: Int, data: ByteArray, latest: Boolean = false, fin: Boolean = false) {
        val stream = streams[streamId] ?: throw IOException("stream $streamId-not-open")
        var offset = 0
        var remaining = data.size
        var last: Frame? = null
        do {
            val n = minOf(remaining, LinkTiming.MAX_FRAME_PAYLOAD)
            val chunk = if (n == data.size && n < LinkTiming.MAX_FRAME_PAYLOAD) data else data.copyOfRange(offset, offset + n)
            val isLast = remaining == n
            val frame = Frame.data(streamId, chunk, latest, fin = isLast && fin)
            queue.enqueueData(frame, streamId, stream.priority)
            last = frame
            offset += n
            remaining -= n
        } while (remaining > 0)
        last // 末帧已带 FIN
    }

    /** 半关闭：FIN 经流队列尾部发送（保证先于 FIN 的数据先发）。 */
    fun closeStream(streamId: Int) {
        queue.closeStream(streamId)
        val fin = Frame(FrameType.DATA, FrameFlags.FIN, streamId, 0)
        val stream = streams[streamId]
        if (stream != null) {
            queue.enqueueData(fin, streamId, stream.priority)
        }
        maybeFree(streamId)
    }

    /** 异常复位：RST 走控制优先通道，双向立即终结。 */
    fun resetStream(streamId: Int) {
        val stream = streams.remove(streamId)
        stream?.deliverReset()
        queue.removeStream(streamId)
        queue.enqueueControl(Frame(FrameType.DATA, FrameFlags.RST, streamId, 0))
        listener.onStreamClosed(streamId, "reset")
    }

    /** 会话级 PING（streamId=0），对端回显。 */
    fun ping(opaque: Int, reply: Boolean = false) {
        if (!closed) queue.enqueueControl(Frame.ping(opaque, reply))
    }

    /** 优雅关闭：GoAway 优先出队写完，随后写线程退出。 */
    fun close(code: Long = GoAwayCode.NORMAL) {
        if (closed) return
        closed = true
        queue.enqueueControl(Frame.goAway(code))
        queue.wake()
        // 读线程由传输层关闭解除阻塞（宿主 close 传输流）；此处等待写线程排空。
        // 🚨 半开路径下本方法就运行在 writer 线程上：writerLoop 的 catch(IOException)
        // 在 writer 线程同步回调 onTransportDied → 宿主 closeSession → endpoint.close()
        // → 这里。join 自己必然空等满 2s，还会把 socket.close() 与快速重连一起拖住，
        // 与「半开立即拆会话」直接冲突。跳过当前线程即可，writer 回调返回后会自行退出。
        val w = writerThread.get()
        if (w !== null && w !== Thread.currentThread()) w.join(2_000)
        for ((id, stream) in streams) {
            stream.deliverReset()
            listener.onStreamClosed(id, "session-closed")
        }
        streams.clear()
    }

    // ── 内部 ──

    internal fun onConsumed(streamId: Int, bytes: Int) {
        recvOutstanding.addAndGet(-bytes.toLong())
        if (!closed) queue.enqueueControl(Frame.windowUpdate(streamId, bytes))
    }

    private fun nextAutoId(): Int {
        var id = autoIdCursor
        while (streams.containsKey(id) || id == 0) {
            id += 2
        }
        autoIdCursor = id + 2
        return id
    }

    private fun writerLoop() {
        while (true) {
            val frame = try {
                queue.takeNext()
            } catch (e: InterruptedException) {
                return
            }
            try {
                synchronized(writeLock) {
                    FrameCodec.encode(frame, output)
                    output.flush()
                }
                framesSent.incrementAndGet()
                frameRate?.note("tx:${describeFrame(frame)}")
                // 发送窗口扣减（yamux 语义）：允许短暂透支（帧 ≤ 32KB，窗口 > 0 即可发）
                if (frame.type == FrameType.DATA && frame.length > 0) {
                    val cur = sendWindows[frame.streamId]
                    if (cur != null) sendWindows[frame.streamId] = cur - frame.length
                }
            } catch (e: IOException) {
                // 半开连接：写方向已死，读方向可能仍活（对端还能发帧）。
                // 静默 return 会让会话维持 ACTIVE 假象直到 keepalive 30s 后判死，
                // 期间所有业务帧都被写进黑洞 —— 必须立即通知宿主拆会话重连。
                notifyTransportDeath("writer", "${e.javaClass.simpleName}: ${e.message}")
                teardownLocal()
                return // 传输层死亡；宿主关闭 socket 会解除读线程阻塞
            }
            if (closed && queue.isEmpty()) return
        }
    }

    private fun readerLoop() {
        val buf = ByteArray(16 * 1024)
        var deathCause: String? = null
        try {
            while (!closed && parser.fatal == null) {
                val n = input.read(buf)
                if (n == -1) {
                    deathCause = "EOF"
                    break
                }
                activityHook?.run()
                parser.feed(buf, 0, n)
                val frames = parser.drain()
                for (f in frames) {
                    framesReceived.incrementAndGet()
                    frameRate?.note("rx:${describeFrame(f)}")
                    dispatch(f)
                    if (closed || parser.fatal != null) break
                }
            }
        } catch (e: IOException) {
            // 传输层 EOF/复位：主动 close() 也会走这里，故下面用 closed 区分
            deathCause = "${e.javaClass.simpleName}: ${e.message}"
        }
        if (parser.fatal != null) {
            listener.onFatal(parser.fatal!!)
            teardownLocal()
            return
        }
        // 只有「非主动关闭」的读死亡才算半开故障：close()/GO_AWAY 已有专门通知
        if (deathCause != null && !closed) {
            notifyTransportDeath("reader", deathCause)
            teardownLocal()
        }
    }

    private fun dispatch(f: Frame) {
        when (f.type) {
            FrameType.PING -> if (!closed) {
                // 只回应答请求（无 ACK），且同一 opaque 只回一次：
                // ACK 应答不再回 → 新端-新端不会乒乓；
                // 旧端（不识别 ACK，收到任何 PING 都回显）会原样弹回同一 opaque →
                // 被 lastRepliedPingOpaque 去重拦下 → 新旧混跑也不会形成风暴。
                val isReply = f.flags and FrameFlags.ACK != 0
                val opaque = f.length
                if (!isReply && opaque != lastRepliedPingOpaque) {
                    lastRepliedPingOpaque = opaque
                    queue.enqueueControl(Frame.ping(opaque, reply = true))
                }
            }
            FrameType.GO_AWAY -> {
                closed = true
                listener.onGoAway(f.value)
                releaseAll("go-away")
            }
            FrameType.WINDOW_UPDATE -> {
                val cur = sendWindows[f.streamId] ?: return
                sendWindows[f.streamId] = cur + f.length
                queue.wake()
            }
            FrameType.DATA -> dispatchData(f)
            FrameType.EXT -> {
                // 未协商启用：按未知帧忽略并计数（resync 不适用，帧本身合法）
            }
        }
    }

    private fun dispatchData(f: Frame) {
        val flags = f.flags
        var stream = streams[f.streamId]
        if (flags and FrameFlags.SYN != 0) {
            if (stream == null) {
                if (!validInboundId(f.streamId)) {
                    // 对端角色/奇偶违规：协议错误
                    close(GoAwayCode.PROTOCOL_ERROR)
                    return
                }
                stream = MuxStream(f.streamId, Channels.priorityOf(f.streamId), this)
                streams[f.streamId] = stream
                sendWindows[f.streamId] = LinkTiming.STREAM_WINDOW
                queue.registerStream(f.streamId, stream.priority)
                listener.onStreamOpened(stream)
            }
        }
        if (f.length > 0) {
            if (stream == null) {
                // 未知名流数据：RST 让对端释放
                queue.enqueueControl(Frame(FrameType.DATA, FrameFlags.RST, f.streamId, 0))
                return
            }
            stream.deliver(f.payload)
            val total = recvOutstanding.addAndGet(f.length.toLong())
            if (total > LinkTiming.SESSION_RECV_BUFFER) {
                parser.fail("session recv buffer exceeded")
            }
        }
        if (stream != null) {
            if (flags and FrameFlags.FIN != 0) stream.deliverRemoteFin()
            if (flags and FrameFlags.RST != 0) {
                streams.remove(f.streamId)
                recvOutstanding.addAndGet(-stream.bufferedBytes().toLong())
                stream.deliverReset()
                queue.removeStream(f.streamId)
                listener.onStreamClosed(f.streamId, "reset-by-peer")
            }
        }
        maybeFree(f.streamId)
    }

    private fun validInboundId(id: Int): Boolean {
        if (id <= 0) return false
        val expectEven = isClient // 我方客户端 → 对端（服务端）开偶数流
        return if (expectEven) id % 2 == 0 else id % 2 == 1
    }

    private fun maybeFree(streamId: Int) {
        val s = streams[streamId] ?: return
        if (s.isClosed) {
            streams.remove(streamId)
            recvOutstanding.addAndGet(-s.bufferedBytes().toLong())
            queue.removeStream(streamId)
            listener.onStreamClosed(streamId, "closed")
        }
    }

    private fun releaseAll(reason: String) {
        for ((id, stream) in streams) {
            stream.deliverReset()
            recvOutstanding.addAndGet(-stream.bufferedBytes().toLong())
            listener.onStreamClosed(id, reason)
        }
        streams.clear()
    }

    private fun notifyTransportDeath(direction: String, cause: String) {
        if (transportDeathNotified.compareAndSet(false, true)) {
            runCatching { listener.onTransportDied(direction, cause) }
        }
    }

    private fun teardownLocal() {
        closed = true
        releaseAll("fatal")
        queue.wake()
    }

    /** 帧类型诊断描述：类型名 + DATA 上的非零标志（SYN/ACK/FIN/RST），区分小 DATA 与控制帧风暴 */
    private fun describeFrame(f: Frame): String {
        val type = when (f.type) {
            FrameType.DATA -> "DATA"
            FrameType.WINDOW_UPDATE -> "WINDOW_UPDATE"
            FrameType.PING -> "PING"
            FrameType.GO_AWAY -> "GO_AWAY"
            else -> "EXT"
        }
        if (f.type != FrameType.DATA || f.flags == 0) return type
        val flags = buildList {
            if (f.flags and FrameFlags.SYN != 0) add("SYN")
            if (f.flags and FrameFlags.ACK != 0) add("ACK")
            if (f.flags and FrameFlags.FIN != 0) add("FIN")
            if (f.flags and FrameFlags.RST != 0) add("RST")
        }
        return "DATA[${flags.joinToString("+")}]"
    }
}
