package com.rokidlab.rokidlink

import android.content.Context
import android.os.PowerManager
import android.util.Log

/**
 * 手机侧回复内容到达时的自动亮屏（2026-11-01，与「摇头息屏」配套）。
 *
 * 背景：摇头息屏走官方 `control_screen=off`（纯 goToSleep，见手机端
 * `DeviceControlService.sendControlScreenOff` 注释），熄屏后眼镜进入标准睡眠态。
 * 但官方 Ai 频道消息处理器里**没有任何 wakeUp**（逆向实锤）——手机发文字/语音过来，
 * 屏幕灭着就灭着，用户必须先抬头/按键才能看到回复。本对象补上这个缺口：
 * 回复内容到达时若屏幕处于睡眠态，用 ACQUIRE_CAUSES_WAKEUP WakeLock 点亮。
 *
 * 唤醒模式照搬 [HeadUpController.wakeScreen] 的真机验证结论：
 *  - 只用 `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP`，不启动任何 Activity
 *    （后台 startActivity 会被 AssistServer 判为 third_app 场景强杀）；
 *  - `isInteractive` 时直接返回（亮屏中重复 acquire 无意义）。
 *
 * 调用点（[CxrBridgeCoordinator] 订阅回调入口，均为「用户可见的回复呈现物」）：
 * tts_play（语音回复）、hud_ctrl（场景 try/apply）、show_image、chart_push、
 * tool_confirm（需用户按键确认的悬浮卡）。
 *
 * 🚨 **绝不能挂 `hud_data` / `hud_image`**（2026-11-01 真机实证）：
 * bind 采集器按事件节拍持续推数据包（放歌时 `keys=[music]` 每 0.4~0.8s 一包，
 * HUD 主题的 `ext.lc*` 采集器同理）——挂上去就是「息屏 1 秒必亮 / 随机自己亮」。
 * 判据：只在「新回复内容首次到达」的通道亮，数据刷新/资源预载通道不亮。
 * 过程时间线（process_step/done）同理不挂——长轮次中间态不该反复点亮。
 */
internal object ChatWake {

    private const val TAG = KeyButtonService.TAG

    /** 持锁时长与 HeadUp 唤醒一致：够系统点亮并交给超时/常亮逻辑接管 */
    private const val WAKE_LOCK_MS = 8_000L

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    /** 屏幕睡眠中则点亮；亮屏中为幂等空操作 */
    @Suppress("DEPRECATION") // SCREEN_BRIGHT|ACQUIRE_CAUSES_WAKEUP 在本机是唯一可靠点亮方式（HeadUp 同款结论）
    fun wakeIfAsleep(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isInteractive) return
            val lock = wakeLock ?: pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "RokidLink::ChatWake",
            ).apply { setReferenceCounted(false) }
            wakeLock = lock
            lock.acquire(WAKE_LOCK_MS)
            Log.i(TAG, "chat wake: incoming reply lit the screen (${WAKE_LOCK_MS}ms)")
        } catch (e: Exception) {
            Log.w(TAG, "chat wake failed: ${e.message}")
        }
    }
}
