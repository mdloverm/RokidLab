package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolRisk

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.AiuiAppRegistry
import com.rokidlab.phone.ai.AiuiProject
import com.rokidlab.phone.ai.Calculator
import com.rokidlab.phone.ai.KnowledgeBase
import com.rokidlab.phone.ai.KuwoMusicApi
import com.rokidlab.phone.ai.LocationTools
import com.rokidlab.phone.ai.MusicPlayerController
import com.rokidlab.phone.ai.PhoneTools
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.WeatherTools
import com.rokidlab.phone.ai.WebTools
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.adb.ui.TimerAction
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.adb.ui.TimerTask
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * InfoToolProvider —— 基础信息域（时间/天气/计算/定位）。
 * Phase 4 从 `ToolRegistry.execute` 迁出的该域工具执行分支（逐字搬运，行为不变）。
 */
internal object InfoToolProvider : ToolProvider {
    private const val TAG = "InfoToolProvider"

    override val toolNames = setOf(
        "get_current_time",
        "get_weather",
        "calculate",
        "get_location",
        "reverse_geocode",
    )

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = "get_current_time",
            group = ToolRegistry.DOMAIN_INFO,
            displayNameRes = R.string.ai_tool_get_current_time_name,
            descriptionRes = R.string.ai_tool_get_current_time_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在查看时间…",
            schema = toolSchema(
                name = "get_current_time",
                description = "获取当前的准确时间（日期、星期与 24 小时制时刻）。凡用户问「现在几点」「今天几号」「星期几」等时间问题时必须调用本工具，严禁自行推算或编造时间。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf<String, Any>(),
                ),
            ),
        ),
        ToolEntry(
            name = "get_weather",
            group = ToolRegistry.DOMAIN_WEB,
            displayNameRes = R.string.ai_tool_get_weather_name,
            descriptionRes = R.string.ai_tool_get_weather_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在查询天气…",
            schema = toolSchema(
                name = "get_weather",
                description = "查询指定城市的天气（实况温度/体感/湿度/风力 + 未来两天预报）。凡用户问「今天天气怎么样」「明天会下雨吗」「杭州冷不冷」等天气问题时必须调用本工具，严禁自行编造天气。⚠️ 用户没说城市（「这里的天气」「现在的天气」）时**直接调用本工具、city 留空**——工具内部会自动定位当前位置，**不要**为此先调 get_location；只有用户明确问了别的城市才传 city。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "city" to mapOf("type" to "string", "description" to "城市名称，如「杭州」「上海」。可省略：省略时自动定位手机当前位置（用户问「这里/现在/本地」的天气就省略它）"),
                        "date" to mapOf("type" to "string", "enum" to listOf("today", "tomorrow", "all"), "description" to "today=只报今天（默认），tomorrow=只报明天，all=实况+未来两天"),
                    ),
                    "required" to listOf<String>(),
                ),
            ),
        ),
        ToolEntry(
            name = "calculate",
            group = ToolRegistry.DOMAIN_INFO,
            displayNameRes = R.string.ai_tool_calculate_name,
            descriptionRes = R.string.ai_tool_calculate_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在精确计算…",
            schema = toolSchema(
                name = "calculate",
                description = "精确计算算术表达式（大数乘除、百分比、幂、括号均可）。凡涉及精确数值计算（「378×56 等于多少」「(128+64)×12」「2 的 20 次方」「打 85 折多少钱」）时必须调用本工具，不要心算。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "expression" to mapOf("type" to "string", "description" to "标准算术表达式，支持 + - * / % ^ 与括号，如 \"378*56\"、\"(128+64)*12\"、\"599*0.85\""),
                    ),
                    "required" to listOf("expression"),
                ),
            ),
        ),
        ToolEntry(
            name = "get_location",
            group = ToolRegistry.DOMAIN_PHONE,
            displayNameRes = R.string.ai_tool_get_location_name,
            descriptionRes = R.string.ai_tool_get_location_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在获取位置…",
            schema = toolSchema(
                name = "get_location",
                description = "获取手机当前所在位置（城市 / 街区 / 地标）。当用户问「我在哪」「我在什么地方」「这是哪里」「我附近有什么」等需要知道用户当前位置的问题时，必须调用本工具，严禁自行编造位置。" +
                    "⚠️ AIUI 页面里要拿**数值化**坐标（画经纬度/精度/速度/里程，或需要经纬度做计算）时必须传 format=\"json\" —— " +
                    "默认返回的是给人看的一句话，页面去正则抠数字不可靠。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf<String, Any>(
                        "format" to mapOf(
                            "type" to "string",
                            "enum" to listOf("text", "json"),
                            "description" to "默认 text = 一句中文（「当前位置：地址（纬度 x，经度 y…）」）；" +
                                "json = 结构化对象 {\"ok\":true,\"latitude\":…,\"longitude\":…,\"accuracy\":…,…}，" +
                                "供页面直接消费（避免正则解析）",
                        ),
                    ),
                ),
            ),
        ),
        ToolEntry(
            name = "reverse_geocode",
            group = ToolRegistry.DOMAIN_PHONE,
            displayNameRes = R.string.ai_tool_reverse_geocode_name,
            descriptionRes = R.string.ai_tool_reverse_geocode_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            statusText = "正在解析坐标…",
            schema = toolSchema(
                name = "reverse_geocode",
                description = "把经纬度坐标解析成地址（省/市/区/街道）。用户或页面直接给出一组坐标" +
                    "（「纬度30.25 经度120.16 是哪里」「这个坐标在哪儿」）需要查对应地址时调用本工具。" +
                    "⚠️ 问「我在哪」请用 get_location（先定位再解析）；本工具只做「坐标 → 地址」这一步，" +
                    "不会读取当前位置。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf<String, Any>(
                        "latitude" to mapOf("type" to "number", "description" to "纬度，-90~90，如 30.25"),
                        "longitude" to mapOf("type" to "number", "description" to "经度，-180~180，如 120.16"),
                        "format" to mapOf(
                            "type" to "string",
                            "enum" to listOf("text", "json"),
                            "description" to "默认 text = 一句中文人话；json = 结构化地址对象 " +
                                "{\"ok\":true,\"formattedAddress\":…,\"country\":…,…}，供 AIUI 页面直接 JSON.parse" +
                                "（host.js 的 geolocation.reverseGeocode 钩子必须传 json）",
                        ),
                    ),
                    "required" to listOf("latitude", "longitude"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "get_current_time" -> {
                val fmt = SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
                "当前时间：" + fmt.format(Date())
            }

            "get_weather" -> {
                val city = args.optString("city").trim()
                val date = args.optString("date", "today").trim()
                WeatherTools.getWeather(context, city, date)
            }

            "calculate" -> {
                val expr = args.optString("expression").trim()
                if (expr.isEmpty()) return "请提供要计算的表达式"
                try {
                    val value = Calculator.evaluate(expr)
                    // 整数结果去掉小数尾巴（378*56=21216.0 → 21216）
                    val pretty = if (value == Math.floor(value) && !value.isInfinite() &&
                        Math.abs(value) < 1e15
                    ) value.toLong().toString() else value.toString()
                    "$expr = $pretty"
                } catch (e: IllegalArgumentException) {
                    "无法计算「$expr」：${e.message}"
                }
            }

            "get_location" -> LocationTools.getLocation(context, args.optString("format", "text"))

            "reverse_geocode" -> reverseGeocodeByFormat(
                args,
                { lat, lon -> LocationTools.reverseGeocodeText(context, lat, lon) },
                { lat, lon -> LocationTools.reverseGeocodeJson(context, lat, lon) },
            )

        else -> throw IllegalArgumentException("未知工具: $name")
        }
    }
}

/**
 * `reverse_geocode` 的 format 分流（与 get_location 同一契约）：
 *  - `json` = 结构化地址对象，供 AIUI 页面（host.js geolocation.reverseGeocode）直接 JSON.parse；
 *  - 缺省 / `text` = 人话文案不变，供模型转述。
 *
 * 抽成独立函数让 JVM 单测无需真 Context 即可覆盖分流与经纬度透传。
 */
internal fun reverseGeocodeByFormat(
    args: JSONObject,
    text: (Double, Double) -> String,
    json: (Double, Double) -> String,
): String {
    val lat = args.optDouble("latitude", Double.NaN)
    val lon = args.optDouble("longitude", Double.NaN)
    return if (args.optString("format").equals("json", ignoreCase = true)) json(lat, lon) else text(lat, lon)
}
