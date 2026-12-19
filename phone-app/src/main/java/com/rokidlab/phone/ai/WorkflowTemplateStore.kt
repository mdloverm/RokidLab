package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 能力进化 P1：**工作流模板**（成功做法 → 可复用步骤 DAG → 下次直接套用）。
 *
 * ## 它补的是什么缺口
 * Lab 的 `AgentPlan.PlanStep` 本来就有 `dependsOn` 依赖 DAG，但 [AgentTaskStore] 是**按会话隔离**
 * 的 checkpoint（TTL 24h，类注释明写"不是可复用工作流模板"）——花了几轮跑通的多步套路，
 * 做完就散了，下次还要从零规划。本文件把它固化成**带名字的模板**，下次一条
 * `apply_workflow_template(name)` 直接铺成当前任务计划（走 update_plan 同一条落盘链）。
 *
 * ## 为什么不做 ADAS 式"拓扑搜索"
 * 那需要并发引擎（N 种拓扑并行试跑择优），而 Lab 的手机端架构 SubagentSlots 封顶 2、
 * 同步嵌套。所以这里只做**"固化已成功的那一条"**，不做搜索——风险可控，复用一期的提炼/门控/版本链。
 *
 * ## 纪律
 * - 存储：单独文件 `workflow_templates.json`，原子写（writeTextFileAtomically）。
 * - 容量：[MAX_TEMPLATES] 条上限，超出淘汰最久没被套用的（再看创建时间）——与
 *   [CapabilityPruner] 的"看多久没用"口径一致。
 * - 模板正文只是**步骤标题 + 依赖下标**，不含任何外部正文；提炼入口走
 *   [CapabilityDistiller] 的统一管线（骨架取材 + 三道门）。
 */
internal object WorkflowTemplateStore {
    private const val TAG = "WorkflowTemplateStore"
    private const val FILE_NAME = "workflow_templates.json"

    /** 上限：模板多了会像垃圾记忆一样稀释选型（模型要读清单） */
    const val MAX_TEMPLATES = 12
    const val MIN_STEPS = 2
    const val MAX_STEPS = 8
    /** 步骤标题长度上限（防把整段外部正文塞进标题） */
    const val MAX_TITLE_CHARS = 80

    /** 伪工具名（在 PseudoTools / AiTurnPreparation / 执行分派处登记） */
    const val TOOL_APPLY = "apply_workflow_template"

    /** 一个步骤：标题 + 依赖的其它步骤下标（0-based，只允许指向更早的步骤） */
    data class Step(val title: String, val dependsOn: List<Int> = emptyList())

    /** 一条工作流模板 */
    data class Template(
        val name: String,
        val description: String,
        val steps: List<Step>,
        val createdAt: Long,
        val hits: Int = 0,
        val lastHitAt: Long = 0,
    )

    /** 伪工具 schema（编译期常量，三处消费路径均只读） */
    val schema: JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", TOOL_APPLY)
            put(
                "description",
                "套用之前沉淀下来的**工作流模板**：把成功跑通的步骤顺序与依赖直接铺成当前任务计划" +
                    "（与 update_plan 同一条落盘链，进度照常显示），省去重新规划。" +
                    "name 传模板名就套用；name 留空则列出当前可用的全部模板。",
            )
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("name", JSONObject().apply {
                        put("type", "string")
                        put("description", "要套用的模板名；留空则列出全部可用模板")
                    })
                })
                put("required", JSONArray())
            })
        })
    }

    private val lock = Any()

    private fun file(ctx: Context): File = File(ctx.applicationContext.filesDir, FILE_NAME)

    /** 全部模板（最近用过的在前） */
    fun list(context: Context): List<Template> = synchronized(lock) {
        load(context).sortedByDescending { maxOf(it.lastHitAt, it.createdAt) }
    }

    fun names(context: Context): Set<String> = synchronized(lock) { load(context).map { it.name }.toSet() }

    fun find(context: Context, name: String): Template? = synchronized(lock) {
        load(context).firstOrNull { it.name == name.trim() }
    }

    /**
     * 写入一条模板（同名覆盖）。超出 [MAX_TEMPLATES] 时淘汰"最久没被套用"的那条
     * （lastHitAt 相同则看 createdAt 更早的）——先淘汰、再写入，保证新模板不被误删。
     */
    fun put(context: Context, t: Template): Boolean = synchronized(lock) {
        val items = load(context).toMutableList()
        items.removeAll { it.name == t.name }
        while (items.size >= MAX_TEMPLATES) {
            val victim = items.minWithOrNull(
                compareBy<Template> { it.lastHitAt }.thenBy { it.createdAt }
            ) ?: break
            items.remove(victim)
        }
        items.add(t)
        write(context, items)
    }

    /** 删除一条模板（面板手动删除用）；返回是否确实删掉了 */
    fun remove(context: Context, name: String): Boolean = synchronized(lock) {
        val items = load(context).toMutableList()
        val removed = items.removeAll { it.name == name.trim() }
        if (!removed) return false
        write(context, items)
    }

    /** 记一次套用（用于淘汰排序与"哪些模板真的有用"） */
    fun recordHit(context: Context, name: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val items = load(context).toMutableList()
            val idx = items.indexOfFirst { it.name == name }
            if (idx < 0) return
            items[idx] = items[idx].copy(hits = items[idx].hits + 1, lastHitAt = nowMs)
            write(context, items)
        }
    }

    /**
     * 把步骤 DAG 编成 update_plan 的参数字符串（纯函数，可单测）。
     * 全部落成 `pending`；`depends_on` 仅保留指向更早步骤的下标（与 [AgentPlan.parseSteps] 同口径）。
     */
    internal fun buildPlanArguments(steps: List<Step>): String {
        val arr = JSONArray()
        steps.forEachIndexed { i, s ->
            val deps = s.dependsOn.filter { it in 0 until i }.distinct()
            arr.put(JSONObject().apply {
                put("title", s.title.trim())
                put("status", "pending")
                if (deps.isNotEmpty()) {
                    put("depends_on", JSONArray().apply { deps.forEach { put(it) } })
                }
            })
        }
        return JSONObject().put("steps", arr).toString()
    }

    /** 渲染成给模型/用户看的清单文本（纯函数） */
    internal fun render(t: Template): String = buildString {
        append(t.description.ifBlank { t.name })
        t.steps.forEachIndexed { i, s ->
            append("\n").append(i + 1).append(". ").append(s.title)
            if (s.dependsOn.isNotEmpty()) {
                append("（依赖第 ").append(s.dependsOn.joinToString("、") { (it + 1).toString() }).append(" 步）")
            }
        }
    }

    /**
     * 渲染「工作流模板清单」注入文本（纯函数，可单测）：只有名字 + 一句话用途 + 步数，
     * 不塞步骤正文（步骤靠 apply_workflow_template 套用时才铺开，与技能清单的"渐进披露"同口径）。
     * 无模板返回 null（调用方不注入，省 token）。
     */
    internal fun renderPromptList(templates: List<Template>): String? {
        if (templates.isEmpty()) return null
        return buildString {
            append("以下是已经沉淀下来的工作流模板清单（多步任务成功跑通后固化而成）。")
            append("当用户请求命中某模板的 description 场景时，先调用 apply_workflow_template(name=\"模板名\")")
            append("把步骤铺成当前任务计划，再按步骤推进；模板不能替代工具，只是任务步骤骨架：\n")
            templates.forEach { t ->
                append("- ").append(t.name).append(": ").append(t.description.take(120))
                append("（").append(t.steps.size).append(" 步）\n")
            }
        }.trimEnd()
    }

    /** 注入上下文的模板清单（无模板返回 null）；由 AiTurnPreparation 在非本地轮注入尾消息 */
    fun promptContext(context: Context): String? = renderPromptList(list(context))

    /**
     * 从版本快照（[buildPlanArguments] 产出的 JSON）还原步骤列表（纯函数，可单测）——
     * P3 自动回滚把模板退回上一版时用。非法/空快照返回 null。
     * 快照只有步骤（标题 + 依赖），不含 description/hits：回滚只退步骤，其余保留现值。
     */
    internal fun parseStepsFromSnapshot(snapshot: String): List<Step>? = runCatching {
        val arr = JSONObject(snapshot).optJSONArray("steps") ?: return null
        val steps = mutableListOf<Step>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim()
            if (title.isEmpty()) continue
            val deps = mutableListOf<Int>()
            // buildPlanArguments 写的是 depends_on，兼容旧字段 dependsOn
            (o.optJSONArray("depends_on") ?: o.optJSONArray("dependsOn"))?.let { da ->
                for (k in 0 until da.length()) {
                    val v = da.optInt(k, -1)
                    if (v in 0 until steps.size) deps.add(v)
                }
            }
            steps.add(Step(title, deps))
        }
        if (steps.isEmpty()) null else steps
    }.getOrNull()

    /**
     * 执行伪工具：name 为空 → 列模板；否则把模板步骤铺成当前任务计划并写进 [AgentTaskStore]。
     * 返回给模型的文本（成功/未找到都走返回值，与 SkillRegistry 同约定）。
     */
    fun execute(context: Context, arguments: String, sessionId: String): String {
        val ctx = context.applicationContext
        val args = runCatching { JSONObject(arguments) }.getOrDefault(JSONObject())
        val name = args.optString("name").trim()
        if (name.isEmpty()) {
            val all = list(ctx)
            if (all.isEmpty()) {
                return "还没有沉淀下来的工作流模板。多步任务稳定做成后可用 forge_capability(kind=workflow) 固化。"
            }
            return "可用工作流模板：\n" + all.joinToString("\n") { "- ${it.name}：${it.description}" }
        }
        val t = find(ctx, name)
            ?: return "未找到工作流模板「$name」。可用：" + names(ctx).joinToString("、").ifBlank { "（暂无）" }
        if (sessionId.isBlank()) {
            return "当前会话不可用，未能写入计划。模板内容：\n" + render(t)
        }
        val planArgs = buildPlanArguments(t.steps)
        // 与 update_plan 同一条落盘链：计划进 AgentTaskStore、进过程卡片（onTrace 传 null：
        // 本工具自身的那一拍由主循环的 TOOL 步骤承载，这里不重复发 plan 事件）
        runCatching {
            com.rokidlab.phone.domain.emitPlanUpdate(ctx, planArgs, goal = t.name, onTrace = null, sessionId = sessionId)
        }.onFailure { Log.w(TAG, "recordPlan failed: ${it.message}") }
        recordHit(ctx, t.name)
        return "已按工作流模板「${t.name}」建立任务计划：\n" + render(t) +
            "\n\n接下来按步骤推进，每完成一步用 update_plan 更新状态。"
    }

    // ---------- 落盘 ----------

    private fun load(context: Context): List<Template> {
        val f = file(context)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val steps = mutableListOf<Step>()
                o.optJSONArray("steps")?.let { sa ->
                    for (j in 0 until sa.length()) {
                        val so = sa.optJSONObject(j) ?: continue
                        val title = so.optString("title").trim()
                        if (title.isEmpty()) continue
                        val deps = mutableListOf<Int>()
                        so.optJSONArray("dependsOn")?.let { da ->
                            for (k in 0 until da.length()) {
                                val v = da.optInt(k, -1)
                                if (v in 0 until steps.size) deps.add(v)
                            }
                        }
                        steps.add(Step(title, deps))
                    }
                }
                if (steps.isEmpty()) return@mapNotNull null
                Template(
                    name = o.optString("name").trim(),
                    description = o.optString("description").trim(),
                    steps = steps,
                    createdAt = o.optLong("createdAt"),
                    hits = o.optInt("hits"),
                    lastHitAt = o.optLong("lastHitAt"),
                )
            }.filter { it.name.isNotEmpty() }
        }.getOrElse { e ->
            Log.w(TAG, "load failed, treating as empty: ${e.message}")
            emptyList()
        }
    }

    private fun write(context: Context, items: List<Template>): Boolean = runCatching {
        val arr = JSONArray()
        items.forEach { t ->
            arr.put(JSONObject().apply {
                put("name", t.name)
                put("description", t.description)
                put("createdAt", t.createdAt)
                put("hits", t.hits)
                put("lastHitAt", t.lastHitAt)
                put("steps", JSONArray().apply {
                    t.steps.forEach { s ->
                        put(JSONObject().apply {
                            put("title", s.title)
                            if (s.dependsOn.isNotEmpty()) {
                                put("dependsOn", JSONArray().apply { s.dependsOn.forEach { put(it) } })
                            }
                        })
                    }
                })
            })
        }
        writeTextFileAtomically(file(context), arr.toString())
        true
    }.getOrElse { e ->
        Log.w(TAG, "write failed: ${e.message}")
        false
    }
}
