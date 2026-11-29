package com.galiais.agent.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A new input gets its own state; cancelled work cannot publish a previous document. */
@Composable
internal fun <T> rememberBackgroundValue(
    initialValue: T,
    vararg keys: Any?,
    calculate: suspend () -> T,
): State<T> {
    val result = remember(*keys) { mutableStateOf(initialValue) }
    LaunchedEffect(result) { result.value = withContext(Dispatchers.Default) { calculate() } }
    return result
}

/** Streaming views keep their last complete frame while computing the next one, scoped to its owner. */
@Composable
internal fun <T> rememberRetainedBackgroundValue(
    initialValue: T,
    identity: Any?,
    vararg keys: Any?,
    calculate: suspend () -> T,
): State<T> {
    val result = remember(identity) { mutableStateOf(initialValue) }
    val mutex = remember(identity) { kotlinx.coroutines.sync.Mutex() }
    LaunchedEffect(result, *keys) {
        result.value = withContext(Dispatchers.Default) {
            mutex.lock()
            try { calculate() } finally { mutex.unlock() }
        }
    }
    return result
}
