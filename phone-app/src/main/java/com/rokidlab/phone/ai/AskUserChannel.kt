package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.R
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.GlassesDisplayGate
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.GlassesProcessBridge
import com.rokidlab.phone.glasses.LinkProtocol
import com.rokidlab.phone.permission.PermissionBridge
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * L4 agent/AskUserChannel —— ask_user 伪工具的**作答通道**（手机端点选 + 眼镜端提醒）。
 *
 * 结构照抄 [PhoneToolConfirmChannel]（透明 Activity 拉起 + latch 阻塞等待 + 超时语义），
 * 但语义不同：
 *  - 工具确认问的是「允许/取消」（二值放行判断）；本通道问的是「A/B/C 你选哪个」（收集作答），
 *    作答原文（选项 label 或自由输入）要**原文回填给模型**。
 *  - 「没有作答」（超时/页面被回收）≠「用户跳过」：前者回 [AskUser.TIMEOUT_NOTE]
 *    （不许臆测、可稍后再问），后者回 [AskUser.DECLINED_NOTE]（按默认走、但要说明）。
 *    这个区分必须由界面如实传，不能在这里猜 —— 与 ToolConfirmActivity 的 cancelled 语义同理。
 *
 * ## 眼镜端为什么只做「提醒」不做「点选」（2026-10-12 设计取舍）
 * 眼镜没有承载 N 选一的输入手段：按键只有短按/双击/长按三种手势（[ToolConfirmController]
 * 用它们表达允许/取消已经占满）；语音作答要走手机 ASR → 会触发新一轮 sendAiTextMessage
 * → 代际 +1 把正在等待的任务顶掉（自我打断）。所以眼镜在线时只推一条 TTS
 * 「有问题需要你选择，请看手机」（[AiChannel.TOPIC_TTS_PLAY]），作答仍回到手机弹窗。
 *
 * ⚠️ [ask] 是**阻塞**调用（最长 [ASK_TIMEOUT_MS]），调用方必须是非主线程
 * —— ask_user 是 READ_ONLY 档伪工具，走并行泳道专属线程，满足。
 */
internal object AskUserChannel {

    private const val TAG = "AskUser"

    /**
     * 等待上限。比工具确认（手机 40s）宽：做选择要读题、比较选项，用户还可能在忙别的；
     * 但也不能无限等 —— 这段等待发生在工具循环里，整轮回复都被它挡住。
     * 超时按「没问到」回填 [AskUser.TIMEOUT_NOTE]，模型可自行决定再问或走默认。
     */
    private const val ASK_TIMEOUT_MS = 120_000L

    /** 一次作答的结果 */
    class Answer(
        val declined: Boolean,
        val selected: List<String>,
        val freeText: String,
    )

    private val seq = AtomicLong(0)
    private val pending = ConcurrentHashMap<String, Waiter>()

    private class Waiter {
        val latch = CountDownLatch(1)
        @Volatile var answer: Answer? = null

        /** 页面被回收/异常退出而**没有**作答：countDown 但 [answer] 保持 null = 没问到 */
        @Volatile var dismissed = false

        /** 眼镜端决策交互状态（2026-12-17 四类决策统一范式）。仅眼镜下发扩展 mode 时创建。 */
        @Volatile var decision: GlassesDecision? = null
    }

    /**
     * 眼镜端决策交互的状态真相源（2026-12-17）。
     *
     * 为什么放手机端：点头/摇头由手机端 IMU（MotionRuleEngine）判定，提交时必须在手机端
     * 读到当前高亮/勾选，才能把**选项原文**回填给模型；眼镜端只采集输入并上报，不持有真相。
     *
     * @param mode 决策模式（choice_list / multi / category）
     * @param options 各候选项原文（分类模式下为所有类的项按 [categorySizes] 顺序铺平）
     * @param categorySizes 分类模式每类的项数；其他模式为空
     * @param categoryLabels 分类模式每类的标题；其他模式为空
     */
    internal class GlassesDecision(
        val id: String,
        val mode: String,
        val question: String,
        val options: List<String>,
        val categorySizes: List<Int> = emptyList(),
        val categoryLabels: List<String> = emptyList(),
    ) {
        /** 当前高亮项下标（铺平索引，分类模式下是「当前类内」的相对位置） */
        var highlight = 0
        /** 已打钩的铺平项下标集合（多选/分类） */
        val checked = linkedSetOf<Int>()
        /** 当前类别下标（仅分类模式） */
        var category = 0

        val isCategory: Boolean get() = mode == LinkProtocol.CONFIRM_MODE_CATEGORY
        val isMulti: Boolean get() = mode == LinkProtocol.CONFIRM_MODE_MULTI

        /** 当前类的项下标区间（分类模式）；非分类返回整体区间 */
        fun currentCategoryRange(): IntRange {
            if (!isCategory || categorySizes.isEmpty()) return options.indices
            var start = 0
            for (i in 0 until category) start += categorySizes.getOrElse(i) { 0 }
            val size = categorySizes.getOrElse(category) { 0 }
            return start until (start + size)
        }
    }

    @Volatile
    private var appContext: Context? = null

    /** 注入（`LabApplication.onCreate` 调用，与 [PhoneToolConfirmChannel.init] 并排） */
    fun init(context: Context) {
        appContext = context.applicationContext
        Log.i(TAG, "ask user channel registered")
    }

    /**
     * 供主循环调用的便捷入口：解析参数 → 弹窗 → 返回**回填给模型的文本**。
     *
     * ⚠️ 三种"没作答"语义在这里分流：参数坏 = 用法说明；拉不起界面 = [AskUser.UNAVAILABLE_NOTE]
     * （让模型把选项写进回复正文等文字回复，**绝不假装问过**）；超时 = [AskUser.TIMEOUT_NOTE]。
     */
    fun askParsed(appContext: Context, arguments: String): String {
        val q = AskUser.parse(arguments) ?: return AskUser.USAGE_NOTE
        if (!PermissionBridge.canLaunchUi(appContext)) return AskUser.UNAVAILABLE_NOTE
        val answer = ask(q) ?: return AskUser.TIMEOUT_NOTE
        return if (answer.declined) {
            AskUser.DECLINED_NOTE
        } else {
            AskUser.formatAnswer(answer.selected, answer.freeText)
        }
    }

    /**
     * 阻塞等待用户在手机上作答。返回 null = 没问到（超时 / 拉不起界面 / 被中断兜底），
     * 调用方按 [AskUser.TIMEOUT_NOTE] 语义分流。
     */
    fun ask(question: AskUser.Question): Answer? {
        val ctx = appContext ?: return null
        // 与 PhoneToolConfirmChannel 同一判据：能否把界面拉起来是全项目唯一的
        // PermissionBridge.canLaunchUi —— 不另起一套，拉不起来就如实说"没问到"。
        if (!PermissionBridge.canLaunchUi(ctx)) {
            Log.w(TAG, "cannot launch ask dialog (no BAL exemption / not foreground)")
            return null
        }
        val id = "au-${System.currentTimeMillis()}-${seq.incrementAndGet()}"
        val waiter = Waiter()
        pending[id] = waiter
        // 眼镜决策（2026-12-17 四类统一范式）：
        // - 恰好 2 项单选且非多选 → 历史 choice 通道（点头=A/摇头=B，兼容现网）；
        // - 分类题（categories 非空）→ category（左右滑切类 + 单击钩 + 点头提交）；
        // - 多选（multi_select）→ multi（滑动选 + 单击钩 + 点头提交）；
        // - 3 项以上单选 → choice_list（滑动选 + 点头提交）。
        // 状态真相源在手机端 waiter.decision，眼镜端只上报输入。
        val totalOptions = if (question.categories.isNotEmpty()) {
            question.categories.sumOf { it.options.size }
        } else {
            question.options.size
        }
        val useLegacyChoice = question.categories.isEmpty() && !question.multiSelect &&
            question.options.size == 2
        if (useLegacyChoice) {
            glassesChoiceOptions[id] = question.options[0].label to question.options[1].label
        } else if (totalOptions in 2..MAX_GLASSES_DECISION_OPTIONS && totalOptions > 0) {
            val (mode, flat, sizes, labels) = when {
                question.categories.isNotEmpty() -> {
                    val flat = question.categories.flatMap { c -> c.options.map { it.label } }
                    val sizes = question.categories.map { it.options.size }
                    val labels = question.categories.map { it.label }
                    Quad(LinkProtocol.CONFIRM_MODE_CATEGORY, flat, sizes, labels)
                }
                question.multiSelect -> Quad(LinkProtocol.CONFIRM_MODE_MULTI, question.options.map { it.label }, emptyList(), emptyList())
                else -> Quad(LinkProtocol.CONFIRM_MODE_CHOICE_LIST, question.options.map { it.label }, emptyList(), emptyList())
            }
            waiter.decision = GlassesDecision(
                id = id, mode = mode, question = question.text,
                options = flat, categorySizes = sizes, categoryLabels = labels,
            )
        }
        notifyGlasses(question, id)
        return try {
            ctx.startActivity(
                // ⚠️ 把等待上限一并传进界面（2026-10-13 审计修 M2）：界面据此在**同一时刻**
                //   自我收尾 —— 否则通道超时后弹层还留在屏幕上，用户之后点选只会落进
                //   "unknown/expired id"，看不到任何反馈，误以为自己还能作答。
                AskUserActivity.createIntent(ctx, id, question, ASK_TIMEOUT_MS),
            )
            if (!waiter.latch.await(ASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "ask timeout (id=$id)")
                null
            } else {
                waiter.answer
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: Exception) {
            // BAL 拦截是静默丢弃；能走到这里的只有 Activity 未注册/系统拒绝启动这类硬错误
            Log.w(TAG, "ask launch failed (id=$id): ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            pending.remove(id)
            glassesChoiceOptions.remove(id)
            // lease 改造 P3：归还选择题手势租约。放在 ask() 的 finally 覆盖所有出口
            // （手机点选 / 眼镜作答 / 超时 / 中断）；无眼镜选择题时 acquire 未发生，release 幂等无发送。
            GlassToolConfirmChannel.global.liveSession()?.imuLease?.releaseChoice(id)
            // 无论手机点选 / 眼镜作答 / 超时 / 中断：都要关眼镜窗 + 归还显示占用。
            // 关窗幂等（手机已作答时眼镜端 respond 已清过一次，再发一次无害）。
            notifyGlassesClose(id)
            releaseGate(id)
        }
    }

    /**
     * 眼镜端提醒（尽力而为，失败静默）。
     *
     * 2026-12-04 起分两种：
     * - **恰好 2 个候选项**：走选择题确认通道（[TOPIC_TOOL_CONFIRM] mode=choice），
     *   眼镜显示「点头=A / 摇头=B」，用户不必掏手机即可作答。id 用 `au-` 前缀，
     *   回执由 [onGlassesAnswer] 分流。
     * - **其它情况**（>2 项 / 纯自由输入）：退回 TTS 一句「有问题需要你选择，请看手机」，
     *   不下发选项原文 —— 眼镜上念一堆选项既念不完也无法作答。
     *
     * @param id 本次 ask 的 waiter id（`au-` 前缀），选择题作答回执要靠它认领
     * @return 是否成功下发眼镜选择题（true 时 [onGlassesAnswer] 可能先于手机点选到达）
     */
    private fun notifyGlasses(question: AskUser.Question, id: String?): Boolean {
        if (id != null) {
            val waiter = pending[id]
            when {
                // 历史二值 choice：点头=A / 摇头=B
                waiter?.decision == null && question.categories.isEmpty() &&
                    !question.multiSelect && question.options.size == 2 -> {
                    if (sendGlassesChoice(id, question)) return true
                }
                // 2026-12-17 四类决策统一范式：下发决策面板（清单帧 + 操作提示）
                waiter?.decision != null -> {
                    if (sendGlassesDecision(id, waiter.decision!!)) return true
                }
            }
        }
        // 兜底：决策下发失败 / 超过项数 / 不支持 → 纯 TTS 提醒看手机
        runCatching {
            val s = GlassToolConfirmChannel.global.liveSession() ?: return false
            val link = s.cxrLink ?: return false
            val caps = Caps()
            val hint = appContext?.getString(R.string.ask_user_tts_hint) ?: return false
            AiChannel.encodeTtsPlay(hint, isFinal = false, seq = AiChannel.nextTtsPlaySeq()).forEach { caps.write(it) }
            val r = s.rawSendCustomCmd(link, AiChannel.TOPIC_TTS_PLAY, caps)
            if (r == 0) {
                com.rokidlab.phone.glasses.MouthHudFeed.startSynthetic(
                    hint,
                    com.rokidlab.phone.glasses.MouthEnvelope.estimateDurationMs(hint),
                )
            }
            Log.i(TAG, "glasses tts hint sent -> $r (q=${question.text.take(20)})")
        }.onFailure { Log.w(TAG, "glasses tts hint failed: ${it.message}") }
        return false
    }

    /**
     * 下发四类决策面板：确认窗（mode + 选项原文）+ 过程卡清单帧（选项列表 + 统一口径提示）。
     *
     * 两段配合：
     * - [TOPIC_TOOL_CONFIRM] 带 mode 与全部选项原文（尾部字段），眼镜端据此进入决策输入态
     *   （滑动/单击上行 [TOPIC_DECISION_INPUT]，点头/摇头仍走 IMU → result）；
     * - [GlassesProcessBridge.showPlanFrame] 带 AWAITING_CONFIRM + lines（选项 + 高亮/勾选标记）
     *   渲染同一张过程卡，卡身从「普通过程」原地变成「选择清单」。
     *
     * 文案口径（恒定，不随模式变）：滑动=选择、单击=打钩、点头=确认、摇头=放弃、说话=自述。
     */
    private fun sendGlassesDecision(id: String, d: GlassesDecision): Boolean {
        val s = GlassToolConfirmChannel.global.liveSession() ?: return false
        val link = s.cxrLink ?: return false
        if (GlassesHandshake.supports(LinkProtocol.Cap.TOOL_CONFIRM) == false) return false
        // 与二值选择题同套手势保活：点头提交/摇头放弃依赖 IMU 流活着。
        runCatching {
            com.rokidlab.phone.glasses.MotionRuleEngine.init(s.appContext)
            com.rokidlab.phone.glasses.MotionRuleEngine.start()
            val dr = s.imuLease.acquireChoice(id)
            Log.i(TAG, "decision lease acquire id=$id -> ${dr.reason}")
        }.onFailure { Log.w(TAG, "decision lease acquire failed: ${it.message}") }
        val gateToken = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        glassesChoiceGateToken[id] = gateToken
        val ok = runCatching {
            // 确认窗：id / tool / 问题 / mode / 选项原文（分类模式带 类标题|项 交错）
            // 兼容：旧眼镜端只读前 6 字段（到 optB），mode 读不懂 → 退化成二值放行，不崩。
            val caps = Caps()
            caps.write(id)
            caps.write(AskUser.TOOL_NAME)
            caps.write(glassesLabel(d.question))
            caps.write(d.mode)
            val payload = if (d.isCategory && d.categoryLabels.isNotEmpty()) {
                // 分类：第 5 字段写类标题（逗号分隔），第 6 字段写全部项原文（逗号分隔）
                caps.write(d.categoryLabels.joinToString(",") { glassesLabel(it) })
                d.options.joinToString(",") { glassesLabel(it) }
            } else {
                caps.write(glassesLabel(d.options.getOrNull(0).orEmpty()))
                d.options.drop(1).joinToString(",") { glassesLabel(it) }
            }
            caps.write(payload)
            val r = s.rawSendCustomCmd(link, LinkProtocol.TOPIC_TOOL_CONFIRM, caps)
            Log.i(TAG, "glasses decision sent (id=$id mode=${d.mode} n=${d.options.size}) -> $r")
            r >= 0
        }.onFailure {
            Log.w(TAG, "glasses decision send failed: ${it.message}")
            GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, gateToken)
        }.getOrDefault(false)
        if (ok) repaintDecisionPanel(id, d)
        return ok
    }

    /** 生成决策面板的 lines（状态|标题）+ 统一口径 hint，回投到过程卡（internal 供单测钉文案） */
    internal fun decisionLinesAndHint(d: GlassesDecision): Pair<String, String> {
        val rows = mutableListOf<String>()
        if (d.isCategory && d.categorySizes.isNotEmpty()) {
            var idx = 0
            for ((ci, size) in d.categorySizes.withIndex()) {
                val catLabel = d.categoryLabels.getOrNull(ci).orEmpty()
                val tail = if (ci == d.category) " ·当前类" else ""
                rows.add("todo|▸ $catLabel$tail")
                for (rel in 0 until size) {
                    val i = idx + rel  // 铺平后的绝对下标
                    val status = if (d.checked.contains(i)) "sel" else if (ci == d.category && i == d.highlight) "now" else "todo"
                    // title 只放纯文本；前缀（✓/→/☑/·）由眼镜端 lineText 统一按 status 加
                    rows.add("$status|${glassesLabel(d.options.getOrNull(i).orEmpty())}")
                }
                idx += size
            }
        } else {
            for ((i, opt) in d.options.withIndex()) {
                val status = if (d.checked.contains(i)) "sel" else if (i == d.highlight) "now" else "todo"
                rows.add("$status|${glassesLabel(opt)}")
            }
        }
        val hint = if (d.isCategory) {
            "[←→]换类 [↑↓]选 [单击]钩 [点头]确认 [摇头]放弃 [说话]自述"
        } else if (d.isMulti) {
            "[↑↓]选 [单击]钩 [点头]确认 [摇头]放弃 [说话]自述"
        } else {
            "[↑↓]选 [点头]确认 [摇头]放弃 [说话]自述"
        }
        return rows.joinToString("\n") to hint
    }

    /** 把当前决策状态回投到过程卡（每次滑动/勾选后刷新高亮与勾选态） */
    private fun repaintDecisionPanel(id: String, d: GlassesDecision) {
        val ctx = appContext ?: return
        val (lines, hint) = decisionLinesAndHint(d)
        val label = ctx.getString(R.string.ai_tool_ask_user_name)
        val detail = if (d.checked.isNotEmpty()) "已钩 ${d.checked.size} 项" else "待选择"
        GlassesProcessBridge.showPlanFrame(
            key = id,
            label = label,
            detail = detail,
            state = com.rokidlab.phone.ai.AgentStep.State.AWAITING_CONFIRM.name,
            lines = lines,
            hint = hint,
            dismissDelayMs = -1L,
        )
    }

    /**
     * 下发眼镜选择题。caps = [id, tool, summary, mode, optA, optB]，
     * 尾部三字段是 2026-12-04 选择题扩展，旧眼镜端读不到 ⇒ 退化成二值确认窗（无害）。
     */
    private fun sendGlassesChoice(id: String, question: AskUser.Question): Boolean {
        val s = GlassToolConfirmChannel.global.liveSession() ?: return false
        val link = s.cxrLink ?: return false
        if (GlassesHandshake.supports(LinkProtocol.Cap.TOOL_CONFIRM) == false) return false
        // 手势作答依赖 IMU 数据流 + 规则引擎活着（与工具确认同一套保活，见
        // MotionRuleEngine.ensureGestureAlive）：未武装时点头没反应，用户会对着选择题白等。
        // lease 改造 P3：按 id 租约保活，ask() 的 finally 对称归还（覆盖手机/眼镜作答/超时/中断）。
        // 失败只记日志，不影响选择题本身下发。
        runCatching {
            com.rokidlab.phone.glasses.MotionRuleEngine.init(s.appContext)
            com.rokidlab.phone.glasses.MotionRuleEngine.start()
            val d = s.imuLease.acquireChoice(id)
            Log.i(TAG, "choice lease acquire id=$id -> ${d.reason} ${s.imuLease.snapshot()}")
        }.onFailure { Log.w(TAG, "choice lease acquire failed: ${it.message}") }
        // 选择题同样是模态层：acquire 清场，避免 HUD/图片盖住题目。
        // token 存进映射，作答/超时/中断时原样归还（防与并发的工具确认串味）。
        val gateToken = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        glassesChoiceGateToken[id] = gateToken
        val a = glassesLabel(question.options[0].label)
        val b = glassesLabel(question.options[1].label)
        val summary = glassesLabel(question.text)
        return runCatching {
            val caps = Caps()
            caps.write(id)
            caps.write(AskUser.TOOL_NAME)
            caps.write(summary)
            caps.write(LinkProtocol.CONFIRM_MODE_CHOICE)
            caps.write(a)
            caps.write(b)
            val r = s.rawSendCustomCmd(link, LinkProtocol.TOPIC_TOOL_CONFIRM, caps)
            Log.i(TAG, "glasses choice sent (id=$id a=${a.take(12)} b=${b.take(12)}) -> $r")
            r >= 0
        }.onFailure {
            Log.w(TAG, "glasses choice send failed: ${it.message}")
            GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, gateToken)
        }.getOrDefault(false)
    }

    /** 眼镜端一行显示的文本上限（小屏，防止长题目/长选项铺屏 —— 今天的确认铺屏坑） */
    internal const val MAX_GLASSES_CHOICE_CHARS = 20

    /** 眼镜镜腿可枚举的候选项上限（超过则降级为 TTS 提醒看手机，见方案 §5.3） */
    internal const val MAX_GLASSES_DECISION_OPTIONS = 6

    /** ask() 里装配 GlassesDecision 用的四元组（mode + 铺平选项 + 分类尺寸 + 分类标题） */
    private data class Quad(
        val mode: String, val options: List<String>,
        val sizes: List<Int>, val labels: List<String>,
    )

    internal fun glassesLabel(raw: String): String = raw.trim().take(MAX_GLASSES_CHOICE_CHARS)

    /**
     * 二值作答 → 选项原文（纯函数，可 JVM 单测）：
     * yes（点头）= A，no（摇头）= B；无映射返回 null（调用方忽略）。
     */
    internal fun choiceLabel(options: Pair<String, String>?, yes: Boolean): String? =
        if (yes) options?.first else options?.second

    /**
     * 是否有等待中的眼镜决策（MotionRuleEngine 手势接管的生效条件之一）：
     * 历史二值 choice 与 2026-12-17 四类决策（waiter.decision）都算。
     */
    fun glassesChoicePending(): Boolean =
        glassesChoiceOptions.isNotEmpty() || pending.values.any { it.decision != null }

    /**
     * 眼镜手势作答（由 MotionRuleEngine 检测到点头/摇头时调用，worker 线程）。
     *
     * 统一口径（2026-12-17）：
     * - 历史二值 choice：点头=A、摇头=B（保留现网口径）；
     * - 四类决策（decision != null）：**点头=最终确认（提交当前高亮/勾选），摇头=放弃整题**。
     *
     * @param yes true=点头；false=摇头
     */
    fun resolveByMotion(yes: Boolean): Boolean {
        // 优先扩展决策态（与 glassesChoiceOptions 互斥：一个 id 不会同时在两处）
        val decisionId = pending.entries.firstOrNull { it.value.decision != null }?.key
        if (decisionId != null) {
            val d = pending[decisionId]!!.decision!!
            Log.i(TAG, "resolve decision by motion (id=$decisionId yes=$yes mode=${d.mode})")
            if (yes) commitDecision(decisionId) else abandonDecision(decisionId)
            return true
        }
        val id = glassesChoiceOptions.keys.firstOrNull() ?: return false
        Log.i(TAG, "resolve choice by motion (id=$id yes=$yes)")
        onGlassesAnswer(id, yes, timedOut = false)
        return true
    }

    /**
     * 眼镜端滑动/单击输入（由 CxrLHiRokidSession 收到 [LinkProtocol.TOPIC_DECISION_INPUT] 分流过来）。
     *
     * action 与 value 见 [LinkProtocol.TOPIC_DECISION_INPUT] 协议定义。
     * 只更新手机端状态并回投面板，绝不 countDown —— 提交只有点头/手机点选/语音作答。
     */
    fun onDecisionInput(id: String, action: String, value: String): Boolean {
        val d = pending[id]?.decision ?: run {
            Log.w(TAG, "decision input for unknown/expired id=$id")
            return false
        }
        when (action) {
            "move" -> {
                if (d.isCategory) {
                    val range = d.currentCategoryRange()
                    val delta = value.toIntOrNull() ?: 1
                    d.highlight = (d.highlight + delta).coerceIn(range.first, range.last)
                } else {
                    val delta = value.toIntOrNull() ?: 1
                    d.highlight = (d.highlight + delta).coerceIn(0, d.options.size - 1)
                }
            }
            "category" -> {
                if (d.isCategory && d.categorySizes.isNotEmpty()) {
                    val delta = value.toIntOrNull() ?: 1
                    val next = (d.category + delta).coerceIn(0, d.categorySizes.size - 1)
                    if (next != d.category) {
                        d.category = next
                        d.highlight = d.currentCategoryRange().first
                    }
                }
            }
            "toggle" -> {
                if (d.isMulti || d.isCategory) {
                    if (d.checked.contains(d.highlight)) d.checked.remove(d.highlight)
                    else d.checked.add(d.highlight)
                }
            }
        }
        repaintDecisionPanel(id, d)
        Log.i(TAG, "decision input (id=$id action=$action value=$value -> hl=${d.highlight} checked=${d.checked.size} cat=${d.category})")
        return true
    }

    /** 点头：按当前高亮/勾选提交整组（分类模式只提交已勾选项） */
    private fun commitDecision(id: String) {
        val w = pending[id] ?: return
        val d = w.decision ?: return
        val selected = if (d.checked.isNotEmpty()) {
            d.checked.sorted().mapNotNull { d.options.getOrNull(it) }
        } else {
            // 单选未打钩：提交当前高亮项（choice_list / 未勾选的 multi）
            d.options.getOrNull(d.highlight)?.let { listOf(it) } ?: emptyList()
        }
        val claimed = onAnswer(id, declined = false, selected = selected, freeText = "")
        if (claimed) finishDecision(id, "commit selected=${selected.size}")
    }

    /** 摇头：放弃整题（declined=true），绝不臆测成选了某项 */
    private fun abandonDecision(id: String) {
        if (onAnswer(id, declined = true, selected = emptyList(), freeText = "")) {
            finishDecision(id, "abandoned")
        }
    }

    /** 决策结算公共收尾：归还显示闸门 + 关眼镜窗 */
    private fun finishDecision(id: String, reason: String) {
        releaseGate(id)
        notifyGlassesClose(id)
        Log.i(TAG, "decision finished (id=$id $reason)")
    }

    /**
     * 决策期语音自由作答（由 dispatchGlassesAsrText 在决策等待期调用）：
     * 把 ASR 原文填进 [Answer.freeText] 回原题，不新开对话轮。
     * @return true = 有等待中的题并已认领
     */
    fun answerFreeText(text: String): Boolean {
        val id = pending.keys.firstOrNull() ?: return false
        val claimed = onAnswer(id, declined = false, selected = emptyList(), freeText = text)
        if (claimed) {
            finishDecision(id, "freeText=${text.take(20)}")
            Log.i(TAG, "decision answered by voice (id=$id)")
        }
        return claimed
    }

    /** 是否有等待中的题（语音作答拦截用，历史 choice + 四类决策 + 手机弹窗都算） */
    fun hasPendingForVoice(): Boolean = pending.isNotEmpty()

    /**
     * 眼镜端作答回执（由 CxrLHiRokidSession 按 `au-` 前缀分流过来，binder 线程）。
     * 仅用于历史二值 choice；扩展决策走 [resolveByMotion] / [onDecisionInput]。
     */
    fun onGlassesAnswer(id: String, yes: Boolean, timedOut: Boolean = false) {
        if (timedOut) {
            Log.i(TAG, "glasses choice timed out (id=$id), no answer assumed")
            releaseGate(id)
            glassesChoiceOptions.remove(id)
            notifyGlassesClose(id)
            return
        }
        // 扩展决策态：点头/摇头已由 resolveByMotion 分派，不经过本路径。
        // 若真走到这里（旧端只发 yes/no 不带 mode 语义），按统一口径兜底：yes=提交、no=放弃。
        if (pending[id]?.decision != null) {
            if (yes) commitDecision(id) else abandonDecision(id)
            return
        }
        val w = pending[id] ?: run {
            Log.w(TAG, "glasses answer for unknown/expired id=$id")
            notifyGlassesClose(id)
            return
        }
        val selected = glassesChoiceOptions[id]
        val label = choiceLabel(selected, yes)
        if (label == null) {
            Log.w(TAG, "glasses answer id=$id has no mapped options")
            return
        }
        val claimed = onAnswer(id, declined = false, selected = listOf(label), freeText = "")
        if (claimed) {
            Log.i(TAG, "glasses choice answered (id=$id yes=$yes -> $label)")
        }
        releaseGate(id)
        notifyGlassesClose(id)
    }

    /** 眼镜选择题 id → (A, B) 原文标签（作答时按 yes/no 取回原文回填给模型） */
    private val glassesChoiceOptions = ConcurrentHashMap<String, Pair<String, String>>()

    /** 眼镜选择题 id → 显示闸门 token（作答/超时/中断时原样归还） */
    private val glassesChoiceGateToken = ConcurrentHashMap<String, Long>()

    /** 归还选择题的显示占用并清理映射（幂等） */
    private fun releaseGate(id: String) {
        val token = glassesChoiceGateToken.remove(id) ?: return
        GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, token)
    }

    /** 通知眼镜端关闭选择题悬浮窗（手势应答不经眼镜端按键路径，须显式清窗） */
    private fun notifyGlassesClose(id: String) {
        runCatching {
            val s = GlassToolConfirmChannel.global.liveSession() ?: return
            val link = s.cxrLink ?: return
            val caps = Caps()
            caps.write(id)
            s.rawSendCustomCmd(link, LinkProtocol.TOPIC_TOOL_CONFIRM_CLOSE, caps)
        }.onFailure { Log.w(TAG, "glasses choice close failed: ${it.message}") }
    }

    /**
     * 用户作答回执（由 [AskUserActivity] 调用，主线程）。
     *
     * @return true = 被认领；false = 已超时/已被中止 ⇒ 界面应给"已过期"反馈，
     *   而不是静默关闭（2026-10-13 审计修 M2）。
     */
    fun onAnswer(requestId: String, declined: Boolean, selected: List<String>, freeText: String): Boolean {
        val w = pending.remove(requestId) ?: run {
            Log.w(TAG, "ask result for unknown/expired id=$requestId")
            return false
        }
        w.answer = Answer(declined, selected, freeText)
        w.latch.countDown()
        Log.i(TAG, "ask result (id=$requestId declined=$declined selected=${selected.size} free=${freeText.isNotEmpty()})")
        return true
    }

    /**
     * 页面被系统回收而**没有**作答：按「没问到」处理（≠ 跳过），等待方拿到 null 走超时文案。
     *
     * @return true = 被认领（对应等待者还在）
     */
    fun onDismiss(requestId: String): Boolean {
        val w = pending.remove(requestId) ?: return false
        w.dismissed = true
        w.latch.countDown()
        Log.w(TAG, "ask dialog dismissed without answer (id=$requestId)")
        return true
    }

    /**
     * 清空全部等待中的作答（App 切后台拉不起界面、连接流程重启等场景），
     * 避免工具循环白挂满 120s。与 [PhoneToolConfirmChannel.abortAll] 对称。
     */
    fun abortAll() {
        val n = pending.size
        pending.keys.forEach { notifyGlassesClose(it) }
        pending.values.forEach { it.latch.countDown() }
        pending.clear()
        glassesChoiceOptions.clear()
        if (n > 0) {
            GlassesDisplayGate.clearAll("ask abortAll")
            Log.w(TAG, "aborted $n pending asks")
        }
    }
}
