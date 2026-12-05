package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.FileDiff

@Composable
internal fun InlineDiffList(changes: List<FileDiff>, inlineCompact: Boolean = true) {
    if (changes.size <= 3) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            changes.forEach { DiffView(it, inlineCompact = inlineCompact) }
        }
    } else {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(changes, key = { idx, d -> "${d.path}:$idx" }, contentType = { _, _ -> "diff" }) { _, diff ->
                DiffView(diff, inlineCompact = inlineCompact)
            }
        }
    }
}
