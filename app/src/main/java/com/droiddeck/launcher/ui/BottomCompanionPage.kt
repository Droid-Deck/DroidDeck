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
    private val runningApps = mutableMapOf<Long, Long>()
    private var nextRun = 0L
    private val pendingRestarts = mutableSetOf<Long>()
    private var session: Pair<Boolean, String?> = false to null

    @Synchronized
    fun updateGame(appId: Long?, visibleApps: Set<Long>?) {
        // A focus switch is not an exit if the other game still has a window.
        visibleApps?.let {
            val running = it + listOfNotNull(appId)
            runningApps.keys.retainAll(running)
            running.forEach { runningApps.getOrPut(it) { ++nextRun } }
            pendingRestarts.retainAll(running)
        }
        if (appId == view.game.appId) return
        appId?.let { runningApps.getOrPut(it) { ++nextRun } }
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
    private fun runningId(game: Game): Long? = game.appId?.let(runningApps::get)

    @Synchronized
    private fun finishPackageChange(game: Game, keepLibraryOpen: Boolean, restartNeeded: Boolean, run: Long?) {
        val appId = game.appId ?: return
        // A game that exits after publication must not hand its notice to the next run.
        if (run == null || runningApps[appId] != run) return
        if (restartNeeded) pendingRestarts.add(appId)
        when {
            view.game == game -> view = view.copy(
                libraryOpen = keepLibraryOpen || view.restartNeeded || restartNeeded,
                restartNeeded = view.restartNeeded || restartNeeded,
            )
            restartNeeded && view.game.appId == appId ->
                view = view.copy(libraryOpen = true, restartNeeded = true)
        }
    }

    fun jobKey(game: Game): Any = this to game.appId

    fun changePackage(
        game: Game, keepLibraryOpen: Boolean, restartNeeded: Boolean, change: ((Boolean) -> Unit, () -> Unit) -> Unit,
    ) {
        // Save the player's choice even after exit. Snapshot the observed run at publication,
        // not at download start or when the job finally hands the result back to the panel.
        var launchRun: Long? = null
        var affectsLaunch = false
        var filesRun: Long? = null
        try {
            change({ launchChanged ->
                affectsLaunch = launchChanged
                if (launchChanged) launchRun = runningId(game)
            }, { filesRun = runningId(game) })
        } catch (error: CompanionStore.LaunchPublishException) {
            // A run launched after file changes only needs restarting if its launch config stayed stale.
            val run = if (error.affectsLaunch) runningId(game) else filesRun
            finishPackageChange(game, keepLibraryOpen = true, restartNeeded = restartNeeded || error.affectsLaunch, run = run)
            throw error
        } catch (error: CompanionStore.PackageApplyException) {
            val run = if (error.staleLaunch) runningId(game) else if (affectsLaunch) launchRun else filesRun
            finishPackageChange(game, keepLibraryOpen = true, restartNeeded = true, run = run)
            throw error
        }
        finishPackageChange(game, keepLibraryOpen, restartNeeded || affectsLaunch, if (affectsLaunch) launchRun else filesRun)
    }

    fun libraryVisible(): Boolean = view.libraryOpen || CompanionUi.bottomJobs.failedFor(jobKey(view.game))

    fun togglePackages() {
        if (CompanionUi.bottomJobs.dismissFailure(jobKey(view.game)) && !view.libraryOpen) return
        toggleLibrary()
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
    if (appId != null && pkg != null && !panel.libraryVisible() && !jobs.isBusyFor(panel.jobKey(view.game))) {
        key(pkg.manifest.id, pkg.manifest.version, revision, view.game) { CompanionWebPage(pkg, appId) }
    } else {
        key(view.game) { CompanionLibraryPanel(panel, view, jobs) }
    }
}
