package com.rokidlab.phone.ai.ptc

import org.json.JSONObject

/**
 * **SDK 工具声明渲染器**（阶段四 4b-2，2026-12-01）。
 *
 * PTC 模式下工具 Schema 不再逐个下发（模型只拿到 run_code 一条），全部工具改为
 * **声明文本**进入系统提示词——DSH 的 `tools:sdk` 段（`renderToolsSdk` 把每个工具的
 * schema + output 渲染成 TypeScript 声明）。
 *
 * 本实现是等义的**紧凑文本**形（非 TS 声明）——本项目 125 个工具的参数是中文描述的
 * JSON Schema，渲染 TypeScript 类型收益低；模型需要的只是「有哪些工具、干什么用、
 * 参数怎么传」。逐工具产出：
 *
 * ```
 * await tools.get_time(args) — 获取当前时间
 *     args: 无参（调用时传 {}）
 * ```
 *
 * 输入是 [com.rokidlab.phone.ai.ToolRegistry.schemasFor] 产出的 function schema
 * JSON（`{type:"function", function:{name, description, parameters}}`）——纯 JVM，可单测。
 *
 * ⚠️ 截断纪律与 [com.rokidlab.phone.ai.ToolGateway.listAllowedJson] 同源：**按条丢弃尾部**
 * 并加显式截断说明，绝不截断字符串中间——半条声明会把工具名/参数表截坏，
 * 模型照着残缺声明调用必然失败。上限 [DEFAULT_MAX_CHARS]（与能力发现通道同量级）。
 */
object PtcSdkRenderer {

    /** 声明段字符上限：125 工具 × 平均 ~120 字符 ≈ 15k，40K 上限给中文描述留足余量 */
    const val DEFAULT_MAX_CHARS = 40_000

    /**
     * 渲染 SDK 声明段正文（不含 PTC_ONLY 指令——由调用方与
     * [PtcRunCode.PTC_ONLY_INSTRUCTION] 拼接）。
     *
     * @param schemas function schema JSON 列表（装配侧同源产出）
     * @param maxChars 渲染总长上限，超限按条丢弃尾部
     */
    fun render(schemas: List<JSONObject>, maxChars: Int = DEFAULT_MAX_CHARS): String {
        if (schemas.isEmpty()) {
            return "（当前会话没有可用的宿主工具声明——程序内 tools.* 调用都会失败，请直接完成不需要工具的部分。）"
        }
        var used = 0
        val blocks = ArrayList<String>(schemas.size)
        for (schema in schemas) {
            val fn = schema.optJSONObject("function") ?: continue
            val block = renderTool(fn) ?: continue
            if (used + block.length + 1 > maxChars) break
            blocks.add(block)
            used += block.length + 1
        }
        if (blocks.isEmpty()) {
            return "（宿主工具声明过长，无法完整渲染——请直接完成不需要工具的部分。）"
        }
        val dropped = schemas.size - blocks.size
        return buildString {
            blocks.joinTo(this, "\n")
            if (dropped > 0) {
                append("\n…（余下 $dropped 个工具因长度限制未列出，以实际能调用的为准；程序内调用未声明的名字会得到 undefined）")
            }
        }
    }

    /** 渲染单个工具声明块；schema 形状不对或缺名字时返回 null（跳过，不让坏条目拖垮整段） */
    private fun renderTool(fn: JSONObject): String? {
        val name = fn.optString("name")
        if (name.isEmpty()) return null
        val description = fn.optString("description").replace('\n', ' ')
        return buildString {
            append("await tools.").append(name).append("(args)")
            if (description.isNotEmpty()) append(" — ").append(description)
            append("\n    args: ").append(renderArgs(fn.optJSONObject("parameters")))
        }
    }

    /** 参数行：`名(类型, 必填)、名(类型)`；无 properties 时给无参提示 */
    private fun renderArgs(parameters: JSONObject?): String {
        val props = parameters?.optJSONObject("properties")
        if (props == null || props.length() == 0) return "无参（调用时传 {}）"
        val required = parameters?.optJSONArray("required")?.let { arr ->
            (0 until arr.length()).mapTo(HashSet()) { arr.optString(it) }
        } ?: emptySet()
        return props.keys().asSequence().joinToString("、") { key ->
            val prop = props.optJSONObject(key)
            val type = prop?.optString("type")?.takeUnless { it.isEmpty() } ?: "any"
            buildString {
                append(key).append('(').append(type)
                if (key in required) append(", 必填")
                append(')')
            }
        }
    }
}
