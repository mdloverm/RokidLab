package com.rokidlab.phone.adb

import com.rokidlab.phone.adb.ui.TimerAction
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.adb.ui.TimerTask
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.connection.ConnectionRoute
import com.rokidlab.phone.proactive.ProactiveGatePolicy
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.util.Log
import com.rokidlab.phone.permission.AppPermission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 定时任务调度器（Application 级单例，由 LabApplication 持有）。
 * 任务持久化到 SharedPreferences，调度挂载在 appScope（不随 Activity 销毁取消）。
 * 配合保活前台服务，App 退后台/销毁后定时任务仍能常驻触发。
 *
 * 后台触发时按需建立短连接 ADB 会话（使用 adb_prefs 中保存的眼镜 IP），
 * 执行完立即断开，避免长时间占用链路。
 */
class TimerScheduler(private val appContext: Context) {
    companion object {
        private const val TAG = "TimerScheduler"
        private const val PREFS_TIMER = "timer_scheduler"
        private const val KEY_TASKS = "tasks"
        private const val PREFS_ADB = "adb_prefs"
        private const val KEY_ADB_IP = "ip"
        private const val ADB_PORT = 5555

        /**
         * 自主任务等待 Agent 回复的上限（毫秒）。多轮只读工具 + 联网查询的正常量级是
         * 十几秒到几十秒；超过此值按「无回复」处理并如实通知，绝不无限等待卡住调度协程。
         */
        private const val AGENT_TASK_TIMEOUT_MS = 90_000L

        /**
         * 一次性/每日提醒错过触发后的补跑宽限（毫秒）：
         * 设备关机/进程被杀导致到点时没跑成，恢复后错过不超过此时长才补跑一次，
         * 超过就跳过（避免「早上 8 点的提醒晚上 10 点开机才响」）。
         */
        private const val FIXED_MISSED_GRACE_MS = 2 * 60 * 60 * 1000L

        /** 倒计时任务错过后的补跑宽限（毫秒）。 */
        private const val COUNTDOWN_MISSED_GRACE_MS = 60 * 60 * 1000L

        /**
         * `dayEpochDay` 的合理取值上限（LocalDate.now().toEpochDay() 目前约 2 万）。
         * 超出这个量级说明模型写了个荒谬的数（毫秒时间戳、空串被 optLong 解析成 0 之外的值等），
         * 此时**静默退回旧的「今天/明天」语义**而不是算出 1970 年那天。
         */
        private const val MAX_PLAUSIBLE_EPOCH_DAY = 100_000L

        /**
         * 「指定日期 + 时分」→ 下一次触发的 epoch ms。**纯函数**（无 Android 依赖），
         * 放在 companion 是为了让它能被 JVM 单测直接覆盖 —— 它是「周五不会排到明天」
         * 这条不变式的**唯一**实现点，藏在需要 Context 的私有实例方法里就等于没有测试保护。
         *
         * ## 硬不变式：**返回值必定 > [nowMs]**
         * 这是比「尊重日期」更优先的约束 —— 把过去时刻交给 AlarmManager 会立刻触发
         * （或静默丢弃），两种都是 bug。所以：
         *  1. 指定日期那一刻**在未来** → 就用它（这是「周五排到周五」的正路）；
         *  2. 那一刻**已过**（今天该点已过，或模型给了过去的日期）→ 退回「下一次该时刻」
         *     语义（今天未过则今天、否则明天）。**不是**简单 +1 天 —— 对过去的日期
         *     `+1 天` 仍在过去，等于把死时间交给闹钟。
         *  3. 荒谬的 epochDay → 由调用方 [nextFixedTime] 挡在门外，不进来。
         *
         * ⚠️ 从 [nowMs] **重建**当天时刻，而不是在"今天该点"上逐项 set —— 后者会沿用
         * 今天此刻的时区偏移，跨夏令时切换日会把时刻错开 1 小时。
         */
        internal fun resolveDatedFixedTime(
            dayEpochDay: Long,
            hour: Int,
            minute: Int,
            nowMs: Long,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        ): Long {
            val tz = java.util.TimeZone.getTimeZone(zone)
            val today = LocalDate.now(zone)
            val wanted = today.plusDays(dayEpochDay - today.toEpochDay())
            val dated = Calendar.getInstance(tz).apply {
                timeInMillis = nowMs
                set(Calendar.YEAR, wanted.year)
                set(Calendar.MONTH, wanted.monthValue - 1)
                set(Calendar.DAY_OF_MONTH, wanted.dayOfMonth)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (dated.timeInMillis > nowMs) return dated.timeInMillis
            // 指定时刻已过 → 退回「下一次该时刻」，保证返回值必定在未来
            val next = Calendar.getInstance(tz).apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (next.timeInMillis <= nowMs) next.add(Calendar.DAY_OF_YEAR, 1)
            return next.timeInMillis
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 主动派发互斥：同一时刻只允许一个系统主动轮在跑（见 [runProactiveAgentTask]） */
    private val proactiveInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // 任务**执行中**的协程表（fireTask 期间占用）：stopTask/shutdown 时可中断执行体。
    // 等待触发不再靠协程 delay，而由系统 AlarmManager 承载。
    private val jobs = ConcurrentHashMap<String, Job>()
    /** 正在执行的任务 id（防同一闹钟重复投递导致动作跑两遍） */
    private val inflight = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    /** tasks 读-改-写锁：UI 线程与 Default 调度协程并发修改任务列表，需串行化避免丢失更新 */
    private val tasksLock = Any()
    private val tasksPrefs = appContext.getSharedPreferences(PREFS_TIMER, Context.MODE_PRIVATE)

    /** 当前任务列表（含运行时 running / executedCount 状态） */
    @Volatile
    var tasks: List<TimerTask> = loadTasks()
        private set

    // ── 任务管理 ──

    /** 新增任务（running=false，由 UI 显式启动） */
    fun addTask(task: TimerTask) {
        synchronized(tasksLock) {
            tasks = tasks + task.copy(running = false)
            saveTasks()
        }
        Log.i(TAG, "addTask: ${task.name}")
        syncHud()
    }

    /** 更新任务：若在运行则先停止再以新配置重启，保持用户预期 */
    fun updateTask(task: TimerTask) {
        val old = synchronized(tasksLock) { tasks.firstOrNull { it.id == task.id } }
        stopTask(task.id)
        val updated = task.copy(running = false, executedCount = old?.executedCount ?: task.executedCount)
        synchronized(tasksLock) {
            tasks = tasks.map { if (it.id == task.id) updated else it }
            saveTasks()
        }
        Log.i(TAG, "updateTask: ${task.name}")
        // 原任务运行中：编辑后以新配置继续运行
        if (old?.running == true) startTask(updated)
    }

    fun deleteTask(id: String) {
        stopTask(id)
        synchronized(tasksLock) {
            tasks = tasks.filter { it.id != id }
            saveTasks()
        }
        Log.i(TAG, "deleteTask: $id")
    }

    /**
     * 启动任务（标记 running 并向系统 AlarmManager 登记下一次触发）。
     *
     * 触发等待由系统闹钟承载（而非内存协程 `delay`）：Doze/应用待机下仍由
     * `setExactAndAllowWhileIdle` 准时唤醒；缺精确闹钟权限时降级为非精确闹钟（不阻断功能）。
     */
    fun startTask(task: TimerTask) {
        if (jobs.containsKey(task.id)) return
        synchronized(tasksLock) {
            val cur = tasks.firstOrNull { it.id == task.id }
            if (cur?.running == true && cur.nextTriggerAt > 0L) return
            tasks = tasks.map {
                if (it.id == task.id) it.copy(running = true) else it
            }
            saveTasks()
        }
        scheduleNext(task, recovery = false)
        syncHud()
    }

    /** HUD 数据下行：最早一个运行中倒计时的剩余秒数推给 HudDataHub（timer 键锚点，走秒由渲染端本地算） */
    private fun syncHud() {
        val now = System.currentTimeMillis()
        val earliest = synchronized(tasksLock) {
            tasks.filter { it.running && it.nextTriggerAt > now }.minOfOrNull { it.nextTriggerAt }
        }
        com.rokidlab.phone.glasses.HudDataHub.updateTimer(earliest?.let { (it - now + 999) / 1000 } ?: 0L)
    }

    /**
     * 计算并登记下一次触发闹钟。
     *
     * @param recovery 进程重建/开机恢复路径：true 时优先复用任务持久化的 [TimerTask.nextTriggerAt]，
     *   错过的触发按宽限规则补跑；false（新建/编辑/上一次执行完排下一次）时按当前时刻重算。
     */
    private fun scheduleNext(task: TimerTask, recovery: Boolean) {
        val now = System.currentTimeMillis()
        val sched = task.schedule

        // ── 次数用尽（interval）：直接收尾，不再排闹钟 ──
        if (sched is TimerSchedule.Interval && task.executedCount >= sched.count) {
            finishTask(task.id)
            return
        }

        // ── 恢复路径：先看持久化的计划触发点是否已错过 ──
        if (recovery && task.nextTriggerAt > 0L) {
            val missedAt = task.nextTriggerAt
            if (missedAt <= now) {
                val grace = when (sched) {
                    is TimerSchedule.Countdown -> COUNTDOWN_MISSED_GRACE_MS
                    is TimerSchedule.Interval -> Long.MAX_VALUE // interval 错过只补一次后续接着跑
                    is TimerSchedule.FixedTime -> FIXED_MISSED_GRACE_MS
                }
                // 一次性 fixed 任务若已经成功执行过，错过的只是"重排闹钟"，不补跑
                val alreadyDoneOnce = task.executedCount > 0
                val withinGrace = now - missedAt <= grace
                if (withinGrace && !(alreadyDoneOnce && sched is TimerSchedule.FixedTime && !sched.repeatDaily)) {
                    Log.i(TAG, "missed trigger recovered, fire now: ${task.name}")
                    fireTask(task.id)
                    return
                }
                // 超出宽限：daily 顺延到下一个今天/明天时刻；一次性 countdown/fixed 收尾
                if (sched is TimerSchedule.FixedTime && sched.repeatDaily) {
                    arm(task.id, nextFixedTime(sched, now))
                    return
                }
                finishTask(task.id)
                return
            }
            // 未到点：按原计划时刻重新登记（countdown 不会因重启而重新倒计时）
            arm(task.id, missedAt)
            return
        }

        // ── 正常排程 ──
        val triggerAt = when (sched) {
            is TimerSchedule.Countdown -> now + sched.seconds * 1000L
            is TimerSchedule.Interval -> now + sched.seconds * 1000L
            is TimerSchedule.FixedTime -> nextFixedTime(sched, now)
        }
        arm(task.id, triggerAt)
    }

    /**
     * 计算下一次触发的绝对时刻。
     *
     * 三条语义（[s.dayEpochDay] 为 null / 指定日期 / 已过期）：
     *  1. **指定了日期**（`dayEpochDay != null`）→ 就落在那一天该点，**不再顺延**。
     *     这是「周五要交报告」能被正确排到周五的关键。
     *  2. 未指定日期 → 今天该点未过则今天，否则明天（旧的闹钟语义）。
     *  3. **指定日期已过** → 顺延一天。这是刻意的兜底：模型把日期算错（比如把「下周五」
     * 写成昨天）时，宁可**晚一天提醒**也不要让用户永远收不到 —— 但这种情况本该在
     * 工具入口就被 [TimerToolProvider] 拒绝掉，这里只是不让它变成死任务。
     *
     * @return epoch ms；`dayEpochDay` 落在 1e12 之外（明显非法）时退回「今天/明天」语义
     */
    private fun nextFixedTime(s: TimerSchedule.FixedTime, nowMs: Long): Long {
        val target = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, s.hour)
            set(Calendar.MINUTE, s.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // 合理的 epochDay 量级：LocalDate 现在约 2e4，1e12 远超人可能写的日期
        val day = s.dayEpochDay
        if (day != null && day in -MAX_PLAUSIBLE_EPOCH_DAY..MAX_PLAUSIBLE_EPOCH_DAY) {
            return resolveDatedFixedTime(day, s.hour, s.minute, nowMs)
        }
        if (target.timeInMillis <= nowMs) target.add(Calendar.DAY_OF_YEAR, 1)
        return target.timeInMillis
    }

    /** 登记一个（精确）闹钟，并把触发时刻持久化（恢复补跑的判定依据） */
    private fun arm(taskId: String, triggerAt: Long) {
        val pi = alarmPendingIntent(taskId)
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try {
            if (AppPermission.canScheduleExactAlarms(appContext)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                // 缺精确闹钟权限（31/32 被用户撤销且无 USE_EXACT_ALARM）：降级不精确闹钟，
                // Doze 下会并入维护窗口延迟触发 —— 功能不丢，到点时间不保证
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                Log.w(TAG, "exact alarm permission missing, inexact alarm armed: $taskId")
            }
            synchronized(tasksLock) {
                tasks = tasks.map { if (it.id == taskId) it.copy(nextTriggerAt = triggerAt) else it }
                saveTasks()
            }
            Log.i(TAG, "alarm armed: $taskId at $triggerAt")
        } catch (e: SecurityException) {
            // 个别 ROM 在权限被撤销时对 set*AndAllowWhileIdle 也抛 SecurityException：
            // 记日志并放弃（下一轮定时任务执行时的权限引导会让用户重新授权）
            Log.w(TAG, "arm failed (SecurityException): ${e.message}")
            // 审计修 2026-10-26：闹钟挂不上时任务不能死挂在 running——置为非 running 并持久化，
            // 收尾动作贴合 finishTask 的通知风格（日志 + syncHud）
            synchronized(tasksLock) {
                tasks = tasks.map {
                    if (it.id == taskId) it.copy(running = false, nextTriggerAt = 0L) else it
                }
                saveTasks()
            }
            syncHud()
        }
    }

    private fun alarmPendingIntent(taskId: String): PendingIntent {
        val intent = android.content.Intent(appContext, TimerAlarmReceiver::class.java).apply {
            action = TimerAlarmReceiver.ACTION_FIRE
            putExtra(TimerAlarmReceiver.EXTRA_TASK_ID, taskId)
        }
        // String.hashCode 确定性，同一任务每次拿到同一 requestCode（取消/覆盖才找得到原闹钟）
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(appContext, taskId.hashCode(), intent, flags)
    }

    /**
     * 闹钟触发入口（由 [TimerAlarmReceiver] → 保活服务在主线程投递）。
     *
     * 动作执行放在 [scope] 协程（长任务可达 90s，由保活服务 WakeLock 托底）。
     * 执行采用 **at-least-once + 幂等工具**：先跑动作再推进计数/排下一次，
     * 进程死在执行中途时恢复路径会据 nextTriggerAt 补跑一次（工具网关按 cbId 幂等去重）。
     */
    fun fireTask(taskId: String) {
        val task = synchronized(tasksLock) { tasks.firstOrNull { it.id == taskId } } ?: return
        if (!task.running) return
        if (!inflight.add(taskId)) {
            Log.i(TAG, "fireTask ignored, already inflight: ${task.name}")
            return
        }
        val job = scope.launch {
            try {
                // 决策门：只拦自主任务（AgentPrompt）。免打扰时段顺延到时段结束再跑（不推进计数）；
                // 冷却期跳过本次但照常推进链路。普通提醒是闹钟语义，永不过门。
                if (task.actions.any { it is TimerAction.AgentPrompt }) {
                    when (val d = com.rokidlab.phone.proactive.ProactiveGate.get(appContext)
                        .onScheduledAgentFire()) {
                        is com.rokidlab.phone.proactive.GateDecision.Defer -> {
                            Log.i(TAG, "agent task deferred by gate to ${d.deferUntil}: ${task.name}")
                            arm(taskId, d.deferUntil)
                            return@launch
                        }
                        is com.rokidlab.phone.proactive.GateDecision.Suppress -> {
                            Log.i(TAG, "agent task suppressed by gate (${d.reason}): ${task.name}")
                            afterFired(taskId)
                            return@launch
                        }
                        com.rokidlab.phone.proactive.GateDecision.Pass -> Unit
                    }
                }
                executeActions(task.actions)
                // 推进计数并安排下一次（动作跑完后再做，崩溃在中途 ⇒ 恢复时补跑）
                afterFired(taskId)
            } catch (e: Exception) {
                Log.w(TAG, "fireTask failed: ${task.name}: ${e.message}")
                afterFired(taskId)
            } finally {
                inflight.remove(taskId)
            }
        }
        jobs[taskId] = job
        job.invokeOnCompletion { jobs.remove(taskId, job) }
    }

    /** 一次触发完成后的推进：interval 排下一次 / daily 排明天 / 其余收尾 */
    private fun afterFired(taskId: String) {
        val task = synchronized(tasksLock) { tasks.firstOrNull { it.id == taskId } } ?: return
        synchronized(tasksLock) {
            tasks = tasks.map {
                if (it.id == taskId) it.copy(executedCount = it.executedCount + 1) else it
            }
            saveTasks()
        }
        val updated = synchronized(tasksLock) { tasks.firstOrNull { it.id == taskId } } ?: return
        // 审计修 2026-10-26：动作执行期间任务可能已被 stopTask 停止——arm 前重查 running，
        // 否则 stopTask 的 cancelAlarm 之后又会被这里重新挂上闹钟（竞态）
        if (!updated.running) return
        when (val s = task.schedule) {
            is TimerSchedule.Interval -> {
                if (updated.executedCount >= s.count) {
                    finishTask(taskId)
                } else {
                    arm(taskId, System.currentTimeMillis() + s.seconds * 1000L)
                }
            }
            is TimerSchedule.FixedTime -> {
                if (s.repeatDaily) {
                    arm(taskId, nextFixedTime(s, System.currentTimeMillis()))
                } else {
                    finishTask(taskId)
                }
            }
            is TimerSchedule.Countdown -> finishTask(taskId)
        }
        syncHud()
    }

    /** 任务自然结束（次数用尽/一次性任务已执行）：清闹钟、标记停止 */
    private fun finishTask(taskId: String) {
        cancelAlarm(taskId)
        synchronized(tasksLock) {
            tasks = tasks.map {
                if (it.id == taskId) it.copy(running = false, nextTriggerAt = 0L) else it
            }
            saveTasks()
        }
        Log.i(TAG, "task finished: $taskId")
        syncHud()
    }

    private fun cancelAlarm(taskId: String) {
        runCatching {
            val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(alarmPendingIntent(taskId))
        }
    }

    fun stopTask(id: String) {
        jobs[id]?.cancel()
        jobs.remove(id)
        cancelAlarm(id)
        synchronized(tasksLock) {
            tasks = tasks.map {
                if (it.id == id) it.copy(running = false, nextTriggerAt = 0L) else it
            }
            saveTasks()
        }
        syncHud()
    }

    fun stopAll() {
        synchronized(tasksLock) { tasks.forEach { cancelAlarm(it.id) } }
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        synchronized(tasksLock) {
            tasks = tasks.map { it.copy(running = false, nextTriggerAt = 0L) }
            saveTasks()
        }
        syncHud()
    }

    /**
     * 恢复运行中的任务（保活服务启动/开机自启/进程自愈重建时调用）。
     * 走 recovery 路径：未到点的闹钟重新登记，错过且在宽限内的立即补跑。
     */
    fun resumeRunningTasks() {
        val running = synchronized(tasksLock) { tasks.filter { it.running } }
        running.forEach { scheduleNext(it, recovery = true) }
        Log.i(TAG, "resumeRunningTasks: ${running.size} running")
        syncHud()
    }

    /** App 退出时停止全部任务并撤销闹钟 */
    fun shutdown() {
        stopAll()
    }

    // ── 动作执行 ──

    private suspend fun executeActions(actions: List<TimerAction>) {
        for (action in actions) {
            try {
                when (action) {
                    is TimerAction.SendNotification -> {
                        // 本地通知保持原文（离线可见、绝对可靠）；推给眼镜的播报文本经 AI 润色
                        postLocalNotification(action.title, action.content)
                        val spoken = polishAnnouncement(action.content)
                        withAdbClient { it.sendNotification(action.title, spoken) }
                    }
                    is TimerAction.LaunchApp -> withAdbClient { it.launchApp(action.packageName) }
                    is TimerAction.ExecuteShell -> withAdbClient { it.executeShellCommand(action.command) }
                    is TimerAction.Tap -> withAdbClient { it.tap(action.x, action.y) }
                    is TimerAction.SendKeyEvent -> withAdbClient { it.sendKeyEvent(action.keyCode) }
                    is TimerAction.TtsSpeak -> speakOnGlass(polishAnnouncement(action.text))
                    is TimerAction.AgentPrompt -> runAgentTask(action.prompt)
                }
            } catch (e: Exception) {
                Log.w(TAG, "executeActions ${action.javaClass.simpleName} failed: ${e.message}")
            }
        }
    }

    /**
     * 到点播报文本 AI 润色 —— 事件驱动唤醒的最小闭环（Agent 缺口 #6）。
     *
     * 提醒到点时把模型当初生成的简短 content 润色成一句更自然、带「此刻该做什么」语境的
     * 播报（如「该喝水了」→「到喝水时间啦，记得起身接杯水」）。任何失败（无配置/网络/
     * 超时/输出不合规）一律降级原文 —— 提醒链路是已验证的核心路径，润色只是增益，
     * 绝不能因润色失败而不提醒；单次尝试 + 8s 读超时保证到点响应延迟有界。
     */
    private suspend fun polishAnnouncement(raw: String): String {
        if (raw.isBlank()) return raw
        return withContext(Dispatchers.IO) {
            try {
                val app = appContext as? LabApplication ?: return@withContext raw
                if (!app.hasCxrL()) return@withContext raw
                val cfg = app.cxrL.getAiConfig()
                // 后台档位：读超时 8s / 不附加本地调参 / 不开思考 —— 规则收口在 llm 接缝
                val svc = com.rokidlab.phone.ai.llm.LlmRegistry.newService(
                    cfg,
                    com.rokidlab.phone.ai.llm.LlmRegistry.Profile.BACKGROUND,
                )
                val messages = org.json.JSONArray().put(
                    org.json.JSONObject().apply {
                        put("role", "user")
                        put(
                            "content",
                            "定时提醒到点了，请把这条提醒润色成一句自然的中文播报，15 字以内，" +
                                "直接说要做什么，不要解释、不要引号。提醒内容：$raw",
                        )
                    },
                )
                val turn = svc.chatTurn(messages, tools = null, readTimeout = 8_000, attempts = 1)
                val polished = turn.content?.trim()?.trim('"', '「', '」', '“', '”')
                // 输出不合规（空/过长/疑似复读原文之外的整段话）一律回原文
                if (!polished.isNullOrBlank() && polished.length <= 40) polished else raw
            } catch (e: Exception) {
                Log.w(TAG, "polishAnnouncement fallback to raw: ${e.message}")
                raw
            }
        }
    }

    // ── 自主任务（真主动性）──

    /**
     * 执行「自主任务」（[TimerAction.AgentPrompt]）—— 真主动性的落地动作。
     *
     * 链路：到点 → 让 Agent 带着**只读工具 + 本地媒体白名单**跑一轮推理（现查现算）→ 把结果播报出来。
     * 与 [TimerAction.TtsSpeak] 的本质区别：念的是**此刻的真实结果**（今天天气、今天的日程），
     * 而不是创建任务时写死的文案。
     *
     * 无人值守的安全边界（已与用户确认）：
     *  - **只读 + 本地媒体**：本轮工具集 = [com.rokidlab.phone.ai.ToolRegistry.schemasUnattended]，
     *    模型物理上拿不到拨号/装机/写文件/打开应用等副作用工具；唯一例外是白名单里
     *    「本机可撤销」的媒体工具（`control_music` 放歌/停止），见
     *    [com.rokidlab.phone.ai.ToolRegistry.UNATTENDED_MEDIA_ALLOWLIST]。
     *    （原先只给纯只读档，导致「到点放首歌」的任务没有工具可用、只能把歌名念给眼镜听。）
     *  - **不写会话记忆**：`recordHistory=false`，不挤占用户主对话的上下文；
     *  - **失败绝不静默**：拿不到回复时发一条本地通知说明，而不是到点什么都不发生
     *    （"以为设了提醒其实根本没响"最伤信任）。
     *
     * 已知局限（2026-10-23 收窄）：撞上用户正在进行的对话时**不再抢场** —— 改为顺延
     * 排队（queueIfBusy），当前回合落地后任务照常跑。仍保留的局限：顺延后若用户切走
     * 会话，排队项会被 inbox 构造性丢弃（该提醒就不会响）；以及顺延有次数预算
     * （AgentInbox.MAX_DEFERRALS），预算尽才退回归付抢场。
     */
    private suspend fun runAgentTask(
        prompt: String,
        failureNotice: Boolean = true,
        titleOverride: String? = null,
        recordHistory: Boolean = false,
        onSkip: (() -> Unit)? = null,
    ) {
        if (prompt.isBlank()) return
        val deferred = java.util.concurrent.atomic.AtomicBoolean(false)
        val reply = withContext(Dispatchers.IO) { requestAgentReply(prompt, recordHistory, deferred) }
        if (deferred.get()) {
            // 顺延：任务已排队，没失败也不该消耗主动派发的每日上限（onSkip 语义）
            Log.i(TAG, "runAgentTask: deferred behind active conversation (queued, will run after)")
            onSkip?.invoke()
            return
        }
        if (reply.isNullOrBlank()) {
            Log.w(TAG, "runAgentTask: no reply from agent, notify failure")
            if (failureNotice) {
                postLocalNotification(
                    appContext.getString(com.rokidlab.phone.R.string.timer_agent_task_failed_title),
                    prompt.take(60),
                )
            }
            return
        }
        // 时机内容绑定：模型判定「这个时刻没什么值得说的」（只回 [SKIP]）→ 静默收回——
        // 不通知、不播报，由调用方回退决策门计数（时机不对不消耗每日上限）。
        if (ProactiveGatePolicy.isSkipReply(reply)) {
            Log.i(TAG, "runAgentTask: agent skipped (no timely content)")
            onSkip?.invoke()
            return
        }
        Log.i(TAG, "runAgentTask: reply ${reply.length} chars")
        // 本地通知保证「离线可见、绝对可靠」；眼镜播报由 sendAiTextMessage 的下行链路
        // （AiConversationService 步骤4.5 的 tts_play）负责——这里不能再 speakOnGlass：
        // 同一句回复会下发两条 tts_play（真机实测相隔 17ms），眼镜端 TtsPlaybackHelper
        // 无文本去重，已 invoke 进 TtsService 的块播完后第二条整段重播（播报两遍）。
        postLocalNotification(
            titleOverride ?: appContext.getString(com.rokidlab.phone.R.string.timer_agent_task_title),
            reply,
        )
    }

    /**
     * 系统侧主动触发（空闲问候等）的统一入口：与自主任务同一执行体（无人值守只读工具
     * 白名单 + 本地通知 + 眼镜播报）。与用户显式创建任务的差别由参数表达：
     * - [failureNotice]=false：失败**不**发通知（主动搭话是「可有可无」的，静默跳过即可）；
     * - [titleOverride]：通知标题（默认沿用定时任务标题）；
     * - [onSkip]：本轮「没开口」时回调（模型回 [SKIP]，或被主动派发互斥挤掉），调用方在此
     *   回退决策门记账（没说话不该消耗每日上限）。
     *
     * **主动派发互斥**：同一时刻只允许一个系统主动轮在跑。自检链一个 tick 会顺序触发
     * 日程简报/关怀提醒/空闲问候等多个派发，而每次 sendAiTextMessage 都会 bump AI 代际号，
     * 后发的会把先发的回复打断（真机实测：双方都拿不到回复还各扣一条上限）。
     * 互斥被挤掉的一方静默放弃（回退记账），等下一轮自检（30 分钟）再试。
     */
    fun runProactiveAgentTask(
        prompt: String,
        failureNotice: Boolean = false,
        titleOverride: String? = null,
        recordHistory: Boolean = false,
        onSkip: (() -> Unit)? = null,
    ) {
        if (prompt.isBlank()) return
        if (!proactiveInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "proactive dispatch busy, drop silently: ${prompt.take(30)}...")
            onSkip?.invoke()
            return
        }
        scope.launch {
            try {
                runAgentTask(prompt, failureNotice, titleOverride, recordHistory, onSkip)
            } finally {
                proactiveInFlight.set(false)
            }
        }
    }

    /**
     * 让 Agent 跑一轮**只读**推理并返回回复文本。
     *
     * 用 [CountDownLatch] 把 sendAiTextMessage 的异步回调转成同步结果；超时上限 90s
     * （多轮只读工具 + 联网查询的正常量级），超时按「无回复」处理。
     *
     * 显示口径与用户在聊天框发消息一致（默认下行链路：眼镜打开助手页并显示问答），
     * 但 `skipTtsAudioFinished=true` 保留回复留在屏上；`showAsrResult=true` 让眼镜端
     * 能看到「问了什么」—— 主动播报若只出声不显示，用户会莫名听到一段话无从对照。
     *
     * 2026-10-23：`queueIfBusy=true` —— 撞上用户正在进行的对话时**顺延排队**
     * （AiConversationService.AgentInbox），不再 bump 代际抢场。顺延期间本方法
     * 立即返回（[deferred] 置位），调用方据此走 onSkip 不计失败；任务本身还在队列里，
     * 当前回合落地后会照常跑、照常播报。
     */
    private fun requestAgentReply(
        prompt: String,
        recordHistory: Boolean = false,
        deferred: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): String? {
        val app = appContext as? LabApplication ?: return null
        if (!app.hasCxrL()) {
            Log.w(TAG, "requestAgentReply: cxrL not ready")
            return null
        }
        val latch = CountDownLatch(1)
        val out = java.util.concurrent.atomic.AtomicReference<String?>(null)
        try {
            app.cxrL.sendAiTextMessage(
                text = prompt,
                onResult = { _, err ->
                    // 顺延 ≠ 失败：任务没跑但也没错，跑完会播报。没有这个区分，
                    // 顺延会被当成"无回复"发一条失败通知（用户在忙自己的事，莫名收到报错）。
                    if (err == com.rokidlab.phone.ai.AgentInbox.RESULT_DEFERRED) {
                        deferred?.set(true)
                    }
                    latch.countDown()
                },
                onReply = { r -> out.set(r) },
                // 先让出官方 AI 会话：无人值守轮次若走完整 ASR 回注，官方 AI 会把 prompt
                // 当用户提问自己答一遍（眼镜播官方回复 + Lab 解说 = 回复两次）
                interruptOfficialFirst = true,
                skipTtsAudioFinished = true,
                // 不在眼镜端重发 ASR_Result：官方 AI 无感知，杜绝双响应
                showAsrResult = false,
                localTakeover = false,
                recordHistory = recordHistory,
                readOnlyTools = true,
                // 忙时顺延：不在用户聊得正好时抢场（2026-10-23，见 requestAgentReply 注释）
                queueIfBusy = true,
            )
        } catch (e: Exception) {
            Log.w(TAG, "requestAgentReply: send failed: ${e.message}")
            return null
        }
        return try {
            if (!latch.await(AGENT_TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "requestAgentReply: timeout after ${AGENT_TASK_TIMEOUT_MS}ms")
            }
            out.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    /** 按需执行 ADB 操作。
     *
     *  优先复用全 App 共享 ADB 会话（[com.rokidlab.phone.glasses.CxrLHiRokidSession.getAdbShellClient]）：
     *  手机侧蓝牙栈对「同一设备 + 同一 SCN」只允许一条客户端 RFCOMM 通道，
     *  定时任务自建第二条会话会把用户正在用的 ADB 工具 / 屏幕镜像 / 投屏会话挤断；
     *  且共享会话闲置时本就常驻，复用无额外开销。
     *
     *  仅当共享会话不可用时，才退回「按需短连接」老路径（WiFi 直连或蓝牙隧道，
     *  蓝牙场景下不再直连 IP+5555，隧道关闭时直连必然失败）。
     */
    private suspend fun withAdbClient(block: (AdbShellClient) -> Unit) {
        val app = appContext as? LabApplication ?: return

        // ① 共享会话
        if (app.hasCxrL()) {
            val shared = withContext(Dispatchers.IO) {
                runCatching { app.cxrL.getAdbShellClient() }.getOrNull()
            }
            if (shared != null) {
                runCatching { block(shared) }
                    .onFailure { Log.w(TAG, "withAdbClient(shared) failed: ${it.message}") }
                return
            }
        }

        // ② 兜底：短连接
        val ip = app.glassesIp
        if (ip.isBlank()) {
            Log.w(TAG, "withAdbClient: no ADB IP configured")
            return
        }
        val route = try {
            app.routeManager.resolve(ip, ADB_PORT)
        } catch (e: Exception) {
            Log.w(TAG, "withAdbClient: route resolve failed: ${e.message}")
            return
        }
        val primary: Pair<String, Int>? = when (route) {
            is ConnectionRoute.Wifi -> route.ip to route.port
            is ConnectionRoute.Bluetooth -> route.ip to route.localPort
            is ConnectionRoute.None -> null
        }
        if (primary == null) {
            Log.w(TAG, "withAdbClient: no route to glasses")
            return
        }
        if (withShortLivedClient(primary, block)) return
        if (route !is ConnectionRoute.Wifi) return
        // WiFi 首选建链失败：记账（清缓存 + 记失败时间，使线路缓存里的死 WiFi 立即失效）后
        // 降级蓝牙隧道重试一次。旧实现只写一行 Log.w —— 眼镜离网而手机仍在 WiFi 时，
        // 60s 线路缓存会把每个定时任务都导向同一个死 WiFi，且不记账导致缓存永不自愈。
        app.routeManager.noteWifiFailure()
        val localPort = runCatching { app.routeManager.tunnelTo(ADB_PORT) }.getOrNull()
        if (localPort == null) {
            Log.w(TAG, "withAdbClient: BT tunnel unavailable, giving up")
            return
        }
        if (!withShortLivedClient("127.0.0.1" to localPort, block)) {
            Log.w(TAG, "withAdbClient: BT tunnel connect failed too")
        }
    }

    /**
     * 按给定端点建一条短连接执行 [block]，用完即断。
     *
     * @return true = 建链成功且 [block] 执行过（block 自身抛错只记日志，不视为建链失败）
     */
    private fun withShortLivedClient(endpoint: Pair<String, Int>, block: (AdbShellClient) -> Unit): Boolean {
        val client = try {
            AdbShellClient(appContext, endpoint.first, endpoint.second)
        } catch (e: Exception) {
            Log.w(TAG, "withAdbClient: client create failed: ${e.message}")
            return false
        }
        return try {
            if (!client.connect()) {
                Log.w(TAG, "withAdbClient: connect failed -> ${endpoint.first}:${endpoint.second}")
                false
            } else {
                runCatching { block(client) }
                    .onFailure { Log.w(TAG, "withAdbClient(block) failed: ${it.message}") }
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "withAdbClient failed: ${e.message}")
            false
        } finally {
            client.disconnect()
        }
    }

    /** 通过 CxrL 链路发送文本到眼镜端 TTS 播报（App 退后台后链路仍可用）；链路未就绪时降级为本地通知 */
    private fun speakOnGlass(text: String) {
        val app = appContext as? LabApplication ?: return
        try {
            if (app.hasCxrL()) {
                app.cxrL.sendTtsToGlass(text)
            } else {
                Log.w(TAG, "speakOnGlass: cxrL not ready, fallback to notification")
                postLocalNotification("Rokid", text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "speakOnGlass failed: ${e.message}")
        }
    }

    private fun postLocalNotification(title: String, content: String) {
        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    "timer_notify", appContext.getString(com.rokidlab.phone.R.string.timer_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = appContext.getString(com.rokidlab.phone.R.string.timer_channel_desc)
                }
                nm.createNotificationChannel(channel)
            }
            val notification: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(appContext, "timer_notify")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(content)
                    .setAutoCancel(true)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(appContext)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(content)
                    .setAutoCancel(true)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .build()
            }
            // 审计修 2026-10-26：毫秒时间戳直接 toInt 会截断成负数且可能撞其它通知 id，掩掉符号位
            nm.notify((System.currentTimeMillis() and 0x7FFFFFFFL).toInt(), notification)
        } catch (e: Exception) {
            Log.w(TAG, "postLocalNotification failed: ${e.message}")
        }
    }

    // ── 持久化（org.json 手写序列化） ──

    private fun loadTasks(): List<TimerTask> {
        val raw = tasksPrefs.getString(KEY_TASKS, null) ?: return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (e: Exception) {
            Log.w(TAG, "loadTasks failed: ${e.message}")
            return emptyList()
        }
        // 审计修 2026-10-26：逐条解析——旧实现单条损坏记录会让整体 catch 返回 emptyList，
        // 随后的 saveTasks 又把空列表写盘 → 全部任务静默丢失。坏记录记日志跳过，保留其余
        val result = ArrayList<TimerTask>(arr.length())
        for (i in 0 until arr.length()) {
            try {
                result.add(parseTask(arr.getJSONObject(i)))
            } catch (e: Exception) {
                Log.w(TAG, "loadTasks: skip corrupted task record #$i: ${e.message}")
            }
        }
        return result
    }

    private fun saveTasks() {
        try {
            val arr = JSONArray()
            tasks.forEach { arr.put(serializeTask(it)) }
            tasksPrefs.edit().putString(KEY_TASKS, arr.toString()).apply()
        } catch (e: Exception) {
            Log.w(TAG, "saveTasks failed: ${e.message}")
        }
    }

    private fun serializeTask(task: TimerTask): JSONObject {
        val j = JSONObject()
        j.put("id", task.id)
        j.put("name", task.name)
        j.put("running", task.running)
        j.put("executedCount", task.executedCount)
        j.put("nextTriggerAt", task.nextTriggerAt)
        j.put("schedule", serializeSchedule(task.schedule))
        val actions = JSONArray()
        task.actions.forEach { actions.put(serializeAction(it)) }
        j.put("actions", actions)
        return j
    }

    private fun parseTask(j: JSONObject): TimerTask = TimerTask(
        id = j.getString("id"),
        name = j.getString("name"),
        schedule = parseSchedule(j.getJSONObject("schedule")),
        actions = run {
            val arr = j.getJSONArray("actions")
            (0 until arr.length()).map { parseAction(arr.getJSONObject(it)) }
        },
        running = j.optBoolean("running", false),
        executedCount = j.optInt("executedCount", 0),
        nextTriggerAt = j.optLong("nextTriggerAt", 0L),
    )

    private fun serializeSchedule(s: TimerSchedule): JSONObject {
        val j = JSONObject()
        when (s) {
            is TimerSchedule.Interval -> {
                j.put("type", "interval")
                j.put("seconds", s.seconds)
                j.put("count", s.count)
            }
            is TimerSchedule.FixedTime -> {
                j.put("type", "fixed")
                j.put("hour", s.hour)
                j.put("minute", s.minute)
                j.put("repeatDaily", s.repeatDaily)
                // 只在**显式指定**时写：旧任务没有这个键，读出来走 has()=false → null → 旧语义。
                // 若改成无条件写 0，0 是个合法 epochDay（1970-01-01），会把旧任务全部改成那天。
                s.dayEpochDay?.let { j.put("dayEpochDay", it) }
            }
            is TimerSchedule.Countdown -> {
                j.put("type", "countdown")
                j.put("seconds", s.seconds)
            }
        }
        return j
    }

    private fun parseSchedule(j: JSONObject): TimerSchedule = when (j.getString("type")) {
        // has() 而非 optLong：0 是合法 epochDay（1970-01-01），不能用「非 0 才算」来判断字段是否存在
        "fixed" -> TimerSchedule.FixedTime(
            hour = j.optInt("hour", 8),
            minute = j.optInt("minute", 0),
            repeatDaily = j.optBoolean("repeatDaily", false),
            dayEpochDay = if (j.has("dayEpochDay")) j.optLong("dayEpochDay") else null,
        )
        "countdown" -> TimerSchedule.Countdown(j.optLong("seconds", 60L))
        else -> TimerSchedule.Interval(j.optLong("seconds", 5L), j.optInt("count", 5))
    }

    private fun serializeAction(a: TimerAction): JSONObject {
        val j = JSONObject()
        when (a) {
            is TimerAction.SendNotification -> {
                j.put("type", "notify")
                j.put("title", a.title)
                j.put("content", a.content)
            }
            is TimerAction.LaunchApp -> {
                j.put("type", "launch")
                j.put("packageName", a.packageName)
            }
            is TimerAction.ExecuteShell -> {
                j.put("type", "shell")
                j.put("command", a.command)
            }
            is TimerAction.Tap -> {
                j.put("type", "tap")
                j.put("x", a.x)
                j.put("y", a.y)
            }
            is TimerAction.SendKeyEvent -> {
                j.put("type", "key")
                j.put("keyCode", a.keyCode)
            }
            is TimerAction.TtsSpeak -> {
                j.put("type", "tts")
                j.put("text", a.text)
            }
            is TimerAction.AgentPrompt -> {
                j.put("type", "agent")
                j.put("prompt", a.prompt)
            }
        }
        return j
    }

    private fun parseAction(j: JSONObject): TimerAction = when (j.getString("type")) {
        "notify" -> TimerAction.SendNotification(j.optString("title", "Rokid"), j.getString("content"))
        "launch" -> TimerAction.LaunchApp(j.getString("packageName"))
        "shell" -> TimerAction.ExecuteShell(j.getString("command"))
        "tap" -> TimerAction.Tap(j.optInt("x", 0), j.optInt("y", 0))
        "key" -> TimerAction.SendKeyEvent(j.optInt("keyCode", 0))
        "tts" -> TimerAction.TtsSpeak(j.getString("text"))
        "agent" -> TimerAction.AgentPrompt(j.optString("prompt"))
        else -> TimerAction.ExecuteShell("")
    }
}
