package com.galiais.agent.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 零依赖感知色彩引擎：基于 OKLCH 按真实相对亮度求解色调与色域裁剪，
 * 保证文字/背景对比度在所有主题与深浅模式下严格达标。
 */
object ColorEngine {
    data class Lch(val l: Double, val c: Double, val h: Double)

    private fun toLinear(c: Double): Double = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    private fun toGamma(c: Double): Double = if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1.0 / 2.4) - 0.055

    fun toOklch(argb: Long): Lch {
        val r = toLinear(((argb shr 16) and 0xFFL) / 255.0)
        val g = toLinear(((argb shr 8) and 0xFFL) / 255.0)
        val b = toLinear((argb and 0xFFL) / 255.0)
        val l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        val okL = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s
        val okA = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s
        val okB = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
        val hue = Math.toDegrees(atan2(okB, okA)).let { if (it < 0) it + 360 else it }
        return Lch(okL, sqrt(okA * okA + okB * okB), hue)
    }

    private fun oklchToLinear(l: Double, c: Double, h: Double): DoubleArray {
        val rad = Math.toRadians(h)
        val a = c * cos(rad)
        val b = c * sin(rad)
        val l1 = (l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m1 = (l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s1 = (l - 0.0894841775 * a - 1.2914855480 * b).pow(3)
        return doubleArrayOf(
            4.0767416621 * l1 - 3.3077115913 * m1 + 0.2309699292 * s1,
            -1.2684380046 * l1 + 2.6097574011 * m1 - 0.3413193965 * s1,
            -0.0041960863 * l1 - 0.7034186147 * m1 + 1.7076147010 * s1,
        )
    }

    private fun inGamut(rgb: DoubleArray): Boolean = rgb.all { it >= -1e-4 && it <= 1.0001 }

    /** 在给定亮度与色相下取不超过 [c] 的最大可显示彩度。 */
    private fun fit(l: Double, c: Double, h: Double): DoubleArray {
        val direct = oklchToLinear(l, c, h)
        if (inGamut(direct)) return direct
        var lo = 0.0
        var hi = c
        repeat(16) {
            val mid = (lo + hi) / 2
            if (inGamut(oklchToLinear(l, mid, h))) lo = mid else hi = mid
        }
        return oklchToLinear(l, lo, h)
    }

    private fun luminance(rgb: DoubleArray): Double =
        0.2126 * rgb[0].coerceIn(0.0, 1.0) + 0.7152 * rgb[1].coerceIn(0.0, 1.0) + 0.0722 * rgb[2].coerceIn(0.0, 1.0)

    private fun yFromTone(t: Double): Double = if (t > 8.0) ((t + 16.0) / 116.0).pow(3) else t / 903.2962963

    private fun toColor(rgb: DoubleArray): Color = Color(
        red = toGamma(rgb[0].coerceIn(0.0, 1.0)).toFloat(),
        green = toGamma(rgb[1].coerceIn(0.0, 1.0)).toFloat(),
        blue = toGamma(rgb[2].coerceIn(0.0, 1.0)).toFloat(),
    )

    /** 求解指定色相、目标彩度与亮度阶（0~100）的颜色。 */
    fun tone(hue: Double, chroma: Double, tone: Double): Color {
        if (tone <= 0.0) return Color.Black
        if (tone >= 100.0) return Color.White
        val target = yFromTone(tone)
        var l = Math.cbrt(target)
        var rgb = fit(l, chroma, hue)
        repeat(6) {
            val current = luminance(rgb)
            if (current > 1e-9) {
                l = (l * Math.cbrt(target / current)).coerceIn(0.0, 1.0)
                rgb = fit(l, chroma, hue)
            }
        }
        return toColor(rgb)
    }

    fun relativeLuminance(color: Color): Double {
        fun ch(v: Float) = toLinear(v.toDouble())
        return 0.2126 * ch(color.red) + 0.7152 * ch(color.green) + 0.0722 * ch(color.blue)
    }

    /** WCAG 2.1 contrast for opaque sRGB foreground/background tokens. */
    fun contrastRatio(fg: Color, bg: Color): Double {
        val foreground = relativeLuminance(fg)
        val background = relativeLuminance(bg)
        return (maxOf(foreground, background) + 0.05) / (minOf(foreground, background) + 0.05)
    }

    /**
     * Finds the nearest passing OKLCH lightness, leaving compliant colors untouched.
     * Hue and chroma are retained; chroma is reduced only when required by the sRGB gamut.
     * If the preferred direction cannot pass, tries the other direction. An unattainable
     * ratio returns whichever endpoint offers the strongest contrast.
     */
    fun ensureTextContrast(
        color: Color,
        against: Color,
        minRatio: Double = 4.55,
        preferDarker: Boolean,
    ): Color {
        require(minRatio in 1.0..21.0) { "Contrast ratio must be between 1 and 21" }
        if (contrastRatio(color, against) >= minRatio) return color
        val source = toOklch(color.toArgb().toLong())

        fun solve(darker: Boolean): Color? {
            var failingLightness = source.l
            var passingLightness = if (darker) 0.0 else 1.0
            var passingColor = toColor(fit(passingLightness, source.c, source.h))
            if (contrastRatio(passingColor, against) < minRatio) return null
            repeat(20) {
                val lightness = (failingLightness + passingLightness) / 2.0
                val candidate = toColor(fit(lightness, source.c, source.h))
                if (contrastRatio(candidate, against) >= minRatio) {
                    passingLightness = lightness
                    passingColor = candidate
                } else {
                    failingLightness = lightness
                }
            }
            return passingColor
        }

        return solve(preferDarker) ?: solve(!preferDarker)
            ?: if (contrastRatio(Color.Black, against) >= contrastRatio(Color.White, against)) Color.Black else Color.White
    }

    class TonalPalette(private val hue: Double, private val chroma: Double) {
        private val cache = HashMap<Int, Color>()
        fun tone(t: Int): Color = cache.getOrPut(t) { tone(hue, chroma, t.toDouble()) }
    }
}
