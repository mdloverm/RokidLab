package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DSH 主题令牌注册表单测（阶段 A 第一批，2026-11-24）。
 * 判据全部来自官方 `ui-theme/src/client/index.ts` 契约（HEAD 4b399c39）。
 */
class DshThemeTokensTest {

    private fun modes(v: String) = DshThemeTokens.TokenModes(v, v)

    // ── 内置 token 目录 ──────────────────────────────────────

    @Test
    fun `builtin inspect tokens carry official 14 aliases`() {
        assertEquals(14, DshThemeTokens.BUILTIN_INSPECT_TOKENS.size)
        val names = DshThemeTokens.BUILTIN_INSPECT_TOKENS.map { it.name }
        assertTrue(names.contains("--dsw-alias-bg-base"))
        assertTrue(names.contains("--dsw-alias-brand-primary"))
        assertTrue(names.contains("--dsw-specific-sidebar-fill"))
        // 官方：内置别名 token 一律要求 light/dark 双值
        assertTrue(DshThemeTokens.BUILTIN_INSPECT_TOKENS.all { it.requiresLightAndDark })
    }

    // ── 注册 / 偏好 ──────────────────────────────────────────

    @Test
    fun `builtin themes always present and system resolves via dark flag`() {
        val reg = DshThemeTokens.Registry(systemDark = true)
        val snap = reg.snapshot()
        assertEquals(listOf("light", "dark"), snap.themes)
        assertEquals(DshThemeTokens.SYSTEM_PREFERENCE, snap.preference)
        assertEquals("dark", snap.themeId)
        assertEquals(DshThemeTokens.ColorScheme.DARK, snap.colorScheme)

        reg.setSystemDark(false)
        assertEquals("light", reg.snapshot().themeId)
    }

    @Test
    fun `register rejects system id and duplicate id`() {
        val reg = DshThemeTokens.Registry()
        assertThrows(IllegalArgumentException::class.java) {
            reg.register(DshThemeTokens.ThemeDefinition("system", DshThemeTokens.ColorScheme.DARK))
        }
        reg.register(DshThemeTokens.ThemeDefinition("eva", DshThemeTokens.ColorScheme.DARK, mapOf("--x" to "#112233")))
        assertThrows(IllegalArgumentException::class.java) {
            reg.register(DshThemeTokens.ThemeDefinition("eva", DshThemeTokens.ColorScheme.DARK))
        }
    }

    @Test
    fun `setTheme switches active theme and same id is a no-op without event`() {
        val reg = DshThemeTokens.Registry()
        reg.register(DshThemeTokens.ThemeDefinition("eva", DshThemeTokens.ColorScheme.DARK, mapOf("--dsw-alias-bg-base" to "#0a0a0f")))
        var events = 0
        reg.onChange { events++ }
        reg.setTheme("eva")
        assertEquals("eva", reg.snapshot().themeId)
        assertEquals("#0a0a0f", reg.snapshot().tokens["--dsw-alias-bg-base"])
        val rev = reg.snapshot().revision
        reg.setTheme("eva")
        assertEquals(rev, reg.snapshot().revision)
        assertEquals(1, events)
        assertThrows(IllegalArgumentException::class.java) { reg.setTheme("nope") }
    }

    @Test
    fun `disposing active theme resets preference to default so tokens never outlive registration`() {
        val reg = DshThemeTokens.Registry(systemDark = true)
        val dispose = reg.register(
            DshThemeTokens.ThemeDefinition("eva", DshThemeTokens.ColorScheme.DARK, mapOf("--dsw-alias-bg-base" to "#0a0a0f")),
        )
        reg.setTheme("eva")
        dispose()
        val snap = reg.snapshot()
        assertEquals(DshThemeTokens.DEFAULT_PREFERENCE, snap.preference)
        assertEquals("dark", snap.themeId)
        assertFalse(snap.tokens.containsKey("--dsw-alias-bg-base"))
        // 注销后原 disposer 幂等（不再发布事件）
        val rev = snap.revision
        dispose()
        assertEquals(rev, reg.snapshot().revision)
    }

    // ── 覆盖层 ───────────────────────────────────────────────

    @Test
    fun `override layers stack in seq order and later layers win per token`() {
        val reg = DshThemeTokens.Registry(systemDark = false) // active=light
        reg.overrideTokens("p1", mapOf("--dsw-alias-bg-base" to DshThemeTokens.TokenModes("#111111", "#eeeeee")))
        reg.overrideTokens("p2", mapOf("--dsw-alias-bg-base" to DshThemeTokens.TokenModes("#222222", "#dddddd")))
        assertEquals("#222222", reg.snapshot().tokens["--dsw-alias-bg-base"])
        // 每值按活动色板取：浅色板取 light
        reg.setTheme("light")
        assertEquals("#222222", reg.snapshot().tokens["--dsw-alias-bg-base"])
        reg.setTheme("dark")
        assertEquals("#dddddd", reg.snapshot().tokens["--dsw-alias-bg-base"])
    }

    @Test
    fun `re-overriding same source replaces the whole layer and restacks on top`() {
        val reg = DshThemeTokens.Registry(systemDark = false)
        reg.overrideTokens("p1", mapOf(
            "--dsw-alias-bg-base" to modes("#111111"),
            "--dsw-alias-brand-primary" to modes("#ff0000"),
        ))
        val oldDispose = reg.overrideTokens("p2", mapOf("--dsw-alias-bg-base" to modes("#222222")))
        assertEquals("#222222", reg.snapshot().tokens["--dsw-alias-bg-base"])
        // 同 source 重设：整层替换（旧 token 消失）+ 重新压顶（压过 p2）
        val newDispose = reg.overrideTokens("p1", mapOf("--dsw-alias-brand-primary" to modes("#00ff00")))
        assertEquals("#222222", reg.snapshot().tokens["--dsw-alias-bg-base"])
        assertEquals("#00ff00", reg.snapshot().tokens["--dsw-alias-brand-primary"])
        // 旧 disposer 是 no-op（不拆新层）
        oldDispose()
        assertEquals("#00ff00", reg.snapshot().tokens["--dsw-alias-brand-primary"])
        // 新 disposer 删的正是它创建的层
        newDispose()
        assertFalse(reg.snapshot().tokens.containsKey("--dsw-alias-brand-primary"))
    }

    @Test
    fun `validateOverrides teaches bare string and pair shape and copies defensively`() {
        assertThrows(IllegalArgumentException::class.java) {
            DshThemeTokens.validateOverrides("src", mapOf("--x" to "#fff" as Any?))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DshThemeTokens.validateOverrides("src", mapOf("--x" to 42 as Any?))
        }
        val input = DshThemeTokens.TokenModes("#111111", "#eeeeee")
        val out = DshThemeTokens.validateOverrides("src", mapOf("--x" to input))
        assertEquals(input, out["--x"])
    }

    @Test
    fun `stored override layer is immune to later caller mutation`() {
        val reg = DshThemeTokens.Registry()
        val modes = DshThemeModesMutator("#111111")
        reg.overrideTokens("p1", mapOf("--dsw-alias-bg-base" to modes.value))
        modes.value = DshThemeTokens.TokenModes("#999999", "#999999")
        assertEquals("#111111", reg.snapshot().tokens["--dsw-alias-bg-base"])
    }

    // ── 快照 / 事件 / 检查面 ─────────────────────────────────

    @Test
    fun `revision is monotonic and listener unsubscribe stops events`() {
        val reg = DshThemeTokens.Registry()
        var events = 0
        val off = reg.onChange { events++ }
        val r0 = reg.snapshot().revision
        reg.setTheme("dark")
        assertTrue(reg.snapshot().revision > r0)
        assertEquals(1, events)
        off()
        reg.setTheme("light")
        assertEquals(1, events)
    }

    @Test
    fun `export inspect tokens include dynamic names and stay sorted`() {
        val reg = DshThemeTokens.Registry()
        reg.overrideTokens("p1", mapOf("--dsw-alias-label-tertiary" to modes("#aaa")))
        val names = reg.exportInspectTokens().map { it.name }
        assertEquals(names, names.sorted())
        assertTrue(names.contains("--dsw-alias-bg-base"))
        assertTrue(names.contains("--dsw-alias-label-tertiary"))
        // 动态 token：官方 dynamicToken 只对 `--` 开头的名字给 cssVariable
        val dyn = reg.exportInspectTokens().first { it.name == "--dsw-alias-label-tertiary" }
        assertEquals("--dsw-alias-label-tertiary", dyn.cssVariable)
        assertEquals("Theme token registered by the current Client composition.", dyn.description)
    }

    // ── Lab 槽位桥 ───────────────────────────────────────────

    @Test
    fun `alias tokens derive from lab slots and skip missing or blank ones`() {
        val tokens = DshThemeTokens.aliasTokensFromSlots(
            mapOf(
                "bg" to "#F0F5FF", "panel" to "#E4ECFF", "textBright" to "#101828",
                "chat" to "#00B894", "muted" to "  ",
            ),
        )
        assertEquals("#F0F5FF", tokens["--dsw-alias-bg-base"])
        assertEquals("#E4ECFF", tokens["--dsw-alias-bg-layer-1"])
        assertEquals("#101828", tokens["--dsw-alias-label-primary"])
        assertEquals("#00B894", tokens["--dsw-alias-brand-primary"])
        assertFalse(tokens.containsKey("--dsw-alias-border-l1"))
        assertFalse(tokens.containsKey("--dsw-alias-label-tertiary")) // 空白槽位不注入
    }

    @Test
    fun `colorSchemeFor reads bg luminance`() {
        assertEquals(DshThemeTokens.ColorScheme.LIGHT, DshThemeTokens.colorSchemeFor("#F0F5FF"))
        assertEquals(DshThemeTokens.ColorScheme.DARK, DshThemeTokens.colorSchemeFor("#0a0a0f"))
        assertEquals(DshThemeTokens.ColorScheme.DARK, DshThemeTokens.colorSchemeFor("bogus"))
    }

    // ── 反向回填（阶段 A 第二批）────────────────────────────

    @Test
    fun `reverse mapping round-trips the alias tokens back to slots`() {
        val slots = mapOf(
            "bg" to "#111111", "panel" to "#222222", "textBright" to "#eeeeee",
            "chat" to "#00B894", "store" to "#7c5cff", // 模块色走 --dsw-lab-*（2026-12-14 起有对应物）
        )
        val back = DshThemeTokens.slotsFromAliasTokens(DshThemeTokens.aliasTokensFromSlots(slots))
        // 可映射槽位全回来（本例 5 个非空，含 store 的 lab token）
        assertEquals("#111111", back["bg"])
        assertEquals("#222222", back["panel"])
        assertEquals("#eeeeee", back["textBright"])
        assertEquals("#00B894", back["chat"])
        assertEquals("#7c5cff", back["store"])
        // 官方 alias 中无槽位对应物的（border-l2 / state-* / sidebar-fill）绝不凭空产出
        assertFalse(back.containsKey("mirror"))
    }

    @Test
    fun `reverse mapping ignores blank token values`() {
        val back = DshThemeTokens.slotsFromAliasTokens(mapOf("--dsw-alias-bg-base" to "  "))
        assertFalse(back.containsKey("bg"))
    }

    @Test
    fun `effective palette slots as base with tokens winning only where mapped`() {
        val slots = mapOf("bg" to "#111111", "store" to "#7c5cff", "panel" to "#222222")
        val tokens = mapOf(
            // 运行时覆盖层改了 bg 与一个槽位没有的映射
            "--dsw-alias-bg-base" to "#0a0a0f",
            "--dsw-alias-border-l1" to "#334455",
        )
        val effective = DshThemeTokens.effectiveSlotPalette(slots, tokens)
        assertEquals("#0a0a0f", effective["bg"]) // token 胜出
        assertEquals("#334455", effective["border"]) // token 补进缺失槽位
        assertEquals("#222222", effective["panel"]) // 未覆盖的槽位保留
        assertEquals("#7c5cff", effective["store"]) // alias token 不映射模块色（模块色走 --dsw-lab-*）
    }

    // ── 2026-12-14 模块色 token（--dsw-lab-*，双向）──────────────

    @Test
    fun `模块色槽位派生 lab token 且反向回填`() {
        val slots = mapOf("store" to "#7c5cff", "bg" to "#111111")
        val tokens = DshThemeTokens.aliasTokensFromSlots(slots)
        assertEquals("#7c5cff", tokens["--dsw-lab-store"])
        assertEquals("#111111", tokens["--dsw-alias-bg-base"])
        // 反向：lab token 回填槽位
        val back = DshThemeTokens.slotsFromAliasTokens(mapOf("--dsw-lab-store" to "#00ff00"))
        assertEquals("#00ff00", back["store"])
    }

    @Test
    fun `插件覆盖 dsw-lab token 时 Compose 模块色跟手`() {
        val slots = mapOf("store" to "#7c5cff")
        val tokens = mapOf("--dsw-lab-store" to "#00ff00")
        assertEquals("#00ff00", DshThemeTokens.effectiveSlotPalette(slots, tokens)["store"])
    }

    @Test
    fun `官方无槽位对应的 alias 不回填 Compose 槽位`() {
        val back = DshThemeTokens.slotsFromAliasTokens(
            mapOf(
                "--dsw-alias-border-l2" to "#123456",
                "--dsw-alias-state-error-primary" to "#ff0000",
                "--dsw-specific-sidebar-fill" to "#abcdef",
            ),
        )
        assertTrue(back.isEmpty())
    }

    @Test
    fun `模块色槽位派生 token 等于原色板（同值回填不变异）`() {
        val slots = mapOf(
            "bg" to "#111111", "store" to "#7c5cff", "mirror" to "#00d2d3",
            "projection" to "#00b894", "fileManager" to "#6c5ce7", "adbTools" to "#f39c12",
            "hidGamepad" to "#0984e3", "settings" to "#e17055", "chat" to "#ff6b81",
        )
        val tokens = DshThemeTokens.aliasTokensFromSlots(slots)
        assertEquals(slots, DshThemeTokens.effectiveSlotPalette(slots, tokens))
    }

    @Test
    fun `effective palette with slot-derived tokens equals original palette`() {
        // 同值回填不变异：快照 token 由槽位派生时，组合结果必须等于原始槽位色板
        val slots = mapOf(
            "bg" to "#111111", "panel" to "#222222", "panelAlt" to "#2a2a2a",
            "panelHi" to "#333333", "border" to "#444444", "textBright" to "#eeeeee",
            "text" to "#cccccc", "muted" to "#999999", "dim" to "#666666", "chat" to "#00B894",
        )
        val tokens = DshThemeTokens.aliasTokensFromSlots(slots)
        assertEquals(slots, DshThemeTokens.effectiveSlotPalette(slots, tokens))
    }
}

/** 变异辅助：持有可变 TokenModes，验证注册表做了防御性拷贝。 */
private class DshThemeModesMutator(initial: String) {
    var value: DshThemeTokens.TokenModes = DshThemeTokens.TokenModes(initial, initial)
}
