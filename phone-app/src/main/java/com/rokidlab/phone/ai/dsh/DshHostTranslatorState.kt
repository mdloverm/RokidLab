package com.rokidlab.phone.ai.dsh

import org.json.JSONArray
import org.json.JSONObject

/**
 * 宿主翻译器 `/state` 快照的**纯数据模型 + 解析**（P2 产品化第 1 步，2026-12-16）。
 *
 * ## 为什么单独拆一个不碰 Android 的文件
 * `GET /state` 的 JSON 是「宿主半插件到底跑没跑起来、注册了什么工具、占了哪些提示词段」的
 * **唯一证据面**。解析必须能在 JVM 单测里拿真实快照离线验，而不是绑在 proot/Android 上
 * 只能上机看 logcat（见 `DshHostTranslatorStateTest`，夹具来自实跑 `dsh-tool-image-gen@0.1.0`）。
 *
 * ## 快照形状（`assets/dsh_translator/host-translator.mjs` 的 `snapshot()`）
 * ```
 * ok / plugin{name,version}
 * / rows[{id,name,pluginName,status,error,inject,missingInject,tools,sections}]
 * / tools[{name,description,parameters,plugin}] / sections[{name,order,plugin,text}]
 * / promptText / servicesUsed{…} / logs[{at,level,plugin,message}]
 * ```
 *
 * ## 不在这里做的事
 * **不重判语义**：工具能不能调、段有没有被遮蔽、guard 是否拦截——都是翻译器的判定，
 * 这里只把 JSON 翻成结构化只读视图，外加三个派生量（见 [Snapshot]）。上层（台账/UI/工具接入）
 * 只读这个视图，不再各自 JSONObject 抠字段。
 */
internal object DshHostTranslatorState {

    /** patch 行状态：`apply()` 跑完没抛错。 */
    const val STATUS_APPLIED = "applied"

    /** patch 行状态：`inject` 里有 Lab 翻译器没翻的服务 → 该行**不 apply**（比挂假 stub 诚实）。 */
    const val STATUS_SKIPPED_MISSING_INJECT = "skipped-missing-inject"

    /** patch 行状态：`apply()` 抛错 / 模块没有 apply 导出。 */
    const val STATUS_FAILED = "failed"

    /** 一个注册成功、对上层可见的工具（[parametersJson] 是 JSON Schema 原文）。 */
    data class ToolSpec(
        val name: String,
        val description: String,
        val parametersJson: String,
        val plugin: String,
    )

    /**
     * `cordis.patch.yml` 里的一行（= 插件的一个实例）。
     * [tools] / [sections] 是**该行**pluginName 名下的产出（不是全局可见集——已被隐藏的工具不在其中）。
     */
    data class Row(
        val id: String,
        val name: String,
        val pluginName: String,
        val status: String,
        val error: String?,
        val inject: List<String>,
        val missingInject: List<String>,
        val tools: List<String>,
        val sections: List<String>,
    )

    data class Section(val name: String, val order: Double, val plugin: String, val text: String)

    data class LogEntry(val at: String, val level: String, val plugin: String, val message: String)

    data class Snapshot(
        val ok: Boolean,
        val pluginName: String?,
        val pluginVersion: String?,
        val rows: List<Row>,
        val tools: List<ToolSpec>,
        val sections: List<Section>,
        val promptText: String,
        val servicesUsed: Map<String, Int>,
        val logs: List<LogEntry>,
    ) {
        /** 真正跑起来的行（`status == applied`）。 */
        val appliedRows: List<Row>
            get() = rows.filter { it.status == STATUS_APPLIED }

        /**
         * 没跑起来的行：每条自带可读原因（缺依赖 → `missingInject` 非空；抛错 → [Row.error]）。
         * 上层必须把这类行**显示出来**——「装了但没跑起来」不能说成「装好了」。
         */
        val blockers: List<Row>
            get() = rows.filter { it.status != STATUS_APPLIED }

        /**
         * 这个插件当前对 Lab 有没有可用产出：注册出了工具，或往提示词里加了段。
         * 只有 applied 的行算数（failed / skipped 的行不会贡献任何东西）。
         */
        val usable: Boolean
            get() = ok && appliedRows.any { it.tools.isNotEmpty() || it.sections.isNotEmpty() }

        /** 一行摘要（日志/详情页）。 */
        val summary: String
            get() = "rows=${rows.size} applied=${appliedRows.size} tools=${tools.size} " +
                "sections=${sections.size} services=${servicesUsed.size}"
    }

    /** 解析失败（非法 JSON / 不是对象）→ null（不抛、不造假快照）。 */
    fun parse(json: String): Snapshot? = runCatching { parseOrThrow(json) }.getOrNull()

    private fun parseOrThrow(json: String): Snapshot {
        val o = JSONObject(json)
        val plugin = o.optJSONObject("plugin")
        return Snapshot(
            ok = o.optBoolean("ok", false),
            pluginName = plugin?.strOrNull("name"),
            pluginVersion = plugin?.strOrNull("version"),
            rows = o.optJSONArray("rows").mapObjects { r ->
                Row(
                    id = r.optString("id", ""),
                    name = r.optString("name", ""),
                    pluginName = r.optString("pluginName", ""),
                    status = r.optString("status", ""),
                    error = r.strOrNull("error"),
                    inject = r.strList("inject"),
                    missingInject = r.strList("missingInject"),
                    tools = r.strList("tools"),
                    sections = r.strList("sections"),
                )
            },
            tools = o.optJSONArray("tools").mapObjects { t ->
                ToolSpec(
                    name = t.optString("name", ""),
                    description = t.optString("description", ""),
                    parametersJson = t.optJSONObject("parameters")?.toString() ?: "{}",
                    plugin = t.optString("plugin", ""),
                )
            },
            sections = o.optJSONArray("sections").mapObjects { s ->
                Section(
                    name = s.optString("name", ""),
                    order = s.optDouble("order", 0.0),
                    plugin = s.optString("plugin", ""),
                    text = s.optString("text", ""),
                )
            },
            promptText = o.optString("promptText", ""),
            servicesUsed = o.optJSONObject("servicesUsed").intMap(),
            logs = o.optJSONArray("logs").mapObjects { l ->
                LogEntry(
                    at = l.optString("at", ""),
                    level = l.optString("level", ""),
                    plugin = l.optString("plugin", ""),
                    message = l.optString("message", ""),
                )
            },
        )
    }

    // ── 小工具（org.json 对 JSON null 的 optString 会给出 "null" 字符串，必须显式判空）──

    private fun JSONObject.strOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)

    private fun JSONObject.strList(key: String): List<String> {
        val a = optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>(a.length())
        for (i in 0 until a.length()) out += a.optString(i)
        return out
    }

    private fun JSONObject?.intMap(): Map<String, Int> {
        val o = this ?: return emptyMap()
        val out = LinkedHashMap<String, Int>()
        for (k in o.keys()) out[k] = o.optInt(k, 0)
        return out
    }

    private inline fun <T> JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> {
        val a = this ?: return emptyList()
        val out = ArrayList<T>(a.length())
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            out += f(o)
        }
        return out
    }
}
