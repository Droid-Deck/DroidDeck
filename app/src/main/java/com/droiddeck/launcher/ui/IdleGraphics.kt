package com.droiddeck.launcher.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** Longer than the ten seconds Android's renderer keeps an unused surface at the least. */
private const val SETTLE_MS = 11_000L

/** The renderer keeps everything used since the hundredth frame before the last one. */
private const val FRAMES = 110

/**
 * Has Android's renderer drop the surfaces the launcher and the menus no longer use. It does so only as frames are
 * drawn, and a game leaves this window still, so they would stay in memory for as long as it runs.
 */
@Composable
internal fun ReleaseIdleGraphics(idle: Boolean) {
    val lifecycle = LocalLifecycleOwner.current
    var frame by remember { mutableIntStateOf(0) }
    LaunchedEffect(idle, lifecycle) {
        frame = 0
        if (idle) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(SETTLE_MS)
            for (i in 1..FRAMES) withFrameNanos { frame = i }
            frame = 0
        }
    }
    Canvas(Modifier.size(1.dp)) { if (frame > 0) drawRect(Color(0f, 0f, 0f, if (frame % 2 == 0) 0.004f else 0.008f)) }
}
