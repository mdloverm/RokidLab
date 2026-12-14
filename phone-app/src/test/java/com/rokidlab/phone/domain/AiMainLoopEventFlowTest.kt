package com.rokidlab.phone.domain

import com.rokidlab.phone.ai.session.AgentSessionStore
import com.rokidlab.phone.ai.session.AgentTurn
import com.rokidlab.phone.ai.session.MessageSource
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.SessionEvent
import com.rokidlab.phone.ai.session.TurnEndReason
import com.rokidlab.phone.ai.session.ToolCall
import com.rokidlab.phone.ai.session.ToolResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 主循环**事件流行为断言**（2026-12-13，门面委派 P2 第 1 步）。
 *
 * 定位与既有测试的分工：
 *  - `AgentSessionStoreTest` / `SessionReplayTest` 钉的是**记录器本身**的行为
 *    （配对、孤儿、打断补占位、重启重建）—— 它们绿，不等于主循环会正确使用它；
 *  - `AiMainLoopContractTest` 钉的是**源码文本计数**（拆分只许搬家不许裁切）；
 *  - 源码断言一律扫**全 main 源集**（Step 4 拆文件后主循环体散在多个文件，
 *    单文件扫描会让"代码搬走、护栏变瞎"）；
 *  - 本文件钉的是中间那一层：**runAgentLoop 对事件流的写入决策**。核心是超代补偿
 *    （[AiMainLoopPure.emitSupersededSkipPair]）——历史事故正是"只回填 messages、
 *    call 事件没落"，事件流"宣布了什么、做了什么"对不上账。
 *
 * 变红判据（两个方向的变异都验证过，2026-12-13）：
 *  - 删掉 emitSupersededSkipPair 里的 `toolResult` 行 ⇒ 「成对」用例红（孤儿出现）；
 *  - 删掉主循环任一超代路径的调用点 ⇒ 「调用点契约」用例红；
 *  - 手写字面量复活 ⇒ 「字面量收敛」用例红。
 */
class AiMainLoopEventFlowTest {

    private lateinit var dir: File
    private lateinit var file: File
    private var now = 2_000_000L

    @After
    fun tearDown() {
        // 纯函数/源码契约用例不创建 store，dir 可能未初始化
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    /** 真实记录器（与 AgentSessionStoreTest 同款 setup）—— 断言落在生产事件流上，不是副本 */
    private fun newStore(): AgentSessionStore {
        dir = File(System.getProperty("java.io.tmpdir"), "ai-loop-eventflow-${System.nanoTime()}")
        dir.mkdirs()
        file = File(dir, "s.jsonl")
        return AgentSessionStore(SessionLog(file) { now })
    }

    /** 开一轮并拿句柄（与 AgentSessionStoreTest 同款：直接构造 AgentTurn，绕开真实请求装配） */
    private fun beginTurn(store: AgentSessionStore): AgentTurn =
        AgentTurn(store, store.beginTurn(MessageSource.TEXT), MessageSource.TEXT)

    // ═══════════ 1. 行为断言（真实 AgentSessionStore 驱动）═══════════

    @Test
    fun `超代补偿经真实事件流落盘 call 在 result 前 成对无孤儿`() {
        val store = newStore()
        val turn = beginTurn(store)
        turn.userMessage("把旧文件删掉")
        // 先正常跑完一个调用（模拟并行池里未被抢占的那个）
        turn.toolCall("call_1", "list_files", "{}")
        turn.toolResult("call_1", "list_files", "a.txt")
        // 被抢占的那个：走主循环同一条补偿路径
        val skipText = AiMainLoopPure.supersededSkipResult("delete_file")
        AiMainLoopPure.emitSupersededSkipPair(
            turn, "call_2", "delete_file", """{"file":"a.txt"}""", skipText,
        )
        turn.finish(TurnEndReason.INTERRUPTED)

        // ① 成对性：孤儿检测必须为空（这是 1c 不变式的可观测面）
        assertTrue(
            "经补偿函数补记后事件流不得留孤儿",
            store.orphanToolCalls().isEmpty(),
        )
        // ② 顺序与内容：断言**落盘事实**（JSONL 原文重建）—— call 行 seq 严格小于
        //    同 callId 的 result 行，result 内容与回填给模型的 results[idx] 同源。
        val persisted = SessionLog(file).parse(file.readText(Charsets.UTF_8))
        val callRec = persisted.filter { it.event is ToolCall && it.event.callId == "call_2" }.single()
        val resultRec = persisted.filter { it.event is ToolResult && it.event.callId == "call_2" }.single()
        assertTrue(
            "call(${callRec.seq}) 必须先于 result(${resultRec.seq}) 落盘",
            callRec.seq < resultRec.seq,
        )
        val result = resultRec.event as ToolResult
        assertEquals("result 内容必须与回填给模型的 results[idx] 同源", skipText, result.content)
        assertEquals("delete_file", result.name)
    }

    @Test
    fun `只落 call 不落 result 事件流留孤儿（护栏存在的原因）`() {
        val store = newStore()
        val turn = beginTurn(store)
        turn.userMessage("装个应用")
        // 模拟"删掉了补偿函数里的 toolResult 行"或"删掉了调用点"之后的世界：
        // 模型宣布了调用（call 已落盘），但没有 result —— 孤儿出现。
        turn.toolCall("call_1", "install_phone_app", """{"app":"foo"}""")
        turn.finish(TurnEndReason.INTERRUPTED)

        val orphans = store.orphanToolCalls()
        assertEquals("漏补 result 必须能被孤儿检测抓到", 1, orphans.size)
        assertEquals("install_phone_app", orphans[0].name)
    }

    @Test
    fun `null 句柄不炸（与主循环 agentTurn 可空语义一致）`() {
        // 并行/串行路径里 agentTurn 均可空（agentTurn?.）；补偿函数必须保持这一语义
        AiMainLoopPure.emitSupersededSkipPair(null, "call_x", "read_files", "{}", "irrelevant")
    }

    // ═══════════ 2. 字面量与调用点契约（源码断言，删一点就红）═══════════

    @Test
    fun `合成结果文案单一来源且锁定模型可见文本`() {
        // 主循环 results[idx] 与事件流 toolResult 共用这一字符串（历史两处手写，改一漏一）。
        // 同时它是**模型可见文本**：任何改动都等于改提示词行为，必须显式更新本断言。
        assertEquals(
            "任务已中止，未执行：'save_code_file'",
            AiMainLoopPure.supersededSkipResult("save_code_file"),
        )
    }

    @Test
    fun `主循环不得再手写合成文案字面量（防复活）`() {
        // Step 4 拆文件后主循环体可能散在多个文件 —— 断言升级为全 main 源集：
        // AiMainLoopPure.kt 恰好 1 处（唯一来源），其余文件 0 处。
        val pure = codeOnly(pureFile().readText(Charsets.UTF_8))
        // 口径 = domain 包（主循环地盘）除 Pure 外全部文件。 ApprovalGate.kt 也有一处
        // 同文案字面量（审批拒绝路径，先于本护栏存在、语义独立），不属于"主循环复活"，
        // 故不能扫全仓 —— 那会把既有事实误判成漂移（2026-12-13 升级扫描口径时实测抓到）。
        val rest = mainSources()
            .filter { it.name != "AiMainLoopPure.kt" && it.parentFile.name == "domain" }
            .joinToString("\n") { codeOnly(it.readText(Charsets.UTF_8)) }
        assertEquals(
            "AiMainLoopPure.supersededSkipResult 丢失或翻倍",
            1,
            occurrences(pure, "任务已中止，未执行："),
        )
        assertEquals(
            "「任务已中止」字面量在 domain 包（Pure 之外）出现 = 字面量复活，" +
                "两条超代路径将再度各说各话",
            0,
            occurrences(rest, "任务已中止，未执行："),
        )
    }

    @Test
    fun `两条超代路径各恰好调用一次补偿函数（删调用点必红）`() {
        // Step 4 后调用点可能随主循环搬到 runner 文件 —— 扫全 main 源集
        val src = mainSources().joinToString("\n") { codeOnly(it.readText(Charsets.UTF_8)) }
        assertEquals(
            "并行池 onSkipped + 串行泳道 H1 检查点两条路径都必须走补偿函数；" +
                "少了 = 该路径被抢占时事件流对不上账（历史事故形态），多了 = 补了两次",
            2,
            occurrences(src, "AiMainLoopPure.emitSupersededSkipPair("),
        )
        // results[idx] 必须经单一来源赋值（不许绕开函数另写字符串再传进来）
        assertEquals(
            "results[idx] 的超代赋值必须经 supersededSkipResult 单一来源",
            2,
            occurrences(src, "AiMainLoopPure.supersededSkipResult("),
        )
    }

    @Test
    fun `补偿函数体必须同时包含 call 与 result 两行（删 result 行必红）`() {
        val pure = codeOnly(
            File(findSourceSet(), "java/com/rokidlab/phone/domain/AiMainLoopPure.kt")
                .readText(Charsets.UTF_8),
        )
        val start = pure.indexOf("fun emitSupersededSkipPair(")
        assertTrue("补偿函数声明消失", start >= 0)
        val body = pure.substring(start, pure.indexOf("\n    }", start))
        assertTrue(
            "补偿函数丢了 toolCall 行 —— 被抢占的调用在事件流里彻底消失（比漏 result 更糟）",
            body.contains("agentTurn?.toolCall("),
        )
        assertTrue(
            "补偿函数丢了 toolResult 行 —— 事件流必然留孤儿（行为断言会红，本条是源码层兜底）",
            body.contains("agentTurn?.toolResult("),
        )
    }

    // ═══════════ 3. 高危路径契约（2026-12-13，逐行复核 §四定的三条拆分红线）═══════════
    // 这三条此前只写在 facade-delegation-linereview 报告里，没有任何护栏 ——
    // Step 3/4 拆文件时动了它们，编译绿、单测绿、行为却变（抢占漏发事件 /
    // pickedToolHistory 各持一份 / 上个用户的画面注入本次对话）。
    // 钉住形态本身：有意改变必须显式更新本基线并在 commit 里写明理由。

    /** 护栏 ①：isSuperseded 闭包必须**实时**读代际，不得拍平成快照。 */
    @Test
    fun `isSuperseded 闭包保持实时读代际（拍平即红）`() {
        val src = allMainCode()
        // 形态锚：必须是"每次调用重算的 lambda"，不是求好一次的 Boolean
        val start = src.indexOf("val isSuperseded: () -> Boolean = {")
        assertTrue(
            "isSuperseded 不再是 lambda 形态（被拍平成快照 Boolean？）——" +
                "抢占判定会拿到陈旧代际，抢占后漏发工具结果事件（2026-12-10 同类真机事故形态）",
            start >= 0,
        )
        val body = braceClosedBody(src, start)
        // 闭包体必须直接读类字段 aiGenSeq（实时），并保留 link==null 判定（2026-12-10
        // 真机事故修：链路重建不误判 superseded）
        assertTrue("闭包体丢失 aiGenSeq 实时读", body.contains("generation != aiGenSeq"))
        assertTrue(
            "闭包体丢失链路消失判定（session.cxrLink == null）——那是 2026-12-10 真机事故的修复本体",
            body.contains("session.cxrLink == null"),
        )
    }

    /** 护栏 ②：pickedToolHistory 必须**全仓单声明、无影子副本**（跨 prepare/loop/入口共享同一实例）。 */
    @Test
    fun `pickedToolHistory 单声明无影子副本且四处共享点仍在`() {
        val src = allMainCode()
        assertEquals(
            "pickedToolHistory 的 `val` 声明必须恰好 1 处（出现第 2 处 = 有人造了影子副本，" +
                "冻结语义/会话重置将各说各话）",
            1,
            occurrences(src, "val pickedToolHistory"),
        )
        // 三个已知共享点：写（rememberPickedTools 带上限追加）/ 读（residentNames 派生驻留面）/
        // 会话切换清空（syncPickedHistorySession）——各自函数体内仍直接引用该字段
        val remember = bodyOfFun(src, "fun rememberPickedTools(")
        assertTrue("rememberPickedTools 丢失对 pickedToolHistory 的写入", remember.contains("pickedToolHistory"))
        val resident = bodyOfFun(src, "fun residentNames(")
        assertTrue("residentNames 丢失对 pickedToolHistory 的读取", resident.contains("pickedToolHistory"))
        val sync = bodyOfFun(src, "fun syncPickedHistorySession(")
        assertTrue(
            "syncPickedHistorySession 丢失 pickedToolHistory.clear()（换会话不清 = 新会话继承旧工具面）",
            sync.contains("pickedToolHistory.clear()"),
        )
        // 主循环内的两个直接使用点：expand_domain 当场扩面 + 冻结面装配读
        assertTrue(
            "expand_domain 当场扩面的 pickedToolHistory.addAll 消失",
            src.contains("pickedToolHistory.addAll(markers)"),
        )
    }

    /** 护栏 ③：ThreadLocal 回传的线程拓扑三锚点，少一个 = 跨任务串话重现。 */
    @Test
    fun `ThreadLocal 线程拓扑三锚点齐全（并行专属线程 串行纪律 finally 兜底）`() {
        val src = allMainCode()
        // ① 并行泳道：每条泳道一根专属单线程（写入与读取同线程的 ThreadLocal 前提）
        assertTrue(
            "launchDedicatedLane(\"ai-turn-worker- 消失 —— 并行工具若回到 IO 池线程，" +
                "ThreadLocal 取不到产出且残留泄漏（上个用户的画面注入本次对话，2026-10-06 事故形态）",
            src.contains("launchDedicatedLane(\"ai-turn-worker-"),
        )
        // ② 串行泳道：副作用工具仍在生成线程上按序串行
        assertTrue(
            "serialIdx.forEach 消失 —— 副作用工具的串行纪律与 H1 代际检查点失去宿主",
            src.contains("serialIdx.forEach"),
        )
        // ③ finally 残留兜底：五个 clear 必须都在（capture_screen 走串行泳道的教训，
        //    兜底不能只挂泳道 launcher）
        listOf(
            "VisionToolProvider.clearPendingImage()",
            "ReadOnlySubagent.clearPendingUserText()",
            "ReadOnlySubagent.clearPendingGroupScope()",
            "WriteSubagent.clearSubStepSink()",
            "WriteSubagent.clearPendingGroupScope()",
            "ProducedFileSink.clear()",
        ).forEach { anchor ->
            assertTrue(
                "残留清理锚点丢失：$anchor（池线程复用后，后来者会拿到上一个任务的产出）",
                src.contains(anchor),
            )
        }
    }

    // ═══════════ 惯例辅助（与 AiMainLoopContractTest 同款）═══════════

    private val ANCHOR =
        "src/main/java/com/rokidlab/phone/domain/AiConversationService.kt"

    /** 单测工作目录可能是模块目录，也可能是仓库根 —— 与 AiMainLoopContractTest 同一套向上定位策略。 */
    private fun findSourceSet(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, ANCHOR).isFile) return File(dir, "src/main")
            if (File(dir, "phone-app/$ANCHOR").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $ANCHOR from ${System.getProperty("user.dir") ?: "."}")
    }

    private fun serviceSource(): File = File(findSourceSet(), ANCHOR.removePrefix("src/main/"))

    /**
     * Step 4 物理拆文件（2026-12-13）：主循环体散到 domain 包多个文件后，
     * 高危护栏必须扫**全 main 源集**，否则"代码搬走了护栏就瞎"。
     * 口径与 [AiMainLoopContractTest.mainSources] 一致（跨文件搬家总数不变）。
     */
    private fun mainSources(): List<File> =
        findSourceSet().walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun pureFile(): File =
        File(findSourceSet(), "java/com/rokidlab/phone/domain/AiMainLoopPure.kt")

    /** 全 main 源集剔注释聚合（护栏 3 组用的形态锚点都在代码行上） */
    private fun allMainCode(): String =
        mainSources().joinToString("\n") { codeOnly(it.readText(Charsets.UTF_8)) }

    private fun occurrences(src: String, mark: String): Int =
        Regex(Regex.escape(mark)).findAll(src).count()

    /** 从 `fun 名字(` 声明起，按花括号配平取出完整函数体（字符串模板内的 `${}` 恰好成对，不影响配平）。 */
    private fun bodyOfFun(src: String, declMark: String): String =
        braceClosedBody(src, src.indexOf(declMark))

    private fun braceClosedBody(src: String, startIdx: Int): String {
        assertTrue("声明/锚点未找到 @ $startIdx", startIdx >= 0)
        val open = src.indexOf('{', startIdx)
        assertTrue("声明后找不到函数体开括号", open >= 0)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(startIdx, i + 1)
                }
            }
            i++
        }
        error("braces unbalanced after index $startIdx")
    }

    /**
     * 剔除 `//` 行注释后再做计数/包含检查。
     *
     * 为什么必须有这一步（2026-12-13 变异验证的真实教训）：把调用点注释掉
     * `// MUTATION-B: AiMainLoopPure.emitSupersededSkipPair(...)` 后，
     * 含注释的原文计数仍是 2 ⇒ 契约测试假绿。护栏检查的是**代码**，不是注释。
     * （只处理行注释：本文件契约所锚的源码无块注释包裹的调用点；引号内的 `//`
     * （URL 等）按字符串状态机跳过，不误伤。）
     */
    private fun codeOnly(src: String): String = src.lines().joinToString("\n") { line ->
        var inStr = false
        var i = 0
        while (i < line.length - 1) {
            val c = line[i]
            if (c == '"') inStr = !inStr
            if (!inStr && c == '/' && line[i + 1] == '/') return@joinToString line.substring(0, i)
            i++
        }
        line
    }
}
