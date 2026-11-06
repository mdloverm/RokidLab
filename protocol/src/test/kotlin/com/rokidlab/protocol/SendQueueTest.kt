package com.rokidlab.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 发送队列：LATEST 合并 / 控制帧绝对优先 / DRR 加权公平 */
class SendQueueTest {

    private fun dataFrame(streamId: Int, size: Int, latest: Boolean = false): Frame =
        Frame(FrameType.DATA, if (latest) FrameFlags.LATEST else 0, streamId, size, ByteArray(size))

    @Test
    fun `control frames take absolute priority over data`() {
        val q = SendQueue()
        q.registerStream(Channels.BULK, 128)
        q.enqueueData(dataFrame(Channels.BULK, 100), Channels.BULK, 128)
        q.enqueueControl(Frame.ping(42))
        assertEquals(FrameType.PING, q.takeNext().type)
        assertEquals(FrameType.DATA, q.takeNext().type)
    }

    @Test
    fun `new LATEST frame drops all queued older LATEST frames on same stream`() {
        val q = SendQueue()
        val merged = AtomicInteger(0)
        q.host = object : SendQueue.Host {
            override fun canSend(streamId: Int) = true
            override fun onLatestCoalesced(streamId: Int, dropped: Int) {
                merged.addAndGet(dropped)
            }
        }
        q.registerStream(Channels.MEDIA, 256)
        q.enqueueData(dataFrame(Channels.MEDIA, 10, latest = true), Channels.MEDIA, 256)
        q.enqueueData(dataFrame(Channels.MEDIA, 20, latest = true), Channels.MEDIA, 256)
        q.enqueueData(dataFrame(Channels.MEDIA, 30, latest = true), Channels.MEDIA, 256)
        assertEquals(2, merged.get()) // 丢 2 旧
        assertEquals(30, q.takeNext().length) // 只剩最新
        assertTrue(q.isEmpty())
    }

    @Test
    fun `non-LATEST frames survive LATEST coalescing`() {
        val q = SendQueue()
        q.host = object : SendQueue.Host {
            override fun canSend(streamId: Int) = true
            override fun onLatestCoalesced(streamId: Int, dropped: Int) = Unit
        }
        q.registerStream(Channels.MEDIA, 256)
        val keep = dataFrame(Channels.MEDIA, 10, latest = false)
        q.enqueueData(keep, Channels.MEDIA, 256)
        q.enqueueData(dataFrame(Channels.MEDIA, 20, latest = true), Channels.MEDIA, 256)
        assertEquals(10, q.takeNext().length)
        assertEquals(20, q.takeNext().length)
    }

    @Test
    fun `DRR yields weighted fairness - ctl gets 8x bulk byte share`() {
        // 每帧 8KB（≤MAX_FRAME_PAYLOAD）；ctl 量子 256KB=32 帧，bulk 量子 32KB=4 帧 → 8:1
        val frameSize = 8192
        // 总量 512KB 超高水位：放宽水位以专注公平性断言（背压由专用测试覆盖）
        val q = SendQueue(highWaterBytes = Int.MAX_VALUE / 2)
        q.host = object : SendQueue.Host {
            override fun canSend(streamId: Int) = true
            override fun onLatestCoalesced(streamId: Int, dropped: Int) = Unit
        }
        q.registerStream(Channels.CTL, 1024)
        q.registerStream(Channels.BULK, 128)
        repeat(32) { q.enqueueData(dataFrame(Channels.CTL, frameSize), Channels.CTL, 1024) }
        repeat(32) { q.enqueueData(dataFrame(Channels.BULK, frameSize), Channels.BULK, 128) }
        var ctl = 0
        var bulk = 0
        repeat(36) {
            val f = q.takeNext()
            if (f.streamId == Channels.CTL) ctl++ else bulk++
        }
        assertEquals(32, ctl)
        assertEquals(4, bulk) // DRR 一次 ctl 访问发完 32 帧，bulk 只轮到 4 帧 → 8:1
        // 排空剩余 28 帧（队列共 64 帧），验证无帧遗留
        repeat(28) { q.takeNext() }
        assertTrue(q.isEmpty())
    }

    @Test
    fun `bulk is never starved when ctl is saturated`() {
        val frameSize = 8192
        // 一次性入队远超高水位的量：放宽水位，专注测 DRR 公平性
        val q = SendQueue(highWaterBytes = Int.MAX_VALUE / 2)
        q.host = object : SendQueue.Host {
            override fun canSend(streamId: Int) = true
            override fun onLatestCoalesced(streamId: Int, dropped: Int) = Unit
        }
        q.registerStream(Channels.CTL, 1024)
        q.registerStream(Channels.BULK, 128)
        repeat(200) { q.enqueueData(dataFrame(Channels.CTL, frameSize), Channels.CTL, 1024) }
        repeat(4) { q.enqueueData(dataFrame(Channels.BULK, frameSize), Channels.BULK, 128) }
        val ids = mutableListOf<Int>()
        repeat(40) { ids.add(q.takeNext().streamId) }
        // 严格优先序会先发完 40 个 ctl 才轮到 bulk；DRR 必须在 40 帧内让 bulk 出现
        assertTrue("bulk starved by ctl: $ids", ids.contains(Channels.BULK))
    }

    @Test
    fun `enqueueData blocks past high water and resumes after drain`() {
        val q = SendQueue()
        q.host = object : SendQueue.Host {
            override fun canSend(streamId: Int) = true
            override fun onLatestCoalesced(streamId: Int, dropped: Int) = Unit
        }
        q.registerStream(Channels.BULK, 128)
        val frameSize = 16 * 1024
        val blocked = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val enqueued = AtomicInteger(0)
        val producer = Thread {
            repeat(6) {
                q.enqueueData(dataFrame(Channels.BULK, frameSize), Channels.BULK, 128)
                enqueued.incrementAndGet()
                if (enqueued.get() >= 5) blocked.countDown()
            }
            finished.countDown()
        }
        producer.start()
        // 高水位 64KB = 4 帧：第 5 帧起应阻塞
        assertTrue(blocked.await(2, TimeUnit.SECONDS))
        assertEquals(5, enqueued.get())
        repeat(6) { q.takeNext() }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertTrue(q.isEmpty())
    }

    @Test
    fun `closeStream prevents blocked enqueue from hanging forever`() {
        val q = SendQueue()
        q.host = object : SendQueue.Host {
            override fun canSend(streamId: Int) = false
            override fun onLatestCoalesced(streamId: Int, dropped: Int) = Unit
        }
        q.registerStream(Channels.BULK, 128)
        repeat(5) { q.enqueueData(dataFrame(Channels.BULK, 16 * 1024), Channels.BULK, 128) }
        val done = CountDownLatch(1)
        val t = Thread {
            // 队列满 → 阻塞；closeStream 后应返回而非永久挂起
            q.enqueueData(dataFrame(Channels.BULK, 16 * 1024), Channels.BULK, 128)
            done.countDown()
        }
        t.start()
        Thread.sleep(100)
        q.closeStream(Channels.BULK)
        assertTrue(done.await(2, TimeUnit.SECONDS))
    }
}
