package com.rokidlab.phone.ai

import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.approval.ApprovalGate
import com.rokidlab.phone.glasses.CxrLHiRokidSession
import com.rokidlab.phone.glasses.GlassesDisplayGate
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.LinkProtocol
import com.rokidlab.phone.glasses.MotionBuffer
import com.rokidlab.phone.glasses.MotionRuleEngine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * L4 agent/GlassToolConfirmChannel —— 副作用工具的眼镜端确认通道（Phase 4）。
 *
 * 下行：[LinkProtocol.TOPIC_TOOL_CONFIRM]（caps = [requestId, 工具名, 摘要]），
 *   眼镜端悬浮层显示摘要 + TTS 播报，短按 = 允许 / 双击·长按 = 取消，30s 无回执 = 超时（非取消）。
 * 上行：[LinkProtocol.TOPIC_TOOL_CONFIRM_RESULT]（caps = [requestId, "yes"/"no"]），
 *   由 CxrLHiRokidSession.registerGlobalCmdListener 回调 [onResult]。
 *
 * 未连接 / 眼镜端旧版（未订阅确认通道）时 → [isAvailable] 为 false，由 [ApprovalGate]
 * 改问**手机端通道**（[PhoneToolConfirmChannel]，见 `ApprovalGate.activeChannel`）；
 * 两条通道都不可用时才按工具声明的 `ToolConfirmPolicy` 分流（PROCEED 放行 / BLOCK 拒绝）。
 * 已发送但 30s 无回执 → [confirmOutcome] 返回 `NOT_ANSWERED`（allowed=false, cancelled=false），
 * 闸门同样按"没问到"处理（仅眼镜端显式回"no"才算用户取消 → 拒绝）。
 * 本通道**常驻**（见 [global]），会话上线时 [bind]、下线时 [unbind]，只要求眼镜在线即可用。
 *
 * ★ 「是否被取消」挂在**本次**的 waiter 上、随 [confirmOutcome] 一起返回，
 * 而不是存在通道字段里 —— 并发多个确认时（主循环两级泳道会同时弹确认）
 * 兄弟调用不会把彼此的取消标志复位。
 *
 * ★ 本类只负责**传输**：给用户看的操作摘要在调用时由闸门传入（[confirm] 的 `prompt` 参数），
 *   不再自己从 args 拼 —— 摘要的唯一产地是工具自己的 `ToolEntry.summarize`。
 */
internal class GlassToolConfirmChannel : ApprovalGate.ConfirmResolver {

    companion object {
        private const val TAG = "ToolConfirm"
        /** 手机端等待上限：略大于眼镜端 30s 窗口，让「超时取消」回执先到达 */
        private const val CONFIRM_TIMEOUT_MS = 35_000L

        /** 眼镜提示里工具名的字符上限：一句简单的话，超过就截断（≈10 个汉字） */
        private const val MAX_GLASSES_NAME_CHARS = 20

        /** 计划批准确认的 id 前缀（区别于 `tc-` 工具确认 / `au-` 选择题） */
        const val PLAN_ID_PREFIX = "pc"

        /**
         * 全局唯一通道（常驻）：**动态绑定当前会话**。
         *
         * 旧实现 = 会话实例 + Session.init 注入 / cleanup 置 null。实测踩坑：
         * `ApprovalGate: audit: source=conversation tool=call_phone risk=EXTERNAL_SIDE_EFFECT -> ALLOW`
         * （改造前日志 TAG 为 `ToolPolicy`；21:04:42，用户已授予电话权限却只能退回拨号盘）——会话生命周期抖动（重连/重建/cleanup）后
         * 通道就变成了 null。现在通道常驻，只要眼镜会话在线就可用。
         */
        val global: GlassToolConfirmChannel by lazy { GlassToolConfirmChannel() }

        /**
         * 活着的会话（按登记先后）。**不能只记一个**：实测存在「探针会话建立→3ms 后释放」的抖动
         * （21:22:48.154 bind、.157 unbind），单变量会被它清空，而真正在用的会话就被漏掉 →
         * `call_phone -> DENY (no confirmation channel)`。
         */
        private val liveSessions = java.util.concurrent.CopyOnWriteArrayList<CxrLHiRokidSession>()

        /** 会话建立：登记（重复登记时移到队尾 = 最新优先） */
        fun bind(session: CxrLHiRokidSession) {
            liveSessions.remove(session)
            liveSessions.add(session)
            Log.i(TAG, "confirm channel bound (live=${liveSessions.size})")
        }

        /** 会话释放：只摘掉自己，其它活会话仍可用 */
        fun unbind(session: CxrLHiRokidSession) {
            if (liveSessions.remove(session)) {
                Log.i(TAG, "confirm channel unbound (live=${liveSessions.size})")
            }
        }

        /**
         * 应用级会话兜底（由 [com.rokidlab.phone.app.LabApplication.setCxrL] 注入）。
         *
         * ★ 为什么必须有：登记表 [liveSessions] 是**生命周期登记**，会被 `cleanup()` 摘掉；
         * 而 `cleanup()` 在「重连 / 重授权」流程里**每一轮都会调一次**
         * （`ConnectionService.connectAndRunCustomAppOperation()` 第一行就是 `session.cleanup()`），
         * 清理完又用**同一个实例**重连，而 `bind()` 只在构造器的 `init` 里跑过一次
         * → 登记表被清空且**永不再填**。
         * 实测症状（2026-09-12 12:07:13）：`after ensureGlassesLinkRunning: capSupport=true session=false`
         * —— 眼镜端握手都收到了（眼镜在线、RokidLink 在跑），却因登记表为空被判「眼镜端未连接」，
         * 图片下发被直接丢弃。应用单例持有的是**当前真正在用**的会话，用它兜底可一次性消除这类"登记漂移"。
         *
         * 返回 null / 已断开的旧会话都安全：取值处仍有 `cxrlReady && cxrLink != null` 校验。
         */
        @Volatile
        var appSessionProvider: (() -> CxrLHiRokidSession?)? = null
    }

    /** 当前会话：优先最新的「已连接且 CXR link 可用」者 → 最新登记项 → 应用单例兜底 */
    private val session: CxrLHiRokidSession?
        get() = liveSessions.lastOrNull { it.cxrlReady && it.cxrLink != null }
            ?: liveSessions.lastOrNull()
            ?: appSessionProvider?.invoke()

    /**
     * 供其它下行通道（如 `show_image` 图片下发）复用的当前可用会话。
     * 仅返回「已连接且 CXR link 可用」者；无在线会话时返回 null（调用方静默跳过）。
     */
    fun liveSession(): CxrLHiRokidSession? =
        session?.takeIf { it.cxrlReady && it.cxrLink != null }

    /** 审计标识：日志里区分"这次问的是眼镜还是手机"（手机通道是 `phone`） */
    override val channelId: String = "glass"

    private val seq = AtomicLong(0)
    private val pending = ConcurrentHashMap<String, ConfirmWaiter>()

    /**
     * 一次确认的等待者。**取消标志挂在 waiter 上而不是通道上** ——
     * 主循环会并发发射多个工具，通道级标志会被兄弟调用的 [confirm] 入口复位，
     * 导致"用户已取消"被读成"没问到" ⇒ 副作用按 PROCEED 静默放行。
     */
    private class ConfirmWaiter {
        val createdAt = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        @Volatile var allowed = false

        /** 眼镜端回执「no」= 用户显式取消（区别于超时/链路不可用） */
        @Volatile var cancelled = false

        /** 等待被中止（用户叫停/代际被抢占）—— 必须拒绝，不得按 PROCEED 放行 */
        @Volatile var aborted = false

        /**
         * 眼镜端 30s 窗口超时（verdict="timeout"，2026-12-17 拆出）：
         * 与「用户摇头」区分开 —— 计划批准侧超时 ≠ 放弃（回到「待批准」）；
         * 工具侧仍按旧语义视作「没放行」（见 [confirmInternal] 的 timeoutAsCancel）。
         */
        @Volatile var timedOut = false
    }

    override fun isAvailable(): Boolean {
        val s = session ?: return false
        // 确认指令走 CXR 通道：只要求会话在线 + CXR link 可用。
        // （旧实现额外要求 glassBtConnected，蓝牙链路抖动时会误判「无确认通道」→ 打电话被策略挡）
        if (!(s.cxrlReady && s.cxrLink != null)) return false
        // 插播 B：眼镜端已明确不支持确认通道（旧版 v1，握手超时判定）时直接判不可用，
        // 让 ApprovalGate 立刻按「无通道」降级放行，而不是白等 35s 超时。
        // 尚未握手（null）时走乐观路径——依赖眼镜端 30s 窗口兜底。
        return GlassesHandshake.supports(LinkProtocol.Cap.TOOL_CONFIRM) != false
    }

    /**
     * 阻塞等待眼镜端用户确认（调用方均为后台线程：对话 runTool / ToolGateway）。
     * 返回 true = 用户短按允许；false = 双击/长按取消、超时或链路不可用。
     *
     * @param prompt 给用户看的操作摘要，由 [ApprovalGate] 传入（其产地是
     *   [com.rokidlab.phone.ai.tools.ToolEntry.summarize]，与工具定义同源）——
     *   本类只负责传输，不再自己从 args 拼。
     */
    override fun confirm(toolName: String, prompt: String): Boolean =
        confirm(toolName, prompt, CONFIRM_TIMEOUT_MS)

    /**
     * 带等待上限的版本（闸门按来源收紧窗口，如 AIUI 页面路径 18s，见 ApprovalGate R7 注释）。
     * 上限只**收紧**不放宽：取 `min(maxWaitMs, 本通道 35s)`。
     */
    override fun confirm(toolName: String, prompt: String, maxWaitMs: Long): Boolean =
        confirmOutcome(toolName, prompt, maxWaitMs).allowed

    /**
     * ★ 闸门唯一调用的入口：一次确认的**结果 + 是否被显式取消**打包返回。
     *
     * 取消标志从**本次**的 [ConfirmWaiter] 上读，而不是通道的实例字段 ——
     * 并发多个确认时（主循环的两级泳道会同时弹两个确认），兄弟调用的复位不会串味到这里。
     */
    override fun confirmOutcome(
        toolName: String,
        prompt: String,
        maxWaitMs: Long,
    ): ApprovalGate.ConfirmOutcome =
        confirmInternal(
            idPrefix = "tc",
            toolName = toolName,
            prompt = prompt,
            maxWaitMs = maxWaitMs,
            glassSummaryOverride = null,
            timeoutAsCancel = true,
        )

    /**
     * 计划模式「批准执行」确认（2026-12-17）：复用本通道的 TTS / 手势 / 按键 / 超时全套机制，
     * 但有三点不同（都用参数化开关，**不改工具确认的既有语义**）：
     *  - id 前缀 `pc-`（日志与 `resolvePlan` / `dismissPlan` 按前缀命中）；
     *  - 眼镜 TTS 摘要用 [glassSummary]（「批准执行计划」），不走 `glassesPrompt`（「执行「工具名」」）；
     *  - 眼镜端 30s 超时返回 [ApprovalGate.ConfirmOutcome.NOT_ANSWERED]（= 没问到），
     *    与「摇头 = 用户显式放弃」区分开 —— 计划超时不放弃，回到「待批准」。
     */
    fun confirmPlan(
        prompt: String,
        maxWaitMs: Long,
        glassSummary: String,
    ): ApprovalGate.ConfirmOutcome =
        confirmInternal(
            idPrefix = PLAN_ID_PREFIX,
            toolName = "plan_execute",
            prompt = prompt,
            maxWaitMs = maxWaitMs,
            glassSummaryOverride = glassSummary,
            timeoutAsCancel = false,
        )

    private fun confirmInternal(
        idPrefix: String,
        toolName: String,
        prompt: String,
        maxWaitMs: Long,
        glassSummaryOverride: String?,
        timeoutAsCancel: Boolean,
    ): ApprovalGate.ConfirmOutcome {
        val s = session
        val link = s?.cxrLink
        if (s == null || link == null || !isAvailable()) {
            Log.w(TAG, "confirm request rejected: link not ready")
            return ApprovalGate.ConfirmOutcome.NOT_ANSWERED
        }
        val id = "$idPrefix-${System.currentTimeMillis()}-${seq.incrementAndGet()}"
        // lease 改造 P3：按 id 租约保活（与手机通道同 owner 前缀、靠 id 隔离并发确认），
        // finally 对称归还。无在线眼镜时内部自行空转，本机模式零影响。
        ensureApprovalGestureAlive(s, id)
        // P0 显示调度：确认是最高优先级模态层，登场即抢占屏幕（收起图片/HUD）。
        // token 必须在 finally 原样归还——代际错配的迟到 release 会被 gate 忽略。
        val gateToken = GlassesDisplayGate.acquire(GlassesDisplayGate.Layer.CONFIRM)
        val waiter = ConfirmWaiter()
        pending[id] = waiter
        val wait = minOf(maxWaitMs, CONFIRM_TIMEOUT_MS)
        return try {
            val caps = Caps()
            caps.write(id)
            caps.write(toolName)
            caps.write(glassSummaryOverride ?: glassesPrompt(toolName, s.appContext))
            val r = s.rawSendCustomCmd(link, LinkProtocol.TOPIC_TOOL_CONFIRM, caps)
            Log.i(TAG, "confirm request sent (id=$id tool=$toolName wait=${wait / 1000}s) -> $r")
            if (r < 0) {
                Log.w(TAG, "confirm request send failed -> deny")
                return ApprovalGate.ConfirmOutcome.NOT_ANSWERED
            }
            if (!waiter.latch.await(wait, TimeUnit.MILLISECONDS)) {
                // 超时：latch 被 abortAll 兜底 countDown 时也走这里，那不是"用户取消"
                Log.w(TAG, "confirm timeout (id=$id) -> deny")
                ApprovalGate.ConfirmOutcome.NOT_ANSWERED
            } else if (waiter.aborted) {
                // ★ 2026-10-13 审计修 H1：被中止（用户叫停/代际抢占）≠ 没问到 —— 一律拒绝
                Log.i(TAG, "confirm aborted by user stop (id=$id) -> deny")
                ApprovalGate.ConfirmOutcome.ABORTED
            } else if (waiter.timedOut) {
                // 眼镜端 30s 窗口超时：工具侧保持旧口径「没放行 = 取消」，
                // 计划批准侧返回 NOT_ANSWERED（超时 ≠ 放弃，见 [confirmPlan]）
                Log.i(TAG, "confirm glasses timeout (id=$id, timeoutAsCancel=$timeoutAsCancel)")
                if (timeoutAsCancel) ApprovalGate.ConfirmOutcome(allowed = false, cancelled = true)
                else ApprovalGate.ConfirmOutcome.NOT_ANSWERED
            } else {
                ApprovalGate.ConfirmOutcome(waiter.allowed, waiter.cancelled)
            }
        } catch (e: InterruptedException) {
            // ★ 同上：协程取消翻译成线程中断 = 用户叫停 ⇒ 报"被中止"，闸门拒绝执行
            Thread.currentThread().interrupt()
            ApprovalGate.ConfirmOutcome.ABORTED
        } finally {
            pending.remove(id)
            // lease 改造 P3：归还本次确认的手势租约（与手机通道对称，回执/超时/叫停/中断全覆盖）
            MotionRuleEngine.releaseGestureLease(id)
            // P0：归还显示占用（幂等 + token 校验，回执/超时/叫停/中断全覆盖）
            GlassesDisplayGate.release(GlassesDisplayGate.Layer.CONFIRM, gateToken)
            // ★ 2026-10-17 二轮审计补：审批结算（应答/超时/叫停）即清 armed 戳。
            //   armed 的语义是「挡住触发这次审批的那次手势」，审批结束就该作废 ——
            //   残留的旧戳会过滤掉时间戳更早的新手势；对话路径的审批不经 fire() 重设，
            //   眼镜端时间轴一旦重置（重启）旧戳就会把全部新手势滤成"永远漏判"。
            MotionRuleEngine.clearGestureArming()
        }
    }

    /**
     * 审批手势保活：眼镜端「点头=确认、摇头=取消」（MotionRuleEngine v2c）依赖
     * 「IMU 数据流 + 规则引擎」活着，但二者的启动点（CUSTOMAPP 会话就绪 onOpenAppResult /
     * 头动工具懒重启）与确认通道（只要求链路在线）生命周期不同步 —— 普通对话路径弹确认时
     * 两者可能都没起，用户点头没反应，只能干等 30s 超时。
     * 发确认请求前兜底拉起：init/start 幂等；IMU 缓冲陈旧 >15s 才补发 imu_start
     * （眼镜端对重复 start 幂等，与 probe 兜底同判据）。失败只记日志不阻塞确认本身。
     */
    private fun ensureApprovalGestureAlive(s: CxrLHiRokidSession, leaseOwnerId: String) {
        runCatching {
            MotionRuleEngine.init(s.appContext)
            MotionRuleEngine.start()
            // lease 改造 P3：无条件 acquire 交互租约，替代旧的「stale>15s 才发 imu_start」。
            // 与手机通道共用 owner 前缀、靠 id 隔离；keepAlive 由 reconcile 从 RESIDENT 租约算。
            val d = s.imuLease.acquireConfirm(leaseOwnerId)
            Log.i(TAG, "approval gesture lease acquire id=$leaseOwnerId -> ${d.reason} ${s.imuLease.snapshot()}")
        }.onFailure { Log.w(TAG, "approval gesture lease acquire failed", it) }
    }

    /** 眼镜端确认结果回执（由 Session 全局指令监听回调，binder 线程安全）。 */
    fun onResult(id: String, allowed: Boolean, timedOut: Boolean = false) {
        val w = pending.remove(id) ?: run {
            Log.w(TAG, "confirm result for unknown/expired id=$id")
            return
        }
        w.allowed = allowed
        // 眼镜端回执「no」= 用户显式取消；「timeout」= 没作答（是否按取消处理由调用方口径定）
        w.timedOut = timedOut
        w.cancelled = !allowed && !timedOut
        w.latch.countDown()
        Log.i(TAG, "confirm result (id=$id allowed=$allowed timedOut=$timedOut)")
    }

    /** 是否有等待中的计划批准确认（`pc-` 前缀） */
    fun hasPendingPlanConfirm(): Boolean = pending.keys.any { it.startsWith("$PLAN_ID_PREFIX-") }

    /**
     * 程序化应答计划批准确认（语音「批准执行 / 放弃计划」、手机横幅批准等路径）：
     * 只解除 `pc-` 前缀的等待者并通知眼镜端关掉待应答态（停 TTS 窗口/手势租约），
     * 不动正在等待的工具确认（`tc-`）。
     *
     * @return true = 确实解除了至少一个等待中的计划确认
     */
    fun resolvePlanConfirm(allowed: Boolean): Boolean {
        val ids = pending.keys.filter { it.startsWith("$PLAN_ID_PREFIX-") }
        if (ids.isEmpty()) return false
        ids.forEach { id ->
            onResult(id, allowed)
            notifyGlassesClose(id)
        }
        Log.i(TAG, "resolvePlanConfirm allowed=$allowed ids=$ids")
        return true
    }

    /**
     * 中性撤销计划批准确认（新一轮生成开始 / 用户叫停 / 手机端直接批准了横幅）：
     * 等待方拿到 [ApprovalGate.ConfirmOutcome.ABORTED]（既不是允许也不是用户放弃），
     * 由调用方按「不做动作、不留待应答态」处理。
     */
    fun dismissPlanConfirm() {
        val ids = pending.keys.filter { it.startsWith("$PLAN_ID_PREFIX-") }
        if (ids.isEmpty()) return
        ids.forEach { id ->
            val w = pending.remove(id) ?: return@forEach
            w.allowed = false
            w.cancelled = false
            w.aborted = true
            w.latch.countDown()
            notifyGlassesClose(id)
        }
        Log.i(TAG, "dismissPlanConfirm ids=$ids")
    }

    /**
     * 是否有等待中的眼镜端确认（v2c 审批手势的生效条件）：
     * MotionRuleEngine 只在「审批弹窗确实在等用户答复」期间才把手势映射为确认/取消，
     * 平时的点头摇头绝不触碰审批 —— 防误触的边界就在这一查。
     */
    fun approvalPending(): Boolean = pending.isNotEmpty()

    /**
     * v2c 审批手势解除：MotionRuleEngine 检测到点头（=允许）/摇头（=取消）时调用。
     * 只解除**最早**挂起的确认（正常时刻至多一个；并发多个时按排队先后）。
     *
     * @return true = 成功解除（有 pending 且已按手势回执）；false = 无等待中的确认，手势无效果
     */
    fun resolveByMotion(allowed: Boolean): Boolean {
        val earliest = pending.entries.minByOrNull { it.value.createdAt }?.key ?: return false
        Log.i(TAG, "resolve by motion (allowed=$allowed id=$earliest)")
        onResult(earliest, allowed)
        notifyGlassesClose(earliest)
        return true
    }

    /**
     * 通知眼镜端关闭确认悬浮窗：手势应答发生在手机端，眼镜端按键路径的 respond() 不会跑，
     * 不通知的话悬浮窗要挂满 30s 超时才消失。旧版眼镜端未订阅此 topic —— 发送失败静默，
     * 悬浮窗仍由眼镜端 30s 超时兜底。
     */
    private fun notifyGlassesClose(id: String) {
        runCatching {
            val s = session ?: return
            val link = s.cxrLink ?: return
            val caps = Caps()
            caps.write(id)
            val r = s.rawSendCustomCmd(link, LinkProtocol.TOPIC_TOOL_CONFIRM_CLOSE, caps)
            Log.i(TAG, "notify glasses close (id=$id) -> $r")
        }.onFailure { Log.w(TAG, "notify glasses close failed", it) }
    }

    /**
     * 清空全部等待中的确认（连接断开 / Session.cleanup 时调用，避免线程挂满 35s）。
     *
     * @param aborted true = **用户叫停/任务被抢占**（`AiConversationService` 的
     *   `abortCurrentAi` 与新代际抢占）—— 等待方拿到"被中止"，闸门一律拒绝执行；
     *   false（默认）= 通道消失（断连 / cleanup）—— 判为"没问到"按工具声明分流，
     *   **不会**被误读成"用户取消了"。
     *   ⚠️ 两者必须分开：断连是环境问题（按声明分流），叫停是用户意图（绝不执行）。
     */
    fun abortAll(aborted: Boolean = false) {
        val n = pending.size
        // ★ 2026-10-17 二轮审计补：叫停/抢占/清理也要通知眼镜端关掉确认悬浮层 ——
        //   手势应答路径有 notifyGlassesClose（respond 成功时），本函数原先不通知，
        //   眼镜端悬浮层要挂满 30s 超时才消失（视觉残留）。旧端未订阅此 topic →
        //   发送失败静默，仍有眼镜端 30s 超时兜底，无风险。
        pending.keys.forEach { notifyGlassesClose(it) }
        pending.values.forEach {
            it.cancelled = false
            it.aborted = aborted
            it.latch.countDown()
        }
        pending.clear()
        if (n > 0) {
            // P0：叫停/清理必须同时解除显示占用，否则屏幕永久锁在"确认优先"态
            GlassesDisplayGate.clearAll("confirm abortAll (aborted=$aborted)")
            Log.w(TAG, "aborted $n pending confirmations (aborted=$aborted)")
        }
    }

    // 操作摘要不再由本类生成：闸门把 ToolEntry.summarize 的产物随 confirm(prompt) 传进来，
    // 「摘要产地唯一」这条约束由 ApprovalGate 保证（见类注释）。

    /**
     * 眼镜端点头确认的提示语（2026-12-04）：**一句简单的话，只说要做什么，不说细节**。
     *
     * ## 为什么不直接下发闸门传来的 [prompt]
     * 契约里 prompt 是「一句话摘要」，但 [com.rokidlab.phone.ai.approval.ShellStageGuard]
     * 会把它拼成 `头 + reviewSummary`，而 `reviewSummary` 含**每条危险阶段的完整命令原文**；
     * `install_packages` 的摘要也会把所有包名 join 进来。这些都直接铺到眼镜悬浮窗
     * （22sp + WRAP_CONTENT，无截断）并由 TTS 全文念出 —— 一条 `rm -rf … && …` 在
     * 眼镜小屏上铺满，用户既读不完也来不及在点头前判断，体验极差。
     *
     * 原文并没有丢：手机审批卡另有等宽原文块（[ToolDecision.Ask.detail] →
     * [com.rokidlab.phone.ai.approval.ToolConfirmActivity]），授权留痕也记完整 prompt。
     * 眼镜这一端只需要回答「要不要放行这个动作」，知道**是哪类操作**就够了。
     *
     * 文案取工具在设置页的同一套显示名（[ToolRegistry.displayNameOf]），查不到时退回
     * 固定兜底短句，保证任何工具下眼镜上都只有一句话、不会铺屏。
     */
    internal fun glassesPrompt(toolName: String, ctx: android.content.Context): String {
        val display = runCatching { ToolRegistry.displayNameOf(toolName, ctx) }.getOrNull()
        val label = glassesLabel(toolName, display)
            ?: return ctx.getString(R.string.tool_confirm_glass_hint_fallback)
        return ctx.getString(R.string.tool_confirm_glass_hint, label)
    }

    /**
     * 显示名 → 眼镜提示里的短标签（纯函数，可 JVM 单测）。
     * @return null = 没有可用显示名，调用方改用固定兜底短句
     */
    internal fun glassesLabel(toolName: String, display: String?): String? {
        // displayNameOf 查不到时原样返回 wire name（mcp__xxx__verb），
        // 那不是给用户看的名字，退回兜底短句而不是把标识符念出来
        if (display.isNullOrBlank() || display == toolName) return null
        // 显示名也设上限：MCP 第三方显示名可能长，不能让它破例铺屏
        return display.trim().take(MAX_GLASSES_NAME_CHARS)
    }

}
