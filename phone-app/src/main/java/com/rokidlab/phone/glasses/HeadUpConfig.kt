package com.rokidlab.phone.glasses

import android.content.Context
import android.content.SharedPreferences
import com.rokidlab.phone.ai.ToolRegistry

/**
 * 抬头唤醒配置（手机端本地持有 + 下发眼镜端）。
 *
 * 为什么单独开一份 prefs 而不塞进 `AI_PREFS`：
 * 抬头唤醒是一组**四元整体**（开关 / 动作 / 目标应用 / 角度），
 * 分散在别处容易只改一半导致「动作选了应用但包名还是上一个」。这里收口成
 * 一个 data class + 一次写入，读写都以 [Config] 为单位。
 *
 * ⚠️ 校准零点（offset）**不在这里**：零点由眼镜端自己的传感器采样得出并落在
 * 眼镜端 prefs。手机端若也存一份，会在「保存设置」时把用户刚做的校准覆盖掉。
 *
 * 与眼镜端的字段口径见 `AiChannel.encodeHeadUpConfig` / `decodeHeadUpConfig`。
 */
object HeadUpConfig {

    const val PREFS = "headup_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ACTION = "action"
    private const val KEY_PKG = "pkg"
    private const val KEY_ANGLE = "angle"

    /** 一份完整配置（默认：关闭 + 只亮屏 + 默认角度） */
    data class Config(
        val enabled: Boolean = false,
        val action: String = AiChannel.HEADUP_ACTION_WAKE,
        val targetPkg: String = "",
        val angle: Float = AiChannel.HEADUP_ANGLE_DEFAULT,
    ) {
        /**
         * 可下发签名：用于判定「本世代是否已同步过」。
         * angle 取整到度——滑块是整数度，避免浮点尾差导致每轮 HELLO 都重推。
         */
        fun signature(): String = "$enabled|$action|$targetPkg|${angle.toInt()}"
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, 0)

    fun load(ctx: Context): Config {
        val p = prefs(ctx)
        val action = p.getString(KEY_ACTION, AiChannel.HEADUP_ACTION_WAKE)
            ?.takeIf {
                it == AiChannel.HEADUP_ACTION_WAKE ||
                    it == AiChannel.HEADUP_ACTION_ASSISTANT ||
                    it == AiChannel.HEADUP_ACTION_APP
            }
            ?: AiChannel.HEADUP_ACTION_WAKE
        return Config(
            enabled = p.getBoolean(KEY_ENABLED, false),
            action = action,
            targetPkg = p.getString(KEY_PKG, "").orEmpty(),
            angle = p.getFloat(KEY_ANGLE, AiChannel.HEADUP_ANGLE_DEFAULT)
                .coerceIn(AiChannel.HEADUP_ANGLE_MIN, AiChannel.HEADUP_ANGLE_MAX),
        )
    }

    fun save(ctx: Context, cfg: Config) {
        val safe = cfg.copy(
            angle = cfg.angle.coerceIn(AiChannel.HEADUP_ANGLE_MIN, AiChannel.HEADUP_ANGLE_MAX),
        )
        prefs(ctx).edit()
            .putBoolean(KEY_ENABLED, safe.enabled)
            .putString(KEY_ACTION, safe.action)
            .putString(KEY_PKG, safe.targetPkg)
            .putFloat(KEY_ANGLE, safe.angle)
            .apply()
    }

    /**
     * 眼镜端已安装应用列表（供「抬头后打开应用」选择）。
     *
     * 走 ADB `pm list packages -3`（第三方应用）：抬头唤醒的目标是用户自己的 App，
     * 系统应用列表既长又几乎不会被选。ADB 会话不可用时返回空表（UI 应显式提示
     * 「需先连上眼镜」，而不是静默显示空列表让用户以为眼镜没装应用）。
     */
    fun loadGlassesApps(ctx: Context): List<String> {
        val client = ToolRegistry.adbClient(ctx) ?: return emptyList()
        return runCatching { client.listPackages(false) }.getOrDefault(emptyList())
    }

    // ──────────────────────────────────────────────
    //  摇头息屏（手机端检测 + 官方熄屏指令，2026-11 新增）
    // ──────────────────────────────────────────────
    // 摇头息屏的「检测」在手机端；熄屏指令走官方 Ai 频道 `Ai_OnLineInstruct`
    // {"command":"control_screen","params":{"action":"off"}} → 眼镜端
    // PowerManager.goToSleep(reason=6,flags=1)，纯灭屏、不碰 screen_offTimeout、
    // 不写驱动文件，唤醒路径（抬头/按键/语音/文字）全部不受影响。
    // 🚨 禁止用 Settings_Update(0) 熄屏：assistserver 走 screenAlwaysOff()，在驱动层
    //    把显示钉死（FILE_SCREEN_TURN_OFF="0"+prop），抬头/按键/语音全失效，
    //    且重启无效，只能再发一次非 0 Settings_Update 解锁（2026-10-31 实证）。
    private const val KEY_SHAKE_SLEEP_ENABLED = "shake_sleep_enabled"

    /** 一次性迁移标记：旧版本曾发过 Settings_Update(0) 会使眼镜滞留驱动级常灭态，首次启用新版时发 30 解锁 */
    private const val KEY_SHAKE_SLEEP_UNSTICK_DONE = "shake_sleep_unstick_done"

    /**
     * 摇头息屏配置。
     * @param enabled 是否开启（开启时手机保持 IMU 流并在屏幕亮时检测摇头）
     */
    data class ShakeSleepConfig(
        val enabled: Boolean = false,
    )

    fun loadShakeSleep(ctx: Context): ShakeSleepConfig {
        val p = prefs(ctx)
        return ShakeSleepConfig(enabled = p.getBoolean(KEY_SHAKE_SLEEP_ENABLED, false))
    }

    fun saveShakeSleep(ctx: Context, cfg: ShakeSleepConfig) {
        prefs(ctx).edit()
            .putBoolean(KEY_SHAKE_SLEEP_ENABLED, cfg.enabled)
            .apply()
    }

    fun isShakeUnstickDone(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SHAKE_SLEEP_UNSTICK_DONE, false)

    fun markShakeUnstickDone(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_SHAKE_SLEEP_UNSTICK_DONE, true).apply()
    }
}
