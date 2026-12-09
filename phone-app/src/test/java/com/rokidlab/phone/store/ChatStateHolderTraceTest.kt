package com.rokidlab.phone.store

import com.rokidlab.phone.ai.AgentStep
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「过程」落点回归 —— 一轮的过程必须只落在**一条**消息上。
 *
 * 背景（2026-09-20 真机 bug，症状「图片已经显示出来了，过程里还在思考」）：
 * [ChatStateHolder] 原先用「列表末尾那条非用户非状态消息」定位过程消息，**位置不是身份** ——
 * 一轮进行中只要**别的**消息被追加，"末尾"就换人，于是同一个 `tool:<call_id>` 的 RUNNING
 * 留在旧气泡、OK/FAILED 写进新气泡；[AgentStep] 的「同 key 覆盖」只在单条消息内生效，
 * 覆盖随即失效，旧气泡永久转圈（收尾时也只结清末尾那条，救不回来）。
 *
 * 真机上有**多条互相独立**的插入路径，跟"调用了哪个工具"无关：
 *  1. `show_image` 的图片气泡（[ChatStateHolder.addImage]）；
 *  2. 任何 [ChatStateHolder.add] / [ChatStateHolder.updateLastStatus] 落地的新消息
 *     （拍照答题的状态行原先走这条路，2026-10-10 已改走过程面板，但**别的**入口
 *     仍可能在任何时刻插消息 —— 所以这条不变式必须继续钉住）。
 *
 * 现在落点由 `ChatStateHolder` 内部的 `traceAnchorId` 锚定，本类就是钉住它：
 * 任何"轮中途插一条消息"的写法都不该再把过程劈开。
 *
 * 可测性：`testOptions.unitTests.isReturnDefaultValues = true` ⇒ `Looper.myLooper()` 与
 * `getMainLooper()` 都返回 null，`runOnMain` 走内联分支；`appContext` 为 null ⇒ 所有落盘
 * 静默跳过。因此本类可以直接驱动单例（**不动设备、不碰文件**）。
 */
class ChatStateHolderTraceTest {

    private val messages get() = ChatStateHolder.messages

    @Before
    fun setUp() {
        messages.clear()
        ChatStateHolder.finishTrace(failed = true) // 释放可能残留的锚点
    }

    @After
    fun tearDown() {
        messages.clear()
        ChatStateHolder.finishTrace(failed = true)
    }

    /** 拍照流程 / OCR 下载百分比走的那条：末尾不是状态气泡时会**新增**一条 */
    @Test
    fun `轮中途插入状态气泡不会把过程劈成两条消息`() {
        ChatStateHolder.add(isUser = true, content = "帮我看看这道题")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))

        ChatStateHolder.updateLastStatus("正在识别…") // ← 插入一条状态气泡

        ChatStateHolder.upsertTrace(think(0, AgentStep.State.OK)) // ← 同 key 的终态

        val carriers = messages.filter { it.trace.isNotEmpty() }
        assertEquals("过程只应落在一条消息上", 1, carriers.size)
        assertEquals("同 key 覆盖：RUNNING 应被 OK 替换，不是追加", 1, carriers[0].trace.size)
        assertEquals(AgentStep.State.OK, carriers[0].trace[0].state)
        assertTrue("收尾后不该再有进行中的步骤", carriers[0].trace.none { it.state == AgentStep.State.RUNNING })
    }

    /** `show_image` 的图片气泡：过程不被劈开，且图片与过程落在同一条上 */
    @Test
    fun `轮中途显示图片不会把过程劈开`() {
        ChatStateHolder.add(isUser = true, content = "给我找张小狗的图")
        ChatStateHolder.upsertTrace(toolStep("call_1", "baidu_image_search", AgentStep.State.RUNNING))

        ChatStateHolder.addImage(
            isUser = false,
            imageUrl = "https://img.example/x.jpg",
            caption = "找了一张小狗的图",
        )

        ChatStateHolder.upsertTrace(
            toolStep("call_1", "baidu_image_search", AgentStep.State.OK, result = "{\"code\":200}"),
        )
        ChatStateHolder.upsertTrace(think(1, AgentStep.State.RUNNING))
        ChatStateHolder.finishTrace()

        val carriers = messages.filter { it.trace.isNotEmpty() }
        assertEquals("过程只应落在一条消息上", 1, carriers.size)
        assertEquals("图片应该和过程在同一条上", "https://img.example/x.jpg", carriers[0].imageUrl)
        assertEquals(2, carriers[0].trace.size)
        assertTrue("收尾后不该再有进行中的步骤", carriers[0].trace.none { it.state == AgentStep.State.RUNNING })
    }

    /** 收尾**只**结清本轮 —— 历史消息里的残留不该被顺手改绿（那是要查的线索，不是要抹的症状） */
    @Test
    fun `收尾只结清本轮不碰历史消息`() {
        messages.add(
            ChatMsg(
                id = 1L,
                isUser = false,
                content = "旧回复",
                time = "10:00",
                isStatus = false,
                trace = listOf(think(0, AgentStep.State.RUNNING)),
            ),
        )

        ChatStateHolder.add(isUser = true, content = "新问题")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))
        ChatStateHolder.finishTrace()

        assertEquals(
            "历史消息里的残留应原样保留",
            AgentStep.State.RUNNING,
            messages[0].trace[0].state,
        )
        assertEquals("本轮的过程应被结清", AgentStep.State.OK, messages.last().trace[0].state)
    }

    /** 收尾释放锚点：下一轮的过程必须落到新气泡上，不能写进上一轮的回复 */
    @Test
    fun `收尾后新一轮的过程不会写进上一条回复`() {
        ChatStateHolder.add(isUser = true, content = "一")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))
        ChatStateHolder.finalizeTraceReply("第一条回复")
        ChatStateHolder.finishTrace()

        ChatStateHolder.add(isUser = true, content = "二")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))

        val carriers = messages.filter { it.trace.isNotEmpty() }
        assertEquals("两轮应各有一条过程消息", 2, carriers.size)
        assertEquals(1, carriers[0].trace.size)
        assertEquals(AgentStep.State.OK, carriers[0].trace[0].state)
        assertEquals(1, carriers[1].trace.size)
        assertEquals(AgentStep.State.RUNNING, carriers[1].trace[0].state)
        // 2026-12-08 落点统一：正文另起独立气泡，不再并进过程消息
        val replies = messages.filter { !it.isUser && !it.isStatus && it.trace.isEmpty() }
        assertEquals("第一轮正文应独立成条", 1, replies.size)
        assertEquals("第一条回复", replies[0].content)
        assertTrue("正文气泡不带过程", replies[0].trace.isEmpty())
    }

    /** 打字路径的回复落点：锚点优先，状态气泡插在中间也不能把正文写进别的消息 */
    @Test
    fun `状态气泡插在中间时回复仍落回本轮那条消息`() {
        ChatStateHolder.add(isUser = true, content = "讲个笑话")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))
        ChatStateHolder.updateLastStatus("正在生成…")

        ChatStateHolder.finalizeLastAi("从前有只猫", usage = null, turn = 7)
        ChatStateHolder.finishTrace()

        val carriers = messages.filter { it.trace.isNotEmpty() }
        assertEquals(1, carriers.size)
        assertEquals(AgentStep.State.OK, carriers[0].trace[0].state)
        // 2026-12-08 落点统一：正文另起独立气泡，状态气泡插在中间也不影响落点
        val replies = messages.filter { !it.isUser && !it.isStatus && it.trace.isEmpty() }
        assertEquals("正文应独立成条，不进过程卡也不进状态气泡", 1, replies.size)
        assertEquals("从前有只猫", replies[0].content)
        assertEquals("轮号跟着正文气泡走", 7, replies[0].turn)
        // 用户气泡 + 过程消息 + 状态气泡 + 独立正文气泡
        assertEquals(4, messages.size)
    }

    /** 换会话要把锚点作废：否则新会话里同 id 的消息会被误认成本轮的过程消息 */
    @Test
    fun `换会话后旧锚点不再指向新会话的同 id 消息`() {
        ChatStateHolder.add(isUser = true, content = "问题")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))
        val anchorId = messages.last().id

        ChatStateHolder.newSession() // 内部会 forgetTraceAnchor + 清空列表
        // 新会话里造一条 id 恰好等于旧锚点的消息（id 从 1 重新开始，这在真机上会出现）
        messages.add(ChatMsg(id = anchorId, isUser = false, content = "别的会话的回复", time = "11:00"))

        ChatStateHolder.upsertTrace(think(1, AgentStep.State.RUNNING))

        assertEquals("不该写进别人的消息", emptyList<AgentStep>(), messages[0].trace)
        assertEquals("应为本轮另起一条过程消息", 1, messages.last().trace.size)
    }

    // ===== 跨轮动作（手动运行程序，2026-10-10） =====

    /**
     * 手动运行程序**不属于任何一轮**：它的过程不该占住本轮锚点。
     *
     * 若它占了锚点，紧接着那一轮 AI 的思考/工具步骤会全部并进那张运行过程卡 ——
     * 用户看到"我自己手动跑的程序"里混着"AI 刚才想了什么"。
     */
    @Test
    fun `跨轮动作的过程不占本轮锚点`() {
        ChatStateHolder.addRunCard("run_1", "PYTHON")
        val runCarriers = messages.filter { m -> m.trace.any { it.key == "run:run_1" } }
        assertEquals(1, runCarriers.size)

        // 紧接着的一轮对话
        ChatStateHolder.add(isUser = true, content = "帮我改一下")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))

        val thinkCarriers = messages.filter { m -> m.trace.any { it.kind == AgentStep.Kind.THINKING } }
        assertEquals("本轮过程必须另起一条，不能并进运行卡", 1, thinkCarriers.size)
        assertTrue(
            "运行卡里不该混进本轮的思考",
            runCarriers[0].trace.none { it.kind == AgentStep.Kind.THINKING },
        )
    }

    /** 同一次运行的"开始"与"结束"必须落在同一条过程消息上（同 key 覆盖），否则会留一颗永久转圈的点 */
    @Test
    fun `同一次运行的开始与结束落在同一条过程消息上`() {
        ChatStateHolder.addRunCard("run_2", "PYTHON")
        assertEquals(AgentStep.State.RUNNING, firstStep("run:run_2").state)

        ChatStateHolder.finishRunCard("run_2", output = "hello", tail = "退出码 0")

        val carriers = messages.filter { m -> m.trace.any { it.key == "run:run_2" } }
        assertEquals(1, carriers.size)
        assertEquals(1, carriers[0].trace.size)
        assertEquals(AgentStep.State.OK, carriers[0].trace[0].state)
        assertTrue("收尾信息要能看见", carriers[0].trace[0].detail.contains("退出码 0"))
    }

    // ===== 成本行的归属（2026-10-10） =====

    /**
     * 成本行挂「过程」而不是正文气泡。
     *
     * 真机症状（用户反馈："你把 token 显示那些放到输出气泡里了"）：正文是**流式**先落地的
     * （[ChatStateHolder.appendAiDelta]），收尾才拿得到 usage；收尾若把 usage 补到正文气泡上，
     * 过程卡永远拿不到成本行，而正文气泡会凭空多出一行 token —— 那一行的设计本意只是
     * "没有过程卡的纯闲聊"的兜底出口（见 ChatBubble 的 InlineCostText）。
     */
    @Test
    fun `收尾的成本行落在过程消息上而不是正文气泡`() {
        ChatStateHolder.add(isUser = true, content = "生成一个 HTML 项目")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))
        ChatStateHolder.appendAiDelta("好的，我") // ← 流式正文气泡先出现
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.OK))

        ChatStateHolder.finalizeLastAi(
            fullContent = "好的，我已经生成好了",
            usage = MsgUsage(inputTokens = 1200, outputTokens = 900, modelCalls = 1, elapsedMs = 1234L),
            turn = 1,
        )

        val traceMsg = messages.first { it.trace.isNotEmpty() }
        val replyMsg = messages.last()
        assertTrue("正文应另起一条气泡，而不是并进过程消息", replyMsg.id != traceMsg.id)
        assertEquals("成本行必须挂在过程消息上", 1200, traceMsg.usage?.inputTokens)
        assertEquals("正文气泡不该带成本行（气泡内那行只是纯闲聊的兜底出口）", null, replyMsg.usage)
    }

    // ===== 过程卡片的可视步骤（2026-10-10） =====

    /**
     * 文件操作步骤**不会被后置的命令步骤挤出可视区**。
     *
     * 真机症状（用户反馈："文件操作的过程也看不到了"）：一轮 36 步里 `保存代码文件` 集中在前段，
     * 收尾阶段一堆 `运行命令` 排在最后；旧实现 `takeLast(6)` 只留最后 6 条 ⇒
     * 用户看到的全是跑命令，文件操作凭空消失。
     */
    @Test
    fun `文件操作步骤不会被后置的命令步骤挤出可视区`() {
        val steps = listOf(saveStep("call_0")) + (1..8).map { cmdStep("call_$it") }

        val shown = visibleTraceSteps(steps)

        assertTrue("文件操作必须始终可见", shown.any { it.key == "tool:call_0" })
        assertEquals("最近 6 条 + 那条文件操作", 7, shown.size)
        assertEquals("必须保持发生顺序，不重排", "tool:call_0", shown.first().key)
    }

    /** 步骤数没超预算时原样返回（别顺手把"本来就没被挤"的正常情况改掉） */
    @Test
    fun `步骤不超过预算时原样返回`() {
        val steps = (1..6).map { cmdStep("call_$it") }
        assertEquals(steps, visibleTraceSteps(steps))
    }

    /** 点开「看全部」后必须给出完整序列 —— 否则那行折叠提示就是个死胡同（用户反馈的问题） */
    @Test
    fun `展开全部时返回完整步骤序列`() {
        val steps = listOf(saveStep("call_0")) + (1..8).map { cmdStep("call_$it") }
        assertEquals(steps, visibleTraceSteps(steps, showAll = true))
    }

    // ===== 过程卡三层拆分（2026-12-08）：run_code 内层调用 → 渲染行 =====

    /**
     * 真机症状（用户 2026-12-08："这个过程看上去乱七八糟"）：
     * 一轮里跑了 30 次工具调用（读文件 / 打补丁 / 跑 shell），全在 `run_code` 的 JS 程序内
     * 嵌套发生，界面上只有一条「运行程序 204ms」。修复后要求：**写文件各自成行**
     * （带产物芯片才能挂「恢复」），**连读的只读调用折叠成一行摘要**。
     */
    @Test
    fun `run_code 内层调用按动作拆行 只读折叠成一行`() {
        val steps = listOf(
            runCodeStep("call_rc", AgentStep.State.OK, result = "done"),
            subWrite("call_rc", "s1", "app.json"),
            subWrite("call_rc", "s2", "AGENTS.md"),
            subWrite("call_rc", "s3", "pages/index/index.ink"),
            subRead("call_rc", "s4", "a.kt"),
            subRead("call_rc", "s5", "b.kt"),
        )

        val rows = traceRows(steps)

        // 外层「运行程序」不该再出现：它只是承载这些调用的容器，留着就是那个黑盒
        assertEquals("三个写 + 一个只读摘要行", 4, rows.size)
        assertEquals(
            "写文件必须各自成行（顺序即派发顺序）",
            listOf(
                AgentStep.runSubKey("call_rc", "s1"),
                AgentStep.runSubKey("call_rc", "s2"),
                AgentStep.runSubKey("call_rc", "s3"),
            ),
            rows.take(3).map { (it as TraceRow.Single).step.key },
        )
        val group = rows[3]
        assertTrue("只读调用应折叠成摘要行", group is TraceRow.Group)
        assertEquals(2, (group as TraceRow.Group).items.size)
    }

    /** 程序**本身**挂了（JS 语法错 / 超时）子行讲不出来 ⇒ 外层行必须保留 */
    @Test
    fun `run_code 自身失败时保留外层行`() {
        val steps = listOf(
            runCodeStep("call_rc", AgentStep.State.FAILED, result = "工具执行失败：SyntaxError"),
            subRead("call_rc", "s1", "a.kt"),
        )

        val rows = traceRows(steps)

        assertEquals(2, rows.size)
        assertEquals("tool:call_rc", (rows[0] as TraceRow.Single).step.key)
    }

    /**
     * 失败的内层调用**不能**被摘要组吞掉 —— 否则用户看不到"是哪一步挂了"，
     * 也就没有从那一行修复/重试的落点（agentic-ux 对 v0/Factory 的共同批评）。
     */
    @Test
    fun `失败的内层调用不进摘要组`() {
        val steps = listOf(
            runCodeStep("call_rc", AgentStep.State.OK, result = "done"),
            subRead("call_rc", "s1", "a.kt"),
            AgentStep.runSub(
                outerCallId = "call_rc",
                subCallId = "s2",
                name = "push_app",
                state = AgentStep.State.FAILED,
                argsRaw = "{}",
                result = "工具执行失败：眼镜未连接",
            ),
            subRead("call_rc", "s3", "b.kt"),
        )

        val rows = traceRows(steps)

        assertEquals("摘要组 + 那条失败", 2, rows.size)
        assertTrue(rows[0] is TraceRow.Group)
        assertEquals(2, (rows[0] as TraceRow.Group).items.size)
        assertEquals(AgentStep.State.FAILED, (rows[1] as TraceRow.Single).step.state)
    }

    /** "看全部"是逃生口：点开后不做组内折叠，逐条显示 */
    @Test
    fun `看全部时不折叠只读组`() {
        val steps = listOf(
            runCodeStep("call_rc", AgentStep.State.OK, result = "done"),
            subRead("call_rc", "s1", "a.kt"),
            subRead("call_rc", "s2", "b.kt"),
        )

        val rows = traceRows(steps, showAll = true)

        assertEquals(2, rows.size)
        assertTrue("全部应是独立行", rows.all { it is TraceRow.Single })
    }

    /**
     * 程序只派发一两个调用是常见形态（改个名 / 查一次天气）。
     * 此时**不该**折成「读取 1 个文件」—— 摘要把文件名藏了起来，比那一行本身信息更少。
     * ⇒ 要折叠的项 ≤1 时逐行显示。
     */
    @Test
    fun `只有一个只读调用时不做摘要`() {
        val steps = listOf(
            runCodeStep("call_rc", AgentStep.State.OK, result = "done"),
            subRead("call_rc", "s1", "a.kt"),
        )

        val rows = traceRows(steps)

        assertEquals(1, rows.size)
        val only = rows[0] as TraceRow.Single
        assertEquals(AgentStep.State.OK, only.step.state)
        // 只读产物的 detail 恒为空（文件内容点芯片看），文件名由产物承载
        assertTrue("应保留文件名", only.step.artifacts.any { it.path.contains("a.kt") })
    }

    /**
     * 「详情」判据：**已完成**的框架行为是历史（授权留痕 / 重试记录），收进详情；
     * **进行中**的框架行为是新闻（"正在第 2 次重试"），必须留在主视图 ——
     * 否则主视图只剩一个转圈点，用户不知道它在等什么。
     */
    @Test
    fun `已完成的框架步骤进详情 进行中的留在主视图`() {
        val done = AgentStep.framework("已获你确认：run_shell", id = "auth_1", state = AgentStep.State.OK)
        val running = AgentStep.framework(
            "run_shell 失败，正在第 2 次重试",
            id = "retry_1",
            state = AgentStep.State.RUNNING,
        )

        assertTrue(traceRows(listOf(done)).single().isDetailOnly())
        assertFalse(traceRows(listOf(running)).single().isDetailOnly())
    }

    /**
     * 内层步骤靠 key 前缀表达父子归属（零落盘迁移）。这里钉住反解：
     * 只认 `ptc:` 前缀，普通工具键 / 思考键 / 缺冒号的畸形键都不能误判成内层步骤。
     */
    @Test
    fun `内层步骤键能反解父调用且不误伤普通键`() {
        assertEquals("call_rc", AgentStep.runSubParentOf(AgentStep.runSubKey("call_rc", "sub-1")))
        assertEquals(null, AgentStep.runSubParentOf("tool:call_1"))
        assertEquals(null, AgentStep.runSubParentOf("think:0"))
        assertEquals(null, AgentStep.runSubParentOf("sub:call_1:2:read"))
        assertEquals(null, AgentStep.runSubParentOf(AgentStep.RUN_SUB_KEY_PREFIX + "nocolon"))
    }

    /**
     * 父行与子行之间可能插进框架步骤（授权留痕 / 代码生成进度 / 计划更新）。
     * 隐藏外层黑盒的判断必须看**全表有没有子行**，不能看"下一条是不是子行" ——
     * 否则恰恰在这些轮次里黑盒会重新冒出来（最难复现的那类 bug）。
     */
    @Test
    fun `外层与子行之间插入框架步骤时仍隐藏外层`() {
        val steps = listOf(
            runCodeStep("call_rc", AgentStep.State.OK, result = "done"),
            AgentStep.framework("已获你确认：apply_patch", id = "auth_1", state = AgentStep.State.OK),
            subWrite("call_rc", "s1", "a.kt"),
            subRead("call_rc", "s2", "b.kt"),
        )

        val rows = traceRows(steps)

        assertTrue(
            "外层「运行程序」不该出现",
            rows.none { it is TraceRow.Single && it.step.key == "tool:call_rc" },
        )
        // 框架步骤自身不在主视图（它 isDetailOnly），但仍要在 rows 里留给详情抽屉
        assertTrue(rows.any { it is TraceRow.Single && it.step.key == "fw:auth_1" })
        assertTrue(rows.any { it is TraceRow.Single && it.step.artifacts.any { a -> a.path.contains("a.kt") } })
    }

    // ===== 2026-12-01 回归：快路回复不得并进上一轮的正文气泡 =====

    /**
     * 真机事故（2026-12-01）：turn1「查看我的当前位置」工具轮正常回复后，
     * turn2「播放西厢」走 QuickActionRouter 直办快路（无锚点、无流式），
     * finalizeLastAi 的兜底循环"从末尾找非用户非状态消息"命中了 turn1 的正文气泡，
     * 新回复被 `\n\n` 追加进去、turn 还被覆盖成 2 —— 用户看到两条回复挤在一个气泡里。
     * 修复：收尾候选必须属于本轮（[ChatStateHolder] belongsToCurrentTurn）。
     */
    @Test
    fun `快路回复不得并进上一轮的正文气泡`() {
        // turn 1：工具轮（锚点 + 流式正文 + 正常收尾清锚点）
        ChatStateHolder.add(isUser = true, content = "查看我的当前位置")
        ChatStateHolder.upsertTrace(toolStep("call_1", "get_location", AgentStep.State.OK))
        ChatStateHolder.appendAiDelta("你现在在陕西省西安市新城区。")
        ChatStateHolder.finalizeLastAi("你现在在陕西省西安市新城区。", turn = 1)
        ChatStateHolder.finishTrace()

        val turn1 = messages.first { !it.isUser && it.content.contains("陕西省") }
        assertEquals(1, turn1.turn)

        // turn 2：快路直办（无锚点无流式，直接 finalizeLastAi）—— 事故现场
        ChatStateHolder.add(isUser = true, content = "播放西厢")
        ChatStateHolder.finalizeLastAi("已开始播放《西厢》 - 后弦", turn = 2)

        // 上一轮气泡：内容不被追加、轮号不被覆盖
        assertFalse("上一轮回复不得被追加新内容", turn1.content.contains("西厢"))
        assertEquals("上一轮气泡的轮号不得被覆盖", 1, turn1.turn)
        // 本轮回复：独立新气泡、带本轮轮号
        val turn2 = messages.last { !it.isUser && it.content.contains("西厢") }
        assertTrue("本轮回复应是新气泡", turn2.id != turn1.id)
        assertEquals(2, turn2.turn)
    }

    /** 正常流式收尾不受轮次校验影响：流式气泡创建时还没带轮号（turn=null），收尾才补 */
    @Test
    fun `本轮流式气泡收尾仍正常命中`() {
        ChatStateHolder.add(isUser = true, content = "帮我查天气")
        ChatStateHolder.appendAiDelta("好的，今天晴。")
        // 正常收尾：fullContent 与流式已显示的一致 ⇒ preserveOnReplace 原样采用，不追加不新建
        ChatStateHolder.finalizeLastAi("好的，今天晴。", turn = 3)

        val replies = messages.filter { !it.isUser && !it.isStatus }
        assertEquals("流式气泡应被收尾命中，不是新建第二条", 1, replies.size)
        assertEquals("好的，今天晴。", replies[0].content)
        assertEquals(3, replies[0].turn)
    }

    // ===== 2026-12-08 落点统一 + 长换短修复 =====

    /** 眼镜语音/拍照答题那条路径（无流式、直走 finalizeTraceReply）也必须正文独立成条 */
    @Test
    fun `无流式回复也独立成条不再并进过程卡`() {
        ChatStateHolder.add(isUser = true, content = "眼镜语音提问")
        ChatStateHolder.upsertTrace(think(0, AgentStep.State.RUNNING))

        ChatStateHolder.finalizeTraceReply("眼镜收到的回复")

        val carrier = messages.first { it.trace.isNotEmpty() }
        val reply = messages.firstOrNull { !it.isUser && !it.isStatus && it.trace.isEmpty() }
        assertTrue("过程卡不应再背正文", carrier.content.isEmpty())
        assertEquals("眼镜语音/拍照答题应与手机打字同形态", "眼镜收到的回复", reply?.content)
        assertTrue("正文顺序在过程卡之后", messages.indexOf(reply!!) > messages.indexOf(carrier))
    }

    /** 收尾那条比屏幕已显示的短时，不能把用户正在读的内容砍掉 */
    @Test
    fun `收尾内容更短时保留已显示正文不回退`() {
        ChatStateHolder.add(isUser = true, content = "查天气")
        ChatStateHolder.appendAiDelta("北京今天晴，25 度，微风。")

        ChatStateHolder.finalizeLastAi("北京今天晴", turn = 9)

        val reply = messages.first { !it.isUser && !it.isStatus }
        assertEquals("已显示的更长正文必须保留", "北京今天晴，25 度，微风。", reply.content)
    }

    /** 收尾那条更完整（包含已显示的半截）时用完整版补齐，这是正常流式收尾 */
    @Test
    fun `收尾内容更完整时用完整版补齐`() {
        ChatStateHolder.add(isUser = true, content = "查天气")
        ChatStateHolder.appendAiDelta("北京今天晴，")

        ChatStateHolder.finalizeLastAi("北京今天晴，25 度。", turn = 10)

        val reply = messages.first { !it.isUser && !it.isStatus }
        assertEquals("北京今天晴，25 度。", reply.content)
        assertFalse("不应出现重复拼接", reply.content.contains("\n\n"))
    }

    // ===== 构造器 =====

    /** 一条带文件产物的步骤（`保存代码文件` 这类"用户最想知道它动了什么"的步骤） */
    private fun saveStep(callId: String) = AgentStep.tool(
        callId = callId,
        name = "save_code_file",
        state = AgentStep.State.OK,
        argsRaw = "{\"file\":\"index.ink\"}",
        artifacts = listOf(
            AgentStep.Artifact("/mnt/download/demo/index.ink", "index.ink", AgentStep.Action.CREATE),
        ),
    )

    /** 一条不带产物的普通步骤（命令 / 思考这类会把文件操作挤出窗口的"后置步骤"） */
    private fun cmdStep(callId: String) = AgentStep.tool(
        callId = callId,
        name = "run_shell",
        state = AgentStep.State.OK,
        argsRaw = "{\"command\":\"ls\"}",
        result = "退出码 0",
    )

    private fun firstStep(key: String): AgentStep =
        messages.first { m -> m.trace.any { it.key == key } }.trace.first { it.key == key }

    /** 2026-12-04：入口「替上一轮收尾」绝不能碰刚建立的状态行（拍照答题 10-17 坑的回归） */
    @Test
    fun `入口抢占收尾不碰状态行`() {
        ChatStateHolder.add(isUser = true, content = "拍题")
        ChatStateHolder.updateStatusTrace("正在生成答案…")

        ChatStateHolder.finishTrace(failed = true, includeStatus = false)

        val status = messages.last().trace.first { it.key == AgentStep.STATUS_STEP_KEY }
        assertEquals("入口抢占误杀状态行会让那颗转圈点永留", AgentStep.State.RUNNING, status.state)
    }

    /** 2026-12-04：用户叫停后没有 reply 走 finalizeTraceReply，状态行必须在这里落终态 */
    @Test
    fun `用户叫停时状态行必须结清`() {
        ChatStateHolder.add(isUser = true, content = "拍题")
        ChatStateHolder.updateStatusTrace("正在生成答案…")
        assertEquals(AgentStep.State.RUNNING, messages.last().trace.first().state)

        ChatStateHolder.finishTrace(failed = true, includeStatus = true)

        val status = messages.last().trace.first { it.key == AgentStep.STATUS_STEP_KEY }
        assertEquals("叫停后状态行没有别的出口，必须在这里落终态", AgentStep.State.FAILED, status.state)
    }

    private fun think(round: Int, state: AgentStep.State) =
        AgentStep.thinking(round = round, detail = "", state = state)

    private fun toolStep(
        callId: String,
        name: String,
        state: AgentStep.State,
        result: String? = null,
    ) = AgentStep.tool(callId = callId, name = name, state = state, argsRaw = "{}", result = result)

    /** 外层 run_code：参数是 `{code}`，**推不出任何产物路径** —— 正是黑盒的成因 */
    private fun runCodeStep(callId: String, state: AgentStep.State, result: String? = null) =
        AgentStep.tool(
            callId = callId,
            name = "run_code",
            state = state,
            argsRaw = "{\"code\":\"await tools.read_code_file({file:'a.kt'})\"}",
            result = result,
            durationMs = 204L,
        )

    /** 内层写文件（apply_patch → 产物 Action.WRITE，UI 据此给「恢复」入口） */
    private fun subWrite(outer: String, sub: String, path: String) = AgentStep.runSub(
        outerCallId = outer,
        subCallId = sub,
        name = "apply_patch",
        state = AgentStep.State.OK,
        argsRaw = "{\"path\":\"$path\",\"patch\":\"@@ -1 +1\\n-a\\n+b\"}",
        artifactBaseDir = "/base/proj",
    )

    /** 内层读文件（产物 Action.READ ⇒ 折叠进摘要组，不占行） */
    private fun subRead(outer: String, sub: String, file: String) = AgentStep.runSub(
        outerCallId = outer,
        subCallId = sub,
        name = "read_code_file",
        state = AgentStep.State.OK,
        argsRaw = "{\"file\":\"$file\"}",
        artifactBaseDir = "/base/proj",
    )

    // ===== 2026-12-08 一句话口径：过程行默认只显示箭头前的对象句 =====

    @Test
    fun `过程行默认显示对象句 结果原文收进展开区`() {
        val detail = "url: https://example.com/a → 页面标题 · 正文前 200 字 · 一堆链接…"
        assertEquals("url: https://example.com/a", traceHeadline(detail))
    }

    @Test
    fun `无箭头的一句话原样返回 不误伤产物行`() {
        assertEquals("已保存 a.txt（12 行）", traceHeadline("已保存 a.txt（12 行）"))
        assertEquals("读取 3 个文件", traceHeadline("  读取 3 个文件  "))
    }

    @Test
    fun `多箭头只按首个切 结果段整段留给展开`() {
        val detail = "path: a.txt → 写入 12 行 → 校验通过"
        assertEquals("path: a.txt", traceHeadline(detail))
    }

    @Test
    fun `空 detail 返回空串`() {
        assertEquals("", traceHeadline(""))
        assertEquals("", traceHeadline("   "))
    }
}
