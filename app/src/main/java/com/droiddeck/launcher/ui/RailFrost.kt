package com.droiddeck.launcher.ui

import kotlin.math.roundToInt
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.border
import androidx.compose.foundation.relocation.bringIntoViewResponder
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.offset
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal object FloatingTabs {
    var on by mutableStateOf(false)
        private set

    fun load(context: android.content.Context) {
        on = com.droiddeck.launcher.session.SessionPrefs.floatingTabs(context)
    }

    fun set(context: android.content.Context, value: Boolean) {
        on = value
        com.droiddeck.launcher.session.SessionPrefs.setFloatingTabs(context, value)
    }
}

internal object RailFrost {
    internal var morphState: androidx.compose.runtime.State<Float>? = null
    val morph: Float get() = morphState?.value ?: 0f
    val Margin = 10.dp
    var startRoom by mutableStateOf(0.dp)
    var bottomRoom by mutableStateOf(0.dp)
    internal var page: Any? = null
    internal var pageAt = Offset.Zero

    fun room(start: Dp, bottom: Dp) {
        if (start != startRoom) startRoom = start
        if (bottom != bottomRoom) bottomRoom = bottom
    }
}

internal fun Modifier.frostSource(): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return this
    return onGloballyPositioned { RailFrost.pageAt = it.positionInRoot() }.drawWithContent {
        val node = RailFrost.page as? RenderNode ?: RenderNode("railFrostPage").also { it.clipToBounds = false; RailFrost.page = it }
        node.setPosition(0, 0, size.width.toInt(), size.height.toInt())
        val outer = drawContext.canvas
        val recording = node.beginRecording()
        drawContext.canvas = androidx.compose.ui.graphics.Canvas(recording)
        try { drawContent() } finally {
            drawContext.canvas = outer
            node.endRecording()
        }
        if (outer.nativeCanvas.isHardwareAccelerated) outer.nativeCanvas.drawRenderNode(node) else drawContent()
    }
}

@Composable
internal fun PaneCutout.plusRailStart(): PaneCutout {
    val ltr = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Ltr
    val room = RailFrost.startRoom
    return PaneCutout(left = left + if (ltr) room else 0.dp, top = top, right = right + if (ltr) 0.dp else room)
}

internal fun Modifier.underRailStart(): Modifier = layout { measurable, constraints ->
    val start = RailFrost.startRoom.roundToPx()
    val wide = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(constraints.maxWidth + start, constraints.maxHeight))
    layout(constraints.maxWidth, constraints.maxHeight) {
        wide.place(if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr) -start else 0, 0)
    }
}

internal fun Modifier.clipBesideRail(): Modifier = drawWithContent {
    val start = RailFrost.startRoom.toPx()
    val ltr = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr
    clipRect(if (ltr) -start else 0f, 0f, size.width + if (ltr) 0f else start, size.height) {
        this@drawWithContent.drawContent()
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.focusRoom(): Modifier {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val viewport = androidx.compose.runtime.remember { floatArrayOf(0f) }
    val responder = androidx.compose.runtime.remember(density) {
        object : androidx.compose.foundation.relocation.BringIntoViewResponder {
            override fun calculateRectForParent(localRect: androidx.compose.ui.geometry.Rect): androidx.compose.ui.geometry.Rect {
                val max = with(density) { FocusRoomMax.toPx() }
                val rail = with(density) { RailFrost.bottomRoom.toPx() }
                val fits = if (viewport[0] > 0f) (viewport[0] - localRect.height - rail) / 2 else if (localRect.height > max * 2) 0f else max
                val room = minOf(localRect.height, max, fits).coerceAtLeast(0f)
                return androidx.compose.ui.geometry.Rect(localRect.left, localRect.top - room, localRect.right, localRect.bottom + room + rail)
            }

            override suspend fun bringChildIntoView(localRect: () -> androidx.compose.ui.geometry.Rect?) {}
        }
    }
    return onPlaced { viewport[0] = it.parentCoordinates?.size?.height?.toFloat() ?: 0f }.bringIntoViewResponder(responder)
}

private val FocusRoomMax = 160.dp

internal class RailRoomUse {
    val takers = androidx.compose.runtime.mutableStateListOf<Any>()
    val taken: Boolean get() = takers.isNotEmpty()
}

internal val LocalRailRoom = androidx.compose.runtime.compositionLocalOf<RailRoomUse?> { null }

@Composable
internal fun railBottomRoom(): Dp {
    val use = LocalRailRoom.current ?: return 0.dp
    val taker = androidx.compose.runtime.remember(use) { Any() }
    if (use.takers.none { it === taker }) use.takers.add(taker)
    androidx.compose.runtime.DisposableEffect(use, taker) { onDispose { use.takers.removeAll { it === taker } } }
    return RailFrost.bottomRoom
}

internal fun Modifier.clearOfRail(use: RailRoomUse): Modifier = layout { measurable, constraints ->
    val start = RailFrost.startRoom.roundToPx()
    val bottom = if (use.taken) 0 else RailFrost.bottomRoom.roundToPx()
    val page = measurable.measure(constraints.offset(-start, -bottom))
    layout(constraints.maxWidth, constraints.maxHeight) {
        page.place(if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr) start else 0, 0)
    }
}

@Composable
internal fun Modifier.railSkin(floating: Float): Modifier {
    val surface = MaterialTheme.colorScheme.surface
    val light = surface.luminance() > 0.5f
    val tint = surface.copy(alpha = (if (light) 0.6f else 0.5f) * floating)
    val solid = surface.copy(alpha = 1f - floating)
    val rimBase = if (light) Color.Black.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.14f)
    val rim = rimBase.copy(alpha = rimBase.alpha * floating)
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(percent = (50 * floating).roundToInt())
    val blurNode = androidx.compose.runtime.remember { arrayOfNulls<Any>(1) }
    val at = androidx.compose.runtime.remember { arrayOf(Offset.Zero) }
    val blurs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    return onGloballyPositioned { at[0] = it.positionInRoot() }
        .clip(shape)
        .drawBehind {
            if (!blurs || floating <= 0f) drawRect(surface)
            else {
                drawRailFrost(blurNode, at[0])
                drawRect(tint)
                drawRect(solid)
            }
        }
        .then(if (floating > 0f) Modifier.border(1.dp, rim, shape) else Modifier)
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRailFrost(holder: Array<Any?>, at: Offset) {
    val page = RailFrost.page as? RenderNode ?: return
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        if (!native.isHardwareAccelerated) return@drawIntoCanvas
        val radius = 28.dp.toPx()
        val pad = (radius * 2).toInt()
        val node = holder[0] as? RenderNode ?: RenderNode("railFrost").also {
            it.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
            holder[0] = it
        }
        node.setPosition(0, 0, size.width.toInt() + 2 * pad, size.height.toInt() + 2 * pad)
        val recording = node.beginRecording()
        recording.translate(RailFrost.pageAt.x - at.x + pad, RailFrost.pageAt.y - at.y + pad)
        recording.drawRenderNode(page)
        node.endRecording()
        native.save()
        native.translate(-pad.toFloat(), -pad.toFloat())
        native.drawRenderNode(node)
        native.restore()
    }
}
