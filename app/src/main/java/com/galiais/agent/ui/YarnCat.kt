package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.galiais.agent.R
import kotlinx.coroutines.launch

/** The wordmark can shrink when the toolbar has plugin actions. Keep the cat at its original aspect ratio. */
@Composable
internal fun YarnWordmark(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Image(painterResource(R.drawable.sol_yarn_mark), null, Modifier.size(33.dp, 29.dp))
        Image(
            painterResource(R.drawable.sol_yarn_signature),
            contentDescription = APP_NAME,
            modifier = Modifier.size(102.dp, 29.dp),
            colorFilter = ColorFilter.tint(G.ink),
        )
    }
}

@Composable
internal fun YarnKitten(modifier: Modifier, playful: Boolean = false) {
    val canPlay = playful && !LocalReducedMotion.current && LocalPageAnimationsActive.current
    val reaction = if (canPlay) {
        val lift = remember { Animatable(0f) }
        val scope = rememberCoroutineScope()
        Modifier
            .clickable(
                interactionSource = null,
                indication = null,
                role = Role.Button,
                onClickLabel = "逗猫",
            ) {
                if (!lift.isRunning) scope.launch {
                    lift.animateTo(0f, keyframes {
                        durationMillis = 420
                        -0.15f at 54 using FastOutSlowInEasing
                        1f at 176 using FastOutSlowInEasing
                        -0.10f at 320 using FastOutSlowInEasing
                    })
                }
            }
            .graphicsLayer {
                transformOrigin = TransformOrigin(0.5f, 0.9f)
                translationY = -size.height * 0.075f * lift.value
                rotationZ = -6f * lift.value
            }
    } else Modifier
    Image(
        painterResource(R.drawable.sol_yarn_kitten),
        contentDescription = if (canPlay) "线团猫" else null,
        modifier = modifier.then(reaction),
    )
}

/** Leave the reading column clear. Both edges reuse a single, size-capped vector. */
@Composable
internal fun Modifier.yarnTrail(): Modifier {
    val trail = painterResource(R.drawable.sol_yarn_trail)
    val g = G
    return drawWithCache {
        val w = minOf(144.dp.toPx(), size.width * 0.36f, size.height * 0.40f)
        val stamp = Size(w, w * 88f / 168f)
        val tint = ColorFilter.tint(g.ink)
        val opacity = if (g.dark) 0.055f else 0.045f
        onDrawBehind {
            if (w > 0f) {
                translate(top = size.height * 0.72f) {
                    with(trail) { draw(stamp, alpha = opacity, colorFilter = tint) }
                }
                translate(left = size.width, top = minOf(size.height * 0.09f, 68.dp.toPx())) {
                    scale(-1f, 1f, pivot = Offset.Zero) {
                        with(trail) { draw(stamp, alpha = opacity, colorFilter = tint) }
                    }
                }
            }
        }
    }
}

/** 控件仅在尺寸和位置变化时重绘，颜色滤镜随画笔缓存。 */
internal class YarnStamp(private val painter: Painter, color: Color) {
    private val tint = ColorFilter.tint(color)

    fun draw(scope: DrawScope, at: Offset, side: Float) = with(scope) {
        if (side > 0f) {
            translate(at.x - side / 2f, at.y - side / 2f) {
                with(painter) { draw(Size(side, side), colorFilter = tint) }
            }
        }
    }
}

@Composable
internal fun yarnStamp(@DrawableRes resource: Int, tint: Color): YarnStamp? {
    if (!D.yarnCat) return null
    val painter = painterResource(resource)
    return remember(painter, tint) { YarnStamp(painter, tint) }
}
