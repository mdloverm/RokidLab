package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * `ctx.theme` 的宿主后端（2026-11-24，阶段 C：官方 ui-theme 服务的 JS 门面落地）。
 *
 * 官方契约（`packages/client/ui-theme/src/client/index.ts` @ 4b399c39，源码非反推）：
 * - `getTheme()` → ThemeSnapshot（引用稳定到下一次变更）
 * - `setTheme(id)` —— **唯一的偏好写入口**；未注册 id 抛错；同 id no-op
 * - `register(definition)` → disposer；重复 id 抛错；`system` 是偏好不是可注册 id
 * - `overrideTokens(source, {light,dark} 双值)` → disposer；同 source 重设=整层替换并压顶；
 *   disposer 只删自己那层（source 被重新压顶后是 no-op）
 * - `exportInspectTokens()` → 内置 14 条 + 动态 token，按名排序
 *
 * ## 为什么真值只在 Kotlin（不做 JS 侧内存版）
 * 主题真相源是 [DshThemeTokens.Registry]（Compose / WebView / cinema 三处共用）。JS 侧再造
 * 一份内存注册表就会出现"插件读到的主题 ≠ 用户看到的主题"的双真相。所以本桥只做**转发 +
 * 句柄**：JS 拿不到函数（跨桥不能传函数），拿的是 handle 字符串；disposer 语义由
 * [dispose] 还原。无桥环境（Node 冒烟）**不提供** theme 服务——缺席优于假实现。
 *
 * ## 生命周期
 * handle 是全局自增字符串；每个 handle 记住 owner pluginId。插件卸载时 JS 走
 * `ctx.__dshDispose` 逐个 dispose（host.js 的注销表已保证），另外 [disposeOwner]
 * 作为兜底（渲染进程崩了/页面卸载未跑 cleanup 时按 owner 批量回收）。
 */
internal object DshThemeBridge {

    /** 全局句柄序号（跨插件唯一；前缀区分类型便于诊断）。 */
    private val seq = AtomicLong(0)

    private sealed interface Handle {
        val pluginId: String
        val dispose: () -> Unit
    }

    private data class ThemeHandle(
        override val pluginId: String,
        override val dispose: () -> Unit,
        /** theme-register 注册的主题 id（override 句柄为 null）；同 owner 重注册时按它回收旧句柄。 */
        val themeId: String? = null,
    ) : Handle

    private val handles = ConcurrentHashMap<String, Handle>()

    /**
     * `ctx.theme.getTheme()`：当前快照 JSON（与注入 WebView 的 `__dshTheme` 同源同形）。
     * 失败返回 `{}`——JS 侧据空对象判定"主题服务不可用"，不静默造假快照。
     */
    fun getThemeJson(registry: DshThemeTokens.Registry = DshThemeTokens.Default): String {
        val snap = runCatching { registry.snapshot() }.getOrNull() ?: return "{}"
        val tokens = StringBuilder("{")
        var first = true
        for ((name, value) in snap.tokens) {
            if (!first) tokens.append(',')
            first = false
            tokens.append(JSONObject.quote(name)).append(':').append(JSONObject.quote(value))
        }
        tokens.append('}')
        return buildString {
            append('{')
            append("\"preference\":").append(JSONObject.quote(snap.preference))
            append(",\"themeId\":").append(JSONObject.quote(snap.themeId))
            append(",\"colorScheme\":").append(JSONObject.quote(snap.colorScheme.name.lowercase()))
            append(",\"themes\":[").append(snap.themes.joinToString(",") { JSONObject.quote(it) }).append(']')
            append(",\"revision\":").append(snap.revision)
            append(",\"tokens\":").append(tokens)
            append('}')
        }
    }

    /** `ctx.theme.setTheme(id)`：成功 null，失败返错误文案（JS 侧据此 throw，与官方语义一致）。 */
    fun setTheme(id: String, registry: DshThemeTokens.Registry = DshThemeTokens.Default): String? =
        runCatching { registry.setTheme(id) }.exceptionOrNull()?.message ?: null

    /**
     * `ctx.theme.register(definition)` → handle（失败 null + 原因）。
     * definition 形状 = `{id, colorScheme:"light"|"dark", tokens:{name:value}}`。
     */
    fun register(
        pluginId: String,
        definitionJson: String,
        registry: DshThemeTokens.Registry = DshThemeTokens.Default,
    ): Result<String> {
        val def = try {
            parseDefinition(definitionJson)
        } catch (t: Throwable) {
            return Result.failure(IllegalArgumentException("bad theme definition: ${t.message}"))
        }
        // 2026-12-16 真机修复：同一 owner 重注册同 id（WebView 重建/换肤/重进配置页时，
        // 旧页面往往没机会跑 JS cleanup，句柄残留在全局 registry）→ 先回收该 owner 的旧句柄
        // 再注册，否则 dsh-theme-eva 每次自愈都撞 "already registered" 死循环刷屏。
        // 跨 owner 撞 id 仍按官方契约抛 already registered（不越权拆别人的主题）。
        val staleKeys = handles.entries
            .filter { (_, h) -> h is ThemeHandle && h.pluginId == pluginId && h.themeId == def.id }
            .map { it.key }
        for (key in staleKeys) {
            handles.remove(key)?.let { runCatching { it.dispose() } }
        }
        val disposer = try {
            registry.register(def)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        val handle = "theme-" + seq.incrementAndGet()
        handles[handle] = ThemeHandle(pluginId, disposer, def.id)
        return Result.success(handle)
    }

    /** `ctx.theme.overrideTokens(source, tokens)` → handle（tokens 必须是 {light,dark} 双值）。 */
    fun override(
        pluginId: String,
        source: String,
        tokensJson: String,
        registry: DshThemeTokens.Registry = DshThemeTokens.Default,
    ): Result<String> {
        val tokens = try {
            parseOverrides(tokensJson)
        } catch (t: Throwable) {
            return Result.failure(IllegalArgumentException("bad token overrides: ${t.message}"))
        }
        val disposer = try {
            registry.overrideTokens(source, tokens)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        val handle = "ovr-" + seq.incrementAndGet()
        handles[handle] = ThemeHandle(pluginId, disposer)
        return Result.success(handle)
    }

    /** disposer 还原：幂等（句柄不存在返回 false，不抛）。 */
    fun dispose(handle: String): Boolean {
        val h = handles.remove(handle) ?: return false
        runCatching { h.dispose() }
        return true
    }

    /** 兜底回收：某插件全部句柄（渲染进程崩溃/未跑 cleanup 时用）。返回回收条数。 */
    fun disposeOwner(pluginId: String): Int {
        var n = 0
        handles.entries.removeAll { (key, value) ->
            if (value.pluginId == pluginId) {
                runCatching { handles[key]?.dispose?.invoke() }
                n++
                true
            } else {
                false
            }
        }
        return n
    }

    /** `ctx.theme.exportInspectTokens()`：token 目录 JSON 数组。 */
    fun inspectJson(registry: DshThemeTokens.Registry = DshThemeTokens.Default): String {
        val list = runCatching { registry.exportInspectTokens() }.getOrDefault(emptyList())
        return list.joinToString(",", "[", "]") { t ->
            buildString {
                append('{')
                append("\"name\":").append(JSONObject.quote(t.name))
                append(",\"description\":").append(JSONObject.quote(t.description))
                append(",\"valueType\":").append(JSONObject.quote(t.valueType))
                append(",\"requiresLightAndDark\":").append(t.requiresLightAndDark)
                append('}')
            }
        }
    }

    /** 诊断：挂着的句柄数（owner 维度）。测试与 __dshDebug 用。 */
    fun pendingCount(): Int = handles.size

    internal fun clearAllForTest() = handles.clear()

    // ── JSON 解析（纯函数，可测）──────────────────────────────

    /**
     * ThemeDefinition 解析：id 非空、colorScheme 枚举、tokens 平铺 string→string。
     * 坏输入抛错（调用方转成 Result.failure + 原因），**不静默兜半份定义**。
     */
    internal fun parseDefinition(json: String): DshThemeTokens.ThemeDefinition {
        val o = JSONObject(json)
        val id = o.optString("id")
        require(id.isNotEmpty()) { "theme id is required" }
        val scheme = when (o.optString("colorScheme").lowercase()) {
            "light" -> DshThemeTokens.ColorScheme.LIGHT
            "dark" -> DshThemeTokens.ColorScheme.DARK
            else -> throw IllegalArgumentException("colorScheme must be light or dark")
        }
        val tokens = LinkedHashMap<String, String>()
        o.optJSONObject("tokens")?.let { t ->
            for (name in t.keys()) {
                val v = t.optString(name)
                if (name.isNotEmpty() && v.isNotEmpty()) tokens[name] = v
            }
        }
        return DshThemeTokens.ThemeDefinition(id = id, colorScheme = scheme, tokens = tokens)
    }

    /** 覆盖层解析：复用 [DshThemeTokens.validateOverrides] 的教学错误（裸字符串必须报错）。 */
    internal fun parseOverrides(json: String): Map<String, DshThemeTokens.TokenModes> {
        val o = JSONObject(json)
        val raw = LinkedHashMap<String, Any?>()
        for (name in o.keys()) {
            val v = o.opt(name)
            raw[name] = when (v) {
                is JSONObject -> DshThemeTokens.TokenModes(
                    light = v.optString("light"),
                    dark = v.optString("dark"),
                )
                else -> v
            }
        }
        return DshThemeTokens.validateOverrides("bridge", raw)
    }
}
