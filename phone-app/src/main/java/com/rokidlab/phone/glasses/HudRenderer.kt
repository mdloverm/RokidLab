package com.rokidlab.phone.glasses

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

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

    // 墨档 0-3 ARGB（单一事实源 HudDsl.HudInk.INK——grad.from/to 的墨档写法也经它定型）
    private val INK = HudDsl.HudInk.INK

    private const val BG = 0xFF050805.toInt()

    /**
     * 预览彩色模式（2026-10-30 方案 A）：false = 单绿模拟（与眼镜一致，默认）；
     * true = color 元素显示 token 原色。预览卡切换按钮写此开关（会话内生效）。
     */
    @Volatile
    internal var colorPreview = false

    /** 元素墨色（⚠️ 与眼镜端 inkFor 同源）：color 未设用墨量档；已设按预览模式直用原色或亮度降级映射墨档 */
    private fun ink(el: HudDsl.El, idx: Int): Int {
        val c = el.color
        if (c == -1) return INK[idx]
        return if (colorPreview) c else INK[HudDsl.HudInk.lumInk(c)]
    }

    // ── as=spark 历史缓冲（与眼镜端 HudView 同源；按 key 存，场景切换即清）──
    private val sparkBufs = HashMap<String, SparkBuf>()
    private var sparkSceneRef: HudDsl.Scene? = null

    /** 渲染成 480x640 ARGB 位图（深底，不透明；静态帧 t=0） */
    fun render(scene: HudDsl.Scene, images: Map<String, Bitmap> = emptyMap()): Bitmap {
        val bmp = Bitmap.createBitmap(HudDsl.SCREEN_W, HudDsl.SCREEN_H, Bitmap.Config.ARGB_8888)
        renderFrame(scene, 0f, Canvas(bmp), images = images, sparkSample = false)
        return bmp
    }

    /**
     * 把场景画到外部 [Canvas]（任意 t 时刻）。聊天预览卡每帧调用：
     * Canvas 来自 Compose 的 nativeCanvas，绘制代码与静态帧完全同源。
     *
     * [data] 为 bind 元素的数据源（key→原始值字符串，与 TOPIC_HUD_DATA 载荷同格式；
     * 预览侧传 HudDataHub 实时值保证预览=眼镜所见）。空 map = 全部空态（"--"/0/置暗）。
     * [anchors] 为各 key 数据到达锚点（elapsedRealtime），timer 键据此本地走秒。
     * [images] 为 hud_image 已登记的图片表（id→Bitmap），与眼镜端缓存同语义：miss 画占位虚线框。
     * [opaqueBg]（2026-10-30）false = 不铺不透明底，由调用方自己画背景。
     * ⚠️ 眼镜端 HUD 是 TRANSLUCENT 叠加层、**从不铺底色**（真实环境透出）；预览默认的黑底
     * 是 PNG 留档需要的实底，但会让用户误判对比度——实时预览一律传 false + 自铺环境模拟。
     */
    fun renderFrame(
        scene: HudDsl.Scene,
        tMs: Float,
        canvas: Canvas,
        data: Map<String, String> = emptyMap(),
        anchors: Map<String, Long> = emptyMap(),
        images: Map<String, Bitmap> = emptyMap(),
        sparkSample: Boolean = true,
        opaqueBg: Boolean = true,
    ) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        // spark 历史：场景换了（新预览/新主题）就清空——上一场的趋势不能带进新场景
        if (scene !== sparkSceneRef) {
            sparkSceneRef = scene
            sparkBufs.clear()
        }
        if (opaqueBg) canvas.drawColor(BG)
        drawBackground(canvas, scene)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for ((idx, el) in scene.elements.withIndex()) {
            // v4 window 时间窗（2026-12-04，仅 Lab 单端；眼镜端未同步）：窗外元素整帧跳过
            // （t = 场景播放秒；解析期保证 winStart ≥ 0 时 winEnd > winStart）
            if (el.winStart >= 0f && (tMs / 1000f < el.winStart || tMs / 1000f >= el.winEnd)) continue
            // v2 expr：每帧求值覆盖静态几何（无表达式的元素零开销直接画；与眼镜端同步）
            val base = if (el.exprs.isEmpty()) el else applyExpr(el, tMs, idx, data)
            // as=offset 数据位移（2026-10-26；expr 之后叠加，两条路径都生效；与眼镜端同步）
            val e = applyOffset(base, el, data)
            // v4 group（2026-12-04，仅 Lab 单端）：组上下文非空时 canvas 变换包裹（drawEl 主路径零改动）
            val grouped = el.grpAnims.isNotEmpty() || el.grpRot != 0f || el.grpMirror || el.grpScale != 1f
            if (grouped) {
                drawGroupWrapped(canvas, paint, el, e, tMs, data, anchors, nowMs, images, sparkSample, idx)
            } else {
                drawEl(canvas, paint, e, tMs, data, anchors, nowMs, images, sparkSample, idx)
            }
        }
    }

    /**
     * v4 group 渲染包裹（2026-12-04，仅 Lab 单端；⚠️ 眼镜端未同步）：组级变换/动画用 canvas
     * save/restore 包裹整个 [drawEl]——子元素自身的 spin/pulse 等在组空间内叠加，
     * 与 use 组变换「先组后部件」同思想，但不侵入 drawEl 主路径（drawEl 保持与眼镜端逐行同源）。
     * fade/pulse（透明度类）canvas 变换表达不了 → saveLayerAlpha 整层减透明（预览可接受的开销）。
     */
    private fun drawGroupWrapped(
        canvas: Canvas,
        paint: Paint,
        el: HudDsl.El,
        e: HudDsl.El,
        tMs: Float,
        data: Map<String, String>,
        anchors: Map<String, Long>,
        nowMs: Long,
        images: Map<String, Bitmap>,
        sparkSample: Boolean,
        idx: Int,
    ) {
        canvas.save()
        var alphaLayer = 1f
        var scaleMul = el.grpScale
        for (a in el.grpAnims) {
            when (a.type) {
                "spin" -> {
                    val dir = if (a.reverse) -1f else 1f
                    val frac = animT(tMs, a) / 1000f / a.period
                    canvas.rotate(frac * 360f * dir + a.phase, el.grpPivX, el.grpPivY)
                }
                "orbit" -> {
                    val dir = if (a.reverse) -1f else 1f
                    val theta = (animT(tMs, a) / 1000f / a.period + a.phase / 360f) * 2.0 * Math.PI * dir
                    canvas.translate(
                        a.orbitR * Math.cos(theta).toFloat(),
                        a.orbitR * Math.sin(theta).toFloat(),
                    )
                }
                "scale" -> scaleMul *= 1f + a.amp * (2f * animWave(tMs, a) - 1f)
                // 组级透明动画：与元素级同参数语义（enum 置暗的元素跳过，避免二次减透明）
                "fade" -> if (el.bindAs != "enum") alphaLayer *= 0.2f + 0.8f * animWave(tMs, a)
                "pulse" -> if (el.bindAs != "enum") alphaLayer *= 0.35f + 0.65f * animWave(tMs, a)
            }
        }
        if (el.grpRot != 0f) canvas.rotate(el.grpRot, el.grpPivX, el.grpPivY)
        if (el.grpMirror) canvas.scale(-1f, 1f, el.grpPivX, el.grpPivY)
        if (scaleMul != 1f && scaleMul.isFinite() && scaleMul > 0f) {
            canvas.scale(scaleMul, scaleMul, el.grpPivX, el.grpPivY)
        }
        if (alphaLayer < 0.999f) {
            canvas.saveLayerAlpha(null as RectF?, (255 * alphaLayer).toInt().coerceIn(0, 255))
        }
        drawEl(canvas, paint, e, tMs, data, anchors, nowMs, images, sparkSample, idx)
        if (alphaLayer < 0.999f) canvas.restore()
        canvas.restore()
    }

    /**
     * 环境模拟底（2026-10-30，单一实现：预览卡与模型自查帧共用）。
     *
     * 存在理由：眼镜端 HUD 是 `PixelFormat.TRANSLUCENT` 叠加层、**从不铺底色**（真实环境
     * 透出）；旧预览恒铺不透明 `#050805` 黑底 ⇒ 墨档 0/1 的暗线在黑底上「看得见」，
     * 戴上去对着亮环境就糊——用户报「手机预览跟实际不一致」的根因之一。
     *
     * 画一个**不比真机更友好**的背景（对角渐变 + 柔光斑 + 暗角），让预览与模型自查
     * 都在真机级别的对比度下判断：这里能立住的墨线，戴上才立得住。
     * 顺序：必须在场景元素之前画（[renderFrame] 传 opaqueBg=false 时由调用方先调本函数）。
     */
    fun drawEnvironmentBackdrop(canvas: Canvas) {
        val w = HudDsl.SCREEN_W.toFloat()
        val h = HudDsl.SCREEN_H.toFloat()
        // 主渐变：左上偏亮 → 右下偏暗（斜向光照的典型分布）
        val base = Paint()
        base.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF6E7468.toInt(), 0xFF474D46.toInt(), 0xFF232823.toInt()),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, base)
        // 柔光斑：右上角高光（模拟窗户/灯），墨线在这里最容易糊
        val glow = Paint()
        glow.shader = android.graphics.RadialGradient(
            w * 0.78f, h * 0.18f, h * 0.55f,
            intArrayOf(0x40FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, glow)
        // 暗角：压住四边，避免整体偏亮失真
        val vignette = Paint()
        vignette.shader = android.graphics.RadialGradient(
            w / 2f, h / 2f, h * 0.72f,
            intArrayOf(0x00000000, 0x55000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, vignette)
    }

    private fun drawBackground(canvas: Canvas, scene: HudDsl.Scene) {        // 网格：中央最亮向外径向渐隐（每条线按到屏幕中心距离衰减）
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
        images: Map<String, Bitmap>,
        sparkSample: Boolean,
        idx: Int,
    ) {
        val bindKey = el.bindKey
        // bindOn 条件显隐：条件不满足（含无数据）→ 整元素不画
        // （enum 相等 or 数值阈值比较，与眼镜端 HudOverlayController.drawEl 同步）
        el.bindOnKey?.let { k ->
            if (!HudDsl.HudBind.matchOn(k, el.bindOnOp, el.bindOnCmp, el.bindOnVal, data[k])) return
        }
        // bind as=enum：off → 整体置暗 + 关呼吸（docs/hud-dsl.md「数据绑定」）
        val enumOff = el.bindAs == "enum" && bindKey != null &&
            (HudDsl.HudBind.isOn(bindKey, data[bindKey]) ?: false).not()
        val dim = if (enumOff) 0.3f else 1f
        // bind.fadeMs 淡出（2026-10-29 歌词逐字）：键值变化锚点起线性淡出；无锚点（值从未变过）= 全亮
        // （与眼镜端 drawEl 同步）
        val fadeMul = if (el.bindFadeMs > 0f && bindKey != null) {
            val a = anchors[bindKey]
            if (a == null) 1f else (1f - (nowMs - a) / el.bindFadeMs).coerceIn(0f, 1f)
        } else 1f
        // 效果预扫：glow/scale/dashFlow 不依赖 canvas 变换，先算好参数（text/ping 分支也用 glowMul）
        // 2026-10-26 时间编排：所有 anim 一律用有效时间 animT(tMs,a)（delay/once，双端同步）
        var glowMul = 1f
        var geoScale = 1f
        var flowOff = -1f // <0 = 无蚂蚁线
        for (a in el.anims) {
            when (a.type) {
                "glow" -> if (!enumOff) glowMul = 1f - a.amp + 2f * a.amp * animWave(tMs, a)
                "scale" -> geoScale = 1f + a.amp * (2f * animWave(tMs, a) - 1f)
                "dashFlow" -> {
                    val dir = if (a.reverse) -1f else 1f
                    val cyc = el.dashOn + el.dashOff
                    flowOff = ((animT(tMs, a) / 1000f * a.speed * dir) % cyc + cyc) % cyc
                }
            }
        }
        // fall 位移动画（v4 实验扩展 dir 任意向，2026-12-04 仅 Lab 单端）：匀速循环位移——
        // 沿 dir 方向（屏幕数学角：0=右 90=下 180=左 270=上）前进，越过回绕距离后跳回起点。
        // dir=90/270（垂直，缺省）回绕=zoneH（历史行为逐位不变）；其余方向回绕=zone 对角线
        // （保证元素完全穿出屏幕后才回绕，避免中途瞬移）。text/ping/常规三分支各自应用。
        val (fallDx0, fallDy0) = el.anims.firstOrNull { it.type == "fall" }?.let { fa ->
            val travelled = animT(tMs, fa) / 1000f * fa.speed
            val vertical = fa.dir % 360f == 90f || fa.dir % 360f == 270f
            val loop = if (vertical) el.zoneH
            else Math.hypot(el.zoneW.toDouble(), el.zoneH.toDouble()).toFloat()
            val d = travelled % loop
            val rad = Math.toRadians(fa.dir.toDouble())
            (d * Math.cos(rad)).toFloat() to (d * Math.sin(rad)).toFloat()
        } ?: (0f to 0f)
        // v4.1 sway 往复振荡（2026-12-04 与 glass-theme HudEngine 同步）：位移 = dx·(2·wave−1)
        // ∈ [−dx,+dx] 正弦往返（wave 复用 animWave，天然吃 period/phase/delay/loop/once）；
        // 与 fall 叠加共存。sway 允许多实例（唯一豁免重复类型禁令）：逐实例求和——
        // dx/dy 不同周期叠出李萨如轨迹；折叠进同一位移向量——各 translate 应用点免费生效。
        var swayDx = 0f
        var swayDy = 0f
        for (a in el.anims) {
            if (a.type == "sway") {
                val w = 2f * animWave(tMs, a) - 1f
                swayDx += a.dx * w
                swayDy += a.dy * w
            }
        }
        val fallDx = fallDx0 + swayDx
        val fallDy = fallDy0 + swayDy
        // bind as=text：整条走文本分支（bind 优先于 content；无数据 "--"）
        if (el.type == "text") {
            val raw = if (bindKey != null && el.bindAs == "text") {
                HudDsl.HudBind.displayText(bindKey, data[bindKey], anchors[bindKey] ?: nowMs, nowMs)
            } else {
                // content 插值（2026-10-30 v2.4 字符串域 expr）：每帧求值拼接，结果按 20 字截断
                val nodes = el.tplNodes
                if (nodes != null) evalTpl(el, nodes, tMs, idx, data) else el.text ?: "--"
            }
            // bind.format 模板（2026-10-26）：{v} = 显示值；替换/截断统一走 HudBind.applyFormat 纯函数
            val display = HudDsl.HudBind.applyFormat(el.bindFormat, raw)
            // 空心字（2026-10-30）：描边填充，描边宽随字号（size/14；与眼镜端同步）
            paint.style = if (el.hollow) Paint.Style.STROKE else Paint.Style.FILL
            if (el.hollow) paint.strokeWidth = (el.size / 14f).coerceAtLeast(1f)
            // 字体样式（2026-10-30 v2.4）：paint 跨元素复用，无 font 必须显式复位；
            // 自定义字体（2026-10-30）：font:"font:名字" → customFontLoader（宿主注入），
            // 加载失败/未注入 = 回退默认（预览少字体不崩；与眼镜端 hud_fonts/ 约定一致）
            paint.typeface = when {
                el.font == null -> null
                el.font!!.startsWith(HudDsl.FONT_CUSTOM_PREFIX) ->
                    customTypeface(el.font!!.removePrefix(HudDsl.FONT_CUSTOM_PREFIX))
                el.font == "mono" -> android.graphics.Typeface.MONOSPACE
                el.font == "bold" -> android.graphics.Typeface.DEFAULT_BOLD
                el.font == "italic" -> android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT, android.graphics.Typeface.ITALIC,
                )
                else -> android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD_ITALIC,
                )
            }
            paint.color = ink(el, el.stroke)
            paint.pathEffect = null
            paint.textSize = el.size
            paint.alpha = (255 * el.opacity * dim * glowMul * fadeMul).toInt().coerceIn(0, 255)
            // 弧排文字（2026-10-30）：arcR≠0 沿圆弧排布（marquee/fall/dirDown 解析期已互斥）；
            // bind/tpl 运行时才可能引入 \n ⇒ 含换行整段回退横排（防御，双端一致）
            if (el.arcR != 0f && !display.contains('\n')) {
                drawArcText(canvas, paint, display, el.x, el.y, el.arcR, 24)
                return
            }
            // marquee 跑马灯（2026-10-30 v2.3）：水平循环滚动，裁剪窗口 [x, x+mw)
            // （mw=0 缺省滚到有效区域右缘 zoneCx+zoneW/2，含 use 偏移）。循环距离 = 文本宽+窗口宽：
            // 循环点处「尾恰出左缘」与「头恰进右缘」是同一瞬间（cyc 的几何意义），无缝循环。
            // 解析期已拒绝 dir:down / \n 多行 / fall 与 marquee 组合；align 忽略（x 即窗口左缘）。
            el.anims.firstOrNull { it.type == "marquee" }?.let { mq ->
                val tw = paint.measureText(display)
                val winL = el.x
                val winR = if (el.mw > 0f) el.x + el.mw else el.zoneCx + el.zoneW / 2f
                val ww = (winR - winL).coerceAtLeast(el.size) // 防御：x 写出区域右缘时窗口保底一个字号
                val cyc = tw + ww
                val dx = ((animT(tMs, mq) / 1000f * mq.speed) % cyc + cyc) % cyc
                // 默认右→左：头从 winR 滑入（dx=0）滚到尾出 winL（dx=cyc）；reverse 左→右镜像
                val tx = if (mq.reverse) winL + dx - tw else winR - dx
                canvas.save()
                // 裁剪 y：基线上方一个字号、下方半个（中文全高 + hollow 描边裕量）
                canvas.clipRect(winL, el.y - el.size, winR, el.y + el.size * 0.5f)
                canvas.drawText(display, tx, el.y, paint)
                canvas.restore()
                return
            }
            if (fallDx != 0f || fallDy != 0f) {
                canvas.save()
                canvas.translate(fallDx, fallDy)
            }
            if (el.dirDown) {
                // v2 纵排：逐字符下排（步进 size*1.2），x,y 为首字符锚点，align 控横向对齐
                var cy = el.y
                for (ch in display) {
                    val s = ch.toString()
                    val cx = if (el.align == "center") el.x - paint.measureText(s) / 2f else el.x
                    canvas.drawText(s, cx, cy, paint)
                    cy += el.size * 1.2f
                }
            } else {
                // P1-1 多行：display 含 \n 时逐行绘制（行距 size*1.2，与纵排步进一致；align 逐行生效）
                val lines = display.split('\n')
                if (lines.size <= 1) {
                    val tx = if (el.align == "center") el.x - paint.measureText(display) / 2f else el.x
                    canvas.drawText(display, tx, el.y, paint)
                } else {
                    lines.forEachIndexed { li, ln ->
                        val ty = el.y + li * el.size * 1.2f
                        val tx = if (el.align == "center") el.x - paint.measureText(ln) / 2f else el.x
                        canvas.drawText(ln, tx, ty, paint)
                    }
                }
            }
            if (fallDx != 0f || fallDy != 0f) canvas.restore()
            return
        }
        // ping：独立的时间驱动扩散环
        if (el.type == "ping") {
            if (fallDx != 0f || fallDy != 0f) {
                canvas.save()
                canvas.translate(fallDx, fallDy)
            }
            val period = el.interval * 1000f
            val phase = (tMs % period) / period
            val alpha = ((1f - phase) * el.opacity * 255f).toInt().coerceIn(0, 255)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            paint.color = ink(el, el.stroke)
            paint.alpha = alpha
            paint.pathEffect = null
            canvas.drawCircle(el.x, el.y, 2f + (el.r - 2f) * phase, paint)
            paint.style = Paint.Style.FILL
            paint.alpha = (el.opacity * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(el.x, el.y, 2f, paint)
            if (fallDy != 0f) canvas.restore()
            return
        }
        var alphaMul = fadeMul
        canvas.save()
        // use 整组变换（rot/mirror 绕组定位点）：先组后部件，部件自身动画在组空间内叠加
        if (el.useRot != 0f || el.useMirror) {
            if (el.useRot != 0f) canvas.rotate(el.useRot, el.pivX, el.pivY)
            if (el.useMirror) canvas.scale(-1f, 1f, el.pivX, el.pivY)
        }
        // fall 位移在组变换后的元素空间内叠加（与 spin/pulse 等组合；dir 任意向，仅 Lab 单端）
        if (fallDx != 0f || fallDy != 0f) canvas.translate(fallDx, fallDy)
        for (a in el.anims) {
            when (a.type) {
                "spin" -> {
                    val dir = if (a.reverse) -1f else 1f
                    // once+ease：一次性进度整形（back 允许越过 360° 再回弹落位）；线性走历史路径
                    val frac = if (a.once && a.ease != "linear") easeOnce(a.ease, animT(tMs, a), a.period * 1000f)
                    else animT(tMs, a) / 1000f / a.period
                    canvas.rotate(frac * 360f * dir + a.phase, el.x, el.y)
                }
                "orbit" -> {
                    val dir = if (a.reverse) -1f else 1f
                    // once+ease：整圆进度整形（钳 [0,1]——越过整圆等于回到起点，回弹无视觉意义）
                    val frac = if (a.once && a.ease != "linear") easeOnce(a.ease, animT(tMs, a), a.period * 1000f).coerceIn(0f, 1f)
                    else animT(tMs, a) / 1000f / a.period
                    val theta = (frac + a.phase / 360f) * 2.0 * Math.PI * dir
                    val ox = el.x + a.orbitR * Math.cos(theta).toFloat()
                    val oy = el.y + a.orbitR * Math.sin(theta).toFloat()
                    paint.color = ink(el, el.stroke)
                    paint.style = Paint.Style.FILL
                    paint.alpha = (255 * el.opacity * glowMul).toInt().coerceIn(0, 255)
                    paint.pathEffect = null
                    canvas.drawCircle(ox, oy, if (el.r > 0f) el.r else 2f, paint)
                    paint.alpha = (120 * el.opacity * glowMul).toInt().coerceIn(0, 255)
                    // ⚠️ 2026-10-20 修：轨迹环必须 STROKE——此前 style 仍是上面画点用的 FILL，
                    //   会画出一个半径=orbitR 的巨大实心圆盘盖住整个构图（手机/眼镜同源同病）。
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 0.6f
                    canvas.drawCircle(el.x, el.y, a.orbitR, paint)
                    canvas.restore()
                    return
                }
                    "pulse" -> if (!enumOff) alphaMul = 0.35f + 0.65f * animWave(tMs, a)
                    "fade" -> if (!enumOff) alphaMul = 0.2f + 0.8f * animWave(tMs, a)
            }
        }
        // image：hud_image 登记的主视觉图（contain 适配 w×h 框居中；spin/scale/glow/
        // 组变换经 canvas/geoScale/glowMul 天然生效；缓存 miss 画占位虚线框。与眼镜端同步）
        if (el.type == "image") {
            // rot 自转（2026-10-30；与眼镜端同步）：绕框中心旋转，mask/blend 随转；
            // 占位框（miss）同样旋转，与真图行为一致
            if (el.imgRot != 0f) canvas.rotate(el.imgRot, el.x, el.y)
            // 帧序列（2026-10-30）：按全局时间换帧（frameMs 每帧）；单帧 id 走原路径
            val frameId = el.frames?.let { fs ->
                val n = ((tMs / el.frameMs).toInt().mod(fs.size) + fs.size) % fs.size
                fs[n]
            } ?: el.imageId
            val bmp = frameId?.let { images[it] }
            paint.color = INK[2]
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            paint.pathEffect = null
            if (bmp == null) {
                paint.pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
                paint.alpha = (255 * el.opacity * dim).toInt().coerceIn(0, 255)
                // x,y = 框中心（2026-10-21 中心原点；占位框同语义）
                canvas.drawRect(
                    el.x - el.w / 2f, el.y - el.h / 2f, el.x + el.w / 2f, el.y + el.h / 2f, paint,
                )
                canvas.restore()
                return
            }
            val fit = minOf(el.w / bmp.width, el.h / bmp.height)
            val bw = bmp.width * fit * geoScale
            val bh = bmp.height * fit * geoScale
            val cx = el.x
            val cy = el.y
            paint.isFilterBitmap = true
            paint.alpha = (255 * el.opacity * alphaMul * glowMul * dim)
                .toInt().coerceIn(0, 255)
            // P1-3 mask=circle/round（2026-10-30 v2.4 加圆角矩形）：裁剪区直径/圆角含 geoScale ⇒
            // 随呼吸缩放；与眼镜端同步。占位框（bmp==null）仍是矩形虚线框，不做裁剪。
            val needClip = el.mask == "circle" || el.mask == "round"
            if (needClip) {
                canvas.save()
                if (el.mask == "circle") {
                    canvas.clipPath(
                        android.graphics.Path().apply {
                            addCircle(cx, cy, minOf(bw, bh) / 2f, android.graphics.Path.Direction.CW)
                        },
                    )
                } else {
                    // 圆角矩形蒙版：圆角取元素 radius，缺省 min(w,h)/8（模型不写也有观感）
                    val rr = if (el.radius > 0f) el.radius else minOf(bw, bh) / 8f
                    canvas.clipPath(
                        android.graphics.Path().apply {
                            addRoundRect(
                                android.graphics.RectF(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f),
                                rr, rr, android.graphics.Path.Direction.CW,
                            )
                        },
                    )
                }
            }
            // P1-3 blend：screen（叠印加亮）/ add（加色）/ multiply（乘算压暗）；
            // xfermode 画完必须复位——paint 跨元素复用，泄漏会污染后续所有元素
            val blendMode = when (el.blend) {
                "screen" -> android.graphics.PorterDuff.Mode.SCREEN
                "add" -> android.graphics.PorterDuff.Mode.ADD
                "multiply" -> android.graphics.PorterDuff.Mode.MULTIPLY
                else -> null
            }
            if (blendMode != null) {
                paint.xfermode = android.graphics.PorterDuffXfermode(blendMode)
            }
            canvas.drawBitmap(
                bmp, null,
                android.graphics.RectF(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f),
                paint,
            )
            paint.xfermode = null
            if (needClip) canvas.restore()
            canvas.restore()
            return
        }
        alphaMul *= glowMul * dim
        paint.color = ink(el, el.stroke)
        paint.alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
        paint.strokeWidth = el.width
        paint.pathEffect = if (flowOff >= 0f) {
            // dashFlow：蚂蚁线沿路径流动（DashPathEffect phase 负值 = 图案沿路径前进）
            DashPathEffect(floatArrayOf(el.dashOn, el.dashOff), -flowOff)
        } else if (el.dashOn > 0f && el.dashOff > 0f) {
            DashPathEffect(floatArrayOf(el.dashOn, el.dashOff), 0f)
        } else {
            null
        }
        paint.style = Paint.Style.STROKE
        // bind as=count：dot → 光点行（值/bindMax×容量；暗点画轨道，无数据全空）
        if (el.type == "dot" && el.bindAs == "count" && bindKey != null) {
            val v = HudDsl.HudBind.numeric(bindKey, data[bindKey])
            val count = if (v == null) 0 else ((v / el.bindMax.toDouble()) * el.maxDots).toInt().coerceIn(0, el.maxDots)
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
        // bind as=progress：line 按比例描绘（值/bindMax；从 (x,y) 画到值的比例处，无数据 0）
        // 轨道用一条静态 line 自己画（同 count 点阵模式）；与眼镜端同步
        if (el.type == "line" && el.bindAs == "progress" && bindKey != null) {
            val v = HudDsl.HudBind.numeric(bindKey, data[bindKey])
            val pct = ((v ?: 0.0) / el.bindMax.toDouble()).toFloat().coerceIn(0f, 1f)
            canvas.drawLine(el.x, el.y, el.x + (el.x2 - el.x) * pct, el.y + (el.y2 - el.y) * pct, paint)
            canvas.restore()
            return
        }
        // bind as=spark（2026-10-27）：line 历史趋势折线——(x,y)-(x2,y2) bbox 为趋势区，
        // 每秒采样当前值入环形缓冲（32 点 ≈ 半分钟），窗口内 min/max 归一化，旧左新右；
        // 缺数据 = NaN 缺口断线；<2 有效样本不画（轨道自己配静态 line，同 count/progress 惯例）。
        // 静态缩略图（sparkSample=false）不采样不绘制，避免一次性渲染污染缓冲；与眼镜端同步。
        if (el.type == "line" && el.bindAs == "spark" && bindKey != null) {
            val buf = sparkBufs.getOrPut(bindKey) { SparkBuf() }
            if (sparkSample) buf.sample(nowMs, HudDsl.HudBind.numeric(bindKey, data[bindKey]))
            var minV = Float.MAX_VALUE
            var maxV = -Float.MAX_VALUE
            var valid = 0
            buf.forEach { _, v ->
                if (!v.isNaN()) {
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                    valid++
                }
            }
            if (valid >= 2) {
                val range = (maxV - minV).coerceAtLeast(1e-6f)
                // bbox 中心锚定缩放（同 bar：geoScale 只缩放区域，不改折线归一化语义）
                val cx = (el.x + el.x2) / 2f
                val cy = (el.y + el.y2) / 2f
                val halfW = Math.abs(el.x2 - el.x) / 2f * geoScale
                val halfH = Math.abs(el.y2 - el.y) / 2f * geoScale
                val left = cx - halfW
                val right = cx + halfW
                val bottom = cy + halfH
                val zoneH = halfH * 2f
                val path = Path()
                var penDown = false
                val n = buf.size().coerceAtLeast(2)
                buf.forEach { i, v ->
                    if (v.isNaN()) {
                        penDown = false // 缺口：断线
                    } else {
                        val px = left + (right - left) * (i.toFloat() / (n - 1).coerceAtLeast(1))
                        val py = bottom - zoneH * ((v - minV) / range)
                        if (penDown) path.lineTo(px, py) else path.moveTo(px, py)
                        penDown = true
                    }
                }
                canvas.drawPath(path, paint)
            }
            canvas.restore()
            return
        }
        // bind as=sweep：arc 扫角由数据驱动（值/bindMax×360，无数据 0）
        val sweepOverride = if (el.bindAs == "sweep" && bindKey != null) {
            (HudDsl.HudBind.numeric(bindKey, data[bindKey]) ?: 0.0).toFloat() / el.bindMax * 360f
        } else {
            null
        }
        // grad 线性渐变（2026-10-30）：存在即启用填充（覆盖 fillInk 平涂，描边不变）。
        // dot 恒填充（drawShape 内强制 FILL），渐变直接上主 paint——走 fillPaint 层会被
        // 主 paint 的实心 dot 盖掉（⚠️ 与眼镜端 drawEl 同步）
        val hasGrad = el.gradFrom != -1
        val dotGrad = hasGrad && el.type == "dot"
        if (dotGrad) {
            paint.shader = gradShader(el, geoScale)
            paint.color = el.gradFrom
        }
        if ((hasGrad && !dotGrad) || el.fillInk >= 0) {
            val fillPaint = Paint(paint).apply {
                style = Paint.Style.FILL
                if (hasGrad && !dotGrad) {
                    // 渐变填充：shader 定色，不套墨档也不乘 0.55 平涂减淡——from/to 是作者
                    // 为填充显式选的颜色，与 fillInk 复用墨档体系的减淡逻辑不同源
                    shader = gradShader(el, geoScale)
                    color = el.gradFrom
                    alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
                } else {
                    color = ink(el, el.fillInk)
                    alpha = (255 * el.opacity * alphaMul * 0.55f).toInt().coerceIn(0, 255)
                }
                pathEffect = null
            }
            drawShape(canvas, fillPaint, el, sweepOverride, geoScale)
        }
        // glow 霓虹光晕（2026-11-19；与眼镜端 HudOverlayController.drawEl 同步）：主几何之前
        // 先画一遍低透明模糊同形（BlurMaskFilter 硬件加速 API 28+；不支持时静默无光晕）
        if (el.glow > 0f) {
            val halo = Paint(paint).apply {
                alpha = (paint.alpha * 0.32f).toInt().coerceIn(0, 255)
                shader = null
                pathEffect = null
                style = Paint.Style.STROKE
                maskFilter = BlurMaskFilter(el.glow.coerceIn(0f, 12f), BlurMaskFilter.Blur.NORMAL)
            }
            drawShape(canvas, halo, el, sweepOverride, geoScale)
        }
        drawShape(canvas, paint, el, sweepOverride, geoScale)
        // paint 跨元素复用：shader 用完即清，泄漏会污染后续所有元素（同 xfermode 惯例）
        if (dotGrad) paint.shader = null
        // bind as=bar：rect 比例填充条（值/bindMax；clip 到值比例，barFill 墨色；与眼镜端同步）
        if (el.type == "rect" && el.bindAs == "bar" && bindKey != null) {
            val v = HudDsl.HudBind.numeric(bindKey, data[bindKey])
            val pct = ((v ?: 0.0) / el.bindMax.toDouble()).toFloat().coerceIn(0f, 1f)
            val bw = el.w * geoScale
            val bh = el.h * geoScale
            val fillW = bw * pct
            if (fillW > 0.5f) {
                val left = el.x - bw / 2f
                val top = el.y - bh / 2f
                canvas.save()
                canvas.clipRect(left, top, left + fillW, top + bh)
                val barPaint = Paint(paint).apply {
                    style = Paint.Style.FILL
                    color = ink(el, el.barFill)
                    alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
                    pathEffect = null
                }
                if (el.radius > 0f) {
                    canvas.drawRoundRect(left, top, left + bw, top + bh, el.radius, el.radius, barPaint)
                } else {
                    canvas.drawRect(left, top, left + bw, top + bh, barPaint)
                }
                canvas.restore()
            }
        }
        canvas.restore()
    }

    private fun drawShape(canvas: Canvas, paint: Paint, el: HudDsl.El, sweepOverride: Float? = null, scale: Float = 1f) {
        when (el.type) {
            "circle", "dot" -> {
                if (el.type == "dot") paint.style = Paint.Style.FILL
                val sr = if (el.r > 0f) el.r else 2f
                if (el.type == "circle" && (el.rx > 0f || el.ry > 0f)) {
                    // 椭圆：rx/ry 缺一侧时回退 r
                    val rx = (if (el.rx > 0f) el.rx else sr) * scale
                    val ry = (if (el.ry > 0f) el.ry else sr) * scale
                    canvas.drawOval(el.x - rx, el.y - ry, el.x + rx, el.y + ry, paint)
                } else {
                    canvas.drawCircle(el.x, el.y, sr * scale, paint)
                }
            }
            "arc" -> canvas.drawArc(
                el.x - el.r, el.y - el.r, el.x + el.r, el.y + el.r,
                el.start - 90f, sweepOverride ?: el.sweep, false, paint,
            )
            "line" -> canvas.drawLine(el.x, el.y, el.x2, el.y2, paint)
            "rect" -> {
                // x,y = 框中心；尺寸乘 scale 绕矩形自身中心呼吸（2026-10-21 中心原点）
                val w = el.w * scale
                val h = el.h * scale
                val left = el.x - w / 2f
                val top = el.y - h / 2f
                if (el.radius > 0f) {
                    canvas.drawRoundRect(left, top, left + w, top + h, el.radius, el.radius, paint)
                } else {
                    canvas.drawRect(left, top, left + w, top + h, paint)
                }
            }
            "polygon" -> {
                val path = Path()
                val pts = el.pts
                if (pts != null && pts.size >= 6) {
                    // v2.1 任意顶点（2026-10-30）：pts = 相对定位点（x,y）的局部顶点对，
                    // scale 呼吸围绕定位点缩放（与正多边形 r 语义一致）；spin 经外层 canvas 变换照常生效
                    for (i in pts.indices step 2) {
                        val px = el.x + pts[i] * scale
                        val py = el.y + pts[i + 1] * scale
                        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                } else {
                    val seg = 2.0 * Math.PI / el.sides
                    val pr = el.r * scale
                    for (i in 0 until el.sides) {
                        val a = -Math.PI / 2 + seg * i
                        val px = el.x + pr * Math.cos(a).toFloat()
                        val py = el.y + pr * Math.sin(a).toFloat()
                        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                }
                canvas.drawPath(path, paint)
            }
            "path" -> canvas.drawPath(pathOf(el), paint)
            "brackets" -> {
                // 四角角标框：x,y = 框中心，w/h = 框大小，r = 臂长（2026-10-21 重写：
                // 旧实现 inset=el.x、固定在屏幕四角且忽略 w/h/y，模型写的框尺寸全被丢弃）
                val len = el.r
                val left = el.x - el.w / 2f
                val top = el.y - el.h / 2f
                val right = el.x + el.w / 2f
                val bottom = el.y + el.h / 2f
                val path = Path()
                path.moveTo(left, top + len); path.lineTo(left, top); path.lineTo(left + len, top)
                path.moveTo(right - len, top); path.lineTo(right, top); path.lineTo(right, top + len)
                path.moveTo(left, bottom - len); path.lineTo(left, bottom); path.lineTo(left + len, bottom)
                path.moveTo(right - len, bottom); path.lineTo(right, bottom); path.lineTo(right, bottom - len)
                canvas.drawPath(path, paint)
            }
            "ruler" -> {
                val path = Path()
                var i = 0
                while (i * el.step <= el.w) {
                    val tall = i % el.major == 0
                    val th = if (tall) 7f else 4f
                    // x,y = 刻度行中心：从 x-w/2 起向右排（2026-10-21 中心原点）
                    val tx = el.x - el.w / 2f + i * el.step
                    path.moveTo(tx, el.y)
                    path.lineTo(tx, el.y + th)
                    i++
                }
                canvas.drawPath(path, paint)
            }
        }
    }

    /**
     * grad 线性渐变 shader（2026-10-30；⚠️ 与眼镜端 gradShader 同源）：angle 绕元素包围盒
     * 定向——方向向量 = 屏幕数学角 (cos,sin)（y 向下）：90=上→下（缺省）、0=左→右、180=下→上。
     * 端点 = 包围盒中心 ± 半投影，渐变恰好铺满包围盒（CLAMP 补齐端点外区域）；包围盒随
     * scale 呼吸同步缩放（path 不参与 scale，与 drawShape 一致）。解析期已定型 ARGB，
     * 渲染期零解析——单绿硬件按亮度直接呈现（与 color 字段「写一次两端通用」同思路）。
     */
    private fun gradShader(el: HudDsl.El, scale: Float): LinearGradient {
        var left = el.x
        var top = el.y
        var right = el.x
        var bottom = el.y
        when (el.type) {
            "rect" -> {
                val hw = el.w * scale / 2f
                val hh = el.h * scale / 2f
                left = el.x - hw; right = el.x + hw; top = el.y - hh; bottom = el.y + hh
            }
            "circle", "dot" -> {
                // rx/ry 缺一侧回退 r（缺省 2f），与 drawShape 同式
                val sr = if (el.r > 0f) el.r else 2f
                val rx = (if (el.type == "circle" && el.rx > 0f) el.rx else sr) * scale
                val ry = (if (el.type == "circle" && el.ry > 0f) el.ry else sr) * scale
                left = el.x - rx; right = el.x + rx; top = el.y - ry; bottom = el.y + ry
            }
            "polygon" -> {
                val pts = el.pts
                if (pts != null && pts.size >= 6) {
                    // pts 模式：顶点已随定位点缩放，取实际包围盒；正多边形用外接方框（近似即可）
                    for (i in pts.indices step 2) {
                        left = minOf(left, el.x + pts[i] * scale)
                        right = maxOf(right, el.x + pts[i] * scale)
                        top = minOf(top, el.y + pts[i + 1] * scale)
                        bottom = maxOf(bottom, el.y + pts[i + 1] * scale)
                    }
                } else {
                    val pr = el.r * scale
                    left = el.x - pr; right = el.x + pr; top = el.y - pr; bottom = el.y + pr
                }
            }
            "path" -> {
                val b = RectF()
                pathOf(el).computeBounds(b, true)
                left = b.left; top = b.top; right = b.right; bottom = b.bottom
            }
        }
        val rad = Math.toRadians(el.gradAngle.toDouble())
        val dx = Math.cos(rad).toFloat()
        val dy = Math.sin(rad).toFloat()
        // 半投影 = bbox 在方向上的半跨距；钳 ≥0.5 防 r=0 退化（零长度渐变向量无意义）
        val half = (Math.abs((right - left) / 2f * dx) + Math.abs((bottom - top) / 2f * dy)).coerceAtLeast(0.5f)
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        return LinearGradient(
            cx - dx * half, cy - dy * half, cx + dx * half, cy + dy * half,
            el.gradFrom, el.gradTo, Shader.TileMode.CLAMP,
        )
    }

    /** 极简 SVG path → android Path（v1 仅绝对坐标 M/L/H/V/C/Q/Z，非法指令已在解析期拒绝） */
/**
         * 取 path 的 Path 对象（2026-12-04 性能修复）：命中 el.pathObj 懒构建缓存。
         * 未缓存或基准 dx/dy 变了（x/y 写了 expr）→ 重建并写回；语义与旧的逐次构建
         * 完全一致，只是把静态 path 的解析代价从「每帧」降为「一次」。
     */
    private fun pathOf(el: HudDsl.El): Path {
        val cached = el.pathObj
        if (cached != null && el.pathCdx == el.pathDx && el.pathCdy == el.pathDy) return cached
        val p = buildPath(el.pathData ?: "", el.pathDx, el.pathDy)
        el.pathObj = p
        el.pathCdx = el.pathDx
        el.pathCdy = el.pathDy
        return p
    }
    // ══PARSE-SYNC(buildpath)-BEGIN══
    private fun buildPath(d: String, dx: Float, dy: Float): Path {
        val path = Path()
        val tokens = TOKEN_REGEX.findAll(d).map { it.value }.toList()
        var i = 0
        var cmd = 'M'
        var lastX = 0f
        var lastY = 0f
        // 审计修 2026-10-26：参数不全的 d（如 "M 0 0 L 50"）原先在 onDraw 抛 AIOOBE；
        // nextF 越界改为置坏标志，放弃该条不完整指令并中止后续，返回已构建部分（与眼镜端同步）
        var bad = false
        fun nextF(): Float = if (i < tokens.size) tokens[i++].toFloat() else { bad = true; 0f }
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
                'M' -> { val x = nextF(); val y = nextF(); if (!bad) { lastX = x + dx; lastY = y + dy; path.moveTo(lastX, lastY) } }
                'L' -> { val x = nextF(); val y = nextF(); if (!bad) { lastX = x + dx; lastY = y + dy; path.lineTo(lastX, lastY) } }
                'H' -> { val x = nextF(); if (!bad) { lastX = x + dx; path.lineTo(lastX, lastY) } }
                'V' -> { val y = nextF(); if (!bad) { lastY = y + dy; path.lineTo(lastX, lastY) } }
                'C' -> {
                    val x1 = nextF(); val y1 = nextF()
                    val x2 = nextF(); val y2 = nextF()
                    val x = nextF(); val y = nextF()
                    if (!bad) { lastX = x + dx; lastY = y + dy; path.cubicTo(x1 + dx, y1 + dy, x2 + dx, y2 + dy, lastX, lastY) }
                }
                'Q' -> {
                    val x1 = nextF(); val y1 = nextF()
                    val x = nextF(); val y = nextF()
                    if (!bad) { lastX = x + dx; lastY = y + dy; path.quadTo(x1 + dx, y1 + dy, lastX, lastY) }
                }
                'A' -> {
                    // v2.1（2026-10-30）：SVG 椭圆弧端点式 A rx ry rot large-arc sweep x y，
                    // 全语义（rot 任意角度）；参数不足 bad 兜底与解析期校验双保险（与眼镜端同步）
                    val rx = nextF(); val ry = nextF(); val rot = nextF()
                    val laf = nextF(); val sf = nextF()
                    val x = nextF(); val y = nextF()
                    if (!bad) {
                        val sx = lastX; val sy = lastY // 弧起点 = 当前点（A 前的位置）
                        lastX = x + dx; lastY = y + dy
                        svgArcTo(path, sx, sy, lastX, lastY, rx, ry, rot, laf != 0f, sf != 0f)
                    }
                }
                else -> return path // 审计修：Z 后跟裸数值（解析期已拒绝，此为渲染期兜底），中止避免原地空转
            }
            if (bad) return path
        }
        return path
    }
    // ══PARSE-SYNC(buildpath)-END══

    /**
     * v2.1 SVG 椭圆弧（2026-10-30）：端点参数化 → 圆心参数化（W3C F.6.5 标准换算），
     * 再用 android arcTo 画轴对齐椭圆弧 + Matrix 旋回（arcTo 原生只支持 rot=0）。
     * ⚠️ 与眼镜端 HudOverlayController.svgArcTo 逐行同源，改必须双改。
     * 退化语义（SVG 规范）：rx/ry=0 → 直线；起终点重合 → 空段（什么都不画）。
     */
    // ══PARSE-SYNC(svgarc)-BEGIN══
    private fun svgArcTo(
        path: Path,
        x1: Float, y1: Float, x2: Float, y2: Float,
        rx0: Float, ry0: Float, rotDeg: Float,
        largeArc: Boolean, sweep: Boolean,
    ) {
        var rx = kotlin.math.abs(rx0)
        var ry = kotlin.math.abs(ry0)
        if (rx == 0f || ry == 0f || (x1 == x2 && y1 == y2)) {
            if (x1 != x2 || y1 != y2) path.lineTo(x2, y2)
            return
        }
        val phi = Math.toRadians(rotDeg.toDouble())
        val cos = Math.cos(phi).toFloat()
        val sin = Math.sin(phi).toFloat()
        // 端点差旋到椭圆本地系（rot=0 时 x1p/y1p 即端点差一半）
        val hx = (x1 - x2) / 2f
        val hy = (y1 - y2) / 2f
        val x1p = cos * hx + sin * hy
        val y1p = -sin * hx + cos * hy
        // 半径太小放大到恰好可达（SVG F.6.6）
        val lam = x1p * x1p / (rx * rx) + y1p * y1p / (ry * ry)
        if (lam > 1f) {
            val s = kotlin.math.sqrt(lam)
            rx *= s
            ry *= s
        }
        // 圆心（本地系 → 旋回画布系）；largeArc==sweep 时取负根（F.6.5.2）
        val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
        val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
        var co = if (num <= 0f || den == 0f) 0f else kotlin.math.sqrt(num / den)
        if (largeArc == sweep) co = -co
        val cxp = co * rx * y1p / ry
        val cyp = -co * ry * x1p / rx
        val cx = cos * cxp - sin * cyp + (x1 + x2) / 2f
        val cy = sin * cxp + cos * cyp + (y1 + y2) / 2f
        // 起止角（向量夹角，叉积定号；y 向下坐标系里正值 = 顺时针，与 SVG/arcTo 一致）
        fun ang(ux: Float, uy: Float, vx: Float, vy: Float): Float {
            val d = (ux * vx + uy * vy) / kotlin.math.sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy))
            var a = Math.acos(d.toDouble().coerceIn(-1.0, 1.0)).toFloat()
            if (ux * vy - uy * vx < 0f) a = -a
            return a
        }
        val us = (x1p - cxp) / rx
        val vs = (y1p - cyp) / ry
        val th1 = ang(1f, 0f, us, vs)
        var dth = ang(us, vs, -us, -vs)
        if (!sweep && dth > 0f) dth -= (2 * Math.PI).toFloat()
        if (sweep && dth < 0f) dth += (2 * Math.PI).toFloat()
        // arcTo 只画轴对齐椭圆 ⇒ 在「椭圆本地系」构造弧，再旋转 rot、平移 (cx,cy) 回画布
        val arc = Path()
        arc.arcTo(
            RectF(-rx, -ry, rx, ry),
            Math.toDegrees(th1.toDouble()).toFloat(),
            Math.toDegrees(dth.toDouble()).toFloat(),
        )
        val m = Matrix()
        m.postRotate(rotDeg)
        m.postTranslate(cx, cy)
        arc.transform(m)
        path.addPath(arc)
    }
    // ══PARSE-SYNC(svgarc)-END══

    private val TOKEN_REGEX = Regex("[AMLHVQCZamlhvcz]|-?\\d+(?:\\.\\d+)?")

    // ── 自定义字体（2026-10-30）：LRU 4 槽与眼镜端 hud_fonts 一致；loader 由宿主注入
    // （GlassHudToolProvider 初始化时挂 applicationContext 版实现），未注入/加载失败 = 回退默认
    private val fontCache = object : LinkedHashMap<String, android.graphics.Typeface>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, android.graphics.Typeface>): Boolean = size > 4
    }

    /** 自定义字体加载器（"font:名字" → hud_fonts/名字.ttf；宿主持 applicationContext 注入） */
    var customFontLoader: ((String) -> android.graphics.Typeface?)? = null

    private fun customTypeface(id: String): android.graphics.Typeface? = synchronized(fontCache) {
        fontCache[id] ?: customFontLoader?.invoke(id)?.also { fontCache[id] = it }
    }

    /** 正弦波 0..1；phaseDeg = 周期内相位偏移（0–360，错峰呼吸/旋转） */
    private fun wave(tMs: Float, periodSec: Float, phaseDeg: Float = 0f): Float {
        val phase = (tMs / 1000f / periodSec + phaseDeg / 360f) * 2.0 * Math.PI
        return (0.5 + 0.5 * Math.sin(phase)).toFloat()
    }

    /**
     * 动画有效时间（2026-10-26 时间编排；⚠️ 与眼镜端 HudOverlayController 同步）：
     *  - delay：起始延迟秒——延迟期内 te=0，元素停在首帧态（phase 相位不变，错峰语义保留）；
     *  - once：true 只播一个周期，te 钳到 period×1000 —— 冻结在终态（spin 停在末角、
     *    pulse 停在末相）。「开机序列：先展开再稳态」的最小实现。
     */
    private fun animT(tMs: Float, a: HudDsl.Anim): Float {
        var te = tMs - a.delay * 1000f
        if (te < 0f) te = 0f
        if (a.once && te > a.period * 1000f) te = a.period * 1000f
        // v4 loop（2026-12-04，仅 Lab 单端）：N 个周期后冻结（once 的泛化）——
        // spin/orbit 冻结在整圈落位（N×period 处 frac=N ≡ 起点 0°），pulse/fade 冻结回周期起点态
        if (a.loop > 0 && te > a.period * 1000f * a.loop) te = a.period * 1000f * a.loop
        return te
    }

    // ══PARSE-SYNC(ease)-BEGIN══
    /** 缓动曲线（2026-10-30；双端同段同源，改任一行双端同步）：u∈[0,1] → 0..1（back 越过 1 制造回弹） */
    private fun easeFn(name: String, u: Float): Float {
        val x = u.coerceIn(0f, 1f)
        return when (name) {
            "in" -> x * x
            "out" -> 1f - (1f - x) * (1f - x)
            "inout" -> if (x < 0.5f) 2f * x * x else 1f - 2f * (1f - x) * (1f - x)
            "back" -> {
                val c = 1.70158f
                val t = x - 1f
                1f + (c + 1f) * t * t * t + c * t * t
            }
            else -> x
        }
    }

    /** 呼吸波形整形（ease≠linear）：三角波折返 + 缓动，循环点速度为零无断裂；linear 走正弦（历史行为） */
    private fun easeWave(name: String, tMs: Float, periodSec: Float, phaseDeg: Float): Float {
        if (name == "linear") return wave(tMs, periodSec, phaseDeg)
        val p = ((tMs / 1000f / periodSec + phaseDeg / 360f) % 1f + 1f) % 1f
        val u = if (p < 0.5f) p * 2f else (1f - p) * 2f
        return easeFn(name, u).coerceIn(0f, 1f)
    }

    /** once 一次性进度整形：linear = 线性分数（历史行为）；其余 = 缓动分数（back 允许越过 1 回弹） */
    private fun easeOnce(name: String, teMs: Float, periodMs: Float): Float {
        val q = (teMs / periodMs).coerceIn(0f, 1f)
        return if (name == "linear") teMs / periodMs else easeFn(name, q)
    }
    // ══PARSE-SYNC(ease)-END══

    // ══PARSE-SYNC(arctext)-BEGIN══
    /**
     * 弧排文字（2026-10-30；双端同段同源，改任一行双端同步）：
     * radius>0 顶弧（字随弧外凸，字顶朝外）、<0 底弧（内凹，字顶朝圆心）；
     * 圆心 (cx,cy)，字符**基线**落在半径 |radius| 的圆上，整串关于正顶/正底居中、左→右阅读，
     * 逐字符测量 + 切向旋转。调用方保证文本单行（含 \n 回退横排）。
     */
    private fun drawArcText(
        canvas: Canvas,
        paint: Paint,
        text: String,
        cx: Float,
        cy: Float,
        radius: Float,
        charLimit: Int,
    ) {
        val top = radius > 0f
        val r = kotlin.math.abs(radius)
        val s = if (text.length > charLimit) text.substring(0, charLimit) else text
        val n = s.length
        if (n == 0) return
        val widths = FloatArray(n)
        var total = 0f
        for (i in 0 until n) {
            widths[i] = paint.measureText(s.substring(i, i + 1))
            total += widths[i]
        }
        // 每字符弧角 = 弦宽/半径（弧度近似）；起角让整串关于正顶（top）/正底（!top）居中
        var ang = if (top) -Math.PI / 2 - total / (2 * r) else Math.PI / 2 + total / (2 * r)
        for (i in 0 until n) {
            val half = widths[i] / (2 * r)
            val mid = if (top) ang + half else ang - half
            val px = cx + r * Math.cos(mid).toFloat()
            val py = cy + r * Math.sin(mid).toFloat()
            val rot = Math.toDegrees(mid) + if (top) 90.0 else -90.0
            canvas.save()
            canvas.rotate(rot.toFloat(), px, py)
            canvas.drawText(s.substring(i, i + 1), px - widths[i] / 2f, py, paint)
            canvas.restore()
            ang += if (top) half * 2f else -half * 2f
        }
    }
    // ══PARSE-SYNC(arctext)-END══

    /** anim 波形统一入口（⚠️ 与眼镜端 drawEl 同步）：linear 兼容正弦；ease 三角整形；once+ease 一次性渐变 */
    private fun animWave(tMs: Float, a: HudDsl.Anim): Float = when {
        a.once && a.ease != "linear" -> easeOnce(a.ease, animT(tMs, a), a.period * 1000f)
        a.ease != "linear" -> easeWave(a.ease, animT(tMs, a), a.period, a.phase)
        else -> wave(animT(tMs, a), a.period, a.phase)
    }

    // ── v2 expr 求值挂钩（⚠️ 与 RokidLink HudOverlayController 同步）──

    /** 元素全字段拷贝（applyExpr / applyOffset 共用的副本基底；与眼镜端 copyEl 同步） */
    private fun copyEl(el: HudDsl.El): HudDsl.El {
        val c = HudDsl.El()
        c.type = el.type
        c.x = el.x; c.y = el.y; c.x2 = el.x2; c.y2 = el.y2
        c.r = el.r; c.rx = el.rx; c.ry = el.ry; c.w = el.w; c.h = el.h
        c.radius = el.radius; c.start = el.start; c.sweep = el.sweep
        c.sides = el.sides; c.pts = el.pts; c.pathData = el.pathData; c.pathDx = el.pathDx; c.pathDy = el.pathDy
        // path 缓存随副本共享（Path 只读；expr 改 dx/dy 时 pathOf 检测并重建）
        c.pathObj = el.pathObj; c.pathCdx = el.pathCdx; c.pathCdy = el.pathCdy
        c.stroke = el.stroke; c.fillInk = el.fillInk; c.width = el.width
        c.opacity = el.opacity; c.dashOn = el.dashOn; c.dashOff = el.dashOff
        c.step = el.step; c.major = el.major; c.interval = el.interval
        c.anims = el.anims; c.text = el.text; c.size = el.size; c.align = el.align
        c.bindKey = el.bindKey; c.bindAs = el.bindAs; c.maxDots = el.maxDots; c.bindOn = el.bindOn
        c.bindOnKey = el.bindOnKey; c.bindOnOp = el.bindOnOp; c.bindOnVal = el.bindOnVal; c.bindOnCmp = el.bindOnCmp
        c.barFill = el.barFill; c.bindMax = el.bindMax; c.bindFormat = el.bindFormat; c.bindFadeMs = el.bindFadeMs
        c.color = el.color; c.hollow = el.hollow; c.gradFrom = el.gradFrom; c.gradTo = el.gradTo; c.gradAngle = el.gradAngle
        c.bindAxis = el.bindAxis; c.bindKey2 = el.bindKey2; c.bindAmp = el.bindAmp
        c.imageId = el.imageId; c.useRot = el.useRot; c.useMirror = el.useMirror
        c.mask = el.mask; c.blend = el.blend
        c.imgRot = el.imgRot; c.arcR = el.arcR; c.frames = el.frames; c.frameMs = el.frameMs
        c.pivX = el.pivX; c.pivY = el.pivY; c.zoneW = el.zoneW; c.zoneH = el.zoneH; c.dirDown = el.dirDown
        c.mw = el.mw
        c.font = el.font; c.tplLits = el.tplLits; c.tplNodes = el.tplNodes
        c.zoneCx = el.zoneCx; c.zoneCy = el.zoneCy
        // v4 实验（2026-12-04，仅 Lab 单端）：组上下文 + 时间窗随副本走（expr/offset 路径不丢）
        c.grpAnims = el.grpAnims; c.grpPivX = el.grpPivX; c.grpPivY = el.grpPivY
        c.grpRot = el.grpRot; c.grpScale = el.grpScale; c.grpMirror = el.grpMirror
        c.winStart = el.winStart; c.winEnd = el.winEnd
        return c
    }

    /**
     * as=offset 数据位移（2026-10-26 IMU 眼动/视差；与眼镜端 applyOffset 同步）：
     * key → 主轴（按 bindAxis，默认 x）、key2 → 另一轴；数值经 offsetPx 钳 ±|amp|。
     * 缺数据的轴零位移（手机预览无 head 键 = 元素停在原位，语义与空态一致）；
     * 两轴全零或非 offset 直接返回原对象（零分配，不破坏无 expr 元素的直画路径）。
     */
    private fun applyOffset(base: HudDsl.El, src: HudDsl.El, data: Map<String, String>): HudDsl.El {
        if (src.bindAs != "offset" || src.bindAmp == 0f) return base
        fun disp(key: String?): Float {
            if (key == null) return 0f
            val v = HudDsl.HudBind.numeric(key, data[key])?.toFloat() ?: return 0f
            return HudDsl.HudBind.offsetPx(v, src.bindMax, src.bindAmp)
        }
        val dMain = disp(src.bindKey)
        val d2 = disp(src.bindKey2)
        if (dMain == 0f && d2 == 0f) return base
        val c = copyEl(base)
        val mainX = src.bindAxis != "y"
        if (mainX) {
            c.x += dMain; c.x2 += dMain; c.pathDx += dMain
            c.y += d2; c.y2 += d2; c.pathDy += d2
        } else {
            c.y += dMain; c.y2 += dMain; c.pathDy += dMain
            c.x += d2; c.x2 += d2; c.pathDx += d2
        }
        return c
    }

    /**
     * content 插值求值（2026-10-30 v2.4 字符串域 expr）：字面量段与表达式段交替拼接。
     * env 与 applyExpr 同构（t/i/zone/screen/v），v = 绑定键数值化——插值也能随数据变。
     * 结果按 MAX_TEXT_CHARS 截断（运行时长度解析期不可知，与 bind.format 同规则）。
     * ⚠️ 与眼镜端 HudOverlayController.evalTpl 同源逐行一致。
     */
    private fun evalTpl(
        el: HudDsl.El,
        nodes: List<HudExpr.Node?>,
        tMs: Float,
        idx: Int,
        data: Map<String, String>,
    ): String {
        val lits = el.tplLits ?: return el.text ?: "--"
        val env = floatArrayOf(
            tMs / 1000f, idx.toFloat(), el.zoneW, el.zoneH,
            HudDsl.SCREEN_W.toFloat(), HudDsl.SCREEN_H.toFloat(),
            el.bindKey?.let { HudDsl.HudBind.numeric(it, data[it])?.toFloat() } ?: 0f,
        )
        val sb = StringBuilder()
        for (k in nodes.indices) {
            sb.append(lits[k])
            nodes[k]?.let { sb.append(HudExpr.fmt(HudExpr.eval(it, env))) }
        }
        sb.append(lits.last())
        return if (sb.length > HudDsl.MAX_TEXT_CHARS) sb.substring(0, HudDsl.MAX_TEXT_CHARS) else sb.toString()
    }

    /**
     * expr 属性逐帧求值，产出元素副本（不改解析结果本体：静态缩略图/逐帧预览共用同一 Scene）。
     * env：t 播放秒 / i 元素序号 / w,h 元素 zone 宽高 / sw,sh 屏宽高。
     */
    private fun applyExpr(el: HudDsl.El, tMs: Float, idx: Int, data: Map<String, String>): HudDsl.El {
        val c = copyEl(el)
        val env = floatArrayOf(
            tMs / 1000f, idx.toFloat(), el.zoneW, el.zoneH,
            HudDsl.SCREEN_W.toFloat(), HudDsl.SCREEN_H.toFloat(),
            // v = 当前元素 bind 键数值化（2026-10-30；本地时钟键 numeric 现取、无绑定/非数值 = 0；与眼镜端同步）
            el.bindKey?.let { HudDsl.HudBind.numeric(it, data[it])?.toFloat() } ?: 0f,
        )
        for ((k, node) in el.exprs) {
            val v = clampExprAttr(k, HudExpr.eval(node, env))
            when (k) {
                // x/y/x2/y2 的 expr 结果 = 相对区域中心的偏移（与静态 x/y 同语义），
                // 加回 base 得到画布绝对坐标（2026-10-21 中心原点翻转，双端同步）
                "x" -> c.x = el.zoneCx + v
                "y" -> c.y = el.zoneCy + v
                "x2" -> c.x2 = el.zoneCx + v
                "y2" -> c.y2 = el.zoneCy + v
                "r" -> c.r = v
                "rx" -> c.rx = v
                "ry" -> c.ry = v
                "w" -> c.w = v
                "h" -> c.h = v
                "opacity" -> c.opacity = v
                "size" -> c.size = v
                "start" -> c.start = v
                "sweep" -> c.sweep = v
                // stroke（2026-10-26）：墨色档随帧求值（闪烁/信号渐变/故障抖亮）——
                // 求值结果四舍五入钳 0..3 写回 Int（INK 下标；双端同步）
                "stroke" -> c.stroke = Math.round(v).coerceIn(0, 3)
            }
        }
        return c
    }

    /** 求值结果钳制：x/y 轴为「相对区域中心的偏移」[-320,320]/[-400,400]（加回 base 后即画布坐标）、
     * 尺寸 [0,690]、opacity [0,1]、size [8,48]（docs §2；2026-10-21 随中心原点翻转调整 x/y 量纲） */
    private fun clampExprAttr(k: String, v: Float): Float {
        // 审计修 2026-10-26：coerceIn 对 NaN 放行（任何比较为 false 原样返回），出口补 isFinite 判
        if (!v.isFinite()) return 0f
        return when (k) {
            "x", "x2" -> v.coerceIn(-320f, 320f)
            "y", "y2" -> v.coerceIn(-400f, 400f)
            "r", "rx", "ry", "w", "h" -> v.coerceIn(0f, 690f)
            "opacity" -> v.coerceIn(0f, 1f)
            "size" -> v.coerceIn(8f, 48f)
            "start" -> v.coerceIn(-360f, 720f)
            // stroke：先钳 0..3，应用侧再四舍五入取整（双端同步）
            "stroke" -> v.coerceIn(0f, 3f)
            else -> v.coerceIn(0f, 360f) // sweep
        }
    }
}
