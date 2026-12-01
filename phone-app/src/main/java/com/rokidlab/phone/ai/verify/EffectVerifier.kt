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

    /** 声明表：按事故先例扩——show_image（10-15 封面事故）、glass_hud（10-26「说常驻却没保存」事故）、
     *  send_sms（不可逆外部副作用的「宣称内容=实际内容」等号） */
    private val checkers: Map<String, ToolEffectChecker> = mapOf(
        "show_image" to ShowImageEffectChecker,
        "glass_hud" to GlassHudEffectChecker,
        "send_sms" to SmsEffectChecker,
        "make_theme" to MakeThemeEffectChecker,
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
