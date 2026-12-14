package com.rokidlab.phone.ai

/**
 * 语音播报节点的**判定**（纯 JVM，2026-11-22 DSH 借鉴项）。
 *
 * ## 解决什么
 *
 * Agent 跑多步任务时，眼镜端只有静默的过程行（「→ 搜索」「√ 搜索」），
 * 用户戴着眼镜却不知道任务进行到哪一步了 —— 尤其是戴了几十秒的「正在查资料」。
 * 借鉴 DSH 的节点播报：**关键工具完成**时眼镜 TTS 说一句（「资料查完了」
 * 「文件生成好了」），用户不看屏幕也知道进展。
 *
 * ## 判定口径（[onToolDone]）
 *
 * 四道闸，全部通过才播报：
 *  1. **成功**（`ok`）：失败已有「×」过程行 + 最终回复的失败说明，不抢话；
 *  2. **非静默工具**（`silent`）：长期记忆维护、update_plan 这类内部记账
 *     （[com.rokidlab.phone.ai.LongTermMemoryManager.TOOL_NAME] 等）播了用户也听不懂；
 *  3. **节流**（[MIN_GAP_MS]）：并行泳道一次落 5 条搜索结果时只播第一句，
 *     两次播报间隔不足 20s 的一律压掉 —— 节点播报是"到站提醒"，不是弹幕；
 *  4. **命中节点名单**（见下）。
 *
 * ## 节点名单
 *
 *  - **[NodeKind.FILE_SAVED]**：`save_code_file`（写文件完成 —— 用户最关心的产物节点）；
 *  - **[NodeKind.RESEARCH_DONE]**：联网检索类完成（查完资料，往往刚经历了长等待）；
 *  - **[NodeKind.LONG_TOOL_DONE]**：其余工具跑满 [LONG_TOOL_MS] 的兜底节点
 *    （"那个很慢的步骤终于好了"）。
 *
 * 文案不在本组件里：TTS 文本是用户可见文案，按项目纪律走 strings.xml，
 * 本组件只返回节点类别，Android 侧（AiConversationService）映射资源。
 */
object VoiceNodeAnnouncer {

    /** 节点类别（文案映射在 Android 侧） */
    enum class NodeKind { FILE_SAVED, RESEARCH_DONE, LONG_TOOL_DONE }

    /**
     * 「慢工具」的兜底播报阈值。30s：短于它的是普通步骤（过程行足够），
     * 长于它才值得一句语音"这步好了"。
     */
    const val LONG_TOOL_MS = 30_000L

    /**
     * 两次播报的最小间隔。并行批的多条结果、连续写多个文件都从这一道闸过；
     * 20s 保证"到站提醒"的节奏（一句播报本身约 1~2s，间隔远大于时长）。
     */
    const val MIN_GAP_MS = 20_000L

    /** 联网检索类工具（完成 = "资料查完了"） */
    val RESEARCH_TOOLS: Set<String> = setOf(
        "search_web",
        "fetch_webpage",
        "research_subtask",
        "dispatch_role_task",
        "search_knowledge_base",
    )

    /** 上次播报时刻（节流状态；仅主循环工具线程读写） */
    private var lastAnnounceAt = 0L

    /**
     * 工具完成时判定是否播报、播报哪个节点。
     *
     * @param toolName 工具名（`tc.name`）
     * @param ok 工具是否成功（结果非失败）
     * @param silent 是否是眼镜静默工具（内部记账类）
     * @param durationMs 工具实际执行耗时
     * @param nowMs 当前时刻（显式传入，保持判定可单测）
     * @return 非空 = 播报该节点；null = 不播报
     */
    fun onToolDone(
        toolName: String,
        ok: Boolean,
        silent: Boolean,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): NodeKind? {
        if (!ok || silent) return null
        if (lastAnnounceAt != 0L && nowMs - lastAnnounceAt < MIN_GAP_MS) return null
        val kind = when {
            toolName == ToolRegistry.TOOL_CODE_FILE -> NodeKind.FILE_SAVED
            toolName in RESEARCH_TOOLS -> NodeKind.RESEARCH_DONE
            durationMs >= LONG_TOOL_MS -> NodeKind.LONG_TOOL_DONE
            else -> return null
        }
        lastAnnounceAt = nowMs
        return kind
    }

    /** 仅测试用：清节流状态（避免用例之间互串） */
    internal fun resetForTest() {
        lastAnnounceAt = 0L
    }
}
