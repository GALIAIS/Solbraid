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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun LazyCodeContent(text: AnnotatedString, modifier: Modifier, baseSize: Float, padding: Dp, softWrap: Boolean) {
    val indexed by rememberRetainedBackgroundValue<Pair<AnnotatedString, TextLineIndex>?>(null, Unit, text) {
        val context = currentCoroutineContext()
        text to TextLineIndex.build(text.text, checkCancelled = { context.ensureActive() })
    }
    var expanded by remember { mutableStateOf(false) }
    val rows = indexed?.second
    val displayedText = indexed?.first ?: text
    Column(modifier.fillMaxWidth()) {
        if (rows == null) {
            Text("正在准备文本…", color = G.codeMuted, modifier = Modifier.padding(padding))
        } else {
            val visibleRows = if (expanded) rows.size else minOf(80, rows.size)
            val digits = rows.lineCount.toString().length
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), contentPadding = PaddingValues(vertical = padding)) {
                items(visibleRows) { row ->
                    Row(Modifier.fillMaxWidth()) {
                        if (D.codeLineNumbers && !softWrap) {
                            Text(if (rows.isContinuation(row)) "↳" else rows.lineNumber(row).toString(),
                                fontFamily = Mono, fontSize = D.codeSize(baseSize), lineHeight = D.codeSize(baseSize * 1.52f),
                                textAlign = TextAlign.End, color = G.codeMuted,
                                modifier = Modifier.padding(start = padding, end = 4.dp).width((digits * baseSize * 0.7f + 8).dp))
                        }
                        Text(displayedText.subSequence(rows.start(row), rows.end(row)),
                            fontFamily = Mono, fontSize = D.codeSize(baseSize), lineHeight = D.codeSize(baseSize * 1.52f),
                            softWrap = softWrap,
                            modifier = Modifier.weight(1f).let { if (softWrap) it else it.horizontalScroll(rememberScrollState()) }
                                .padding(horizontal = padding))
                    }
                }
            }
            if (rows.size > 80) {
                Hairline()
                Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(10.dp), horizontalArrangement = Arrangement.Center) {
                    Text(if (expanded) "收起长文本" else "展开全部 ${rows.lineCount} 行", color = G.accent)
                }
            }
        }
    }
}
