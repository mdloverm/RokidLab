package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.R
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.GlassesDisplayGate
import com.rokidlab.phone.glasses.GlassesHandshake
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
        // 眼镜选择题：恰好 2 项时把 A/B 原文记下来，作答时回填给模型。
        if (question.options.size == 2) {
            glassesChoiceOptions[id] = question.options[0].label to question.options[1].label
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
        if (id != null && question.options.size == 2) {
            if (sendGlassesChoice(id, question)) return true
        }
        // 兜底：选择题下发失败或不支持 → 纯 TTS 提醒看手机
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

    internal fun glassesLabel(raw: String): String = raw.trim().take(MAX_GLASSES_CHOICE_CHARS)

    /**
     * 二值作答 → 选项原文（纯函数，可 JVM 单测）：
     * yes（点头）= A，no（摇头）= B；无映射返回 null（调用方忽略）。
     */
    internal fun choiceLabel(options: Pair<String, String>?, yes: Boolean): String? =
        if (yes) options?.first else options?.second

    /**
     * 是否有等待中的眼镜选择题（MotionRuleEngine v2c 手势接管的生效条件之一）：
     * 手势引擎在工具确认 pending 之后检查本项，把点头/摇头映射成选 A/选 B。
     */
    fun glassesChoicePending(): Boolean = glassesChoiceOptions.isNotEmpty()

    /**
     * 眼镜选择题的手势作答（由 MotionRuleEngine 检测到点头/摇头时调用，worker 线程）。
     * @param yes true = 点头 = 选第一个选项；false = 摇头 = 选第二个选项
     * @return true = 有等待中的选择题并已按手势回执；false = 无（手势无效果）
     */
    fun resolveByMotion(yes: Boolean): Boolean {
        // 取最早挂起的一题（正常至多一个；并发多个按插入序）——ConcurrentHashMap
        // 无顺序保证，这里只需任意一个有效作答，多题并发本就是异常场景。
        val id = glassesChoiceOptions.keys.firstOrNull() ?: return false
        Log.i(TAG, "resolve choice by motion (id=$id yes=$yes)")
        onGlassesAnswer(id, yes, timedOut = false)
        return true
    }

    /**
     * 眼镜端作答回执（由 CxrLHiRokidSession 按 `au-` 前缀分流过来，binder 线程）。
     * @param yes true = 点头 = 选第一个选项；false = 摇头 = 选第二个选项
     * @param timedOut 眼镜端 30s 窗口到时未作答——不臆测成选 B，等手机或走 120s 超时
     */
    fun onGlassesAnswer(id: String, yes: Boolean, timedOut: Boolean = false) {
        if (timedOut) {
            // 超时关窗即可，绝不把"没作答"当成"选了 B"（AskUser.TIMEOUT_NOTE 契约）
            Log.i(TAG, "glasses choice timed out (id=$id), no answer assumed")
            releaseGate(id)
            glassesChoiceOptions.remove(id)
            notifyGlassesClose(id)
            return
        }
        val w = pending[id] ?: run {
            Log.w(TAG, "glasses answer for unknown/expired id=$id")
            // 仍要通知眼镜关窗（可能手机已先作答，眼镜窗还挂着）
            notifyGlassesClose(id)
            return
        }
        val selected = glassesChoiceOptions[id]
        val label = choiceLabel(selected, yes)
        if (label == null) {
            Log.w(TAG, "glasses answer id=$id has no mapped options")
            return
        }
        // 走与手机点选相同的认领路径：onAnswer 会 remove waiter + countDown。
        // 手机已先作答时这里拿到 false（expired），天然实现"先到先得"。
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
