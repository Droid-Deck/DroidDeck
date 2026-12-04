package com.droiddeck.launcher.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest

private const val DRESS_DELAY_MS = 60
private const val DRESS_STEP_MS = 50
private const val DRESS_ITEM_MS = 260
private const val DRESS_MS = DRESS_STEP_MS * 2 + DRESS_ITEM_MS

/** The labels on a card's art, which come in one after another once the art is back from its page. */
internal class CardDressing {
    val progress = Animatable(1f)

    fun item(index: Int): Float =
        FastOutSlowInEasing.transform(((progress.value * DRESS_MS - index * DRESS_STEP_MS) / DRESS_ITEM_MS).coerceIn(0f, 1f))
}

@Composable
internal fun rememberCardDressing(key: String): CardDressing {
    val dressing = remember(key) { CardDressing() }
    LaunchedEffect(dressing) {
        snapshotFlow { StoresMotion.flying == key }.collectLatest { away ->
            if (away) dressing.progress.snapTo(0f)
            else if (dressing.progress.value < 1f) dressing.progress.animateTo(1f, Motion.tw(DRESS_MS, DRESS_DELAY_MS, LinearEasing))
        }
    }
    return dressing
}

internal fun Modifier.dress(dressing: CardDressing, index: Int): Modifier = graphicsLayer {
    val shown = dressing.item(index)
    alpha = shown
    translationY = (1f - shown) * 6.dp.toPx()
}
