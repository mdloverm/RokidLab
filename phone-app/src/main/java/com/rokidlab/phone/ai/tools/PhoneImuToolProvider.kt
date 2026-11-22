package com.rokidlab.phone.ai.tools

import android.content.Context
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.imu.PhoneImuFormatter
import com.rokidlab.phone.imu.PhoneImuHub
import com.rokidlab.phone.imu.PhoneMotionControl
import com.rokidlab.phone.imu.PhoneMotionRequestParser
import com.rokidlab.phone.imu.PhoneMotionStream
import org.json.JSONObject

/**
 * PhoneImuToolProvider —— 手机 IMU 查询域（模型侧薄壳）。
 *
 * ⚠️ 这里只是 [PhoneImuHub] 的一层文本适配：**底座在 Hub，不在工具**。
 * 后期做摇一摇 / 抬手 / 跌落 / 移动判定这类常驻事件驱动功能，请直接 acquire Hub 拿
 * `recentFrames()`，不要「调本工具再解析字符串」—— 工具返回的是给模型看的文本，
 * 走 execute 还要过审批 / 限流 / 事件流，语义完全不同。
 *
 * 数据源是**手机自身**的 SensorManager，纯本机可用（requiresGlasses=false，与
 * `MotionToolProvider` 那套读眼镜 IMU 的工具互补）。三轴 IMU 不需要任何运行时权限，
 * 因此不登记 AppPermission、也不拉权限桥；只有计步传感器才要 ACTIVITY_RECOGNITION。
 *
 * 工具查询走 60 秒租约（`PhoneImuHub.TOOL_LEASE_MS`），问完自动停采样，
 * 避免「问了一句手机姿态就永久常驻 50Hz」的功耗问题。
 */
internal object PhoneImuToolProvider : ToolProvider {

    override val toolNames = setOf(
        "get_phone_motion",
        "get_phone_motion_history",
        "control_phone_motion",
    )

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = "get_phone_motion",
            group = ToolRegistry.DOMAIN_PHONE,
            displayNameRes = R.string.ai_tool_get_phone_motion_name,
            descriptionRes = R.string.ai_tool_get_phone_motion_desc,
            risk = ToolRisk.READ_ONLY,
            statusText = "正在读取手机姿态…",
            schema = toolSchema(
                name = "get_phone_motion",
                description = "读取**手机自身** IMU 的当前状态（三轴加速度、角速度、四元数与相对姿态角），" +
                    "不需要连接眼镜、不需要任何权限。当用户问「我手机现在什么姿势」「手机是不是在动」" +
                    "「帮我把手机放平了没」，或 AI 需要结合手机朝向/晃动做判断时调用。\n" +
                    "⚠️ 数据口径：角度是相对设备自然方向的姿态（pitch/yaw/roll），**不是绝对罗盘朝向**；" +
                    "部分国产机型没有陀螺仪或旋转向量传感器，此时结果会明确标注「无」，只给加速度数据。" +
                    "返回「数据不可用」时请如实告知用户（息屏、省电限制或本机传感器缺失），" +
                    "**绝对不要编造角度或动作数值**。需要判断「刚才做了什么动作」用 get_phone_motion_history。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to emptyMap<String, Any>(),
                    "required" to emptyList<String>(),
                ),
            ),
        ),
        ToolEntry(
            name = "get_phone_motion_history",
            group = ToolRegistry.DOMAIN_PHONE,
            displayNameRes = R.string.ai_tool_get_phone_motion_history_name,
            descriptionRes = R.string.ai_tool_get_phone_motion_history_desc,
            risk = ToolRisk.READ_ONLY,
            statusText = "正在读取手机动作历史…",
            schema = toolSchema(
                name = "get_phone_motion_history",
                description = "读取**手机自身** IMU 最近一段时间的动作历史（加速度幅值序列、" +
                    "相对姿态角序列、角速度与加速度峰值），用于判断用户刚才摇动、晃动、静止还是移动了手机。" +
                    "当用户说「我刚才是不是摇了手机」「手机一直没动吧」「我走了多久」时调用。\n" +
                    "看序列趋势下判断：往复起伏=连续动作，长期平稳=静止，单次突变=单次动作。" +
                    "序列按真实时间戳取样，**不要假设固定采样率**；本机没有旋转向量时只有加速度序列可用。" +
                    "数据不足或不可用时如实告知用户，**绝对不要编造动作判定**。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "window_seconds" to mapOf(
                            "type" to "integer",
                            "description" to "回看时间窗（秒），默认 10，范围 1~60；判断「刚才一个动作」用默认值即可",
                        ),
                    ),
                    "required" to emptyList<String>(),
                ),
            ),
        ),
        ToolEntry(
            name = "control_phone_motion",
            group = ToolRegistry.DOMAIN_PHONE,
            displayNameRes = R.string.ai_tool_control_phone_motion_name,
            descriptionRes = R.string.ai_tool_control_phone_motion_desc,
            risk = ToolRisk.READ_ONLY,
            /**
             * pageOnly：主模型调它拿不到帧流（返回只是一句状态文本），反而会诱导
             * 「已经拿到数据」的幻觉，还可能白开一个常驻采样。与 get_cover_image 同型：
             * 结构性隔离优于提示词约束。页面经 list_tools 发现、经 ToolGateway.call 直达。
             * 生成期模型靠 lab-runtime.md §9.03 的范式写订阅代码，两件事不是一回事。
             */
            pageOnly = true,
            statusText = "正在订阅手机动作…",
            schema = toolSchema(
                name = "control_phone_motion",
                description = "订阅 / 退订**手机自身 IMU 的数值帧流**，供 AIUI 页面在 onMessage 里" +
                    "自己识别走路、摇一摇、静止等动作。仅供 AIUI 页面调用（主模型看不到本工具）。\n" +
                    "调用 start 后，宿主每 200ms 推一包 `{type:'phoneMotion', frames:[…]}` 的 hostMessage；" +
                    "每包带 1 帧最新数值（t 墙钟毫秒、ax/ay/az，有陀螺仪时 gx/gy/gz，有旋转向量时四元数）" +
                    "以及 caps 能力清单。**跨端只推数值，不推动作结论**：识别算法写在你自己的页面里，" +
                    "以后加新玩法不用改原生。\n" +
                    "⚠️ 必须在页面 onHide / 卸载时调 action=stop 退订；忘记退订也会在 60 秒租约到期后自动停。" +
                    "本机没有陀螺仪 / 旋转向量时 caps 会如实写 false，缺的字段不要当 0 读数用。" +
                    "本版上限 5Hz、每包 1 帧，适合走路步频与静止判定，不适合快速挥击的峰值检测。" +
                    "戴眼镜时手机息屏仍采样依赖保活放行，拿不到数据时先查 status 的计数，不要编造动作。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("start", "stop", "status"),
                            "description" to "start=订阅（幂等续租）/ stop=退订 / status=查看运行状态与计数",
                        ),
                        "rateHz" to mapOf(
                            "type" to "integer",
                            "description" to "start 时的推送频率，1~5，默认 5；多订阅者取最高值",
                        ),
                        "owner" to mapOf(
                            "type" to "string",
                            "description" to "订阅者标识（字母数字下划线连字符，1~32 字符），默认 page；同一页面 start/stop 必须用同一个 owner",
                        ),
                    ),
                    "required" to listOf("action"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String = when (name) {
        "get_phone_motion" -> execSnapshot(context)
        "get_phone_motion_history" -> execHistory(context, args)
        "control_phone_motion" -> execControl(context, args)
        else -> throw IllegalArgumentException("未知工具: $name")
    }

    private fun execSnapshot(context: Context): String {
        PhoneImuHub.ensureFresh(context)?.let { reason ->
            return PhoneImuFormatter.unavailable(PhoneImuHub.capabilities(), reason)
        }
        val frame = PhoneImuHub.latestFrame()
            ?: return PhoneImuFormatter.unavailable(PhoneImuHub.capabilities(), "窗口内无样本")
        return PhoneImuFormatter.snapshot(PhoneImuHub.capabilities(), frame, System.currentTimeMillis())
    }

    private fun execHistory(context: Context, args: JSONObject): String {
        val windowSec = args.optInt("window_seconds", 10).coerceIn(1, 60)
        PhoneImuHub.ensureFresh(context)?.let { reason ->
            return PhoneImuFormatter.unavailable(PhoneImuHub.capabilities(), reason)
        }
        val frames = PhoneImuHub.recentFrames(windowSec * 1000L)
        if (frames.size < 5) return PhoneImuFormatter.insufficient(windowSec, frames.size)
        return PhoneImuFormatter.history(
            PhoneImuHub.capabilities(), frames, windowSec, System.currentTimeMillis(),
        )
    }

    /**
     * 页面订阅入口。参数校验全在纯数据层 [PhoneMotionRequestParser]，
     * 非法入参原样返回错误文本，绝不 else 兜底成「成功」（control_music 教训）。
     */
    private fun execControl(context: Context, args: JSONObject): String {
        val req = PhoneMotionRequestParser.parse(
            args.optString("action"),
            args.optString("owner"),
            args.optInt("rateHz", PhoneMotionControl.MAX_RATE_HZ),
        )
        req.error?.let { return it }
        return when (req.action) {
            "start" -> PhoneMotionStream.start(context, req.owner, req.rateHz)
            "stop" -> PhoneMotionStream.stop(req.owner)
            "status" -> PhoneMotionStream.status()
            // parser 已拦截未知 action；走到这里说明解析与分发失配，必须炸出来而不是静默成功
            else -> throw IllegalStateException("未处理的 action: ${req.action}")
        }
    }
}
