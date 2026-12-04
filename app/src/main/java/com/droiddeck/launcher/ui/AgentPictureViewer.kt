package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import kotlin.math.abs

private const val MAX_ZOOM = 5f
private const val TAP_ZOOM = 2.5f

/**
 * A picture over the whole window: pinch or double-tap to zoom, drag to pan. A tap, a swipe down,
 * Back or B close it. It is a popup, not a dialog, because the pet's chat lives in an overlay window,
 * which has no activity token to show a dialog with.
 */
@Composable
internal fun PictureViewer(model: Any, description: String?, onDismiss: () -> Unit) {
    Popup(
        alignment = Alignment.Center, onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = false),
    ) {
        var size by remember { mutableStateOf(IntSize.Zero) }
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        fun clamp(o: Offset, s: Float): Offset {
            val x = size.width * (s - 1f) / 2f
            val y = size.height * (s - 1f) / 2f
            return Offset(o.x.coerceIn(-x, x), o.y.coerceIn(-y, y))
        }
        val fade = if (scale == 1f && size.height > 0) (1f - abs(offset.y) / size.height * 2f).coerceIn(0.3f, 1f) else 1f
        Box(
            Modifier.fillMaxSize().onSizeChanged { size = it }.background(Color.Black.copy(alpha = 0.94f * fade))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = { at ->
                            if (scale > 1f) { scale = 1f; offset = Offset.Zero } else {
                                scale = TAP_ZOOM
                                offset = clamp((Offset(size.width / 2f, size.height / 2f) - at) * (TAP_ZOOM - 1f), TAP_ZOOM)
                            }
                        },
                        onTap = { if (scale == 1f) onDismiss() },
                    )
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (zoom != 1f || pan != Offset.Zero) {
                                val next = (scale * zoom).coerceIn(1f, MAX_ZOOM)
                                offset = if (next > 1f) clamp(offset * (next / scale) + pan, next) else Offset(0f, offset.y + pan.y)
                                scale = next
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                        if (scale == 1f) {
                            if (abs(offset.y) > size.height / 6f) onDismiss() else offset = Offset.Zero
                        }
                    }
                },
        ) {
            AsyncImage(
                model = model, contentDescription = description, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                },
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)),
            ) {
                Icon(Icons.Outlined.Close, stringResource(R.string.common_close), tint = Color.White)
            }
        }
    }
}
