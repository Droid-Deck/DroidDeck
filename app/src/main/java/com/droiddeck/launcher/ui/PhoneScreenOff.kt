package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag

/** The phone's own screen while the game is on an external monitor: off on request, and a touch shows it for a while. */
internal object PhoneScreenOff {
    const val PEEK_MS = 10_000L

    fun off(requested: Boolean, gameOnMonitor: Boolean, menuOpen: Boolean, peeking: Boolean): Boolean =
        requested && gameOnMonitor && !menuOpen && !peeking
}

/** Covers the phone while it is off; the first touch only wakes it, so it never presses what is underneath. */
@Composable
internal fun PhoneScreenCover(onWake: () -> Unit) {
    Box(
        Modifier.fillMaxSize().testTag("phone-screen-cover").background(Color.Black).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                    if (event.changes.any { it.pressed && !it.previousPressed }) onWake()
                }
            }
        },
    )
}
