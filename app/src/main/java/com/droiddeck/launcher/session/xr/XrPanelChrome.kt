package com.droiddeck.launcher.session.xr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.dp

/**
 * The frame of a floating panel: the content, a bar under it to grab it by with one button at its
 * left end, a corner grip to resize it, and the dot where a controller points. Its sizes match [XrUnits].
 */
@Composable
internal fun XrPanelChrome(
    cursor: State<Pair<Float, Float>?>,
    button: XrPanelButton?,
    resizable: Boolean,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Box(Modifier.fillMaxSize().clip(shape).background(colors.background).border(1.dp, Color(0x33FFFFFF), shape)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(start = 10.dp, top = 10.dp, end = 10.dp)) { content() }
            Row(
                Modifier.fillMaxWidth().height(52.dp).background(colors.surfaceVariant.copy(alpha = 0.6f))
                    .padding(end = if (button != null) 104.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (button != null) Box(Modifier.width(104.dp), contentAlignment = Alignment.CenterStart) {
                    IconButton(onClick = button.onClick, modifier = Modifier.padding(start = 8.dp).size(44.dp)) {
                        Icon(button.icon, button.label, tint = colors.onSurface)
                    }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Box(Modifier.width(72.dp).height(6.dp).clip(CircleShape).background(colors.onSurface.copy(alpha = 0.35f)))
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
        cursor.value?.let { (x, y) ->
            val density = LocalDensity.current
            Canvas(Modifier.fillMaxSize()) {
                val radius = with(density) { 7.dp.toPx() }
                drawCircle(Color(0xCC1E9EFF), radius, Offset(x, y))
                drawCircle(Color.White, radius, Offset(x, y), style = Stroke(with(density) { 2.dp.toPx() }))
            }
        }
    }
}

internal class XrPanelButton(val icon: ImageVector, val label: String, val onClick: () -> Unit)

internal val XrCollapseIcon get() = Icons.Outlined.Remove
