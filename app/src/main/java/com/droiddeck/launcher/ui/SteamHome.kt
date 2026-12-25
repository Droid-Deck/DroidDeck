package com.droiddeck.launcher.ui

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.fillMaxWidth
import com.droiddeck.launcher.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.glasses.GlassesMenuMirror
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import coil.size.Scale
import coil.transform.RoundedCornersTransformation
import kotlin.math.roundToInt
import com.droiddeck.launcher.session.OfflineMode.Mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val WALL_MIN_GAMES = 4
private const val WALL_DISTINCT = 40

internal val IdleFrames = IdleFrameGate()

internal class IdleFrameGate {
    private var next = Long.MIN_VALUE
    private var shown = Long.MIN_VALUE

    fun due(nanos: Long): Boolean {
        if (nanos == shown) return true
        // Allow sub-ms vsync jitter; carry the phase on panels whose refresh isn't a multiple of 60.
        if (nanos + VSYNC_TOLERANCE_NS < next) return false
        next = if (next == Long.MIN_VALUE || nanos - next >= FRAME_NS) nanos + FRAME_NS else next + FRAME_NS
        shown = nanos
        return true
    }

    private companion object {
        const val FRAME_NS = 1_000_000_000L / 60
        const val VSYNC_TOLERANCE_NS = 500_000L
    }
}

@Composable
internal fun SteamHome(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) { com.droiddeck.launcher.frontend.SteamFeatured.load(ctx) }
    rememberHiddenSync()
    val featuredAll = com.droiddeck.launcher.frontend.SteamFeatured.games
    val signedIn = s.offlineAccount != null
    val account = LibraryHidden.account
    val scanned by produceState<Pair<java.io.File?, List<Pair<Int, java.io.File>>>>(account to emptyList(), signedIn, LibraryHidden.steam, account) {
        val art = if (!signedIn) emptyList() else withContext(Dispatchers.IO) { runCatching { Library.steamLibraryArt(ctx).shuffled() }.getOrDefault(emptyList()) }
        value = account to art
    }
    val ownedAll = if (scanned.first == account) scanned.second else emptyList()
    val concealed = remember(s.steamGames, LibraryHidden.keys, LibraryHidden.steam) {
        LibraryHidden.steam + s.steamGames.filter { LibraryHidden.isHidden(hideKey(it), it) }.map { it.appId.toLong() }
    }
    val owned = remember(ownedAll, concealed) { ownedAll.filter { it.first.toLong() !in concealed } }
    val featured = remember(featuredAll, concealed) { featuredAll.filter { it.appId.toLong() !in concealed } }
    val previewing = DevPreview.steamHome
    val games = remember(s.steamGames, previewing, LibraryHidden.keys, LibraryHidden.steam) { (if (previewing == SteamHomePreview.OFF) s.steamGames else sampleSteamHomeGames(previewing.games)).filterNot { LibraryHidden.isHidden(hideKey(it), it) }.sortedWith(compareByDescending<Library.SteamGame> { it.lastPlayed }.thenBy { it.gameId }) }
    val narrow = LocalNarrowPane.current
    var words by remember { mutableStateOf<Rect?>(null) }
    val mode = com.droiddeck.launcher.session.SessionService.MODE_STEAM
    val tabs = modeSheetTabs(steam = true).map { it to sheetTabLabel(it) }
    val back = stringResource(R.string.hop_from_play)
    val extras = SheetExtras(
        frameGen = { FrameGenGroup(s, a) },
        performance = { PerformanceLink(a, "steam", SheetTab.SESSION) },
        drivers = { summary -> DriversLink(a, summary, "steam", back) },
        account = { host ->
            SettingsGroup(stringResource(R.string.setup_account)) {
                ChoiceRow(
                    host, "offline-mode", stringResource(R.string.setup_offline),
                    s.offlineAccount?.let { if (it.isEmpty()) stringResource(R.string.setup_signed_in_unnamed) else stringResource(R.string.setup_signed_in, it) } ?: stringResource(R.string.setup_sign_in_first),
                    listOf(
                        Mode.AUTO to stringResource(R.string.common_auto),
                        Mode.ON to stringResource(R.string.drawer_relative_mouse_on),
                        Mode.OFF to stringResource(R.string.drawer_relative_mouse_off),
                    ),
                    s.offlineMode, enabled = s.offlineAccount != null, onPick = a.onOfflineMode,
                )
            }
        },
    )
    val (glasses, glassesSettings) = rememberGlasses()
    val nativeXr = com.droiddeck.launcher.xr.XrPlatform.current(ctx) != com.droiddeck.xr.XrPlatform.NONE
    val headset = nativeXr || (glasses.present && glasses.canControl)
    val drop = rememberDropSheetState()
    LaunchedEffect(headset) { if (!headset && (drop.open || drop.shown)) drop.reset() }
    LiftHero(
        key = "steam", tabs = tabs,
        drop = drop.takeIf { headset },
        overlay = { lifted ->
            if (headset) DropSheet(
                drop, (if (nativeXr) emptyList() else glassesTabs(glasses)) + (GlassesTab.CONTROLLERS to stringResource(R.string.vr_controllers_tab)), covered = lifted,
                button = { enabled ->
                    PrimaryButton(stringResource(R.string.games_play_steamvr), enabled = !s.busy && (nativeXr || glasses.usable), large = true, icon = Icons.Filled.PlayArrow, fill = true,
                        modifier = Modifier.fillMaxWidth().testTag("play-steamvr")) { if (enabled) { drop.open = false; a.onPlaySteamVr() } }
                },
            ) { tab ->
                if (tab == GlassesTab.CONTROLLERS) VrControllerGroups(rememberMenuHost())
                else GlassesGroups(rememberMenuHost(), glasses, glassesSettings,
                    onRecenter = GlassesMenuMirror::recenter, inSession = false, tab = tab)
            }
        },
        onOpen = a.onSteamSettings, onPrimary = a.onPlay,
        modifier = modifier.clipToBounds(),
        start = if (narrow) 20.dp else 44.dp, bottom = 44.dp,
        onTextBounds = { words = it },
        background = {
            when {
                games.isEmpty() -> EmptyLibrary(
                    avoid = words,
                    wall = if (owned.isEmpty() && featured.isEmpty()) null else { { CapsuleWall(emptyList(), owned = owned, featured = featured) } },
                ) { Box(Modifier.fillMaxSize().graphicsLayer { scaleX = 1.06f; scaleY = 1.06f }) { WallFade(bottomWhenTall = true) } }
                games.size < WALL_MIN_GAMES -> CapsuleFan(games)
                else -> CapsuleWall(games, owned = owned, featured = featured)
            }
        },
        scrim = { if (games.size >= WALL_MIN_GAMES) WallFade(bottomWhenTall = true) },
        words = {
            val onboardingActive by com.droiddeck.launcher.session.Onboarding.active.collectAsState()
            val onboardingFailed by com.droiddeck.launcher.session.Onboarding.failed.collectAsState()
            val onboardingFacts by com.droiddeck.launcher.session.Onboarding.facts.collectAsState()
            val onboardingRows = com.droiddeck.launcher.session.Onboarding.rows(onboardingActive, onboardingFailed, onboardingFacts)
            val firstRun by com.droiddeck.launcher.session.Onboarding.firstRun.collectAsState()
            val settling = firstRun && onboardingActive.isNotEmpty() && com.droiddeck.launcher.session.Onboarding.pending(onboardingRows)
            val mark: @Composable () -> Unit = {
                Wordmark(if (narrow) 30.dp else 40.dp)
            }
            val runtimeStatus: @Composable () -> Unit = {
                if (!settling && (s.busy || (s.available != null && s.available != s.installed))) RuntimeChip(s)
                else if (!settling && setupNeedsAttention(s)) SecondaryButton(stringResource(R.string.play_needs_you), compact = true,
                    modifier = Modifier.testTag("play-needs-you")) { SetupTabs.openSection = SettingsSection.OVERVIEW }
            }
            if (narrow) Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                mark()
                runtimeStatus()
            } else Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                mark()
                runtimeStatus()
            }
        },
        button = { click ->
            val onboardingActive by com.droiddeck.launcher.session.Onboarding.active.collectAsState()
            val onboardingFailed by com.droiddeck.launcher.session.Onboarding.failed.collectAsState()
            val onboardingFacts by com.droiddeck.launcher.session.Onboarding.facts.collectAsState()
            val onboardingRows = com.droiddeck.launcher.session.Onboarding.rows(onboardingActive, onboardingFailed, onboardingFacts)
            val firstRun by com.droiddeck.launcher.session.Onboarding.firstRun.collectAsState()
            val settling = firstRun && onboardingActive.isNotEmpty() && com.droiddeck.launcher.session.Onboarding.pending(onboardingRows)
            val overall = com.droiddeck.launcher.session.Onboarding.overall(onboardingRows)
            val limitBlocks = com.droiddeck.launcher.core.PhantomProcessLimit.blocksSteam(s.phantomProcessStatus)
            LaunchedEffect(settling) {
                while (settling) {
                    kotlinx.coroutines.delay(2_000)
                    a.onRefreshPhantomStatus()
                }
                a.onRefreshPhantomStatus()
            }
            if (settling) PrimaryButton(
                stringResource(if (limitBlocks) R.string.onboarding_button_finish else R.string.onboarding_button_getting_ready, overall),
                enabled = limitBlocks, main = true, large = true, progress = overall / 100f,
                modifier = Modifier.testTag("play-steam"), onClick = { a.onQueuePlaySteam(); ChildProcessSetup.request?.invoke() ?: a.onShowPhantomGate() },
            ) else CompositionLocalProvider(LocalRingBeckon provides true) {
                PrimaryButton(stringResource(R.string.games_play_steam), enabled = !s.busy, main = true, large = true, icon = Icons.Filled.PlayArrow, modifier = Modifier.testTag("play-steam"), onClick = click)
            }
        },
        rows = { tab -> a.modeSheet(mode, tab, extras) },
    )
}

internal fun Modifier.overhang(by: androidx.compose.ui.unit.Dp = 4.dp): Modifier = layout { measurable, constraints ->
    val e = by.roundToPx()
    val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth + e * 2, constraints.maxHeight + e * 2))
    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(-e, -e) }
}

@Composable
internal fun WallFade(modifier: Modifier = Modifier.fillMaxSize().overhang(), bottomWhenTall: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier) {
        if (bottomWhenTall && maxHeight > maxWidth) {
            // The words sit at the bottom of a tall page, so the art stays clear above them and darkens only behind them.
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to colors.background.copy(alpha = 0.12f),
                        0.5f to colors.background.copy(alpha = 0.18f),
                        0.72f to colors.background.copy(alpha = 0.72f),
                        1f to colors.background.copy(alpha = 0.94f),
                    ),
                ),
            )
        } else {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        0f to colors.background.copy(alpha = 0.86f),
                        0.34f to colors.background.copy(alpha = 0.6f),
                        0.68f to colors.background.copy(alpha = 0.14f),
                        1f to colors.background.copy(alpha = 0.04f),
                    ),
                ),
            )
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.6f to Color.Transparent, 1f to colors.background.copy(alpha = 0.75f))))
        }
    }
}

@Composable
internal fun CapsuleWall(
    games: List<Library.SteamGame>,
    driftMs: Int = if (games.isEmpty()) 75_000 else 40_000,
    modifier: Modifier = Modifier,
    owned: List<Pair<Int, java.io.File>> = emptyList(),
    featured: List<com.droiddeck.launcher.frontend.SteamFeatured.Game> = emptyList(),
    pictures: Boolean = LauncherPictures.held,
) {
    val pal = LocalPalette.current
    val blank = remember(pal) { WallCapsule(Brush.linearGradient(listOf(pal.surface, pal.background)), edge = pal.line) }
    val padding = remember(games, owned, featured) {
        val shown = games.map { it.appId }.toMutableSet()
        val library = owned.filter { shown.add(it.first) }.map { (id, art) -> id.toString() to art }
        val store = if (owned.isEmpty()) featured.filter { shown.add(it.appId) }.map { it.name to it.art } else emptyList()
        (library + store).take((WALL_DISTINCT - games.size).coerceAtLeast(0))
    }
    TiltedWall(games.size + padding.size, driftMs, modifier, pictures = pictures) { i ->
        when {
            i < games.size -> WallCapsule(artBrush(hueOf(games[i].name)), games[i].art)
            i - games.size < padding.size -> padding[i - games.size].let { (seed, art) -> WallCapsule(artBrush(hueOf(seed)), art) }
            else -> blank
        }
    }
}

internal class WallCapsule(val ground: Brush, val art: Any? = null, val edge: Color? = null, val icon: Any? = null, val bar: Color? = null)

@Composable
internal fun TiltedWall(
    count: Int,
    driftMs: Int,
    modifier: Modifier = Modifier,
    capW: androidx.compose.ui.unit.Dp = 112.dp,
    capH: androidx.compose.ui.unit.Dp = 168.dp,
    gap: androidx.compose.ui.unit.Dp = 14.dp,
    corner: androidx.compose.ui.unit.Dp = 10.dp,
    pictures: Boolean = LauncherPictures.held,
    capsule: (index: Int) -> WallCapsule,
) {
    val still = Motion.scale == 0f
    val drift = remember { mutableFloatStateOf(0f) }
    val period = androidx.compose.runtime.rememberUpdatedState(driftMs)
    if (!still) LaunchedEffect(Unit) {
        var shown = 0L
        while (true) withFrameNanos { now ->
            if (shown == 0L) shown = now
            else if (IdleFrames.due(now)) {
                drift.floatValue = ((drift.floatValue + (now - shown) / (period.value * 1_000_000.0 * Motion.scale)) % 1.0).toFloat()
                shown = now
            }
        }
    }
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        val tilt = Math.toRadians(13.0)
        val cos = kotlin.math.cos(tilt).toFloat()
        val sin = kotlin.math.sin(tilt).toFloat()
        val wallW = (maxWidth * cos + maxHeight * sin) * 1.1f
        val wallH = maxOf(maxHeight * 2.4f, (maxWidth * sin + maxHeight * cos) * 1.1f)
        val columns = ((wallW + gap) / (capW + gap)).toInt() + 1
        val perRun = ((wallH + gap) / (capH + gap)).toInt() + 1
        val run = (capH + gap) * perRun
        val cap = with(density) { Size(capW.toPx(), capH.toPx()) }
        val step = with(density) { (capH + gap).toPx() }
        val visibleHeight = maxWidth * sin + maxHeight * cos
        val margin = with(density) { (wallH - visibleHeight).toPx() / 2f }
        val bottom = with(density) { wallH.toPx() } - margin
        // Both directions share a row boundary. Keep one extra row for subpixel placement.
        val phase by remember(perRun, still) {
            derivedStateOf { if (still) 0 else (drift.floatValue * perRun).toInt() }
        }
        val radius = with(density) { corner.toPx() }
        val line = with(density) { 1.dp.toPx() }
        val barH = with(density) { 12.dp.toPx() }
        val indexOf = { c: Int, i: Int -> if (count == 0) 0 else (c * 5 + (i % perRun) * 3) % count }
        val shown = remember(count, columns, perRun) { (0 until columns).flatMap { c -> (0 until perRun).map { indexOf(c, it) } }.distinct() }
        // A stopped window keeps what its last frame drew, so the wall leaves as a whole and not only its pictures.
        if (!pictures) return@BoxWithConstraints
        val looks = HashMap<Int, Pair<WallCapsule, Painter?>>(shown.size * 2)
        // Compose can keep a removed node and its draw block for a long time, so the pictures leave the map with the wall.
        val drawn = remember { arrayOfNulls<HashMap<Int, Pair<WallCapsule, Painter?>>>(1) }
        drawn[0] = looks
        DisposableEffect(Unit) { onDispose { drawn[0]?.clear() } }
        for (index in shown) key(index) {
            val look = capsule(index)
            looks[index] = look to (look.art?.let { rememberCapsuleArt(it, cap, radius) } ?: look.icon?.let { rememberIcon(it) })
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(gap),
            modifier = Modifier
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .offset(x = -(wallW - maxWidth) / 2, y = -(wallH - maxHeight) / 2)
                .requiredSize(wallW, wallH)
                .graphicsLayer { rotationZ = -13f },
        ) {
            repeat(columns) { c ->
                val first = if (c % 2 == 0) phase else perRun - phase - 1
                val start = (first + (margin / step).toInt() - 1).coerceAtLeast(0)
                val end = (first + (bottom / step).toInt() + 3).coerceAtMost(perRun * 2)
                Spacer(
                    Modifier.width(capW).wrapContentHeight(Alignment.Top, unbounded = true).height(run * 2 - gap)
                        .graphicsLayer {
                            val shift = if (still) 0f else run.toPx() * drift.floatValue
                            translationY = if (c % 2 == 0) -shift else shift - run.toPx()
                        }
                        .drawBehind {
                            for (i in start until end) {
                                val (look, art) = looks[indexOf(c, i)] ?: continue
                                val top = i * step
                                inset(0f, top, 0f, size.height - top - cap.height) { drawCapsule(look, art, radius, line, barH) }
                            }
                        },
                )
            }
        }
    }
}

@Composable
private fun rememberCapsuleArt(model: Any, size: Size, radius: Float): Painter {
    val context = LocalContext.current
    val w = size.width.roundToInt()
    val h = size.height.roundToInt()
    return rememberAsyncImagePainter(
        remember(model, w, h, radius) {
            ImageRequest.Builder(context).data(model).apply { if (w > 0 && h > 0) this.size(w, h) }.scale(Scale.FILL)
                .transformations(RoundedCornersTransformation(radius)).build()
        },
    )
}

@Composable
private fun rememberIcon(model: Any): Painter =
    if (model is Int) androidx.compose.ui.res.painterResource(model) else rememberAsyncImagePainter(model)

private fun DrawScope.drawCapsule(look: WallCapsule, art: Painter?, radius: Float, line: Float, barH: Float = 0f) {
    drawRoundRect(look.ground, size = size, cornerRadius = CornerRadius(radius))
    look.bar?.let { drawRect(it, Offset(0f, size.height - barH), Size(size.width, barH)) }
    if (art != null && look.icon != null) {
        val side = minOf(size.width, size.height - (if (look.bar != null) barH else 0f)) * 0.5f
        val cy = (size.height - (if (look.bar != null) barH else 0f)) / 2f
        translate((size.width - side) / 2f, cy - side / 2f) { with(art) { draw(Size(side, side)) } }
    } else if (art != null) with(art) { draw(size) }
    look.edge?.let {
        drawRoundRect(it, Offset(line / 2, line / 2), Size(size.width - line, size.height - line), CornerRadius(radius - line / 2), style = Stroke(line))
    }
}

@Composable
private fun CapsuleFan(games: List<Library.SteamGame>) {
    val pal = LocalPalette.current
    val density = LocalDensity.current
    val transition = rememberInfiniteTransition(label = "fan")
    val floats = listOf(9_000, 11_000, 13_000).map { ms ->
        transition.animateFloat(0f, 1f, infiniteRepeatable(tween(ms, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "float")
    }
    val still = Motion.scale == 0f
    val landscape = listOf(
        FanSlot(0.54f, 0.14f, 0.62f, -9f),
        FanSlot(0.70f, 0.24f, 0.56f, 5f),
        FanSlot(0.40f, 0.30f, 0.50f, -17f),
    )
    // A tall page sizes the cards from its width, so they fit any aspect; heights are fractions of the width.
    val portrait = listOf(
        FanSlot(0.27f, 0.11f, 0.70f, -9f),
        FanSlot(0.55f, 0.19f, 0.64f, 5f),
        FanSlot(0.04f, 0.26f, 0.56f, -17f),
    )
    BoxWithConstraints(
        Modifier.fillMaxSize().drawBehind {
            drawRect(
                Brush.radialGradient(
                    listOf(pal.signal.copy(alpha = 0.14f), Color.Transparent),
                    center = if (size.height > size.width) Offset(size.width * 0.55f, size.height * 0.28f) else Offset(size.width * 0.68f, size.height * 0.45f),
                    radius = if (size.height > size.width) size.width * 0.9f else size.height * 0.6f,
                ),
            )
        },
    ) {
        val radius = with(density) { 14.dp.toPx() }
        val tall = maxHeight > maxWidth
        val slots = if (tall) portrait else landscape
        for (i in games.indices.reversed()) {
            val slot = slots[i]
            val h = if (tall) maxWidth * slot.height else maxHeight * slot.height
            val x = if (tall) {
                // The lean and the float swing the corners out by about h/2 * sin(angle).
                val swing = h * kotlin.math.sin(Math.toRadians(kotlin.math.abs(slot.lean) + 2.0)).toFloat() / 2f
                (maxWidth * slot.x).coerceIn(swing, (maxWidth - h * 2f / 3f - swing).coerceAtLeast(swing))
            } else maxWidth * slot.x
            val v: State<Float> = floats[i]
            val look = WallCapsule(artBrush(hueOf(games[i].name)), games[i].art)
            val art = look.art?.let { rememberCapsuleArt(it, with(density) { Size((h * 2f / 3f).toPx(), h.toPx()) }, radius) }
            Spacer(
                Modifier
                    .offset(x = x, y = maxHeight * slot.y)
                    .size(h * 2f / 3f, h)
                    .graphicsLayer {
                        val t = if (still) 0f else v.value
                        rotationZ = slot.lean + 2f * t
                        translationY = -12.dp.toPx() * t
                        shadowElevation = 24.dp.toPx()
                        shape = RoundedCornerShape(14.dp)
                        clip = false
                    }
                    .drawBehind { drawCapsule(look, art, radius, 0f) },
            )
        }
    }
}

private class FanSlot(val x: Float, val y: Float, val height: Float, val lean: Float)
