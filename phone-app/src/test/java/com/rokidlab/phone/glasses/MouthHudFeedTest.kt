package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-19 数字人口型数据面契约锁定：
 *  1. mouth 系统键：BIND_NUMBER_KEYS 双端登记（非 ext 名额）；
 *  2. 主题 DSL 形状：circle + bind(as=offset,amp=0) 取数 + ry expr 驱动 —— 解析期接受；
 *  3. MouthEnvelope.fromPcm：静音=0、响段高开合、确定性；
 *  4. MouthEnvelope.synthetic：音节鼓包节奏 + 标点停顿 + 越界补 0；
 *  5. sampleAt：越界/负位置闭嘴。
 */
class MouthHudFeedTest {

    private fun parse(el: String): HudDsl.Scene = HudDsl.parse("""{"v":1,"scene":[$el]}""")

    // ── 1. mouth 系统键 ──

    @Test
    fun `mouth 是系统 number 键`() {
        assertTrue("mouth" in HudDsl.BIND_NUMBER_KEYS)
        assertFalse(HudDsl.isExtKey("mouth")) // 不占 ext 名额
    }

    // ── 2. 主题 DSL 形状（代码人嘴部元素）──

    @Test
    fun `嘴部元素 as=offset amp=1 解析接受`() {
        // amp 钳位 1..160（amp=0 被拒）：用最小 amp=1——bind 只作 expr v 的取数载体，
        // 满量程仅 1px 位移，视觉可忽略
        val s = parse(
            """{"type":"circle","eid":"mouth","x":-140,"y":168,"rx":8,"stroke":3,"fillInk":3,""" +
                """"bind":{"key":"mouth","as":"offset","max":100,"amp":1},"ry":"expr:1+v/12"}""",
        )
        assertEquals("mouth", s.elements[0].bindKey)
        assertEquals("offset", s.elements[0].bindAs)
    }

    @Test
    fun `mouth 嘴部 amp=0 被拒（amp 钳位下限 1）`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse(
                """{"type":"circle","x":0,"y":0,"rx":8,"ry":1,""" +
                    """"bind":{"key":"mouth","as":"offset","max":100,"amp":0}}""",
            )
        }
    }

    @Test
    fun `mouth 缺 max 被拒（offset 须显式量程）`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"circle","x":0,"y":0,"rx":8,"ry":1,"bind":{"key":"mouth","as":"offset","amp":1}}""")
        }
    }

    @Test
    fun `offsetPx amp=1 满量程恒 1px（视觉可忽略）`() {
        assertEquals(1f, HudDsl.HudBind.offsetPx(100f, 100f, 1f), 1e-6f)
        assertEquals(0f, HudDsl.HudBind.offsetPx(0f, 100f, 1f), 1e-6f)
        assertEquals(0f, HudDsl.HudBind.offsetPx(100f, 100f, 0f), 1e-6f)
    }

    // ── 3. fromPcm ──

    /** 16bit 小端 PCM 构造：振幅 amp 的正弦不够直观，直接平顶方波（RMS=amp） */
    private fun pcmOf(vararg amps: Int, samplesPerWin: Int = 512): ByteArray {
        val out = ArrayList<Byte>(amps.size * samplesPerWin * 2)
        for (a in amps) {
            repeat(samplesPerWin) {
                val s = a.toShort()
                out.add((s.toInt() and 0xFF).toByte())
                out.add(((s.toInt() shr 8) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `fromPcm 静音全零`() {
        val env = MouthEnvelope.fromPcm(pcmOf(0, 0, 0, 0))
        assertEquals(4, env.size)
        assertTrue(env.all { it == 0f })
    }

    @Test
    fun `fromPcm 响段高开合且单调性成立`() {
        // 尾部 3 窗静音：验证收口（平滑窗泄入 2 窗后归零，即自然闭嘴衰减）
        val env = MouthEnvelope.fromPcm(pcmOf(0, 3000, 8000, 3000, 0, 0, 0, 0))
        assertEquals(0f, env[0], 1e-3f) // 静音
        assertEquals(0f, env[7], 1e-3f) // 尾部静音（衰减完）
        assertTrue("响段应显著开口: ${env[2]}", env[2] > 0.5f)
        assertTrue("响度越高开口越大: ${env[1]} vs ${env[2]}", env[2] > env[1])
        assertTrue("响度回落开合同步收: ${env[1]} vs ${env[3]}", (env[1] - env[3]) < 0.2f)
        assertTrue("静音后开合度应递减归零: ${env[4]}/${env[5]}", env[5] <= env[4] && env[4] < env[3])
    }

    @Test
    fun `fromPcm 确定性`() {
        val pcm = pcmOf(1000, 5000, 2000, 7000)
        assertTrue(MouthEnvelope.fromPcm(pcm).contentEquals(MouthEnvelope.fromPcm(pcm)))
    }

    @Test
    fun `fromPcm 空输入安全`() {
        assertTrue(MouthEnvelope.fromPcm(ByteArray(0)).isEmpty())
        assertTrue(MouthEnvelope.fromPcm(byteArrayOf(1, 2)).isEmpty())
    }

    // ── 4. synthetic ──

    @Test
    fun `synthetic 音节鼓包与标点停顿`() {
        val text = "你好，世界" // 4 个音节字 + 中文逗号
        val dur = 2000L
        val env = MouthEnvelope.synthetic(text, dur)
        assertEquals(((dur + 31) / 32).toInt(), env.size)
        val maxV = env.max()
        assertTrue("应有开口峰值: $maxV", maxV > 0.5f)
        // 逗号停顿窗（第 2 音节后 140ms）应显著低于相邻音节峰
        val pauseIdx = MouthEnvelope.sampleAt(env, 2 * 180 + 60) // 停顿中段
        assertTrue("停顿应闭嘴: $pauseIdx", pauseIdx < 30)
    }

    @Test
    fun `synthetic 纯标点全零`() {
        val env = MouthEnvelope.synthetic("。。。", 1000)
        assertTrue(env.all { it == 0f })
    }

    @Test
    fun `synthetic 确定性`() {
        val env1 = MouthEnvelope.synthetic("今天天气不错", 3000)
        val env2 = MouthEnvelope.synthetic("今天天气不错", 3000)
        assertTrue(env1.contentEquals(env2))
    }

    @Test
    fun `synthetic 时长耗尽截断`() {
        val env = MouthEnvelope.synthetic("这是一句很长很长很长很长很长很长很长很长的文本", 500)
        assertEquals(16, env.size) // 500/32 = 15.6 → 16 窗
        // 文本远长于时长：整段都有值（截断在 duration）
        assertTrue(env.last() > 0f)
    }

    @Test
    fun `estimateDurationMs 钳位`() {
        assertTrue(MouthEnvelope.estimateDurationMs("嗯") >= 1000)
        assertTrue(MouthEnvelope.estimateDurationMs("x".repeat(100000)) <= 60_000)
    }

    // ── 5. sampleAt ──

    @Test
    fun `sampleAt 越界与边界`() {
        val env = floatArrayOf(0.5f, 1.0f, 0.25f)
        assertEquals(50, MouthEnvelope.sampleAt(env, 0))
        assertEquals(50, MouthEnvelope.sampleAt(env, 31)) // 窗内
        assertEquals(100, MouthEnvelope.sampleAt(env, 32))
        assertEquals(25, MouthEnvelope.sampleAt(env, 64))
        assertEquals(0, MouthEnvelope.sampleAt(env, 96)) // 越出末窗 = 闭嘴
        assertEquals(0, MouthEnvelope.sampleAt(env, -1))
        assertEquals(0, MouthEnvelope.sampleAt(FloatArray(0), 0))
    }
}
