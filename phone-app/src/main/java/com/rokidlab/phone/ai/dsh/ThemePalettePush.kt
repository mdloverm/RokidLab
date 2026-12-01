package com.rokidlab.phone.ai.dsh

import android.util.Log
import org.json.JSONObject

/**
 * 主题配色 → 眼镜的**预留接口**（2026-11-27）：今天不接眼镜，只把推送点焊好。
 *
 * 设计意图（用户拍板「先不考虑眼镜，但留下接口，等彩色眼镜上线把主题配色推过去」）：
 * - [ThemePalettePayload] 是可序列化的纯数据（17 槽位 #RRGGBB + 来源/版本），
 *   眼镜端以后拿到就能渲染，**不依赖手机端运行时对象**；
 * - 唯一触发点 = [ThemeStore.activateBundle]（所有主题激活路径都过这里：
 *   导入包 / 侧栏切换 / 自制主题），以后不用再满仓找换色入口补调用；
 * - 默认没有任何 sink = 静默 no-op，**不是**伪造一次成功推送；彩色眼镜上线时
 *   在 Application 里 `ThemePalettePush.register(真实 sink)` 即生效。
 *
 * 🚨 当前单绿眼镜只有 4 档墨色（RokidLink/HudOverlayController.kt 的 INK），
 * 真实彩色硬件未上线前不得注册 sink，否则等于往不支持彩色的设备推无效数据。
 */
data class ThemePalettePayload(
    /** 载荷格式版本；彩色眼镜端按此决定如何解释 colors */
    val schemaVersion: Int = SCHEMA_V1,
    /** 主题 id（与 ThemeProfile.id / BrewThemeManager.activeCustomId 同源） */
    val themeId: String,
    /** 展示名 */
    val name: String,
    /** 来源：`dsh:<包名>` / `custom:image` / `custom:colors` */
    val source: String,
    /** 槽位名（BrewColors 字段）→ #RRGGBB，17 槽位全量 */
    val colors: Map<String, String>,
) {
    /** 序列化为 JSON（纯数据、无脚本/路径引用，可直接过桥推送）。 */
    fun toJson(): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("themeId", themeId)
        put("name", name)
        put("source", source)
        val c = JSONObject()
        colors.forEach { (k, v) -> c.put(k, v) } // 显式遍历，不依赖 JSONObject(Map) 的键序行为
        put("colors", c)
    }.toString()

    companion object {
        const val SCHEMA_V1 = 1

        fun fromJson(json: String): ThemePalettePayload? = try {
            val o = JSONObject(json)
            val c = o.optJSONObject("colors") ?: return null
            val colors = LinkedHashMap<String, String>()
            for (k in c.keys()) colors[k] = c.getString(k)
            if (colors.isEmpty()) null
            else ThemePalettePayload(
                schemaVersion = o.optInt("schemaVersion", SCHEMA_V1),
                themeId = o.optString("themeId"),
                name = o.optString("name"),
                source = o.optString("source"),
                colors = colors,
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/** 彩色眼镜上线后实现的推送端；实现方自己负责链路与失败重试（自己持有 Context）。 */
fun interface ThemePaletteSink {
    fun push(payload: ThemePalettePayload)
}

/** sink 注册表：默认空 = no-op；注册/注销幂等。 */
object ThemePalettePush {
    private const val TAG = "ThemePalettePush"

    @Volatile
    private var sink: ThemePaletteSink? = null

    fun register(s: ThemePaletteSink?) {
        sink = s
    }

    /** 主题激活时调用；无 sink 直接返回，sink 抛错只记日志不影响手机端换色。 */
    fun publish(profile: ThemeProfile) {
        val s = sink ?: return
        val payload = ThemePalettePayload(
            themeId = profile.id,
            name = profile.name,
            source = profile.source,
            colors = profile.colors,
        )
        runCatching { s.push(payload) }
            .onFailure { Log.w(TAG, "push palette failed: ${it.message}") }
    }
}
