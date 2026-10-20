package com.rokidlab.phone.glasses

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import com.rokidlab.phone.ai.ToolRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HUD bind 数据中枢（docs/hud-dsl.md「数据绑定」；第一批系统级 key）。
 *
 * 采集系统状态、变化即事件驱动经 `AiChannel.TOPIC_HUD_DATA` 下行小包（只发变化的键，
 * 400ms 合并节流）。眼镜端存 dataMap、更新即重绘；手机预览卡直接取 [current] 保证
 * 预览=眼镜所见。
 *
 * 采集点（新增 key 时在此登记 + 同步 HudDsl 白名单）：
 *  - `battery_phone`：attach() 注册 ACTION_BATTERY_CHANGED 粘性广播（注册即收到当前值）
 *  - `battery_glass`：惰性经眼镜 ADB `dumpsys battery` 刷新（TTL 10min，随其他 flush
 *    搭车；ADB 不可得则保持无数据，渲染端空态兜底）
 *  - `link`：CxrLHiRokidSession.notifyConnectionChanged()（连接状态总漏斗）
 *  - `ai_state`：LabApplication agent trace sink（有步骤进行中 = busy，轮次结束 = idle）
 *  - `timer`：TimerScheduler 任一倒计时任务变化（只发"剩余秒数"锚点，走秒由渲染端本地算）
 *  - `calendar_next`：CalendarBriefing.refreshHud()（30 分钟自检链 + App 启动首刷；只发
 *    "距下一日程秒数"锚点，走秒由渲染端本地算。取舍：刷新粒度 30 分钟 + 本地走秒补齐，
 *    2 小时窗口内无日程 = 清数据；HUD 只做氛围提示，精确日程看 get_calendar 工具结果）
 *  - `unread`：NotificationDigest 缓冲变更点（待摘要通知数；消息摘要开关关闭 = 完全不采集，
 *    与通知正文同一条隐私边界；0 = 清数据）
 *  - `tool_result`：hud_display 工具写入（AI 显式控制，非自动推送 —— 避免隐私/噪音，
 *    仅当 HUD 场景绑定了该键的 text 元素才上屏）
 *
 * ⚠️ 取舍记账：battery_glass 不做常驻轮询（ADB 查询重且耗电），TTL 搭车策略下最长
 * 10 分钟陈旧 —— HUD 电量弧仅是氛围元素，精确读数应看 get_glasses_status 工具结果。
 * 官方表盘已有电量显示，bind 默认别用（docs/hud-dsl.md 已标注）。
 */
object HudDataHub {
    private const val TAG = "HudDataHub"

    /** 合并节流窗口：事件驱动低频源，400ms 合并足够（蓝牙串行纪律：小包匀速） */
    private const val MIN_FLUSH_INTERVAL_MS = 400L

    private const val GLASS_BATTERY_TTL_MS = 10 * 60_000L

    /** 当前值（key→字符串，与 TOPIC_HUD_DATA 载荷同格式；value 可为空串=清数据） */
    private val data = ConcurrentHashMap<String, String>()

    /** 各 key 值到达锚点（elapsedRealtime）：timer 键据此本地走秒 */
    private val anchors = ConcurrentHashMap<String, Long>()

    /** 待发键集合（合并窗口） */
    private val dirty = ConcurrentHashMap.newKeySet<String>()

    private val flushScheduled = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "hud-data-hub").apply { isDaemon = true }
    }

    private var ctx: Context? = null
    private var lastFlushAt = 0L

    @Volatile
    private var lastGlassBatteryAt = 0L

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                update("battery_phone", (level * 100 / scale).toString())
            }
        }
    }

    /** App 级注册一次（`LabApplication.setCxrL`）。 */
    fun attach(context: Context) {
        ctx = context.applicationContext
        runCatching {
            context.applicationContext.registerReceiver(
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            )
        }.onFailure { Log.w(TAG, "register battery receiver failed: ${it.message}") }
    }

    // ── 采集入口（任意线程；同值幂等不发）──

    fun updateBatteryGlass(pct: Int) = update("battery_glass", pct.coerceIn(0, 100).toString())

    fun updateLink(connected: Boolean) =
        update("link", if (connected) "connected" else "disconnected")

    fun updateAiState(busy: Boolean) = update("ai_state", if (busy) "busy" else "idle")

    /** 计时器剩余秒数；≤0 = 无进行中的计时器（清数据） */
    fun updateTimer(remainingSec: Long) = update("timer", remainingSec.coerceAtLeast(0).toString())

    /** 距下一日程开始的秒数；≤0 = 无即将开始的日程（清数据） */
    fun updateCalendarNext(secondsUntilBegin: Long) =
        update("calendar_next", if (secondsUntilBegin > 0) secondsUntilBegin.toString() else "")

    /** 待摘要通知数；≤0 = 无（清数据） */
    fun updateUnread(count: Int) =
        update("unread", if (count > 0) count.coerceAtMost(99).toString() else "")

    /** hud_display 工具写入的短文本（≤20 字符，超出截断）；空串 = 清除 */
    fun updateToolResult(text: String) = update("tool_result", text.trim().take(HudDsl.MAX_TEXT_CHARS))

    /** 预览卡取实时数据（key→原始值）；[currentAnchors] 供 timer 走秒 */
    fun current(): Map<String, String> = HashMap(data)

    fun currentAnchors(): Map<String, Long> = HashMap(anchors)

    /**
     * 重连后全量重发：眼镜端每次新会话 dataMap 从空开始，纯增量事件会让它缺失
     * 断连期间更新的键（含 tool_result 等）。由连接建立点（CxrLHiRokidSession.
     * notifyConnectionChanged）调用；节流合并保证最多一包。
     */
    fun resendAll() {
        if (data.isEmpty()) return
        dirty.addAll(data.keys)
        scheduleFlush()
    }

    private fun update(key: String, value: String) {
        val old = data.put(key, value)
        if (old == value && anchors.containsKey(key)) return
        anchors[key] = SystemClock.elapsedRealtime()
        dirty.add(key)
        scheduleFlush()
    }

    private fun scheduleFlush() {
        if (flushScheduled.compareAndSet(false, true)) {
            executor.execute { flush() }
        }
    }

    /** 合并节流：窗口内多次变化合并为一包（只带变化的键）。 */
    private fun flush() {
        try {
            val wait = MIN_FLUSH_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastFlushAt)
            if (wait > 0) {
                executor.schedule({ flush() }, wait, TimeUnit.MILLISECONDS)
                return
            }
            lastFlushAt = SystemClock.elapsedRealtime()
            flushNow()
        } finally {
            flushScheduled.set(false)
        }
        // flushNow 期间又来的变化 → 再排一轮
        if (dirty.isNotEmpty()) scheduleFlush()
    }

    private fun flushNow() {
        val keys = dirty.toList()
        if (keys.isEmpty()) return
        if ("battery_glass" in keys) {
            lastGlassBatteryAt = SystemClock.elapsedRealtime()
        } else {
            maybeRefreshGlassBattery()
        }
        val entries = keys.mapNotNull { k -> data[k]?.let { k to it } }
        if (entries.isEmpty()) return
        dirty.removeAll(entries.map { it.first }.toSet())
        Log.i(TAG, "hud data↓ ${entries.joinToString { "${it.first}=${it.second}" }}")
        send(entries)
    }

    /**
     * battery_glass 惰性刷新：随其他 flush 搭车（TTL 内不重查）。查询走眼镜 ADB
     * `dumpsys battery`（与 get_glasses_status 工具同源）；ADB 不可得则静默保持无数据。
     */
    private fun maybeRefreshGlassBattery() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastGlassBatteryAt < GLASS_BATTERY_TTL_MS) return
        lastGlassBatteryAt = now
        val context = ctx ?: return
        executor.execute {
            runCatching {
                synchronized(ToolRegistry.adbLock) {
                    val client = ToolRegistry.adbClient(context) ?: return@execute
                    val raw = client.getBatteryInfo()
                    val level = Regex("level: (\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull()
                    if (level != null) updateBatteryGlass(level)
                }
            }.onFailure { Log.d(TAG, "glass battery refresh skipped: ${it.message}") }
        }
    }

    /** 下行门禁三态与 GlassesProcessBridge.send 同款：Cap.HUD + liveSession + aiCmdLock。 */
    private fun send(entries: List<Pair<String, String>>) {
        if (GlassesHandshake.supports(LinkProtocol.Cap.HUD) != true) return
        val session = GlassToolConfirmChannel.global.liveSession() ?: return
        val link = session.cxrLink ?: return
        runCatching {
            synchronized(session.aiCmdLock) {
                val caps = Caps()
                for (f in AiChannel.encodeHudData(entries)) caps.write(f)
                session.rawSendCustomCmd(link, AiChannel.TOPIC_HUD_DATA, caps)
            }
        }.onFailure { Log.w(TAG, "send hud data failed: ${it.message}") }
    }
}
