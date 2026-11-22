package com.rokidlab.phone.proactive

import android.content.Context
import com.rokidlab.phone.imu.PhoneImuHub

/**
 * 手机加速度计兜底移动采样 —— 已收敛为 [PhoneImuHub] 的薄适配层（2026-11-10）。
 *
 * 原本这里自己 `registerListener` 存 65 秒 |a| 幅值，与 `AiuiWebHost.sensorStart`、
 * `HudDataHub` 的计步监听各管各的。现在统一走 [PhoneImuHub]：一个引用计数宿主、
 * 一份带真实时间戳的缓冲、一套屏幕态门控，后期新增 IMU 功能不用再写第四套注册代码。
 *
 * 行为不变：兜底优先级仍是「眼镜 IMU > 手机加速度计」，本对象只提供
 * `ProactiveGatePolicy.isMoving(List<Float>)` 需要的 |a| 幅值序列。
 * 两个消费方（CareReminder / AmbientVisionController）在「两者都关闭」时才调 [stop]，
 * 与单一 owner 的常驻语义一致，不需要改调用方。
 *
 * 后期新功能请直接用 `PhoneImuHub.ensureStarted(context, owner = "你的功能名")` +
 * `PhoneImuHub.recentFrames(...)`，不要再往这里加方法。
 */
object MobileMotionTracker {

    /** 幂等启动：登记主动式常驻消费者（owner 唯一，重复调用不会重复注册） */
    fun ensureStarted(context: Context) {
        PhoneImuHub.ensureStarted(context, PhoneImuHub.OWNER_PROACTIVE)
    }

    /** 仅在所有主动式功能关闭时调用：释放常驻消费者 */
    @Suppress("UNUSED_PARAMETER")
    fun stop(context: Context) {
        PhoneImuHub.stop(PhoneImuHub.OWNER_PROACTIVE)
    }

    /** 最近 windowMs 内的 |a| 幅值序列（与眼镜 IMU 同构，供 isMoving 消费） */
    fun recent(windowMs: Long): List<Float> = PhoneImuHub.accelMagnitudes(windowMs)
}
