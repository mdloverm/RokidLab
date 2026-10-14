package com.rokidlab.rokidlink

import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.rokid.cxr.Caps

/**
 * 「过程时间线」眼镜端渲染器（v4.7；2026-10-14 三版重设计后采用**方案 A · 单步聚焦条**，
 * 并按用户实拍反馈定位为**贴底窄条小卡**）。
 *
 * 手机侧把「过程」汇聚点的每个 AgentStep 转成紧凑帧经
 * [AiChannel.TOPIC_PROCESS_STEP] 下行，本控制器在眼镜端渲染成**贴底小卡**：
 *  - **只演当前一步**（不堆历史）：状态圆点 + label（13sp 亮）+ detail（11sp 暗）
 *    两级文字，一步一推，完成即被下一步取代；
 *  - 状态用**圆点**（用户 2026-10-14 选定）：RUNNING 实心亮圆 /
 *    AWAITING_CONFIRM 亮圆环（全场最高优先级）/ OK 实心暗圆 / 失败取消暗圆环；
 *  - 卡片带 1.5dp 亮绿描边 + 12dp 圆角纯黑底（无边框/无底在单绿屏上＝一坨浮字）；
 *  - 顶部三个流动小圆点＝不确定进度（手机侧不下发总数，不编造百分比；
 *    done 帧到达时三点全亮＝本轮结束，3s 后收起）；
 *  - AWAITING_CONFIRM 时卡片变暗绿底，detail 换完整参数 +
 *    「[点头]允许 [摇头]取消」—— 点头之前先看见自己要批什么。
 *  - 标题与手机端过程卡片**同源**：手机侧 labelOf 取 phone-app 的
 *    `R.string.chat_trace_*`（同一资源），PLAN 步骤两端都不显示。
 *
 * ## 与既有悬浮层的关系（单槽位问题的一期处置）
 * 复用歌词/图片/工具确认同一套 `SYSTEM_ALERT_WINDOW` 授权与 overlay 机制，
 * 但**独立窗口实例**：44% 屏宽、贴底放在官方对话页底部提示行
 * （「滑动翻页 / 双击退出」那一行、"⋯" 按钮左侧，Gravity.LEFT|BOTTOM，
 * y=12dp 让开系统状态栏）—— 用户 2026-10-14 实拍指定，不占屏幕中央。
 * ⚠️ 图片层（居中）与图表全屏查看器仍可能视觉重叠 —— 统一 overlay 调度
 * （优先级+队列）是已知待办，本期不做。
 *
 * ## 容量与状态
 * 只有「当前一步」一个视图，无淘汰逻辑；同 key 帧原地更新（RUNNING→OK），
 * 换 key 即换步骤。本地 stepCount 仅用于日志，不上屏（不编造总数）。
 */
internal class ProcessTimelineController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 轮次结束到自动收起的延迟：让用户看清最终态，又不长期占屏 */
        private const val COLLAPSE_DELAY_MS = 3_000L
        /** 流动进度点的循环周期（ms） */
        private const val TICK_MS = 420L
        /** 不确定进度的圆点个数 */
        private const val PROGRESS_DOTS = 3

        // 单绿屏配色：绿字黑底（与歌词/确认层同一授权体系与视觉语言）。
        // ⚠️ 2026-10-14 实拍教训：底**必须不透明**——半透明会把官方对话正文透印上来。
        private const val COLOR_TEXT = 0xFF46FF86.toInt()
        private const val COLOR_DIM = 0xFF9FE8B8.toInt()
        /** 面板底：纯黑不透明 */
        private const val COLOR_BG = 0xFF000000.toInt()
        /** 确认态面板底：暗绿 */
        private const val COLOR_AWAIT_BG = 0xFF14401F.toInt()
        private const val COLOR_TRACK = 0xFF14301D.toInt()
        private const val COLOR_TRANSPARENT = 0x00000000
        /**
         * 面板左边距（dp）：用户 2026-10-14 要求贴到官方对话页底部提示行
         * （「滑动翻页 / 双击退出」那一行）的中间左侧、"⋯" 按钮左边
         */
        private const val PANEL_X_DP = 10f
        /**
         * 面板宽度占屏宽比例：在上版基础上再缩小（用户 2026-10-14 要求）。
         *
         * ⚠️ 宽度**只按屏宽像素比例**算。2026-10-14 实测教训：旧写法
         * `coerceAtLeast(dp(200f))` 在密度 240 的眼镜上等于 400px，「半屏卡」
         * 实际占了 83% 屏宽 —— 这就是用户看到的"占全屏、太丑"。
         */
        private const val PANEL_WIDTH_RATIO = 0.44f
        /** 面板宽度像素下限（防极端小屏；480px 宽眼镜上不会触发） */
        private const val PANEL_WIDTH_MIN_PX = 160
        /** 面板底边距（dp）：坐在底部提示行上、系统状态栏（时间/电量）之上 */
        private const val PANEL_Y_DP = 12f
        /** 面板圆角（dp） */
        private const val PANEL_RADIUS_DP = 12f
        /** 面板描边（dp）：单绿屏上 1dp 几乎不可见（2026-10-14 实拍教训），1.5dp 起 */
        private const val PANEL_STROKE_DP = 1.5f
        /** 主状态圆点直径（dp） */
        private const val STATUS_DOT_DP = 9f
        /** 流动进度点直径（dp） */
        private const val PROGRESS_DOT_DP = 3f
        /** label 字号（sp）：用户反馈 15sp 太大 */
        private const val LABEL_SP = 13f
        /** detail 字号（sp） */
        private const val DETAIL_SP = 11f
        /**
         * detail 眼镜端二次截断（字符）：url 等无空格长 token 按字符断行极丑，提前截。
         * 窄卡（44% 屏宽）文字区 ≈7 个汉字/行：普通 detail 截 16（约两行）；
         * 确认态参数是点头前的决策依据，允许换行多显示，单独放宽到 24。
         */
        private const val MAX_DETAIL_COLS = 16
        private const val MAX_DETAIL_COLS_CONFIRM = 24
    }

    private var box: View? = null
    private var progressRow: LinearLayout? = null
    private var statusDot: View? = null
    private var textView: TextView? = null
    private var wm: WindowManager? = null

    /** 当前展示的步骤 key（同 key 原地更新；null = 面板未建/已收起） */
    private var currentKey: String? = null
    /** 本轮已见的不同步骤数（仅日志用，不上屏——不编造总数） */
    private var stepCount = 0
    /** 本轮是否已收到 done 帧（三点全亮后不再流动） */
    private var finished = false
    /** 流动进度点相位 */
    private var dotPhase = 0
    private val tickRunnable = Runnable { advanceDots() }

    private val collapseRunnable = Runnable { hide() }
    private val density = service.resources.displayMetrics.density

    // ──────────────────────────────────────────────
    //  下行入口（CxrBridgeCoordinator 订阅回调，binder 线程）
    // ──────────────────────────────────────────────

    /** 一条过程步骤：解码 → 主线程展示。非法载荷整体丢弃（不猜字段）。 */
    fun handleStep(args: Caps?) {
        val frame = AiChannel.decodeProcessStep(capsToStrings(args)) ?: run {
            Log.w(TAG, "process_step: rejected invalid payload (size=${args?.size()})")
            return
        }
        core.mainHandler.post { showStep(frame) }
    }

    /** 轮次结束：进度点全亮 + 延迟收起。 */
    fun handleDone(args: Caps?) {
        val failed = AiChannel.decodeProcessDone(capsToStrings(args)) ?: run {
            Log.w(TAG, "process_done: rejected invalid payload (size=${args?.size()})")
            return
        }
        core.mainHandler.post { markDone(failed) }
    }

    /** 服务销毁：停流动动画、撤收起任务并移除面板。 */
    fun release() {
        core.mainHandler.removeCallbacks(tickRunnable)
        core.mainHandler.removeCallbacks(collapseRunnable)
        core.mainHandler.post { hide() }
    }

    // ──────────────────────────────────────────────
    //  渲染
    // ──────────────────────────────────────────────

    private fun showStep(frame: AiChannel.ProcessStepFrame) {
        if (box == null && !ensurePanel()) return
        core.mainHandler.removeCallbacks(collapseRunnable)

        if (frame.key != currentKey) {
            currentKey = frame.key
            stepCount++
            Log.i(TAG, "process step #$stepCount: ${frame.key} state=${frame.state}")
        }
        finished = false

        // 面板轮廓：确认态最高优先级（暗绿底 + 亮描边），其余纯黑
        box?.background = panelBackground(frame.state == "AWAITING_CONFIRM")
        statusDot?.background = dotDrawable(frame.state)
        textView?.text = bodyText(frame)

        core.mainHandler.removeCallbacks(tickRunnable)
        dotPhase = 0
        paintProgressDots()
        core.mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    private fun markDone(failed: Boolean) {
        if (box == null) return
        finished = true
        core.mainHandler.removeCallbacks(tickRunnable)
        // 三点全亮＝本轮结束（done 帧不带 label，不编造"共 N 步"——stepCount 仅日志）
        for (i in 0 until PROGRESS_DOTS) {
            (progressRow?.getChildAt(i) as? View)?.background = dotDrawableRaw(
                solid = true,
                color = if (failed) COLOR_DIM else COLOR_TEXT,
                sizeDp = PROGRESS_DOT_DP,
            )
        }
        core.mainHandler.postDelayed(collapseRunnable, COLLAPSE_DELAY_MS)
        Log.i(TAG, "process timeline: done (failed=$failed, steps=$stepCount), collapse in ${COLLAPSE_DELAY_MS}ms")
    }

    /** 不确定进度：三个小圆点依次点亮（循环）。 */
    private fun advanceDots() {
        if (finished) return
        dotPhase = (dotPhase + 1) % PROGRESS_DOTS
        paintProgressDots()
        core.mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    private fun paintProgressDots() {
        for (i in 0 until PROGRESS_DOTS) {
            val on = i == dotPhase
            (progressRow?.getChildAt(i) as? View)?.background = dotDrawableRaw(
                solid = true,
                color = if (on) COLOR_TEXT else COLOR_TRACK,
                sizeDp = PROGRESS_DOT_DP,
            )
        }
    }

    /**
     * 文字内容：label（亮 13sp）+ detail（暗 11sp，缩进两格，截断防 url 硬断行）+ 确认提示行。
     * 两级颜色与字号都用 Spannable 分段设——单色单字号 TextView 做不出层级。
     */
    private fun bodyText(f: AiChannel.ProcessStepFrame): CharSequence {
        val label = f.label.ifEmpty { "处理中" }
        val ss = SpannableStringBuilder(label)
        ss.setSpan(ForegroundColorSpan(COLOR_TEXT), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(AbsoluteSizeSpan(LABEL_SP.toInt(), true), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (f.detail.isNotEmpty()) {
            val limit = if (f.state == "AWAITING_CONFIRM") MAX_DETAIL_COLS_CONFIRM else MAX_DETAIL_COLS
            val detail = "\n  " + f.detail.take(limit)
            val start = ss.length
            ss.append(detail)
            ss.setSpan(ForegroundColorSpan(COLOR_DIM), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (f.state == "AWAITING_CONFIRM") {
            val hint = "\n  [点头]允许  [摇头]取消"
            val start = ss.length
            ss.append(hint)
            ss.setSpan(ForegroundColorSpan(COLOR_DIM), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ss
    }

    // ──────────────────────────────────────────────
    //  视图构建
    // ──────────────────────────────────────────────

    /**
     * 主状态圆点（用户选定：圆点代替字形）。
     * - RUNNING：实心亮圆；
     * - AWAITING_CONFIRM：亮圆环（空心）——全场最高优先级；
     * - OK：实心暗圆（已完成退场）；
     * - FAILED / CANCELLED：暗圆环。
     */
    private fun dotDrawable(state: String): GradientDrawable {
        val (solid, color) = when (state) {
            "RUNNING" -> true to COLOR_TEXT
            "AWAITING_CONFIRM" -> false to COLOR_TEXT
            "OK" -> true to COLOR_DIM
            else -> false to COLOR_DIM
        }
        return dotDrawableRaw(solid, color, STATUS_DOT_DP)
    }

    private fun dotDrawableRaw(solid: Boolean, color: Int, sizeDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (solid) {
                setColor(color)
            } else {
                setColor(COLOR_TRANSPARENT)
                setStroke(dp(2f).toInt(), color)
            }
            setSize(dp(sizeDp).toInt(), dp(sizeDp).toInt())
        }

    /** 面板底：确认态暗绿，其余纯黑；统一 12dp 圆角 + 1.5dp 亮绿描边（边框不能少）。 */
    private fun panelBackground(await: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(PANEL_RADIUS_DP)
        setColor(if (await) COLOR_AWAIT_BG else COLOR_BG)
        setStroke(dp(PANEL_STROKE_DP).toInt(), COLOR_TEXT)
    }

    private fun dp(v: Float): Float = v * density

    /**
     * 建面板（首次步骤到达时）。授权自检与 GlassesOverlayController 同一模式：
     * `TYPE_APPLICATION_OVERLAY` 必须先授予 `SYSTEM_ALERT_WINDOW`（手机端经
     * ADB appops 下发），失败**高声告警**而非静默 —— 历史教训是未授权时
     * addView 被 runCatching 吞掉，表现为「过程不显示但日志无错」。
     */
    private fun ensurePanel(): Boolean {
        val ok = runCatching { android.provider.Settings.canDrawOverlays(service) }.getOrDefault(false)
        if (!ok) {
            Log.e(TAG, "process timeline overlay NOT available: SYSTEM_ALERT_WINDOW not granted " +
                "to ${service.packageName} (手机端应经 adb appops set " +
                "${service.packageName} android:system_alert_window allow)")
            return false
        }
        val wmSafe = wm ?: (service.getSystemService(android.content.Context.WINDOW_SERVICE) as? WindowManager)
            ?.also { wm = it } ?: return false

        val progress = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            repeat(PROGRESS_DOTS) {
                addView(View(service).apply {
                    background = dotDrawableRaw(solid = true, color = COLOR_TRACK, sizeDp = PROGRESS_DOT_DP)
                    layoutParams = LinearLayout.LayoutParams(
                        dp(PROGRESS_DOT_DP).toInt(),
                        dp(PROGRESS_DOT_DP).toInt(),
                    ).apply { marginEnd = dp(5f).toInt() }
                })
            }
        }
        val dot = View(service).apply {
            background = dotDrawableRaw(solid = true, color = COLOR_TEXT, sizeDp = STATUS_DOT_DP)
            layoutParams = LinearLayout.LayoutParams(
                dp(STATUS_DOT_DP).toInt(),
                dp(STATUS_DOT_DP).toInt(),
            )
        }
        val text = TextView(service).apply {
            textSize = LABEL_SP
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_TEXT)
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(10f).toInt() }
        }
        val mainRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7f).toInt(), 0, 0)
            addView(dot)
            addView(text)
        }
        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground(false)
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(9f).toInt())
            addView(progress)
            addView(mainRow)
        }
        // 44% 屏宽、贴底放在官方对话页底部提示行（「滑动翻页 / 双击退出」那一行、
        // "⋯" 按钮左侧）：Gravity.BOTTOM 时 y 为距屏幕底边的偏移，坐在系统状态栏之上
        val screenW = service.resources.displayMetrics.widthPixels
        val params = WindowManager.LayoutParams(
            (screenW * PANEL_WIDTH_RATIO).toInt().coerceAtLeast(PANEL_WIDTH_MIN_PX),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.LEFT or Gravity.BOTTOM
            x = dp(PANEL_X_DP).toInt()
            y = dp(PANEL_Y_DP).toInt()
        }
        val added = runCatching { wmSafe.addView(panel, params) }
        added.onFailure { Log.e(TAG, "addView(process timeline) failed", it) }
        if (added.isFailure) return false
        box = panel
        progressRow = progress
        statusDot = dot
        textView = text
        Log.i(TAG, "process timeline panel created")
        return true
    }

    private fun hide() {
        core.mainHandler.removeCallbacks(tickRunnable)
        box?.let { panel -> runCatching { wm?.removeView(panel) } }
        box = null
        progressRow = null
        statusDot = null
        textView = null
        currentKey = null
        stepCount = 0
        finished = false
        dotPhase = 0
        Log.i(TAG, "process timeline panel hidden")
    }
}
