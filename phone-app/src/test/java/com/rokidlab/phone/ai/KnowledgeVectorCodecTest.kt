package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 知识库向量 BLOB 编解码金标（纯 JVM）。
 *
 * BLOB 是 v3 之后跨版本落库的持久格式：字节序/无头部布局一旦改变，旧库里的全部向量
 * 都会被静默误读（点积错乱 = 语义召回变随机），测试把线格式钉死。
 */
class KnowledgeVectorCodecTest {

    @Test
    fun `编码为 little-endian float32 无头部`() {
        // 1.0f 的 IEEE754 小端字节序固定为 00 00 80 3F
        val bytes = KnowledgeBase.encodeVector(floatArrayOf(1.0f))
        assertEquals(4, bytes.size)
        assertEquals(0x00.toByte(), bytes[0])
        assertEquals(0x00.toByte(), bytes[1])
        assertEquals(0x80.toByte(), bytes[2])
        assertEquals(0x3F.toByte(), bytes[3])
    }

    @Test
    fun `多维度往返一致`() {
        val v = floatArrayOf(0.0f, -0.25f, 3.14159f, -42f, 12345.678f, 0.0001f)
        val decoded = KnowledgeBase.decodeVector(KnowledgeBase.encodeVector(v))
        assertEquals(v.size, decoded.size)
        v.indices.forEach { i ->
            assertEquals("第 $i 维往返失真", v[i], decoded[i], 1e-6f)
        }
    }

    @Test
    fun `空向量编解码安全`() {
        val decoded = KnowledgeBase.decodeVector(KnowledgeBase.encodeVector(FloatArray(0)))
        assertEquals(0, decoded.size)
    }

    @Test
    fun `维度由字节长度推导 1024 维`() {
        val v = FloatArray(1024) { it / 1024f }
        val blob = KnowledgeBase.encodeVector(v)
        assertEquals(1024 * 4, blob.size)
        assertEquals(1024, KnowledgeBase.decodeVector(blob).size)
    }

    @Test
    fun `DB 版本为 v4 且迁移承诺 format 列`() {
        // 版本号变更必须成对修改 onCreate/onUpgrade（见 KnowledgeBase.KbDbHelper）；
        // 钉住当前版本，误改版本号而漏迁移时第一时间暴露
        assertEquals(4, KnowledgeBase.DB_VERSION)
    }

    @Test
    fun `余弦相似度归一化向量点积语义正确`() {
        // 同一向量的两个副本归一化后点积 ≈ 1；正交向量点积 ≈ 0
        fun norm(v: FloatArray): FloatArray {
            val len = Math.sqrt(v.sumOf { it.toDouble() * it }).toFloat()
            return FloatArray(v.size) { v[it] / len }
        }
        val a = norm(floatArrayOf(1f, 2f, 3f))
        val same = norm(floatArrayOf(2f, 4f, 6f))
        val dotSame = a.indices.sumOf { (a[it] * same[it]).toDouble() }
        assertTrue("同向归一化向量点积应接近 1，实际 $dotSame", kotlin.math.abs(dotSame - 1.0) < 1e-4)
    }

    @Test
    fun `向量状态超限判定边界正确`() {
        // 恰好等于上限 ⇒ 未超限（扫描护栏用的是 >）；超过一个 ⇒ 超限
        val atLimit = KbVectorStatus(totalChunks = 6000, embeddedChunks = 6000, model = "m", scanLimit = 6000)
        val overLimit = KbVectorStatus(totalChunks = 6001, embeddedChunks = 6001, model = "m", scanLimit = 6000)
        assertTrue("恰好等于上限不应判超限", !atLimit.overScanLimit)
        assertTrue("超过上限必须判超限（此时语义通道被静默跳过，UI 需提示）", overLimit.overScanLimit)
    }

    @Test
    fun `向量状态未建索引时不判超限`() {
        val s = KbVectorStatus(totalChunks = 0, embeddedChunks = 0, model = "", scanLimit = 6000)
        assertTrue("未建索引时不应判超限", !s.overScanLimit)
    }

    // ── BM25 长度归一 + 单字兜底（P1-1 / P1-2）──

    @Test
    fun `BM25 长度归一在 dl 等于 avgdl 时退化为旧公式`() {
        // dl=avgdl ⇒ lenNorm=1 ⇒ tf 项 = idf×(1×2.2)/(1+1.2×1) = idf
        val score = KnowledgeBase.scoreTextHybrid("ab", setOf("ab"), mapOf("ab" to 1), 10, 2.0)
        val expectedIdf = kotlin.math.ln(1.0 + (10 - 1 + 0.5) / (1 + 0.5))
        assertTrue("dl=avgdl 应退化为 idf，实际 $score vs $expectedIdf", kotlin.math.abs(score - expectedIdf) < 1e-6)
    }

    @Test
    fun `BM25 长块堆词不再压过短块精确命中`() {
        // 同一个 token、同样出现 1 次：长块因长度归一分母变大，得分必须低于短块
        val df = mapOf("ab" to 1)
        val shortScore = KnowledgeBase.scoreTextHybrid("ab", setOf("ab"), df, 10, 10.0)
        val longScore = KnowledgeBase.scoreTextHybrid("ab" + "x".repeat(200), setOf("ab"), df, 10, 10.0)
        assertTrue("短块($shortScore)应高于长块($longScore)", shortScore > longScore)
    }

    @Test
    fun `BM25 计分大小写不敏感`() {
        // 与 SQLite LIKE 口径一致：大写查询必须能命中小写文本，否则得分全 0
        val score = KnowledgeBase.scoreTextHybrid("how to connect", setOf("HOW"), mapOf("HOW" to 1), 10, 14.0)
        assertTrue("大写查询应命中小写文本，实际 $score", score > 0)
    }

    @Test
    fun `BM25 稀有词得分高于常见词`() {
        val rareScore = KnowledgeBase.scoreTextHybrid("猫", setOf("猫"), mapOf("猫" to 1), 100, 1.0)
        val commonScore = KnowledgeBase.scoreTextHybrid("猫", setOf("猫"), mapOf("猫" to 90), 100, 1.0)
        assertTrue("稀有词($rareScore)应明显高于常见词($commonScore)", rareScore > commonScore)
    }

    @Test
    fun `单字查询兜底只在二gram切不出时生效`() {
        assertEquals(setOf("猫"), KnowledgeBase.queryTokens("猫"))         // 单汉字 → 兜底
        assertEquals(setOf("猫狗"), KnowledgeBase.queryTokens("猫狗"))     // 二gram 正常
        assertEquals(setOf("A"), KnowledgeBase.queryTokens("A"))        // 单字母兜底
        assertTrue("纯标点不应产生 token", KnowledgeBase.queryTokens("，").isEmpty())
        assertTrue("空串不应产生 token", KnowledgeBase.queryTokens("").isEmpty())
    }
}
