package com.rokidlab.phone.glasses

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import com.rokidlab.phone.aiui.AiuiWebHost
import java.util.Locale

/**
 * 眼镜 IMU 数值帧流 → AIUI 页面（`control_head_motion` 的原生侧）。
 *
 * 数据源：[MotionBuffer]（眼镜端 HeadImuService 上行、CXR `rokidlab_imu` 落库）。
 * 页面侧拿到 `{type:'headMotion', frames:[…]}`，字段与 `phoneMotion` 完全同形：
 * `{t, ax,ay,az, gx,gy,gz, qw,qx,qy,qz}`。
 *
 * 投递两条路径都要在（缺一条就会造出「手机上能跑 / 眼镜上没数据」的假绿）：
 * ① 手机预览：`AiuiWebHost.dispatchHostMessageToActive`；
 * ② 眼镜端：复用 `sendAiuiHostMessage`（零协议改动）。
 *
 * 与 [com.rokidlab.phone.imu.PhoneMotionStream] 的差异：
 * 上游采样率由眼镜端决定（HeadImuService，亮屏 20Hz / 息屏 5Hz），本流只负责
 * 「按订阅频率从缓冲取新样本」，不控制采样；因此包里的 frames 可能一次带 1~3 帧。
 */
internal object HeadMotionStream {
    private const val TAG = "HeadMotionStream"
    private const val TICK_MS = 20L
    private const val LEASE_MS = 60_000L
    const val MIN_RATE_HZ = 1
    const val MAX_RATE_HZ = 20
    const val DEFAULT_RATE_HZ = 10
    /** 一包最多带多少帧（上游 20Hz + 20Hz 订阅时约 1~2 帧；积压时截断保新鲜） */
    private const val MAX_FRAMES_PER_PACKET = 4
    /** 超过该时长没有新样本就不发包（避免把陈旧值当实时值推给页面） */
    private const val STALE_MS = 3_000L

    private class Sub(val rateHz: Int, var deadline: Long)

    private val lock = Any()
    private val subs = HashMap<String, Sub>()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var runnable: Runnable? = null

    // ── ticker 线程独占状态 ──
    private var lastFlushAt = 0L
    private var lastSampleT = 0L
    private var seq = 0L

    // ── 计数（status 用） ──
    @Volatile private var packetsOut = 0L
    @Volatile private var framesOut = 0L
    @Volatile private var packetsDropped = 0L

    /** 由 `control_head_motion(action=start)` 调用；重复 start 只续租。 */
    fun start(owner: String, rateHz: Int): String {
        val o = owner.trim().ifBlank { "page" }
        val req = rateHz.coerceIn(MIN_RATE_HZ, MAX_RATE_HZ)
        val now = System.currentTimeMillis()
        val info = synchronized(lock) {
            subs[o] = Sub(req, now + LEASE_MS)
            if (thread == null) startTickerLocked()
            val effective = subs.values.maxOf { it.rateHz }
            Triple(effective, subs.size, thread != null)
        }
        // lease 改造 P3：订阅与上游流租约二者合一 —— 订阅即 acquire，
        // 流存活与否由 lease.reconcile 统一决策（keepAlive 从 RESIDENT 租约算）。
        GlassToolConfirmChannel.global.liveSession()?.imuLease?.acquireHeadMotion(o)
        val (effective, count, running) = info
        if (!running) {
            return "订阅失败：帧流线程未能启动。请如实告知用户，不要编造姿态数据。"
        }
        return "已订阅眼镜 IMU 数值帧（${effective}Hz，订阅者 $count 个，租约 60 秒）。" +
            "页面在 onMessage 收 type=headMotion 的 frames；onHide / 离开页面时必须调 action=stop，" +
            "否则 60 秒租约到期会自动停。数据来自眼镜端 20Hz（息屏 5Hz）上行的 MotionBuffer。"
    }

    /** 由 `control_head_motion(action=stop)` 调用。上游流是否保留由 lease 按剩余租约决定。 */
    fun stop(owner: String): String {
        val o = owner.trim().ifBlank { "page" }
        val left = synchronized(lock) {
            subs.remove(o)
            if (subs.isEmpty()) stopTickerLocked()
            subs.size
        }
        // lease 改造 P3：退订即 release。若还有常驻/其它交互租约，reconcile 自动保流；
        // 否则最后一次 release 发 stop。无需调用方再按规则态补发 imu_ctrl。
        GlassToolConfirmChannel.global.liveSession()?.imuLease?.releaseHeadMotion(o)
        return if (left > 0) {
            "已退订 $o，仍有 $left 个订阅者在跑，帧流继续。"
        } else {
            "已退订 $o，眼镜 IMU 帧流已停止。"
        }
    }

    fun status(): String {
        val (count, effective) = synchronized(lock) {
            subs.size to (subs.values.maxOfOrNull { it.rateHz } ?: 0)
        }
        val age = MotionBuffer.newestAgeMs()
        return buildString {
            append("眼镜 IMU 帧流：").append(if (count > 0) "运行中" else "未运行")
            append("（").append(effective).append("Hz，订阅者 ").append(count).append(" 个，租约 60 秒）\n")
            append("上游新鲜度：").append(if (age == Long.MAX_VALUE) "无数据" else "${age}ms 前").append('\n')
            append("计数：发出包 ").append(packetsOut)
                .append(" / 发出帧 ").append(framesOut)
                .append(" / 无可投递端丢弃 ").append(packetsDropped).append('\n')
            append("上游为眼镜 HeadImuService（亮屏 20Hz / 息屏 5Hz 批量上行）。")
            append("计数不增长时先查眼镜是否在线、IMU 流是否已武装（imu_start），别直接判成传感器故障。")
        }
    }

    // ═══════════════════ ticker ═══════════════════

    private fun startTickerLocked() {
        val t = HandlerThread("head-motion-stream").apply { start() }
        val h = Handler(t.looper)
        val r = object : Runnable {
            override fun run() {
                runCatching { tick() }.onFailure { Log.w(TAG, "tick failed: ${it.message}") }
                handler?.postDelayed(this, TICK_MS)
            }
        }
        thread = t
        handler = h
        runnable = r
        h.postDelayed(r, TICK_MS)
    }

    private fun stopTickerLocked() {
        runnable?.let { handler?.removeCallbacks(it) }
        runnable = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        var rate = 0
        val expired = mutableListOf<String>()
        var empty = false
        synchronized(lock) {
            // 租约过期清理：页面崩溃/忘记 stop 时最多跑 60 秒
            val it = subs.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value.deadline < now) {
                    expired += e.key
                    it.remove()
                }
            }
            if (subs.isEmpty()) {
                stopTickerLocked()
                empty = true
            } else {
                rate = subs.values.maxOf { it.rateHz }
            }
        }
        // lease 改造 P3：subs 过期与 lease 租约同步回收，避免两套 60s TTL 各走各的时钟
        // （subs 用 wall clock、lease 用 elapsedRealtime）导致流被多开一段时间。
        if (expired.isNotEmpty()) {
            val lease = GlassToolConfirmChannel.global.liveSession()?.imuLease
            expired.forEach { lease?.releaseHeadMotion(it) }
        }
        if (empty) return
        val period = (1000L / rate).coerceAtLeast(20L)
        if (now - lastFlushAt < period) return
        lastFlushAt = now

        if (MotionBuffer.newestAgeMs() > STALE_MS) return
        val fresh = MotionBuffer.recent(2_000L).filter { it.t > lastSampleT }
        if (fresh.isEmpty()) return
        val take = if (fresh.size > MAX_FRAMES_PER_PACKET) {
            fresh.subList(fresh.size - MAX_FRAMES_PER_PACKET, fresh.size)
        } else {
            fresh
        }
        lastSampleT = take.last().t
        val json = buildPacket(now, rate, take)
        val ok = runCatching { dispatch(json) }
            .onFailure { Log.w(TAG, "dispatch failed: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (ok) {
            packetsOut++
            framesOut += take.size
        } else {
            packetsDropped++
        }
    }

    private fun buildPacket(now: Long, rate: Int, frames: List<AiChannel.ImuSample>): String {
        val sb = StringBuilder(96 + frames.size * 160)
        sb.append("{\"type\":\"headMotion\",\"seq\":").append(++seq)
            .append(",\"ts\":").append(now)
            .append(",\"rateHz\":").append(rate)
            .append(",\"frames\":[")
        for ((i, s) in frames.withIndex()) {
            if (i > 0) sb.append(',')
            val qn = s.qw * s.qw + s.qx * s.qx + s.qy * s.qy + s.qz * s.qz
            sb.append("{\"t\":").append(s.t)
                .append(",\"ax\":").append(f(s.ax))
                .append(",\"ay\":").append(f(s.ay))
                .append(",\"az\":").append(f(s.az))
                .append(",\"hasGyro\":true")
                .append(",\"gx\":").append(f(s.gx))
                .append(",\"gy\":").append(f(s.gy))
                .append(",\"gz\":").append(f(s.gz))
                .append(",\"hasRotation\":").append(qn > 0.01f)
                .append(",\"qw\":").append(f(s.qw))
                .append(",\"qx\":").append(f(s.qx))
                .append(",\"qy\":").append(f(s.qy))
                .append(",\"qz\":").append(f(s.qz))
                .append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun f(v: Float): String = String.format(Locale.US, "%.3f", v)

    private fun dispatch(json: String): Boolean {
        var accepted = false
        // ① 手机预览：同进程
        if (AiuiWebHost.dispatchHostMessageToActive(json)) accepted = true
        // ② 眼镜端页面：复用 CMD_AIUI_MSG 下行通道
        val session = GlassToolConfirmChannel.global.liveSession()
        if (session != null) {
            val r = runCatching { session.sendAiuiHostMessage(json) }
                .onFailure { Log.w(TAG, "glasses downlink failed: ${it.message}") }
                .getOrDefault(-1)
            if (r == 0) accepted = true
        }
        return accepted
    }
}
