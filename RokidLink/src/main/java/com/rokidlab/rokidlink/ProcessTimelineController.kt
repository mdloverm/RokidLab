package com.rokidlab.rokidlink

import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.rokid.cxr.Caps

/**
 * 「过程时间线」眼镜端渲染器（v4.7；2026-10-14 用户实拍反馈后定位为
 * **贴底步点轨小卡**）。
 *
 * 手机侧把「过程」汇聚点（[com.rokidlab.phone.glasses.GlassesProcessBridge]）的每个
 * AgentStep 转成紧凑帧经 [AiChannel.TOPIC_PROCESS_STEP] 下行，本控制器渲染成
 * **贴在官方对话页底部功能行上方的小卡**：
 *  - **步点轨**：本轮每个不同步骤一个圆点（完成的暗、当前的亮且呼吸脉冲、
 *    失败的暗圆环），与手机端过程卡片**同源等量**——手机端 6 步这里就是 6 个点，
 *    不再「只演当前一步」让人以为步骤丢了；
 *  - **当前步 label**（12sp 亮）+ detail（10sp 暗，截断防 url 硬断行）；
 *  - **确认态**：面板变暗绿底，label 下展开完整参数 +「[点头]允许  [摇头]取消」
 *    —— 点头之前先看见自己要批什么；
 *  - 标题与手机端过程卡片**同源**：手机侧 labelOf 取 phone-app 的
 *    `R.string.chat_trace_*`（同一资源），PLAN 步骤两端都不显示。
 *
 * ## 位置（用户 2026-10-14 实拍指定）
 * 坐在官方对话页底部功能行（「滑动翻页 / 双击退出」，uiautomator 实测
 * `bounds=[16,471][141,490]`，屏高 640）**上方** 6px；左对齐距左 10dp。
 * ⚠️ 曾错放屏幕左下角（贴系统状态栏）——那不是用户要的位置。
 *
 * ## 与既有悬浮层的关系（单槽位问题的一期处置）
 * 复用歌词/图片/工具确认同一套 `SYSTEM_ALERT_WINDOW` 授权与 overlay 机制，
 * 但**独立窗口实例**。⚠️ 图片层（居中）与图表全屏查看器仍可能视觉重叠 ——
 * 统一 overlay 调度（优先级+队列）是已知待办，本期不做。
 *
 * ## 容量与状态
 * 同 key 帧原地更新（RUNNING→OK），换 key 追加一个步点；步点超过
 * [MAX_TRACK_DOTS] 淘汰最旧（早期步骤在手机端可回看）。本地 stepCount
 * 仅日志用，不上屏（不编造总数）。
 */
internal class ProcessTimelineController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 轮次结束到自动收起的延迟：让用户看清最终态，又不长期占屏 */
        private const val COLLAPSE_DELAY_MS = 3_000L
        /** 当前步圆点呼吸脉冲周期（ms） */
        private const val PULSE_MS = 480L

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

        /** 步点轨最多显示几个点：超出淘汰最旧 */
        private const val MAX_TRACK_DOTS = 12
        /** 步点直径（dp） */
        private const val TRACK_DOT_DP = 8f
        /** 步点间距（dp） */
        private const val TRACK_DOT_GAP_DP = 4f
        /** 主状态圆点直径（dp） */
        private const val STATUS_DOT_DP = 8f
        /**
         * 面板宽度占屏宽比例：用户三次要求缩小（0.5 → 0.44 → 0.36）。
         *
         * ⚠️ 宽度**只按屏宽像素比例**算。2026-10-14 实测教训：旧写法
         * `coerceAtLeast(dp(200f))` 在密度 240 的眼镜上等于 400px，「半屏卡」
         * 实际占了 83% 屏宽 —— 这就是用户看到的"占全屏、太丑"。
         */
        private const val PANEL_WIDTH_RATIO = 0.36f
        /** 面板宽度像素下限（防极端小屏；480px 宽眼镜上不会触发） */
        private const val PANEL_WIDTH_MIN_PX = 140
        /**
         * 官方对话页底部功能行（「滑动翻页 / 双击退出」）顶边实测 px：
         * uiautomator dump 2026-10-14 实测 bounds=[16,471][141,490]（屏高 640）。
         * 卡片坐在该行上方 —— 用户指定位置。
         */
        private const val PROMPT_ROW_TOP_PX = 471
        /** 卡片底边与功能行顶边的间距（px） */
        private const val PROMPT_ROW_GAP_PX = 6
        /** 面板左边距（dp） */
        private const val PANEL_X_DP = 10f
        /** 面板圆角（dp） */
        private const val PANEL_RADIUS_DP = 10f
        /** 面板描边（dp）：单绿屏上 1dp 几乎不可见（2026-10-14 实拍教训），1.5dp 起 */
        private const val PANEL_STROKE_DP = 1.5f
        /** label 字号（sp）：用户反馈 15sp/13sp 都太大 */
        private const val LABEL_SP = 12f
        /** detail 字号（sp） */
        private const val DETAIL_SP = 10f
        /**
         * detail 眼镜端二次截断（字符）：url 等无空格长 token 按字符断行极丑，提前截。
         * 窄卡（36% 屏宽 ≈ 173px）文字区约 5 个汉字/行：普通 detail 截 10；
         * 确认态参数是点头前的决策依据，允许换行多显示，单独放宽到 16。
         */
        private const val MAX_DETAIL_COLS = 10
        private const val MAX_DETAIL_COLS_CONFIRM = 16
    }

    private var box: View? = null
    private var trackRow: LinearLayout? = null
    private var statusDot: View? = null
    private var textView: TextView? = null
    private var confirmView: TextView? = null
    private var wm: WindowManager? = null

    /** 步点轨：每个元素是一个已见步骤 key（同 key 原地更新，换 key 追加） */
    private val trackKeys = mutableListOf<String>()
    /** 当前展示的步骤 key（null = 面板未建/已收起） */
    private var currentKey: String? = null
    /** 本轮已见步骤总数（仅日志用，不上屏——不编造总数） */
    private var stepCount = 0
    /** 本轮是否已收到 done 帧 */
    private var finished = false
    /** 呼吸脉冲相位（true = 当前点点亮） */
    private var pulseOn = false
    private val pulseRunnable = Runnable { togglePulse() }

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

    /** 轮次结束：步点全亮 + 延迟收起。 */
    fun handleDone(args: Caps?) {
        val failed = AiChannel.decodeProcessDone(capsToStrings(args)) ?: run {
            Log.w(TAG, "process_done: rejected invalid payload (size=${args?.size()})")
            return
        }
        core.mainHandler.post { markDone(failed) }
    }

    /** 服务销毁：停脉冲、撤收起任务并移除面板。 */
    fun release() {
        core.mainHandler.removeCallbacks(pulseRunnable)
        core.mainHandler.removeCallbacks(collapseRunnable)
        core.mainHandler.post { hide() }
    }

    // ──────────────────────────────────────────────
    //  渲染
    // ──────────────────────────────────────────────

    private fun showStep(frame: AiChannel.ProcessStepFrame) {
        if (box == null && !ensurePanel()) return
        core.mainHandler.removeCallbacks(collapseRunnable)

        val isNewKey = frame.key != currentKey
        if (isNewKey) {
            currentKey = frame.key
            stepCount++
            trackKeys.add(frame.key)
            // 超出上限淘汰最旧步点（早期步骤手机端可回看）
            while (trackKeys.size > MAX_TRACK_DOTS) {
                trackKeys.removeAt(0)
                trackRow?.let { row -> if (row.childCount > 0) row.removeViewAt(0) }
            }
            Log.i(TAG, "process step #$stepCount: ${frame.key} state=${frame.state}")
        }
        finished = false

        if (isNewKey) {
            // 新步骤追加一个步点（RUNNING 亮圆；随后同 key 终态帧原地改暗）
            trackRow?.addView(
                View(service).apply {
                    background = trackDotDrawable(
                        solid = true,
                        color = COLOR_TEXT,
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        dp(TRACK_DOT_DP).toInt(),
                        dp(TRACK_DOT_DP).toInt(),
                    ).apply { marginEnd = dp(TRACK_DOT_GAP_DP).toInt() }
                },
            )
        }
        paintTrack()

        // 面板轮廓：确认态最高优先级（暗绿底 + 亮描边），其余纯黑
        box?.background = panelBackground(frame.state == "AWAITING_CONFIRM")
        statusDot?.background = statusDotDrawable(frame.state)
        textView?.text = bodyText(frame)

        if (frame.state == "AWAITING_CONFIRM") {
            // 确认态：展开完整参数 + 操作提示（点头前的决策依据，允许换行）
            confirmView?.let { v ->
                v.text = confirmText(frame)
                v.visibility = View.VISIBLE
            }
        } else {
            confirmView?.visibility = View.GONE
        }

        // 当前步圆点呼吸脉冲：告诉用户「在干活」
        core.mainHandler.removeCallbacks(pulseRunnable)
        pulseOn = true
        core.mainHandler.postDelayed(pulseRunnable, PULSE_MS)
    }

    private fun markDone(failed: Boolean) {
        if (box == null) return
        finished = true
        core.mainHandler.removeCallbacks(pulseRunnable)
        // 步点全亮＝本轮结束（done 帧不带 label，不编造"共 N 步"——stepCount 仅日志）
        for (i in 0 until trackKeys.size) {
            (trackRow?.getChildAt(i) as? View)?.background = trackDotDrawable(
                solid = true,
                color = if (failed) COLOR_DIM else COLOR_TEXT,
            )
        }
        core.mainHandler.postDelayed(collapseRunnable, COLLAPSE_DELAY_MS)
        Log.i(TAG, "process timeline: done (failed=$failed, steps=$stepCount), collapse in ${COLLAPSE_DELAY_MS}ms")
    }

    /** 当前步圆点呼吸：亮 ↔ 暗交替。 */
    private fun togglePulse() {
        if (finished || trackKeys.isEmpty()) return
        pulseOn = !pulseOn
        paintTrack()
        core.mainHandler.postDelayed(pulseRunnable, PULSE_MS)
    }

    /**
     * 步点轨着色：最后一个是当前步（RUNNING 亮且随脉冲明暗 / 其余态固定），
     * 之前的都是已完成步（暗）。finished 时全部亮（见 [markDone]）。
     */
    private fun paintTrack() {
        val last = trackKeys.size - 1
        for (i in 0 until trackKeys.size) {
            val view = (trackRow?.getChildAt(i) as? View) ?: continue
            view.background = if (i == last && !finished) {
                trackDotDrawable(solid = pulseOn, color = COLOR_TEXT)
            } else {
                trackDotDrawable(solid = true, color = COLOR_DIM)
            }
        }
    }

    /**
     * 文字内容：label（亮 12sp）+ detail（暗 10sp，缩进两格，截断防 url 硬断行）。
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
        return ss
    }

    /** 确认态独立行：完整参数 + 操作提示（与 ToolConfirmController 同一套手势文案）。 */
    private fun confirmText(f: AiChannel.ProcessStepFrame): CharSequence {
        val ss = SpannableStringBuilder()
        if (f.detail.isNotEmpty()) {
            ss.append("  " + f.detail.take(MAX_DETAIL_COLS_CONFIRM))
            ss.setSpan(ForegroundColorSpan(COLOR_DIM), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val hint = "\n  [点头]允许  [摇头]取消"
        val start = ss.length
        ss.append(hint)
        ss.setSpan(ForegroundColorSpan(COLOR_DIM), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return ss
    }

    // ──────────────────────────────────────────────
    //  视图构建
    // ──────────────────────────────────────────────

    /**
     * 主状态圆点（label 左侧）：
     * - RUNNING：实心亮圆；
     * - AWAITING_CONFIRM：亮圆环（空心）——全场最高优先级；
     * - OK：实心暗圆（已完成退场）；
     * - FAILED / CANCELLED：暗圆环。
     */
    private fun statusDotDrawable(state: String): GradientDrawable {
        val (solid, color) = when (state) {
            "RUNNING" -> true to COLOR_TEXT
            "AWAITING_CONFIRM" -> false to COLOR_TEXT
            "OK" -> true to COLOR_DIM
            else -> false to COLOR_DIM
        }
        return trackDotDrawable(solid, color, STATUS_DOT_DP)
    }

    /** 步点/状态点统一构造：实心 or 圆环。 */
    private fun trackDotDrawable(solid: Boolean, color: Int, sizeDp: Float = TRACK_DOT_DP): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (solid) {
                setColor(color)
            } else {
                setColor(COLOR_TRANSPARENT)
                setStroke(dp(1.5f).toInt(), color)
            }
            setSize(dp(sizeDp).toInt(), dp(sizeDp).toInt())
        }

    /** 面板底：确认态暗绿，其余纯黑；统一 10dp 圆角 + 1.5dp 亮绿描边（边框不能少）。 */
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

        val track = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        val dot = View(service).apply {
            background = statusDotDrawable("RUNNING")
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
                .apply { marginStart = dp(8f).toInt() }
        }
        val mainRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f).toInt(), 0, 0)
            addView(dot)
            addView(text)
        }
        val confirm = TextView(service).apply {
            textSize = DETAIL_SP
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_DIM)
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
            setPadding(dp(STATUS_DOT_DP).toInt() + dp(8f).toInt(), dp(2f).toInt(), 0, 0)
        }
        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground(false)
            setPadding(dp(10f).toInt(), dp(7f).toInt(), dp(10f).toInt(), dp(8f).toInt())
            addView(track)
            addView(mainRow)
            addView(confirm)
        }
        // 位置：坐在官方对话页底部功能行（「滑动翻页 / 双击退出」实测 top=471px）上方。
        // Gravity.BOTTOM 的 y 是「距屏幕底边的像素偏移」= 屏高 - 卡片底边。
        val screenW = service.resources.displayMetrics.widthPixels
        val screenH = service.resources.displayMetrics.heightPixels
        val params = WindowManager.LayoutParams(
            (screenW * PANEL_WIDTH_RATIO).toInt().coerceAtLeast(PANEL_WIDTH_MIN_PX),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.LEFT or Gravity.BOTTOM
            x = dp(PANEL_X_DP).toInt()
            y = (screenH - PROMPT_ROW_TOP_PX + PROMPT_ROW_GAP_PX).coerceAtLeast(0)
        }
        val added = runCatching { wmSafe.addView(panel, params) }
        added.onFailure { Log.e(TAG, "addView(process timeline) failed", it) }
        if (added.isFailure) return false
        box = panel
        trackRow = track
        statusDot = dot
        textView = text
        confirmView = confirm
        Log.i(TAG, "process timeline panel created (track dots up to $MAX_TRACK_DOTS)")
        return true
    }

    private fun hide() {
        core.mainHandler.removeCallbacks(pulseRunnable)
        box?.let { panel -> runCatching { wm?.removeView(panel) } }
        box = null
        trackRow = null
        statusDot = null
        textView = null
        confirmView = null
        trackKeys.clear()
        currentKey = null
        stepCount = 0
        finished = false
        pulseOn = false
        Log.i(TAG, "process timeline panel hidden")
    }
}
