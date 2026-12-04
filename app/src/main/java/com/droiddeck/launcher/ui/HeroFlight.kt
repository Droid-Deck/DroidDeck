package com.droiddeck.launcher.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

internal const val ARRIVE_MS = 570
private const val ARRIVE_STEP_MS = 45
private const val ARRIVE_ITEM_MS = 300

/**
 * A card's art on its way to or from the top of its page. The page draws it between its ground and its items, which fade
 * on their own: the ground during the flight, the items one after another as the art lands.
 */
internal class HeroFlight(active: Boolean) {
    var active by mutableStateOf(active)
    var landed by mutableStateOf(!active)
    val ground = Animatable(if (active) 0f else 1f)
    val items = Animatable(if (active) 0f else 1f)

    /** Draws the art into a layer at the given place in the root. */
    var paint: (DrawScope.(Offset) -> Unit)? = null

    fun groundAlpha(): Float = if (active) ground.value else 1f
    fun heroAlpha(): Float = if (active && !landed) 0f else 1f
    fun item(index: Int): Float = if (!active) 1f else arrival(items.value, index)
}

internal fun arrival(progress: Float, index: Int): Float =
    FastOutSlowInEasing.transform(((progress * ARRIVE_MS - index * ARRIVE_STEP_MS) / ARRIVE_ITEM_MS).coerceIn(0f, 1f))

internal val LocalHeroFlight = compositionLocalOf<HeroFlight?> { null }

@Composable
internal fun Modifier.arrive(index: Int): Modifier {
    val flight = LocalHeroFlight.current ?: return this
    return graphicsLayer {
        val shown = flight.item(index)
        alpha = shown
        translationY = (1f - shown) * 14.dp.toPx()
        // An offscreen layer would cut off glows outside the item until it is opaque.
        compositingStrategy = if (shown < 1f) CompositingStrategy.ModulateAlpha else CompositingStrategy.Auto
    }
}
