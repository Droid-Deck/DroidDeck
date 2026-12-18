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
    private val runningApps = mutableSetOf<Long>()
    private val pendingRestarts = mutableSetOf<Long>()
    private var session: Pair<Boolean, String?> = false to null

    @Synchronized
    fun updateGame(appId: Long?, visibleApps: Set<Long>?) {
        // A focus switch is not an exit if the other game still has a window.
        visibleApps?.let {
            val running = it + listOfNotNull(appId)
            runningApps.retainAll(running)
            pendingRestarts.retainAll(running)
        }
        if (appId == view.game.appId) return
        appId?.let(runningApps::add)
        val restart = appId != null && appId in pendingRestarts
        view = View(Game(appId, view.game.generation + 1), libraryOpen = restart, restartNeeded = restart)
    }

    @Synchronized
    fun updateSession(id: String?, running: Boolean) {
        val next = running to id.takeIf { running }
        if (session == next) return
        session = next
        runningApps.clear()
        pendingRestarts.clear()
        view = View(Game(null, view.game.generation + 1))
    }

    @Synchronized
    fun toggleLibrary() {
        view = view.copy(libraryOpen = !view.libraryOpen)
    }

    @Synchronized
    fun isCurrent(game: Game): Boolean = view.game == game

    @Synchronized
    fun finishPackageChange(game: Game, keepLibraryOpen: Boolean, restartNeeded: Boolean) {
        val appId = game.appId ?: return
        // The choice belongs to the app; only an observed run at completion needs a restart.
        if (appId !in runningApps) return
        if (restartNeeded) pendingRestarts.add(appId)
        when {
            view.game == game -> view = view.copy(
                libraryOpen = keepLibraryOpen || view.restartNeeded,
                restartNeeded = view.restartNeeded || restartNeeded,
            )
            restartNeeded && view.game.appId == appId ->
                view = view.copy(libraryOpen = true, restartNeeded = true)
        }
    }

    fun jobKey(game: Game): Any = this to game.appId

    fun changePackage(game: Game, keepLibraryOpen: Boolean, restartNeeded: Boolean, change: () -> Unit) {
        // Once accepted, an install/toggle still changes the saved preference if the game exits.
        // Never hold the panel monitor during disk I/O; evaluate live restart state at completion.
        try {
            change()
        } catch (error: CompanionStore.LaunchPublishException) {
            finishPackageChange(game, keepLibraryOpen = true, restartNeeded = restartNeeded)
            throw error
        }
        finishPackageChange(game, keepLibraryOpen, restartNeeded)
    }
}

@Composable
internal fun CompanionPanel(panel: CompanionPanelState) {
    val view = panel.view
    val jobs = CompanionUi.bottomJobs
    val appId = view.game.appId
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    val pkg = remember(appId, revision) { appId?.let { CompanionStore.enabledFor(context, it) } }
    if (appId != null && pkg != null && !view.libraryOpen && !jobs.isBusyFor(panel.jobKey(view.game))) {
        key(pkg.manifest.id, pkg.manifest.version, revision, view.game) { CompanionWebPage(pkg, appId) }
    } else {
        key(view.game) { CompanionLibraryPanel(panel, view, jobs) }
    }
}
