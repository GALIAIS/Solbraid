package com.galiais.agent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.galiais.agent.engine.CustomThemeSlot
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.galiaisColors
import com.galiais.agent.ui.searchSettingsDestinations
import com.galiais.agent.ui.themeSummary
import org.junit.Assert.*
import org.junit.Test

class YarnThemeTest {
    private val preset = ThemePresetCatalog.PRESETS.single { it.id == ThemeConfig.YARN_CAT }

    @Test fun firstLaunchAndEmptyPreferencesUseTheCompleteYarnPreset() {
        assertEquals(preset.config, SettingsState().theme)
        assertEquals(preset.config, ThemeConfig.DEFAULT)
        assertEquals("线团猫 · 跟随系统", themeSummary(SettingsState().theme))
        assertEquals("yarn", ThemeConfig.DEFAULT.canvasTexture)
        assertTrue(designOf(ThemeConfig.DEFAULT, dark = false).yarnCat)
        assertTrue(designOf(ThemeConfig.DEFAULT, dark = true).yarnCat)
        for (raw in listOf(null, "", "   ", "{}", "broken json")) {
            assertEquals(preset.config, ThemeConfig.fromJson(raw))
        }
    }

    @Test fun preferencesWithOnlyAnAppearanceModeKeepItWhenUpgrading() {
        for (mode in ThemeConfig.MODES) {
            val expected = preset.config.copy(mode = mode)
            assertEquals(expected, ThemeConfig.fromJson(null, mode))
            assertEquals(expected, ThemeConfig.fromJson("""{"mode":"$mode"}"""))
            assertEquals(expected, ThemeConfig.fromJson("invalid", mode))
        }
        assertEquals(preset.config, ThemeConfig.fromJson(null, "invalid"))
    }

    @Test fun upgradingKeepsExplicitThemesIncludingThePreviousBaseAndImportedBackdrop() {
        val custom = ThemeConfig(
            mode = "dark", fontScale = 1.22f, accent = 0xFF124512,
            backdropArt = ThemeConfig.BACKDROP_CUSTOM, customBackdropPath = "custom_123.jpg",
        )
        for (config in ThemePresetCatalog.PRESETS.map { it.config } + listOf(ThemeConfig(), custom)) {
            assertEquals(config, ThemeConfig.fromJson(config.toJson().toString(), "light"))
        }
        val legacy = ThemeConfig.fromJson("""{"style":"material","mode":"dark","seedColor":4280123456}""")
        assertEquals(ThemeConfig.STYLE_GALIAIS, legacy.style)
        assertEquals("tonal_bar", legacy.navBarStyle)
        assertEquals("dark", legacy.mode)
        assertEquals("standard", legacy.illustrationStyle)
        assertEquals(4280123456L, legacy.seedColor)
    }

    @Test fun catCanBeFoundAppliedAndSavedWithPersonalReadingSettings() {
        assertEquals("艺术典藏", preset.category)
        for (term in listOf("默认主题", "线团猫", "猫爪线迹", "可可夜", "桌面快捷方式")) {
            assertTrue(term, searchSettingsDestinations(term).any { it.route == "settings/theme" })
        }
        for (term in listOf("组件库", "图标图鉴")) {
            assertEquals(term, BuildConfig.DESIGN_TOOLS, searchSettingsDestinations(term).any { it.route == "settings/theme" })
        }
        val personal = ThemeConfig(
            mode = "dark", fontScale = 1.22f, codeFontScale = 1.11f,
            inlineCodeStyle = "outlined", inlineCodeColor = 0xFF805331, linkColor = 0xFF844535,
            linkStyle = "pill", backdropArt = ThemeConfig.BACKDROP_CUSTOM, customBackdropPath = "my-wallpaper.jpg",
        )
        val selected = preset.applyTo(personal)
        assertEquals("线团猫 · 跟随系统", themeSummary(selected))
        assertEquals(selected, selected.sanitized())
        assertEquals(personal.fontScale, selected.fontScale)
        assertEquals(personal.codeFontScale, selected.codeFontScale)
        assertEquals(personal.inlineCodeStyle, selected.inlineCodeStyle)
        assertEquals(personal.inlineCodeColor, selected.inlineCodeColor)
        assertEquals(personal.linkStyle, selected.linkStyle)
        assertEquals(personal.linkColor, selected.linkColor)
        assertEquals(personal.customBackdropPath, selected.customBackdropPath)
        assertEquals("none", selected.backdropArt)
        val saved = CustomThemeSlot("slot", "墨线", selected.copy(mode = "light"))
        assertEquals(saved, CustomThemeSlot.fromJson(saved.toJson()))
        assertEquals(preset, ThemePresetCatalog.matchPreset(saved.config))
        assertEquals("线团猫 · 浅色", themeSummary(saved.config))
    }

    @Test fun artworkAndTextureAreIndependentAndDoNotLeakAcrossPresets() {
        val config = preset.config
        val noTexture = ThemeConfig.fromJson(config.copy(canvasTexture = "clean").toJson().toString())
        val noCat = ThemeConfig.fromJson(config.copy(illustrationStyle = "standard").toJson().toString())
        assertTrue(designOf(noTexture, dark = true).yarnCat)
        assertFalse(designOf(noCat, dark = false).yarnCat)
        assertEquals("yarn", noCat.canvasTexture)
        assertNull(ThemePresetCatalog.matchPreset(noTexture))
        assertNull(ThemePresetCatalog.matchPreset(noCat))
        for (other in ThemePresetCatalog.PRESETS - preset) {
            val next = other.applyTo(config)
            assertFalse(other.id, designOf(next, dark = false).yarnCat)
            assertEquals(other.id, ThemePresetCatalog.matchPreset(next)?.id)
        }
    }

    @Test fun legacyAndUnknownIllustrationsFallBackToStandardArt() {
        val config = ThemeConfig().toJson()
        config.remove("illustrationStyle")
        assertEquals(ThemeConfig(), ThemeConfig.fromJson(config.toString()))
        config.put("illustrationStyle", "unknown")
        assertEquals(ThemeConfig(), ThemeConfig.fromJson(config.toString()))
        assertFalse(designOf(ThemeConfig(), dark = true).yarnCat)
    }

    @Test fun paletteSupportsLightAndDarkReadingOnAllConversationSurfaces() {
        val day = galiaisColors(preset.config, dark = false)
        val night = galiaisColors(preset.config, dark = true)
        assertEquals(Color(preset.previewAccent.toInt()), day.accent)
        assertEquals(Color(preset.previewSurface.toInt()), day.surface)
        assertEquals(Color(preset.previewCanvas.toInt()), day.canvas)
        assertNotEquals(day.canvas.toArgb(), night.canvas.toArgb())
        for (g in listOf(day, night)) {
            assertEquals(g.ink, g.accent)
            assertTrue(ColorEngine.contrastRatio(g.accent, g.onAccent) >= 7.0)
            assertTrue(ColorEngine.contrastRatio(g.accentContainer, g.onAccentContainer) >= 7.0)
            for (background in listOf(g.surface, g.canvas, g.surfaceSubtle, g.userBubble)) {
                assertTrue(ColorEngine.contrastRatio(g.ink, background) >= 7.0)
                assertTrue(ColorEngine.contrastRatio(g.inkMuted, background) >= 4.5)
                assertTrue(ColorEngine.contrastRatio(g.link, background) >= 4.5)
            }
        }
    }
}
