package com.galiais.agent.ui.ds

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Text
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.R
import com.galiais.agent.ui.AmbientAnimationClock
import com.galiais.agent.ui.yarnStamp
import com.galiais.agent.ui.G
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.rememberAmbientAnimationActive
import com.galiais.agent.ui.rememberAmbientElapsedMsState

enum class SolTextRole {
    Display, Heading, Title, Subtitle, Body, Supporting, Caption, Metadata,
    Code, CodeCaption, CodeBody, CodeHeading, CodeDisplay, Keycap, Action, ActionSmall, ActionLarge;

    @Composable
    internal fun style(): TextStyle = with(SolTheme.typography) {
        when (this@SolTextRole) {
            Display -> headlineSmall
            Heading -> titleMedium
            Title, Subtitle -> titleSmall
            Metadata -> labelSmall.copy(fontFeatureSettings = "tnum")
            Code -> bodySmall.copy(fontFamily = Mono)
            CodeCaption -> labelSmall.copy(fontFamily = Mono, fontFeatureSettings = "tnum")
            CodeBody -> bodyMedium.copy(fontFamily = Mono)
            CodeDisplay -> titleLarge.copy(fontFamily = Mono, fontFeatureSettings = "tnum")
            CodeHeading -> titleMedium.copy(fontFamily = Mono, fontFeatureSettings = "tnum")
            Keycap -> labelLarge.copy(fontFamily = Mono)
            Body -> bodyMedium
            Supporting -> bodySmall
            Caption, ActionSmall -> labelSmall
            Action -> labelMedium
            ActionLarge -> labelLarge
        }
    }

    internal val emphasis: FontWeight?
        get() = when (this) {
            Display, Heading, Title, Action, ActionSmall, ActionLarge -> FontWeight.SemiBold
            else -> null
        }
}

@Composable
fun SolText(
    text: String,
    role: SolTextRole,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    weight: FontWeight? = role.emphasis,
    textAlign: TextAlign? = null,
) {
    val muted = role == SolTextRole.Supporting || role == SolTextRole.Caption || role == SolTextRole.Metadata
    Text(
        text = text,
        modifier = modifier,
        style = role.style(),
        fontWeight = weight,
        textAlign = textAlign,
        color = if (color != Color.Unspecified) color else if (muted) G.inkMuted else G.ink,
        maxLines = maxLines.coerceAtLeast(1),
        softWrap = maxLines > 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** A label and an optional description share the available width. */
@Composable
fun SolLabelBlock(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    titleRole: SolTextRole = SolTextRole.Title,
    subtitleRole: SolTextRole = SolTextRole.Supporting,
    titleLines: Int = 1,
    subtitleLines: Int = 2,
    gap: Dp = 2.dp,
    enabled: Boolean = true,
    titleWeight: FontWeight? = titleRole.emphasis,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        SolText(title, titleRole, color = if (enabled) G.ink else G.inkSubtle, maxLines = titleLines, weight = titleWeight)
        if (!subtitle.isNullOrBlank()) SolText(subtitle, subtitleRole, maxLines = subtitleLines)
    }
}

internal fun normalizedSolProgress(progress: Float?): Float? =
    progress?.takeIf(Float::isFinite)?.coerceIn(0f, 1f)

/** A null or unknown value indicates waiting. A real zero has no filled segment. */
@Composable
fun SolProgressArc(
    color: Color = G.accent,
    size: Dp = 14.dp,
    progress: Float? = null,
    strokeWidth: Dp = 1.9.dp,
    modifier: Modifier = Modifier,
    animateWaiting: Boolean = true,
    decorative: Boolean = false,
    trackColor: Color = color.copy(alpha = color.alpha * 0.24f),
) {
    val target = normalizedSolProgress(progress)
    val ball = if (target == null) yarnStamp(R.drawable.sol_yarn_ball, color) else null
    val animate = rememberAmbientAnimationActive(active = target == null && animateWaiting)
    val clock = if (animate) rememberAmbientElapsedMsState(smoothMotion = true, active = true) else null
    val value = if (target != null) {
        animateFloatAsState(
            target, tween(SolMotionTokens.resolveDuration(SolMotionTokens.NAV_MS, LocalReducedMotion.current)),
            label = "solArcProgress",
        )
    } else null
    val state = when {
        decorative -> Modifier
        target == null -> Modifier.progressSemantics()
        else -> Modifier.progressSemantics(target)
    }
    Canvas(
        modifier.size(size).then(state).then(
            if (clock == null) Modifier else Modifier.graphicsLayer {
                rotationZ = AmbientAnimationClock.phaseOf(clock.value, 950) * 360f
            },
        ),
    ) {
        if (this.size.minDimension <= 0f) return@Canvas
        val width = strokeWidth.toPx().takeIf { it.isFinite() && it > 0f } ?: return@Canvas
        if (ball != null) {
            ball.draw(this, center, this.size.minDimension)
            return@Canvas
        }
        val stroke = Stroke(width = width.coerceAtMost(this.size.minDimension * 0.5f), cap = StrokeCap.Round)
        val arc = Size(this.size.width - stroke.width, this.size.height - stroke.width)
        val origin = Offset(stroke.width / 2f, stroke.width / 2f)
        drawArc(trackColor, 0f, 360f, false, origin, arc, style = stroke)
        val sweep = value?.value?.times(360f) ?: 115f
        if (sweep > 0f) drawArc(color, -90f, sweep, false, origin, arc, style = stroke)
    }
}
