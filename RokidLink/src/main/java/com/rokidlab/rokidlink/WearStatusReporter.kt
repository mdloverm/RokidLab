package com.rokidlab.rokidlink

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.rokidlab.protocol.Channels
import com.rokidlab.protocol.ControlMessage
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 眼镜端「镜腿折叠/展开」上报（2026-12-02，独立蓝牙线路）。
 *
 * 数据源：眼镜系统 property `vendor.rkd.glasses.is_spread`（P-sensor 硬件直出，
 * 0=折叠摘下 / 1=展开佩戴）。折叠/展开时 SysCfg-Psensor 稳定更新该属性，
 * **无佩戴开关闸门**（对比 CXR SDK 的 onWearingStatusNotify 受眼镜侧
 * getWearingSwitch + DEVICE_MANAGE 双重拦截，真机上收不到）。
 *
 * 通道：LabLink ctl 流 [ControlMessage.wearReport]，走 LabLinkServer 的**专用蓝牙 SCN
 * 隧道**（BtTunnelServer.labLinkServerSocket）——不依赖 WiFi（折叠时
 * disableWifiWithTakeOff 会关 WiFi），也不依赖 CXR SDK 的会话链路。
 *
 * 触发：周期轮询（[POLL_MS]）+ 状态变化才上报；会话刚建立时强制补发当前态，
 * 保证手机端连上后立刻拿到真实佩戴状态（不靠「变化」碰运气）。
 * 复用 LabLinkServer 的 hasActiveSession 判据：无会话时只读属性更新缓存、不发，
 * 下次会话 up 时用 lastReported 对比强制补发。
 *
 * 线程：独立 [HandlerThread]，getprop 子进程 + waitFor 在后台线程执行（实测 am/getprop
 * 在回调线程偶发挂起，绝不占主线程/推送线程）。
 */
internal object WearStatusReporter {

    private const val TAG = KeyButtonService.TAG
    private const val PROP_SPREAD = "vendor.rkd.glasses.is_spread"

    /** 轮询间隔：折叠最多 2s 被感知（足够；折叠后眼镜仍存活、蓝牙仍在） */
    private const val POLL_MS = 2_000L

    /** getprop 子进程等待上限，防半开挂死轮询线程 */
    private const val PROP_TIMEOUT_MS = 1_500L

    @Volatile
    private var running = false

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    /** 上一次成功上报的佩戴态；null=从未上报（会话 up 时强制补发） */
    @Volatile
    private var lastReported: Boolean? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                val wearing = readSpread()
                val server = LabLinkServer.active
                val sessionUp = server?.hasActiveSession == true
                if (wearing == null) {
                    Log.w(TAG, "wear report: read $PROP_SPREAD failed, skip")
                } else if (sessionUp && wearing != lastReported) {
                    val payload = ControlMessage.wearReport(wearing)
                    val accepted = server!!.sendUp(Channels.CTL, payload)
                    Log.i(TAG, "wear report: spread=${if (wearing) 1 else 0} -> " +
                        "sendUp accepted=$accepted (${server.snapshot()})")
                    // 只有提交成功才更新 lastReported：失败下轮重试，避免「发了没到」静默丢
                    if (accepted) lastReported = wearing
                } else if (!sessionUp) {
                    // 无会话：保持 lastReported 不动，会话 up 后强制补发当前态
                    Log.d(TAG, "wear report: no LabLink session, cache spread=${if (wearing) 1 else 0}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "wear report poll error: ${e.message}")
            }
            handler?.postDelayed(this, POLL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        lastReported = null
        val thread = HandlerThread("wear-status-reporter").apply { start() }
        handlerThread = thread
        handler = Handler(thread.looper)
        handler?.post(pollRunnable)
        Log.i(TAG, "WearStatusReporter started (prop=$PROP_SPREAD, poll=${POLL_MS}ms)")
    }

    fun stop() {
        running = false
        handler?.removeCallbacks(pollRunnable)
        handler = null
        handlerThread?.quitSafely()
        handlerThread = null
        lastReported = null
        Log.i(TAG, "WearStatusReporter stopped")
    }

    /** 读镜腿展开属性；null = 读不到/格式非法（不猜，避免误报折叠） */
    private fun readSpread(): Boolean? {
        val p = try {
            Runtime.getRuntime().exec(arrayOf("getprop", PROP_SPREAD))
        } catch (e: IOException) {
            return null
        }
        try {
            if (!p.waitFor(PROP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroy()
                return null
            }
            val raw = p.inputStream.bufferedReader().use { it.readText() }.trim()
            return when (raw) {
                "0" -> false
                "1" -> true
                else -> null
            }
        } finally {
            p.destroy()
        }
    }
}
