package com.galiais.agent.ui.ds

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.GaliaisColors
import com.galiais.agent.ui.GaliaisDesign

@Immutable
internal data class SolSurfaceTokens(val background: Color, val border: Color?, val width: Dp)

/** A custom card fill only has a border when the caller requests one. */
internal fun resolveSolSurfaceTokens(
    g: GaliaisColors,
    d: GaliaisDesign,
    role: SolSurfaceRole,
    flat: Boolean,
    container: Color = Color.Unspecified,
    border: Color = Color.Unspecified,
): SolSurfaceTokens {
    fun surface(bg: Color, edge: Color?, width: Dp = d.borderWidth) = SolSurfaceTokens(
        background = if (container == Color.Unspecified) bg else container,
        border = if (border == Color.Unspecified) edge else border,
        width = width,
    )
    val hardware = d.cardStyle == "hardware_tactile"
    val elevated = if (g.dark) g.surfaceElevated else Color.White
    val defaultBorder = g.border.copy(alpha = if (g.dark) 0.86f else 0.80f)
    val width = if (hardware) 1.25.dp else d.borderWidth
    val edge = when {
        hardware -> g.borderStrong
        flat -> g.border.copy(alpha = if (g.dark) 0.78f else 0.72f)
        else -> defaultBorder
    }
    when (role) {
        SolSurfaceRole.Canvas -> return surface(g.canvas, null, width)
        SolSurfaceRole.Code -> return surface(g.codeBg, g.codeBorder, width)
        SolSurfaceRole.Subtle -> return surface(g.surfaceSubtle, g.border.copy(alpha = if (g.dark) 0.62f else 0.56f), width)
        SolSurfaceRole.Filled -> return surface(g.surfaceFilled, edge.takeUnless { d.cardStyle == "filled" }, width)
        SolSurfaceRole.Elevated -> return surface(elevated, edge, width)
        SolSurfaceRole.Card -> Unit
    }
    if (container != Color.Unspecified) return surface(container, null)
    if (flat) {
        val fill = when (d.cardStyle) {
            "filled", "grouped_expressive" -> g.surfaceFilled
            else -> lerp(g.surface, g.surfaceSubtle, if (g.dark) 0.40f else 0.35f)
        }
        return if (hardware) surface(fill, g.borderStrong.copy(alpha = 0.85f), 1.dp)
        else surface(fill, g.border.copy(alpha = if (g.dark) 0.78f else 0.72f), 0.65.dp)
    }
    return when (d.cardStyle) {
        "filled" -> surface(g.surfaceFilled, null, d.hairline)
        "grouped_expressive" -> surface(g.surfaceFilled, g.border.copy(alpha = if (g.dark) 0.45f else 0.52f), d.hairline)
        "outlined" -> surface(g.canvas, g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.64f), 1.dp)
        "elevated" -> surface(elevated, g.borderStrong.copy(alpha = if (g.dark) 0.68f else 0.60f), 0.9.dp)
        "hardware_tactile" -> surface(g.surface, g.borderStrong, 1.25.dp)
        else -> surface(g.surface, defaultBorder)
    }
}
