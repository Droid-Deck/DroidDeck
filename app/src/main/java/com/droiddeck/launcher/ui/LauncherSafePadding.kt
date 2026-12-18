package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color

internal fun Modifier.launcherSafePadding(insets: FullscreenSafeInsets): Modifier =
    windowInsetsPadding(WindowInsets(insets.left, insets.top, insets.right, insets.bottom))

internal fun Modifier.launcherSafeBands(insets: FullscreenSafeInsets, color: Color): Modifier = drawBehind {
    if (insets.top > 0) drawRect(color, size = androidx.compose.ui.geometry.Size(size.width, insets.top.toFloat()))
    if (insets.bottom > 0) drawRect(color,
        topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - insets.bottom),
        size = androidx.compose.ui.geometry.Size(size.width, insets.bottom.toFloat()))
    if (insets.left > 0) drawRect(color, size = androidx.compose.ui.geometry.Size(insets.left.toFloat(), size.height))
    if (insets.right > 0) drawRect(color,
        topLeft = androidx.compose.ui.geometry.Offset(size.width - insets.right, 0f),
        size = androidx.compose.ui.geometry.Size(insets.right.toFloat(), size.height))
}
