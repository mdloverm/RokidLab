package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 插件斜杠命令台账（2026-11-24，阶段 C：`ctx.commands.register` 的 Lab 落点）。
 *
 * 官方契约（`packages/client/ui-commands/src/client/contract.ts` @ 4b399c39）：
 * `CommandContribution = { name（无前导斜杠、跨贡献唯一）、label()、description()、
 * icon?、available(session)、ui: CommandUiSpec }`，`ctx.commands.register(c)` 返回 disposer。
 *
 * ## Lab 落地范围（如实）
 * - **做**：注册面 + 唯一性 + disposer 回收 + 台账（名字/标题/描述/来源插件），
 *   与 Lab 的 `/` 技能菜单同源可消费。
 * - **不做**：`ui: CommandUiSpec`（Lab 没有官方那套 popup/argued-enter 命令 UI 规格，
 *   伪造一个空 spec 等于假装能渲染）、`available(session)` 的会话能力过滤（Lab 命令菜单
 *   当前无会话上下文参数）。
 * - 🚨 **不执行**：台账只是"插件声明了什么命令"，不是"命令已可执行"。真正接进 `/` 菜单
 *   并派发到插件的执行链路属下一批（需要菜单 UI + 执行回路上报），本批明确不做不装完成。
 */
internal object DshCommandLedger {

    data class Command(
        val name: String,
        val label: String,
        val description: String,
        val pluginId: String,
        val surface: String,
    )

    /** name → Command（跨插件唯一：官方 "unique across contributions"）。 */
    private val commands = ConcurrentHashMap<String, Command>()

    /**
     * 解析上报：`{"pluginId":"eva","commands":[{"name":"sync","label":"Sync",
     * "description":"..."}]}`。坏 JSON / 缺 pluginId / 非数组 → null。
     * 单条缺 name 的条目跳过（不整条拒——一条坏命令不该让整批消失）。
     */
    fun parseReport(json: String): Pair<String, List<Command>>? {
        val o = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return null
        }
        val pluginId = o.optString("pluginId")
        if (pluginId.isEmpty()) return null
        val arr = o.optJSONArray("commands") ?: return null
        val out = ArrayList<Command>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val name = c.optString("name").removePrefix("/").trim()
            if (name.isEmpty()) continue
            out += Command(
                name = name,
                label = c.optString("label").ifBlank { name },
                description = c.optString("description"),
                pluginId = pluginId,
                surface = "",
            )
        }
        return pluginId to out
    }

    /**
     * 写面：先摘掉该 surface 的旧命令（report-all 语义），再登记新命令。
     * 同 name 已被**别的** surface 占用 → 该条拒绝（返回名字列表），不覆盖别人的命令。
     */
    @Synchronized
    fun applyReport(surface: String, parsed: Pair<String, List<Command>>): List<String> {
        val (_, list) = parsed
        commands.entries.removeAll { it.value.surface == surface }
        val rejected = ArrayList<String>()
        for (c in list) {
            val existing = commands[c.name]
            if (existing != null && existing.surface != surface) {
                rejected += c.name
                continue
            }
            commands[c.name] = c.copy(surface = surface)
        }
        return rejected
    }

    @Synchronized
    fun clearSurface(surface: String) {
        commands.entries.removeAll { it.value.surface == surface }
    }

    /** 当前命令台账（按名排序；UI 消费面）。 */
    fun list(): List<Command> = commands.values.sortedBy { it.name }

    internal fun clearAllForTest() = commands.clear()
}
