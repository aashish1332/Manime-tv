package me.desidubanime.tv.ui.common

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/**
 * The D-pad focus lift, done in the DRAW phase.
 *
 * tv-material's Card `scale` runs a 150 ms tween and hands the animated value
 * to `Modifier.graphicsLayer(...)` as an argument. That is a COMPOSITION read:
 * every frame of the lift recomposes the entire card — poster, scrim, badges,
 * caption — for each of the two tiles whose focus changed, and the recomposition
 * of the Surface around it. On a TV box that is exactly the stutter the viewer
 * feels when pressing D-pad: two full tiles re-composed inside a 16.7 ms frame
 * budget that is already drawing a scaled bitmap.
 *
 * This applies the same lift through the graphicsLayer LAMBDA form, which reads
 * the animated value in the draw phase. The tween then only updates a layer
 * transform: no recomposition, no relayout, one invalidated layer per card.
 *
 * 150 ms matches tv-material's own SurfaceScaleTokens, so the lift looks
 * exactly as it did before.
 */
@Composable
fun Modifier.focusLift(
    focused: State<Boolean>,
    focusedScale: Float = 1.07f,
): Modifier {
    val scale by animateFloatAsState(
        targetValue = if (focused.value) focusedScale else 1f,
        animationSpec = tween(durationMillis = 150),
        label = "focusLift",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
