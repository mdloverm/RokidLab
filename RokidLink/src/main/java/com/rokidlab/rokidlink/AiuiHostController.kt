package com.rokidlab.rokidlink

import android.util.Log
import com.rokid.cxr.Caps
import java.io.File

/**
 * KeyButtonService 的 AIUI 自托管宿主控制器（v3.9 拆分自 KeyButtonService）。
 *
 * 职责：
 *  1. 常驻 .aix 接收服务（AiuiPackageServer，端口 7658）：手机端推送 .aix → 落盘 → 拉起宿主
 *  2. 处理 AIUI_HOST_TOPIC 指令：open [fileName?] [launchParams?] / close / msg [json] /
 *     openstream（ink 0.20 流式预览）/ pagetool [cbId,name,argsJson]（执行页面注册工具）/
 *     pagetools [cbId]（枚举页面注册工具）
 */
internal class AiuiHostController(
    private val service: KeyButtonService,
    private val core: KeyServiceCore,
) {
    companion object {
        private const val TAG = KeyButtonService.TAG
        private const val CMD_AIUI_OPEN = "open"
        private const val CMD_AIUI_CLOSE = "close"
        private const val CMD_AIUI_MSG = "msg"

        // ── ink 0.20 配套（双端同源，勿单侧改动）──────────────────────────
        /** 流式预览模式拉起宿主：不解包 .aix，等 CMD_AIUI_MSG 的 sourceStream 分片 */
        private const val CMD_AIUI_OPENSTREAM = "openstream"
        /** 执行页面注册工具：caps[1]=cbId caps[2]=name caps[3]=argsJson → 结果经 MARKER_PAGE_TOOL_RESULT 上行 */
        private const val CMD_AIUI_PAGE_TOOL = "pagetool"
        /** 枚举页面注册工具：caps[1]=cbId → 结果经 MARKER_PAGE_TOOL_RESULT 上行 */
        private const val CMD_AIUI_PAGE_TOOLS = "pagetools"
    }

    /** AIUI .aix 接收服务（7658）：手机端推送 .aix → 落盘 → 拉起自托管宿主 */
    private var aiuiPkgServer: AiuiPackageServer? = null

    /** 最近成功落盘的 .aix（供宿主打开，可被 AIUI_HOST_TOPIC 命令覆盖打开） */
    private var aiuiLastFile: File? = null

    /** 启动 .aix 接收服务：收到完整包后自动拉起 AiuiLinkActivity 渲染 */
    fun startPackageServer() {
        if (aiuiPkgServer?.isRunning == true) return
        val server = AiuiPackageServer(listener = object : AiuiPackageServer.Listener {
            override fun onPackageReceived(file: File) {
                aiuiLastFile = file
                Log.i(TAG, "AIUI package received: ${file.name} -> open host")
                core.mainHandler.post { openAiuiHost(file) }
            }
        })
        aiuiPkgServer = server
        if (!server.start(service)) {
            Log.e(TAG, "AIUI package server failed to start on 7658")
        }
    }

    /** AIUI_HOST_TOPIC 指令：open [fileName?] / close / msg [json] */
    fun handleAiuiHost(args: Caps) {
        try {
            val f = capsToStrings(args)
            if (f.isEmpty() || f[0].isNullOrBlank()) return
            when (f[0]) {
                CMD_AIUI_OPEN -> {
                    val name = f.getOrNull(1)?.takeIf { it.isNotBlank() }
                    // caps[2] = 启动参数（JSON 对象字符串），随 open 一起下发：
                    // 必须走 open 而不是 open 之后补一条 msg —— 页面此刻尚未解包渲染，
                    // 任何 hostMessage 都会被 host.js 的 `if (!view) return` 静默丢弃。
                    val launchParams = f.getOrNull(2)?.takeIf { it.isNotBlank() }
                    val file = if (name != null) File(service.filesDir, "aiui_host/$name") else aiuiLastFile
                    if (file == null || !file.isFile) {
                        Log.w(TAG, "aiui open: no file to open ($name / last=${aiuiLastFile?.name})")
                        return
                    }
                    aiuiLastFile = file
                    core.mainHandler.post { openAiuiHost(file, launchParams) }
                }
                CMD_AIUI_CLOSE -> core.mainHandler.post { AiuiLinkActivity.closeActive() }
                CMD_AIUI_OPENSTREAM -> core.mainHandler.post {
                    // 息屏中启动流式宿主：先点亮（keep_screen_on 只保亮不唤醒，同 open 分支）
                    ChatWake.wakeIfAsleep(service)
                    runCatching { AiuiLinkActivity.openStream(service) }
                        .onFailure { Log.e(TAG, "open stream host failed", it) }
                }
                CMD_AIUI_PAGE_TOOL -> {
                    val cbId = f.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return
                    val name = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: return
                    val argsJson = f.getOrNull(3) ?: "{}"
                    core.mainHandler.post { AiuiLinkActivity.dispatchPageToolToActive(cbId, name, argsJson) }
                }
                CMD_AIUI_PAGE_TOOLS -> {
                    val cbId = f.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return
                    core.mainHandler.post { AiuiLinkActivity.dispatchPageToolsListToActive(cbId) }
                }
                CMD_AIUI_MSG -> {
                    val json = f.getOrNull(1)
                    // 诊断：toolResult 回不到页面时，先看这条 —— len=0 表示 caps[1] 没传过来
                    Log.i(TAG, "aiui msg: argc=${f.size} len=${json?.length ?: 0} head=${json?.take(120)}")
                    if (!json.isNullOrBlank()) {
                        AiuiLinkActivity.dispatchMessageToActive(json)
                    }
                }
                else -> Log.w(TAG, "aiui host unknown cmd: ${f[0]}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleAiuiHost error", e)
        }
    }

    private fun openAiuiHost(file: File, launchParams: String? = null) {
        try {
            // 息屏中「说启动某个 AIUI 项目」/ .aix 推完自动拉起：屏幕不会自己亮
            // （Activity 启动不唤醒睡眠态，FLAG_KEEP_SCREEN_ON 只保亮不唤醒），
            // 先用 ChatWake 点亮再 startActivity（语音启动/推送完成都是明确的用户可见呈现物，
            // 符合 ChatWake 的点亮判据——不是数据刷新通道）
            ChatWake.wakeIfAsleep(service)
            AiuiLinkActivity.open(service, file.absolutePath, launchParams)
        } catch (e: Exception) {
            Log.e(TAG, "open AiuiLinkActivity failed", e)
        }
    }

    /** 服务销毁：停 AIUI 接收服务（自愈重启后会在新实例 onCreate 重新拉起） */
    fun onDestroy() {
        runCatching { aiuiPkgServer?.stop() }
        aiuiPkgServer = null
    }
}
