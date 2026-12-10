package com.droiddeck.launcher.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.unit.lerp as dpLerp
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A frozen session as the screen it was frozen at, as fractions of the window: where the session's card
 * (its picture, shrunk and iced) stood when the session left, and for which slot.
 */
internal class Landing(val image: ImageBitmap?, val slot: String, val card: Rect)

/**
 * What the launcher and the session activity hand each other so that freezing and thawing read as one motion
 * across the two windows: the picture of the session, where its card stands, and where its tile is.
 */
object FrozenHandoff {
    /** The Frozen tab's tiles in the launcher's root, by slot; they follow their page while it slides. */
    internal val tiles = mutableStateMapOf<String, Rect>()

    /** The slot whose tile is hidden because its card is in the air (thawing out of it, or landing in it). */
    internal var inFlight by mutableStateOf<String?>(null)

    /** How far the launcher's own chrome has come back, 0 (off screen) to 1 (in place); more while it bounces. */
    internal var enter by mutableFloatStateOf(1f)

    /** A frozen session landing in its tile. */
    internal var landing by mutableStateOf<Landing?>(null)

    /** Counts requests to show the Frozen tab; [openPending] until the newest one was acted on. */
    internal var openRequests by mutableIntStateOf(0)
    @Volatile internal var openPending = false

    /** The picture of the session being thawed, for the session activity's overlay to start from. */
    @Volatile private var thawImage: ImageBitmap? = null
    @Volatile private var thawSlot: String? = null

    /** Hands the session activity [image] for the thaw of [slot]; null hands nothing. */
    internal fun handThaw(slot: String?, image: ImageBitmap?) {
        thawSlot = slot
        thawImage = image
    }

    /** The picture handed for the thaw of [slot], if that is the thaw it was handed for. */
    internal fun thawImageFor(slot: String?): ImageBitmap? = thawImage?.takeIf { thawSlot == slot }

    internal fun takeThawImage(slot: String?): ImageBitmap? = thawImageFor(slot).also { handThaw(null, null) }

    @Volatile internal var exitSlot: String? = null
    @Volatile internal var exitImage: ImageBitmap? = null
    @Volatile internal var exitCard: Rect? = null
    @Volatile private var exitAt = 0L

    @Volatile private var pending = false

    /** A save into [slot] has begun: the session will leave as a frozen card once it is done. */
    fun freezing(slot: String) {
        exitSlot = slot
        exitAt = SystemClock.uptimeMillis()
        pending = true
    }

    /** The save into [slot] finished; [image] and [card] are what the session showed. */
    fun frozen(slot: String) {
        exitSlot = slot
        exitAt = SystemClock.uptimeMillis()
        pending = false
    }

    /** The save failed: the session does not leave as a frozen card. */
    fun failed() {
        exitSlot = null
        exitImage = null
        exitCard = null
        pending = false
    }

    /** Whether a save is still being finished (the session processes are gone by then, the slot is not yet in place). */
    fun saving(): Boolean = pending

    internal fun cardLeft(image: ImageBitmap?, card: Rect?) {
        exitImage = image
        exitCard = card
    }

    /** Whether a session was just frozen: the activity then leaves without its quit flood, for the launcher to land the card. */
    fun justFroze(): Boolean = exitSlot != null && (saving() || SystemClock.uptimeMillis() - exitAt < 8_000)

    internal fun takeExit(): Landing? {
        // a save that is still running may yet fail: nothing has frozen to land
        if (saving()) return null
        val slot = exitSlot ?: return null
        val landing = if (justFroze()) Landing(exitImage, slot, exitCard ?: Rect(0.09f, 0.09f, 0.91f, 0.91f)) else null
        exitSlot = null
        exitImage = null
        exitCard = null
        return landing
    }
}

/** The card the thaw overlay starts from: the picture fitted to the page, then shrunk about the centre. */
internal fun thawCardRect(image: ImageBitmap?, page: Size): Rect {
    val aspect = image?.let { it.width.toFloat() / it.height } ?: (page.width / page.height)
    var w = page.width
    var h = w / aspect
    if (h > page.height) {
        h = page.height
        w = h * aspect
    }
    w *= FROST_CARD_SCALE
    h *= FROST_CARD_SCALE
    return Rect(Offset((page.width - w) / 2f, (page.height - h) / 2f), Size(w, h))
}

private fun lerp(a: Rect, b: Rect, t: Float) = Rect(lerp(a.left, b.left, t), lerp(a.top, b.top, t), lerp(a.right, b.right, t), lerp(a.bottom, b.bottom, t))

/**
 * [from] brought down onto the smaller [to] by [t]. A spring's overshoot past 1 only dips the card a little about
 * [to]: carried on along the way it came, a card many times the tile's size would shrink far below it.
 */
private fun settle(from: Rect, to: Rect, t: Float): Rect {
    if (t <= 1f) return lerp(from, to, t)
    val k = 1f - 0.5f * (t - 1f)
    val w = to.width * k
    val h = to.height * k
    return Rect(Offset(to.center.x - w / 2f, to.center.y - h / 2f), Size(w, h))
}

@Composable
private fun CardAt(image: ImageBitmap?, rect: Rect, corner: Dp, shadow: Dp, alpha: Float = 1f) {
    val density = LocalDensity.current
    val placed = Modifier
        .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
        .size(with(density) { rect.width.coerceAtLeast(1f).toDp() }, with(density) { rect.height.coerceAtLeast(1f).toDp() })
        .graphicsLayer {
            shape = RoundedCornerShape(corner)
            clip = true
            shadowElevation = shadow.toPx()
            this.alpha = alpha
        }
    if (image != null) FrozenPicture(image, placed) else Box(placed.background(IceDeep.copy(alpha = 0.35f)))
}

/**
 * A frozen session's tile lifting out of its page as the session is thawed: the tile's picture grows into the
 * card the thaw overlay starts from, over the same dark backdrop, so the session window opens on the same frame.
 * [onLanded] when it has arrived (start the session then).
 */
@Composable
internal fun FrozenThawFlight(image: ImageBitmap?, from: Rect, onLanded: () -> Unit) {
    val progress = remember { Animatable(0f) }
    val landed by rememberUpdatedState(onLanded)
    LaunchedEffect(Unit) {
        progress.animateTo(1f, Motion.sp(0.74f, 240f))
        landed()
    }
    // sized in its first frame: the tile it hides is gone from that frame on
    BoxWithConstraints(Modifier.fillMaxSize().blockTouches()) {
        val page = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val p = progress.value
        val shown = p.coerceIn(0f, 1f)
        if (image != null) FrostBackdrop(image, shown) else Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = shown)))
        CardAt(image, lerp(from, thawCardRect(image, page), p), dpLerp(10.dp, 20.dp, shown), 24.dp * shown)
    }
}

/**
 * A session that was just frozen arriving in the launcher: its card, as the session left it, drops into its
 * tile on the Frozen tab with a bounce while the launcher's chrome slides back in from the edges of the screen.
 */
@Composable
internal fun FrozenLanding(landing: Landing, onLanded: () -> Unit) {
    val progress = remember { Animatable(0f) }
    val backdrop = remember { Animatable(1f) }
    val landed by rememberUpdatedState(onLanded)
    LaunchedEffect(Unit) {
        // the tab has to have laid out its tile (and the picture decoded) for the card to know where it goes
        withTimeoutOrNull(900) { snapshotFlow { FrozenHandoff.tiles[landing.slot] }.first { it != null } }
        val hasTile = FrozenHandoff.tiles[landing.slot] != null
        coroutineScope {
            launch { FrozenHandoff.enter = 0f; Animatable(0f).animateTo(1f, Motion.sp(0.6f, 190f)) { FrozenHandoff.enter = value } }
            launch { backdrop.animateTo(0f, Motion.tw(420)) }
            if (hasTile) progress.animateTo(1f, Motion.sp(0.5f, 200f)) else progress.animateTo(1f, Motion.tw(320))
        }
        FrozenHandoff.enter = 1f
        landed()
    }
    // sized in its first frame: the launcher's own first frame is the card, not the page under it
    BoxWithConstraints(Modifier.fillMaxSize().blockTouches()) {
        val page = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val p = progress.value
        val shown = p.coerceIn(0f, 1f)
        val image = landing.image
        val card = Rect(landing.card.left * page.width, landing.card.top * page.height, landing.card.right * page.width, landing.card.bottom * page.height)
        if (image != null) FrostBackdrop(image, backdrop.value) else Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = backdrop.value)))
        val tile = FrozenHandoff.tiles[landing.slot]
        if (tile != null) CardAt(image, settle(card, tile, p), dpLerp(20.dp, 10.dp, shown), 24.dp * (1f - shown))
        else CardAt(image, card, 20.dp, 24.dp * backdrop.value, alpha = backdrop.value)
    }
}
