package com.rokidlab.phone.domain

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * `sendAiTextViaLink` 主循环里的辅助函数（Step 1 外提，2026-12-05）。
 *
 * 逐字搬运自 `AiConversationService.sendAiTextViaLink`，只把隐式捕获的
 * `messages` / `activeTools.size` / `Log` / `session.appContext` 转成显式参数，
 * 行为零变更；调用点仍在宿主类内，对外 API 不变。
 *
 * 抽出动机：这些函数原先是局部 fun ⇒ JVM 单测碰不到（历史事故：参数截断白耗一轮）。
 */
object AiMainLoopPure {

    /**
     * 撤掉 tail 里"不够用时回复 [NEED_TOOLS]"那条旧指令（2026-10-09，P0-2）。
     *
     * 只在**菜单模式的后续轮升级到全量**时调用 —— 那条路径不重建 messages
     * （重建会劈散 in-flight 的 tool 配对 → 400），于是菜单段连同它的约定残留在上下文里，
     * 模型会照着"已经失效的指令"再喊一次标记。
     * 详见 [com.rokidlab.phone.ai.InternalMarkerGuard.neutralizeMenuInstruction]。
     * 幂等：已撤过则不改（可安全重复调用）。
     */
    fun neutralizeMenuTail(messages: JSONArray, toolCount: Int, log: (String) -> Unit) {
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") != "system") continue
            val c = m.optString("content")
            val fixed = com.rokidlab.phone.ai.InternalMarkerGuard
                .neutralizeMenuInstruction(c, toolCount)
            if (fixed != null && fixed != c) {
                m.put("content", fixed)
                log("menu instruction revoked at msg[$i] (tools=$toolCount)")
            }
        }
    }

    // save_code_file 的 (project, file) 提取器 —— 供**生成线程**上两处回填复用
    //（主工具循环 / 收尾总结轮），避免同一份 arguments 反复 JSON 解析。
    // 实现已抽到 AiToolParamRepair.codeFileTarget（纯函数 + 有单测）。
    fun codeFileTargetOf(tc: com.rokidlab.phone.ai.ToolCallInfo): Pair<String, String>? =
        com.rokidlab.phone.ai.AiToolParamRepair.codeFileTarget(tc.arguments)

    // ★ 过程面板的**文件产物**解析基准（2026-10-10）：文件类工具的
    //   `path`/`file` 参数都是**相对路径**，基准是该项目的私有镜像根
    //   （`AiuiProject.projectDir`，与 save_code_file 的落盘镜像同一棵树）。
    //   解析不出来时返回 null —— `AgentStep.artifactOf` 会只认绝对路径，
    //   **宁可少显示一个芯片，也不给一个打不开的路径**（用户会以为文件丢了）。
    fun artifactBaseDirOf(context: Context, argsRaw: String): String? = runCatching {
        val proj = JSONObject(argsRaw).optString("project").trim()
        if (proj.isEmpty()) return@runCatching null
        // 名字归一（应用名 → 项目文件夹名）：与文件工具走**同一套**解析，
        // 否则用户用应用名指代项目时，芯片路径会指向一个不存在的目录（点开必失败）。
        // 解析不出时退回原名 —— 至多让"点开预览"如实报文件不存在，不会指错项目。
        val real = com.rokidlab.phone.ai.AiuiProject
            .resolveProjectName(context, proj) ?: proj
        com.rokidlab.phone.ai.AiuiProject.projectDir(context, real).absolutePath
    }.getOrNull()

    // save_code_file 的产物形态特殊：参数是 project + **file**（不是 path），
    // 且它写的是私有镜像 ⇒ 必须在**结束后**才知道文件是否真落盘。
    // 这类产物由 saveCodeArtifact 单独算，不走通用 artifactOf。
    fun saveCodeArtifact(
        context: Context,
        argsRaw: String,
        succeeded: Boolean,
    ): List<com.rokidlab.phone.ai.AgentStep.Artifact> {
        val target = com.rokidlab.phone.ai.AiToolParamRepair.codeFileTarget(argsRaw)
            ?: return emptyList()
        val (p, f) = target
        // 与落盘同一套名字解析：解析出的**真实文件夹名**才是芯片该显示的归属
        val real = com.rokidlab.phone.ai.AiuiProject
            .resolveProjectName(context, p) ?: p
        val abs = runCatching {
            com.rokidlab.phone.ai.AiuiProject.projectDir(context, real)
                .resolve(f).absolutePath
        }.getOrNull() ?: return emptyList()
        return listOf(
            com.rokidlab.phone.ai.AgentStep.Artifact(
                path = abs,
                // 带项目名前缀（`aiui-test/app.json`）：用户核对"生成到了哪个项目"，
                // 只给文件名时多项目并行会看不出归属。
                label = "$real/$f",
                action = if (succeeded) {
                    com.rokidlab.phone.ai.AgentStep.Action.CREATE
                } else {
                    com.rokidlab.phone.ai.AgentStep.Action.WRITE
                },
            )
        )
    }
}
