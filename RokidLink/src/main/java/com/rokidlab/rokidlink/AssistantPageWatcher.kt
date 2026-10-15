package com.rokidlab.rokidlink

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.util.Log
import com.rokid.cxr.Caps

/**
 * 「官方助手页是否在前台」探测器（自定义图常驻显示的触发源）。
 *
 * ## 为什么必须自己探测
 * CXR SDK 只有连接态监听（[com.rokid.cxr.CXRServiceBridge.StatusListener]），
 * **没有**「助手页开/关」这种应用状态；`AiChannel` 的对话频道只在用户**说话**时才有帧，
 * 覆盖不了「刚打开助手、还没出声」这一段。所以只能问系统：谁在前台。
 *
 * ## 为什么用 UsageStats 而不是别的
 * - `getRunningTasks` 在 API 21+ 只返回调用方自己的任务（眼镜是 API 32），拿不到 launcher；
 * - AccessibilityService 能精确回调，但要在眼镜上手动去设置里开一次，无障碍通道本身还有
 *   「被禁就静默失效」的历史坑，不适合做默认路径。
 * - `PACKAGE_USAGE_STATS` 可由手机端经 ADB `appops set … android:get_usage_stats allow` 下发
 *   （与 `SYSTEM_ALERT_WINDOW` 同一机制，已在 Rokid 眼镜 ROM 实测复核为 allow），
 *   且 `dumpsys usagestats` 实测该 ROM 真的在记录 `ACTIVITY_RESUMED/PAUSED` 事件。
 *
 * 代价：事件有秒级延迟（系统聚合后落库），对「打开助手顺手看一眼常驻图」够用；
 * 拿不到权限时 [start] 返回 false，由调用方降级到「对话活动触发」。
 *
 * ## 判据
 * 只认 [ACTIVITY_RESUMED]：**最后一个 resumed 的 Activity 是不是助手页**。
 * 不用 PAUSED/STOPPED——多窗口/半透明叠加会让同一 Activity 反复 pause/resume，
 * 用「最后 resumed 是谁」这个单调量最不容易抖。
 */
internal class AssistantPageWatcher(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
    private val onVisibleChanged: (Boolean) -> Unit,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 官方助手页 = 眼镜桌面表盘页（uiautomator / dumpsys 双实证：助手页与桌面同一 Activity） */
        const val ASSISTANT_PKG = "com.rokid.os.sprite.launcher"
        const val ASSISTANT_ACTIVITY = "SpriteMainActivity"
        /** 轮询间隔：UsageStats 事件本身有秒级聚合延迟，再密也没意义 */
        private const val POLL_MS = 2_000L
        /**
         * 启动回看窗口：RokidLink 刚起来时不该干等下一次切页面才显示图。
         * 取 30min 覆盖「戴上眼镜、助手页一直开着、App 才启动」的常态。
         */
        private const val BACKTRACE_MS = 30 * 60_000L
    }

    /** 上次查到的时间水位（UsageStats 只支持增量区间查询，重复查整段会漏状态变化） */
    private var watermark = 0L
    /** null = 尚不知道（没有事件）；用于抑制重复回调 */
    private var visible: Boolean? = null
    private var broken = false
    private val pollTask = Runnable { step() }

    /**
     * 开始探测。
     * @return true = 探测可用（会回调状态变化）；false = 无权限/系统不支持，调用方须降级
     */
    fun start(): Boolean {
        if (broken) return false
        val usm = service.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usm == null) {
            Log.e(TAG, "assistant page watcher: USAGE_STATS_SERVICE unavailable")
            return false
        }
        // 先探一次权限：未授权时 queryEvents 抛 SecurityException（或静默返回空）
        val probeFrom = System.currentTimeMillis() - BACKTRACE_MS
        val ok = runCatching { usm.queryEvents(probeFrom, System.currentTimeMillis()).hasNextEvent() }
            .onFailure { Log.e(TAG, "assistant page watcher: queryEvents failed (未授权?): ${it.message}") }
            .isSuccess
        if (!ok) {
            broken = true
            Log.e(TAG, "assistant page watcher DISABLED: 缺 PACKAGE_USAGE_STATS。" +
                "手机端应经 adb appops set ${service.packageName} android:get_usage_stats allow 下发")
            return false
        }
        watermark = probeFrom
        core.mainHandler.removeCallbacks(pollTask)
        core.mainHandler.post(pollTask)
        Log.i(TAG, "assistant page watcher started (poll ${POLL_MS}ms, backtrace ${BACKTRACE_MS / 60000}min)")
        return true
    }

    fun stop() {
        core.mainHandler.removeCallbacks(pollTask)
    }

    private fun step() {
        if (broken) return
        val usm = service.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usm == null) {
            broken = true
            Log.e(TAG, "assistant page watcher: USAGE_STATS_SERVICE vanished, stop polling")
            return
        }
        try {
            pollOnce(usm)
        } finally {
            // ⚠️ 必须无条件排下一轮：本探测的常态就是「大部分区间查不到事件」
            // （UsageStats 只在切页面时产生 ACTIVITY_RESUMED），任何早退分支漏掉
            // 重新 post 都会让轮询永久停摆、助手页常驻图再也不出现。
            if (!broken) core.mainHandler.postDelayed(pollTask, POLL_MS)
        }
    }

    private fun pollOnce(usm: UsageStatsManager) {
        val now = System.currentTimeMillis()
        var last: Boolean? = null
        var sawEvent = false
        val failure = runCatching {
            val events = usm.queryEvents(watermark, now)
            // ⚠️ API 34 真实签名（javap 实测，别凭记忆写）：
            //    UsageEvents() 构造是包私有的；getNextEvent(Event) **要传参**且返回 boolean；
            //    Event 自身有公开无参构造，字段用 getXxx() 读。
            val ev = UsageEvents.Event()
            while (events.hasNextEvent()) {
                if (!events.getNextEvent(ev)) break
                sawEvent = true
                if (ev.eventType != UsageEvents.Event.ACTIVITY_RESUMED) continue
                val pkg = ev.packageName ?: continue
                val cls = ev.className.orEmpty()
                last = pkg == ASSISTANT_PKG && cls.contains(ASSISTANT_ACTIVITY)
            }
        }.exceptionOrNull()
        // 水位无论成败都要推进，否则一次异常就会让区间无限增长、越查越慢
        watermark = now
        if (failure != null) {
            Log.e(TAG, "assistant page watcher query failed: ${failure.message}")
            return
        }
        // 本区间无任何事件 = 没切过页面 = 状态未变，安静等下一轮（不刷日志）
        if (!sawEvent) return
        val state = last ?: return
        if (state != visible) {
            Log.i(TAG, "assistant page: ${if (state) "VISIBLE" else "hidden"}")
            visible = state
            onVisibleChanged(state)
        }
    }
}
