package com.rokidlab.phone.ai.session

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * [SessionLog]（追加式事件流落盘，纯 JVM）单测。
 *
 * 锁定语义：
 *  1. seq 由日志分配、单调递增、跨实例（模拟重启）不重复；
 *  2. **只追加**，回放顺序 = 写入顺序，`read(from)` 按 seq 增量；
 *  3. 鲁棒性：任何一行看不懂就**只跳过那一行** —— 写坏最后一行只丢最后一条事件；
 *  4. 全部事件类型编解码往返一致（新增类型时这条会立刻抓到漏写的字段）。
 */
class SessionLogTest {

    private lateinit var dir: File
    private lateinit var file: File
    private var now = 1_000L

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "session-log-test-${System.nanoTime()}")
        dir.mkdirs()
        file = File(dir, "s.jsonl")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** 注入固定时钟，便于断言 ts */
    private fun newLog(): SessionLog = SessionLog(file) { now }

    private fun appendTurn(log: SessionLog, turn: Int, user: String, reply: String) {
        log.append(TurnStart(turn))
        log.append(UserMessage(turn, text = user))
        log.append(AssistantMessage(turn, text = reply))
        log.append(TurnEnd(turn, reason = TurnEndReason.COMPLETED))
    }

    // ═══════════════════ 基本写入与回放 ═══════════════════

    @Test
    fun `append 分配递增 seq 且 ts 取自注入时钟`() {
        val log = newLog()
        now = 111L
        val a = log.append(UserMessage(1, text = "你好"))
        now = 222L
        val b = log.append(AssistantMessage(1, text = "你好呀"))

        assertEquals(1L, a.seq)
        assertEquals(2L, b.seq)
        assertEquals(111L, a.ts)
        assertEquals(222L, b.ts)
        assertEquals(2L, log.lastSeq())
    }

    @Test
    fun `回放顺序等于写入顺序`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")
        appendTurn(log, 2, "乙", "贰")

        val events = log.read().map { it.event }
        assertEquals(8, events.size)
        assertTrue(events[0] is TurnStart)
        assertTrue(events[1] is UserMessage)
        assertEquals("甲", (events[1] as UserMessage).text)
        assertEquals("贰", (events[6] as AssistantMessage).text)
    }

    @Test
    fun `read from 只返回指定 seq 之后的记录`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")
        appendTurn(log, 2, "乙", "贰")

        val tail = log.read(from = 5L)
        assertEquals(listOf(5L, 6L, 7L, 8L), tail.map { it.seq })
    }

    // ── 行首 seq 预筛（2026-10-18 M15 优化）──
    // 预筛是"解析前用行首 seq 跳过不相关行"，它最危险的失败模式是**漏行**
    // （少看到一条事件 ⇒ 看起来像记录丢了，且不报错）。下面三条按危险程度排。

    /**
     * 边界坏行：预筛前后的行为必须一致。
     *
     * 旧实现是"全量 parse → filter"，坏行在 parse 阶段被跳过；
     * 新实现在 parse 前先按行首 seq 跳过。**若预筛把坏行当成"该跳过的旧行"提前丢掉，
     * 或者反过来把该留的坏行留下再交给 decode，两条路径的最终结果必须完全一样。**
     */
    @Test
    fun `read from 在坏行存在时与全量解析结果一致`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")
        appendTurn(log, 2, "乙", "贰")

        // 在 seq=5（增量读的起点）**前面**插一条彻底坏掉的行，
        // 再在 seq=5 后面插一条未来格式的行（v 大于 FORMAT_VERSION）。
        val original = file.readText().lines().filter { it.isNotBlank() }
        val polluted = buildList {
            add(original[0])
            add("{ this is not json at all")
            addAll(original.drop(1))
            add("""{"v":9999,"seq":9,"ts":1,"type":"turn_start","turn":1}""")
            add("") // 末尾空行
        }
        file.writeText(polluted.joinToString("\n"))

        val incremental = SessionLog(file).read(from = 5L)
        val full = SessionLog(file).read().filter { it.seq >= 5L }
        assertEquals(
            "增量读必须等于「全量读后过滤」——预筛只是省掉解析，不许改变结果",
            full.map { it.seq },
            incremental.map { it.seq },
        )
        assertEquals(listOf(5L, 6L, 7L, 8L), incremental.map { it.seq })
    }

    /**
     * 正文里含 `\"seq\":<更大的数>` 的行**不能**被误判跳过。
     *
     * 这是预筛最阴的坑：工具返回值原文进事件流后，行里除了自己的 seq 还可能出现
     * 被转义的同名字面量。全行 `indexOf("\"seq\":")` 会抓到后面那个 ⇒ 拿它当 seq 过滤
     * ⇒ 这行被当成"旧行"丢掉 ⇒ **一条工具调用凭空消失**。
     */
    @Test
    fun `read from 不会因正文里的 seq 字面量而漏行`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹") // seq 1..4
        // seq=5 这条事件的正文里塞一个更大的 seq 字面量（JSON 里会被转义成 \"seq\":999999）
        log.append(
            ToolResult(
                turn = 2,
                callId = "c1",
                name = "control_music",
                content = """工具返回了 {"seq":999999} 这样的内容""",
            ),
        ) // seq 5
        log.append(TurnEnd(2, reason = TurnEndReason.COMPLETED)) // seq 6

        val tail = SessionLog(file).read(from = 5L)
        assertEquals(
            "含 seq 字面量的正文行必须仍然可见（seq=5 这条不能被 999999 挤掉）",
            listOf(5L, 6L),
            tail.map { it.seq },
        )
    }

    /** 预筛是纯优化：from=0 的全量读必须与优化前逐条一致（含 write 出来的原样） */
    @Test
    fun `read 全量不受预筛影响`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")
        appendTurn(log, 2, "乙", "贰")

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L), SessionLog(file).read().map { it.seq })
        assertEquals(SessionLog(file).read().size, SessionLog(file).read(from = 1L).size)
    }

    /**
     * 模拟重启：新建一个 [SessionLog] 指向同一个文件，seq 必须接着分配。
     *
     * 这是"追加式日志"最容易出错的地方 —— 新实例若从 0 开始分配，
     * 会写出**重复 seq**，而重复 seq 会让压缩的 shadowedSeqs 指错事件。
     */
    @Test
    fun `新实例接续已有文件的 seq 不重复`() {
        val first = newLog()
        appendTurn(first, 1, "甲", "壹")

        val reopened = newLog()
        assertEquals(4L, reopened.lastSeq())
        val next = reopened.append(UserMessage(2, text = "乙"))
        assertEquals(5L, next.seq)
        assertEquals(5, reopened.read().size)
    }

    @Test
    fun `clear 后 seq 从 1 重新开始`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")
        log.clear()

        assertEquals(0L, log.lastSeq())
        assertTrue(log.read().isEmpty())
        assertEquals(1L, log.append(UserMessage(1, text = "重来")).seq)
    }

    @Test
    fun `父目录不存在时 append 自动创建`() {
        val nested = File(File(dir, "a"), "b/s.jsonl")
        val log = SessionLog(nested) { now }
        log.append(UserMessage(1, text = "x"))
        assertTrue(nested.exists())
    }

    // ═══════════════════ 鲁棒性 ═══════════════════

    /** 验收标准 3：人为写坏最后一行 JSON → 其余事件照常回放，只丢最后一条 */
    @Test
    fun `写坏最后一行只丢那一条`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")
        file.appendText("{\"v\":1,\"seq\":5,\"type\":\"user\",\"turn\":2,\"te") // 半截写入

        val reopened = newLog()
        assertEquals(4, reopened.read().size)
        assertEquals(4L, reopened.lastSeq())
        // 关键：seq 不能跳号（否则后续记录会与"曾经写过但损坏的 seq"冲突）
        assertEquals(5L, reopened.append(UserMessage(2, text = "乙")).seq)
    }

    @Test
    fun `缺失版本号或版本过新时跳过该行`() {
        val log = newLog()
        file.appendText("{\"seq\":1,\"type\":\"user\",\"turn\":1,\"text\":\"无版本\"}\n")
        file.appendText("{\"v\":99,\"seq\":2,\"type\":\"user\",\"turn\":1,\"text\":\"未来版本\"}\n")
        log.append(UserMessage(1, text = "正常"))

        val events = log.read()
        assertEquals(1, events.size)
        assertEquals("正常", (events[0].event as UserMessage).text)
    }

    @Test
    fun `未知事件类型跳过`() {
        val log = newLog()
        file.appendText("{\"v\":1,\"seq\":1,\"ts\":1,\"type\":\"hologram\",\"turn\":1}\n")
        log.append(UserMessage(1, text = "正常"))

        assertEquals(1, log.read().size)
    }

    /** 必填字段缺失 = 这一行不可用，而不是"用默认值凑一条假事件" */
    @Test
    fun `缺必填字段的行作废`() {
        val log = newLog()
        // turn_end 缺 reason
        file.appendText("{\"v\":1,\"seq\":1,\"ts\":1,\"type\":\"turn_end\",\"turn\":1}\n")
        // user 缺 turn
        file.appendText("{\"v\":1,\"seq\":2,\"ts\":1,\"type\":\"user\",\"text\":\"没轮次\"}\n")
        log.append(UserMessage(1, text = "正常"))

        assertEquals(1, log.read().size)
    }

    /**
     * 用量字段缺失 = **服务端没给**，绝不能兜成 0。
     *
     * 这是"面板显示 0 token"这类**错误信息**的防线：0 是一个看起来像事实的数，
     * 用户会拿它当账单读；`null` 至少诚实。
     */
    @Test
    fun `缺少用量字段的行解出 null 而不是 0`() {
        val log = newLog()
        file.appendText("{\"v\":1,\"seq\":1,\"ts\":1,\"type\":\"turn_end\",\"turn\":1,\"reason\":\"completed\"}\n")
        val end = log.read().single().event as TurnEnd
        assertEquals(null, end.promptTokens)
        assertEquals(null, end.completionTokens)
        assertEquals(null, end.modelCalls)
    }

    @Test
    fun `空文件与不存在的文件都读出空`() {
        val empty = newLog()
        assertTrue(empty.read().isEmpty())
        assertTrue(empty.isEmpty())
        assertEquals(0L, empty.lastSeq())

        val missing = SessionLog(File(dir, "不存在.jsonl")) { now }
        assertTrue(missing.read().isEmpty())
        assertTrue(missing.isEmpty())
    }

    // ═══════════════════ 编解码往返 ═══════════════════

    /**
     * 全部事件类型编解码往返一致。
     *
     * 这条是**防"加字段忘改编解码"** 的锁：新增事件类型或给已有类型加字段后，
     * 如果 encode/decode 漏了一处，这里会立刻失败。
     */
    @Test
    fun `全部事件类型编解码往返一致`() {
        val samples: List<SessionEvent> = listOf(
            TurnStart(turn = 1, source = MessageSource.VOICE),
            // 用量三字段一并往返（null 不落字段，所以这里必须给满，否则漏改 encode/decode 不会被发现）
            TurnEnd(
                turn = 1,
                reason = TurnEndReason.BUDGET_EXHAUSTED,
                detail = "轮次用尽",
                promptTokens = 1234,
                completionTokens = 56,
                modelCalls = 3,
            ),
            UserMessage(turn = 2, text = "你好", source = MessageSource.IMAGE),
            AssistantAttempt(turn = 2, outcome = AttemptOutcome.OVERFLOW, detail = "400"),
            // reasoning 必须给满：否则 encode/decode 漏写这个新字段时这条不会红
            AssistantMessage(turn = 2, text = "回复", reasoning = "先想一步再回答"),
            ToolCall(turn = 3, step = 1, callId = "call_1", name = "get_weather", args = "{\"city\":\"北京\"}"),
            ToolResult(turn = 3, step = 1, callId = "call_1", name = "get_weather", content = "晴", truncated = true),
            ContextInject(turn = 3, origin = "knowledge", content = "《手册》第1块：…", truncated = true),
            CompactionStart(turn = null, trigger = "MANUAL"),
            CompactionSummary(turn = 4, shadowedSeqs = listOf(1L, 2L, 7L), text = "[更早对话摘要]\n· 要点", turnsCompressed = 2),
            CompactionEnd(turn = 4, error = "boom"),
            // 自我纠偏（2026-10-09，P0-7）：三个字段全给满 ——
            // trigger/detail/action 任一为空都会让 decode 整条作废（那是刻意的），
            // 所以样本必须都是非空值，否则漏改 encode/decode 不会被这条发现。
            Reflect(
                turn = 4,
                trigger = ReflectTrigger.REPEATED_CALL.wire,
                detail = "同一调用第 2 次出现：read_code_file（参数一致）",
                action = "提醒模型换动作或说明卡在哪一步",
            ),
            // PTC 嵌套派发（4b-3）：subCallId 为空会让 decode 整条作废（配对键是硬要求），
            // 样本必须给满；truncated 的默认值不落字段，样本给 true 才能锁住 encode 侧。
            PtcDispatchStart(
                turn = 5,
                parentCallId = "call_outer",
                subCallId = "call_outer:ptc:1",
                name = "get_weather",
                args = "{\"city\":\"北京\"}",
            ),
            PtcDispatch(
                turn = 5,
                parentCallId = "call_outer",
                subCallId = "call_outer:ptc:1",
                name = "get_weather",
                args = "{\"city\":\"北京\"}",
                content = "晴",
                truncated = true,
            ),
        )

        val log = newLog()
        samples.forEach { log.append(it) }

        val decoded = log.read().map { it.event }
        assertEquals(samples.size, decoded.size)
        samples.forEachIndexed { i, expected ->
            assertEquals("第 $i 个事件往返不一致", expected, decoded[i])
        }
    }

    @Test
    fun `落盘每行都自带版本号（单行自洽）`() {
        val log = newLog()
        appendTurn(log, 1, "甲", "壹")

        val lines = file.readText().trim().lineSequence().filter { it.isNotBlank() }.toList()
        assertEquals(4, lines.size)
        lines.forEach { line ->
            assertTrue("每行都应带 v 字段：$line", line.contains("\"v\":${SessionLog.FORMAT_VERSION}"))
            // 每行都能**独立**解析成一条事件（不依赖上下文）
            assertNotNull(log.decode(line))
        }
    }

    // ═══════════════════ TurnEndReason 分类（阶段一 1a）═══════════════════

    /**
     * wire 一经发布不可改名：v5.9 已落盘的四个 reason 必须永远可解析，
     * 新增 BUDGET_TOKEN 只能往后加。改名 = 读不懂旧文件 = 用户历史丢失。
     */
    @Test
    fun `已发布的 reason wire 兼容旧数据`() {
        assertEquals(TurnEndReason.COMPLETED, TurnEndReason.fromWire("completed"))
        assertEquals(TurnEndReason.INTERRUPTED, TurnEndReason.fromWire("interrupted"))
        assertEquals(TurnEndReason.FAILED, TurnEndReason.fromWire("failed"))
        assertEquals(TurnEndReason.BUDGET_EXHAUSTED, TurnEndReason.fromWire("budget_exhausted"))
        // 新增值 + 未知 wire 的退路（未来版本的新类型 → null 跳过而不是崩）
        assertEquals(TurnEndReason.BUDGET_TOKEN, TurnEndReason.fromWire("budget_token"))
        // 1c 新增：max_tokens（上游输出截断，sticky）
        assertEquals(TurnEndReason.MAX_TOKENS, TurnEndReason.fromWire("max_tokens"))
        assertEquals(null, TurnEndReason.fromWire("budget_round_abnormal"))
    }

    /** BUDGET_TOKEN 走完整编解码往返（防"加枚举值忘改编解码"）。 */
    @Test
    fun `budget_token 落盘往返一致`() {
        val log = newLog()
        log.append(
            TurnEnd(
                turn = 1,
                reason = TurnEndReason.BUDGET_TOKEN,
                promptTokens = 8_000,
                completionTokens = 2_000,
                modelCalls = 5,
            ),
        )
        val end = log.read().single().event as TurnEnd
        assertEquals(TurnEndReason.BUDGET_TOKEN, end.reason)
        assertEquals(8_000, end.promptTokens)
        assertEquals(2_000, end.completionTokens)
        assertEquals(5, end.modelCalls)
    }

    /** MAX_TOKENS 走完整编解码往返（防"加枚举值忘改编解码"，同 BUDGET_TOKEN 纪律）。 */
    @Test
    fun `max_tokens 落盘往返一致`() {
        val log = newLog()
        log.append(
            TurnEnd(
                turn = 1,
                reason = TurnEndReason.MAX_TOKENS,
                promptTokens = 4_000,
                completionTokens = 1_000,
                modelCalls = 3,
            ),
        )
        val end = log.read().single().event as TurnEnd
        assertEquals(TurnEndReason.MAX_TOKENS, end.reason)
        assertEquals(4_000, end.promptTokens)
        assertEquals(1_000, end.completionTokens)
        assertEquals(3, end.modelCalls)
    }

    /**
     * 终态判定优先级（1a 唯一判定点 [TurnEndReason.resolveTurnEnd]）：
     * 预算触顶 > 标记泄漏 > 正常完成；token 触顶不再误记 COMPLETED（"莫名打断"假象的来源）。
     */
    @Test
    fun `终态判定优先级 预算大于泄漏大于完成`() {
        // token 总闸最高优先
        assertEquals(
            TurnEndReason.BUDGET_TOKEN,
            TurnEndReason.resolveTurnEnd(tokenExhausted = true, roundBudgetExhausted = true, markerLeak = true),
        )
        // 轮次触顶次之
        assertEquals(
            TurnEndReason.BUDGET_EXHAUSTED,
            TurnEndReason.resolveTurnEnd(tokenExhausted = false, roundBudgetExhausted = true, markerLeak = true),
        )
        // 标记泄漏记 FAILED，绝不记 COMPLETED（gps-live 教训）
        assertEquals(
            TurnEndReason.FAILED,
            TurnEndReason.resolveTurnEnd(tokenExhausted = false, roundBudgetExhausted = false, markerLeak = true),
        )
        assertEquals(
            TurnEndReason.COMPLETED,
            TurnEndReason.resolveTurnEnd(tokenExhausted = false, roundBudgetExhausted = false, markerLeak = false),
        )
    }

    /**
     * ★ 1c sticky max-tokens（对齐 DSH "max-tokens is sticky"）：
     * 本轮任何一次调用被上游 max_tokens 截断 ⇒ 终态记 MAX_TOKENS，绝不降级成 COMPLETED；
     * 但它不反过来掩盖更早的结构性原因（预算触顶 / 标记泄漏仍然优先如实记）。
     */
    @Test
    fun `截断粘滞 绝不降级成完成`() {
        // 纯截断轮：MAX_TOKENS（而不是 COMPLETED）—— sticky 的核心断言
        assertEquals(
            TurnEndReason.MAX_TOKENS,
            TurnEndReason.resolveTurnEnd(
                tokenExhausted = false,
                roundBudgetExhausted = false,
                markerLeak = false,
                maxTokensTruncated = true,
            ),
        )
        // 截断不掩盖预算触顶
        assertEquals(
            TurnEndReason.BUDGET_TOKEN,
            TurnEndReason.resolveTurnEnd(
                tokenExhausted = true,
                roundBudgetExhausted = false,
                markerLeak = false,
                maxTokensTruncated = true,
            ),
        )
        assertEquals(
            TurnEndReason.BUDGET_EXHAUSTED,
            TurnEndReason.resolveTurnEnd(
                tokenExhausted = false,
                roundBudgetExhausted = true,
                markerLeak = false,
                maxTokensTruncated = true,
            ),
        )
        // 截断不掩盖标记泄漏（结构性异常优先）
        assertEquals(
            TurnEndReason.FAILED,
            TurnEndReason.resolveTurnEnd(
                tokenExhausted = false,
                roundBudgetExhausted = false,
                markerLeak = true,
                maxTokensTruncated = true,
            ),
        )
    }
}
