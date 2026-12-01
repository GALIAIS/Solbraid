package com.galiais.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun LazyCodeContent(
    text: AnnotatedString,
    modifier: Modifier,
    baseSize: Float,
    padding: Dp,
    softWrap: Boolean,
    maxHeight: Dp = 420.dp,
    initiallyExpanded: Boolean = false,
) {
    val indexed by rememberRetainedBackgroundValue<Pair<AnnotatedString, TextLineIndex>?>(null, Unit, text) {
        val context = currentCoroutineContext()
        text to TextLineIndex.build(text.text, checkCancelled = { context.ensureActive() })
    }
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    val horizontalScroll = rememberScrollState()
    val fontSize = D.codeSize(baseSize)
    val lineHeight = D.codeSize(baseSize * 1.52f)
    var widestLinePx by remember(fontSize, padding) { mutableIntStateOf(0) }
    val rows = indexed?.second
    val displayedText = indexed?.first ?: text
    Column(modifier.fillMaxWidth().heightIn(max = maxHeight)) {
        if (rows == null) {
            Text("正在准备文本…", color = G.codeMuted, modifier = Modifier.padding(padding))
        } else {
            val visibleRows = if (expanded) rows.size else minOf(80, rows.size)
            val digits = rows.lineCount.toString().length
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(vertical = padding)) {
                items(visibleRows) { row ->
                    Row(Modifier.fillMaxWidth()) {
                        if (D.codeLineNumbers && !softWrap) {
                            Text(if (rows.isContinuation(row)) "↳" else rows.lineNumber(row).toString(),
                                fontFamily = Mono, fontSize = fontSize, lineHeight = lineHeight,
                                textAlign = TextAlign.End, color = G.codeMuted,
                                modifier = Modifier.padding(start = padding, end = 4.dp).width((digits * baseSize * 0.7f + 8).dp))
                        }
                        Text(displayedText.subSequence(rows.start(row), rows.end(row)),
                            fontFamily = Mono, fontSize = fontSize, lineHeight = lineHeight,
                            softWrap = softWrap,
                            color = G.codeInk,
                            modifier = Modifier.weight(1f).let { line ->
                                if (softWrap) line else line.horizontalScroll(horizontalScroll).layout { measurable, constraints ->
                                    val placeable = measurable.measure(constraints)
                                    // Equal scroll extents keep short rows from clamping the shared offset.
                                    widestLinePx = maxOf(widestLinePx, placeable.width)
                                    layout(widestLinePx.coerceIn(constraints.minWidth, constraints.maxWidth), placeable.height) {
                                        placeable.placeRelative(0, 0)
                                    }
                                }
                            }
                                .padding(horizontal = padding))
                    }
                }
            }
            if (rows.size > 80) {
                Hairline()
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.padding(10.dp), horizontalArrangement = Arrangement.Center) {
                    Text(if (expanded) "收起长文本" else "展开全部 ${rows.lineCount} 行", color = G.accent)
                }
            }
        }
    }
}
