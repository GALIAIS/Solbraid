package com.galiais.agent.ui.ds

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.LayoutDirection
import com.galiais.agent.ui.GaliaisMotion
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun slideTabIndicator(from: Float, target: Int, reduced: Boolean): Boolean =
    !reduced && target >= 0 && from >= 0f && from != target.toFloat()

/** Keep the indicator moving across a jump. Only the target receives selected semantics. */
@Composable
internal fun rememberTabIndicator(index: Int, count: Int, reduced: Boolean): State<Float> {
    val position = remember(count, reduced) { Animatable(index.toFloat()) }
    val slide = remember(position, index) { slideTabIndicator(position.value, index, reduced) }
    LaunchedEffect(position, index) {
        if (slide) {
            val duration = if (abs(index - position.value) > 1f) SolMotionTokens.TAB_CONTENT_MS else SolMotionTokens.MICRO_MS
            position.animateTo(index.toFloat(), tween(duration, easing = GaliaisMotion.NavEasing))
        } else {
            position.snapTo(index.toFloat())
        }
    }
    return if (slide) position.asState() else rememberUpdatedState(index.toFloat())
}

internal fun tabSlotLeft(start: Float, width: Float, container: Float, direction: LayoutDirection): Float =
    if (direction == LayoutDirection.Rtl) container - start - width else start

internal class SolVariableTabGeometry {
    var lefts = FloatArray(0)
    var widths = FloatArray(0)
    var selectedBounds by mutableStateOf(IntRange.EMPTY)
        private set

    fun updateSelection(index: Int) {
        selectedBounds = if (index in lefts.indices && index in widths.indices) {
            val start = lefts[index].roundToInt()
            start until start + widths[index].roundToInt()
        } else IntRange.EMPTY
    }
}

/** All dimensions are measured from logical start, as in horizontalScroll and placeRelative. */
internal fun tabRevealOffset(bounds: IntRange, offset: Int, viewport: Int, max: Int): Int {
    if (bounds.isEmpty() || viewport <= 0 || max <= 0 || max == Int.MAX_VALUE) return offset
    val start = bounds.first
    val end = bounds.last + 1
    return when {
        end - start > viewport -> offset.coerceIn(start, end - viewport)
        start < offset -> start
        end > offset + viewport -> end - viewport
        else -> offset
    }.coerceIn(0, max)
}

@Composable
internal fun rememberTabScroll(geometry: SolVariableTabGeometry, reduced: Boolean): ScrollState {
    val scroll = rememberScrollState()
    val bounds = geometry.selectedBounds
    LaunchedEffect(bounds, scroll.viewportSize, scroll.maxValue, reduced) {
        val target = tabRevealOffset(bounds, scroll.value, scroll.viewportSize, scroll.maxValue)
        if (target != scroll.value) {
            if (reduced || abs(target - scroll.value) > scroll.viewportSize) scroll.scrollTo(target)
            else scroll.animateScrollTo(target, tween(SolMotionTokens.MICRO_MS, easing = GaliaisMotion.NavEasing))
        }
    }
    return scroll
}
