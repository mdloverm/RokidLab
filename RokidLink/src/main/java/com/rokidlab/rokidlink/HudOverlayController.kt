package com.rokidlab.rokidlink

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.rokid.cxr.Caps
import org.json.JSONArray
import org.json.JSONObject

/**
 * 生成式 HUD 悬浮层控制器（v1，2026-10-20）。
 *
 * 手机端对话里经 `glass_hud` 工具生成场景 DSL（规范 docs/hud-dsl.md），经
 * [AiChannel.TOPIC_HUD_CTRL] 下发，本控制器解析为元素列表并全屏 overlay 渲染：
 *  - `try`：12s 试戴自动收起；`apply`：常驻直到 hide；`hide`：收起。
 *  - 单槽位：新场景直接顶掉旧场景（与图片层独立，不与歌词/图片层互抢窗口）。
 *  - 全屏 `TYPE_APPLICATION_OVERLAY` 但 NOT_TOUCHABLE/NOT_FOCUSABLE：纯展示，
 *    不改变顶层 resumed 身份（KeyButtonService 类注释铁律）。
 *
 * ⚠️ 解析与绘制逻辑与 phone-app `HudDsl` / `HudRenderer` **同源双副本**（两模块无共享
 * 依赖，docs/hud-dsl.md 是单一事实源）：改字段/护栏/区域表/画法必须两端同步，否则
 * 「手机预览一回事、眼镜渲染另一回事」。
 *
 * 动画模型：最多 6 个动画元素，**单个 ticker**（ValueAnimator 线性空转）驱动
 * [HudView.tMs]，每个元素按 elapsed 自算相位 —— 不给每个元素建 Animator，帧内
 * invalidate 次数恒为 1。无动画场景只画一帧（静态，零持续开销）。
 *
 * 结构说明：绘制函数（[HudOverlayController.Companion.drawEl] 等）放在 companion ——
 * 嵌套类 [HudView]（非 inner）无法访问外部类实例成员，companion 成员对嵌套类可见；
 * phone-app 侧 HudRenderer 是 object 无此问题。
 */
internal class HudOverlayController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    // ── 元素模型（扁平，坐标已换算为屏幕绝对值）──

    private class El {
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
        // text 专用（与手机端 HudDsl.El 同源同步）
        var text: String? = null
        var size = 24f
        var align = "left"
        // bind 数据绑定（与手机端同步）
        var bindKey: String? = null
        var bindAs: String? = null
        /** as=count 的 dot 行容量（x → 区域右缘按 step 均分，钳 1..16） */
        var maxDots = 0
    }

    private class Scene(
        val scanline: Float,
        val grid: Float,
        val gridOpacity: Float,
        val elements: List<El>,
    ) {
        val hasAnim: Boolean get() = elements.any { it.animType != null || it.type == "ping" }

        /** 存在走秒绑定（无逐帧动画也需 ticker 按秒重绘：timer/calendar_next 本地走秒） */
        val hasTickingBind: Boolean
            get() = elements.any { it.bindKey == "timer" || it.bindKey == "calendar_next" }
    }

    // ── 解析（与 phone-app HudDsl 同源；解析期护栏全在这里）──

    private object HudSceneParser {
        private val ZONES: Map<String, FloatArray> = mapOf(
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
        // bind 白名单（docs/hud-dsl.md「数据绑定」同表；与手机端 HudDsl 同步。
        // 非 private：companion 渲染端的 bind 取值解释要读）
        val BIND_PERCENT_KEYS = setOf("battery_glass", "battery_phone")
        val BIND_ENUM_KEYS = setOf("link", "ai_state")
        // number 键：timer/calendar_next = 秒数（锚点本地走秒），unread = 条数（不走秒）
        val BIND_NUMBER_KEYS = setOf("timer", "calendar_next", "unread")
        // text 键：自由短文本（仅 as=text；值由手机端 hud_display 工具写入，≤20 字符）
        val BIND_TEXT_KEYS = setOf("tool_result")
        private val KNOWN_BIND_AS = setOf("sweep", "count", "enum", "text")

        fun parse(json: String): Scene {
            if (json.length > MAX_JSON_CHARS) {
                throw IllegalArgumentException("场景 DSL 过大（>$MAX_JSON_CHARS 字符）")
            }
            val root = JSONObject(json)
            if (root.optInt("v", 1) != 1) throw IllegalArgumentException("仅支持 DSL v1")
            val macros = HashMap<String, JSONArray>()
            root.optJSONObject("macros")?.let { m ->
                for (key in m.keys()) {
                    macros[key] = m.optJSONArray(key)
                        ?: throw IllegalArgumentException("宏 $key 必须是元素数组")
                }
            }
            val sceneArr = root.optJSONArray("scene")
                ?: throw IllegalArgumentException("缺 scene 数组")
            val bg = root.optJSONObject("bg")
            val scanline = clampF(bg?.optDouble("scanline", 0.0) ?: 0.0, 0.0, 0.2)
            val grid = clampF(bg?.optDouble("grid", 0.0) ?: 0.0, 0.0, 200.0)
            val gridOpacity = clampF(bg?.optDouble("gridOpacity", 0.1) ?: 0.1, 0.02, 0.3)
            val anims = intArrayOf(0)
            val binds = intArrayOf(0)
            val out = ArrayList<El>()
            for (i in 0 until sceneArr.length()) {
                expand(
                    sceneArr.optJSONObject(i) ?: throw IllegalArgumentException("scene[$i] 不是对象"),
                    0, macros, out, anims, binds, 0f, 0f,
                )
            }
            if (out.isEmpty()) throw IllegalArgumentException("scene 为空")
            if (out.size > MAX_ELEMENTS) throw IllegalArgumentException("元素过多 ${out.size}")
            if (anims[0] > MAX_ANIMS) throw IllegalArgumentException("动画过多 ${anims[0]}")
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
            if (type.isEmpty()) throw IllegalArgumentException("元素缺 type")
            if (type == "use") {
                val name = o.optString("use")
                val arr = macros[name] ?: throw IllegalArgumentException("未定义宏 $name")
                if (depth >= MAX_MACRO_DEPTH) throw IllegalArgumentException("宏嵌套过深")
                // ⚠️ 与手机端 HudDsl.expand 同步：use 定位读 x/y（语义同普通元素相对区域左上角）+ dx/dy 增量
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
            out.add(parseEl(o, type, anims, binds, dx, dy, inMacro))
        }

        private fun parseEl(
            o: JSONObject,
            type: String,
            anims: IntArray,
            binds: IntArray,
            dx: Float,
            dy: Float,
            inMacro: Boolean,
        ): El {
            val el = El()
            el.type = type
            val zoneName = o.optString("zone", "full").ifBlank { "full" }
            val zone = ZONES[zoneName] ?: throw IllegalArgumentException("未知区域 $zoneName")
            val zoneLeft = zone[0] + dx
            val zoneTop = zone[1] + dy
            // ⚠️ 2026-10-20 修：宏内部件缺省 x/y = 0（宏原点）而非区域中心
            //   （与手机端 HudDsl.parseEl 同步，见彼处注释）
            val hasX = o.has("x")
            val hasY = o.has("y")
            el.x = clampCoord(zoneLeft + (if (hasX) optF(o, "x", 0f) else if (inMacro) 0f else zone[2] / 2f))
            el.y = clampCoord(zoneTop + (if (hasY) optF(o, "y", 0f) else if (inMacro) 0f else zone[3] / 2f))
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
                "arc" -> if (el.sweep == 0f && !o.has("bind")) throw IllegalArgumentException("arc 需要 sweep")
                "polygon" -> if (el.sides < 3) throw IllegalArgumentException("polygon 需要 sides>=3")
                "path" -> {
                    val d = o.optString("d").trim()
                    if (d.isEmpty()) throw IllegalArgumentException("path 需要 d")
                    validatePath(d)
                    el.pathData = d
                    el.pathDx = zoneLeft
                    el.pathDy = zoneTop
                }
                "ruler" -> if (el.w <= 0f) throw IllegalArgumentException("ruler 需要 w")
                "ping" -> if (el.r <= 0f) throw IllegalArgumentException("ping 需要 r")
                "text" -> {
                    val c = o.optString("content").trim()
                    if (c.isEmpty() && !o.has("bind")) {
                        throw IllegalArgumentException("text 需要 content 或 bind")
                    }
                    if (c.length > MAX_TEXT_CHARS) {
                        throw IllegalArgumentException("text.content 过长（$MAX_TEXT_CHARS 上限）")
                    }
                    el.text = c.ifEmpty { null }
                    el.size = optF(o, "size", 24f).coerceIn(8f, 48f)
                    // y 缺省（非宏内）= 区域中心 + size/3（x,y 语义 = 文本基线锚点；与手机端同步）
                    if (!hasY && !inMacro) el.y = clampCoord(zoneTop + zone[3] / 2f + el.size / 3f)
                    val al = o.optString("align", "left")
                    if (al != "left" && al != "center") throw IllegalArgumentException("align 只支持 left/center")
                    el.align = al
                }
                else -> Unit
            }
            if (type != "text" && (o.has("content") || o.has("size") || o.has("align"))) {
                throw IllegalArgumentException("content/size/align 仅 text 元素支持")
            }
            // bind 数据绑定：白名单 + as 映射 + 单场景上限（与手机端 HudDsl 同步）
            o.optJSONObject("bind")?.let { bind ->
                val key = bind.optString("key").trim()
                if (key.isEmpty()) throw IllegalArgumentException("bind 缺 key")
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
                if (asName !in KNOWN_BIND_AS) throw IllegalArgumentException("bind.as 不支持：$asName")
                val asTypeOk = when (asName) {
                    "sweep" -> type == "arc"
                    "count" -> type == "dot"
                    "text" -> type == "text"
                    else -> true
                }
                if (!asTypeOk) throw IllegalArgumentException("bind.as=$asName 不适用于 type=$type")
                val asKeyOk = when (asName) {
                    "sweep", "count" -> keyType == "percent"
                    "enum" -> keyType == "enum"
                    else -> true
                }
                if (!asKeyOk) throw IllegalArgumentException("bind.as=$asName 不能绑定 $keyType 类键 $key")
                el.bindKey = key
                el.bindAs = asName
                binds[0]++
                if (binds[0] > MAX_BIND_ELEMENTS) throw IllegalArgumentException("bind 元素过多")
                if (asName == "count") {
                    val right = zone[0] + dx + zone[2]
                    el.maxDots = ((right - el.x) / el.step).toInt().coerceIn(1, 16)
                }
            }
            val anim = o.optJSONObject("anim")
            if (anim != null) {
                val at = anim.optString("type")
                if (at !in KNOWN_ANIMS) throw IllegalArgumentException("未知动画 $at")
                el.animType = at
                el.period = optF(anim, "period", 10f).coerceIn(1f, 300f)
                el.reverse = anim.optBoolean("reverse", false)
                el.orbitR = clampCoord(optF(anim, "orbitR", 100f))
                anims[0]++
            }
            if (type == "ping") anims[0]++
            return el
        }

        private fun validatePath(d: String) {
            for (ch in d) {
                if (ch.isWhitespace() || ch == ',' || ch == '.' || ch == '-' || ch.isDigit()) continue
                if (ch.uppercaseChar() in ALLOWED_PATH_CMDS && !ch.isLowerCase()) continue
                throw IllegalArgumentException("path.d 含不支持指令 '$ch'")
            }
        }

        private fun optF(o: JSONObject, key: String, def: Float): Float =
            o.optDouble(key, def.toDouble()).toFloat()

        private fun optF(v: Double?, def: Float): Float =
            (v ?: def.toDouble()).toFloat()

        private fun clampF(v: Double, min: Double, max: Double): Float = v.coerceIn(min, max).toFloat()

        private fun clampCoord(v: Float): Float = v.coerceIn(-50f, 690f)
    }

    // ── 控制器 ──

    private var hudView: HudView? = null
    private var wm: WindowManager? = null
    private var ticker: ValueAnimator? = null
    private val hideRunnable = Runnable { hide() }

    /** bind 数据源（key→原始值，TOPIC_HUD_DATA 载荷格式）与到达锚点（timer 走秒用） */
    private val dataMap = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val anchorMap = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 当前展示是否为常驻场景（suspendForImage 恢复时用） */
    private var activePersist = false

    /**
     * 图片/图表层占用期间的挂起场景（互斥，2026-10-20）。
     * 图片层与 HUD 在 top-center 区域重叠、图表查看器是全屏不透明窗 —— 这两类层
     * 显示时必须盖住 HUD：这里记下当前场景并移除视图，层收起时原样恢复。
     * 用户显式 hide（指令/试戴超时）会清掉挂起场景 —— 显式 hide 后图片收起不应「复活」HUD。
     */
    private var suspendScene: Scene? = null
    private var suspendPersist = false

    /**
     * 图片/图表层显隐通知（ GlassesOverlayController / ChartViewerController 回调）：
     * hidden=true 挂起 HUD 让位，false 恢复。幂等；跨线程安全（post 主线程）。
     */
    fun suspendForOverlays(hidden: Boolean) {
        core.mainHandler.post {
            if (hidden) {
                val view = hudView ?: return@post // 已挂起或本就没显示：幂等
                suspendScene = view.scene
                suspendPersist = activePersist
                hideInternal()
                Log.i(TAG, "hud suspended for image/chart overlay")
            } else {
                val scene = suspendScene ?: return@post
                suspendScene = null
                show(scene, persist = suspendPersist)
                Log.i(TAG, "hud resumed after image/chart overlay hidden")
            }
        }
    }

    /** CXR 订阅回调（binder 线程）：只解析，View 操作一律 post 主线程 */
    fun handleCtrl(args: Caps?) {
        val payload = AiChannel.decodeHudCtrl(capsToStrings(args)) ?: run {
            Log.w(TAG, "hud_ctrl: rejected invalid payload (size=${args?.size()})")
            return
        }
        when (payload.action) {
            "hide" -> core.mainHandler.post { hide() }
            "try", "apply" -> {
                val scene = runCatching { HudSceneParser.parse(payload.dslJson) }
                    .onFailure { Log.w(TAG, "hud_ctrl parse failed: ${it.message}") }
                    .getOrNull() ?: return
                core.mainHandler.post { show(scene, persist = payload.action == "apply") }
            }
            else -> Log.w(TAG, "hud_ctrl unknown action=${payload.action}")
        }
    }

    /** CXR 数据下行（binder 线程）：更新 bind 数据源，主线程重绘（bind 元素按新值渲染） */
    fun handleData(args: Caps?) {
        val payload = AiChannel.decodeHudData(capsToStrings(args)) ?: run {
            Log.w(TAG, "hud_data: rejected invalid payload (size=${args?.size()})")
            return
        }
        val now = SystemClock.elapsedRealtime()
        for ((k, v) in payload) {
            dataMap[k] = v
            anchorMap[k] = now
        }
        Log.i(TAG, "hud_data: keys=${payload.keys}")
        core.mainHandler.post { hudView?.invalidate() }
    }

    /** 悬浮层可用性自检（与 GlassesOverlayController 同款高声告警，授权由手机端 ADB appops 下发） */
    private fun canShowOverlay(): Boolean {
        val ok = runCatching { Settings.canDrawOverlays(service) }.getOrDefault(false)
        if (!ok) {
            Log.e(TAG, "hud overlay NOT available: SYSTEM_ALERT_WINDOW not granted to ${service.packageName}")
        }
        return ok
    }

    private fun show(scene: Scene, persist: Boolean) {
        if (!canShowOverlay()) return
        hideInternal() // 单槽位：新场景顶掉旧场景
        val wmSafe = wm
            ?: (service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.also { wm = it }
            ?: return
        val view = HudView(service, scene, this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        val added = runCatching { wmSafe.addView(view, params) }
        added.onFailure { Log.e(TAG, "addView(hud) failed", it) }
        if (added.isFailure) return
        hudView = view
        activePersist = persist
        // ⚠️ 2026-10-20 修：startTicker 此前从未被调用 ⇒ tMs 恒 0、画面静止（用户实测反馈）。
        //   有动画场景必须启动 ticker 驱动 [HudView.tMs]；无动画场景保持单帧零开销。
        if (scene.hasAnim || scene.hasTickingBind) startTicker(view)
        core.mainHandler.removeCallbacks(hideRunnable)
        if (!persist) core.mainHandler.postDelayed(hideRunnable, TRY_ON_MS)
        Log.i(
            TAG,
            "hud overlay shown: elements=${scene.elements.size} persist=$persist anim=${scene.hasAnim}",
        )
    }

    /** 收起（hide 指令 / 试戴超时 / release 共用） */
    fun hide() {
        core.mainHandler.removeCallbacks(hideRunnable)
        // 显式收起：连挂起场景一起清 —— 用户说 hide 了，图片层收起后 HUD 不应复活
        suspendScene = null
        hideInternal()
    }

    private fun hideInternal() {
        ticker?.cancel()
        ticker = null
        hudView?.let { v ->
            runCatching { wm?.removeView(v) }
            hudView = null
            Log.i(TAG, "hud overlay hidden")
        }
    }

    /** 服务销毁时移除悬浮层（KeyButtonService.onDestroy 调用） */
    fun release() {
        core.mainHandler.removeCallbacks(hideRunnable)
        suspendScene = null
        hideInternal()
    }

    private fun startTicker(view: HudView) {
        ticker?.cancel()
        val start = SystemClock.elapsedRealtime()
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 60_000L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                view.tMs = (SystemClock.elapsedRealtime() - start).toFloat()
                // ⚠️ 2026-10-20 修：只更新 tMs 不触发重绘 ⇒ 画面永远停在第一帧
                //   （用户实测「眼镜端 HUD 不动」的直接原因）。Animator 回调在主线程，
                //   invalidate() 立即生效；无动画场景不建 ticker，零开销不变。
                view.invalidate()
            }
        }
        a.start()
        ticker = a
    }

    // ── 渲染（与 phone-app HudRenderer 同源；tMs 由 ticker 驱动）──

    private class HudView(
        context: Context,
        val scene: Scene,
        /** 持有控制器引用读 dataMap/anchorMap（嵌套类非 inner，显式传） */
        private val owner: HudOverlayController,
    ) : View(context) {
        var tMs = 0f
        private val bg: Bitmap? = buildBg(scene)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tmpPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            bg?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            val nowMs = SystemClock.elapsedRealtime()
            val data = owner.dataMap
            val anchors = owner.anchorMap
            for (el in scene.elements) drawEl(canvas, paint, tmpPaint, el, tMs, data, anchors, nowMs)
        }

        override fun onDetachedFromWindow() {
            bg?.recycle()
            super.onDetachedFromWindow()
        }

        companion object {
            /** 背景（网格+扫描线）静态不变 → 一次成型为位图，逐帧只 drawBitmap */
            private fun buildBg(scene: Scene): Bitmap? = runCatching {
                val bmp = Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                if (scene.grid >= 8f) {
                    val cx = SCREEN_W / 2f
                    val cy = SCREEN_H / 2f
                    val maxDist = Math.hypot(cx.toDouble(), cy.toDouble()).toFloat()
                    val p = Paint().apply { strokeWidth = 1f }
                    var x = scene.grid
                    while (x < SCREEN_W) {
                        val f = 1f - Math.hypot((x - cx).toDouble(), 0.0).toFloat() / maxDist
                        p.color = INK[3]
                        p.alpha = (255 * scene.gridOpacity * f).toInt().coerceIn(0, 255)
                        canvas.drawLine(x, 0f, x, SCREEN_H.toFloat(), p)
                        x += scene.grid
                    }
                    var y = scene.grid
                    while (y < SCREEN_H) {
                        val f = 1f - Math.hypot(0.0, (y - cy).toDouble()).toFloat() / maxDist
                        p.color = INK[3]
                        p.alpha = (255 * scene.gridOpacity * f).toInt().coerceIn(0, 255)
                        canvas.drawLine(0f, y, SCREEN_W.toFloat(), y, p)
                        y += scene.grid
                    }
                }
                if (scene.scanline > 0f) {
                    val p = Paint().apply { color = 0xFF000000.toInt() }
                    p.alpha = (255 * scene.scanline).toInt().coerceIn(0, 60)
                    var y = 0
                    while (y < SCREEN_H) {
                        canvas.drawRect(0f, y.toFloat(), SCREEN_W.toFloat(), (y + 1).toFloat(), p)
                        y += 3
                    }
                }
                bmp
            }.onFailure { Log.w(TAG, "hud bg build failed: ${it.message}") }.getOrNull()
        }
    }

    companion object {
        private const val TAG = KeyButtonService.TAG

        /** 试戴自动收起（与图片悬浮层 IMAGE_OVERLAY_MS 同值，语义对齐） */
        private const val TRY_ON_MS = 12_000L

        // 墨色 4 档（单绿屏；与 docs/hud-dsl.md 同表）
        private val INK = intArrayOf(
            0xFF1E5C36.toInt(), 0xFF2E7A4B.toInt(), 0xFF9FE8B8.toInt(), 0xFF46FF86.toInt(),
        )

        /** 护栏（与 HudDsl 同值；解析期强制） */
        private const val MAX_ELEMENTS = 64
        private const val MAX_ANIMS = 6
        private const val MAX_MACRO_DEPTH = 2
        private const val MAX_JSON_CHARS = 12_000
        private const val MAX_BIND_ELEMENTS = 8
        private const val MAX_TEXT_CHARS = 20
        private const val SCREEN_W = 480
        private const val SCREEN_H = 640

        private val TOKEN_REGEX = Regex("[MLHVQCZmlhvcz]|-?\\d+(?:\\.\\d+)?")

        private fun wave(tMs: Float, periodSec: Float): Float {
            val phase = (tMs / 1000f / periodSec * 2.0 * Math.PI) % (2 * Math.PI)
            return (0.5 + 0.5 * Math.sin(phase)).toFloat()
        }

        // ── bind 取值解释（与手机端 HudDsl.HudBind 同源；改必须两端同步）──

        /** percent/number 键数值化；enum 键、缺数据、非数值 → null */
        private fun bindNumeric(key: String, value: String?): Double? {
            if (value.isNullOrEmpty()) return null
            return when {
                key in HudSceneParser.BIND_PERCENT_KEYS || key in HudSceneParser.BIND_NUMBER_KEYS ->
                    value.toDoubleOrNull()
                else -> null
            }
        }

        /** enum 键的 on/off（null = 非 enum 键或缺数据）；on = link:connected / ai_state:busy */
        private fun bindIsOn(key: String, value: String?): Boolean? {
            if (value.isNullOrEmpty() || key !in HudSceneParser.BIND_ENUM_KEYS) return null
            return when (key) {
                "link" -> value == "connected"
                "ai_state" -> value == "busy"
                else -> null
            }
        }

        /** as=text 的显示值；无数据/不可解析一律 "--"（timer/calendar_next 按接收锚点本地走秒） */
        private fun bindDisplayText(key: String, value: String?, anchorMs: Long, nowMs: Long): String {
            if (value.isNullOrEmpty()) return "--"
            return when {
                key in HudSceneParser.BIND_PERCENT_KEYS -> {
                    val pct = value.toDoubleOrNull() ?: return "--"
                    "${pct.toInt().coerceIn(0, 100)}%"
                }
                key == "timer" -> {
                    val left = value.toDoubleOrNull() ?: return "--"
                    val sec = (left - (nowMs - anchorMs) / 1000.0).coerceAtLeast(0.0)
                    String.format(java.util.Locale.US, "%02d:%02d", (sec / 60).toInt(), (sec % 60).toInt())
                }
                // 距下一日程：<1h → "45m"，≥1h → "1h05"（本地走秒，向上取整到分钟；与手机端 HudDsl 同步）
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
                key in HudSceneParser.BIND_TEXT_KEYS -> value
                key == "link" -> if (value == "connected") "ON" else "OFF"
                key == "ai_state" -> if (value == "busy") "BUSY" else "IDLE"
                else -> "--"
            }
        }

        private fun drawEl(
            canvas: Canvas,
            paint: Paint,
            tmpPaint: Paint,
            el: El,
            tMs: Float,
            data: Map<String, String>,
            anchors: Map<String, Long>,
            nowMs: Long,
        ) {
            val bindKey = el.bindKey
            // bind as=enum：off → 整体置暗 + 关呼吸（与手机端 HudRenderer 同步）
            val enumOff = el.bindAs == "enum" && bindKey != null &&
                (bindIsOn(bindKey, data[bindKey]) ?: false).not()
            val dim = if (enumOff) 0.3f else 1f
            // bind as=text：整条走文本分支（bind 优先于 content；无数据 "--"）
            if (el.type == "text") {
                val display = if (bindKey != null && el.bindAs == "text") {
                    bindDisplayText(bindKey, data[bindKey], anchors[bindKey] ?: nowMs, nowMs)
                } else {
                    el.text ?: "--"
                }
                paint.style = Paint.Style.FILL
                paint.color = INK[el.stroke]
                paint.pathEffect = null
                paint.textSize = el.size
                paint.alpha = (255 * el.opacity * dim).toInt().coerceIn(0, 255)
                val tx = if (el.align == "center") el.x - paint.measureText(display) / 2f else el.x
                canvas.drawText(display, tx, el.y, paint)
                return
            }
            if (el.type == "ping") {
                val period = el.interval * 1000f
                val phase = (tMs % period) / period
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.color = INK[el.stroke]
                paint.alpha = ((1f - phase) * el.opacity * 255f).toInt().coerceIn(0, 255)
                paint.pathEffect = null
                canvas.drawCircle(el.x, el.y, 2f + (el.r - 2f) * phase, paint)
                paint.style = Paint.Style.FILL
                paint.alpha = (el.opacity * 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(el.x, el.y, 2f, paint)
                return
            }
            var alphaMul = 1f
            canvas.save()
            when (el.animType) {
                "spin" -> {
                    val dir = if (el.reverse) -1f else 1f
                    val angle = tMs / 1000f / el.period * 360f * dir
                    canvas.rotate(angle, el.x, el.y)
                }
                "orbit" -> {
                    val dir = if (el.reverse) -1f else 1f
                    val theta = tMs / 1000f / el.period * 2.0 * Math.PI * dir
                    val ox = el.x + el.orbitR * Math.cos(theta).toFloat()
                    val oy = el.y + el.orbitR * Math.sin(theta).toFloat()
                    paint.color = INK[el.stroke]
                    paint.style = Paint.Style.FILL
                    paint.alpha = (255 * el.opacity).toInt().coerceIn(0, 255)
                    paint.pathEffect = null
                    canvas.drawCircle(ox, oy, if (el.r > 0f) el.r else 2f, paint)
                    paint.alpha = (120 * el.opacity).toInt().coerceIn(0, 255)
                    // ⚠️ 2026-10-20 修：轨迹环必须 STROKE（此前沿用画点留下的 FILL，
                    //   画成半径=orbitR 的巨大实心盘盖住构图；与手机端 HudRenderer 同步）
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 0.6f
                    canvas.drawCircle(el.x, el.y, el.orbitR, paint)
                    canvas.restore()
                    return
                }
                "pulse" -> if (!enumOff) alphaMul = 0.35f + 0.65f * wave(tMs, el.period)
                "fade" -> if (!enumOff) alphaMul = 0.2f + 0.8f * wave(tMs, el.period)
            }
            alphaMul *= dim
            paint.color = INK[el.stroke]
            paint.alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
            paint.strokeWidth = el.width
            paint.pathEffect = if (el.dashOn > 0f && el.dashOff > 0f) {
                DashPathEffect(floatArrayOf(el.dashOn, el.dashOff), 0f)
            } else {
                null
            }
            paint.style = Paint.Style.STROKE
            // bind as=count：dot → 光点行（值/100×容量；暗点画轨道，无数据全空；与手机端同步）
            if (el.type == "dot" && el.bindAs == "count" && bindKey != null) {
                val v = bindNumeric(bindKey, data[bindKey])
                val count = if (v == null) 0 else ((v / 100.0) * el.maxDots).toInt().coerceIn(0, el.maxDots)
                val pr = if (el.r > 0f) el.r else 2f
                paint.style = Paint.Style.FILL
                paint.pathEffect = null
                paint.alpha = (255 * el.opacity * alphaMul * 0.18f).toInt().coerceIn(0, 255)
                for (i in 0 until el.maxDots) canvas.drawCircle(el.x + i * el.step, el.y, pr, paint)
                paint.alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
                for (i in 0 until count) canvas.drawCircle(el.x + i * el.step, el.y, pr, paint)
                canvas.restore()
                return
            }
            // bind as=sweep：arc 扫角由数据驱动（值/100×360，无数据 0；与手机端同步）
            val sweepOverride = if (el.bindAs == "sweep" && bindKey != null) {
                (bindNumeric(bindKey, data[bindKey]) ?: 0.0).toFloat() / 100f * 360f
            } else {
                null
            }
            if (el.fillInk >= 0) {
                // Paint.set() 返回 void 不能链式；复用 tmpPaint 免每帧分配
                tmpPaint.set(paint)
                tmpPaint.style = Paint.Style.FILL
                tmpPaint.color = INK[el.fillInk]
                tmpPaint.alpha = (255 * el.opacity * alphaMul * 0.55f).toInt().coerceIn(0, 255)
                tmpPaint.pathEffect = null
                drawShape(canvas, tmpPaint, el, sweepOverride)
            }
            drawShape(canvas, paint, el, sweepOverride)
            canvas.restore()
        }

        private fun drawShape(canvas: Canvas, paint: Paint, el: El, sweepOverride: Float? = null) {
            when (el.type) {
                "circle", "dot" -> {
                    if (el.type == "dot") paint.style = Paint.Style.FILL
                    canvas.drawCircle(el.x, el.y, if (el.r > 0f) el.r else 2f, paint)
                }
                "arc" -> canvas.drawArc(
                    el.x - el.r, el.y - el.r, el.x + el.r, el.y + el.r,
                    el.start - 90f, sweepOverride ?: el.sweep, false, paint,
                )
                "line" -> canvas.drawLine(el.x, el.y, el.x2, el.y2, paint)
                "rect" -> canvas.drawRect(el.x, el.y, el.x + el.w, el.y + el.h, paint)
                "polygon" -> {
                    val path = Path()
                    val seg = 2.0 * Math.PI / el.sides
                    for (i in 0 until el.sides) {
                        val a = -Math.PI / 2 + seg * i
                        val px = el.x + el.r * Math.cos(a).toFloat()
                        val py = el.y + el.r * Math.sin(a).toFloat()
                        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                    canvas.drawPath(path, paint)
                }
                "path" -> canvas.drawPath(buildPath(el.pathData ?: "", el.pathDx, el.pathDy), paint)
                "brackets" -> {
                    val inset = el.x
                    val len = el.r
                    val w = SCREEN_W.toFloat()
                    val h = SCREEN_H.toFloat()
                    val path = Path()
                    path.moveTo(inset, inset + len); path.lineTo(inset, inset); path.lineTo(inset + len, inset)
                    path.moveTo(w - inset - len, inset); path.lineTo(w - inset, inset); path.lineTo(w - inset, inset + len)
                    path.moveTo(inset, h - inset - len); path.lineTo(inset, h - inset); path.lineTo(inset + len, h - inset)
                    path.moveTo(w - inset - len, h - inset); path.lineTo(w - inset, h - inset); path.lineTo(w - inset, h - inset - len)
                    canvas.drawPath(path, paint)
                }
                "ruler" -> {
                    val path = Path()
                    var i = 0
                    while (i * el.step <= el.w) {
                        val tall = i % el.major == 0
                        val th = if (tall) 7f else 4f
                        val tx = el.x + i * el.step
                        path.moveTo(tx, el.y)
                        path.lineTo(tx, el.y + th)
                        i++
                    }
                    canvas.drawPath(path, paint)
                }
            }
        }

        /** 极简 SVG path → android Path（v1 仅绝对坐标 M/L/H/V/C/Q/Z，非法指令已在解析期拒绝） */
        private fun buildPath(d: String, dx: Float, dy: Float): Path {
            val path = Path()
            val tokens = TOKEN_REGEX.findAll(d).map { it.value }.toList()
            var i = 0
            var cmd = 'M'
            var lastX = 0f
            var lastY = 0f
            fun nextF(): Float = tokens[i++].toFloat()
            while (i < tokens.size) {
                val t = tokens[i]
                if (t.length == 1 && t[0].isLetter()) {
                    cmd = t[0].uppercaseChar()
                    i++
                    if (cmd == 'Z') {
                        path.close()
                        continue
                    }
                }
                when (cmd) {
                    'M' -> { lastX = nextF() + dx; lastY = nextF() + dy; path.moveTo(lastX, lastY) }
                    'L' -> { lastX = nextF() + dx; lastY = nextF() + dy; path.lineTo(lastX, lastY) }
                    'H' -> { lastX = nextF() + dx; path.lineTo(lastX, lastY) }
                    'V' -> { lastY = nextF() + dy; path.lineTo(lastX, lastY) }
                    'C' -> {
                        val x1 = nextF() + dx; val y1 = nextF() + dy
                        val x2 = nextF() + dx; val y2 = nextF() + dy
                        lastX = nextF() + dx; lastY = nextF() + dy
                        path.cubicTo(x1, y1, x2, y2, lastX, lastY)
                    }
                    'Q' -> {
                        val x1 = nextF() + dx; val y1 = nextF() + dy
                        lastX = nextF() + dx; lastY = nextF() + dy
                        path.quadTo(x1, y1, lastX, lastY)
                    }
                }
            }
            return path
        }
    }
}
