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
import android.widget.ImageView
import android.widget.TextView
import com.rokid.cxr.Caps

/**
 * 「过程时间线」眼镜端渲染器（v5.0；2026-10-15 用户实拍反馈三连修）：
 * ① **单行卡**——label 与 detail 同行（不再 `\n` 分行），窗口宽 WRAP_CONTENT 随文字变长，
 *    maxLines=1 + 省略号封顶（TEXT_MAX_WIDTH_DP）保证绝不折行；
 * ② **对齐修偏**——多行块会让行内居中的圆点/图标对到两行中点；单行后三者天然同中线；
 *    且去掉行距 1.15（其末行下方留空会让文字整体偏上）；
 * ③ **框尺寸贴合内容**——内容变化后 `updateViewLayout` 强制重测（overlay 窗口内容缩小时
 *    不自动收缩，实拍表现为「框比内容矮半个字」），底边距 6→9dp 兜住字形。
 *
 * 手机侧把「过程」汇聚点（[com.rokidlab.phone.glasses.GlassesProcessBridge]）的每个
 * AgentStep 转成紧凑帧经 [AiChannel.TOPIC_PROCESS_STEP] 下行，本控制器渲染成
 * **贴在官方对话页底部功能行上方的小卡**：
 *  - **单状态圆点**（随 state 着色）+ **步骤类型图标**（随 kind 着色）+ **当前步 label**
 *    （9sp 亮）+ detail（8sp 暗，同行跟随，截断防长 token）；
 *  - **确认态**：面板变暗绿底，主行下展开参数行 +「[点头]允许  [摇头]取消」提示行
 *    —— 点头之前先看见自己要批什么；
 *  - 标题与手机端过程卡片**同源**：手机侧 labelOf 取 phone-app 的
 *    `R.string.chat_trace_*`（同一资源）。
 *
 * ## 多行清单（2026-12-17：计划并入过程卡）
 * `process_step` 尾部可选第 10 字段 `lines`（`状态|标题` × N，`\n` 分隔，状态
 * `done`/`now`/`todo`）非空时，主行下展开**清单区**（普通步骤不带此字段，仍单行）：
 *  - **5 行可见窗**（用户拍板；底边仍锚在功能行上方 465px，5 行+头行 ≈121px，顶边 ~344px）；
 *  - 行字形：`✓` done（暗绿+删除线）/ `→` now（亮绿加粗）/ `·` todo（0.72 暗绿），
 *    只用 `#46FF86` 一色 + 透明度（单色绿屏约束）；行宽固定 200dp、超宽省略号；
 *  - **自动滚动**（用户拍板节奏）：首屏定住 **2.5s** → 每 **2.0s** 上移 1 行
 *    （**250ms** ease-out，一步一行不是跑马灯）→ 到底停 **2.0s** → 回顶循环；
 *  - 当前 `now` 步不在可见窗内 → 立刻跳到以其为中心；进入 `AWAITING_CONFIRM`
 *    **停止滚动并钉住当前屏**（确认态只保留提示行，不加高）。
 * 旧手机端不下发 `lines`（空串）⇒ 本区 GONE，行为与历史完全一致。
 *
 * ## 步骤类型图标（v4.10 起：手机端下发 iconId + VectorDrawable）
 * 手机端 `StepIconMap.iconIdOf` 选定图标名随 process_step 第 8 字段下发（尾部可选），
 * 本端只认 icon 名渲染 `res/drawable/ic_step_*.xml`（Material Outlined 同源矢量，
 * 运行时按 state 着色）——加图标 = 加一个 XML，不再维护子集字体。
 * v4.9 的 9 字形字体（`mat_step_icons.ttf`）已退役删除。
 * ⚠️ icon 字段尾部可选：旧手机端不下发时按 kind 兜底推图标（见 [stepIconId]），
 * 两级都未知才退化为纯文字卡（不画图标，不报错）。
 *
 * ## 位置（用户 2026-10-14 实拍指定）
 * 坐在官方对话页底部功能行（「滑动翻页 / 双击退出」，uiautomator 实测
 * `bounds=[16,471][141,490]`，屏高 640）**上方** 6px；左对齐距左 10dp。
 * ⚠️ 曾错放屏幕左下角（贴系统状态栏）——那不是用户要的位置。
 *
 * ## 与既有悬浮层的关系（单槽位问题的一期处置）
 * 复用歌词/图片/工具确认同一套 `SYSTEM_ALERT_WINDOW` 授权与overlay 机制，
 * 但**独立窗口实例**。⚠️ 图片层（居中）与图表全屏查看器仍可能视觉重叠 ——
 * 统一 overlay 调度（优先级+队列）是已知待办，本期不做。
 *
 * ## 状态
 * 单状态圆点（label 左侧）随帧 state 着色：RUNNING 亮实心 / AWAITING_CONFIRM
 * 亮圆环 / OK 暗实心 / FAILED·CANCELLED 暗圆环。轮次结束（done 帧）全卡变暗、
 * 延迟收起。不显示步数（不编造总数）。
 */
internal class ProcessTimelineController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        /** 轮次结束到自动收起的延迟：让用户看清最终态，又不长期占屏 */
        private const val COLLAPSE_DELAY_MS = 3_000L

        // 单绿屏配色：绿字黑底（与歌词/确认层同一授权体系与视觉语言）。
        // ⚠️ 2026-10-14 实拍教训：底**必须不透明**——半透明会把官方对话正文透印上来。
        private const val COLOR_TEXT = 0xFF46FF86.toInt()
        private const val COLOR_DIM = 0xFF9FE8B8.toInt()
        private const val COLOR_TRACK = 0xFF14301D.toInt()
        /** 面板底：纯黑不透明 */
        private const val COLOR_BG = 0xFF000000.toInt()
        /** 确认态面板底：暗绿 */
        private const val COLOR_AWAIT_BG = 0xFF14401F.toInt()
        private const val COLOR_TRANSPARENT = 0x00000000

        /**
         * 主状态圆点直径（dp）：label 左侧，随帧 state 着色（见 statusDotDrawable）。
         * v5.2（2026-10-15 实拍反馈）：5.4 → 4.5。
         */
        private const val STATUS_DOT_DP = 4.5f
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
        private const val PANEL_RADIUS_DP = 7f
        /** 面板描边（dp）：单绿屏上 1dp 几乎不可见（2026-10-14 实拍教训），1.2dp 起 */
        private const val PANEL_STROKE_DP = 1.2f
        /** label 字号（sp）：用户反馈 15sp/13sp 都太大，12sp 在 0.24 宽卡里又太挤 → 9sp */
        private const val LABEL_SP = 9f
        /** detail 字号（sp） */
        private const val DETAIL_SP = 8f
        /**
         * 面板内边距（dp）：v5.2（2026-10-15 实拍反馈）「框矮一点，比字体大一点、
         * 不显得拥挤就行」——上 3 / 下 5，总高 ≈ 文字行盒 12dp + 8dp，视觉贴字不裁字形。
         */
        private const val PANEL_PAD_H_DP = 7f
        private const val PANEL_PAD_TOP_DP = 3f
        private const val PANEL_PAD_BOTTOM_DP = 5f
        /**
         * 状态圆点与文字的间距（dp）：v5.2（2026-10-15 实拍反馈）「图标跟后边的文字
         * 空 5dp」。
         */
        private const val DOT_TEXT_GAP_DP = 5f
        /**
         * detail 眼镜端二次截断（字符）：v5.0 detail 与 label **同行**（用户要求不换行），
         * 截断是唯一的长度防线——普通步骤截 7 字，确认态参数是点头前的决策依据放宽到 11。
         */
        private const val MAX_DETAIL_COLS = 7
        private const val MAX_DETAIL_COLS_CONFIRM = 11
        /** 文字区最大宽度（dp）：单行卡随文字变宽的封顶，超过即省略号（不出屏） */
        private const val TEXT_MAX_WIDTH_DP = 150f

        // ── 多行清单区（2026-12-17：计划并入过程卡）──

        /** 清单可见行数（用户拍板：5 行；超出自动滚动） */
        private const val LIST_VISIBLE_ROWS = 5
        /** 清单行高（dp）：等宽 8.5sp 字形的紧凑行盒（固定行高是滚动动画的硬保证） */
        private const val LIST_ROW_HEIGHT_DP = 12f
        /** 清单字号（sp） */
        private const val LIST_SP = 8.5f
        /** 清单区宽度（dp）：固定宽，行尾省略号，不随标题长短抖窗宽 */
        private const val LIST_WIDTH_DP = 200f
        /** 首屏定住时长（用户拍板 2.5s） */
        private const val LIST_FIRST_HOLD_MS = 2_500L
        /** 每行滚动间隔（用户拍板 2.0s 上移一行） */
        private const val LIST_STEP_INTERVAL_MS = 2_000L
        /** 单步滚动动画时长（用户拍板 250ms ease-out） */
        private const val LIST_SCROLL_ANIM_MS = 250L
        /** 一卡多态：单行↔清单卡身高度过渡时长（方案 §4，220ms ease-out） */
        private const val MORPH_ANIM_MS = 220L
        /** todo 行颜色：主绿 72% 透明度（单色绿屏只用一色 + 透明度） */
        private const val COLOR_TODO = 0xB846FF86.toInt()
        /** 清单行最大条数（防异常大帧把行数撑爆；手机侧最多 8+1 占位） */
        private const val LIST_MAX_ROWS = 16

        /**
         * 解析 `lines` 字段：每行 `状态|标题`，只按**首个** `|` 切分；
         * 状态归一为 `done`/`now`/`todo`（未知按 todo），空标题丢弃。
         * 无 `|` 的行按 todo 处理（容错，不整体丢弃）。
         */
        internal fun parsePlanLines(raw: String): List<Pair<String, String>> {
            if (raw.isBlank()) return emptyList()
            val out = ArrayList<Pair<String, String>>()
            for (ln in raw.split('\n')) {
                if (out.size >= LIST_MAX_ROWS) break
                val s = ln.trim('\r', ' ', '\t')
                if (s.isEmpty()) continue
                val bar = s.indexOf('|')
                val statusRaw = if (bar >= 0) s.substring(0, bar).trim() else "todo"
                val title = (if (bar >= 0) s.substring(bar + 1) else s).trim()
                if (title.isEmpty()) continue
                val status = when (statusRaw) {
                    "done" -> "done"
                    "now" -> "now"
                    "sel" -> "sel"   // 决策勾选态（2026-12-17 多选/分类），lineText 画 ☑
                    else -> "todo"
                }
                out.add(status to title)
            }
            return out
        }

        // ── 步骤类型图标（Material Outlined 矢量 drawable，v4.10 起）──

        /**
         * 图标名（手机端下发的 iconId）→ drawable 资源。
         *
         * v4.9 曾用 9 字形子集字体（`res/font/mat_step_icons.ttf`）按 kind 画图标；
         * v4.10 手机端 TOOL 按工具域细分后一个 kind 对应多个图标，kind 不够用 ⇒
         * 协议第 8 字段直接下发 iconId（手机端 `StepIconMap.iconIdOf` 选定），本端只认
         * icon 名渲染——加图标 = 加一个 `ic_step_*.xml`，不再维护字体子集。
         *
         * ⚠️ 键集合 = 手机端 `StepIconMap.ALL_IDS`（双端契约，两端单测各钉一份）；
         * 表外 iconId 不得新增条目——`res/drawable` 里没有对应资源会静默失败。
         */
        private val STEP_ICONS: Map<String, Int> = mapOf(
            "auto_awesome" to R.drawable.ic_step_auto_awesome,
            "menu_book" to R.drawable.ic_step_menu_book,
            "build" to R.drawable.ic_step_build,
            "compress" to R.drawable.ic_step_compress,
            "checklist" to R.drawable.ic_step_checklist,
            "check_circle" to R.drawable.ic_step_check_circle,
            "settings" to R.drawable.ic_step_settings,
            "storage" to R.drawable.ic_step_storage,
            "report" to R.drawable.ic_step_report,
            "search" to R.drawable.ic_step_search,
            "web" to R.drawable.ic_step_web,
            "folder_open" to R.drawable.ic_step_folder_open,
            "terminal" to R.drawable.ic_step_terminal,
            "music_note" to R.drawable.ic_step_music_note,
            "alarm" to R.drawable.ic_step_alarm,
            "visibility" to R.drawable.ic_step_visibility,
            "smartphone" to R.drawable.ic_step_smartphone,
            "image" to R.drawable.ic_step_image,
            "photo_camera" to R.drawable.ic_step_photo_camera,
            "mic" to R.drawable.ic_step_mic,
            "science" to R.drawable.ic_step_science,
            "smart_toy" to R.drawable.ic_step_smart_toy,
            "track_changes" to R.drawable.ic_step_track_changes,
            "info" to R.drawable.ic_step_info,
            "cast" to R.drawable.ic_step_cast,
            "extension" to R.drawable.ic_step_extension,
        )

        /**
         * 旧手机端兜底（帧无 icon 字段时按 kind 推图标）：与手机端 [StepIconMap]
         * 非 TOOL 分支的映射**逐项同源**，PLAN 不进帧但仍保留防御项。
         */
        private val KIND_FALLBACK_ICON: Map<String, String> = mapOf(
            "THINKING" to "auto_awesome",
            "KNOWLEDGE" to "menu_book",
            "TOOL" to "build",
            "COMPRESS" to "compress",
            "PLAN" to "checklist",
            "SUMMARY" to "check_circle",
            "FRAMEWORK" to "settings",
            "MEMORY" to "storage",
            "REFLECT" to "report",
        )

        /** 图标最小宽度（dp）：给线性布局一个稳定占位，避免文字抖动 */
        private const val ICON_WIDTH_DP = 11f
        /** 图标与状态圆点的间距（dp）：v5.2「圆点跟图标空 8dp」 */
        private const val DOT_ICON_GAP_DP = 8f

        /**
         * 帧图标位解析：iconId 在表内 → 用它；iconId 缺失/非法（旧手机端或手机端比本端新、
         * 图标资源还没跟上）→ 按 kind 兜底；两级都未知 → null（**不画图标，不猜兜底**）。
         *
         * 放 companion 以便单测直接静态断言（不必构造 [KeyButtonService] 依赖）。
         * icon 为空是**正常**情况：旧版手机端下发的帧没有第 8 字段（协议尾部可选），
         * 此时按 kind 推图标，与 v4.9 行为等价。
         */
        fun stepIconId(icon: String?, kind: String?): String? {
            if (!icon.isNullOrBlank() && STEP_ICONS.containsKey(icon)) return icon
            if (!kind.isNullOrBlank()) {
                val byKind = KIND_FALLBACK_ICON[kind]
                if (byKind != null && STEP_ICONS.containsKey(byKind)) return byKind
            }
            return null
        }
    }

    private var box: View? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var statusDot: View? = null
    private var iconView: ImageView? = null
    private var textView: TextView? = null
    private var confirmView: TextView? = null
    private var listView: LinearLayout? = null
    private var listRows: List<TextView> = emptyList()
    private var wm: WindowManager? = null

    /** 当前清单（status,title）；空 = 单行卡模式 */
    private var scrollLines: List<Pair<String, String>> = emptyList()
    /** 清单首行在 scrollLines 中的下标（可见窗起点） */
    private var scrollOffset = 0
    /** 滚动动画进行中（防重入；动画期间不排下一拍） */
    private var scrollAnimating = false
    /** 已排程下一拍（同一内容的重复帧不重置节奏） */
    private var scrollScheduled = false
    /** 滚动动画代号：cancel 后迟到回调按代号丢弃（防 cancel 仍触发 endAction 打乱状态） */
    private var scrollAnimGen = 0

    /** 一卡多态形变动画（单例，切换时先 cancel）；底边锚定不动，只动画卡身高度 */
    private var morphAnimator: android.animation.ValueAnimator? = null
    /** 当前可见卡身形态（用于判断是否真的发生了单行↔清单切换） */
    private var currentMorphList = false

    private val collapseRunnable = Runnable { hide() }

    /**
     * 自动滚动节拍：到底 → 回顶并重新定住首屏；否则上移 1 行（250ms ease-out）。
     * 首屏 2.5s / 每行 2.0s / 到底停 2.0s 由 [scheduleScroll] 的 delay 表达。
     */
    private val autoScrollRunnable = Runnable {
        scrollScheduled = false
        if (box == null || scrollAnimating) return@Runnable
        if (scrollLines.size <= LIST_VISIBLE_ROWS) return@Runnable
        val maxOffset = scrollLines.size - LIST_VISIBLE_ROWS
        if (scrollOffset >= maxOffset) {
            // 到底停完 → 回顶，首屏重新定住
            scrollOffset = 0
            listView?.translationY = 0f
            bindListRows()
            scheduleScroll(LIST_FIRST_HOLD_MS)
        } else {
            animateScrollOneRow()
        }
    }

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

    /** 轮次结束：延迟收起。 */
    fun handleDone(args: Caps?) {
        val failed = AiChannel.decodeProcessDone(capsToStrings(args)) ?: run {
            Log.w(TAG, "process_done: rejected invalid payload (size=${args?.size()})")
            return
        }
        core.mainHandler.post { markDone(failed) }
    }

    /** 服务销毁：停收起任务并移除面板。 */
    fun release() {
        core.mainHandler.removeCallbacks(collapseRunnable)
        morphAnimator?.cancel()
        morphAnimator = null
        currentMorphList = false
        core.mainHandler.post { hide() }
    }

    // ──────────────────────────────────────────────
    //  渲染
    // ──────────────────────────────────────────────

    private fun showStep(frame: AiChannel.ProcessStepFrame) {
        if (box == null && !ensurePanel()) return
        core.mainHandler.removeCallbacks(collapseRunnable)

        val await = frame.state == "AWAITING_CONFIRM"
        // 面板轮廓：确认态最高优先级（暗绿底 + 亮描边），其余纯黑
        box?.background = panelBackground(await)
        // 单状态圆点随帧 state 着色（RUNNING 亮实心 / 确认态亮圆环 / 其余暗）
        statusDot?.background = statusDotDrawable(frame.state)
        // 步骤类型图标：圆点与文字之间。未知 icon/kind / 资源缺失 → 隐藏（不留空占位）。
        applyStepIcon(frame.icon, frame.kind, frame.state)

        // 多行清单（2026-12-17）：lines 非空 → 头行显示进度 + 下方展开 5 行清单；
        // 普通步骤 lines 为空 → 单行卡（行为与历史完全一致）
        val lines = parsePlanLines(frame.lines)
        if (lines.isNotEmpty()) {
            textView?.text = planHeaderText(frame, lines)
            showPlanLines(lines, await)
        } else {
            if (scrollLines.isNotEmpty() || listView?.visibility == View.VISIBLE) {
                stopAutoScroll()
                scrollLines = emptyList()
                scrollOffset = 0
                // 清单 → 单行：卡身形变收起（平滑收缩，不是瞬间消失）
                morphToCompact()
            }
            textView?.text = bodyText(frame)
        }

        if (await) {
            // 确认态：展开完整参数 + 操作提示（点头前的决策依据；两行都是完整短行，不折行）
            confirmView?.let { v ->
                v.text = confirmText(frame)
                v.visibility = View.VISIBLE
            }
        } else {
            confirmView?.visibility = View.GONE
        }
        // 内容（宽度/高度）变了，强制 WindowManager 重测——治「框比内容矮半个字」
        relayoutWindow()
        Log.i(TAG, "process step: ${frame.key} state=${frame.state} lines=${lines.size}")
    }

    // ──────────────────────────────────────────────
    //  多行清单（计划并入过程卡，2026-12-17）
    // ──────────────────────────────────────────────

    /**
     * 更新清单内容与自动滚动状态。
     *
     * - 清单内容变化（新一版计划/状态推进）：重绑定；若当前 `now` 步不在可见窗内，
     *   立刻跳到以它为中心（否则用户看不到"正在做哪一步"）；重新从首屏节奏开始。
     * - 内容未变（同 key 的重复帧/仅状态切换）：保持当前滚动位置与节奏，
     *   只在没排程且没在动画时补排一拍（同一帧反复到达不会饿死滚动）。
     * - 确认态：停止滚动并钉住当前屏（不重置 offset）。
     */
    private fun showPlanLines(lines: List<Pair<String, String>>, await: Boolean) {
        val container = listView ?: return
        val changed = lines != scrollLines
        if (changed) {
            stopAutoScroll()
            scrollLines = lines
            val maxOffset = (lines.size - LIST_VISIBLE_ROWS).coerceAtLeast(0)
            if (scrollOffset > maxOffset) scrollOffset = maxOffset
            val nowIdx = lines.indexOfFirst { it.first == "now" }
            if (nowIdx >= 0 && nowIdx !in scrollOffset until (scrollOffset + LIST_VISIBLE_ROWS)) {
                scrollOffset = (nowIdx - LIST_VISIBLE_ROWS / 2).coerceIn(0, maxOffset)
            }
        }
        // 容器高度 = 可见行数 × 行高（固定高度 + clipChildren 是滚动裁剪的硬保证；
        // 行数 ≤ 5 时贴合内容，不留空行）
        val visible = minOf(lines.size, LIST_VISIBLE_ROWS)
        val h = (dp(LIST_ROW_HEIGHT_DP) * visible).toInt()
        if (!currentMorphList) {
            // 单行 → 清单：卡身形变展开（底边不动、卡头不动，顶边上移）
            currentMorphList = true
            animateListHeight(0, h, thenGone = false)
        } else {
            container.visibility = View.VISIBLE
            val lp = container.layoutParams
            if (lp != null && lp.height != h) {
                lp.height = h
                container.layoutParams = lp
            }
        }
        container.translationY = 0f
        bindListRows()
        if (await) {
            // 确认态：停止滚动，钉住当前屏（用户拍板）
            stopAutoScroll()
        } else if (changed) {
            scheduleScroll(LIST_FIRST_HOLD_MS)
        } else if (!scrollScheduled && !scrollAnimating) {
            scheduleScroll(LIST_STEP_INTERVAL_MS)
        }
    }

    /** 按 [scrollOffset] 把所有行文本重绑（多绑 1 行作滚动动画的"下一行"peek） */
    private fun bindListRows() {
        val lines = scrollLines
        for (i in listRows.indices) {
            val idx = scrollOffset + i
            listRows[i].text = if (idx in lines.indices) lineText(lines[idx]) else ""
        }
    }

    /** 单行清单文本：`✓/→/·` 前缀 + 标题；done 暗绿删除线 / now 亮绿加粗 / todo 0.72 暗绿 */
    private fun lineText(line: Pair<String, String>): CharSequence {
        val (status, title) = line
        // 前缀由本端统一加（计划清单与决策清单共用）：done=✓ / now=→ / sel=☑ / todo=·
        val (prefix, color) = when (status) {
            "done" -> "\u2713 " to COLOR_DIM
            "now" -> "\u2192 " to COLOR_TEXT
            "sel" -> "\u2611 " to COLOR_TEXT   // ☑ 方框：与 done 的 ✓ 形成形状差异
            else -> "\u00b7 " to COLOR_TODO
        }
        val raw = prefix + title
        val ss = SpannableStringBuilder(raw)
        ss.setSpan(ForegroundColorSpan(color), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(AbsoluteSizeSpan(LIST_SP.toInt(), true), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (status == "sel") {
            // 勾选态：粗体 + 下划线，与 done 的删除线形成形状差异（单色绿屏上区分度）
            ss.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(android.text.style.UnderlineSpan(), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else if (status == "done") {
            // 删除线只压标题（前缀 ✓ 本身不划掉）
            if (raw.length > prefix.length) {
                ss.setSpan(
                    android.text.style.StrikethroughSpan(),
                    prefix.length, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        } else if (status == "now") {
            ss.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return ss
    }

    /**
     * 清单态头行：label（亮 9sp）+ 进度或短状态（暗 8sp）。
     * - 详情是短状态（如「待批准」≤4 字且不含 `/`）→ 原样显示；
     * - 否则显示 `已完成/总步数`（手机侧 detail 是「2/5 · 当前步」，塞单行太长）。
     */
    private fun planHeaderText(f: AiChannel.ProcessStepFrame, lines: List<Pair<String, String>>): CharSequence {
        val label = f.label.ifEmpty { "执行计划" }
        val ss = SpannableStringBuilder(label)
        ss.setSpan(ForegroundColorSpan(COLOR_TEXT), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(AbsoluteSizeSpan(LABEL_SP.toInt(), true), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val progress = "${lines.count { it.first == "done" }}/${lines.size}"
        val right = if (f.detail.isNotEmpty() && f.detail.length <= 4 && !f.detail.contains('/')) {
            f.detail
        } else {
            progress
        }
        val tail = "  " + right
        val start = ss.length
        ss.append(tail)
        ss.setSpan(ForegroundColorSpan(COLOR_DIM), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return ss
    }

    /** 排下一拍滚动（同一时刻至多一拍；清单不够一屏不排） */
    private fun scheduleScroll(delayMs: Long) {
        core.mainHandler.removeCallbacks(autoScrollRunnable)
        scrollScheduled = false
        if (scrollLines.size <= LIST_VISIBLE_ROWS) return
        scrollScheduled = true
        core.mainHandler.postDelayed(autoScrollRunnable, delayMs)
    }

    /** 取消滚动（停止排程 + 取消在飞动画 + 归零位移） */
    private fun stopAutoScroll() {
        core.mainHandler.removeCallbacks(autoScrollRunnable)
        scrollScheduled = false
        scrollAnimating = false
        scrollAnimGen++
        listView?.animate()?.cancel()
        listView?.translationY = 0f
    }

    /**
     * 一卡多态形变（方案 §4）：在 220ms 内把清单卡身高度从 [fromH] 动画到 [toH]。
     * 底边锚定（Gravity.BOTTOM）不动 ⇒ 卡身增高时顶边上移、卡头（dot/icon/text）位置恒定，
     * 视觉上是同一张卡原地长高，而不是换成另一张卡。每帧 relayoutWindow 让 overlay 跟随测量。
     *
     * @param thenGone 动画结束后是否把 listView 设 GONE（单行收起用）
     */
    private fun animateListHeight(fromH: Int, toH: Int, thenGone: Boolean) {
        morphAnimator?.cancel()
        val container = listView ?: return
        container.visibility = View.VISIBLE
        container.layoutParams?.let { lp -> lp.height = fromH; container.layoutParams = lp }
        morphAnimator = android.animation.ValueAnimator.ofInt(fromH, toH).apply {
            duration = MORPH_ANIM_MS
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Int
                container.layoutParams?.let { lp -> lp.height = v; container.layoutParams = lp }
                relayoutWindow()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (thenGone) {
                        container.visibility = View.GONE
                        relayoutWindow()
                    }
                }
            })
            start()
        }
        Log.i(TAG, "morph list height $fromH -> $toH in ${MORPH_ANIM_MS}ms (thenGone=$thenGone)")
    }

    /** 清单 → 单行：卡身高度平滑收缩到 0 再隐藏（不瞬间 removeView） */
    private fun morphToCompact() {
        val container = listView ?: return
        val h = container.layoutParams?.height ?: 0
        currentMorphList = false
        if (h <= 0) {
            container.visibility = View.GONE
            relayoutWindow()
            return
        }
        animateListHeight(h, 0, thenGone = true)
    }

    /**
     * 上移 1 行：整块清单 250ms ease-out 上移一个行高（第 6 行 peek 进入窗内），
     * 动画结束瞬间重绑（offset+1，位移归零）—— 视觉上就是"滚了一行"。
     */
    private fun animateScrollOneRow() {
        val container = listView ?: return
        if (container.visibility != View.VISIBLE) return
        scrollAnimating = true
        val gen = ++scrollAnimGen
        val rowPx = dp(LIST_ROW_HEIGHT_DP)
        container.animate()
            .translationY(-rowPx)
            .setDuration(LIST_SCROLL_ANIM_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                if (gen != scrollAnimGen) return@withEndAction
                container.translationY = 0f
                scrollAnimating = false
                if (box == null) return@withEndAction
                val maxOffset = (scrollLines.size - LIST_VISIBLE_ROWS).coerceAtLeast(0)
                if (scrollOffset < maxOffset) scrollOffset++
                bindListRows()
                scheduleScroll(LIST_STEP_INTERVAL_MS)
            }
            .start()
    }

    private fun markDone(failed: Boolean) {
        if (box == null) return
        // 轮次结束：状态圆点落终态（OK 暗实心 / FAILED 暗圆环），随后延迟收起。
        // done 帧不带 label，不编造"共 N 步"。
        statusDot?.background = statusDotDrawable(if (failed) "FAILED" else "OK")
        core.mainHandler.postDelayed(collapseRunnable, COLLAPSE_DELAY_MS)
        Log.i(TAG, "process timeline: done (failed=$failed), collapse in ${COLLAPSE_DELAY_MS}ms")
    }

    // ──────────────────────────────────────────────
    //  步骤类型图标
    // ──────────────────────────────────────────────

    /**
     * 把当前步骤的类型图标写进圆点后的图标位（v4.10：VectorDrawable，替代子集字体）。
     *
     * 三种「不画」的情况都收敛到 [View.GONE]（不留空白、也不留豆腐块）：
     * 1. [stepIconId] 返回 null（icon 与 kind 都未知）；
     * 2. drawable 加载失败（装机漏打包 ic_step_*.xml 等）；
     * 3. iconId 不在 [STEP_ICONS] 表内（手机端比本端新、资源没跟上）——退回 kind 兜底。
     *
     * 颜色随 [state]：运行中/确认态亮绿，完成与失败暗绿（与状态圆点同一套语义）。
     */
    private fun applyStepIcon(icon: String, kind: String, state: String) {
        val v = iconView ?: return
        val id = stepIconId(icon, kind) ?: run {
            v.visibility = View.GONE
            return
        }
        val drawable = runCatching {
            @Suppress("DiscouragedApi")
            service.resources.getDrawable(STEP_ICONS.getValue(id), service.theme)
        }.onFailure {
            Log.e(TAG, "step icon drawable load failed: $id", it)
        }.getOrNull() ?: run {
            v.visibility = View.GONE
            return
        }
        v.setImageDrawable(drawable)
        val color = if (state == "RUNNING" || state == "AWAITING_CONFIRM") COLOR_TEXT else COLOR_DIM
        v.setColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN)
        v.visibility = View.VISIBLE
    }

    /**
     * 文字内容（v5.0 **单行**，用户 2026-10-15 要求「不要换行，框根据文字变长」）：
     * label（亮 9sp）+ 两空格 + detail（暗 8sp，截断防长 token）。
     * 两级颜色与字号用 Spannable 分段设——单色单字号 TextView 做不出层级。
     *
     * ⚠️ 不再用 `\n` 把 detail 另起一行：多行块会让行内居中的圆点/图标对到
     * **两行的中点**而不是 label 行（即用户实拍的「圆点图标字错位」）；
     * 单行后三者天然同一条中线，与手机端排版一致。
     */
    private fun bodyText(f: AiChannel.ProcessStepFrame): CharSequence {
        val label = f.label.ifEmpty { "处理中" }
        val ss = SpannableStringBuilder(label)
        ss.setSpan(ForegroundColorSpan(COLOR_TEXT), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(AbsoluteSizeSpan(LABEL_SP.toInt(), true), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (f.detail.isNotEmpty()) {
            val limit = if (f.state == "AWAITING_CONFIRM") MAX_DETAIL_COLS_CONFIRM else MAX_DETAIL_COLS
            val detail = "  " + f.detail.take(limit)
            val start = ss.length
            ss.append(detail)
            ss.setSpan(ForegroundColorSpan(COLOR_DIM), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ss
    }

    /**
     * 确认态独立行：完整参数 + 操作提示。提示优先读手机端下发的 [ProcessStepFrame.hint]
     * （2026-12-11：ask_user 二选一带选项原文「[点头]A [摇头]B」），空串回退工具确认缺省
     * 「[点头]允许 [摇头]取消」—— 旧手机端不下发第 9 字段，缺省永远可用。
     */
    private fun confirmText(f: AiChannel.ProcessStepFrame): CharSequence {
        val ss = SpannableStringBuilder()
        if (f.lines.isNotEmpty()) {
            // 多行清单确认态（2026-12-17）：头行已带「待批准」+ 清单占 5 行，参数行省略，
            // 只留一行操作提示（控高：5 行清单 + 头行 + 提示 ≈ 137px，顶边 ~328px 不压正文）
            val hint = "  " + f.hint.ifEmpty { "[点头]允许  [摇头]取消" }
            ss.append(hint)
            ss.setSpan(ForegroundColorSpan(COLOR_DIM), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return ss
        }
        if (f.detail.isNotEmpty()) {
            ss.append("  " + f.detail.take(MAX_DETAIL_COLS_CONFIRM))
            ss.setSpan(ForegroundColorSpan(COLOR_DIM), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(AbsoluteSizeSpan(DETAIL_SP.toInt(), true), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val hint = "\n  " + f.hint.ifEmpty { "[点头]允许  [摇头]取消" }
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
    private fun trackDotDrawable(solid: Boolean, color: Int, sizeDp: Float = STATUS_DOT_DP): GradientDrawable =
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

    /** 面板底：确认态暗绿，其余纯黑；统一圆角 + 亮绿描边（边框不能少）。 */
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

        val dot = View(service).apply {
            background = statusDotDrawable("RUNNING")
            layoutParams = LinearLayout.LayoutParams(
                dp(STATUS_DOT_DP).toInt(),
                dp(STATUS_DOT_DP).toInt(),
            )
        }
        // 步骤类型图标：Material Outlined 矢量 drawable（v4.10 起）；初始 GONE
        //（首个帧到达才按 icon/kind 显示）。⚠️ 放在 GONE 而非 INVISIBLE：
        // 无图标时完全不占宽（icon 缺失是正常情况，见 applyStepIcon）。
        val icon = ImageView(service).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                dp(ICON_WIDTH_DP).toInt(),
                dp(ICON_WIDTH_DP).toInt(),
            ).apply { marginStart = dp(DOT_ICON_GAP_DP).toInt() }
        }
        val text = TextView(service).apply {
            textSize = LABEL_SP
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_TEXT)
            // v5.0 单行卡：宽度随文字增长（窗口 WRAP_CONTENT），封顶防出屏、超宽省略号。
            // ⚠️ maxLines=1 是「不换行」的硬保证——Spannable 文本里即使混入控制字符也不会折行。
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(TEXT_MAX_WIDTH_DP).toInt()
            // ⚠️ 单行**不设行距**：lineSpacing 会在字形下方留空（含末行），
            // 行内居中时文字整体偏上——正是「圆点/图标/字错位」的来源之一。
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(DOT_TEXT_GAP_DP).toInt() }
        }
        val mainRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(PANEL_PAD_TOP_DP).toInt(), 0, 0)
            addView(dot)
            addView(icon)
            addView(text)
        }
        val confirm = TextView(service).apply {
            textSize = DETAIL_SP
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(COLOR_DIM)
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
            // 缩进对齐主行**文字起点**：圆点 + 圆点-图标字位 + 图标位 + 图标-文字字位
            // （v5.1 图标常态可见，按图标可见的起点算；无图标帧缩进略深，视觉可接受）
            setPadding(
                (dp(STATUS_DOT_DP + DOT_ICON_GAP_DP + ICON_WIDTH_DP + DOT_TEXT_GAP_DP)).toInt(),
                dp(2f).toInt(), 0, 0,
            )
        }
        // 清单区（2026-12-17）：固定宽度 + 固定行高 + 裁剪切窗（5 行可见），
        // 默认 GONE（普通步骤单行卡完全不受影响）。多建 1 行 peek：滚动上移时下一行先露头。
        val rowHeightPx = dp(LIST_ROW_HEIGHT_DP).toInt()
        val list = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                dp(LIST_WIDTH_DP).toInt(),
                rowHeightPx * LIST_VISIBLE_ROWS,
            ).apply {
                // 缩进对齐主行文字起点（与 confirm 的缩进同一算法）
                marginStart = (dp(STATUS_DOT_DP + DOT_ICON_GAP_DP + ICON_WIDTH_DP + DOT_TEXT_GAP_DP)).toInt()
                topMargin = dp(1.5f).toInt()
            }
        }
        val rows = (0 until LIST_VISIBLE_ROWS + 1).map {
            TextView(service).apply {
                textSize = LIST_SP
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(COLOR_DIM)
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    rowHeightPx,
                )
            }
        }
        rows.forEach { list.addView(it) }
        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground(false)
            setPadding(
                dp(PANEL_PAD_H_DP).toInt(), dp(PANEL_PAD_TOP_DP).toInt(),
                dp(PANEL_PAD_H_DP).toInt(), dp(PANEL_PAD_BOTTOM_DP).toInt(),
            )
            addView(mainRow)
            addView(list)
            addView(confirm)
        }
        // 位置：坐在官方对话页底部功能行（「滑动翻页 / 双击退出」实测 top=471px）上方。
        // Gravity.BOTTOM 的 y 是「距屏幕底边的像素偏移」= 屏高 - 卡片底边。
        // v5.0：宽高都 WRAP_CONTENT——宽随文字增长（用户「框根据文字变长」），高随行数；
        // 底边锚定不动 ⇒ 顶边随内容自动上下。⚠️ 内容变化后必须 [relayoutWindow] 强制重测：
        // overlay 窗口在内容缩小时不自动收缩，表现为「框比内容矮/宽半个字」（2026-10-15 实拍）。
        val screenH = service.resources.displayMetrics.heightPixels
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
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
        windowParams = params
        statusDot = dot
        iconView = icon
        textView = text
        confirmView = confirm
        listView = list
        listRows = rows
        Log.i(TAG, "process timeline panel created")
        return true
    }

    /**
     * 内容变化后强制重测窗口（v5.0）。
     *
     * 为什么必须：`TYPE_APPLICATION_OVERLAY` + WRAP_CONTENT 的窗口在视图内容**缩小**时
     * 不会自动收缩（Android overlay 已知行为），上一帧的窗口尺寸会残留 —— 实拍表现为
     * 「框比内容矮半个字 / 宽一截」。updateViewLayout 用同一份 params 触发 WindowManager
     * 重新 measure，尺寸立即对齐内容。
     */
    private fun relayoutWindow() {
        val panel = box ?: return
        val p = windowParams ?: return
        runCatching { wm?.updateViewLayout(panel, p) }
            .onFailure { Log.w(TAG, "updateViewLayout(process timeline) failed: ${it.message}") }
    }

    private fun hide() {
        core.mainHandler.removeCallbacks(collapseRunnable)
        stopAutoScroll()
        morphAnimator?.cancel()
        morphAnimator = null
        currentMorphList = false
        box?.let { panel -> runCatching { wm?.removeView(panel) } }
        box = null
        windowParams = null
        statusDot = null
        iconView = null
        textView = null
        confirmView = null
        listView = null
        listRows = emptyList()
        scrollLines = emptyList()
        scrollOffset = 0
        Log.i(TAG, "process timeline panel hidden")
    }
}
