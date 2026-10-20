package com.rokidlab.phone.glasses

import org.json.JSONArray
import org.json.JSONObject

/**
 * HUD 场景 DSL（v1）解析与护栏 —— 规范见 docs/hud-dsl.md。
 *
 * ⚠️ 与 RokidLink `HudOverlayController` 内的解析逻辑**同源双副本**（两模块无共享依赖，
 * docs/hud-dsl.md 是单一事实源）：改字段/护栏/区域表必须两端同步，否则出现
 * 「手机预览能过、眼镜解析拒绝」的两侧行为分叉。
 *
 * 解析在工具线程同步执行；所有错误抛 [IllegalArgumentException] 且 message 面向模型
 * （工具结果直接把它回给模型，让模型自我修正重试）。
 */
internal object HudDsl {

    const val MAX_ELEMENTS = 64
    const val MAX_ANIMS = 6
    const val MAX_MACRO_DEPTH = 2
    const val MAX_JSON_CHARS = 12_000
    const val MAX_BIND_ELEMENTS = 8
    const val MAX_TEXT_CHARS = 20

    const val SCREEN_W = 480
    const val SCREEN_H = 640

    /** 区域矩形 [left, top, width, height]（官方表盘页 480x640 实测安全区，规范文档同表） */
    val ZONES: Map<String, FloatArray> = mapOf(
        "top-center" to floatArrayOf(128f, 8f, 224f, 133f),
        "A" to floatArrayOf(8f, 10f, 116f, 180f),
        "B" to floatArrayOf(356f, 10f, 118f, 180f),
        "C" to floatArrayOf(6f, 552f, 468f, 80f),
        "full" to floatArrayOf(0f, 0f, 480f, 640f),
    )

    private val KNOWN_TYPES = setOf(
        "circle", "arc", "line", "rect", "dot", "polygon", "path",
        "use", "brackets", "ruler", "ping", "text",
    )
    private val KNOWN_ANIMS = setOf("spin", "orbit", "pulse", "fade")
    private val ALLOWED_PATH_CMDS = "MLHVQCZ"

    // ── bind 数据键白名单（docs/hud-dsl.md「数据绑定」同表；键类型决定 as 映射合法性）──
    /** percent 键：0–100 数值（as=sweep/count/text） */
    val BIND_PERCENT_KEYS = setOf("battery_glass", "battery_phone")
    /** enum 键：字符串状态（as=enum/text）；on 值 = link:connected / ai_state:busy */
    val BIND_ENUM_KEYS = setOf("link", "ai_state")
    /**
     * number 键：秒数/计数（as=text；秒数类走秒由渲染端按接收锚点本地计算）。
     * timer/calendar_next = 秒数（锚点本地走秒），unread = 条数（不走秒）。
     */
    val BIND_NUMBER_KEYS = setOf("timer", "calendar_next", "unread")
    /** text 键：自由短文本（仅 as=text；值由 hud_display 工具写入，≤20 字符） */
    val BIND_TEXT_KEYS = setOf("tool_result")
    private val KNOWN_BIND_AS = setOf("sweep", "count", "enum", "text")

    /** 一个可绘制元素（解析/宏展开后的扁平结构；坐标已换算为屏幕绝对值） */
    class El {
        var type = ""
        var x = 0f
        var y = 0f
        var x2 = 0f
        var y2 = 0f
        var r = 0f
        var w = 0f
        var h = 0f
        var start = 0f
        var sweep = 0f
        var sides = 0
        var pathData: String? = null
        /** path 的绝对平移量（zone 左上角 + use 偏移），绘制时整体 translate */
        var pathDx = 0f
        var pathDy = 0f
        var stroke = 3
        var fillInk = -1
        var width = 1f
        var opacity = 1f
        var dashOn = 0f
        var dashOff = 0f
        var step = 48f
        var major = 3
        var interval = 3f
        var animType: String? = null
        var period = 10f
        var reverse = false
        var orbitR = 100f
        // text 专属
        var text: String? = null
        var size = 24f
        var align = "left"
        // bind 数据绑定
        var bindKey: String? = null
        var bindAs: String? = null
        /** as=count 的 dot 行容量（x → 区域右缘按 step 均分，钳 1..16）；非 count = 0 */
        var maxDots = 0
    }

    class Scene(
        val scanline: Float,
        val grid: Float,
        val gridOpacity: Float,
        val elements: List<El>,
    ) {
        /** 是否存在逐帧动画（决定眼镜端要不要跑 ticker） */
        val hasAnim: Boolean get() = elements.any { it.animType != null || it.type == "ping" }

        /** 存在走秒绑定（无逐帧动画也需按秒重绘：timer/calendar_next 按接收锚点本地走秒） */
        val hasTickingBind: Boolean
            get() = elements.any { it.bindKey == "timer" || it.bindKey == "calendar_next" }
    }

    /**
     * bind 取值解释（纯函数，渲染端与单测共用）。
     * ⚠️ 与 RokidLink `HudOverlayController` 内的解释逻辑同源双副本，改必须两端同步。
     */
    object HudBind {
        /** percent/number 键数值化；enum 键、缺数据、非数值 → null */
        fun numeric(key: String, value: String?): Double? {
            if (value.isNullOrEmpty()) return null
            return when {
                key in BIND_PERCENT_KEYS || key in BIND_NUMBER_KEYS -> value.toDoubleOrNull()
                else -> null
            }
        }

        /** enum 键的 on/off（null = 非 enum 键或缺数据）；on = link:connected / ai_state:busy */
        fun isOn(key: String, value: String?): Boolean? {
            if (value.isNullOrEmpty() || key !in BIND_ENUM_KEYS) return null
            return when (key) {
                "link" -> value == "connected"
                "ai_state" -> value == "busy"
                else -> null
            }
        }

        /** as=text 的显示值；无数据/不可解析一律 "--"（timer/calendar_next 按接收锚点本地走秒） */
        fun displayText(key: String, value: String?, anchorMs: Long, nowMs: Long): String {
            if (value.isNullOrEmpty()) return "--"
            return when {
                key in BIND_PERCENT_KEYS -> {
                    val pct = value.toDoubleOrNull() ?: return "--"
                    "${pct.toInt().coerceIn(0, 100)}%"
                }
                key == "timer" -> {
                    val left = value.toDoubleOrNull() ?: return "--"
                    val sec = (left - (nowMs - anchorMs) / 1000.0).coerceAtLeast(0.0)
                    String.format(java.util.Locale.US, "%02d:%02d", (sec / 60).toInt(), (sec % 60).toInt())
                }
                // 距下一日程：<1h → "45m"，≥1h → "1h05"（本地走秒，向上取整到分钟）
                key == "calendar_next" -> {
                    val left = value.toDoubleOrNull() ?: return "--"
                    val sec = (left - (nowMs - anchorMs) / 1000.0).coerceAtLeast(0.0)
                    val totalMin = kotlin.math.ceil(sec / 60.0).toInt()
                    val h = totalMin / 60
                    if (h > 0) {
                        String.format(java.util.Locale.US, "%dh%02d", h, totalMin % 60)
                    } else {
                        "${totalMin}m"
                    }
                }
                key == "unread" -> {
                    val n = value.toIntOrNull() ?: return "--"
                    n.coerceAtLeast(0).toString()
                }
                key in BIND_TEXT_KEYS -> value
                key == "link" -> if (value == "connected") "ON" else "OFF"
                key == "ai_state" -> if (value == "busy") "BUSY" else "IDLE"
                else -> "--"
            }
        }
    }

    /** 解析入口；不合法抛 [IllegalArgumentException]（message 可直接回给模型） */
    fun parse(json: String): Scene {
        if (json.length > MAX_JSON_CHARS) {
            throw IllegalArgumentException("场景 DSL 过大（>${MAX_JSON_CHARS} 字符），请精简元素")
        }
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("scene 不是合法 JSON: ${e.message}")
        }
        if (root.optInt("v", 1) != 1) throw IllegalArgumentException("仅支持 DSL v1（顶层 \"v\":1）")
        val macros = HashMap<String, JSONArray>()
        root.optJSONObject("macros")?.let { m ->
            for (key in m.keys()) {
                macros[key] = m.optJSONArray(key)
                    ?: throw IllegalArgumentException("宏 $key 必须是元素数组")
            }
        }
        val sceneArr = root.optJSONArray("scene")
            ?: throw IllegalArgumentException("缺 scene 数组（顶层 \"scene\":[...]）")
        val bg = root.optJSONObject("bg")
        val scanline = clampF(bg?.optDouble("scanline", 0.0) ?: 0.0, 0.0, 0.2)
        val grid = clampF(bg?.optDouble("grid", 0.0) ?: 0.0, 0.0, 200.0)
        val gridOpacity = clampF(bg?.optDouble("gridOpacity", 0.1) ?: 0.1, 0.02, 0.3)
        val anims = intArrayOf(0)
        val binds = intArrayOf(0)
        val out = ArrayList<El>()
        for (i in 0 until sceneArr.length()) {
            val o = sceneArr.optJSONObject(i)
                ?: throw IllegalArgumentException("scene[$i] 不是对象")
            expand(o, 0, macros, out, anims, binds, 0f, 0f)
        }
        if (out.isEmpty()) throw IllegalArgumentException("scene 为空：至少要有一个元素")
        if (out.size > MAX_ELEMENTS) {
            throw IllegalArgumentException("元素过多（展开后 ${out.size} > $MAX_ELEMENTS）")
        }
        if (anims[0] > MAX_ANIMS) {
            throw IllegalArgumentException("动画元素过多（${anims[0]} > $MAX_ANIMS）")
        }
        return Scene(scanline, grid, gridOpacity, out)
    }

    private fun expand(
        o: JSONObject,
        depth: Int,
        macros: Map<String, JSONArray>,
        out: MutableList<El>,
        anims: IntArray,
        binds: IntArray,
        dx: Float,
        dy: Float,
        inMacro: Boolean = false,
    ) {
        val type = o.optString("type")
        if (type.isEmpty()) throw IllegalArgumentException("元素缺 type 字段")
        if (type == "use") {
            val name = o.optString("use")
            val arr = macros[name]
                ?: throw IllegalArgumentException("引用了未定义的宏 $name（须在顶层 macros 里定义）")
            if (depth >= MAX_MACRO_DEPTH) {
                throw IllegalArgumentException("宏嵌套过深（>$MAX_MACRO_DEPTH）：$name")
            }
            // ⚠️ 2026-10-20 修：use 的定位要读 x/y（语义同普通元素的"相对区域左上角"）。
            //   此前只读 dx/dy，"x":70 这类定位被静默丢弃 ⇒ 宏部件全部堆到区域中心。
            val ndx = dx + optF(o, "dx", 0f) + optF(o, "x", 0f)
            val ndy = dy + optF(o, "dy", 0f) + optF(o, "y", 0f)
            for (i in 0 until arr.length()) {
                val inner = arr.optJSONObject(i)
                    ?: throw IllegalArgumentException("宏 $name 第 $i 项不是对象")
                expand(inner, depth + 1, macros, out, anims, binds, ndx, ndy, inMacro = true)
            }
            return
        }
        if (type !in KNOWN_TYPES) throw IllegalArgumentException("未知元素类型 $type")
        out.add(parseEl(o, type, macros, anims, binds, dx, dy, inMacro))
    }

    private fun parseEl(
        o: JSONObject,
        type: String,
        macros: Map<String, JSONArray>,
        anims: IntArray,
        binds: IntArray,
        dx: Float,
        dy: Float,
        inMacro: Boolean,
    ): El {
        val el = El()
        el.type = type
        val zoneName = o.optString("zone", "full").ifBlank { "full" }
        val zone = ZONES[zoneName] ?: throw IllegalArgumentException("未知区域 $zoneName（可选：${ZONES.keys.joinToString("/")}）")
        val zoneLeft = zone[0] + dx
        val zoneTop = zone[1] + dy
        // x/y 相对区域左上角；缺省取区域中心。
        // ⚠️ 2026-10-20 修：宏内部件（经 use 展开进来）缺省 x/y 必须是 0（宏原点），
        //   而不是区域中心——此前「眼睛」宏的圆点全被放到区域中心、线段从中心拉到
        //   use 偏移点，画面出现贯穿半屏的长斜线（手机/眼镜同源同病）。
        val hasX = o.has("x")
        val hasY = o.has("y")
        el.x = clampCoord(
            zoneLeft + (if (hasX) optF(o, "x", 0f) else if (inMacro) 0f else zone[2] / 2f),
        )
        el.y = clampCoord(
            zoneTop + (if (hasY) optF(o, "y", 0f) else if (inMacro) 0f else zone[3] / 2f),
        )
        el.x2 = clampCoord(zoneLeft + optF(o, "x2", 0f))
        el.y2 = clampCoord(zoneTop + optF(o, "y2", 0f))
        el.r = clampCoord(optF(o, "r", 0f))
        el.w = clampCoord(optF(o, "w", 0f))
        el.h = clampCoord(optF(o, "h", 0f))
        el.start = optF(o, "start", 0f)
        el.sweep = optF(o, "sweep", 0f)
        el.sides = o.optInt("sides", 0)
        el.stroke = o.optInt("stroke", 3).coerceIn(0, 3)
        el.fillInk = if (o.has("fillInk")) o.optInt("fillInk", -1).coerceIn(0, 3) else -1
        el.width = optF(o, "width", 1f).coerceIn(0.3f, 6f)
        el.opacity = optF(o, "opacity", 1f).coerceIn(0.05f, 1f)
        val dash = o.optJSONArray("dash")
        if (dash != null && dash.length() >= 2) {
            el.dashOn = optF(dash.optDouble(0, 0.0), 0f)
            el.dashOff = optF(dash.optDouble(1, 0.0), 0f)
        }
        el.step = optF(o, "step", 48f).coerceIn(8f, 200f)
        el.major = o.optInt("major", 3).coerceIn(2, 10)
        el.interval = optF(o, "interval", 3f).coerceIn(0.8f, 30f)
        when (type) {
            "arc" -> if (el.sweep == 0f && !o.has("bind")) {
                throw IllegalArgumentException("arc 需要 sweep（度）")
            }
            "polygon" -> if (el.sides < 3) throw IllegalArgumentException("polygon 需要 sides>=3")
            "path" -> {
                val d = o.optString("d").trim()
                if (d.isEmpty()) throw IllegalArgumentException("path 需要 d 字段")
                validatePath(d)
                el.pathData = d
                el.pathDx = zoneLeft
                el.pathDy = zoneTop
            }
            "ruler" -> if (el.w <= 0f) throw IllegalArgumentException("ruler 需要 w（总宽 px）")
            "ping" -> if (el.r <= 0f) throw IllegalArgumentException("ping 需要 r（最大扩散半径）")
            "text" -> {
                val c = o.optString("content").trim()
                if (c.isEmpty() && !o.has("bind")) {
                    throw IllegalArgumentException("text 需要 content 或 bind（必有其一）")
                }
                if (c.length > MAX_TEXT_CHARS) {
                    throw IllegalArgumentException("text.content 过长（${c.length} > $MAX_TEXT_CHARS，绿屏一行约 20 字）")
                }
                el.text = c.ifEmpty { null }
                el.size = optF(o, "size", 24f).coerceIn(8f, 48f)
                // y 缺省（非宏内）= 区域中心 + size/3（x,y 语义 = 文本基线锚点）
                if (!hasY && !inMacro) el.y = clampCoord(zoneTop + zone[3] / 2f + el.size / 3f)
                val al = o.optString("align", "left")
                if (al != "left" && al != "center") {
                    throw IllegalArgumentException("align 只支持 left/center")
                }
                el.align = al
            }
            "line" -> Unit
            else -> Unit
        }
        if (type != "text" && (o.has("content") || o.has("size") || o.has("align"))) {
            throw IllegalArgumentException("content/size/align 仅 text 元素支持（$type 没有）")
        }
        // bind 数据绑定：白名单 + as 映射 + 单场景上限（docs/hud-dsl.md「数据绑定」）
        o.optJSONObject("bind")?.let { bind ->
            val key = bind.optString("key").trim()
            if (key.isEmpty()) throw IllegalArgumentException("bind 缺 key 字段")
            val keyType = when {
                key in BIND_PERCENT_KEYS -> "percent"
                key in BIND_ENUM_KEYS -> "enum"
                key in BIND_NUMBER_KEYS -> "number"
                key in BIND_TEXT_KEYS -> "text"
                else -> throw IllegalArgumentException(
                    "bind.key 不在白名单：$key（可选：battery_glass/battery_phone/link/ai_state/timer/" +
                        "calendar_next/unread/tool_result）",
                )
            }
            val asName = bind.optString("as").trim().ifEmpty {
                when (type) {
                    "arc" -> "sweep"
                    "dot" -> "count"
                    "text" -> "text"
                    else -> "enum"
                }
            }
            if (asName !in KNOWN_BIND_AS) {
                throw IllegalArgumentException("bind.as 不支持：$asName（可选 sweep/count/enum/text）")
            }
            val asTypeOk = when (asName) {
                "sweep" -> type == "arc"
                "count" -> type == "dot"
                "text" -> type == "text"
                else -> true
            }
            if (!asTypeOk) {
                throw IllegalArgumentException(
                    "bind.as=$asName 不适用于 type=$type（sweep→arc / count→dot / text→text / enum→任意图形）",
                )
            }
            val asKeyOk = when (asName) {
                "sweep", "count" -> keyType == "percent"
                "enum" -> keyType == "enum"
                else -> true // text：任意键
            }
            if (!asKeyOk) {
                throw IllegalArgumentException(
                    "bind.as=$asName 不能绑定 $keyType 类键 $key（sweep/count←percent、enum←enum、text←任意）",
                )
            }
            el.bindKey = key
            el.bindAs = asName
            binds[0]++
            if (binds[0] > MAX_BIND_ELEMENTS) {
                throw IllegalArgumentException("bind 元素过多（>$MAX_BIND_ELEMENTS）")
            }
            if (asName == "count") {
                // dot 行容量：从 x 到区域右缘按 step 均分（钳 1..16）
                val right = zone[0] + dx + zone[2]
                el.maxDots = ((right - el.x) / el.step).toInt().coerceIn(1, 16)
            }
        }
        val anim = o.optJSONObject("anim")
        if (anim != null) {
            val at = anim.optString("type")
            if (at !in KNOWN_ANIMS) throw IllegalArgumentException("未知动画 $at（可选：spin/orbit/pulse/fade）")
            el.animType = at
            el.period = optF(anim, "period", 10f).coerceIn(1f, 300f)
            el.reverse = anim.optBoolean("reverse", false)
            el.orbitR = clampCoord(optF(anim, "orbitR", 100f))
            anims[0]++
        }
        if (type == "ping") anims[0]++ // ping 本身是逐帧动画
        return el
    }

    private fun validatePath(d: String) {
        for (ch in d) {
            if (ch.isWhitespace() || ch == ',' || ch == '.' || ch == '-' || ch.isDigit()) continue
            if (ch.uppercaseChar() in ALLOWED_PATH_CMDS && !ch.isLowerCase()) continue
            throw IllegalArgumentException(
                "path.d 含不支持指令 '$ch'（v1 仅支持绝对坐标 M/L/H/V/C/Q/Z）",
            )
        }
    }

    private fun optF(o: JSONObject, key: String, def: Float): Float =
        optF(o.optDouble(key, def.toDouble()), def)

    private fun optF(v: Double?, def: Float): Float =
        (v ?: def.toDouble()).toFloat()

    private fun clampF(v: Double, min: Double, max: Double): Float =
        v.coerceIn(min, max).toFloat()

    private fun clampCoord(v: Float): Float = v.coerceIn(-50f, 690f)
}
