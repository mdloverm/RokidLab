package com.rokidlab.phone.domain

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * `sendAiTextViaLink` 主循环里的辅助函数（Step 1 外提，2026-12-05）。
 *
 * 逐字搬运自 `AiConversationService.sendAiTextViaLink`，只把隐式捕获的
 * `messages` / `activeTools.size` / `Log` / `session.appContext` 转成显式参数，
 * 行为零变更；调用点仍在宿主类内，对外 API 不变。
 *
 * 抽出动机：这些函数原先是局部 fun ⇒ JVM 单测碰不到（历史事故：参数截断白耗一轮）。
 */
object AiMainLoopPure {

    /**
     * 撤掉 tail 里"不够用时回复 [NEED_TOOLS]"那条旧指令（2026-10-09，P0-2）。
     *
     * 只在**菜单模式的后续轮升级到全量**时调用 —— 那条路径不重建 messages
     * （重建会劈散 in-flight 的 tool 配对 → 400），于是菜单段连同它的约定残留在上下文里，
     * 模型会照着"已经失效的指令"再喊一次标记。
     * 详见 [com.rokidlab.phone.ai.InternalMarkerGuard.neutralizeMenuInstruction]。
     * 幂等：已撤过则不改（可安全重复调用）。
     */
    fun neutralizeMenuTail(messages: JSONArray, toolCount: Int, log: (String) -> Unit) {
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") != "system") continue
            val c = m.optString("content")
            val fixed = com.rokidlab.phone.ai.InternalMarkerGuard
                .neutralizeMenuInstruction(c, toolCount)
            if (fixed != null && fixed != c) {
                m.put("content", fixed)
                log("menu instruction revoked at msg[$i] (tools=$toolCount)")
            }
        }
    }

    // save_code_file 的 (project, file) 提取器 —— 供**生成线程**上两处回填复用
    //（主工具循环 / 收尾总结轮），避免同一份 arguments 反复 JSON 解析。
    // 实现已抽到 AiToolParamRepair.codeFileTarget（纯函数 + 有单测）。
    fun codeFileTargetOf(tc: com.rokidlab.phone.ai.ToolCallInfo): Pair<String, String>? =
        com.rokidlab.phone.ai.AiToolParamRepair.codeFileTarget(tc.arguments)

    // ★ 过程面板的**文件产物**解析基准（2026-10-10）：文件类工具的
    //   `path`/`file` 参数都是**相对路径**，基准是该项目的私有镜像根
    //   （`AiuiProject.projectDir`，与 save_code_file 的落盘镜像同一棵树）。
    //   解析不出来时返回 null —— `AgentStep.artifactOf` 会只认绝对路径，
    //   **宁可少显示一个芯片，也不给一个打不开的路径**（用户会以为文件丢了）。
    fun artifactBaseDirOf(context: Context, argsRaw: String): String? = runCatching {
        val proj = JSONObject(argsRaw).optString("project").trim()
        if (proj.isEmpty()) return@runCatching null
        // 名字归一（应用名 → 项目文件夹名）：与文件工具走**同一套**解析，
        // 否则用户用应用名指代项目时，芯片路径会指向一个不存在的目录（点开必失败）。
        // 解析不出时退回原名 —— 至多让"点开预览"如实报文件不存在，不会指错项目。
        val real = com.rokidlab.phone.ai.AiuiProject
            .resolveProjectName(context, proj) ?: proj
        com.rokidlab.phone.ai.AiuiProject.projectDir(context, real).absolutePath
    }.getOrNull()

    // save_code_file 的产物形态特殊：参数是 project + **file**（不是 path），
    // 且它写的是私有镜像 ⇒ 必须在**结束后**才知道文件是否真落盘。
    // 这类产物由 saveCodeArtifact 单独算，不走通用 artifactOf。
    fun saveCodeArtifact(
        context: Context,
        argsRaw: String,
        succeeded: Boolean,
    ): List<com.rokidlab.phone.ai.AgentStep.Artifact> {
        val target = com.rokidlab.phone.ai.AiToolParamRepair.codeFileTarget(argsRaw)
            ?: return emptyList()
        val (p, f) = target
        // 与落盘同一套名字解析：解析出的**真实文件夹名**才是芯片该显示的归属
        val real = com.rokidlab.phone.ai.AiuiProject
            .resolveProjectName(context, p) ?: p
        val abs = runCatching {
            com.rokidlab.phone.ai.AiuiProject.projectDir(context, real)
                .resolve(f).absolutePath
        }.getOrNull() ?: return emptyList()
        return listOf(
            com.rokidlab.phone.ai.AgentStep.Artifact(
                path = abs,
                // 带项目名前缀（`aiui-test/app.json`）：用户核对"生成到了哪个项目"，
                // 只给文件名时多项目并行会看不出归属。
                label = "$real/$f",
                action = if (succeeded) {
                    com.rokidlab.phone.ai.AgentStep.Action.CREATE
                } else {
                    com.rokidlab.phone.ai.AgentStep.Action.WRITE
                },
            )
        )
    }

    // ═══════════ 事件流行为面（2026-12-13，门面委派 P2 第 1 步：行为断言）═══════════

    /**
     * 被抢占跳过的工具的**合成结果**文案（单一来源）。
     *
     * 两条超代路径（并行池 `onSkipped` / 串行泳道 H1 检查点）此前各自手写同一字面量 ——
     * 字面量重复意味着将来改一处漏一处：`results[idx]`（回填给模型的工具结果）
     * 与事件流里 toolResult 的内容各说各话。收敛到这里，两处**必须**同源。
     *
     * ⚠️ 这是**模型可见文本**（回填给模型的工具结果）：改文案 = 改提示词行为，
     * 改前先跑 [AiMainLoopEventFlowTest] 的字面量锁定用例并确认下游（过程卡/眼镜播报）不受影响。
     */
    internal fun supersededSkipResult(toolName: String): String =
        "任务已中止，未执行：'$toolName'"

    /**
     * ★ **1c 不变式的唯一实现**：被抢占跳过的工具必须补"call + 合成 result"成对事件。
     *
     * 为什么抽出来：这段两行代码此前内联在 `runAgentLoop` 的两条超代路径里，无任何护栏。
     * 历史事故（调用点注释）正是"只回填 messages、call 事件没落"——事件流里
     * "宣布了什么、做了什么"对不上账，连 [com.rokidlab.phone.ai.session.AgentSessionStore.orphanToolCalls]
     * 都报不出来。抽成纯函数后有两层护栏：
     *  - **行为断言**（`AiMainLoopEventFlowTest`）：用**真实** [com.rokidlab.phone.ai.session.AgentSessionStore]
     *    驱动本函数——漏掉 toolResult 一行 ⇒ 孤儿调用立刻出现 ⇒ 测试红；
     *  - **调用点契约**（同测试文件）：两条超代路径各恰好调用本函数 1 次——删调用点也红。
     *
     * @param agentTurn 本轮事件流句柄（**可空**：与改造前 `agentTurn?.` 语义一致 ——
     *   null = 无处可记，不炸、不记）
     */
    internal fun emitSupersededSkipPair(
        agentTurn: com.rokidlab.phone.ai.session.AgentTurn?,
        callId: String,
        name: String,
        args: String,
        resultText: String,
    ) {
        agentTurn?.toolCall(callId, name, args)
        agentTurn?.toolResult(callId, name, resultText)
    }

    // ═══════════ 终态定稿（2026-12-13，门面委派 Step 3a/3b：入口剩余段外提）═══════════

    /**
     * **3a：AIUI/代码生成回合的最终收敛**（逐字搬迁自生成体，行为零变更）。
     *
     * 把模型最终回复收敛为简短结论，严禁把整段源码当回复播报/显示到眼镜；同时保证
     * 写入会话记忆的是干净文本，避免历史脏样本反复诱导模型继续输出代码。
     *
     * 落盘产物 → 聊天文件卡：收敛后的回复只有一句「已生成 N 个文件」，用户在聊天流里
     * 没有任何运行入口（2048 那次：代码进了文件，找遍聊天没按钮）。文件卡经
     * [onArtifactFile] 转发（4a-1：主线程切换与 ChatStateHolder 收进渲染面端口，
     * headless 泳道 QUIET 天然跳过）。
     *
     * @param onArtifactFile 本轮渲染面的产物文件卡端口（可为 null：无端口则只收敛文本）
     * @param appContext 文件卡镜像解析用（**可空**：genFilesByProject 为空时整段空转，
     *   传 null 供纯 JVM 单测覆盖文本收敛路径；非空 map 时调用方必传真实 Context）
     * @param log 日志出口（原 android.util.Log.i/w，注入以便纯 JVM 复用）
     * @return 收敛后的最终回复（可能原样返回：非 codeGen 轮模型仍可自由给结论）
     */
    internal fun finalizeCodeGenTurn(
        reply: String,
        genFilesByProject: LinkedHashMap<String, MutableSet<String>>,
        appContext: android.content.Context?,
        onArtifactFile: ((String, String, java.io.File) -> Unit)?,
        log: (String) -> Unit,
    ): String {
        val totalFiles = genFilesByProject.values.sumOf { it.size }
        val projName = genFilesByProject.keys.firstOrNull()
        val authoritative = if (totalFiles > 0) {
            buildString {
                append("已生成 $totalFiles 个文件，保存在手机下载目录")
                if (!projName.isNullOrBlank()) append("的“$projName”项目")
                append("。")
            }
        } else {
            // 一次 save_code_file 都没写成功（参数被截断 / 校验被拒）：必须给失败结论。
            // 传 null 会落到 finalizeCodeGenReply 内部的「文件已生成完毕，保存在手机下载目录。」
            // 兜底 —— 用户看到的是假成功提示，而实际一个文件都没有落盘。
            "抱歉，这次没能成功生成文件，生成被中断了。请再说一次，或把需求拆小一点（比如先只做首页）。"
        }
        val reply = com.rokidlab.phone.ai.finalizeCodeGenReply(reply, authoritative)
        runCatching {
            if (appContext == null) return@runCatching
            genFilesByProject.forEach { (proj, files) ->
                // ★ 2026-10-17 审计修：与落盘/saveCodeArtifact 同一套名字解析
                //   （AiuiProject.resolveProjectName）。模型可能用**应用名**
                //   指代项目，原样文件夹名解析不出 ⇒ mirror.isFile == false
                //   ⇒ 聊天流的文件卡静默丢失（过程时间线的产物芯片走的是
                //   解析后路径，不受影响 —— 于是只有聊天流缺卡）。
                val realProj = com.rokidlab.phone.ai.AiuiProject
                    .resolveProjectName(appContext, proj) ?: proj
                files.forEach { rel ->
                    val mirror = java.io.File(
                        com.rokidlab.phone.ai.AiuiProject.projectsRoot(appContext),
                        "$realProj/$rel",
                    )
                    if (mirror.isFile) {
                        log("codegen file card: $proj/$rel (${mirror.length()}B)")
                        onArtifactFile?.invoke(realProj, rel, mirror)
                    }
                }
            }
        }.onFailure { log("codegen file cards failed: ${it.message}") }
        return reply
    }

    /**
     * **3b：模型可见文本的最后出口**（逐字搬迁自生成体，行为零变更）。
     *
     * 这是唯一的出口 —— 显示、眼镜 TTS、会话记忆三处都从 [replyRef].set 之后的值取。
     * 为什么放在终态而不是只在升级分支拦：标记的变形无穷（下划线/空格/连字符/大小写），
     * 只有"它最后变成了要播给用户的那段文本"这个位置能穷尽所有情形
     * （gps-live 事故正是漏在这一步，`[NEED_TOOLS]` 被原样播给用户）。
     *
     * 链序（**不得重排**，每一步都有真机事故背书）：
     *  1. 标记泄漏观测 → 2. 宽清洗 stripMarkers → 3. sanitize 剥包裹标签
     *     （2026-09-17：眼镜直接显示 `<answer>…`）→ 4. 空串兜底 → 5. 预算收尾追加。
     *  ⚠️ sanitize 必须排在空串兜底**之前**（2026-10-17：整段空包裹 sanitize 返回 ""，
     *     兜底在它前面会被绕过）；预算收尾必须在 sanitize **之后**（框架拼的文案不走清洗器）。
     *
     * @param stopNoteProvider 预算收尾说明的计算器（调用点按 localLight 分支组装；
     *   注入而非内调 [com.rokidlab.phone.ai.AgentTaskStore]，让本函数保持纯 JVM 可测）
     * @return (定稿正文, 是否发生过内部标记泄漏) —— 第二个值供调用方写回 markerLeakSeen
     *   （终态判定 [com.rokidlab.phone.ai.session.TurnEndReason.resolveTurnEnd] 据此不得记 COMPLETED）
     */
    internal fun finalizeTurnReply(
        rawReply: String,
        budgetExhausted: Boolean,
        tokenExhausted: Boolean,
        taskTokenExhausted: Boolean,
        /** 进入本函数前**已累计**的标记泄漏位（主循环内 ：4088 可置位并抄回 —— 空串兜底分支读的是累计值） */
        markerLeakSeenBefore: Boolean,
        stopNoteProvider: () -> String,
        log: (String) -> Unit,
    ): Pair<String, Boolean> {
        val leakedBeforeStrip = com.rokidlab.phone.ai.InternalMarkerGuard.isMarkerOnly(rawReply)
        if (leakedBeforeStrip) {
            log("internal marker reached final reply, stripping: ${rawReply.take(40)}")
        }
        // 宽清洗：连"我看看…\n[NEED_TOOLS]"这种带前缀的形态也剥掉（防漏）
        var reply = com.rokidlab.phone.ai.InternalMarkerGuard.stripMarkers(rawReply)
        // 剥离模型偶发输出的包裹标签（如 `<answer>…</answer>`）。
        // 放在「落 replyRef 之前」＝显示、语音播报、会话记忆三处统一拿到干净文本。
        reply = com.rokidlab.phone.ai.ReplySanitizer.sanitize(reply)
        // 走到这里仍无正文 = 模型既没给结论、也没落盘过文件（codeGenUsed=false 时
        // finalizeCodeGenReply 不会兜底）：只有这种情况才用固定兜底文案。
        if (reply.isBlank()) {
            reply = if (leakedBeforeStrip || markerLeakSeenBefore) {
                // 标记轮如实告知"没做成"，而不是"请换个说法" —— 后者会误导用户以为是提问方式的问题
                "抱歉，这次我没能完成。我已经拿到了需要的工具但仍没给出结论，请再说一次，或把要求拆小一点。"
            } else {
                "抱歉，我暂时无法处理这个问题，请换个说法再试一次。"
            }
        }
        // ★ 触顶确定性收尾（2026-10-12，P0-B）：轮次/token 预算用尽时，由**框架**在
        //   回复尾部追加"停在哪 + 还剩什么 + 说继续可接着做"，不依赖收尾轮模型自觉。
        //   为什么放这里（定稿链最后一步、replyRef.set 之前）：
        //   ① 收尾总结轮可能 3 轮无正文 → reply 落固定兜底「抱歉，无法处理」——
        //      那串文案必须照样带上预算说明，用户才知道不是任务完成；
        //   ② codeGenUsed 时 finalizeCodeGenReply 会把结论收敛成「已生成 N 个文件」，
        //      模型按提示写的"还剩哪些步骤"在这条路径上会被整段丢弃 —— 只有在
        //      收敛**之后**追加才保得住；
        //   ③ 放在 sanitize 之后：这段文案由框架拼，不走清洗器，避免被误伤。
        //   下一轮的续做由 AgentTaskStore.pendingContext 注入（说「继续」即接续）。
        if (budgetExhausted || tokenExhausted || taskTokenExhausted) {
            reply = (reply + "\n\n" + stopNoteProvider()).trim()
        }
        return reply to leakedBeforeStrip
    }
}
