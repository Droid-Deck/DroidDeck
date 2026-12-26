package com.droiddeck.launcher.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalFoundationApi::class)
internal suspend fun BringIntoViewRequester.scrollIntoView(area: Rect? = null) {
    try {
        bringIntoView(area)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalStateException) {
    }
}
