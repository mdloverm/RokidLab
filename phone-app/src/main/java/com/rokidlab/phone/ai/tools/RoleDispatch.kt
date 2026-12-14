package com.rokidlab.phone.ai.tools

import android.content.Context
import com.rokidlab.phone.ai.llm.ProviderStore
import com.rokidlab.phone.ai.subagent.ReadOnlySubagent
import com.rokidlab.phone.ai.subagent.WriteSubagent
import com.rokidlab.phone.domain.AiConfig
import com.rokidlab.phone.store.ChatGroupMeta
import com.rokidlab.phone.store.ChatGroupStore
import com.rokidlab.phone.store.ChatStateHolder
import org.json.JSONObject

/**
 * RoleDispatch —— 角色派活（多角色一期，2026-12-12）。
 *
 * 「角色」= 给分组配置了**人设或专属模型**后的产物（见 [roleOptions] 的判据）：
 * 分组本来就是一套独立 agent 配置（人设 + 工具收窄），一期补上"专属模型"与
 * "可被派单"两块板，它就从「用户正在聊的容器」升级成「可调度的专家」。
 *
 * 执行路径完全复用 [ReadOnlySubagent]（同一套只读 Schema、审批链、槽位、轮数/
 * 墙钟预算、过程上报），只换三个入参：模型、人设、收窄范围（[ReadOnlySubagent.RoleAssignment]）。
 * 不另起一套子代理循环 —— 单 agent 那条轴的教训就是"管道只留一条"。
 *
 * ## 为什么派单按**角色名**而不是分组 id
 * 模型看不到分组 id（那是内部 UUID）；它能看到的是工具描述与失败兜底文案里的
 * **角色名**。解析按 精确 → 忽略大小写 → 包含 三级匹配，唯一命中即派；
 * 找不到/多个候选时返回带完整角色清单的兜底文案 —— 模型下一轮自己纠正，
 * 不需要用户介入（与工具回填"永远返回可读文本"的约定一致）。
 *
 * ## 权限边界
 * - [TOOL_NAME] READ_ONLY：派出去的是只读子助手；[WRITE_TOOL_NAME]（二期）走
 *   本机写子助手，两者**是两个独立工具** —— 把写能力并进 READ_ONLY 工具会撒谎风险档、
 *   进并行泳道、失败重试写动作（见 [WRITE_TOOL_NAME] 文档）；
 * - 两者都**不进** `PageScope.DENY_TOOLS` 的例外清单之外：语义上它们与
 *   `research_subtask` / `execute_subtask` 同判据（一次调用 → 多次模型/写动作、不可取消），
 *   由 [WRITE_TOOL_NAME] 的登记保证页面侧同样拒绝；
 * - 派单权只属于主对话模型（装配层限制在对话工具集）。
 */
internal object RoleDispatch {

    /** 只读派活工具名（模型可见的 function name） */
    const val TOOL_NAME = "dispatch_role_task"

    /**
     * 写派活工具名（多角色二期，2026-12-13）。
     *
     * 为什么是**独立工具**而不是给 [TOOL_NAME] 加个 `write=true` 参数：工具的 risk / sideEffect
     * 是**登记期静态字段**，模型传参改变不了它。若让只读工具带写能力，它仍会被登记成
     * READ_ONLY+sideEffect=false ⇒ 主循环放它进并行泳道、失败重试 3 次 ⇒ 一次派单里的
     * "设三个提醒"变成"设九个"。这正是 [WriteSubagent] 2026-10-09 修过的缺陷形状，
     * 不重蹈覆辙：写派活必须自带 LOCAL_SIDE_EFFECT / sideEffect=true 的登记。
     */
    const val WRITE_TOOL_NAME = "dispatch_write_role_task"

    /** 人设摘录进兜底文案的长度：够模型判断"这是不是我要的角色"，不塞满上下文（单测锁上限） */
    internal const val PERSONA_EXCERPT_CHARS = 80

    /** 一个可派活角色的快照（纯数据，供解析与兜底文案共用，JVM 可直接单测） */
    data class RoleOption(
        val id: String,
        val name: String,
        val personaExcerpt: String,
        val hasOwnModel: Boolean,
    )

    /** 解析结果：Found 带分组 id；NotFound 带给模型看的兜底文案（含角色清单） */
    sealed interface Resolution {
        data class Found(val groupId: String) : Resolution
        data class NotFound(val message: String) : Resolution
    }

    /**
     * 从分组快照算出可派活的角色。
     *
     * 判据：**有人设或配了专属模型**的分组才算角色。两样都没有的分组派单毫无意义
     * （= 一次普通 research_subtask 还多绕一层解析），列进清单只会稀释列表。
     */
    fun roleOptions(groups: List<ChatGroupMeta>): List<RoleOption> =
        groups
            .filter { it.systemPrompt.isNotBlank() || it.hasModelOverride() }
            .map {
                RoleOption(
                    id = it.id,
                    name = it.name,
                    personaExcerpt = it.systemPrompt.trim().take(PERSONA_EXCERPT_CHARS),
                    hasOwnModel = it.hasModelOverride(),
                )
            }

    /**
     * 按名字解析角色（纯函数，单测锁语义）。
     * 匹配顺序：精确 → 忽略大小写 → 相互包含；包含命中**必须唯一**，多个候选按没找到处理
     * （宁可让模型带清单重试一次，也不猜错角色派错活）。
     */
    fun resolve(options: List<RoleOption>, roleArg: String): Resolution {
        val q = roleArg.trim()
        if (q.isEmpty()) return Resolution.NotFound(notFoundMessage(options, "role 参数没填"))
        options.firstOrNull { it.name == q }?.let { return Resolution.Found(it.id) }
        options.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?.let { return Resolution.Found(it.id) }
        val partial = options.filter { it.name.contains(q) || q.contains(it.name) }
        if (partial.size == 1) return Resolution.Found(partial[0].id)
        return Resolution.NotFound(notFoundMessage(options, "没有叫「$q」的角色${if (partial.size > 1) "（有多个名字相近的候选）" else ""}"))
    }

    /** 兜底文案：如实说明原因 + 列出全部可用角色（名 + 是否专属模型 + 人设摘录） */
    fun notFoundMessage(options: List<RoleOption>, reason: String): String = buildString {
        append("派单失败：$reason。")
        if (options.isEmpty()) {
            append("当前没有可用角色 —— 角色在「乐奇聊天 → 会话列表 → 分组编辑」里给分组配置了人设或专属模型后自动出现。")
        } else {
            append("当前可用角色：")
            options.forEachIndexed { i, o ->
                append("\n${i + 1}. ${o.name}${if (o.hasOwnModel) "（有专属模型）" else ""}")
                if (o.personaExcerpt.isNotBlank()) append(" —— ${o.personaExcerpt}")
            }
            append("\n请从上面的名单里**原样**选一个名字重试。")
        }
    }

    /** 解析结果：Ok 带分组快照 + 专属模型配置（null=跟随全局）；Fail 带给模型看的兜底文案 */
    private sealed interface ResolvedRole {
        data class Ok(val meta: ChatGroupMeta, val cfg: AiConfig?) : ResolvedRole
        data class Fail(val message: String) : ResolvedRole
    }

    /**
     * 角色解析（读/写派活共用，**管道只留一条**）：按名解析 → 取分组快照 → 解析专属模型。
     *
     * 专属模型：选择式从钥匙串按 providerId 取 base/key（主页面换 key 后这里立刻生效；
     * key 不再明文落分组文件），旧版手填配置走 toAiConfig 兼容。两者都交给纯函数解析，
     * 取不到钥匙就返回 null = 该角色跟随全局模型。
     */
    private fun resolveRole(context: Context, roleArg: String): ResolvedRole {
        // groups 是 Compose 快照状态：这里在工具执行线程读，只读安全（与
        // currentGroupToolScope 的多线程读口径一致）；toList 脱离快照，解析走纯函数
        val options = roleOptions(ChatStateHolder.groups.toList())
        val groupId = when (val r = resolve(options, roleArg)) {
            is Resolution.Found -> r.groupId
            is Resolution.NotFound -> return ResolvedRole.Fail(r.message)
        }
        // 解析成功后仍可能拿不到 meta（刚被并发删除）——如实说，不猜
        val meta = ChatStateHolder.groups.firstOrNull { it.id == groupId }
            ?: return ResolvedRole.Fail(
                "派单失败：角色「$roleArg」的配置刚被删除。这个任务请你自己直接处理，或让用户重建该分组。"
            )
        val provider = meta.modelProviderId.takeIf { it.isNotBlank() }
            ?.let { ProviderStore.get(context, it) }
        val cfg = ChatGroupStore.resolveModelConfig(meta, provider)
        return ResolvedRole.Ok(meta, cfg)
    }

    /** 角色三件套 → RoleAssignment（读/写派活共用）；scope 取**目标角色分组**，不回退发起会话 */
    private fun assignmentOf(meta: ChatGroupMeta, cfg: AiConfig?) = ReadOnlySubagent.RoleAssignment(
        cfg = cfg,
        persona = meta.systemPrompt.takeIf { it.isNotBlank() },
        scope = ChatStateHolder.groupToolScopeOf(meta.id),
    )

    /**
     * 只读派活运行时入口：解析角色 → 组装 [ReadOnlySubagent.RoleAssignment] → 复用只读子代理。
     *
     * @param sink 内层进度上报（与 research_subtask 同一套 `sub:` 过程行）；
     *   由 SubagentToolProvider 从 ThreadLocal 取走传入（主循环在 runTool 前写入）
     */
    fun execute(
        context: Context,
        args: JSONObject,
        sink: ((Int, String, String, String?) -> Unit)?,
    ): String {
        val roleArg = args.optString("role")
        val question = args.optString("question")
        val rounds = args.optInt("rounds", 0)
        val resolved = resolveRole(context, roleArg)
        if (resolved is ResolvedRole.Fail) return resolved.message
        val ok = resolved as ResolvedRole.Ok
        return ReadOnlySubagent.run(
            context,
            question,
            rounds,
            sink,
            role = assignmentOf(ok.meta, ok.cfg),
        )
    }

    /**
     * 写派活运行时入口（多角色二期）：复用同一套角色解析，改走 [WriteSubagent]。
     *
     * 安全边界完全继承 [WriteSubagent]：本机副作用档、外部副作用在装配层摘除 + 执行层双保险、
     * Ask 一律 fail-closed（不代替用户确认）、串行泳道 + maxAttempts=1（失败不重放）。
     * 角色身份只通过 [ReadOnlySubagent.RoleAssignment] 影响模型/人设/收窄，不放宽任何边界。
     *
     * @param sink 内层进度上报（与 execute_subtask 同款，多一个 argsJson 参数）；
     *   由 SubagentToolProvider 从 ThreadLocal 取走传入
     */
    fun executeWrite(
        context: Context,
        args: JSONObject,
        sink: ((Int, String, String, String, String?) -> Unit)?,
    ): String {
        val roleArg = args.optString("role")
        val task = args.optString("task")
        val rounds = args.optInt("rounds", 0)
        val resolved = resolveRole(context, roleArg)
        if (resolved is ResolvedRole.Fail) return resolved.message
        val ok = resolved as ResolvedRole.Ok
        return WriteSubagent.run(
            context,
            task,
            rounds,
            sink,
            role = assignmentOf(ok.meta, ok.cfg),
        )
    }
}
