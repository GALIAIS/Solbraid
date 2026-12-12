package com.galiais.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private data class LineIndexCacheEntry(val source: String, val index: TextLineIndex)

private const val MAX_LINE_INDEX_CACHE_ENTRIES = 32
private val textLineIndexCache = object : LinkedHashMap<Int, LineIndexCacheEntry>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, LineIndexCacheEntry>?): Boolean =
        size > MAX_LINE_INDEX_CACHE_ENTRIES
}

private fun lineIndexCacheKey(source: String): Int = source.hashCode() * 31 + source.length

private fun peekOrBuildShortLineIndex(source: String): TextLineIndex? {
    val key = lineIndexCacheKey(source)
    synchronized(textLineIndexCache) { textLineIndexCache[key] }?.let { hit ->
        if (hit.source == source) return hit.index
    }
    if (source.length > 32_000) return null
    val built = TextLineIndex.build(source)
    synchronized(textLineIndexCache) { textLineIndexCache[key] = LineIndexCacheEntry(source, built) }
    return built
}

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
    val syncRows = remember(text.text) { peekOrBuildShortLineIndex(text.text) }
    val indexed = if (syncRows != null) {
        text to syncRows
    } else {
        rememberRetainedBackgroundValue<Pair<AnnotatedString, TextLineIndex>?>(null, Unit, text) {
            val context = currentCoroutineContext()
            val built = TextLineIndex.build(text.text, checkCancelled = { context.ensureActive() })
            synchronized(textLineIndexCache) {
                textLineIndexCache[lineIndexCacheKey(text.text)] = LineIndexCacheEntry(text.text, built)
            }
            text to built
        }.value
    }
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    val fontSize = D.codeSize(baseSize)
    val lineHeight = D.codeSize(baseSize * 1.52f)
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val charWidthPx = remember(fontSize, density) {
        textMeasurer.measure("M", TextStyle(fontFamily = Mono, fontSize = fontSize)).size.width.coerceAtLeast(1)
    }
    val rows = indexed?.second
    val displayedText = indexed?.first ?: text
    Column(modifier.fillMaxWidth().heightIn(max = maxHeight)) {
        if (rows == null) {
            Text("正在准备文本…", color = G.codeMuted, modifier = Modifier.padding(padding))
        } else {
            val visibleRows = if (expanded) rows.size else minOf(80, rows.size)
            val digits = rows.lineCount.toString().length
            val showGutter = D.codeLineNumbers && !softWrap
            val gutterWidth = (digits * baseSize * 0.7f + 8).dp
            val gutterDividerOffset = if (showGutter) padding + gutterWidth + 4.dp else 0.dp
            val estimatedWidthPx = remember(rows, visibleRows, charWidthPx, padding, softWrap, density) {
                if (softWrap) 0
                else {
                    val src = rows.source
                    val limit = minOf(visibleRows, 1_500)
                    var maxCols = 0
                    for (r in 0 until limit) {
                        val len = rows.end(r) - rows.start(r)
                        if (len <= 0 || len > MAX_SYNC_PAN_LINE_CHARS) continue
                        val cols = estimateTextDisplayColumns(src, rows.start(r), rows.end(r))
                        if (cols > maxCols) maxCols = cols
                    }
                    maxCols * charWidthPx + with(density) { (padding * 2).roundToPx() }
                }
            }
            val hController = remember(rows.source) { SyncedHorizontalScrollController(estimatedWidthPx) }
            SideEffect {
                if (!softWrap) hController.updateEstimatedContentWidth(estimatedWidthPx)
            }
            LaunchedEffect(softWrap) {
                if (softWrap) hController.reset()
            }
            val scrollTrackColor = if (G.dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.07f)
            val scrollThumbColor = if (G.dark) Color.White.copy(alpha = 0.34f) else Color.Black.copy(alpha = 0.28f)
            val bottomPad = if (!softWrap) padding + 6.dp else padding
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .syncedHorizontalContainer(
                        controller = hController,
                        enabled = !softWrap,
                        gutterDividerOffset = gutterDividerOffset,
                        surfaceColor = G.codeBg,
                        isDark = G.dark,
                        trackColor = scrollTrackColor,
                        thumbColor = scrollThumbColor,
                    ),
            ) {
                LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(top = padding, bottom = bottomPad)) {
                    items(visibleRows, key = { it }, contentType = { "code-row" }) { row ->
                        Row(Modifier.fillMaxWidth()) {
                            if (showGutter) {
                                Text(
                                    if (rows.isContinuation(row)) "↳" else rows.lineNumber(row).toString(),
                                    fontFamily = Mono,
                                    fontSize = fontSize,
                                    lineHeight = lineHeight,
                                    textAlign = TextAlign.End,
                                    color = G.codeMuted,
                                    modifier = Modifier.padding(start = padding, end = 4.dp).width(gutterWidth),
                                )
                            }
                            val lineText = displayedText.subSequence(rows.start(row), rows.end(row))
                            if (softWrap || lineText.length > MAX_SYNC_PAN_LINE_CHARS) {
                                Text(
                                    lineText,
                                    fontFamily = Mono,
                                    fontSize = fontSize,
                                    lineHeight = lineHeight,
                                    softWrap = true,
                                    color = G.codeInk,
                                    modifier = Modifier.weight(1f).padding(horizontal = padding),
                                )
                            } else {
                                Box(Modifier.weight(1f).syncedHorizontalViewport(hController)) {
                                    Text(
                                        lineText,
                                        fontFamily = Mono,
                                        fontSize = fontSize,
                                        lineHeight = lineHeight,
                                        softWrap = false,
                                        maxLines = 1,
                                        color = G.codeInk,
                                        modifier = Modifier.padding(horizontal = padding),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (rows.size > 80) {
                Hairline()
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.padding(10.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                    Text(if (expanded) "收起长文本" else "展开全部 ${rows.lineCount} 行", color = G.accent)
                }
            }
        }
    }
}
