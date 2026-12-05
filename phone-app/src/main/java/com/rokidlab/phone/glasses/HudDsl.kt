package com.rokidlab.phone.glasses

import org.json.JSONArray
import org.json.JSONObject

/**
 * HUD 场景 DSL（v2：宏实例参数 / 属性表达式 / fall 位移动画 / text 纵排）解析与护栏
 * —— 规范见 docs/hud-dsl.md（v2 节）。
 *
 * ⚠️ 与 RokidLink `HudOverlayController` 内的解析逻辑**同源双副本**（两模块无共享依赖，
 * docs/hud-dsl.md 是单一事实源）：改字段/护栏/区域表必须两端同步，否则出现
 * 「手机预览能过、眼镜解析拒绝」的两侧行为分叉。
 *
 * 解析在工具线程同步执行；所有错误抛 [IllegalArgumentException] 且 message 面向模型
 * （工具结果直接把它回给模型，让模型自我修正重试）。
 */
internal object HudDsl {

    // 2026-10-24 硬件摸底（scripts/hud_stress.py，RG-glasses 60Hz 实测）后调档：
    const val MAX_ELEMENTS = 256
    const val MAX_ANIMS = 48
    /** repeat 程序化展开：单次迭代数上限（展开后仍受 MAX_ELEMENTS 兜底） */
    const val MAX_REPEAT_N = 64
    /** repeat.body 模板元素数上限（×n 后受 MAX_ELEMENTS 兜底） */
    const val MAX_REPEAT_BODY = 8
    /**
     * group.children 元素数上限（2026-12-04 v4 实验，仅 Lab 单端；展开后仍受 MAX_ELEMENTS 兜底）。
     * 组的意义是「一起动的一小簇元素」（鸟/狼腿/烟花簇），16 个足够；更大阵列该用 repeat。
     */
    const val MAX_GROUP_CHILDREN = 16
    /** group.anim 白名单（canvas 变换/透明度可整组应用的五类；fall/marquee/dashFlow/glow 是元素级语义） */
    private val GROUP_ANIMS = setOf("spin", "orbit", "scale", "fade", "pulse")
    /** group 元素允许的字段（错误消息即说明书：拼错字段定向报错） */
    private val GROUP_KEYS = setOf("type", "x", "y", "zone", "rot", "mirror", "scale", "anim", "children", "window")
    const val MAX_MACRO_DEPTH = 2
    /**
     * 场景 JSON 字符上限（解析护栏，2026-12-04 v4.1：32000→131072，与 glass-theme
     * HudEngine.MAX_JSON_CHARS 及眼镜端 HudOverlayController 同步）。
     *
     * ⚠️ 护栏 ≠ 模型输出预算：131072 是为了装下**外部工具链产出的精细资产**
     * （生图矢量化后 100KB+ 是常态）；模型单轮手写 JSON 仍应控制在 32000 以内
     * （超了会撞模型单轮输出上限被截断，见 GlassHudToolProvider 的 edit 增量策略）。
     */
    const val MAX_JSON_CHARS = 131_072
    const val MAX_BIND_ELEMENTS = 8
    const val MAX_TEXT_CHARS = 20
    /** text 多行上限（2026-10-25 P1-1：content 支持 \n 显式换行；每行仍 ≤MAX_TEXT_CHARS） */
    const val MAX_TEXT_LINES = 4
    /**
     * marquee 单行字符上限（2026-10-30 v2.3）：带 marquee 动画的 text 把 20 字上限放宽到 60——
     * 跑马灯的意义就是长文本滚动（公告/歌词），窗口裁剪 + 无缝循环不受屏宽限制；
     * 非marquee 仍 ≤MAX_TEXT_CHARS（绿屏一行 20 字）。
     */
    const val MAX_MARQUEE_CHARS = 60
    /**
     * content 插值段上限（2026-10-30 v2.4 字符串域 expr）：`{expr:算式}` 占位符 ≤4 个。
     * content 含插值时按源文本计长上限 MAX_TPL_CHARS（字面量 + 算式源码；求值结果运行期再截 20）。
     */
    const val MAX_TPL_SEGMENTS = 4
    /** content 含插值时的源文本长度上限（算式段源码本身另受 MAX_EXPR_CHARS=48 约束） */
    const val MAX_TPL_CHARS = 40
    /** content 插值占位符开头（`{expr:算式}`）；与 bind.format 的 `{v}` 不冲突 */
    const val TPL_OPEN = "{expr:"
    /** text.font 可选样式（不做字体族：绿屏仅一套可用中文字体，指定族名会回退导致预览/真机不一致） */
    private val FONT_STYLES = setOf("mono", "bold", "italic", "bolditalic")
    /** 自定义字体引用前缀（2026-10-30）：font:"font:名字" → 双端 hud_fonts/名字.ttf（加载失败回退默认） */
    const val FONT_CUSTOM_PREFIX = "font:"
    /** polygon.pts 顶点上限（2026-10-30 v2.1 任意顶点；再多该用 path 的 C/Q 曲线） */
    const val MAX_PTS = 16

    // ── v2 宏实例参数（docs/hud-dsl-framework.md §1：解析期静态替换，零运行时开销）──
    /** 单宏定义 p.* 引用处上限 */
    const val MAX_MACRO_PARAM_REFS = 12
    /** 单个 use 的 p 对象键数上限 */
    const val MAX_USE_PARAMS = 6
    /** 宏参数引用前缀："p.名字"（use 未提供且无缺省 → 拒绝）或 "p.名字|缺省数字" */
    const val PARAM_PREFIX = "p."
    /** 宏参数名规则 */
    private val PARAM_NAME = Regex("[a-z][a-zA-Z0-9]{0,11}")
    /** 允许参数化的属性（数值字段 + dash 数组 + anim 对象/数组）；其余字段出现 p.* 解析期拒绝 */
    private val P_SUBST_KEYS = setOf(
        "x", "y", "x2", "y2", "r", "rx", "ry", "w", "h", "opacity", "glow", "size", "start", "sweep",
        "stroke", "sides", "width", "radius", "step", "major", "interval", "dx", "dy", "rot",
        "orbitR", "amp", "speed", "period", "phase", "delay", "dash", "anim", "mw",
        // 2026-10-30 v2.4 字符串域参数：颜色/字体/蒙版/混合是枚举或 token 字符串，p 值可为字符串
        // （grad 的 from/to 经 substParams 递归进入，同样在此白名单；ease 为缓动枚举）
        "color", "font", "mask", "blend", "from", "to", "ease",
    )
    /** P_SUBST_KEYS 中按数字替换的字段（其余为枚举/颜色字符串；expr 只能落在数值字段） */
    private val NUMERIC_SUBST_KEYS = P_SUBST_KEYS - setOf("color", "font", "mask", "blend", "from", "to", "ease")

    const val SCREEN_W = 480
    const val SCREEN_H = 640

    // ── v3 部件机制（2026-10-30，docs/hud-dsl-framework.md 决策 1：用户积累的带参部件库）──
    /** 部件引用前缀：{"type":"use","use":"part:名字","p":{...}}——解析期从部件库展开，宏参数机制通用 */
    const val PART_PREFIX = "part:"
    /** 部件名规则（ext 键同名风格） */
    val PART_NAME = Regex("[a-z][a-z0-9_]{0,15}")
    /** 物化宏保留前缀：materializeParts 把部件内联为 "__part_名字" 宏后下发；用户宏禁用此前缀 */
    const val PART_MACRO_PREFIX = "__part_"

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
        "use", "brackets", "ruler", "ping", "text", "image", "repeat",
        // video（2026-11-25）：透明视频元素。眼镜端用独立 WebView 浮层播放 webm
        // （VP9 alpha 由 Chromium 原生支持，MediaPlayer/SurfaceView 路径会丢 alpha），
        // 手机端预览画占位框（与 image 未送达同语义）。
        "video",
    )

    /**
     * video 元素上限（单场景）：每个 video 一个 WebView 浮层，内存与合成开销远高于位图，
     * 桌宠只需「站立 + 当前动作」两路交替，2 个够用。
     */
    const val MAX_VIDEOS = 2
    // v4.1（2026-12-04 与 glass-theme 同步）：+sway 往复振荡
    private val KNOWN_ANIMS = setOf("spin", "orbit", "pulse", "fade", "scale", "glow", "dashFlow", "fall", "marquee", "sway")
    /** anim.ease 合法值（2026-10-30；与眼镜端同步；错误消息是模型的说明书，改文案两端一起改） */
    val KNOWN_EASE = setOf("linear", "in", "out", "inout", "back")
    /** 连续流动动画：速度驱动、循环点匀速衔接，加缓动必产生速度断裂 → 一律拒绝 */
    private val FLOW_ANIMS = setOf("marquee", "fall", "dashFlow")
    /** scale 动画适用元素（尺寸呼吸需要 r/w/h 语义） */
    private val SCALE_TYPES = setOf("circle", "rect", "dot", "polygon")
    /** dashFlow 不适用元素（非描边：dot 恒填充、text/ping 有独立分支、image/video 是位图/视频） */
    private val NO_DASHFLOW_TYPES = setOf("dot", "text", "ping", "image", "video")
    /** grad 渐变适用元素（2026-10-30 线性渐变：可填充类型；首版只做填充渐变不做描边渐变，其余解析期拒绝） */
    private val GRAD_TYPES = setOf("rect", "circle", "dot", "polygon", "path")
    /** box 元素：x,y = 框中心（可加 anchor:"topleft" opt-out 回左上角；见坐标空间说明） */
    private val BOX_TYPES = setOf("image", "video", "rect", "brackets", "ruler")

    /**
     * 单场景 image 元素上限（hud_image 登记的主视觉图）。
     * 2026-10-26：2→4 —— 2 槽太紧（主视觉+底图即满，第三张直接被拒）；
     * 240×240×4 ≈ 230KB/张，双端 4 槽 ~1.8MB 完全付得起。
     * ⚠️ 三处同步：RokidLink MAX_IMAGES / RokidLink IMAGE_CACHE_SIZE / GlassesImageCacheMirror.SLOTS。
     */
    const val MAX_IMAGES = 4
    /** path 支持的指令集（v2.1 加 A=SVG 椭圆弧端点式；小写相对指令不支持，模型写小写解析期拒绝） */
    private val ALLOWED_PATH_CMDS = "MLHVQCZA"

    // ── bind 数据键白名单（docs/hud-dsl.md「数据绑定」同表；键类型决定 as 映射合法性）──
    /** percent 键：0–100 数值（as=sweep/count/text） */
    val BIND_PERCENT_KEYS = setOf("battery_glass", "battery_phone")
    /** enum 键：字符串状态（as=enum/text）；on 值 = link:connected / ai_state:busy / music:playing */
    val BIND_ENUM_KEYS = setOf("link", "ai_state", "music")
    /**
     * number 键：秒数/计数/原始量（as=text；比例映射须显式 max）。
     * timer/calendar_next = 秒数（锚点本地走秒），unread = 条数（不走秒）；
     * gps_speed = km/h、gps_bearing = 度（0–359）、steps = 今日步数（2026-10-25 P1-2）；
     * music_pos = 播放进度 0-100（LyricHudFeed 2s 节流）；
     * mouth = 口型开合度 0-100（MouthHudFeed ~12Hz 推送，2026-11-19 数字人口型数据面）。
     */
    val BIND_NUMBER_KEYS = setOf(
        "timer", "calendar_next", "unread", "gps_speed", "gps_bearing", "steps",
        "clock_h", "clock_m", "clock_s", "music_pos", "mouth",
    )
    /**
     * head 键：眼镜端 IMU（2026-10-26 as=offset 的头号用例——眼动/视差主题）。
     * 数值型（归 number 类语义）：head_yaw 转头角（右转=正，±90°）、head_pitch 俯仰（低头=正，与屏幕 y 同向，±90°）。
     * ⚠️ 数据源在眼镜端本地注入 dataMap（IMU 不走手机回环，防延迟抖动）；手机预览无此键 = 零位移。
     */
    val BIND_HEAD_KEYS = setOf("head_yaw", "head_pitch")
    /**
     * text 键：自由短文本（仅 as=text；值由 hud_display 工具写入，≤20 字符）。
     * clock_hm/date_short/weekday 是**本地时钟键**（值由渲染端现取，hud_display 写了也会被覆盖）。
     */
    val BIND_TEXT_KEYS = setOf("tool_result", "clock_hm", "date_short", "weekday")

    /**
     * 本地时钟键（2026-10-30）：不走数据通道、不占 ext 名额，渲染端按设备时钟现取——
     * 零流量零延迟、双端一致（预览所见=眼镜所见）。绑定时按走秒键重绘（hasTickingBind）。
     * clock_h/m/s 归 number 类（秒针 sweep= expr:v*6 直接可用）；clock_hm/date_short/weekday 归 text 类。
     */
    val LOCAL_CLOCK_KEYS = setOf("clock_h", "clock_m", "clock_s", "clock_hm", "date_short", "weekday")
    /**
     * ext.* 动态数据键（2026-10-27 P1-2 插件数据生态入口；2026-10-25 首批 P1-2 之外的能力扩展）：
     * "ext." + [a-z][a-z0-9_]{0,15}，值由 hud_display 的 data 参数写入（短名自动加前缀），
     * 经 TOPIC_HUD_DATA 下行、眼镜端 dataMap 通用存储自动承接（解析器白名单同步放行）。
     * 语义归 number 类：比例映射（sweep/count/bar/progress/offset/spark）须显式 bind.max；
     * as=text 显示原值（数值/文本都行，语义由写入方定）；bindOn 相等与阈值比较都支持。
     */
    const val EXT_PREFIX = "ext."
    private val EXT_SUFFIX = Regex("[a-z][a-z0-9_]{0,15}")

    /** ext.* 动态键判定（双端同源；眼镜端 HudSceneParser.isExtKey 逐字节一致） */
    fun isExtKey(key: String): Boolean = key.startsWith(EXT_PREFIX) && key.length > EXT_PREFIX.length &&
        key.substring(EXT_PREFIX.length).matches(EXT_SUFFIX)
    private val KNOWN_BIND_AS = setOf("sweep", "count", "enum", "text", "bar", "progress", "offset", "spark")
    /** bindOn 阈值比较符（三段式 "数值键:op:值"） */
    private val BIND_ON_OPS = setOf("<", "<=", ">", ">=", "==", "!=")
    /** 可做阈值比较的键 = percent + number（enum 键只支持两段式相等比较） */
    private val BIND_NUMERIC_KEYS = BIND_PERCENT_KEYS + BIND_NUMBER_KEYS

    /**
     * 单个动画描述（组合动画 anims 列表的元素；spin 的 reverse、orbit 的 orbitR 逐动画存）。
     * 相位语义：0–360，t' = t + phase/360*period。
     * 2026-10-26 时间编排（最小集）：delay = 起始延迟秒（延迟期内元素停在 t=0 首帧态）；
     * once = true 时只播一个周期，之后冻结在终态（te 钳到 period）——「开机序列」的最小实现。
     */
    class Anim(
        val type: String,
        val period: Float,
        val phase: Float = 0f,
        val reverse: Boolean = false,
        val orbitR: Float = 100f,
        val amp: Float = 0.3f,
        val speed: Float = 30f,
        val delay: Float = 0f,
        val once: Boolean = false,
        /**
         * 缓动（2026-10-30）：linear=默认（正弦呼吸/匀速，历史行为零变化）；
         * in/out/inout/back 三角波整形或一次性进度整形。
         * 约束（parseAnims 强制）：流动动画（marquee/fall/dashFlow）不适用；
         * spin/orbit 须配合 once:true。与眼镜端 HudOverlayController.Anim 同步。
         */
        val ease: String = "linear",
        /**
         * 循环次数（2026-12-04 v4 实验，仅 Lab 单端）：0 = 无限循环（缺省，历史行为）；
         * N>0 = 播 N 个周期后冻结（once 的泛化——once:true 等价 loop:1，两者互斥）。
         * 渲染端 animT 把有效时间钳到 period×N；pulse/fade 冻结在周期起点态（回到底色），
         * spin/orbit 冻结在整圈落位。眼镜端未同步：loop 下发眼镜会被拒绝。
         */
        val loop: Int = 0,
        /**
         * fall 位移方向（2026-12-04 v4 实验，仅 Lab 单端）：屏幕数学角度，0=向右(+x)、
         * 90=向下(+y，缺省=历史 fall 行为逐位不变)、180=向左、270=向上。
         * 渲染端：垂直方向回绕距离=zoneH（历史不变）；其余方向回绕=zone 对角线
         * （保证穿出屏幕后才回绕）。眼镜端未同步：带 dir 的场景下发眼镜会被拒绝。
         */
        val dir: Float = 90f,
        /**
         * sway 往复振荡（2026-12-04 v4.1，与 glass-theme 同步）：dx/dy 振幅 px，仅 sway 消费——
         * 位移 = dx·(2·wave−1) ∈ [−dx,+dx] 正弦往返（wave 复用 animWave，天然吃
         * period/phase/delay/loop/once）；与 fall 叠加共存。其他动画类型写了不读。
         * 眼镜端 RokidLink 未同步（同 loop/dir 先例）：带 sway 的场景下发眼镜会被拒绝。
         */
        val dx: Float = 0f,
        val dy: Float = 0f,
    )

    /** 一个可绘制元素（解析/宏展开后的扁平结构；坐标已换算为屏幕绝对值） */
    class El {
        var type = ""
        var x = 0f
        var y = 0f
        var x2 = 0f
        var y2 = 0f
        /** 圆/多边形半径（rx/ry 缺省时用） */
        var r = 0f
        /** 椭圆 x/y 半径（只有显式给 rx/ry 才有别于 r；绘制时与 r 取并集） */
        var rx = 0f
        var ry = 0f
        var w = 0f
        var h = 0f
        /** rect 圆角半径 px */
        var radius = 0f
        var start = 0f
        var sweep = 0f
        var sides = 0
        /**
         * v2.1 polygon 任意顶点（2026-10-30）：pts 串解析结果，x/y 交替的局部坐标对——
         * 以元素 x,y（定位点，缺省=区域中心）为原点，与 path.d 同语义（use/组变换自动跟随）。
         * null = 正多边形模式（r+sides）。scale 呼吸围绕定位点缩放顶点（与 r 语义一致）。
         */
        var pts: FloatArray? = null
        var pathData: String? = null
        // path 预构建缓存（2026-12-04 性能修复，与眼镜端 El 同源）：静态 d 只在解析期建一次；
        // 每帧新建 Path 会同时拖垮 CPU（78KB d 的 token 化≈5ms/帧）与硬件加速的
        // DisplayList 缓存（对象身份变 ⇒ 缓存失效）。pathCdx/Cdy 记录构建时基准，
        // 供 expr 改了 x/y 时（pathDx 每帧变）检测并重建。
        var pathObj: android.graphics.Path? = null
        var pathCdx = Float.NaN
        var pathCdy = Float.NaN
        /** path 的绝对平移量（zone 左上角 + use 偏移），绘制时整体 translate */
        var pathDx = 0f
        var pathDy = 0f
        var stroke = 3
        var fillInk = -1
        var width = 1f
        var opacity = 1f
        /** 霓虹光晕半径 px（0=关；>0 主绘制前叠一层低透明模糊同形，BlurMaskFilter；2026-11-19） */
        var glow = 0f
        var dashOn = 0f
        var dashOff = 0f
        var step = 48f
        var major = 3
        var interval = 3f
        /** 组合动画（≤2 个）；空 = 无动画 */
        var anims: List<Anim> = emptyList()
        // text 专属
        var text: String? = null
        var size = 24f
        var align = "left"
        // bind 数据绑定
        var bindKey: String? = null
        var bindAs: String? = null
        /** as=count 的 dot 行容量（x → 区域右缘按 step 均分，钳 1..16）；非 count = 0 */
        var maxDots = 0
        /** as=bar 的 rect 比例填充墨色档（0–3，默认 3；仅 as=bar 的 rect 生效） */
        var barFill = 3
        /**
         * 比例映射满量程（as=sweep/count/bar/progress 的 100% 基准，2026-10-25 P1-2）：
         * percent 键恒 100；number 键量程各异（km/h、度、步数）须显式 bind.max；非比例映射 = 0。
         */
        var bindMax = 0f
        /**
         * as=text 的显示模板（2026-10-26）："{v}" = displayText 结果占位符，如 "{v} km/h"。
         * 仅 as=text 支持；≤MAX_TEXT_CHARS；必须含 {v} 且不得含其他花括号（解析期校验）。
         * 渲染端替换后超 20 字符再截一刀（运行时长度解析期不可知）。
         */
        var bindFormat: String? = null
        /**
         * bind.fadeMs 淡出（2026-10-29 歌词逐字数据流配套）：>0 时元素自「键值变化锚点」
         * 起线性淡出，alpha = 1 - (now-锚点)/fadeMs（锚点 = 数据到达时刻，渲染端 dataMap 记账）。
         * 0 = 不淡出；解析期钳 100..10000ms。歌词场景典型 3000–5000（新字进、老字淡出）。
         */
        /**
         * fadeMs（2026-10-30 歌词逐字特效）：bind 键值变化后元素线性淡出时长 ms（100..10000，0=关闭）。
         * 渲染端以键值变化锚点为基准逐帧算透明度；数据键的锚点 = 键值到达时刻（锚点机制与 timer 走秒同源）。
         */
        var bindFadeMs = 0f
        /**
         * color（2026-10-30 方案 A 彩色预留）：HudInk.parse 的结果（token 名或 #RRGGBB → ARGB）。
         * -1 = 未设（沿用墨量档 stroke/fillInk，老主题零影响）。单绿渲染端按亮度降级映射墨档
         * （HudInk.lumInk），彩色端直用原色——主题写一次，两端/两代硬件通用。
         */
        var color = -1
        /**
         * grad 线性渐变（2026-10-30）：解析期经 HudInk 定型的 from/to ARGB（-1 = 未设）+ 角度。
         * grad 存在即启用填充（覆盖 fillInk 平涂，描边不变）；仅 rect/circle/dot/polygon/path。
         * angle = 屏幕数学角度（y 向下）：90=上→下（缺省）、0=左→右，渲染端绕元素包围盒定向。
         */
        var gradFrom = -1
        var gradTo = -1
        var gradAngle = 90f
        /** text 专属：空心字（描边填充；描边宽 = size/14，随字号缩放） */
        var hollow = false
        /**
         * text 专属字体样式（2026-10-30 v2.4）：null = 系统默认；"mono" / "bold" / "italic" / "bolditalic"。
         * 只做样式不做字体族（绿屏只有一套可用中文字体，指定族名在眼镜端大概率回退，预览/真机不一致）。
         */
        var font: String? = null
        /**
         * text 专属：marquee 裁剪窗口宽 px（2026-10-30 v2.3；仅 marquee 动画消费）。
         * 0 = 缺省滚到有效区域右缘（zoneCx + zoneW/2，含 use 偏移）；>0 时窗口 = [x, x+mw)。
         * 解析期钳 [40, 480]——窗口太窄字都出不来，钳下限防模型写 1px 静默吞字。
         */
        var mw = 0f
        /**
         * content 插值（2026-10-30 v2.4 字符串域 expr）：把 `"FPS {expr:floor(t*10)%60}"` 拆成
         * 字面量段（lits，n+1 个）+ 表达式段（tplNodes，n 个），渲染端每帧拼接。
         * null = 无插值（沿用 text 静态内容）。与 bind as=text 互斥（bind 优先，插值忽略）。
         */
        var tplLits: List<String>? = null
        var tplNodes: List<HudExpr.Node?>? = null
        // as=offset 数据位移（2026-10-26 IMU 眼动/视差；与其余映射共用同一个 bind 对象）：
        //  key → 主轴（按 axis，默认 x）、key2 → 另一轴（可选，须与 key 不同的数值键）；
        //  amp = 满量程最大位移 px（|amp| 1..160，负值=反向）；max = 数值满量程（与比例映射同规则）。
        var bindAxis = "x"
        var bindKey2: String? = null
        var bindAmp = 0f
        // bindOn 条件显隐（解析期拆成 key/op/值三元，渲染端零解析；与 RokidLink 同源同步）：
        //  - 两段 "enum键:值"：op=null 相等比较（link/ai_state）
        //  - 三段 "数值键:op:值"：op ∈ </<=/>/>=/==/!=（percent/number 键）
        var bindOn: String? = null
        var bindOnKey: String? = null
        var bindOnOp: String? = null
        var bindOnVal: String? = null
        var bindOnCmp: Float = 0f
        /** image 元素：登记的资源 id（hud_image 工具下发） */
        var imageId: String? = null
        // image 专属蒙版/混合（2026-10-25 P1-3；仅 image 支持，解析期白名单校验）
        /** mask="circle"：圆形蒙版（直径=min(w,h)，随 scale 呼吸；占位框仍是矩形） */
        var mask: String? = null
        /** blend="screen"：位图与已绘墨线 Screen 叠印（黑区透出下层线稿，亮区加亮） */
        var blend: String? = null
        /** use 组级变换（宏内元素继承；rot=绕 use 定位点旋转度，mirror=水平镜像） */
        var useRot = 0f
        var useMirror = false
        /** 组变换旋转/镜像锚点 = use 定位点（use 自身 zone 原点 + x/y + dx/dy） */
        var pivX = 0f
        var pivY = 0f
        // ── v2 ──
        /** 元素所在 zone 宽/高（expr 求值 env 的 w/h；fall 循环位移周期） */
        var zoneW = 0f
        var zoneH = 0f
        /** 元素 base = 区域中心 + use 累计偏移（中心原点坐标系的定位基准；expr 覆盖 x/y 时加回它） */
        var zoneCx = 0f
        var zoneCy = 0f
        /** text dir:"down"：逐字符纵向排列 */
        var dirDown = false
        // ── v3 表达力扩展（2026-10-30 三批；与眼镜端 HudOverlayController.El 同步）──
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
        // ── video（2026-11-25）：透明视频元素（hud_video 登记的资源引用）──
        /** video 专属：已登记的视频资源 id（hud_video 返回） */
        var videoId: String? = null
        /** video 专属：是否循环（缺省 true；桌宠 idle/busy 循环、click/done/failed 播一轮） */
        var videoLoop = true
        /** video 专属：播放倍速（钳 [0.25,4]，1=原速） */
        var videoSpeed = 1f
        // ── v4 实验语法（2026-12-04，仅 Lab 单端：docs/hud-dsl.md「v4 实验」节）──
        // ⚠️ 眼镜端 HudOverlayController 尚未同步：含下列字段的场景下发眼镜会被 fail-closed
        // 拒绝（未知元素类型/字段白名单），仅手机预览 + 模型自查闭环可用。
        /** group 注入到子元素的组级动画（白名单 spin/orbit/scale/fade/pulse；渲染端 canvas 变换包裹） */
        var grpAnims: List<Anim> = emptyList()
        /** 组变换锚点 = 组定位点的画布绝对坐标（组级 rot/scale/动画围绕它） */
        var grpPivX = 0f
        var grpPivY = 0f
        /** 组级静态变换（canvas rotate/scale/mirror；0/1/false = 无） */
        var grpRot = 0f
        var grpScale = 1f
        var grpMirror = false
        /** 时间窗（秒）：winStart < 0 = 无窗；≥0 时仅 [winStart, winEnd) 播放区间内可见（G2 时间轴） */
        var winStart = -1f
        var winEnd = -1f
    }

    class Scene(
        val scanline: Float,
        val grid: Float,
        val gridOpacity: Float,
        val elements: List<El>,
    ) {
        /** 是否存在逐帧动画（决定眼镜端要不要跑 ticker；expr 元素也随 t 变化） */
        val hasAnim: Boolean
            get() = elements.any {
                it.anims.isNotEmpty() || it.type == "ping" || it.exprs.isNotEmpty() || it.bindFadeMs > 0f ||
                    // v4 实验（Lab 单端）：组级动画与时间窗都是时间函数，需要 ticker 驱动
                    it.grpAnims.isNotEmpty() || it.winStart >= 0f
            }

        /** 存在走秒绑定（无逐帧动画也需按秒重绘：timer/calendar_next 按锚点本地走秒；本地时钟键按秒现取） */
        val hasTickingBind: Boolean
            get() = elements.any { it.bindKey == "timer" || it.bindKey == "calendar_next" || it.bindKey in LOCAL_CLOCK_KEYS }
    }

    /**
     * bind 取值解释（纯函数，渲染端与单测共用）。
     * ⚠️ 与 RokidLink `HudOverlayController` 内的解释逻辑同源双副本，改必须两端同步。
     */
    object HudBind {
        /** percent/number/head/ext 键数值化；enum 键、缺数据、非数值 → null */
        fun numeric(key: String, value: String?): Double? {
            // 本地时钟键（2026-10-30）：值不来自数据通道，直接取设备时钟
            // （as=sweep/count/offset 直接可用——秒针 sweep 配 expr:v*6、expr 里的 v 也能拿到它）
            when (key) {
                "clock_h" -> return nowCal().get(java.util.Calendar.HOUR_OF_DAY).toDouble()
                "clock_m" -> return nowCal().get(java.util.Calendar.MINUTE).toDouble()
                "clock_s" -> return nowCal().get(java.util.Calendar.SECOND).toDouble()
            }
            if (value.isNullOrEmpty()) return null
            return when {
                key in BIND_PERCENT_KEYS || key in BIND_NUMBER_KEYS || key in BIND_HEAD_KEYS ||
                    isExtKey(key) -> value.toDoubleOrNull()
                else -> null
            }
        }

        /**
         * as=offset：数值 → 位移 px（v/bindMax 比例 × amp，钳 ±|amp|；amp 负值=反向）。
         * bindMax≤0 / 非有限值 / amp=0 → 0（缺数据 = 零位移，元素停在原位；双端同源）。
         */
        fun offsetPx(v: Float, bindMax: Float, amp: Float): Float {
            if (!v.isFinite() || bindMax <= 0f || amp == 0f) return 0f
            val lim = kotlin.math.abs(amp)
            return ((v / bindMax) * amp).coerceIn(-lim, lim)
        }

        /** enum 键的 on/off（null = 非 enum 键或缺数据）；on = link:connected / ai_state:busy / music:playing */
        fun isOn(key: String, value: String?): Boolean? {
            if (value.isNullOrEmpty() || key !in BIND_ENUM_KEYS) return null
            return when (key) {
                "link" -> value == "connected"
                "ai_state" -> value == "busy"
                "music" -> value == "playing"
                else -> null
            }
        }

        /**
         * bindOn 条件求值（渲染端与单测共用；与 RokidLink bindOnMatch 同源）。
         * op=null = enum 相等（value == valStr；无数据不匹配）；否则数值阈值比较
         * （无数据/非数值 → false = 隐藏）。
         */
        fun matchOn(key: String, op: String?, cmp: Float, valStr: String?, value: String?): Boolean {
            if (op == null) return value == valStr
            val n = numeric(key, value) ?: return false
            return when (op) {
                "<" -> n < cmp
                "<=" -> n <= cmp
                ">" -> n > cmp
                ">=" -> n >= cmp
                // 审计修 2026-10-26：n 为 Double、cmp 为 Float，直接 n == cmp.toDouble() 时
                // 0.1f 放大为 0.10000000149… 致 ==/!= 误判；两侧统一 Float 精度（与眼镜端 bindOnMatch 同步）
                "==" -> n.toFloat() == cmp
                else -> n.toFloat() != cmp
            }
        }

        /** 解析后的条件（bindOn / 主题联动规则共用；[match] 委托 [matchOn]） */
        class Cond(val key: String, val op: String?, val cmp: Float, val valStr: String?) {
            fun match(value: String?): Boolean = matchOn(key, op, cmp, valStr, value)
        }

        /**
         * 条件解析（bindOn 与 HudThemeScheduler 情景规则的单一语义源；错误消息面向模型/用户自修正）：
         *  - "enum键:值"：相等比较（link/ai_state）
         *  - "ext.名:值"：相等比较（2026-10-27 P1-2 动态键；ext 键值语义由写入方定，相等/阈值都支持）
         *  - "数值键:比较符值"（如 battery_phone:<=20）：阈值比较（percent/number/ext 键）
         * 数值键误写相等（如 timer:300）→ 定向提示阈值写法。
         */
        fun parseCond(cond: String): Cond {
            val bo = cond.trim()
            val k = bo.substringBefore(':').trim()
            // ⚠️ 必须显式传 missingDelimiterValue=""：无冒号时单参版返回整串，"link" 会被当成 link:link 放过
            val rest = bo.substringAfter(':', "").trim()
            // rest 以比较符开头 → 阈值比较（<= 优先于 <：取最长匹配）
            val op = BIND_ON_OPS.filter { rest.startsWith(it) }.maxByOrNull { it.length }
            if (op != null) {
                if (k !in BIND_NUMERIC_KEYS && !isExtKey(k)) {
                    throw IllegalArgumentException(
                        "阈值比较 \"key:比较符值\" 仅支持数值键（percent：battery_glass/battery_phone；" +
                            "number：timer/calendar_next/unread/gps_speed/gps_bearing/steps；动态键 ext.*），" +
                            "enum 键 link/ai_state/music 与 ext 键文本值用 \"key:值\" 相等比较",
                    )
                }
                val cv = rest.substring(op.length).trim().toFloatOrNull()
                    ?: throw IllegalArgumentException("阈值必须是数字：$bo（如 timer:<300）")
                return Cond(k, op, cv, null)
            }
            if (k in BIND_NUMERIC_KEYS) {
                throw IllegalArgumentException(
                    "数值键 $k 要做阈值比较请写 \"key:比较符值\"，如 $k:<300（相等比较仅 enum 键与 ext.* 键）",
                )
            }
            if ((k !in BIND_ENUM_KEYS && !isExtKey(k)) || rest.isEmpty()) {
                throw IllegalArgumentException(
                    "条件格式 \"key:值\"，key 仅 enum 键（link/ai_state/music）或动态键 ext.*，如 link:connected",
                )
            }
            return Cond(k, null, 0f, rest)
        }

        /**
         * bind.format 显示模板应用（纯函数，渲染端与单测共用；⚠️ 与 RokidLink 渲染端同源同步）：
         * "{v}" = displayText 结果占位符（"--" 空态也替换，标签保持可见）；
         * 替换后超 [MAX_TEXT_CHARS] 截断（运行时长度解析期不可知）。
         */
        fun applyFormat(format: String?, raw: String): String {
            if (format.isNullOrEmpty()) return raw
            val out = format.replace("{v}", raw)
            return if (out.length > MAX_TEXT_CHARS) out.substring(0, MAX_TEXT_CHARS) else out
        }

        /** as=text 的显示值；无数据/不可解析一律 "--"（timer/calendar_next 按接收锚点本地走秒） */
        fun displayText(key: String, value: String?, anchorMs: Long, nowMs: Long): String {
            // 本地时钟键（2026-10-30）：不走数据通道，渲染端按设备时钟现取（value 恒空，须在空态判定前特判）
            if (key in LOCAL_CLOCK_KEYS) return clockText(key, nowCal())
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
                // gps_speed：km/h 取整（HUD 氛围显示，精确测速看 get_location 工具结果）
                key == "gps_speed" -> {
                    val v = value.toDoubleOrNull() ?: return "--"
                    v.toInt().coerceAtLeast(0).toString()
                }
                // gps_bearing：八方位缩写（22.5° 一档，罗盘约定；ASCII 短词适配 ≤20 字符上限）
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
                key in BIND_TEXT_KEYS -> value
                // ext.* 动态键（2026-10-27 P1-2）：as=text 显示原值——数值/文本都行，
                // 语义由写入方（hud_display 的 data）定，DSL 侧不做任何格式化
                isExtKey(key) -> value
                key == "link" -> if (value == "connected") "ON" else "OFF"
                key == "ai_state" -> if (value == "busy") "BUSY" else "IDLE"
                key == "music" -> if (value == "playing") "PLAY" else "PAUSE"
                else -> "--"
            }
        }

        /** 本地时钟键显示值（纯函数可测）：clock_hm="14:30"、date_short="10-30"、weekday="周四"（固定中文短格式，双端一致） */
        fun clockText(key: String, cal: java.util.Calendar): String = when (key) {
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

        /** Calendar.DAY_OF_WEEK（SUNDAY=1..SATURDAY=7）→ 中文短格式 */
        private val WEEKDAY_CN = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

        private fun nowCal(): java.util.Calendar = java.util.Calendar.getInstance()
    }

    /**
     * 墨色/彩色色板（2026-10-30 方案 A；⚠️ 与 RokidLink 渲染端副本同源同步）。
     * TOKENS = 彩色端语义色（彩色硬件到位后直用）；单绿端（当前 RV101）按亮度降级映射
     * INK 0..3 墨档——主题写一次 color，两代硬件通用。token 色相参考手机端 Brew 色板。
     */
    object HudInk {
        /** 单绿墨档 0-3 ARGB（⚠️ 与两端渲染端 INK 数组同值；grad.from/to 的墨档写法经此定型） */
        val INK = intArrayOf(
            0xFF1E5C36.toInt(), 0xFF2E7A4B.toInt(), 0xFF9FE8B8.toInt(), 0xFF46FF86.toInt(),
        )

        val TOKENS: Map<String, Int> = mapOf(
            "ok" to 0xFF46FF86.toInt(),
            "warn" to 0xFFFFB74D.toInt(),
            "danger" to 0xFFFF5252.toInt(),
            "info" to 0xFF4FC3F7.toInt(),
            "accent1" to 0xFFB388FF.toInt(),
            "accent2" to 0xFF4DD0E1.toInt(),
            "accent3" to 0xFFFFF176.toInt(),
            "accent4" to 0xFFFFFFFF.toInt(),
        )

        /** token 名或 #RRGGBB → ARGB；不合法 null */
        fun parse(s: String): Int? {
            TOKENS[s.lowercase()]?.let { return it }
            if (s.length == 7 && s.startsWith("#")) {
                val n = s.substring(1).toLongOrNull(16) ?: return null
                return (0xFF000000L or n).toInt()
            }
            return null
        }

        /** Rec.601 亮度 → 单绿墨档 0..3（暗→亮）；danger 红落低档、ok 绿/白/黄落高档 */
        fun lumInk(color: Int): Int {
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            return Math.round(lum * 3f).coerceIn(0, 3)
        }
    }

    /**
     * grad.from/to 取色（2026-10-30 线性渐变；⚠️ 与眼镜端 HudSceneParser.gradInk 同源）：
     * 墨档 "0"-"3" → [HudInk.INK]，其余走 [HudInk.parse]（token/#RRGGBB）；非法值解析期拒绝。
     */
    private fun gradInk(g: JSONObject, key: String): Int {
        if (!g.has(key)) throw IllegalArgumentException("grad 缺 $key（需要 from/to 两个颜色端点）")
        val s = g.optString(key).trim()
        if (s.length == 1 && s[0] in '0'..'3') return HudInk.INK[s[0] - '0']
        return HudInk.parse(s)
            ?: throw IllegalArgumentException(
                "grad.$key 不合法：'$s'（可用 0-3 墨档、ok/warn/danger/info/accent1..4 或 #RRGGBB）",
            )
    }

    /**
     * 解析入口；不合法抛 [IllegalArgumentException]（message 可直接回给模型）。
     *
     * [registeredImages]：hud_image 已登记的资源 id 表（glass_hud 实时下发点传入）——
     * 非空时校验 image 元素的 id 必须已登记；空集跳过校验（主题库等离线场景不含 image）。
     *
     * [parts]：v3 部件库快照（part:名字 → 部件元素数组，调用方从 HudParts 加载）——
     * scene/宏体里 "use":"part:名字" 解析期从库展开（宏参数机制通用）。下发前调用方
     * 须先 [materializeParts] 物化（眼镜端不感知部件库，只认普通宏）。
     */
    fun parse(
        json: String,
        registeredImages: Set<String> = emptySet(),
        parts: Map<String, JSONArray> = emptyMap(),
    ): Scene {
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
        // 宏定义静态扫描：p.* 参数名校验 + 每宏引用处数上限（解析期护栏，docs/hud-dsl-framework.md §1）
        for ((mname, marr) in macros) scanMacroParams(marr, mname)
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
            // 顶层元素也过一遍参数替换（空作用域）：顶层出现 p.* 引用会被拒绝（参数仅宏内生效）
            expand(substParams(o, emptyMap()), 0, macros, parts, out, anims, binds, 0f, 0f)
        }
        if (out.isEmpty()) throw IllegalArgumentException("scene 为空：至少要有一个元素")
        if (out.size > MAX_ELEMENTS) {
            throw IllegalArgumentException("元素过多（展开后 ${out.size} > $MAX_ELEMENTS）")
        }
        if (anims[0] > MAX_ANIMS) {
            throw IllegalArgumentException("动画实例过多（${anims[0]} > $MAX_ANIMS，每元素最多 2 个组合动画）")
        }
        // 含表达式的元素 ≤48（逐帧 CPU 预算，docs/hud-dsl-framework.md §2）
        val exprCount = out.count { it.exprs.isNotEmpty() }
        if (exprCount > HudExpr.MAX_EXPR_ELEMENTS) {
            throw IllegalArgumentException("含表达式的元素过多（$exprCount > ${HudExpr.MAX_EXPR_ELEMENTS}）")
        }
        val imgCount = out.count { it.type == "image" }
        if (imgCount > MAX_IMAGES) {
            throw IllegalArgumentException("image 元素过多（$imgCount > $MAX_IMAGES）")
        }
        // video 元素护栏（2026-11-25）：每个 video 一个 WebView 浮层（内存/合成开销远大于位图），
        // 桌宠只需「站立 + 当前动作」两路交替。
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
        // 不同资源 id 数上限（2026-10-30 帧序列配套）：眼镜端 imageCache 仅 4 槽（LRU），
        // 引用超 4 个不同 id 会反复换入换出（每帧 miss = 重新解码）。元素数 guard 管"画几次"，
        // 这个 guard 管"驻留几张"。
        val distinctIds = referencedImageIds(out).distinct()
        if (distinctIds.size > MAX_IMAGES) {
            throw IllegalArgumentException(
                "image 引用的不同资源 id 过多（${distinctIds.size} > $MAX_IMAGES）：" +
                    "帧序列与多图共享 ${MAX_IMAGES} 槽位图缓存，请减少帧数或复用图片",
            )
        }
        if (registeredImages.isNotEmpty()) {
            // 帧序列（2026-10-30）：frames 内每个 id 与 imageId 同规则校验登记
            val missing = referencedImageIds(out).filter { it !in registeredImages }.toSet()
            if (missing.isNotEmpty()) {
                throw IllegalArgumentException(
                    "image.id 未登记：$missing（先用 hud_image 登记图片，再在场景里引用返回的 id）",
                )
            }
        }
        return Scene(scanline, grid, gridOpacity, out)
    }

    /** 场景引用的全部图片资源 id（imageId + frames 各帧；去重交给调用方）。与眼镜端同步 */
    private fun referencedImageIds(out: List<El>): List<String> =
        out.flatMap { el -> el.frames ?: el.imageId?.let { listOf(it) } ?: emptyList<String>() }

    /**
     * v3 部件物化（2026-10-30，docs/hud-dsl-framework.md 决策 1「手机端展开、眼镜端零感知」）：
     * 把 scene 与宏体里的 {"type":"use","use":"part:名字"} 改写成等价的普通宏——部件定义
     * 内联为 "__part_名字" 宏、引用改指向它——产出一份**自包含** DSL：眼镜端 / 预览卡 /
     * 主题库都只见到普通宏，无需感知部件库的存在。
     *
     * - 只物化真正被引用的部件（含部件套部件的传递闭包）；循环引用不会死循环
     *   （parse 的 use 深度护栏先拒，这里按 seen 集合短路）；
     * - 物化结果超 [MAX_JSON_CHARS] 拒绝（部件体随场景内联，眼镜端同一护栏会拒，
     *   提前在源头把话说清楚）；
     * - 纯函数（org.json），单测直接钉行为（HudPartsDslTest）。
     */
    fun materializeParts(json: String, parts: Map<String, JSONArray>): String {
        val root = JSONObject(json)
        val macros = root.optJSONObject("macros") ?: JSONObject()
        val queue = ArrayDeque<String>()
        val seen = HashSet<String>()

        fun collectFrom(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("use")
                if (u.startsWith(PART_PREFIX)) {
                    val pname = u.substring(PART_PREFIX.length)
                    if (pname !in seen) {
                        if (!pname.matches(PART_NAME)) {
                            throw IllegalArgumentException("部件名非法：$u（part: + [a-z][a-z0-9_]{0,15}）")
                        }
                        seen.add(pname)
                        queue.addLast(pname)
                    }
                }
                for (key in o.keys()) (o.opt(key) as? JSONArray)?.let { collectFrom(it) }
            }
        }

        root.optJSONArray("scene")?.let { collectFrom(it) }
        for (key in macros.keys()) collectFrom(macros.optJSONArray(key) ?: continue)
        val bodies = HashMap<String, JSONArray>()
        while (queue.isNotEmpty()) {
            val pname = queue.removeFirst()
            val body = parts[pname] ?: throw IllegalArgumentException(
                "引用了未定义的部件 part:$pname（先用 glass_hud action=part_save 保存部件，或检查拼写；" +
                    (if (parts.isEmpty()) "部件库当前为空" else "可用：" + parts.keys.sorted().joinToString("、") { "part:$it" }) + "）",
            )
            bodies[pname] = body
            collectFrom(body)
        }
        for ((pname, body) in bodies) {
            val macroName = PART_MACRO_PREFIX + pname
            // 物化冲突护栏：用户宏占用 __part_ 保留前缀且与本批部件同名 → 拒绝
            // （物化会覆写它，静默覆盖是数据丢失；parse 不拦 __part_ 前缀——物化产物本身要能再次 parse）
            if (macros.has(macroName)) {
                throw IllegalArgumentException(
                    "宏名 $macroName 与部件 part:$pname 物化冲突（$PART_MACRO_PREFIX 前缀为部件物化保留），请把该用户宏改名",
                )
            }
            macros.put(macroName, body)
        }
        if (bodies.isNotEmpty()) root.put("macros", macros)

        fun rewrite(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("use").startsWith(PART_PREFIX)) {
                    o.put("use", PART_MACRO_PREFIX + o.optString("use").substring(PART_PREFIX.length))
                }
                for (key in o.keys()) (o.opt(key) as? JSONArray)?.let { rewrite(it) }
            }
        }
        root.optJSONArray("scene")?.let { rewrite(it) }
        for (key in macros.keys()) rewrite(macros.optJSONArray(key) ?: continue)

        val out = root.toString()
        if (out.length > MAX_JSON_CHARS) {
            throw IllegalArgumentException(
                "部件物化后场景过大（${out.length} > $MAX_JSON_CHARS 字符）：部件体随场景内联下发，请精简部件或减少引用",
            )
        }
        return out
    }

    /**
     * 部件定义校验（part_save 落库前；完整的元素/护栏校验在场景解析时发生——部件只有被
     * 场景引用才真正展开）：名字格式 + 非空 + 每项是对象 + p.* 引用规则与宏完全一致
     * （复用 [scanMacroParams]）。
     */
    fun validatePart(name: String, elements: JSONArray) {
        if (!name.matches(PART_NAME)) {
            throw IllegalArgumentException(
                "部件名非法：$name（part: + [a-z][a-z0-9_]{0,15}，如 rain、eye_core）",
            )
        }
        if (elements.length() == 0) throw IllegalArgumentException("部件 elements 为空（至少一个元素）")
        for (i in 0 until elements.length()) {
            if (elements.optJSONObject(i) == null) {
                throw IllegalArgumentException("部件 elements[$i] 不是对象")
            }
        }
        scanMacroParams(elements, "part:$name")
    }

    private fun expand(
        o: JSONObject,
        depth: Int,
        macros: Map<String, JSONArray>,
        parts: Map<String, JSONArray>,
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
        if (type.isEmpty()) throw IllegalArgumentException("元素缺 type 字段")
        if (type == "use") {
            val name = o.optString("use")
            // v3 部件引用（part:名字）：解析期从部件库展开，宏参数机制完全通用
            // （use 的 p 注入、嵌套深度、substParams 均走同一条路）。
            val isPart = name.startsWith(PART_PREFIX)
            val arr: JSONArray = if (isPart) {
                val pname = name.substring(PART_PREFIX.length)
                if (!pname.matches(PART_NAME)) {
                    throw IllegalArgumentException(
                        "部件名非法：$name（part: + [a-z][a-z0-9_]{0,15}，如 part:rain）",
                    )
                }
                parts[pname] ?: throw IllegalArgumentException(
                    "引用了未定义的部件 $name（先用 glass_hud action=part_save 保存部件，或检查拼写；" +
                        (if (parts.isEmpty()) "部件库当前为空" else "可用：" + parts.keys.sorted().joinToString("、") { "part:$it" }) + "）",
                )
            } else {
                macros[name]
                    ?: throw IllegalArgumentException("引用了未定义的宏 $name（须在顶层 macros 里定义）")
            }
            if (depth >= MAX_MACRO_DEPTH) {
                throw IllegalArgumentException("宏嵌套过深（>$MAX_MACRO_DEPTH）：$name")
            }
            // ⚠️ 2026-10-20 修：use 的定位要读 x/y（语义同普通元素的「相对区域中心的偏移」）。
            //   此前只读 dx/dy，"x":70 这类定位被静默丢弃 ⇒ 宏部件全部堆到区域中心。
            val ndx = dx + optF(o, "dx", 0f) + optF(o, "x", 0f)
            val ndy = dy + optF(o, "dy", 0f) + optF(o, "y", 0f)
            // 组级变换：rot/mirror 绕 use 定位点（use 所在 zone 中心 + x/y + dx/dy），
            // 传播给宏内每个元素；不支持嵌套变换（外层已带 rot/mirror 再带 → 拒绝）。
            val rot = optF(o, "rot", 0f).coerceIn(-360f, 360f)
            val mirror = o.optBoolean("mirror", false)
            val hasTransform = rot != 0f || mirror
            if (hasTransform && inGroup) {
                throw IllegalArgumentException("use 的 rot/mirror 不支持嵌套（外层 use 已带变换）")
            }
            val zoneName = o.optString("zone", "full").ifBlank { "full" }
            val useZone = ZONES[zoneName]
                ?: throw IllegalArgumentException("未知区域 $zoneName（可选：${ZONES.keys.joinToString("/")}）")
            val pivX = useZone[0] + useZone[2] / 2f + ndx
            val pivY = useZone[1] + useZone[3] / 2f + ndy
            // 宏参数作用域：外层继承、本层 p 同名覆盖（内层优先）；p 值可为数字或字符串
            // （2026-10-30 v2.4：color/font/mask/blend 等枚举字段要字符串参数；数值字段仍按数字替换）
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
                    substParams(inner, merged), depth + 1, macros, parts, out, anims, binds, ndx, ndy, inMacro = true,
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
        // ── repeat 程序化展开原语（2026-11-20 DSL 能力升级）──
        // 少量 DSL 生成密集阵列：n 次迭代 body 模板，每轮注入 p.i(0-based)/p.t(0..1)/
        // p.ang(度)/p.x/p.y(相对定位点的偏移)，body 里写 "x":"p.x" 等即用。
        // v4 实验（2026-12-04，仅 Lab 单端）：每轮另注入 p.r(0..1)/p.r360(0..360) 实例级
        // 确定性伪随机——展开期替换为具体数值，**零 expr 预算消耗**；逐星相位（"phase":"p.r360"）、
        // 逐星大小/透明度抖动（"r":"p.r*2" 走 expr 或直接 "r":"p.r"）不再吃 expr 墙。
        // 与 use 一样是展开期原语（自身不产生 El），复用 substParams + expand，
        // 因此 p.* 参数替换 / 动画 / bind / 变换传播全部现成可用。
        if (type == "repeat") {
            expandRepeat(o, depth, macros, parts, out, anims, binds, dx, dy, inMacro,
                gRot, gMirror, gPivX, gPivY, inGroup, pScope)
            return
        }
        // ── group 组原语（2026-12-04 v4 实验，仅 Lab 单端；docs/hud-dsl.md「v4 实验」节）──
        // 与 use/repeat 同属展开期原语（自身不产生 El）：children 展开为普通元素，
        // 组级 rot/mirror/scale/anim/window 注入到每个子元素的 grp*/win* 字段，
        // 渲染端用 canvas 变换包裹（drawEl 主路径零改动）。
        // 子元素坐标相对组定位点（zone 中心 + x/y）；不占宏深度预算（组不递归——嵌套显式拒绝）。
        if (type == "group") {
            expandGroup(o, depth, macros, parts, out, anims, binds, dx, dy, inMacro,
                gRot, gMirror, gPivX, gPivY, inGroup, pScope)
            return
        }
        if (type !in KNOWN_TYPES) throw IllegalArgumentException("未知元素类型 $type")
        out.add(parseEl(o, type, macros, anims, binds, dx, dy, inMacro, gRot, gMirror, gPivX, gPivY))
    }

    /**
     * repeat 展开（与 [expand] 同源，2026-11-20）。
     * 模式：
     * - ring（默认）：绕 x/y 定位点，r 半径、from/to 角度（度）、n 个均分点；
     * - line：从 x/y 到 x2/y2 线性均分 n 个点；
     * - grid：cols 列 × 自动行数，dx/dy 步长。
     * 每轮作用域：p.i / p.t / p.ang / p.x / p.y / p.col / p.row（数值字符串，可直接进 x/y 或 expr）；
     * v4 实验（仅 Lab）：p.r(0..1) / p.r360(0..360) 实例级确定性伪随机（按实例索引播种，
     * StrictMath 保证跨平台一致；展开期替换成具体数值，不消耗 expr 预算）。
     * p.r/p.r360 不遮蔽外层同名宏参数（use 显式传参=关闭随机）；i/t/x/y 维持既有实例优先语义。
     * 迭代内 body 走 [expand]（depth+1）⇒ repeat 嵌套受 MAX_MACRO_DEPTH 护栏；
     * n≤MAX_REPEAT_N、body≤MAX_REPEAT_BODY、展开总数仍受 MAX_ELEMENTS 兜底。
     */
    private fun expandRepeat(
        o: JSONObject, depth: Int, macros: Map<String, JSONArray>, parts: Map<String, JSONArray>,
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
        // 定位点：x/y 相对 zone 中心（语义同普通元素），作为本轮偏移基准累加进 dx/dy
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
        // 预扫描 body：①校验 p.* 引用名（错误消息即说明书）；②body 只接受普通图元，
        // 不接受展开期原语 repeat/use——2026-11-20 修：仅靠入口 depth>=MAX_MACRO_DEPTH
        // 拦不住「body 内再套 repeat」（内层拿到 depth=1 < 2），必须显式拒绝。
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
                    px = radius * cosDeg(ang)
                    py = radius * sinDeg(ang)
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
            // v4 实验（仅 Lab 单端）：实例级确定性伪随机（展开期替换 → 零 expr 预算）。
            // ⚠️ putIfAbsent：不遮蔽外层同名宏参数——use 显式传 p.r 可按需关闭随机（参数化覆盖），
            // 且既有「宏参数 p.r 当半径」的场景零破坏（i/t/x/y/ang/col/row 维持既有实例优先语义）。
            // StrictMath 保证跨 JVM/跨实现一致——同一份 JSON 在任何解析器展开出同一组数值，
            // 这是将来写进 spec 的前提。
            scope.putIfAbsent("r", fmtParamNum(paramRand(i, 0).toDouble()))
            scope.putIfAbsent("r360", fmtParamNum((paramRand(i, 1) * 360.0).coerceAtMost(359.999)))
            // ⚠️ dx/dy 只传 repeat 自身定位点（bx/by），不再累加 px/py——
            // body 必须显式写 "x":"p.x","y":"p.y"，substParams 已把阵列偏移注入 x/y；
            // 若此处再累加会造成偏移加两次（光圈半径翻倍）。
            for (j in 0 until body.length()) {
                val elem = body.optJSONObject(j)!!
                expand(substParams(elem, scope), depth + 1, macros, parts, out, anims, binds,
                    bx, by, inMacro = true, gRot, gMirror, gPivX, gPivY, inGroup, scope)
            }
        }
    }

    private fun cosDeg(deg: Float): Float = Math.cos(Math.toRadians(deg.toDouble())).toFloat()
    private fun sinDeg(deg: Float): Float = Math.sin(Math.toRadians(deg.toDouble())).toFloat()

    /**
     * repeat 实例级确定性伪随机（2026-12-04 v4 实验，仅 Lab 单端）：按实例索引播种的
     * sin-hash（glsl 经典套路），返回 [0,1)。StrictMath 保证跨平台一致——同一索引在任何
     * JVM 上展开出同一数值，两个 salt 得到相互独立的第二路随机（p.r / p.r360）。
     */
    private fun paramRand(i: Int, salt: Int): Float {
        val x = StrictMath.sin((i + 1) * 12.9898 + salt * 78.233) * 43758.5453
        return (x - StrictMath.floor(x)).toFloat().coerceIn(0f, 0.999999f)
    }

    /**
     * group 组展开（2026-12-04 v4 实验，仅 Lab 单端；docs/hud-dsl.md「v4 实验」节）。
     * 语义：children 里的元素坐标相对**组定位点**（zone 中心 + x/y）；
     * 组级 rot/mirror/scale（静态，canvas 变换）与 anim（白名单五类）注入到每个子元素，
     * 渲染端统一包裹；组级 window 作为子元素缺省时间窗（子元素自带 window 优先）。
     * 约束：不嵌套 group（组是最小编排单位）；rot/mirror 不与外层 use 变换叠加；
     * group 不占宏深度预算（children 与 group 同深度展开，宏在组内照常可用）。
     */
    private fun expandGroup(
        o: JSONObject, depth: Int, macros: Map<String, JSONArray>, parts: Map<String, JSONArray>,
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
        // 组级 rot/mirror 与 use 变换同走 canvas rotate/mirror 通道；嵌套变换拒绝（同 use 规则）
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
            ?: throw IllegalArgumentException("未知区域 $zoneName（可选：${ZONES.keys.joinToString("/")}）")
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
            // 子元素与 group 同深度展开：group 不递归（嵌套已显式拒绝），不消耗宏深度
            expand(substParams(child, pScope), depth, macros, parts, out, anims, binds, gx, gy, inMacro,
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

    /**
     * group.anim 解析（2026-12-04 v4 实验，仅 Lab 单端）：白名单 spin/orbit/scale/fade/pulse
     * ——canvas 变换/整层透明度可对一组元素统一应用；fall/marquee/dashFlow/glow 是元素级语义
     * （循环位移裁剪、描边流光对一组元素不成立）→ 定向拒绝。单对象或数组（≤2，同元素级规则）；
     * ease 仅 linear（组级缓动留待 v4 定稿）。
     */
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
                throw IllegalArgumentException("group.anim[$i] 暂不支持 ease（组级缓动留待 v4 定稿；删掉 ease 字段）")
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

    /**
     * window 时间窗解析（2026-12-04 v4 实验，仅 Lab 单端）：[t0,t1] 秒数组，
     * 0 ≤ t0 < t1 ≤ 300（与 anim.delay/period 同量级）。返回 floatArrayOf(t0,t1)；无 window 字段 = null。
     */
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

    private fun parseEl(
        o: JSONObject,
        type: String,
        macros: Map<String, JSONArray>,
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
        // use 组级变换（无组变换时全 0/false：绘制端据此跳过 canvas 变换）
        el.useRot = gRot
        el.useMirror = gMirror
        el.pivX = gPivX
        el.pivY = gPivY
        // ── v2 属性表达式：值字符串以 "expr:" 开头 → 运行时每帧求值 ──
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
        val zone = ZONES[zoneName] ?: throw IllegalArgumentException("未知区域 $zoneName（可选：${ZONES.keys.joinToString("/")}）")
        el.zoneW = zone[2]
        el.zoneH = zone[3]
        // ── 坐标空间：中心原点（2026-10-21 翻转；勿改回「左上角绝对值」）──
        // x/y = 元素定位点相对「区域中心」的偏移：0,0 = 区域中心，+x 向右，+y 向下；
        // 缺省 x/y = 0（即区域中心）。旧语义是「相对区域左上角的绝对值」，实测两轮
        // 模型都按中心原点思维写坐标（把 x:0,y:0 当画布中心、四角装饰写 ±152/±236
        // 负数偏移）⇒ 照片被扔到左上角、负数偏移被 clampCoord 压糊在角上
        // （设备截图 + 会话日志实锤，2026-10-21）。翻成中心原点后，模型的自然写法
        // 即正确写法。宏内部件缺省 0 = use 定位点——2026-10-20「眼睛宏圆点堆到
        // 区域中心」的修复在此语义下自动保持（base 即定位点）。
        // zoneCx/zoneCy = base（区域中心 + use 累计偏移 dx/dy）；expr 运行时覆盖
        // x/y 时把结果当偏移加回 base（见 HudRenderer.applyExpr，双端同步）。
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
        // color（2026-10-30 方案 A）：token 名（ok/warn/danger/info/accent1..4）或 #RRGGBB；非法值解析期拒绝（message 回模型）
        if (o.has("color")) {
            el.color = HudInk.parse(o.optString("color").trim())
                ?: throw IllegalArgumentException(
                    "color 不合法：'${o.optString("color")}'（可用 ok/warn/danger/info/accent1..4 或 #RRGGBB；单绿眼镜上按亮度自动降级为明暗档）",
                )
        }
        // grad（2026-10-30 线性渐变）：{"from":端点色,"to":端点色,"angle":度}——端点色=墨档"0"-"3"|
        // token|#RRGGBB，解析期经 gradInk 定型为 ARGB 对（渲染端零解析）。存在即启用填充
        // （覆盖 fillInk 平涂，描边不变）；仅可填充类型，其余解析期拒绝（报错回模型）。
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
            // angle 归一化 0..360（540≡180 语义相同，静默归一比拒绝友好）
            el.gradAngle = optF(g.optDouble("angle", 90.0), 90f).let { ((it % 360f) + 360f) % 360f }
        }
        el.width = optF(o, "width", 1f).coerceIn(0.3f, 6f)
        el.opacity = optF(o, "opacity", 1f).coerceIn(0.05f, 1f)
        // glow 霓虹光晕半径 px（0=关；2026-11-19 与眼镜端 HudSceneParser.parseEl 同源同步）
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
                throw IllegalArgumentException("arc 需要 sweep（度）")
            }
            "polygon" ->
                // v2.1：pts（任意顶点串）与 sides（正多边形）二选一，都缺才拒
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
                if (d.isEmpty()) throw IllegalArgumentException("path 需要 d 字段")
                validatePath(d)
                el.pathData = d
                // d 为以元素 x,y 为原点的局部坐标（2026-10-21 随中心原点翻转：
                // 旧语义 pathDx=zone 左上角、d 被当画布绝对值，模型按「局部原点」
                // 写 d 全部跑偏——笑脸/爱心全糊在画布角上）
                el.pathDx = el.x
                el.pathDy = el.y
            }
            "ruler" -> if (el.w <= 0f && !exprs.containsKey("w")) throw IllegalArgumentException("ruler 需要 w（总宽 px）")
            "ping" -> if (el.r <= 0f && !exprs.containsKey("r")) throw IllegalArgumentException("ping 需要 r（最大扩散半径）")
            "text" -> {
                // \r\n / \r 归一为 \n（模型可能写转义符或真换行）；trim 只去首尾
                val c = o.optString("content").replace("\r\n", "\n").replace("\r", "\n").trim()
                if (c.isEmpty() && !o.has("bind")) {
                    throw IllegalArgumentException("text 需要 content 或 bind（必有其一）")
                }
                el.text = c.ifEmpty { null }
                el.size = optF(o, "size", 24f).coerceIn(8f, 48f)
                // y 缺省 = 区域中心 + size/3（x,y 语义 = 文本基线锚点）
                if (!hasY) el.y = clampCoord(el.zoneCy + el.size / 3f)
                val al = o.optString("align", "left")
                if (al != "left" && al != "center") {
                    throw IllegalArgumentException("align 只支持 left/center")
                }
                el.align = al
                // v2 dir:"down" 纵排：逐字符下排（步进 size*1.2），x,y = 首字符锚点，align 控横向
                val dir = o.optString("dir", "right")
                if (dir != "right" && dir != "down") {
                    throw IllegalArgumentException("dir 只支持 right/down（down = 逐字符纵排）")
                }
                el.dirDown = dir == "down"
                // 弧排（2026-10-30）：arcR≠0 沿圆弧逐字符排布（表盘环形刻度字/弧排标语）；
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
                // 空心字（2026-10-30）：描边填充，描边宽随字号（size/14）
                el.hollow = o.optBoolean("hollow", false)
                // 字体样式（2026-10-30 v2.4）：只做样式不做族名；2026-10-30 起支持自定义字体引用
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
                // content 插值（2026-10-30 v2.4 字符串域 expr）：{expr:算式} 每帧求值拼接成文本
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
                // marquee（2026-10-30 v2.3）：hasAnimType 先行判定——anim 正式校验在 parseAnims
                // （晚于本分支），而多行互斥 / 字符上限放宽必须在这里就知道有没有 marquee
                val mq = hasAnimType(o, "marquee")
                if (mq && el.dirDown) {
                    throw IllegalArgumentException("marquee 不支持 dir:down（水平滚动与逐字符纵排冲突；去掉 dir）")
                }
                // mw 裁剪窗口宽：仅 marquee 消费；非 marquee 带 mw = 笔误，解析期拒绝
                // （与 content/size 白名单同精神：字段给了没人用就是模型写错了）
                if (o.has("mw")) {
                    if (!mq) throw IllegalArgumentException("mw 仅 marquee 动画消费（text 裁剪窗口宽；需 anim:{type:marquee}）")
                    el.mw = optF(o, "mw", 0f).coerceIn(40f, SCREEN_W.toFloat())
                }
                // P1-1 多行：content 支持 \n 显式换行（≤4 行，每行 ≤20 字符；中文可用——
                // 绿屏美学从「ASCII 短词」扩为「短句」，渲染走系统 Paint，字形以眼镜端字体为准）。
                // 只做显式换行：自动 wrap 依赖 measureText，跨设备有 1 字级差异，双端不一致。
                if (c.isNotEmpty()) {
                    if (hasTpl) {
                        // 插值源按原文计长（求值结果运行期再截 20，与 bind.format 同规则）；插值单行
                        if (c.length > MAX_TPL_CHARS) {
                            throw IllegalArgumentException(
                                "含插值的 content 过长（${c.length} > $MAX_TPL_CHARS；按原文计长，算式源码另限 48）",
                            )
                        }
                        if (c.contains('\n')) throw IllegalArgumentException("content 插值不支持 \\n 换行（插值文本单行）")
                    } else {
                        val lines = c.split('\n')
                        if (lines.size > MAX_TEXT_LINES) {
                            throw IllegalArgumentException(
                                "text.content 行数过多（${lines.size} > $MAX_TEXT_LINES；用 \\n 换行，最多 $MAX_TEXT_LINES 行）",
                            )
                        }
                        if (el.dirDown && lines.size > 1) {
                            throw IllegalArgumentException("dir:down 纵排不支持 \\n 多行（纵排本身逐字符下排）")
                        }
                        if (mq && lines.size > 1) {
                            throw IllegalArgumentException("marquee 不支持 \\n 多行（窗口单行滚动；多行拆成多个 text 元素）")
                        }
                        // marquee 单行上限放宽到 60（跑马灯意义就是长文本滚动；非 marquee 仍 20）
                        val cap = if (mq) MAX_MARQUEE_CHARS else MAX_TEXT_CHARS
                        lines.forEachIndexed { i, ln ->
                            if (ln.length > cap) {
                                throw IllegalArgumentException(
                                    "text.content 第 ${i + 1} 行过长（${ln.length} > $cap${if (mq) "，marquee 上限 $MAX_MARQUEE_CHARS" else "，绿屏一行约 20 字"}）",
                                )
                            }
                        }
                    }
                }
            }
            "image" -> {
                // hud_image 登记的图片资源：w/h = 显示目标框（必填，contain 等比适配居中）
                // frames 帧序列（2026-10-30；与眼镜端 parseEl 同步）：有 frames 时 id 可省
                val id = o.optString("id").trim()
                if (id.isEmpty() && o.optJSONArray("frames") == null) {
                    throw IllegalArgumentException("image 需要 id（先调 hud_image 登记图片，用返回的 id）或 frames（2–4 帧序列）")
                }
                if (id.isNotEmpty()) el.imageId = id
                el.w = optF(o, "w", 0f)
                el.h = optF(o, "h", 0f)
                if ((el.w <= 0f && !exprs.containsKey("w")) || (el.h <= 0f && !exprs.containsKey("h"))) {
                    throw IllegalArgumentException("image 需要 w/h（显示尺寸 px）")
                }
                el.w = el.w.coerceIn(8f, SCREEN_W.toFloat())
                el.h = el.h.coerceIn(8f, SCREEN_H.toFloat())
                // P1-3 蒙版/混合（仅 image；白名单外值解析期拒绝，与 RokidLink 同步）
                // 2026-10-30 v2.4：mask 加 round（圆角矩形，圆角取元素 radius，缺省 min(w,h)/8）；
                // blend 加 add（加色叠印）/ multiply（乘算压暗）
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
                // rot 自转（2026-10-30）：绕框中心旋转，mask/blend 随转；数值属性可配 expr/宏参数
                el.imgRot = optF(o, "rot", 0f).coerceIn(-360f, 360f)
                // 帧序列（2026-10-30）：2–4 个已登记 id，按 frameMs 循环换帧（眼镜端 4 槽缓存刚好装下）
                if (o.has("frames") && o.optJSONArray("frames") == null) {
                    throw IllegalArgumentException("frames 必须是 id 字符串数组（2–4 个）")
                }
                o.optJSONArray("frames")?.let { arr ->
                    if (arr.length() < 2 || arr.length() > 4) {
                        throw IllegalArgumentException("frames 需 2–4 个帧 id（当前 ${arr.length()} 个；单帧请直接用 id）")
                    }
                    if (o.optString("id").trim().isNotEmpty()) {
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
            }
            "video" -> {
                // 透明视频元素（2026-11-25）：id = hud_video 登记的视频资源。
                // 眼镜端用独立 WebView 浮层播放（Chromium 原生支持 VP9 alpha；
                // MediaPlayer/SurfaceView 会丢 alpha 变黑底方块）。
                // x,y = 框中心相对区域中心的偏移（与 image 同语义，anchor 默认 center）。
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
                // loop 缺省 true：桌宠 idle/busy 要循环；click/done/failed 显式写 false 播一轮
                el.videoLoop = if (o.has("loop")) o.optBoolean("loop", true) else true
                el.videoSpeed = optF(o, "speed", 1f).coerceIn(0.25f, 4f)
                // mask/blend 与 image 同语义（圆角裁剪、屏幕叠印）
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
                // 2026-10-21 修：旧实现拿 el.x 当「距屏幕上边距」、el.r 当臂长，
                // 文档字段 len/inset 根本没解析 ⇒ 模型按速查表写 len:16 实画臂长 0，
                // 角标凭空消失（截图实锤：四角什么都没有）。
                if (o.has("len")) el.r = clampCoord(optF(o, "len", el.r))
                val bw = if (el.w > 0f) el.w else zone[2].toFloat()
                val bh = if (el.h > 0f) el.h else zone[3].toFloat()
                val ins = optF(o, "inset", 0f).coerceAtLeast(0f)
                el.w = (bw - 2f * ins).coerceAtLeast(2f * el.r + 2f)
                el.h = (bh - 2f * ins).coerceAtLeast(2f * el.r + 2f)
            }
            "line" -> Unit
            else -> Unit
        }
        // anchor：box 元素（image/rect/brackets/ruler）定位语义。默认 center：x,y = 框中心
        // （2026-10-21 起为唯一默认，见上方坐标空间说明；历史「左上角」行为加
        // anchor:"topleft" opt-out）。与眼镜端 HudOverlayController.parseEl 同源同步。
        val anchor = o.optString("anchor", "center")
        if (anchor != "topleft" && anchor != "center") {
            throw IllegalArgumentException("anchor 只支持 topleft/center（默认 center）")
        }
        if (type !in BOX_TYPES) {
            if (o.has("anchor")) {
                throw IllegalArgumentException("anchor 仅 image/rect/brackets/ruler 支持（$type 的 x,y 语义固定，见速查表）")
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
            throw IllegalArgumentException("content/size/align/dir/hollow/mw/font 仅 text 元素支持（$type 没有）")
        }
        if (type != "circle" && (o.has("rx") || o.has("ry"))) {
            throw IllegalArgumentException("rx/ry 仅 circle 元素支持（椭圆；$type 没有）")
        }
        if (type != "polygon" && o.has("pts")) {
            throw IllegalArgumentException("pts 仅 polygon 元素支持（任意顶点串 \"x,y x,y ...\"；$type 没有）")
        }
        if (type != "rect" && o.has("radius")) {
            throw IllegalArgumentException("radius 仅 rect 元素支持（圆角；$type 没有）")
        }
        if (type != "image" && type != "video" && o.has("id")) {
            throw IllegalArgumentException("id 仅 image/video 元素支持（hud_image/hud_video 登记的资源引用；$type 没有）")
        }
        if (type != "image" && type != "video" && (o.has("mask") || o.has("blend"))) {
            throw IllegalArgumentException("mask/blend 仅 image 元素支持（蒙版与混合只对位图有意义；$type 没有）")
        }
        if (type == "image" && (o.has("stroke") || o.has("fillInk") || o.has("width") || o.has("dash"))) {
            throw IllegalArgumentException("image 不支持 stroke/fillInk/width/dash（墨线体系仅矢量元素）")
        }
        // bind 数据绑定：白名单 + as 映射 + 单场景上限（docs/hud-dsl.md「数据绑定」）
        o.optJSONObject("bind")?.let { bind ->
            val key = bind.optString("key").trim()
            if (key.isEmpty()) throw IllegalArgumentException("bind 缺 key 字段")
            val keyType = when {
                key in BIND_PERCENT_KEYS -> "percent"
                key in BIND_ENUM_KEYS -> "enum"
                key in BIND_NUMBER_KEYS -> "number"
                key in BIND_HEAD_KEYS -> "number"
                // ext.* 动态键（2026-10-27 P1-2）：归 number 语义（比例映射须显式 max）；
                // as=text 显示原值（displayText 有独立分支，数值/文本都行）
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
            if (asName !in KNOWN_BIND_AS) {
                throw IllegalArgumentException(
                    "bind.as 不支持：$asName（可选 sweep/count/enum/text/bar/progress/offset/spark）",
                )
            }
            val asTypeOk = when (asName) {
                "sweep" -> type == "arc"
                "count" -> type == "dot"
                "text" -> type == "text"
                "bar" -> type == "rect"
                "progress" -> type == "line"
                // spark：历史趋势折线，host=line（(x,y)-(x2,y2) bbox 为趋势区，折线继承 stroke/width/dash）
                "spark" -> type == "line"
                // offset：任意元素可位移（dot 眼芯/image 主视觉/text 标签/line 指针都合法）
                else -> true
            }
            if (!asTypeOk) {
                throw IllegalArgumentException(
                    "bind.as=$asName 不适用于 type=$type（sweep→arc / count→dot / text→text / " +
                        "bar→rect / progress→line / spark→line / enum→任意图形 / offset→任意图形）",
                )
            }
            val asKeyOk = when (asName) {
                // percent 恒 100 满量程；number/head 键量程各异须显式 max（2026-10-25 P1-2）
                "sweep", "count", "bar", "progress", "offset" -> keyType == "percent" || keyType == "number"
                // spark：窗口内自动 min/max 归一化，不需要 max（2026-10-27）
                "spark" -> keyType == "percent" || keyType == "number"
                "enum" -> keyType == "enum"
                else -> true // text：任意键
            }
            if (!asKeyOk) {
                throw IllegalArgumentException(
                    "bind.as=$asName 不能绑定 $keyType 类键 $key（sweep/count/bar/progress/offset/spark←percent 或 number、" +
                        "enum←enum、text←任意）",
                )
            }
            el.bindKey = key
            el.bindAs = asName
            binds[0]++
            if (binds[0] > MAX_BIND_ELEMENTS) {
                throw IllegalArgumentException("bind 元素过多（>$MAX_BIND_ELEMENTS）")
            }
            // max 满量程（2026-10-25 P1-2：gps_speed/gps_bearing/steps 等 number 键量程各异）：
            //  - percent 键恒 100：显式 max 拒绝（冗余，且误导模型以为可调）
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
                // optString 而非 optDouble：org.json 两实现对数字的 optDouble 强转语义有差异，
                // 统一走 toString+toFloatOrNull（数字/数字串都吃，对象/数组/非法串 → 定向报错）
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
            // format 显示模板（2026-10-26）：仅 as=text 支持；"{v}" = displayText 结果占位符。
            // 必须含 {v}（否则就是静态文本，误导模型以为数据在变）；其余花括号拒绝（防转义歧义）。
            // 渲染端替换后超 MAX_TEXT_CHARS 再截（运行时长度解析期不可知；双端同步）。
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
            // fadeMs 淡出（2026-10-29 歌词逐字数据流配套；双端同步）：键值变化后元素线性淡出。
            // 透明度 = 1 - (now - 键值变化锚点)/fadeMs（锚点 = 数据到达时刻，渲染端记账）；
            // 缺省 0 = 不淡出。任意 bind 元素可用（不限于 as=text）。
            if (bind.has("fadeMs")) {
                val fade = bind.optString("fadeMs").trim().toFloatOrNull()
                    ?: throw IllegalArgumentException("bind.fadeMs 必须是数字（毫秒，如 fadeMs:4000）")
                if (fade < 100f || fade > 10000f) {
                    throw IllegalArgumentException("bind.fadeMs 须在 100..10000 毫秒（给了 $fade）")
                }
                el.bindFadeMs = fade
            }
            // offset 位移参数（2026-10-26；仅 as=offset；双端同步）：
            //  axis：主轴（key 绑定的轴），默认 x；key2：另一轴的数值键（可选，须≠key）；
            //  amp：满量程最大位移 px，|amp| 1..160，负值=反向（眼动主题可自选跟随/反相视差）。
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
                        throw IllegalArgumentException("bind.key2 与 key 相同（两轴须绑不同键，如 key:head_yaw + key2:head_pitch）")
                    }
                    if (k2 !in BIND_PERCENT_KEYS && k2 !in BIND_NUMBER_KEYS && k2 !in BIND_HEAD_KEYS && !isExtKey(k2)) {
                        throw IllegalArgumentException(
                            "bind.key2 须是数值键（percent/number/head/ext.*；给了 $k2）",
                        )
                    }
                    el.bindKey2 = k2
                }
            }
            if (asName == "count") {
                // dot 行容量：从 x 到区域右缘按 step 均分（钳 1..16）
                val right = zone[0] + dx + zone[2]
                el.maxDots = ((right - el.x) / el.step).toInt().coerceIn(1, 16)
            }
        }
        // as=bar 填充墨色（rect 比例条的填充色；轨道用 fillInk，填充用 barFill，默认亮绿 3）
        if (o.has("barFill")) {
            if (type != "rect" || el.bindAs != "bar") {
                throw IllegalArgumentException("barFill 仅 as=bar 的 rect 支持（比例填充条；$type/as=${el.bindAs} 没有）")
            }
            el.barFill = o.optInt("barFill", 3).coerceIn(0, 3)
        }
        // bindOn 条件显隐（与 bind as=enum 置暗互补，docs/hud-dsl.md）：
        //  - "enum键:值"：相等比较（link/ai_state/music）
        //  - "数值键:比较符值"（如 timer:<300）：阈值比较（percent/number 键，2026-10-25 P0-1）
        // 解析走 HudBind.parseCond（与主题联动规则同一语义源）；拆成 key/op/值，渲染端零解析。
        o.optString("bindOn").trim().takeIf { it.isNotEmpty() }?.let { bo ->
            val c = HudBind.parseCond(bo)
            el.bindOn = bo
            el.bindOnKey = c.key
            el.bindOnOp = c.op
            el.bindOnCmp = c.cmp
            el.bindOnVal = c.valStr
        }
        // 组合动画：单对象或数组（≤2，按实例计数进护栏）
        el.anims = parseAnims(o, type, el.dashOn, el.dashOff)
        anims[0] += el.anims.size
        if (type == "ping") anims[0]++ // ping 本身是逐帧动画
        // window 时间窗（2026-12-04 v4 实验，仅 Lab 单端）：仅 [t0,t1) 播放区间内绘制
        parseWindowArr(o, "元素")?.let { el.winStart = it[0]; el.winEnd = it[1] }
        return el
    }

    /**
     * content 插值解析（2026-10-30 v2.4）：把 "FPS {expr:floor(t*10)%60}" 拆成
     * 字面量段 lits（n+1 个）+ 表达式段 tplNodes（n 个），写入 el。
     * 解析期编译（语法错立即回模型），渲染端每帧只做 eval + 拼接（零解析开销）。
     * ⚠️ 与 RokidLink HudSceneParser.parseTpl 同源同步。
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

    /**
     * o 的 anim（对象/数组）里是否含指定 type（解析早期判定用）。
     * anim 的正式校验在 parseAnims（晚于 text 分支），而 marquee 的多行互斥 /
     * 字符上限放宽必须先行判定——只看 type 不做参数校验，非法参数交给 parseAnims 报。
     * ⚠️ 与 RokidLink HudSceneParser.hasAnimType 同源同步。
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
     * anim 解析：单对象或数组（≤2 组合动画，同元素类型不可重复）。
     * amp/phase/speed 等数值越界一律钳制（对模型宽容，省一轮重试）；结构性错误（未知类型、
     * 组合超限、适用元素不符、缺失前提）直接拒绝。
     */
    private fun parseAnims(o: JSONObject, type: String, dashOn: Float, dashOff: Float): List<Anim> {
        val raw = o.opt("anim") ?: return emptyList()
        val items: List<JSONObject> = when (raw) {
            is JSONObject -> listOf(raw)
            is JSONArray -> (0 until raw.length()).map {
                raw.optJSONObject(it) ?: throw IllegalArgumentException("anim[$it] 不是对象")
            }
            else -> throw IllegalArgumentException("anim 必须是对象或数组")
        }
        if (items.size > 2) throw IllegalArgumentException("组合动画最多 2 个（${items.size} 个）")
        val out = ArrayList<Anim>(items.size)
        for ((i, a) in items.withIndex()) {
            val at = a.optString("type")
            if (at !in KNOWN_ANIMS) {
                // 可选清单必须与 KNOWN_ANIMS 逐字对齐（2026-10-25 修：旧文案漏了 fall，
                // 模型拼错时会以为 fall 不合法而主动回避它——错误消息是模型的说明书）
                throw IllegalArgumentException(
                    "anim[$i] 未知动画 $at（可选：spin/orbit/pulse/fade/scale/glow/dashFlow/fall/marquee/sway）",
                )
            }
            // v4.1：sway 是唯一允许多实例的动画（逐实例求和；dx/dy 异周期叠李萨如轨迹）。
            // 与 glass-theme HudEngine.parseAnims / tools/validate.py 同规则。
            if (at != "sway" && out.any { it.type == at }) {
                throw IllegalArgumentException("同元素动画类型重复：$at")
            }
            if (at == "scale" && type !in SCALE_TYPES) {
                throw IllegalArgumentException("scale 仅适用于 circle/rect/dot/polygon（$type 没有）")
            }
            if (at == "orbit" && type == "image") {
                throw IllegalArgumentException("orbit 不适用于 image（orbit 会以圆点替代元素本体）")
            }
            if (at == "glow" && type == "ping") {
                throw IllegalArgumentException("ping 自带扩散脉冲，不支持 glow")
            }
            if (at == "marquee" && type != "text") {
                throw IllegalArgumentException("marquee 仅适用于 text（水平循环滚动；$type 没有）")
            }
            // marquee 与 fall 互斥：一个 x 向滚动一个 y 向循环，并存时裁剪窗随 fall 平移出屏
            if (at == "marquee" && out.any { it.type == "fall" }) {
                throw IllegalArgumentException("marquee 与 fall 不共存（滚动与垂直循环位移冲突）")
            }
            if (at == "fall" && out.any { it.type == "marquee" }) {
                throw IllegalArgumentException("fall 与 marquee 不共存（垂直循环与水平滚动冲突）")
            }
            if (at == "dashFlow") {
                if (dashOn <= 0f || dashOff <= 0f) {
                    throw IllegalArgumentException("dashFlow 需要元素带 dash:[on,off]")
                }
                if (type in NO_DASHFLOW_TYPES) {
                    throw IllegalArgumentException("dashFlow 不适用于 $type（需描边图形）")
                }
            }
            // ease 缓动（2026-10-30）：流动动画一律拒绝（循环点速度断裂）；spin/orbit 须 once
            val easeVal = a.optString("ease", "linear").ifBlank { "linear" }
            if (easeVal !in KNOWN_EASE) {
                throw IllegalArgumentException(
                    "anim[$i] 未知缓动 $easeVal（可选：linear/in/out/inout/back；linear=默认匀速/正弦）",
                )
            }
            if (easeVal != "linear") {
                if (at in FLOW_ANIMS) {
                    throw IllegalArgumentException(
                        "anim[$i] ease 不适用于 $at（流动动画加缓动会在循环点产生速度断裂）",
                    )
                }
                if ((at == "spin" || at == "orbit") && !a.optBoolean("once", false)) {
                    throw IllegalArgumentException(
                        "anim[$i] spin/orbit 的 ease 需配合 once:true（无限循环加缓动会在循环点断裂；一次性入场请加 once）",
                    )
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
                    // fall/marquee：匀速循环位移，speed = px/s 钳 [10,300]
                    speed = if (at == "fall" || at == "marquee") optF(a, "speed", 60f).coerceIn(10f, 300f)
                    else optF(a, "speed", 30f).coerceIn(1f, 300f),
            // 时间编排（2026-10-26）：delay 起始延迟秒（延迟期内元素停在首帧态）；
            // once=true 只播一个周期后冻结在终态（渲染端把有效时间钳到 period）
            delay = optF(a, "delay", 0f).coerceIn(0f, 300f),
            once = a.optBoolean("once", false),
            ease = easeVal,
            // loop 循环次数（2026-12-04 v4 实验，仅 Lab 单端）：0=无限（缺省）；N=播 N 周期后冻结
            loop = run {
                val lp = a.optInt("loop", 0)
                if (lp < 0 || lp > 60) {
                    throw IllegalArgumentException("anim[$i].loop 须 0..60（0=无限循环；N=播 N 周期后冻结；给了 $lp）")
                }
                if (lp > 0 && a.optBoolean("once", false)) {
                    throw IllegalArgumentException("anim[$i] loop 与 once 二选一（loop:1 等价 once:true）")
                }
                lp
            },
            // dir 位移方向（2026-12-04 v4 实验，仅 Lab 单端）：仅 fall 消费——0=向右/90=向下
            // （缺省=历史行为）/180=向左/270=向上；其他动画类型写了不读（解析宽容，缺省 90 无副作用）
            dir = if (at == "fall") optF(a, "dir", 90f).coerceIn(0f, 360f) else 90f,
            // sway dx/dy（2026-12-04 v4.1 与 glass-theme 同步）：振幅 px，clampCoord 防01出 zone
            dx = if (at == "sway") clampCoord(optF(a, "dx", 0f)) else 0f,
            dy = if (at == "sway") clampCoord(optF(a, "dy", 0f)) else 0f,
        ),
        )
        // 全 0 振幅 = 无位移无意义，解析期拒绝（与 validate/glass-theme 对齐）
        if (at == "sway" && out.last().dx == 0f && out.last().dy == 0f) {
            throw IllegalArgumentException(
                "anim[${out.size - 1}] sway.dx/dy 至少一个非 0（全 0 = 无位移，无意义）",
            )
        }
        }
        return out
    }

    // ── v2 宏实例参数（解析期静态替换；与 RokidLink HudSceneParser 同步）──

    /**
     * 宏参数静态替换：把元素 JSON 属性里 "p.名字"/"p.名字|缺省" 替换为实际值（2026-10-30 v2.4 起
     * 数值与字符串都支持：color/font/mask/blend 及 grad.from/to 可传 token/枚举字符串）。
     * 返回副本 —— 宏定义被多个 use 共享，绝不能原地改；替换后与普通元素无异。
     * expr 字符串内做 "p.名字" 子串替换（"expr:(t*p.v0)%h" → "expr:(t*60)%h"）；
     * 递归覆盖 anim（对象/数组）、dash 数组与 grad 对象；其余结构字段出现 p.* 一律拒绝。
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
                        throw IllegalArgumentException(
                            "宏参数不支持属性 $key（expr 仅支持数值属性）",
                        )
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
                    // grad.from/to 是端点色字符串，可宏参数化（"from":"p.c"）
                    out.put(key, substParams(v, scope))
                }
                key == "children" && v is JSONArray -> {
                    // v4 group（Lab 单端）：组内子元素同样吃宏参数替换（宏体里的 group 可参数化）
                    val arr = JSONArray()
                    for (i in 0 until v.length()) {
                        val item = v.optJSONObject(i) ?: throw IllegalArgumentException("children[$i] 不是对象")
                        arr.put(substParams(item, scope))
                    }
                    out.put(key, arr)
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

    /** 解析 "p.名字" / "p.名字|缺省" → 字符串；未提供且无缺省 → 报错并列出名字（回模型自修正） */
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

    /** Double → 紧凑数字字面量（整数不带小数点；避免科学计数法进表达式） */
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

    /** 宏定义静态扫描：校验 p.* 参数名格式 + 每宏引用处数 ≤ 上限（含 anim/dash 内层） */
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
                } else if (key == "children" && v is JSONArray) {
                    // v4 group（Lab 单端）：组内子元素的 p.* 引用同样计数与校验
                    for (i in 0 until v.length()) walk(v.optJSONObject(i) ?: throw IllegalArgumentException("children[$i] 不是对象"))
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
        // 参数不全的 d（如 "M 0 0 L 50"）渲染期会数组越界，解析期直接拒绝（与眼镜端 HudSceneParser 规则一致）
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
            // v2.1 A rx ry rot large-arc sweep x y：两个布尔标志严格 0/1（写错会静默画出错误弧形，早拒）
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
     * v2.1 polygon.pts 解析（2026-10-30）："x,y x,y ..." → FloatArray（x/y 交替）。
     * ≥3 且 ≤[MAX_PTS] 个顶点；坐标是相对元素 x,y 的局部偏移，不做钳制（与 path.d 一致，
     * JSON 总量护栏兜底）。格式错误逐顶点报位次，模型可自我修正。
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
        optF(o.optDouble(key, def.toDouble()), def)

    private fun optF(v: Double?, def: Float): Float =
        (v ?: def.toDouble()).toFloat()

    private fun clampF(v: Double, min: Double, max: Double): Float =
        v.coerceIn(min, max).toFloat()

    private fun clampCoord(v: Float): Float = v.coerceIn(-50f, 690f)

    /**
     * x 轴坐标钳制（2026-10-30 对齐修复：文档护栏表「[-50,530]×[-50,690]」与 expr 求值钳制
     * （x/x2 ∈ [-50,530]）早已写明 x 上限 530，静态 x 此前却沿用 clampCoord 放宽到 690——
     * 两处不一致。现统一：x/x2 ∈ [-50,530]（= full 区域中心 ±290 偏移的物理屏界），y/y2/
     * 半径/宽高仍 [-50,690]。⚠️ 与 RokidLink HudOverlayController 同源双副本，改必须两端同步。
     */
    private fun clampX(v: Float): Float = v.coerceIn(-50f, 530f)
}

/**
 * as=spark 历史环形缓冲（2026-10-27；双端同源——手机 HudRenderer 与 RokidLink HudView 各持一份，
 * 行为必须逐字节一致：时间采样节流 + 环形覆盖 + 缺数据记 NaN 缺口）。
 *
 * 设计要点：
 *  - 时间采样而非值变化采样：每 [INTERVAL_MS] 采一次当前值，值不变画平线（趋势语义正确），
 *    也避免「电池一小时不变 ⇒ 缓冲全空」的尴尬；
 *  - 首帧立即采样（lastSampleMs=MIN_VALUE），趋势从场景应用即开始累积；
 *  - 缺数据（numeric=null）记 [Float.NaN]，绘制时断线跳过，恢复后续上；
 *  - 纯 Kotlin 零依赖：可 JVM 单测，也是双端能逐字节同源的原因。
 */
class SparkBuf {
    private val vals = FloatArray(POINTS) { Float.NaN }
    private var head = -1
    private var count = 0
    private var lastSampleMs = Long.MIN_VALUE

    /** 到采样点就记一笔（未到 [INTERVAL_MS] 节流跳过）；v=null = 缺数据记 NaN 缺口 */
    fun sample(nowMs: Long, v: Double?) {
        if (lastSampleMs != Long.MIN_VALUE && nowMs - lastSampleMs < INTERVAL_MS) return
        lastSampleMs = nowMs
        head = (head + 1) % POINTS
        vals[head] = v?.toFloat() ?: Float.NaN
        if (count < POINTS) count++
    }

    /** 有效样本数（含 NaN 缺口在内的窗口长度） */
    fun size(): Int = count

    /** 按旧→新顺序遍历窗口；i = 窗口内序号 0..count-1，v = 值（可能 NaN=缺口） */
    fun forEach(action: (i: Int, v: Float) -> Unit) {
        for (k in 0 until count) {
            val idx = (head - count + 1 + k + POINTS * 2) % POINTS
            action(k, vals[idx])
        }
    }

    companion object {
        /** 窗口点数：32 点 × 1s ≈ 半分钟趋势（更多点对 240px 宽无意义） */
        const val POINTS = 32
        const val INTERVAL_MS = 1000L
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
