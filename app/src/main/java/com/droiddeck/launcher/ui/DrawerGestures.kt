package com.droiddeck.launcher.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** A Quest has no system Back gesture, so a laser drag in from the right edge stands in for it. */
@Composable
internal fun DrawerEdgeSwipe(onBack: () -> Unit) {
    val density = LocalDensity.current
    val threshold = with(density) { 48.dp.toPx() }
    val strip = with(density) { 12.toDp() }
    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.CenterRight) {
        Box(
            Modifier.fillMaxHeight().width(strip).testTag("drawer-edge")
                .pointerInput(Unit) {
                    var travelled = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { travelled = 0f },
                        onDragEnd = { if (travelled <= -threshold) onBack() },
                    ) { change, amount ->
                        change.consume()
                        travelled += amount
                    }
                },
        )
    }
}

@Composable
internal fun DrawerCornerTap(onOpen: () -> Unit) {
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout), contentAlignment = Alignment.TopEnd) {
        Box(
            Modifier.size(64.dp).testTag("drawer-corner")
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onOpen() }) },
        )
    }
}
