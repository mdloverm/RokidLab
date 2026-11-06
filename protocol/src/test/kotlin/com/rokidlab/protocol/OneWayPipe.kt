package com.rokidlab.protocol

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 单向测试管道：无 PipedInputStream 的「写端线程死亡」检测语义。
 *
 * 为什么不用 java.io.PipedInput/OutputStream：它的 read() 在缓冲空且写端线程已死时
 * 抛 IOException —— AUTH 握手用临时线程，握手完成后该线程消亡，读端立即断路
 * （真机 TCP/RFCOMM socket 没有这个语义）。本管道只看字节流与 close，不感知线程。
 */
class OneWayPipe {

    private val queue = LinkedBlockingQueue<ByteArray>()
    private val SENTINEL = ByteArray(0)

    @Volatile
    private var srcClosed = false

    /** 写端（放在发送侧） */
    val src: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            if (srcClosed) throw IOException("pipe closed")
            queue.put(b.copyOfRange(off, off + len))
        }

        override fun close() {
            if (!srcClosed) {
                srcClosed = true
                queue.put(SENTINEL)
            }
        }
    }

    /** 读端（放在接收侧） */
    val dst: InputStream = object : InputStream() {
        private var current: ByteArray? = null
        private var pos = 0

        private fun nextChunk(): ByteArray? {
            while (true) {
                val chunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (chunk === SENTINEL) return null // EOF
                return chunk
            }
        }

        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n == -1) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                val cur = current
                if (cur != null && pos < cur.size) {
                    val n = minOf(len, cur.size - pos)
                    System.arraycopy(cur, pos, b, off, n)
                    pos += n
                    if (pos >= cur.size) current = null
                    return n
                }
                if (srcClosed && queue.isEmpty()) return -1
                current = nextChunk() ?: return -1.also { srcClosed = true }
                pos = 0
            }
        }
    }
}
