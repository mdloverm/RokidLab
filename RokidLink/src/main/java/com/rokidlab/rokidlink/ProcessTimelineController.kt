package com.rokidlab.rokidlink

import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.rokid.cxr.Caps

/**
 * 「过程时间线」眼镜端渲染器（v4.7 新增）。
 *
 * 手机侧把「过程」汇聚点的每个 AgentStep 转成紧凑帧经
 * [AiChannel.TOPIC_PROCESS_STEP] 下行，本控制器在眼镜端渲染成**底部时间线 overlay**：
 *  - 步骤流式流出（同 key 覆盖更新，UI 无状态机）；
 *  - **卡片式行**（2026-10-14 二版，对齐设计稿）：每步一张卡 —— 图标列 + label
 *    （亮）+ detail（暗）两级文字 + 圆角轮廓。单绿屏没有灰阶，卡片感**只能靠
 *    描边制造**：RUNNING 描绿边（正在做）、AWAITING_CONFIRM 暗绿底+亮边（要批了）、
 *    终态褪为暗文字无轮廓（让位给答案）；
 *  - 三态字形：`›` 进行中 / `◆` 等待确认 / `√` 完成（`×` 失败 / `·` 取消）——
 *    全部 GB2312 安全字形（单绿屏不缺字，与 Ai 频道单行进度帧同一套字形纪律）；
 *  - 轮次结束帧 [AiChannel.TOPIC_PROCESS_DONE] 到达后延迟 3s 自动收起，
 *    把屏幕还给官方对话正文。
 *
 * ## 与既有悬浮层的关系（单槽位问题的一期处置）
 * 复用歌词/图片/工具确认同一套 `SYSTEM_ALERT_WINDOW` 授权与 overlay 机制，
 * 但**独立窗口实例**：贴底通栏、y=140（歌词条 y=90 之上），互不覆盖视图树。
 * ⚠️ 图片层（居中）与图表全屏查看器仍可能视觉重叠 —— 统一 overlay 调度
 * （优先级+队列）是已知待办，本期不做：过程帧频率低（≤1 帧/300ms）、图片 12s 自消，
 * 实测重叠概率低，先上功能再治理调度。
 *
 * ## 容量
 * 最多同时显示 [MAX_ROWS] 张卡，超出移除最旧一张（LinkedHashMap 保序 =
 * 插入序即时间序）。步骤总数不显示（手机侧不下发总数，不编造）。
 */
internal class ProcessTimelineController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 同时可见的最大卡片数（480×640 单绿屏，面板约高 300px） */
        private const val MAX_ROWS = 6
        /** 轮次结束到自动收起的延迟：让用户看清最终态，又不长期占屏 */
        private const val COLLAPSE_DELAY_MS = 3_000L

        // 单绿屏配色：绿字黑底（与歌词/确认层同一授权体系与视觉语言）。
        // ⚠️ 2026-10-14 实拍教训：卡片/面板底**必须不透明**——90% 黑会把官方对话
        // 正文透印上来（文字叠文字），1dp 暗绿描边在绿屏上等于没有。设计稿的
        // 卡片感来自「不透明深色圆角块 + 亮描边」，不是描边画个轮廓就行。
        private const val COLOR_TEXT = 0xFF46FF86.toInt()
        private const val COLOR_DIM = 0xFF9FE8B8.toInt()
        /** 面板底：纯黑不透明（彻底遮住正文，面板内只演过程） */
        private const val COLOR_BG = 0xFF000000.toInt()
        /** 卡片底：很暗的绿黑，不透明（与面板纯黑有微弱层次） */
        private const val COLOR_CARD_BG = 0xFF0C1F13.toInt()
        private const val COLOR_AWAIT_BG = 0xFF14401F.toInt()
        private const val COLOR_TRANSPARENT = 0x00000000
        /** 面板底边距：避开歌词悬浮条（y=90） */
        private const val PANEL_Y = 140
        /** 面板圆角（dp） */
        private const val PANEL_RADIUS_DP = 12f
        /** 卡片圆角（dp） */
        private const val CARD_RADIUS_DP = 10f
        /** 卡片描边宽度（dp）：2dp 起，1dp 在绿屏上几乎不可见 */
        private const val CARD_STROKE_DP = 2f
        /** 卡片间距（dp） */
        private const val CARD_GAP_DP = 6f
        /** 图标列宽（dp）：固定列宽保证多张卡的图标垂直对齐 */
        private const val ICON_COL_DP = 26f
        /** detail 眼镜端二次截断（字符）：url 等无空格长 token 按字符断行极丑，提前截 */
        private const val MAX_DETAIL_COLS = 28
    }

    private var container: LinearLayout? = null
    private var headerView: TextView? = null
    private var cardsView: LinearLayout? = null
    private var wm: WindowManager? = null

    /** key → 卡片视图（同 key 覆盖更新；LinkedHashMap 保插入序，满了淘汰最旧） */
    private val rowViews = LinkedHashMap<String, View>()

    private val density = service.resources.displayMetrics.density

    private val collapseRunnable = Runnable { hide() }

    // ──────────────────────────────────────────────
    //  下行入口（CxrBridgeCoordinator 订阅回调，binder 线程）
    // ──────────────────────────────────────────────

    /** 一条过程步骤：解码 → 主线程 upsert。非法载荷整体丢弃（不猜字段）。 */
    fun handleStep(args: Caps?) {
        val frame = AiChannel.decodeProcessStep(capsToStrings(args)) ?: run {
            Log.w(TAG, "process_step: rejected invalid payload (size=${args?.size()})")
            return
        }
        core.mainHandler.post { upsert(frame) }
    }

    /** 轮次结束：头部标终态 + 延迟收起。 */
    fun handleDone(args: Caps?) {
        val failed = AiChannel.decodeProcessDone(capsToStrings(args)) ?: run {
            Log.w(TAG, "process_done: rejected invalid payload (size=${args?.size()})")
            return
        }
        core.mainHandler.post {
            core.mainHandler.removeCallbacks(collapseRunnable)
            headerView?.text = if (failed) "本轮结束（有失败）" else "本轮已完成"
            core.mainHandler.postDelayed(collapseRunnable, COLLAPSE_DELAY_MS)
            Log.i(TAG, "process timeline: done (failed=$failed), collapse in ${COLLAPSE_DELAY_MS}ms")
        }
    }

    /** 服务销毁：撤收起任务并移除面板。 */
    fun release() {
        core.mainHandler.removeCallbacks(collapseRunnable)
        core.mainHandler.post { hide() }
    }

    // ──────────────────────────────────────────────
    //  渲染
    // ──────────────────────────────────────────────

    private fun upsert(frame: AiChannel.ProcessStepFrame) {
        if (container == null && !ensurePanel()) return
        // 新一轮步骤到达：取消待收起（上一轮的终态展示被新活动接续）。
        // 头部不显示步数：超过 MAX_ROWS 后淘汰使本地计数小于真实步数，
        // 手机侧也不下发总数 —— 显示一个错数比不显示更糟（D45 归一化纪律）。
        core.mainHandler.removeCallbacks(collapseRunnable)
        headerView?.text = "AI 正在工作"

        val existing = rowViews[frame.key]
        if (existing != null) {
            bindCard(existing, frame)
            return
        }
        if (rowViews.size >= MAX_ROWS) {
            val oldest = rowViews.keys.firstOrNull()
            if (oldest != null) {
                rowViews.remove(oldest)?.let { cardsView?.removeView(it) }
            }
        }
        val card = buildCard(frame)
        cardsView?.addView(card)
        rowViews[frame.key] = card
    }

    /**
     * 建一张步骤卡：横排 [图标列 | 文字列(label + detail)]，轮廓按状态描边。
     *
     * 图标列固定宽（[ICON_COL_DP]）保证多张卡的图标垂直对齐；文字列 label 亮色
     * 15sp、detail 暗色 13sp 各起一行（两级文字是“卡片”与“文字行”的质感分野）。
     */
    private fun buildCard(frame: AiChannel.ProcessStepFrame): View {
        val icon = TextView(service).apply {
            textSize = 16f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(iconColor(frame.state))
            text = iconOf(frame.state)
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                dp(ICON_COL_DP).toInt(),
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val text = TextView(service).apply {
            textSize = 15f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_TEXT)
            text = bodyText(frame)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        return LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
            background = cardBackground(frame.state)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(CARD_GAP_DP).toInt() }
            addView(icon)
            addView(text)
        }
    }

    /** 覆盖更新：换图标/文字/轮廓三件套（卡片结构不变，无状态机）。 */
    private fun bindCard(card: View, frame: AiChannel.ProcessStepFrame) {
        (card as? LinearLayout)?.let { row ->
            (row.getChildAt(0) as? TextView)?.apply {
                text = iconOf(frame.state)
                setTextColor(iconColor(frame.state))
            }
            (row.getChildAt(1) as? TextView)?.apply {
                text = bodyText(frame)
                setTextColor(COLOR_TEXT)
            }
            row.background = cardBackground(frame.state)
        }
    }

    /** 文字列内容：label 一行 + detail（暗，缩进两格，截断防 url 硬断行）+ 确认提示行。 */
    private fun bodyText(f: AiChannel.ProcessStepFrame): String = buildString {
        append(f.label.ifEmpty { "处理中" })
        if (f.detail.isNotEmpty()) {
            append('\n')
            append("  ")
            append(f.detail.take(MAX_DETAIL_COLS))
        }
        if (f.state == "AWAITING_CONFIRM") {
            append('\n')
            append("  [点头]允许  [摇头]取消")
        }
    }

    private fun iconOf(state: String): String = when (state) {
        "OK" -> "√"
        "FAILED" -> "×"
        "CANCELLED" -> "·"
        "AWAITING_CONFIRM" -> "◆"
        else -> "›"
    }

    /**
     * 卡片轮廓（单绿屏没有灰阶，卡片感只能靠「不透明深色底 + 亮描边」制造）：
     * - RUNNING：暗绿黑底 + 亮绿 2dp 描边 —— 「正在做的是这张」；
     * - AWAITING_CONFIRM：更亮的暗绿底 + 亮绿 2dp 描边 —— 全场最高优先级，要批了；
     * - 终态（√/×/·）：不透明底 + 无描边，文字已褪暗 —— 是卡，但主动退场。
     *
     * ⚠️ 所有状态底**都不透明**：透明底会让正文从卡片底下透上来（2026-10-14 实拍：
     * 正文一行从两张卡之间透出，文字叠文字）。描边至少 2dp——1dp 在绿屏上几乎不可见。
     */
    private fun cardBackground(state: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(CARD_RADIUS_DP)
        when (state) {
            "AWAITING_CONFIRM" -> {
                setColor(COLOR_AWAIT_BG)
                setStroke(dp(CARD_STROKE_DP).toInt(), COLOR_TEXT)
            }
            "RUNNING" -> {
                setColor(COLOR_CARD_BG)
                setStroke(dp(CARD_STROKE_DP).toInt(), COLOR_TEXT)
            }
            else -> {
                setColor(COLOR_CARD_BG)
                setStroke(0, COLOR_TRANSPARENT)
            }
        }
    }

    /** 图标色：终态褪暗（任务已完成，不再争夺注意），进行/等待保持亮绿。 */
    private fun iconColor(state: String): Int = when (state) {
        "OK", "FAILED", "CANCELLED" -> COLOR_DIM
        else -> COLOR_TEXT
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

        val header = TextView(service).apply {
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_DIM)
            text = "AI 正在工作"
            setPadding(dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(2f).toInt())
        }
        val cards = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
        }
        val box = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f).toInt(), dp(8f).toInt(), dp(10f).toInt(), dp(8f).toInt())
            // 圆角纯黑不透明面板：遮住正文、托住卡片，贴屏底左右留 8dp 边距
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(PANEL_RADIUS_DP)
                setColor(COLOR_BG)
            }
            addView(header)
            addView(cards)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = PANEL_Y
        }
        val added = runCatching { wmSafe.addView(box, params) }
        added.onFailure { Log.e(TAG, "addView(process timeline) failed", it) }
        if (added.isFailure) return false
        container = box
        headerView = header
        cardsView = cards
        Log.i(TAG, "process timeline panel created")
        return true
    }

    private fun hide() {
        container?.let { box ->
            runCatching { wm?.removeView(box) }
            Log.i(TAG, "process timeline panel hidden")
        }
        container = null
        headerView = null
        cardsView = null
        rowViews.clear()
    }
}
