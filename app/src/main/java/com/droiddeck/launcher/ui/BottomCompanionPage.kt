package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.companion.CompanionStore

internal data class CompanionVisit(val appId: Long?, val generation: Long)

internal class CompanionPickerGame {
    private var active: Long? = null
    var generation by mutableLongStateOf(0L)
        private set
    private var handled = -1L
    private var manual = -1L
    var toggleRevision = 0L
        private set

    fun observe(appId: Long?, steamHome: Boolean = false) {
        // An unknown/overlay focus is not the end of a game visit.
        if ((appId == null && !steamHome) || appId == active) return
        active = appId
        generation++
    }

    fun manualToggle() {
        manual = generation
        toggleRevision++
    }

    fun acceptsVisibility(visit: CompanionVisit, revision: Long): Boolean =
        visit.appId == active && visit.generation == generation && revision == toggleRevision

    fun shouldClose(appId: Long?, hasPage: Boolean, busy: Boolean, hasNotice: Boolean): Boolean {
        if (appId == null || appId != active || handled == generation || busy) return false
        handled = generation
        return hasPage && !hasNotice && manual != generation
    }
}

@Composable
internal fun CompanionPanel(runningGame: () -> String?, confirmedGame: Long?, pickerGame: CompanionPickerGame) {
    val currentApp = { runningGame()?.toLongOrNull() }
    val appId = currentApp()
    val jobs = rememberCompanionJobs()
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    val pkg = remember(appId, revision) { appId?.let { CompanionStore.enabledFor(context, it) } }
    // Only dismiss a transient picker; busy work and its completion notice stay put.
    val busy = jobs.busy != null
    val visit = CompanionVisit(appId, pickerGame.generation)
    val hasNotice = jobs.noticeFor(visit) != null
    LaunchedEffect(visit, confirmedGame, busy) {
        if (pickerGame.shouldClose(appId.takeIf { it == confirmedGame }, pkg != null, busy, hasNotice)) {
            CompanionUi.libraryOpen.value = false
        }
    }
    // One call site for the list, whether the player opened it or nothing else fits, so it survives opening a package.
    if (CompanionUi.libraryOpen.value || pkg == null) CompanionLibraryPanel(appId, jobs, currentApp, pickerGame)
    else key(pkg.manifest.id, pkg.manifest.version, revision, appId) { CompanionWebPage(pkg, appId!!) }
}
