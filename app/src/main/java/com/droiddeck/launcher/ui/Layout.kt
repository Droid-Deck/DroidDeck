package com.droiddeck.launcher.ui

import androidx.compose.runtime.getValue

import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp


val NarrowPaneWidth = 520.dp

val LocalNarrowPane = compositionLocalOf { false }

@Composable
internal fun isNarrowScreen(): Boolean = LocalConfiguration.current.screenWidthDp < 600

@Composable
internal fun LauncherLayout(
    bottomNavigation: Boolean, divider: Color, modifier: Modifier = Modifier,
    navigation: @Composable () -> Unit, content: @Composable () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.remember { FloatingTabs.load(context) }
    val morph = androidx.compose.animation.core.animateFloatAsState(if (FloatingTabs.on) 1f else 0f, Motion.tw(420), label = "railMorph")
    RailFrost.morphState = morph
    val frosted by androidx.compose.runtime.remember { androidx.compose.runtime.derivedStateOf { FloatingTabs.on || morph.value > 0f } }
    Layout(modifier = modifier, content = {
        Box(if (frosted) Modifier.frostSource() else Modifier) { content() }
        Box(Modifier.background(divider))
        Box { navigation() }
    }) { children, constraints ->
        val f = morph.value
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val margin = (RailFrost.Margin.toPx() * f).roundToInt()
        val nav = children[2].measure(Constraints(
            minWidth = if (bottomNavigation) (width - 2 * margin).coerceAtLeast(0) else 0, maxWidth = (width - if (bottomNavigation) 2 * margin else 0).coerceAtLeast(0),
            minHeight = if (bottomNavigation) 0 else (height - 2 * margin).coerceAtLeast(0),
            maxHeight = if (bottomNavigation) height else (height - 2 * margin).coerceAtLeast(0),
        ))
        val thick = if (bottomNavigation) nav.height else nav.width
        val line = if (thick == 0) 0 else (1.dp.toPx() * (1f - f)).roundToInt()
        val docked = if (thick == 0) 0 else ((thick + line) * (1f - f)).roundToInt()
        val room = if (thick == 0) 0 else ((thick + 2 * margin) * f).roundToInt()
        RailFrost.room(
            start = if (bottomNavigation) 0.dp else room.toDp(),
            bottom = if (bottomNavigation) room.toDp() else 0.dp,
        )
        val pane = children[0].measure(Constraints.fixed(
            if (bottomNavigation) width else (width - docked).coerceAtLeast(0),
            if (bottomNavigation) (height - docked).coerceAtLeast(0) else height,
        ))
        val edge = children[1].measure(Constraints.fixed(if (bottomNavigation) width else line, if (bottomNavigation) line else height))
        layout(width, height) {
            if (bottomNavigation) {
                pane.placeRelative(0, 0)
                edge.placeRelative(0, pane.height)
                nav.placeRelative((width - nav.width) / 2, height - nav.height - margin)
            } else {
                pane.placeRelative(docked, 0)
                edge.placeRelative(nav.width, 0)
                nav.placeRelative(margin, (height - nav.height) / 2)
            }
        }
    }
}

