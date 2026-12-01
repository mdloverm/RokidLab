package com.rokidlab.phone.ai.ptc

import org.json.JSONArray
import org.json.JSONObject

/**
 * PTC 引擎的 **JSON wire 编解码**（4b-1，纯 JVM 可单测）。
 *
 * guest ↔ 宿主绑定的数据面走 JSON 文本（与 DSH 绑定形态 `(args) => Promise<Json>`
 * 对齐）：guest 传入的 JS 值经 QuickJS 转成 Kotlin 侧的 Map/List/String/Number/
 * Boolean/null，这里序列化成 JSON 文本交给绑定执行体（4b-2 再接 ToolRegistry）；
 * 绑定返回 JSON 文本，解析回 Kotlin 值结构回填 guest。
 *
 * 抽成独立纯函数层的动机与 4a-3 的 runTurnBy 同款：引擎本体依赖 JNI（JVM 单测
 * 跑不了），数据面编解码是工具桥正确性的关键接缝，必须可测。
 */
object PtcMarshalling {

    /**
     * Kotlin 值 → JSON 文本。QuickJS→Kotlin 的数值统一落 [Double]，
     * 整数值（无小数部分、在 Long 范围内）转整型字面量 —— 否则 guest 传 `1`
     * 到宿主变成 `"1.0"`，工具参数比较会踩坑。
     */
    fun argToJson(arg: Any?): String = when (arg) {
        null -> "null"
        is String -> JSONObject.quote(arg)
        is Boolean -> arg.toString()
        is Int, is Long -> arg.toString()
        is Double -> wholeOrRaw(arg)
        is Float -> argToJson(arg.toDouble())
        is Map<*, *> -> JSONObject().apply {
            arg.forEach { (k, v) -> if (k is String) put(k, jsValueOf(v)) }
        }.toString()
        is List<*> -> JSONArray().apply {
            arg.forEach { put(jsValueOf(it)) }
        }.toString()
        // QuickJS 只会给出上述类型的值；其余（宿主内部类型）按字符串表意兜底，
        // 不让绑定通道抛编解码异常
        else -> JSONObject.quote(arg.toString())
    }

    /**
     * JSON 文本 → Kotlin 值结构（回填 guest）。
     * 绑定按协议返回 JSON；容错：解析失败按原始字符串表意回填（不抛），
     * 让工具错误信息能原样传到 guest 里给模型看。
     */
    fun jsonToValue(json: String?): Any? = when {
        json == null -> null
        json.isBlank() -> json
        json.startsWith("{") -> runCatching { objToMap(JSONObject(json)) }.getOrDefault(json)
        json.startsWith("[") -> runCatching { arrToList(JSONArray(json)) }.getOrDefault(json)
        else -> runCatching {
            // 标量 wire（true/false/数字/带引号字符串/null）经临时对象解析；
            // 裸的非 JSON 文本解析失败 → 原样回填
            valueOfAny(JSONObject("{\"v\":$json}").opt("v"))
        }.getOrDefault(json)
    }

    /** 递归转 org.json 可接受的节点值 */
    private fun jsValueOf(arg: Any?): Any? = when (arg) {
        null -> JSONObject.NULL
        is String, is Boolean, is Int, is Long -> arg
        is Double -> if (isWhole(arg)) arg.toLong() else arg
        is Float -> jsValueOf(arg.toDouble())
        is Map<*, *> -> JSONObject().apply {
            arg.forEach { (k, v) -> if (k is String) put(k, jsValueOf(v)) }
        }
        is List<*> -> JSONArray().apply { arg.forEach { put(jsValueOf(it)) } }
        else -> arg.toString()
    }

    private fun isWhole(d: Double): Boolean =
        d.isFinite() && d == Math.floor(d) &&
            d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()

    private fun wholeOrRaw(d: Double): String = if (isWhole(d)) d.toLong().toString() else d.toString()

    private fun objToMap(obj: JSONObject): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        obj.keys().forEach { key -> map[key] = valueOfAny(obj.opt(key)) }
        return map
    }

    private fun arrToList(arr: JSONArray): List<Any?> =
        (0 until arr.length()).map { valueOfAny(arr.opt(it)) }

    private fun valueOfAny(v: Any?): Any? = when (v) {
        is JSONObject -> objToMap(v)
        is JSONArray -> arrToList(v)
        // org.json 的 null 哨兵 → Kotlin null（回填 guest 后才是真 undefined/null）
        JSONObject.NULL -> null
        else -> v
    }
}
