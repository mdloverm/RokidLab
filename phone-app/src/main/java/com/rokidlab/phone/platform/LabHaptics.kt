package com.rokidlab.phone.platform

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 应用级轻触反馈（2026-12-14 真机修复）。
 *
 * 为什么不用 Compose 的 LocalHapticFeedback.performHapticFeedback：
 * 它最终经 ViewRootImpl → 系统触感通道，受「系统触感反馈」开关控制
 * （真机实测 `haptic_feedback_enabled=0` / dumpsys `TOUCH = OFF` 时按钮点击无任何震动，
 * 用户反馈「震动没有」）。这里直接调 Vibrator 应用级短震，不依赖触摸反馈开关，
 * 只给关键交互一个轻确认；40ms 节流防手快连点触发系统限流。
 *
 * 需要 `android.permission.VIBRATE`（AndroidManifest 已补）；无震动马达/权限被拒时静默失败。
 */
object LabHaptics {

    /** 两次触感最小间隔：防连点把震动队列打满（系统默认会丢弃过密请求）。 */
    private const val MIN_INTERVAL_MS = 40L
    private const val TAP_MS = 16L
    /** 震动幅度 0..255：轻但不至于完全无感。 */
    private const val TAP_AMPLITUDE = 150

    private var lastAt = 0L

    /** 轻触一下（点击按钮/发送/切换等关键动作调用）。 */
    fun tap(ctx: Context?) {
        if (ctx == null) return
        val now = SystemClock.uptimeMillis()
        if (now - lastAt < MIN_INTERVAL_MS) return
        lastAt = now
        val app = ctx.applicationContext ?: ctx
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(TAP_MS, TAP_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(TAP_MS)
            }
        }
    }
}
