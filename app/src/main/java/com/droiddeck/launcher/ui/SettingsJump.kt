package com.droiddeck.launcher.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced

/** The row a settings search result opens, so the page it lands on can scroll to it and flash it. */
internal object SettingsJump {
    class Target(val label: String, val at: Long = SystemClock.uptimeMillis())

    var target: Target? by mutableStateOf(null)

    fun to(label: String) { target = Target(label) }
}

private const val JUMP_WINDOW_MS = 5_000L

/** False in the search results, whose rows carry the same labels as the rows they open. */
internal val LocalSearchTargets = staticCompositionLocalOf { true }

/** How far a page has to be scrolled to show a row in its middle, or as near to it as the page's ends allow. */
internal fun centeredScroll(rowTop: Float, rowHeight: Float, page: Float, content: Float): Float =
    (rowTop + rowHeight / 2f - page / 2f).coerceIn(0f, (content - page).coerceAtLeast(0f))

/** The part of the page to show around a row to have it in the middle, relative to the row. Null when nothing around it scrolls. */
private fun pageAround(row: LayoutCoordinates): Rect? {
    var content = row
    while (true) {
        val page = content.parentCoordinates ?: return null
        if (content.size.height > page.size.height) {
            val top = content.localPositionOf(row, Offset.Zero).y
            val height = page.size.height.toFloat()
            val from = centeredScroll(top, row.size.height.toFloat(), height, content.size.height.toFloat()) - top
            return Rect(0f, from, row.size.width.toFloat(), from + height)
        }
        content = page
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.searchTarget(label: String): Modifier {
    val pal = LocalPalette.current
    val flash = remember { Animatable(0f) }
    val reveal = remember { BringIntoViewRequester() }
    val row = remember { arrayOfNulls<LayoutCoordinates>(1) }
    var claimed by remember { mutableStateOf<SettingsJump.Target?>(null) }
    val target = SettingsJump.target.takeIf { LocalSearchTargets.current }
    if (target != null && target.label == label) SideEffect {
        if (SettingsJump.target === target) {
            SettingsJump.target = null
            if (SystemClock.uptimeMillis() - target.at <= JUMP_WINDOW_MS) claimed = target
        }
    }
    claimed?.let { mine ->
        LaunchedEffect(mine) {
            withFrameNanos { }
            reveal.scrollIntoView(row[0]?.takeIf { it.isAttached }?.let(::pageAround))
            repeat(2) {
                flash.animateTo(1f, tween(220))
                flash.animateTo(0f, tween(420))
            }
            claimed = null
        }
    }
    return bringIntoViewRequester(reveal).onPlaced { row[0] = it }.drawBehind {
        if (flash.value > 0f) drawRect(pal.signal.copy(alpha = 0.28f * flash.value))
    }
}
