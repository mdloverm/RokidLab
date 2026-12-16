package com.rokidlab.rokidlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 蓝牙隧道前台服务（眼镜端）
 *
 * 独立于 Activity 生命周期，确保蓝牙隧道服务端持续运行。
 * 手机端 BtTunnelClient 通过 RFCOMM 连接，透传 TCP 流量到眼镜本地服务。
 *
 * 同时负责启用 ADB TCP (port 5555)：MainActivity 在无 WiFi 时会直接 finish，
 * 其 enableAdbTcp() 不会执行，导致纯蓝牙模式下隧道连不上本地 adbd。
 * 故将 ADB 启用逻辑迁移到本服务，保证无论有无 WiFi 都可用。
 */
class BtTunnelService : Service() {
    companion object {
        private const val TAG = "BtTunnelService"
        private const val NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "BtTunnel"
        private const val ADB_PORT = 5555

        /** 蓝牙未开启时隧道重启的重试间隔 */
        private const val BT_RETRY_INTERVAL_MS = 3_000L

        /** startForeground 被拒后的重试间隔 / 上限 */
        private const val FOREGROUND_RETRY_INTERVAL_MS = 5_000L
        private const val MAX_FOREGROUND_RETRIES = 10

        /** 健康看门狗巡检间隔 */
        private const val WATCHDOG_INTERVAL_MS = 30_000L

        /**
         * adbd 端口启用是否正在进行（全局单飞标志）。
         * [BtTunnelServer] 据此对 5555 的冷启 ECONNREFUSED 做有界等待重试；
         * [checkHealth] 据此避免与进行中的启用并发再来一轮。
         */
        @Volatile
        var adbEnabling: Boolean = false
            private set

        /** 串行化 [ensureAdbTcp] 的「检查-占位」临界区 */
        private val adbEnableLock = Any()

        fun start(context: Context) {
            val intent = Intent(context, BtTunnelService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BtTunnelService::class.java))
        }

        /**
         * 统一入口：确保眼镜本地 adbd 在 [ADB_PORT] 监听（幂等、全局单飞）。
         *
         * 为什么不能无条件 `ctl.restart adbd`（历史行为，2026-12 修复）：
         *   1) adbd 已在监听时重启它 = 每次 App 进程启动都把正在服务的 adbd 杀掉，制造
         *      1~6s 的 `127.0.0.1:5555 ECONNREFUSED` 窗口（实机日志：隧道 10.79 就绪 →
         *      10.66/11.11 两次 ctl.restart → 手机端 12.24、14.71 连续 EConnRefused → 16.36 才通）；
         *   2) MainActivity 与 BtTunnelService 此前各起一个线程各重启一次，adbd 被连杀两次，
         *      空窗进一步拉长且会打断手机端已在用的 ADB 连接。
         * 现在：已监听直接返回；启用中不重复进入；MainActivity 只轮询等结果更新 UI。
         */
        fun ensureAdbTcp(context: Context) {
            val app = context.applicationContext
            synchronized(adbEnableLock) {
                if (adbEnabling) return
                if (isAdbTcpListening()) {
                    Log.i(TAG, "ADB TCP already listening on $ADB_PORT, skip adbd restart")
                    return
                }
                adbEnabling = true
            }
            try {
                Thread({ enableAdbTcp(app) }, "enable-adb-tcp").apply {
                    // 不随 Service onDestroy 中断：中断 sleep 曾直接把进程打成 FATAL EXCEPTION:
                    // enable-adb-tcp（BtTunnelService.kt:306），且让 adbd 就绪是系统级一次性动作，
                    // 服务销毁无需打断 —— 最长约 15s 自然结束。
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                adbEnabling = false
                Log.e(TAG, "failed to start enable-adb-tcp thread", e)
            }
        }

        /** 启用 ADB TCP：setprop 端口 + 重启 adbd + 逐秒探测，最多 3 轮 */
        private fun enableAdbTcp(app: Context) {
            try {
                Log.i(TAG, app.getString(R.string.log_try_enable_adb_tcp))
                try {
                    Runtime.getRuntime().exec(arrayOf("setprop", "service.adb.tcp.port", ADB_PORT.toString()))
                    Thread.sleep(300)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    Log.i(TAG, app.getString(R.string.log_interrupted))
                    return
                } catch (e: Exception) {
                    Log.e(TAG, "setprop failed", e)
                }

                for (attempt in 1..3) {
                    // 每轮重启前再看一眼：可能已被其他路径（或上一轮迟到的 adbd）拉起
                    if (isAdbTcpListening()) {
                        Log.i(TAG, "ADB TCP already listening on $ADB_PORT, skip restart")
                        return
                    }
                    Log.i(TAG, app.getString(R.string.log_try_attempt, attempt))
                    tryExec("setprop", "ctl.restart", "adbd")

                    for (wait in 1..4) {
                        try {
                            Thread.sleep(1000)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            Log.i(TAG, app.getString(R.string.log_interrupted))
                            return
                        }
                        if (isAdbTcpListening()) {
                            Log.i(TAG, app.getString(R.string.log_adb_tcp_enabled, attempt, wait))
                            return
                        }
                    }
                }
                Log.w(TAG, app.getString(R.string.log_retry_failed))
            } finally {
                adbEnabling = false
            }
        }

        /** 探测 adbd 是否在 [ADB_PORT] 监听（只探本地回环，不依赖 WiFi） */
        private fun isAdbTcpListening(): Boolean {
            var socket: Socket? = null
            return try {
                socket = Socket()
                socket.connect(InetSocketAddress("127.0.0.1", ADB_PORT), 500)
                socket.close()
                true
            } catch (e: Exception) {
                try { socket?.close() } catch (_: Exception) {}
                false
            }
        }

        private fun tryExec(vararg cmd: String) {
            try {
                val p = Runtime.getRuntime().exec(cmd)
                p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
                p.destroy()
            } catch (e: Exception) {
                Log.d(TAG, "command failed: ${cmd.joinToString(" ")}")
            }
        }
    }

    private var tunnelServer: BtTunnelServer? = null

    /**
     * LabLink 服务端（v3.1 重构旁路）：与 ADB 隧道/推送通道并行新建、旧路不删。
     * TCP 监听不依赖蓝牙（WiFi 直连 + RFCOMM 透传兜底两条路径共用同一监听）。
     *
     * ⚠️ 实例不再由本类持有：LabLinkServer 的生命周期改由 [LabLinkBootstrap] 进程级
     *    幂等托管（onCreate / onStartCommand / 30s 巡检 / CXR ll_discover 四入口共用）。
     *    曾因「唯一启动点 + 空比较写错」导致服务端从未创建、全量静默回落 CXR。
     * 会话令牌由手机端经 CXR ll_discover 引导（任务 #3 接线）。
     */

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 蓝牙未开启时的延迟重试任务（防重复叠加） */
    private val tunnelRetryRunnable = Runnable { startTunnel() }

    /** 蓝牙状态广播：蓝牙关闭时服务不再自杀，开启后自动重启隧道 */
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
            ) {
                Log.i(TAG, "Bluetooth turned on, restarting tunnel")
                startTunnel()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 兜底：startForegroundService 后系统要求 5 秒内建立前台状态，
        // 若 onCreate 因主线程繁忙延迟，这里再补一次，避免 ForegroundServiceDidNotStartInTimeException 崩溃
        startForegroundSafe("onStartCommand")
        // 与前台状态同级的兜底：onCreate 中途失败/被抢占时仍能拉起数据面（幂等，开销仅一次状态检查）
        LabLinkBootstrap.ensureStarted("onStartCommand")
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundSafe("onCreate")
        // 监听蓝牙开启广播：蓝牙恢复后自动重启隧道，避免通道永久失效
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(bluetoothStateReceiver, filter)
        }
        startTunnel()
        // 独立于 Activity 启用 ADB TCP，确保纯蓝牙模式下 adbd 监听 5555
        // （全局单飞 + 已监听则跳过，不再无条件重启 adbd）
        ensureAdbTcp(this)
        // LabLink 服务端（旁路新建，不动既有通道；见 lablink-protocol-design.md）
        LabLinkBootstrap.ensureStarted("service-onCreate")
        // 镜腿折叠/展开上报：经 LabLink 专用蓝牙隧道走，不依赖 SDK 佩戴回调 / WiFi。
        // 折叠后 RokidLink 进程存活、蓝牙在，上报能持续工作（真机验证）。
        WearStatusReporter.start()
        // LabLink 令牌文件交接引导：手机经 ADB-over-BT 写令牌文件，本端轮询就地
        // provisionToken —— 空闲期 CXR 链路不在时 LabLink 会话也能建立（独立线路关键）。
        LabTokenProvisioner.start(this)
        // 健康看门狗：隧道异常 / ADB 失效 / BridgeActivity 销毁时自动恢复，防止链路永久失效
        startWatchdog()
    }

    /**
     * 安全进入前台状态：后台 FGS 启动受限（bg restriction）时**不崩溃**，
     * 降级为普通服务继续运行，并延迟重试转前台（进程获得前台窗口/系统放行后可能成功）。
     * 若不捕获该异常，服务 onCreate 会崩溃导致系统反复 restart 而隧道始终不可用。
     */
    private fun startForegroundSafe(tag: String) {
        try {
            startForeground(NOTIFICATION_ID, createNotification())
            foregroundRetryCount = 0
            Log.i(TAG, "startForeground ok ($tag)")
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed ($tag): ${e.message}")
            retryStartForeground()
        }
    }

    /** startForeground 被拒后的延迟重试（每 5s，最多 10 次） */
    private var foregroundRetryCount = 0
    private fun retryStartForeground() {
        if (foregroundRetryCount >= MAX_FOREGROUND_RETRIES) {
            Log.w(TAG, "Give up startForeground retry after $MAX_FOREGROUND_RETRIES attempts")
            return
        }
        foregroundRetryCount++
        mainHandler.postDelayed({
            try {
                startForeground(NOTIFICATION_ID, createNotification())
                foregroundRetryCount = 0
                Log.i(TAG, "startForeground ok on retry #$foregroundRetryCount")
            } catch (e: Exception) {
                Log.w(TAG, "startForeground retry #$foregroundRetryCount failed: ${e.message}")
                retryStartForeground()
            }
        }, FOREGROUND_RETRY_INTERVAL_MS)
    }

    // ---------------- 健康看门狗 ----------------

    private val watchdogRunnable = Runnable { checkHealth() }

    /** 每 30s 巡检：隧道服务 / ADB TCP，任一失效自动恢复 */
    private fun startWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun checkHealth() {
        try {
            // 隧道健康：BtTunnelServer 停止则重建（被系统停服务后 START_STICKY 重启场景）。
            // 注意：不再保活任何可见 Activity —— 常驻透明层会抢占眼镜顶层 resumed 身份，
            // 导致官方触摸板/乐奇控制失灵（用户须先在眼镜上 HOME 退出一次才能恢复）。
            if (tunnelServer?.isRunning != true) {
                Log.w(TAG, "Tunnel server not running, restarting tunnel")
                startTunnel()
            }
            // LabLink 监听健康：accept 线程意外死亡 / 绑定失败 / 服务重建后的第二重自愈。
            // 判据是「真在 listen」而非「active 非空」，避免持有绑定失败的死实例。
            if (LabLinkServer.active?.isListening != true) {
                Log.w(TAG, "LabLink not listening, rebuilding")
                LabLinkBootstrap.ensureStarted("watchdog")
            }
            // ADB TCP 健康：adbd 被系统重置后 5555 不再监听时自动补拉。
            // （旧注释一直写着会巡检 ADB TCP，但代码里此前只有隧道与 LabLink 两项。）
            // 正常已监听时只花一次本地回环 connect；启用中由 adbEnabling 挡住不重复进入。
            if (!adbEnabling && !isAdbTcpListening()) {
                Log.w(TAG, "ADB TCP not listening on $ADB_PORT, re-enabling")
                ensureAdbTcp(this)
            }
        } catch (e: Exception) {
            Log.w(TAG, "checkHealth error: ${e.message}")
        }
        startWatchdog()
    }

    // ---------------- 自愈重启 ----------------
    //
    // 自愈补拉已统一收口到 [ResidentWatchdog]（AlarmManager 驱动，跨进程死亡有效）：
    // 见下方 onDestroy 的调用与 ResidentWatchdog.scheduleRetry。
    // 原先此处有一份 Handler.postDelayed 递归重试的实现（retryRestartSelf）——
    // 它随进程消亡而失效，且其「startService 规避 FGS 限制」的手法已被
    // ResidentWatchdog.startResidentService 的回退逻辑覆盖，故整段删除。

    /**
     * 释放当前隧道服务端实例（幂等）。
     * 必须先 stop 再置空：BtTunnelServer 的 keep-alive accept 线程与 serverSocket 只有
     * stop() 才会关闭，直接丢弃引用会让旧实例变成孤儿，永久占住 RFCOMM SCN。
     */
    private fun releaseTunnelServer() {
        runCatching { tunnelServer?.stop() }
        tunnelServer = null
    }

    /** 延迟重试启动隧道：先清掉已排队的重试，避免多个重试叠加各建一个实例 */
    private fun scheduleTunnelRetry() {
        mainHandler.removeCallbacks(tunnelRetryRunnable)
        mainHandler.postDelayed(tunnelRetryRunnable, BT_RETRY_INTERVAL_MS)
    }

    private fun startTunnel() {
        try {
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (adapter?.isEnabled != true) {
                // 蓝牙未开启时不自杀：先释放旧监听（否则旧 serverSocket 占着 SCN 成为孤儿），延迟重试；
                // 蓝牙开启广播到达时也会立即重试
                releaseTunnelServer()
                Log.w(TAG, "Bluetooth disabled, will retry tunnel")
                scheduleTunnelRetry()
                return
            }
            // 先停旧实例再建新：蓝牙关闭/启动失败等场景下旧 serverSocket 可能仍注册着 SCN，
            // 直接 new 会把旧实例（含其 accept 线程与 socket）变成永远不释放的孤儿，
            // 新实例 listen 失败或与孤儿在同一 SCN 上双监听
            releaseTunnelServer()
            val server = BtTunnelServer()
            tunnelServer = server
            val ok = server.start(adapter)
            Log.i(TAG, "BtTunnelServer started: $ok")
            if (!ok) {
                Log.e(TAG, "Failed to start BtTunnelServer, will retry")
                releaseTunnelServer()
                scheduleTunnelRetry()
                return
            }
            // 启动成功：清掉排队中的重试，否则稍后重试会再建一个实例（孤儿 + 双监听）
            mainHandler.removeCallbacks(tunnelRetryRunnable)
            // 第二 RFCOMM 通道：ASR 文字实时推送（长连接，独立于 ADB 隧道）。
            // 失败不影响 ADB 隧道（推送通道降级为手机端文件轮询兜底）。
            val pushOk = AsrPushServer.start(adapter)
            Log.i(TAG, "AsrPushServer started: $pushOk")
        } catch (e: Exception) {
            Log.e(TAG, "startTunnel failed, will retry", e)
            releaseTunnelServer()
            scheduleTunnelRetry()
        }
    }

    // ---------------- LabLink 服务端 ----------------
    //
    // 启动 / 下行接线 / 幂等 / 失败重建已全部迁到 [LabLinkBootstrap]（进程级单例）：
    // 本类只保留 onCreate、onStartCommand、30s 巡检、onDestroy 四个调用点。
    // 不再持有实例字段 —— 服务实例重建时字段会被重置，与进程级 active 容易产生状态分歧。

    override fun onDestroy() {
        mainHandler.removeCallbacks(tunnelRetryRunnable)
        mainHandler.removeCallbacks(watchdogRunnable)
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
        // 不再中断 enable-adb-tcp 线程：interrupt 会抛未捕获 InterruptedException 把进程打成
        // FATAL EXCEPTION（实机 17:27:02 崩溃栈即 BtTunnelService.kt:306），而让 adbd 就绪是
        // 系统级一次性动作，服务销毁无需打断 —— 线程 daemon 且最长 ~15s 自然结束。
        tunnelServer?.stop()
        tunnelServer = null
        AsrPushServer.stop()
        WearStatusReporter.stop()
        LabTokenProvisioner.stop()
        LabLinkBootstrap.stop()
        Log.i(TAG, "BtTunnelService destroyed")
        // 自愈：app idle 可能停掉本服务（实测日志：Stopping service due to app idle），
        // 主动补拉 —— 与 START_STICKY 构成双重保障。
        //
        // ⚠️ 走 ResidentWatchdog（AlarmManager）而不是 Handler.postDelayed：
        //    旧实现的 retryRestartSelf 是 5s 一次的 Handler 递归重试，而 Handler 队列
        //    随进程消亡 —— 「服务被停」与「进程被杀」常常是同一件事，此时重试链直接断开。
        //    Alarm 由 system_server 持有，进程死了也照样投递（详见 ResidentWatchdog 类注释）。
        //
        // 为什么不再自己 startService：ensureResidentServices 会先查运行状态、只补缺失的，
        // 并对「后台启动 FGS 被拒」做了 startService 降级回退 —— 覆盖了旧实现的手工规避。
        ResidentWatchdog.scheduleRetry(this, 0)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BT Tunnel",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Bluetooth tunnel service" }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("RokidLink Tunnel")
                .setContentText("Bluetooth tunnel active")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("RokidLink Tunnel")
                .setContentText("Bluetooth tunnel active")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .build()
        }
    }
}
