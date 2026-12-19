package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 自动工具库：AI 从成功轨迹里提炼出的**可执行脚本工具**，运行时注册进 [ToolRegistry]。
 *
 * ## 与 ScriptStore 的分工（别混）
 * - [ScriptStore] 存的是**模型手动 `save_script` 存下**的脚本，走 `run_script` 按名字跑。
 * - 本库存的是**框架自动提炼、自动升格成具名工具**的产物，带动态 schema，模型像调原生工具
 *   一样直接调（工具名带 [ToolRegistry.AUTO_TOOL_PREFIX] 前缀以区分来源）。
 *
 * 两者执行面相同（都在 proot 容器里跑），但生命周期不同：本库是自我进化的产物，必须自带
 * 容量边界与命中统计——[MAX_AUTO_TOOLS] 上限、最旧淘汰、记录调用次数供将来做"低价值淘汰"。
 *
 * ## 为什么单独一个 JSON 文件
 * 与 [ScriptStore] 同理由：内容存宿主侧（读写不依赖容器装没装），原子写防半截 JSON。
 */
internal object AutoToolStore {
    private const val TAG = "AutoToolStore"
    private const val FILE_NAME = "auto_tools.json"

    /** 自动工具上限：比脚本更保守（每注册一个就多一份 schema 吃每轮 token） */
    private const val MAX_AUTO_TOOLS = 20

    /** 一条已注册的自动工具 */
    data class AutoTool(
        val name: String,           // 带前缀的 wire 名（auto__xxx）
        val description: String,
        val language: String,
        val content: String,        // 脚本正文
        val params: List<String>,   // 参数名
        val createdAt: Long,
        var hits: Int = 0,          // 被调次数（价值淘汰用）
        var lastHitAt: Long = 0L,   // 最近一次命中（价值淘汰看"多久没用"而非"创建多久"，兼容老数据 0=没记过）
    )

    private val lock = Any()

    private fun file(ctx: Context): File = File(ctx.applicationContext.filesDir, FILE_NAME)

    /** 全部工具（按注册时间倒序） */
    fun list(context: Context): List<AutoTool> = load(context).sortedByDescending { it.createdAt }

    fun find(context: Context, wireName: String): AutoTool? =
        load(context).firstOrNull { it.name == wireName }

    fun names(context: Context): Set<String> = load(context).map { it.name }.toSet()

    /**
     * 注册（同名覆盖）。返回是否成功——校验在 [CapabilityGate] 已做，这里只负责落盘与容量。
     */
    fun put(context: Context, tool: AutoTool): Boolean = synchronized(lock) {
        val items = load(context).toMutableList()
        val idx = items.indexOfFirst { it.name == tool.name }
        if (idx >= 0) items[idx] = tool else items.add(tool)
        while (items.size > MAX_AUTO_TOOLS) {
            val oldest = items.minByOrNull { it.createdAt } ?: break
            items.remove(oldest)
        }
        write(context, items)
    }

    /** 命中 +1（调用时记；失败也记，统计用） */
    fun recordHit(context: Context, wireName: String) = synchronized(lock) {
        val items = load(context).toMutableList()
        val idx = items.indexOfFirst { it.name == wireName }
        if (idx >= 0) {
            items[idx] = items[idx].copy(hits = items[idx].hits + 1, lastHitAt = System.currentTimeMillis())
            write(context, items)
        }
    }

    fun delete(context: Context, wireName: String): Boolean = synchronized(lock) {
        val items = load(context).toMutableList()
        val before = items.size
        items.removeAll { it.name == wireName }
        if (items.size == before) false else write(context, items)
    }

    // ──────────────────────────────────────────────
    //  版本快照（P3 自动回滚用：把一条工具编成 JSON / 从 JSON 还原。纯函数，可单测）
    // ──────────────────────────────────────────────

    internal fun toSnapshot(t: AutoTool): String = JSONObject().apply {
        put("name", t.name)
        put("description", t.description)
        put("language", t.language)
        put("content", t.content)
        put("createdAt", t.createdAt)
        put("hits", t.hits)
        put("lastHitAt", t.lastHitAt)
        put("params", JSONArray().apply { t.params.forEach { put(it) } })
    }.toString()

    internal fun fromSnapshot(json: String): AutoTool? = runCatching {
        val o = JSONObject(json)
        val n = o.optString("name").trim()
        if (n.isEmpty()) return null
        val params = mutableListOf<String>()
        o.optJSONArray("params")?.let { pa ->
            for (j in 0 until pa.length()) {
                val p = pa.optString(j).trim()
                if (p.isNotEmpty()) params.add(p)
            }
        }
        AutoTool(
            name = n,
            description = o.optString("description"),
            language = o.optString("language").ifBlank { ScriptStore.LANG_BASH },
            content = o.optString("content"),
            params = params,
            createdAt = o.optLong("createdAt"),
            hits = o.optInt("hits"),
            lastHitAt = o.optLong("lastHitAt"),
        )
    }.getOrNull()

    // ──────────────────────────────────────────────
    //  读写
    // ──────────────────────────────────────────────

    private fun load(context: Context): List<AutoTool> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val n = o.optString("name").trim()
                if (n.isEmpty()) return@mapNotNull null
                val params = mutableListOf<String>()
                o.optJSONArray("params")?.let { pa ->
                    for (j in 0 until pa.length()) {
                        val p = pa.optString(j).trim()
                        if (p.isNotEmpty()) params.add(p)
                    }
                }
                AutoTool(
                    name = n,
                    description = o.optString("description"),
                    language = o.optString("language").ifBlank { ScriptStore.LANG_BASH },
                    content = o.optString("content"),
                    params = params,
                    createdAt = o.optLong("createdAt"),
                    hits = o.optInt("hits"),
                    lastHitAt = o.optLong("lastHitAt"),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "load failed (treated as empty): ${e.message}")
            emptyList()
        }
    }

    private fun write(context: Context, items: List<AutoTool>): Boolean {
        val arr = JSONArray()
        items.forEach { t ->
            arr.put(JSONObject(toSnapshot(t)))
        }
        return try {
            writeTextFileAtomically(file(context), arr.toString())
            true
        } catch (e: Exception) {
            Log.w(TAG, "write failed: ${e.message}")
            false
        }
    }
}
