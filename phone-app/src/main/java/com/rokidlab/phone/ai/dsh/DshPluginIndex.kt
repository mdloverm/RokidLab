package com.rokidlab.phone.ai.dsh

import org.json.JSONObject

/**
 * dsh 插件索引（plugin index）的数据模型与解析器。
 *
 * 权威来源：deepseek-ai/deepseek-harness `docs/user/guide/plugin-market.md`
 * 「Index format reference」表（2026-11 核对，索引 `format: 1`）。
 *
 * 设计取舍：
 * - 只解析「数据契约层」——索引是 UTF-8 JSON，跨语言无关，这是 Lab 唯一能 100% 对齐 dsh 的部分。
 * - **不执行、不安装**：本类不下载插件代码、不跑 npm/git、不碰 agent 主循环。安装落到
 *   [com.rokidlab.phone.ai.mcp.McpRegistry] / [com.rokidlab.phone.ai.SkillRegistry] 由上层决定。
 * - 严格度对齐 dsh：违反规则时**整份索引拒绝**（dsh 也是 reject whole index），返回带 JSON path
 *   的错误，而不是静默跳过坏条目——静默跳过会让用户误以为插件市场是完整的。
 * - ⚠️ 官方示例与参考表对 `repository` 的写法**不一致**：示例给 `{url, commit, path}`，
 *   参考表给 `{url, directory?}`。这里两者都解析（[RepositoryRef.directory] 与
 *   [RepositoryRef.legacyPath]），避免把真实索引误判为损坏。
 *
 * 🚨 错误原因用异常携带 JSON path，**不用 object 级可变字段**：解析器可能被 IO 线程与 UI 线程
 * 并发调用，共享可变状态会把 A 调用的错误原因写到 B 调用的结果上（审计判据 §7）。
 */
internal object DshPluginIndex {

    /** 索引根对象。 [plugins] 保留发布者原始顺序（dsh 明确要求客户端不得重排）。 */
    data class Index(
        val format: Int,
        val title: LocalizedText,
        val description: LocalizedText?,
        val categories: Map<String, LocalizedText>,
        val labels: Map<String, LocalizedText>,
        val sortKeys: Map<String, SortKeyDef>,
        val plugins: List<Plugin>,
    )

    /** dsh 的 LocalizedText：字符串，或小写语言 id → 字符串的对象（对象必须含 `en`）。 */
    data class LocalizedText(val raw: String, val translations: Map<String, String>) {
        /** 按 zh → en → 任意值的优先级取一个可显示文本。 */
        fun display(lang: String = "zh"): String =
            translations[lang]?.takeIf { it.isNotBlank() }
                ?: translations["en"]?.takeIf { it.isNotBlank() }
                ?: raw
    }

    data class SortKeyDef(val title: LocalizedText, val order: String)

    data class Plugin(
        val name: String,
        val title: LocalizedText?,
        val description: LocalizedText?,
        val icon: String?,
        val author: String?,
        val homepage: String?,
        val repository: RepositoryRef?,
        val category: String?,
        val labels: List<String>,
        val sortValues: Map<String, Double?>,
        val versions: List<Version>,
    )

    /** `url` 必填；`directory` 是参考表写法，`legacyPath` 是官方示例里的 `path` 写法。 */
    data class RepositoryRef(
        val url: String,
        val directory: String? = null,
        val legacyPath: String? = null,
    )

    data class Version(
        val version: String,
        val publishTimestamp: Long,
        val source: Source,
        val enginesDsh: String?,
    )

    /** 安装来源：npm 包（可指定 registry）或 git 仓库（commit 必须是 40 位十六进制）。 */
    sealed interface Source {
        data class Npm(val registry: String?) : Source
        data class Git(val url: String, val commit: String, val path: String?) : Source
    }

    /** 解析结果：成功或带 JSON path 的失败（对齐 dsh 在 Manage index sources 里展示 path 的行为）。 */
    sealed interface Result {
        data class Ok(val index: Index) : Result
        data class Invalid(val jsonPath: String, val reason: String) : Result

        /** 索引 404（dsh market 同款语义）：市场清空，不是错误也不是 Invalid——UI 显示空市场。 */
        data object Empty : Result
    }

    /** 内部信号：携带出错的 JSON path，由 [parse] 统一翻译成 [Result.Invalid]。 */
    private class Bad(val path: String, val why: String) : RuntimeException("$path: $why")

    private const val MAX_INDEX_BYTES = 128L * 1024 * 1024 // dsh 文档：默认上限 128 MiB

    /** 解析索引 JSON 文本。文本超限直接拒绝（防止超大索引把 UI 线程拖死）。 */
    fun parse(text: String): Result {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_INDEX_BYTES) {
            return Result.Invalid("$", "index exceeds 128 MiB")
        }
        val root = try {
            JSONObject(text)
        } catch (t: Throwable) {
            return Result.Invalid("$", "invalid JSON: ${t.message ?: t.javaClass.simpleName}")
        }
        return try {
            Result.Ok(parseRoot(root))
        } catch (e: Bad) {
            Result.Invalid(e.path, e.why)
        }
    }

    private fun parseRoot(root: JSONObject): Index {
        val format = root.optInt("format", -1)
        if (format != 1) bad("$.format", "expected 1, got $format")

        val title = localized(root, "$.title", "title", required = true)
            ?: bad("$.title", "title is required")
        val description = localized(root, "$.description", "description", required = false)

        val meta = root.optJSONObject("metadata")
        val categories = localizedMap(meta, "$.metadata.categories", "categories")
        val labels = localizedMap(meta, "$.metadata.labels", "labels")
        val sortKeys = parseSortKeys(meta)

        val arr = root.optJSONArray("plugins") ?: bad("$.plugins", "plugins array is required")
        val plugins = ArrayList<Plugin>(arr.length())
        val seenNames = HashSet<String>()
        for (i in 0 until arr.length()) {
            val path = "$.plugins[$i]"
            val o = arr.optJSONObject(i) ?: bad(path, "plugin must be an object")
            val plugin = parsePlugin(o, path)
            if (!seenNames.add(plugin.name)) bad("$path.name", "duplicate plugin name: ${plugin.name}")
            plugins.add(plugin)
        }
        return Index(format, title, description, categories, labels, sortKeys, plugins)
    }

    private fun parsePlugin(o: JSONObject, path: String): Plugin {
        val name = o.optString("name")
        if (name.isBlank()) bad("$path.name", "name is required")

        val title = localized(o, "$path.title", "title", required = false)
        val description = localized(o, "$path.description", "description", required = false)
        val author = o.optString("author").takeIf { it.isNotBlank() }
        val homepage = o.optString("homepage").takeIf { it.isNotBlank() }
        val icon = o.optString("icon").takeIf { it.isNotBlank() }
        val repo = parseRepository(o.optJSONObject("repository"), "$path.repository")

        val meta = o.optJSONObject("metadata")
        val category = meta?.optString("category")?.takeIf { it.isNotBlank() }
        val labels = stringArrayOrEmpty(meta?.optJSONArray("labels"))
        val sortValues = HashMap<String, Double?>()
        meta?.optJSONObject("sortKeys")?.let { sk ->
            val itr = sk.keys()
            while (itr.hasNext()) {
                val k = itr.next()
                val v = sk.opt(k)
                sortValues[k] = when (v) {
                    null, JSONObject.NULL -> null
                    is Number -> v.toDouble()
                    is String -> v.toDoubleOrNull()
                    else -> null
                }
            }
        }

        val versionsArr = o.optJSONArray("versions")
        if (versionsArr == null || versionsArr.length() == 0) {
            bad("$path.versions", "versions must contain at least one version")
        }
        val versions = ArrayList<Version>(versionsArr.length())
        val seenVersions = HashSet<String>()
        for (i in 0 until versionsArr.length()) {
            val vPath = "$path.versions[$i]"
            val vObj = versionsArr.optJSONObject(i) ?: bad(vPath, "version must be an object")
            val v = parseVersion(vObj, vPath)
            if (!seenVersions.add(v.version)) bad("$vPath.version", "duplicate version: ${v.version}")
            versions.add(v)
        }
        return Plugin(name, title, description, icon, author, homepage, repo, category, labels, sortValues, versions)
    }

    private fun parseVersion(o: JSONObject, path: String): Version {
        val version = o.optString("version")
        if (version.isBlank() || !SEMVER.matches(version)) bad("$path.version", "must be exact SemVer")

        // optLong 对缺失字段返回 0；dsh 要求必填，所以用 has() 区分「显式 0」与「没写」。
        if (!o.has("publishTimestamp")) bad("$path.publishTimestamp", "is required")
        val ts = o.optLong("publishTimestamp", -1L)
        if (ts <= 0L) bad("$path.publishTimestamp", "must be positive Unix seconds")

        val src = o.optJSONObject("source") ?: bad("$path.source", "is required")
        val source = when (src.optString("type")) {
            "npm" -> Source.Npm(src.optString("registry").takeIf { it.isNotBlank() })
            "git" -> {
                val url = src.optString("url")
                val commit = src.optString("commit")
                if (url.isBlank() || !HTTPS.matches(url)) bad("$path.source.url", "must be https")
                if (!COMMIT.matches(commit)) bad("$path.source.commit", "must be 40 hex chars")
                Source.Git(url, commit, src.optString("path").takeIf { it.isNotBlank() })
            }
            else -> bad("$path.source.type", "must be npm or git")
        }
        val engines = o.optJSONObject("engines")?.optString("dsh")?.takeIf { it.isNotBlank() }
        return Version(version, ts, source, engines)
    }

    private fun parseRepository(o: JSONObject?, path: String): RepositoryRef? {
        if (o == null) return null
        val url = o.optString("url")
        if (url.isBlank()) bad("$path.url", "is required")
        return RepositoryRef(
            url = url,
            directory = o.optString("directory").takeIf { it.isNotBlank() },
            legacyPath = o.optString("path").takeIf { it.isNotBlank() },
        )
    }

    /** 解析 LocalizedText：字符串原样；对象必须含非空 `en`（dsh 规则），取显示值时按 zh 优先。 */
    private fun localized(root: JSONObject?, path: String, key: String, required: Boolean): LocalizedText? {
        if (root == null) return null
        val v = root.opt(key) ?: return null
        // 空字符串 title 等价于没有 title（2026-11-24 用户反馈「MCP 分类字看不到」：
        // 审计索引 13832 条 title 全是 ""，此前包成非空 LocalizedText，渲染处
        // `title?.display() ?: name` 兜底不触发 → 插件名渲染成空白）
        if (v is String) return v.takeIf { it.isNotBlank() }?.let { LocalizedText(it, mapOf("en" to it)) }
        if (v !is JSONObject) bad(path, "must be string or object")
        val map = HashMap<String, String>()
        val itr = v.keys()
        while (itr.hasNext()) {
            val k = itr.next()
            val s = v.optString(k)
            if (s.isNotBlank()) map[k.lowercase()] = s
        }
        val en = map["en"]
        if (en.isNullOrBlank()) {
            if (required) bad(path, "LocalizedText object must contain non-empty 'en'")
            return null
        }
        return LocalizedText(en, map)
    }

    private fun localizedMap(meta: JSONObject?, path: String, key: String): Map<String, LocalizedText> {
        val o = meta?.optJSONObject(key) ?: return emptyMap()
        val out = HashMap<String, LocalizedText>()
        val itr = o.keys()
        while (itr.hasNext()) {
            val id = itr.next()
            val def = o.optJSONObject(id) ?: bad("$path.$id", "must be an object")
            out[id] = localized(def, "$path.$id.title", "title", required = true) ?: continue
        }
        return out
    }

    private fun parseSortKeys(meta: JSONObject?): Map<String, SortKeyDef> {
        val o = meta?.optJSONObject("sortKeys") ?: return emptyMap()
        val out = HashMap<String, SortKeyDef>()
        val itr = o.keys()
        while (itr.hasNext()) {
            val id = itr.next()
            val def = o.optJSONObject(id) ?: bad("$.metadata.sortKeys.$id", "must be an object")
            val t = localized(def, "$.metadata.sortKeys.$id.title", "title", required = true) ?: continue
            val order = def.optString("order").takeIf { it == "asc" || it == "desc" }
                ?: bad("$.metadata.sortKeys.$id.order", "must be asc or desc")
            out[id] = SortKeyDef(t, order)
        }
        return out
    }

    private fun stringArrayOrEmpty(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
    }

    private fun bad(path: String, why: String): Nothing = throw Bad(path, why)

    /**
     * 推荐版本：优先最高**非预发布**，全部是预发布时才取最高预发布（对齐 dsh 的规则）。
     * ⚠️ 只做版本比较，不判 `engines.dsh` 兼容性——兼容性由 dsh 自己安装时再查；
     * 本方法仅用于 UI 展示「推荐装哪个」，不能当作兼容性承诺。
     */
    fun recommended(plugin: Plugin): Version? {
        val stable = plugin.versions.filter { !it.version.contains('-') }
        val pool = stable.ifEmpty { plugin.versions }
        // ⚠️ Triple 不实现 Comparable，不能塞进 compareBy 的 selector（Kotlin 类型坑）。
        // 逐字段显式比较：major → minor → patch → 预发布序号。
        // 🚨 预发布必须参与比较：0.2.0-rc.1 与 0.2.0-rc.3 的前三段相同，
        // 只比前三段会判定相等，maxWithOrNull 保留先出现的 rc.1（真 bug，单测抓到）。
        return pool.maxWithOrNull { a, b ->
            val va = parseSemVer(a.version)
            val vb = parseSemVer(b.version)
            val c1 = compareValues(va.first, vb.first)
            if (c1 != 0) c1 else {
                val c2 = compareValues(va.second, vb.second)
                if (c2 != 0) c2 else {
                    val c3 = compareValues(va.third, vb.third)
                    if (c3 != 0) c3 else compareValues(prereleaseRank(a.version), prereleaseRank(b.version))
                }
            }
        }
    }

    /** 轻量 SemVer 比较（major/minor/patch），够用于「选最高版本」，不实现完整 SemVer 规范。 */
    private fun parseSemVer(v: String): Triple<Int, Int, Int> {
        val core = v.substringBefore('-').substringBefore('+')
        val parts = core.split('.')
        return Triple(
            parts.getOrNull(0)?.toIntOrNull() ?: 0,
            parts.getOrNull(1)?.toIntOrNull() ?: 0,
            parts.getOrNull(2)?.toIntOrNull() ?: 0,
        )
    }

    /** 预发布序号：rc.3 > rc.1 > 稳定版；非 SemVer 形态返回 -1。仅用于同版本号的稳定排序。 */
    private fun prereleaseRank(v: String): Int {
        val pre = v.substringAfter('-', "").substringBefore('+')
        if (pre.isBlank()) return -1 // 稳定版在「全预发布」池里不会出现，这里兜底
        val num = pre.substringAfterLast('.').removePrefix("rc").removePrefix("beta").removePrefix("alpha")
        return num.toIntOrNull() ?: 0
    }

    private val SEMVER = Regex("""^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$""")
    private val HTTPS = Regex("""^https://\S+$""")
    private val COMMIT = Regex("""^[0-9a-fA-F]{40}$""")
}
