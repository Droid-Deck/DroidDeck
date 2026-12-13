package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/PerformanceShortcut.kt

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Deblur
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.droiddeck.launcher.gameport.core.designsystem.BellCard
import com.droiddeck.launcher.gameport.core.designsystem.GlassIconButton
import com.droiddeck.launcher.gameport.core.designsystem.KindBlue
import com.droiddeck.launcher.gameport.core.designsystem.PerformanceGreen
import com.droiddeck.launcher.gameport.core.designsystem.PerformanceTeal
import com.droiddeck.launcher.gameport.core.designsystem.SharpnessPink

/**
 * The button of the game page that says the image size or the frame rate was changed for this game, or that it is sharpened ([sharpening], in words), and leads to the Performance page. Pointing at it (a mouse, or a controller's ray)
 * opens a small card under it with what was changed. [resolution] is the percentage of the screen (0 when it was not changed), [sizes] the image that gives for one eye when known, and [refresh] the rate in Hz (0 when it was not changed).
 */
@Composable
fun PerformanceShortcut(resolution: Int, sizes: Pair<Int, Int>?, refresh: Int, onClick: () -> Unit, enabled: Boolean, fill: Brush, modifier: Modifier = Modifier, sharpening: String? = null) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var closed by remember { mutableStateOf(false) }
    // The cross of the card keeps it away until the pointer has left the button and come back.
    if (!hovered && closed) closed = false
    Box(modifier.hoverable(source)) {
        GlassIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(40.dp).background(fill, CircleShape)) {
            Icon(Icons.Filled.Speed, contentDescription = stringResource(R.string.gp_gameperf_button), tint = PerformanceTeal)
        }
        if (hovered && !closed) {
            // The arrow stands on the straight part of the card's top edge, never on its rounded corner: 32 dp in from the right edge, so the card reaches that far, less the button's own
            // half, past the button's right edge.
            val density = LocalDensity.current
            val gap = with(density) { 6.dp.roundToPx() }
            val margin = with(density) { 8.dp.roundToPx() }
            val arrow = with(density) { ARROW_FROM_RIGHT.toPx() }
            val position = remember(gap, margin, arrow) {
                object : PopupPositionProvider {
                    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
                        IntOffset((anchorBounds.center.x + arrow.toInt() - popupContentSize.width).coerceAtLeast(margin), anchorBounds.bottom + gap)
                }
            }
            Popup(popupPositionProvider = position, properties = PopupProperties(focusable = false)) {
                BellCard(
                    title = stringResource(R.string.gp_gameperf_hover_title),
                    closeLabel = stringResource(R.string.gp_gameperf_hover_close),
                    arrowOffsetPx = arrow,
                    onClose = { closed = true },
                    minWidth = 220.dp,
                    maxWidth = 280.dp,
                ) {
                    // The colours are the Performance page's: the image size keeps its blue on its icon, the frame rate is green, the values themselves stay white.
                    if (resolution != 0) {
                        TunedLine(KindBlue, stringResource(R.string.gp_gameperf_hover_resolution), stringResource(R.string.gp_gameperf_hover_percent, resolution), Color.White, Icons.Filled.AspectRatio)
                        if (sizes != null) Text(
                            stringResource(R.string.gp_gameperf_hover_size, sizes.first, sizes.second),
                            Modifier.padding(start = 20.dp, bottom = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (refresh != 0) TunedLine(PerformanceGreen, stringResource(R.string.gp_gameperf_hover_refresh), stringResource(R.string.gp_gameperf_hover_hertz, refresh), PerformanceGreen, Icons.Filled.Speed)
                    if (sharpening != null) TunedLine(SharpnessPink, stringResource(R.string.gp_gameperf_sharpening), sharpening, SharpnessPink, Icons.Filled.Deblur)
                }
            }
        }
    }
}

/** One changed setting: the setting's own icon in its colour, the same as on the Performance page, its name, and its value in [valueColor]. */
@Composable
private fun TunedLine(tint: Color, name: String, value: String, valueColor: Color, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(Modifier.padding(horizontal = 4.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Color.White)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = valueColor)
    }
}

private val ARROW_FROM_RIGHT = 32.dp
