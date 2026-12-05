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

    /** 外部调用点零改动的前提：宿主类的成员方法名一个都不能少。 */
    @Test
    fun `宿主类成员函数名集合不缩小`() {
        val missing = HOST_MEMBER_FUNS - memberFunctions(serviceSource().readText(Charsets.UTF_8))
        assertTrue("宿主类丢失成员方法：$missing", missing.isEmpty())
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

        val MARK_COUNTS = mapOf(
            "[NEED_TOOLS]" to 54,
            "isSuperseded" to 26,
            "onTrace?.invoke" to 38,
            "onResult?.invoke" to 30,
            "agentTurn?.finish" to 8,
            "sendCustomCmd" to 105,
            "visionRejectedRef" to 5,
            "pauseHitRef" to 3,
            "heartbeatStop" to 4,
            "readOnlyTools" to 52,
            "runSummaryPhase" to 4,
            "ToolRepetitionTracker" to 7,
        )

        val HOST_MEMBER_FUNS = setOf(
            "abortAiSendIfLinkInvalid", "abortCurrentAi", "archiveToolOutput", "argSizeText",
            "auditToolSchemas", "bumpAiGen", "currentAiGeneration", "dispatchGlassesAsrText",
            "drainInbox", "executeToolWithApproval", "interject", "isAiBusy", "isReadOnlyTool",
            "isReplyEcho", "launchAiGeneration", "launchDedicatedLane", "notifyLongTaskDone",
            "rememberPickedTools", "requestGlassesContinueDialog", "requestGlassesOpenAi",
            "requestPause", "runPtcProgram", "runSummaryPhase", "runToolInTurn",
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
            "fun sendTtsPlayWithRetry(", "for (round in", "runSummaryPhase(",
            "while (!heartbeatStop.get())", "synchronized(aiSendLock)",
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
