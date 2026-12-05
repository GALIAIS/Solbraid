package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Small lists keep their natural height; data-sized lists get a finite, lazy viewport. */
@Composable
internal fun <T> ScrollableItems(
    entries: List<T>,
    maxHeight: Dp = 360.dp,
    gap: Dp = 8.dp,
    key: ((T) -> Any)? = null,
    contentType: ((T) -> Any?) = { "item" },
    content: @Composable (T) -> Unit,
) {
    if (entries.size <= 8) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
            entries.forEach { content(it) }
        }
    } else {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = maxHeight), verticalArrangement = Arrangement.spacedBy(gap)) {
            items(entries, key = key, contentType = contentType) { content(it) }
        }
    }
}
