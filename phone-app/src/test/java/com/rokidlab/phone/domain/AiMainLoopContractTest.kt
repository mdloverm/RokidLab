package com.rokidlab.phone.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `sendAiTextViaLink` 拆分的结构契约（Step 0，2026-12-05 基线）。
 *
 * 判据不是"代码写得好不好"，而是**拆分只允许搬家，不允许静默裁切**：
 * 编译绿、原单测绿，但某段工具升级/抢占/下行逻辑被切没了，是最危险的失败形态。
 * 本测试钉住三类跨拆分不变量：语义标记总数、宿主类成员 API、入口参数表与控制流锚点。
 *
 * 🔴 计数口径刻意取**整个 main 源集**而非函数体：Step 1/2 会把局部函数搬到新文件、
 * 把阶段体搬成成员方法，函数体切片计数必然下降，那属于合法搬家而不是裁切。
 * 跨文件搬家后总数不变，才是真正的不变量。
 *
 * 若后续正常功能改动增减了某个标记，必须同步更新本基线并在 commit 里写明理由——
 * 基线与代码必须同频，不允许为了让测试变绿而删断言。
 *
 * Step 0 当时的手工快照（仅供人工核对，不作跨拆分断言）：
 * 函数体 2389-5874 共 3486 行、10 个局部 fun、`return@launchAiGeneration` 6 处字面退出
 * + catch 分支共 7 个提前退出点、`for (round in` / 心跳 `while` / `runSummaryPhase` 各 1 处。
 */
class AiMainLoopContractTest {

    /** 全 main 源集原文计数（含注释——注释随代码逐字搬运，整块裁切也会带走注释）。 */
    @Test
    fun `语义标记总数在跨文件拆分后保持不漂移`() {
        val src = mainSources().joinToString("\n") { it.readText(Charsets.UTF_8) }
        MARK_COUNTS.forEach { (mark, expected) ->
            val actual = occurrences(src, mark)
            assertEquals(
                "标记 [$mark] 漂移：基线=$expected 实际=$actual（拆分只允许搬家，不允许丢）",
                expected,
                actual,
            )
        }
    }

    /**
     * 外部调用点零改动的前提：宿主类的**可调用**方法名一个都不能少。
     *
     * 2026-12-13 Step 4 口径升级：物理拆文件后 `prepareAgentTurn` / `runAgentLoop` /
     * `deliverGlassesResult` 不再是"类内成员函数"，而是**同包顶层扩展函数**
     * （`internal fun AiConversationService.xxx(...)`）——宿主类内裸调用照样解析，
     * 外部调用点依然零改动。故集合口径 = 成员函数 ∪ 同包扩展函数，语义比原来更强
     * （同时防"方法搬走后既没留成员、也没建扩展 ⇒ 调用点断链"）。
     */
    @Test
    fun `宿主类成员函数名集合不缩小`() {
        val callable = memberFunctions(serviceSource().readText(Charsets.UTF_8)) +
            extensionFunctions()
        val missing = HOST_MEMBER_FUNS - callable
        assertTrue("宿主类丢失可调用方法（成员与扩展都没有）：$missing", missing.isEmpty())
    }

    /**
     * 主对话的模型配置必须走**有效配置**（分组专属 ?: 全局），不允许直接读全局槽位。
     *
     * 事故原型（2026-12-13 用户实测）：2026-10-19 把分组级模型覆盖整段删掉（"走全局唯一份"），
     * 12-12 多角色一期又把分组模型加回来，但只喂给「角色派活」一条链 —— 主对话仍
     * `session.getAiConfig()`，于是同一份分组配置"派活时生效、自己聊天时不生效"。
     * 那次是**语义漂移**不是编译错误，单测全绿也发现不了，只能用结构契约钉住。
     *
     * 判据：装配点必须且只能有一处 `val cfg = session.getEffectiveChatAiConfig()`，
     * 且该文件里不出现 `session.getAiConfig()`（全局槽位）。下游 8 处消费共用这一个 cfg，
     * 因此钉住这一行等价于钉住"整轮用什么模型"。
     */
    @Test
    fun `主对话模型配置必须走有效配置而不是全局槽位`() {
        val src = sourceContaining("fun AiConversationService.prepareAgentTurn(")
        assertEquals(
            "装配点必须正好一处读有效配置（分组压全局）",
            1,
            occurrences(src, "val cfg = session.getEffectiveChatAiConfig()"),
        )
        assertEquals(
            "装配点不允许再读全局槽位 getAiConfig()（会把分组模型整个盖掉）",
            0,
            occurrences(src, "session.getAiConfig()"),
        )
    }

    /** 入口大量使用位置参数，参数表顺序漂移会静默错位。 */
    @Test
    fun `入口参数表顺序与数量不漂移`() {
        assertEquals(
            "sendAiTextViaLink 参数表被改动",
            EXPECTED_SEND_PARAMS,
            sendParams(serviceSource().readText(Charsets.UTF_8)),
        )
    }

    /**
     * Step 2a 装配段外提的专属契约：28 个装配结果必须逐个抄回闭包局部，
     * 且快路退出只能以 `return null` 交给调用点 `?: return@launchAiGeneration` 承接。
     * 漏抄一个字段 = 编译绿但主循环读到默认值（静默裁切）。
     */
    @Test
    fun `装配段回传字段与调用点抄回一一对应`() {
        val src = serviceSource().readText(Charsets.UTF_8)
        // Step 4：AgentTurnPreparation 与 prepareAgentTurn 已物理搬到 AiTurnPreparation.kt
        val declSrc = sourceContaining("class AgentTurnPreparation(")
        val clsStart = declSrc.indexOf("class AgentTurnPreparation(")
        assertTrue("AgentTurnPreparation 声明消失", clsStart >= 0)
        val clsEnd = declSrc.indexOf("\n    )", clsStart)
        assertTrue("AgentTurnPreparation 结束符消失", clsEnd > clsStart)
        val fields = Regex("""val (\w+):""")
            .findAll(declSrc.substring(clsStart, clsEnd))
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("回传字段数漂移", 28, fields.size)

        val callStart = src.indexOf("val prepared = prepareAgentTurn(")
        assertTrue("prepareAgentTurn 调用点消失", callStart >= 0)
        val callEnd = src.indexOf("val agentSession = com.rokidlab.phone.ai.AgentSessionManager", callStart)
        assertTrue("回传抄回块结束符消失", callEnd > callStart)
        val copied = Regex("""prepared\.(\w+)""")
            .findAll(src.substring(callStart, callEnd))
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("回传字段与抄回点不一致：缺=${fields - copied} 多=${copied - fields}", fields, copied)

        // prepareAgentTurn 是 AiTurnPreparation.kt 的最后一块 ⇒ 函数体到文件末尾
        val fnStart = declSrc.indexOf("fun AiConversationService.prepareAgentTurn(")
        assertTrue("prepareAgentTurn 声明在新文件中消失", fnStart >= 0)
        val body = declSrc.substring(fnStart)
        assertEquals("装配段残留标签 return", 0, occurrences(body, "return@launchAiGeneration"))
        // projectRules() 局部 fun 内也有一条 `if (...) return null`，故只数独立成行的快路退出。
        assertEquals("快路退出必须独立成行返回 null", 1, Regex("""^\s*return null$""", RegexOption.MULTILINE)
            .findAll(body).count())
    }

    /**
     * Step 2b 主循环外提的专属契约：34 个循环状态 var 必须构造时传入、返回后逐个抄回；
     * 34 个只读依赖与构造实参一一对应；两处轮边界退出必须以 exitTurn=true 交给调用点。
     * 漏抄一个状态字段 = 主循环改动在下一轮"消失"（最隐蔽的静默裁切形态）。
     */
    @Test
    fun `主循环状态回传与依赖实参一一对应`() {
        val src = serviceSource().readText(Charsets.UTF_8)
        // Step 4：AgentLoopState/AgentLoopDeps/runAgentLoop 已搬到 AiMainLoopRunner.kt
        val declSrc = sourceContaining("class AgentLoopState(")
        val stStart = declSrc.indexOf("class AgentLoopState(")
        assertTrue("AgentLoopState 声明消失", stStart >= 0)
        val stEnd = declSrc.indexOf("\n    )", stStart)
        val stFields = Regex("""var (\w+):""")
            .findAll(declSrc.substring(stStart, stEnd))
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("循环状态字段数漂移", 35, stFields.size)

        val depStart = declSrc.indexOf("class AgentLoopDeps(")
        assertTrue("AgentLoopDeps 声明消失", depStart >= 0)
        val depEnd = declSrc.indexOf("\n    )", depStart)
        val depFields = Regex("""val (\w+):""")
            .findAll(declSrc.substring(depStart, depEnd))
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("主循环依赖字段数漂移", 34, depFields.size)

        val callStart = src.indexOf("val loopSt = AgentLoopState(")
        assertTrue("runAgentLoop 调用点消失", callStart >= 0)
        val callEnd = src.indexOf("if (loopResult.exitTurn)", callStart)
        assertTrue("exitTurn 判断消失", callEnd > callStart)
        val seg = src.substring(callStart, callEnd)
        val stArgs = Regex("""^\s{20}(\w+) = \w+,$""", RegexOption.MULTILINE)
            .findAll(seg).map { it.groupValues[1] }.toSet()
        assertEquals("状态构造实参与字段不一致：缺=${stFields - stArgs} 多=${stArgs - stFields}", stFields, stArgs)
        val depArgs = Regex("""^\s{24}(\w+) = \w+,$""", RegexOption.MULTILINE)
            .findAll(seg).map { it.groupValues[1] }.toSet()
        assertEquals("依赖实参与字段不一致：缺=${depFields - depArgs} 多=${depArgs - depFields}", depFields, depArgs)

        val copyBack = Regex("""^\s{16}(\w+) = loopSt\.\w+$""", RegexOption.MULTILINE)
            .findAll(src.substring(callEnd, callEnd + 3000))
            .map { it.groupValues[1] }.toSet()
        assertEquals("状态抄回点与字段不一致：缺=${stFields - copyBack} 多=${copyBack - stFields}", stFields, copyBack)

        // runAgentLoop 是 AiMainLoopRunner.kt 的最后一块 ⇒ 函数体到文件末尾
        val fnStart = declSrc.indexOf("fun AiConversationService.runAgentLoop(")
        assertTrue("runAgentLoop 声明在新文件中消失", fnStart >= 0)
        val body = declSrc.substring(fnStart)
        assertEquals("主循环残留标签 return", 0, occurrences(body, "return@launchAiGeneration"))
        assertEquals("轮边界退出点数漂移", 2,
            Regex("""^\s*return AgentLoopOutcome\(exitTurn = true\)$""", RegexOption.MULTILINE)
                .findAll(body).count())
        assertEquals("正常出口数漂移", 1, occurrences(body, "exitTurn = false"))
    }


    /**
     * Step 2c 下行段外提的专属契约：14 个闭包捕获必须经 deps 显式传入且调用点逐一接线；
     * 5 个跨 try 共享变量声明必须随段搬入（留在入口函数 = 死变量，搬丢 = 静默裁切）；
     * 调用点必须留在 AI 泳道外层 try 之内（作用域要求，也是行为等价的前提）。
     */
    @Test
    fun `下行段依赖实参与共享变量搬入一一对应`() {
        val src = serviceSource().readText(Charsets.UTF_8)
        // Step 4：AiReplyDeliverDeps 与 deliverGlassesResult 已搬到 AiGlassesDelivery.kt
        val declSrc = sourceContaining("class AiReplyDeliverDeps(")
        val depStart = declSrc.indexOf("class AiReplyDeliverDeps(")
        assertTrue("AiReplyDeliverDeps 声明消失", depStart >= 0)
        val depEnd = declSrc.indexOf("\n    )", depStart)
        val depFields = Regex("""val (\w+):""")
            .findAll(declSrc.substring(depStart, depEnd))
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("下行依赖字段数漂移", 14, depFields.size)

        val entryFn = src.indexOf("internal fun sendAiTextViaLink(")
        assertTrue("入口函数声明消失", entryFn >= 0)
        val callStart = src.indexOf("deliverGlassesResult(", entryFn)
        assertTrue("deliverGlassesResult 调用点消失", callStart >= 0)
        val callEnd = src.indexOf("} catch (e: Exception) {", callStart)
        assertTrue("外层 catch 消失", callEnd > callStart)
        val seg = src.substring(callStart, callEnd)
        val depArgs = Regex("""^\s{16}(\w+) = \w+,$""", RegexOption.MULTILINE)
            .findAll(seg).map { it.groupValues[1] }.toSet()
        assertEquals("依赖实参与字段不一致：缺=${depFields - depArgs} 多=${depArgs - depFields}", depFields, depArgs)

        // deliverGlassesResult 是 AiGlassesDelivery.kt 的最后一块 ⇒ 函数体到文件末尾
        val fnStart = declSrc.indexOf("fun AiConversationService.deliverGlassesResult(")
        assertTrue("deliverGlassesResult 声明在新文件中消失", fnStart >= 0)
        val body = declSrc.substring(fnStart)
        for (name in depFields) {
            assertTrue("依赖 $name 缺别名", Regex("""val $name = deps\.$name""").containsMatchIn(body))
        }
        assertEquals("下行段残留标签 return", 0, occurrences(body, "return@launchAiGeneration"))
        assertEquals("共享变量声明数漂移（应恰在方法内声明一次）", 1, occurrences(body, "var glassSpoken = \"\""))
        assertEquals("cloudPcm 声明漂移", 1, occurrences(body, "var cloudPcm: ByteArray? = null"))
        // 入口函数主体（synchronized 块内、调用点之前）不得再声明下行段共享变量
        val entryStart = src.indexOf("synchronized(aiSendLock)")
        val entrySeg = src.substring(entryStart, callStart)
        assertEquals("入口函数残留 glassSpoken 声明", 0, occurrences(entrySeg, "var glassSpoken"))
        assertEquals("入口函数残留 cloudPcm 声明", 0, occurrences(entrySeg, "var cloudPcm"))
        assertEquals("入口函数残留 asrResult 声明", 0, occurrences(entrySeg, "var asrResult"))
        assertEquals("入口函数残留 endResult 声明", 0, occurrences(entrySeg, "var endResult"))
    }

    /** 两泳道骨架仍在：局部 fun 可以搬家，但这些语义块不能消失。 */
    @Test
    fun `关键控制流锚点仍存在`() {
        val src = mainSources().joinToString("\n") { it.readText(Charsets.UTF_8) }
        ANCHORS.forEach { anchor ->
            assertTrue("关键锚点丢失：$anchor", occurrences(src, anchor) > 0)
        }
    }

    private companion object {
        const val ANCHOR = "src/main/java/com/rokidlab/phone/domain/AiConversationService.kt"

        /**
         * Step 2a 基线调整：`isSuperseded` 26→31、`readOnlyTools` 52→57。
         * Step 2b 基线调整：`isSuperseded` 31→36、`pauseHitRef` 3→8、`readOnlyTools` 57→62。
         * Step 2c 基线调整：`isSuperseded` 36→41、`visionRejectedRef` 5→10、`pauseHitRef` 8→13
         * （依赖接线各 +5：deps 字段声明 + 别名 + 两处实参）；`onResult?.invoke` 30→31、
         * `sendCustomCmd` 105→106（原下行 catch 复制成 AI 泳道 + 方法内同款两份，含注释；
         * 2026-12-15 再调 106→108，见 MARK_COUNTS 处注释：AsrBridgeCoordinator NPE 降级
         * 新增两条说明注释）。
         * 正文逐字审计（2a 820 行、2b 1585 行、2c 418 行 + 8 行共享变量）零差异。
         * 其余 7 个标记保持原值。
         * 2026-12-07 基线调整：`[NEED_TOOLS]` 54→55（intent route 子集命中不再强制 PTC 的
         * 修复注释新增一处字面标记，AiConversationService 装配段；纯注释增量，无代码语义变化）。
         * 2026-12-08 基线调整：`onTrace?.invoke` 39→42（三层过程拆分 A 期：`runPtcProgram` 的
         * dispatch 闭包新增三次上报 —— 子调用 RUNNING / 异常 FAILED / 终态 OK-or-FAILED，
         * 让 `run_code` 程序内的嵌套调用逐条进过程时间线。三处都是**新增真实上报**，
         * 不是搬家也不是注释；配对见 `AgentStep.runSub` 与 `AgentStep.runSubParentOf`）。
         */
        val MARK_COUNTS = mapOf(
            "[NEED_TOOLS]" to 55,
            // 2026-12-13 基线调整：`isSuperseded` 41→45（门面委派 Step 3d：生成体 catch
            // 收尾仪式外提为成员 `handleGenerationException`——闭包捕获改为参数传递，
            // 调用点传参 2 次 + 签名 1 次 + 函数体调用 1 次，共 +4；无语义变更）。
            // 同批：`visionRejectedRef` 10→14（同上，图被拒分支随仪式外提参数化 +4）。
            "isSuperseded" to 45,
            "onTrace?.invoke" to 42,
            "onResult?.invoke" to 31,
            "agentTurn?.finish" to 8,
            // 2026-12-15 基线调整：`sendCustomCmd` 106→108。AsrBridgeCoordinator 下行 ping
            // NPE 降级修复新增两条说明注释，各含一次 `sendCustomCmd` 字面（首拨失败聚合 +
            // ExternalAppClient.sendCustomCmd 抛 NPE 的根因注释）；纯注释增量，无调用/语义变化。
            // 逐文件对比 HEAD：仅 AsrBridgeCoordinator 10→12，其余全同；非拆分裁切。
            // 2026-12-17 基线调整：108→110。长任务正文修复在 AiGlassesDelivery 最终回复前
            // 补发带 Lab 标记的 ASR_Result/ASR_End 两帧（重建官方 activeTtsItemId），
            // 两处都是真实调用；无其它语义变化。
            // 2026-12-19 基线调整：110→111。ChatScreen.kt 相机/附件改动新增一条说明注释含
            // `sendCustomCmd` 字面（「sendCustomCmd 是跨进程调用，主线程里做会卡帧」），
            // 纯注释增量，无调用/语义变化。
            "sendCustomCmd" to 111,
            "visionRejectedRef" to 14,
            "pauseHitRef" to 13,
            "heartbeatStop" to 4,
            // 2026-12-16 基线调整：`readOnlyTools` 63→64（v12 计划模式轮首冻结位
            // `val planMode = !localLight && !readOnlyTools && turnPlanMode(...)` 新增
            // 一处真实读取：本地轻量/无人值守轮不叠加计划模式）。无其它语义变更。
            "readOnlyTools" to 64,
            "runSummaryPhase" to 4,
            "ToolRepetitionTracker" to 7,
        )

        val HOST_MEMBER_FUNS = setOf(
            "abortAiSendIfLinkInvalid", "abortCurrentAi", "archiveToolOutput", "argSizeText",
            "auditToolSchemas", "bumpAiGen", "currentAiGeneration", "dispatchGlassesAsrText",
            "drainInbox", "executeToolWithApproval", "interject", "isAiBusy", "isReadOnlyTool",
            "isReplyEcho", "launchAiGeneration", "launchDedicatedLane", "notifyLongTaskDone",
            "rememberPickedTools", "requestGlassesContinueDialog", "requestGlassesOpenAi",
            "deliverGlassesResult", "requestPause", "prepareAgentTurn", "residentNames", "runAgentLoop", "runPtcProgram", "runSummaryPhase", "runToolInTurn",
            "sendAiTextMessage", "sendAiTextViaLink", "sendGlassesProcessLine",
            "sendGlassesProgress", "setAgentTraceSink", "setGlassesAiUiCallbacks",
            "speakNodeOnGlass", "stopSpeak", "syncPickedHistorySession", "toolArgProgressText",
            "turnGroupDisabledSkills", "turnGroupToolScope", "turnSid",
        )

        val EXPECTED_SEND_PARAMS = listOf(
            "link", "text", "onResult", "onReply", "contextText", "interruptOfficialFirst",
            "skipTtsAudioFinished", "showAsrResult", "localTakeover", "instruction",
            "recordHistory", "onDelta", "generation", "readOnlyTools", "onTrace",
            "imageBase64", "sessionPrompt", "surface", "turnContext",
        )

        val ANCHORS = listOf(
            "fun residentNames(", "fun projectRules(", "fun neutralizeMenuTail(",
            "fun codeFileTargetOf(", "fun artifactBaseDirOf(", "fun saveCodeArtifact(",
            "fun callModel(", "fun runToolWorker(", "fun sendTtsPlay(",
            "fun sendTtsPlayWithRetry(", "fun AiConversationService.prepareAgentTurn(",
            "fun AiConversationService.runAgentLoop(", "fun AiConversationService.deliverGlassesResult(",
            "for (round in", "runSummaryPhase(",
            "while (!heartbeatStop.get())", "synchronized(aiSendLock)",
        )

        val EXT_FUN = Regex(
            "^\\s*internal fun AiConversationService\\.([A-Za-z_]\\w*)",
            RegexOption.MULTILINE,
        )
        val MEMBER_FUN = Regex(
            """^    (?:private |internal |protected |public |override |suspend |inline |open |tailrec )*(?:suspend )?fun ([A-Za-z_]\w*)""",
            RegexOption.MULTILINE,
        )
        val PARAM = Regex("""^        ([A-Za-z_]\w*):""", RegexOption.MULTILINE)
    }

    private fun occurrences(haystack: String, needle: String): Int {
        var count = 0
        var from = haystack.indexOf(needle)
        while (from >= 0) {
            count++
            from = haystack.indexOf(needle, from + needle.length)
        }
        return count
    }

    private fun memberFunctions(text: String): Set<String> =
        MEMBER_FUN.findAll(text).map { it.groupValues[1] }.toSet()

    /** Step 4：全 main 源集里「宿主类的同包扩展函数」名集合（物理拆分后的调用点承载形态）。 */
    private fun extensionFunctions(): Set<String> =
        mainSources().flatMap { f ->
            EXT_FUN.findAll(f.readText(Charsets.UTF_8)).map { it.groupValues[1] }.toList()
        }.toSet()

    /** 找到包含指定声明的那个源文件原文（Step 4 后声明可能不在宿主文件里）。 */
    private fun sourceContaining(declMark: String): String {
        val hits = mainSources().filter { it.readText(Charsets.UTF_8).contains(declMark) }
        assertTrue(
            "全 main 源集里找不到声明 [$declMark]（既没在宿主留成员、也没在拆分文件里）",
            hits.isNotEmpty(),
        )
        assertEquals("声明 [$declMark] 在多处出现（影子副本？）：${hits.map { it.name }}", 1, hits.size)
        return hits.single().readText(Charsets.UTF_8)
    }

    private fun sendParams(text: String): List<String> {
        val start = text.indexOf("fun sendAiTextViaLink(")
        assertTrue("入口函数声明消失", start >= 0)
        val end = text.indexOf("\n    ) {", start)
        assertTrue("入口函数参数表结束符消失", end > start)
        return PARAM.findAll(text.substring(start, end)).map { it.groupValues[1] }.toList()
    }

    /** 单测工作目录可能是模块目录，也可能是仓库根 —— 与 TestAppRes 同一套向上定位策略。 */
    private fun findSourceSet(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, ANCHOR).isFile) return File(dir, "src/main")
            if (File(dir, "phone-app/$ANCHOR").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $ANCHOR from ${System.getProperty("user.dir") ?: "."}")
    }

    private fun mainSources(): List<File> =
        findSourceSet().walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun serviceSource(): File = File(findSourceSet(), ANCHOR.removePrefix("src/main/"))
}
