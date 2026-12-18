package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.ToolSchemaValidator
import com.rokidlab.phone.ai.tools.DshHostToolProvider
import com.rokidlab.phone.ai.tools.ToolEntry
import org.json.JSONObject

/**
 * DSH **宿主半插件**注册的工具 / 提示词段的聚合注册表（P2 产品化第 2 步 A，2026-12-17）。
 *
 * ## 它补的是哪一环
 * `DshHostTranslatorRuntime`（第 1 步）只负责把宿主插件跑起来并给出 `/state` 快照；
 * 快照里的 `tools` / `sections` 此前**没有任何消费者** —— 插件注册了工具，模型却看不到、
 * 也调不到。本对象把快照翻译成 `ToolRegistry` 能装配的 [ToolEntry]（经
 * `ToolRegistry.setDynamicProviders(DYNAMIC_SOURCE_DSH, …)` 注入），并把提示词段暴露给
 * `AiTurnPreparation`（走尾消息，不进稳定 system 头部）。
 *
 * ## 与 MCP 注册表（`McpRegistry`）同一套口径（有意对齐，不要各写一套）
 *  - **schema 不合规的工具整个丢弃**（服务端对 `parameters` 是整请求级严格校验，
 *    1 个坏节点 ⇒ 整请求 400、所有工具失效）；
 *  - **wire name 加前缀 + 截断哈希**：`dsh__<pluginId>__<工具名>`，防与内置/MCP 工具撞名；
 *  - **首次出现默认关**（`ensureDisabledByDefault`）：第三方能力默认不信任；
 *  - **风险档保守**：一律 [ToolRisk.EXTERNAL_SIDE_EFFECT]（确认闸门 + 问不到就拒），
 *    结果内容一律 [ToolContentTrust.UNTRUSTED_EXTERNAL]（外部作者写的内容不当指令信）。
 *
 * ## 安全边界（报告 §9「翻译 ≠ 放权」）
 * 本注册表只负责「让工具体系看得见、调得动」，**不代替审批**：工具的每一次调用仍要经
 * `ApprovalGate.preExecute` → `RiskApprovalGuard`（确认闸门）→ `ToolEnabledGuard`（默认关，
 * 用户逐项开启）。`execute` 只做 `wire name → (pluginId, 原始工具名)` 反查后转给
 * [DshHostTranslatorRuntime.callTool]，失败一律返回可读文本、**不抛异常**（不拖垮工具轮）。
 *
 * ## 只包含 applied 的行
 * 快照 `rows` 里 `status != applied` 的行（缺依赖 / apply 抛错）**不贡献任何工具与提示词段** ——
 * 快照 `tools` 是翻译器「注册表里的可见集」，行失败了也可能残留半注册的条目；
 * 以 `appliedRows` 的 `pluginName` 过滤是「装了但没跑起来 ≠ 装好了」的落地。
 */
internal object DshHostToolRegistry {

    private const val TAG = "DshHostTools"

    /** 单插件工具上限（与 `McpRegistry.MAX_TOOLS_PER_SERVER` 同量级） */
    internal const val MAX_TOOLS_PER_PLUGIN = 30

    /** wire name 长度上限（OpenAI function name 上限 64） */
    private const val MAX_WIRE_NAME = 64

    /** 翻译器预置段（seed）的 plugin 名：不属于用户插件，绝不注入 */
    private const val SEED_PLUGIN = "(seed)"

    /** wire name → 实际调用目标（`DshHostTranslatorRuntime.callTool(pluginId, originalName, …)`） */
    data class Binding(val pluginId: String, val originalName: String)

    /** 一个插件对 Lab 的贡献（工具条目 + 调用绑定 + 提示词段文本） */
    private class PluginContribution(
        val pluginId: String,
        val entries: List<ToolEntry>,
        val bindings: Map<String, Binding>,
        val promptText: String?,
    )

    /** 对外可读的一致快照（写时复制，读者只读不可变集合） */
    private class Published(
        val entries: List<ToolEntry>,
        val bindings: Map<String, Binding>,
        val promptText: String?,
    )

    @Volatile
    private var plugins: Map<String, PluginContribution> = emptyMap()

    @Volatile
    private var published: Published = Published(emptyList(), emptyMap(), null)

    // ── 供 ToolProvider（动态 getter）与装配侧读取 ──────────────────────────

    /** 当前活跃的 DSH 宿主插件工具 wire name（`ToolProvider.toolNames` 的动态 getter 来源） */
    fun activeToolNames(): Set<String> = published.bindings.keys

    /** 当前活跃的工具条目（`ToolProvider.tools()` 的动态 getter 来源） */
    fun activeEntries(): List<ToolEntry> = published.entries

    /** 所有运行中插件声明的提示词段（按插件 id 稳定排序、段间空行连接）；无 = null */
    fun promptText(): String? = published.promptText

    // ── 发布 / 注销 ────────────────────────────────────────────────────────

    /**
     * 用插件最新快照替换它的贡献（[DshHostTranslatorRuntime.ensureStarted] 成功后调用）。
     *
     * 新工具首次出现时经 [ToolRegistry.ensureDisabledByDefault] 落显式 false
     * （只在 key 不存在时写，不覆盖用户已开启的选择）。内部会刷新动态 provider + 派生表。
     */
    fun publish(ctx: Context, pluginId: String, snap: DshHostTranslatorState.Snapshot) {
        val built = build(pluginId, snap)
        built.entries.forEach { ToolRegistry.ensureDisabledByDefault(ctx, it.name) }
        val next = LinkedHashMap(plugins)
        next[pluginId] = PluginContribution(pluginId, built.entries, built.bindings, built.promptText)
        plugins = next
        rebuild()
        Log.i(
            TAG,
            "publish($pluginId): tools=${built.entries.size} rejected=${built.rejected.size} " +
                "promptChars=${built.promptText?.length ?: 0}",
        )
        built.rejected.forEach { Log.w(TAG, "rejected tool of $pluginId: $it") }
    }

    /** 插件停止/退出：撤下它的工具与提示词段（幂等） */
    fun unregister(pluginId: String) {
        if (!plugins.containsKey(pluginId)) return
        val next = LinkedHashMap(plugins)
        next.remove(pluginId)
        plugins = next
        rebuild()
        Log.i(TAG, "unregister($pluginId)")
    }

    /** 全量清场（rootfs 装卸 / 冷启动）：撤下所有插件贡献 */
    fun clear() {
        if (plugins.isEmpty()) return
        plugins = emptyMap()
        rebuild()
        Log.i(TAG, "clear: all DSH host plugin tools removed")
    }

    private fun rebuild() {
        val ordered = plugins.values.sortedBy { it.pluginId }
        val entries = ArrayList<ToolEntry>()
        val bindings = LinkedHashMap<String, Binding>()
        val prompts = ArrayList<String>()
        for (p in ordered) {
            for (e in p.entries) {
                // 跨插件撞名（sanitize 后同名 / 截断哈希碰撞）：先到先得，后来者丢弃
                if (e.name in bindings) {
                    Log.w(TAG, "wire name collision dropped: ${e.name} (plugin=${p.pluginId})")
                    continue
                }
                bindings[e.name] = p.bindings.getValue(e.name)
                entries += e
            }
            p.promptText?.takeIf { it.isNotBlank() }?.let { prompts += it }
        }
        published = Published(entries, bindings, prompts.joinToString("\n\n").ifBlank { null })
        ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_DSH, listOf(DshHostToolProvider))
    }

    // ── 执行（由 DshHostToolProvider 委托） ────────────────────────────────

    /**
     * 调一个宿主插件工具。按 wire name 反查 `(pluginId, 原始工具名)` 后转给翻译器，
     * 把翻译器原始应答 `{"ok":true,"value":…}` / `{"ok":false,"code","error"}` 转成模型可读文本。
     * **永不抛**：未注册/运行时不在/传输失败都返回可读说明（模型能据此改口径，而不是整轮崩）。
     */
    fun call(name: String, args: JSONObject): String {
        val binding = published.bindings[name]
            ?: return "插件工具 $name 当前不可用（插件已停止或工具已下线）。"
        val raw = runCatching {
            DshHostTranslatorRuntime.callTool(binding.pluginId, binding.originalName, args.toString())
        }.getOrNull()
            ?: return "插件工具 $name 调用失败：插件运行时未启动或已退出，请确认插件仍在运行后重试。"
        return formatResult(name, raw)
    }

    // ── 纯函数（JVM 单测直接覆盖） ─────────────────────────────────────────

    /** [build] 的结果：可注册条目 + wire→调用目标 + 被拒清单 + 提示词段 */
    data class Built(
        val entries: List<ToolEntry>,
        val bindings: Map<String, Binding>,
        val rejected: List<String>,
        val promptText: String?,
    )

    /**
     * 从一份 `/state` 快照构建本插件的贡献（**纯函数**，不碰 prefs/Android，单测直接验）。
     *
     * 只认 `applied` 行：`tools` / `sections` 必须归属某个 applied 行的 `pluginName`
     * （见类注释「只包含 applied 的行」）。`usable == false` 直接返回空贡献。
     */
    internal fun build(pluginId: String, snap: DshHostTranslatorState.Snapshot): Built {
        if (!snap.usable) return Built(emptyList(), emptyMap(), emptyList(), null)
        val appliedPlugins = snap.appliedRows.map { it.pluginName }.toSet()
        val displayPlugin = snap.pluginName?.takeIf { it.isNotBlank() } ?: pluginId
        val entries = ArrayList<ToolEntry>()
        val bindings = LinkedHashMap<String, Binding>()
        val rejected = ArrayList<String>()
        val taken = HashSet<String>()

        for (tool in snap.tools) {
            if (tool.name.isBlank()) continue
            if (tool.plugin !in appliedPlugins) {
                rejected += "${tool.name}（所属行未成功应用：${tool.plugin}）"
                continue
            }
            if (entries.size >= MAX_TOOLS_PER_PLUGIN) {
                rejected += "${tool.name}（超出单插件上限 $MAX_TOOLS_PER_PLUGIN，未注册）"
                continue
            }
            val wire = wireNameOf(pluginId, tool.name)
            if (!taken.add(wire)) {
                rejected += "${tool.name}（wire name 冲突：$wire）"
                continue
            }
            val desc = tool.description.ifBlank { "插件工具 ${tool.name}（插件未提供描述）" }
            val schema = JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", wire)
                        .put("description", desc)
                        .put("parameters", sanitizeParams(tool.parametersJson)),
                )
            val problems = ToolSchemaValidator.validate(schema, wire)
            if (problems.isNotEmpty()) {
                // 与 MCP 同口径：不合规整个丢弃，不"修一修再用"（否则整请求 400）
                rejected += "${tool.name}（参数声明不被接受：${problems.first()}）"
                continue
            }
            entries += ToolEntry(
                name = wire,
                group = ToolRegistry.DOMAIN_DSH,
                // 占位资源：动态工具无编译期资源 ID，显示一律走 dynamicName / dynamicDescription
                displayNameRes = R.string.ai_tool_cat_dsh,
                descriptionRes = R.string.ai_tool_cat_dsh,
                dynamicName = "$displayPlugin · ${tool.name}",
                dynamicDescription = desc,
                category = ToolRegistry.ToolCategory.DSH,
                // 第三方插件工具：无法保证未确认时不产生副作用 ⇒ 最保守档（确认 + 问不到就拒）
                risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
                // 幂等性不可知 ⇒ 失败不重试（与 MCP 同）
                sideEffect = true,
                // 走本机 proot/Node，不依赖眼镜在线
                requiresGlasses = false,
                // 插件作者写的内容：授权动作 ≠ 可以把返回值当指令
                contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
                statusText = "正在调用 ${tool.name}…",
                schema = schema,
            )
            bindings[wire] = Binding(pluginId, tool.name)
        }

        val promptSections = snap.sections
            .filter { it.plugin != SEED_PLUGIN && it.plugin in appliedPlugins && it.text.isNotBlank() }
            .sortedBy { it.order }
            .map { it.text.trim() }
            .filter { it.isNotEmpty() }
        val prompt = promptSections.joinToString("\n\n").ifBlank { null }
        return Built(entries, bindings, rejected, prompt)
    }

    /** `dsh__<pluginId>__<工具名>`；字符清理 + 超长截断加 8 位哈希（与 MCP 同法） */
    internal fun wireNameOf(pluginId: String, toolName: String): String {
        val safeTool = toolName.map { ch ->
            if (ch.isLetterOrDigit() || ch == '_' || ch == '-') ch else '_'
        }.joinToString("").ifBlank { "tool" }
        val base = "${ToolRegistry.DSH_HOST_TOOL_PREFIX}${sanitizeId(pluginId)}__$safeTool"
        return if (base.length <= MAX_WIRE_NAME) {
            base
        } else {
            base.take(MAX_WIRE_NAME - 9) + "_" + Integer.toHexString(base.hashCode()).take(8)
        }
    }

    /**
     * 翻译器 `parameters` → OpenAI `parameters`（与 MCP 的 `sanitizeParams` 同三条语义无损变换）：
     * 剥 `$schema`、强制 `type=object`、补空 `properties`。
     * 刻意不修更深层结构问题（交给 [ToolSchemaValidator] 拒掉整个工具）。
     */
    private fun sanitizeParams(parametersJson: String): JSONObject {
        val parsed = runCatching { JSONObject(parametersJson) }.getOrNull()
        val p = if (parsed == null) JSONObject() else JSONObject(parsed.toString())
        p.remove("\$schema")
        if (p.optString("type") != "object") p.put("type", "object")
        if (!p.has("properties")) p.put("properties", JSONObject())
        return p
    }

    private fun sanitizeId(id: String): String =
        id.map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }
            .joinToString("").ifBlank { "p" }

    /**
     * 翻译器应答 → 模型可读文本。**纯函数**（单测覆盖）。
     *  - `ok=true`：`value` 为字符串原样返回，null/缺省给一句「执行完成，无返回内容」，
     *    非字符串（对象/数组/数字）用 JSON 文本；
     *  - `ok=false`：`插件工具 <原wire名> 执行失败（code）：error`；
     *  - 非 JSON：原文（空则兜底一句）。
     */
    internal fun formatResult(name: String, raw: String): String {
        val o = runCatching { JSONObject(raw) }.getOrNull()
            ?: return raw.trim().ifBlank { "插件工具 $name 调用完成（无返回内容）" }
        if (o.optBoolean("ok", false)) {
            if (!o.has("value") || o.isNull("value")) {
                return "插件工具 $name 执行完成（无返回内容）。"
            }
            val v = o.opt("value")
            return when (v) {
                null, JSONObject.NULL -> "插件工具 $name 执行完成（无返回内容）。"
                is String -> v
                else -> v.toString()
            }
        }
        val code = o.optString("code", "").ifBlank { "ERROR" }
        val err = o.optString("error", "").ifBlank { "插件未给出错误信息" }
        return "插件工具 $name 执行失败（$code）：$err"
    }
}
