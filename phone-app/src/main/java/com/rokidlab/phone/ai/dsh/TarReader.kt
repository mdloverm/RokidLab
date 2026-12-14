package com.rokidlab.phone.ai.dsh

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * 最小 tar 读取器（纯 JVM 可单测）：把 `.tgz` 的 tar 层解成 (路径, 字节) 列表。
 *
 * 为什么自己写而不用库：Android 没有内置 tar；为"提取桌宠素材"这一个用途引入
 * commons-compress 不值。npm 包 tarball 结构简单（`package/` 前缀 + 普通文件），
 * 覆盖到这三类就够了：
 * - typeflag `'0'` / `'\0'`：普通文件（唯一的产出）
 * - typeflag `'L'`：GNU longname（超长路径，下一条 entry 的 data 就是真路径）
 * - typeflag `'x'`：pax per-entry 扩展头，识别其中的 `path=` 作为下一条长路径（P2-D）
 * - 其余（目录 `'5'`、全局 pax `'g'`、链接等）：跳过 data，不产出
 *
 * 🚨 安全边界：这是**素材提取器**——产出的字节只会喂给 [android.graphics.BitmapFactory]
 * 做解码校验（LabSlots.decodeCheck），不执行、不落盘到 filesDir 之外的任何位置、
 * 不做路径拼接（entry 的 path 只用于关键词匹配，落盘文件名由 store 固定）。
 * 所以 tar 路径穿越（`../`）在这里天然无害。
 */
internal object TarReader {

    data class Entry(val path: String, val bytes: ByteArray)

    private const val BLOCK = 512

    fun read(input: InputStream): List<Entry> {
        val out = ArrayList<Entry>()
        var pendingName: String? = null
        val header = ByteArray(BLOCK)
        while (true) {
            // 先读 1 字节判 EOF：干净结束（无结束块）→ break；
            // ⚠️ 不能用「readFully 返回 false 表示 EOF」的写法——header 是复用缓冲，
            // EOF 误判成"读满"会把上一轮 header 当新一轮解析，无限循环直到 OOM（实测踩过）。
            val first = input.read()
            if (first < 0) break
            header[0] = first.toByte()
            fillFully(input, header, 1)
            if (header.all { it == 0.toByte() }) break // 结束块
            var name = readString(header, 0, 100)
            val prefix = readString(header, 345, 155) // ustar prefix
            if (prefix.isNotEmpty()) name = "$prefix/$name"
            val size = readSize(header, 124, 12)
            if (size < 0 || size > 64L * 1024 * 1024) throw IOException("tar entry too large: $size")
            val typeflag = header[156]
            val data = ByteArray(size.toInt())
            if (size > 0) fillFully(input, data, 0)
            // 跳过 512 对齐的 padding
            val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
            if (pad > 0) fillFully(input, ByteArray(pad), 0)
            when (typeflag) {
                '0'.code.toByte(), 0.toByte() -> {
                    val real = pendingName ?: name
                    pendingName = null
                    if (real.isNotEmpty() && size > 0) out.add(Entry(real, data))
                }
                'L'.code.toByte() -> {
                    pendingName = readString(data, 0, data.size)
                }
                // P2-D：per-entry pax 的 path= 扩展也纳入长路径；全局 pax('g') 不覆盖单条。
                'x'.code.toByte() -> pendingName = paxPath(data) ?: pendingName
                // 目录/链接/全局 pax 等一律跳过
            }
        }
        return out
    }

    /**
     * 流式过滤读取：与 [read] 同款解析，但只有 [keep] 命中的条目字节才驻留内存，
     * 其余条目按块读完即弃——大包（Live2D 模型 20~180MB）也能安全提取其中的图片素材。
     * 复用单块 skip 缓冲，避免给被丢弃条目按 size 整块分配。
     */
    fun readFiltered(input: InputStream, keep: (path: String) -> Boolean): List<Entry> {
        val out = ArrayList<Entry>()
        var pendingName: String? = null
        val header = ByteArray(BLOCK)
        val skipBuf = ByteArray(64 * 1024)
        while (true) {
            val first = input.read()
            if (first < 0) break
            header[0] = first.toByte()
            fillFully(input, header, 1)
            if (header.all { it == 0.toByte() }) break
            var name = readString(header, 0, 100)
            val prefix = readString(header, 345, 155)
            if (prefix.isNotEmpty()) name = "$prefix/$name"
            val size = readSize(header, 124, 12)
            if (size < 0 || size > 64L * 1024 * 1024) throw IOException("tar entry too large: $size")
            val typeflag = header[156]
            val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
            when (typeflag) {
                '0'.code.toByte(), 0.toByte() -> {
                    val real = pendingName ?: name
                    pendingName = null
                    if (real.isEmpty() || size == 0L) {
                        drain(input, size, skipBuf)
                    } else if (keep(real)) {
                        val data = ByteArray(size.toInt())
                        fillFully(input, data, 0)
                        out.add(Entry(real, data))
                    } else {
                        drain(input, size, skipBuf)
                    }
                }
                'L'.code.toByte() -> {
                    val data = ByteArray(size.toInt())
                    if (size > 0) fillFully(input, data, 0)
                    pendingName = readString(data, 0, data.size)
                }
                'x'.code.toByte() -> {
                    // pax 扩展头通常几百字节；异常大直接丢弃，不为了解析路径吃内存。
                    if (size in 1..1024 * 1024) {
                        val data = ByteArray(size.toInt())
                        fillFully(input, data, 0)
                        pendingName = paxPath(data) ?: pendingName
                    } else {
                        drain(input, size, skipBuf)
                    }
                }
                else -> drain(input, size, skipBuf)
            }
            if (pad > 0) drain(input, pad.toLong(), skipBuf)
        }
        return out
    }

    /** 按块丢弃 [n] 字节（提前 EOF = 流被截断，抛出）。 */
    private fun drain(input: InputStream, n: Long, buf: ByteArray) {
        var left = n
        while (left > 0) {
            val chunk = minOf(left, buf.size.toLong()).toInt()
            val got = input.read(buf, 0, chunk)
            if (got < 0) throw EOFException("tar truncated while draining $left bytes")
            left -= got
        }
    }

    /**
     * pax per-entry 扩展头里的 `path=`（长路径）。格式是 `<len> path=<value>\n`，
     * 一行一个扩展；只取 path，其余（size/mtime/uid 等）不认——避免把元数据当路径。
     */
    internal fun paxPath(data: ByteArray): String? =
        Regex("""(?m)^\d+\s+path=([^\n\r]+)""")
            .find(String(data, Charsets.UTF_8))
            ?.groupValues?.get(1)
            ?.trimEnd()

    /** 读满 buf 的 [off..end)；提前 EOF = 流被截断，直接抛（区别于主循环开头的干净 EOF）。 */
    private fun fillFully(input: InputStream, buf: ByteArray, off: Int) {
        var pos = off
        while (pos < buf.size) {
            val n = input.read(buf, pos, buf.size - pos)
            if (n < 0) throw EOFException("tar truncated at offset $pos")
            pos += n
        }
    }

    private fun readString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val limit = off + len
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, off, end - off, Charsets.UTF_8).trimEnd(' ')
    }

    /** tar 的 size 字段是八进制 ASCII（带空格/NUL 补位）；GNU base-256（首字节 0x80）也支持。 */
    private fun readSize(buf: ByteArray, off: Int, len: Int): Long {
        if (buf[off] < 0) { // 0x80 开头 = base-256 二进制大端（高位字节带符号）
            var v = 0L
            for (i in off + 1 until off + len) v = (v shl 8) or (buf[i].toLong() and 0xFF)
            return v
        }
        var v = 0L
        for (i in off until off + len) {
            val b = buf[i]
            if (b == ' '.code.toByte() || b == 0.toByte()) continue
            if (b < '0'.code.toByte() || b > '7'.code.toByte()) throw IOException("bad tar size octal at $off")
            v = v * 8 + (b - '0'.code.toByte())
        }
        return v
    }
}
