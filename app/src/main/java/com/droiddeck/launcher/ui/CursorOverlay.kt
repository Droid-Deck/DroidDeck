package com.droiddeck.launcher.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke

@Composable
fun CursorOverlay(
    positionOf: () -> Offset, visible: Boolean, scale: Float,
    image: ImageBitmap? = null, hotX: Float = 0f, hotY: Float = 0f, imageScale: Float = 1f, cursorScale: Float = 1f,
) {
    if (!visible) return
    Canvas(modifier = Modifier.fillMaxSize()) {
        val position = positionOf()
        if (image != null) {
            val effectiveImageScale = imageScale * cursorScale
            val w = (image.width * effectiveImageScale).toInt().coerceAtLeast(1)
            val h = (image.height * effectiveImageScale).toInt().coerceAtLeast(1)
            drawImage(
                image,
                dstOffset = androidx.compose.ui.unit.IntOffset(
                    (position.x - hotX * effectiveImageScale).toInt(), (position.y - hotY * effectiveImageScale).toInt()),
                dstSize = androidx.compose.ui.unit.IntSize(w, h),
                filterQuality = FilterQuality.Low,
            )
            return@Canvas
        }
        val s = 11f * scale * cursorScale
        val path = Path().apply {
            moveTo(position.x, position.y)
            lineTo(position.x, position.y + s * 1.45f)
            lineTo(position.x + s * 0.36f, position.y + s * 1.12f)
            lineTo(position.x + s * 0.62f, position.y + s * 1.62f)
            lineTo(position.x + s * 0.84f, position.y + s * 1.52f)
            lineTo(position.x + s * 0.58f, position.y + s * 1.02f)
            lineTo(position.x + s * 1.02f, position.y + s * 1.02f)
            close()
        }
        drawPath(path, Color.White)
        drawPath(path, Color(0xFF1B0730), style = Stroke(width = 1.5f * scale * cursorScale))
    }
}
