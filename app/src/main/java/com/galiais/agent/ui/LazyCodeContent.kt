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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
    val horizontalScroll = rememberScrollState()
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
            // Deterministic shared row width keeps synchronized horizontalScroll smooth without layout-phase state writes.
            val sharedMinWidthDp = remember(rows, visibleRows, charWidthPx, padding, softWrap) {
                if (softWrap) 0.dp
                else {
                    val src = rows.source
                    var maxCols = 0
                    for (r in 0 until visibleRows) {
                        var cols = 0
                        for (i in rows.start(r) until rows.end(r)) {
                            cols += if (src[i].code > 0x7F) 2 else 1
                        }
                        if (cols > maxCols) maxCols = cols
                    }
                    with(density) { (maxCols * charWidthPx).toDp() } + padding * 2
                }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(vertical = padding)) {
                items(visibleRows, key = { it }, contentType = { "code-row" }) { row ->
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
                                if (softWrap) line.padding(horizontal = padding)
                                else line.horizontalScroll(horizontalScroll).widthIn(min = sharedMinWidthDp).padding(horizontal = padding)
                            })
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
