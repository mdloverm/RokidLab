package com.rokidlab.phone.ai.tools

import android.content.Context
import com.rokidlab.phone.ai.dsh.DshHostToolRegistry
import org.json.JSONObject

/**
 * DSH **宿主半插件**注册的工具的 provider（工具接缝的第二个"动态"实现，P2 第 2 步 A）。
 *
 * ## ⚠️ 与静态 provider 的本质区别（同 [McpToolProvider]）
 * [toolNames] 与 [tools] 是**动态 getter**，每次读 [DshHostToolRegistry] 的当下快照。
 * 绝不能写成 `override val toolNames = ...` 的初始化形式 —— 那会把结果固化成空集，
 * 插件启动后工具永远进不了 `ToolRegistry` 的派生表（编译通过、不报错）。
 *
 * 注入方式与 MCP 并列：`DshHostToolRegistry.rebuild()` 调
 * `ToolRegistry.setDynamicProviders(DYNAMIC_SOURCE_DSH, listOf(DshHostToolProvider))`，
 * 按来源键更新，不会覆盖 MCP 的 provider（`ToolRegistry.dynamicProviders` 为按来源的 Map）。
 * 不写进 `ToolRegistry.providers` 静态列表（编译期常量装不下运行时才知道的东西）。
 *
 * 审批不在这里做：调用经 `ToolRegistry.execute` 之前已由 `ApprovalGate.preExecute` 过闸
 * （工具默认关 + 外部副作用确认 + 问不到就拒）；[execute] 只负责转给翻译器并格式化结果。
 */
internal object DshHostToolProvider : ToolProvider {

    override val toolNames: Set<String>
        get() = DshHostToolRegistry.activeToolNames()

    override fun tools(): List<ToolEntry> = DshHostToolRegistry.activeEntries()

    override fun execute(context: Context, name: String, args: JSONObject): String =
        DshHostToolRegistry.call(name, args)
}
