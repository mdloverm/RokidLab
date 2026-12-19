package com.rokidlab.phone.ai.tools

import android.content.Context
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.AutoToolRuntime
import com.rokidlab.phone.ai.ScriptStore
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRegistry.ToolCategory
import com.rokidlab.phone.ai.ToolRisk
import org.json.JSONObject

/**
 * 自动工具的**动态 provider**（自我进化产出物的运行时出口）。
 *
 * ## ⚠️ 与 McpToolProvider / DshHostToolProvider 同款纪律
 * [toolNames] 与 [tools] 是**动态 getter**，每次读 [AutoToolRuntime] 的当下快照。绝不能写成
 * 属性初始化快照 —— 那样提炼出新工具后永远进不了 [ToolRegistry] 的派生表，且编译通过、不报错。
 * 由 [AutoToolRuntime.publish] 通过 `setDynamicProviders(DYNAMIC_SOURCE_AUTO, ...)` 注入。
 *
 * ## 风险档
 * 跑 proot 容器里的脚本，与 run_script 同执行面 ⇒ LOCAL_SIDE_EFFECT + sideEffect=true（不幂等，
 * 失败不重试）。脚本正文由模型生成、可能夹带外部内容 ⇒ contentTrust=UNTRUSTED_EXTERNAL。
 */
internal object AutoToolProvider : ToolProvider {
    private const val TAG = "AutoToolProvider"

    override val toolNames: Set<String>
        get() = AutoToolRuntime.activeNames()

    override fun tools(): List<ToolEntry> = AutoToolRuntime.activeEntries()

    override fun execute(context: Context, name: String, args: JSONObject): String =
        AutoToolRuntime.call(context, name, args)

    /** 供 [AutoToolRuntime] 构造动态 ToolEntry（避免 Runtime 反向依赖本 provider 的私有细节） */
    internal fun entryFor(tool: AutoToolRuntime.Snapshot): ToolEntry = ToolEntry(
        name = tool.name,
        group = ToolRegistry.DOMAIN_SHELL,
        // 占位资源：动态工具无编译期资源 ID，显示一律走 dynamicName/dynamicDescription
        displayNameRes = R.string.ai_tool_cat_shell,
        descriptionRes = R.string.ai_tool_cat_shell,
        dynamicName = tool.name.removePrefix(ToolRegistry.AUTO_TOOL_PREFIX),
        dynamicDescription = tool.description,
        category = ToolCategory.SHELL,
        risk = ToolRisk.LOCAL_SIDE_EFFECT,
        sideEffect = true,
        contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
        statusText = "正在运行「${tool.name.removePrefix(ToolRegistry.AUTO_TOOL_PREFIX)}」…",
        schema = schemaFor(tool),
    )

    /** 动态 schema：每个参数一个 string 属性（脚本从环境变量读），无参则空 properties */
    private fun schemaFor(tool: AutoToolRuntime.Snapshot): JSONObject = toolSchema(
        name = tool.name,
        description = tool.description,
        parameters = mapOf(
            "type" to "object",
            "properties" to tool.params.associate { p ->
                p to mapOf("type" to "string", "description" to "参数 $p（脚本从环境变量 $p 读取）") as Any
            },
        ),
    )
}
