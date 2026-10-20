package com.rokidlab.phone.ai.tools

import android.content.Context
import android.os.Handler
import android.os.Looper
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

    override val toolNames = setOf("glass_hud", "hud_display")

    /**
     * 面向模型的 DSL 速查（规范全文见 docs/hud-dsl.md）。要短：模型每轮都背着它。
     * 2026-10-20 新增主题动作 save/list/use（HUD 主题管理，AIUI 同款）。
     */
    private const val DSL_CHEATSHEET = """HUD 场景 DSL（480x640 单绿屏，绿黑两色体系）。
顶层：{"v":1,"bg":{"scanline":0.08,"grid":48,"gridOpacity":0.1},"macros":{"宏名":[元素...]},"scene":[元素...]}。
zone 区域锚点（元素 x,y 相对区域左上角，缺省=区域中心）：top-center(自定义图盒子224x133)/A(表盘左上)/B(表盘右上)/C(底部横带)/full(全屏,默认)。
元素 type 与专属字段：circle(r) | arc(r,start,sweep) | line(x2,y2) | rect(w,h) | dot(r) | polygon(r,sides) | path(d,支持MLHVQCZ绝对坐标) | use(use=宏名,dx,dy) | brackets(len,inset,四角角标) | ruler(w,step,major) | ping(r,interval,扩散脉冲) | text(content,size(8-48px,默认24),align(left/center)；x,y=文本基线锚点，content或bind必有其一，<=20字符)。
数据绑定 bind：元素可加 {"bind":{"key":"数据键","as":"映射"}}，把实时数据映射到图形；as 可省略（arc→sweep、dot→count、text→text、其他→enum）。key 白名单：battery_glass/battery_phone(0-100，官方表盘已有电量，默认别用) | link(connected/disconnected) | ai_state(idle/busy) | timer(剩余秒数) | calendar_next(距下一日程秒数) | unread(待读消息数) | tool_result(hud_display 工具写入的短文本)。as=sweep(仅arc,值/100×360) / count(仅dot,光点数=值/100×容量) / enum(任意图形,on=正常亮度+呼吸,off=0.3倍亮度无呼吸) / text(text内容替换：电量"87%"、ON/OFF、IDLE/BUSY、MM:SS、日程"45m"/"1h05"、消息数、tool_result 原文)。无数据空态：text显示"--"、sweep=0、count=0、enum置暗；bind弧/点阵建议配一条stroke 0的静态轨道。护栏：bind元素<=8。
公共字段：zone,x,y,opacity(0-1),width(线宽px),stroke(墨色0暗-3亮,默认3),fillInk(-1不填充),dash([on,off]),anim。
anim：{"type":"spin|orbit|pulse|fade","period":秒,"reverse":bool,"orbitR":px}（orbit=元素绕自身x,y公转）。
护栏：展开后元素<=64、动画<=6、宏嵌套<=2、JSON<=12000字符，超限会被拒绝。
设计准则：官方表盘已有时间/日期/天气，禁止再做数据面板；细线(0.5-1px)线框优先；亮度分层不靠字号；每屏最多1-2个环；元素宁少勿多。
完整示例：{"v":1,"bg":{"scanline":0.08,"grid":48,"gridOpacity":0.1},"scene":[{"type":"brackets","len":20,"inset":8,"width":2},{"type":"circle","zone":"top-center","x":112,"y":66,"r":52,"stroke":1},{"type":"arc","zone":"top-center","x":112,"y":66,"r":44,"start":0,"sweep":140,"anim":{"type":"spin","period":50}},{"type":"circle","x":240,"y":320,"r":190,"stroke":1,"opacity":0.5},{"type":"dot","x":240,"y":320,"r":2.4,"anim":{"type":"orbit","period":34,"orbitR":148}},{"type":"ruler","zone":"C","x":34,"y":596,"w":412,"step":48,"major":3,"stroke":2}]}"""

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
                description = "为眼镜设计并显示生成式 HUD 悬浮层。当用户说「给眼镜加个 HUD」「设计一个贾维斯界面」「魔法阵风格」「在右上角加个装饰」「关掉 HUD」时调用。" +
                    "先理解用户想要的风格（科技/魔幻/极简等），据此写场景 DSL JSON。流程：先 action=preview 给用户看手机端预览（实时动画卡），按反馈修改，满意后 action=try 让用户在眼镜上试戴 12 秒，用户认可后 action=apply 常驻。" +
                    "主题管理：用户说「保存这个主题/存为主题」用 action=save（带 name）；「列出我的主题」用 action=list；「用 xx 主题/切到 xx」用 action=use（带 name，直接常驻下发）。" +
                    DSL_CHEATSHEET,
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("preview", "try", "apply", "hide", "save", "list", "use"),
                            "description" to "preview=只在手机对话里出实时预览卡；try=推眼镜试戴12秒自动收起；apply=常驻显示直到hide；hide=收起眼镜端HUD；save=把scene存为命名主题；list=列出已保存主题；use=应用命名主题（常驻下发）",
                        ),
                        "scene" to mapOf(
                            "type" to "string",
                            "description" to "HUD 场景 DSL JSON 字符串（见描述里的速查）。action=hide/list/use 时可省略。",
                        ),
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "主题名。action=save/use 时必填。",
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
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "glass_hud" -> executeGlassHud(context, args)
            "hud_display" -> pushToolResult(args)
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
            else -> "action 必须是 preview/try/apply/hide/save/list/use"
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
            val t = HudThemeStore.save(context, name, dsl)
            "主题「${t.name}」已保存（${HudThemeStore.list(context).size} 个主题）。用户可在 设置→HUD 主题管理 查看/应用/分享。"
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
    internal fun applyDsl(context: Context, dslJson: String, themeId: String? = null): String? =
        when (sendToGlasses(context, "apply", dslJson)) {
            GlassesPush.OK -> {
                HudThemeStore.setActiveId(context, themeId)
                null
            }
            GlassesPush.NOT_CONNECTED -> "眼镜未连接"
            GlassesPush.APP_NOT_READY -> "眼镜端 RokidLink 未就绪"
            GlassesPush.UNSUPPORTED -> "眼镜端版本过旧，不支持 HUD"
            GlassesPush.FAILED -> "下发失败，请重试"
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
            HudDsl.parse(json)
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
