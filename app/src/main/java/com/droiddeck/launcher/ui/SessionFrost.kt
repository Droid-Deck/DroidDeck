package com.droiddeck.launcher.ui

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal val Ice = Color(0xFFCDEEFF)
internal val IceDeep = Color(0xFF58B8FF)
private const val FROST_CARD_SCALE = 0.82f
private const val CRYSTALS = 34
private const val SHARDS = 46

/** One stroke of a crystal: it draws from [from] toward [to] while the crystal's growth goes from [t0] to [t1]. */
private class Needle(val from: Offset, val to: Offset, val t0: Float, val t1: Float, val width: Float)

private class Crystal(val delay: Float, val needles: List<Needle>)

private class Shard(val a: Offset, val b: Offset, val c: Offset, val out: Offset, val spin: Float)

private class Frost(val crystals: List<Crystal>, val shards: List<Shard>)

/** The ice made for one size, kept across frames. */
private class FrostCache(val seed: Int) {
    private var size = Size.Unspecified
    private var frost: Frost? = null
    fun at(size: Size): Frost = frost?.takeIf { this.size == size } ?: frostFor(size, seed).also { frost = it; this.size = size }
}

private fun rnd(seed: Int): () -> Float {
    var s = seed * 1103515245 + 12345
    return {
        s = s * 1103515245 + 12345
        ((s ushr 8) and 0xffff) / 65535f
    }
}

private fun turn(v: Offset, degrees: Float): Offset {
    val r = Math.toRadians(degrees.toDouble())
    val c = cos(r).toFloat()
    val s = sin(r).toFloat()
    return Offset(v.x * c - v.y * s, v.x * s + v.y * c)
}

/** Ice for a [size] card: crystals rooted along its edges, and the pieces the ice breaks into. Unit of length: px. */
private fun frostFor(size: Size, seed: Int): Frost {
    val r = rnd(seed)
    val reach = min(size.width, size.height)
    val crystals = List(CRYSTALS) { i ->
        val side = i % 4
        val along = r()
        val root = when (side) {
            0 -> Offset(along * size.width, 0f)
            1 -> Offset(size.width, along * size.height)
            2 -> Offset(along * size.width, size.height)
            else -> Offset(0f, along * size.height)
        }
        val inward = when (side) {
            0 -> Offset(0f, 1f)
            1 -> Offset(-1f, 0f)
            2 -> Offset(0f, -1f)
            else -> Offset(1f, 0f)
        }
        val dir = turn(inward, (r() - 0.5f) * 70f)
        val length = reach * (0.16f + 0.3f * r())
        val needles = ArrayList<Needle>()
        val steps = 5
        for (k in 0 until steps) {
            val a = root + dir * (length * k / steps)
            val b = root + dir * (length * (k + 1) / steps)
            val t0 = k / steps.toFloat() * 0.7f
            val t1 = (k + 1) / steps.toFloat() * 0.7f
            needles += Needle(a, b, t0, t1, 2.6f - 1.6f * k / steps)
            for (sign in intArrayOf(-1, 1)) {
                val arm = turn(dir, 60f * sign)
                val armLen = length * (0.42f - 0.06f * k) * (0.7f + 0.6f * r())
                val tip = b + arm * armLen
                needles += Needle(b, tip, t1, (t1 + 0.28f).coerceAtMost(1f), 1.5f)
                val mid = b + arm * (armLen * 0.55f)
                needles += Needle(mid, mid + turn(arm, 60f * sign) * (armLen * 0.4f), t1 + 0.12f, (t1 + 0.34f).coerceAtMost(1f), 1f)
                needles += Needle(mid, mid + turn(arm, -60f * sign) * (armLen * 0.3f), t1 + 0.14f, (t1 + 0.36f).coerceAtMost(1f), 1f)
            }
        }
        Crystal(delay = r() * 0.45f, needles)
    }
    val center = Offset(size.width / 2f, size.height / 2f)
    val shards = List(SHARDS) {
        val edge = r()
        val along = r()
        val depth = (0.04f + 0.24f * r()) * reach
        val p = when ((edge * 4).toInt()) {
            0 -> Offset(along * size.width, depth)
            1 -> Offset(size.width - depth, along * size.height)
            2 -> Offset(along * size.width, size.height - depth)
            else -> Offset(depth, along * size.height)
        }
        val span = reach * (0.05f + 0.09f * r())
        val a = p + turn(Offset(span, 0f), r() * 360f)
        val b = p + turn(Offset(span, 0f), 120f + r() * 80f)
        val c = p + turn(Offset(span, 0f), 240f + r() * 80f)
        val away = (p - center).let { it / (it.getDistance().coerceAtLeast(1f)) }
        Shard(a, b, c, away * (reach * (0.25f + 0.5f * r())), (r() - 0.5f) * 220f)
    }
    return Frost(crystals, shards)
}

/**
 * Ice over the content it is drawn on: [frost] 0..1 is how far the crystals have grown in from the edges, [shatter]
 * 0..1 breaks it off (the crystals fade while pieces fly outward).
 */
private fun DrawScope.drawFrost(ice: Frost, frost: Float, shatter: Float) {
    if (frost <= 0f) return
    val keep = (1f - shatter * 1.6f).coerceIn(0f, 1f)
    if (keep > 0f) {
        val rim = min(size.width, size.height)
        drawRect(
            Brush.radialGradient(
                0.42f to Color.Transparent,
                0.78f to IceDeep.copy(alpha = 0.16f * frost * keep),
                1f to Ice.copy(alpha = 0.5f * frost * keep),
                center = center, radius = maxOf(size.width, size.height) * 0.62f,
            ),
        )
        for (crystal in ice.crystals) {
            val grown = ((frost - crystal.delay) / (1f - crystal.delay)).coerceIn(0f, 1f)
            if (grown <= 0f) continue
            for (n in crystal.needles) {
                val f = ((grown - n.t0) / (n.t1 - n.t0)).coerceIn(0f, 1f)
                if (f <= 0f) continue
                val tip = n.from + (n.to - n.from) * f
                drawLine(Ice.copy(alpha = 0.78f * keep), n.from, tip, strokeWidth = n.width * rim / 720f, cap = StrokeCap.Round)
            }
        }
    }
    if (shatter > 0f && shatter < 1f) {
        val fade = (1f - shatter) * frost
        for (s in ice.shards) {
            val pivot = Offset((s.a.x + s.b.x + s.c.x) / 3f, (s.a.y + s.b.y + s.c.y) / 3f)
            translate(s.out.x * shatter, s.out.y * shatter + size.height * 0.12f * shatter * shatter) {
                rotate(s.spin * shatter, pivot) {
                    val path = Path().apply {
                        moveTo(s.a.x, s.a.y)
                        lineTo(s.b.x, s.b.y)
                        lineTo(s.c.x, s.c.y)
                        close()
                    }
                    drawPath(path, Ice.copy(alpha = 0.55f * fade))
                }
            }
        }
    }
}

private fun cold(amount: Float): ColorMatrix = ColorMatrix().apply {
    setToSaturation(1f - 0.7f * amount)
    timesAssign(ColorMatrix().apply { setToScale(1f - 0.32f * amount, 1f - 0.16f * amount, 1f, 1f) })
}

/** The session's picture as a card under ice: lifted by [lift], frozen by [frost], its ice broken off by [shatter]. */
@Composable
private fun BoxScope.FrostCard(image: ImageBitmap, bounds: android.graphics.Rect?, lift: Float, frost: Float, shatter: Float, flash: Float) {
    val density = LocalDensity.current
    val presence = lift.coerceIn(0f, 1f)
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = presence }.background(Color.Black)) {
        Image(
            image, contentDescription = null, contentScale = ContentScale.Crop,
            colorFilter = ColorFilter.colorMatrix(cold(1f).apply { timesAssign(ColorMatrix().apply { setToScale(0.3f, 0.34f, 0.42f, 1f) }) }),
            modifier = Modifier.fillMaxSize().then(if (Build.VERSION.SDK_INT >= 31) Modifier.blur(32.dp) else Modifier),
        )
    }
    val ice = remember(image) { FrostCache(System.identityHashCode(image)) }
    val placed = if (bounds != null && !bounds.isEmpty) {
        Modifier.align(Alignment.TopStart).offset { IntOffset(bounds.left, bounds.top) }
            .size(with(density) { bounds.width().toDp() }, with(density) { bounds.height().toDp() })
    } else Modifier.align(Alignment.Center).fillMaxSize()
    Image(
        image, contentDescription = null, contentScale = if (bounds != null) ContentScale.FillBounds else ContentScale.Fit,
        colorFilter = ColorFilter.colorMatrix(cold(frost * (1f - shatter))),
        modifier = placed
            .graphicsLayer {
                val scale = 1f - (1f - FROST_CARD_SCALE) * lift
                scaleX = scale
                scaleY = scale
                shape = RoundedCornerShape((20f * presence).dp)
                clip = true
                shadowElevation = 24.dp.toPx() * presence
            }
            .drawWithContent {
                drawContent()
                drawFrost(ice.at(size), frost, shatter)
                if (flash > 0f) drawRect(Color.White.copy(alpha = 0.55f * flash))
            },
    )
}

@Composable
private fun BoxScope.FrostCaption(text: String, alpha: Float) {
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 22.dp).graphicsLayer { this.alpha = alpha },
    ) {
        Icon(Icons.Outlined.AcUnit, contentDescription = null, tint = Ice, modifier = Modifier.size(18.dp))
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}

/**
 * The session being saved to storage: its last picture lifts into a card and freezes over as [progress] goes to 1;
 * [sealed] (the save finished) flashes the ice once.
 */
@Composable
fun SessionFreezeOverlay(frame: PausedFrame?, progress: Float, sealed: Boolean, title: String) {
    val lift = remember { Animatable(0f) }
    val flash = remember { Animatable(0f) }
    LaunchedEffect(Unit) { lift.animateTo(1f, Motion.tw(520)) }
    // the save's own steps arrive in jumps: the ice follows them smoothly, and keeps creeping while one is slow
    val frost by animateFloatAsState(if (sealed) 1f else (0.08f + 0.86f * progress).coerceIn(0f, 0.94f), Motion.tw(700, easing = LinearOutSlowInEasing), label = "frost")
    LaunchedEffect(sealed) {
        if (!sealed) return@LaunchedEffect
        flash.snapTo(1f)
        flash.animateTo(0f, Motion.tw(520))
    }
    val label = stringResource(if (sealed) R.string.snapshot_frozen else R.string.snapshot_freezing, title)
    Box(Modifier.fillMaxSize().blockTouches().semantics { contentDescription = label }) {
        if (frame != null) FrostCard(frame.image, frame.bounds, lift.value, frost, 0f, flash.value)
        else Box(Modifier.fillMaxSize().graphicsLayer { alpha = lift.value }.background(Color.Black.copy(alpha = 0.7f)))
        FrostCaption(label, lift.value)
    }
}

/**
 * A saved session coming back: its saved [image] waits under ice that recedes while the session is put back, then,
 * once [ready], breaks off as the card drops back to the full screen. [onGone] when nothing of it is left.
 */
@Composable
fun SessionThawOverlay(image: ImageBitmap?, ready: Boolean, title: String, onGone: () -> Unit) {
    val lift = remember { Animatable(1f) }
    val frost = remember { Animatable(1f) }
    val shatter = remember { Animatable(0f) }
    val veil = remember { Animatable(1f) }
    LaunchedEffect(ready) {
        if (!ready) {
            frost.animateTo(0.62f, Motion.tw(9000, easing = LinearEasing))
            return@LaunchedEffect
        }
        coroutineScope {
            launch { shatter.animateTo(1f, Motion.tw(620, easing = FastOutLinearInEasing)) }
            launch { lift.animateTo(0f, Motion.sp(0.62f, 380f)) }
            veil.animateTo(0f, Motion.tw(420, delay = 260))
        }
        onGone()
    }
    val label = stringResource(R.string.snapshot_thawing, title)
    Box(Modifier.fillMaxSize().blockTouches().graphicsLayer { alpha = veil.value }.semantics { contentDescription = label }) {
        if (image != null) FrostCard(image, null, lift.value, frost.value, shatter.value, 0f)
        else Box(Modifier.fillMaxSize().background(Color.Black))
        FrostCaption(label, (1f - shatter.value * 3f).coerceIn(0f, 1f))
    }
}

/** A still, frozen picture of the saved session (the library's card for it). */
@Composable
fun FrozenPicture(image: ImageBitmap, modifier: Modifier = Modifier) {
    val ice = remember(image) { FrostCache(System.identityHashCode(image)) }
    Image(
        image, contentDescription = null, contentScale = ContentScale.Crop,
        colorFilter = ColorFilter.colorMatrix(cold(1f)),
        modifier = modifier.drawWithContent {
            drawContent()
            drawFrost(ice.at(size), 1f, 0f)
        },
    )
}

/**
 * The saved session, shown for a choice: bring it back or discard it. With a [hint] it stands in the way of
 * starting something else, and [discard] names that.
 */
@Composable
fun FrozenSessionPanel(
    picture: ImageBitmap?, name: String, detail: String, hint: String?, discard: String,
    onThaw: () -> Unit, onDiscard: () -> Unit, onDismiss: () -> Unit,
    others: List<String> = emptyList(), picked: Int = 0, onPick: (Int) -> Unit = {},
) {
    val colors = androidx.compose.material3.MaterialTheme.colorScheme
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val rise = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        launch { rise.animateTo(1f, Motion.tw(320)) }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.fillMaxSize().graphicsLayer { alpha = rise.value }.background(colors.background.copy(alpha = 0.93f))
            .blockTouches().controllerBack(onDismiss),
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(24.dp).graphicsLayer { translationY = (1f - rise.value) * 24.dp.toPx() },
        ) {
            // several frozen sessions: one tab each, the bumpers go between them
            if (others.size > 1) {
                TabStrip(others, picked.coerceIn(0, others.size - 1), onPick, centered = true)
                androidx.compose.foundation.layout.Spacer(Modifier.size(16.dp))
            }
            val shape = RoundedCornerShape(20.dp)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxWidth(0.46f).aspectRatio(16f / 9f).graphicsLayer { this.shape = shape; clip = true; shadowElevation = 18.dp.toPx() }
                    .background(Brush.linearGradient(listOf(IceDeep.copy(alpha = 0.5f), Color(0xFF10202C)))),
            ) {
                if (picture != null) FrozenPicture(picture, Modifier.fillMaxSize())
                else Icon(Icons.Outlined.AcUnit, contentDescription = null, tint = Ice, modifier = Modifier.size(56.dp))
            }
            androidx.compose.foundation.layout.Spacer(Modifier.size(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.AcUnit, contentDescription = null, tint = IceDeep, modifier = Modifier.size(20.dp))
                Text(name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1)
            }
            Text(detail, fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            if (hint != null) Text(hint, fontSize = 13.sp, color = AttentionAmber, modifier = Modifier.padding(top = 10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 18.dp)) {
                PrimaryButton(stringResource(R.string.frozen_thaw), main = true, icon = Icons.Outlined.AcUnit,
                    modifier = Modifier.focusRequester(focus), onClick = onThaw)
                SecondaryButton(discard, onClick = onDiscard)
                SecondaryButton(stringResource(R.string.common_cancel), onClick = onDismiss)
            }
        }
    }
}

/** One moment of the frozen card, for previews: [lift], [frost] and [shatter] as the overlays animate them. */
@Composable
internal fun FrostStill(image: ImageBitmap, lift: Float, frost: Float, shatter: Float = 0f) {
    Box(Modifier.fillMaxSize()) { FrostCard(image, null, lift, frost, shatter, 0f) }
}
