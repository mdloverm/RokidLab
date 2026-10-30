package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内部标记终态护栏的回归测试（2026-10-09，gps-live 事故 P0-1）。
 *
 * ## 这些断言"能红"吗
 *
 * 判据（审计要求）：**测试要验证它真的能红** —— 把被保护的东西删掉，它必须失败。
 * 本类每条断言都直盯一个**具体失效形态**，不是"跑一遍看看有没有异常"：
 *  - [isMarkerOnly 各变形] —— 删掉归一化里的 `_`/`-`/空白处理，`[NEED TOOLS]` 那条立即红；
 *  - [stripMarkers 带前缀形态] —— 删掉行内替换，`我看看…[NEED_TOOLS]` 那条红；
 *  - [neutralize 幂等] —— 去掉 `OVERRIDE_TAG` 判断，重复调用那条红。
 *
 * ## 事故背景（为什么值得一组专门的测试）
 *
 * 逃生舱只升级一次 ⇒ 第二次 `[NEED_TOOLS]` 无人接管 ⇒ 直接被当正文播进聊天气泡，
 * 而该轮还被记成 `reason=completed`。真机 5 轮全部命中，每轮白烧 2 次模型调用。
 */
class InternalMarkerGuardTest {

    // ═══════════ isMarkerOnly：整段就是标记（= 未产出）═══════════

    @Test
    fun `A1 纯标记判为未产出`() {
        assertTrue(InternalMarkerGuard.isMarkerOnly("[NEED_TOOLS]"))
        assertTrue(InternalMarkerGuard.isMarkerOnly("[TOOLS]"))
        assertTrue(InternalMarkerGuard.isMarkerOnly("  [NEED_TOOLS]  "))
        assertTrue(InternalMarkerGuard.isMarkerOnly("[NEED_TOOLS]。"))
    }

    /**
     * 变形是**真机上会出现**的形态，不是臆想：模型写标记时分隔符三种都用过。
     * 这条是"归一化必须做"的直接证据 —— 只比对原样字面量会漏掉后两种。
     */
    @Test
    fun `A2 标记的变形同样判为未产出`() {
        assertTrue("空格分隔", InternalMarkerGuard.isMarkerOnly("[NEED TOOLS]"))
        assertTrue("连字符分隔", InternalMarkerGuard.isMarkerOnly("[NEED-TOOLS]"))
        assertTrue("小写", InternalMarkerGuard.isMarkerOnly("[need_tools]"))
        assertTrue("混合大小写", InternalMarkerGuard.isMarkerOnly("[Need_Tools]"))
    }

    /** 正常回复绝不能被判成"未产出"，否则用户白等一轮重试。 */
    @Test
    fun `A3 正常回复不判为未产出`() {
        assertFalse(InternalMarkerGuard.isMarkerOnly("已经改好了，你试试看"))
        assertFalse(InternalMarkerGuard.isMarkerOnly(""))
        assertFalse(InternalMarkerGuard.isMarkerOnly(null))
        // 用户问"“[NEED_TOOLS] 是什么"时模型的**解释**属于正常回答，不该被拦
        assertFalse(
            InternalMarkerGuard.isMarkerOnly(
                "[NEED_TOOLS] 是系统内部用的标记，表示模型觉得手头工具不够，你不用关心它。",
            ),
        )
    }

    /** 超长文本不判（防误伤长文：长文里恰好出现标记属于极罕见且无害）。 */
    @Test
    fun `A4 超长文本不判`() {
        val long = "。".repeat(500) + "[NEED_TOOLS]"
        assertFalse(InternalMarkerGuard.isMarkerOnly(long))
    }

    /** A5 containsMarker：探测轮升级分支的宽松判定（2026-10-21 刷屏事故回归）。 */
    @Test
    fun `A5 任意位置含标记都判含`() {
        // 实词开头 + 标记（真机事故形态：模型点名拼错名 + 复读）——isMarkerLike/isMarkerOnly
        // 都接不住的形态，containsMarker 必须接住
        assertTrue(InternalMarkerGuard.containsMarker("glasshud,huddisplay[TOOLS]"))
        assertTrue(
            InternalMarkerGuard.containsMarker("glasshud,huddisplay[TOOLS]\n".repeat(15)),
        )
        assertTrue(InternalMarkerGuard.containsMarker("我看看…[NEED TOOLS]"))
        // 无标记/正常文本
        assertFalse(InternalMarkerGuard.containsMarker("电影推荐：《流浪地球》"))
        assertFalse(InternalMarkerGuard.containsMarker(null))
        assertFalse(InternalMarkerGuard.containsMarker(""))
    }

    // ═══════════ stripMarkers：清洗（宽）═══════════

    @Test
    fun `B1 整行标记被删掉`() {
        assertEquals("", InternalMarkerGuard.stripMarkers("[NEED_TOOLS]"))
        assertEquals("", InternalMarkerGuard.stripMarkers("  [TOOLS]  "))
    }

    /**
     * **带前缀**的形态：判定走严格（不判为未产出），但清洗必须宽 —— 否则那 11 个字符
     * 会跟着正文一起播出去（判定与清洗分工不同：判定防误伤，清洗防漏）。
     */
    @Test
    fun `B2 带前缀的标记也要剥掉`() {
        val out = InternalMarkerGuard.stripMarkers("我看看…\n[NEED_TOOLS]")
        assertFalse("标记不该残留", out.contains("NEED_TOOLS"))
        assertTrue("正文要保留", out.contains("我看看"))
    }

    @Test
    fun `B3 不含标记的文本原样返回`() {
        assertEquals("项目已改好，屏幕上看一下", InternalMarkerGuard.stripMarkers("项目已改好，屏幕上看一下"))
    }

    /**
     * 2026-10-17 审计修（收紧任意位置版）：标记**夹在句中**（两侧都是实词）时
     * 几乎总是模型在讨论标记本身（用户问「[TOOLS] 是什么」），旧版会把它从句子
     * 中间挖掉，答案是断的 —— 现在原样保留。贴行首/行尾的形态仍然剥（逃生舱）。
     */
    @Test
    fun `B4 句中讨论的标记保留，行首行尾的仍剥掉`() {
        // 句中：两侧都有实词 → 保留
        val explained = "方括号里的 [NEED_TOOLS] 是框架的内部约定，你不用关心它。"
        assertEquals(
            "句中讨论的标记不能被挖掉（否则答案残缺）",
            explained,
            InternalMarkerGuard.stripMarkers(explained),
        )
        // 行尾：剥标记、留正文
        assertEquals(
            "我看看…",
            InternalMarkerGuard.stripMarkers("我看看…[NEED_TOOLS]"),
        )
        // 行首：剥标记、留正文（逃生舱 sloppy 形态）
        val out = InternalMarkerGuard.stripMarkers("[NEED_TOOLS] 手头工具不够，需要全量")
        assertFalse("标记不该残留", out.contains("NEED_TOOLS"))
        assertTrue("正文要保留", out.contains("手头工具不够"))
    }

    // ═══════════ neutralizeMenuInstruction：撤掉已失效的旧指令 ═══════════

    @Test
    fun `C1 含菜单段时追加覆盖说明`() {
        val menu = "……\n<tool_menu>\n- get_weather：查天气\n</tool_menu>\n若需要清单里的其他工具，请只回复一行 [TOOLS]"
        val out = InternalMarkerGuard.neutralizeMenuInstruction(menu, 106)
        assertTrue("要带上真实工具数", out!!.contains("106"))
        assertTrue("要明说旧约定作废", out.contains("作废"))
        assertTrue("要点名不再输出标记", out.contains("不要再输出任何方括号标记"))
    }

    /** 幂等：升级路径可能被多次走到，重复追加会让提示越滚越长。 */
    @Test
    fun `C2 重复调用不重复追加`() {
        val menu = "<tool_menu>\n- x：y\n</tool_menu>"
        val once = InternalMarkerGuard.neutralizeMenuInstruction(menu, 10)
        val twice = InternalMarkerGuard.neutralizeMenuInstruction(once, 10)
        assertEquals("第二次应原样返回", once, twice)
    }

    /** 不含菜单段的消息**必须原样返回** —— 否则会把记忆/知识库那几段无关的 system 消息改坏。 */
    @Test
    fun `C3 不含菜单段时不动它`() {
        val other = "以下是与用户相关的长期记忆，回答时据此个性化。"
        assertEquals(other, InternalMarkerGuard.neutralizeMenuInstruction(other, 10))
        assertEquals(other, InternalMarkerGuard.neutralizeMenuInstruction(other, 106))
    }

    @Test
    fun `C4 null 安全`() {
        assertEquals(null, InternalMarkerGuard.neutralizeMenuInstruction(null, 10))
    }

    // ═══════════ StreamMarkerHoldback：流式增量的标记扣留（2026-10-29）═══════════

    private fun holdbackOf(vararg deltas: String): String {
        val sb = StringBuilder()
        val hb = InternalMarkerGuard.StreamMarkerHoldback { sb.append(it) }
        deltas.forEach { hb.push(it) }
        hb.flush()
        return sb.toString()
    }

    /** 被消费轮时序：只 push 不 flush（点名/升级分支直接 continue，走不到放行点） */
    private fun heldOf(vararg deltas: String): String {
        val sb = StringBuilder()
        val hb = InternalMarkerGuard.StreamMarkerHoldback { sb.append(it) }
        deltas.forEach { hb.push(it) }
        return sb.toString()
    }

    /** 核心场景（真机反馈"气泡里显示正在调用的工具"）：菜单轮模型回点名标记 → 整段不上屏 */
    @Test
    fun `D1 被消费轮标记连同载荷都不上屏`() {
        // 被点名/升级分支消费的轮不会调 flush —— 只丢标记会把 " glass_hud" 载荷漏出去，
        // 必须整段扣留。这里模拟"轮结束但不 flush"的真实时序。
        assertEquals("", heldOf("[TOOLS] glass_hud,hud_display"))
        assertEquals("", heldOf("[NEED_TOOLS]"))
        // 标记**之前**的前缀正文照常上屏（D6 的设计），标记与其后载荷全扣
        assertEquals("我看看…\n", heldOf("我看看…\n[NEED_TOOLS] 工具不够"))
    }

    /** 变形分隔符（真机出现过空格/连字符/小写形态）同样要扣住 */
    @Test
    fun `D2 标记变形同样扣留`() {
        assertEquals("", heldOf("[NEED TOOLS]"))
        assertEquals("", heldOf("[need-tools]"))
        assertEquals("", heldOf("[TOOLS]"))
    }

    /** 标记跨增量切分（SSE 帧边界任意）也要接得住 */
    @Test
    fun `D3 标记跨增量切分`() {
        assertEquals("", heldOf("[NE", "ED_T", "OOLS]"))
        assertEquals("", heldOf("[TO", "OLS] ", "glass_hud"))
    }

    /** 被消费轮（点名/升级）不 flush：标记与载荷永久丢弃 */
    @Test
    fun `D4 不 flush 时扣留内容全丢`() {
        val sb = StringBuilder()
        val hb = InternalMarkerGuard.StreamMarkerHoldback { sb.append(it) }
        hb.push("[TOOLS] glass_hud")
        assertEquals("未 flush 不应有输出", "", sb.toString())
    }

    /** 正常 final 回复里的合法 "[" 绝不能吞：flush 放行全部剩余 */
    @Test
    fun `D5 正常文本原样放行`() {
        assertEquals("好的，马上来", holdbackOf("好的", "，马上来"))
        assertEquals("参考 [Kotlin 文档](https://kotlinlang.org) 说明", holdbackOf("参考 [Kotlin 文档](https://kotlinlang.org) 说明"))
        assertEquals("数组写法 a[i] 表示下标", holdbackOf("数组写法 a[i] 表示下标"))
        // 未闭合的 "[" 也要在 flush 时放行（宁多吐不吞正文）
        assertEquals("见附录 [注", holdbackOf("见附录 [注"))
    }

    /** 前缀正文先吐、标记扣留：流式不卡住标记之前的正常内容 */
    @Test
    fun `D6 标记前正文照常上屏`() {
        val sb = StringBuilder()
        val seen = mutableListOf<String>()
        val hb = InternalMarkerGuard.StreamMarkerHoldback { seen.add(it); sb.append(it) }
        hb.push("我来查一下")
        assertEquals("标记前内容应即时吐出", "我来查一下", sb.toString())
        hb.push("[NEED_TOOLS]")
        hb.flush()
        assertEquals("标记本身不上屏", "我来查一下", sb.toString())
    }

    /** 落地的轮（带标记但走到 flush）：标记本身剥掉，其后的正文扣留段完整放行 */
    @Test
    fun `D7 flush 放行标记后扣留段`() {
        assertEquals(
            "这行讲标记： 是内部标记，不用关心。",
            holdbackOf("这行讲标记：", "[TOOLS]", " 是内部标记，不用关心。"),
        )
    }

    /** 分类器直测：三种判定结果 */
    @Test
    fun `D8 classifyAt 三态`() {
        val hb = InternalMarkerGuard.StreamMarkerHoldback {}
        assertEquals(-1, hb.classifyAt("[x", 0))
        assertEquals(0, hb.classifyAt("[NE", 0))
        assertEquals("[TOOLS]".length, hb.classifyAt("[TOOLS] x", 0))
        assertEquals("[NEED_TOOLS]".length, hb.classifyAt("[NEED_TOOLS]", 0))
    }
}
