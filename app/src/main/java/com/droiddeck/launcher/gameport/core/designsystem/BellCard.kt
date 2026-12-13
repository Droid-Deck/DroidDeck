package com.droiddeck.launcher.gameport.core.designsystem

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/BellCard.kt

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentEnforcement
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The card of a bell: a title with its cross, then [content] one line after another, under the bell with an arrow on its top edge pointing at it. [arrowOffsetPx] is how far the bell's
 * centre is from the right edge of the card, or from its left edge when [arrowOnLeft]. A longer list scrolls under the title instead of being cut. The game page and the home use it.
 */
@Composable
fun BellCard(
    title: String,
    closeLabel: String,
    arrowOffsetPx: Float,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    arrowOnLeft: Boolean = false,
    maxHeight: Dp = Dp.Unspecified,
    minWidth: Dp = 0.dp,
    maxWidth: Dp = 420.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalBackdropColors.current.toList()
    val arrowHeight = 11.dp
    val offset = with(LocalDensity.current) { arrowOffsetPx.toDp() }
    // One shape for the card and its arrow: the edge is drawn once, all around, so nothing separates the arrow from the card.
    val bubble = remember(offset, arrowOnLeft) { BubbleShape(corner = 16.dp, arrowWidth = 22.dp, arrowHeight = arrowHeight, arrowOffset = offset, arrowOnLeft = arrowOnLeft) }
    // The buttons keep the size they are given: without it the cross grows to the 48 dp Android keeps for a finger and sticks out of the card (the game page switches it off for its whole header).
    CompositionLocalProvider(LocalMinimumInteractiveComponentEnforcement provides false) {
    Column(
        // At least as wide as the arrow's place needs: the arrow stands on the straight part of the top edge, never on the rounded corner.
        modifier
            .widthIn(min = maxOf(minWidth, offset + 36.dp), max = maxOf(maxWidth, minWidth, offset + 36.dp))
            .width(IntrinsicSize.Max)
            .background(Brush.linearGradient(colors), bubble)
            .background(GlassFill, bubble)
            .border(1.dp, GlassBorder, bubble)
            .padding(start = 12.dp, end = 12.dp, top = arrowHeight + 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            GlassIconButton(onClick = onClose, modifier = Modifier.size(28.dp)) { Icon(Icons.Filled.Close, contentDescription = closeLabel, modifier = Modifier.size(16.dp)) }
        }
        // The title and its cross stay in view; the lines scroll under them when there are more than the card can show.
        Column(
            Modifier.heightIn(max = if (maxHeight == Dp.Unspecified) Dp.Infinity else maxHeight - arrowHeight - 52.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            content = content,
        )
    }
    }
}

/** A rounded card with a small arrow on its top edge, [arrowOffset] from the right edge (the left one when [arrowOnLeft]) to the arrow's centre, as one outline. */
private class BubbleShape(
    private val corner: Dp,
    private val arrowWidth: Dp,
    private val arrowHeight: Dp,
    private val arrowOffset: Dp,
    private val arrowOnLeft: Boolean,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val r = with(density) { corner.toPx() }
        val aw = with(density) { arrowWidth.toPx() }
        val ah = with(density) { arrowHeight.toPx() }
        val offset = with(density) { arrowOffset.toPx() }
        val centre = if (arrowOnLeft) offset else size.width - offset
        val top = ah
        val path = Path().apply {
            moveTo(r, top)
            lineTo(centre - aw / 2f, top)
            lineTo(centre, 0f)
            lineTo(centre + aw / 2f, top)
            lineTo(size.width - r, top)
            arcTo(Rect(size.width - 2 * r, top, size.width, top + 2 * r), -90f, 90f, false)
            lineTo(size.width, size.height - r)
            arcTo(Rect(size.width - 2 * r, size.height - 2 * r, size.width, size.height), 0f, 90f, false)
            lineTo(r, size.height)
            arcTo(Rect(0f, size.height - 2 * r, 2 * r, size.height), 90f, 90f, false)
            lineTo(0f, top + r)
            arcTo(Rect(0f, top, 2 * r, top + 2 * r), 180f, 90f, false)
            close()
        }
        return Outline.Generic(path)
    }
}
