package com.droiddeck.launcher.session.xr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The frame of a floating panel: the content, a bar under it to grab it by with up to two buttons at
 * its left end, a corner grip to resize it, and the dot where a controller points. Its sizes match [XrUnits].
 */
@Composable
internal fun XrPanelChrome(
    cursor: State<List<Pair<Float, Float>>>,
    buttons: List<XrPanelButton>,
    resizable: Boolean,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Box(Modifier.fillMaxSize().clip(shape).background(colors.background).border(1.dp, Color(0x33FFFFFF), shape)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(start = 10.dp, top = 10.dp, end = 10.dp)) {
                CompositionLocalProvider(LocalXrPointers provides cursor) { content() }
            }
            Box(
                Modifier.fillMaxWidth().height(52.dp).background(colors.surfaceVariant.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.width(72.dp).height(6.dp).clip(CircleShape).background(colors.onSurface.copy(alpha = 0.35f)))
                if (buttons.isNotEmpty()) Row(
                    Modifier.align(Alignment.CenterStart).width(XrUnits.BAR_BUTTONS_DP.dp).padding(start = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    buttons.take(2).forEach { button ->
                        if (button.icon != null) IconButton(onClick = button.onClick, modifier = Modifier.size(44.dp)) {
                            Icon(button.icon, button.label, tint = colors.onSurface)
                        } else TextButton(onClick = button.onClick, modifier = Modifier.height(40.dp), contentPadding = PaddingValues(horizontal = 10.dp)) {
                            Text(button.label, color = colors.onSurface, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                }
            }
        }
        if (resizable) Canvas(Modifier.align(Alignment.BottomEnd).padding(6.dp).size(28.dp)) {
            val stroke = Stroke(width = 3.dp.toPx())
            for (step in 1..3) {
                val inset = size.width * step / 4f
                drawLine(Color(0x99FFFFFF), Offset(size.width, inset), Offset(inset, size.height), stroke.width)
            }
        }
        val density = LocalDensity.current
        Canvas(Modifier.fillMaxSize()) {
            val radius = with(density) { 7.dp.toPx() }
            for ((x, y) in cursor.value) {
                drawCircle(Color(0xCC1E9EFF), radius, Offset(x, y))
                drawCircle(Color.White, radius, Offset(x, y), style = Stroke(with(density) { 2.dp.toPx() }))
            }
        }
    }
}

/** Where each laser meets the panel, in the panel's pixels; null off a floating panel. */
internal val LocalXrPointers = staticCompositionLocalOf<State<List<Pair<Float, Float>>>?> { null }

/**
 * Whether a laser rests on the element the returned [Modifier] is put on, for both controllers at
 * once, where a mouse hover has room for one. False off a floating panel.
 */
@Composable
internal fun rememberXrPointed(): Pair<Modifier, State<Boolean>> {
    val pointers = LocalXrPointers.current
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val pointed = remember(pointers) {
        derivedStateOf { pointers != null && pointers.value.any { (x, y) -> bounds.contains(Offset(x, y)) } }
    }
    return Modifier.onGloballyPositioned { bounds = it.boundsInWindow() } to pointed
}

/** With no [icon] the button shows [label] itself, for a short word such as a keyboard mode. */
internal class XrPanelButton(val icon: ImageVector?, val label: String, val onClick: () -> Unit)

internal val XrCollapseIcon get() = Icons.Outlined.Remove
