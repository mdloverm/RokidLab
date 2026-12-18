package com.rokidlab.phone.ai.verify

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.ai.llm.ToolOutputContract
import com.rokidlab.phone.design.theme.BrewThemeManager
import com.rokidlab.phone.glasses.HudThemeStore
import com.rokidlab.phone.platform.ProotShell
import com.rokidlab.phone.store.buildImageRequest
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A1 验证层（v6.0 路线图 M1，D14.3 最后遗留）——「动作后断言状态变化」的结构化机制。
 *
 * ## 为什么需要
 * 2026-10-15「封面显示了」幻觉事故的根因：工具返回的状态文本由 provider 自己写，
 * 「成功但业务失败」是第三种状态，模型拿到"看起来成功"的文本就会向用户宣称成功。
 * 提示词约束（"如实回报"）已被证明挡不住这类幻觉 ⇒ 结构性隔离优于提示词约束。
 *
 * ## 机制（M1 骨架，严格度 = 路线图拍板的「如实回报」）
 * 1. **声明**：[EffectVerifiers.checkers] 按工具名声明核验器（key 必须是 ToolRegistry
 *    已注册工具名，`EffectVerifierCoverageTest` 防漂移）；
 * 2. **核验**：[ToolRegistry.execute]（主循环唯一工具汇聚点）在 provider 返回后调
 *    [EffectVerifiers.decorate]，核验器对「本次调用是否真的产生了预期效果」做最小探测；
 * 3. **回报（三态，不自动重试）**：
 *    - [EffectVerification.Verified]：效果已确认 ⇒ **不附加任何文本**——工具文本「已显示…」
 *      此时是诚实的，追加只会烧 token（判据：只有模型可能得出错误结论时才纠正它）；
 *    - [EffectVerification.Unverified]：无法核验 ⇒ 附加"未核验"说明，禁止模型宣称已生效；
 *    - [EffectVerification.Failed]：效果确认失败 ⇒ 附加失败原因 + 用户如实告知要求。
 *    核验失败**不自动重试**，把失败原样交给模型决定下一步（v6.0 路线图拍板）。
 *
 * ## 已知边界（M1 如实记录）
 * - 绕过 [ToolRegistry.execute] 的工具调用路径不经核验（当前无已知旁路；加新调用点时必须走 execute）；
 * - 核验器是**最小探测**（图片源可达性等），不是完整 UI 断言——完整断言成本高且易碎，
 *   先把「模型宣称成功 ↔ 系统确认成功」的等号立起来。
 */

/** 三态核验结果（D14.3 / §7⑩：成功但业务失败是第三种状态，必须显式建模） */
sealed interface EffectVerification {
    /** 效果已确认。不进入模型可见文本（见类 KDoc「回报」）。 */
    data class Verified(val note: String) : EffectVerification

    /** 无法核验（探测不适用 / 核验器异常）。附加"未核验"说明，禁止模型宣称已生效。 */
    data class Unverified(val reason: String) : EffectVerification

    /** 效果确认失败。附加失败原因，要求模型如实告知用户。 */
    data class Failed(val reason: String) : EffectVerification
}

/**
 * 单工具的效果核验器。
 *
 * @return null = 本次调用不适用核验（工具自身已如实失败 / 无效果声明），
 *         不附加任何文本；非 null = 三态结果。
 */
internal fun interface ToolEffectChecker {
    fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification?
}

/**
 * 验证器声明表 + 主循环接入点。
 *
 * ⚠️ [checkers] 的 key 必须出现在 [com.rokidlab.phone.ai.ToolRegistry] 的注册表里：
 *    删工具/改名时如果忘了删核验器，防漂移测试会红（反之，加工具忘了写核验器不会红
 *    ——核验器按需加，首批只接有事故先例的工具，见路线图）。
 */
object EffectVerifiers {
    private const val TAG = "EffectVerifier"

    /** 附加文本前缀：模型侧按行解析，用户侧在过程面板可见 */
    internal const val PREFIX = "[效果核验]"

    /** 声明表：按事故先例 + 高状态变更高频工具扩展 */
    private val checkers: Map<String, ToolEffectChecker> = mapOf(
        "show_image" to ShowImageEffectChecker,
        "glass_hud" to GlassHudEffectChecker,
        "send_sms" to SmsEffectChecker,
        "make_theme" to MakeThemeEffectChecker,
        "set_phone_volume" to SetPhoneVolumeEffectChecker,
        "set_flashlight" to SetFlashlightEffectChecker,
        "manage_timer" to ManageTimerEffectChecker,
        "schedule_agent_task" to ScheduleAgentTaskEffectChecker,
        "find_phone" to FindPhoneEffectChecker,
        "create_goal" to CreateGoalEffectChecker,
        "control_music" to ControlMusicEffectChecker,
        "set_phone_alarm" to SetPhoneAlarmEffectChecker,
        "launch_glasses_app" to LaunchGlassesAppEffectChecker,
        "manage_glasses_app" to ManageGlassesAppEffectChecker,
        "save_code_file" to SaveCodeFileEffectChecker,
        "delete_file" to DeleteFileEffectChecker,
        "capture_screen" to TakeScreenshotEffectChecker,
        // 第二批（2026-12-16）：高频 + 假成功风险真实 + 状态可同步探测
        "write_clipboard" to WriteClipboardEffectChecker,
        "download_file" to DownloadFileEffectChecker,
        "manage_calendar" to ManageCalendarEffectChecker,
        // 第三批（2026-12-16 扩面）：判据修正——删掉误加的「高频」约束，只留三条硬标准
        // （成功文本明确 × 状态可同步探测 × 假成功风险真实）。文件/日历类状态都能同步读回，
        // 之前用「高频」挡掉是过度保守。9 个 checker 共享 3 个 probe 接缝，纯函数三态映射。
        "edit_text_file" to EditTextFileEffectChecker,
        "apply_patch" to ApplyPatchEffectChecker,
        "restore_file" to RestoreFileEffectChecker,
        "move_file" to MoveFileEffectChecker,
        "zip_files" to ZipFilesEffectChecker,
        "unzip_file" to UnzipFileEffectChecker,
        "save_summary_txt" to SaveSummaryTxtEffectChecker,
        "delete_calendar_event" to DeleteCalendarEventEffectChecker,
        "update_calendar_event" to UpdateCalendarEventEffectChecker,
        // 第四批（2026-12-16 复审再补）：同一判据复扫，本地 Store 状态可同步读回的剩余工具
        "delete_script" to DeleteScriptEffectChecker,
        "update_goal" to UpdateGoalEffectChecker,
        "manage_proactive" to ManageProactiveEffectChecker,
        "clear_agent_task" to ClearAgentTaskEffectChecker,
    )

    /** 防漂移测试读口：核验器 key 集合 */
    internal fun checkerKeys(): Set<String> = checkers.keys

    /**
     * 主循环接入：在 provider 返回后追加三态核验文本。
     * 任何异常都收敛为 Unverified——**核验层绝不能让工具轮次失败**（它自己是护栏，不是新故障源）。
     */
    fun decorate(context: Context, name: String, args: JSONObject, toolResult: String): String =
        decorateWith(checkers, context, name, args, toolResult)

    internal fun decorateWith(
        map: Map<String, ToolEffectChecker>,
        context: Context,
        name: String,
        args: JSONObject,
        toolResult: String,
    ): String {
        val checker = map[name] ?: return toolResult
        val verification = runCatching { checker.check(context, args, toolResult) }
            .getOrElse {
                EffectVerification.Unverified(
                    "核验器自身异常（${it.javaClass.simpleName}: ${it.message}），本次效果未核验",
                )
            } ?: return toolResult
        return when (verification) {
            is EffectVerification.Verified -> toolResult // 已核验成功：工具文本即诚实，不追加
            is EffectVerification.Unverified ->
                toolResult + "\n$PREFIX 未核验：${verification.reason}。不要向用户宣称效果已生效，如实说明现状即可"
            is EffectVerification.Failed ->
                toolResult + "\n$PREFIX 核验失败：${verification.reason}。请如实告知用户该效果没有达成，不要宣称已显示/已完成"
        }
    }
}

/**
 * show_image 的效果核验：**手机气泡是异步渲染的**——provider 把 imageUrl 交给
 * ChatStateHolder.addImage 后立刻返回「已显示…」，图片下载/读盘失败要到气泡渲染时才显形
 * （用户看到「图片加载失败」，模型却已宣称成功）。核验器在返回前把图片源探测一遍，
 * 把「气泡将渲染成功」从概率变成确认。
 *
 * 适用门槛：只核验「工具自身宣称了成功」的返回（show_image 成功文本以「已显示」/
 * 「已在手机端显示」开头；两条失败文本——没图可显 / 路径不合法——已经诚实，不重复核验）。
 */
internal object ShowImageEffectChecker : ToolEffectChecker {

    private const val TAG = "ShowImageVerifier"

    /**
     * 图片源探测接缝（测试注入；生产 = [probeHttp] / [localFileVerification] 组合）。
     * key = 图片源字符串，value = 三态结果。
     */
    @Volatile
    internal var httpProbe: (String) -> EffectVerification = { source -> probeHttp(source) }

    /** 5s 总超时：核验只回答「可达吗」，不给慢图床拖垮工具轮预算（页窗 18s / 网关 23s） */
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        // 适用门槛：只核验宣称成功的返回。⚠️ 与 DisplayToolProvider.showImage 的文本耦合，
        // 改那边的成功/失败措辞必须同步这里（EffectVerifierTest 两种文本都有断言）。
        val claimsSuccess = toolResult.startsWith("已显示") || toolResult.startsWith("已在手机端显示")
        if (!claimsSuccess) return null
        val rawUrl = args.optString("imageUrl").trim()
        if (rawUrl.isEmpty()) {
            // 封面回退路径：真实 URL 在 MusicPlayerController 里，核验层拿不到 ⇒ 如实说未核验
            return EffectVerification.Unverified("未显式传入 imageUrl（走当前歌曲封面回退），手机气泡显示效果未核验")
        }
        val normalized = rawUrl.lowercase()
        return if (normalized.startsWith("http://") || normalized.startsWith("https://")) {
            httpProbe(rawUrl)
        } else {
            localFileVerification(ProotShell.hostFileForGuestPath(context, rawUrl))
        }
    }

    /**
     * HTTP 源探测：显式 UA（图床 403 教训，见 [buildImageRequest]）+ 读 1 字节
     * （chunked 响应没有 content-length，只有真读到字节才算可达；200+空体同样会渲染失败）。
     */
    private fun probeHttp(source: String): EffectVerification = try {
        http.newCall(buildImageRequest(source)).execute().use { resp ->
            when {
                !resp.isSuccessful ->
                    EffectVerification.Failed("图片源返回 HTTP ${resp.code}，手机气泡将加载失败")
                resp.body?.byteStream()?.read() == -1 ->
                    EffectVerification.Failed("图片源返回 200 但内容为空，手机气泡将加载失败")
                else -> EffectVerification.Verified("图片源可达（HTTP ${resp.code}）")
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "image probe failed: ${e.message}")
        EffectVerification.Failed("图片源探测失败（${e.javaClass.simpleName}: ${e.message}），手机气泡很可能加载失败")
    }
}

/**
 * 本地文件三态映射（纯 JVM 可测）：null=解析失败 / 不存在 / 0 字节 → Failed，否则 Verified。
 * show_image 的本地路径在 provider 里已做过合法性检查（hostFileForGuestPath==null 时工具
 * 自身返回失败文本、进不了本核验器），所以这里 null 只剩「provider 与核验器解析结果分叉」
 * 这一种可能——仍按 Failed 如实回报，不静默放行。
 */
internal fun localFileVerification(file: File?): EffectVerification = when {
    file == null -> EffectVerification.Failed("本地路径无法解析为宿主文件")
    !file.isFile -> EffectVerification.Failed("本地文件不存在：${file.path}")
    file.length() == 0L -> EffectVerification.Failed("本地文件为 0 字节（写入中断的半截文件），手机气泡将渲染失败")
    else -> EffectVerification.Verified("本地文件可读（${file.length()} 字节）")
}

/** 主题库状态快照（核验探测接缝的返回值；纯数据，JVM 可构造） */
internal data class HudThemeState(val themeId: String?, val activeId: String?)

/**
 * glass_hud 的效果核验（2026-10-26「说常驻却没保存」事故同型）：provider 把主题入库/
 * 常驻状态写入后返回成功文本，但写盘失败可能被 runCatching 吞掉、activeId 可能没落 prefs
 * ——模型拿着成功文本向用户宣称「已保存/已常驻」，用户去主题管理页却找不到。
 * 核验器在返回前对**手机侧真实落盘状态**做最小断言。
 *
 * ## 按 action 分派的判据（克制：只有模型可能得出错误结论时才纠正）
 * - `save` 成功文本（「主题「X」已保存…」开头）→ 断言主题库里真的有 X；
 * - `apply` + name 且文本含「已存为主题」→ 断言入库 + 常驻状态指向该主题
 *   （apply+name 的 OK 分支两件事都做，任何一件没落盘都算声明与状态不符）；
 * - `use` 成功文本（「已常驻显示在眼镜上」）→ 断言入库 + 常驻状态指向该主题；
 * - **不核验**：`try`/无 name 的 `apply`（sendCaps r==0 已是机制内可确认的全部，
 *   眼镜端渲染无回执可探测，工具文本「已推到/已常驻」措辞即诚实——逐条附加
 *   「未核验」只会烧 token）；preview/look/edit/hide 等本地动作；一切失败文本
 *   （provider 已如实回报，不重复核验）。
 *
 * ⚠️ 与 GlassHudToolProvider 的成功/失败措辞耦合：改那边文本必须同步这里的判据
 * （GlassHudEffectCheckerTest 对两种文本都有断言）。
 */
internal object GlassHudEffectChecker : ToolEffectChecker {

    /**
     * 主题库状态探测接缝（测试注入；生产 = HudThemeStore 真实读盘）。
     * key = 主题名，返回该名下的主题 id 与当前常驻 id。
     */
    @Volatile
    internal var themeStateProbe: (Context, String) -> HudThemeState = { ctx, name ->
        val t = HudThemeStore.find(ctx, name)
        HudThemeState(t?.id, HudThemeStore.activeId(ctx))
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        val action = args.optString("action").trim()
        val name = args.optString("name").trim()
        if (action == "edit") {
            // P1-6：edit 分支返回的是编辑后的 HUD 场景 DSL JSON（root.toString()）。
            // 大 scene 被模型截断成半截 JSON 是实测高频故障——模型拿到半截结构仍可能宣称"改好了"。
            // 输出契约校验只认 {…} 形态且必需键齐全；非 JSON 的错误文本由其它分支处理。
            return ToolOutputContract.checkJsonObject(
                result = toolResult,
                requiredKeys = setOf("v", "bg", "scene"),
                claim = "编辑后的 HUD 场景 DSL",
            )
        }
        return when (action) {
            "save" -> {
                if (!toolResult.startsWith("主题「")) return null // 失败/缺参文本已诚实
                verifyThemeClaim(name, themeStateProbe(context, name), requireResident = false)
            }
            "apply" -> {
                if (toolResult.contains("主题入库失败")) return null // 入库失败已如实回报
                if (!toolResult.contains("已存为主题「")) return null // 无 name 纯显示声明，不核验
                verifyThemeClaim(name, themeStateProbe(context, name), requireResident = true)
            }
            "use" -> {
                if (!toolResult.contains("已常驻显示在眼镜上")) return null
                verifyThemeClaim(name, themeStateProbe(context, name), requireResident = true)
            }
            else -> null // preview/look/edit/hide/list/load/part_* 等不适用
        }
    }
}

/**
 * 主题声明三态映射（纯 JVM 可测）：库中无此主题 → Failed；
 * 要求常驻但 activeId 不指向 → Failed；否则 Verified。
 */
internal fun verifyThemeClaim(
    name: String,
    state: HudThemeState,
    requireResident: Boolean,
): EffectVerification = when {
    state.themeId == null ->
        EffectVerification.Failed("主题库中找不到「$name」——工具宣称已保存，但主题管理页不会出现该主题")
    requireResident && state.activeId != state.themeId ->
        EffectVerification.Failed("主题「$name」在库中，但眼镜常驻状态未指向它（activeId=${state.activeId}）——常驻声明与实际状态不符")
    else ->
        EffectVerification.Verified(
            "主题「$name」已确认入库（id=${state.themeId}）" +
                if (requireResident) "，眼镜常驻状态指向该主题" else "",
        )
}

/**
 * make_theme 的效果核验（2026-11-27）：守「工具说已换色 ↔ 设计层当前配色 id 真是它」这条等号。
 *
 * provider 成功文本里带 `id=<主题id>`；核验时读 [BrewThemeManager.activeCustomId] 对账。
 * 失败文本（「主题生成失败…」）已诚实、不核验；文本里没 id（异常分支）也不核验。
 *
 * 🚨 眼镜配色推送无 sink 属**如实声明**，不是失败——provider 文本已写明「眼镜端不会变色」，
 * 核验器不把「眼镜没变」判成 Failed（那是设计内状态，不是声明与状态不符）。
 */
internal object MakeThemeEffectChecker : ToolEffectChecker {

    /** 激活 id 探针（测试注入；生产 = BrewThemeManager 真实状态）。 */
    @Volatile
    internal var activeIdProbe: () -> String? = { BrewThemeManager.activeCustomId }

    /** 激活壁纸探针（测试注入；生产 = WallpaperStore 真实状态）；主题带壁纸才核验。 */
    @Volatile
    internal var activeWallpaperIdProbe: () -> String? = { WallpaperStore.activeWallpaper?.id }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (toolResult.startsWith("主题生成失败") || toolResult.startsWith("主题生成异常")) return null
        val id = Regex("id=(custom-[0-9a-f-]+)").find(toolResult)?.groupValues?.get(1) ?: return null
        val active = activeIdProbe()
        if (active != id) {
            return EffectVerification.Failed(
                "工具宣称主题「$id」已应用到手机端，但当前激活配色 id=${active ?: "无"}——不要向用户宣称已换色",
            )
        }
        // 「图片当壁纸」的等号：宣称背景已换 ⇔ 当前激活壁纸真是那张图。
        // 壁纸失败时工具文本只说失败、不带壁纸 id，这里自然不核验。
        val claimedWallpaper = Regex("壁纸 id=(dsh-wall-[0-9A-Za-z-]+)")
            .find(toolResult)?.groupValues?.get(1)
        if (claimedWallpaper != null && activeWallpaperIdProbe() != claimedWallpaper) {
            return EffectVerification.Failed(
                "工具宣称聊天背景已设为壁纸 $claimedWallpaper，但当前激活壁纸 id=${activeWallpaperIdProbe() ?: "无"}" +
                    "——不要向用户宣称背景已换",
            )
        }
        return EffectVerification.Verified("主题已激活（id=$id）")
    }
}

/**
 * send_sms 的效果核验：provider 已经做了本机上最强的确认——**同步等系统发送回执**
 * （BroadcastReceiver + RESULT_OK 才报成功），所以「已发送」文本本身就可信；
 * 核验器守的是另一条等式：**宣称发送的内容 = 用户请求的内容**。
 * 回执文本由 provider 拼装，若正文/收件人在解析或拼装环节被静默改写（截断、并发串台、
 * 编码问题），模型会拿着「已发送：原文」宣称发了原文，而真正发出去的是别的东西——
 * 不可逆的外部副作用没有「错了再改」的余地，必须在这里拦住。
 *
 * ## 判据（克制：只有模型可能得出错误结论时才纠正）
 * - 成功文本（「已发送短信给…」开头）→ 断言回执包含请求的**正文原文**；收件人若为
 *   号码形状，再断言回执包含归一化后的号码（姓名路径的号码解析在通讯录里，核验层够不到）；
 * - **不核验**：超时文本（「已提交…没收到回执…请在手机上确认」——provider 已如实说明
 *   且明确禁止宣称已发出）、权限/缺参/发送失败等一切失败文本；
 * - **被审批门拒绝的调用到不了这里**：Deny 在 executeToolWithApproval 里提前返回，
 *   ToolRegistry.execute（核验接入点）不会执行——「被拒」是结构性隔离，不靠核验器。
 *
 * ⚠️ 与 PhoneTools.sendSms 的成功/失败措辞耦合：改那边文本必须同步这里的判据
 * （SmsEffectCheckerTest 对成功/超时文本都有断言）。
 */
internal object SmsEffectChecker : ToolEffectChecker {

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已发送短信给")) return null
        return verifySmsClaim(
            message = args.optString("message"),
            to = args.optString("to"),
            toolResult = toolResult,
        )
    }
}

/** 与 PhoneTools.sendSms 的号码判定同形状：号码直接用，姓名走通讯录 */
private val SMS_NUMBER_SHAPE = Regex("^[+\\d][\\d\\s-]{2,}$")

/**
 * 短信声明一致性三态映射（纯 JVM 可测）：回执不含请求正文 → Failed；
 * 号码形状收件人但回执不含归一化号码 → Failed；否则 Verified。
 */
internal fun verifySmsClaim(message: String, to: String, toolResult: String): EffectVerification {
    val text = message.trim()
    if (text.isNotEmpty() && !toolResult.contains(text)) {
        return EffectVerification.Failed(
            "发送回执中的正文与请求不符——请核对实际发出的内容并如实告知用户，不要宣称原文已发出",
        )
    }
    val target = to.trim()
    if (target.matches(SMS_NUMBER_SHAPE)) {
        val number = target.replace(" ", "")
        if (!toolResult.contains(number)) {
            return EffectVerification.Failed(
                "发送回执中的号码（$number）与请求不符——请核对实际收件人并如实告知用户",
            )
        }
    }
    return EffectVerification.Verified("发送回执与请求参数一致（正文与收件人）")
}

// ════════════════════════════════════════════════════════════════════════
// set_phone_volume 效果核验：工具文本"已把媒体音量设为 N%"里 N 与 AudioManager 实测对账
// （Provider 内部用 target/maxVol 整数设置，核验按百分比匹配）
// ════════════════════════════════════════════════════════════════════════

internal object SetPhoneVolumeEffectChecker : ToolEffectChecker {

    @Volatile
    internal var volumeProbe: (Context) -> Int? = { ctx ->
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            if (max > 0) cur * 100 / max else null
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已把媒体音量设为")) return null
        val claimedPct = Regex("已把媒体音量设为 (\\d+)%").find(toolResult)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val actualPct = volumeProbe(context)
            ?: return EffectVerification.Unverified("无法读取当前媒体音量，核验器不可用")
        // AudioManager setStreamVolume 是同步生效的；provider 已经在 catch 里做了 try 保护
        // （失败文本以"设置音量失败"开头不会走到这里），所以差异只可能来自多并发或系统限制
        val diff = kotlin.math.abs(claimedPct - actualPct)
        return if (diff <= 3) {
            EffectVerification.Verified("媒体音量已生效（当前 ${actualPct}%）")
        } else {
            EffectVerification.Failed(
                "工具宣称音量已设为 ${claimedPct}%，但实际当前为 ${actualPct}%——不要向用户宣称已调到位",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// set_flashlight 效果核验：CameraManager.getTorchStrengthLevel("0") 探测
// getTorchStrengthLevel 在 torch 关时返回 0、开时返回 ≥ 1 的 strength level（最大值=device 支持）
// ════════════════════════════════════════════════════════════════════════

internal object SetFlashlightEffectChecker : ToolEffectChecker {

    @Volatile
    internal var torchProbe: (Context) -> Boolean? = { ctx ->
        runCatching {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager
                ?: return@runCatching null
            val level = cm.getTorchStrengthLevel("0")
            // 某些机型关时返回 0、开时返回 max（通常 1）；取 level > 0 作为"开"判据
            level > 0
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        val shouldBe = when {
            toolResult == "手电筒已打开" -> true
            toolResult == "手电筒已关闭" -> false
            else -> return null // 失败文本、无闪光灯文本等已诚实
        }
        val actual = torchProbe(context)
            ?: return EffectVerification.Unverified("无法探测手电筒状态（可能 CameraManager 不可用）")
        return when {
            actual == shouldBe -> EffectVerification.Verified("手电筒${if (shouldBe) "已打开" else "已关闭"}")
            shouldBe && !actual ->
                EffectVerification.Failed("工具宣称手电筒已打开，但当前实际处于关闭状态——可能被相机占用或机型不支持自动切换")
            !shouldBe && actual ->
                EffectVerification.Failed("工具宣称手电筒已关闭，但当前实际仍在打开——请如实告知用户状态未同步")
            else -> null
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// manage_timer / schedule_agent_task 效果核验：TimerScheduler.tasks 列表查询
// Provider 在 addTask 后返回成功文本；核验器断言任务真的进了列表
// ════════════════════════════════════════════════════════════════════════

internal object ManageTimerEffectChecker : ToolEffectChecker {

    @Volatile
    internal var tasksProbe: (Context) -> List<Any>? = { ctx ->
        runCatching {
            val app = ctx.applicationContext as? com.rokidlab.phone.app.LabApplication
                ?: return@runCatching null
            // TimerTask 定义在 ui 包（非公开），这里只返回 name 列表（Any 占位，测试可注入 Mock）
            app.timerScheduler.tasks.map { (it as com.rokidlab.phone.adb.ui.TimerTask).name }
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        // 只核验 create 成功分支；list/cancel 动作不适用（list 是查询本就诚实；cancel 的效果在 TimerScheduler.deleteTask 里）
        val isCreate = toolResult.startsWith("已设置定时任务：")
        if (!isCreate) return null
        val claimedContent = args.optString("content").trim()
        if (claimedContent.isEmpty()) return null // 没有具体内容，无法对账
        val names = tasksProbe(context)
            ?: return EffectVerification.Unverified("无法读取定时任务列表，核验器不可用")
        // TimerScheduler.addTask 是同步的——刚 add 完读 tasks 应该看得到
        val exists = names.any { it.toString().contains(claimedContent) }
        return if (exists) {
            EffectVerification.Verified("定时任务已登记")
        } else {
            EffectVerification.Failed(
                "工具宣称定时任务已创建，但任务列表里找不到「$claimedContent」——不要向用户宣称已设置成功",
            )
        }
    }
}

internal object ScheduleAgentTaskEffectChecker : ToolEffectChecker {

    @Volatile
    internal var tasksProbe: (Context) -> List<Any>? = ManageTimerEffectChecker.tasksProbe

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已安排自主任务")) return null
        val claimedName = args.optString("name").trim().ifBlank { "自主任务" }
        val names = tasksProbe(context)
            ?: return EffectVerification.Unverified("无法读取定时任务列表，核验器不可用")
        val exists = names.any { it.toString() == claimedName || it.toString().contains(claimedName) }
        return if (exists) {
            EffectVerification.Verified("自主任务已登记")
        } else {
            EffectVerification.Failed(
                "工具宣称自主任务「$claimedName」已安排，但任务列表里找不到它——不要向用户宣称已设置成功",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// find_phone 效果核验：PhoneFinder 响铃状态查询
// ════════════════════════════════════════════════════════════════════════

internal object FindPhoneEffectChecker : ToolEffectChecker {

    @Volatile
    internal var ringingProbe: () -> Boolean? = {
        runCatching { com.rokidlab.phone.ai.PhoneFinder.ringing.value }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("手机已开始响铃")) return null // 失败文本、ALREADY_RINGING 分支已诚实
        val ringing = ringingProbe()
            ?: return EffectVerification.Unverified("无法查询响铃状态")
        return if (ringing) {
            EffectVerification.Verified("正在响铃中")
        } else {
            EffectVerification.Failed(
                "工具宣称手机已开始响铃，但当前未在响铃——可能铃声文件不可用或被系统静音拦截",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// create_goal 效果核验：GoalStore 活跃目标表查询
// Provider 里已经做了"最多 MAX_ACTIVE_GOALS 个"检查（返回失败文本则不进核验）
// 成功分支断言新目标真的进了活跃列表
// ════════════════════════════════════════════════════════════════════════

internal object CreateGoalEffectChecker : ToolEffectChecker {

    @Volatile
    internal var activeGoalTitlesProbe: (Context) -> List<String>? = { ctx ->
        runCatching {
            com.rokidlab.phone.proactive.GoalStore.get(ctx).active().map { it.title }
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已立下目标")) return null // 失败文本（已有上限）已诚实
        val claimedTitle = args.optString("title").trim()
        if (claimedTitle.isEmpty()) return null
        val titles = activeGoalTitlesProbe(context)
            ?: return EffectVerification.Unverified("无法读取目标列表")
        val exists = titles.any { it == claimedTitle || it.contains(claimedTitle) }
        return if (exists) {
            EffectVerification.Verified("目标「$claimedTitle」已登记")
        } else {
            EffectVerification.Failed(
                "工具宣称目标「$claimedTitle」已立下，但活跃目标列表里找不到它——不要向用户宣称已创建成功",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// control_music 效果核验：MusicPlayerController.isPlaying() + currentTitle 对账
// play 成功文本 "已开始播放《...》" → probe.isPlaying 应为 true
// stop 成功文本 "已停止播放音乐" → probe.isPlaying 应为 false
// ════════════════════════════════════════════════════════════════════════

internal object ControlMusicEffectChecker : ToolEffectChecker {

    @Volatile
    internal var isPlayingProbe: () -> Boolean? = {
        runCatching { com.rokidlab.phone.ai.MusicPlayerController.isPlaying() }.getOrNull()
    }

    @Volatile
    internal var currentTitleProbe: () -> String? = {
        runCatching { com.rokidlab.phone.ai.MusicPlayerController.currentTitle }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        val shouldBePlaying = when {
            toolResult.startsWith("已停止播放音乐") -> false
            toolResult.startsWith("已开始播放") -> true
            else -> return null // 失败文本（播放失败、没找到歌曲等）已诚实
        }
        val actual = isPlayingProbe()
            ?: return EffectVerification.Unverified("无法探测音乐播放状态")
        return when {
            actual == shouldBePlaying -> {
                val extra = if (shouldBePlaying) {
                    currentTitleProbe()?.let { title ->
                        if (title.isNotBlank()) "（正在播放《$title》）" else ""
                    } ?: ""
                } else ""
                EffectVerification.Verified("音乐状态已生效$extra")
            }
            shouldBePlaying && !actual ->
                EffectVerification.Failed(
                    "工具宣称音乐已开始播放，但当前实际未在播放——可能音频源加载失败或播放器被系统杀死",
                )
            !shouldBePlaying && actual ->
                EffectVerification.Failed(
                    "工具宣称音乐已停止，但当前实际仍在播放——请如实告知用户状态未同步",
                )
            else -> null
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// set_phone_alarm 效果核验：AlarmManager.getNextAlarmClock() 探测
// setPhoneAlarm 走 AlarmClock.ACTION_SET_ALARM + EXTRA_SKIP_UI=true
// 闹钟成功文本 "已设置手机闹钟：HH:MM（label）" → 断言下次闹钟不为 null
// countdown 成功文本 "已设置手机倒计时：N 分钟后提醒（label）" → 较难 probe（timer 与 alarm 是不同分支），
//   只在绝对时间闹钟分支做核验，倒计时分支返回 null 跳过
// ════════════════════════════════════════════════════════════════════════

internal object SetPhoneAlarmEffectChecker : ToolEffectChecker {

    @Volatile
    internal var nextAlarmProbe: (Context) -> Boolean? = { ctx ->
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            am?.nextAlarmClock != null
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        // 只核验绝对时间闹钟分支；倒计时分支（ACTION_SET_TIMER）的 timer 不走 AlarmManager.getNextAlarmClock
        val isAbsoluteAlarm = toolResult.startsWith("已设置手机闹钟：")
        if (!isAbsoluteAlarm) return null
        val hasAlarm = nextAlarmProbe(context)
            ?: return EffectVerification.Unverified("无法读取闹钟状态（可能 AlarmManager 不可用）")
        return if (hasAlarm) {
            EffectVerification.Verified("闹钟已登记")
        } else {
            // 某些机型上 AlarmClock.ACTION_SET_ALARM + EXTRA_SKIP_UI=true 会被静默忽略
            // （时钟 App 不支持 SKIP_UI 直接设闹钟）；如实回报让模型别吹"已设好"
            EffectVerification.Failed(
                "工具宣称闹钟已设置，但 AlarmManager 未查到下次闹钟——可能当前设备不支持 EXTRA_SKIP_UI 静默设闹钟，或时钟 App 拒绝了请求",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// launch_glasses_app 效果核验：ADB 查询眼镜端已启动进程
// 成功文本 "已为你打开 $appName（$pkg）" → 断言 pkg 在眼镜端进程列表里
// ════════════════════════════════════════════════════════════════════════

internal object LaunchGlassesAppEffectChecker : ToolEffectChecker {

    @Volatile
    internal var runningOnGlassesProbe: (Context, String) -> Boolean? = { ctx, pkg ->
        runCatching {
            com.rokidlab.phone.ai.ToolRegistry.adbClient(ctx)
                ?.executeShellCommand("pm list packages --running 2>/dev/null")
                ?.contains(pkg)
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已为你打开")) return null
        val pkg = Regex("""（([\w.]+)）""").find(toolResult)?.groupValues?.get(1)
            ?: args.optString("packageName").ifBlank { args.optString("pkg") }
        if (pkg.isBlank()) return null
        val running = runningOnGlassesProbe(context, pkg)
            ?: return EffectVerification.Unverified("无法查询眼镜端进程状态（ADB 未连接？）")
        return if (running) {
            EffectVerification.Verified("眼镜端应用已启动")
        } else {
            EffectVerification.Failed(
                "工具宣称已打开眼镜应用 $pkg，但进程列表里没找到——可能应用启动后立即崩溃，或眼镜端 CXR 服务不可用",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// manage_glasses_app 效果核验：install/stop/uninstall 三分支
// install → 包在 pm list packages 里
// stop → 包不在 pm list packages --running 里
// uninstall → 包不在 pm list packages 里
// ════════════════════════════════════════════════════════════════════════

internal object ManageGlassesAppEffectChecker : ToolEffectChecker {

    @Volatile
    internal var installedOnGlassesProbe: (Context, String) -> Boolean? = { ctx, pkg ->
        runCatching {
            com.rokidlab.phone.ai.ToolRegistry.adbClient(ctx)
                ?.executeShellCommand("pm list packages 2>/dev/null")
                ?.contains(pkg)
        }.getOrNull()
    }

    @Volatile
    internal var runningOnGlassesProbe2: (Context, String) -> Boolean? = { ctx, pkg ->
        runCatching {
            com.rokidlab.phone.ai.ToolRegistry.adbClient(ctx)
                ?.executeShellCommand("pm list packages --running 2>/dev/null")
                ?.contains(pkg)
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        val pkg = args.optString("packageName").ifBlank { args.optString("pkg") }
        if (pkg.isBlank()) return null
        return when {
            toolResult.startsWith("已把「") -> {
                // install 分支
                val installed = installedOnGlassesProbe(context, pkg)
                    ?: return EffectVerification.Unverified("无法查询眼镜端包列表")
                if (installed) EffectVerification.Verified("眼镜端应用已安装")
                else EffectVerification.Failed(
                    "工具宣称已安装 $pkg 到眼镜，但 pm list packages 里没找到——安装可能失败",
                )
            }
            toolResult.startsWith("已停止眼镜应用") -> {
                val running = runningOnGlassesProbe2(context, pkg)
                    ?: return EffectVerification.Unverified("无法查询眼镜端进程状态")
                if (!running) EffectVerification.Verified("眼镜端应用已停止")
                else EffectVerification.Failed(
                    "工具宣称已停止 $pkg，但进程仍在运行——请如实告知用户状态未同步",
                )
            }
            toolResult.startsWith("已从眼镜卸载") -> {
                val installed = installedOnGlassesProbe(context, pkg)
                    ?: return EffectVerification.Unverified("无法查询眼镜端包列表")
                if (!installed) EffectVerification.Verified("眼镜端应用已卸载")
                else EffectVerification.Failed(
                    "工具宣称已卸载 $pkg，但 pm list packages 里仍存在——卸载可能失败",
                )
            }
            else -> null
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// save_code_file 效果核验：文件是否真的写入下载目录
// 成功文本里包含文件路径 → probe 检查 File.exists()
// ════════════════════════════════════════════════════════════════════════

internal object SaveCodeFileEffectChecker : ToolEffectChecker {

    @Volatile
    internal var fileExistsProbe: (String) -> Boolean? = { path ->
        runCatching { java.io.File(path).exists() }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        // 成功文本样："已写入 下载/MyProject/index.html（1.2 KB）"
        // 下游 WebTools.writeProjectFile 可能有变体——用 contains 匹配而非 startsWith
        val pathMatch = Regex("""下载/[^\s]+/[^\s]+""").find(toolResult)
            ?: Regex("""已写入[^\n]*""").find(toolResult)
                ?.value?.let { m -> Regex("""(/[\w./-]+\.\w+)""").find(m)?.groupValues?.get(1) }
            ?: return null
        // 直接从 args 取 projectName + fileName 拼路径（更可靠）
        val project = args.optString("projectName").trim()
        val fileName = args.optString("fileName").ifBlank { args.optString("path") }.trim()
        val candidates = mutableListOf<String>()
        if (project.isNotBlank() && fileName.isNotBlank()) {
            candidates += "${context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)}/$project/$fileName"
        }
        candidates += context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)?.absolutePath.orEmpty()
        val anyExist = candidates.mapNotNull { fileExistsProbe(it) }.any { it }
        return if (anyExist) {
            EffectVerification.Verified("文件已落盘")
        } else {
            EffectVerification.Unverified("无法确认文件落盘（路径探测失败，可能 probe 不可用）")
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// delete_file 效果核验：文件是否真的从下载目录消失
// 成功文本样："已删除 index.html（2.1 KB）"
// ════════════════════════════════════════════════════════════════════════

internal object DeleteFileEffectChecker : ToolEffectChecker {

    @Volatile
    internal var fileExistsProbe: (String) -> Boolean? = { path ->
        runCatching { java.io.File(path).exists() }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已删除")) return null
        val project = args.optString("projectName").trim()
        val fileName = args.optString("path").ifBlank { args.optString("filePath") }.trim()
        if (project.isBlank() || fileName.isBlank()) return null
        val fullPath = "${context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)}/$project/$fileName"
        val exists = fileExistsProbe(fullPath)
            ?: return EffectVerification.Unverified("无法确认文件状态")
        return if (!exists) {
            EffectVerification.Verified("文件已删除")
        } else {
            EffectVerification.Failed(
                "工具宣称已删除 $fileName，但文件仍存在——删除可能失败或删了错误路径",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// take_screenshot 效果核验：截图文件是否真的生成
// 成功文本样："已截图 /sdcard/Android/data/.../screenshot_xxx.png"
// ════════════════════════════════════════════════════════════════════════

internal object TakeScreenshotEffectChecker : ToolEffectChecker {

    @Volatile
    internal var fileExistsProbe: (String) -> Boolean? = { path ->
        runCatching { java.io.File(path).exists() }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        // 成功文本样："已截图 /sdcard/.../screenshot_20261206_123456.png（1280×720, 45 KB）"
        val pathMatch = Regex("""已截图\s+(\S+)""").find(toolResult)?.groupValues?.get(1)
            ?: return null
        val exists = fileExistsProbe(pathMatch)
            ?: return EffectVerification.Unverified("无法确认截图文件状态")
        return if (exists) {
            EffectVerification.Verified("截图已生成")
        } else {
            EffectVerification.Failed(
                "工具宣称已截图，但文件 $pathMatch 不存在——截图可能失败或路径不匹配",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// 第二批（2026-12-16）：高频工具效果核验。三态映射全部抽成纯函数供 JVM 单测，
// 依赖 Context / MediaStore / CalendarContract 的探测走 @Volatile 接缝注入。
// ════════════════════════════════════════════════════════════════════════

/**
 * write_clipboard 的效果核验：守「宣称复制的内容 = 剪贴板里实际的内容」这条等号。
 *
 * provider（PhoneTools.writeClipboard）在 setPrimaryClip 后返回成功文本，成功文本里
 * 带内容前 60 字 + 总字数。真正的风险不是"没写进去"（setPrimaryClip 同步、异常已被
 * provider 的 try/catch 判失败），而是**写入内容与请求串台/截断**——模型会拿着
 * 「已复制到剪贴板：X」宣称复制了 X，而剪贴板里可能是别的东西（多轮并发、参数被
 * 静默截断）。与 send_sms 的「回执正文 = 请求正文」同型。
 *
 * 判据（克制）：
 * - 成功文本（「已复制到剪贴板：」开头）→ 读回主剪贴板，断言其正文包含请求的完整文本；
 * - 失败文本（「请提供…」/「复制失败…」）已诚实，不核验；
 * - 读回失败（App 退到后台 / Android 10+ 前台限制 / 剪贴板含非文本）→ Unverified，
 *   不判 Failed（读不到不等于写失败，别制造假警报）。
 *
 * ⚠️ 与 PhoneTools.writeClipboard 的成功文本耦合，改措辞必须同步本判据。
 */
internal object WriteClipboardEffectChecker : ToolEffectChecker {

    /** 剪贴板正文读回探针（测试注入；生产 = ClipboardManager.primaryClip 主文本）。 */
    @Volatile
    internal var clipboardTextProbe: (Context) -> String? = { ctx ->
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return@runCatching null
            if (!cm.hasPrimaryClip()) return@runCatching null
            cm.primaryClip?.getItemAt(0)?.text?.toString()
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已复制到剪贴板")) return null
        val claimed = args.optString("text").trim()
        if (claimed.isEmpty()) return null
        val actual = clipboardTextProbe(context)
            ?: return EffectVerification.Unverified("无法读回剪贴板正文（App 可能在后台或剪贴板非文本），写入内容未核验")
        return verifyClipboardClaim(claimed, actual)
    }
}

/** 剪贴板声明一致性三态映射（纯 JVM 可测）。 */
internal fun verifyClipboardClaim(claimed: String, actual: String): EffectVerification =
    if (actual.contains(claimed)) {
        EffectVerification.Verified("剪贴板正文与请求内容一致（共 ${claimed.length} 字）")
    } else {
        EffectVerification.Failed(
            "工具宣称已复制「${claimed.take(30)}」，但读回的剪贴板正文与之不符——请如实告知用户复制的内容可能不对",
        )
    }

/**
 * download_file 的效果核验：守「宣称下载成功 ↔ 下载目录里真有一个非空文件」这条等号。
 *
 * provider（WebTools.downloadFile）流式下载完成后返回「已下载 name（size）到…」，
 * 但 MediaStore.insert 拿到 Uri ≠ 内容真的落盘完整（写中断、IS_PENDING 未复位、
 * 下载 0 字节等都可能让"已下载"变成打不开的残 file）。与 show_image 本地源
 * 「200 但空体」同型——文件存在且非空才算效果达成。
 *
 * 判据（克制）：
 * - 成功文本（「已下载 」开头）→ 从文本解析文件名，查下载目录文件大小；
 * - 失败文本（「下载失败…」）已诚实，不核验；
 * - 查不到大小（MediaStore 查询异常 / 路径解析失败）→ Unverified，不判 Failed。
 *
 * ⚠️ 与 WebTools.downloadFile 的成功文本耦合，改措辞必须同步本判据。
 */
internal object DownloadFileEffectChecker : ToolEffectChecker {

    /** 文件字节数探针（测试注入；生产 = MediaStore.Downloads 按文件名查 SIZE）。 */
    @Volatile
    internal var fileSizeProbe: (Context, String) -> Long? = { ctx, name ->
        runCatching {
            val resolver = ctx.contentResolver
            val cursor = resolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore.MediaColumns.SIZE),
                "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(name),
                null,
            )
            cursor?.use { c ->
                if (c.moveToFirst()) c.getLong(c.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.SIZE))
                else null
            }
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已下载 ")) return null
        // 成功文本："已下载 name（size）到「手机存储/...」。" —— name 是清洗后的真实文件名，
        // 比 args.fileName 更可靠（后者可能因 URL 推断被改写），故从文本解析。
        val name = Regex("""已下载\s+(.+?)（""").find(toolResult)?.groupValues?.get(1)?.trim()
            ?: return null
        val size = fileSizeProbe(context, name)
            ?: return EffectVerification.Unverified("无法查询下载文件大小（MediaStore 不可用），落盘效果未核验")
        return verifyDownloadClaim(name, size)
    }
}

/** 下载落盘三态映射（纯 JVM 可测）：size<=0 → Failed（残文件/空文件）。 */
internal fun verifyDownloadClaim(name: String, sizeBytes: Long?): EffectVerification =
    when {
        sizeBytes == null -> EffectVerification.Unverified("下载目录里查不到文件「$name」，落盘效果未核验")
        sizeBytes <= 0L -> EffectVerification.Failed(
            "工具宣称已下载「$name」，但下载目录里的文件为 0 字节——可能是中断的残文件，请如实告知用户",
        )
        else -> EffectVerification.Verified("文件已落盘（$sizeBytes 字节）")
    }

/** 日历事件标题快照（探测接缝返回值；纯数据，JVM 可构造）。 */
internal data class CalendarEventState(val found: Boolean)

/**
 * manage_calendar create 的效果核验：守「宣称已创建日程 ↔ 日历里真有这个标题」。
 *
 * provider（PhoneTools.addCalendarEvent）在 CalendarContract.Events.CONTENT_URI insert
 * 返回非 null 时报「已创建日程「title」…」。insert 成功但被日历 App / 同步服务
 * 静默丢弃、或写入了另一个账户导致用户在日历里看不到，是"成功但业务失败"的现实风险。
 *
 * 判据（克制）：
 * - 只核验 create 成功文本（「已创建日程「」开头）；query 是查询本就诚实，失败文本已如实；
 * - 用标题查日历事件，查得到 → Verified，查不到 → Failed；
 * - 查询异常 / READ_CALENDAR 未授权 → Unverified（不是写失败，别放假警报）。
 *
 * ⚠️ 与 PhoneTools.addCalendarEvent 的成功文本耦合，改措辞必须同步本判据。
 */
internal object ManageCalendarEffectChecker : ToolEffectChecker {

    /** 日历事件标题探测（测试注入；生产 = ContentResolver query Events by TITLE）。 */
    @Volatile
    internal var eventTitleProbe: (Context, String) -> CalendarEventState? = { ctx, title ->
        runCatching {
            val cursor = ctx.contentResolver.query(
                android.provider.CalendarContract.Events.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Events.TITLE),
                "${android.provider.CalendarContract.Events.TITLE}=?",
                arrayOf(title),
                null,
            )
            cursor?.use { CalendarEventState(it.count > 0) }
        }.getOrNull()
    }

    override fun check(context: Context, args: JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已创建日程「")) return null
        val title = Regex("""已创建日程「(.+?)」""").find(toolResult)?.groupValues?.get(1)
            ?: args.optString("title").trim()
        if (title.isBlank()) return null
        val state = eventTitleProbe(context, title)
            ?: return EffectVerification.Unverified("无法查询日历事件（权限或未授权），日程创建未核验")
        return verifyCalendarClaim(title, state)
    }
}

/** 日历登记三态映射（纯 JVM 可测）。 */
internal fun verifyCalendarClaim(title: String, state: CalendarEventState): EffectVerification =
    if (state.found) {
        EffectVerification.Verified("日历中存在日程「$title」")
    } else {
        EffectVerification.Failed(
            "工具宣称日程「$title」已创建，但日历里查不到——可能写入了其他账户或被静默丢弃，请如实告知用户",
        )
    }

// ════════════════════════════════════════════════════════════════════════
// 第三批（2026-12-16 扩面）：文件写入类 + 日历删改
//
// 判据修正：第二批把「高频」当成硬门槛是过度保守——核验器是低成本护栏，
// 真正该卡的只有三条：①成功文本明确（能精确匹配、不误伤失败文本）
// ②状态可同步探测（本地文件/日历 ContentResolver 都能当场读回）
// ③假成功风险真实（写中断/0 字节/写错路径都真实发生过）。
//
// 文件类工具共享一个「文件存在 + 非空」探针接缝（FileState），
// 日历删改复用 CalendarEventState。三态映射全部抽成纯函数，JVM 可测。
// ════════════════════════════════════════════════════════════════════════

/** 文件探测快照（纯数据，JVM 可构造）：存在性与字节数。 */
internal data class FileState(val exists: Boolean, val sizeBytes: Long)

/**
 * 项目镜像文件探针：测试注入；生产 = FileWorkspace.resolveInProject(project, path) 后读 exists/length。
 * 与 SaveCodeFileEffectChecker 不同：那批查的是下载目录副本，本批查的是**项目镜像源**
 * （edit/apply/restore/move 都写在这里），两者不是同一路径，不能共用探针。
 */
@Volatile
internal var projectFileProbe: (android.content.Context, String, String) -> FileState? = { ctx, project, path ->
    runCatching {
        com.rokidlab.phone.ai.FileWorkspace.resolveInProject(ctx, project, path)?.let { f ->
            FileState(f.exists(), if (f.exists()) f.length() else 0L)
        }
    }.getOrNull()
}

/** 下载目录文件探针：测试注入；生产 = FileWorkspace.downloadAbsPath + java.io.File。 */
@Volatile
internal var downloadFileProbe: (android.content.Context, String) -> FileState? = { ctx, name ->
    runCatching {
        val f = java.io.File(com.rokidlab.phone.ai.FileWorkspace.downloadAbsPath(ctx, name))
        FileState(f.exists(), if (f.exists()) f.length() else 0L)
    }.getOrNull()
}

/** 文件写入三态（纯 JVM 可测）：存在且非空 → Verified；不存在/0 字节 → Failed；探测失败 → Unverified。 */
internal fun verifyFileWritten(label: String, state: FileState?): EffectVerification =
    when {
        state == null -> EffectVerification.Unverified("无法探测文件「$label」状态，写入效果未核验")
        !state.exists -> EffectVerification.Failed(
            "工具宣称已写入「$label」，但文件不存在——写入可能失败或路径不对，请如实告知用户",
        )
        state.sizeBytes <= 0L -> EffectVerification.Failed(
            "工具宣称已写入「$label」，但文件为 0 字节——可能是写中断的残文件，请如实告知用户",
        )
        else -> EffectVerification.Verified("「$label」已落盘（${state.sizeBytes} 字节）")
    }

/** 文件移动三态（纯 JVM 可测）：目标存在非空 + 源消失 → Verified；其余按证据判 Failed/Unverified。 */
internal fun verifyFileMoved(
    from: String,
    to: String,
    srcState: FileState?,
    dstState: FileState?,
): EffectVerification = when {
    srcState == null || dstState == null ->
        EffectVerification.Unverified("无法探测移动前后文件状态，移动效果未核验")
    !dstState.exists -> EffectVerification.Failed(
        "工具宣称已移动「$from」→「$to」，但目标不存在，请如实告知用户",
    )
    dstState.sizeBytes <= 0L -> EffectVerification.Failed(
        "工具宣称已移动「$from」→「$to」，但目标为 0 字节，请如实告知用户",
    )
    srcState.exists -> EffectVerification.Failed(
        "工具宣称已移动「$from」→「$to」，但源文件仍在——可能只复制未移动，请如实告知用户",
    )
    else -> EffectVerification.Verified("已移动「$from」→「$to」（源已消失、目标非空）")
}

// ── edit_text_file：成功文本「已覆盖「proj/path」…」/「已追加「proj/path」…」 ──
internal object EditTextFileEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已覆盖「") && !toolResult.startsWith("已追加「")) return null
        val project = args.optString("project").trim()
        val path = args.optString("path").trim()
        if (project.isBlank() || path.isBlank()) return null
        return verifyFileWritten("$project/$path", projectFileProbe(context, project, path))
    }
}

// ── apply_patch：成功文本「已对「proj/path」应用补丁…」 ──
internal object ApplyPatchEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已对「")) return null
        val project = args.optString("project").trim()
        val path = args.optString("path").trim()
        if (project.isBlank() || path.isBlank()) return null
        return verifyFileWritten("$project/$path", projectFileProbe(context, project, path))
    }
}

// ── restore_file：成功文本「已把「proj/path」恢复到备份…」 ──
internal object RestoreFileEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已把「")) return null
        val project = args.optString("project").trim()
        val path = args.optString("path").trim()
        if (project.isBlank() || path.isBlank()) return null
        return verifyFileWritten("$project/$path", projectFileProbe(context, project, path))
    }
}

// ── move_file：成功文本「已移动「from」→「to」…」；查目标非空 + 源消失 ──
internal object MoveFileEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已移动「")) return null
        val project = args.optString("project").trim()
        val from = args.optString("from").trim()
        val to = args.optString("to").trim()
        if (project.isBlank() || from.isBlank() || to.isBlank()) return null
        val src = projectFileProbe(context, project, from)
        val dst = projectFileProbe(context, project, to)
        return verifyFileMoved(from, to, src, dst)
    }
}

// ── zip_files：成功文本「已打包…为「手机存储/Download/name.zip」。」 ──
internal object ZipFilesEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已打包「")) return null
        val name = Regex("""手机存储/[^/]+/([^」]+)」""").find(toolResult)?.groupValues?.get(1)?.trim()
            ?: return null
        return verifyFileWritten(name, downloadFileProbe(context, name))
    }
}

// ── save_summary_txt：成功文本「总结已保存为 txt 文件：name（位于系统下载目录）…」 ──
internal object SaveSummaryTxtEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("总结已保存为 txt 文件：")) return null
        val name = Regex("""总结已保存为 txt 文件：(.+?)（""").find(toolResult)?.groupValues?.get(1)?.trim()
            ?: return null
        return verifyFileWritten(name, downloadFileProbe(context, name))
    }
}

// ── unzip_file：成功文本「已解压 N 个文件到「手机存储/Download/dir/」…」 ──
// 解压落点是目录，不是单文件：用该目录下任一文件非空的探针。
@Volatile
internal var unzipDirProbe: (android.content.Context, String) -> FileState? = { ctx, dir ->
    runCatching {
        val base = java.io.File(com.rokidlab.phone.ai.FileWorkspace.downloadAbsPath(ctx, ""))
        val target = java.io.File(base.parentFile, dir)
        val anyFile = target.listFiles()?.firstOrNull { it.isFile }
        FileState(target.isDirectory, anyFile?.length() ?: 0L)
    }.getOrNull()
}

/** 解压三态（纯 JVM 可测）：目录存在且有非空文件 → Verified。 */
internal fun verifyUnzipClaim(dir: String, state: FileState?): EffectVerification =
    when {
        state == null -> EffectVerification.Unverified("无法探测解压目录「$dir」，解压效果未核验")
        !state.exists -> EffectVerification.Failed(
            "工具宣称已解压到「$dir」，但目录不存在，请如实告知用户",
        )
        state.sizeBytes <= 0L -> EffectVerification.Failed(
            "工具宣称已解压到「$dir」，但目录里没有非空文件，可能解压到一半失败，请如实告知用户",
        )
        else -> EffectVerification.Verified("「$dir」已生成且含非空文件")
    }

internal object UnzipFileEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已解压 ")) return null
        val dir = Regex("""已解压\s+\d+\s+个文件到「手机存储/[^/]+/([^/」]+)/」""")
            .find(toolResult)?.groupValues?.get(1)?.trim()
            ?: return null
        return verifyUnzipClaim(dir, unzipDirProbe(context, dir))
    }
}

// ════════════════════════════════════════════════════════════════════════
// 日历删 / 改：复用 CalendarEventState 探测接缝（各自独立 @Volatile，避免测试串味）
// ════════════════════════════════════════════════════════════════════════

/** 日历删除三态（纯 JVM 可测）：事件已消失 → Verified；仍在 → Failed；探测不可用 → Unverified。 */
internal fun verifyCalendarDeletion(title: String, state: CalendarEventState?): EffectVerification =
    when {
        state == null -> EffectVerification.Unverified("无法查询日历事件，删除效果未核验")
        state.found -> EffectVerification.Failed(
            "工具宣称已删除日程「$title」，但日历里仍查得到——可能删了别的账户或命中了其他 id，请如实告知用户",
        )
        else -> EffectVerification.Verified("日历中已查不到日程「$title」")
    }

internal object DeleteCalendarEventEffectChecker : ToolEffectChecker {
    @Volatile
    internal var eventTitleProbe: (android.content.Context, String) -> CalendarEventState? = { ctx, title ->
        runCatching {
            val cursor = ctx.contentResolver.query(
                android.provider.CalendarContract.Events.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Events.TITLE),
                "${android.provider.CalendarContract.Events.TITLE}=?",
                arrayOf(title),
                null,
            )
            cursor?.use { CalendarEventState(it.count > 0) }
        }.getOrNull()
    }

    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已删除日程「")) return null
        val title = Regex("""已删除日程「(.+?)」""").find(toolResult)?.groupValues?.get(1)
            ?: args.optString("title").trim().takeIf { it.isNotBlank() }
            ?: return null
        return verifyCalendarDeletion(title, eventTitleProbe(context, title))
    }
}

internal object UpdateCalendarEventEffectChecker : ToolEffectChecker {
    @Volatile
    internal var eventTitleProbe: (android.content.Context, String) -> CalendarEventState? = { ctx, title ->
        runCatching {
            val cursor = ctx.contentResolver.query(
                android.provider.CalendarContract.Events.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Events.TITLE),
                "${android.provider.CalendarContract.Events.TITLE}=?",
                arrayOf(title),
                null,
            )
            cursor?.use { CalendarEventState(it.count > 0) }
        }.getOrNull()
    }

    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已更新日程「")) return null
        val title = Regex("""已更新日程「(.+?)」""").find(toolResult)?.groupValues?.get(1)
            ?: args.optString("title").trim().takeIf { it.isNotBlank() }
            ?: return null
        // update 成功但事件消失 = 真失败；查得到 = 至少事件还在（时间/备注是否真的改了不在最小探测范围）
        val state = eventTitleProbe(context, title)
            ?: return EffectVerification.Unverified("无法查询日历事件，更新效果未核验")
        return if (state.found) {
            EffectVerification.Verified("日历中仍有日程「$title」")
        } else {
            EffectVerification.Failed(
                "工具宣称已更新日程「$title」，但日历里查不到——可能更新时误删或被同步丢弃，请如实告知用户",
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
// 第四批（2026-12-16 复审再补）：本地 Store 状态可同步读回的剩余工具
// 用户质疑「确定不需要再增加了？」后按同一判据复扫——之前只扫了文件/日历，
// 漏了脚本库/目标/主动开关/任务卡这四类同样「成功文本明确 + 状态可探测」的。
// ════════════════════════════════════════════════════════════════════════

// ── delete_script：成功文本「已删除脚本「n」…」；查 ScriptStore.find(n) 是否消失 ──
/** 脚本是否仍存在（测试注入；生产 = ScriptStore.find(context, name) != null）。 */
@Volatile
internal var scriptExistsProbe: (android.content.Context, String) -> Boolean? = { ctx, name ->
    runCatching { com.rokidlab.phone.ai.ScriptStore.find(ctx, name) != null }.getOrNull()
}

/** 删除脚本三态（纯 JVM 可测）。 */
internal fun verifyScriptDeleted(name: String, stillExists: Boolean?): EffectVerification =
    when {
        stillExists == null -> EffectVerification.Unverified("无法查询脚本库，删除效果未核验")
        stillExists -> EffectVerification.Failed(
            "工具宣称已删除脚本「$name」，但脚本库里仍有——删除可能写回失败，请如实告知用户",
        )
        else -> EffectVerification.Verified("脚本「$name」已从脚本库消失")
    }

internal object DeleteScriptEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("已删除脚本「")) return null
        val name = Regex("""已删除脚本「(.+?)」""").find(toolResult)?.groupValues?.get(1)?.trim()
            ?: args.optString("name").trim().takeIf { it.isNotBlank() }
            ?: return null
        return verifyScriptDeleted(name, scriptExistsProbe(context, name))
    }
}

// ── update_goal 的 complete/drop：成功文本「已达成/已放弃目标「title」」;查 GoalStore status ──
/** 目标状态探测（测试注入；生产 = GoalStore.get(id).status）。 */
@Volatile
internal var goalStatusProbe: (android.content.Context, String) -> String? = { ctx, key ->
    runCatching {
        val store = com.rokidlab.phone.proactive.GoalStore.get(ctx)
        // goal_id 可能是 id 或标题：与 provider 的 resolveGoal 同口径（id 精确→标题精确→双向包含）
        val all = store.all()
        val goal = all.firstOrNull { it.id == key }
            ?: all.firstOrNull { it.title == key }
            ?: all.firstOrNull { it.title.contains(key) || key.contains(it.title) }
        goal?.status
    }.getOrNull()
}

/** 目标了结三态（纯 JVM 可测）：expected=done/dropped 与探测状态一致才 Verified。 */
internal fun verifyGoalSettled(title: String, expected: String, actualStatus: String?): EffectVerification =
    when {
        actualStatus == null -> EffectVerification.Unverified("无法查询目标状态，了结效果未核验")
        actualStatus == expected -> EffectVerification.Verified("目标「$title」状态已变为 $expected")
        else -> EffectVerification.Failed(
            "工具宣称目标「$title」已${if (expected == "done") "达成" else "放弃"}，但存储里的状态是「$actualStatus」——请如实告知用户",
        )
    }

internal object UpdateGoalEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        val expected = when {
            toolResult.startsWith("已达成目标「") -> com.rokidlab.phone.proactive.GOAL_STATUS_DONE
            toolResult.startsWith("已放弃目标「") -> com.rokidlab.phone.proactive.GOAL_STATUS_DROPPED
            else -> return null // add_step/complete_step/set_next_check 不在此批最小探测范围
        }
        val title = Regex("""已(?:达成|放弃)目标「(.+?)」""").find(toolResult)?.groupValues?.get(1)?.trim()
            ?: args.optString("goal_id").trim().takeIf { it.isNotBlank() }
            ?: return null
        return verifyGoalSettled(title, expected, goalStatusProbe(context, title))
    }
}

// ── manage_proactive toggle：成功文本「已开启/关闭「X」」；查 gate.isFeatureOn ──
/** 开关状态探测（测试注入；生产 = ProactiveGate.get(ctx).isFeatureOn(feature)）。featureId 用 args.feature。 */
@Volatile
internal var proactiveFeatureProbe: (android.content.Context, String) -> Boolean? = { ctx, featureId ->
    runCatching {
        val feature = com.rokidlab.phone.proactive.ProactiveGatePolicy.ProactiveFeature.of(featureId)
        feature?.let { com.rokidlab.phone.proactive.ProactiveGate.get(ctx).isFeatureOn(it) }
    }.getOrNull()
}

/** 主动开关三态（纯 JVM 可测）。 */
internal fun verifyProactiveToggle(label: String, expectedOn: Boolean, actualOn: Boolean?): EffectVerification =
    when {
        actualOn == null -> EffectVerification.Unverified("无法查询「$label」开关状态，切换效果未核验")
        actualOn == expectedOn -> EffectVerification.Verified("「$label」已${if (expectedOn) "开启" else "关闭"}")
        else -> EffectVerification.Failed(
            "工具宣称已${if (expectedOn) "开启" else "关闭"}「$label」，但开关实际是${if (actualOn) "开" else "关"}——请如实告知用户",
        )
    }

internal object ManageProactiveEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        // 成功文本形如「已开启「早晚安」。\n…」，取首行的 label；feature id 从 args 取（更可靠）
        val firstLine = toolResult.lineSequence().firstOrNull().orEmpty()
        if (!firstLine.startsWith("已开启「") && !firstLine.startsWith("已关闭「")) return null
        val expectedOn = firstLine.startsWith("已开启「")
        val label = Regex("""已(?:开启|关闭)「(.+?)」""").find(firstLine)?.groupValues?.get(1)?.trim()
            ?: return null
        val featureId = args.optString("feature").trim().lowercase()
        if (featureId.isBlank()) return null
        return verifyProactiveToggle(label, expectedOn, proactiveFeatureProbe(context, featureId))
    }
}

// ── clear_agent_task：成功文本「已放弃未完成的任务记录。」；查 readCard 是否清空 ──
/** 任务卡是否仍在（测试注入；生产 = AgentTaskStore.readCard(context) != null）。 */
@Volatile
internal var taskCardProbe: (android.content.Context) -> Boolean? = { ctx ->
    runCatching {
        com.rokidlab.phone.ai.AgentTaskStore.readCard(
            ctx,
            com.rokidlab.phone.ai.AgentSessionManager.currentSessionId(),
        ) != null
    }.getOrNull()
}

/** 清空任务三态（纯 JVM 可测）。 */
internal fun verifyTaskCleared(stillPresent: Boolean?): EffectVerification =
    when {
        stillPresent == null -> EffectVerification.Unverified("无法查询任务记录，清空效果未核验")
        stillPresent -> EffectVerification.Failed(
            "工具宣称已放弃未完成任务记录，但任务卡仍在——清空可能失败，请如实告知用户",
        )
        else -> EffectVerification.Verified("未完成任务记录已清空")
    }

internal object ClearAgentTaskEffectChecker : ToolEffectChecker {
    override fun check(context: android.content.Context, args: org.json.JSONObject, toolResult: String): EffectVerification? {
        if (!toolResult.startsWith("好的，已放弃未完成的任务记录")) return null
        return verifyTaskCleared(taskCardProbe(context))
    }
}
