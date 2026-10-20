package com.rokidlab.phone.glasses

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path

/**
 * HUD 场景离屏渲染器（手机端）：把 [HudDsl.Scene] 画成 480x640。
 *
 * ⚠️ 绘制逻辑与 RokidLink `HudOverlayController.HudView` **同源双副本**（预览=眼镜所见，
 * 改绘制必须两端同步）。
 *
 * 两个入口共用同一套 [drawEl]：
 *  - [render]：静态帧（t=0），用于主题库缩略图 / 留档；
 *  - [renderFrame]：任意时刻帧，供聊天预览卡（Compose nativeCanvas）逐帧驱动 ——
 *    2026-10-20 起聊天里的 HUD 预览是真动画（用户确认方案 A），不再落 PNG。
 */
internal object HudRenderer {

    private val INK = intArrayOf(
        0xFF1E5C36.toInt(), 0xFF2E7A4B.toInt(), 0xFF9FE8B8.toInt(), 0xFF46FF86.toInt(),
    )

    private const val BG = 0xFF050805.toInt()

    /** 渲染成 480x640 ARGB 位图（深底，不透明；静态帧 t=0） */
    fun render(scene: HudDsl.Scene): Bitmap {
        val bmp = Bitmap.createBitmap(HudDsl.SCREEN_W, HudDsl.SCREEN_H, Bitmap.Config.ARGB_8888)
        renderFrame(scene, 0f, Canvas(bmp))
        return bmp
    }

    /**
     * 把场景画到外部 [Canvas]（任意 t 时刻）。聊天预览卡每帧调用：
     * Canvas 来自 Compose 的 nativeCanvas，绘制代码与静态帧完全同源。
     *
     * [data] 为 bind 元素的数据源（key→原始值字符串，与 TOPIC_HUD_DATA 载荷同格式；
     * 预览侧传 HudDataHub 实时值保证预览=眼镜所见）。空 map = 全部空态（"--"/0/置暗）。
     * [anchors] 为各 key 数据到达锚点（elapsedRealtime），timer 键据此本地走秒。
     */
    fun renderFrame(
        scene: HudDsl.Scene,
        tMs: Float,
        canvas: Canvas,
        data: Map<String, String> = emptyMap(),
        anchors: Map<String, Long> = emptyMap(),
    ) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        canvas.drawColor(BG)
        drawBackground(canvas, scene)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (el in scene.elements) {
            drawEl(canvas, paint, el, tMs, data, anchors, nowMs)
        }
    }

    private fun drawBackground(canvas: Canvas, scene: HudDsl.Scene) {
        // 网格：中央最亮向外径向渐隐（每条线按到屏幕中心距离衰减）
        if (scene.grid >= 8f) {
            val cx = HudDsl.SCREEN_W / 2f
            val cy = HudDsl.SCREEN_H / 2f
            val maxDist = Math.hypot(cx.toDouble(), cy.toDouble()).toFloat()
            val p = Paint().apply { strokeWidth = 1f }
            var x = scene.grid
            while (x < HudDsl.SCREEN_W) {
                val f = 1f - Math.hypot((x - cx).toDouble(), 0.0).toFloat() / maxDist
                p.color = INK[3]
                p.alpha = (255 * scene.gridOpacity * f).toInt().coerceIn(0, 255)
                canvas.drawLine(x, 0f, x, HudDsl.SCREEN_H.toFloat(), p)
                x += scene.grid
            }
            var y = scene.grid
            while (y < HudDsl.SCREEN_H) {
                val f = 1f - Math.hypot(0.0, (y - cy).toDouble()).toFloat() / maxDist
                p.color = INK[3]
                p.alpha = (255 * scene.gridOpacity * f).toInt().coerceIn(0, 255)
                canvas.drawLine(0f, y, HudDsl.SCREEN_W.toFloat(), y, p)
                y += scene.grid
            }
        }
        // 扫描线：每 3px 一条 1px 黑线（CRT 质感）
        if (scene.scanline > 0f) {
            val p = Paint().apply { color = 0xFF000000.toInt() }
            p.alpha = (255 * scene.scanline).toInt().coerceIn(0, 60)
            var y = 0
            while (y < HudDsl.SCREEN_H) {
                canvas.drawRect(0f, y.toFloat(), HudDsl.SCREEN_W.toFloat(), (y + 1).toFloat(), p)
                y += 3
            }
        }
    }

    private fun drawEl(
        canvas: Canvas,
        paint: Paint,
        el: HudDsl.El,
        tMs: Float,
        data: Map<String, String>,
        anchors: Map<String, Long>,
        nowMs: Long,
    ) {
        val bindKey = el.bindKey
        // bind as=enum：off → 整体置暗 + 关呼吸（docs/hud-dsl.md「数据绑定」）
        val enumOff = el.bindAs == "enum" && bindKey != null &&
            (HudDsl.HudBind.isOn(bindKey, data[bindKey]) ?: false).not()
        val dim = if (enumOff) 0.3f else 1f
        // bind as=text：整条走文本分支（bind 优先于 content；无数据 "--"）
        if (el.type == "text") {
            val display = if (bindKey != null && el.bindAs == "text") {
                HudDsl.HudBind.displayText(bindKey, data[bindKey], anchors[bindKey] ?: nowMs, nowMs)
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
        // ping：独立的时间驱动扩散环
        if (el.type == "ping") {
            val period = el.interval * 1000f
            val phase = (tMs % period) / period
            val alpha = ((1f - phase) * el.opacity * 255f).toInt().coerceIn(0, 255)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            paint.color = INK[el.stroke]
            paint.alpha = alpha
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
                val theta = (tMs / 1000f / el.period * 2.0 * Math.PI * dir)
                val ox = el.x + el.orbitR * Math.cos(theta).toFloat()
                val oy = el.y + el.orbitR * Math.sin(theta).toFloat()
                paint.color = INK[el.stroke]
                paint.style = Paint.Style.FILL
                paint.alpha = (255 * el.opacity).toInt().coerceIn(0, 255)
                paint.pathEffect = null
                canvas.drawCircle(ox, oy, if (el.r > 0f) el.r else 2f, paint)
                paint.alpha = (120 * el.opacity).toInt().coerceIn(0, 255)
                // ⚠️ 2026-10-20 修：轨迹环必须 STROKE——此前 style 仍是上面画点用的 FILL，
                //   会画出一个半径=orbitR 的巨大实心圆盘盖住整个构图（手机/眼镜同源同病）。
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
        // bind as=count：dot → 光点行（值/100×容量；暗点画轨道，无数据全空）
        if (el.type == "dot" && el.bindAs == "count" && bindKey != null) {
            val v = HudDsl.HudBind.numeric(bindKey, data[bindKey])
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
        // bind as=sweep：arc 扫角由数据驱动（值/100×360，无数据 0）
        val sweepOverride = if (el.bindAs == "sweep" && bindKey != null) {
            (HudDsl.HudBind.numeric(bindKey, data[bindKey]) ?: 0.0).toFloat() / 100f * 360f
        } else {
            null
        }
        if (el.fillInk >= 0) {
            val fillPaint = Paint(paint).apply {
                style = Paint.Style.FILL
                color = INK[el.fillInk]
                alpha = (255 * el.opacity * alphaMul * 0.55f).toInt().coerceIn(0, 255)
                pathEffect = null
            }
            drawShape(canvas, fillPaint, el, sweepOverride)
        }
        drawShape(canvas, paint, el, sweepOverride)
        canvas.restore()
    }

    private fun drawShape(canvas: Canvas, paint: Paint, el: HudDsl.El, sweepOverride: Float? = null) {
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
                val w = HudDsl.SCREEN_W.toFloat()
                val h = HudDsl.SCREEN_H.toFloat()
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

    private val TOKEN_REGEX = Regex("[MLHVQCZmlhvcz]|-?\\d+(?:\\.\\d+)?")

    private fun wave(tMs: Float, periodSec: Float): Float {
        val phase = (tMs / 1000f / periodSec * 2.0 * Math.PI) % (2 * Math.PI)
        return (0.5 + 0.5 * Math.sin(phase)).toFloat()
    }
}
