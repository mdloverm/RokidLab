package com.rokidlab.phone.ai.dsh

import org.json.JSONArray
import org.json.JSONObject

/**
 * L0 清单翻译（2026-12-16）：把插件包 `package.json` 读成**结构化事实**，取代按名字/描述猜。
 *
 * ## 为什么需要它
 * dsh 索引没有「插件类型」字段，[PluginClassifier.fromIndex] 只能按包名/描述猜，置信度封顶
 * MEDIUM 且会误判（描述里写 "supports dark theme" 就被当主题包）。而 `package.json` 是作者
 * 亲手写的声明式清单——npm 源插件经 [DshPluginMetaCache] 已把 `/latest` 的 manifest 原文
 * 缓存下来（`Meta.packageJson`），读真字段就能拿到证据：
 *
 * - `dsh.bundle.patch` —— cordis 挂载层（cordis 插件都有）；
 * - `dsh.client: {platform, inject}` —— **客户端半**声明的平台与要注入的宿主模块
 *   （实测 `dsh-better-sidebar` 注入 `@deepseek-ai/dsh-client-ui-sidebar-right`）；
 * - `exports['./client']` —— 客户端入口（`string` 或 `{types, default}` 两种写法都见过）；
 * - `dsh.capabilities` —— 能力声明（走 [DshCapabilities.parseFromPackageJson]，同一份解析）；
 * - `dsh.compatibility.dshReleases` / `engines.dsh` —— 兼容矩阵；
 * - `peerDependencies` / `dependencies` —— 宿主提供的 `@deepseek-ai/` 系模块（Lab 无 cordis 内核，
 *   这些模块不会被解析；`@modelcontextprotocol/sdk` 则是「这是 MCP server」的硬证据）；
 * - `keywords` / `bin` / `files` —— 作者声明的用途、可执行入口与随包文件。
 *
 * ## 边界
 * 本类只做**字段读取**（零执行、纯 JVM 可测）。「这些事实怎么定性」归
 * [PluginClassifier.fromFacts]；「支持/不支持」归 [DshPluginCenterSupport.supportOf]。
 * 不读 `cordis.patch.yml` 与 `client.js`——它们不在 npm `/latest` 清单里（下载 tarball 才有，
 * 见 [PluginClassifier.fromManifest] 的 patchText/clientText 分支）。
 */
internal object DshManifest {

    /**
     * 一份 `package.json` 的结构化事实。字段全部为**归一化后的值**（大小写/形状差异在解析时抹平），
     * 消费方不再碰 org.json。
     */
    data class Facts(
        val name: String?,
        val description: String?,
        val keywords: List<String>,
        val main: String?,
        /** 归一化后的 exports：子路径 → 目标路径（`{types, default}` 取 `default`/`import`/首个字符串）。 */
        val exports: Map<String, String>,
        /** `dsh.bundle.patch` 是否声明（路径或内联对象都算）。 */
        val bundlePatch: Boolean,
        /** `dsh.client` 字段是否存在（有它即客户端半在清单里声明过）。 */
        val clientDeclared: Boolean,
        /** `dsh.client.platform`（小写；空表 = 未声明）。 */
        val clientPlatforms: List<String>,
        /** `dsh.client.inject`：客户端半要求宿主注入的模块名（原样保留 `@scope/name`）。 */
        val clientInject: List<String>,
        /** `dsh.capabilities`（同 [DshCapabilities.parseFromPackageJson]）。 */
        val capabilities: List<String>,
        /** `dsh.compatibility.dshReleases` 的键（逐版本兼容矩阵；空表 = 未声明）。 */
        val dshReleases: List<String>,
        /** `engines.dsh`（范围串；空 = 未声明）。 */
        val enginesDsh: String?,
        /** `bin` 的名字列表（`"bin": "./cli.js"` 时按 npm 语义取包名）。 */
        val binNames: List<String>,
        val dependencies: List<String>,
        val peerDependencies: List<String>,
        /** `files` 随包文件清单（小写化）。 */
        val files: List<String>,
    ) {
        /** 宿主提供的模块：`@deepseek-ai/` 系与 `dsh-` 系（不含本包自己）。 */
        val hostModules: List<String>
            get() = (peerDependencies + dependencies)
                .filter { it != name && (it.startsWith("@deepseek-ai/") || it.startsWith("dsh-")) }
                .distinct()

        /** 宿主半入口：`main` / `exports['.']` / cordis patch 三者任一。 */
        val hasHostEntry: Boolean
            get() = !main.isNullOrBlank() || exports.containsKey(".") || bundlePatch

        /** 客户端半入口：`exports['./client']` 或 `dsh.client` 声明。 */
        val hasClientEntry: Boolean
            get() = exports.containsKey("./client") || clientDeclared

        /** 是否声明 Web 客户端（未写 platform 时按 web 处理——dsh 客户端默认跑在 web 宿主）。 */
        val isWebClient: Boolean
            get() = clientPlatforms.isEmpty() || clientPlatforms.contains("web")

        /** 清单里随包声明了 SKILL.md（技能包的硬证据，区别于「技能管理器」的关键词）。 */
        val skillFileDeclared: Boolean
            get() = files.any { it.endsWith("skill.md") } ||
                exports.values.any { it.endsWith("skill.md") } ||
                exports.keys.any { it == "./skill" || it == "./skills" }

        /** 是否依赖 MCP 官方 SDK（MCP server 的硬证据）。 */
        val usesMcpSdk: Boolean
            get() = (dependencies + peerDependencies).any {
                it == "@modelcontextprotocol/sdk" || it.startsWith("@modelcontextprotocol/")
            }
    }

    /** 解析失败（非法 JSON / 非对象）返回 null——调用方按「无清单」处理，不当成「无信号」。 */
    fun parse(packageJson: String?): Facts? {
        if (packageJson.isNullOrBlank()) return null
        val root = try {
            JSONObject(packageJson)
        } catch (t: Throwable) {
            return null
        }
        val name = root.optString("name").takeIf { it.isNotBlank() }
        val dsh = root.optJSONObject("dsh")
        val client = dsh?.optJSONObject("client")
        val clientDeclared = dsh != null && (dsh.has("client") || dsh.optBoolean("client", false))
        val engines = root.optJSONObject("engines")
        return Facts(
            name = name,
            description = root.optString("description").takeIf { it.isNotBlank() },
            keywords = stringList(root.opt("keywords")),
            main = root.optString("main").takeIf { it.isNotBlank() },
            exports = flattenExports(root.opt("exports")),
            bundlePatch = dsh?.optJSONObject("bundle")?.let { it.has("patch") && !it.isNull("patch") } == true,
            clientDeclared = clientDeclared,
            clientPlatforms = stringList(client?.opt("platform")).map { it.lowercase() },
            clientInject = stringList(client?.opt("inject")),
            capabilities = DshCapabilities.parseFromPackageJson(packageJson),
            dshReleases = releaseKeys(dsh?.optJSONObject("compatibility")?.opt("dshReleases")),
            enginesDsh = engines?.optString("dsh")?.takeIf { it.isNotBlank() },
            binNames = binNames(root.opt("bin"), name),
            dependencies = keyList(root.optJSONObject("dependencies")),
            peerDependencies = keyList(root.optJSONObject("peerDependencies")),
            files = stringList(root.opt("files")).map { it.lowercase() },
        )
    }

    // ── 形状归一化（真实包两种写法都出现过，见 KDoc） ─────────────────────

    /** 数组、单字符串、对象三种形态都收成字符串列表（非字符串元素跳过，不做强转）。 */
    private fun stringList(v: Any?): List<String> = when (v) {
        is JSONArray -> (0 until v.length()).mapNotNull { i ->
            (v.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        }
        is String -> listOf(v.trim()).filter { it.isNotEmpty() }
        else -> emptyList()
    }

    private fun keyList(o: JSONObject?): List<String> =
        o?.let { obj -> obj.keys().asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList() } ?: emptyList()

    /**
     * exports 归一化。真实写法：
     * `"./client": "./lib/client.js"`（dsh-posterflow-ai）、
     * `"./client": {"types": "...", "default": "./lib/client.js"}`（dsh-pet）、
     * 或整块是字符串 `"exports": "./index.js"`（等价于 `"."`）。
     */
    private fun flattenExports(v: Any?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        when (v) {
            is String -> if (v.isNotBlank()) out["."] = v
            is JSONObject -> {
                for (key in v.keys()) {
                    val target = targetPath(v.opt(key)) ?: continue
                    out[key] = target
                }
            }
        }
        return out
    }

    /** 条件导出对象 → 首个可用路径：default > import > require > 任意字符串值。 */
    private fun targetPath(v: Any?): String? = when (v) {
        is String -> v.takeIf { it.isNotBlank() }
        is JSONObject -> listOf("default", "import", "require", "node", "browser")
            .firstNotNullOfOrNull { k -> v.opt(k).let { targetPath(it) } }
            ?: v.keys().asSequence().mapNotNull { k -> targetPath(v.opt(k)) }.firstOrNull()
        is JSONArray -> (0 until v.length()).firstNotNullOfOrNull { i -> targetPath(v.opt(i)) }
        else -> null
    }

    /** `bin`: `{"name": "path"}` → `["name"]`；`"bin": "./cli.js"` → 按 npm 语义取包名。 */
    private fun binNames(v: Any?, pkgName: String?): List<String> = when (v) {
        is String -> if (v.isBlank()) emptyList() else listOfNotNull(pkgName?.substringAfterLast('/'))
        is JSONObject -> v.keys().asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        else -> emptyList()
    }

    /** `dsh.compatibility.dshReleases` 可能是 `{"0.2.2-rc.1": "compatible"}` 或字符串数组。 */
    private fun releaseKeys(v: Any?): List<String> = when (v) {
        is JSONObject -> v.keys().asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        is JSONArray -> stringList(v)
        else -> emptyList()
    }
}
