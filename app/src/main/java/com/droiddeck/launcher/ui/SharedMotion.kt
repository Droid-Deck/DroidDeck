package com.droiddeck.launcher.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sin


internal enum class GlideAxis { Horizontal, Vertical }

@Composable
internal fun BoxScope.ChipGlide(
    index: Int,
    at: Rect?,
    tint: State<Color>,
    axis: GlideAxis = GlideAxis.Horizontal,
    corner: Dp? = null,
    fill: Float = 0.16f,
    outline: Float = 0.7f,
    visible: Boolean = true,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val start = remember { Animatable(Float.NaN) }
    val end = remember { Animatable(0f) }
    val pinch = remember { Animatable(0f) }
    val pad = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard
    @Suppress("NAME_SHADOWING") val visible = visible && !pad
    val shown = remember { Animatable(if (visible) 1f else 0f) }
    val visibleNow = rememberUpdatedState(visible)
    LaunchedEffect(visible) { shown.animateTo(if (visible) 1f else 0f, Motion.tw(if (visible) 160 else 120)) }
    val crossStart = remember { mutableStateOf(0f) }
    val crossEnd = remember { mutableStateOf(0f) }
    val was = remember { intArrayOf(-1) }
    val vertical = axis == GlideAxis.Vertical
    LaunchedEffect(index, at, Motion.scale) {
        val b = at ?: return@LaunchedEffect
        val s = if (vertical) b.top else b.left
        val e = if (vertical) b.bottom else b.right
        crossStart.value = if (vertical) b.left else b.top
        crossEnd.value = if (vertical) b.right else b.bottom
        val from = was[0]
        was[0] = index
        if (start.value.isNaN() || from == index || from < 0 || Motion.scale == 0f) {
            start.snapTo(s); end.snapTo(e); pinch.snapTo(0f)
            if (visibleNow.value) shown.snapTo(1f)
            return@LaunchedEffect
        }
        if (!visibleNow.value || shown.value < 0.5f) {
            start.snapTo(s); end.snapTo(e); pinch.snapTo(0f)
            return@LaunchedEffect
        }
        coroutineScope {
            run {
                launch { pinch.animateTo(0f, Motion.sp(0.6f, 500f)) }
                launch { shown.animateTo(1f, Motion.tw(120)) }
                val forward = index > from
                val (lead, trail) = if (forward) end to start else start to end
                val leadTo = if (forward) e else s
                val trailTo = if (forward) s else e
                launch { lead.animateTo(leadTo, Motion.sp(0.62f, 700f)) }
                launch { delay(Motion.ms(40).toLong()); trail.animateTo(trailTo, Motion.sp(0.78f, 360f)) }
            }
        }
    }
    Canvas(Modifier.matchParentSize()) {
        if (start.value.isNaN() || crossEnd.value <= crossStart.value) return@Canvas
        val p = pinch.value
        val shape = glideShape(start.value, end.value, crossStart.value, crossEnd.value, p, with(density) { 6.dp.toPx() }, vertical)
        val at0 = shape.topLeft
        val size = shape.size
        val round = minOf(size.width, size.height) / 2f
        val r = CornerRadius(corner?.let { lerp(minOf(with(density) { it.toPx() }, round), round, p) } ?: round)
        val a = shown.value
        drawRoundRect(tint.value.copy(alpha = lerp(fill, 0.9f, p) * a), at0, size, r)
        if (outline > 0f) {
            val w = with(density) { 1.dp.toPx() }
            val inset = w / 2f
            drawRoundRect(
                tint.value.copy(alpha = outline * (1f - p) * a), at0 + Offset(inset, inset), Size(size.width - w, size.height - w),
                CornerRadius((r.x - inset).coerceAtLeast(0f)), style = Stroke(w),
            )
        }
    }
}

@Composable
internal fun Modifier.shownBar(on: Boolean, color: Color, vertical: Boolean = false): Modifier {
    val shown = androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, Motion.tw(if (on) 140 else 100), label = "shownBar").value
    return drawWithContent {
        drawContent()
        if (shown <= 0.01f) return@drawWithContent
        val t = 3.dp.toPx()
        if (vertical) {
            val l = size.height * 0.5f
            drawRect(color, Offset(0f, (size.height - l) / 2f), Size(t, l), alpha = shown)
        } else {
            val w = size.width * 0.36f
            drawRect(color, Offset((size.width - w) / 2f, size.height - t), Size(w, t), alpha = shown)
        }
    }
}

internal fun glideShape(start: Float, end: Float, crossStart: Float, crossEnd: Float, pinch: Float, drop: Float, vertical: Boolean): Rect {
    val a0 = minOf(start, end)
    val a1 = maxOf(start, end)
    val ca = (a0 + a1) / 2f
    val cc = (crossStart + crossEnd) / 2f
    val s0 = lerp(a0, ca - drop, pinch)
    val s1 = lerp(a1, ca + drop, pinch)
    val c0 = lerp(crossStart, cc - drop, pinch)
    val c1 = lerp(crossEnd, cc + drop, pinch)
    return if (vertical) Rect(c0, s0, c1, s1) else Rect(s0, c0, s1, c1)
}

internal class Flight(
    val from: Rect,
    val to: Density.() -> Offset?,
    val color: Color? = null,
    val onHalf: () -> Unit = {},
    val onLand: () -> Unit = {},
) {
    val id = SystemClock.uptimeMillis() * 1000 + (next++ % 1000)

    private companion object { var next = 0L }
}

internal object Flights {
    val all = mutableStateListOf<Flight>()

    fun fly(f: Flight) {
        if (Motion.scale == 0f) { f.onHalf(); f.onLand(); return }
        all += f
    }
}

@Composable
internal fun FlightsLayer(origin: Offset) {
    for (f in Flights.all.toList()) key(f.id) { FlightDot(f, origin) { Flights.all.remove(f) } }
}

@Composable
internal fun FlightDot(f: Flight, origin: Offset, onDone: () -> Unit) {
    val pal = LocalPalette.current
    val color = f.color ?: pal.signal
    val t = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        t.animateTo(1f, Motion.tw(150, easing = FastOutSlowInEasing))
        coroutineScope {
            launch { delay(Motion.ms(150).toLong()); f.onHalf() }
            t.animateTo(2f, Motion.tw(300, easing = FastOutSlowInEasing))
        }
        f.onLand()
        onDone()
    }
    Canvas(Modifier.fillMaxSize()) {
        val r = 7.dp.toPx()
        val from = f.from.translate(-origin)
        val a = from.center
        val b = (f.to(this) ?: return@Canvas) - origin
        val v = t.value
        if (v < 1f) {
            val w = lerp(from.width, 2 * r, (v * 1.4f).coerceAtMost(1f))
            val h = lerp(from.height, 2 * r, ((v - 0.25f) / 0.75f).coerceIn(0f, 1f))
            val k = 1f - 0.15f * sin(PI * v).toFloat()
            drawRoundRect(color, Offset(a.x - w * k / 2, a.y - h * k / 2), Size(w * k, h * k), CornerRadius(minOf(w, h) * k / 2))
        } else {
            val p = v - 1f
            val c = Offset((a.x + b.x) / 2, minOf(a.y, b.y) - 80.dp.toPx())
            val q = 1f - p
            val pos = Offset(q * q * a.x + 2 * q * p * c.x + p * p * b.x, q * q * a.y + 2 * q * p * c.y + p * p * b.y)
            val d = Offset(2 * q * (c.x - a.x) + 2 * p * (b.x - c.x), 2 * q * (c.y - a.y) + 2 * p * (b.y - c.y))
            val stretch = sin(PI * p).toFloat()
            val angle = atan2(d.y, d.x) * 180f / PI.toFloat()
            rotate(angle, pos) {
                val w = 2 * r * (1f + 0.5f * stretch)
                val h = 2 * r * (1f - 0.25f * stretch)
                drawOval(color, Offset(pos.x - w / 2, pos.y - h / 2), Size(w, h))
            }
        }
    }
}

internal fun roomyScroll(viewport: Int, max: Int, value: Int, before: Rect?, chip: Rect, after: Rect?): Int {
    val to = when {
        before == null -> 0f
        after == null -> max.toFloat()
        after.right - before.left > viewport -> chip.center.x - viewport / 2f
        before.left < value -> before.left
        after.right > value + viewport -> after.right - viewport
        else -> value.toFloat()
    }
    return to.toInt().coerceIn(0, max)
}

internal class RoomTarget(private var selected: Int, private var ringAt: Int?) {
    private var target = ringAt ?: selected

    /** The tab to keep in view: the one selected last, or the one the ring moved to since. */
    fun of(selected: Int, ringAt: Int?): Int {
        if (selected != this.selected) target = selected
        else if (ringAt != this.ringAt) target = ringAt ?: selected
        this.selected = selected
        this.ringAt = ringAt
        return target
    }
}

@Composable
internal fun <K> KeepChipRoom(scroll: androidx.compose.foundation.ScrollState, keys: List<K>, target: K, ringAt: K?, bounds: Map<K, Rect>) {
    val keysNow = rememberUpdatedState(keys)
    LaunchedEffect(target, ringAt, scroll.viewportSize, keys) {
        if (scroll.viewportSize == 0) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { bounds[target] }.first { it != null }
        // Compose scrolls a chip that takes the focus only just into view; this scroll starts after that one and replaces it.
        androidx.compose.runtime.withFrameNanos { }
        val at = keysNow.value.indexOf(target)
        val chip = bounds[target] ?: return@LaunchedEffect
        if (at < 0) return@LaunchedEffect
        val before = keysNow.value.getOrNull(at - 1)?.let { bounds[it] }
        val after = keysNow.value.getOrNull(at + 1)?.let { bounds[it] }
        scroll.animateScrollTo(roomyScroll(scroll.viewportSize, scroll.maxValue, scroll.value, before, chip, after), Motion.tw(220))
    }
}

internal fun Modifier.edgeFade(scroll: androidx.compose.foundation.ScrollState, width: Dp = 28.dp, vertical: Boolean = false): Modifier =
    this.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val length = if (vertical) size.height else size.width
            val w = width.toPx().coerceAtMost(length / 3f)
            val band = if (vertical) Size(size.width, w) else Size(w, size.height)
            fun fade(from: Color, to: Color, start: Float) =
                if (vertical) androidx.compose.ui.graphics.Brush.verticalGradient(0f to from, 1f to to, startY = start, endY = start + w)
                else androidx.compose.ui.graphics.Brush.horizontalGradient(0f to from, 1f to to, startX = start, endX = start + w)
            if (scroll.value > 0) drawRect(
                fade(Color.Transparent, Color.Black, 0f),
                size = band, blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
            )
            if (scroll.value < scroll.maxValue) drawRect(
                fade(Color.Black, Color.Transparent, length - w),
                topLeft = if (vertical) Offset(0f, length - w) else Offset(length - w, 0f), size = band,
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
            )
        }
