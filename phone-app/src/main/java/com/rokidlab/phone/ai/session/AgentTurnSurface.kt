package com.rokidlab.phone.ai.session

import java.io.File

/**
 * **本轮渲染面输出端口**（阶段四 4a-1，2026-12-01）。
 *
 * 北极星（2026-12-01 拍板）：agent 内核必须与渲染面解耦，手机 UI 与眼镜 HUD 是
 * 平级渲染端，都只消费事件流。改造前内核里散落着对 UI 状态持有器
 * （`store.ChatStateHolder`）的**直写点**——token 总闸值 ×1、实时 token 计量 ×2、
 * 代码生成产物文件卡 ×1——这些点在 headless 泳道（无 UI 会话，4a-2/4a-3）会把
 * 状态写到没人看的全局 Compose 单例上。
 *
 * 本接口把这几类输出收敛为**本轮端口**：
 *  - **UI 泳道**：AiConversationService 装配默认实现（写 `ChatStateHolder`，
 *    与改造前行为逐字一致）；
 *  - **headless 泳道**（4a-2/4a-3 接入）：调用方传 [QUIET]（静默）或自有实现
 *    （落事件流/通知栏）。
 *
 * 纯 JVM：只有数据与回调契约，不碰 Android API —— 可单测。
 * 注意 onTrace / onDelta **不在此处**：它们本来就是 sendAiTextMessage 的参数化
 * 回调通道（调用方传什么就是什么），不是硬耦合；本接口只收敛**内核直写 UI 状态**
 * 的那几个点。4a-2 做会话上下文注入时若需要，可再扩展通道。
 */
class AgentTurnSurface(

    /**
     * 本轮 token 总闸的展示值（4a-1 前为 `ChatStateHolder.setLiveTokenCap`，2e）。
     * 过程卡的实时计数升级为「≈N / cap tokens」—— 只有数字没有刻度不是进度条。
     * @param cap 总闸值；`null` = 不限（窗口未知）。轮首报告一次。
     */
    val onTokenCap: ((cap: Int?) -> Unit)? = null,

    /**
     * 实时 token 计量（4a-1 前为 `ChatStateHolder.setLiveTokens`）。
     * @param total 本轮累计；`null` = 新一轮开始清零（过程卡在生成中才会重新显示）
     */
    val onTokenTotal: ((total: Int?) -> Unit)? = null,

    /**
     * 代码生成产物文件卡（4a-1 前为 `ChatStateHolder.runOnMain { addFile(...) }`）。
     * 只在 mirror 文件确认存在后回调（存在性判断留在内核，端口不做 IO）。
     * @param project 项目名（**解析后**的真实名，如 `snake`）
     * @param relPath 项目内相对路径（如 `app/index.html`）
     * @param mirror 私有目录镜像文件（`filesDir/aiui_projects/<项目>/`，已确认存在）
     */
    val onArtifactFile: ((project: String, relPath: String, mirror: File) -> Unit)? = null,
) {
    companion object {

        /**
         * headless 静默端口：所有通道为 null（调用点 `?.invoke` 天然跳过）。
         * 语义是「本轮没有渲染面在听」——过程照常进事件流/logcat，UI 状态无人打扰。
         */
        val QUIET = AgentTurnSurface()
    }
}
