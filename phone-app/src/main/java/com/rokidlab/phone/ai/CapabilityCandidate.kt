package com.rokidlab.phone.ai

/**
 * 能力候选产物 —— skill 与 tool 在**提炼阶段的统一中间态**。
 *
 * ## 为什么要这一层
 * skill（说明书，落 `SkillRegistry`）与 tool（可执行脚本，落 [AutoToolStore]）的最终形态
 * 完全不同，但"从轨迹里提炼出来"这一步的输入、prompt、门控是**同一套**。把共同部分抽成
 * 本数据类，让 [CapabilityDistiller] 只产这一种东西、[CapabilityForge] 按 [kind] 分流落盘 ——
 * 新增第三种能力产物（如未来的工作流模板）只需加一个 [Kind] 和一个出口，提炼与门控零改动。
 *
 * ## 字段按产物分工
 * - 共有：[name] / [description] / [body]（skill = 步骤正文；tool = 脚本正文）。
 * - 仅 tool：[language]（bash/python）、[params]（参数名列表，据此生成动态 schema）。
 *
 * 上限刻意保守：自动积累的产物一旦膨胀，会像垃圾记忆一样拖垮每轮 token 与选型准确率。
 */
internal data class CapabilityCandidate(
    val kind: Kind,
    val name: String,
    val description: String,
    val body: String,
    val language: String = ScriptStore.LANG_BASH,
    val params: List<String> = emptyList(),
    /** 仅 workflow：步骤 DAG（[body] 是它的可读渲染，供格式门/展示用） */
    val steps: List<WorkflowTemplateStore.Step> = emptyList(),
) {
    enum class Kind { SKILL, TOOL, WORKFLOW }

    companion object {
        const val MAX_NAME_CHARS = 40
        const val MAX_DESC_CHARS = 300
        const val MAX_BODY_CHARS = 20000
        const val MAX_PARAMS = 12
        const val MAX_PARAM_NAME_CHARS = 40
    }
}
