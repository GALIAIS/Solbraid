package com.galiais.agent.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import com.galiais.agent.ui.ds.SolMotionTokens
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

/** 轻提示的显示时长。 */
enum class SnackbarDuration {
    Short,
    Long,
    Indefinite,
}

enum class SnackbarResult {
    Dismissed,
    ActionPerformed,
}

@Stable
interface SnackbarVisuals {
    val message: String
    val actionLabel: String?
    val withDismissAction: Boolean
    val duration: SnackbarDuration
}

@Stable
interface SnackbarData {
    val visuals: SnackbarVisuals
    fun performAction()
    fun dismiss()
}

@Stable
class SnackbarHostState {
    private val mutex = Mutex()

    var currentSnackbarData: SnackbarData? by mutableStateOf(null)
        private set

    suspend fun showSnackbar(
        message: String,
        actionLabel: String? = null,
        withDismissAction: Boolean = false,
        duration: SnackbarDuration = if (actionLabel == null) SnackbarDuration.Short else SnackbarDuration.Indefinite,
    ): SnackbarResult = showSnackbar(
        SnackbarVisualsImpl(
            message = message,
            actionLabel = actionLabel,
            withDismissAction = withDismissAction,
            duration = duration,
        ),
    )

    suspend fun showSnackbar(visuals: SnackbarVisuals): SnackbarResult = mutex.withLock {
        try {
            suspendCancellableCoroutine { continuation ->
                currentSnackbarData = SnackbarDataImpl(visuals, continuation)
            }
        } finally {
            currentSnackbarData = null
        }
    }

    private data class SnackbarVisualsImpl(
        override val message: String,
        override val actionLabel: String?,
        override val withDismissAction: Boolean,
        override val duration: SnackbarDuration,
    ) : SnackbarVisuals

    private class SnackbarDataImpl(
        override val visuals: SnackbarVisuals,
        private val continuation: CancellableContinuation<SnackbarResult>,
    ) : SnackbarData {
        override fun performAction() {
            if (continuation.isActive) continuation.resume(SnackbarResult.ActionPerformed)
        }

        override fun dismiss() {
            if (continuation.isActive) continuation.resume(SnackbarResult.Dismissed)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SnackbarDataImpl) return false
            return visuals == other.visuals && continuation == other.continuation
        }

        override fun hashCode(): Int = 31 * visuals.hashCode() + continuation.hashCode()
    }
}

@Composable
fun SnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    snackbar: @Composable (SnackbarData) -> Unit,
) {
    val currentData = hostState.currentSnackbarData
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(currentData) {
        if (currentData != null) {
            val baseMs = when (currentData.visuals.duration) {
                SnackbarDuration.Indefinite -> Long.MAX_VALUE
                SnackbarDuration.Long -> 10_000L
                SnackbarDuration.Short -> 4_000L
            }
            val durationMs = if (baseMs == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                accessibilityManager?.calculateRecommendedTimeoutMillis(
                    originalTimeoutMillis = baseMs,
                    containsIcons = true,
                    containsText = true,
                    containsControls = currentData.visuals.actionLabel != null,
                ) ?: baseMs
            }
            if (durationMs != Long.MAX_VALUE) {
                delay(durationMs)
                currentData.dismiss()
            }
        }
    }

    val reducedMotion = LocalReducedMotion.current
    val enterMs = SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reducedMotion)
    val exitMs = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, reducedMotion)
    Box(modifier = modifier) {
        AnimatedContent(
            targetState = currentData,
            transitionSpec = {
                if (reducedMotion) {
                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                } else {
                    (fadeIn(tween(enterMs)) + slideInVertically(tween(enterMs)) { it / 3 }) togetherWith
                        (fadeOut(tween(exitMs)) + slideOutVertically(tween(exitMs)) { it / 4 })
                }
            },
            label = "solSnackbarHost",
        ) { data ->
            if (data != null) {
                snackbar(data)
            }
        }
    }
}
