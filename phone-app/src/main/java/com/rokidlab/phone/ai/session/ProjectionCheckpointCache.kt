package com.rokidlab.phone.ai.session

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 投影 checkpoint 持久缓存（C-M7，2026-11-24）——官方 `@deepseek-ai/dsh-session-projection-cache`
 * 的机制层（packages.md:424：durable per-session checkpoint records / throttled write-behind /
 * cached listing read）。
 *
 * **如实声明**：本类只落「每会话一份 JSON、行 = (key, ver, seq, value)」的机制与
 * roundtrip 保障；官方的 throttled write-behind 未做（Lab 的 [ProjectionRegistry]
 * 尚无真实驱动方，接线属投影迁移单独立项——没有驱动方就没有写频率可言）。
 * 消费侧语义（restoreFloor 一位下锚、陈旧行拒绝服务、viewCheckpoint 零 I/O 读台阶）
 * 全部在 [ProjectionRegistry]，缓存只是把 checkpoint 从内存搬到盘上。
 *
 * 值序列化走 `JSONObject.wrap`（Map/Collection/String/Number/Boolean/null 都能包）；
 * 读侧反向展开。**不做** schema 校验——官方 stateSchema 的角色由 Definition.parseState
 * 承担（restore/viewCheckpoint 消费时校验，坏行在那里被丢弃/拒绝，缓存层只管存取）。
 */
internal class ProjectionCheckpointCache(private val dir: File) {

    /** 保存一个会话的全部 checkpoint 行（整文件覆盖写；行集来自 registry.checkpoint）。 */
    fun save(sessionId: String, rows: Map<String, ProjectionRegistry.CheckpointRow>) {
        val arr = JSONArray()
        for ((key, row) in rows) {
            arr.put(
                JSONObject()
                    .put("key", key)
                    .put("ver", row.ver)
                    .put("seq", row.seq)
                    .put("value", row.value?.let { JSONObject.wrap(it) } ?: JSONObject.NULL),
            )
        }
        val doc = JSONObject().put("v", FILE_VERSION).put("rows", arr)
        fileFor(dir, sessionId).parentFile?.mkdirs()
        fileFor(dir, sessionId).writeText(doc.toString())
    }

    /**
     * 读一个会话的 checkpoint 行；文件不存在 / 坏 JSON / 坏行 → 缺失行跳过、整文件坏 → null。
     * 与 SessionLog 同一条鲁棒性约定：缓存坏 = 少几行（restore 从 seq 0 重折），不是打不开。
     */
    fun load(sessionId: String): Map<String, ProjectionRegistry.CheckpointRow>? {
        val file = fileFor(dir, sessionId)
        if (!file.exists()) return null
        val doc = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return null
        if (doc.optInt("v") != FILE_VERSION) return null
        val arr = doc.optJSONArray("rows") ?: return null
        val out = LinkedHashMap<String, ProjectionRegistry.CheckpointRow>()
        for (i in 0 until arr.length()) {
            val row = runCatching { arr.getJSONObject(i) }.getOrNull() ?: continue
            // 键必须显式是字符串：optString 会把数字 42 强转 "42"，坏行就混进来了
            val key = row.opt("key") as? String
            if (key.isNullOrEmpty() || !row.has("ver") || !row.has("seq") || !row.has("value")) continue
            out[key] = ProjectionRegistry.CheckpointRow(
                ver = row.getInt("ver"),
                seq = row.getLong("seq"),
                value = fromJsonValue(row.get("value")),
            )
        }
        return out
    }

    /** 有缓存文件的会话 id（官方 cached listing 的机制面；读列不含行内容）。 */
    fun cachedSessionIds(): List<String> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }
            ?.mapNotNull { it.name.removeSuffix(SUFFIX).takeIf(String::isNotEmpty) }
            ?.sorted()
            ?: emptyList()

    private fun fromJsonValue(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { fromJsonValue(v.opt(it)) }
        is JSONArray -> (0 until v.length()).map { fromJsonValue(v.opt(it)) }
        else -> v
    }

    companion object {
        const val FILE_VERSION = 1
        const val DIR_NAME = "projection_cache"
        private const val SUFFIX = ".projcache.json"

        /** 缓存文件所在目录（相对会话存储根） */
        fun dirFor(root: File): File = File(root, DIR_NAME)

        fun fileFor(dir: File, sessionId: String): File = File(dir, "$sessionId$SUFFIX")
    }
}
