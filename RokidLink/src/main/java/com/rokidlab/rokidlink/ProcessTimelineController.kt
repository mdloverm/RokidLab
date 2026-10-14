package com.rokidlab.rokidlink

import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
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
 *  - 三态字形：`›` 进行中 / `◆` 等待确认 / `√` 完成（`×` 失败 / `·` 取消）——
 *    全部 GB2312 安全字形（单绿屏不缺字，与 Ai 频道单行进度帧同一套字形纪律）；
 *  - AWAITING_CONFIRM 行高亮 + 展示完整参数摘要 + 「[点头]允许 [摇头]取消」
 *    —— 用户点头之前先看见自己要批什么（ToolConfirmController 弹窗的补充而非替代：
 *    确认交互仍走既有弹窗/点头链路，时间线只负责「看得见进展与计划」）；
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
 * 最多同时显示 [MAX_ROWS] 行，超出移除最旧一行（LinkedHashMap 保序 =
 * 插入序即时间序）。步骤总数不显示（手机侧不下发总数，不编造）。
 */
internal class ProcessTimelineController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 同时可见的最大行数（480×640 单绿屏，面板约高 240px） */
        private const val MAX_ROWS = 6
        /** 轮次结束到自动收起的延迟：让用户看清最终态，又不长期占屏 */
        private const val COLLAPSE_DELAY_MS = 3_000L

        // 单绿屏配色：绿字黑底（与歌词/确认层同一授权体系与视觉语言）
        private const val COLOR_TEXT = 0xFF46FF86.toInt()
        private const val COLOR_DIM = 0xFF9FE8B8.toInt()
        private const val COLOR_BG = 0xE6000000.toInt()
        private const val COLOR_AWAIT_BG = 0xFF0D2B18.toInt()
        /** 面板底边距：避开歌词悬浮条（y=90） */
        private const val PANEL_Y = 140
    }

    private var container: LinearLayout? = null
    private var headerView: TextView? = null
    private var rowsView: LinearLayout? = null
    private var wm: WindowManager? = null

    /** key → 行视图（同 key 覆盖更新；LinkedHashMap 保插入序，满了淘汰最旧） */
    private val rowViews = LinkedHashMap<String, TextView>()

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
        // 新一轮步骤到达：取消待收起（上一轮的终态展示被新活动接续）
        core.mainHandler.removeCallbacks(collapseRunnable)
        headerView?.text = "AI 正在工作"

        val existing = rowViews[frame.key]
        if (existing != null) {
            existing.text = rowText(frame)
            applyRowStyle(existing, frame.state)
            return
        }
        if (rowViews.size >= MAX_ROWS) {
            val oldest = rowViews.keys.firstOrNull()
            if (oldest != null) {
                rowViews.remove(oldest)?.let { rowsView?.removeView(it) }
            }
        }
        val row = TextView(service).apply {
            textSize = 15f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_TEXT)
            setPadding(6, 4, 6, 4)
            text = rowText(frame)
        }
        applyRowStyle(row, frame.state)
        rowsView?.addView(row)
        rowViews[frame.key] = row
    }

    /** 等待确认行：高亮底 + 亮色文字；其余行恢复常态。 */
    private fun applyRowStyle(row: TextView, state: String) {
        if (state == "AWAITING_CONFIRM") {
            row.setBackgroundColor(COLOR_AWAIT_BG)
            row.setTextColor(COLOR_DIM)
        } else {
            row.setBackgroundColor(0x00000000)
            row.setTextColor(COLOR_TEXT)
        }
    }

    /**
     * 行文本：字形前缀 + 短名（+ 摘要 / 确认提示各起一行）。
     *
     * 字形与 Ai 频道单行进度帧同一套（→/√/×，GB2312 安全）；`◆`/`·` 同为
     * 安全字形。label/detail 由手机侧算好并截断（眼镜端无 ToolRegistry），
     * 这里只排版、不翻译、不截断 —— 截断过一次的文本再猜边界只会切出乱码。
     */
    private fun rowText(f: AiChannel.ProcessStepFrame): String = buildString {
        val prefix = when (f.state) {
            "OK" -> "√ "
            "FAILED" -> "× "
            "CANCELLED" -> "· "
            "AWAITING_CONFIRM" -> "◆ "
            else -> "› " // RUNNING
        }
        append(prefix)
        append(f.label.ifEmpty { "处理中" })
        if (f.detail.isNotEmpty()) {
            append('\n')
            append("  ")
            append(f.detail)
        }
        if (f.state == "AWAITING_CONFIRM") {
            append('\n')
            append("  [点头]允许  [摇头]取消")
        }
    }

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
        }
        val rows = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
        }
        val box = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 16, 20, 16)
            setBackgroundColor(COLOR_BG)
            addView(header)
            addView(rows)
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
        rowsView = rows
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
        rowsView = null
        rowViews.clear()
    }
}
