package com.rokidlab.rokidlink

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference

/**
 * 手机失联自动退出（2026-11-26 省电）。
 *
 * ## 为什么需要
 * 真机实测（Lab 关闭后）：眼镜端 RokidLink 仍在跑，桌宠 HUD 继续按 30fps 解码渲染 ——
 * `hud-video` 线程单核 93.7% CPU、显示层每秒 20+ 次提交永不 idle（屏幕不休眠）。
 * 手机进程消失后没有任何人会通知眼镜端停止，而 [ResidentWatchdog] 是纯常驻设计
 * （`cancelHeartbeat` 此前无调用方），进程永不退出。
 *
 * ## 判活依据（双信号，任一成立即视为手机还在）
 * 1. **RFCOMM/WiFi 推送长连接在线**（[AsrPushServer]，最主要）—— socket 由手机进程持有，手机一死必断
 * 2. 手机端每 5s 一条 CXR 下行 ping（`AiChannel.TOPIC_PING`）—— 推送连接异常时兜底
 *
 * 连续 [IDLE_EXIT_MS] 两个信号都没有，判定手机已退出。
 *
 * ## 第三个退出条件：镜腿折叠（2026-12-15）
 * 上述双信号都是「手机是否还在」，但真机实测（2026-12-15）：**合镜腿后两个信号都还在**
 * ——手机 keepLabLink/keepCxrLink 设计 + 5s ping 保活不受理佩戴门禁，把 IdleExitGuard
 * 永远喂活，合腿后 RokidLink 仍单核 ~43%（lablink/tunnel 泵线程持续工作）。
 * 根治判据改为物理事实：**合腿 = 用户摘下眼镜 = 无论手机是否在线都退出**。
 * 由 [WearStatusReporter] 轮询 P-sensor 属性（`vendor.rkd.glasses.is_spread`），
 * 连续多次读到折叠后回调 [onGlassesFolded]（含防抖，避免 P-sensor 抖动误杀）。
 * 展开恢复走既有机制：手机端 `ensureRokidLinkRunning()` 经 CXR openapp 自动拉起
 * （冷启动 1~3s，实测 ~2s），手机感知展开的 wearCallback/device info 来自系统
 * cxrservice，不依赖本进程存活。
 *
 * 为什么不能只看 ping：真机实测（2026-11-26）CXR 链路刚重建的窗口里 ping 发不出去
 * （手机侧连续 `downlink ping error`），只看 ping 会在开 Lab 后误判手机离线。
 * 为什么不能看"任意下行"：冷启动时 `app_start`/`hello` 先到、ping 后到，会把眼镜端
 * 骗进 15s 倒计时，开 Lab 二十秒后自己退出。
 *
 * 从未收到过任何存活信号的情况按 [ORPHAN_EXIT_MS] 兜底（冷启动建链可能 20~30s，不能按 15s 判死）。
 *
 * ## 退出动作（顺序很重要）
 * 1. 取消 [ResidentWatchdog] 心跳 alarm —— 否则 5min 后广播会把刚退出的进程再拉起来（醒一次退一次）
 * 2. 停 [BtTunnelService] / [KeyButtonService] —— 释放蓝牙隧道与前台服务
 * 3. 杀进程 —— HUD 悬浮窗、MediaCodec、CXR 订阅随进程一起释放
 *
 * 下次打开 Lab 由手机端 `ensureRokidLinkRunning()` 自动拉起（CXR openapp → 冷启动 1~3s）。
 */
object IdleExitGuard {

    private const val TAG = "IdleExitGuard"

    /** 判定手机失联的空闲阈值（毫秒）：漏 3 次 5s ping */
    internal const val IDLE_EXIT_MS = 15_000L

    /** 检查周期（毫秒） */
    internal const val CHECK_INTERVAL_MS = 5_000L

    /**
     * 孤儿兜底（毫秒）：服务起来后**从未**收到任何手机下行（手机端一直没连上/被卸载），
     * 超过该时长同样退出，避免永久常驻。
     */
    internal const val ORPHAN_EXIT_MS = 180_000L

    private val handler = Handler(Looper.getMainLooper())

    /** 最近一次收到手机下行的时刻（[SystemClock.elapsedRealtime]） */
    @Volatile
    private var lastAliveElapsedMs = 0L

    /** 是否已经收到过至少一条手机下行 —— 收到前不计入失联计时（冷启动建链可能要 20~30s） */
    @Volatile
    private var everAlive = false

    /** 武装时刻：用于「从未连上手机」的孤儿兜底 */
    @Volatile
    private var armedAtElapsedMs = 0L

    @Volatile
    private var armed = false

    /**
     * RFCOMM/WiFi 推送长连接的在线状态（[AsrPushServer] 维护）。
     *
     * 这是**最可靠的判活信号**：socket 由手机进程持有，手机一被杀立刻断；
     * 而 CXR 下行 ping 在链路刚重建的窗口里会发不出去（实测 `downlink ping error` 连发）。
     */
    @Volatile
    private var pushConnected = false

    /** 弱引用：进程级单例持有 Context 不应延长 Activity/Service 生命周期 */
    private var contextRef: WeakReference<Context>? = null

    private val check = object : Runnable {
        override fun run() {
            if (!armed) return
            val now = SystemClock.elapsedRealtime()
            if (!everAlive) {
                // 从未连上手机：按孤儿兜底计时（冷启动建链可能要 20~30s，不能用 15s 判死）
                if (now - armedAtElapsedMs >= ORPHAN_EXIT_MS) {
                    val ctx = contextRef?.get()
                    if (ctx == null) {
                        armed = false
                        return
                    }
                    shutdown(ctx, "never connected (${ORPHAN_EXIT_MS}ms)")
                    return
                }
                handler.postDelayed(this, CHECK_INTERVAL_MS)
                return
            }
            if (pushConnected) {
                // 推送长连接还在 = 手机进程还在，不必再看 ping 是否到
                lastAliveElapsedMs = now
                handler.postDelayed(this, CHECK_INTERVAL_MS)
                return
            }
            val idleMs = now - lastAliveElapsedMs
            if (idleMs >= IDLE_EXIT_MS) {
                val ctx = contextRef?.get()
                if (ctx == null) {
                    armed = false
                    return
                }
                shutdown(ctx, "phone silent for ${IDLE_EXIT_MS}ms")
                return
            }
            handler.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    /**
     * 武装看门狗。由 [KeyButtonService.onCreate] 调用；重复调用只重置计时。
     *
     * 武装即开始计时：眼镜端被拉起后若手机一直没连上（也没任何下行），
     * [IDLE_EXIT_MS] 后同样退出 —— 单独启动且无人使用的眼镜端没有理由常驻耗电。
     */
    fun arm(context: Context) {
        contextRef = WeakReference(context.applicationContext)
        armedAtElapsedMs = SystemClock.elapsedRealtime()
        if (armed) return
        armed = true
        handler.removeCallbacks(check)
        handler.postDelayed(check, CHECK_INTERVAL_MS)
        Log.i(TAG, "armed: exit after ${IDLE_EXIT_MS}ms without phone downlink (orphan ${ORPHAN_EXIT_MS}ms)")
    }

    /** 收到任意手机下行时刷新活性（由 [CxrBridgeCoordinator] 的 ping 订阅调用） */
    fun onPhoneAlive() {
        lastAliveElapsedMs = SystemClock.elapsedRealtime()
        if (!everAlive) {
            everAlive = true
            Log.i(TAG, "phone alive (first downlink) — idle exit timer starts from now")
        }
    }

    /** 推送长连接建立（[AsrPushServer.attachClient]） */
    fun onPushConnected() {
        pushConnected = true
        onPhoneAlive()
    }

    /** 推送长连接断开（[AsrPushServer] 确认当前客户端下线）：从此刻起按 [IDLE_EXIT_MS] 倒计时 */
    fun onPushDisconnected() {
        pushConnected = false
        lastAliveElapsedMs = SystemClock.elapsedRealtime()
    }

    /**
     * 距最近一次手机存活信号（推送长连接在线 或 最近一次手机下行）的毫秒数。
     * 返回 `-1` 表示**从未**收到过存活信号（冷启动建链期，调用方不应按失联判定）。
     * 供 [HeadImuService] 的 keepAlive 看门狗复用同一判活信号，不另起信号源。
     */
    fun phoneSilentMs(): Long {
        if (pushConnected) return 0L
        if (!everAlive) return -1L
        return (SystemClock.elapsedRealtime() - lastAliveElapsedMs).coerceAtLeast(0L)
    }

    /**
     * 镜腿折叠（[WearStatusReporter] 连续确认 `is_spread=0` 后回调）。
     *
     * 物理事实优先于链路信号：合腿 = 用户摘下眼镜，无论手机是否在线（ping 仍在喂、
     * 推送 socket 仍由手机持有）都立即走 [shutdown] 退出省电。不受 [armed]/
     * everAlive 计时约束——那两条是「手机失联」的判据，与「用户离场」是两回事。
     * 展开后的拉起由手机端 ensureRokidLinkRunning 负责，与本类无关。
     */
    fun onGlassesFolded() {
        val ctx = contextRef?.get()
        if (ctx == null) {
            Log.w(TAG, "folded exit skipped: no context (service already gone)")
            return
        }
        shutdown(ctx, "glasses folded (temple closed)")
    }

    private fun shutdown(context: Context, reason: String) {
        armed = false
        handler.removeCallbacks(check)
        Log.i(TAG, "$reason — exiting to save power")
        // 1) 先撤心跳：否则 5min 后 WATCHDOG_HEARTBEAT 广播会把进程再拉起来
        runCatching { ResidentWatchdog.cancelHeartbeat(context) }
            .onFailure { Log.w(TAG, "cancelHeartbeat failed: ${it.message}") }
        // 2) 停常驻服务（蓝牙隧道 + 按键服务），前台通知随之撤销
        runCatching { context.stopService(Intent(context, BtTunnelService::class.java)) }
            .onFailure { Log.w(TAG, "stop BtTunnelService failed: ${it.message}") }
        runCatching { context.stopService(Intent(context, KeyButtonService::class.java)) }
            .onFailure { Log.w(TAG, "stop KeyButtonService failed: ${it.message}") }
        // 3) 杀进程：HUD 悬浮窗 / MediaCodec / CXR 订阅一并释放
        handler.postDelayed({
            Log.i(TAG, "killing process for idle exit")
            runCatching { Process.killProcess(Process.myPid()) }
        }, 300L)
    }
}
