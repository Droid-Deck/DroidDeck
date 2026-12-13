package com.droiddeck.launcher.gameport.feature.library

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/LibraryViewModel.kt

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Intent
import com.droiddeck.launcher.gameport.core.model.ContinueScope
import com.droiddeck.launcher.gameport.core.model.DisplaySettings
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.model.LibrarySort
import com.droiddeck.launcher.gameport.core.model.SteamConnection
import com.droiddeck.launcher.gameport.core.model.Library
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.di.HiltViewModel
import com.droiddeck.launcher.gameport.core.model.PatchAllInfo
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface LibraryUiState {
    data object Loading : LibraryUiState

    data class Content(
        /** Games after search and filters. */
        val games: List<Game>,
        val isScanning: Boolean,
        /** How many apps of the account the scan has looked at out of how many, while it counts them. */
        val scanProgress: com.droiddeck.launcher.gameport.core.model.ScanProgress? = null,
        val query: String,
        val tab: LibraryTab,
        /** The VR / Flat tabs are only offered on headsets. */
        val showTabs: Boolean,
        val libraryIsEmpty: Boolean,
        /** Every game this device can show, whatever tab is selected: the "continue" row spans VR and flat games. */
        val anyKind: List<Game> = games,
        /** Games that need the player's attention (an outdated patch, a problem suspected, a save conflict...). */
        val attention: Set<Int> = emptySet(),
        /** Among them, the games with a patch to apply. */
        val patchToApply: Set<Int> = emptySet(),
        /** The games that have a question for the player (blue mark), which are not problems. */
        val questions: Set<Int> = emptySet(),
        /** What the players who use this kind of device say of the games they said enough about. */
        val compat: Map<Int, com.droiddeck.launcher.gameport.core.model.CompatLevel> = emptyMap(),
        /** What is shown besides the covers: the artwork behind them, the names, their size. */
        val appearance: DisplaySettings = DisplaySettings(),
        /** The rows of the home: the last games started, the starred ones, then everything in the chosen order. */
        val continueGames: List<Game> = emptyList(),
        val favoriteGames: List<Game> = emptyList(),
        val allGames: List<Game> = games,
        /** What the player narrowed the library down to (the filter panel). */
        val filters: LibraryFilters = LibraryFilters(),
        val favoriteIds: Set<Int> = emptySet(),
        val installedIds: Set<Int> = emptySet(),
        /** The game started most recently, which the banner shows until another is highlighted. */
        val lastPlayed: Game? = null,
        /** Names of the installed games Steam has a newer build for. */
        val updates: List<String> = emptyList(),
        /** The version of GamePort itself that can be installed, when a newer one exists. */
        val appUpdate: String? = null,
        /** Installed games with a newer build, to mark their covers in green. */
        val updatable: Set<Int> = emptySet(),
        /** Installed games whose update is going on: a spinner on their cover. */
        val updating: Set<Int> = emptySet(),
        /** How GamePort stands with Steam; a notice shows when it is not connected. */
        val connection: SteamConnection = SteamConnection.ONLINE,
        /** How many installed games are behind on patches, and the run that patches them. */
        val patchAll: PatchAllInfo = PatchAllInfo(0, null),
        /** How many games are being installed, shown on the downloads button. */
        val installing: Int = 0,
        /** The games whose Android version arrived this week, for the low row above the covers. */
        val newAndroid: List<com.droiddeck.launcher.gameport.core.model.AndroidApp> = emptyList(),
        /** What those games cost now in the country of the device, for the label on their banner. */
        val newPrices: Map<Int, com.droiddeck.launcher.gameport.core.model.StorePrice> = emptyMap(),
    ) : LibraryUiState
}

private class HeaderInfo(val games: List<String>, val app: String?, val connection: SteamConnection, val ids: Set<Int>, val patchAll: PatchAllInfo, val installing: Int = 0, val updating: Set<Int> = emptySet())

@HiltViewModel
class LibraryViewModel @Inject constructor(
    repository: SteamLibraryRepository,
    headsetDetector: HeadsetDetector,
    attention: AttentionSource,
    appearance: AppearancePreference,
    history: HistorySource,
    private val actions: LibraryActions,
    private val updates: UpdatesSource,
    private val catalog: AndroidCatalogSource,
) : ViewModel() {
    private val query = MutableStateFlow("")
    private val tab = MutableStateFlow(LibraryTab.VR)
    private val filters = MutableStateFlow(LibraryFilters())
    private val showTabs = headsetDetector.isHeadset()

    private val shelf: Flow<LibraryUiState.Content> = combine(
        combine(repository.observeLibrary(), query, tab, combine(attention.observe(), attention.observePatches(), attention.observeQuestions()) { all, patches, questions -> Triple(all, patches, questions) }, combine(appearance.observe(), history.observe(), filters) { shown, played, narrowed -> Triple(shown, played, narrowed) }) { library, query, tab, (outdated, patches, questions), (shown, played, narrowed) ->
            library.toUiState(query, tab, showTabs).copy(attention = outdated, patchToApply = patches, questions = questions, compat = played.compat).arranged(shown, played, narrowed)
        },
        combine(
            combine(updates.observe(), updates.observeApp(), updates.observeConnection(), updates.observeIds(), updates.observePatchAll()) { games, app, connection, ids, patchAll -> HeaderInfo(games, app, connection, ids, patchAll) },
            combine(updates.observeInstalling(), updates.observeUpdating()) { installing, updating -> installing to updating },
        ) { info, (installing, updating) -> HeaderInfo(info.games, info.app, info.connection, info.ids, info.patchAll, installing, updating) },
    ) { state, info -> state.copy(updates = info.games, appUpdate = info.app, connection = info.connection, updatable = info.ids, updating = info.updating, patchAll = info.patchAll, installing = info.installing) }

    val uiState: StateFlow<LibraryUiState> = combine(shelf, catalog.observe(), tab, catalog.observePrices()) { state, android, shownTab, prices ->
        // A search looks through the library and shows no row; a device without VR is shown flat games only.
        val vr = if (state.showTabs) shownTab == LibraryTab.VR else false
        // The new versions of the games the account does not have, the latest arrival first (the catalog sorts them); the games it has are in its library.
        val owned = state.anyKind.map { it.appId }.toSet()
        val arrivals = if (state.query.isBlank()) android?.arrivals(java.time.LocalDate.now(), vr = vr).orEmpty().filter { it.appid !in owned } else emptyList()
        state.copy(
            newAndroid = arrivals,
            newPrices = arrivals.mapNotNull { app -> prices[app.appid]?.let { app.appid to it } }.toMap(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), LibraryUiState.Loading)

    init {
        // Asked when the library opens (that is, when the app starts).
        viewModelScope.launch { runCatching { updates.check() } }
        // The catalog of the Android versions is asked again when the one kept is a few hours old.
        viewModelScope.launch { runCatching { catalog.refreshIfStale() } }
    }

    fun onQueryChanged(value: String) = query.update { value }

    fun onTabSelected(value: LibraryTab) = tab.update { value }

    fun onFiltersChanged(value: LibraryFilters) = filters.update { value }

    fun onSortSelected(sort: LibrarySort) = actions.setSort(sort)

    fun playIntent(game: Game): Intent? = actions.playIntent(game)

    fun onHide(appId: Int) = actions.hide(appId)

    fun onToggleFavorite(appId: Int) = actions.toggleFavorite(appId)

    fun onUpdate(game: Game) = actions.update(game)

    fun onRepatch(appId: Int) = actions.repatch(appId)

    fun onPatchAll() = updates.patchAll()

    fun onStopPatchAll() = updates.stopPatchAll()

    fun onClosePatchAll() = updates.clearPatchAll()

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

enum class LibraryTab { VR, FLAT }

internal fun Library.toUiState(query: String, tab: LibraryTab, showTabs: Boolean): LibraryUiState.Content {
    val needle = query.trim()
    // A search looks through every game, so a match never hides behind the other tab.
    val useTabs = showTabs && needle.isEmpty()
    val visible = games.filter { game ->
        (needle.isEmpty() || game.name.contains(needle, ignoreCase = true)) &&
            // A device without VR shows no VR game; a headset splits them in two tabs.
            (showTabs || game.androidBuild?.isVr != true) &&
            (!useTabs || (game.androidBuild?.isVr == true) == (tab == LibraryTab.VR))
    }
    return LibraryUiState.Content(
        games = visible,
        isScanning = isScanning,
        scanProgress = scan,
        query = query,
        tab = tab,
        showTabs = showTabs,
        libraryIsEmpty = games.isEmpty(),
        // Games started or installed here, VR or not; a device without VR still shows no VR game.
        anyKind = this.games.filter { game -> showTabs || game.androidBuild?.isVr != true },
    )
}

/** How many games the "continue" row lists. */
private const val CONTINUE_LIMIT = 12

/**
 * Splits the filtered games into the home's rows. A search shows one flat list of matches instead of
 * the rows. The sort only applies to the "all games" row; "recently played" means played on this device:
 * the games started here come first, then those installed here but never started, then the others.
 */
internal fun LibraryUiState.Content.arranged(display: DisplaySettings, history: PlayHistory, filters: LibraryFilters = LibraryFilters()): LibraryUiState.Content {
    val installedIds = history.installedAt.keys
    // A game hidden in GamePort shows nowhere, search included.
    val allowed = { game: Game -> game.appId !in history.hidden && filters.accepts(game, installedIds, history.favorites) }
    val visible = games.filter { (!display.hideUninstalled || it.appId in installedIds) && allowed(it) }
    val byName = compareBy<Game> { it.name.lowercase() }
    val newestInstall = compareByDescending<Game> { history.installedAt[it.appId] ?: 0L }
    // Played here, most recent first; a game removed from this device is no longer counted as played.
    val played = visible.filter { it.appId in installedIds && it.appId in history.lastPlayed }.sortedByDescending { history.lastPlayed[it.appId] }
    val unplayed = visible.filter { it.appId in installedIds && it.appId !in history.lastPlayed }.sortedWith(newestInstall.then(byName))
    // The "continue" row ignores the VR / Flat tab: it lists every kind of game, tabs or not.
    val everywhere = anyKind.filter { (!display.hideUninstalled || it.appId in installedIds) && allowed(it) }
    val byTab = display.continueScope == ContinueScope.TAB && showTabs
    val playedAnywhere = (if (byTab) visible else everywhere).filter { it.appId in installedIds && it.appId in history.lastPlayed }.sortedByDescending { history.lastPlayed[it.appId] }
    val unplayedAnywhere = (if (byTab) visible else everywhere).filter { it.appId in installedIds && it.appId !in history.lastPlayed }.sortedWith(newestInstall.then(byName))
    val others = visible.filter { it.appId !in installedIds }.sortedWith(byName)
    val sorted = when (display.sort) {
        // What came into the account last comes first; the games with no date (offline) follow, by name.
        LibrarySort.RECENTLY_ADDED -> visible.sortedWith(compareByDescending<Game> { it.addedAt ?: 0L }.then(byName))
        LibrarySort.NAME -> visible.sortedWith(byName)
        LibrarySort.RECENTLY_PLAYED -> played + unplayed + others
        LibrarySort.RECENTLY_INSTALLED -> visible.filter { it.appId in installedIds }.sortedWith(newestInstall.then(byName)) + others
    }
    val searching = query.isNotBlank()
    return copy(
        appearance = display,
        filters = filters,
        allGames = sorted,
        // Until games have been started here, the row is filled with the installed ones, the newest first.
        continueGames = if (searching || !display.showContinue) emptyList() else (playedAnywhere + unplayedAnywhere).take(CONTINUE_LIMIT),
        favoriteGames = if (searching || !display.showFavorites) emptyList() else visible.filter { it.appId in history.favorites }.sortedWith(byName),
        favoriteIds = history.favorites,
        installedIds = installedIds.toSet(),
        lastPlayed = playedAnywhere.firstOrNull(),
    )
}
