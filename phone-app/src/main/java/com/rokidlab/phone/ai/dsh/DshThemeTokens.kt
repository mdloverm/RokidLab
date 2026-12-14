package com.rokidlab.phone.ai.dsh

/**
 * DSH 主题令牌注册表 —— 阶段 A「统一主题令牌层」核心（2026-11-24）。
 *
 * ## 权威依据（官方源码逐条对齐，非 EVA 反推）
 * `packages/client/ui-theme/src/client/index.ts`（官方 HEAD `4b399c39`）：
 * - [BUILTIN_INSPECT_TOKENS]：官方 `BUILTIN_INSPECT_TOKENS` 的 14 个别名 token，
 *   每个都 `requiresLightAndDark`（覆盖层必须给 light/dark 双值，防切色板后不可读）；
 * - [Registry.register]：id 不能叫 `system`（那是偏好不是主题）、不许重复注册、
 *   disposer 若注销的是当前偏好主题则把偏好重置回默认（UI 永不拿着已注销主题的 token）；
 * - [Registry.overrideTokens]：按 source 一层，seq 单调递增为层叠序；同 source 再次调用
 *   **整层替换并重新压顶**（effect 重注册语义）；disposer 只删自己那层，重新压顶后旧
 *   disposer 是 no-op；裸字符串/非双值在 JS 边界报教学错误（[validateOverrides]）；
 * - [Registry.setTheme]：未知 id 抛错；同 id no-op（不发光）；`system` 用系统深浅解析；
 * - [Registry.snapshot]：偏好 + 活动主题 + 层叠折叠后的 token（按活动色板取值）+ 单调 revision；
 * - 组合语义（composeActive）：层按 seq 升序折叠进活动主题 tokens，后者逐 token 胜出。
 *
 * ## 与官方的差异（如实声明，不伪装）
 * - Lab 没有 cordis：`theme/change` 事件改为 [Registry.onChange] 监听器（返回退订函数）；
 * - 官方 Snapshot 带 fontSizes/fontFamilies——Lab 阶段 A 第一批不做字体尺寸，**不产假字段**；
 * - 官方 presenter 切 `body[data-ds-dark-theme]`；Lab 的消费端见 `DshPluginHostLogic.buildThemeScript`
 *   （documentElement inline style 覆盖 `--dsw-alias-*` + `theme/change` CustomEvent）。
 *
 * ## Lab 接线
 * `BrewThemeManager` 是 Lab 配色的唯一变更点：applyCustomTheme → [Registry.register]+
 * [Registry.setTheme]（token 由 17 槽位经 [aliasTokensFromSlots] 派生，light=dark 同值——
 * 官方教学「scheme 不变 token 就重复同一值」）；restoreDefault/switchTheme → disposer 注销。
 * token 缺失可降级（§7.5 官方确认），所以槽位缺哪个就不注入哪个，不硬造默认值。
 *
 * 纯 JVM、零 Android 依赖，可单测。
 */
internal object DshThemeTokens {

    /**
     * Lab 全局单例注册表（阶段 A 接线）：`BrewThemeManager` 是唯一写入口——
     * applyCustomTheme → register+setTheme；switchTheme/restoreDefault → disposer 注销。
     * systemDark 初值取深色（Lab 无系统跟随偏好时 `system` 偏好的解析兜底）。
     */
    val Default: Registry by lazy { Registry(systemDark = true) }

    /** 官方偏好集合：`light` / `dark` / `system`；默认 `system`。 */
    const val SYSTEM_PREFERENCE = "system"
    const val DEFAULT_PREFERENCE = SYSTEM_PREFERENCE

    /** 单 token 的色板双值（覆盖层强制双值；值相同时两字段重复同一串）。 */
    data class TokenModes(val light: String, val dark: String)

    enum class ColorScheme { LIGHT, DARK }

    /** 一个可选主题：id + 基于哪个基础色板 + 别名层单值 token（在该主题自己的色板下取值）。 */
    data class ThemeDefinition(
        val id: String,
        val colorScheme: ColorScheme,
        val tokens: Map<String, String> = emptyMap(),
    )

    /** 不可变主题快照（JSON 安全；组合后的 token 已按活动色板取值）。 */
    data class Snapshot(
        val preference: String,
        val themeId: String,
        val colorScheme: ColorScheme,
        /** 注册序主题 id（含内置 light/dark）。 */
        val themes: List<String>,
        /** 折叠后（层叠→活动色板）的 token 值。 */
        val tokens: Map<String, String>,
        val revision: Long,
    )

    /** 一个暴露给检查面的 token（对应官方 ThemeTokenInspection）。 */
    data class TokenInspection(
        val name: String,
        val description: String,
        val valueType: String = "CSS color",
        val requiresLightAndDark: Boolean = true,
        val cssVariable: String = name,
    )

    /** 官方 `BUILTIN_INSPECT_TOKENS` 14 条（描述原文搬运）。 */
    val BUILTIN_INSPECT_TOKENS: List<TokenInspection> = listOf(
        TokenInspection("--dsw-alias-bg-base", "Application base background."),
        TokenInspection("--dsw-alias-bg-layer-1", "Primary raised surface background."),
        TokenInspection("--dsw-alias-bg-layer-2", "Secondary nested surface background."),
        TokenInspection("--dsw-alias-bg-overlay", "Overlay and popover background."),
        TokenInspection("--dsw-alias-border-l1", "Primary subtle border."),
        TokenInspection("--dsw-alias-border-l2", "Secondary stronger border."),
        TokenInspection("--dsw-alias-brand-primary", "Primary brand accent."),
        TokenInspection("--dsw-alias-label-primary", "Primary text color."),
        TokenInspection("--dsw-alias-label-secondary", "Secondary text color."),
        TokenInspection("--dsw-alias-state-error-primary", "Primary error state color."),
        TokenInspection("--dsw-alias-state-idle-primary", "Primary inactive state color."),
        TokenInspection("--dsw-alias-state-success-primary", "Primary success state color."),
        TokenInspection("--dsw-alias-state-warn-primary", "Primary warning state color."),
        TokenInspection("--dsw-specific-sidebar-fill", "Sidebar column and title-row background."),
    )

    /**
     * JS 边界的运行时形状校验（模型生成的调用方拿着无类型 JS 到达这里）：
     * 裸字符串 → 教学错误（官方原文语义：单值在用户切色板时会不可读）；
     * 非 `{light, dark}` 双字符串对 → 教学错误。返回防御性拷贝。
     */
    fun validateOverrides(source: String, tokens: Map<String, Any?>): Map<String, TokenModes> {
        val validated = LinkedHashMap<String, TokenModes>()
        for ((name, value) in tokens) {
            if (value is String) {
                throw IllegalArgumentException(
                    "theme override \"$name\" from \"$source\" is a bare string — pass " +
                        "{ light: \"$value\", dark: \"$value\" } (repeat the value when it is " +
                        "the same in both palettes); a single value goes illegible when the user " +
                        "switches color scheme",
                )
            }
            val modes = value as? TokenModes
            if (modes == null) {
                throw IllegalArgumentException(
                    "theme override \"$name\" from \"$source\" must map to a { light, dark } pair " +
                        "of strings — one value per color scheme",
                )
            }
            validated[name] = TokenModes(modes.light, modes.dark)
        }
        return validated
    }

    /**
     * alias token ↔ Lab 槽位唯一映射表：正向派生（[aliasTokensFromSlots]）与反向回填
     * （[slotsFromAliasTokens]）共用，保证两向永远 1:1 不漂移。
     */
    private val ALIAS_SLOT_PAIRS: List<Pair<String, String>> = listOf(
        "--dsw-alias-bg-base" to "bg",
        "--dsw-alias-bg-layer-1" to "panel",
        "--dsw-alias-bg-layer-2" to "panelAlt",
        "--dsw-alias-bg-overlay" to "panelHi",
        "--dsw-alias-border-l1" to "border",
        "--dsw-alias-label-primary" to "textBright",
        "--dsw-alias-label-secondary" to "text",
        "--dsw-alias-label-tertiary" to "muted",
        "--dsw-alias-label-dimmed" to "dim",
        "--dsw-alias-brand-primary" to "chat",
    )

    /**
     * Lab 模块色槽位（store/mirror/…）的 Lab 私有 token（2026-12-14 补齐支持矩阵）：
     * 官方 14 alias token 没有这 7 个槽位的对应物（官方也没定义 state 色之外的模块概念），
     * 但插件经 `overrideTokens` 改模块色的需求真实存在——按官方 dynamic token 机制
     * 用 `--dsw-lab-*` 私有命名空间补齐，不占用/不猜测官方 alias 语义。
     * 与 [ALIAS_SLOT_PAIRS] 同样**双向**：插件改 token → [slotsFromAliasTokens] 回填槽位
     * → Compose 模块色跟手；Lab 改槽位 → token 随注册表下发到 WebView。
     */
    private val LAB_MODULE_PAIRS: List<Pair<String, String>> = listOf(
        "--dsw-lab-store" to "store",
        "--dsw-lab-mirror" to "mirror",
        "--dsw-lab-projection" to "projection",
        "--dsw-lab-file-manager" to "fileManager",
        "--dsw-lab-adb-tools" to "adbTools",
        "--dsw-lab-hid-gamepad" to "hidGamepad",
        "--dsw-lab-settings" to "settings",
    )

    /** 全部双向槽位对（官方 alias 10 + Lab 模块色 7）。 */
    private val ALL_SLOT_PAIRS: List<Pair<String, String>> = ALIAS_SLOT_PAIRS + LAB_MODULE_PAIRS

    /**
     * Lab 17 槽位 → token。槽位缺哪个就不产哪个（token 缺失可降级，§7.5），
     * 不硬造默认值。`--dsw-alias-label-tertiary/-dimmed` 不是官方内置检查 token，
     * 但 host.html 基线在用、官方允许动态 token（dynamicToken）——按动态 token 注入；
     * `--dsw-lab-*` 7 条为 Lab 私有模块色 token（见 [LAB_MODULE_PAIRS]）。
     */
    fun aliasTokensFromSlots(slots: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((token, slot) in ALL_SLOT_PAIRS) {
            slots[slot]?.takeIf { it.isNotBlank() }?.let { out[token] = it }
        }
        return out
    }

    /**
     * 反向回填（阶段 A 第二批）：token → Lab 槽位。
     * 官方 alias 覆盖的 10 个槽位 + Lab 模块色 7 个会产出；空值忽略。
     * 官方 alias 中 Lab 无槽位对应物的 6 条（border-l2 / 4 个 state-* / specific-sidebar-fill）
     * 不在此表——它们只做覆盖层透传（插件可改、web 页面可见），不回填 Compose。
     */
    fun slotsFromAliasTokens(tokens: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((token, slot) in ALL_SLOT_PAIRS) {
            tokens[token]?.takeIf { it.isNotBlank() }?.let { out[slot] = it }
        }
        return out
    }

    /**
     * Compose 生效色板 = 槽位打底 + 注册表 token 回填覆盖（token 侧胜出）。
     * 语义：槽位是用户导入的一手数据；注册表快照里槽位派生的 token 与槽位同值，
     * 但插件经 overrideTokens 的运行时变更会真实覆盖——Compose 侧由此跟手，
     * 不需要感知覆盖层机制。模块色：chat 走 `--dsw-alias-brand-primary`，
     * 其余 7 个走 `--dsw-lab-*`（2026-12-14 起可被插件 token 覆盖）。
     */
    fun effectiveSlotPalette(slots: Map<String, String>, tokens: Map<String, String>): Map<String, String> =
        slots.toMutableMap().apply { putAll(slotsFromAliasTokens(tokens)) }

    /** 由底色亮度判 Lab 主题的基础色板（供注册 ThemeDefinition 用）。 */
    fun colorSchemeFor(bgHex: String): ColorScheme {
        val h = bgHex.trim().removePrefix("#")
        if (h.length < 6) return ColorScheme.DARK
        val r = h.substring(0, 2).toIntOrNull(16) ?: return ColorScheme.DARK
        val g = h.substring(2, 4).toIntOrNull(16) ?: return ColorScheme.DARK
        val b = h.substring(4, 6).toIntOrNull(16) ?: return ColorScheme.DARK
        return if ((r * 0.299 + g * 0.587 + b * 0.114) / 255.0 > 0.5) ColorScheme.LIGHT else ColorScheme.DARK
    }

    /**
     * 注册表 + 偏好拥有者（官方 ThemeRuntime 的 Lab 版）。读走 [snapshot]，
     * 写只走 [setTheme] / [register] / [overrideTokens]，连续同步只走 [onChange]。
     */
    class Registry(private var systemDark: Boolean = true) {

        private data class Layer(val seq: Long, val tokens: Map<String, TokenModes>)

        private val themes = ArrayList<ThemeDefinition>()
        private var preference: String = DEFAULT_PREFERENCE
        /** source → 层；seq 为层叠序（同 source 重设=整层替换并重新压顶）。 */
        private val overrides = LinkedHashMap<String, Layer>()
        private var overrideSeq = 0L
        private var revision = 0L
        private val listeners = ArrayList<(Snapshot) -> Unit>()

        init {
            // 官方：light/dark 内置（基础样式表带双色板），第三方主题注册别名层覆盖。
            themes += ThemeDefinition("light", ColorScheme.LIGHT)
            themes += ThemeDefinition("dark", ColorScheme.DARK)
        }

        /** 订阅变更；返回退订函数（对应官方 `ctx.on('theme/change')` 的生命周期）。 */
        fun onChange(listener: (Snapshot) -> Unit): () -> Unit {
            listeners += listener
            return {
                val i = listeners.indexOf(listener)
                if (i >= 0) listeners.removeAt(i)
            }
        }

        /** 当前不可变快照（引用稳定到下一次变更）。 */
        fun snapshot(): Snapshot = buildSnapshot()

        /** 系统深浅翻转（preference=system 时才重新发布）。 */
        fun setSystemDark(dark: Boolean) {
            if (systemDark == dark) return
            systemDark = dark
            if (preference == SYSTEM_PREFERENCE) publish()
        }

        /** 切偏好——唯一的偏好写入口；未知 id 抛错；同 id no-op（无事件）。 */
        fun setTheme(id: String) {
            if (id != SYSTEM_PREFERENCE && themes.none { it.id == id }) {
                throw IllegalArgumentException("theme \"$id\" is not registered")
            }
            if (preference == id) return
            preference = id
            publish()
        }

        /**
         * 注册主题：`system` 保留、id 唯一（含内置对）。返回 disposer；
         * 注销当前偏好主题时偏好重置回默认（官方语义：UI 永不拿着已注销主题的 token）。
         */
        fun register(definition: ThemeDefinition): () -> Unit {
            if (definition.id == SYSTEM_PREFERENCE) {
                throw IllegalArgumentException("\"system\" is a preference, not a registrable theme id")
            }
            if (themes.any { it.id == definition.id }) {
                throw IllegalArgumentException("theme \"${definition.id}\" is already registered")
            }
            themes += definition.copy(tokens = definition.tokens.toMap())
            publish()
            return {
                if (themes.any { it.id == definition.id }) {
                    themes.removeAll { it.id == definition.id }
                    if (preference == definition.id) preference = DEFAULT_PREFERENCE
                    publish()
                }
            }
        }

        /**
         * 压一层 token 覆盖：同 source 整层替换并重新压顶（effect 重注册语义）；
         * 返回的 disposer 只删这次创建的那层——source 被重新压顶后是 no-op（不拆新层）。
         */
        fun overrideTokens(source: String, tokens: Map<String, TokenModes>): () -> Unit {
            val layer = Layer(overrideSeq++, tokens.toMap())
            overrides[source] = layer
            publish()
            return {
                if (overrides[source] === layer) {
                    overrides.remove(source)
                    publish()
                }
            }
        }

        /**
         * 导出 token 目录：内置 14 条 + 注册/覆盖层引入的动态 token，按名字排序。
         * 不读 DOM、不做计算样式探测（官方语义）。
         */
        fun exportInspectTokens(): List<TokenInspection> {
            val tokens = LinkedHashMap<String, TokenInspection>()
            for (t in BUILTIN_INSPECT_TOKENS) tokens[t.name] = t
            for (theme in themes) {
                for (name in theme.tokens.keys) {
                    tokens.putIfAbsent(name, dynamicToken(name))
                }
            }
            for (layer in overrides.values) {
                for (name in layer.tokens.keys) {
                    tokens.putIfAbsent(name, dynamicToken(name))
                }
            }
            return tokens.values.sortedBy { it.name }
        }

        private fun dynamicToken(name: String) = TokenInspection(
            name = name,
            description = "Theme token registered by the current Client composition.",
            valueType = "CSS value",
            requiresLightAndDark = true,
            cssVariable = if (name.startsWith("--")) name else "",
        )

        private fun activeDefinition(): ThemeDefinition {
            val resolvedId = if (preference == SYSTEM_PREFERENCE) {
                if (systemDark) "dark" else "light"
            } else {
                preference
            }
            // 官方：活动主题的 disposer 会把偏好重置回默认，这里查不到就是注册表坏了。
            return themes.firstOrNull { it.id == resolvedId }
                ?: throw IllegalStateException("theme registry lost \"$resolvedId\"")
        }

        /** 层叠折叠进活动定义：seq 升序，后者逐 token 胜出，按活动色板取值。 */
        private fun composeTokens(active: ThemeDefinition): Map<String, String> {
            if (overrides.isEmpty()) return active.tokens
            val tokens = LinkedHashMap<String, String>(active.tokens)
            for (layer in overrides.values.sortedBy { it.seq }) {
                for ((name, modes) in layer.tokens) {
                    tokens[name] = if (active.colorScheme == ColorScheme.LIGHT) modes.light else modes.dark
                }
            }
            return tokens
        }

        private fun buildSnapshot(): Snapshot {
            val active = activeDefinition()
            return Snapshot(
                preference = preference,
                themeId = active.id,
                colorScheme = active.colorScheme,
                themes = themes.map { it.id },
                tokens = composeTokens(active),
                revision = revision,
            )
        }

        private fun publish() {
            revision += 1
            val snap = buildSnapshot()
            for (l in listeners.toList()) {
                runCatching { l(snap) }
            }
        }
    }
}
