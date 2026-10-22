package com.rokidlab.phone.ai.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.rokid.cxr.Caps
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.GlassToolConfirmChannel
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.HudDataHub
import com.rokidlab.phone.glasses.HudDsl
import com.rokidlab.phone.glasses.HudThemeStore
import com.rokidlab.phone.glasses.LinkProtocol
import com.rokidlab.phone.store.ChatStateHolder
import org.json.JSONObject

/**
 * 生成式 HUD 工具（`glass_hud`）：对话里设计眼镜端悬浮 HUD。
 *
 * 三段式体验：
 *  - `preview`：解析 DSL → 离屏渲染 480x640 预览图 → 以图片气泡进对话流（ChatImageCache
 *    原生支持 file://，ChatBubble 可点击放大）；不下发眼镜。
 *  - `try` / `apply`：同一条 DSL 下发眼镜端（TOPIC_HUD_CTRL）：try = 12s 试戴自动收起，
 *    apply = 常驻直到 hide；下发同时也在对话里放一张预览图留档。
 *  - `hide`：收起眼镜端 HUD。
 *
 * 实现要点（继承 show_image 的教训）：
 *  - 工具跑在 worker 线程（ToolGateway.call），渲染/落盘在此线程做；ChatStateHolder 是
 *    Compose 快照状态，写它必须切主线程。
 *  - 眼镜端结果必须如实回报（未连接/不支持/失败三态分开说），不许「说了没反应」。
 *  - DSL 解析失败把 [HudDsl] 抛出的 message 原文回给模型 —— 模型靠它自我修正重试。
 */
internal object GlassHudToolProvider : ToolProvider {
    private const val TAG = "GlassHudToolProvider"

    override val toolNames = setOf("glass_hud", "hud_display", "hud_image")

    /**
     * 面向模型的 DSL 速查（规范全文见 docs/hud-dsl.md）。要短：模型每轮都背着它。
     * 2026-10-20 新增主题动作 save/list/use（HUD 主题管理，AIUI 同款）。
     * 2026-10-21 v2：宏实例参数 + 属性表达式 expr: + fall 位移 + text dir 纵排。
     */
    private const val DSL_CHEATSHEET = """HUD 场景 DSL（480x640 单绿屏，绿黑两色体系）。
顶层：{"v":1,"bg":{"scanline":0.08,"grid":48,"gridOpacity":0.1},"macros":{"宏名":[元素...]},"scene":[元素...]}。
zone 区域锚点（x,y 相对区域中心，缺省=区域中心）：top-center(图盒子224x133)/A(表盘左上)/B(表盘右上)/C(底部横带)/full(全屏,默认)。⚠️ 坐标空间＝中心原点：x,y 是元素定位点相对区域中心的偏移（full 画布中心=0,0；+x 向右，+y 向下；偏移可正可负，-150=中心左 150px），不是左上角绝对值——居中元素就写 x:0,y:0，不要换算成 240,320。定位规则所有元素一致：circle/dot/arc/polygon/ping=中心点；rect/image/brackets/ruler=框中心（极少数要左上角定位才加 "anchor":"topleft"）；line=(x,y)→(x2,y2) 两端；path 的 d 是以元素 x,y 为原点的局部坐标；text=基线锚点。
元素 type 与专属字段：circle(r 或 rx/ry 椭圆,斜视角轨道) | arc(r,start,sweep) | line(x2,y2) | rect(w,h,radius圆角,anchor) | dot(r) | polygon(r,sides) | path(d：以元素 x,y 为原点的局部坐标,支持MLHVQCZ) | use(use=宏名,dx,dy,rot=整组旋转度,mirror=整组水平镜像,绕use定位点,不支持嵌套变换) | brackets(w,h,len,inset：以 x,y 为中心的四角角标框，w/h 缺省=全屏，len=臂长px，inset=框内缩px) | ruler(w,step,major：x,y=刻度行中心) | ping(r,interval,扩散脉冲) | text(content,size(8-48px,默认24),align(left/center)；x,y=文本基线锚点，content或bind必有其一，<=20字符) | image(id,w,h,anchor,引用hud_image登记的图)。
图片主视觉（两步式）：用户给了图（或要搜索/生成图当 HUD 中心视觉）→ 先调 hud_image 传图片地址拿到 id（最多 2 张，新登记顶掉最旧）→ 再在 scene 里引用 {"type":"image","id":"<返回的id>","x":0,"y":0,"w","h"}：x,y=框中心相对画面中心的偏移，**居中就写 x:0,y:0**（full 区域中心就是 0,0，不是 240,320）；w/h 是显示框，图按 contain 居中适配；支持 spin/scale/glow/pulse/fade 与 use 组变换，不支持 orbit/dashFlow；眼镜端图未送达时画虚线占位框。构图：image 放视觉重心，矢量元素做周围装饰与数据绑定。图片地址按优先级：①用户在对话里发过的图 —— 该轮用户消息会附带给它一个 file:// 本地路径，直接传路径（手机端自己读文件，别让用户重传 base64）；②http/https URL；③base64（仅前两者都不可得时）。
数据绑定 bind：元素可加 {"bind":{"key":"数据键","as":"映射"}}，把实时数据映射到图形；as 可省略（arc→sweep、dot→count、text→text、其他→enum）。key 白名单：battery_glass/battery_phone(0-100，官方表盘已有电量，默认别用) | link(connected/disconnected) | ai_state(idle/busy) | timer(剩余秒数) | calendar_next(距下一日程秒数) | unread(待读消息数) | tool_result(hud_display 工具写入的短文本)。as=sweep(仅arc,值/100×360) / count(仅dot,光点数=值/100×容量) / enum(任意图形,on=正常亮度+呼吸,off=0.3倍亮度无呼吸) / text(text内容替换：电量"87%"、ON/OFF、IDLE/BUSY、MM:SS、日程"45m"/"1h05"、消息数、tool_result 原文)。无数据空态：text显示"--"、sweep=0、count=0、enum置暗；bind弧/点阵建议配一条stroke 0的静态轨道。护栏：bind元素<=8。条件显隐：元素还可加 "bindOn":"link:connected"（enum键值匹配才显示，否则隐藏；反状态如 link:disconnected / ai_state:idle 也合法）。
公共字段：zone,x,y,opacity(0-1),width(线宽px),stroke(墨色0暗-3亮,默认3),fillInk(-1不填充),dash([on,off]),anim,bindOn。
anim：单对象或数组(最多2个组合)：{"type":"spin|orbit|pulse|fade|scale|glow|dashFlow|fall","period":秒,"phase":0-360错峰,"reverse":bool}；spin自转 orbit公转(orbitR:px) pulse/fade透明度呼吸 scale半径尺寸±amp呼吸(amp:0-0.9默认0.3,仅circle/dot/rect/polygon,rect绕自身中心) glow亮度±amp呼吸(amp:默认0.5) dashFlow蚂蚁线流动(speed:px/s默认30,需dash:[on,off],仅描边图形) fall匀速下落循环位移(speed:px/s默认90,出底回顶,数字雨/飘落类,任一元素可用)。
v2 参数化与表达式（一套积木组合出效果，不再逐个加 type）：①宏参数：宏定义内字段值可写 "p.名字"(use 未提供即拒绝)或 "p.名字|缺省数字"，use 时 {"use":"名","p":{"名字":数字}}(≤6个)逐实例注入——同构不同值只定义一次；②属性表达式：几何字段(x/y/x2/y2/r/rx/ry/w/h/opacity/size/start/sweep)值可写 "expr:算式" 随帧求值（x/y/x2/y2 的求值结果=相对区域中心的偏移，与静态值同语义），变量 t(秒) i(元素序号) w/h(元素zone宽高) sw/sh(480/640)，函数 min/max/floor/abs/sin(平滑波形,漂浮/波浪/心跳,cos 用 sin(x+1.5708))/r01(n)(确定性伪随机0-1,100ms粒度,同帧同输出),运算 + - * / % 括号；expr 体内可引用宏参数 p.名字，如 "expr:(t*p.v0)%h"；③text 加 "dir":"down" 逐字符纵排。护栏：expr每条≤48字符、每元素≤3个、全场景≤16个、字面量≤6位、除零模零取0。
护栏：展开后元素<=64、动画实例<=6(组合每项算1,每元素<=2)、宏嵌套<=2、JSON<=12000字符、image元素<=2，超限会被拒绝。
设计准则（物理纪律，硬性）：官方表盘已有时间/日期/天气，禁止再做数据面板；单绿屏细线(0.5-1px)比粗线清晰，亮度分层不靠字号；元素宁少勿多；整屏动画节奏统一；主体元素群占屏面积≤40%，必须留呼吸区——HUD 是悬浮在真实世界与表盘之上的点缀层，铺满屏会挡视线（除非用户明确要「全屏」）。
构图方法（从意象推导，不从模板选）：落笔前先自问三个问题——这个意象的骨架是什么形状？它的「动」是呼吸、旋转还是生长？它该住在屏幕哪里（一角/边缘/中心偏移）？把屏幕当舞台不当海报：1 个视觉重心 + 低透明度氛围线做远景呼应，形成前中后三层深度；不对称比居中有张力；重复一个简单元素的耐心累积胜过堆砌多种元素。
风格：完全自由，不做任何预设，忠实用户描述的意象（哪怕只给一个词，先想「它长什么样」再落笔）；同一用户连续多次生成构图必须不同。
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
                description = "为眼镜设计并显示生成式 HUD 悬浮层（叠加在表盘之上的图形装饰层，非应用）。当用户说「给眼镜加个 HUD」「HUD 主题/设计 HUD 主题/换个 HUD 主题」「贾维斯界面」「魔法阵风格」「在右上角加个装饰」「关掉 HUD」时调用。" +
                    "⚠️ 排他：HUD 主题/悬浮层一律用本工具，不要用 aiui-dev 技能或 save_code_file/AIUI 应用做 HUD（那是网页小程序路线，不是 HUD）。" +
                    "流程：先 action=preview 给用户看手机端预览（实时动画卡），按反馈修改，满意后 action=try 让用户在眼镜上试戴 12 秒，用户认可后 action=apply 常驻。" +
                    "主题管理：用户说「保存这个主题/存为主题」用 action=save（带 name）；「列出我的主题」用 action=list；「用 xx 主题/切到 xx」用 action=use（带 name，直接常驻下发）；「改一下 xx 主题」用 action=load（带 name，返回主题 DSL 原文）→ 修改字段 → action=save 同名覆盖。" +
                    DSL_CHEATSHEET,
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("preview", "try", "apply", "hide", "save", "list", "use", "load"),
                            "description" to "preview=只在手机对话里出实时预览卡；try=推眼镜试戴12秒自动收起；apply=常驻显示直到hide；hide=收起眼镜端HUD；save=把scene存为命名主题（同名覆盖）；list=列出已保存主题；use=应用命名主题（常驻下发，自动恢复主题图片）；load=返回主题 DSL 原文（用于微调后 save 同名覆盖）",
                        ),
                        "scene" to mapOf(
                            "type" to "string",
                            "description" to "HUD 场景 DSL JSON 字符串（见描述里的速查）。action=hide/list/use 时可省略。",
                        ),
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "主题名。action=save/use/load 时必填。",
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
                description = "把一条短文本（≤20 字符）实时写到眼镜 HUD 上：写入 tool_result 数据键，" +
                    "已常驻场景里绑定 {\"bind\":{\"key\":\"tool_result\",\"as\":\"text\"}} 的 text 元素会立即更新。" +
                    "仅当 apply 过含该绑定的场景才可见——没有就先 glass_hud 设计一个。" +
                    "适合状态词（READY/DONE）、工具结果摘要、关键词提醒等短内容；text 传空串 = 清除。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "text" to mapOf(
                            "type" to "string",
                            "description" to "要上屏的短文本，≤20 字符（绿屏建议 ASCII 短词）；空串=清除",
                        ),
                    ),
                    "required" to listOf("text"),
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
                description = "为 HUD 场景登记一张主视觉图片（两步式第一步）：传入图片地址（http/https URL、**本地文件路径** file:// 或绝对路径、或 base64），" +
                    "返回资源 id 与尺寸；然后在 glass_hud 的 scene 里用 {\"type\":\"image\",\"id\":\"<返回的id>\",\"x\",\"y\",\"w\",\"h\"} 引用。" +
                    "适合「HUD 中间用这张图」的需求：登记后把 image 元素放构图重心，矢量元素做配套装饰。" +
                    "用户在对话里发过图时，该轮用户消息会附带给它一个 file:// 本地路径 —— 直接传那个路径（手机端自己读文件解码），不要改画矢量图、也不要找外部 URL。" +
                    "最多登记 2 张，新登记会顶掉最旧的（返回的 id 随之过期）。",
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
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "glass_hud" -> executeGlassHud(context, args)
            "hud_display" -> pushToolResult(args)
            "hud_image" -> executeHudImage(context, args)
            else -> throw IllegalArgumentException("未知工具: $name")
        }
    }

    private fun executeGlassHud(context: Context, args: JSONObject): String {
        val action = args.optString("action").trim()
        return when (action) {
            "preview" -> preview(context, args)
            "try" -> push(context, args, action)
            "apply" -> push(context, args, action)
            "hide" -> hide(context)
            "save" -> saveTheme(context, args)
            "list" -> listThemes(context)
            "use" -> useTheme(context, args)
            "load" -> loadTheme(context, args)
            else -> "action 必须是 preview/try/apply/hide/save/list/use/load"
        }
    }

    // ── preview ──────────────────────────────────────────────────

    private fun preview(context: Context, args: JSONObject): String {
        val scene = parseScene(args) ?: return lastParseError ?: "缺 scene 字段"
        postPreviewToChat(args.optString("scene"))
        return "HUD 实时预览卡已生成（对话中的动画预览，480x640 真实比例，点击可放大；与眼镜渲染同源）。" +
            "请等用户反馈：不满意就修改 scene 重新 preview；满意后用 action=try 推到眼镜试戴。"
    }

    // ── try / apply ──────────────────────────────────────────────

    private fun push(context: Context, args: JSONObject, action: String): String {
        val scene = parseScene(args) ?: return lastParseError ?: "缺 scene 字段"
        // 对话里同步放一张实时预览卡（用户在手机上也能看到推了什么）
        postPreviewToChat(args.optString("scene"))
        return when (val r = sendToGlasses(context, action, args.optString("scene"))) {
            GlassesPush.OK -> {
                // try/apply 都会顶掉眼镜上常驻的主题（try 12s 后自动收起，原主题也不会回来）
                // → 清 activeId，主题管理页的「停止」按钮随之退回「应用」
                HudThemeStore.setActiveId(context, null)
                if (action == "try") "已推到眼镜试戴（12 秒后自动收起）。满意就回复确认，我会用 apply 常驻。"
                else "HUD 已常驻显示在眼镜上。"
            }
            GlassesPush.NOT_CONNECTED ->
                "手机端预览卡已生成；眼镜未连接，未能下发。请连接眼镜后重试。"
            GlassesPush.APP_NOT_READY ->
                "手机端预览卡已生成；眼镜端 RokidLink 未就绪（未运行或未握手），未能下发。"
            GlassesPush.UNSUPPORTED ->
                "手机端预览卡已生成；眼镜端版本过旧不支持 HUD（缺 Cap.HUD），请先更新眼镜端。"
            GlassesPush.FAILED ->
                "手机端预览卡已生成；下发眼镜端失败，请重试。"
        }
    }

    // ── 主题管理（save / list / use）────────────────────────────

    private fun saveTheme(context: Context, args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return "缺 name 字段（主题名）"
        val dsl = args.optString("scene")
        if (dsl.isBlank()) return "缺 scene 字段（要保存的场景 DSL）"
        return try {
            // 场景引用的登记图随主题落盘（重启/换机后应用不丢图；缩略图渲染也带图）
            val refIds = runCatching { HudDsl.parse(dsl).elements.mapNotNull { it.imageId } }
                .getOrDefault(emptyList()).distinct()
            val images = synchronized(imageLock) {
                refIds.mapNotNull { id -> registeredImages[id]?.let { id to it } }.toMap()
            }
            val t = HudThemeStore.save(context, name, dsl, images)
            val note = if (images.isNotEmpty()) "（已随主题保存 ${images.size} 张图片）" else ""
            "主题「${t.name}」已保存$note（${HudThemeStore.list(context).size} 个主题）。用户可在 设置→HUD 主题管理 查看/应用/分享。"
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
        postPreviewToChat(theme.dsl)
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

    /** 读取主题 DSL 原文给模型（对话微调已存主题：load → 改字段 → save 同名覆盖） */
    private fun loadTheme(context: Context, args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return "缺 name 字段（主题名）。先用 action=list 查看已有主题。"
        val theme = HudThemeStore.find(context, name)
            ?: return "没有叫「$name」的主题。用 action=list 查看已有主题，或先 action=save 保存。"
        return "主题「${theme.name}」的 scene DSL 原文（修改后用 action=save + 同名 name 覆盖保存，或 action=use 直接应用）：\n${theme.dsl}"
    }

    // ── hide ─────────────────────────────────────────────────────

    /** 下发 hide 指令（工具 hide action 与 HUD 主题管理页共用）；true = 已送达 */
    internal fun hideHud(context: Context): Boolean {
        val ok = sendToGlasses(context, "hide", "") == GlassesPush.OK
        if (ok) HudThemeStore.setActiveId(context, null)
        return ok
    }

    private fun hide(context: Context): String =
        when (sendToGlasses(context, "hide", "")) {
            GlassesPush.OK -> "已收起眼镜端 HUD。"
            else -> "已发送收起指令，但眼镜可能未连接；若 HUD 仍在请稍后重试。"
        }

    // ── hud_display：工具结果上屏（tool_result 键）────────────────

    /**
     * 把一条短文本写入 HudDataHub 的 `tool_result` 键（≤20 字符护栏在 hub 侧再截一刀）。
     * 数据经 TOPIC_HUD_DATA 事件下行，已 apply 场景中绑定该键的 text 元素即时更新；
     * 手机预览卡取 HudDataHub.current() 同步可见。眼镜未连接时数据暂存 hub（只影响预览），
     * 如实回报，不假装已上屏。
     */
    private fun pushToolResult(args: JSONObject): String {
        val text = args.optString("text").trim()
        if (text.length > HudDsl.MAX_TEXT_CHARS) {
            return "text 过长（${text.length} > ${HudDsl.MAX_TEXT_CHARS} 字符），请精简后重试"
        }
        HudDataHub.updateToolResult(text)
        if (text.isEmpty()) return "已清除 HUD 上的工具结果文本。"
        val live = GlassesHandshake.supports(LinkProtocol.Cap.HUD) == true &&
            GlassToolConfirmChannel.global.liveSession() != null
        return if (live) "已上屏：HUD 上绑定 tool_result 的文本已实时更新。"
        else "已写入 HUD 数据（手机预览实时可见）；眼镜未连接，重连后自动补发上屏。"
    }

    /**
     * 设置页「HUD 主题管理」的「应用」按钮复用：把主题 DSL 以 apply 常驻下发。
     * 返回 null = 成功；非 null = 用户可读的失败原因（toast 用）。
     * [themeId] 非空 = 本次 apply 来自主题管理（成功后记为 active，管理页「应用」切「停止」）。
     */
    internal fun applyDsl(context: Context, dslJson: String, themeId: String? = null): String? {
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

    /** 登记图最长边（240px 足够 HUD 主视觉：240×240×4×2 ≈ 460KB 双端内存上限） */
    private const val MAX_IMAGE_SIDE = 240

    /** 已登记图片表（id→位图）：HudDsl.MAX_IMAGES 槽 LRU，新登记顶掉最旧（旧 id 过期） */
    private val imageLock = Any()
    private val registeredImages = LinkedHashMap<String, Bitmap>()
    private var imageSeq = 0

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
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        if (conn.contentLength > 8 * 1024 * 1024) {
            null
        } else {
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        }
    }.getOrNull()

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
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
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

    /**
     * 主题应用路径的图片回灌（use/applyDsl 调用，先于场景下发）：
     *  1. 登记表回灌 —— 主题落盘图按**原 id** 解码回 2 槽 LRU（聊天预览卡渲染用）；
     *  2. 眼镜端重推 —— 落盘 JPEG 原字节零重压直推（TOPIC_HUD_IMAGE，先资源后场景）。
     * 推送失败不阻塞场景下发：眼镜端占位框兜底，重新应用一次主题即可恢复。
     */
    private fun restoreThemeImages(context: Context, themeId: String) {
        val files = HudThemeStore.themeImageFiles(context, themeId)
        if (files.isEmpty()) return
        synchronized(imageLock) {
            files.forEach { (id, bytes) ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { registeredImages[id] = it }
            }
            while (registeredImages.size > HudDsl.MAX_IMAGES) {
                registeredImages.entries.iterator().let { it.next(); it.remove() }
            }
        }
        files.forEach { (id, bytes) ->
            val r = sendImageToGlasses(context, id, Base64.encodeToString(bytes, Base64.NO_WRAP))
            if (r != GlassesPush.OK) Log.w(TAG, "restore theme image $id -> $r")
        }
    }

    // ── 内部 ────────────────────────────────────────────────────

    /** 解析错误暂存（execute 单线程串行，无并发问题），把 [HudDsl] 的报错原文回给模型 */
    private var lastParseError: String? = null

    private fun parseScene(args: JSONObject): HudDsl.Scene? {
        lastParseError = null
        val json = args.optString("scene").trim()
        if (json.isEmpty()) {
            lastParseError = "缺 scene 字段（HUD 场景 DSL JSON）"
            return null
        }
        return try {
            HudDsl.parse(json, registeredImages = registeredImageIds())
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
    private fun postPreviewToChat(dslJson: String) {
        val url = "hud://" + java.net.URLEncoder.encode(dslJson, "UTF-8")
        Handler(Looper.getMainLooper()).post {
            ChatStateHolder.addImage(
                isUser = false,
                imageUrl = url,
                caption = "HUD 预览",
            )
        }
    }

    private enum class GlassesPush { OK, NOT_CONNECTED, APP_NOT_READY, UNSUPPORTED, FAILED }

    /**
     * 下发 hud_ctrl（照 DisplayToolProvider.pushImageToGlasses 的链路与重试语义）：
     * 未握手先 ensureGlassesLinkRunning 拉一次再重试 —— RokidLink 进程不在 = 指令石沉大海。
     */
    private fun sendToGlasses(context: Context, action: String, dslJson: String): GlassesPush {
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
