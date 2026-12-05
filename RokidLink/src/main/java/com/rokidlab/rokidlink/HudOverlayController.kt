package com.rokidlab.rokidlink

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.rokid.cxr.Caps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 生成式 HUD 悬浮层控制器（v2：宏实例参数 / 属性表达式 / fall 位移动画 / text 纵排，2026-10-21）。
 *
 * 手机端对话里经 `glass_hud` 工具生成场景 DSL（规范 docs/hud-dsl.md），经
 * [AiChannel.TOPIC_HUD_CTRL] 下发，本控制器解析为元素列表并全屏 overlay 渲染：
 *  - `try`：60s 试戴自动收起；`apply`：常驻直到 hide；`hide`：收起。
 *  - 单槽位：新场景直接顶掉旧场景（与图片层独立，不与歌词/图片层互抢窗口）。
 *  - 全屏 `TYPE_APPLICATION_OVERLAY` 但 NOT_TOUCHABLE/NOT_FOCUSABLE：纯展示，
 *    不改变顶层 resumed 身份（KeyButtonService 类注释铁律）。
 *
 * ⚠️ 解析与绘制逻辑与 phone-app `HudDsl` / `HudRenderer` **同源双副本**（两模块无共享
 * 依赖，docs/hud-dsl.md 是单一事实源）：改字段/护栏/区域表/画法必须两端同步，否则
 * 「手机预览一回事、眼镜渲染另一回事」。
 *
 * 动画模型：最多 48 个动画元素，**单个 ticker**（ValueAnimator 线性空转）驱动
 * [HudView.tMs]，每个元素按 elapsed 自算相位 —— 不给每个元素建 Animator，帧内
 * invalidate 次数恒为 1。无动画场景只画一帧（静态，零持续开销）。
 *
 * 结构说明：绘制函数（[HudOverlayController.Companion.drawEl] 等）放在 companion ——
 * 嵌套类 [HudView]（非 inner）无法访问外部类实例成员，companion 成员对嵌套类可见；
 * phone-app 侧 HudRenderer 是 object 无此问题。
 */
/**
 * as=spark 历史环形缓冲（2026-10-27；与 phone-app HudDsl.SparkBuf 同源同步——
 * 时间采样节流 + 环形覆盖 + 缺数据记 NaN 缺口，行为必须逐字节一致）。
 * 每 [INTERVAL_MS] 采一笔；首帧立即采样；缺数据记 NaN 绘制时断线；纯 Kotlin 零依赖。
 */
private class SparkBuf {
    private val vals = FloatArray(POINTS) { Float.NaN }
    private var head = -1
    private var count = 0
    private var lastSampleMs = Long.MIN_VALUE

    fun sample(nowMs: Long, v: Double?) {
        if (lastSampleMs != Long.MIN_VALUE && nowMs - lastSampleMs < INTERVAL_MS) return
        lastSampleMs = nowMs
        head = (head + 1) % POINTS
        vals[head] = v?.toFloat() ?: Float.NaN
        if (count < POINTS) count++
    }

    fun size(): Int = count

    /** 按旧→新顺序遍历窗口；i = 窗口内序号，v = 值（可能 NaN=缺口） */
    fun forEach(action: (i: Int, v: Float) -> Unit) {
        for (k in 0 until count) {
            val idx = (head - count + 1 + k + POINTS * 2) % POINTS
            action(k, vals[idx])
        }
    }

    companion object {
        const val POINTS = 32
        const val INTERVAL_MS = 1000L
    }
}

internal class HudOverlayController(    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    // ── 元素模型（扁平，坐标已换算为屏幕绝对值）──

    /** 单个动画描述（与 phone-app HudDsl.Anim 同源同步；phase 0-360 周期内偏移）。
     *  2026-10-26 时间编排：delay 起始延迟秒（延迟期内元素停在首帧态）；
     *  once=true 只播一个周期后冻结在终态（渲染端把有效时间钳到 period） */
    private class Anim(
        val type: String,
        val period: Float,
        val phase: Float = 0f,
        val reverse: Boolean = false,
        val orbitR: Float = 100f,
        val amp: Float = 0.3f,
        val speed: Float = 30f,
        val delay: Float = 0f,
        val once: Boolean = false,
        /** 缓动（2026-10-30；与手机端 HudDsl.Anim.ease 同步）：linear=默认；约束见 parseAnims */
        val ease: String = "linear",
        /**
         * 循环次数（2026-12-04 v4 与 glass-theme/Lab 手机端同步）：0 = 无限循环（缺省，
         * 历史行为逐位不变）；N>0 = 播 N 个周期后冻结。渲染端 animT 把有效时间钳到
         * period×N；与 once 二选一（loop:1 等价 once:true）。
         */
        val loop: Int = 0,
        /**
         * fall 位移方向（2026-12-04 v4 与两端同步）：屏幕数学角 0=右/90=下（缺省，历史
         * 行为逐位不变）/180=左/270=上。垂直回绕=zoneH；其余方向回绕=zone 对角线。
         */
        val dir: Float = 90f,
        /** sway 往复振幅（2026-12-04 v4.1 与两端同步）：位移 = dx·sin(2π·prog) ∈ [−dx,+dx] */
        val dx: Float = 0f,
        val dy: Float = 0f,
    )

    private class El {
        var type = ""
        var x = 0f
        var y = 0f
        var x2 = 0f
        var y2 = 0f
        var r = 0f
        /** 椭圆 x/y 半径（circle 专属；缺省 0 = 用 r） */
        var rx = 0f
        var ry = 0f
        var w = 0f
        var h = 0f
        /** rect 圆角半径 px */
        var radius = 0f
        var start = 0f
        var sweep = 0f
        var sides = 0
        /** v2.1 polygon 任意顶点（2026-10-30）：pts 局部顶点对（相对 x,y）；null=正多边形模式。与手机端 HudDsl.El 同步 */
        var pts: FloatArray? = null
        var pathData: String? = null
        var pathDx = 0f
        var pathDy = 0f
        // ── path 预构建缓存（2026-12-04 性能修复）──
        // 症状：精细资产（d 78KB / 23483 token）每帧重建 Path ⇒ 仅 token 化就 25ms（PC 上，
        // 已超 60fps 预算 151%），眼镜端帧率塌到个位数，环「停一会转一下」。
        // 语义：pathData 是静态的（EXPR_ATTRS 不含 d）⇒ 解析期建一次即可；但 pathDx/pathDy
        // 来自 x/y 且 x/y 可写 expr，故用 pathCdx/pathCdy 记录构建时的基准，运行时比对
        // （不一致说明 expr 改了位置，需重建，此时退回逐次构建保正确）。
        var pathObj: android.graphics.Path? = null
        var pathCdx = Float.NaN
        var pathCdy = Float.NaN
        var stroke = 3
        var fillInk = -1
        var width = 1f
        var opacity = 1f
        /** 霓虹光晕半径 px（0=关；与手机端 HudDsl.El.glow 同源同步 2026-11-19） */
        var glow = 0f
        var dashOn = 0f
        var dashOff = 0f
        var step = 48f
        var major = 3
        var interval = 3f
        /** 组合动画（≤2 个，与手机端 HudDsl.El.anims 同源同步）；空 = 无动画 */
        var anims: List<Anim> = emptyList()
        // text 专用（与手机端 HudDsl.El 同源同步）
        var text: String? = null
        var size = 24f
        var align = "left"
        // bind 数据绑定（与手机端同步）
        var bindKey: String? = null
        var bindAs: String? = null
        /** as=count 的 dot 行容量（x → 区域右缘按 step 均分，钳 1..16） */
        var maxDots = 0
        /** as=bar 的 rect 比例填充墨色档（0–3，默认 3；仅 as=bar 生效；与手机端同步） */
        var barFill = 3
        /**
         * 比例映射满量程（as=sweep/count/bar/progress 的 100% 基准，2026-10-25 P1-2）：
         * percent 键恒 100；number 键量程各异（km/h、度、步数）须显式 bind.max；非比例映射 = 0。
         */
        var bindMax = 0f
        /**
         * as=text 的显示模板（2026-10-26）："{v}" = 显示值占位符，如 "{v} km/h"。
         * 仅 as=text 支持；≤MAX_TEXT_CHARS；必须含 {v} 且不得含其他花括号（与手机端同步）。
         * 渲染端替换后超 20 字符再截一刀。
         */
        var bindFormat: String? = null
        /**
         * bind.fadeMs 淡出（2026-10-29 歌词逐字数据流配套；与手机端 HudDsl.El 同步）：
         * >0 时元素自「键值变化锚点」起线性淡出，alpha = 1 - (now-锚点)/fadeMs
         * （锚点 = 数据到达时刻，handleData 记 anchorMap）。0 = 不淡出；解析期钳 100..10000ms。
         */
        var bindFadeMs = 0f
        /**
         * color（2026-10-30 方案 A 彩色预留，与手机端 HudDsl.El.color 同步）：
         * HudSceneParser.colorParse 结果（token 名或 #RRGGBB → ARGB）；-1 = 未设（用墨量档）。
         * 当前单绿硬件按亮度降级映射墨档（inkFor），彩屏硬件到位后直用原色——主题零改动。
         */
        var color = -1
        /**
         * grad 线性渐变（2026-10-30，与手机端 HudDsl.El 同步）：解析期定型的 from/to ARGB
         * （-1 = 未设）+ 角度。grad 存在即启用填充（覆盖 fillInk 平涂，描边不变）；
         * 仅 rect/circle/dot/polygon/path。angle = 屏幕数学角度（y 向下）：90=上→下（缺省）。
         */
        var gradFrom = -1
        var gradTo = -1
        var gradAngle = 90f
        /** text 专属：空心字（描边填充；描边宽 = size/14，随字号缩放） */
        var hollow = false
        /**
         * text 专属字体样式（2026-10-30 v2.4；与手机端 HudDsl.El.font 同步）：
         * null = 系统默认；"mono" / "bold" / "italic" / "bolditalic"。只做样式不做字体族
         * （绿屏仅一套可用中文字体，指定族名会回退导致预览/真机不一致）。
         */
        var font: String? = null
        /**
         * text 专属：marquee 裁剪窗口宽 px（2026-10-30 v2.3；仅 marquee 动画消费；与手机端 HudDsl.El.mw 同步）。
         * 0 = 缺省滚到有效区域右缘（zoneCx + zoneW/2，含 use 偏移）；>0 时窗口 = [x, x+mw)。
         * 解析期钳 [40, 480]——窗口太窄字都出不来，钳下限防模型写 1px 静默吞字。
         */
        var mw = 0f
        /**
         * content 插值（2026-10-30 v2.4 字符串域 expr；与手机端 HudDsl.El 同步）：
         * "FPS {expr:floor(t*10)%60}" → lits（n+1 段字面量）+ tplNodes（n 个表达式），渲染端每帧拼接。
         * null = 无插值。与 bind as=text 互斥（bind 优先）。
         */
        var tplLits: List<String>? = null
        var tplNodes: List<HudExpr.Node?>? = null
        // as=offset 数据位移（2026-10-26 IMU 眼动/视差；与其余映射共用同一个 bind 对象；与手机端同步）：
        //  key → 主轴（按 axis，默认 x）、key2 → 另一轴（可选，须与 key 不同的数值键）；
        //  amp = 满量程最大位移 px（|amp| 1..160，负值=反向）；max = 数值满量程（与比例映射同规则）。
        var bindAxis = "x"
        var bindKey2: String? = null
        var bindAmp = 0f
        // bindOn 条件显隐（解析期拆成 key/op/值三元，渲染端零解析；与手机端 HudDsl.El 同步）：
        //  - 两段 "enum键:值"：op=null 相等比较（link/ai_state）
        //  - 三段 "数值键:op:值"：op ∈ </<=/>/>=/==/!=（percent/number 键）
        var bindOn: String? = null
        var bindOnKey: String? = null
        var bindOnOp: String? = null
        var bindOnVal: String? = null
        var bindOnCmp: Float = 0f
        /** image 元素：登记的资源 id（hud_image 工具下发，缓存见 HudOverlayController.imageOf） */
        var imageId: String? = null
        // image 专属蒙版/混合（2026-10-25 P1-3；仅 image 支持，解析期白名单校验；与手机端同步）
        /** mask="circle"：圆形蒙版（直径=min(w,h)，随 scale 呼吸；占位框仍是矩形） */
        var mask: String? = null
        /** blend="screen"：位图与已绘墨线 Screen 叠印（黑区透出下层线稿，亮区加亮） */
        var blend: String? = null
        // use 组级变换（宏内元素继承，与手机端同步）
        var useRot = 0f
        var useMirror = false
        /** 组变换锚点 = use 定位点（use 自身 zone 原点 + x/y + dx/dy） */
        var pivX = 0f
        var pivY = 0f
        // ── v2（与手机端 HudDsl.El 同源同步）──
        /** 元素所在 zone 宽/高（expr 求值 env 的 w/h；fall 循环位移周期） */
        var zoneW = 0f
        var zoneH = 0f
        /** 元素 base = 区域中心 + use 累计偏移（中心原点坐标系基准；expr 覆盖 x/y 时加回它） */
        var zoneCx = 0f
        var zoneCy = 0f
        /** text dir:"down"：逐字符纵向排列 */
        var dirDown = false
        // ── v3 表达力扩展（2026-10-30 三批；与手机端 HudDsl.El 同步）──
        /** image 专属：绕框中心自转角度（度，-360..360，默认 0；mask/blend 随转） */
        var imgRot = 0f
        /** text 专属：弧排半径 px（>0 顶弧外凸、<0 底弧内凹，0=普通横排；|arcR| 钳 [24,400]） */
        var arcR = 0f
        /** image 专属：帧序列（2–4 个已登记 hud_image id；非空时忽略 imageId，按 frameMs 循环换帧） */
        var frames: List<String>? = null
        /** 帧序列每帧时长 ms（钳 [60,5000]，默认 250） */
        var frameMs = 250f
        /** 属性表达式 AST（attr → 编译结果；空 = 无表达式。运行时每帧求值覆盖静态值） */
        var exprs: Map<String, HudExpr.Node> = emptyMap()
        // ── video（2026-11-25）：透明视频元素（hud_video 登记的资源引用；与手机端 HudDsl.El 同步）──
        /** video 专属：已登记的视频资源 id */
        var videoId: String? = null
        /** video 专属：是否循环（缺省 true） */
        var videoLoop = true
        /** video 专属：播放倍速（钳 [0.25,4]） */
        var videoSpeed = 1f
        // ── v4 group 展开结果（2026-12-04；与 glass-theme HudEngine.El / 手机端 HudDsl.El 同步）──
        /** 组级动画（白名单 spin/orbit/scale/fade/pulse；非空 = 本元素是 group 展开出的子元素） */
        var grpAnims: List<Anim> = emptyList()
        /** 组静态旋转角（度，绕组定位点） */
        var grpRot = 0f
        /** 组静态缩放（缺省 1） */
        var grpScale = 1f
        /** 组水平镜像（绕 x=pivX 翻转） */
        var grpMirror = false
        /** 组旋转/缩放的定位点（展开时已换算成屏幕绝对坐标） */
        var grpPivX = 0f
        var grpPivY = 0f
        // ── v4 window 时间窗（2026-12-04）：仅在 [winStart, winEnd) 秒可见 ──
        /** 起始秒；<0 = 无时间窗（元素始终可见，历史行为） */
        var winStart = -1f
        /** 结束秒 */
        var winEnd = -1f
    }

    private class Scene(
        val scanline: Float,
        val grid: Float,
        val gridOpacity: Float,
        val elements: List<El>,
    ) {
        /** 是否存在逐帧动画（决定要不要跑 ticker；expr 元素也随 t 变化） */
        val hasAnim: Boolean
            get() = elements.any {
                it.anims.isNotEmpty() || it.type == "ping" || it.exprs.isNotEmpty() || it.bindFadeMs > 0f
            }

        /** 存在走秒绑定（无逐帧动画也需 ticker 按秒重绘：timer/calendar_next 本地走秒） */
        val hasTickingBind: Boolean
            get() = elements.any {
                it.bindKey == "timer" || it.bindKey == "calendar_next" ||
                    it.bindKey in HudSceneParser.LOCAL_CLOCK_KEYS
            }

        /** 绑定 head IMU 键（as=offset 眼动/视差；决定要不要挂 SensorManager，见 HeadTracker） */
        val needsHead: Boolean
            get() = elements.any { it.bindKey in HudSceneParser.BIND_HEAD_KEYS || it.bindKey2 in HudSceneParser.BIND_HEAD_KEYS }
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
            "use", "brackets", "ruler", "ping", "text", "image", "repeat",
            // video（2026-11-25；与手机端 HudDsl.KNOWN_TYPES 同步）
            "video",
            // group（2026-12-04 v4 补齐；与 glass-theme/Lab 手机端同步）
            "group",
        )
        private val KNOWN_ANIMS = setOf(
            "spin", "orbit", "pulse", "fade", "scale", "glow", "dashFlow", "fall", "marquee",
            // v4.1（2026-12-04 与 glass-theme/Lab 手机端同步）：sway 往复振荡
            "sway",
        )
        /** group.anim 白名单（canvas 变换/透明度可整组应用的五类；与手机端 GROUP_ANIMS 同步） */
        private val GROUP_ANIMS = setOf("spin", "orbit", "scale", "fade", "pulse")
        /** group 元素允许的字段（错误消息即说明书；与手机端 GROUP_KEYS 同步） */
        private val GROUP_KEYS = setOf("type", "x", "y", "zone", "rot", "mirror", "scale", "anim", "children", "window")
        /** group.children 元素数上限（2026-12-04 v4；展开后仍受 MAX_ELEMENTS 兜底） */
        private const val MAX_GROUP_CHILDREN = 16
        /** anim.ease 合法值（2026-10-30；与手机端 HudDsl.KNOWN_EASE 同步） */
        private val KNOWN_EASE = setOf("linear", "in", "out", "inout", "back")
        /** 连续流动动画：加缓动必在循环点产生速度断裂 → 一律拒绝（与手机端同步） */
        private val FLOW_ANIMS = setOf("marquee", "fall", "dashFlow")
        /** content 插值（2026-10-30 v2.4；与手机端 HudDsl 同源）：`{expr:算式}` 占位符 */
        private const val TPL_OPEN = "{expr:"
        /** content 插值段上限（≤4 个） */
        private const val MAX_TPL_SEGMENTS = 4
        /** content 含插值时的源文本长度上限（算式段源码另受 MAX_EXPR_CHARS 约束） */
        private const val MAX_TPL_CHARS = 40
        /** text.font 可选样式（不做字体族；与手机端 FONT_STYLES 同源） */
        private val FONT_STYLES = setOf("mono", "bold", "italic", "bolditalic")
        /** 自定义字体引用前缀（2026-10-30；与手机端 HudDsl.FONT_CUSTOM_PREFIX 同源）：font:"font:名字" */
        const val FONT_CUSTOM_PREFIX = "font:"
        // scale 适用元素 / dashFlow 不适用元素（与手机端 HudDsl 同步）
        private val SCALE_TYPES = setOf("circle", "rect", "dot", "polygon")
        private val NO_DASHFLOW_TYPES = setOf("dot", "text", "ping", "image", "video")
        /** path 支持的指令集（v2.1 加 A=SVG 椭圆弧端点式；小写相对指令不支持。与手机端 HudDsl 同步） */
        private val ALLOWED_PATH_CMDS = "MLHVQCZA"
        /** polygon.pts 顶点上限（2026-10-30 v2.1；与手机端 HudDsl.MAX_PTS 同步） */
        private const val MAX_PTS = 16
        /** grad 渐变适用元素（2026-10-30 线性渐变，与手机端 HudDsl.GRAD_TYPES 同步）：可填充类型 */
        private val GRAD_TYPES = setOf("rect", "circle", "dot", "polygon", "path")
        // ── v2 宏实例参数（docs/hud-dsl-framework.md §1；与手机端 HudDsl 同步）──
        /** 单宏定义 p.* 引用处上限 */
        private const val MAX_MACRO_PARAM_REFS = 12
        /** 单个 use 的 p 对象键数上限 */
        private const val MAX_USE_PARAMS = 6
        /** 宏参数引用前缀："p.名字"（use 未提供且无缺省 → 拒绝）或 "p.名字|缺省数字" */
        private const val PARAM_PREFIX = "p."
        /** 宏参数名规则 */
        private val PARAM_NAME = Regex("[a-z][a-zA-Z0-9]{0,11}")
        /** 允许参数化的属性（数值字段 + dash 数组 + anim 对象/数组）；其余字段出现 p.* 解析期拒绝 */
        private val P_SUBST_KEYS = setOf(
            "x", "y", "x2", "y2", "r", "rx", "ry", "w", "h", "opacity", "glow", "size", "start", "sweep",
            "stroke", "sides", "width", "radius", "step", "major", "interval", "dx", "dy", "rot",
            "orbitR", "amp", "speed", "period", "phase", "delay", "dash", "anim", "mw",
            // 2026-10-30 v2.4 字符串域参数（与手机端 P_SUBST_KEYS 同源）：颜色/字体/蒙版/混合是
            // 枚举或 token 字符串，p 值可为字符串；grad.from/to 经 substParams 递归进入；ease 缓动枚举
            "color", "font", "mask", "blend", "from", "to", "ease",
        )
        /** P_SUBST_KEYS 中按数字替换的字段（其余为枚举/颜色字符串；expr 只能落在数值字段） */
        private val NUMERIC_SUBST_KEYS = P_SUBST_KEYS - setOf("color", "font", "mask", "blend", "from", "to", "ease")
        // bind 白名单（docs/hud-dsl.md「数据绑定」同表；与手机端 HudDsl 同步。
        // 非 private：companion 渲染端的 bind 取值解释要读）
        val BIND_PERCENT_KEYS = setOf("battery_glass", "battery_phone")
        // enum 键：on 值 = link:connected / ai_state:busy / music:playing
        val BIND_ENUM_KEYS = setOf("link", "ai_state", "music")
        // number 键：timer/calendar_next = 秒数（锚点本地走秒），unread = 条数（不走秒）；
        // gps_speed = km/h、gps_bearing = 度（0–359）、steps = 今日步数（2026-10-25 P1-2）；
        // music_pos = 播放进度 0-100；mouth = 口型开合度 0-100（MouthHudFeed ~12Hz，2026-11-19）
        val BIND_NUMBER_KEYS = setOf(
            "timer", "calendar_next", "unread", "gps_speed", "gps_bearing", "steps",
            "clock_h", "clock_m", "clock_s", "music_pos", "mouth",
        )
        // head 键：眼镜端 IMU（2026-10-26 as=offset 用例；数据由本端 SensorManager 注入 dataMap，
        // 不走手机回环；head_yaw 右转=正 ±90°、head_pitch 抬头=正 ±90°；与手机端同步）
        val BIND_HEAD_KEYS = setOf("head_yaw", "head_pitch")
        // text 键：自由短文本（仅 as=text；值由手机端 hud_display 工具写入，≤20 字符）
        val BIND_TEXT_KEYS = setOf("tool_result", "clock_hm", "date_short", "weekday")
        /**
         * 本地时钟键（2026-10-30，⚠️ 与手机端 HudDsl.LOCAL_CLOCK_KEYS 同源同步）：不走数据通道、
         * 不占 ext 名额，渲染端按设备时钟现取——零流量零延迟、双端一致。绑定时按走秒键重绘。
         */
        val LOCAL_CLOCK_KEYS = setOf("clock_h", "clock_m", "clock_s", "clock_hm", "date_short", "weekday")
        // ext.* 动态数据键（2026-10-27 P1-2 插件数据生态入口；与手机端 HudDsl.isExtKey 逐字节同源）：
        // "ext." + [a-z][a-z0-9_]{0,15}，值由手机端 hud_display 的 data 参数写入，经 TOPIC_HUD_DATA
        // 下行（dataMap 通用存储自动承接）。语义归 number 类（比例映射须显式 bind.max）；
        // as=text 显示原值；bindOn 相等与阈值比较都支持。
        const val EXT_PREFIX = "ext."
        private val EXT_SUFFIX = Regex("[a-z][a-z0-9_]{0,15}")

        fun isExtKey(key: String): Boolean =
            key.startsWith(EXT_PREFIX) && key.length > EXT_PREFIX.length &&
                key.substring(EXT_PREFIX.length).matches(EXT_SUFFIX)
        private val KNOWN_BIND_AS = setOf("sweep", "count", "enum", "text", "bar", "progress", "offset", "spark")
        /** bindOn 阈值比较符（三段式 "数值键:op:值"；与手机端 HudDsl 同步） */
        private val BIND_ON_OPS = setOf("<", "<=", ">", ">=", "==", "!=")
        /** 可做阈值比较的键 = percent + number（enum 键只支持两段式相等比较） */
        private val BIND_NUMERIC_KEYS = BIND_PERCENT_KEYS + BIND_NUMBER_KEYS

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
            // 宏定义静态扫描：p.* 参数名校验 + 每宏引用处数上限（解析期护栏；与手机端同步）
            for ((mname, marr) in macros) scanMacroParams(marr, mname)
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
                // 顶层元素也过参数替换（空作用域）：顶层 p.* 引用会被拒绝（参数仅宏内生效）
                expand(
                    substParams(
                        sceneArr.optJSONObject(i) ?: throw IllegalArgumentException("scene[$i] 不是对象"),
                        emptyMap(),
                    ),
                    0, macros, out, anims, binds, 0f, 0f,
                )
            }
            if (out.isEmpty()) throw IllegalArgumentException("scene 为空")
            if (out.size > MAX_ELEMENTS) throw IllegalArgumentException("元素过多 ${out.size}")
            if (anims[0] > MAX_ANIMS) throw IllegalArgumentException("动画过多 ${anims[0]}")
            // 含表达式的元素 ≤48（逐帧 CPU 预算；与手机端同步）
            val exprCount = out.count { it.exprs.isNotEmpty() }
            if (exprCount > HudExpr.MAX_EXPR_ELEMENTS) {
                throw IllegalArgumentException("含表达式的元素过多（$exprCount > ${HudExpr.MAX_EXPR_ELEMENTS}）")
            }
            val imgCount = out.count { it.type == "image" }
            if (imgCount > MAX_IMAGES) throw IllegalArgumentException("image 元素过多（>$MAX_IMAGES，先 hud_image 登记再引用）")
            // 不同资源 id 数上限（2026-10-30 帧序列配套；与手机端同步）：imageCache 仅 4 槽（LRU），
            // 引用超 4 个不同 id 会反复换入换出（每帧 miss = 重新解码）
            val distinctIds = out.flatMap { el -> el.frames ?: el.imageId?.let { listOf(it) } ?: emptyList<String>() }
                .distinct()
            if (distinctIds.size > MAX_IMAGES) {
                throw IllegalArgumentException(
                    "image 引用的不同资源 id 过多（${distinctIds.size} > $MAX_IMAGES）：帧序列与多图共享缓存，请减少帧数或复用图片",
                )
            }
            // video 护栏（2026-11-25；与手机端 HudDsl.MAX_VIDEOS 同步）
            val videoCount = out.count { it.type == "video" }
            if (videoCount > MAX_VIDEOS) {
                throw IllegalArgumentException("video 元素过多（$videoCount > $MAX_VIDEOS）：每个 video 一个浮层，请减少或复用")
            }
            val distinctVideos = out.mapNotNull { it.videoId }.distinct()
            if (distinctVideos.size > MAX_VIDEOS) {
                throw IllegalArgumentException(
                    "video 引用的不同资源 id 过多（${distinctVideos.size} > $MAX_VIDEOS）：视频浮层不共享，请减少",
                )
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
            gRot: Float = 0f,
            gMirror: Boolean = false,
            gPivX: Float = 0f,
            gPivY: Float = 0f,
            inGroup: Boolean = false,
            pScope: Map<String, String> = emptyMap(),
        ) {
            val type = o.optString("type")
            if (type.isEmpty()) throw IllegalArgumentException("元素缺 type")
            if (type == "use") {
                val name = o.optString("use")
                val arr = macros[name] ?: throw IllegalArgumentException("未定义宏 $name")
                if (depth >= MAX_MACRO_DEPTH) throw IllegalArgumentException("宏嵌套过深")
                // ⚠️ 与手机端 HudDsl.expand 同步：use 定位读 x/y（语义同普通元素「相对区域中心的偏移」）+ dx/dy 增量
                val ndx = dx + optF(o, "dx", 0f) + optF(o, "x", 0f)
                val ndy = dy + optF(o, "dy", 0f) + optF(o, "y", 0f)
                // 组级变换：rot/mirror 绕 use 定位点（use 所在 zone 中心 + x/y + dx/dy），
                // 传播给宏内每个元素（与手机端同步；不支持嵌套变换——外层已带 rot/mirror 再带 → 拒绝）
                val rot = optF(o, "rot", 0f).coerceIn(-360f, 360f)
                val mirror = o.optBoolean("mirror", false)
                val hasTransform = rot != 0f || mirror
                if (hasTransform && inGroup) {
                    throw IllegalArgumentException("use 的 rot/mirror 不支持嵌套")
                }
                val zoneName = o.optString("zone", "full").ifBlank { "full" }
                val useZone = ZONES[zoneName] ?: throw IllegalArgumentException("未知区域 $zoneName")
                val pivX = useZone[0] + useZone[2] / 2f + ndx
                val pivY = useZone[1] + useZone[3] / 2f + ndy
                // 宏参数作用域：外层继承、本层 p 同名覆盖（内层优先）；p 值可为数字或字符串
                // （2026-10-30 v2.4；与手机端 HudDsl.expand 同步）
                val merged = HashMap(pScope)
                o.optJSONObject("p")?.let { pj ->
                    val keys = pj.keys().asSequence().toList()
                    if (keys.size > MAX_USE_PARAMS) {
                        throw IllegalArgumentException("use 参数过多（${keys.size} > $MAX_USE_PARAMS）")
                    }
                    for (k in keys) {
                        if (!k.matches(PARAM_NAME)) {
                            throw IllegalArgumentException("宏参数名非法：$k（[a-z] 开头，字母数字 ≤12 字符）")
                        }
                        val sv = when (val pv = pj.opt(k)) {
                            is Number -> fmtParamNum(pv.toDouble())
                            is String -> pv
                            else -> throw IllegalArgumentException(
                                "宏参数 p.$k 的值必须是数字或字符串（给了 ${pv?.javaClass?.simpleName ?: "null"}）",
                            )
                        }
                        merged[k] = sv
                    }
                }
                for (i in 0 until arr.length()) {
                    val inner = arr.optJSONObject(i)
                        ?: throw IllegalArgumentException("宏 $name 第 $i 项不是对象")
                    expand(
                        substParams(inner, merged), depth + 1, macros, out, anims, binds, ndx, ndy, inMacro = true,
                        gRot = if (hasTransform) rot else gRot,
                        gMirror = if (hasTransform) mirror else gMirror,
                        gPivX = if (hasTransform) pivX else gPivX,
                        gPivY = if (hasTransform) pivY else gPivY,
                        inGroup = inGroup || hasTransform,
                        pScope = merged,
                    )
                }
                return
            }
            // ── repeat 程序化展开（与手机端 HudDsl.expand 同源同步 2026-11-20）──
            if (type == "repeat") {
                expandRepeat(o, depth, macros, out, anims, binds, dx, dy, inMacro,
                    gRot, gMirror, gPivX, gPivY, inGroup, pScope)
                return
            }
            // ── v4 group 组编排（2026-12-04 与 glass-theme/手机端同步）──
            if (type == "group") {
                expandGroup(o, depth, macros, out, anims, binds, dx, dy, inMacro,
                    gRot, gMirror, gPivX, gPivY, inGroup, pScope)
                return
            }
            if (type !in KNOWN_TYPES) throw IllegalArgumentException("未知元素类型 $type")
            out.add(parseEl(o, type, anims, binds, dx, dy, inMacro, gRot, gMirror, gPivX, gPivY))
        }

        /**
         * v4 group 展开（2026-12-04，与 glass-theme HudEngine.expandGroup / 手机端 HudDsl 同源）：
         * children 坐标相对组定位点；组级 rot/scale/mirror/anim/window 展开后统一回填到每个子元素
         * （子元素自身 window 优先于组 window）。组不递归（嵌套 group 显式拒绝，不消耗宏深度）。
         */
        private fun expandGroup(
            o: JSONObject, depth: Int, macros: Map<String, JSONArray>,
            out: MutableList<El>, anims: IntArray, binds: IntArray, dx: Float, dy: Float,
            inMacro: Boolean, gRot: Float, gMirror: Boolean, gPivX: Float, gPivY: Float,
            inGroup: Boolean, pScope: Map<String, String>,
        ) {
            for (k in o.keys()) {
                if (k !in GROUP_KEYS) {
                    throw IllegalArgumentException(
                        "group 不支持字段 $k（可用：type/x/y/zone/rot/mirror/scale/anim/children/window；" +
                            "组级字段写在 group 上，元素级字段写在 children 的元素上）",
                    )
                }
            }
            val children = o.optJSONArray("children")
                ?: throw IllegalArgumentException("group 缺 children 数组（组内元素列表，坐标相对组定位点）")
            if (children.length() < 1 || children.length() > MAX_GROUP_CHILDREN) {
                throw IllegalArgumentException(
                    "group.children 元素数须 1..$MAX_GROUP_CHILDREN（给了 ${children.length()}；更大阵列用 repeat）",
                )
            }
            val rot = optF(o, "rot", 0f).coerceIn(-360f, 360f)
            val mirror = o.optBoolean("mirror", false)
            if ((rot != 0f || mirror) && (inGroup || gRot != 0f || gMirror)) {
                throw IllegalArgumentException("group 的 rot/mirror 不支持嵌套（外层 use/group 已带变换）")
            }
            val gScale = optF(o, "scale", 1f).coerceIn(0.2f, 4f)
            val gAnims = parseGroupAnims(o)
            val gWin = parseWindowArr(o, "group")
            // 组定位点：x/y 相对 zone 中心（同普通元素语义）；children 的 dx/dy 基准累加它
            val zoneName = o.optString("zone", "full").ifBlank { "full" }
            val zone = ZONES[zoneName]
                ?: throw IllegalArgumentException("未知区域 $zoneName")
            val gx = dx + optF(o, "x", 0f)
            val gy = dy + optF(o, "y", 0f)
            val pivX = zone[0] + zone[2] / 2f + gx
            val pivY = zone[1] + zone[3] / 2f + gy
            val mark = out.size
            for (i in 0 until children.length()) {
                val child = children.optJSONObject(i)
                    ?: throw IllegalArgumentException("group.children[$i] 不是对象")
                if (child.optString("type") == "group") {
                    throw IllegalArgumentException("group 不支持嵌套 group（组是最小编排单位；要分层先用宏把内部打包）")
                }
                expand(substParams(child, pScope), depth, macros, out, anims, binds, gx, gy, inMacro,
                    gRot, gMirror, gPivX, gPivY, inGroup, pScope)
            }
            // 组上下文回填（展开后统一注入；子元素自身的 window 优先于组 window）
            for (k in mark until out.size) {
                val el = out[k]
                if (el.winStart < 0f && gWin != null) {
                    el.winStart = gWin[0]
                    el.winEnd = gWin[1]
                }
                el.grpPivX = pivX
                el.grpPivY = pivY
                el.grpRot = rot
                el.grpScale = gScale
                el.grpMirror = mirror
                el.grpAnims = gAnims
            }
        }

        /** group.anim 解析（v4，与 glass-theme parseGroupAnims 同源）：白名单 spin/orbit/scale/fade/pulse；
         *  fall/marquee/dashFlow/glow 是元素级语义（对一组元素不成立）→ 定向拒绝。 */
        private fun parseGroupAnims(o: JSONObject): List<Anim> {
            val raw = o.opt("anim") ?: return emptyList()
            val items: List<JSONObject> = when (raw) {
                is JSONObject -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map {
                    raw.optJSONObject(it) ?: throw IllegalArgumentException("group.anim[$it] 不是对象")
                }
                else -> throw IllegalArgumentException("group.anim 必须是对象或数组")
            }
            if (items.size > 2) throw IllegalArgumentException("group 组合动画最多 2 个（${items.size} 个）")
            val outA = ArrayList<Anim>(items.size)
            for ((i, a) in items.withIndex()) {
                val at = a.optString("type")
                if (at !in GROUP_ANIMS) {
                    throw IllegalArgumentException(
                        "group.anim[$i] 未知或不适用于组：$at（组级可选：spin/orbit/scale/fade/pulse；" +
                            "fall/marquee/dashFlow/glow 是元素级语义，请写在 children 的元素上）",
                    )
                }
                if (outA.any { it.type == at }) throw IllegalArgumentException("group 动画类型重复：$at")
                val easeVal = a.optString("ease", "linear").ifBlank { "linear" }
                if (easeVal != "linear") {
                    throw IllegalArgumentException("group.anim[$i] 暂不支持 ease（组级缓动留待定稿；删掉 ease 字段）")
                }
                val loop = a.optInt("loop", 0)
                if (loop < 0 || loop > 60) {
                    throw IllegalArgumentException("group.anim[$i].loop 须 0..60（0=无限循环；N=播 N 周期后冻结）")
                }
                outA.add(
                    Anim(
                        type = at,
                        period = optF(a, "period", 10f).coerceIn(1f, 300f),
                        phase = optF(a, "phase", 0f).coerceIn(0f, 360f),
                        reverse = a.optBoolean("reverse", false),
                        orbitR = clampCoord(optF(a, "orbitR", 100f)),
                        amp = optF(a, "amp", if (at == "scale") 0.3f else 0.5f).coerceIn(0f, 0.9f),
                        delay = optF(a, "delay", 0f).coerceIn(0f, 300f),
                        once = a.optBoolean("once", false),
                        loop = loop,
                    ),
                )
            }
            return outA
        }

        /** window 时间窗解析（v4，与 glass-theme parseWindowArr 同源）：[t0,t1] 秒，
         *  0 ≤ t0 < t1 ≤ 300。无 window 字段 = null。 */
        private fun parseWindowArr(o: JSONObject, what: String): FloatArray? {
            if (!o.has("window")) return null
            val wa = o.optJSONArray("window")
                ?: throw IllegalArgumentException("$what.window 必须是 [t0,t1] 数组（秒）")
            if (wa.length() != 2) {
                throw IllegalArgumentException("$what.window 需要 [t0,t1] 两个值（秒；给了 ${wa.length()} 个）")
            }
            val t0 = optF(wa.optDouble(0, 0.0), 0f)
            val t1 = optF(wa.optDouble(1, 0.0), 0f)
            if (t0 < 0f || t1 <= t0 || t1 > 300f) {
                throw IllegalArgumentException("$what.window 需 0 ≤ t0 < t1 ≤ 300 秒（给了 [$t0,$t1]）")
            }
            return floatArrayOf(t0, t1)
        }

        /** 与手机端 HudDsl.expandRepeat 逐字同源（2026-11-20）：ring/line/grid 阵列展开 */
        private fun expandRepeat(
            o: JSONObject, depth: Int, macros: Map<String, JSONArray>,
            out: MutableList<El>, anims: IntArray, binds: IntArray, dx: Float, dy: Float,
            inMacro: Boolean, gRot: Float, gMirror: Boolean, gPivX: Float, gPivY: Float,
            inGroup: Boolean, pScope: Map<String, String>,
        ) {
            if (depth >= MAX_MACRO_DEPTH) {
                throw IllegalArgumentException("repeat 嵌套过深（>$MAX_MACRO_DEPTH）：repeat 内不能再用 repeat/use")
            }
            val n = o.optInt("n", 0)
            if (n !in 1..MAX_REPEAT_N) {
                throw IllegalArgumentException("repeat.n 必须 1..$MAX_REPEAT_N（给了 $n）")
            }
            val body = o.optJSONArray("body")
                ?: throw IllegalArgumentException("repeat 缺 body 数组（要重复的元素模板）")
            if (body.length() == 0 || body.length() > MAX_REPEAT_BODY) {
                throw IllegalArgumentException("repeat.body 元素数必须 1..$MAX_REPEAT_BODY（给了 ${body.length()}）")
            }
            val mode = o.optString("mode", "ring")
            if (mode !in setOf("ring", "line", "grid")) {
                throw IllegalArgumentException("repeat.mode 非法：$mode（可用 ring/line/grid）")
            }
            val bx = dx + optF(o, "x", 0f)
            val by = dy + optF(o, "y", 0f)
            val radius = optF(o, "r", 40f)
            val from = optF(o, "from", 0f)
            val to = optF(o, "to", 360f)
            val x2 = optF(o, "x2", 0f)
            val y2 = optF(o, "y2", 0f)
            val cols = o.optInt("cols", 0).coerceAtLeast(1)
            val stepX = optF(o, "dx", 0f)
            val stepY = optF(o, "dy", 0f)
            // 预扫描 body：①校验 p.* 引用名；②body 只接受普通图元，不接受 repeat/use
            // （2026-11-20 修：仅靠 depth 拦不住 body 内再套 repeat，须显式拒绝；与手机端同步）
            for (j in 0 until body.length()) {
                val elem = body.optJSONObject(j)
                    ?: throw IllegalArgumentException("repeat.body[$j] 不是对象")
                val et = elem.optString("type")
                if (et == "repeat" || et == "use") {
                    throw IllegalArgumentException(
                        "repeat.body[$j] 不能再套 $et（body 只接受普通图元；深度护栏）",
                    )
                }
                scanMacroParams(JSONArray().put(elem), "repeat.body[$j]")
            }
            for (i in 0 until n) {
                val scope = HashMap(pScope)
                val t = if (n > 1) i.toFloat() / (n - 1) else 0f
                scope["i"] = i.toString()
                scope["t"] = fmtParamNum(t.toDouble())
                var px = 0f
                var py = 0f
                var ang = 0f
                var col = 0
                var row = 0
                when (mode) {
                    "ring" -> {
                        ang = from + (to - from) * t
                        px = radius * Math.cos(Math.toRadians(ang.toDouble())).toFloat()
                        py = radius * Math.sin(Math.toRadians(ang.toDouble())).toFloat()
                        scope["ang"] = fmtParamNum(ang.toDouble())
                    }
                    "line" -> {
                        px = x2 * t
                        py = y2 * t
                    }
                    "grid" -> {
                        col = i % cols
                        row = i / cols
                        px = col * stepX
                        py = row * stepY
                        scope["col"] = col.toString()
                        scope["row"] = row.toString()
                    }
                }
                scope["x"] = fmtParamNum(px.toDouble())
                scope["y"] = fmtParamNum(py.toDouble())
                // v4 实例级确定性伪随机（2026-12-04 与 glass-theme/手机端同步）：展开期替换 →
                // 零 expr 预算。⚠️ putIfAbsent 不遮蔽外层同名宏参数（use 显式传 p.r 可关闭随机）；
                // StrictMath.sin-hash 保证跨实现一致——同一份 JSON 任何解析器展开出同一组数值。
                scope.putIfAbsent("r", fmtParamNum(paramRand(i, 0).toDouble()))
                scope.putIfAbsent("r360", fmtParamNum((paramRand(i, 1) * 360.0).coerceAtMost(359.999)))
                for (j in 0 until body.length()) {
                    val elem = body.optJSONObject(j)!!
                    expand(substParams(elem, scope), depth + 1, macros, out, anims, binds,
                        bx, by, inMacro = true, gRot, gMirror, gPivX, gPivY, inGroup, scope)
                }
            }
        }

        /**
         * repeat 实例级确定性伪随机（v4，与 glass-theme HudEngine.paramRand / 手机端逐行同源）：
         * 按实例索引播种的 sin-hash（glsl 经典套路），返回 [0,1)。StrictMath 保证跨平台一致——
         * 同一索引在任何 JVM 上展开出同一数值，两个 salt 得到相互独立的第二路随机。
         */
        private fun paramRand(i: Int, salt: Int): Float {
            val x = StrictMath.sin((i + 1) * 12.9898 + salt * 78.233) * 43758.5453
            return (x - StrictMath.floor(x)).toFloat().coerceIn(0f, 0.999999f)
        }

        private fun parseEl(
            o: JSONObject,
            type: String,
            anims: IntArray,
            binds: IntArray,
            dx: Float,
            dy: Float,
            inMacro: Boolean,
            gRot: Float,
            gMirror: Boolean,
            gPivX: Float,
            gPivY: Float,
        ): El {
            val el = El()
            el.type = type
            // use 组级变换（无组变换时全 0/false：绘制端据此跳过 canvas 变换；与手机端同步）
            el.useRot = gRot
            el.useMirror = gMirror
            el.pivX = gPivX
            el.pivY = gPivY
            // v4 window 时间窗（2026-12-04 与 glass-theme/手机端同步）：元素级优先于组级
            parseWindowArr(o, type)?.let {
                el.winStart = it[0]
                el.winEnd = it[1]
            }
            // ── v2 属性表达式：值字符串以 "expr:" 开头 → 运行时每帧求值（与手机端同步）──
            // 解析期只做适用性/语法/护栏校验并存 AST；数值字段照常读静态值（运行时被求值结果覆盖）。
            val exprs = HashMap<String, HudExpr.Node>()
            for (key in o.keys()) {
                val v = o.opt(key)
                if (v is String && v.startsWith(HudExpr.PREFIX)) {
                    if (key !in HudExpr.EXPR_ATTRS) {
                        throw IllegalArgumentException(
                            "expr: 不适用于 $key（仅 ${HudExpr.EXPR_ATTRS.joinToString("/")}；" +
                                "content/d/type 等结构字段不支持表达式）",
                        )
                    }
                    exprs[key] = HudExpr.compile(v.substring(HudExpr.PREFIX.length))
                }
            }
            if (exprs.size > HudExpr.MAX_EXPR_PER_EL) {
                throw IllegalArgumentException("单元素 expr 属性过多（${exprs.size} > ${HudExpr.MAX_EXPR_PER_EL}）")
            }
            el.exprs = exprs
            val zoneName = o.optString("zone", "full").ifBlank { "full" }
            val zone = ZONES[zoneName] ?: throw IllegalArgumentException("未知区域 $zoneName")
            el.zoneW = zone[2]
            el.zoneH = zone[3]
            // ── 坐标空间：中心原点（2026-10-21 翻转；与手机端 HudDsl.parseEl 同步，勿改回左上角）──
            // x/y = 元素定位点相对「区域中心」的偏移：0,0 = 区域中心，+x 右，+y 下；缺省 = 0。
            // 实测两轮模型都按中心原点思维写坐标（x:0,y:0 当画布中心、四角写负数偏移）
            // ⇒ 旧「左上角绝对值」语义下照片扔角上、负数被 clamp 压糊（截图+日志实锤）。
            // 宏内部件缺省 0 = use 定位点（2026-10-20 修复在此语义下自动保持）。
            // zoneCx/zoneCy = base；expr 覆盖 x/y 时结果当偏移加回 base（见 applyExpr）。
            val hasX = o.has("x")
            val hasY = o.has("y")
            el.zoneCx = zone[0] + zone[2] / 2f + dx
            el.zoneCy = zone[1] + zone[3] / 2f + dy
            el.x = clampX(el.zoneCx + (if (hasX) optF(o, "x", 0f) else 0f))
            el.y = clampCoord(el.zoneCy + (if (hasY) optF(o, "y", 0f) else 0f))
            el.x2 = clampX(el.zoneCx + optF(o, "x2", 0f))
            el.y2 = clampCoord(el.zoneCy + optF(o, "y2", 0f))
            el.r = clampCoord(optF(o, "r", 0f))
            el.rx = clampCoord(optF(o, "rx", 0f))
            el.ry = clampCoord(optF(o, "ry", 0f))
            el.w = clampCoord(optF(o, "w", 0f))
            el.h = clampCoord(optF(o, "h", 0f))
            el.radius = optF(o, "radius", 0f).coerceAtLeast(0f).coerceAtMost(minOf(el.w, el.h) / 2f)
            el.start = optF(o, "start", 0f)
            el.sweep = optF(o, "sweep", 0f)
            el.sides = o.optInt("sides", 0)
            el.stroke = o.optInt("stroke", 3).coerceIn(0, 3)
            el.fillInk = if (o.has("fillInk")) o.optInt("fillInk", -1).coerceIn(0, 3) else -1
            // color（2026-10-30 方案 A）：token 名（ok/warn/danger/info/accent1..4）或 #RRGGBB；非法值解析期拒绝（与手机端同步）
            if (o.has("color")) {
                el.color = colorParse(o.optString("color").trim())
                    ?: throw IllegalArgumentException(
                        "color 不合法：'${o.optString("color")}'（可用 ok/warn/danger/info/accent1..4 或 #RRGGBB；单绿眼镜上按亮度自动降级为明暗档）",
                    )
            }
            // grad（2026-10-30 线性渐变，与手机端 HudDsl 同步）：解析期经 gradInk 定型 ARGB 对
            // （渲染端零解析）。存在即启用填充（覆盖 fillInk 平涂，描边不变）；仅可填充类型。
            if (o.has("grad")) {
                val g = o.optJSONObject("grad")
                    ?: throw IllegalArgumentException("grad 必须是对象 {\"from\":端点色,\"to\":端点色,\"angle\":度}")
                if (type !in GRAD_TYPES) {
                    throw IllegalArgumentException(
                        "grad 仅支持可填充类型 ${GRAD_TYPES.joinToString("/")}（$type 不支持；渐变只做填充不作用于描边）",
                    )
                }
                el.gradFrom = gradInk(g, "from")
                el.gradTo = gradInk(g, "to")
                // angle 归一化 0..360（540≡180 语义相同，静默归一比拒绝友好；与手机端同步）
                el.gradAngle = optF(g.optDouble("angle", 90.0), 90f).let { ((it % 360f) + 360f) % 360f }
            }
            el.width = optF(o, "width", 1f).coerceIn(0.3f, 6f)
            el.opacity = optF(o, "opacity", 1f).coerceIn(0.05f, 1f)
            // glow 霓虹光晕半径 px（0=关；2026-11-19 与手机端 HudDsl.parseEl 同源同步）
            el.glow = optF(o, "glow", 0f).coerceIn(0f, 12f)
            val dash = o.optJSONArray("dash")
            if (dash != null && dash.length() >= 2) {
                el.dashOn = optF(dash.optDouble(0, 0.0), 0f)
                el.dashOff = optF(dash.optDouble(1, 0.0), 0f)
            }
            el.step = optF(o, "step", 48f).coerceIn(8f, 200f)
            el.major = o.optInt("major", 3).coerceIn(2, 10)
            el.interval = optF(o, "interval", 3f).coerceIn(0.8f, 30f)
            when (type) {
                // expr 驱动的 sweep/w/r 视为已提供（静态值是缺省 0，运行时被求值覆盖）
                "arc" -> if (el.sweep == 0f && !o.has("bind") && !exprs.containsKey("sweep")) {
                    throw IllegalArgumentException("arc 需要 sweep")
                }
                "polygon" ->
                    // v2.1（2026-10-30，与手机端 HudDsl 同步）：pts（任意顶点串）与 sides（正多边形）二选一
                    if (o.has("pts")) {
                        if (o.has("sides")) {
                            throw IllegalArgumentException("polygon 的 pts 与 sides 二选一（pts=\"x,y x,y ...\" 任意顶点，sides=正多边形）")
                        }
                        el.pts = parsePts(o.optString("pts"))
                    } else if (el.sides < 3) {
                        throw IllegalArgumentException("polygon 需要 sides>=3 或 pts（\"x,y x,y ...\" ≥3 个顶点）")
                    }
                "path" -> {
                    val d = o.optString("d").trim()
                    if (d.isEmpty()) throw IllegalArgumentException("path 需要 d")
                    validatePath(d)
                    el.pathData = d
                    // d 为以元素 x,y 为原点的局部坐标（2026-10-21 随中心原点翻转，与手机端同步）
                    el.pathDx = el.x
                    el.pathDy = el.y
                }
                "ruler" -> if (el.w <= 0f && !exprs.containsKey("w")) throw IllegalArgumentException("ruler 需要 w")
                "ping" -> if (el.r <= 0f && !exprs.containsKey("r")) throw IllegalArgumentException("ping 需要 r")
                "text" -> {
                    // \r\n / \r 归一为 \n；trim 只去首尾（与手机端 HudDsl 同步）
                    val c = o.optString("content").replace("\r\n", "\n").replace("\r", "\n").trim()
                    if (c.isEmpty() && !o.has("bind")) {
                        throw IllegalArgumentException("text 需要 content 或 bind")
                    }
                    el.text = c.ifEmpty { null }
                    el.size = optF(o, "size", 24f).coerceIn(8f, 48f)
                    // y 缺省 = 区域中心 + size/3（x,y 语义 = 文本基线锚点；与手机端同步）
                    if (!hasY) el.y = clampCoord(el.zoneCy + el.size / 3f)
                    val al = o.optString("align", "left")
                    if (al != "left" && al != "center") throw IllegalArgumentException("align 只支持 left/center")
                    el.align = al
                    // v2 dir:"down" 纵排：逐字符下排（步进 size*1.2），x,y = 首字符锚点，align 控横向
                    val dir = o.optString("dir", "right")
                    if (dir != "right" && dir != "down") {
                        throw IllegalArgumentException("dir 只支持 right/down（down = 逐字符纵排）")
                    }
                    el.dirDown = dir == "down"
                    // 弧排（2026-10-30；与手机端 HudDsl.parseEl 同步）：arcR≠0 沿圆弧逐字符排布；
                    // 与纵排/滚动/落雨互斥（滚动与循环位移会破坏弧形）
                    if (o.has("arcR")) {
                        val ar = optF(o, "arcR", 0f)
                        if (ar != 0f) {
                            if (kotlin.math.abs(ar) < 24f) {
                                throw IllegalArgumentException("arcR 弧排半径太小（|arcR|≥24，当前 $ar；0 = 普通横排）")
                            }
                            if (el.dirDown) {
                                throw IllegalArgumentException("arcR 弧排与 dir:\"down\" 纵排互斥")
                            }
                            if (hasAnimType(o, "marquee") || hasAnimType(o, "fall")) {
                                throw IllegalArgumentException("arcR 弧排不支持 marquee/fall 动画（滚动/循环位移会破坏弧形）")
                            }
                        }
                        el.arcR = ar.coerceIn(-400f, 400f)
                    }
                    // 空心字（2026-10-30）：描边填充，描边宽随字号（size/14；与手机端同步）
                    el.hollow = o.optBoolean("hollow", false)
                    // 字体样式（2026-10-30 v2.4；与手机端同步）；自定义字体引用 2026-10-30 起支持
                    if (o.has("font")) {
                        val f = o.optString("font").trim()
                        if (f.startsWith(FONT_CUSTOM_PREFIX)) {
                            val name = f.removePrefix(FONT_CUSTOM_PREFIX)
                            if (!name.matches(Regex("[a-z][a-z0-9_]{0,31}"))) {
                                throw IllegalArgumentException("自定义字体名需 [a-z][a-z0-9_]{0,31}（给了 $name；字体文件放到双端 hud_fonts/名字.ttf）")
                            }
                        } else if (f !in FONT_STYLES) {
                            throw IllegalArgumentException(
                                "font 只支持 ${FONT_STYLES.joinToString("/")} 或自定义字体引用 \"font:名字\"（给了 $f）",
                            )
                        }
                        el.font = f
                    }
                    // content 插值（2026-10-30 v2.4 字符串域 expr）：{expr:算式} 每帧求值拼接
                    val hasTpl = c.contains(TPL_OPEN)
                    if (hasTpl) {
                        if (o.has("bind") && o.optJSONObject("bind")?.optString("as") == "text") {
                            throw IllegalArgumentException("content 插值不支持 bind as=text（数据文本用 bind.format 的 {v} 占位）")
                        }
                        if (hasAnimType(o, "marquee")) {
                            throw IllegalArgumentException("content 插值不支持 marquee（文本宽每帧变化会让滚动抖；滚动静态长文本用 content）")
                        }
                        parseTpl(c, el)
                    }
                    // marquee（2026-10-30 v2.3）：hasAnimType 先行判定（与手机端 HudDsl 同步）——
                    // anim 正式校验在 parseAnims（晚于本分支），多行互斥 / 字符上限放宽必须先知道有没有 marquee
                    val mq = hasAnimType(o, "marquee")
                    if (mq && el.dirDown) {
                        throw IllegalArgumentException("marquee 不支持 dir:down（水平滚动与逐字符纵排冲突；去掉 dir）")
                    }
                    // mw 裁剪窗口宽：仅 marquee 消费；非 marquee 带 mw = 笔误，解析期拒绝
                    if (o.has("mw")) {
                        if (!mq) throw IllegalArgumentException("mw 仅 marquee 动画消费（text 裁剪窗口宽；需 anim:{type:marquee}）")
                        el.mw = optF(o, "mw", 0f).coerceIn(40f, SCREEN_W.toFloat())
                    }
                    // P1-1 多行：content 支持 \n 显式换行（≤4 行，每行 ≤20 字符；中文可用）
                    if (c.isNotEmpty()) {
                        if (hasTpl) {
                            // 插值源按原文计长（求值结果运行期再截 20）；插值单行（与手机端同步）
                            if (c.length > MAX_TPL_CHARS) {
                                throw IllegalArgumentException("含插值的 content 过长（${c.length} > $MAX_TPL_CHARS）")
                            }
                            if (c.contains('\n')) throw IllegalArgumentException("content 插值不支持 \\n 换行（插值文本单行）")
                        } else {
                            val lines = c.split('\n')
                            if (lines.size > MAX_TEXT_LINES) {
                                throw IllegalArgumentException("text.content 行数过多（${lines.size} > $MAX_TEXT_LINES）")
                            }
                            if (el.dirDown && lines.size > 1) {
                                throw IllegalArgumentException("dir:down 纵排不支持 \\n 多行")
                            }
                            if (mq && lines.size > 1) {
                                throw IllegalArgumentException("marquee 不支持 \\n 多行（窗口单行滚动；多行拆成多个 text 元素）")
                            }
                            // marquee 单行上限放宽到 60（非 marquee 仍 20；与手机端同步）
                            val cap = if (mq) MAX_MARQUEE_CHARS else MAX_TEXT_CHARS
                            lines.forEachIndexed { i, ln ->
                                if (ln.length > cap) {
                                    throw IllegalArgumentException("text.content 第 ${i + 1} 行过长（$cap 上限）")
                                }
                            }
                        }
                    }
                }
                "image" -> {
                    // hud_image 登记的图片资源：w/h = 显示目标框（必填，contain 等比适配居中）
                    // frames 帧序列（2026-10-30；与手机端 HudDsl.parseEl 同步）：2–4 个 id 循环换帧
                    val id = o.optString("id").trim()
                    // rot 自转（2026-10-30）：绕框中心旋转，mask/blend 随转；数值属性可配 expr
                    el.imgRot = optF(o, "rot", 0f).coerceIn(-360f, 360f)
                    if (o.has("frames") && o.opt("frames") !is JSONArray) {
                        throw IllegalArgumentException("frames 必须是 id 字符串数组（2–4 个）")
                    }
                    o.optJSONArray("frames")?.let { arr ->
                        if (arr.length() < 2 || arr.length() > 4) {
                            throw IllegalArgumentException("frames 需 2–4 个帧 id（当前 ${arr.length()} 个；单帧请直接用 id）")
                        }
                        if (id.isNotEmpty()) {
                            throw IllegalArgumentException("frames 与 id 二选一（帧序列用 frames，静态图用 id）")
                        }
                        val ids = (0 until arr.length()).map { k ->
                            arr.optString(k).trim().also {
                                if (it.isEmpty()) throw IllegalArgumentException("frames[$k] 不能为空")
                            }
                        }
                        el.frames = ids
                        el.frameMs = optF(o, "frameMs", 250f).coerceIn(60f, 5000f)
                    }
                    if (o.has("frameMs") && el.frames == null) {
                        throw IllegalArgumentException("frameMs 仅 frames 帧序列支持（静态图无换帧）")
                    }
                    if (id.isEmpty() && el.frames == null) {
                        throw IllegalArgumentException("image 需要 id（先调 hud_image 登记拿 id）或 frames（2–4 帧序列）")
                    }
                    el.imageId = id.ifEmpty { null }
                    el.w = optF(o, "w", 0f)
                    el.h = optF(o, "h", 0f)
                    if ((el.w <= 0f && !exprs.containsKey("w")) || (el.h <= 0f && !exprs.containsKey("h"))) {
                        throw IllegalArgumentException("image 需要 w/h（显示尺寸 px）")
                    }
                    el.w = el.w.coerceIn(8f, SCREEN_W.toFloat())
                    el.h = el.h.coerceIn(8f, SCREEN_H.toFloat())
                    // P1-3 蒙版/混合（仅 image；白名单外值解析期拒绝，与手机端同步）
                    // 2026-10-30 v2.4：mask 加 round（圆角矩形）；blend 加 add/multiply
                    o.optString("mask").trim().takeIf { it.isNotEmpty() }?.let { m ->
                        if (m != "circle" && m != "round") {
                            throw IllegalArgumentException("mask 仅支持 circle/round（圆角矩形；给了 $m）")
                        }
                        el.mask = m
                    }
                    o.optString("blend").trim().takeIf { it.isNotEmpty() }?.let { b ->
                        if (b != "screen" && b != "add" && b != "multiply") {
                            throw IllegalArgumentException("blend 仅支持 screen/add/multiply（给了 $b）")
                        }
                        el.blend = b
                    }
                }
                "video" -> {
                    // 视频元素（2026-11-25；与手机端 HudDsl.parseEl 同步）：
                    // id = hud_video 登记的视频资源。渲染走 DSL 画布内绘制（2026-11-26 改造）：
                    // MediaCodec 解 webm → 灰度帧 → drawEl 当位图画，不再用独立 WebView 浮层。
                    val vid = o.optString("id").trim()
                    if (vid.isEmpty()) {
                        throw IllegalArgumentException("video 需要 id（先调 hud_video 登记视频，用返回的 id）")
                    }
                    el.videoId = vid
                    el.w = optF(o, "w", 0f)
                    el.h = optF(o, "h", 0f)
                    if ((el.w <= 0f && !exprs.containsKey("w")) || (el.h <= 0f && !exprs.containsKey("h"))) {
                        throw IllegalArgumentException("video 需要 w/h（显示尺寸 px）")
                    }
                    el.w = el.w.coerceIn(8f, SCREEN_W.toFloat())
                    el.h = el.h.coerceIn(8f, SCREEN_H.toFloat())
                    el.videoLoop = if (o.has("loop")) o.optBoolean("loop", true) else true
                    el.videoSpeed = optF(o, "speed", 1f).coerceIn(0.25f, 4f)
                    o.optString("mask").trim().takeIf { it.isNotEmpty() }?.let { m ->
                        if (m != "circle" && m != "round") {
                            throw IllegalArgumentException("mask 仅支持 circle/round（圆角矩形；给了 $m）")
                        }
                        el.mask = m
                    }
                    o.optString("blend").trim().takeIf { it.isNotEmpty() }?.let { b ->
                        if (b != "screen" && b != "add" && b != "multiply") {
                            throw IllegalArgumentException("blend 仅支持 screen/add/multiply（给了 $b）")
                        }
                        el.blend = b
                    }
                    el.imgRot = optF(o, "rot", 0f).coerceIn(-360f, 360f)
                }
                "brackets" -> {
                    // 四角角标框：x,y = 框中心，w/h = 框大小（缺省 = 所在 zone 大小），
                    // r（或速查表字段名 len）= 臂长 px，inset = 框整体内缩 px。
                    // 2026-10-21 修（与手机端同步）：旧实现拿 el.x 当「距屏幕上边距」、
                    // el.r 当臂长，文档字段 len/inset 没解析 ⇒ 模型写 len:16 实画臂长 0。
                    if (o.has("len")) el.r = clampCoord(optF(o, "len", el.r))
                    val bw = if (el.w > 0f) el.w else zone[2].toFloat()
                    val bh = if (el.h > 0f) el.h else zone[3].toFloat()
                    val ins = optF(o, "inset", 0f).coerceAtLeast(0f)
                    el.w = (bw - 2f * ins).coerceAtLeast(2f * el.r + 2f)
                    el.h = (bh - 2f * ins).coerceAtLeast(2f * el.r + 2f)
                }
                else -> Unit
            }
            // anchor：box 元素（image/rect/brackets/ruler）定位语义。默认 center：x,y = 框中心
            // （2026-10-21 起唯一默认，见上方坐标空间说明；历史「左上角」加 anchor:"topleft" opt-out）。
            //   与手机端 HudDsl.parseEl 同源同步，改这里必须双改。
            val anchor = o.optString("anchor", "center")
            if (anchor != "topleft" && anchor != "center") {
                throw IllegalArgumentException("anchor 只支持 topleft/center（默认 center）")
            }
            if (type != "image" && type != "video" && type != "rect" && type != "brackets" && type != "ruler") {
                if (o.has("anchor")) {
                    throw IllegalArgumentException("anchor 仅 image/video/rect/brackets/ruler 支持（$type 的 x,y 语义固定，见速查表）")
                }
            } else if (anchor == "topleft") {
                val badExpr = listOf("x", "y", "w", "h").filter { it in exprs }
                if (badExpr.isNotEmpty()) {
                    throw IllegalArgumentException(
                        "anchor:topleft 不能配 ${badExpr.joinToString("/")} 表达式（每帧求值会覆盖锚点归一化）",
                    )
                }
                el.x = clampX(el.x - el.w / 2f)
                el.y = clampCoord(el.y - el.h / 2f)
            }
            if (type != "text" && (o.has("content") || o.has("size") || o.has("align") || o.has("dir") || o.has("hollow") || o.has("mw") || o.has("font"))) {
                throw IllegalArgumentException("content/size/align/dir/hollow/mw/font 仅 text 元素支持")
            }
            // 专属字段严格性（与手机端 HudDsl 同步）
            if (type != "circle" && (o.has("rx") || o.has("ry"))) {
                throw IllegalArgumentException("rx/ry 仅 circle 元素支持")
            }
            if (type != "polygon" && o.has("pts")) {
                throw IllegalArgumentException("pts 仅 polygon 元素支持（任意顶点串 \"x,y x,y ...\"；$type 没有）")
            }
            if (type != "rect" && o.has("radius")) {
                throw IllegalArgumentException("radius 仅 rect 元素支持")
            }
            if (type != "image" && type != "video" && o.has("id")) {
                throw IllegalArgumentException("id 仅 image 元素支持（hud_image 登记的资源引用）")
            }
            if (type != "image" && type != "video" && (o.has("mask") || o.has("blend"))) {
                throw IllegalArgumentException("mask/blend 仅 image 元素支持（蒙版与混合只对位图有意义）")
            }
            if (type == "image" && (o.has("stroke") || o.has("fillInk") || o.has("width") || o.has("dash"))) {
                throw IllegalArgumentException("image 不支持 stroke/fillInk/width/dash（墨线体系仅矢量元素）")
            }
            // bind 数据绑定：白名单 + as 映射 + 单场景上限（与手机端 HudDsl 同步）
            o.optJSONObject("bind")?.let { bind ->
                val key = bind.optString("key").trim()
                if (key.isEmpty()) throw IllegalArgumentException("bind 缺 key")
                val keyType = when {
                    key in BIND_PERCENT_KEYS -> "percent"
                    key in BIND_ENUM_KEYS -> "enum"
                    key in BIND_NUMBER_KEYS -> "number"
                    key in BIND_HEAD_KEYS -> "number"
                    // ext.* 动态键（2026-10-27 P1-2）：归 number 语义（比例映射须显式 max）；与手机端同步
                    isExtKey(key) -> "number"
                    key in BIND_TEXT_KEYS -> "text"
                    else -> throw IllegalArgumentException(
                        "bind.key 不在白名单：$key（可选：battery_glass/battery_phone/link/ai_state/music/timer/" +
                            "calendar_next/unread/gps_speed/gps_bearing/steps/music_pos/mouth/head_yaw/head_pitch/tool_result、" +
                            "或动态键 ext.名字——hud_display 的 data 参数写入）",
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
                    "bar" -> type == "rect"
                    "progress" -> type == "line"
                    // spark：历史趋势折线，host=line（(x,y)-(x2,y2) bbox 为趋势区；与手机端同步）
                    "spark" -> type == "line"
                    // offset：任意元素可位移（dot 眼芯/image 主视觉/text 标签都合法；与手机端同步）
                    else -> true
                }
                if (!asTypeOk) throw IllegalArgumentException("bind.as=$asName 不适用于 type=$type")
                val asKeyOk = when (asName) {
                    // percent 恒 100 满量程；number/head 键量程各异须显式 max（2026-10-25 P1-2，与手机端同步）
                    "sweep", "count", "bar", "progress", "offset" -> keyType == "percent" || keyType == "number"
                    // spark：窗口内自动 min/max 归一化，不需要 max（2026-10-27，与手机端同步）
                    "spark" -> keyType == "percent" || keyType == "number"
                    "enum" -> keyType == "enum"
                    else -> true
                }
                if (!asKeyOk) {
                    throw IllegalArgumentException(
                        "bind.as=$asName 不能绑定 $keyType 类键 $key" +
                            "（sweep/count/bar/progress/offset/spark←percent 或 number、enum←enum、text←任意）",
                    )
                }
                el.bindKey = key
                el.bindAs = asName
                binds[0]++
                if (binds[0] > MAX_BIND_ELEMENTS) throw IllegalArgumentException("bind 元素过多")
                // max 满量程（2026-10-25 P1-2，与手机端 HudDsl 同步）：
                //  - percent 键恒 100：显式 max 拒绝（冗余）
                //  - number/head 键比例映射（含 as=offset）：必须显式 max（钳 2..999999）
                //  - as=text/enum/spark 不按比例：拒绝 max（spark 窗口内自动 min/max，2026-10-27）
                val proportional =
                    asName == "sweep" || asName == "count" || asName == "bar" || asName == "progress" || asName == "offset"
                if (bind.has("max")) {
                    if (!proportional) {
                        throw IllegalArgumentException(
                            "bind.max 仅比例映射 as=sweep/count/bar/progress/offset 支持" +
                                "（as=$asName " + if (asName == "spark") "窗口内自动 min/max 归一化，不用 max" else "用原值" + "）",
                        )
                    }
                    if (keyType == "percent") {
                        throw IllegalArgumentException("percent 键 $key 满量程恒 100，不需要 bind.max")
                    }
                    // optString 而非 optDouble：org.json 两实现对数字强转语义有差异，统一 toString+解析
                    val m = bind.optString("max").trim().toFloatOrNull()
                        ?: throw IllegalArgumentException("bind.max 必须是数字（$key 的满量程，如 gps_speed 给 120）")
                    if (m < 2f || m > 999999f) {
                        throw IllegalArgumentException("bind.max 须在 2..999999（$key 的满量程，给了 $m）")
                    }
                    el.bindMax = m
                } else if (proportional) {
                    if (keyType == "percent") {
                        el.bindMax = 100f
                    } else {
                        throw IllegalArgumentException(
                            "number 键 $key 做比例映射必须显式 bind.max（满量程，如 gps_speed 给 max:120；" +
                                "只要原值显示请用 as=text）",
                        )
                    }
                }
                // format 显示模板（2026-10-26，与手机端 HudDsl.parseEl 同步）：仅 as=text；
                // 必须含 {v} 占位符；其余花括号拒绝。渲染端替换后超 20 字符再截。
                if (bind.has("format")) {
                    if (asName != "text") {
                        throw IllegalArgumentException("bind.format 仅 as=text 支持（as=$asName 的显示值不是文本替换）")
                    }
                    val fmt = bind.optString("format")
                    if (fmt.length > MAX_TEXT_CHARS) {
                        throw IllegalArgumentException("bind.format 过长（${fmt.length} > $MAX_TEXT_CHARS）")
                    }
                    if (!fmt.contains("{v}")) {
                        throw IllegalArgumentException("bind.format 必须含 {v} 占位符（如 \"{v} km/h\"），否则就是静态文本")
                    }
                    if (fmt.replace("{v}", "").any { it == '{' || it == '}' }) {
                        throw IllegalArgumentException("bind.format 除 {v} 外不允许出现花括号（$fmt）")
                    }
                    el.bindFormat = fmt
                }
                // fadeMs 淡出（2026-10-29 歌词逐字数据流配套；与手机端 HudDsl.parseEl 同步）：
                // 键值变化后元素线性淡出。透明度 = 1 - (now - 键值变化锚点)/fadeMs
                // （锚点 = 数据到达时刻，handleData 记 anchorMap）；缺省 0 = 不淡出。任意 bind 元素可用。
                if (bind.has("fadeMs")) {
                    val fade = bind.optString("fadeMs").trim().toFloatOrNull()
                        ?: throw IllegalArgumentException("bind.fadeMs 必须是数字（毫秒，如 fadeMs:4000）")
                    if (fade < 100f || fade > 10000f) {
                        throw IllegalArgumentException("bind.fadeMs 须在 100..10000 毫秒（给了 $fade）")
                    }
                    el.bindFadeMs = fade
                }
                // offset 位移参数（2026-10-26；仅 as=offset；与手机端 HudDsl.parseEl 同步）：
                //  axis：主轴（key 绑定的轴），默认 x；key2：另一轴的数值键（可选，须≠key）；
                //  amp：满量程最大位移 px，|amp| 1..160，负值=反向。
                if (asName != "offset" && (bind.has("axis") || bind.has("amp") || bind.has("key2"))) {
                    throw IllegalArgumentException("bind.axis/amp/key2 仅 as=offset 支持（as=$asName 是值映射不是位移）")
                }
                if (asName == "offset") {
                    val axis = bind.optString("axis", "x").trim()
                    if (axis != "x" && axis != "y") {
                        throw IllegalArgumentException("bind.axis 只支持 x 或 y（主轴=key 绑定的轴；给了 $axis）")
                    }
                    el.bindAxis = axis
                    val amp = bind.optString("amp").trim().toFloatOrNull()
                        ?: throw IllegalArgumentException("offset 必须显式 bind.amp（满量程最大位移 px，如 amp:18）")
                    if (kotlin.math.abs(amp) < 1f || kotlin.math.abs(amp) > 160f) {
                        throw IllegalArgumentException("bind.amp 绝对值须在 1..160（最大位移 px；负值=反向；给了 $amp）")
                    }
                    el.bindAmp = amp
                    val k2 = bind.optString("key2").trim()
                    if (k2.isNotEmpty()) {
                        if (k2 == key) {
                            throw IllegalArgumentException(
                                "bind.key2 与 key 相同（两轴须绑不同键，如 key:head_yaw + key2:head_pitch）",
                            )
                        }
                        if (k2 !in BIND_PERCENT_KEYS && k2 !in BIND_NUMBER_KEYS && k2 !in BIND_HEAD_KEYS &&
                            !isExtKey(k2)
                        ) {
                            throw IllegalArgumentException("bind.key2 须是数值键（percent/number/head/ext.*；给了 $k2）")
                        }
                        el.bindKey2 = k2
                    }
                }
                if (asName == "count") {
                    val right = zone[0] + dx + zone[2]
                    el.maxDots = ((right - el.x) / el.step).toInt().coerceIn(1, 16)
                }
            }
            // as=bar 填充墨色（rect 比例条；轨道用 fillInk，填充用 barFill，默认亮绿 3；与手机端同步）
            if (o.has("barFill")) {
                if (type != "rect" || el.bindAs != "bar") {
                    throw IllegalArgumentException("barFill 仅 as=bar 的 rect 支持（比例填充条）")
                }
                el.barFill = o.optInt("barFill", 3).coerceIn(0, 3)
            }
        // bindOn 条件显隐（与手机端 HudDsl 同步）：
        //  - "enum键:值"：相等比较（link/ai_state/music）
        //  - "数值键:比较符值"（如 timer:<300）：阈值比较（percent/number 键，2026-10-25 P0-1）
        // 解析期拆成 key/op/值，渲染端零解析。
        o.optString("bindOn").trim().takeIf { it.isNotEmpty() }?.let { bo ->
            val k = bo.substringBefore(':').trim()
            // ⚠️ 必须显式传 missingDelimiterValue=""：无冒号时单参版返回整串，"link" 会被当成 link:link 放过
            val rest = bo.substringAfter(':', "").trim()
            // rest 以比较符开头 → 阈值比较（<= 优先于 <：取最长匹配）
            val op = BIND_ON_OPS.filter { rest.startsWith(it) }.maxByOrNull { it.length }
            if (op != null) {
                if (k !in BIND_NUMERIC_KEYS && !isExtKey(k)) {
                    throw IllegalArgumentException(
                        "bindOn 阈值比较 \"key:比较符值\" 仅支持数值键（percent：battery_glass/battery_phone；" +
                            "number：timer/calendar_next/unread/gps_speed/gps_bearing/steps；动态键 ext.*），" +
                            "enum 键 link/ai_state/music 与 ext 键文本值用 \"key:值\" 相等比较",
                    )
                }
                val cv = rest.substring(op.length).trim().toFloatOrNull()
                    ?: throw IllegalArgumentException("bindOn 阈值必须是数字：$bo（如 timer:<300）")
                el.bindOn = bo
                el.bindOnKey = k
                el.bindOnOp = op
                el.bindOnCmp = cv
            } else {
                if (k in BIND_NUMERIC_KEYS) {
                    throw IllegalArgumentException(
                        "数值键 $k 要做阈值比较请写 \"key:比较符值\"，如 $k:<300（相等比较仅 enum 键与 ext.* 键）",
                    )
                }
                if ((k !in BIND_ENUM_KEYS && !isExtKey(k)) || rest.isEmpty()) {
                    throw IllegalArgumentException(
                        "bindOn 格式 \"key:值\"，key 仅 enum 键（link/ai_state/music）或动态键 ext.*",
                    )
                }
                el.bindOn = bo
                el.bindOnKey = k
                el.bindOnOp = null
                el.bindOnVal = rest
            }
        }
            // 组合动画：单对象或数组（≤2，按实例计数进护栏；与手机端 HudDsl.parseAnims 同源）
            el.anims = parseAnims(o, type, el.dashOn, el.dashOff)
            anims[0] += el.anims.size
            if (type == "ping") anims[0]++
            return el
        }

        /** anim 解析（与手机端 HudDsl.parseAnims 同源）：单对象或数组 ≤2，数值越界钳制、结构性错误拒绝 */
        /**
         * o 的 anim（对象/数组）里是否含指定 type（解析早期判定用；与手机端 HudDsl.hasAnimType 同源同步）。
         * anim 正式校验在 parseAnims（晚于 text 分支），marquee 的多行互斥 / 字符上限放宽
         * 必须先行判定——只看 type 不做参数校验，非法参数交给 parseAnims 报。
         */
        private fun hasAnimType(o: JSONObject, t: String): Boolean {
            val raw = o.opt("anim") ?: return false
            return when (raw) {
                is JSONObject -> raw.optString("type") == t
                is JSONArray -> (0 until raw.length()).any { raw.optJSONObject(it)?.optString("type") == t }
                else -> false
            }
        }

        /**
         * content 插值解析（2026-10-30 v2.4；与手机端 HudDsl.parseTpl 同源逐行一致）：
         * 拆成字面量段 lits（n+1）+ 表达式段 tplNodes（n），解析期编译、渲染端每帧只拼接。
         */
        // ══PARSE-SYNC(tpl)-BEGIN══
        private fun parseTpl(src: String, el: El) {
            val lits = ArrayList<String>()
            val nodes = ArrayList<HudExpr.Node?>()
            var i = 0
            val sb = StringBuilder()
            while (i < src.length) {
                val st = src.indexOf(TPL_OPEN, i)
                if (st < 0) {
                    sb.append(src, i, src.length)
                    break
                }
                sb.append(src, i, st)
                val end = src.indexOf('}', st)
                if (end < 0) throw IllegalArgumentException("content 插值缺少右花括号 }：$src")
                if (nodes.size >= MAX_TPL_SEGMENTS) {
                    throw IllegalArgumentException("content 插值段过多（> $MAX_TPL_SEGMENTS；用多条 text 元素分担）")
                }
                val body = src.substring(st + TPL_OPEN.length, end).trim()
                lits.add(sb.toString())
                sb.setLength(0)
                nodes.add(HudExpr.compile(body))
                i = end + 1
            }
            lits.add(sb.toString())
            el.tplLits = lits
            el.tplNodes = nodes
        }
        // ══PARSE-SYNC(tpl)-END══

        private fun parseAnims(o: JSONObject, type: String, dashOn: Float, dashOff: Float): List<Anim> {
            val raw = o.opt("anim") ?: return emptyList()
            val items: List<JSONObject> = when (raw) {
                is JSONObject -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map {
                    raw.optJSONObject(it) ?: throw IllegalArgumentException("anim[$it] 不是对象")
                }
                else -> throw IllegalArgumentException("anim 必须是对象或数组")
            }
            if (items.size > 2) throw IllegalArgumentException("组合动画最多 2 个")
            val out = ArrayList<Anim>(items.size)
            for (a in items) {
                val at = a.optString("type")
                if (at !in KNOWN_ANIMS) throw IllegalArgumentException("未知动画 $at")
                // v4.1：sway 是唯一允许多实例的动画（逐实例求和；dx/dy 异周期叠李萨如轨迹）。
                // 与 glass-theme HudEngine.parseAnims / 手机端 HudDsl.parseAnims 同规则。
                if (at != "sway" && out.any { it.type == at }) {
                    throw IllegalArgumentException("同元素动画类型重复：$at")
                }
                if (at == "scale" && type !in SCALE_TYPES) {
                    throw IllegalArgumentException("scale 仅适用于 circle/rect/dot/polygon")
                }
                if (at == "orbit" && type == "image") {
                    throw IllegalArgumentException("orbit 不适用于 image（orbit 会以圆点替代元素本体）")
                }
                if (at == "glow" && type == "ping") throw IllegalArgumentException("ping 不支持 glow")
                if (at == "marquee" && type != "text") {
                    throw IllegalArgumentException("marquee 仅适用于 text（水平循环滚动；$type 没有）")
                }
                // marquee 与 fall 互斥（与手机端同步）：x 向滚动与 y 向循环并存时裁剪窗随 fall 平移出屏
                if (at == "marquee" && out.any { it.type == "fall" }) {
                    throw IllegalArgumentException("marquee 与 fall 不共存（滚动与垂直循环位移冲突）")
                }
                if (at == "fall" && out.any { it.type == "marquee" }) {
                    throw IllegalArgumentException("fall 与 marquee 不共存（垂直循环与水平滚动冲突）")
                }
                if (at == "dashFlow") {
                    if (dashOn <= 0f || dashOff <= 0f) throw IllegalArgumentException("dashFlow 需要元素带 dash:[on,off]")
                    if (type in NO_DASHFLOW_TYPES) throw IllegalArgumentException("dashFlow 不适用于 $type")
                }
                // ease 缓动（2026-10-30；与手机端 HudDsl.parseAnims 同步）：流动动画拒绝；spin/orbit 须 once
                val easeVal = a.optString("ease", "linear").ifBlank { "linear" }
                if (easeVal !in KNOWN_EASE) {
                    throw IllegalArgumentException("anim 未知缓动 $easeVal（可选：linear/in/out/inout/back）")
                }
                if (easeVal != "linear") {
                    if (at in FLOW_ANIMS) {
                        throw IllegalArgumentException("ease 不适用于 $at（流动动画加缓动会在循环点产生速度断裂）")
                    }
                    if ((at == "spin" || at == "orbit") && !a.optBoolean("once", false)) {
                        throw IllegalArgumentException("spin/orbit 的 ease 需配合 once:true（无限循环加缓动会在循环点断裂）")
                    }
                }
                out.add(
                    Anim(
                        type = at,
                        period = optF(a, "period", 10f).coerceIn(1f, 300f),
                        phase = optF(a, "phase", 0f).coerceIn(0f, 360f),
                        reverse = a.optBoolean("reverse", false),
                        orbitR = clampCoord(optF(a, "orbitR", 100f)),
                        amp = optF(a, "amp", if (at == "glow") 0.5f else 0.3f).coerceIn(0f, 0.9f),
                        // fall/marquee：匀速循环位移，speed = px/s 钳 [10,300]（与手机端同步）
                        speed = if (at == "fall" || at == "marquee") optF(a, "speed", 60f).coerceIn(10f, 300f)
                        else optF(a, "speed", 30f).coerceIn(1f, 300f),
                        // 时间编排（2026-10-26，与手机端 HudDsl.parseAnims 同步）：
                        // delay 起始延迟秒；once=true 只播一个周期后冻结在终态
                        delay = optF(a, "delay", 0f).coerceIn(0f, 300f),
                        once = a.optBoolean("once", false),
                        ease = easeVal,
                        // v4 loop（2026-12-04 与 glass-theme/手机端同步）：0=无限；N=播 N 周期后冻结
                        loop = run {
                            val lp = a.optInt("loop", 0)
                            if (lp < 0 || lp > 60) {
                                throw IllegalArgumentException("anim.loop 须 0..60（0=无限循环；N=播 N 周期后冻结；给了 $lp）")
                            }
                            if (lp > 0 && a.optBoolean("once", false)) {
                                throw IllegalArgumentException("anim loop 与 once 二选一（loop:1 等价 once:true）")
                            }
                            lp
                        },
                        // v4 fall.dir（仅 fall 消费；其他类型写了不读，缺省 90 无副作用）
                        dir = if (at == "fall") optF(a, "dir", 90f).coerceIn(0f, 360f) else 90f,
                        // v4.1 sway dx/dy（仅 sway 消费；全 0 振幅无位移意义 → 拒绝，与两端同步）
                        dx = if (at == "sway") clampCoord(optF(a, "dx", 0f)) else 0f,
                        dy = if (at == "sway") clampCoord(optF(a, "dy", 0f)) else 0f,
                    ),
                )
                if (at == "sway" && out.last().dx == 0f && out.last().dy == 0f) {
                    throw IllegalArgumentException("anim sway.dx/dy 至少一个非 0（全 0 = 无位移，无意义）")
                }
            }
            return out
        }

        // ── v2 宏实例参数（解析期静态替换；⚠️ 与手机端 HudDsl 同步）──

        /**
         * 宏参数静态替换：把元素 JSON 数值属性里 "p.名字"/"p.名字|缺省" 替换为实际数字。
         * 返回副本 —— 宏定义被多个 use 共享，绝不能原地改；替换后与普通元素无异。
         * expr 字符串内做 "p.名字" 子串替换（"expr:(t*p.v0)%h" → "expr:(t*60)%h"）；
         * 递归覆盖 anim（对象/数组）与 dash 数组；其余字段出现 p.* 一律拒绝（结构字段不可参数化）。
         */
        private fun substParams(o: JSONObject, scope: Map<String, String>): JSONObject {
            val out = JSONObject()
            for (key in o.keys()) {
                val v = o.opt(key)
                when {
                    v is String && v.startsWith(PARAM_PREFIX) -> {
                        if (key !in P_SUBST_KEYS) {
                            throw IllegalArgumentException(
                                "宏参数不支持属性 $key（仅数值/颜色/字体等可参数化；zone/type/content/d 等结构字段不可）",
                            )
                        }
                        val s = resolveParam(v, scope)
                        // 数值属性仍按数字写入（保持 JSON 类型语义）；枚举/颜色属性保持字符串
                        if (key in NUMERIC_SUBST_KEYS) {
                            out.put(key, s.toDoubleOrNull() ?: throw IllegalArgumentException(
                                "宏参数 $key 需要数字，p 值 '$s' 不是数字（颜色/字体等枚举字段才可传字符串）",
                            ))
                        } else {
                            out.put(key, s)
                        }
                    }
                    v is String && v.startsWith(HudExpr.PREFIX) -> {
                        if (key !in NUMERIC_SUBST_KEYS) {
                            throw IllegalArgumentException("宏参数不支持属性 $key（expr 仅支持数值属性）")
                        }
                        out.put(key, substExprParams(v, scope))
                    }
                    key == "anim" && v is JSONObject -> out.put(key, substParams(v, scope))
                    key == "anim" && v is JSONArray -> {
                        val arr = JSONArray()
                        for (i in 0 until v.length()) {
                            val item = v.optJSONObject(i) ?: throw IllegalArgumentException("anim[$i] 不是对象")
                            arr.put(substParams(item, scope))
                        }
                        out.put(key, arr)
                    }
                    key == "grad" && v is JSONObject -> {
                        // grad.from/to 是端点色字符串，可宏参数化（与手机端同步）
                        out.put(key, substParams(v, scope))
                    }
                    key == "dash" && v is JSONArray -> {
                        val arr = JSONArray()
                        for (i in 0 until v.length()) {
                            val item = v.opt(i)
                            if (item is String && item.startsWith(PARAM_PREFIX)) {
                                arr.put(resolveParam(item, scope).toDoubleOrNull() ?: throw IllegalArgumentException(
                                    "dash 元素需要数字，p 值 '$item' 不是数字",
                                ))
                            } else {
                                arr.put(item)
                            }
                        }
                        out.put(key, arr)
                    }
                    else -> out.put(key, v)
                }
            }
            return out
        }

        /** 解析 "p.名字" / "p.名字|缺省" → 字符串（与手机端 HudDsl.resolveParam 同源） */
        private fun resolveParam(spec: String, scope: Map<String, String>): String {
            val body = spec.substring(PARAM_PREFIX.length)
            val name = body.substringBefore('|')
            if (!name.matches(PARAM_NAME)) {
                throw IllegalArgumentException("宏参数名非法：$name（[a-z] 开头，字母数字 ≤12 字符）")
            }
            scope[name]?.let { return it }
            if (body.contains('|')) return body.substringAfter('|')
            throw IllegalArgumentException("宏参数 p.$name 未提供：use 的 p 里给出该参数，或写成 \"$spec|<缺省值>\"")
        }

        // expr 体内 p.名字 引用：宽松匹配用于校验非法名，严格匹配用于替换（含 |缺省）
        private val P_LOOSE = Regex("p\\.[a-zA-Z0-9_]+")
        private val P_REF_IN_EXPR = Regex("p\\.([a-z][a-zA-Z0-9]{0,11})(\\|-?\\d+(?:\\.\\d+)?)?")

        /** expr 字符串内的宏参数子串替换："expr:(t*p.v0)%h" → "expr:(t*60)%h"；非法名/未提供 → 报错 */
        private fun substExprParams(src: String, scope: Map<String, String>): String {
            for (m in P_LOOSE.findAll(src)) {
                val name = m.value.substring(2).substringBefore('|')
                if (!name.matches(PARAM_NAME)) {
                    throw IllegalArgumentException("宏参数名非法：$name（[a-z] 开头，字母数字 ≤12 字符）")
                }
            }
            return P_REF_IN_EXPR.replace(src) { m ->
                val name = m.groupValues[1]
                val v = scope[name]
                when {
                    v != null -> v.toDoubleOrNull()?.let { fmtParamNum(it) } ?: throw IllegalArgumentException(
                        "expr 里的宏参数 p.$name 必须是数字（当前值 '$v' 是字符串，仅颜色/字体等枚举字段可传字符串）",
                    )
                    m.groupValues[2].isNotEmpty() -> m.value.substringAfter('|')
                    else -> throw IllegalArgumentException(
                        "宏参数 p.$name 未提供：use 的 p 里给出该参数，或写成 \"p.$name|<缺省数字>\"",
                    )
                }
            }
        }

        /** Double → 紧凑数字字面量（整数不带小数点；避免科学计数法进表达式；与手机端同步） */
        private fun fmtParamNum(d: Double): String {
            if (!d.isFinite()) return "0"
            // 2026-11-20 修：cos(90°)=6.1e-17 这类浮点残差若走 BigDecimal 平铺会变成
            // "0.0000000000000030616..."（30 位数字），撞 expr 字面量 6 位上限（digits 数数字字符）。
            // 极小值直接归零；其余保留 3 位小数——HUD 像素画布 0.001px 精度足够，
            // 且坐标(|d|<1000)下字面量 ≤6 位数字。
            if (Math.abs(d) < 1e-4) return "0"
            val q = Math.round(d * 1000.0) / 1000.0
            return if (q == Math.floor(q) && Math.abs(q) < 1e15) q.toLong().toString()
            else java.math.BigDecimal.valueOf(q).stripTrailingZeros().toPlainString()
        }

        /** 宏定义静态扫描：校验 p.* 参数名格式 + 每宏引用处数 ≤ 上限（含 anim/dash 内层；与手机端同步） */
        private fun scanMacroParams(arr: JSONArray, macroName: String) {
            var refs = 0
            fun walk(o: JSONObject) {
                for (key in o.keys()) {
                    val v = o.opt(key)
                    if (v is String && v.startsWith(PARAM_PREFIX)) {
                        val pname = v.substring(PARAM_PREFIX.length).substringBefore('|')
                        if (!pname.matches(PARAM_NAME)) {
                            throw IllegalArgumentException(
                                "宏 $macroName 参数名非法：$pname（[a-z] 开头，字母数字 ≤12 字符）",
                            )
                        }
                        refs++
                        if (refs > MAX_MACRO_PARAM_REFS) {
                            throw IllegalArgumentException(
                                "宏 $macroName 参数引用过多（>$MAX_MACRO_PARAM_REFS），请拆分宏或减少变体",
                            )
                        }
                    } else if (v is String && v.startsWith(HudExpr.PREFIX)) {
                        // expr 体内 p.名字 引用同样计数与校验（docs/hud-dsl-framework.md §1）
                        for (mm in P_LOOSE.findAll(v)) {
                            val pname = mm.value.substring(2).substringBefore('|')
                            if (!pname.matches(PARAM_NAME)) {
                                throw IllegalArgumentException(
                                    "宏 $macroName 参数名非法：$pname（[a-z] 开头，字母数字 ≤12 字符）",
                                )
                            }
                            refs++
                            if (refs > MAX_MACRO_PARAM_REFS) {
                                throw IllegalArgumentException(
                                    "宏 $macroName 参数引用过多（>$MAX_MACRO_PARAM_REFS），请拆分宏或减少变体",
                                )
                            }
                        }
                    } else if (key == "anim" && v is JSONObject) {
                        walk(v)
                    } else if (key == "anim" && v is JSONArray) {
                        for (i in 0 until v.length()) walk(v.optJSONObject(i) ?: throw IllegalArgumentException("anim[$i] 不是对象"))
                    } else if (key == "dash" && v is JSONArray) {
                        for (i in 0 until v.length()) {
                            val item = v.opt(i)
                            if (item is String && item.startsWith(PARAM_PREFIX)) {
                                refs++
                                if (refs > MAX_MACRO_PARAM_REFS) {
                                    throw IllegalArgumentException("宏 $macroName 参数引用过多（>$MAX_MACRO_PARAM_REFS）")
                                }
                            }
                        }
                    }
                }
            }
            for (i in 0 until arr.length()) {
                walk(arr.optJSONObject(i) ?: throw IllegalArgumentException("宏 $macroName 第 $i 项不是对象"))
            }
        }

        // ══PARSE-SYNC(path)-BEGIN══
        private fun validatePath(d: String) {
            for (ch in d) {
                if (ch.isWhitespace() || ch == ',' || ch == '.' || ch == '-' || ch.isDigit()) continue
                if (ch.uppercaseChar() in ALLOWED_PATH_CMDS && !ch.isLowerCase()) continue
                throw IllegalArgumentException(
                    "path.d 含不支持指令 '$ch'（支持绝对坐标 M/L/H/V/C/Q/A/Z；v2.1 加 A=椭圆弧）",
                )
            }
            // 审计修 2026-10-26：字符集校验外，按指令模拟 token 化校验参数个数（与 buildPath 消费规则一致）。
            // 参数不全的 d（如 "M 0 0 L 50"）渲染期会数组越界，解析期直接拒绝（与手机端 HudDsl 规则一致）
            val toks = PATH_ARG_TOKENS.findAll(d).map { it.value }.toList()
            var ti = 0
            var cmd = 'M'
            while (ti < toks.size) {
                val t = toks[ti]
                if (t.length == 1 && t[0].isLetter()) {
                    cmd = t[0]
                    ti++
                    if (cmd == 'Z') continue
                }
                val need = when (cmd) {
                    'M', 'L' -> 2
                    'H', 'V' -> 1
                    'C' -> 6
                    'Q' -> 4
                    'A' -> 7
                    else -> throw IllegalArgumentException("path.d 指令 Z 后不应直接跟数值")
                }
                if (ti + need > toks.size) {
                    throw IllegalArgumentException("path.d 指令 $cmd 参数不足（需 $need 个）")
                }
                // v2.1 A rx ry rot large-arc sweep x y：两个布尔标志严格 0/1（与手机端同步）
                if (cmd == 'A') {
                    val laf = toks[ti + 3].toIntOrNull()
                    val sf = toks[ti + 4].toIntOrNull()
                    if (laf == null || sf == null || laf !in 0..1 || sf !in 0..1) {
                        throw IllegalArgumentException("path.d 指令 A 的 large-arc/sweep 标志只能是 0 或 1（A rx ry rot large-arc sweep x y）")
                    }
                }
                ti += need
            }
        }
        // ══PARSE-SYNC(path)-END══

        /** validatePath 参数个数校验的 token 化正则（与渲染期 TOKEN_REGEX 一致；小写指令已被字符集校验拒绝） */
        private val PATH_ARG_TOKENS = Regex("[AMLHVQCZ]|-?\\d+(?:\\.\\d+)?")

        /**
         * v2.1 polygon.pts 解析（2026-10-30，与手机端 HudDsl.parsePts 逐行同源）：
         * "x,y x,y ..." → FloatArray（x/y 交替）；≥3 且 ≤MAX_PTS 个顶点，坐标不钳制。
         */
        // ══PARSE-SYNC(pts)-BEGIN══
        private fun parsePts(s: String): FloatArray {
            val toks = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (toks.size < 3) {
                throw IllegalArgumentException("polygon.pts 至少 3 个顶点（给了 ${toks.size}，格式 \"x,y x,y ...\" 空格分隔）")
            }
            if (toks.size > MAX_PTS) {
                throw IllegalArgumentException("polygon.pts 顶点过多（${toks.size} > $MAX_PTS；更多边的形状用 path 的 C/Q 曲线）")
            }
            val out = FloatArray(toks.size * 2)
            toks.forEachIndexed { i, t ->
                val parts = t.split(',')
                if (parts.size != 2) {
                    throw IllegalArgumentException("polygon.pts 第 ${i + 1} 个顶点 '$t' 格式错（应为 \"x,y\" 数值对，顶点间空格分隔）")
                }
                val x = parts[0].toFloatOrNull()
                val y = parts[1].toFloatOrNull()
                if (x == null || y == null || !x.isFinite() || !y.isFinite()) {
                    throw IllegalArgumentException("polygon.pts 第 ${i + 1} 个顶点 '$t' 不是数字对")
                }
                out[i * 2] = x
                out[i * 2 + 1] = y
            }
            return out
        }
        // ══PARSE-SYNC(pts)-END══

        private fun optF(o: JSONObject, key: String, def: Float): Float =
            o.optDouble(key, def.toDouble()).toFloat()

        private fun optF(v: Double?, def: Float): Float =
            (v ?: def.toDouble()).toFloat()

        private fun clampF(v: Double, min: Double, max: Double): Float = v.coerceIn(min, max).toFloat()

        private fun clampCoord(v: Float): Float = v.coerceIn(-50f, 690f)

        /**
         * x 轴坐标钳制（2026-10-30 对齐修复：文档护栏表「[-50,530]×[-50,690]」与 expr 求值钳制
         * （x/x2 ∈ [-50,530]）早已写明 x 上限 530，静态 x 此前却沿用 clampCoord 放宽到 690——
         * 两处不一致。现统一：x/x2 ∈ [-50,530]（= full 区域中心 ±290 偏移的物理屏界），y/y2/
         * 半径/宽高仍 [-50,690]。⚠️ 与手机端 HudDsl.clampX 同源双副本，改必须两端同步。
         */
        private fun clampX(v: Float): Float = v.coerceIn(-50f, 530f)
    }

    // ── 控制器 ──

    private var hudView: HudView? = null
    private var wm: WindowManager? = null
    private var ticker: ValueAnimator? = null

    /**
     * 灭屏暂停的 ticker 标记（2026-10-24 省电）：灭屏 cancel、亮屏重启；场景消失时清除。
     * 只对「本在跑的 ticker」置位 —— 静态场景/无场景灭屏无动作可做。
     */
    private var screenPausedTicker = false

    /** 灭屏暂停的头部 IMU 标记（2026-10-28）：与 [screenPausedTicker] 同套路，亮屏按 needsHead 恢复 */
    private var screenPausedHead = false

    /** 头部 IMU 当前是否挂着（区分「场景不需要」与「被灭屏暂停」，避免亮屏时误挂） */
    private var headTracking = false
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

    init {
        // 自定义字体 resolver 注入（2026-10-30）：companion 静态作用域拿不到 service，
        // 在这里挂实现——读 filesDir/hud_fonts/<名字>.ttf；缺失/解码失败回退默认
        fontResolver = { id ->
            val f = java.io.File(service.filesDir, "hud_fonts/$id.ttf")
            val tf = if (f.isFile) runCatching { android.graphics.Typeface.createFromFile(f) }.getOrNull() else null
            if (tf == null) Log.w(TAG, "custom font missing/invalid: ${f.path}")
            tf
        }
        // 灭屏暂停 ticker / 亮屏恢复（2026-10-24 省电实测）：动画场景的帧循环灭屏后没人看，
        // 空转纯耗电。恢复时 tMs 由 elapsedRealtime 重算、相位连续；走秒绑定取 nowMs，不受影响。
        // addListener 立即回放当前屏幕态：灭屏中创建的控制器不会误启 ticker。
        // 内容活跃态（屏幕亮 && 手机在场）：Lab 划掉后动画/视差没有观众且场景不再更新，
        // 同样暂停 ticker + head tracker 省电；手机回来由 content listener 恢复。
        ScreenStateHub.addContentListener { on ->
            core.mainHandler.post {
                if (on) {
                    if (screenPausedTicker) {
                        screenPausedTicker = false
                        val v = hudView
                        if (v != null && (v.scene.hasAnim || v.scene.hasTickingBind)) {
                            Log.i(TAG, "ticker resumed: content active")
                            startTicker(v)
                        }
                    }
                    // 头部 IMU 同期恢复（2026-10-28 补：此前只恢复了 ticker，head tracker 在
                    // 息屏后仍以 50Hz 常跑，且每帧两次 String.format 分配 + invalidate）
                    if (screenPausedHead) {
                        screenPausedHead = false
                        val v = hudView
                        if (v != null && v.scene.needsHead) {
                            Log.i(TAG, "head tracker resumed: content active")
                            startHeadTracker()
                        }
                    }
                } else {
                    if (ticker != null) {
                        screenPausedTicker = true
                        ticker?.cancel()
                        ticker = null
                        Log.i(TAG, "ticker paused: content inactive")
                    }
                    // 灭屏停 IMU：没人看视差，传感器与字符串格式化都是纯浪费。
                    // 保留 dataMap 里的最后角度（不回中），亮屏时相位连续、不突跳。
                    if (headTracking) {
                        screenPausedHead = true
                        stopHeadTracker(clearData = false)
                        Log.i(TAG, "head tracker paused: screen off")
                    }
                }
            }
        }
    }

    // ── Head IMU 采集（2026-10-26 as=offset 的数据源；场景绑 head_yaw/head_pitch 才挂传感器）──
    // ⚠️ 数据在眼镜端本地注入 dataMap（眼动跟随要的是转头即动，走手机回环延迟/抖动不可接受）；
    // 手机端永不发送 head 键 ⇒ 无覆盖冲突；手机预览无此键 = 零位移（预览静态、真机动，语义见 cheatsheet）。

    /** 方向约定（真机实测校准点）：右转 → head_yaw 正、低头 → head_pitch 正（与屏幕 y 同向，眼芯跟随=抬头即上移）。若实测方向反了，只翻这里 */
    private val HEAD_YAW_SIGN = 1f    // 前向航向 atan2(东,北)：右转（俯视顺时针）航向增大 → 正
    private val HEAD_PITCH_SIGN = 1f  // asin(前向天顶分量)：低头（前向朝下）为正 → 正

    private val sensorManager: SensorManager? by lazy {
        service.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }

    /** 低通滤波后的当前头姿（度）；写 dataMap 节流 + 死区，静止时零重绘 */
    private val headListener = object : SensorEventListener {
        private val rotMatrix = FloatArray(16)
        private var filtYaw = 0f
        private var filtPitch = 0f
        private var lastWriteMs = 0L
        private var lastMotionMs = 0L      // 最近一次真实头部运动时刻（静止回中的抑制器）
        private var prevYawRaw = 0f        // 帧间差运动检测的上一帧原始角
        private var prevPitchRaw = 0f
        /** yaw 零位参考（tracker 启动后首个采样的航向）：RV 首采样即当前头向，归零让场景应用时眼芯居中 */
        var yawRefDeg: Float? = null

        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR) return
            // TYPE_GAME_ROTATION_VECTOR（2026-10-26 晚定案，勿再换）：本机 IMU = icm4x6xx（加速度+陀螺，
            // 无磁力计），QTI 融合层只产出 GRV——dumpsys sensorservice 全表无 rotation_vector(6)。
            // 曾试切 TYPE_ROTATION_VECTOR（误推断「AIUI 在用⇒硬件必有」），getDefaultSensor 返 null
            // ⇒ tracker 静默不启动 ⇒ 眼芯纹丝不动。AIUI 的 absoluteOrientation 另有通道，不能作选型依据。
            // GRV 无磁力计 ⇒ yaw 纯陀螺积分必漂移 ⇒ 静止回中（下方）是主补丁而非兜底。
            // 矩阵方向与符号（两轮真机校准，勿改回）：「世界→设备」矩阵取第 2 行 rotMatrix[2]/[6]/[10]
            // = 设备 Z 轴（屏法线朝眼）的世界方向 = 视线轴负向，atan2(Fx,Fy) 即航向、Fz 即俯仰；
            // pitch「低头=正」（与屏幕 y 同向，眼芯跟随自然）、yaw 右转=正。
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
            val fx = rotMatrix[2].toDouble(); val fy = rotMatrix[6].toDouble(); val fz = rotMatrix[10].toDouble()
            val pitch = HEAD_PITCH_SIGN * Math.toDegrees(Math.asin(fz.coerceIn(-1.0, 1.0))).toFloat()
            val heading = Math.toDegrees(Math.atan2(fx, fy)).toFloat()
            if (yawRefDeg == null) yawRefDeg = heading
            var rel = heading - yawRefDeg!!
            while (rel > 180f) rel -= 360f // ±180° 回绕：参考航向附近的跨界不能突跳
            while (rel < -180f) rel += 360f
            val yaw = HEAD_YAW_SIGN * rel
            // 低通（EMA 0.35）滤高频抖动；回调在主线程（registerListener 未传 Handler）
            filtYaw += (yaw - filtYaw) * 0.35f
            filtPitch += (pitch - filtPitch) * 0.35f
            val now = SystemClock.elapsedRealtime()
            // 运动检测（原始值帧间差 >0.25°/帧 ≈ 7.6°/s）：任何头部运动都推迟「静止回中」
            if (kotlin.math.abs(yaw - prevYawRaw) > 0.25f || kotlin.math.abs(pitch - prevPitchRaw) > 0.25f) {
                lastMotionMs = now
            }
            prevYawRaw = yaw; prevPitchRaw = pitch
            // 停即快回中（2026-10-26 用户拍板「不要 2.5s 等待，迅速回中」）：头一停（当帧无运动）
            // filtYaw 立即 ×0.82/帧 指数回中——回调 ~50Hz，约 0.3s 归位，视觉=甩头停下眼球立刻弹回；
            // <0.45° 直接归零。仅 yaw——pitch 是重力绝对参考，回中反而会跟真实头姿打架。
            // 运动检测仍保留：转头过程中不回中（否则跟真实头姿打架）。
            if (now - lastMotionMs > 60L) {
                if (kotlin.math.abs(filtYaw) < 0.45f) filtYaw = 0f else filtYaw *= 0.82f
            }
            if (now - lastWriteMs < 33) return // 写入节流 ≤30Hz（与 HUD 重绘率同量级）
            // 死区 0.4°：头静止时不写不 invalidate（省电；首次必然写入——dataMap 缺键当 999）
            val curYaw = dataMap["head_yaw"]?.toFloatOrNull() ?: 999f
            val curPitch = dataMap["head_pitch"]?.toFloatOrNull() ?: 999f
            if (kotlin.math.abs(filtYaw - curYaw) < 0.4f && kotlin.math.abs(filtPitch - curPitch) < 0.4f) return
            lastWriteMs = now
            dataMap["head_yaw"] = String.format(java.util.Locale.US, "%.1f", filtYaw)
            dataMap["head_pitch"] = String.format(java.util.Locale.US, "%.1f", filtPitch)
            hudView?.invalidate()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        /** 新场景开始：滤波态/运动检测态清零（stopHeadTracker 只清 dataMap，不清这里） */
        fun resetForNewScene() {
            filtYaw = 0f; filtPitch = 0f
            prevYawRaw = 0f; prevPitchRaw = 0f
            lastMotionMs = 0L; lastWriteMs = 0L
        }
    }

    // ── 自定义字体解析器注入（2026-10-30）：companion 是静态作用域拿不到 service，
    // 外层 init 注入 resolver（读 filesDir/hud_fonts/<名字>.ttf，LRU 4 槽在 companion）；
    // 缺失/解码失败 = 回退默认并 Log.w（不崩、不空字）。投放方式见 docs/hud-dsl.md「自定义字体」

    private fun startHeadTracker() {        val sm = sensorManager ?: return
        val s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (s == null) {
            Log.w(TAG, "head tracker: GAME_ROTATION_VECTOR unavailable")
            return
        }
        runCatching { sm.unregisterListener(headListener) }
        headListener.yawRefDeg = null // 场景应用=新零位：眼芯从居中开始跟
        headListener.resetForNewScene()
        val ok = runCatching { sm.registerListener(headListener, s, SensorManager.SENSOR_DELAY_GAME) }
            .getOrDefault(false)
        headTracking = ok
        Log.i(TAG, "head tracker started (ok=$ok)")
    }

    /**
     * 停头部 IMU。
     *
     * @param clearData true = 连 dataMap 里的头姿一起清（场景收起/切换时用，防串场）；
     *   false = 只反注册、保留最后角度（灭屏暂停用 —— 亮屏恢复时相位连续，眼芯不会突跳回中）
     */
    private fun stopHeadTracker(clearData: Boolean = true) {
        sensorManager?.let { sm -> runCatching { sm.unregisterListener(headListener) } }
        headTracking = false
        if (clearData) {
            // 清残留：下个不绑 head 的场景不能吃到上个场景的旧头姿
            dataMap.remove("head_yaw")
            dataMap.remove("head_pitch")
        }
    }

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

    /**
     * 压测直推入口（HudDebugReceiver → KeyButtonService.debugApplyHud）：与 [handleCtrl] 同路，
     * 但不经 CXR 桥/手机端，供 scripts/hud_stress.py 硬件摸底时用 adb 直接推场景。
     * 测完按数据回填护栏后，本方法与 HudDebugReceiver 可一并删。
     *
     * 异步 parse（2026-10-30）：广播回调在主线程，大场景 parse 曾达秒级（1328ms@769 expr 元素，
     * 2026-10-24 压测实测）⇒ 移单线程后台执行后 post 主线程。世代计数 latest-wins：连发多场景时
     * 只让最新一代生效，防「先发的大场景后解析完、覆盖后发的小场景」乱序。
     * 生产路径 [handleCtrl] 在 binder 线程解析，本就不占主线程。
     */
    private val parseExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "hud-parse").apply { isDaemon = true }
    }

    @Volatile
    private var parseGeneration = 0L

    fun debugApply(dsl: String, action: String) {
        when (action) {
            "hide" -> core.mainHandler.post { hide() }
            "try", "apply" -> {
                val gen = ++parseGeneration
                val t0 = SystemClock.elapsedRealtime()
                parseExecutor.execute {
                    val result = runCatching { HudSceneParser.parse(dsl) }
                    core.mainHandler.post {
                        if (gen != parseGeneration) return@post // 已有更新的场景在途，丢弃本代
                        result.onSuccess { scene ->
                            Log.i(
                                TAG,
                                "debug hud parsed in ${SystemClock.elapsedRealtime() - t0}ms: " +
                                    "elements=${scene.elements.size} anim=${scene.hasAnim}",
                            )
                            show(scene, persist = action == "apply")
                        }.onFailure { Log.w(TAG, "debug hud parse failed: ${it.message}") }
                    }
                }
            }
            else -> Log.w(TAG, "debug hud unknown action=$action")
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

    /** CXR 图片资源下行（binder 线程）：hud_image 登记的主视觉图，解码缓存供场景 DSL 按 id 引用 */
    fun handleImage(args: Caps?) {
        val payload = AiChannel.decodeHudImage(capsToStrings(args)) ?: run {
            Log.w(TAG, "hud_image: rejected invalid payload (size=${args?.size()})")
            return
        }
        val bmp = runCatching {
            val bytes = Base64.decode(payload.base64, Base64.NO_WRAP or Base64.NO_CLOSE)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
        if (bmp == null) {
            Log.w(TAG, "hud_image: decode failed id=${payload.id}")
            return
        }
        cacheImage(payload.id, bmp)
        Log.i(TAG, "hud_image: cached id=${payload.id} ${bmp.width}x${bmp.height}")
        core.mainHandler.post { hudView?.invalidate() }
    }

    // ── HUD 视频资源（2026-11-25）：分片接收 → 落盘 → DSL 画布内绘制（2026-11-26 改造）──
    // 旧方案用独立 WebView 浮层播 VP9 alpha，带来「绿色边框 + 播放器界面」：浮层是另一个
    // TYPE_APPLICATION_OVERLAY 窗口（自带边界），HTML video 在部分内核渲染出控件/海报。
    // 新方案：MediaCodec 解 webm → 灰度帧 → 交回 HudView 画布，与 image/text/dot 同一套
    // 坐标/缩放/mask/blend/expr。绿屏按亮度映射，黑底＝不发光＝视觉透明，无需 alpha。
    /** id → 落盘路径（视频文件在 filesDir/hud_videos/ 下） */
    private val videoPaths = LinkedHashMap<String, String>()
    /** id → 分片数组（攒齐 total 片才落盘；不足即返回，等后续片） */
    private val videoParts = HashMap<String, Array<String?>>()

    /**
     * CXR 视频资源下行（binder 线程）：按 id 累积分片，齐了落盘并重建浮层。
     *
     * 分片必要性：单视频 400–600KB，base64 后 ~800KB，远超单次 CXR 载荷。
     * 与 [AiuiFrontendController] 的 sourceStream 同思路（小片多次）。
     */
    fun handleVideo(args: Caps?) {
        val ch = AiChannel.decodeHudVideo(capsToStrings(args)) ?: run {
            Log.w(TAG, "hud_video: rejected invalid payload (size=${args?.size()})")
            return
        }
        var ready: Pair<String, ByteArray>? = null
        synchronized(videoParts) {
            var arr = videoParts[ch.id]
            if (arr == null || arr.size != ch.total) {
                arr = arrayOfNulls(ch.total)
                videoParts[ch.id] = arr
            }
            arr[ch.idx] = ch.piece
            if (arr.none { it == null }) {
                val b64 = arr.joinToString("") { it ?: "" }
                videoParts.remove(ch.id)
                val bytes = runCatching {
                    Base64.decode(b64, Base64.NO_WRAP or Base64.NO_CLOSE)
                }.getOrNull()
                if (bytes != null) ready = ch.id to bytes
            }
        }
        val (id, bytes) = ready ?: return
        val file = File(File(service.filesDir, "hud_videos").apply { mkdirs() }, "$id.webm")
        val ok = runCatching { file.writeBytes(bytes) }.isSuccess
        if (!ok) {
            Log.e(TAG, "hud_video: write failed id=$id")
            return
        }
        synchronized(videoPaths) {
            videoPaths.remove(id)
            videoPaths[id] = file.absolutePath
            while (videoPaths.size > MAX_VIDEOS) {
                val oldest = videoPaths.keys.first()
                videoPaths.remove(oldest)
                runCatching { File(File(service.filesDir, "hud_videos"), "$oldest.webm").delete() }
            }
        }
        Log.i(TAG, "hud_video: ready id=$id ${bytes.size} bytes")
        // 资源可能先于场景到达（本场景还没 apply）；也可能后到（换场景时资源已在）。
        // 两条路都调 syncVideoDecoders：只对「当前场景引用了、且资源已就绪」的 id 起解码器。
        core.mainHandler.post { hudView?.scene?.let { syncVideoDecoders(it) } }
    }

    /**
     * 按场景里的 video 元素启停解码器（DSL 画布内绘制，不再有独立浮层窗口）。
     * 解码器存 companion 静态表，drawEl 静态函数按 id 取当前帧。
     *  - 场景移除的 id → release（停线程，省电）
     *  - 新引用的 id 且资源已就绪 → 建 [VideoFrameDecoder]，出帧回调 invalidate HudView
     *  - 资源未就绪的 id → 跳过，等 [handleVideo] 落盘后再同步
     */
    private fun syncVideoDecoders(scene: Scene) {
        val wanted = scene.elements
            .filter { it.type == "video" && it.videoId != null }
            .associateBy { it.videoId!! }
        synchronized(decoders) {
            // 停掉场景不再引用的
            val stale = decoders.keys - wanted.keys
            for (id in stale) {
                decoders.remove(id)?.release()
                Log.i(TAG, "video decoder released: id=$id")
            }
            // 起新引用的（资源就绪才起）
            for ((id, el) in wanted) {
                if (decoders.containsKey(id)) continue
                val path = synchronized(videoPaths) { videoPaths[id] }
                if (path == null) {
                    Log.i(TAG, "video decoder skipped: id=$id 资源未送达")
                    continue
                }
                val d = VideoFrameDecoder(path, el.videoLoop, TAG) {
                    core.mainHandler.post { hudView?.invalidate() }
                }
                decoders[id] = d
                Log.i(TAG, "video decoder attached: id=$id loop=${el.videoLoop}")
            }
        }
        hudView?.invalidate()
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
        // 主题切换转场（2026-10-30）：新场景 250ms 淡入，硬切→柔和过渡（单槽位顶掉旧场景后
        // 新 view 从透明升到全亮；灭屏/手机不在场时 apply 没人看，直接全亮不浪费动画）
        if (ScreenStateHub.isContentActive) {
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(250L).start()
        } else {
            view.alpha = 1f
        }
        activePersist = persist
        // head IMU（2026-10-26 as=offset）：场景绑 head 键才挂传感器（按需启停，同 P1-2 采集器模式）
        // 灭屏中 apply 的场景不挂（没人看视差，且传感器+每帧字符串格式化都是纯耗电），
        // 置 screenPausedHead 等亮屏由 ScreenStateHub 监听恢复（2026-10-28 补门控）
        if (!scene.needsHead) {
            stopHeadTracker()
            screenPausedHead = false
        } else if (ScreenStateHub.isContentActive) {
            startHeadTracker()
            screenPausedHead = false
        } else {
            screenPausedHead = true
            Log.i(TAG, "head tracker deferred: content inactive (will start when active)")
        }
        // ⚠️ 2026-10-20 修：startTicker 此前从未被调用 ⇒ tMs 恒 0、画面静止（用户实测反馈）。
        //   有动画场景必须启动 ticker 驱动 [HudView.tMs]；无动画场景保持单帧零开销。
        //   灭屏中 apply 的场景不启 ticker（没人看），置 screenPausedTicker 等亮屏重启。
        if (scene.hasAnim || scene.hasTickingBind) {
            if (ScreenStateHub.isContentActive) startTicker(view) else screenPausedTicker = true
        }
        core.mainHandler.removeCallbacks(hideRunnable)
        if (!persist) core.mainHandler.postDelayed(hideRunnable, TRY_ON_MS)
        // video（2026-11-26）：场景里有的 video 元素才起解码器，帧画进画布（无独立浮层）
        syncVideoDecoders(scene)
        Log.i(
            TAG,
            "hud overlay shown: elements=${scene.elements.size} persist=$persist anim=${scene.hasAnim}",
        )
    }

    /** 收起（hide 指令 / 试戴超时 / release 共用） */
    /**
     * 当前 HUD 是否在展示「持续展示型内容」（歌词 / 视频 / 桌宠），供播完息屏决策抑制用
     * （2026-11-26）。放歌时无场景 → false → 照常息屏（用户确认合理）；看歌词/视频时
     * → true → 不熄屏，否则 Lab 回一句「好的」TTS 播完 2.4s 就强制灭屏，正是用户报告的
     * 「看着看着就黑屏」。判定取当前场景（含被图片层挂起的场景 suspendScene）：
     * - 歌词：任一元素 bindKey 为 ext.lc*（系统 250ms 推字，播放停止自动清空）；
     * - 视频/桌宠：任一元素是 video（videoId 非空）。
     * 静帧/表盘/一次性提示不算（瞄一眼就走，熄屏合理）。
     */
    internal fun hasPersistentContent(): Boolean {
        val s = hudView?.scene ?: suspendScene ?: return false
        return s.elements.any { el ->
            el.videoId != null || el.bindKey?.startsWith("ext.lc") == true
        }
    }

    fun hide() {
        core.mainHandler.removeCallbacks(hideRunnable)
        // 显式收起：连挂起场景一起清 —— 用户说 hide 了，图片层收起后 HUD 不应复活
        suspendScene = null
        hideInternal()
    }

    private fun hideInternal() {
        ticker?.cancel()
        ticker = null
        stopHeadTracker() // HUD 收起即停 IMU（head 数据一并清，防串场）
        screenPausedTicker = false // 场景没了，亮屏恢复逻辑失去目标
        screenPausedHead = false
        releaseVideoDecoders() // video 解码线程随场景一并停（省电；否则后台持续解码）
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
        /** glow 光晕 pass 复用 paint（免每帧分配；与手机端同步 2026-11-19） */
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        // as=spark 历史缓冲（按 key；HudView 每 Scene 一个实例 ⇒ 场景切换自动全新缓冲，
        // 与手机端「scene 换引用即 clear」语义一致）
        private val sparkBufs = HashMap<String, SparkBuf>()

        override fun onDraw(canvas: Canvas) {
            // ── 设计空间 → 实际窗口的等比映射（二代光机适配 2026-11-18）──
            // 场景 DSL 与手机端 HudRenderer/预览统一按 SCREEN_W×SCREEN_H「设计空间」坐标
            // 绘制（docs/hud-dsl.md 契约，模型按它生成坐标）；本窗口 MATCH_PARENT = 实际屏。
            // 窗口 ≠ 设计空间时（二代 480×380 等）等比缩放居中：构图与手机预览一致，
            // 内容完整不裁切不变形；一代 480×640 时 scale=1、偏移 0，走零开销直画路径。
            val vw = width.toFloat()
            val vh = height.toFloat()
            val fit = minOf(vw / SCREEN_W, vh / SCREEN_H)
            val dx = (vw - SCREEN_W * fit) / 2f
            val dy = (vh - SCREEN_H * fit) / 2f
            canvas.save()
            if (fit != 1f || dx != 0f || dy != 0f) {
                canvas.translate(dx, dy)
                canvas.scale(fit, fit)
            }
            bg?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            val nowMs = SystemClock.elapsedRealtime()
            val data = owner.dataMap
            val anchors = owner.anchorMap
            for ((idx, el) in scene.elements.withIndex()) {
                // v4 window 时间窗（2026-12-04）：仅 [winStart, winEnd) 秒可见；winStart<0 = 无窗（历史行为）
                if (el.winStart >= 0f) {
                    val sec = tMs / 1000f
                    if (sec < el.winStart || sec >= el.winEnd) continue
                }
                // v2 expr：每帧求值覆盖静态几何（无表达式的元素零开销直接画；与手机端同步）
                val base = if (el.exprs.isEmpty()) el else applyExpr(el, tMs, idx, data)
                // as=offset 数据位移（2026-10-26；expr 之后叠加；head 键由本端 IMU 实时写入 dataMap）
                val e = applyOffset(base, el, data)
                // v4 group：展开出的子元素带组上下文 → 走 canvas 包裹整体变换
                if (e.grpAnims.isNotEmpty() || e.grpRot != 0f || e.grpMirror || e.grpScale != 1f) {
                    drawGroupWrapped(canvas, paint, tmpPaint, haloPaint, e, tMs, data, anchors, nowMs, sparkBufs, idx)
                } else {
                    drawEl(canvas, paint, tmpPaint, haloPaint, e, tMs, data, anchors, nowMs, sparkBufs, idx)
                }
            }
            canvas.restore()
        }

        /**
         * v4 group 渲染包裹（2026-12-04，与 glass-theme HudEngine.drawGroupWrapped /
         * 手机端 HudRenderer.drawGroupWrapped 同源）：组级变换/动画用 canvas save/restore
         * 包裹整个 drawEl——子元素自身的 spin/pulse 在组空间内叠加。
         * fade/pulse（透明度类）canvas 变换表达不了 → saveLayerAlpha 整层减透明。
         */
        private fun drawGroupWrapped(
            canvas: Canvas,
            paint: Paint,
            tmpPaint: Paint,
            haloPaint: Paint,
            el: El,
            tMs: Float,
            data: Map<String, String>,
            anchors: Map<String, Long>,
            nowMs: Long,
            sparkBufs: HashMap<String, SparkBuf>,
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
                            (a.orbitR * Math.cos(theta)).toFloat(),
                            (a.orbitR * Math.sin(theta)).toFloat(),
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
                canvas.saveLayerAlpha(null as android.graphics.RectF?, (255 * alphaLayer).toInt().coerceIn(0, 255))
            }
            drawEl(canvas, paint, tmpPaint, haloPaint, el, tMs, data, anchors, nowMs, sparkBufs, idx)
            if (alphaLayer < 0.999f) canvas.restore()
            canvas.restore()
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

        /**
         * 解析自检入口（2026-12-04，仅供单测；生产代码不走这里）。
         * 存在的理由：v4 语法（group/window/loop/dir/sway/p.r）此前只在玻璃主题引擎与
         * 手机端实现，眼镜端是**第三份独立实现**——两端语义漂移时，资产要到真机下发
         * 才暴露「未知元素类型 group」。这里把解析统计暴露给测试，钉住能解析 + 特性识别。
         */
        internal fun parseStatsForTest(json: String): Map<String, Int> {
            val scene = HudSceneParser.parse(json)
            return mapOf(
                "elements" to scene.elements.size,
                "anims" to scene.elements.sumOf { it.anims.size },
                "groupElements" to scene.elements.count { it.grpAnims.isNotEmpty() },
                "groupAnims" to scene.elements.sumOf { it.grpAnims.size },
                "sway" to scene.elements.sumOf { el -> el.anims.count { it.type == "sway" } },
                "window" to scene.elements.count { it.winStart >= 0f },
                "loopAnims" to scene.elements.sumOf { el -> el.anims.count { it.loop > 0 } },
                "dirAnims" to scene.elements.sumOf { el ->
                    el.anims.count { it.type == "fall" && it.dir != 90f }
                },
            )
        }

        /**
         * 试戴自动收起（2026-10-25 用户要求 12s → 60s：看清动画节拍 + 走开一下再回来看
         * 都够）。⚠️ 与图片悬浮层 IMAGE_OVERLAY_MS（12s）**故意不同值** —— 两者语义
         * 不同：图片是"看一眼就走"的轻提示，HUD 试戴是设计验收，需要时间。
         */
        private const val TRY_ON_MS = 60_000L

        // 墨色 4 档（单绿屏；与 docs/hud-dsl.md 同表）
        private val INK = intArrayOf(
            0xFF1E5C36.toInt(), 0xFF2E7A4B.toInt(), 0xFF9FE8B8.toInt(), 0xFF46FF86.toInt(),
        )

        /**
         * 彩色 token 色板（2026-10-30 方案 A；⚠️ 与手机端 HudDsl.HudInk.TOKENS 同源同步）。
         * 当前单绿硬件：color 元素经 lumInk 亮度降级映射墨档；彩屏硬件到位后 inkFor 改直用原色。
         */
        private val COLOR_TOKENS: Map<String, Int> = mapOf(
            "ok" to 0xFF46FF86.toInt(),
            "warn" to 0xFFFFB74D.toInt(),
            "danger" to 0xFFFF5252.toInt(),
            "info" to 0xFF4FC3F7.toInt(),
            "accent1" to 0xFFB388FF.toInt(),
            "accent2" to 0xFF4DD0E1.toInt(),
            "accent3" to 0xFFFFF176.toInt(),
            "accent4" to 0xFFFFFFFF.toInt(),
        )

        /** token 名或 #RRGGBB → ARGB；不合法 null（与手机端 HudDsl.HudInk.parse 同源） */
        private fun colorParse(s: String): Int? {
            COLOR_TOKENS[s.lowercase()]?.let { return it }
            if (s.length == 7 && s.startsWith("#")) {
                val n = s.substring(1).toLongOrNull(16) ?: return null
                return (0xFF000000L or n).toInt()
            }
            return null
        }

        /** Rec.601 亮度 → 单绿墨档 0..3（暗→亮；与手机端 HudDsl.HudInk.lumInk 同源） */
        private fun lumInk(color: Int): Int {
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            return Math.round(lum * 3f).coerceIn(0, 3)
        }

        /**
         * grad.from/to 取色（2026-10-30 线性渐变；⚠️ 与手机端 HudDsl.gradInk 同源）：
         * 墨档 "0"-"3" → INK，其余走 colorParse（token/#RRGGBB）；非法值解析期拒绝。
         */
        private fun gradInk(g: JSONObject, key: String): Int {
            if (!g.has(key)) throw IllegalArgumentException("grad 缺 $key（需要 from/to 两个颜色端点）")
            val s = g.optString(key).trim()
            if (s.length == 1 && s[0] in '0'..'3') return INK[s[0] - '0']
            return colorParse(s)
                ?: throw IllegalArgumentException(
                    "grad.$key 不合法：'$s'（可用 0-3 墨档、ok/warn/danger/info/accent1..4 或 #RRGGBB）",
                )
        }

        /** 元素墨色（⚠️ 与手机端 HudRenderer.ink 同源；当前恒单绿降级，彩屏硬件改直用 ARGB） */
        private fun inkFor(el: El, idx: Int): Int {
            val c = el.color
            if (c == -1) return INK[idx]
            return INK[lumInk(c)]
        }

        // ──────────────────────────────────────────────
        // 护栏值（与 HudDsl 同值；解析期强制）。
        // 2026-10-24 硬件摸底（scripts/hud_stress.py，RG-glasses 60Hz 实测）后调档：
        // 原 64/6/16 只吃到 ~23–30% CPU，远低于硬件能力；新值全部落在实测舒适区
        // （128 元素 41% CPU / 48 动画 ≈32% / 48 expr 元素 36%，p95 ≤ 38ms，fps 不塌）。
        // 2026-10-30 再放开 128→256 / 16K→32K：E512=75% CPU 实测有余量，且 debugApply 已
        // 异步 parse（1328ms@769 expr 的主线程卡顿不再挡路）——渲染从来不是瓶颈。
        // ──────────────────────────────────────────────
        private const val MAX_ELEMENTS = 256
        private const val MAX_ANIMS = 48
        /** repeat 程序化展开（与手机端 HudDsl 同步 2026-11-20） */
        private const val MAX_REPEAT_N = 64
        private const val MAX_REPEAT_BODY = 8
        private const val MAX_MACRO_DEPTH = 2
        /** 场景 JSON 上限（2026-12-04 v4.1：32000→131072，与手机端 HudDsl.MAX_JSON_CHARS 同步） */
        private const val MAX_JSON_CHARS = 131_072
        private const val MAX_BIND_ELEMENTS = 8
        private const val MAX_TEXT_CHARS = 20
        /** text 多行上限（2026-10-25 P1-1：content 支持 \n 显式换行；每行仍 ≤MAX_TEXT_CHARS） */
        private const val MAX_TEXT_LINES = 4
        /** marquee 单行字符上限（2026-10-30 v2.3；与手机端 HudDsl.MAX_MARQUEE_CHARS 同步：跑马灯放宽 20→60） */
        private const val MAX_MARQUEE_CHARS = 60
        // image 上限（2026-10-26：2→4，与手机端 HudDsl.MAX_IMAGES 同步 —— 2 槽太紧，
        // 主视觉+底图即满；240×240×4 ≈ 230KB/张，4 槽双端 ~1.8MB 付得起）
        private const val MAX_IMAGES = 4
        /** video 元素上限（2026-11-25；与手机端 HudDsl.MAX_VIDEOS 同步）：每个 video 一个画布内解码器 */
        private const val MAX_VIDEOS = 2
        private const val SCREEN_W = 480
        private const val SCREEN_H = 640

        private val TOKEN_REGEX = Regex("[AMLHVQCZamlhvcz]|-?\\d+(?:\\.\\d+)?")

        // ── HUD 图片资源缓存（hud_image 工具下发的登记图；4 槽 LRU 轮转，2026-10-26 2→4）──
        // 存 companion：companion 的 drawEl 渲染 image 元素时读取；资源先于场景 DSL 到达。
        // ⚠️ 容量与手机端 GlassesImageCacheMirror.SLOTS 对齐，改这头必须同步改那头。

        private val imageCache = LinkedHashMap<String, Bitmap>()
        private const val IMAGE_CACHE_SIZE = 4

        // ── HUD 视频解码器（2026-11-26 画布内绘制）：id → 解码器，drawEl 静态取帧 ──
        // 与 videoPaths 分离：videoPaths 存落盘路径（先于场景到），decoders 存活跃解码器
        // （场景引用才建）。hide/场景切换时 release，避免后台线程持续解码耗电。
        private val decoders = LinkedHashMap<String, VideoFrameDecoder>()

        /**
         * 最近一帧「有效」视频画面（2026-11-26）。
         *
         * 为什么需要：切动作 = 场景换成另一个 videoId → 旧解码器 release、新解码器刚
         * create 还没出帧，这一两百毫秒里 bitmap 为 null，画布就会画**占位虚线框**，
         * 用户看到「黑屏 + 一圈虚线」。桌宠切换动作时角色本身没变，只是换了片段，
         * 保留上一帧顶上，视觉上就是一次自然的过渡（最坏是短暂定格），远好过闪黑+虚线。
         * 只由 UI 线程的 draw 读写，无需加锁。
         */
        private var lastVideoFrame: Bitmap? = null

        /** drawEl 取当前帧；无解码器/未出帧时回落到上一帧（见 [lastVideoFrame]） */
        private fun frameOf(id: String): Bitmap? {
            val bmp = synchronized(decoders) { decoders[id]?.bitmap }
            if (bmp != null) {
                lastVideoFrame = bmp
                return bmp
            }
            return lastVideoFrame
        }

        /** 释放全部解码器（hide / release 调用；companion 静态，外部类经 Companion 访问） */
        fun releaseVideoDecoders() {
            synchronized(decoders) {
                for (d in decoders.values) runCatching { d.release() }
                decoders.clear()
            }
            // HUD 收起：过渡帧一并丢掉，下次显示重新出帧（避免拿上一位宠物的残帧）
            lastVideoFrame = null
        }

        private fun cacheImage(id: String, bmp: Bitmap) {
            synchronized(imageCache) {
                imageCache.remove(id)
                imageCache[id] = bmp
                while (imageCache.size > IMAGE_CACHE_SIZE) {
                    imageCache.remove(imageCache.keys.first())
                }
            }
        }

        private fun imageOf(id: String): Bitmap? = synchronized(imageCache) { imageCache[id] }

        // ── 自定义字体（2026-10-30）：LRU 4 槽与手机端 HudRenderer.fontCache 对齐；
        // resolver 由外层 init 注入（companion 静态拿不到 service），读 filesDir/hud_fonts/<名字>.ttf；
        // 未注入/文件缺失/解码失败 = 回退默认（不崩、不空字）
        private val fontCache = object : LinkedHashMap<String, android.graphics.Typeface>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, android.graphics.Typeface>): Boolean = size > 4
        }
        private var fontResolver: ((String) -> android.graphics.Typeface?)? = null

        private fun customTypeface(id: String): android.graphics.Typeface? = synchronized(fontCache) {
            fontCache[id] ?: fontResolver?.invoke(id)?.also { fontCache[id] = it }
        }

        /** 正弦波 0..1；phaseDeg = 周期内相位偏移（0–360，错峰呼吸/旋转；与手机端同步） */
        private fun wave(tMs: Float, periodSec: Float, phaseDeg: Float = 0f): Float {
            val phase = (tMs / 1000f / periodSec + phaseDeg / 360f) * 2.0 * Math.PI
            return (0.5 + 0.5 * Math.sin(phase)).toFloat()
        }

        /**
         * 动画有效时间（2026-10-26 时间编排；⚠️ 与手机端 HudRenderer.animT 同步）：
         *  - delay：起始延迟秒——延迟期内 te=0，元素停在首帧态（phase 相位不变，错峰语义保留）；
         *  - once：true 只播一个周期，te 钳到 period×1000 —— 冻结在终态。「开机序列」最小实现。
         */
        private fun animT(tMs: Float, a: Anim): Float {
            var te = tMs - a.delay * 1000f
            if (te < 0f) te = 0f
            if (a.once && te > a.period * 1000f) te = a.period * 1000f
            // v4 loop（2026-12-04 与玻璃主题引擎/手机端同步）：播 N 周期后冻结在整周期落位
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

        /** anim 波形统一入口（⚠️ 与手机端 HudRenderer.animWave 同步）：linear 兼容正弦；ease 三角整形；once+ease 一次性渐变 */
        private fun animWave(tMs: Float, a: Anim): Float = when {
            a.once && a.ease != "linear" -> easeOnce(a.ease, animT(tMs, a), a.period * 1000f)
            a.ease != "linear" -> easeWave(a.ease, animT(tMs, a), a.period, a.phase)
            else -> wave(animT(tMs, a), a.period, a.phase)
        }

        // ── v2 expr 求值挂钩（⚠️ 与手机端 HudRenderer 同步）──

        /**
         * expr 属性逐帧求值，产出元素副本（不改解析结果本体：onDraw 每帧重算，单线程安全）。
         * env：t 播放秒 / i 元素序号 / w,h 元素 zone 宽高 / sw,sh 屏宽高。
         */
        /** 元素全字段拷贝（applyExpr / applyOffset 共用的副本基底；与手机端 HudRenderer.copyEl 同步） */
        private fun copyEl(el: El): El {
            val c = El()
            c.type = el.type
            c.x = el.x; c.y = el.y; c.x2 = el.x2; c.y2 = el.y2
            c.r = el.r; c.rx = el.rx; c.ry = el.ry; c.w = el.w; c.h = el.h
            c.radius = el.radius; c.start = el.start; c.sweep = el.sweep
            c.sides = el.sides; c.pts = el.pts; c.pathData = el.pathData; c.pathDx = el.pathDx; c.pathDy = el.pathDy
            // path 预构建缓存随副本共享（Path 构建后只读；expr 改了 dx/dy 时 pathOf 会检测并重建）
            c.pathObj = el.pathObj; c.pathCdx = el.pathCdx; c.pathCdy = el.pathCdy
            c.stroke = el.stroke; c.fillInk = el.fillInk; c.width = el.width
            c.opacity = el.opacity; c.glow = el.glow; c.dashOn = el.dashOn; c.dashOff = el.dashOff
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
            return c
        }

        /**
         * content 插值求值（2026-10-30 v2.4；与手机端 HudRenderer.evalTpl 同源逐行一致）：
         * 字面量段与表达式段交替拼接，env 与 applyExpr 同构（v = 绑定键数值化），
         * 结果按 20 字截断（运行时长度解析期不可知）。
         */
        private fun evalTpl(
            el: El,
            nodes: List<HudExpr.Node?>,
            tMs: Float,
            idx: Int,
            data: Map<String, String>,
        ): String {
            val lits = el.tplLits ?: return el.text ?: "--"
            val env = floatArrayOf(
                tMs / 1000f, idx.toFloat(), el.zoneW, el.zoneH,
                SCREEN_W.toFloat(), SCREEN_H.toFloat(),
                el.bindKey?.let { bindNumeric(it, data[it])?.toFloat() } ?: 0f,
            )
            val sb = StringBuilder()
            for (k in nodes.indices) {
                sb.append(lits[k])
                nodes[k]?.let { sb.append(HudExpr.fmt(HudExpr.eval(it, env))) }
            }
            sb.append(lits.last())
            return if (sb.length > MAX_TEXT_CHARS) sb.substring(0, MAX_TEXT_CHARS) else sb.toString()
        }

        private fun applyExpr(el: El, tMs: Float, idx: Int, data: Map<String, String>): El {
            val c = copyEl(el)
            val env = floatArrayOf(
                tMs / 1000f, idx.toFloat(), el.zoneW, el.zoneH,
                SCREEN_W.toFloat(), SCREEN_H.toFloat(),
                // v = 当前元素 bind 键数值化（2026-10-30；本地时钟键现取、无绑定/非数值 = 0；与手机端同步）
                el.bindKey?.let { bindNumeric(it, data[it])?.toFloat() } ?: 0f,
            )
            for ((k, node) in el.exprs) {
                val v = clampExprAttr(k, HudExpr.eval(node, env))
                when (k) {
                    // x/y/x2/y2 的 expr 结果 = 相对区域中心的偏移（与静态 x/y 同语义），
                    // 加回 base 得画布绝对坐标（2026-10-21 中心原点翻转，与手机端同步）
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
                    // stroke（2026-10-26，与手机端同步）：墨色档随帧求值——四舍五入钳 0..3 写回 Int
                    "stroke" -> c.stroke = Math.round(v).coerceIn(0, 3)
                }
            }
            return c
        }

        /** 求值结果钳制：x/y 为「相对区域中心的偏移」[-320,320]/[-400,400]（加回 base 后即画布坐标）、
         * 尺寸 [0,690]、opacity [0,1]、size [8,48]（2026-10-21 随中心原点翻转调整 x/y 量纲，与手机端同步） */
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
                // stroke：先钳 0..3，应用侧再四舍五入取整（与手机端同步）
                "stroke" -> v.coerceIn(0f, 3f)
                else -> v.coerceIn(0f, 360f) // sweep
            }
        }

        // ── bind 取值解释（与手机端 HudDsl.HudBind 同源；改必须两端同步）──

        /** percent/number/head/ext 键数值化；enum 键、缺数据、非数值 → null（与手机端 HudBind.numeric 同步） */
        private fun bindNumeric(key: String, value: String?): Double? {
            // 本地时钟键（2026-10-30）：值不来自数据通道，直接取设备时钟（与手机端同步）
            when (key) {
                "clock_h" -> return java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY).toDouble()
                "clock_m" -> return java.util.Calendar.getInstance().get(java.util.Calendar.MINUTE).toDouble()
                "clock_s" -> return java.util.Calendar.getInstance().get(java.util.Calendar.SECOND).toDouble()
            }
            if (value.isNullOrEmpty()) return null
            return when {
                key in HudSceneParser.BIND_PERCENT_KEYS || key in HudSceneParser.BIND_NUMBER_KEYS ||
                    key in HudSceneParser.BIND_HEAD_KEYS || HudSceneParser.isExtKey(key) -> value.toDoubleOrNull()
                else -> null
            }
        }

        /**
         * as=offset：数值 → 位移 px（v/bindMax 比例 × amp，钳 ±|amp|；amp 负值=反向）。
         * bindMax≤0 / 非有限值 / amp=0 → 0（缺数据 = 零位移；与手机端 HudBind.offsetPx 同步）。
         */
        private fun bindOffsetPx(v: Float, bindMax: Float, amp: Float): Float {
            if (!v.isFinite() || bindMax <= 0f || amp == 0f) return 0f
            val lim = kotlin.math.abs(amp)
            return ((v / bindMax) * amp).coerceIn(-lim, lim)
        }

        /**
         * as=offset 数据位移（2026-10-26 IMU 眼动/视差；与手机端 HudRenderer.applyOffset 同步）：
         * key → 主轴（按 bindAxis，默认 x）、key2 → 另一轴；缺数据的轴零位移；
         * 两轴全零或非 offset 直接返回原对象（零分配，不破坏无 expr 元素的直画路径）。
         */
        private fun applyOffset(base: El, src: El, data: Map<String, String>): El {
            if (src.bindAs != "offset" || src.bindAmp == 0f) return base
            fun disp(key: String?): Float {
                if (key == null) return 0f
                val v = bindNumeric(key, data[key])?.toFloat() ?: return 0f
                return bindOffsetPx(v, src.bindMax, src.bindAmp)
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

        /** enum 键的 on/off（null = 非 enum 键或缺数据）；on = link:connected / ai_state:busy / music:playing */
        private fun bindIsOn(key: String, value: String?): Boolean? {
            if (value.isNullOrEmpty() || key !in HudSceneParser.BIND_ENUM_KEYS) return null
            return when (key) {
                "link" -> value == "connected"
                "ai_state" -> value == "busy"
                "music" -> value == "playing"
                else -> null
            }
        }

        /** bindOn 条件求值（与手机端 HudBind.matchOn 同源）：op=null 相等；否则数值阈值，无数据→false（隐藏） */
        private fun bindOnMatch(key: String, op: String?, cmp: Float, valStr: String?, value: String?): Boolean {
            if (op == null) return value == valStr
            val n = bindNumeric(key, value) ?: return false
            return when (op) {
                "<" -> n < cmp
                "<=" -> n <= cmp
                ">" -> n > cmp
                ">=" -> n >= cmp
                // 审计修 2026-10-26：n 为 Double、cmp 为 Float，直接 n == cmp.toDouble() 时
                // 0.1f 放大为 0.10000000149… 致 ==/!= 误判；两侧统一 Float 精度（与手机端 HudBind.matchOn 同步）
                "==" -> n.toFloat() == cmp
                else -> n.toFloat() != cmp
            }
        }

        /**
         * bind.format 显示模板应用（2026-10-26；⚠️ 与手机端 HudBind.applyFormat 同源同步）：
         * "{v}" = 显示值占位符（"--" 空态也替换）；替换后超 MAX_TEXT_CHARS 截断。
         */
        private fun applyFormat(format: String?, raw: String): String {
            if (format.isNullOrEmpty()) return raw
            val out = format.replace("{v}", raw)
            return if (out.length > MAX_TEXT_CHARS) out.substring(0, MAX_TEXT_CHARS) else out
        }

        /** as=text 的显示值；无数据/不可解析一律 "--"（timer/calendar_next 按接收锚点本地走秒） */
        private fun bindDisplayText(key: String, value: String?, anchorMs: Long, nowMs: Long): String {
            // 本地时钟键（2026-10-30）：不走数据通道，渲染端按设备时钟现取（value 恒空，须在空态判定前特判；与手机端同步）
            if (key in HudSceneParser.LOCAL_CLOCK_KEYS) return clockText(key, java.util.Calendar.getInstance())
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
                // gps_speed：km/h 取整；gps_bearing：八方位缩写（22.5° 一档）；steps：今日步数
                // （2026-10-25 P1-2，与手机端 HudDsl.HudBind.displayText 同步）
                key == "gps_speed" -> {
                    val v = value.toDoubleOrNull() ?: return "--"
                    v.toInt().coerceAtLeast(0).toString()
                }
                key == "gps_bearing" -> {
                    val v = value.toDoubleOrNull() ?: return "--"
                    val deg = (((v.toInt() % 360) + 360) % 360)
                    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
                    dirs[(deg + 22.5).toInt() / 45 % 8]
                }
                key == "steps" -> {
                    val n = value.toIntOrNull() ?: return "--"
                    n.coerceAtLeast(0).toString()
                }
                key in HudSceneParser.BIND_TEXT_KEYS -> value
                // ext.* 动态键（2026-10-27 P1-2）：as=text 显示原值——数值/文本都行，与手机端同步
                HudSceneParser.isExtKey(key) -> value
                key == "link" -> if (value == "connected") "ON" else "OFF"
                key == "ai_state" -> if (value == "busy") "BUSY" else "IDLE"
                key == "music" -> if (value == "playing") "PLAY" else "PAUSE"
                else -> "--"
            }
        }

        /** 本地时钟键显示值（⚠️ 与手机端 HudDsl.HudBind.clockText 同源同步）：clock_hm/date_short/weekday */
        private fun clockText(key: String, cal: java.util.Calendar): String = when (key) {
            "clock_hm" -> String.format(
                java.util.Locale.US, "%02d:%02d",
                cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE),
            )
            "date_short" -> String.format(
                java.util.Locale.US, "%02d-%02d",
                cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH),
            )
            "weekday" -> WEEKDAY_CN[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1]
            else -> "--"
        }

        /** Calendar.DAY_OF_WEEK（SUNDAY=1..SATURDAY=7）→ 中文短格式（固定中文，双端一致） */
        private val WEEKDAY_CN = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

        private fun drawEl(
            canvas: Canvas,
            paint: Paint,
            tmpPaint: Paint,
            haloPaint: Paint,
            el: El,
            tMs: Float,
            data: Map<String, String>,
            anchors: Map<String, Long>,
            nowMs: Long,
            sparkBufs: HashMap<String, SparkBuf>,
            idx: Int,
        ) {
            val bindKey = el.bindKey
            // bindOn 条件显隐：条件不满足（含无数据）→ 整元素不画
            // （enum 相等 or 数值阈值比较，与手机端 HudRenderer.drawEl 同步）
            el.bindOnKey?.let { k ->
                if (!bindOnMatch(k, el.bindOnOp, el.bindOnCmp, el.bindOnVal, data[k])) return
            }
            // bind as=enum：off → 整体置暗 + 关呼吸（与手机端 HudRenderer 同步）
            val enumOff = el.bindAs == "enum" && bindKey != null &&
                (bindIsOn(bindKey, data[bindKey]) ?: false).not()
            val dim = if (enumOff) 0.3f else 1f
            // bind.fadeMs 淡出（2026-10-29 歌词逐字）：键值变化锚点起线性淡出；无锚点（值从未变过）= 全亮
            // （与手机端 HudRenderer.drawEl 同步）
            val fadeMul = if (el.bindFadeMs > 0f && bindKey != null) {
                val a = anchors[bindKey]
                if (a == null) 1f else (1f - (nowMs - a) / el.bindFadeMs).coerceIn(0f, 1f)
            } else 1f
            // 效果预扫：glow/scale/dashFlow 不依赖 canvas 变换（与手机端 HudRenderer 同步）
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
            // fall 位移动画：y 向匀速循环位移（(t*speed)%zoneH，出底回顶）——text/ping/常规三分支各自应用
            // fall 位移动画（v4 dir 任意向，2026-12-04 与 glass-theme/手机端同步）：匀速循环位移——
            // 沿 dir 方向（屏幕数学角：0=右 90=下 180=左 270=上）前进，越回绕距离跳回起点。
            // dir=90/270（垂直，缺省）回绕=zoneH（历史行为逐位不变）；其余方向回绕=zone 对角线
            // （保证元素完全穿出屏幕后才回绕，避免中途瞬移）。
            val (fallDx0, fallDy0) = el.anims.firstOrNull { it.type == "fall" }?.let { fa ->
                val travelled = animT(tMs, fa) / 1000f * fa.speed
                val vertical = fa.dir % 360f == 90f || fa.dir % 360f == 270f
                val loop = if (vertical) el.zoneH
                else Math.hypot(el.zoneW.toDouble(), el.zoneH.toDouble()).toFloat()
                val d = travelled % loop
                val rad = Math.toRadians(fa.dir.toDouble())
                (d * Math.cos(rad)).toFloat() to (d * Math.sin(rad)).toFloat()
            } ?: (0f to 0f)
            // v4.1 sway 往复振荡（与 glass-theme/手机端同步）：位移 = dx·(2·wave−1) ∈ [−dx,+dx]
            // 正弦往返；sway 允许多实例（唯一豁免重复类型禁令）：逐实例求和——dx/dy 异周期
            // 叠出李萨如轨迹；与 fall 叠加共存，折叠进同一位移向量。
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
            // canvas 变换判据统一用「任一分量非 0」（save/restore 必须四处成对，见各分支）
            val hasShift = fallDx != 0f || fallDy != 0f
            // bind as=text：整条走文本分支（bind 优先于 content；无数据 "--"）
            if (el.type == "text") {
                val raw = if (bindKey != null && el.bindAs == "text") {
                    bindDisplayText(bindKey, data[bindKey], anchors[bindKey] ?: nowMs, nowMs)
                } else {
                    // content 插值（2026-10-30 v2.4 字符串域 expr）：每帧求值拼接，结果按 20 字截断
                    val nodes = el.tplNodes
                    if (nodes != null) evalTpl(el, nodes, tMs, idx, data) else el.text ?: "--"
                }
                // bind.format 模板（2026-10-26，与手机端 HudBind.applyFormat 同源）：
                // {v} = 显示值（含 "--" 空态也替换）；替换后超 20 字符再截一刀
                val display = applyFormat(el.bindFormat, raw)
                // 空心字（2026-10-30）：描边填充，描边宽随字号（size/14；与手机端同步）
                paint.style = if (el.hollow) Paint.Style.STROKE else Paint.Style.FILL
                if (el.hollow) paint.strokeWidth = (el.size / 14f).coerceAtLeast(1f)
                // 字体样式（2026-10-30 v2.4）：paint 跨元素复用，无 font 必须显式复位；
                // 自定义字体（2026-10-30；与手机端同步）：font:"font:名字" → filesDir/hud_fonts/名字.ttf，
                // LRU 4 槽；文件缺失/解码失败 = 回退默认（不崩、不空字）
                paint.typeface = when {
                    el.font == null -> null
                    el.font!!.startsWith(HudSceneParser.FONT_CUSTOM_PREFIX) ->
                        customTypeface(el.font!!.removePrefix(HudSceneParser.FONT_CUSTOM_PREFIX))
                    el.font == "mono" -> android.graphics.Typeface.MONOSPACE
                    el.font == "bold" -> android.graphics.Typeface.DEFAULT_BOLD
                    el.font == "italic" -> android.graphics.Typeface.create(
                        android.graphics.Typeface.DEFAULT, android.graphics.Typeface.ITALIC,
                    )
                    else -> android.graphics.Typeface.create(
                        android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD_ITALIC,
                    )
                }
                paint.color = inkFor(el, el.stroke)
                paint.pathEffect = null
                paint.textSize = el.size
                paint.alpha = (255 * el.opacity * dim * glowMul * fadeMul).toInt().coerceIn(0, 255)
                // 弧排文字（2026-10-30；与手机端 HudRenderer 同步）：arcR≠0 沿圆弧排布
                // （marquee/fall/dirDown 解析期已互斥）；bind/tpl 运行时才可能引入 \n ⇒
                // 含换行整段回退横排（防御，双端一致）
                if (el.arcR != 0f && !display.contains('\n')) {
                    drawArcText(canvas, paint, display, el.x, el.y, el.arcR, 24)
                    return
                }
                // marquee 跑马灯（2026-10-30 v2.3；与手机端 HudRenderer 同源逐行一致）：
                // 水平循环滚动，裁剪窗口 [x, x+mw)（mw=0 缺省滚到有效区域右缘 zoneCx+zoneW/2，
                // 含 use 偏移）。循环距离 = 文本宽+窗口宽：循环点处「尾恰出左缘」与「头恰进右缘」
                // 是同一瞬间（cyc 的几何意义），无缝循环。解析期已拒绝 dir:down/\n 多行/fall 组合。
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
                if (hasShift) {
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
                    // P1-1 多行：display 含 \n 时逐行绘制（行距 size*1.2，与纵排步进一致；align 逐行生效；与手机端同步）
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
                if (hasShift) canvas.restore()
                return
            }
            if (el.type == "ping") {
                if (hasShift) {
                    canvas.save()
                    canvas.translate(fallDx, fallDy)
                }
                val period = el.interval * 1000f
                val phase = (tMs % period) / period
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.color = inkFor(el, el.stroke)
                paint.alpha = ((1f - phase) * el.opacity * 255f).toInt().coerceIn(0, 255)
                paint.pathEffect = null
                canvas.drawCircle(el.x, el.y, 2f + (el.r - 2f) * phase, paint)
                paint.style = Paint.Style.FILL
                paint.alpha = (el.opacity * 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(el.x, el.y, 2f, paint)
                if (hasShift) canvas.restore()
                return
            }
            var alphaMul = fadeMul
            canvas.save()
            // use 整组变换（rot/mirror 绕组定位点）：先组后部件（与手机端 HudRenderer 同步）
            if (el.useRot != 0f || el.useMirror) {
                if (el.useRot != 0f) canvas.rotate(el.useRot, el.pivX, el.pivY)
                if (el.useMirror) canvas.scale(-1f, 1f, el.pivX, el.pivY)
            }
            // fall/sway 位移在组变换后的元素空间内叠加（与 spin/pulse 等组合；与手机端同步）
            if (hasShift) canvas.translate(fallDx, fallDy)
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
                        paint.color = inkFor(el, el.stroke)
                        paint.style = Paint.Style.FILL
                        paint.alpha = (255 * el.opacity * glowMul).toInt().coerceIn(0, 255)
                        paint.pathEffect = null
                        canvas.drawCircle(ox, oy, if (el.r > 0f) el.r else 2f, paint)
                        paint.alpha = (120 * el.opacity * glowMul).toInt().coerceIn(0, 255)
                        // ⚠️ 2026-10-20 修：轨迹环必须 STROKE（此前沿用画点留下的 FILL，
                        //   画成半径=orbitR 的巨大实心盘盖住构图；与手机端 HudRenderer 同步）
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
            // image / video：统一走「位图 contain 适配 w×h 框居中」管线（spin/scale/glow/
            // 组变换经 canvas/geoScale/glowMul 天然生效；资源 miss 画占位虚线框）。
            // image 位图来自 imageCache（hud_image 登记）；video 位图来自帧解码器
            // （hud_video 落盘 → VideoFrameDecoder 出帧）——2026-11-26 起 video 不再用
            // 独立 WebView 浮层，彻底消除窗口边框与播放器控件。
            if (el.type == "image" || el.type == "video") {
                // rot 自转（2026-10-30；与手机端同步）：绕框中心旋转，mask/blend 随转；
                // 占位框（miss）同样旋转，与真图行为一致
                if (el.imgRot != 0f) canvas.rotate(el.imgRot, el.x, el.y)
                // 帧序列（2026-10-30）：按全局时间换帧（frameMs 每帧）；单帧 id 走原路径
                val frameId = el.frames?.let { fs ->
                    val n = ((tMs / el.frameMs).toInt().mod(fs.size) + fs.size) % fs.size
                    fs[n]
                } ?: el.imageId
                // video 取解码器当前帧；image 取登记图缓存（两者 miss 都画占位框）
                val bmp = if (el.type == "video") frameOf(el.videoId ?: "") else imageOf(frameId ?: "")
                paint.color = INK[2]
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.pathEffect = null
                if (bmp == null) {
                    // video 绝不出虚线占位框（2026-11-26）：切动作时新解码器有几百毫秒
                    // 没出帧，画虚线框就是用户看到的「背后一圈虚线」。没帧就宁可什么都不画
                    // （配合 frameOf 的上一帧回落，通常这分支根本不会进）。
                    if (el.type != "video") {
                        paint.pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
                        paint.alpha = (255 * el.opacity * dim).toInt().coerceIn(0, 255)
                        // x,y = 框中心（2026-10-21 中心原点；占位框同语义，与手机端同步）
                        canvas.drawRect(
                            el.x - el.w / 2f, el.y - el.h / 2f, el.x + el.w / 2f, el.y + el.h / 2f, paint,
                        )
                    }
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
                // P1-3 mask=circle/round（2026-10-30 v2.4 加圆角矩形；与手机端同步）：
                // 裁剪区直径/圆角含 geoScale ⇒ 随呼吸缩放。占位框（bmp==null）仍是矩形虚线框。
                val needClip = el.mask == "circle" || el.mask == "round"
                if (needClip) {
                    canvas.save()
                    if (el.mask == "circle") {
                        canvas.clipPath(
                            Path().apply {
                                addCircle(cx, cy, minOf(bw, bh) / 2f, Path.Direction.CW)
                            },
                        )
                    } else {
                        // 圆角矩形蒙版：圆角取元素 radius，缺省 min(w,h)/8（与手机端同步）
                        val rr = if (el.radius > 0f) el.radius else minOf(bw, bh) / 8f
                        canvas.clipPath(
                            Path().apply {
                                addRoundRect(
                                    RectF(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f),
                                    rr, rr, Path.Direction.CW,
                                )
                            },
                        )
                    }
                }
                // P1-3 blend：screen / add / multiply（xfermode 画完必须复位，paint 跨元素复用）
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
                    RectF(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f),
                    paint,
                )
                paint.xfermode = null
                if (needClip) canvas.restore()
                canvas.restore()
                return
            }
            alphaMul *= glowMul * dim
            paint.color = inkFor(el, el.stroke)
            paint.alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
            paint.strokeWidth = el.width
            paint.pathEffect = if (flowOff >= 0f) {
                // dashFlow：蚂蚁线沿路径流动（与手机端同步）
                DashPathEffect(floatArrayOf(el.dashOn, el.dashOff), -flowOff)
            } else if (el.dashOn > 0f && el.dashOff > 0f) {
                DashPathEffect(floatArrayOf(el.dashOn, el.dashOff), 0f)
            } else {
                null
            }
            paint.style = Paint.Style.STROKE
            // bind as=count：dot → 光点行（值/bindMax×容量；暗点画轨道，无数据全空；与手机端同步）
            if (el.type == "dot" && el.bindAs == "count" && bindKey != null) {
                val v = bindNumeric(bindKey, data[bindKey])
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
            // bind as=progress：line 按比例描绘（值/bindMax；从 (x,y) 画到值的比例处，无数据 0；与手机端同步）
            if (el.type == "line" && el.bindAs == "progress" && bindKey != null) {
                val v = bindNumeric(bindKey, data[bindKey])
                val pct = ((v ?: 0.0) / el.bindMax.toDouble()).toFloat().coerceIn(0f, 1f)
                canvas.drawLine(el.x, el.y, el.x + (el.x2 - el.x) * pct, el.y + (el.y2 - el.y) * pct, paint)
                canvas.restore()
                return
            }
            // bind as=spark（2026-10-27，与手机端 HudRenderer 同步）：line 历史趋势折线——
            // (x,y)-(x2,y2) bbox 为趋势区，每秒采样入环形缓冲（32 点 ≈ 半分钟），
            // 窗口内 min/max 归一化，旧左新右；缺数据 = NaN 缺口断线；<2 有效样本不画
            // （轨道自己配静态 line，同 count/progress 惯例）。
            if (el.type == "line" && el.bindAs == "spark" && bindKey != null) {
                val buf = sparkBufs.getOrPut(bindKey) { SparkBuf() }
                buf.sample(nowMs, bindNumeric(bindKey, data[bindKey]))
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
            // bind as=sweep：arc 扫角由数据驱动（值/bindMax×360，无数据 0；与手机端同步）
            val sweepOverride = if (el.bindAs == "sweep" && bindKey != null) {
                (bindNumeric(bindKey, data[bindKey]) ?: 0.0).toFloat() / el.bindMax * 360f
            } else {
                null
            }
            // grad 线性渐变（2026-10-30，与手机端 HudRenderer.drawEl 同步）：存在即启用填充
            // （覆盖 fillInk 平涂，描边不变）。dot 恒填充（drawShape 内强制 FILL），渐变直接
            // 上主 paint——走 tmpPaint 层会被主 paint 的实心 dot 盖掉
            val hasGrad = el.gradFrom != -1
            val dotGrad = hasGrad && el.type == "dot"
            if (dotGrad) {
                paint.shader = gradShader(el, geoScale)
                paint.color = el.gradFrom
            }
            // glow 霓虹光晕（2026-11-19；与手机端 HudRenderer.drawEl 同步）：主几何之前先画
            // 一遍低透明模糊同形（BlurMaskFilter 硬件加速 API 28+；不支持时静默无光晕）
            if (el.glow > 0f) {
                haloPaint.set(paint)
                haloPaint.alpha = (paint.alpha * 0.32f).toInt().coerceIn(0, 255)
                haloPaint.shader = null
                haloPaint.pathEffect = null
                haloPaint.style = Paint.Style.STROKE
                haloPaint.maskFilter = BlurMaskFilter(el.glow.coerceIn(0f, 12f), BlurMaskFilter.Blur.NORMAL)
                drawShape(canvas, haloPaint, el, sweepOverride, geoScale)
                haloPaint.maskFilter = null
            }
            if ((hasGrad && !dotGrad) || el.fillInk >= 0) {
                // Paint.set() 返回 void 不能链式；复用 tmpPaint 免每帧分配
                tmpPaint.set(paint)
                tmpPaint.style = Paint.Style.FILL
                if (hasGrad && !dotGrad) {
                    // 渐变填充：shader 定色，不套墨档也不乘 0.55 平涂减淡——from/to 是作者
                    // 为填充显式选的颜色，与 fillInk 复用墨档体系的减淡逻辑不同源
                    tmpPaint.shader = gradShader(el, geoScale)
                    tmpPaint.color = el.gradFrom
                    tmpPaint.alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
                } else {
                    tmpPaint.color = inkFor(el, el.fillInk)
                    tmpPaint.alpha = (255 * el.opacity * alphaMul * 0.55f).toInt().coerceIn(0, 255)
                }
                tmpPaint.pathEffect = null
                drawShape(canvas, tmpPaint, el, sweepOverride, geoScale)
            }
            drawShape(canvas, paint, el, sweepOverride, geoScale)
            // 主 paint 跨元素复用：shader 用完即清，泄漏会污染后续所有元素（同 xfermode 惯例）
            if (dotGrad) paint.shader = null
            // bind as=bar：rect 比例填充条（值/bindMax；clip 到值比例，barFill 墨色；与手机端同步）
            if (el.type == "rect" && el.bindAs == "bar" && bindKey != null) {
                val v = bindNumeric(bindKey, data[bindKey])
                val pct = ((v ?: 0.0) / el.bindMax.toDouble()).toFloat().coerceIn(0f, 1f)
                val bw = el.w * geoScale
                val bh = el.h * geoScale
                val fillW = bw * pct
                if (fillW > 0.5f) {
                    val left = el.x - bw / 2f
                    val top = el.y - bh / 2f
                    canvas.save()
                    canvas.clipRect(left, top, left + fillW, top + bh)
                    tmpPaint.set(paint)
                    tmpPaint.style = Paint.Style.FILL
                    tmpPaint.color = inkFor(el, el.barFill)
                    tmpPaint.alpha = (255 * el.opacity * alphaMul).toInt().coerceIn(0, 255)
                    tmpPaint.pathEffect = null
                    if (el.radius > 0f) {
                        canvas.drawRoundRect(left, top, left + bw, top + bh, el.radius, el.radius, tmpPaint)
                    } else {
                        canvas.drawRect(left, top, left + bw, top + bh, tmpPaint)
                    }
                    canvas.restore()
                }
            }
            canvas.restore()
        }

        private fun drawShape(canvas: Canvas, paint: Paint, el: El, sweepOverride: Float? = null, scale: Float = 1f) {
            when (el.type) {
                "circle", "dot" -> {
                    if (el.type == "dot") paint.style = Paint.Style.FILL
                    val sr = if (el.r > 0f) el.r else 2f
                    if (el.type == "circle" && (el.rx > 0f || el.ry > 0f)) {
                        // 椭圆：rx/ry 缺一侧时回退 r（与手机端 HudRenderer 同步）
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
                    // x,y = 框中心；尺寸乘 scale 绕矩形自身中心呼吸（2026-10-21 中心原点，与手机端同步）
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
                        // v2.1 任意顶点（2026-10-30，与手机端 HudRenderer 同步）：pts = 相对定位点
                        // （x,y）的局部顶点对，scale 呼吸围绕定位点缩放（与正多边形 r 语义一致）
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
                    // 四角角标框：x,y = 框中心，w/h = 框大小，r = 臂长（2026-10-21 重写，与手机端同步：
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
                        // x,y = 刻度行中心：从 x-w/2 起向右排（2026-10-21 中心原点，与手机端同步）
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
         * grad 线性渐变 shader（2026-10-30；⚠️ 与手机端 HudRenderer.gradShader 同源）：
         * angle 绕元素包围盒定向——方向向量 = 屏幕数学角 (cos,sin)（y 向下）：90=上→下（缺省）、
         * 0=左→右、180=下→上。端点 = 包围盒中心 ± 半投影，渐变恰好铺满包围盒（CLAMP 补齐
         * 端点外区域）；包围盒随 scale 呼吸同步缩放（path 不参与 scale，与 drawShape 一致）。
         * 解析期已定型 ARGB，渲染期零解析——单绿硬件按亮度直接呈现。
         */
        private fun gradShader(el: El, scale: Float): LinearGradient {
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

        /** 极简 SVG path → android Path（绝对坐标 M/L/H/V/C/Q/A/Z，非法指令已在解析期拒绝） */
/**
         * 取 path 的 Path 对象（2026-12-04 性能修复）：命中 el.pathObj 懒构建缓存。
         * 未缓存或基准 dx/dy 变了（x/y 写了 expr）→ 重建并写回；语义与旧的逐次构建
         * 完全一致，只是把静态 path 的解析代价从「每帧」降为「一次」。
         */
        private fun pathOf(el: El): Path {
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
            // 审计修 2026-10-26：参数不全的 d（如 "M 0 0 L 50"）原先在 onDraw 抛 AIOOBE 崩眼镜端进程；
            // nextF 越界改为置坏标志，放弃该条不完整指令并中止后续，返回已构建部分（与手机端同步）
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
                        // v2.1（2026-10-30，与手机端 HudRenderer 同步）：SVG 椭圆弧端点式
                        // A rx ry rot large-arc sweep x y，全语义（rot 任意角度）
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
         * v2.1 SVG 椭圆弧（2026-10-30，与手机端 HudRenderer.svgArcTo 逐行同源，改必须双改）：
         * 端点参数化 → 圆心参数化（W3C F.6.5 标准换算），再用 android arcTo 画轴对齐椭圆弧
         * + Matrix 旋回（arcTo 原生只支持 rot=0）。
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
    }
}

// ══EXPR-SYNC-BEGIN══
/**
 * HUD 属性表达式求值器（v2，docs/hud-dsl.md「属性表达式」）。
 *
 * ⚠️ 双端同源段：本对象在 phone-app HudDsl.kt 与 RokidLink HudOverlayController.kt
 * 各持一份逐字节副本，checkProtocolSynced 校验 EXPR-SYNC 标记区间一致 —— 修改必须两端同步。
 *
 * 纯函数、零系统调用、零 import 依赖：跨设备逐位一致优先用 StrictMath（fdlibm 固定算法，
 * JDK 规范保证全平台同结果）；禁止 Math.sin/pow 等 intrinsic 快路径（跨设备 libm 差异会
 * 破坏「双端逐位一致」铁律；floor/abs 是精确定义的 IEEE 运算，Math 与 StrictMath 同结果，允许）。
 * 求值永不抛异常：除零/模零/失败一律取 0（不炸场景）。
 */
internal object HudExpr {

    /** expr: 前缀（属性值字符串以此开头 = 运行时每帧求值） */
    const val PREFIX = "expr:"
    // 2026-10-24 硬件摸底后调档（原 CHARS=48/PER_EL=3/ELEMENTS=16）：48 个 expr 元素
    // 实测 36% CPU、p95 36ms、fps 不塌；单条 48 字符 / 每元素 3 条本就未触顶，维持原值。
    /** 单条表达式长度上限（字符） */
    const val MAX_EXPR_CHARS = 48
    /** 单元素 expr 属性上限 */
    const val MAX_EXPR_PER_EL = 3
    /** 全场景含 expr 元素上限（逐帧 CPU 预算；16→48，实测依据见上） */
    const val MAX_EXPR_ELEMENTS = 48
    /** 数字字面量位数上限 */
    const val MAX_LITERAL_DIGITS = 6
    /** 括号/调用嵌套深度上限 */
    const val MAX_DEPTH = 4
    /** 适用属性白名单（几何 + 透明度 + 弧角 + 墨色档 stroke；结构字段解析期拒绝） */
    val EXPR_ATTRS = setOf(
        "x", "y", "x2", "y2", "r", "rx", "ry", "w", "h", "opacity", "glow", "size", "start", "sweep", "stroke",
    )

    // 变量与函数索引（AST 内用下标引用；env 数组顺序与此对齐）
    private const val V_T = 0
    private const val V_I = 1
    private const val V_W = 2
    private const val V_H = 3
    private const val V_SW = 4
    private const val V_SH = 5
    /** v = 当前元素 bind 键的数值化值（无绑定/非数值 = 0）——数据×时间混合表达（2026-10-30） */
    private const val V_V = 6
    private val VARS = mapOf("t" to V_T, "i" to V_I, "w" to V_W, "h" to V_H, "sw" to V_SW, "sh" to V_SH, "v" to V_V)
    // 函数：0=min 1=max 2=floor 3=abs 4=r01 5=sin 6=cos 7=pow
    private val FUNCS = mapOf("min" to 0, "max" to 1, "floor" to 2, "abs" to 3, "r01" to 4, "sin" to 5, "cos" to 6, "pow" to 7)
    private val FUNC_ARITY = intArrayOf(2, 2, 1, 1, 1, 1, 1, 2)

    // AST 节点（轻量）：kind 决定字段语义；二元/函数用 a/b 两子节点
    internal class Node(val kind: Int, val num: Float = 0f, val id: Int = 0, val a: Node? = null, val b: Node? = null)
    private const val K_NUM = 0
    private const val K_VAR = 1
    private const val K_BIN = 2
    private const val K_NEG = 3
    private const val K_FN = 4

    /**
     * 编译表达式（解析期调用）：语法错误/超护栏抛 IllegalArgumentException（message 回模型自修正）。
     * [src] 为去掉 "expr:" 前缀的表达式体。
     */
    fun compile(src: String): Node {
        if (src.length > MAX_EXPR_CHARS) {
            throw IllegalArgumentException("表达式过长（${src.length} > $MAX_EXPR_CHARS）：$src")
        }
        val p = intArrayOf(0)
        val n = parseExpr(src, p, 0)
        if (p[0] < src.length) {
            throw IllegalArgumentException("表达式有无法识别的内容 '${src[p[0]]}'：$src")
        }
        return n
    }

    /**
     * 求值结果 → 文本（字符串域 expr / content 插值用；2026-10-30 v2.4）。
     * 规则固定为「整数原样、非整数保留 1 位小数」——双端同源，避免 Float.toString
     * 在 1.0E-4 之类值上产出两侧不一致的文本。NaN/Inf → "0"。
     */
    fun fmt(v: Float): String {
        if (v.isNaN() || v.isInfinite()) return "0"
        val r = Math.round(v.toDouble() * 10.0) / 10.0
        return if (r == Math.floor(r) && Math.abs(r) < 1e15) r.toLong().toString() else r.toString()
    }

    /**
     * 求值（每帧调用，纯函数，永不抛）：失败/除零/模零 → 0。
     * env = [t 播放秒, i 元素序号, w zone宽, h zone高, sw 屏宽, sh 屏高]。
     */
    fun eval(n: Node, env: FloatArray): Float {
        val v = when (n.kind) {
            K_NUM -> n.num
            K_VAR -> env[n.id]
            K_NEG -> -eval(n.a!!, env)
            K_BIN -> {
                val l = eval(n.a!!, env)
                val r = eval(n.b!!, env)
                when (n.id) {
                    0 -> l + r
                    1 -> l - r
                    2 -> l * r
                    3 -> if (r == 0f) 0f else l / r
                    else -> if (r == 0f) 0f else l % r
                }
            }
            else -> { // K_FN
                val l = eval(n.a!!, env)
                when (n.id) {
                    0 -> { val r = eval(n.b!!, env); if (l < r) l else r }
                    1 -> { val r = eval(n.b!!, env); if (l > r) l else r }
                    2 -> Math.floor(l.toDouble()).toFloat()
                    3 -> Math.abs(l)
                    5 -> StrictMath.sin(l.toDouble()).toFloat()
                    6 -> StrictMath.cos(l.toDouble()).toFloat()
                    7 -> {
                        val r = eval(n.b!!, env)
                        val p = StrictMath.pow(l.toDouble(), r.toDouble())
                        if (p.isNaN() || p.isInfinite()) 0f else p.toFloat()
                    }
                    else -> r01(l, env[V_T])
                }
            }
        }
        // 审计修 2026-10-26：出口钳非有限值（floor/pow 溢出可产 NaN/Inf，NaN 会穿透 coerceIn 污染绘制坐标）
        return if (v.isFinite()) v else 0f
    }

    /**
     * r01(n)：确定性伪随机 [0,1) = splitmix32(n*2654435761u + floor(t*10))。
     * 纯整数散列（UInt 溢出回绕、shr 逻辑右移均跨设备一致）；时间粒度 100ms（10Hz 变化）。
     */
    private fun r01(n: Float, t: Float): Float {
        val k = Math.floor(n.toDouble()).toLong()
        var z = k.toUInt() * 2654435761u + Math.floor(t * 10.0).toLong().toUInt()
        z += 0x9E3779B9u
        z = (z xor (z shr 16)) * 0x21F0AAADu
        z = (z xor (z shr 15)) * 0x735A2D97u
        z = z xor (z shr 15)
        return (z and 0xFFFFFFu).toFloat() / 16777216f
    }

    // ── 递归下降解析（expr := term (('+'|'-') term)* ；term := unary (('*'|'/'|'%') unary)*）──

    private fun parseExpr(s: String, p: IntArray, depth: Int): Node {
        if (depth > MAX_DEPTH) throw IllegalArgumentException("表达式嵌套过深（>$MAX_DEPTH）：$s")
        var n = parseTerm(s, p, depth)
        while (p[0] < s.length) {
            val c = s[p[0]]
            if (c != '+' && c != '-') break
            p[0]++
            n = Node(K_BIN, id = if (c == '+') 0 else 1, a = n, b = parseTerm(s, p, depth))
        }
        return n
    }

    private fun parseTerm(s: String, p: IntArray, depth: Int): Node {
        var n = parseUnary(s, p, depth)
        while (p[0] < s.length) {
            val c = s[p[0]]
            if (c != '*' && c != '/' && c != '%') break
            p[0]++
            // id 对齐 eval 的 K_BIN 分派：0=+ 1=- 2=* 3=/ 4=%
            n = Node(K_BIN, id = if (c == '*') 2 else if (c == '/') 3 else 4, a = n, b = parseUnary(s, p, depth))
        }
        return n
    }

    private fun parseUnary(s: String, p: IntArray, depth: Int): Node {
        skipWs(s, p)
        if (p[0] < s.length && s[p[0]] == '-') {
            p[0]++
            return Node(K_NEG, a = parseUnary(s, p, depth))
        }
        return parsePrimary(s, p, depth)
    }

    private fun parsePrimary(s: String, p: IntArray, depth: Int): Node {
        skipWs(s, p)
        if (p[0] >= s.length) throw IllegalArgumentException("表达式意外结束：$s")
        val c = s[p[0]]
        if (c == '(') {
            p[0]++
            val n = parseExpr(s, p, depth + 1)
            skipWs(s, p)
            if (p[0] >= s.length || s[p[0]] != ')') throw IllegalArgumentException("表达式缺右括号：$s")
            p[0]++
            return n
        }
        if (c.isDigit()) return parseNumber(s, p)
        if (c.isLetter()) {
            // 标识符含字母+数字（函数名如 r01）；数字开头走 parseNumber，"2abc" 会在残留处报错
            val start = p[0]
            while (p[0] < s.length && (s[p[0]].isLetter() || s[p[0]].isDigit())) p[0]++
            val name = s.substring(start, p[0])
            VARS[name]?.let { return Node(K_VAR, id = it) }
            val fid = FUNCS[name]
                ?: throw IllegalArgumentException(
                    "表达式含未知标识符 '$name'（变量：t/i/v/w/h/sw/sh，v = bind 键数值；函数：min/max/floor/abs/sin/cos/pow/r01）：$s",
                )
            skipWs(s, p)
            if (p[0] >= s.length || s[p[0]] != '(') throw IllegalArgumentException("函数 $name 后缺 '('：$s")
            p[0]++
            val arg1 = parseExpr(s, p, depth + 1)
            var arg2: Node? = null
            skipWs(s, p)
            if (p[0] < s.length && s[p[0]] == ',') {
                p[0]++
                arg2 = parseExpr(s, p, depth + 1)
            }
            skipWs(s, p)
            if (p[0] >= s.length || s[p[0]] != ')') throw IllegalArgumentException("函数 $name 缺右括号：$s")
            p[0]++
            if (FUNC_ARITY[fid] == 2 && arg2 == null) throw IllegalArgumentException("函数 $name 需要两个参数：$s")
            if (FUNC_ARITY[fid] == 1 && arg2 != null) throw IllegalArgumentException("函数 $name 只接受一个参数：$s")
            return Node(K_FN, id = fid, a = arg1, b = arg2)
        }
        throw IllegalArgumentException("表达式含非法字符 '$c'：$s")
    }

    private fun parseNumber(s: String, p: IntArray): Node {
        val start = p[0]
        var digits = 0
        while (p[0] < s.length && (s[p[0]].isDigit() || s[p[0]] == '.')) {
            if (s[p[0]].isDigit()) digits++
            p[0]++
        }
        val v = s.substring(start, p[0]).toFloatOrNull()
            ?: throw IllegalArgumentException("表达式数字字面量非法：$s")
        if (digits > MAX_LITERAL_DIGITS) {
            throw IllegalArgumentException("表达式数字字面量位数超限（$digits > $MAX_LITERAL_DIGITS）：$s")
        }
        return Node(K_NUM, num = v)
    }

    private fun skipWs(s: String, p: IntArray) {
        while (p[0] < s.length && s[p[0]] == ' ') p[0]++
    }
}
// ══EXPR-SYNC-END══
