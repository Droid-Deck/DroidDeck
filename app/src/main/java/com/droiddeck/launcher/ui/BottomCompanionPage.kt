package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.companion.CompanionStore

internal class CompanionPanelState {
    data class Game(val appId: Long?, val generation: Long)
    data class View(val game: Game = Game(null, 0), val libraryOpen: Boolean = false, val restartNeeded: Boolean = false)

    var view by mutableStateOf(View())
        private set
    private val pendingRestarts = mutableSetOf<Long>()

    @Synchronized
    fun updateGame(appId: Long?, visibleApps: Set<Long>?) {
        // A focus switch is not an exit if the other game still has a window.
        visibleApps?.let { pendingRestarts.retainAll(it + listOfNotNull(appId)) }
        if (appId == view.game.appId) return
        val restart = appId != null && appId in pendingRestarts
        view = View(Game(appId, view.game.generation + 1), libraryOpen = restart, restartNeeded = restart)
    }

    @Synchronized
    fun toggleLibrary() {
        view = view.copy(libraryOpen = !view.libraryOpen)
    }

    @Synchronized
    fun isCurrent(game: Game): Boolean = view.game == game

    @Synchronized
    fun finishPackageChange(game: Game, keepLibraryOpen: Boolean, restartNeeded: Boolean) {
        if (view.game != game) return
        if (restartNeeded) game.appId?.let(pendingRestarts::add)
        view = view.copy(libraryOpen = keepLibraryOpen, restartNeeded = view.restartNeeded || restartNeeded)
    }
}

@Composable
internal fun CompanionPanel() {
    val view = CompanionUi.panel.view
    val appId = view.game.appId
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    val pkg = remember(appId, revision) { appId?.let { CompanionStore.enabledFor(context, it) } }
    if (appId != null && pkg != null && !view.libraryOpen) {
        key(pkg.manifest.id, pkg.manifest.version, revision, view.game) { CompanionWebPage(pkg, appId) }
    } else {
        key(view.game) { CompanionLibraryPanel(view) }
    }
}
