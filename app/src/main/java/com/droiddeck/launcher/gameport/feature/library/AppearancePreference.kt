package com.droiddeck.launcher.gameport.feature.library

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/AppearancePreference.kt

import android.content.Intent
import com.droiddeck.launcher.gameport.core.install.GameInstallRepository
import com.droiddeck.launcher.gameport.core.install.InstalledGames
import com.droiddeck.launcher.gameport.core.install.PackageGateway
import com.droiddeck.launcher.gameport.core.model.DisplaySettings
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.model.LibrarySort
import com.droiddeck.launcher.gameport.core.settings.PlayHistoryStore
import com.droiddeck.launcher.gameport.core.settings.UserSettings
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/** What the library shows besides the covers themselves, as the player set it. */
fun interface AppearancePreference {
    fun observe(): Flow<DisplaySettings>
}

/** What the player did with the games: when each was started, which are starred, and which are installed (and since when). */
data class PlayHistory(
    val lastPlayed: Map<Int, Long> = emptyMap(),
    val favorites: Set<Int> = emptySet(),
    val installedAt: Map<Int, Long> = emptyMap(),
    /** Hidden in GamePort's library (not on Steam). */
    val hidden: Set<Int> = emptySet(),
    /** What the players who use this kind of device say of the games they said enough about. */
    val compat: Map<Int, com.droiddeck.launcher.gameport.core.model.CompatLevel> = emptyMap(),
)

fun interface HistorySource {
    fun observe(): Flow<PlayHistory>
}

/** What the library's buttons do. */
interface LibraryActions {
    fun setSort(sort: LibrarySort)

    /** The intent that starts [game] now, or null when it is not installed or its page has something to explain first (a missing permission). */
    fun playIntent(game: Game): Intent?

    fun hide(appId: Int)

    fun toggleFavorite(appId: Int)

    fun update(game: Game)

    fun repatch(appId: Int)
}

internal class UserAppearancePreference @Inject constructor(
    private val settings: UserSettings,
) : AppearancePreference {
    override fun observe(): Flow<DisplaySettings> = settings.display
}

internal class StoredHistorySource @Inject constructor(
    private val history: PlayHistoryStore,
    private val installed: InstalledGames,
    private val packages: PackageGateway,
    private val incompatible: com.droiddeck.launcher.gameport.core.settings.IncompatibleGames,
    private val compat: com.droiddeck.launcher.gameport.core.sync.CompatRepository,
) : HistorySource {
    override fun observe(): Flow<PlayHistory> {
        val installedAt = packages.packageChanges()
            .onStart { emit(Unit) }
            .map { installed.all().mapNotNull { (appId, packageName) -> packages.installTimeOf(packageName)?.let { appId to it } }.toMap() }
            .flowOn(Dispatchers.IO)
        // A game confirmed as incompatible is hidden like one the player hid, unless they chose to show those anyway.
        return combine(history.lastPlayed, history.favorites, installedAt, history.hidden, combine(incompatible.showAnyway, compat.observeLevels(), incompatible.lists) { show, levels, confirmed -> Triple(show, levels, confirmed) }) { played, starred, at, hidden, (showAnyway, levels, confirmed) ->
            PlayHistory(played, starred, at, hidden + incompatible.hiddenIds(showAnyway, confirmed), levels)
        }
    }
}

internal class InstallerLibraryActions @Inject constructor(
    private val settings: UserSettings,
    private val installer: GameInstallRepository,
    private val history: PlayHistoryStore,
    private val notices: com.droiddeck.launcher.gameport.core.settings.GameNotices,
) : LibraryActions {
    override fun hide(appId: Int) = history.setHidden(appId, true)

    override fun toggleFavorite(appId: Int) = history.toggleFavorite(appId)

    override fun update(game: Game) = installer.update(game)

    override fun repatch(appId: Int) = installer.repatch(appId)

    override fun setSort(sort: LibrarySort) = settings.updateDisplay { it.copy(sort = sort) }

    // The game's page explains first what it must: a missing permission, or a message of this game (kept in the relay) that the player has not been told yet.
    override fun playIntent(game: Game): Intent? =
        if (installer.storagePermissionBlocksPlay(game.appId) || notices.pending(game.appId) != null) null else installer.launchIntent(game.appId, game.androidBuild?.isVr)
}

