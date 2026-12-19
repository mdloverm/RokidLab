package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 能力资产·版本快照与回滚（度量底座的一半，2026-12-18）。
 *
 * ## 它解决什么
 * 自动进化要"敢改",前提是**改坏了能退回去**。本文件给每类能力资产（技能正文 / 自动工具
 * 定义 / 提示词追加段）提供统一的 key → 版本链：每次改动前留一份旧快照，改坏了回滚到上一版。
 *
 * ## 为什么是通用 key→文本，而不是给三类资产各写一套
 * 三类资产的载体不同（技能是磁盘 SKILL.md、自动工具是 auto_tools.json、提示词段是 prefs），
 * 但"留旧版 / 回滚 / 限版本数"的纪律完全一样。**同一份约束只写一份**（对齐 AtomicFileWrite 的
 * 全仓唯一原则）。本层只存文本快照，不解析、不改写资产本身——资产格式零改动 ⇒ 不触发任何
 * 缓存失效或五处同步（D45.5）。
 *
 * ## 回滚分工（对齐 writeTextFileWithBackup 的成熟判据）
 * 本层负责**留后路**（改前必有旧版快照）；"该不该回滚"由 [CapabilityEvaluator] 的对照门禁决定，
 * 由调用方显式调用 [rollback]。不做"写入失败自动回滚"——失败写根本不会晋级（见 evaluator）。
 *
 * ## 落盘纪律
 * 单文件 `capability_versions.json`，原子写（writeTextFileAtomically），每 key 最多 [MAX_VERSIONS]
 * 版，超出淘汰最旧。资产总量有界（技能 50 + 工具 20 + 提示词段若干），全量读写可接受。
 */
internal object AssetVersionStore {
    private const val TAG = "AssetVersionStore"
    private const val FILE_NAME = "capability_versions.json"
    /** 每个资产保留几版（含当前）。够回滚几次即可，不做无限增长的资源炸弹。 */
    const val MAX_VERSIONS = 5

    /** 一条版本记录 */
    data class Version(
        val v: Int,
        val ts: Long,
        val note: String,
        val content: String,
    )

    /** 某资产的完整版本链 */
    data class Chain(
        val versions: List<Version>, // 旧 → 新
        val current: Int,            // 当前版本号（= versions 最后一个的 v）
    ) {
        val currentContent: String? get() = versions.lastOrNull { it.v == current }?.content
    }

    private fun file(ctx: Context): File = File(ctx.applicationContext.filesDir, FILE_NAME)

    /** 读全量。损坏/缺失按空链处理（对齐 AgentTaskStore 的容错纪律）。 */
    private fun load(ctx: Context): MutableMap<String, Chain> {
        val f = file(ctx)
        if (!f.isFile) return LinkedHashMap()
        return runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val out = LinkedHashMap<String, Chain>()
            root.keys().forEach { key ->
                val o = root.optJSONObject(key) ?: return@forEach
                val arr = o.optJSONArray("versions") ?: return@forEach
                val versions = (0 until arr.length()).mapNotNull { i ->
                    val v = arr.optJSONObject(i) ?: return@mapNotNull null
                    Version(
                        v = v.optInt("v"),
                        ts = v.optLong("ts"),
                        note = v.optString("note"),
                        content = v.optString("content"),
                    )
                }.sortedBy { it.v }
                if (versions.isEmpty()) return@forEach
                val cur = versions.maxOf { it.v }
                out[key] = Chain(versions, o.optInt("current", cur))
            }
            out
        }.getOrElse { e ->
            Log.w(TAG, "load failed, treating as empty: ${e.message}")
            LinkedHashMap()
        }
    }

    private fun write(ctx: Context, all: Map<String, Chain>): Boolean = runCatching {
        val root = JSONObject()
        all.forEach { (key, chain) ->
            val o = JSONObject()
            o.put("current", chain.current)
            val arr = org.json.JSONArray()
            chain.versions.forEach { ver ->
                arr.put(JSONObject().apply {
                    put("v", ver.v)
                    put("ts", ver.ts)
                    put("note", ver.note)
                    put("content", ver.content)
                })
            }
            o.put("versions", arr)
            root.put(key, o)
        }
        writeTextFileAtomically(file(ctx), root.toString())
        true
    }.getOrElse { e ->
        Log.w(TAG, "write failed: ${e.message}")
        false
    }

    /** 删除某资产的全部版本记录（面板清空提示词/删除资产时用）；返回是否存在过 */
    fun remove(ctx: Context, key: String): Boolean {
        val k = sanitize(key)
        val all = load(ctx)
        if (all.remove(k) == null) return false
        return write(ctx, all)
    }

    /** 当前版本内容；没有快照返回 null（= 该资产从未登记基线） */
    fun current(ctx: Context, key: String): String? = load(ctx)[sanitize(key)]?.currentContent

    /** 读某资产的版本链（供 UI/日志）；无记录返回 null */
    fun chain(ctx: Context, key: String): Chain? = load(ctx)[sanitize(key)]

    /** 所有已登记资产的 key（已安全化；供可观测面板遍历，注意用同一 sanitize 规则反查） */
    fun keys(ctx: Context): Set<String> = load(ctx).keys.toSet()

    /**
     * 登记一次改动：把 [newContent] 作为新版本追加，返回新版本号；失败返回 null。
     * 首次登记时 [newContent] 成为 v1 基线——**前两期的现有资产正是这样被封存为 v1 的**，
     * 不需要重建、不需要改动资产本身。
     */
    fun commit(ctx: Context, key: String, newContent: String, note: String = ""): Int? {
        val k = sanitize(key)
        val all = load(ctx)
        val prev = all[k]
        val nextV = (prev?.versions?.maxOfOrNull { it.v } ?: 0) + 1
        val versions = trimVersions(
            prev?.versions.orEmpty() + Version(nextV, System.currentTimeMillis(), note, newContent)
        )
        all[k] = Chain(versions, nextV)
        return if (write(ctx, all)) nextV else null
    }

    /**
     * 回滚到指定版本（把该版内容追加成一个新版本并设为当前，不删历史——
     * 这样"回滚"本身也可被再次回滚，且历史可追溯）。成功返回新版本号。
     */
    fun rollback(ctx: Context, key: String, toVersion: Int): String? {
        val k = sanitize(key)
        val all = load(ctx)
        val chain = all[k] ?: return null
        val target = chain.versions.firstOrNull { it.v == toVersion } ?: return null
        return commit(ctx, key, target.content, "rollback→v$toVersion")?.let { target.content }
    }

    /** 回滚到上一版（便捷方法），返回回滚后的内容；没有上一版返回 null */
    fun rollbackOne(ctx: Context, key: String): String? {
        val chain = chain(ctx, key) ?: return null
        if (chain.versions.size < 2) return null
        val prev = chain.versions[chain.versions.size - 2].v
        return rollback(ctx, key, prev)
    }

    /** 版本链裁剪（纯函数，可单测）：只留最新 [MAX_VERSIONS] 版，防无限增长 */
    internal fun trimVersions(versions: List<Version>): List<Version> =
        versions.sortedBy { it.v }.takeLast(MAX_VERSIONS)

    /** key 做文件名/JSON key 安全化：只保留安全字符，避免异常 key 污染结构 */
    internal fun sanitize(key: String): String =
        key.trim().take(128).map { c ->
            if (c.isLetterOrDigit() || c in "-_.@→") c else '_'
        }.joinToString("")
}
