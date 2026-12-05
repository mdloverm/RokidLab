package com.rokidlab.phone.ai.tools

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import com.rokidlab.phone.ai.NetGuard
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.HudDataHub
import com.rokidlab.phone.glasses.HudDsl
import com.rokidlab.phone.glasses.HudParts
import com.rokidlab.phone.glasses.HudRenderer
import com.rokidlab.phone.glasses.HudThemeStore
import com.rokidlab.phone.glasses.LinkProtocol
import com.rokidlab.phone.platform.ProotShell
import com.rokidlab.phone.store.ChatStateHolder
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * 生成式 HUD 工具（`glass_hud`）：对话里设计眼镜端悬浮 HUD。
 *
 * 三段式体验：
 *  - `preview`：解析 DSL → 离屏渲染 480x640 预览图 → 以图片气泡进对话流（ChatImageCache
 *    原生支持 file://，ChatBubble 可点击放大）；不下发眼镜。
 *  - `try` / `apply`：同一条 DSL 下发眼镜端（TOPIC_HUD_CTRL）：try = 60s 试戴自动收起，
 *    apply = 常驻直到 hide；下发同时也在对话里放一张预览图留档。
 *  - `hide`：收起眼镜端 HUD。
 *
 * 视觉闭环（2026-10-30 P0，docs/hud-dsl-framework.md 决策 3）：agent 不再盲画——
 * `preview` 显式传了新 scene 时自动渲染一帧挂给模型自查（构图/密度/墨色层次）；
 * `look` 动作可随时主动取当前设计的渲染帧（可传 t 指定时刻）。帧只在模型能看图时
 * 附上（不许空头承诺）；收尾轮与 look_at_view/capture_screen 同规则被摘除。
 * 动态帧条（2026-12-04）：场景有逐帧动画时自动升级为四相位 2×2 拼图——单帧看不到
 * 运动，轨迹打架/节奏错位/相位重叠只有多帧才能暴露；半分辨率合成，总尺寸不变。
 *
 * 实现要点（继承 show_image 的教训）：
 *  - 工具跑在 worker 线程（ToolGateway.call），渲染/落盘在此线程做；ChatStateHolder 是
 *    Compose 快照状态，写它必须切主线程。
 *  - 眼镜端结果必须如实回报（未连接/不支持/失败三态分开说），不许「说了没反应」。
 *  - DSL 解析失败把 [HudDsl] 抛出的 message 原文回给模型 —— 模型靠它自我修正重试。
 */
internal object GlassHudToolProvider : ToolProvider {
    private const val TAG = "GlassHudToolProvider"

    /**
     * 预览卡在对话流里的 caption（2026-10-30 本地化）：关闭预览时要认出它——
     * 合并进 AI 回复气泡的预览图，caption 只是占位文案，图没了它也没有存在意义
     * （见 [ChatStateHolder.dismissHudPreview]，两边必须同一份判据）。
     *
     * ⚠️ caption 会被**持久化进消息正文**，故判据不能写死某一种语言的字面量：
     * 统一走本函数取当前语言的资源，再与正文比较（见 [isPreviewCaption]）。
     */
    internal fun previewCaption(context: Context): String =
        context.getString(R.string.hud_preview_title)

    /**
     * 「这段正文是否只是预览卡的占位文案」——[ChatStateHolder.dismissHudPreview] 的唯一判据。
     *
     * 空正文同样算：预览卡不强制带 caption（图本身就是内容）。
     *
     * ⚠️ 必须按**全部语言形态**比较，不能只比当前语言：caption 随消息一起落盘，
     * 用户切过语言后旧消息里仍是创建时那种语言的文案。只比当前资源会让旧预览卡
     * 认不出来 —— 关闭时退化成「只摘图」，把 caption 文本留在气泡里。
     */
    internal fun isPreviewCaption(context: Context?, text: String): Boolean {
        if (text.isBlank()) return true
        // 历史消息：≤5.2 的 caption 是硬编码中文（当时不分语言），按数据原样认
        if (text in LEGACY_PREVIEW_CAPTIONS) return true
        val ctx = context ?: return false
        if (text == previewCaption(ctx)) return true
        return CAPTION_LOCALES.any { locale ->
            runCatching { captionIn(ctx, locale) == text }.getOrDefault(false)
        }
    }

    /**
     * 历史版本写入消息正文的 caption 原文（**数据格式常量，不是 UI 文案**）。
     *
     * ≤5.2 的 caption 是硬编码 "HUD 预览"，与当时的界面语言无关；这类旧消息切语言后
     * 任何本地资源都对不上，只能按原文识别。新增文案一律走 [previewCaption]，勿在此追加。
     */
    private val LEGACY_PREVIEW_CAPTIONS = listOf("HUD 预览")

    /**
     * App 打包的全部语言，与 `res/values*` 目录一一对应
     * （`values` = 中文默认，`values-en` = 英文）。**新增语言目录时同步补这里**，
     * 否则旧消息的 caption 会漏判。
     */
    private val CAPTION_LOCALES = listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH)

    /** 取指定语言下的 caption 文案（用于比对历史消息里另一种语言的落盘值）。 */
    private fun captionIn(context: Context, locale: Locale): String {
        val cfg = Configuration(context.resources.configuration)
        cfg.setLocale(locale)
        return context.createConfigurationContext(cfg).getString(R.string.hud_preview_title)
    }

    override val toolNames = setOf(
        "glass_hud", "hud_display", "hud_image", "hud_video", "pet_to_glasses", "pet_action",
    )

    /**
     * 面向模型的 DSL 速查（规范全文见 docs/hud-dsl.md）。要短：模型每轮都背着它。
     * 2026-10-20 新增主题动作 save/list/use（HUD 主题管理，AIUI 同款）。
     * 2026-10-21 v2：宏实例参数 + 属性表达式 expr: + fall 位移 + text dir 纵排。
     * 2026-10-24 反同构改版：用户实测「不管什么风格，出来的 HUD 都差不多」⇒
     *   根因在提示词层：注意力 95% 在语法、零视觉锚点（10-21 定稿「不给示例防趋同」的
     *   执行方式反而把产出拉向先验收均值）、bg 默认值被照抄、无反同构机制。
     *   解法（docs/hud-dsl.md 设计原则 4：风格策略只动 cheatsheet，不动协议）：
     *   创作契约前置 + 正交构图示例（只示范构图差异、明示禁止照抄）+ 默认套路黑名单。
     *   语法部分原样保留（模型写错会被解析器拒，不敢动）；原末尾「构图方法/风格」两行
     *   并入契约①③④，物理纪律并入契约⑤。
     * 2026-10-25 三连修（用户实测反馈）：
     *   ① 「让做很多动画还是做不了/不会组合」⇒ 契约⑤的克制被模型当成硬顶，新增【动画编排】段：
     *      预算明示（48 实例/256 元素/131072 字符护栏、手写建议 32000）+ 组合模式（每元素≤2）+ 编排三法
     *      （分组错峰/类型混搭/宏实例化）+ 明确「用户要求丰富时契约让位」；
     *   ② 「不主动找参考」⇒ 图片节增加主动参考工作流（search_web→fetch_webpage→hud_image）；
     *   ③ 「预览/保存跟设计有出入」⇒ 工具无状态（scene 每次重传、模型重新生成即漂移）⇒
     *      lastScene 记忆 + scene 省略自动沿用（见 [lastSceneJson]/[rememberScene]）。
     *   internal：HudCheatsheetTest 提取语法骨架验证可解析（改坏示例即测试红）。
     * 2026-10-25 skill 化改造（用户定调：DSL 做框架，设计规范做成可升级 skill，代码与规范各改各的）：
     *   创作契约/正交示例/动画编排/参考工作流四段整体搬进内置技能 hud-design
     *   （assets/skills/hud-design/SKILL.md，经 load_skill 按需加载，gitee 独立仓库可升级）；
     *   本速查只留与解析器同版本的最小语法集（版本强耦合，不能进独立仓库——上游 skill
     *   与 App 内解析器版本错配会写出被拒的 DSL），description 增加「创作前必须先
     *   load_skill(hud-design)」命令式纪律（模型跳过即退化，纪律是唯一防线）。
     *   契约四要素/示例可解析断言迁至 SKILL.md 文件（HudCheatsheetTest 同文件）。
     * 2026-10-25 P0-1 bindOn 数值阈值比较（能力扩展路线图第一项）：三段 "数值键:op:值"
     *   （</<=/>/>=/==/!=，键限 percent/number 白名单）；解析期拆 key/op/值，渲染端走
     *   HudBind.matchOn 纯函数（双端同源）；错误消息定向提示（数值键写两段→提示三段写法）。
     * 2026-10-25 P1-2 数据键扩展（路线图第二项）：+ music(enum) / gps_speed/gps_bearing/steps
     *   (number) 四键；比例映射(sweep/count/bar/progress)除数从硬编码 100 改为 El.bindMax
     *   （percent 恒 100、number 须显式 bind.max 2..999999，双端同步）；采集器按 HUD 活动
     *   窗口/绑定需求启停（HudDataHub.setCollectorDemand/touchHudActivity/hudHidden）。
     * 2026-10-26 as=offset 数据位移映射 + head_yaw/head_pitch 双键：IMU 眼动/视差主题
     *   （眼芯随头动）。⚠️ head 数据由眼镜端 SensorManager 本地注入 dataMap（HudOverlayController
     *   HeadTracker，按 needsHead 启停），不走手机回环；手机预览无此键 = 零位移静态。
     * 2026-10-27 P1-2 ext.* 动态数据键（插件数据生态入口）：bind.key 支持 "ext.名字"（后缀
     *   [a-z][a-z0-9_]{0,15}），值由 hud_display 新增 data 参数写入（短名自动加前缀，hub 存量
     *   上限 24），走 TOPIC_HUD_DATA 下行、眼镜 dataMap 通用承接（解析器两端同步放行）。
     *   语义归 number（比例映射须显式 max）；as=text 显示原值；bindOn 相等/阈值都支持。
     */
    internal const val DSL_CHEATSHEET = """HUD 场景 DSL（480x640 单绿屏，绿黑两色体系）。创作规范（契约/构图/动画编排/参考图）见技能 hud-design。

【语法（写错会被解析器拒绝并回传原因，修正后原样重试即可）】
顶层：{"v":1,"bg":{"scanline":0.08,"grid":48,"gridOpacity":0.1},"macros":{"宏名":[元素...]},"scene":[元素...]}。
zone 区域锚点（x,y 相对区域中心，缺省=区域中心）：top-center(图盒子224x133)/A(表盘左上)/B(表盘右上)/C(底部横带)/full(全屏,默认)。⚠️ 坐标空间＝中心原点：x,y 是元素定位点相对区域中心的偏移（full 画布中心=0,0；+x 向右，+y 向下；偏移可正可负，-150=中心左 150px），不是左上角绝对值——居中元素就写 x:0,y:0，不要换算成 240,320。定位规则所有元素一致：circle/dot/arc/polygon/ping=中心点；rect/image/brackets/ruler=框中心（极少数要左上角定位才加 "anchor":"topleft"）；line=(x,y)→(x2,y2) 两端；path 的 d 是以元素 x,y 为原点的局部坐标；text=基线锚点。
元素 type 与专属字段：circle(r 或 rx/ry 椭圆,斜视角轨道) | arc(r,start,sweep) | line(x2,y2) | rect(w,h,radius圆角,anchor) | dot(r) | polygon(r,sides 或 pts:"x,y x,y ..." 任意顶点3-16个——局部坐标以元素x,y为原点同path.d,与sides二选一,scale呼吸围绕定位点缩放) | path(d：以元素 x,y 为原点的局部坐标,支持MLHVQCZA,A=SVG椭圆弧7参 A rx ry rot large-arc sweep x y,rot任意角度) | use(use=宏名,dx,dy,rot=整组旋转度,mirror=整组水平镜像,绕use定位点,不支持嵌套变换) | brackets(w,h,len,inset：以 x,y 为中心的四角角标框，w/h 缺省=全屏，len=臂长px，inset=框内缩px) | ruler(w,step,major：x,y=刻度行中心) | ping(r,interval,扩散脉冲) | text(content,size(8-48px,默认24),align(left/center)；x,y=文本基线锚点，content或bind必有其一；content 支持 \n 显式换行(≤4行,每行≤20字符,中文可用,行距=size*1.2),dir:"down" 逐字符纵排(不支持\n),hollow:true 空心字(描边填充,描边宽=size/14随字号缩放),mw:marquee滚动窗口宽40-480px(仅marquee动画消费,缺省滚到区域右缘,配marquee时单行上限放宽到60字),font:"mono|bold|italic|bolditalic"字体样式 或 "font:名字"自定义字体(需先把 ttf 投放到双端 filesDir/hud_fonts/名字.ttf,未投放回退默认),arcR:弧排半径px(24-400,正=顶弧外凸/负=底弧内凹,逐字符沿弧排布+切向旋转,表盘环形刻度字/弧排标语,与dir:down/marquee/fall互斥,align忽略);content 可内联插值 {expr:算式}——如 "FPS {expr:floor(t*10)%60}",每帧求值拼进文本,≤4段/源文≤40字符/单行,不与 bind as=text、marquee 共存) | image(id,w,h,anchor,mask:"circle|round"蒙版——circle 直径=min(w,h)随呼吸缩放/round 圆角矩形(圆角=min(w,h)/8),blend:"screen|add|multiply"位图与下层叠印——screen黑区透线亮区加亮/add加色/multiply压暗,引用hud_image登记的图,rot:自转度-360..360(绕框中心,mask/blend随转),frames:["帧id",...]帧序列2-4帧循环(frameMs:每帧ms默认250钳60-5000,与id二选一,帧id须已登记;场景引用的不同图id总数≤4——共享4槽缓存)。 | repeat(程序化阵列展开——少量代码生成上百元素,画密集结构必用:mode="ring|line|grid",n=重复次数1-64,body=[重复的元素模板1-8个]。每轮自动注入 p.x/p.y(阵列点相对repeat定位点的偏移,body里写 "x":"p.x","y":"p.y" 落到阵列点)、p.i(0起索引)、p.t(0..1进度)、p.ang(ring角度)、p.col/p.row(grid),可直接进 x/y 或 "expr:...p.t" 表达式;v4 实验另有 p.r(0..1)/p.r360(0..360)实例级伪随机,展开期替换零 expr 预算——逐星相位 "phase":"p.r360"、逐星亮度 "r":"p.r",星空/雨滴不再吃 expr 墙,用法见下方④)。ring:x/y=圆心,r=半径,from/to=起止角度(默认0..360);line:x/y=起点,x2/y2=终点;grid:x/y=起点,cols=列数,dx/dy=步长。例:{"type":"repeat","mode":"ring","n":12,"x":0,"y":0,"r":60,"body":[{"type":"dot","x":"p.x","y":"p.y","r":1.5,"glow":2}]}=一圈12个光点。⚠️ body 必须显式写 x:"p.x",y:"p.y" 才落到阵列点(不写会全堆中心);body内不能再套repeat/use(深度护栏2);n×body元素数展开后仍受256总护栏。画电路节点环/走线阵列/网格/放射线用repeat,别手写几十个坐标。
图片主视觉（两步式）：用户给了图（或要搜索/生成图当 HUD 中心视觉）→ 先调 hud_image 传图片地址拿到 id（最多 4 张，新登记顶掉最旧）→ 再在 scene 里引用 {"type":"image","id":"<返回的id>","x":0,"y":0,"w","h"}：x,y=框中心相对画面中心的偏移，**居中就写 x:0,y:0**（full 区域中心就是 0,0，不是 240,320）；w/h 是显示框，图按 contain 居中适配；支持 spin/scale/glow/pulse/fade 与 use 组变换，不支持 orbit/dashFlow；眼镜端图未送达时画虚线占位框。构图：image 放视觉重心，矢量元素做周围装饰与数据绑定。图片地址按优先级：①用户在对话里发过的图 —— 该轮用户消息会附带给它一个 file:// 本地路径，直接传路径（手机端自己读文件，别让用户重传 base64）；②http/https URL；③base64（仅前两者都不可得时）。主动找参考的工作流见技能 hud-design 第 4 节。
数据绑定 bind：元素可加 {"bind":{"key":"数据键","as":"映射"}}，把实时数据映射到图形；as 可省略（arc→sweep、dot→count、text→text、其他→enum）。key 白名单：battery_glass/battery_phone(0-100，官方表盘已有电量，默认别用) | link(connected/disconnected) | ai_state(idle/busy) | music(playing/paused) | timer(剩余秒数) | calendar_next(距下一日程秒数) | unread(待读消息数) | gps_speed(km/h) | gps_bearing(度0-359,显示八方位N/NE/E/SE/S/SW/W/NW) | steps(今日步数) | head_yaw(转头角,右转=正,±90°,眼镜端IMU) | head_pitch(俯仰,低头=正与屏幕y同向,±90°,眼镜端IMU) | clock_h/clock_m/clock_s(时0-23/分0-59/秒0-59,本地时钟键不走数据通道,秒针arc配 sweep:"expr:v*6") | clock_hm(时:分"14:30",本地时钟) | date_short(月-日"10-30",本地时钟) | weekday(周几"周五",本地时钟) | music_pos(播放进度0-100,放歌时系统自动推,2s一档) | mouth(口型开合度0-100,AI语音播报时系统自动推~12Hz,无声=0闭嘴——数字人矢量嘴部:circle元素bind{"key":"mouth","as":"offset","max":100,"amp":1}+ry:"expr:1+v/12"随语音张合,用户要求做数字人形象/嘴动效果时用它) | tool_result(hud_display 工具写入的短文本) | ext.名字(动态数据键:小写字母开头,小写字母/数字/下划线≤16,如 ext.mood/ext.focus_min;值由 hud_display 的 data 参数写入{"短名":"值"},≤20字符,空串=清除;语义=数值或文本都行,写入方自定;推荐键名约定:ext.temp/ext.cond=天气温度℃/天况、ext.now_title/ext.now_artist=歌名/歌手——get_weather/get_now_playing 取数后经 data 写入,主题绑同名键即显示)。as=sweep(仅arc,值/满量程×360) / count(仅dot,光点数=值/满量程×容量) / bar(仅rect,比例填充条：填充宽=w×值/满量程,clip裁剪,填充墨色 barFill:0-3默认3,轨道用元素自身stroke/fillInk画) / progress(仅line,从(x,y)按值比例描绘到(x2,y2),静态轨道另画一条line) / enum(任意图形,on=connected/busy/playing=正常亮度+呼吸,off=0.3倍亮度无呼吸) / text(text内容替换：电量"87%"、ON/OFF、IDLE/BUSY、PLAY/PAUSE、MM:SS、日程"45m"/"1h05"、消息数、速度整数、八方位、步数、tool_result 原文；可加 "format":"{v} km/h" 显示模板——{v}=显示值（含"--"空态），仅 as=text，≤20字符，必须含{v}，除{v}外不允许花括号，如 {"key":"gps_speed","as":"text","format":"{v} km/h"}；替换后超20字符截断) / offset(数据位移,任意图形：值/满量程×amp 像素位移——key 绑主轴(axis 默认x)、key2 绑另一轴(数值键,须≠key),amp=满量程最大位移px(|amp|1..160,负值=反向,做反相视差用),number/head键须显式max(如 max:90)；缺数据的轴零位移=元素停在原位,手机预览无 head 键=静态、真机随 IMU 实时滚动。典型眼动眼芯：{"bind":{"key":"head_yaw","as":"offset","axis":"x","max":90,"amp":18,"key2":"head_pitch"}}；指针/速度位移：{"key":"gps_speed","as":"offset","axis":"x","max":120,"amp":40}) / spark(历史趋势折线,仅line：(x,y)-(x2,y2) bbox 为趋势区,每秒采样当前值入 32 点环形缓冲≈半分钟,窗口内自动 min/max 归一化,旧左新右,不需要也不接受 max;折线继承元素 stroke/width/dash;缺数据断线,<2 个样本不画——轨道可另配一条静态 line;适合速度/步数/电量等连续量的趋势展示,数值跳变大的用趋势比数字更直观;示例 {"type":"line","x":-80,"y":-120,"x2":80,"y2":-80,"stroke":2,"bind":{"key":"gps_speed","as":"spark"}})。满量程 max：比例映射(sweep/count/bar/progress/offset)的100%基准——percent键恒100(显式写max拒绝)；number键量程各异必须显式 "max":2..999999(如 {"key":"gps_speed","as":"bar","max":120}=120km/h满量程)；as=text/enum/spark 给max拒绝。无数据空态：text显示"--"、sweep=0、count=0、enum置暗、offset零位移、spark<2样本不画；bind弧/点阵建议配一条stroke 0的静态轨道。淡出 fadeMs：bind 元素可加 "fadeMs":100..10000(毫秒,任意as可用,缺省0=不淡出)——键值变化后元素线性淡出(alpha=1-(now-新值到达时刻)/fadeMs,新值到达即重新全亮)。歌词逐字流：放歌时系统每 250ms 把歌词字推进系统预留键 ext.lc0(最新字)~ext.lc7(最老字,播放停止自动清空,不占ext 24键名额,hud_display 别写它们会被覆写)；主题把 8 个 text 元素分别 bind {"key":"ext.lcN","as":"text","fadeMs":3000..5000} 摆进画面(位置随机/错落/纵排皆可,可配 spin/scale)即得「新字进、老字淡出」的歌词逐字特效。护栏：bind元素<=8。条件显隐：元素还可加 "bindOn":"link:connected"（enum键值匹配才显示，否则隐藏；反状态如 link:disconnected / ai_state:idle / music:paused 也合法）；数值键支持阈值 "bindOn":"timer:<300"（写法 key:比较符值，比较符 </<=/>/>=/==/!=；键限 battery_glass/battery_phone/timer/calendar_next/unread/gps_speed/gps_bearing/steps/music_pos/clock_h/clock_m/clock_s——如 battery_phone:<=20 低电量告警、unread:>0 有新消息才亮、timer:<300 倒计时紧迫态、gps_speed:>60 超速才亮；无数据时隐藏）。
公共字段：zone,x,y,opacity(0-1),glow(霓虹光晕半径px 0-12默认0——主几何下叠一层低透明模糊同形,适合霓虹描边/发光点/辉光点,配 anim glow 亮度呼吸更佳,别整场景上光晕——模糊 pass 会倍增绘制开销),width(线宽px),stroke(墨色0暗-3亮,默认3),color(ok/warn/danger/info/accent1..4 或 "#RRGGBB"——彩色预留方案：彩屏硬件直用原色,当前单绿眼镜按亮度自动降级为明暗档,主题写一次两代硬件通用;未设=用stroke墨档,老主题零影响),fillInk(-1不填充),grad({"from":端点色,"to":端点色,"angle":度}线性填充渐变——端点色=墨档"0"-"3"或 token/#RRGGBB,angle=屏幕数学角:90=上→下(缺省)/0=左→右,渐变沿元素包围盒定向;存在即启用填充并覆盖fillInk平涂,描边不变;仅 rect/circle/dot/polygon/path;做表盘底光/进度条亮头/描边区域内部的深度感),dash([on,off]),anim,bindOn,eid(可选元素标识,如 "eid":"moon"——命名后 edit 可按 id 定位,解析/渲染两端均忽略)。
anim：单对象或数组(最多2个组合)：{"type":"spin|orbit|pulse|fade|scale|glow|dashFlow|fall|marquee","period":秒,"phase":0-360错峰,"reverse":bool,"delay":秒(起始延迟,延迟期内元素停在首帧态,0-300),"once":bool(true=只播一个周期后冻结在终态——开机序列/入场动画),"ease":"linear|in|out|inout|back"(缓动:呼吸类pulse/fade/scale/glow=三角波整形循环无断裂;spin/orbit须配once——back可回弹落位,orbit越整圆无意义钳回;fall/marquee/dashFlow不支持)}；spin自转 orbit公转(orbitR:px) pulse/fade透明度呼吸 scale半径尺寸±amp呼吸(amp:0-0.9默认0.3,仅circle/dot/rect/polygon,rect绕自身中心) glow亮度±amp呼吸(amp:默认0.5) dashFlow蚂蚁线流动(speed:px/s默认30,需dash:[on,off],仅描边图形) fall匀速下落循环位移(speed:px/s默认90,出底回顶,数字雨/飘落类,任一元素可用) marquee跑马灯(仅text:水平循环滚动,speed:px/s默认60,默认右→左、reverse:true左→右;裁剪窗口=text新字段"mw"40-480px缺省滚到区域右缘;循环距离=文本宽+窗口宽无缝循环——尾滚出左缘瞬间头从右缘进入;忽略period/phase,delay/once可用;与dir:"down"/\n多行/fall互斥被拒;align忽略;单行字符上限放宽到60——长公告/滚动通知/bind短文本歌词用;bind as=text 时替换后文本仍按20字符截断,超长滚动用content)。入场编排：主体元素群用不同 delay 依次进场（如 0/0.5/1s）+ 一次性动画用 once，稳态循环动画不写 delay/once。
v2 参数化与表达式（一套积木组合出效果，不再逐个加 type）：①宏参数：宏定义内字段值可写 "p.名字"(use 未提供即拒绝)或 "p.名字|缺省"（数值字段缺省写数字；枚举/颜色字段 color/font/mask/blend/grad.from/to 可写字符串，如 "p.c|info"），use 时 {"use":"名","p":{"名字":数字或字符串}}(≤6个)逐实例注入——同构不同值只定义一次；②属性表达式：几何字段(x/y/x2/y2/r/rx/ry/w/h/opacity/glow/size/start/sweep/stroke)值可写 "expr:算式" 随帧求值（x/y/x2/y2 的求值结果=相对区域中心的偏移，与静态值同语义；stroke 求值结果四舍五入钳0-3=墨色档随帧变化，闪烁/信号渐变/故障抖亮），变量 t(秒) i(元素序号) v(本元素 bind 键数值化,无绑定/非数值=0——数据×时间混合表达:秒针 sweep:"expr:v*6"、数据随值呼吸 opacity:"expr:0.3+0.7*v/100"、clock_h 分针 sweep:"expr:v/60*360") w/h(元素zone宽高) sw/sh(480/640)，函数 min/max/floor/abs/sin/cos(平滑波形,漂浮/波浪/心跳,均 StrictMath 跨设备逐位一致)/pow(a,b)(幂,加速落体/抛物线/缓动,如 pow(t%10,2)；NaN/Inf取0)/r01(n)(确定性伪随机0-1,100ms粒度,同帧同输出),运算 + - * / % 括号；expr 体内可引用宏参数 p.名字，如 "expr:(t*p.v0)%h"；③text 加 "dir":"down" 逐字符纵排。护栏：expr每条≤48字符、每元素≤3个、全场景≤48个、字面量≤6位、除零模零取0。
部件库(part:)：设计中发现值得复用的元素组合→action=part_save（part=部件名[小写蛇形≤16]、elements=元素数组，字段值可写 "p.名字|缺省" 参数化）存为带参部件，用户积累、跨主题复用；场景里 {"type":"use","use":"part:名","p":{...}} 引用（use 的 p 注入/嵌套≤2/组变换全部通用，部件可套部件）；action=part_list 查看；部件随场景物化下发，眼镜端零感知，主题保存自动自包含。
护栏：展开后元素<=256、动画实例<=48(组合每项算1,每元素<=2)、宏嵌套<=2、JSON<=131072字符(解析上限,装得下外部工具链产出的精细资产;但**模型单轮手写仍应<=32000**——超了会先撞模型输出上限被截断,大场景用 action=edit 增量)、image元素<=4(引用的不同图片id也<=4)，超限会被拒绝。
修改设计（重要）：局部修改/微调一律 action=edit + ops——{"op":"set/remove/insert/move/bg",...} 按 eid 或 index 定位，只输出改动部分，不重传整段 scene（大场景整段重传会撞模型单轮输出上限，JSON 被截断必失败）。设计时给关键元素带 "eid":"名" 作编辑锚。
⚠️ v4 实验语法（仅手机预览可用；**要下发/保存到眼镜的场景一律不用**，眼镜端不认识会被拒绝——预览探索类需求可用）：①组 group：{"type":"group","x":..,"y":..,"rot":±360,"scale":0.2-4,"mirror":bool,"anim":{"type":"spin|orbit|scale|fade|pulse","period":秒},"window":[t0,t1],"children":[元素...]}——children 坐标相对组定位点（zone 中心+x/y，1-16 个），组级变换/动画绕组定位点整体应用（鸟群/狼/剪影整体动起来不再逐元素 expr 手拼；不支持嵌套 group，fall/marquee/dashFlow/glow 不能放组级）；②时间窗 window:[t0,t1]（秒，0≤t0<t1≤300）：元素/组仅在播放区间 [t0,t1) 可见——分段编排（烟花第一响 [0,3]、第二响 [3,6]）；③anim.loop:N（0-60，默认0=无限）：播 N 个周期后冻结（once 的泛化，loop 与 once 互斥）——烟花放 3 响就停；④repeat 实例伪随机 p.r(0..1)/p.r360(0..360)：每轮展开期替换为确定性随机数值（StrictMath 播种，同 JSON 同数值），零 expr 预算消耗——密集阵列的逐实例相位/亮度/大小抖动用它不烧 expr 墙；不遮蔽外层同名宏参数（use 显式传 p.r 可关闭随机）；⑤fall 新增 dir（屏幕数学角 0=右/90=下缺省/180=左/270=上，仅 fall 消费）：任意向匀速循环位移——海浪行波 dir:0、鸟群巡航 dir:45、气泡上浮 dir:270、斜向飘雪 dir:30；垂直方向回绕距离=zoneH（历史不变），其余=zone 对角线（波形须以回绕距离为周期才无缝）。
语法骨架（仅示范 JSON 形状，非设计参考）：{"v":1,"bg":{"scanline":0.08,"grid":48,"gridOpacity":0.1},"macros":{"名":[元素...]},"scene":[元素...]}"""

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = "glass_hud",
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_glass_hud_name,
            descriptionRes = R.string.ai_tool_glass_hud_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在生成 HUD…",
            // ⚠️ 与 show_image 同理：眼镜端 HUD 悬浮层是单槽位（新场景顶掉旧场景），
            //   且往对话流插图片消息 ⇒ 必须标 sideEffect，避免并行执行错位。
            sideEffect = true,
            schema = toolSchema(
                name = "glass_hud",
                // 2026-11-30 描述瘦身（批 A）：DSL_CHEATSHEET（~8.6k 字符）不再常驻 description
                // （它随 tools 数组进每个请求，哪怕这轮与 HUD 无关也全价/缓存价背一遍），
                // 改由**首次调用本工具的结果**下发（DSH tool-search 的懒加载模式）——
                // 只有真要设计 HUD 的会话才付这份语法成本。描述只留：触发词、排他、
                // load_skill(hud-design) 纪律（HudCheatsheetTest 钉住必须含这两个词）、
                // 流程与 scene 一致性纪律、主题管理动作表。
                description = "为眼镜设计并显示生成式 HUD 悬浮层（叠加在表盘之上的图形装饰层，非应用）。当用户说「给眼镜加个 HUD」「HUD 主题/设计 HUD 主题/换个 HUD 主题」「贾维斯界面」「魔法阵风格」「在右上角加个装饰」「关掉 HUD」时调用。" +
                    "⚠️ 排他：HUD 主题/悬浮层一律用本工具，不要用 aiui-dev 技能或 save_code_file/AIUI 应用做 HUD（那是网页小程序路线，不是 HUD）。" +
                    "⚠️ 创作纪律：动手写 scene 前**必须先调用 load_skill(name=\"hud-design\")**（意象→设计推导链、默认套路黑名单、多样性铁律、参考图工作流都在该技能里）。**完整 DSL 语法速查（场景 JSON 写法/元素/数据绑定/护栏，与解析器同版本）在首次调用本工具的结果里自动返回**——写 scene 前先调一次本工具（任意 action，如 look）拿到速查再照语法写。" +
                    "流程：先 action=preview 出手机预览（显式传新 scene 时自动附渲染帧，**先看图自查**：构图是否合意象、元素有无重叠越界、墨色层次、密度）；不满意就改了再 preview，满意后 action=try 试戴 60 秒，认可后 action=apply 常驻。⚠️ apply **必须带 name**（从意象取名）才会存入主题库，不带只显示不保存、重启即丢；用户明确说「不用保存」才省略。" +
                    "⚠️ scene 一致性（最高优先级）：对同一设计做 try/apply/save **禁止重新生成 scene**——不传 scene 即自动沿用上一次。用户说「预览/试戴/上屏/保存/就这个/可以」等动作词而没有要求修改设计时一律不传 scene；只有明确说「改/换/调整/重新设计」才动 scene。修改/微调一律用 action=edit（ops 只输出改动，不重传整段——大 scene 整段重传会撞模型单轮输出上限被截断，必失败）；推倒重来才整段重传。" +
                    "主题管理：「保存这个主题」=save（带 name）；「列出我的主题」=list；「用 xx/切到 xx」=use（带 name，常驻下发）；「改一下 xx 主题」=load（返回原文并记为编辑底稿）→ edit 微调 → save 同名覆盖（save 不传 scene 即保存底稿）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("preview", "try", "apply", "look", "hide", "save", "list", "use", "load", "edit", "part_save", "part_list"),
                            "description" to "preview=只在手机对话里出实时预览卡（显式传新 scene 时自动附一张渲染帧供你看图自查）；try=推眼镜试戴60秒自动收起；apply=常驻显示直到hide（带 name 则同时存为主题，同名覆盖）；look=渲染当前设计的一帧静态图附给你（看图自查构图/密度/墨色层次，scene 省略=沿用上次设计）；hide=收起眼镜端HUD；save=把scene存为命名主题（同名覆盖）；list=列出已保存主题；use=应用命名主题（常驻下发，自动恢复主题图片）；load=返回主题 DSL 原文并记为编辑底稿（后续 edit 微调）；edit=局部更新当前设计（ops 数组只输出改动——修改/微调一律用它，整段重传大 scene 会撞模型输出上限被截断）；part_save=把可复用元素组存为带参部件（part+elements，同名覆盖）；part_list=列出已有部件",
                        ),
                        "ops" to mapOf(
                            "type" to "array",
                            // 严格端点（DeepSeek 等）要求数组必须声明 items，缺失会让整请求 400
                            "items" to mapOf("type" to "object"),
                            "description" to "action=edit 必填。编辑操作数组，依序应用在上一次设计（或显式 scene 底稿）上：" +
                                "{\"op\":\"set\",\"id\":\"名\"|\"index\":n,\"fields\":{字段:值}}=合并字段进元素；" +
                                "{\"op\":\"remove\",\"id\"|\"index\"}=删除元素；" +
                                "{\"op\":\"insert\",\"element\":{...},\"index\":n(缺省=追加到末尾)}=插入元素；" +
                                "{\"op\":\"move\",\"id\"|\"index\",\"to\":n}=调 z 序（移到下标 to）；" +
                                "{\"op\":\"bg\",\"fields\":{...}}=合并进顶层 bg。" +
                                "定位：id=元素的 \"eid\":\"名\" 字段，index=scene 数组下标（0 起，load 返回的原文里可数）。" +
                                "例：{\"op\":\"set\",\"id\":\"moon\",\"fields\":{\"opacity\":0.6}}",
                        ),
                        "scene" to mapOf(
                            "type" to "string",
                            "description" to "HUD 场景 DSL JSON 字符串。**仅首次设计或推倒重来时才传**；用户只说预览/试戴/保存等动作词时不要传（不传即自动沿用上一次设计，预览/保存与设计零出入）。⚠️ 局部修改/微调不要整段重传 scene（大场景会撞模型输出上限被截断）——用 action=edit + ops 只输出改动。action=preview/try/apply/save 时要设计的场景；action=edit 时可选（省略=编辑上一次设计）；action=look 时可选（省略=看上一次设计）；action=hide/list/use/load 时省略。",
                        ),
                        "t" to mapOf(
                            "type" to "number",
                            "description" to "action=look 的渲染时刻（秒，0-300，默认 3——多数场景已过入场 delay 接近稳态）。检查 once 入场动画终态传大值（如 30），检查首帧传 0",
                        ),
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "主题名。action=save/use/load 时必填；action=apply 时可选——带上则常驻的同时存为主题（用户说常驻时应带上）。",
                        ),
                        "part" to mapOf(
                            "type" to "string",
                            "description" to "部件名。action=part_save 时必填：[a-z] 开头小写字母/数字/下划线 ≤16（如 rain、eye_core）",
                        ),
                        "elements" to mapOf(
                            "type" to "array",
                            // 同上：数组必须带 items
                            "items" to mapOf("type" to "object"),
                            "description" to "action=part_save 的部件元素数组：从当前设计抽取的元素列表（字段值可写 \"p.名字|缺省\" 做参数化，与宏参数机制通用）。场景里以 {\"type\":\"use\",\"use\":\"part:部件名\",\"p\":{...}} 引用",
                        ),
                    ),
                    "required" to listOf("action"),
                ),
            ),
        ),
        ToolEntry(
            name = "hud_display",
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_hud_display_name,
            descriptionRes = R.string.ai_tool_hud_display_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在更新 HUD…",
            // ⚠️ 与 glass_hud 同理：写 HudDataHub + 下行 TOPIC_HUD_DATA，必须保序 ⇒ sideEffect
            sideEffect = true,
            schema = toolSchema(
                name = "hud_display",
                description = "把实时数据写到眼镜 HUD：① text：一条短文本（≤20 字符）写入 tool_result 数据键；" +
                    "② data：批量写 ext.* 动态数据键（{\"键短名\":\"值\"}，值≤20 字符，空串=清除该键，" +
                    "键自动加 ext. 前缀），常驻场景里 bind 到该键的元素立即更新——自定义数据进 HUD 的入口" +
                    "（如专注分钟数、心情、来自搜索/其他工具结果的数值）。" +
                    "text 与 data 至少给一个。仅当 apply 过含相应绑定的场景才可见——没有就先 glass_hud 设计一个。" +
                    "眼镜未连接时数据暂存（重连自动补发），手机预览实时可见。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "text" to mapOf(
                            "type" to "string",
                            "description" to "写入 tool_result 键的短文本，≤20 字符（绿屏建议 ASCII 短词）；空串=清除；不传=不动 tool_result",
                        ),
                        "data" to mapOf(
                            "type" to "object",
                            "description" to "批量写 ext.* 动态数据键：{\"短名\":\"值\"}（短名小写字母开头，小写字母/数字/下划线≤16；" +
                                "值≤20 字符，空串=清除）。场景 bind 里引用全名 ext.短名。最多 24 个键",
                            "additionalProperties" to mapOf("type" to "string"),
                        ),
                    ),
                ),
            ),
        ),
        ToolEntry(
            name = "hud_image",
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_hud_image_name,
            descriptionRes = R.string.ai_tool_hud_image_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在登记 HUD 图片…",
            // ⚠️ 图片资源必须先于引用它的 glass_hud 场景到达眼镜端（先推资源后推场景），
            //   必须与 glass_hud 保序 ⇒ sideEffect
            sideEffect = true,
            schema = toolSchema(
                name = "hud_image",
                description = "为 HUD 场景登记一张主视觉图片（两步式第一步）：传图片地址（http/https URL、file:// 本地路径、或 base64）返回资源 id 与尺寸；再在 glass_hud 的 scene 里用 {\"type\":\"image\",\"id\":\"<id>\",\"x\",\"y\",\"w\",\"h\"} 引用。用户在对话里发过图时，直接传该轮附带的 file:// 路径（手机端自己解码），不要改画矢量图、也不要找外部 URL。最多 4 张，新登记顶掉最旧（旧 id 随之过期）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "image" to mapOf(
                            "type" to "string",
                            "description" to "图片地址：http/https URL、本地文件路径（file:// 或绝对路径，如用户在对话里发过的图）或 base64 数据（可带 data:image/...;base64, 前缀）",
                        ),
                    ),
                    "required" to listOf("image"),
                ),
            ),
        ),
        ToolEntry(
            name = "hud_video",
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_hud_video_name,
            descriptionRes = R.string.ai_tool_hud_video_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在推送 HUD 视频…",
            // ⚠️ 视频资源必须先于引用它的 glass_hud 场景到达眼镜端（先推资源后推场景），
            //   必须与 glass_hud 保序 ⇒ sideEffect（与 hud_image 同因）
            sideEffect = true,
            schema = toolSchema(
                name = "hud_video",
                description = "为 HUD 场景登记一段透明视频（两步式第一步）：传入本地 webm 文件路径（如桌宠皮肤的动画 webm），" +
                    "返回资源 id；然后在 glass_hud 的 scene 里用 {\"type\":\"video\",\"id\":\"<返回的id>\",\"x\",\"y\",\"w\",\"h\"} 引用。" +
                    "视频必须带 alpha 通道（透明背景 webm），眼镜端以透明浮层原样播放；最多登记 2 段，新登记顶掉最旧。" +
                    "适合「桌宠动画/角色动效上眼镜」的需求；纯静态图请用 hud_image（体积小得多）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "video" to mapOf(
                            "type" to "string",
                            "description" to "webm 文件的本地路径（file:// 或绝对路径，如 /sdcard/Download/Lab/dsh-host/<皮肤>/assets/webm/<动画名>.webm）",
                        ),
                    ),
                    "required" to listOf("video"),
                ),
            ),
        ),
        // ── 桌宠一键上眼镜（2026-11-26）：把"取资源→推视频→推场景"三步合成一句话 ──
        ToolEntry(
            name = "pet_to_glasses",
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_pet_to_glasses_name,
            descriptionRes = R.string.ai_tool_pet_to_glasses_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在把桌宠送到眼镜…",
            sideEffect = true,
            schema = toolSchema(
                name = "pet_to_glasses",
                description = "一句话把当前已激活的桌宠（含它正在播放的待机/刚做的动作）送到眼镜上常驻显示。" +
                    "内部自动完成：定位桌宠皮肤→取其 idle 透明 webm→推视频资源→推 HUD 场景（loop 循环）。" +
                    "用户说「把宠物弄到眼镜」「桌宠去眼镜」「在眼镜上显示宠物」等即调本工具，" +
                    "不要为了它去手拼 hud_video + glass_hud 两步。要播指定动作请用 pet_action。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf<String, Any>(),
                ),
            ),
        ),
        ToolEntry(
            name = "pet_action",
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_pet_action_name,
            descriptionRes = R.string.ai_tool_pet_action_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在让桌宠做动作…",
            sideEffect = true,
            schema = toolSchema(
                name = "pet_action",
                description = "让眼镜上的桌宠做一个指定动作（中文名，如「优雅女仆舞」「蓝鲸现世」「东张西望」）。" +
                    "自动按名字在桌宠皮肤动画池里找对应 webm→推视频资源→推 HUD 场景播一次→播完自动恢复待机。" +
                    "用户说「让宠物跳个舞」「宠物做个蓝鲸现世」「让它东张西望」等即调本工具。" +
                    "动作名拿不准时先不传 action 调一次，会返回可用动作清单让用户选。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "description" to "动作中文名（模糊匹配，如「优雅女仆舞」「蓝鲸现世」）；留空则返回当前皮肤可用动作清单",
                        ),
                    ),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        ensureCustomFontLoader(context)
        // 任何非「宠物上眼镜」的 HUD 操作都停掉桌宠轮播，避免抢占眼镜的单场景槽
        if (name != "pet_to_glasses") stopPetAutoPlay()
        return when (name) {
            "glass_hud" -> executeGlassHud(context, args)
            "hud_display" -> pushHudData(args)
            "hud_image" -> executeHudImage(context, args)
            "hud_video" -> executeHudVideo(context, args)
            "pet_to_glasses" -> executePetToGlasses(context)
            "pet_action" -> executePetAction(context, args)
            else -> throw IllegalArgumentException("未知工具: $name")
        }
    }

    /**
     * 自定义字体加载器注入（2026-10-30）：HudRenderer 无 Context，宿主在此挂实现——
     * 读 filesDir/hud_fonts/<名字>.ttf（与眼镜端投放约定同目录同名）。进程内只注一次。
     */
    private fun ensureCustomFontLoader(context: Context) {
        if (HudRenderer.customFontLoader != null) return
        val appContext = context.applicationContext
        HudRenderer.customFontLoader = { id ->
            val f = java.io.File(appContext.filesDir, "hud_fonts/$id.ttf")
            if (f.isFile) runCatching { android.graphics.Typeface.createFromFile(f) }.getOrNull() else null
        }
    }

    /**
     * 速查是否已随工具结果发过（2026-11-30 批 A 描述瘦身）。
     * DSL_CHEATSHEET 从 description 挪到**首次调用结果**下发（懒加载）：进程内一次即可
     * ——工具结果落在会话历史里，同会话后续轮一直可回看；解析报错也自带纠错提示，
     * 历史被压缩丢掉速查时模型重写 scene 报错后会经 lastParseError 自愈。
     * 不按会话重置的代价：换会话后若首调不拿速查就写 scene 且一次写对，速查缺席
     * ——概率低且无行为损失（速查是语法参考，不是许可）。
     */
    private var cheatsheetDelivered = false

    private fun executeGlassHud(context: Context, args: JSONObject): String {
        val action = args.optString("action").trim()
        val result = when (action) {
            "preview" -> preview(context, args)
            "try" -> push(context, args, action)
            "apply" -> push(context, args, action)
            "look" -> look(context, args)
            "hide" -> hide(context)
            "save" -> saveTheme(context, args)
            "list" -> listThemes(context)
            "use" -> useTheme(context, args)
            "load" -> loadTheme(context, args)
            "edit" -> editScene(context, args)
            "part_save" -> savePart(context, args)
            "part_list" -> listParts(context)
            else -> "action 必须是 preview/try/apply/look/hide/save/list/use/load/edit/part_save/part_list"
        }
        // 批 A：首次调用自动附带完整语法速查（成功/失败结果都带——失败时模型当场就有
        // 语法可修正，不必再绕一轮）。速查进的是本轮工具结果消息，不占 tools 数组。
        if (cheatsheetDelivered) return result
        cheatsheetDelivered = true
        return "【HUD 场景 DSL 完整语法速查（首次调用自动附带，写/改 scene 时照此语法；创作规范见技能 hud-design）】\n" +
            DSL_CHEATSHEET +
            "\n【速查结束】本次调用结果：\n" + result
    }

    // ── preview ──────────────────────────────────────────────────

    private fun preview(context: Context, args: JSONObject): String {
        val explicit = args.optString("scene").trim().isNotEmpty()
        val (scene, json) = resolveAndParseScene(context, args) ?: return lastParseError ?: "缺 scene 字段"
        rememberScene(context, json)
        postPreviewToChat(context, json)
        // 视觉闭环（2026-10-30 P0）：显式传了新 scene = 本轮有设计产出 ⇒ 自动附一帧给模型自查；
        // 省略 scene（沿用上次设计）= 上次已看过，重复注入同一帧只烧 token 不产生信息。
        // 2026-12-04：动态场景自动升级为四相位帧条（模型能看出运动），显式传 t 则仍出全分辨率单帧
        val lookNote = if (explicit) attachFrame(context, scene, lookTimeOf(args), single = args.has("t")) else ""
        return "HUD 实时预览卡已生成（对话中的动画预览，480x640 真实比例，点击可放大；与眼镜渲染同源）。" +
            lookNote +
            "请等用户反馈：不满意就修改 scene 重新 preview；满意后用 action=try 推到眼镜试戴。"
    }

    // ── look（视觉闭环：模型主动取渲染帧自查）────────────────────

    private fun look(context: Context, args: JSONObject): String {
        if (args.optString("scene").trim().isEmpty() && lastSceneJson(context) == null) {
            return "还没有可看的设计：先 action=preview 设计一个，或显式传 scene。"
        }
        val (scene, _) = resolveAndParseScene(context, args) ?: return lastParseError ?: "缺 scene 字段"
        val explicitT = args.has("t")
        val tSec = lookTimeOf(args)
        val note = attachFrame(context, scene, tSec, single = explicitT)
        return if (note.isNotEmpty()) {
            if (explicitT) note +
                "本次为 action=look 主动取帧：自查通过就直接答复用户；要调整就基于本设计改 scene 重新 preview。"
            else note  // 帧条自带完整自查引导语
        } else "渲染帧已生成，但当前不能附图（未开启「图像理解」或模型不支持看图）——" +
            "如实告诉用户你看不到画面内容即可，不要编造画面。"
    }

    /**
     * 渲染当前设计并挂给模型（视觉闭环 2026-10-30 P0，docs/hud-dsl-framework.md 决策 3）。
     *
     * 渲染与预览卡完全同源（HudRenderer.renderFrame + hud_image 登记图 + HudDataHub 实时数据），
     * 即「模型看到的帧 = 用户预览卡/眼镜所见」；sparkSample=false 不污染 spark 趋势缓冲。
     *
     * 动态帧条（2026-12-04）：单帧只能自查静态构图，动态问题（轨迹打架/节奏错位/相位重叠）
     * 单帧无法暴露——场景有逐帧动画且调用方未指定时刻时，改附 2×2 四相位拼图（半分辨率，
     * 总尺寸不变、token 不涨）；需要核对细节文字/精确构图再用 look+t 取全分辨率单帧。
     *
     * @param single true = 只出 [tSec] 一帧全分辨率（look 显式传 t，或静态场景）
     * @return 已附帧时的自查引导语；未附（模型不能看图）= 空串，调用方**不得**承诺图片
     */
    private fun attachFrame(context: Context, scene: HudDsl.Scene, tSec: Float, single: Boolean): String {
        val stripTimes = if (single) null else motionStripTimes(scene)
        val attached = runCatching {
            // hud_image 登记图：miss 时 renderFrame 画占位虚线框（与眼镜端同语义）
            val images = scene.elements.mapNotNull { el ->
                el.imageId?.let { id -> imageFor(id)?.let { id to it } }
            }.toMap()
            val data = HudDataHub.current()
            val anchors = HudDataHub.currentAnchors()
            val jpeg = if (stripTimes != null) renderStrip(scene, stripTimes, data, anchors, images)
            else renderSingle(scene, tSec, data, anchors, images)
            VisionToolProvider.offerRenderFrame(context, jpeg)
        }.getOrDefault(false)
        if (!attached) return ""
        return if (stripTimes != null) {
            "已附动态帧条：同一场景在 " + stripTimes.joinToString(" / ") { "t=${fmtT(it)}s" } +
                " 的四帧（2×2 拼图，左上→右上→左下→右下，半分辨率，角标标注各帧时刻）。" +
                "请先看图自查动态：各帧间运动轨迹有无互相穿插打架、动画节奏与相位是否错落有序、" +
                "元素随时间的密度变化是否协调、有无越界出屏；构图与用户意象是否一致。" +
                "需要核对细节文字/精确构图就用 action=look 传 t 取全分辨率单帧；" +
                "有偏差就基于本设计修正 scene 重新 preview，没问题再交付。"
        } else {
            "已附 t=${fmtT(tSec)}s 渲染帧。请先看图自查：" +
                "构图与用户意象是否一致、元素有无重叠/越界、墨色层次是否分明、密度是否合适；" +
                "有偏差就基于本设计修正 scene 重新 preview，没问题再交付。"
        }
    }

    /** 单帧全分辨率渲染（视觉闭环原路径；JPEG 85） */
    private fun renderSingle(
        scene: HudDsl.Scene,
        tSec: Float,
        data: Map<String, String>,
        anchors: Map<String, Long>,
        images: Map<String, Bitmap>,
    ): ByteArray {
        val bmp = Bitmap.createBitmap(HudDsl.SCREEN_W, HudDsl.SCREEN_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // 环境模拟底（2026-10-30）：眼镜端透出真实环境、从不铺底色。自查帧若用黑底，
        // 模型会按黑底的虚高对比度判断「墨色层次分明」，戴上去照样糊——所以自查帧
        // 与预览卡共用同一套环境底（HudRenderer.drawEnvironmentBackdrop 单一实现）。
        HudRenderer.drawEnvironmentBackdrop(canvas)
        HudRenderer.renderFrame(
            scene, tSec * 1000f, canvas,
            data = data, anchors = anchors,
            images = images, sparkSample = false, opaqueBg = false,
        )
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /**
     * 动态帧条：四相位 2×2 拼图，每帧半分辨率缩放（总尺寸仍 480x640，token 与单帧同档），
     * 每格左上角画 t 角标（暗色垫片保证在环境底上可读）。JPEG 82。
     */
    private fun renderStrip(
        scene: HudDsl.Scene,
        times: List<Float>,
        data: Map<String, String>,
        anchors: Map<String, Long>,
        images: Map<String, Bitmap>,
    ): ByteArray {
        val cellW = HudDsl.SCREEN_W / 2
        val cellH = HudDsl.SCREEN_H / 2
        val sheet = Bitmap.createBitmap(HudDsl.SCREEN_W, HudDsl.SCREEN_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000.toInt() }
        val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 26f
        }
        times.forEachIndexed { idx, tSec ->
            val frame = Bitmap.createBitmap(HudDsl.SCREEN_W, HudDsl.SCREEN_H, Bitmap.Config.ARGB_8888)
            val fc = Canvas(frame)
            HudRenderer.drawEnvironmentBackdrop(fc)
            HudRenderer.renderFrame(
                scene, tSec * 1000f, fc,
                data = data, anchors = anchors,
                images = images, sparkSample = false, opaqueBg = false,
            )
            val cx = (idx % 2) * cellW.toFloat()
            val cy = (idx / 2) * cellH.toFloat()
            canvas.drawBitmap(frame, null, RectF(cx, cy, cx + cellW, cy + cellH), scalePaint)
            frame.recycle()
            val label = "t=${fmtT(tSec)}s"
            val lw = labelText.measureText(label)
            canvas.drawRect(cx, cy, cx + lw + 12f, cy + 34f, labelBg)
            canvas.drawText(label, cx + 6f, cy + 26f, labelText)
        }
        val out = ByteArrayOutputStream()
        sheet.compress(Bitmap.CompressFormat.JPEG, 82, out)
        sheet.recycle()
        return out.toByteArray()
    }

    /** look/自查帧默认时刻（秒）：3s —— 多数场景已过入场 delay、接近稳态 */
    internal const val DEFAULT_LOOK_T = 3f

    /**
     * 动态帧条采样时刻（秒，2026-12-04 视觉闭环升级）：
     *  - 有 anim 元素 ⇒ 取最慢周期 P（钳 1..60s）等分四点 [0, P/4, P/2, 3P/4] ——
     *    覆盖一个完整周期的四个相位，模型才能看出轨迹走向、相位错落与密度变化；
     *  - 仅 expr/ping/bindFade 驱动（无周期信息）⇒ 固定窗 [0,1,2,3]；
     *  - 静态场景 ⇒ null（单帧足够，四帧拼图只会烧 token）。
     * 纯函数（可单测）：解析期把宏/部件已展开，anims 即最终动画集。
     */
    internal fun motionStripTimes(scene: HudDsl.Scene): List<Float>? {
        if (!scene.hasAnim) return null
        val p = scene.elements.flatMap { it.anims }.maxOfOrNull { it.period }
        val span = (p ?: 4f).coerceIn(1f, 60f)
        return listOf(0f, span / 4f, span / 2f, span * 3f / 4f)
    }

    /** 渲染帧时刻（秒）：缺省/解析失败=3s；钳 0..300（动画 period/delay 上限） */
    internal fun lookTimeOf(args: JSONObject): Float {
        val t = args.optDouble("t", Double.NaN)
        if (t.isNaN()) return DEFAULT_LOOK_T
        return t.coerceIn(0.0, 300.0).toFloat()
    }

    private fun fmtT(t: Float): String = if (t % 1f == 0f) t.toInt().toString() else t.toString()

    // ── try / apply ──────────────────────────────────────────────

    private fun push(context: Context, args: JSONObject, action: String): String {
        val prev = lastSceneJson(context)
        val (_, json) = resolveAndParseScene(context, args) ?: return lastParseError ?: "缺 scene 字段"
        // 机制兜底（2026-10-25 实测「说预览却重新设计了一版」）：try/apply 显式重传 scene
        // 且与上一次设计结构差异大 ⇒ 末尾提醒模型判断用户是否真想改设计
        val drift = driftWarnIfExplicit(args, prev, json)
        rememberScene(context, json)
        // P1-2：场景绑定了 gps/steps/music ⇒ 采集器常开（预览卡与眼镜同源取数）
        HudDataHub.setCollectorDemand(json)
        // 对话里同步放一张实时预览卡（用户在手机上也能看到推了什么）
        postPreviewToChat(context, json)
        return when (val r = sendToGlasses(context, action, json)) {
            GlassesPush.OK -> {
                // try/apply 都会顶掉眼镜上常驻的主题（try 60s 后自动收起，原主题也不会回来）
                // → 清 activeId，主题管理页的「停止」按钮随之退回「应用」
                HudThemeStore.setActiveId(context, null)
                // apply 带 name = 常驻同时入库（2026-10-26 实测「说常驻却没保存」：旧契约里 apply
                // 不写主题库，用户得单独说 save。现在 apply+name 一步到位，cheatsheet 指引必带）
                var savedNote = ""
                if (action == "apply") {
                    val themeName = args.optString("name").trim()
                    if (themeName.isNotEmpty()) {
                        savedNote = runCatching {
                            val t = HudThemeStore.save(context, themeName, json, imagesForTheme(json))
                            HudThemeStore.setActiveId(context, t.id)
                            "，已存为主题「${t.name}」"
                        }.getOrElse { "；⚠️ 主题入库失败：${it.message}" }
                    }
                }
                if (action == "try") "已推到眼镜试戴（60 秒后自动收起）。满意就回复确认，我会用 apply 常驻。"
                else "HUD 已常驻显示在眼镜上$savedNote。"
            }
            GlassesPush.NOT_CONNECTED ->
                "手机端预览卡已生成；眼镜未连接，未能下发。请连接眼镜后重试。"
            GlassesPush.APP_NOT_READY ->
                "手机端预览卡已生成；眼镜端 RokidLink 未就绪（未运行或未握手），未能下发。"
            GlassesPush.UNSUPPORTED ->
                "手机端预览卡已生成；眼镜端版本过旧不支持 HUD（缺 Cap.HUD），请先更新眼镜端。"
            GlassesPush.FAILED ->
                "手机端预览卡已生成；下发眼镜端失败，请重试。"
        } + drift.orEmpty()
    }

    /** 仅当本次**显式传了** scene 才做漂移检测（缺省沿用是正确行为，不算漂移） */
    private fun driftWarnIfExplicit(args: JSONObject, prev: String?, next: String): String? {
        if (args.optString("scene").trim().isEmpty()) return null
        return sceneDriftWarn(prev, next)
    }

    /** 场景引用的登记图随主题落盘（重启/换机后应用不丢图；缩略图渲染也带图）——save 与 apply 入库共用 */
    private fun imagesForTheme(dsl: String): Map<String, Bitmap> {
        val refIds = runCatching { HudDsl.parse(dsl).elements.mapNotNull { it.imageId } }
            .getOrDefault(emptyList()).distinct()
        return synchronized(imageLock) {
            refIds.mapNotNull { id -> registeredImages[id]?.let { id to it } }.toMap()
        }
    }

    // ── 主题管理（save / list / use）────────────────────────────

    private fun saveTheme(context: Context, args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return "缺 name 字段（主题名）"
        // scene 缺省 = 沿用上一次设计（2026-10-25：用户实测「保存跟设计有出入」的根因是
        // 模型每次重新生成 scene；不传即零出入沿用）。
        // v3：走 resolveAndParseScene 统一链路——部件场景先物化再入库，主题 DSL 自包含
        // （.hudtheme 无需携带部件条目）。
        val dsl = resolveAndParseScene(context, args)?.second
            ?: return lastParseError ?: "缺 scene 字段（要保存的场景 DSL）。想保存上一次的设计就直接不传 scene"
        val drift = driftWarnIfExplicit(args, lastSceneJson(context), dsl)
        return try {
            val images = imagesForTheme(dsl)
            val t = HudThemeStore.save(context, name, dsl, images)
            rememberScene(context, dsl)
            val note = if (images.isNotEmpty()) "（已随主题保存 ${images.size} 张图片）" else ""
            "主题「${t.name}」已保存$note（${HudThemeStore.list(context).size} 个主题）。用户可在 设置→HUD 主题管理 查看/应用/分享。" +
                drift.orEmpty()
        } catch (e: IllegalArgumentException) {
            "保存失败：${e.message}"
        }
    }

    private fun listThemes(context: Context): String {
        val themes = HudThemeStore.list(context)
        if (themes.isEmpty()) return "主题库为空。用户满意某个 HUD 设计时用 action=save 存为主题。"
        return "已保存 ${themes.size} 个主题：\n" + themes.joinToString("\n") {
            "- ${it.name}（${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it.updatedAt))}）"
        } + "\n用 action=use + name 应用某主题。"
    }

    private fun useTheme(context: Context, args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return "缺 name 字段（主题名）。先用 action=list 查看已有主题。"
        val theme = HudThemeStore.find(context, name)
            ?: return "没有叫「$name」的主题。用 action=list 查看已有主题，或先 action=save 保存。"
        // 先图后场景：登记表回灌 + 眼镜端重推（主题 image 引用继续有效，避免只出占位框）
        restoreThemeImages(context, theme.id)
        // 应用主题即成为「当前设计」：后续不传 scene 的 preview/try/apply/save 沿用它
        rememberScene(context, theme.dsl)
        // P1-2：主题绑定 gps/steps/music ⇒ 采集器常开
        HudDataHub.setCollectorDemand(theme.dsl)
        postPreviewToChat(context, theme.dsl)
        return when (sendToGlasses(context, "apply", theme.dsl)) {
            GlassesPush.OK -> {
                HudThemeStore.setActiveId(context, theme.id)
                "主题「${theme.name}」已常驻显示在眼镜上。"
            }
            GlassesPush.NOT_CONNECTED -> "眼镜未连接；预览卡已放到对话里，请连接眼镜后重试。"
            GlassesPush.APP_NOT_READY -> "眼镜端 RokidLink 未就绪，未能下发。"
            GlassesPush.UNSUPPORTED -> "眼镜端版本过旧不支持 HUD（缺 Cap.HUD）。"
            GlassesPush.FAILED -> "下发失败，请重试。"
        }
    }

    /**
     * 读取主题 DSL 原文给模型（2026-10-30 起兼任编辑底稿：load → edit 微调 → save 同名覆盖）。
     * load 即 [rememberScene]——后续不传 scene 的 edit/save 直接以该主题为底稿/保存对象，
     * 模型不必整段重抄主题原文（大主题重抄正是「输出被截断」的根因）。
     */
    private fun loadTheme(context: Context, args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return "缺 name 字段（主题名）。先用 action=list 查看已有主题。"
        val theme = HudThemeStore.find(context, name)
            ?: return "没有叫「$name」的主题。用 action=list 查看已有主题，或先 action=save 保存。"
        rememberScene(context, theme.dsl)
        return "主题「${theme.name}」的 scene DSL 原文（已记为当前编辑底稿）：\n${theme.dsl}\n" +
            "元素索引（定位用；eid 优先，没有 eid 就用下标 index）：\n${sceneOutline(theme.dsl)}\n" +
            "微调：action=edit + ops（只输出改动，不要整段重传）；满意后 action=save + 同名 name 覆盖保存" +
            "（不传 scene 即保存底稿），或 action=use 直接应用。"
    }

    /**
     * 元素索引表（`load` 附带）：一行一个元素 `下标 type 关键参数 [eid]`。
     *
     * 存在的理由：edit 要按下标定位，但让模型在 36 个以上元素的 JSON 里自己数「第 12 个
     * 是谁」既费 token 又容易数错（数错=静默改错元素）。索引表把「选目标」变成一次扫读。
     * 只提取定位/判断必需的信息，不复述整段 DSL。
     */
    internal fun sceneOutline(dsl: String): String {
        val root = runCatching { JSONObject(dsl) }.getOrNull() ?: return "（DSL 无法解析）"
        val scene = root.optJSONArray("scene") ?: return "（无 scene 数组）"
        if (scene.length() == 0) return "（场景为空）"
        return (0 until scene.length()).joinToString("\n") { i ->
            val o = scene.optJSONObject(i) ?: return@joinToString "$i ?（不是对象）"
            val sb = StringBuilder()
            sb.append(i).append(' ').append(o.optString("type"))
            // 关键参数：按类型取最影响「这是哪个元素」的那几个
            when (o.optString("type")) {
                "text" -> {
                    val c = o.optString("content").ifBlank {
                        (o.optJSONObject("bind") ?: JSONObject()).optString("key").let { if (it.isEmpty()) "?" else "bind:$it" }
                    }
                    sb.append(" \"").append(c.take(12)).append('"')
                    if (o.has("size")) sb.append(" size").append(o.optInt("size"))
                    if (o.has("arcR")) sb.append(" arcR").append(o.optInt("arcR"))
                }
                "circle", "dot", "arc" -> if (o.has("r")) sb.append(" r").append(o.optInt("r"))
                "rect", "image", "brackets", "ruler" -> {
                    if (o.has("w")) sb.append(" ").append(o.optInt("w")).append('x').append(o.optInt("h"))
                }
                "line" -> sb.append(" (").append(o.optInt("x")).append(',').append(o.optInt("y")).append(")-(")
                    .append(o.optInt("x2")).append(',').append(o.optInt("y2")).append(')')
                "use" -> sb.append(' ').append(o.optString("use"))
                "polygon" -> sb.append(" sides").append(o.optInt("sides"))
                "path" -> sb.append(" path")
            }
            // 位置（除 line 已在参数里给了两端点）
            if (o.optString("type") != "line") {
                sb.append(" @").append(o.optInt("x")).append(',').append(o.optInt("y"))
            }
            if (o.has("eid")) sb.append(" eid=").append(o.optString("eid"))
            if (o.has("bind")) {
                val k = (o.optJSONObject("bind") ?: JSONObject()).optString("key")
                if (k.isNotEmpty() && o.optString("type") != "text") sb.append(" bind:").append(k)
            }
            if (o.has("anim")) sb.append(" [anim]")
            sb.toString()
        }
    }

    // ── edit：局部更新协议（2026-10-30「修改主题输出被截断」的修复）──────────

    /** 单次 edit 的操作数上限（防失控循环；正常一批改动远小于此） */
    internal const val MAX_EDIT_OPS = 32

    /**
     * 应用编辑操作到场景底稿（纯函数：返回编辑后的新串，不改入参；单测钉行为）。
     *
     * 存在的理由：glass_hud 修改设计的唯一途径曾经是「整段重传 scene」——护栏放开到
     * 131072 字符/256 元素后，大主题重传逼近模型单轮输出上限，JSON 写到一半被截断
     * （用户实测「修改主题时说输出被截断」）。edit 让模型只输出**改动本身**：
     *
     *   {"op":"set","id":"moon","fields":{"opacity":0.6}}   按 eid 定位，fields 合并进元素
     *   {"op":"set","index":3,"fields":{"r":80}}            按下标定位（scene 数组序，0 起）
     *   {"op":"remove","id":"leaf3"}                        删除元素
     *   {"op":"insert","element":{...},"index":0}           插入（index 缺省=追加到末尾）
     *   {"op":"move","id":"seal","to":0}                    调 z 序（移动到下标 to）
     *   {"op":"bg","fields":{"grid":48}}                    合并进顶层 bg
     *
     * 错误一律 IllegalArgumentException（调用方把 message 原文回给模型自我修正）；
     * 任一 op 失败即整体失败，底稿不被半改。
     */
    internal fun applyEditOps(base: String, ops: JSONArray): String {
        if (ops.length() == 0) throw IllegalArgumentException("ops 是空数组：至少要有一个编辑操作")
        if (ops.length() > MAX_EDIT_OPS) {
            throw IllegalArgumentException("ops 过多（${ops.length()} > $MAX_EDIT_OPS）：一批聚焦相关改动，其余分下一轮 edit")
        }
        val root = runCatching { JSONObject(base) }
            .getOrElse { throw IllegalArgumentException("编辑底稿不是合法 JSON：${it.message?.take(120)}") }
        var scene = root.optJSONArray("scene")
            ?: throw IllegalArgumentException("编辑底稿没有 scene 数组（底稿应是完整场景 DSL）")
        for (i in 0 until ops.length()) {
            val op = ops.optJSONObject(i)
                ?: throw IllegalArgumentException("ops[$i] 不是对象")
            when (op.optString("op").trim()) {
                "set" -> {
                    val fields = op.optJSONObject("fields")
                    if (fields == null || fields.length() == 0) {
                        throw IllegalArgumentException("ops[$i] set 缺 fields（要合并进元素的字段对象，如 {\"opacity\":0.6}）")
                    }
                    val el = scene.getJSONObject(targetIndex(scene, op, i))
                    for (k in fields.keys()) el.put(k, fields.opt(k))
                }
                "remove" -> scene.remove(targetIndex(scene, op, i))
                "insert" -> {
                    val el = op.optJSONObject("element")
                        ?: throw IllegalArgumentException("ops[$i] insert 缺 element（要插入的元素对象）")
                    val idx = if (op.has("index")) {
                        val n = op.optInt("index", -1)
                        if (n < 0 || n > scene.length()) {
                            throw IllegalArgumentException("ops[$i] insert.index=$n 越界（当前 ${scene.length()} 个元素，允许 0..${scene.length()}）")
                        }
                        n
                    } else {
                        scene.length()
                    }
                    // ⚠️ JSONArray.put(int,..) 是「替换该下标」不是插入（Android 与单测同语义，
                    //   单测抓出过）——插入必须快照重排后整体重建
                    val list = scene.elementsSnapshot()
                    list.add(idx, el)
                    scene = rebuild(list)
                }
                "move" -> {
                    val from = targetIndex(scene, op, i)
                    val to = op.optInt("to", -1)
                    if (to < 0 || to >= scene.length()) {
                        throw IllegalArgumentException("ops[$i] move.to=$to 越界（当前 ${scene.length()} 个元素，允许 0..${scene.length() - 1}）")
                    }
                    val list = scene.elementsSnapshot()
                    list.add(to, list.removeAt(from))
                    scene = rebuild(list)
                }
                "bg" -> {
                    val fields = op.optJSONObject("fields")
                        ?: throw IllegalArgumentException("ops[$i] bg 缺 fields（要合并进 bg 的字段对象，如 {\"grid\":48}）")
                    val bg = root.optJSONObject("bg") ?: JSONObject()
                    for (k in fields.keys()) bg.put(k, fields.opt(k))
                    root.put("bg", bg)
                }
                else -> throw IllegalArgumentException(
                    "ops[$i].op 未知：'${op.optString("op")}'（可用 set/remove/insert/move/bg）",
                )
            }
        }
        // ⚠️ insert/move 走快照重排会产出新 JSONArray：必须挂回 root 再输出，
        //   否则 root.toString() 仍是旧数组（单测抓出过——insert 后元素数不变）
        root.put("scene", scene)
        return root.toString()
    }

    /** 编辑目标定位（ops 内 target 公共逻辑）：id（元素 "eid" 字段）优先，index 兜底；都缺=拒绝 */
    private fun targetIndex(scene: JSONArray, op: JSONObject, opIdx: Int): Int {
        if (op.has("id")) {
            val id = op.optString("id").trim()
            if (id.isNotEmpty()) {
                for (i in 0 until scene.length()) {
                    if (scene.optJSONObject(i)?.optString("eid") == id) return i
                }
                throw IllegalArgumentException(
                    "ops[$opIdx] 找不到 eid=\"$id\" 的元素（元素须带 \"eid\":\"$id\" 才能按 id 定位；或改用 index）",
                )
            }
        }
        if (op.has("index")) {
            val n = op.optInt("index", -1)
            if (n < 0 || n >= scene.length()) {
                throw IllegalArgumentException("ops[$opIdx] index=$n 越界（当前 ${scene.length()} 个元素，0..${scene.length() - 1}）")
            }
            return n
        }
        throw IllegalArgumentException("ops[$opIdx] 缺定位（id 或 index）")
    }

    /** JSONArray → 可变快照（重排用；元素引用原样保留） */
    private fun JSONArray.elementsSnapshot(): MutableList<Any?> =
        (0 until length()).map { opt(it) }.toMutableList()

    /** 快照 → JSONArray（put(Object) 尾插） */
    private fun rebuild(list: List<Any?>): JSONArray = JSONArray().apply { list.forEach { put(it) } }

    /**
     * action=edit 执行链：底稿（显式 scene 或上一次设计）→ [applyEditOps] → 统一解析校验
     * （含部件物化）→ 记为新当前设计 → 刷新预览卡 + 附渲染帧给模型自查。
     * 与 preview 同一出口：edit 后 try/apply/save 不传 scene 即零出入沿用。
     */
    private fun editScene(context: Context, args: JSONObject): String {
        val ops = args.optJSONArray("ops")
        if (ops == null || ops.length() == 0) {
            return "缺 ops 字段（编辑操作数组）。示例：{\"action\":\"edit\",\"ops\":[{\"op\":\"set\",\"id\":\"moon\",\"fields\":{\"opacity\":0.6}}]}"
        }
        val base = pickSceneJson(args, lastSceneJson(context))
            ?: return "没有可编辑的设计：先 action=preview 设计一个，或显式传 scene 作为编辑底稿（如 load 回来的主题原文）。"
        val edited = try {
            applyEditOps(base, ops)
        } catch (e: IllegalArgumentException) {
            return "编辑未生效（原设计保持不变）：${e.message}"
        }
        // 复用统一解析链（校验 + 部件物化）：编辑产物不合法同样会被拒，错误原文回给模型
        val holder = JSONObject().put("scene", edited)
        val (scene, sendable) = resolveAndParseScene(context, holder)
            ?: return lastParseError ?: "编辑后的场景不合法"
        // 记忆物化产物（自包含）：edit 的 eid/index 定位空间与模型写的一致——materializeParts
        // 只把 use:"part:x" 改写成 "__part_x" 并追加宏体，**不动 scene 数组的长度与顺序**，
        // 故「模型数的第 n 个元素」= 「底稿的第 n 个元素」（HudSceneEditTest 钉住该不变式）
        rememberScene(context, sendable)
        HudDataHub.setCollectorDemand(sendable)
        postPreviewToChat(context, sendable)
        val lookNote = attachFrame(context, scene, lookTimeOf(args), single = args.has("t"))
        return "已按 ${ops.length()} 个操作更新场景，预览卡已刷新。" + lookNote +
            "要试戴用 action=try，满意后 action=apply 常驻（都无需重传 scene）。"
    }

    // ── part_save / part_list（v3 部件积累机制，docs/hud-dsl-framework.md 决策 1）──

    /**
     * 抽取部件：把场景里值得复用的一组元素存为带参部件（同名覆盖）。
     * 完整校验在部件被场景引用时发生（parse 期展开）；这里做定义级校验（名字/非空/p.* 规则）。
     */
    private fun savePart(context: Context, args: JSONObject): String {
        val name = args.optString("part").trim()
        val elements = args.optJSONArray("elements")
        if (name.isEmpty()) return "缺 part 字段（部件名，[a-z] 开头小写字母/数字/下划线 ≤16，如 rain、eye_core）"
        if (elements == null) {
            return "缺 elements 字段（部件元素数组）：从当前设计里抽取值得复用的一组元素，" +
                "字段值可写 \"p.名字|缺省\" 做参数化（与宏参数机制通用），如 " +
                "[{\"type\":\"text\",\"content\":\"7\",\"x\":\"p.x\",\"y\":\"expr:(t*p.v)%h\",\"size\":14}]"
        }
        return try {
            val p = HudParts.save(context, name, elements)
            "部件「part:${p.name}」已保存（${p.elements.length()} 个元素）。" +
                "后续场景用 {\"type\":\"use\",\"use\":\"part:${p.name}\",\"p\":{...}} 引用（未提供的参数用定义里的缺省）；" +
                "action=part_list 可查看已有部件。"
        } catch (e: IllegalArgumentException) {
            "部件保存失败：${e.message}"
        }
    }

    private fun listParts(context: Context): String {
        val parts = HudParts.list(context)
        if (parts.isEmpty()) {
            return "部件库为空。设计中发现值得复用的元素组合时，用 action=part_save（part + elements）" +
                "抽取为带参部件，后续场景以 part:名字 复用。"
        }
        return "已有 ${parts.size} 个部件：\n" + parts.joinToString("\n") { p ->
            "- part:${p.name}（${p.elements.length()} 个元素；{\"type\":\"use\",\"use\":\"part:${p.name}\",\"p\":{...}} 引用）"
        }
    }

    // ── hide ─────────────────────────────────────────────────────

    /** 下发 hide 指令（工具 hide action 与 HUD 主题管理页共用）；true = 已送达 */
    internal fun hideHud(context: Context): Boolean {
        val ok = sendToGlasses(context, "hide", "") == GlassesPush.OK
        if (ok) {
            HudThemeStore.setActiveId(context, null)
            // P1-2：HUD 收起 ⇒ 停采集器并清数据（眼镜上已无绑定元素）
            HudDataHub.hudHidden()
        }
        return ok
    }

    private fun hide(context: Context): String =
        when (sendToGlasses(context, "hide", "")) {
            GlassesPush.OK -> {
                HudDataHub.hudHidden()
                "已收起眼镜端 HUD。"
            }
            else -> "已发送收起指令，但眼镜可能未连接；若 HUD 仍在请稍后重试。"
        }

    // ── hud_display：工具结果上屏（tool_result 键 + ext.* 动态键）────────────────

    /**
     * 把实时数据写入 HudDataHub：text → tool_result 键、data → ext.* 动态键（短名自动加前缀）。
     * 数据经 TOPIC_HUD_DATA 事件下行，已 apply 场景中绑定相应键的元素即时更新；
     * 手机预览卡取 HudDataHub.current() 同步可见。眼镜未连接时数据暂存 hub（只影响预览），
     * 如实回报，不假装已上屏。
     *
     * text 兼容语义：传了（含空串）就写 tool_result（空串=清除）；不传就不动它 ——
     * 模型只更新 ext 数据时不会误清 tool_result。
     */
    private fun pushHudData(args: JSONObject): String {
        val hasText = args.has("text")
        val text = if (hasText) args.optString("text").trim() else null
        val data = args.optJSONObject("data")
        if (!hasText && data == null) {
            return "缺参数：text（tool_result 短文本）或 data（ext.* 动态键批量写入）至少给一个"
        }
        if (hasText && text!!.length > HudDsl.MAX_TEXT_CHARS) {
            return "text 过长（${text.length} > ${HudDsl.MAX_TEXT_CHARS} 字符），请精简后重试"
        }
        // data 先整批预校验（长度+键名，任一项非法即短路返回，避免半套数据上屏）；
        // 数量上限依赖 hub 内存量，写入时仍可能失败——届时如实回报（text 可能已写入）
        if (data != null && data.length() > 0) {
            for (k in data.keys()) {
                val v = data.optString(k)
                if (v.trim().length > HudDsl.MAX_TEXT_CHARS) {
                    return "data.$k 值过长（${v.trim().length} > ${HudDsl.MAX_TEXT_CHARS} 字符），请精简后重试"
                }
                if (!HudDsl.isExtKey(HudDsl.EXT_PREFIX + k)) {
                    return "data 键名非法：$k（短名限小写字母开头，小写字母/数字/下划线 ≤16 字符，如 mood/focus_min）"
                }
            }
        }
        // P1-2：hud_display 是一次 HUD 活动 ⇒ 刷新采集窗口（不改绑定需求）
        HudDataHub.touchHudActivity()
        if (hasText) HudDataHub.updateToolResult(text!!)
        val written = ArrayList<String>()
        if (data != null) {
            for (k in data.keys()) {
                val err = HudDataHub.updateExt(HudDsl.EXT_PREFIX + k, data.optString(k))
                if (err != null) return "已写入 text，但 data.$k 失败：$err"
                written.add(HudDsl.EXT_PREFIX + k)
            }
        }
        return buildString {
            if (hasText) append(if (text!!.isEmpty()) "已清除 HUD 上的工具结果文本。" else "已上屏：tool_result 已实时更新。")
            if (written.isNotEmpty()) {
                if (hasText) append(" ")
                append("已写入动态键：${written.joinToString()}。")
            }
            val live = GlassesHandshake.supports(LinkProtocol.Cap.HUD) == true &&
                GlassToolConfirmChannel.global.liveSession() != null
            if (!live) append("眼镜未连接：数据已暂存（重连后自动补发），手机预览实时可见。")
        }.ifEmpty { "已写入 HUD 数据。" }
    }

    /**
     * 设置页「HUD 主题管理」的「应用」按钮复用：把主题 DSL 以 apply 常驻下发。
     * 返回 null = 成功；非 null = 用户可读的失败原因（toast 用）。
     * [themeId] 非空 = 本次 apply 来自主题管理（成功后记为 active，管理页「应用」切「停止」）。
     */
    internal fun applyDsl(context: Context, dslJson: String, themeId: String? = null): String? {
        // P1-2：按场景绑定键声明采集需求（主题管理页应用 + HudThemeScheduler 定时/情景联动共用入口）
        HudDataHub.setCollectorDemand(dslJson)
        // 主题路径先回灌图片（登记表 + 眼镜端缓存），主题 DSL 的 image 引用继续有效
        if (themeId != null) restoreThemeImages(context, themeId)
        return when (sendToGlasses(context, "apply", dslJson)) {
            GlassesPush.OK -> {
                HudThemeStore.setActiveId(context, themeId)
                null
            }
            GlassesPush.NOT_CONNECTED -> "眼镜未连接"
            GlassesPush.APP_NOT_READY -> "眼镜端 RokidLink 未就绪"
            GlassesPush.UNSUPPORTED -> "眼镜端版本过旧，不支持 HUD"
            GlassesPush.FAILED -> "下发失败，请重试"
        }
    }

    // ── hud_image：HUD 主视觉图片登记 ────────────────────────────

    /** 登记图最长边（240px 足够 HUD 主视觉：240×240×4×4 ≈ 0.9MB 双端内存上限） */
    private const val MAX_IMAGE_SIDE = 240

    /** 已登记图片表（id→位图）：HudDsl.MAX_IMAGES 槽 LRU，新登记顶掉最旧（旧 id 过期） */
    private val imageLock = Any()
    private val registeredImages = LinkedHashMap<String, Bitmap>()
    private var imageSeq = 0

    /**
     * 眼镜端图片缓存镜像（4 槽 LRU）：主题应用时据此**跳过眼镜端还持有的图**，
     * 场景不再排在图片重传后面 —— 2026-10-25「主题刷新慢」的修复主体。
     * 正确性契约（为何敢跳过）见 [GlassesImageCacheMirror] 类注释。
     */
    private val glassesImageMirror = GlassesImageCacheMirror()

    /** glass_hud parse 校验用：当前登记的 id 集（未登记的 image 元素会被拒） */
    private fun registeredImageIds(): Set<String> = synchronized(imageLock) { registeredImages.keys.toSet() }

    /** 预览卡渲染 image 元素时取登记位图（主线程读 / worker 线程写，锁保护） */
    internal fun imageFor(id: String): Bitmap? = synchronized(imageLock) { registeredImages[id] }

    private fun executeHudImage(context: Context, args: JSONObject): String {
        val raw = args.optString("image").trim()
        if (raw.isEmpty()) return "缺 image 字段（图片 URL、本地路径或 base64）"
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val bmp = downloadBitmap(raw)
                ?: return "图片下载失败：${raw.take(160)}（检查 URL 可访问性，或改传本地路径/base64）"
            return registerHudImage(context, bmp)
        }
        // 本地路径（2026-10-21 新增）：用户在对话里发过的图，其 file:// 路径随该轮用户消息
        // 一起给模型（见 ChatScreen.sendWithAttachments）—— 手机端直接读文件，不用 base64。
        if (raw.startsWith("file://") || raw.startsWith("/")) {
            val bmp = decodeLocalBitmap(raw.removePrefix("file://"))
                ?: return "本地图片读取失败：${raw.take(160)}（确认路径存在、为 JPEG/PNG 且不过大）"
            return registerHudImage(context, bmp)
        }
        val b64 = raw.substringAfter("base64,", raw)
        val bytes = runCatching { Base64.decode(b64, Base64.NO_WRAP or Base64.NO_CLOSE) }
            .getOrElse { return "image 不是合法 base64：${it.message?.take(120)}" }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: return "图片解码失败：数据不是受支持的图片格式（JPEG/PNG）"
        return registerHudImage(context, bmp)
    }

    /**
     * 本地图片解码（[executeHudImage] 的本地路径分支，2026-10-21 新增）。
     *
     * 先量边界再采样：相册原图动辄几千 px，直接全量 decode 会 OOM —— 与
     * [com.rokidlab.phone.store.ChatAttachments] 读图同思路，`inSampleSize` 降到
     * 长边 ≤2048 再全解码（后续 [registerHudImage] 还会统一缩到 240px）。
     * >32MB 直接拒（防异常大文件把 IO 线程拖死）。
     */
    private fun decodeLocalBitmap(path: String): Bitmap? = runCatching {
        val file = java.io.File(path)
        if (!file.isFile || file.length() > 32L * 1024 * 1024) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /** URL 下载（8s 超时，>8MB 拒绝防 OOM）；任何失败返回 null，由调用方报错 */
    private fun downloadBitmap(url: String): Bitmap? = runCatching {
        // 走 NetGuard（2026-10-25）：cheatsheet 开始引导模型把网页里的图片 URL 传进来，
        // 下载不能再裸连 —— 否则页面里一个指向内网/眼镜 WebServer 的 img 就成了
        // 审批闸门的旁路（NetGuard 逐跳校验重定向 + 拒绝内网/回环）。
        val conn = NetGuard.open(url, "GET", mapOf("User-Agent" to HUD_IMAGE_UA), 8000, 8000)
        try {
            if (conn.contentLength > 8 * 1024 * 1024) {
                null
            } else {
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }.getOrNull()

    /** hud_image 下载用的 UA（与 WebTools 同款桌面 Chrome，避免站点按默认 UA 拒载） */
    private const val HUD_IMAGE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    /** 缩放→JPEG→Base64→登记→推眼镜端（先资源后场景）；返回面向模型的结果文本 */
    private fun registerHudImage(context: Context, src: Bitmap): String {
        // 长边缩放 → JPEG(80) → Base64 NO_WRAP（换行会破坏载荷，与 ChartGlassPush 同因）
        val scaled = if (maxOf(src.width, src.height) <= MAX_IMAGE_SIDE) {
            src
        } else {
            val ratio = MAX_IMAGE_SIDE.toFloat() / maxOf(src.width, src.height)
            Bitmap.createScaledBitmap(
                src,
                (src.width * ratio).toInt().coerceAtLeast(1),
                (src.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        }
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        val jpegBytes = out.toByteArray()
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val id: String
        synchronized(imageLock) {
            imageSeq += 1
            id = "img$imageSeq"
            registeredImages[id] = scaled
            while (registeredImages.size > HudDsl.MAX_IMAGES) {
                registeredImages.entries.iterator().let { it.next(); it.remove() }
            }
        }
        val push = sendImageToGlasses(context, id, b64)
        // 推送成功即记入眼镜端缓存镜像 —— 之后引用同一张图的主题应用可跳过重传
        if (push == GlassesPush.OK) glassesImageMirror.record(id, jpegBytes.contentHashCode())
        val note = when (push) {
            GlassesPush.OK -> "图片已同步下发眼镜端。"
            GlassesPush.NOT_CONNECTED -> "眼镜未连接，图片暂未下发（连接后重新调 hud_image 一次即可）。"
            GlassesPush.UNSUPPORTED -> "眼镜端版本过旧不支持 HUD 图片，手机端登记不受影响（预览正常）。"
            else -> "图片下发眼镜端失败，手机端登记不受影响；预览正常。"
        }
        return "已登记 HUD 图片：id=$id，显示尺寸 ${scaled.width}x${scaled.height}。$note\n" +
            "下一步：在 glass_hud 的 scene 里引用 {\"type\":\"image\",\"id\":\"$id\",\"x\":0,\"y\":0,\"w\":..,\"h\":..}" +
            "（坐标是中心原点：x,y=框中心相对画面中心的偏移，居中就写 0,0（full 画布中心），不是 240,320；w/h 为显示框，图按 contain 居中适配；支持 spin/scale/glow/pulse/fade，不支持 orbit/dashFlow）。"
    }

    /** 下发图片资源（先资源后场景；不做 ensureGlassesLinkRunning 兜底——未连接时登记照常成立） */
    private fun sendImageToGlasses(context: Context, id: String, b64: String): GlassesPush {
        if (GlassesHandshake.supports(LinkProtocol.Cap.HUD) == false) return GlassesPush.UNSUPPORTED
        val session = GlassToolConfirmChannel.global.liveSession() ?: return GlassesPush.NOT_CONNECTED
        val link = session.cxrLink ?: return GlassesPush.NOT_CONNECTED
        return runCatching {
            val caps = Caps()
            caps.write(AiChannel.CMD_HUD_IMAGE)
            caps.write(AiChannel.SCHEMA_VERSION.toString())
            caps.write(id)
            caps.write(b64)
            val r = session.rawSendCustomCmd(link, AiChannel.TOPIC_HUD_IMAGE, caps)
            Log.i(TAG, "push hud_image id=$id b64Len=${b64.length} -> $r")
            if (r == 0) GlassesPush.OK else GlassesPush.FAILED
        }.onFailure { Log.w(TAG, "push hud_image failed: ${it.message}") }
            .getOrDefault(GlassesPush.FAILED)
    }

    /** 单段视频体积上限（10MB）：VP9 透明 webm 实测 400–600KB/段，超限多半是拿错了文件 */
    private const val MAX_VIDEO_BYTES = 10L * 1024 * 1024

    /** 片间节流（ms）：CXR 是串行链，紧循环直发 ~135 片容易打满队列（AIUI sourceStream 片少未暴露） */
    private const val VIDEO_CHUNK_INTERVAL_MS = 15L

    /** 桌宠一次性动作播完后回待机的延时（webm 时长解析不可靠，取保守值） */
    private const val ACTION_RETURN_MS = 4_000L

    /** 已登记视频的 id 序号与 LRU（眼镜端同款 2 槽；id 失效语义与 hud_image 一致） */
    private val videoLock = Any()
    private val registeredVideos = LinkedHashMap<String, String>() // id -> 本地源路径
    private var videoSeq = 0

    // ── 桌宠自动轮播（2026-11-26）：像手机端 client.js 一样随机换动作 ──────────
    /** 轮播节奏：回 idle 后静置多久再抽下一个。每轮要重推动作+idle 两段 webm（约 270 片），
     *  CXR 串行链不宜太密 —— 10s 静置约 18s 一轮，既有变化又不打满队列。 */
    private const val PET_IDLE_GAP_MS = 10_000L
    /** 单次动作的观看时长（回 idle 的延时；webm 多为 8–10s） */
    private const val PET_ACTION_VIEW_MS = 8_000L

    /** 世代计数：每次启动/停止自增，旧循环的回调靠它自我失效（防取消后复燃） */
    private var petAutoGen = 0
    private val petAutoHandler = Handler(Looper.getMainLooper())
    /** 随机源（仅主线程访问）与上一个动作名（避免连续重复同一个） */
    private val petRandom = java.util.Random()
    private var petLastAction: String? = null

    /** 停掉桌宠自动轮播：世代自增使在途回调失效；手动动作/其他 HUD 操作时调用 */
    private fun stopPetAutoPlay() {
        petAutoGen += 1
        petLastAction = null
    }

    /**
     * 抽取本拍要播的动作名（纯函数，单测可覆盖）。
     * [roll] = 0..99 的权重骰：>=25 才播动作，其余本拍只待机（模拟 client.js idle 高权重）。
     * 排除上一个动作避免连续重复；空池/只待机返回 null。
     */
    internal fun pickPetActionName(
        names: List<String>,
        lastAction: String?,
        roll: Int,
        pick: Int,
    ): String? {
        if (roll < 25 || names.isEmpty()) return null
        val pool = if (lastAction == null) names else names.filter { it != lastAction }
        if (pool.isEmpty()) return null
        return pool[Math.floorMod(pick, pool.size)]
    }

    /**
     * 启动桌宠自动轮播：从当前皮肤的中文动作池按权重随机抽一个推到眼镜试播，
     * [PET_ACTION_VIEW_MS] 后回 idle，再静置 [PET_IDLE_GAP_MS] 抽下一个，如此往复。
     * 逻辑放在手机端（眼镜只是显示器），对齐桌宠 client.js 的 animationWeights 思路：
     * idle 高权重时只回待机不插播，其余权重抽动作；不重复上一个动作。
     */
    private fun startPetAutoPlay(context: Context, assets: PetAssets) {
        val gen = ++petAutoGen
        val appCtx = context.applicationContext
        fun scheduleNext(delayMs: Long) {
            petAutoHandler.postDelayed({
                if (gen != petAutoGen) return@postDelayed // 已被取消/被新循环取代
                tickPetAuto(appCtx, assets, gen) { d -> scheduleNext(d) }
            }, delayMs)
        }
        scheduleNext(PET_IDLE_GAP_MS)
    }

    /** 轮播一拍：抽动作（可能决定本拍只待机）→推 try→延时回 idle→排下一拍 */
    private fun tickPetAuto(
        context: Context,
        assets: PetAssets,
        gen: Int,
        next: (Long) -> Unit,
    ) {
        val animDir = assets.animDir
        val files = animDir?.listFiles { f -> f.isFile && f.name.endsWith(".webm", true) }
            ?.map { it.name.removeSuffix(".webm") } ?: emptyList()
        // 权重：25% 本拍只待机（模拟 client.js idle 高权重），其余抽一个动作；不重复上一个
        val action = pickPetActionName(
            files, petLastAction, petRandom.nextInt(100), petRandom.nextInt(Int.MAX_VALUE),
        )
        if (action == null) {
            next(PET_IDLE_GAP_MS) // 本拍纯待机/无可用动作，稍后再抽
            return
        }
        val file = java.io.File(animDir, "$action.webm")
        val id = registerAndPushWebm(context, file) ?: run {
            Log.w(TAG, "petAuto: push action failed ${file.name}")
            next(PET_IDLE_GAP_MS)
            return
        }
        petLastAction = action
        // 试播动作（try 不顶掉常驻语义，但眼镜端是单场景，try 会替换当前 apply；
        // 到期回 idle 由本轮播统一负责，不再走 scheduleReturnToIdle 以免双重定时器）
        val r = pushVideoScene(context, id, loop = false, apply = false)
        if (r != GlassesPush.OK) {
            Log.w(TAG, "petAuto: scene failed ${pushNote(r)}")
        }
        petAutoHandler.postDelayed({
            if (gen != petAutoGen) return@postDelayed
            // 回 idle 常驻
            assets.idle?.let { idle ->
                val idleId = registerAndPushWebm(context, idle)
                if (idleId != null) pushVideoScene(context, idleId, loop = true, apply = true)
            }
            next(PET_IDLE_GAP_MS)
        }, PET_ACTION_VIEW_MS)
    }

    /**
     * hud_video（2026-11-26）：读本地透明 webm → base64 → 按 [AiChannel.VIDEO_CHUNK_CHARS]
     * 分片逐片下发（TOPIC_HUD_VIDEO）→ 眼镜端攒齐落盘 hud_videos/<id>.webm。
     * 只收本地路径：视频体积大，走 URL/下载链路既慢又难鉴权；桌宠动画等资源本来就在本机。
     */
    private fun executeHudVideo(context: Context, args: JSONObject): String {
        val raw = args.optString("video").trim()
        if (raw.isEmpty()) return "缺 video 字段（本地 webm 文件路径）"
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            return "不支持 http(s) 地址：视频体积大，请改传本地文件路径（如桌宠皮肤 assets/webm/ 下的动画文件）"
        }
        val path = raw.removePrefix("file://")
        val file = java.io.File(path)
        if (!file.isFile) return "本地视频不存在：$path"
        if (file.length() > MAX_VIDEO_BYTES) {
            return "视频过大（${file.length() / 1024}KB > ${MAX_VIDEO_BYTES / 1024}KB）：请换更短的动画片段"
        }
        val bytes = runCatching { file.readBytes() }.getOrElse {
            return "视频读取失败：${it.message?.take(120)}"
        }
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val id: String
        synchronized(videoLock) {
            videoSeq += 1
            id = "vid$videoSeq"
            registeredVideos[id] = file.absolutePath
            while (registeredVideos.size > HudDsl.MAX_VIDEOS) {
                registeredVideos.entries.iterator().let { it.next(); it.remove() }
            }
        }
        val push = sendVideoToGlasses(context, id, b64)
        val note = when (push) {
            GlassesPush.OK -> "视频已分片下发眼镜端。"
            GlassesPush.NOT_CONNECTED -> "眼镜未连接，视频暂未下发（连接后重新调 hud_video 一次即可）。"
            GlassesPush.UNSUPPORTED -> "眼镜端版本过旧不支持 HUD 视频，手机端登记不受影响。"
            else -> "视频下发眼镜端失败（分片中途可能缺失），请重调一次 hud_video。"
        }
        return "已登记 HUD 视频：id=$id（${file.name}，${bytes.size / 1024}KB，${b64.length / AiChannel.VIDEO_CHUNK_CHARS + 1} 片）。$note\n" +
            "下一步：在 glass_hud 的 scene 里引用 {\"type\":\"video\",\"id\":\"$id\",\"x\":0,\"y\":0,\"w\":..,\"h\":..}" +
            "（坐标语义与 image 相同：x,y=框中心相对画面中心的偏移，居中写 0,0；可选 loop:true 循环、speed:0.5~2 变速；" +
            "视频元素也支持 expr: 逐帧动画——如 x:\"expr:sin(t*0.4)*100\" 让它来回溜达）。"
    }

    /**
     * 分片下发视频资源（先资源后场景，与 [sendImageToGlasses] 同因必须保序）。
     * 逐片 [AiChannel.encodeHudVideo] → TOPIC_HUD_VIDEO；任一片失败即中止（眼镜端缺片不落盘，重推即可）。
     */
    private fun sendVideoToGlasses(context: Context, id: String, b64: String): GlassesPush {
        if (GlassesHandshake.supports(LinkProtocol.Cap.HUD) == false) return GlassesPush.UNSUPPORTED
        val session = GlassToolConfirmChannel.global.liveSession() ?: return GlassesPush.NOT_CONNECTED
        val link = session.cxrLink ?: return GlassesPush.NOT_CONNECTED
        return runCatching {
            val chunks = AiChannel.chunkBase64(b64, AiChannel.VIDEO_CHUNK_CHARS)
            var sent = 0
            for ((idx, piece) in chunks.withIndex()) {
                val caps = Caps()
                for (f in AiChannel.encodeHudVideo(id, idx, chunks.size, piece)) caps.write(f)
                val r = session.rawSendCustomCmd(link, AiChannel.TOPIC_HUD_VIDEO, caps)
                if (r != 0) {
                    Log.w(TAG, "push hud_video id=$id chunk $idx/${chunks.size} -> $r（中止）")
                    return GlassesPush.FAILED
                }
                sent += 1
                if (VIDEO_CHUNK_INTERVAL_MS > 0 && idx < chunks.size - 1) {
                    Thread.sleep(VIDEO_CHUNK_INTERVAL_MS)
                }
            }
            Log.i(TAG, "push hud_video id=$id chunks=$sent b64Len=${b64.length} -> OK")
            GlassesPush.OK
        }.onFailure { Log.w(TAG, "push hud_video failed: ${it.message}") }
            .getOrDefault(GlassesPush.FAILED)
    }

    // ── 桌宠一键上眼镜（2026-11-26）──────────────────────────────────
    // 用户口径：说一句「把宠物弄到眼镜」就显示、「让宠物跳个舞」就做动作。
    // 这两条把 hud_video（资源）+ glass_hud（场景）两步合成一步，避免让模型手拼 DSL。
    // 资源全部来自当前激活皮肤的本地 webm（已导入、已归一化），零网络、零外部内容。

    /** 桌宠动画资源定位结果：idle 待机 webm + 中文名动画池目录（可能 null） */
    private data class PetAssets(
        val idle: java.io.File?,
        val animDir: java.io.File?,
        val skinName: String,
    )

    /**
     * 定位当前激活桌宠的资源。两条来源（对齐 [PetSkinStore] 已归一化的结构）：
     *  1. `videos["idle"]` —— 五相位归一化资源（所有皮肤都有，稳定）
     *  2. 宿主共享盘 `dsh-host/<skinId>/assets/webm/` —— dsh 官方 106 个中文名动画池（ pet_action 用）
     * 两个来源都只在 App 已导入的本地文件里找，绝不扫外部存储任意路径。
     */
    private fun resolvePetAssets(context: Context): PetAssets {
        val skin = PetSkinStore.activeSkin ?: run {
            PetSkinStore.loadActive(context)
            PetSkinStore.activeSkin
        }
        val idle = skin?.videos?.get("idle")?.let { java.io.File(it).takeIf { f -> f.isFile } }
        val hostRoot = java.io.File(ProotShell.shareStatus(context).hostPath, "dsh-host")
        val animDir = skin?.id?.let { id ->
            java.io.File(java.io.File(hostRoot, id), "assets/webm").takeIf { it.isDirectory }
        }
        return PetAssets(idle, animDir, skin?.name ?: "默认桌宠")
    }

    /** 按中文动作名在动画池里找 webm：精确 > 包含 > 被包含，避免"舞"匹配到一堆 */
    private fun findActionFile(dir: java.io.File?, action: String): java.io.File? {
        if (dir == null || action.isBlank()) return null
        val want = action.trim().removeSuffix(".webm")
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".webm", true) } ?: return null
        val exact = files.firstOrNull { it.name.removeSuffix(".webm") == want }
        if (exact != null) return exact
        val contains = files.filter { it.name.contains(want, true) }
        if (contains.size == 1) return contains.first()
        // 动作名被文件名包含（用户说"女仆舞"，文件名"优雅女仆舞"）
        val reverse = files.filter { want.contains(it.name.removeSuffix(".webm"), true) }
        return reverse.singleOrNull()
    }

    /** 分配 video id + 读字节 + 分片推送（复用 [executeHudVideo] 同款链路），返回 id；失败 null */
    private fun registerAndPushWebm(context: Context, file: java.io.File): String? {
        if (!file.isFile || file.length() > MAX_VIDEO_BYTES) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val id = synchronized(videoLock) {
            videoSeq += 1
            val v = "vid$videoSeq"
            registeredVideos[v] = file.absolutePath
            while (registeredVideos.size > HudDsl.MAX_VIDEOS) {
                registeredVideos.entries.iterator().let { it.next(); it.remove() }
            }
            v
        }
        return if (sendVideoToGlasses(context, id, b64) == GlassesPush.OK) id else null
    }

    /**
     * 拼一个 video HUD 场景并 apply 常驻/try 试播。
     * 尺寸按桌宠 webm 的原生 16:9 + DSL 设计空间 480×640 取满宽：w=480 h=270。
     * 旧版 200×130（≈1.54）比 16:9 更方，contain 后上下留白 —— 绿屏上就是「绿色边框」。
     * 2026-11-26 起眼镜端把视频画进 DSL 画布（不再是独立浮层），满宽无留白。
     */
    private fun pushVideoScene(context: Context, id: String, loop: Boolean, apply: Boolean): GlassesPush {
        val el = JSONObject()
            .put("type", "video").put("id", id)
            .put("x", 0).put("y", 0).put("w", 480).put("h", 270)
            .put("loop", loop)
        val dsl = JSONObject().put("v", 1)
            .put("scene", org.json.JSONArray().put(el)).toString()
        return sendToGlasses(context, if (apply) "apply" else "try", dsl)
    }

    /** toast/日志用：推眼镜失败原因 */
    private fun pushNote(r: GlassesPush): String = when (r) {
        GlassesPush.OK -> ""
        GlassesPush.NOT_CONNECTED -> "眼镜未连接，请连上后重试"
        GlassesPush.APP_NOT_READY -> "眼镜端 RokidLink 未就绪"
        GlassesPush.UNSUPPORTED -> "眼镜端版本过旧，不支持 HUD 视频"
        else -> "下发失败，请重试"
    }

    /** 播完自动回待机：延时重推 idle 场景（一次性动作场景是 try，几秒后 apply 回 idle） */
    private fun scheduleReturnToIdle(context: Context, idleFile: java.io.File) {
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching {
                val id = registerAndPushWebm(context, idleFile) ?: return@postDelayed
                pushVideoScene(context, id, loop = true, apply = true)
                Log.i(TAG, "pet_action: returned to idle scene id=$id")
            }.onFailure { Log.w(TAG, "pet_action return-to-idle failed: ${it.message}") }
        }, ACTION_RETURN_MS)
    }

    /** 取当前桌宠 → 推 idle 到眼镜常驻 */
    private fun executePetToGlasses(context: Context): String {
        val assets = resolvePetAssets(context)
        val idle = assets.idle ?: return "当前桌宠没有可用的待机动画（idle webm），请先确认桌宠已正确导入。" +
            "皮肤：${assets.skinName}"
        val id = registerAndPushWebm(context, idle)
            ?: return "桌宠视频推送失败（${pushNote(GlassesPush.FAILED)}）；文件：${idle.name}"
        val r = pushVideoScene(context, id, loop = true, apply = true)
        val note = pushNote(r)
        return if (note.isEmpty()) {
            // 启动随机轮播（像手机桌宠一样自己换动作），有动作池才轮得起来
            if (assets.animDir?.isDirectory == true) startPetAutoPlay(context, assets)
            "已把「${assets.skinName}」送到眼镜，正在循环播放待机动画。" +
                if (assets.animDir?.isDirectory == true) " 它会像在手机上一样，每隔几秒随机换一个动作。" else ""
        } else {
            "视频已登记，但场景下发失败：$note"
        }
    }

    /** 按动作名推一次性动画，播完回待机；不传 action 时给出可用动作清单 */
    private fun executePetAction(context: Context, args: JSONObject): String {
        val assets = resolvePetAssets(context)
        val action = args.optString("action").trim()
        if (action.isEmpty()) {
            val names = assets.animDir?.listFiles { f -> f.isFile && f.name.endsWith(".webm", true) }
                ?.map { it.name.removeSuffix(".webm") }?.sorted() ?: emptyList()
            return if (names.isEmpty()) {
                "当前桌宠「${assets.skinName}」没有中文名动画池。可以说「把宠物弄到眼镜」先看待机形象。"
            } else {
                "「${assets.skinName}」支持 ${names.size} 个动作。请说一个名字，例如「${names.first()}」。\n" +
                    names.joinToString("、")
            }
        }
        val file = findActionFile(assets.animDir, action)
            ?: return "没找到动作「$action」。可以说「让宠物做动作」不带名字，我会列出全部可用动作。"
        val id = registerAndPushWebm(context, file)
            ?: return "动作视频推送失败，请重试。"
        val r = pushVideoScene(context, id, loop = false, apply = false)
        val note = pushNote(r)
        if (note.isNotEmpty()) return "动作视频已登记，但场景下发失败：$note"
        // 播完回待机（若当前皮肤有 idle）
        assets.idle?.let { scheduleReturnToIdle(context, it) }
        return "眼镜上的桌宠正在做「${file.name.removeSuffix(".webm")}」，稍后自动回到待机。"
    }

    /**
     * 主题应用路径的图片回灌（use/applyDsl 调用，先于场景下发）：
     *  1. 登记表回灌 —— 主题落盘图按**原 id** 解码回 4 槽 LRU（聊天预览卡渲染用）；
     *  2. 眼镜端补推 —— 落盘 JPEG 原字节零重压直推（TOPIC_HUD_IMAGE，先资源后场景）。
     *
     * ## 2026-10-25「主题刷新慢」修复：按镜像去重
     * 原来这里**每次应用都全量重推所有主题图**（每张 13–27KB Base64 走 CXR 串行链），
     * 场景被排在重传之后 —— 重复应用同一主题/主题间来回切时，绝大多数图眼镜端缓存里
     * 还在（4 槽 LRU），纯属浪费。现在经 [GlassesImageCacheMirror] 判定：
     *  - 眼镜端仍持有同内容图 → **跳过重传**，场景立即下发（提速的主体）；
     *  - 镜像没有 / 推送失败 / 眼镜端世代变化（重连/重启）→ 照常重推（失败方向只有
     *    「多推」，占位框风险为零）。
     * 推送失败不阻塞场景下发：眼镜端占位框兜底，重新应用一次主题即可恢复。
     */
    private fun restoreThemeImages(context: Context, themeId: String) {
        val files = HudThemeStore.themeImageFiles(context, themeId)
        if (files.isEmpty()) return
        synchronized(imageLock) {
            files.forEach { (id, bytes) ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { registeredImages[id] = it }
            }
            // 审计修 2026-10-26：进程重启后 imageSeq 归零，新登记 "imgN" 会撞按原 id 回灌的主题图槽；
            // 恢复主题图后把序号同步到已登记 imgN 的最大值
            registeredImages.keys.forEach { id ->
                if (id.startsWith("img")) {
                    id.substring(3).toIntOrNull()?.let { if (it > imageSeq) imageSeq = it }
                }
            }
            while (registeredImages.size > HudDsl.MAX_IMAGES) {
                registeredImages.entries.iterator().let { it.next(); it.remove() }
            }
        }
        // 眼镜端重连/重启会重新 HELLO ⇒ 世代变化即清镜像，本批次全量重推一次
        glassesImageMirror.onGeneration(GlassesHandshake.lastHelloAtMs)
        files.forEach { (id, bytes) ->
            val hash = bytes.contentHashCode()
            if (glassesImageMirror.has(id, hash)) {
                Log.i(TAG, "restore theme image $id skipped (glasses cache hit)")
                return@forEach
            }
            val r = sendImageToGlasses(context, id, Base64.encodeToString(bytes, Base64.NO_WRAP))
            if (r == GlassesPush.OK) glassesImageMirror.record(id, hash)
            else {
                glassesImageMirror.evict(id)
                Log.w(TAG, "restore theme image $id -> $r")
            }
        }
    }

    // ── 内部 ────────────────────────────────────────────────────

    /** 解析错误暂存（execute 单线程串行，无并发问题），把 [HudDsl] 的报错原文回给模型 */
    private var lastParseError: String? = null

    // ── lastScene：scene 省略时自动沿用上一次设计（2026-10-25）────────────

    /**
     * 上一次成功设计/预览/下发/保存/应用的 scene 原文（进程内缓存；文件见 [LAST_SCENE_FILE]）。
     *
     * 存在的理由：glass_hud 是无状态工具——scene 每次调用都要重传，而模型**重新生成**的
     * scene 与设计稿必然有出入（用户实测「设计好以后，预览/保存跟设计都会有出入」）。
     * 记住上一次的 scene 后，try/apply/save 不传 scene 即零出入沿用。
     */
    private var lastSceneDsl: String? = null

    /** lastScene 的落盘位置（app 重启后「保存」仍能沿用到上一次设计） */
    private const val LAST_SCENE_FILE = "hud_last_scene.json"

    /** 取上一次设计的 scene（内存优先，回退文件）；没有则 null */
    private fun lastSceneJson(context: Context): String? {
        lastSceneDsl?.let { return it }
        val fromDisk = runCatching {
            java.io.File(context.applicationContext.filesDir, LAST_SCENE_FILE)
                .takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }
        }.getOrNull()
        lastSceneDsl = fromDisk
        return fromDisk
    }

    /** 记住本次 scene（内存 + 落盘）；写盘失败不拦主流程（沿用是增强，不是必需） */
    private fun rememberScene(context: Context, dsl: String) {
        if (dsl.isBlank()) return
        lastSceneDsl = dsl
        runCatching {
            java.io.File(context.applicationContext.filesDir, LAST_SCENE_FILE).writeText(dsl)
        }
    }

    /**
     * 本次调用生效的 scene 原文：参数传了用传的（允许修改设计），没传沿用上一次。
     *
     * 纯函数 —— 单测直接钉行为（含「两者都没有」的 null 语义）。
     */
    internal fun pickSceneJson(args: JSONObject, last: String?): String? {
        val fromArgs = args.optString("scene").trim()
        if (fromArgs.isNotEmpty()) return fromArgs
        val lastTrimmed = last?.trim()
        return if (lastTrimmed.isNullOrEmpty()) null else lastTrimmed
    }

    /**
     * scene 漂移告警（2026-10-25 用户实测「说预览它却重新设计了一版」的机制兜底）。
     *
     * 根因：模型把「在眼镜预览」当成新创作请求，顺手重新生成了 scene（且被契约④
     * 多样性铁律推着换构图，正好换进黑名单套路）。提示词纪律是唯一防线但会失守，
     * 这里加第二道：try/apply/save 且本次**显式传了** scene 时，若与上一次设计
     * 结构差异大，在返回文案末尾提醒模型判断「用户是不是只想要动作、没想改设计」。
     *
     * 判据是**结构指纹**（元素 type 多重集合 + bg 键集合）的 Jaccard 相似度 <0.5，
     * 不是数值差异——坐标/透明度微调是正常迭代，不算漂移。解析失败一律 null
     * （宽容：宁可漏报也不误报，误报会干扰真正的修改请求）。
     */
    internal fun sceneDriftWarn(prevJson: String?, nextJson: String?): String? {
        val prev = prevJson?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val next = nextJson?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (prev == next) return null
        val a = runCatching { HudDsl.parse(prev) }.getOrNull() ?: return null
        val b = runCatching { HudDsl.parse(next) }.getOrNull() ?: return null
        val sim = jaccard(sceneFingerprint(a), sceneFingerprint(b))
        return if (sim < DRIFT_SIMILARITY_FLOOR) DRIFT_WARN else null
    }

    /** 结构指纹：元素 type 计数 + bg 启用特性（值不计——微调不算漂移） */
    private fun sceneFingerprint(s: HudDsl.Scene): Map<String, Int> {
        val fp = HashMap<String, Int>()
        s.elements.forEach { e ->
            fp[e.type] = (fp[e.type] ?: 0) + 1
        }
        if (s.scanline > 0f) fp["bg:scanline"] = 1
        if (s.grid > 0f) fp["bg:grid"] = 1
        if (s.gridOpacity > 0f) fp["bg:gridOpacity"] = 1
        return fp
    }

    private fun jaccard(a: Map<String, Int>, b: Map<String, Int>): Double {
        val keys = a.keys + b.keys
        if (keys.isEmpty()) return 1.0
        var inter = 0
        var union = 0
        keys.forEach { k ->
            inter += minOf(a[k] ?: 0, b[k] ?: 0)
            union += maxOf(a[k] ?: 0, b[k] ?: 0)
        }
        return if (union == 0) 1.0 else inter.toDouble() / union
    }

    private const val DRIFT_SIMILARITY_FLOOR = 0.5

    private const val DRIFT_WARN =
        "⚠️ scene 一致性提醒：本次 scene 与上一次设计的结构差异较大。" +
            "如果用户本轮只是想预览/试戴/保存同一个设计、并没有要求修改或更换设计，" +
            "请不传 scene 用同一个 action 重新调用（会自动沿用上一次设计，保证前后一致）；" +
            "如果用户确实要求了修改/更换设计，忽略本提示。"

    /** 解析并采纳本次 scene：参数优先、缺省沿用上一次；返回 (Scene, 生效的原文)，失败 null（错误已暂存） */
    private fun resolveAndParseScene(context: Context, args: JSONObject): Pair<HudDsl.Scene, String>? {
        val json = pickSceneJson(args, lastSceneJson(context))
        if (json.isNullOrEmpty()) {
            lastParseError = "缺 scene 字段（HUD 场景 DSL）。想沿用上一次的设计就直接不传 scene"
            return null
        }
        // v3 部件（docs/hud-dsl-framework.md 决策 1）：解析期从部件库展开 part: 引用做全量校验
        val parts = HudParts.loadAll(context)
        val scene = parseSceneJson(json, parts) ?: return null
        // 部件物化（「手机端展开、眼镜端零感知」）：生效原文 = 物化后的自包含 DSL——
        // lastScene 记忆 / 预览卡 / 主题库 / 眼镜下发全部只认普通宏，部件库只在解析期参与。
        val sendable = try {
            HudDsl.materializeParts(json, parts)
        } catch (e: IllegalArgumentException) {
            lastParseError = "场景 DSL 不合法：${e.message}。请修正后原样重试（不要改 action）。"
            return null
        }
        return scene to sendable
    }

    /** 解析 scene 原文（错误暂存 [lastParseError]，把 [HudDsl] 的报错原文回给模型自我修正） */
    private fun parseSceneJson(json: String, parts: Map<String, JSONArray>): HudDsl.Scene? {
        lastParseError = null
        return try {
            HudDsl.parse(json, registeredImages = registeredImageIds(), parts = parts)
        } catch (e: IllegalArgumentException) {
            lastParseError = "场景 DSL 不合法：${e.message}。请修正后原样重试（不要改 action）。"
            null
        }
    }

    /**
     * 预览卡进对话流（2026-10-20 方案 A）：不再落 PNG 静态图，imageUrl 走
     * `hud://<URL编码的 DSL>` 协议 —— [ChatImageCard] 分流到 [HudPreviewRoute] 实时
     * 渲染动画卡（与眼镜同源绘制）。复用图片消息的持久化/挂气泡/放大链路，模型零改动。
     */
    private fun postPreviewToChat(context: Context, dslJson: String) {
        val url = "hud://" + java.net.URLEncoder.encode(dslJson, "UTF-8")
        Handler(Looper.getMainLooper()).post {
            ChatStateHolder.addImage(
                isUser = false,
                imageUrl = url,
                caption = previewCaption(context),
            )
        }
    }

    private enum class GlassesPush { OK, NOT_CONNECTED, APP_NOT_READY, UNSUPPORTED, FAILED }

    /**
     * 下发 hud_ctrl（照 DisplayToolProvider.pushImageToGlasses 的链路与重试语义）：
     * 未握手先 ensureGlassesLinkRunning 拉一次再重试 —— RokidLink 进程不在 = 指令石沉大海。
     */
    private fun sendToGlasses(context: Context, action: String, dslJson: String): GlassesPush {
        // P0 显示调度：确认/选择题在场时压后 HUD 展示，避免盖住确认窗口。
        // ⚠️ hide 必须放行 —— 清场动作本身走的就是本函数，挡住它等于自锁。
        if (action != "hide" && !com.rokidlab.phone.glasses.GlassesDisplayGate.canShow(
                com.rokidlab.phone.glasses.GlassesDisplayGate.Layer.HUD
            )
        ) {
            Log.i(TAG, "hud push held back by display gate (action=$action)")
            return GlassesPush.APP_NOT_READY
        }
        var capSupport = GlassesHandshake.supports(LinkProtocol.Cap.HUD)
        if (capSupport == false) {
            Log.i(TAG, "glasses does not support hud_ctrl (old build)")
            return GlassesPush.UNSUPPORTED
        }
        var session = GlassToolConfirmChannel.global.liveSession()
        var link = session?.cxrLink
        if (session == null || link == null || capSupport == null) {
            if (ToolRegistry.ensureGlassesLinkRunning(context)) {
                runCatching { Thread.sleep(1500) }
                capSupport = GlassesHandshake.supports(LinkProtocol.Cap.HUD)
                session = GlassToolConfirmChannel.global.liveSession()
                link = session?.cxrLink
            }
        }
        if (session == null || link == null) {
            Log.i(TAG, "glasses not connected, skip hud push (capSupport=$capSupport)")
            return GlassesPush.NOT_CONNECTED
        }
        val target = link
        val targetSession = session
        return runCatching {
            val caps = Caps()
            caps.write(AiChannel.CMD_HUD_CTRL)
            caps.write(AiChannel.SCHEMA_VERSION.toString())
            caps.write(action)
            caps.write(dslJson)
            val r = targetSession.rawSendCustomCmd(target, AiChannel.TOPIC_HUD_CTRL, caps)
            Log.i(TAG, "push hud_ctrl action=$action jsonLen=${dslJson.length} -> $r")
            when {
                r == 0 -> GlassesPush.OK
                capSupport == null -> GlassesPush.APP_NOT_READY
                else -> GlassesPush.FAILED
            }
        }.onFailure { Log.w(TAG, "push hud_ctrl failed: ${it.message}") }
            .getOrDefault(GlassesPush.FAILED)
    }
}
