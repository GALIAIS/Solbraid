package com.galiais.agent.ui.ds

import com.galiais.agent.ui.Text
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G

/** Keep the input order. Minimize row count, then balance the number of choices per row. */
internal fun planChoiceRows(widths: List<Int>, available: Int): List<IntArray> {
    if (widths.isEmpty()) return emptyList()
    val n = widths.size
    val width = available.coerceAtLeast(0)
    val minimum = IntArray(n) { widths[it].coerceIn(0, width) }
    val rows = IntArray(n + 1)
    val cost = IntArray(n + 1)
    val count = IntArray(n)
    for (i in n - 1 downTo 0) {
        var left = width
        rows[i] = Int.MAX_VALUE
        for (j in i until minOf(n, i + 5)) {
            if (minimum[j] > left) break
            left -= minimum[j]
            val size = j + 1 - i
            val total = 1 + rows[j + 1]
            val unevenness = size * size + cost[j + 1]
            if (total < rows[i] || total == rows[i] && unevenness <= cost[i]) {
                rows[i] = total
                cost[i] = unevenness
                count[i] = size
            }
        }
    }
    val result = ArrayList<IntArray>(rows[0])
    var start = 0
    while (start < n) {
        val cells = minimum.copyOfRange(start, start + count[start])
        result.add(cells)
        start += cells.size
    }
    // Equal columns where possible. Reserve only the extra space a long label actually needs.
    for (cells in result) {
        var free = width
        val order = cells.indices.sortedByDescending { cells[it] }
        order.forEachIndexed { rank, index ->
            cells[index] = maxOf(cells[index], free / (cells.size - rank))
            free -= cells[index]
        }
    }
    return result
}

@Composable
internal fun <T> SolChoiceGrid(
    options: List<Pair<T, String>>,
    isSelected: (T) -> Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    multiple: Boolean = false,
    compact: Boolean = false,
    onSelect: (T) -> Unit,
) {
    if (options.isEmpty()) return
    val g = G
    val d = D
    val track = remember(g, d) { resolveSolSegmentedTokens(g, d) }
    val shape = d.segmentedShape
    val cell = d.segmentedInnerShape
    val normal = rememberSolToneColors(SolTone.Neutral, SolButtonVariant.Ghost, enabled)
    val selectedVariant = if (multiple || d.buttonStyle == "tonal_soft") {
        SolButtonVariant.Tonal
    } else SolButtonVariant.Solid
    val active = rememberSolToneColors(SolTone.Accent, selectedVariant, enabled)
    val selected = if (enabled) active else active.copy(border = g.borderStrong)
    val style = (if (compact) SolTextRole.ActionSmall else SolTextRole.Action).style()
    val visualHeight = if (compact) SolControlSpec.ChoiceGridCompactHeight else SolControlSpec.ChoiceGridItemHeight
    Layout(
        modifier = modifier.fillMaxWidth()
            .then(if (multiple) Modifier else Modifier.selectableGroup())
            .background(track.trackBg, shape)
            .border(d.hairline, track.trackBorder, shape)
            .padding(2.dp),
        content = {
            options.forEach { (value, label) ->
                key(value) {
                    val checked = isSelected(value)
                    SolActionSurface(
                        modifier = Modifier,
                        visualModifier = Modifier.padding(2.dp)
                            .defaultMinSize(minHeight = visualHeight),
                        onClick = { onSelect(value) },
                        state = SolActionState(enabled, loading = false),
                        colors = if (checked) selected else normal,
                        shape = cell, feedback = SolActionFeedback.Select,
                        pressedScale = 0.96f,
                        padding = PaddingValues(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 4.dp else 5.dp),
                        gap = 5.dp, role = if (multiple) Role.Checkbox else Role.RadioButton, selected = checked,
                    ) { foreground ->
                        if (multiple) SolCheckboxVisual(checked, enabled)
                        Text(
                            label, style = style, color = foreground.value, textAlign = TextAlign.Center,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val minWidth = (if (compact) SolControlSpec.ChoiceGridCompactMinWidth else SolControlSpec.ChoiceGridMinWidth).roundToPx()
        val minRowHeight = (visualHeight + 4.dp).roundToPx()
        val widths = measurables.map { maxOf(minWidth, it.maxIntrinsicWidth(Constraints.Infinity)) }
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else maxOf(constraints.minWidth, widths.sum())
        val plan = planChoiceRows(widths, width)
        var index = 0
        val rows = plan.map { cells ->
            cells.map { cellWidth ->
                measurables[index++].measure(Constraints.fixedWidth(cellWidth))
            }
        }
        val heights = rows.map { row -> maxOf(minRowHeight, row.maxOf { it.height }) }
        layout(width, constraints.constrainHeight(heights.sum())) {
            var top = 0
            rows.forEachIndexed { rowIndex, row ->
                var left = 0
                for (item in row) {
                    item.placeRelative(left, top + (heights[rowIndex] - item.height) / 2)
                    left += item.width
                }
                top += heights[rowIndex]
            }
        }
    }
}
