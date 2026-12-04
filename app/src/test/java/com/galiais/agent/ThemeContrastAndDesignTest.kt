package com.galiais.agent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntRect
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.GaliaisColors
import com.galiais.agent.ui.computePopoverSideBudget
import com.galiais.agent.ui.galiaisColors
import com.galiais.agent.ui.materialColors
import com.galiais.agent.ui.popoverVerticalPlacement
import com.galiais.agent.ui.readableOn
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastAndDesignTest {
    @Test
    fun contrastRatioMatchesWcagReferencePairs() {
        assertEquals(21.0, ColorEngine.contrastRatio(Color.Black, Color.White), 1e-6)
        assertEquals(21.0, ColorEngine.contrastRatio(Color.White, Color.Black), 1e-6)
        assertEquals(1.0, ColorEngine.contrastRatio(Color(0xFF6E7BF2), Color(0xFF6E7BF2)), 1e-6)
        assertEquals(3.99847677, ColorEngine.contrastRatio(Color.Red, Color.White), 1e-6)
        assertEquals(8.59247136, ColorEngine.contrastRatio(Color.Blue, Color.White), 1e-6)
        assertEquals(4.47808945, ColorEngine.contrastRatio(Color(0xFF777777), Color.White), 1e-6)
    }

    @Test
    fun contrastAdjustmentLeavesPassingColorsUntouched() {
        val ink = Color(0xFF181715)
        val paper = Color(0xFFF8F6F1)
        for (preferDarker in listOf(false, true)) {
            assertEquals(ink, ColorEngine.ensureTextContrast(ink, paper, preferDarker = preferDarker))
        }
    }

    @Test
    fun contrastAdjustmentPreservesHueAndChromaWhileChangingLightness() {
        val samples = listOf(
            Triple(Color(0xFF6E7BF2), Color.White, true),
            Triple(Color(0xFF60667A), Color(0xFF14161D), false),
        )
        for ((original, background, darker) in samples) {
            val adjusted = ColorEngine.ensureTextContrast(original, background, preferDarker = darker)
            assertContrast("Adjusted text", adjusted, background, 4.55)
            val before = ColorEngine.toOklch(original.toArgb().toLong())
            val after = ColorEngine.toOklch(adjusted.toArgb().toLong())
            assertTrue("Lightness follows the requested direction", if (darker) after.l < before.l else after.l > before.l)
            val hueDelta = abs(before.h - after.h).let { minOf(it, 360.0 - it) }
            assertTrue("Hue is preserved within sRGB quantization: $hueDelta", hueDelta < 2.0)
            assertEquals("Chroma is preserved within sRGB quantization", before.c, after.c, 0.005)
        }
    }

    @Test
    fun contrastAdjustmentTriesTheOtherDirectionWhenNecessary() {
        val adjusted = ColorEngine.ensureTextContrast(Color(0xFF999999), Color.White, preferDarker = false)
        assertContrast("Fallback direction", adjusted, Color.White, 4.55)
    }

    @Test
    fun readableOnKeepsCrispWhiteOnBrandAccentsAndDarkInkOnBrightTones() {
        val whiteExpected = listOf(
            Color.Black,
            Color(0xFF0B0C10),
            Color(0xFF6E7BF2), // Linear indigo
            Color(0xFFF43F5E), // Raycast crimson
            Color(0xFF0F8A68), // Codex light emerald
            Color(0xFFC86442), // Claude light terracotta
            Color(0xFF15803D), // Light success
            Color(0xFFB45309), // Light warning
        )
        for (bg in whiteExpected) {
            val fg = readableOn(bg)
            assertEquals("Expected crisp white on $bg", Color.White, fg)
            assertContrast("readableOn($bg)", fg, bg, 3.0)
        }
        val darkExpected = listOf(
            Color.White,
            Color(0xFFF8F6F1),
            Color(0xFF34D399), // Codex dark emerald
            Color(0xFFE28462), // Claude dark terracotta
            Color(0xFFFBBF24), // Dark warning
        )
        for (bg in darkExpected) {
            val fg = readableOn(bg)
            assertEquals("Expected dark ink on $bg", Color(0xFF111114), fg)
            assertContrast("readableOn($bg)", fg, bg, 4.5)
        }
        for (channel in 0..255) {
            val bg = Color(channel, channel, channel)
            assertContrast("readableOn(gray=$channel)", readableOn(bg), bg, 3.0)
        }
    }

    @Test
    fun everyPaperHasReadableTextOnCanvasAndSurface() {
        for (paper in ThemeConfig.PAPERS) {
            assertNeutralContrast(paper, galiaisColors(ThemeConfig(paper = paper), dark = false))
        }
    }

    @Test
    fun everyDarkToneHasReadableTextOnCanvasAndSurface() {
        for (tone in ThemeConfig.DARK_TONES) {
            assertNeutralContrast(tone, galiaisColors(ThemeConfig(darkTone = tone), dark = true))
        }
    }

    @Test
    fun defaultAndEveryPresetHaveAccessibleAccentPairsInBothModes() {
        val configs = listOf("default" to ThemeConfig()) + ThemePresetCatalog.PRESETS.map { it.id to it.config }
        for ((name, config) in configs) {
            for (dark in listOf(false, true)) {
                assertAccentContrast("$name dark=$dark", galiaisColors(config, dark))
                if (config.isMaterial) {
                    val scheme = ColorEngine.scheme(config.seedColor, config.paletteStyle, dark)
                    assertAccentContrast("$name Material dark=$dark", materialColors(scheme, config, dark))
                }
            }
        }
    }

    @Test
    fun materialSubtleTextIsOpaqueAndReadableAcrossPaletteStyles() {
        for (style in ThemeConfig.PALETTE_STYLES) {
            for (dark in listOf(false, true)) {
                val config = ThemeConfig(style = ThemeConfig.STYLE_MATERIAL, paletteStyle = style)
                val scheme = ColorEngine.scheme(config.seedColor, style, dark)
                val colors = materialColors(scheme, config, dark)
                assertEquals(1f, colors.inkSubtle.alpha, 0f)
                assertContrast("Material $style canvas dark=$dark", colors.inkSubtle, colors.canvas, 3.1)
                assertContrast("Material $style surface dark=$dark", colors.inkSubtle, colors.surface, 3.1)
            }
        }
    }

    @Test
    fun popoverHonorsPreferredSideWhenContentFits() {
        val anchor = IntRect(20, 240, 60, 280)
        val above = popoverVerticalPlacement(anchor, 800, 120, 460, true, 12, 6, 24)
        val below = popoverVerticalPlacement(anchor, 800, 120, 460, false, 12, 6, 24)
        assertEquals(anchor.top - 6 - 120, above.y)
        assertEquals(anchor.bottom + 6, below.y)
        assertTrue(above.maxHeight >= 120)
        assertTrue(below.maxHeight >= 120)
    }

    @Test
    fun popoverFlipsAndShrinksToTheLargerLandscapeSpace() {
        val anchor = IntRect(20, 110, 60, 150)
        val first = popoverVerticalPlacement(anchor, 300, 276, 460, true, 12, 6)
        assertEquals(132, first.maxHeight)
        val measured = popoverVerticalPlacement(anchor, 300, first.maxHeight, 460, true, 12, 6)
        assertEquals(anchor.bottom + 6, measured.y)
        assertEquals(first.maxHeight, measured.maxHeight)
        assertEquals(300 - 12, measured.y + measured.maxHeight)
    }

    @Test
    fun popoverRespectsKeyboardViewportAndExplicitHeightLimit() {
        val anchor = IntRect(20, 280, 60, 320)
        val keyboard = popoverVerticalPlacement(anchor, 360, 300, 460, false, 12, 6, 24)
        assertEquals(238, keyboard.maxHeight)
        val measured = popoverVerticalPlacement(anchor, 360, keyboard.maxHeight, 460, false, 12, 6, 24)
        assertEquals(36, measured.y)
        assertTrue(measured.y + measured.maxHeight <= 360 - 12)
        val explicit = popoverVerticalPlacement(anchor, 800, 100, 100, true, 12, 6, 24)
        assertEquals(100, explicit.maxHeight)
        assertEquals(anchor.top - 6 - 100, explicit.y)
    }

    @Test
    fun popoverBudgetsRemainBoundedInTinyAndChangingWindows() {
        for (windowHeight in listOf(0, 16, 200, 320, 480, 800)) {
            for (anchorTop in listOf(-40, 0, windowHeight / 2, windowHeight + 40)) {
                for (preferAbove in listOf(false, true)) {
                    val anchor = IntRect(0, anchorTop, 40, anchorTop + 40)
                    var height = minOf(460, (windowHeight - 48).coerceAtLeast(0))
                    repeat(3) {
                        val placement = popoverVerticalPlacement(anchor, windowHeight, height, 460, preferAbove, 12, 6, 24)
                        assertTrue("Height budget is bounded", placement.maxHeight in 0..460)
                        assertTrue("Popup remains inside the viewport", placement.y in 0..windowHeight)
                        height = placement.maxHeight
                    }
                    val stable = popoverVerticalPlacement(anchor, windowHeight, height, 460, preferAbove, 12, 6, 24)
                    assertEquals("Remeasurement converges", height, stable.maxHeight)
                    assertTrue("Measured popup stays on screen", stable.y + height <= windowHeight)
                }
            }
        }
    }

    @Test
    fun inWindowPopoverSideBudgetFitsWithinKeyboardViewportInSinglePass() {
        val anchorAboveIme = IntRect(200, 440, 360, 476)
        val imeViewportHeight = 490
        val budget = computePopoverSideBudget(
            anchorBounds = anchorAboveIme,
            windowHeight = imeViewportHeight,
            maxHeight = 460,
            marginPx = 12,
            gapPx = 6,
            topInsetPx = 24,
        )
        assertEquals(398, budget)
        val placement = popoverVerticalPlacement(anchorAboveIme, imeViewportHeight, budget, 460, true, 12, 6, 24)
        assertEquals(36, placement.y)
        assertTrue(placement.y + budget <= anchorAboveIme.top - 6)
    }

    private fun assertNeutralContrast(name: String, colors: GaliaisColors) {
        for ((surfaceName, background) in listOf("canvas" to colors.canvas, "surface" to colors.surface)) {
            assertContrast("$name ink/$surfaceName", colors.ink, background, 7.0)
            assertContrast("$name inkMuted/$surfaceName", colors.inkMuted, background, 4.5)
            assertContrast("$name inkSubtle/$surfaceName", colors.inkSubtle, background, 3.1)
            assertTrue("$name primary ink stays strongest", ColorEngine.contrastRatio(colors.ink, background) > ColorEngine.contrastRatio(colors.inkMuted, background))
            assertTrue("$name muted ink stays stronger than subtle", ColorEngine.contrastRatio(colors.inkMuted, background) > ColorEngine.contrastRatio(colors.inkSubtle, background))
        }
    }

    private fun assertAccentContrast(name: String, colors: GaliaisColors) {
        assertContrast("$name accent", colors.onAccent, colors.accent, 3.0)
        assertContrast("$name accent container", colors.onAccentContainer, colors.accentContainer, 4.5)
    }

    private fun assertContrast(label: String, foreground: Color, background: Color, minimum: Double) {
        val ratio = ColorEngine.contrastRatio(foreground, background)
        assertTrue("$label: expected at least $minimum:1, got $ratio:1", ratio >= minimum)
    }
}
