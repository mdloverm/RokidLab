package com.rokidlab.phone.domain

/**
 * 眼镜下行段（门面委派 Step 4，2026-12-13）：`deliverGlassesResult` 与其依赖包
 * [AiReplyDeliverDeps] 从 AiConversationService.kt **物理拆出**（逐字保真搬运，行为零变更）。
 * 宿主保留同名调用点（同包顶层扩展函数，类内裸调用无需 import）。
 * 可见性翻转清单（private→internal）：`session`、companion 常量、`EchoMark`（lastAiReply 值类型）。
 * 审计判据：AiMainLoopContractTest 的下行段契约已同步改读本文件。
 */

import android.os.Looper
import android.util.Log
import com.rokid.cxr.Caps
import com.rokid.cxr.link.CXRLink
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.AgentStep
import com.rokidlab.phone.ai.LongTermMemoryManager
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.design.RokidHostApp
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.ChartGlassPush
import com.rokidlab.phone.glasses.GlassesHandshake
import com.rokidlab.phone.glasses.LinkProtocol
import com.rokidlab.phone.store.VoiceBroadcast
import com.rokidlab.phone.store.VoicePrefs
import com.rokidlab.phone.store.extractEChartsSources
import com.rokidlab.phone.store.replaceEChartsBlocks
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject

import com.rokidlab.phone.domain.AiConversationService.Companion.TAG
import com.rokidlab.phone.domain.AiConversationService.EchoMark
import com.rokidlab.phone.domain.AiConversationService.Companion.SCENE_OPEN_WAIT_MS
import com.rokidlab.phone.domain.AiConversationService.Companion.SCENE_OPEN_RETRY_MS
import com.rokidlab.phone.domain.AiConversationService.Companion.AI_HEARTBEAT_INTERVAL_MS

    /** [deliverGlassesResult] 的显式依赖包：下行段闭包捕获 → 显式入参（Step 2c，2026-12-05）。 */
    internal class AiReplyDeliverDeps(
        val link: CXRLink?,
        val onResult: ((Boolean, String?) -> Unit)?,
        val onReply: ((String) -> Unit)?,
        val localTakeover: Boolean,
        val text: String,
        val showAsrResult: Boolean,
        val skipTtsAudioFinished: Boolean,
        val generation: Long,
        val deepSeekJob: kotlinx.coroutines.Job,
        val runOfficialInterrupt: () -> Unit,
        val isSuperseded: () -> Boolean,
        val replyRef: java.util.concurrent.atomic.AtomicReference<String>,
        val pauseHitRef: java.util.concurrent.atomic.AtomicBoolean,
        val visionRejectedRef: java.util.concurrent.atomic.AtomicBoolean,
    )

    /**
     * 眼镜下行段：隐形占位抢位（步骤-1b）、KeyDown/ASR 下行（步骤 0-2）、生成期心跳保活、
     * join 等待生成完成、抢占/暂停/图拒绝三态分流、TTS_Result/tts_play 播报与收尾回调。
     * 2026-12-05 从 [sendAiTextViaLink] 逐字搬迁（行为零变更）：闭包捕获经
     * [AiReplyDeliverDeps] 显式传入；reply/asrResult/endResult/glassSpoken/cloudPcm
     * 五个跨 try 共享变量仅在下行段使用，声明随之搬入本方法。
     * 本段是入口函数的**尾段**——所有提前 return 与原「return 出函数」语义等价，
     * 无需 outcome 回传。第一个 try 的 catch 体与 AI 泳道外层 try 的 catch 体逐字相同
     * （原两个 catch 本就同款复位逻辑），异常时复位 busy 并收尾 onResult。
     */
    internal fun AiConversationService.deliverGlassesResult(deps: AiReplyDeliverDeps) {
        val link = deps.link
        val onResult = deps.onResult
        val onReply = deps.onReply
        val localTakeover = deps.localTakeover
        val text = deps.text
        val showAsrResult = deps.showAsrResult
        val skipTtsAudioFinished = deps.skipTtsAudioFinished
        val generation = deps.generation
        val deepSeekJob = deps.deepSeekJob
        val runOfficialInterrupt = deps.runOfficialInterrupt
        val isSuperseded = deps.isSuperseded
        val replyRef = deps.replyRef
        val pauseHitRef = deps.pauseHitRef
        val visionRejectedRef = deps.visionRejectedRef
        // 下行显示段与发送段（两个 try 块）共享的变量，提升到 try 外避免作用域不可见
        var reply = ""
        var asrResult: Int? = 0
        var endResult: Int? = 0
        // 播报文本（口语文本，剥 markdown；与显示文本分离的口径见下方 TTS_Result 段注释）
        var glassSpoken = ""
        // 云萌音色预合成的 PCM（reply ready 后填充；发送段起播用，null = 未启用/准备失败）
        var cloudPcm: ByteArray? = null
        try {
        // 步骤-1 在 AI 线程启动后执行（原位置在 thread 启动前）：打断等待 300ms 与 AI 请求并行
        runOfficialInterrupt()

        // ===== 步骤-1b: 抢占官方文案的显示位（仅眼镜语音链路）=====
        // 背景（2026-09-17 真机实测）：官方云的答案比我们的大模型快得多 —— 官方 `ASR_End` 后
        // 仅 3ms 它就把「新城区今天晴…」推上屏（`showUpdateTTSUI` status3），而我们的第一条
        // 文本要等大模型首次工具调用（约 1s 后）才发；两者落在**同一个气泡**（`id=1`），
        // 于是用户会读到约 1s 的官方文案（实测 14:31:28.649 上屏 → 14:31:29.670 被覆盖）。
        // 这里先发一条极短占位，把官方文案的可见时间压到单程链路耗时（约 0.15s）。
        // 注意：入站 `TTS_Result` 只更新 UI、不会触发官方 TTS 播报（播报走我们的 `tts_play`），
        // 所以这条占位是静默的。
        // ⚠️ 2026-10-14 用户要求去掉正文里的「正在思考」：过程卡片（GlassesProcessBridge →
        // ProcessTimelineController）已承担「正在思考」的反馈，占位使命（抢文本位）保留但
        // 内容改为**全角空格**——不可见、非空字符串（不会被"空文本忽略"逻辑跳过）。
        // TTS_Result 是**追加语义**（真机实证：占位帧与真实回复同泡共存），所以占位不能
        // 带可见文字，否则每轮对话气泡里都残留一行「→ 正在思考…」。
        if (localTakeover && link != null) {
            var shieldResult: Int? = null
            val shieldCaps = Caps()
            shieldCaps.write("TTS_Result")
            shieldCaps.write("　")
            shieldCaps.write(LinkProtocol.AI_REPLY_MARK)
            synchronized(session.aiCmdLock) {
                if (!abortAiSendIfLinkInvalid(link, onResult)) return
                shieldResult = link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, shieldCaps)
            }
            Log.i(TAG, "sendCustomCmd(Ai, TTS_Result, 隐形占位) -> $shieldResult (shield official text)")
        }

        // ===== 步骤0+1+2: 开启会话 + 显示提问 + 结束识别 =====
        // localTakeover：眼镜端已本地完成（KeyButtonService ASR_End 后立即 open + 显示提问），
        // 下行无需重发，避免官方界面残留"思考中"等待手机端轮询（约 3s 空白）。
        // ⚠️ 2026-09-17 实测教训：**不要**在这里给 localTakeover 补发 KeyDown_Client/open。
        // 补发后官方会 `startNewTalk` + `insertNew` 出一个新气泡，但 Lab 的 TTS_Result 便不再
        // 更新对话框（只有 `TtsResultHandler` 日志、没有 `showUpdateTTSUI`/`AiAdapter setData`），
        // 表现＝「有声音没文字」，官方自己的答案反而留在原气泡里。已回滚，详见当日日志。
        var keyDownResult: Int? = 0
        if (link == null) {
            // 本机模式：没有眼镜可下发显示，整段跳过（原 5 条下行全部不做）
            Log.i(TAG, "local-only: skip KeyDown/ASR_Result/ASR_End downlink (no glasses)")
            session.onStatus("正在获取 AI 回复…（本机模式，未连接眼镜）")
        } else if (!localTakeover) {
            // 0. 发送 KeyDown_Client（privacy_level=2）：眼镜端 AIPhoneOpenHandler 在 AI 未运行时
            //    约 500ms 后自行 openAiAssistant() -> openSceneWithIgnoreTips("ai_assist") ->
            //    AIOpenHandler/startNewTalk，这是 ASR_Result / TTS_Result 能显示文字的前置条件。
            val keyDownCaps = Caps()
            keyDownCaps.write("KeyDown_Client")
            keyDownCaps.write("{\"privacy_level\":2}")
            synchronized(session.aiCmdLock) {
                if (!abortAiSendIfLinkInvalid(link, onResult)) return
                keyDownResult = link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, keyDownCaps)
            }
            Log.i(TAG, "sendCustomCmd(Ai, KeyDown_Client, privacy_level=2) -> $keyDownResult")

            // 对齐官方 App 文字输入时序（2026-09-19 双端抓包实测）：
            // 官方 App 从不手机端下发 open —— 眼镜收到 KeyDown 后约 502ms 必然自开场景。
            // 但 ASR 不能抢在场景打开之前发：实测早到时 AsrMessageHandler 虽执行，却没有
            // 会话 item 可写，随后 AIOpenHandler 的 clearData 又把状态清空 → 提问文字丢失，
            // 只弹出一个空 AI 助手（官方 App 间隔 213ms，官方自己也有这个 bug）。
            // 旧实现 sleep(600) 后补发 open 则会撞在眼镜自开时刻，startNewTalk 跑两次
            // ＝双气泡（2026-09-17「有声音没文字」竞态根因）。
            //
            // 现节奏（方案 B）：KeyDown → 等眼镜上行 Ai_SceneStatus（场景已开）→ ASR_Result →
            // ASR_End 连发。实测信号在 KeyDown 后约 718ms 到手机；800ms 超时兜底也已晚于
            // 502ms 自开 + 链路传输余量（眼镜 ~885ms 收到 ASR，场景已开 383ms），文字必能落
            // 到会话 item；热场景（状态已知打开）则立即放行，不多等。
            var sceneReady = session.waitAiSceneOpen(SCENE_OPEN_WAIT_MS)
            Log.i(TAG, "waitAiSceneOpen after KeyDown -> ready=$sceneReady")
            if (!sceneReady) {
                // 冷启动/眼镜端服务刚拉起时官方自开会更慢（见 SCENE_OPEN_RETRY_MS 注释）。
                // ⚠️ 这里**不能**按原节奏硬发：ASR 早于场景打开到达会被 AsrMessageHandler 丢弃
                // （无会话 item 可写，随后 AIOpenHandler.clearData 又清空）⇒ 本轮注定「有声音没文字」。
                Log.w(TAG, "AI scene not open in ${SCENE_OPEN_WAIT_MS}ms (cold start?), wait longer")
                sceneReady = session.waitAiSceneOpen(SCENE_OPEN_RETRY_MS)
                Log.i(TAG, "waitAiSceneOpen retry -> ready=$sceneReady")
                if (!sceneReady) {
                    Log.w(TAG, "AI scene still not open after retry; sending anyway (text may not render)")
                }
            }

            // ===== 步骤1: 发送 ASR_Result（用户文字）=====
            // 语音唤醒链路（showAsrResult=false）：官方 ASR 已在眼镜上显示提问，不再重发避免重复显示。
            if (showAsrResult) {
                val asrCaps = Caps()
                asrCaps.write("ASR_Result")
                asrCaps.write(text)
                synchronized(session.aiCmdLock) {
                    if (!abortAiSendIfLinkInvalid(link, onResult)) return
                    asrResult = link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, asrCaps)
                }
                Log.i(TAG, "sendCustomCmd(Ai, ASR_Result, \"$text\") -> $asrResult")
            } else {
                Log.i(TAG, "skip ASR_Result resend (voice wakeup chain, question already shown)")
            }

            // ===== 步骤2: 发送 ASR_End（标记 ASR 结束）=====
            val endCaps = Caps()
            endCaps.write("ASR_End")
            synchronized(session.aiCmdLock) {
                if (!abortAiSendIfLinkInvalid(link, onResult)) return
                endResult = link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, endCaps)
            }
            Log.i(TAG, "sendCustomCmd(Ai, ASR_End) -> $endResult")
            session.onStatus("已发送到眼镜，正在获取 AI 回复...")
        } else {
            Log.i(TAG, "localTakeover: skip KeyDown/open/ASR_Result/ASR_End (glasses already shown)")
            session.onStatus("正在获取 AI 回复...")
        }

        // ===== 生成期心跳保活（2026-12-05 用户反馈）=====
        // 长任务执行中（多轮工具循环 / 长思考），Ai 通道可能十几秒没有帧，官方 AI 助手
        // 场景按自身空闲超时**自动关闭**——用户看到「官方助手没处理就直接退了」。
        // 生成窗口内每 AI_HEARTBEAT_INTERVAL_MS 发一条 TTS_Result 隐形占位帧
        // （全角空格「　」，与上方 shield 同款：追加语义、不可见、不触发播报——
        //  入站 TTS_Result 只更新 UI，见步骤-1b 注释），让官方界面持续感知
        // 「对方还在考虑」，维持会话打开。最终回复的 TTS_Result 照常覆盖。
        // 工具进度帧（deepSeekThread 并发）与本心跳共用 aiCmdLock 串行，互不冲突。
        // 只在 join 窗口运行：join 返回后立即停止，后续下行（最终回复/早退分支）不受影响。
        val heartbeatStop = java.util.concurrent.atomic.AtomicBoolean(false)
        val heartbeatThread: Thread? = if (link != null) Thread({
            while (!heartbeatStop.get()) {
                try {
                    Thread.sleep(AI_HEARTBEAT_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (heartbeatStop.get() || isSuperseded()) return@Thread
                runCatching {
                    val caps = Caps()
                    caps.write("TTS_Result")
                    caps.write("　")
                    caps.write(LinkProtocol.AI_REPLY_MARK)
                    synchronized(session.aiCmdLock) {
                        if (session.cxrLink !== link || !session.cxrlReady) return@Thread
                        link.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, caps)
                    }
                }
            }
        }, "ai-heartbeat").apply {
            isDaemon = true
            start()
        } else null

        // ===== 等待 DeepSeek 完成（下行显示期间已并行执行）=====
        // runBlocking 而非 Thread.join：Job 是协程句柄；本调用方本就是后台线程且历来在此
        // 阻塞等待（最长一轮生成的时长），语义与 join 完全一致
        runBlocking { deepSeekJob.join() }
        heartbeatStop.set(true)
        heartbeatThread?.interrupt()
        // 兜底再清洗一次（生成线程里已清过一次；失败兜底文案等其他赋值路径也覆盖到）。
        // 幂等，成本可忽略。
        reply = com.rokidlab.phone.ai.ReplySanitizer.sanitize(replyRef.get())
        // 登记回复全文：环境音链路据此做 TTS 回声判定（播报被远场麦拾到会形成自激，见 dispatchGlassesAsrText）
        // 审计修 2026-10-26：文本+时间戳合并为不可变对，整体原子替换
        lastAiReply = EchoMark(reply, System.currentTimeMillis())
        // 生成期间用户已发起新请求（新语音/新消息）或本次请求的 link 已被替换/断开：
        // 本回复已过期（可能为空串，由 isSuperseded 触发的提前退出所致），
        // 放弃显示/播报/回调，复位状态并把链路让给新请求（join 期间生成协程已提前完成，等待有界）
        if (isSuperseded()) {
            Log.i(TAG, "sendAiTextViaLink: reply superseded during generation (gen=$generation, latest=$aiGenSeq), skip downlink")
            session.mainHandler.post {
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, null)
            }
            return
        }
        // ★ 暂停命中（2026-11-22）：生成在轮边界被暂停 —— 没有完整回复可下行，
        //   直接收尾。onResult(false, PAUSE_RESULT) 让 UI 区分"失败/被抢占"与"已暂停"
        //   （暂停不出失败气泡，改出「已暂停」横幅与恢复入口）。
        if (pauseHitRef.get()) {
            Log.i(TAG, "sendAiTextViaLink: generation paused at round boundary, skip downlink")
            session.mainHandler.post {
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, AI_PAUSE_RESULT)
            }
            return
        }
        // ★ 2026-10-17 审计修：带图请求被服务端拒绝 —— 失败文案不当回复交付
        //   （用户会拿到「AI 拒绝了这个请求」而不是答案），onReply 不发，
        //   交回调用方（拍照答题）回退 OCR 重问。
        if (visionRejectedRef.get()) {
            Log.i(TAG, "sendAiTextViaLink: vision request rejected, hand back to caller for OCR fallback")
            session.mainHandler.post {
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, "image rejected")
            }
            return
        }
        Log.i(TAG, "AI reply ready: ${reply.take(40)}")
        glassSpoken = com.rokidlab.phone.ai.ReplySanitizer.sanitizeForGlass(reply).ifBlank { reply }
        // ★ 手机气泡先出（2026-10-23 效率优化）：onReply 移到云萌音色备声**之前**。
        //   备声（合成+下载+解码约 1~2s）只阻塞**眼镜**侧 TTS_Result/tts_play 的下发
        //   （那条链路的"声文同步"依赖 PCM 就绪），与手机气泡没有任何依赖关系 ——
        //   改造前手机端要陪等 1~2s 才显示答案，是纯损失（生成早已完成）。
        //   ⚠️ 抢占检查仍留在备声之后：用户在备声期间发了新消息，眼镜侧照旧跳过下行
        //   （过期回复不上眼镜屏），手机气泡已显示属正常聊天体验（答案确实已生成）。
        //   各调用方的 onReply 都是幂等落终态（finalizeLastAi / finalizeTraceReply /
        //   TimerScheduler 的 out.set），提前调用无行为风险。
        onReply?.invoke(reply)
        // 云萌音色：先把语音备好（合成+下载+解码约 1-2s，期间文字不下发），
        // ready 后 TTS_Result/起播两步紧挨着执行 —— 文字与声音同步出现。
        // 备声失败置空，下方回退眼镜端离线 TTS。
        if (VoicePrefs.cloudEnabled && glassSpoken.isNotBlank()) {
            val prepared = VoiceBroadcast.prepare(glassSpoken, VoicePrefs.voiceId, VoicePrefs.rate).getOrNull()
            if (prepared != null && prepared.size >= 2) cloudPcm = prepared
            if (isSuperseded()) {
                Log.i(TAG, "sendAiTextViaLink: reply superseded during voice prepare, skip downlink")
                session.mainHandler.post {
                    session.connection.completeActiveOperation()
                    session.onBusyChanged(false)
                    onResult?.invoke(false, null)
                }
                return
            }
        }
        } catch (e: Exception) {
            // 下行指令段（sendCustomCmd/sleep/join）异常：统一复位状态，避免 sending/busy 永久卡死
            Log.e(TAG, "AI send downlink failed", e)
            session.mainHandler.post {
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, "AI send error: ${e.message}")
            }
            return
        }

        // ★ 重绑（2026-12-10）：生成期间 session.cxrLink 可能被重建（投屏/主页重建等），
        // 旧 link 引用可能已失效。下行优先用「当前有效链路」；旧链路仍有效（未被替换）则保持不动。
        var outLink: CXRLink? = link
        val currentLink = session.cxrLink
        if (link != null && currentLink != null && currentLink !== link && session.cxrlReady) {
            Log.i(TAG, "sendAiTextViaLink: re-bind downlink to rebuilt session.cxrLink")
            outLink = currentLink
        }

        // ===== 步骤4: 发送 TTS_Result（AI 回复）到眼镜 =====
        try {
            // 本机模式：回复已在上方经 onReply 交给聊天窗口，这里没有眼镜可下发。
            // 必须显式补上「收尾」（busy 复位 + onResult 成功）：否则调用方会一直停在 busy，
            // 表现为发送按钮转圈不停/后续消息被当成并发而拒绝。
            if (outLink == null) {
                Log.i(TAG, "local-only: skip TTS_Result/tts_play downlink, reply delivered to chat only")
                // 云萌音色：本机模式没有眼镜链路，语音在手机端播（上面已备好）
                val localPcm = cloudPcm
                if (localPcm != null) {
                    Thread { VoiceBroadcast.playPcm(localPcm) }
                        .apply { name = "voice-broadcast"; isDaemon = true }.start()
                }
                session.mainHandler.post {
                    session.onStatus("AI 回复已生成（本机模式：仅手机端）")
                    session.connection.completeActiveOperation()
                    session.onBusyChanged(false)
                    onResult?.invoke(true, null)
                }
                return
            }
            // join 等待 DeepSeek 期间可能发生 session.cleanup 断开/替换 link，发送前重新校验。
            // ★ 2026-10-17 二轮审计补：走到这里回复已经 onReply 落了手机 —— 链路此刻断开的话
            //   用户侧表现是"手机上有答案、眼镜一直思考中没下文"，必须说清楚原因
            //   （链路已死，发"已转本机"帧到眼镜是不可能的；能做的最小闭环是把原因讲给用户）。
            if (!abortAiSendIfLinkInvalid(
                    outLink!!, onResult,
                    linkLostNote = "眼镜连接已断开：回复已生成，只在手机上显示，眼镜不会播报这条",
                )
            ) return
            // 时机内容绑定（[SKIP]）：无人值守主动轮里模型判定「此刻没值得说的」的内部控制信号，
            // 不下发眼镜（TTS_Result/tts_play 全部抑制）；改发 TTS_AudioFinished 复位助手页
            // （清掉本轮隐形占位），回调照常收尾 —— [SKIP] 由调用方（TimerScheduler）静默收回。
            if (com.rokidlab.phone.proactive.ProactiveGatePolicy.isSkipReply(reply)) {
                Log.i(TAG, "reply is [SKIP]: suppress TTS_Result/tts_play, send TTS_AudioFinished to reset scene")
                try {
                    val skipFinishCaps = Caps()
                    skipFinishCaps.write("TTS_AudioFinished")
                    skipFinishCaps.write("true")
                    outLink!!.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, skipFinishCaps)
                    Log.i(TAG, "TTS_AudioFinished sent (skip cleanup)")
                } catch (e: Exception) {
                    Log.w(TAG, "skip cleanup TTS_AudioFinished failed: ${e.message}")
                }
                session.mainHandler.post {
                    session.onStatus("本轮无值得说的，已静默跳过")
                    session.connection.completeActiveOperation()
                    session.onBusyChanged(false)
                    onResult?.invoke(true, null)
                }
                return
            }
            // 拆两份：**显示帧（TTS_Result）发 markdown 原文** —— 官方对话框的气泡渲染器吃
            // markdown（官方自己的回复就是带格式渲染的），此前显示/播报共用剥格式的口语文本，
            // 导致眼镜上"没有任何格式"；**播报帧（tts_play）仍用口语文本**：窄屏+语音不适合读
            // 符号，围栏代码块不播报（整段是代码时引导看手机）。
            // ⚠️ 若真机上官方渲染器把 MD 原文显示成裸符号，回退点＝把下面的 ttsCaps.write(reply)
            // 改回 glassSpoken（一行）。
            // （glassSpoken 声明已提前到 try 外的共享变量区，reply ready 后即刻填充）
            // 官方协议: caps[0] = "TTS_Result", caps[1] = 回复文字，
            // caps[2] = Lab 来源标记（眼镜端据此区分 Lab 回复与官方回声，见 LinkProtocol.AI_REPLY_MARK）。
            // 官方只按索引读前两个元素，多写一个会被忽略，向后兼容。
            // （2026-09-26 用户拍板：回复前不再加分隔线——过程/答案的区分靠 MD 渲染已足够。）
            // 图表回合（Cap.CHART_VIEW）：眼镜官方气泡渲染器不渲染 echarts，```echarts 代码块
            // 原样下发就是一屏代码（2026-10-06 真机实测）。显示帧把闭合 echarts 块替换为占位一行；
            // 同时自动把图表离屏渲染推送到眼镜全屏查看器（滑动切换），与图表卡「推眼镜」按钮共用
            // ChartGlassPush 渲染路径。异步执行不阻塞 TTS_Result/tts_play；推送结果仅记日志。
            var glassDisplay = reply
            val chartSources = extractEChartsSources(reply)
            if (chartSources.isNotEmpty()) {
                val note = if (GlassesHandshake.supports(LinkProtocol.Cap.CHART_VIEW) == false) {
                    // 旧眼镜端无查看器能力：不下发代码，只引导回手机看
                    session.appContext.getString(R.string.glass_chart_phone_note)
                } else {
                    chartSources.take(5).forEach { src -> // 眼镜端查看器 MAX_SLIDES=5
                        // caption 取 option.title.text（多张滑动时帮助辨认），解析失败留空
                        val caption = runCatching {
                            JSONObject(src).optJSONObject("title")?.optString("text").orEmpty()
                        }.getOrDefault("")
                        ChartGlassPush.push(session.appContext, src, caption) { msg ->
                            com.rokidlab.phone.util.LogCollector.i(TAG, "auto chart push: $msg")
                        }
                    }
                    session.appContext.getString(R.string.glass_chart_pushed_note)
                }
                glassDisplay = replaceEChartsBlocks(reply, note)
            }
            // ★ 2026-12-17 修「长任务有声音没文字」：官方手机 aiapp 可能在 Lab 生成期
            // 提前下发 TTS_AudioFinished，眼镜 AssistServer 的 AudioFinishedHandler →
            // startNewTalk + insertNew 把当前 TTS item 重置为 listening 新泡
            // （activeTtsItemId 丢失）。此后 Lab 的最终 TTS_Result 只到 AIModeManager
            // ttsResult，不再 dispatchTTSToUI ⇒ 只有 tts_play 的声音、没有正文（真机 13:52 实证）。
            // 下发前补一对 ASR_Result/ASR_End（与文字输入链路步骤 1/2 同款）：官方
            // AsrEndHandler 会 asrEnd itemId=N activeTtsItemId=N，正是 dispatchTTSToUI 的前置条件。
            // caps[2] 带 Lab 标记 —— 眼镜端 RokidLink 识别后不会把它当新一轮用户语音
            // 走打断/本地重开（那会再次 startNewTalk 清掉 activeTtsItemId）。
            // 仅近场语音链路需要：其它链路轮首已发过这一对，补发只会让用户文字重复一次。
            if (localTakeover) {
                val rearmAsrCaps = Caps()
                rearmAsrCaps.write("ASR_Result")
                rearmAsrCaps.write(text)
                rearmAsrCaps.write(LinkProtocol.AI_REPLY_MARK)
                synchronized(session.aiCmdLock) {
                    if (!abortAiSendIfLinkInvalid(outLink!!, onResult)) return
                    val r = outLink!!.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, rearmAsrCaps)
                    Log.i(TAG, "re-arm official TTS item: ASR_Result -> $r")
                }
                val rearmEndCaps = Caps()
                rearmEndCaps.write("ASR_End")
                rearmEndCaps.write(LinkProtocol.AI_REPLY_MARK)
                synchronized(session.aiCmdLock) {
                    if (!abortAiSendIfLinkInvalid(outLink!!, onResult)) return
                    val r = outLink!!.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, rearmEndCaps)
                    Log.i(TAG, "re-arm official TTS item: ASR_End -> $r")
                }
                Thread.sleep(150)
            }

            val ttsCaps = Caps()
            ttsCaps.write("TTS_Result")
            ttsCaps.write(glassDisplay)
            ttsCaps.write(LinkProtocol.AI_REPLY_MARK)
            val ttsResult = outLink!!.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, ttsCaps)
            Log.i(TAG, "sendCustomCmd(Ai, TTS_Result, \"${reply.take(40)}...\") -> $ttsResult")

            // 与 tts_play 之间加 300ms 间隔，降低链路抖动时两条指令一起丢失的概率
            // （云萌音色没有第二条指令，跳过间隔直接起合成线程）

            // ===== 步骤4.5: 播报 =====
            // 云萌音色：语音已在上方（reply ready 后）预合成备好，这里直接起播 ——
            // 文字（onReply/TTS_Result）与声音几乎同时出现。仅手机出声（外放眼镜可听）。
            // 默认音色：眼镜端离线 TTS（tts_play）原链路。RokidLink 收到 tts_play 后
            // 调用系统 TtsService 本地合成并播放语音
            fun sendTtsPlay(): Int? {
                if (!abortAiSendIfLinkInvalid(outLink!!, onResult)) return -99
                val ttsPlayCaps = Caps()
                // 最终回复：isFinal=true → 眼镜端播完后做对话收尾（续听/息屏）。
                // 过程话（节点播报/开场白）走 sendTtsToGlass 默认 false，不做收尾。
                AiChannel.encodeTtsPlay(glassSpoken, isFinal = true, seq = AiChannel.nextTtsPlaySeq()).forEach { ttsPlayCaps.write(it) }
                val r = outLink!!.sendCustomCmd(AiChannel.TOPIC_TTS_PLAY, ttsPlayCaps)
                // 口型数据面：眼镜端离线 TTS 手机无 PCM → 文本伪包络（音节节奏鼓包）。
                // 时长为估算值，实际播完由包络自终止兕底；云萌链路不进这里（ VoiceBroadcast 钩子管）。
                if (r == 0 && glassSpoken.isNotBlank()) {
                    com.rokidlab.phone.glasses.MouthHudFeed.startSynthetic(
                        glassSpoken,
                        com.rokidlab.phone.glasses.MouthEnvelope.estimateDurationMs(glassSpoken),
                    )
                }
                return r
            }
            fun sendTtsPlayWithRetry() {
                val r = sendTtsPlay()
                Log.i(TAG, "sendCustomCmd(tts_play, \"${reply.take(40)}...\") -> $r")
                // 发送失败（返回值 != 0）时延迟 500ms 重发一次，降低偶发丢包
                if (r != 0) {
                    Thread.sleep(500)
                    val retry = sendTtsPlay()
                    Log.w(TAG, "retry sendCustomCmd(tts_play) -> $retry")
                }
            }
            if (VoicePrefs.cloudEnabled) {
                val pcm = cloudPcm
                Thread {
                    if (pcm != null && VoiceBroadcast.playPcm(pcm).isSuccess) {
                        Log.i(TAG, "cloud voice broadcast done")
                        // 云萌音色只在手机外放，眼镜端没有 TTS 播完事件、不会上行续听标记
                        // （默认音色链路 = 眼镜 TTS 播完 -> __LAB_CONTINUE_DIALOG__ -> 重开拾音）。
                        // 这里播放完成后由手机端代发，连续对话在自定义音色下同样生效。
                        // 失败回退走眼镜端离线 TTS，那条链路眼镜自己会发标记，不在此重复。
                        // ⚠️ 必须与「连续对话」开关同源（2026-10-24 修）：开关关了就什么都不发。
                        // 此前这里无条件代发 TTS_AudioFinished ⇒ 用户关了连续对话，
                        // 只要选了云萌音色，官方 AudioFinishedHandler→startNewTalk 照旧重开麦。
                        if (session.isContinueDialogEnabled()) {
                            requestGlassesContinueDialog()
                        } else {
                            Log.i(TAG, "cloud voice done: continue dialog off, skip TTS_AudioFinished")
                        }
                    } else {
                        // 预合成/播放失败 → 回退眼镜端离线 TTS，保证「有声音」不缺位
                        Log.w(TAG, "cloud voice unavailable, fallback to glass TTS")
                        runCatching { sendTtsPlayWithRetry() }
                    }
                }.apply { name = "voice-broadcast"; isDaemon = true }.start()
            } else {
                // 16KB 图表突发与 tts_play 挤同一条 BT socket 会把小语音帧挤丢
                // （2026-10-06 真机：图表回合 tts_play 无接收记录，眼镜无声且流程卡死）。
                // 先等自动图表推送全部发出（含串行渲染），再起播报。
                ChartGlassPush.awaitIdle(15_000)
                Thread.sleep(300)
                sendTtsPlayWithRetry()
            }

            // 发送 TTS_AudioFinished 通知眼镜播放完毕（可选，官方 App 也会发）。
            // 注意：TTS_AudioFinished 会触发 AssistServer 的 AudioFinishedHandler → startNewTalk，
            // 把 ai_assist 界面重置为新会话，刚显示的 Lab 回复会被清掉。
            // 眼镜 ASR 唤醒链路（handleGlassesAiAsrText）需要保留 Lab 回复显示 → 跳过该消息。
            if (!skipTtsAudioFinished) {
                Thread.sleep(500)
                val finishCaps = Caps()
                finishCaps.write("TTS_AudioFinished")
                finishCaps.write("true")
                outLink!!.sendCustomCmd(LinkProtocol.CXR_CHANNEL_AI, finishCaps)
                Log.i(TAG, "TTS_AudioFinished sent")
            } else {
                Log.i(TAG, "skipTtsAudioFinished=true: TTS_AudioFinished not sent (keep Lab reply visible)")
            }

            session.mainHandler.post {
                session.onStatus("AI 回复已发送: \"${reply.take(30)}...\"")
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke((if (showAsrResult) (asrResult ?: -1) == 0 else true) && endResult == 0 && ttsResult == 0, null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "AI reply send failed", e)
            session.mainHandler.post {
                session.onStatus("AI 回复失败: ${e.message}")
                session.connection.completeActiveOperation()
                session.onBusyChanged(false)
                onResult?.invoke(false, "AI send error: ${e.message}")
            }
        }
    }
