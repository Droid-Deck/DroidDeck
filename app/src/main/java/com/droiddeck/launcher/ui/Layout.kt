package com.droiddeck.launcher.ui

import androidx.compose.runtime.getValue

import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp


val NarrowPaneWidth = 520.dp

val LocalNarrowPane = compositionLocalOf { false }

@Composable
internal fun isNarrowScreen(): Boolean = LocalConfiguration.current.screenWidthDp < 600

internal class PaneCutout(val left: Dp = 0.dp, val top: Dp = 0.dp, val right: Dp = 0.dp)

internal val LocalPaneCutout = compositionLocalOf { PaneCutout() }

@Composable
internal fun paneCutout(besideRail: Boolean): PaneCutout {
    val cutout = WindowInsets.displayCutout
    val direction = LocalLayoutDirection.current
    val ltr = direction == LayoutDirection.Ltr
    return with(LocalDensity.current) {
        PaneCutout(
            left = if (besideRail && ltr) 0.dp else cutout.getLeft(this, direction).toDp(),
            top = cutout.getTop(this).toDp(),
            right = if (besideRail && !ltr) 0.dp else cutout.getRight(this, direction).toDp(),
        )
    }
}

internal fun Modifier.underCutout(cutout: PaneCutout): Modifier = layout { measurable, constraints ->
    val left = cutout.left.roundToPx()
    val top = cutout.top.roundToPx()
    val page = measurable.measure(Constraints.fixed(constraints.maxWidth + left + cutout.right.roundToPx(), constraints.maxHeight + top))
    layout(constraints.maxWidth, constraints.maxHeight) { page.place(-left, -top) }
}

internal fun Modifier.clearOfCutout(cutout: PaneCutout): Modifier =
    absolutePadding(left = cutout.left, top = cutout.top, right = cutout.right)

internal fun Modifier.clipToPane(cutout: PaneCutout): Modifier = drawWithContent {
    clipRect(-cutout.left.toPx(), -cutout.top.toPx(), size.width + cutout.right.toPx(), size.height) { this@drawWithContent.drawContent() }
}

internal class EdgeShade(val top: Dp = 0.dp, val left: Dp = 0.dp, val right: Dp = 0.dp)

internal val LocalEdgeShade = compositionLocalOf { EdgeShade() }

private val ShadeTop = 60.dp
private val ShadeTopLow = 36.dp
private val ShadeSide = 76.dp

// [cameraAtStart]: 0..1, how far the camera beside a see-through tab rail gets the side fade too.
internal fun edgeShade(tall: Boolean, fullscreen: Boolean, ltr: Boolean, cameraAtStart: Float = 0f): EdgeShade = when {
    tall -> EdgeShade(top = ShadeTop)
    else -> {
        val start = ShadeSide * cameraAtStart
        EdgeShade(top = if (fullscreen) 0.dp else ShadeTopLow, left = if (ltr) start else ShadeSide, right = if (ltr) ShadeSide else start)
    }
}

internal fun DrawScope.drawEdgeShade(shade: EdgeShade, background: Color, area: Size = size, strength: Float = 1f) {
    val color = if (background.luminance() > 0.5f) background else Color.Black
    val stops = arrayOf(
        0f to color.copy(alpha = strength), 0.35f to color.copy(alpha = 0.62f * strength),
        0.7f to color.copy(alpha = 0.2f * strength), 1f to color.copy(alpha = 0f),
    )
    val top = shade.top.toPx()
    val left = shade.left.toPx()
    val right = shade.right.toPx()
    if (top > 0f) drawRect(Brush.verticalGradient(*stops, startY = 0f, endY = top), size = Size(area.width, top))
    if (left > 0f) drawRect(Brush.horizontalGradient(*stops, startX = 0f, endX = left), size = Size(left, area.height))
    if (right > 0f) drawRect(
        Brush.horizontalGradient(*stops, startX = area.width, endX = area.width - right),
        topLeft = Offset(area.width - right, 0f), size = Size(right, area.height),
    )
}

@Composable
internal fun Modifier.railGround(color: Color): Modifier {
    val cutout = WindowInsets.displayCutout
    return drawBehind {
        val ltr = layoutDirection == LayoutDirection.Ltr
        val beside = (if (ltr) cutout.getLeft(this, layoutDirection) else cutout.getRight(this, layoutDirection)).toFloat()
        drawRect(color, Offset(if (ltr) -beside else 0f, 0f), Size(size.width + beside, size.height))
    }
}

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

