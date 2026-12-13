package com.droiddeck.launcher.gameport.feature.library

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/LibraryScreen.kt

import androidx.compose.material.icons.rounded.Download
import com.droiddeck.launcher.gameport.core.designsystem.NoticeTone
import com.droiddeck.launcher.gameport.core.designsystem.StatusNoticeWidth
import com.droiddeck.launcher.gameport.core.designsystem.StatusNotice
import com.droiddeck.launcher.gameport.core.designsystem.ConnectionNotice
import com.droiddeck.launcher.gameport.core.model.SteamConnection
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.material.icons.rounded.ErrorOutline
import com.droiddeck.launcher.gameport.core.designsystem.GlassIconButton
import android.view.KeyEvent as AndroidKeyEvent
import android.content.Intent
import androidx.compose.animation.Crossfade
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.size
import com.droiddeck.launcher.gameport.core.model.ContinueScope
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.draw.blur
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.gameport.core.model.DisplaySettings
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.model.LibrarySort
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Check
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.GameImage
import com.droiddeck.launcher.gameport.core.designsystem.TourIds
import com.droiddeck.launcher.gameport.core.designsystem.tourTarget
import com.droiddeck.launcher.gameport.core.designsystem.GamePortLogo
import androidx.compose.foundation.layout.size
import com.droiddeck.launcher.gameport.core.designsystem.GlassChip
import com.droiddeck.launcher.gameport.core.designsystem.glass
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.ArrowDropDown
import com.droiddeck.launcher.gameport.core.designsystem.GlassSearchField
import com.droiddeck.launcher.gameport.core.designsystem.PillTabs

@Composable
fun LibraryScreen(
    onGameClick: (Int) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSteamSettings: () -> Unit,
    onOpenUpdates: () -> Unit,
    onOpenGameSettings: (Int) -> Unit,
    onOpenCompat: () -> Unit,
    onOpenStore: () -> Unit,
    onOpenStoreGame: (Int) -> Unit,
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LibraryContent(
        uiState = uiState,
        onQueryChanged = viewModel::onQueryChanged,
        onTabSelected = viewModel::onTabSelected,
        onSortSelected = viewModel::onSortSelected,
        onFiltersChanged = viewModel::onFiltersChanged,
        // The game's page explains first what it must (a missing permission), so it opens instead when the game cannot start straight away.
        onPlay = { game -> viewModel.playIntent(game)?.let(context::startActivity) ?: onGameClick(game.appId) },
        onGameClick = onGameClick,
        onOpenDownloads = onOpenDownloads,
        onOpenSettings = onOpenSettings,
        onOpenSteamSettings = onOpenSteamSettings,
        onOpenUpdates = onOpenUpdates,
        onOpenCompat = onOpenCompat,
        onOpenStore = onOpenStore,
        onOpenStoreGame = onOpenStoreGame,
        onPatchAll = viewModel::onPatchAll,
        onStopPatchAll = viewModel::onStopPatchAll,
        onClosePatchAll = viewModel::onClosePatchAll,
        menu = GameMenuActions(
            onOpen = onGameClick,
            onPlay = { game -> viewModel.playIntent(game)?.let(context::startActivity) ?: onGameClick(game.appId) },
            onSettings = onOpenGameSettings,
            onToggleFavorite = viewModel::onToggleFavorite,
            onUpdate = viewModel::onUpdate,
            onRepatch = viewModel::onRepatch,
            onHide = viewModel::onHide,
        ),
    )
}

@Composable
internal fun LibraryContent(
    uiState: LibraryUiState,
    onQueryChanged: (String) -> Unit,
    onTabSelected: (LibraryTab) -> Unit,
    onSortSelected: (LibrarySort) -> Unit,
    onFiltersChanged: (LibraryFilters) -> Unit,
    onPlay: (Game) -> Unit,
    onGameClick: (Int) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSteamSettings: () -> Unit,
    onOpenUpdates: () -> Unit,
    onOpenCompat: () -> Unit = {},
    onOpenStore: () -> Unit = {},
    onOpenStoreGame: (Int) -> Unit = {},
    menu: GameMenuActions = GameMenuActions(),
    onPatchAll: () -> Unit = {},
    onStopPatchAll: () -> Unit = {},
    onClosePatchAll: () -> Unit = {},
) {
    Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
        when (uiState) {
            LibraryUiState.Loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
            is LibraryUiState.Content -> Shelf(uiState, onQueryChanged, onTabSelected, onSortSelected, onFiltersChanged, onPlay, onGameClick, onOpenDownloads, onOpenSettings, onOpenSteamSettings, onOpenUpdates, onOpenCompat, onOpenStore, onOpenStoreGame, menu, onPatchAll, onStopPatchAll, onClosePatchAll)
        }
    }
}

/**
 * The home: the highlighted game's banner, then rows of covers (the last games started, the starred
 * ones, all of them) scrolling down. The scroll settles on a row, so a cover is never left cut in the
 * middle. The artwork of the highlighted game fills the screen behind; the highlight follows the
 * controller ray or gamepad focus, and stays on the last game pointed at.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Shelf(
    state: LibraryUiState.Content,
    onQueryChanged: (String) -> Unit,
    onTabSelected: (LibraryTab) -> Unit,
    onSortSelected: (LibrarySort) -> Unit,
    onFiltersChanged: (LibraryFilters) -> Unit,
    onPlay: (Game) -> Unit,
    onGameClick: (Int) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSteamSettings: () -> Unit,
    onOpenUpdates: () -> Unit,
    onOpenCompat: () -> Unit,
    onOpenStore: () -> Unit,
    onOpenStoreGame: (Int) -> Unit,
    menu: GameMenuActions,
    onPatchAll: () -> Unit,
    onStopPatchAll: () -> Unit,
    onClosePatchAll: () -> Unit,
) {
    var menuGame by remember { mutableStateOf<Game?>(null) }
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    // The window of "patch all": opened by the button that starts it, and by the same button while it runs. Closing it stops nothing.
    var patchWindow by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var highlightedId by remember(state.tab, state.query) { mutableStateOf<Int?>(null) }
    // The game of the new-versions carousel being pointed at: its picture fills the page behind, as a cover's does.
    var highlightedNew by remember(state.tab, state.query) { mutableStateOf<com.droiddeck.launcher.gameport.core.model.AndroidApp?>(null) }
    val highlighted = remember(state, highlightedId) {
        (state.continueGames + state.favoriteGames + state.allGames).firstOrNull { it.appId == highlightedId }
            ?: state.lastPlayed
            ?: state.allGames.firstOrNull()
    }
    // The list below the header changes with the tab and the search: it starts again from its top, instead of staying at a position that no longer means anything.
    LaunchedEffect(state.tab, state.query) { listState.scrollToItem(0) }
    val rootFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { rootFocus.requestFocus() } }
    val display = state.appearance

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(rootFocus)
            .focusTarget()
            .onPreviewKeyEvent { event ->
                if (!state.showTabs || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key.nativeKeyCode) {
                    AndroidKeyEvent.KEYCODE_BUTTON_L1 -> onTabSelected(LibraryTab.VR).let { true }
                    AndroidKeyEvent.KEYCODE_BUTTON_R1 -> onTabSelected(LibraryTab.FLAT).let { true }
                    else -> false
                }
            },
    ) {
        if (display.backdrop) Backdrop(highlightedNew?.art(com.droiddeck.launcher.gameport.core.model.ArtSlot.BANNER, com.droiddeck.launcher.gameport.core.model.ArtSlot.HEADER, com.droiddeck.launcher.gameport.core.model.ArtSlot.COVER) ?: highlighted?.heroArt, display.backdropStrength)

        Column(Modifier.fillMaxSize()) {
            Header(state, onQueryChanged, onTabSelected, { filtersOpen = true }, onOpenDownloads, onOpenSettings, onOpenSteamSettings, onOpenUpdates, onOpenCompat, onOpenStore, onOpenStoreGame) {
                if (!state.patchAll.running) onPatchAll()
                patchWindow = true
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                // The card that tells it in words, when the player chose it and has not folded it.
                item(key = "alert-card") { AlertCard(onOpenGame = onOpenStoreGame) }
                if (state.newAndroid.isNotEmpty()) {
                    item(key = "android-new") {
                        Box(Modifier.tourTarget(TourIds.HOME_NEW)) { NewAndroidRail(
                            state.newAndroid,
                            state.newPrices,
                            display.coverSize.dp.dp,
                            display.newRailSize,
                            onHighlight = { app -> highlightedNew = app; if (app != null) highlightedId = null },
                        ) { id -> if (state.anyKind.any { it.appId == id }) onGameClick(id) else onOpenStoreGame(id) } }
                    }
                }
                if (state.continueGames.isNotEmpty()) {
                    item(key = "continue") { Rail(RowKind.CONTINUE, state.continueGames, state, onGameClick, onPlay, onMenu = { menuGame = it }) { highlightedId = it } }
                }
                if (state.favoriteGames.isNotEmpty()) {
                    item(key = "favorites") { Rail(RowKind.FAVORITES, state.favoriteGames, state, onGameClick, onPlay, onMenu = { menuGame = it }) { highlightedId = it } }
                }
                if (state.allGames.isEmpty()) {
                    item(key = "empty") {
                        val message = when {
                            state.isScanning -> R.string.gp_library_scanning
                            state.libraryIsEmpty -> R.string.gp_library_empty
                            else -> R.string.gp_library_no_match
                        }
                        Text(stringResource(message), modifier = Modifier.padding(32.dp))
                    }
                } else {
                    item(key = "all") {
                        Box(Modifier.tourTarget(TourIds.HOME_ALL)) { Rail(
                            kind = RowKind.ALL,
                            games = state.allGames,
                            state = state,
                            onGameClick = onGameClick,
                            onPlay = onPlay,
                            onMenu = { menuGame = it },
                            trailing = {
                                SortPill(display.sort, onSortSelected)
                                InstallFilterPill(state.filters.install) { onFiltersChanged(state.filters.copy(install = it)) }
                            },
                            onHighlight = { highlightedId = it },
                        ) }
                    }
                }
            }
        }

        // Over the top edge, so showing or hiding it never moves the content below.
        if (state.isScanning) {
            val scan = state.scanProgress
            Column(Modifier.fillMaxWidth().align(Alignment.TopCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                if (scan != null && scan.total > 0) LinearProgressIndicator(progress = { scan.done.toFloat() / scan.total }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                // What the bar counts, so a long scan says where it is.
                if (scan != null && scan.total > 0) Text(
                    stringResource(R.string.gp_library_scan_progress, scan.done, scan.total),
                    modifier = Modifier.padding(top = 6.dp).background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                )
            }
        }

        menuGame?.let { game ->
            GameMenu(
                game = game,
                installed = game.appId in state.installedIds,
                hasUpdate = game.appId in state.updatable,
                needsAttention = game.appId in state.attention,
                favorite = game.appId in state.favoriteIds,
                actions = menu,
                onDismiss = { menuGame = null },
            )
        }

        if (patchWindow) {
            state.patchAll.progress?.let { progress ->
                com.droiddeck.launcher.gameport.core.designsystem.PatchAllDialog(
                    state = progress,
                    names = state.anyKind.associate { it.appId to it.name },
                    onClose = {
                        patchWindow = false
                        if (progress.finished) onClosePatchAll()
                    },
                    onStop = onStopPatchAll,
                )
            }
        }
        FilterOverlay(open = filtersOpen, filters = state.filters, onChange = onFiltersChanged, onClose = { filtersOpen = false })
    }
}

/** A picture to show behind the library, and what to try when it is missing. */

/** The artwork of [game] behind the library: the weaker [strength] is, the darker and blurrier it gets. */
@Composable
private fun Backdrop(art: com.droiddeck.launcher.gameport.core.model.Art?, strength: Int) {
    // 50 is the look the library always had; below it the art is dimmed more and blurred, above it clearer.
    val dim = ((100 - strength) / 50f).coerceAtLeast(0.1f)
    val blur = (((50 - strength).coerceAtLeast(0)) * 0.4f).dp
    Crossfade(targetState = art, label = "backdrop", modifier = Modifier.fillMaxSize()) { shown ->
        if (shown != null) {
            GameImage(art = shown, contentDescription = null, modifier = Modifier.fillMaxSize().blur(blur))
        }
    }
    fun shade(alpha: Float) = Color(0xFF101418).copy(alpha = (alpha * dim).coerceIn(0f, 1f))
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to shade(0.8f), 0.45f to shade(0.4f), 1f to shade(0.95f))))
}

/** A titled row of covers. */
@Composable
private fun Rail(
    kind: RowKind,
    games: List<Game>,
    state: LibraryUiState.Content,
    onGameClick: (Int) -> Unit,
    onPlay: (Game) -> Unit,
    onMenu: (Game) -> Unit,
    trailing: (@Composable () -> Unit)? = null,
    onHighlight: (Int) -> Unit,
) {
    val display = state.appearance
    // On a headset the "continue" row says whose games it lists: both tabs', or the tab shown.
    val title = if (kind == RowKind.CONTINUE && state.showTabs) {
        stringResource(
            when {
                display.continueScope == ContinueScope.ALL -> R.string.gp_library_row_continue_all
                state.tab == LibraryTab.VR -> R.string.gp_library_row_continue_vr
                else -> R.string.gp_library_row_continue_flat
            },
        )
    } else {
        stringResource(kind.title)
    }
    // The zoom and the ring of the highlighted cover reach past its edges; the row keeps that room so nothing is cut or covers the title above.
    val overshoot = (display.coverSize.dp * 1.5f * ZOOM_OVERSHOOT + RING_ROOM_DP).dp

    // The pill that names the highlighted game is drawn here, over the covers and not inside the card, so a long name is
    // never cut at the card's edge. It stays while the card or the pill itself is pointed at or has the focus.
    val scope = rememberCoroutineScope()
    var origin by remember { mutableStateOf(Offset.Zero) }
    val cardPositions = remember { mutableStateMapOf<Int, Offset>() }
    var activeId by remember { mutableStateOf<Int?>(null) }
    var pillHeld by remember { mutableStateOf(false) }
    var hide by remember { mutableStateOf<Job?>(null) }
    fun hideSoon(id: Int) {
        hide?.cancel()
        // A short delay lets the pointer travel from the cover to the pill without the pill vanishing on the way.
        hide = scope.launch {
            delay(PILL_HIDE_DELAY_MS)
            if (!pillHeld && activeId == id) activeId = null
        }
    }

    Box(Modifier.onGloballyPositioned { origin = it.positionInRoot() }) {
        Column {
            Row(
                Modifier.padding(start = 32.dp, end = 32.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                trailing?.invoke()
            }
            LazyRow(
                // With the pill, the room above the covers is the pill's own.
                contentPadding = PaddingValues(start = 32.dp, end = 32.dp, top = if (display.heroBanner) 0.dp else overshoot, bottom = overshoot),
                horizontalArrangement = Arrangement.spacedBy(display.coverSpacing.dp.dp),
            ) {
                items(games, key = { it.appId }) { game ->
                    GameCard(
                        game = game,
                        onClick = { onGameClick(game.appId) },
                        onLongClick = { onMenu(game) },
                        needsAttention = game.appId in state.attention,
                        needsPatch = game.appId in state.patchToApply,
                        hasQuestion = game.appId in state.questions,
                        hasUpdate = game.appId in state.updatable,
                isUpdating = game.appId in state.updating,
                        compat = state.compat[game.appId],
                        showTitle = display.coverTitles,
                        favorite = game.appId in state.favoriteIds,
                        hover = display.hoverAnimation,
                        showPill = display.heroBanner,
                        pillSize = display.pillSize,
                        keepHighlighted = pillHeld && activeId == game.appId,
                        onPositioned = { cardPositions[game.appId] = it },
                        onHighlightChanged = { active ->
                            if (active) {
                                hide?.cancel()
                                activeId = game.appId
                                onHighlight(game.appId)
                            } else {
                                hideSoon(game.appId)
                            }
                        },
                        modifier = Modifier.width(display.coverSize.dp.dp),
                    )
                }
            }
        }
        if (display.heroBanner) {
            val shown = games.firstOrNull { it.appId == activeId }
            val position = shown?.let { cardPositions[it.appId] }
            if (shown != null && position != null) {
                val installed = shown.appId in state.installedIds
                PlayPill(
                    name = shown.name,
                    size = display.pillSize,
                    canPlay = installed,
                    // Starting the game from the library, or its page when it is not installed.
                    onPlay = { if (installed) onPlay(shown) else onGameClick(shown.appId) },
                    onHeld = { held ->
                        pillHeld = held
                        if (held) hide?.cancel() else hideSoon(shown.appId)
                    },
                    modifier = Modifier.offset { IntOffset((position.x - origin.x).roundToInt(), (position.y - origin.y).roundToInt()) },
                )
            }
        }
    }
}

/** How long the pill stays after the pointer leaves the cover, for the trip to the pill. */
private const val PILL_HIDE_DELAY_MS = 180L

/** The rows of the home. */
private enum class RowKind(val title: Int) {
    CONTINUE(R.string.gp_library_row_continue),
    FAVORITES(R.string.gp_library_row_favorites),
    ALL(R.string.gp_library_row_all),
}

/** The filter of the "all games" row: an icon as thick as the sort pill, opening a small menu to show all games, the installed ones or the others. Filled while it narrows the row. */
@Composable
private fun InstallFilterPill(install: InstallFilter, onSelect: (InstallFilter) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    Box {
        Row(
            Modifier
                .glass(shape)
                .then(if (install != InstallFilter.ALL) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f), shape) else Modifier)
                .clickable { open = true }
                .padding(horizontal = 8.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.FilterList, contentDescription = stringResource(R.string.gp_library_filters), tint = Color.White, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                InstallFilter.ALL to R.string.gp_filter_all,
                InstallFilter.INSTALLED to R.string.gp_filter_installed,
                InstallFilter.NOT_INSTALLED to R.string.gp_filter_not_installed,
            ).forEach { (option, label) ->
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    leadingIcon = { if (option == install) Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) else Spacer(Modifier.size(18.dp)) },
                    onClick = { open = false; onSelect(option) },
                )
            }
        }
    }
}

/** The order of the "all games" row, chosen in a small menu. */
@Composable
private fun SortPill(sort: LibrarySort, onSelect: (LibrarySort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun label(value: LibrarySort) = when (value) {
        LibrarySort.RECENTLY_ADDED -> R.string.gp_library_sort_added
        LibrarySort.NAME -> R.string.gp_library_sort_name
        LibrarySort.RECENTLY_PLAYED -> R.string.gp_library_sort_played
        LibrarySort.RECENTLY_INSTALLED -> R.string.gp_library_sort_installed
    }
    Box {
        // Low on purpose: the pill above a highlighted cover sits right under this row and must not touch it.
        Row(
            Modifier
                .glass(RoundedCornerShape(50))
                .clickable { open = true }
                .padding(start = 10.dp, end = 4.dp, top = 1.dp, bottom = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.gp_library_sort, stringResource(label(sort))), style = MaterialTheme.typography.labelMedium, color = Color.White)
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            LibrarySort.entries.forEach { option ->
                DropdownMenuItem(text = { Text(stringResource(label(option))) }, onClick = { open = false; onSelect(option) })
            }
        }
    }
}

@Composable
private fun Header(
    state: LibraryUiState.Content,
    onQueryChanged: (String) -> Unit,
    onTabSelected: (LibraryTab) -> Unit,
    onOpenFilters: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSteamSettings: () -> Unit,
    onOpenUpdates: () -> Unit,
    onOpenCompat: () -> Unit,
    onOpenStore: () -> Unit,
    onOpenAlertGame: (Int) -> Unit,
    onPatchAll: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The spacing and the size of the buttons are the ones of the shop's header: 12 dp apart, 48 dp each.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            GamePortLogo(Modifier.size(40.dp))
            // The invitation to the project's Discord, small and round, next to the logo.
            com.droiddeck.launcher.gameport.core.designsystem.DiscordRoundButton()
            // The bell of the games that got an Android version, right after it.
            AlertBell(onOpenGame = onOpenAlertGame, onOpenStorage = onOpenSettings)
            GlassSearchField(
                value = state.query,
                onValueChange = onQueryChanged,
                placeholder = stringResource(R.string.gp_library_search_hint),
                modifier = Modifier.weight(1f).tourTarget(TourIds.HOME_SEARCH),
            )
            // The number of filters narrowing the list sits on the button, so a filter left on is never a mystery.
            Box(Modifier.tourTarget(TourIds.HOME_FILTERS)) {
                GlassIconButton(onClick = onOpenFilters, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.FilterList, contentDescription = stringResource(R.string.gp_library_filters))
                }
                val active = state.filters.activeCount
                if (active > 0) {
                    Text(
                        text = active.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(18.dp)
                            .background(MaterialTheme.colorScheme.primary, androidx.compose.foundation.shape.CircleShape)
                            .wrapContentSize(Alignment.Center),
                    )
                }
            }
            // How many games are being installed sits on the button, as the filters do.
            Box(Modifier.tourTarget(TourIds.HOME_DOWNLOADS)) {
                GlassIconButton(onClick = onOpenDownloads, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.Download, contentDescription = stringResource(R.string.gp_library_downloads))
                }
                if (state.installing > 0) {
                    Text(
                        text = state.installing.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(18.dp)
                            .background(MaterialTheme.colorScheme.primary, androidx.compose.foundation.shape.CircleShape)
                            .wrapContentSize(Alignment.Center),
                    )
                }
            }
            // The shop and the table of compatibility each have their own button.
            GlassIconButton(onClick = onOpenStore, modifier = Modifier.size(48.dp).tourTarget(TourIds.HOME_STORE)) {
                Icon(Icons.Filled.Storefront, contentDescription = stringResource(R.string.gp_library_store), tint = Color(0xFF4FC3F7))
            }
            // The table of compatibility: a big wrench with a list, the same mark as the header of the table.
            GlassIconButton(onClick = onOpenCompat, modifier = Modifier.size(48.dp).tourTarget(TourIds.HOME_COMPAT)) {
                com.droiddeck.launcher.gameport.core.designsystem.CompatToolsIcon(size = 32.dp, contentDescription = stringResource(R.string.gp_library_compat))
            }
            GlassIconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp).tourTarget(TourIds.HOME_SETTINGS)) {
                Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.gp_library_settings))
            }
        }
        val patchAllVisible = state.patchAll.behind > 0 || state.patchAll.running
        if (state.showTabs || state.appUpdate != null || state.updates.isNotEmpty() || state.connection != SteamConnection.ONLINE || patchAllVisible) {
            val tabs: @Composable () -> Unit = {
                PillTabs(
                    labels = listOf(stringResource(R.string.gp_library_tab_vr), stringResource(R.string.gp_library_tab_flat)),
                    selectedIndex = state.tab.ordinal,
                    onSelect = { onTabSelected(LibraryTab.entries[it]) },
                    modifier = Modifier.width(StatusNoticeWidth).tourTarget(TourIds.HOME_TABS),
                )
            }
            val offline: @Composable () -> Unit = { ConnectionNotice(state.connection, onClick = onOpenSteamSettings) }
            val update: @Composable () -> Unit = {
                state.appUpdate?.let { StatusNotice(stringResource(R.string.gp_library_app_update, it), icon = Icons.Rounded.Download, onClick = onOpenUpdates, tone = NoticeTone.UPDATE) }
            }
            // Installed games with a newer build, in green; a name too long for the notice is cut.
            val gameUpdates: @Composable () -> Unit = {
                if (state.updates.isNotEmpty()) {
                    StatusNotice(
                        label = if (state.updates.size == 1) stringResource(R.string.gp_library_game_update_one, state.updates.first())
                        else stringResource(R.string.gp_library_game_update_many, state.updates.size),
                        icon = Icons.Rounded.Download,
                        onClick = onOpenDownloads,
                        tone = NoticeTone.UPDATE,
                    )
                }
            }
            // Games patched by an older GamePort: one press patches them all, and the notice shows how far it is.
            val patchAll: @Composable () -> Unit = {
                if (patchAllVisible) {
                    val progress = state.patchAll.progress
                    StatusNotice(
                        label = if (state.patchAll.running && progress != null) stringResource(R.string.gp_library_patch_all_running, (progress.done + 1).coerceAtMost(progress.total), progress.total)
                        else stringResource(R.string.gp_library_patch_all, state.patchAll.behind),
                        icon = Icons.Filled.Build,
                        onClick = onPatchAll,
                        tone = NoticeTone.ATTENTION,
                    )
                }
            }
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                // Wide enough, the tabs stay centred, the offline notice sits at the left and the updates at the
                // right (the app's above the games'); otherwise everything goes below the tabs.
                if (maxWidth >= StatusNoticeWidth * 3 + 64.dp) {
                    Box(Modifier.fillMaxWidth()) {
                        Box(Modifier.align(Alignment.TopStart)) { offline() }
                        if (state.showTabs) Box(Modifier.align(Alignment.TopCenter)) { tabs() }
                        Column(Modifier.align(Alignment.TopEnd), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.End) {
                            update()
                            gameUpdates()
                            patchAll()
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (state.showTabs) tabs()
                        offline()
                        update()
                        gameUpdates()
                        patchAll()
                    }
                }
            }
        }
    }
}


/** How much of its height a highlighted cover grows by, per side, and the room for the ring around it. */
private const val ZOOM_OVERSHOOT = 0.016f
private const val RING_ROOM_DP = 8f
