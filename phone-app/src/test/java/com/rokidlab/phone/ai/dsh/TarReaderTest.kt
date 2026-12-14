package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * TarReader 单测：自己手搓 tar 字节流喂进去，钉住三类行为——
 * 普通文件提取、GNU longname（超长路径）、结束块停止。
 * （"测试真的能红"判据：解析器任何一处 512 对齐/八进制 size 错了，这里直接红。）
 */
class TarReaderTest {

    private fun tarEntry(name: String, content: ByteArray, typeflag: Byte = '0'.code.toByte()): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
        // size：11 位八进制 + NUL 终止（标准写法之一）
        val sizeField = String.format("%011o\u0000", content.size).toByteArray(Charsets.UTF_8)
        System.arraycopy(sizeField, 0, header, 124, 12)
        header[156] = typeflag
        out.write(header)
        out.write(content)
        val pad = ((512 - (content.size % 512)) % 512)
        out.write(ByteArray(pad))
        return out.toByteArray()
    }

    private fun tarEnd(): ByteArray = ByteArray(1024) // 两个全零块

    private fun read(vararg chunks: ByteArray): List<TarReader.Entry> {
        val all = ByteArrayOutputStream()
        chunks.forEach { all.write(it) }
        return TarReader.read(ByteArrayInputStream(all.toByteArray()))
    }

    @Test
    fun `普通文件按 512 对齐提取`() {
        val a = tarEntry("package/assets/idle.png", byteArrayOf(1, 2, 3, 4, 5))
        val b = tarEntry("package/readme.txt", "hello".toByteArray())
        val entries = read(a, b, tarEnd())
        assertEquals(2, entries.size)
        assertEquals("package/assets/idle.png", entries[0].path)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), entries[0].bytes)
        assertEquals("hello", String(entries[1].bytes))
    }

    @Test
    fun `GNU longname 支持超过 100 字符的路径`() {
        val longName = "package/${"very/deep/path/".repeat(8)}long-image-name-idle.png"
        assertTrue(longName.length > 100)
        val longHeader = tarEntry("././@LongLink", longName.toByteArray() + byteArrayOf(0), 'L'.code.toByte())
        val placeholder = tarEntry("placeholder.png", byteArrayOf(9, 8, 7))
        val entries = read(longHeader, placeholder, tarEnd())
        assertEquals(1, entries.size)
        assertEquals(longName, entries[0].path)
        assertArrayEquals(byteArrayOf(9, 8, 7), entries[0].bytes)
    }

    @Test
    fun `目录与 pax 条目被跳过不产出`() {
        val dir = tarEntry("package/assets/", ByteArray(0), '5'.code.toByte())
        val pax = tarEntry("PaxHeader/x", "x".toByteArray(), 'x'.code.toByte())
        val file = tarEntry("package/assets/a.png", byteArrayOf(1))
        val entries = read(dir, pax, file, tarEnd())
        assertEquals(1, entries.size)
        assertEquals("package/assets/a.png", entries[0].path)
    }

    @Test
    fun `没有结束块也能正常结束`() {
        val entries = read(tarEntry("package/a.png", byteArrayOf(1, 2)))
        assertEquals(1, entries.size)
    }

    @Test
    fun `pax path 扩展作为下一条长路径 两条读取路径一致`() {
        val longName = "package/${"very/deep/assets/".repeat(9)}idle.png"
        assertTrue(longName.length > 100)
        val paxData = "${longName.length + 7} path=$longName\n".toByteArray(Charsets.UTF_8)
        val pax = tarEntry("PaxHeaders/0", paxData, 'x'.code.toByte())
        val file = tarEntry("placeholder.png", byteArrayOf(7, 8))

        val entries = read(pax, file, tarEnd())
        assertEquals(longName, entries.single().path)
        assertArrayEquals(byteArrayOf(7, 8), entries.single().bytes)

        val all = ByteArrayOutputStream()
        listOf(pax, file, tarEnd()).forEach { all.write(it) }
        val filtered = TarReader.readFiltered(
            ByteArrayInputStream(all.toByteArray()),
        ) { true }
        assertEquals(longName, filtered.single().path)
    }
}
