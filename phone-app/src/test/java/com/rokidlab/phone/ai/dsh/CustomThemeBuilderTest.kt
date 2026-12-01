package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用户自制主题：种子色 → 17 槽位（2026-11-27）。纯 JVM，无 Android 运行时。 */
class CustomThemeBuilderTest {

    private val moduleKeys = listOf(
        "store", "chat", "mirror", "projection", "fileManager", "adbTools", "hidGamepad", "settings",
    )

    @Test
    fun singleSeedProducesAllSlotsWithDistinctModules() {
        val built = CustomThemeBuilder.build(CustomThemeBuilder.Seeds(listOf("#7C3AED")))
        assertNotNull(built)
        assertEquals(CssThemeParser.SLOTS.size, built!!.slots.size)
        CssThemeParser.SLOTS.forEach { assertTrue("missing slot $it", built.slots[it]?.startsWith("#") == true) }
        val modules = moduleKeys.map { built.slots[it] }
        assertEquals("8 modules must differ from a single seed", 8, modules.distinct().size)
        assertEquals("#7C3AED", built.primary)
    }

    @Test
    fun userSeedsAreKeptAsModuleColors() {
        val built = CustomThemeBuilder.build(
            CustomThemeBuilder.Seeds(listOf("#FF5722", "#2196F3", "#4CAF50")),
        )!!
        val modules = moduleKeys.map { built.slots[it] }
        assertTrue("#FF5722 should be used", "#FF5722" in modules)
        assertTrue("#2196F3 should be used", "#2196F3" in modules)
        assertTrue("#4CAF50 should be used", "#4CAF50" in modules)
    }

    @Test
    fun backgroundIsInferredFromSeedBrightness() {
        val lightSeed = CustomThemeBuilder.build(CustomThemeBuilder.Seeds(listOf("#FFD54F")))!!
        val darkSeed = CustomThemeBuilder.build(CustomThemeBuilder.Seeds(listOf("#1A237E")))!!
        assertTrue(
            "bright seed should get dark background",
            luminanceOf(lightSeed.slots["bg"]!!) < luminanceOf(darkSeed.slots["bg"]!!),
        )
    }

    @Test
    fun explicitBackgroundAndTextAreRespected() {
        val built = CustomThemeBuilder.build(
            CustomThemeBuilder.Seeds(listOf("#7C3AED"), background = "#101010", text = "#FFFFFF"),
        )!!
        assertEquals("#101010", built.slots["bg"])
        assertEquals("#FFFFFF", built.slots["textBright"])
    }

    @Test
    fun textColorFallsBackForLowContrastSeed() {
        val built = CustomThemeBuilder.build(
            CustomThemeBuilder.Seeds(listOf("#7C3AED"), background = "#F5F5F5", text = "#F0F0F0"),
        )!!
        assertFalse("low-contrast text must not pass through", built.slots["textBright"] == "#F0F0F0")
    }

    @Test
    fun deterministicForSameSeeds() {
        val seeds = CustomThemeBuilder.Seeds(listOf("#E91E63", "#009688"), background = "#0B0B0B")
        assertEquals(CustomThemeBuilder.build(seeds)!!.slots, CustomThemeBuilder.build(seeds)!!.slots)
    }

    @Test
    fun invalidSeedsReturnNull() {
        assertNull(CustomThemeBuilder.build(CustomThemeBuilder.Seeds(emptyList())))
        assertNull(CustomThemeBuilder.build(CustomThemeBuilder.Seeds(listOf("not-a-color", "rgb(1,2,3)"))))
    }

    @Test
    fun parseHexAcceptsCommonForms() {
        assertEquals(0xFFFF0000L, CustomThemeBuilder.parseHex("#F00"))
        assertEquals(0xFF00FF00L, CustomThemeBuilder.parseHex("00FF00"))
        assertEquals(0xFF112233L, CustomThemeBuilder.parseHex("#112233"))
        assertNull(CustomThemeBuilder.parseHex("#12345"))
    }

    @Test
    fun palettePayloadRoundTrips() {
        val profile = ThemeProfile(
            id = "custom-ab12", name = "我的主题", source = "custom:image",
            colors = CustomThemeBuilder.build(CustomThemeBuilder.Seeds(listOf("#7C3AED")))!!.slots,
            importedAt = 1L,
        )
        val json = ThemePalettePayload(
            themeId = profile.id, name = profile.name, source = profile.source, colors = profile.colors,
        ).toJson()
        val parsed = ThemePalettePayload.fromJson(json)!!
        assertEquals("custom-ab12", parsed.themeId)
        assertEquals("我的主题", parsed.name)
        assertEquals("custom:image", parsed.source)
        assertEquals(profile.colors, parsed.colors)
        assertNull(ThemePalettePayload.fromJson("{bad json"))
    }

    @Test
    fun publishWithoutSinkIsNoopAndWithSinkReceivesPayload() {
        ThemePalettePush.register(null)
        val noopProfile = ThemeProfile(
            id = "custom-x", name = "x", source = "custom:colors",
            colors = mapOf("bg" to "#FFFFFF", "chat" to "#000000", "store" to "#FF0000"),
            importedAt = 1L,
        )
        ThemePalettePush.publish(noopProfile)

        var received: ThemePalettePayload? = null
        ThemePalettePush.register { p -> received = p }
        ThemePalettePush.publish(noopProfile)
        assertEquals("custom-x", received?.themeId)
        assertEquals(noopProfile.colors, received?.colors)
        ThemePalettePush.register(null)
    }

    private fun luminanceOf(hex: String): Double {
        val c = CustomThemeBuilder.parseHex(hex)!!
        val r = ((c shr 16) and 0xFF) / 255.0
        val g = ((c shr 8) and 0xFF) / 255.0
        val b = (c and 0xFF) / 255.0
        return 0.299 * r + 0.587 * g + 0.114 * b
    }
}
