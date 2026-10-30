package com.rokidlab.phone.glasses

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * HUD 部件库（2026-10-30 v3，docs/hud-dsl-framework.md 决策 1：部件积累 = 用户积累机制）。
 *
 * 出厂种子为空——部件从对话中生长：agent 在设计中发现值得复用的组合 → glass_hud
 * action=part_save 抽取为带参部件（元素字段可写 "p.名字|缺省"，与宏参数机制完全通用）
 * → 后续场景以 {"type":"use","use":"part:名字","p":{...}} 引用。
 *
 * 存储：`filesDir/hud_parts/<name>.json`：
 *   {"v":1,"name":"名字","elements":[元素...],"createdAt":毫秒}
 *
 * 下发语义：**手机端展开、眼镜端零感知**——scene 下发/预览/入库前经
 * [HudDsl.materializeParts] 把 part: 引用内联为 "__part_" 宏，主题 DSL 天然自包含
 * （.hudtheme 包无需新增部件条目，决策 1 的「打包携带/导入回灌」由自包含物化替代）。
 *
 * 线程模型：与 HudThemeStore 同款——全部 IO 在调用方 worker 线程执行（glass_hud 工具
 * 串行执行），本类不加锁。
 */
internal object HudParts {
    private const val FORMAT_V = 1

    data class Part(val name: String, val elements: JSONArray, val createdAt: Long)

    private fun root(context: Context): File = File(context.filesDir, "hud_parts").apply { mkdirs() }

    private fun file(context: Context, name: String): File = File(root(context), "$name.json")

    /** 保存/覆盖部件（同名覆盖）；落库前经 [HudDsl.validatePart] 校验（消息面向模型） */
    fun save(context: Context, name: String, elements: JSONArray): Part {
        val trimmed = name.trim()
        HudDsl.validatePart(trimmed, elements) // 不合法直接抛（message 回给模型自我修正）
        val now = System.currentTimeMillis()
        val createdAt = runCatching { load(context, trimmed)?.createdAt }.getOrNull() ?: now
        val p = Part(trimmed, elements, createdAt)
        file(context, trimmed).writeText(
            JSONObject()
                .put("v", FORMAT_V)
                .put("name", p.name)
                .put("elements", p.elements)
                .put("createdAt", p.createdAt)
                .toString(),
        )
        return p
    }

    fun delete(context: Context, name: String): Boolean = file(context, name.trim()).delete()

    fun load(context: Context, name: String): Part? {
        val f = file(context, name.trim())
        if (!f.isFile) return null
        return runCatching {
            val o = JSONObject(f.readText())
            Part(o.getString("name"), o.getJSONArray("elements"), o.optLong("createdAt"))
        }.getOrNull()
    }

    fun list(context: Context): List<Part> =
        root(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.mapNotNull { f ->
                runCatching {
                    val o = JSONObject(f.readText())
                    Part(o.getString("name"), o.getJSONArray("elements"), o.optLong("createdAt"))
                }.getOrNull()
            }
            ?.sortedBy { it.name }
            ?: emptyList()

    /** 全量快照（解析/物化用）：part 名 → 元素数组。坏文件跳过（不拦主流程）。 */
    fun loadAll(context: Context): Map<String, JSONArray> =
        list(context).associate { it.name to it.elements }
}
