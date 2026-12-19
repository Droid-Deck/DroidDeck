package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.companion.CompanionStore

internal class CompanionPickerGame {
    private var active: Long? = null
    @Volatile var generation = 0L
        private set
    private var handled = -1L
    private var manual = -1L

    fun observe(appId: Long?, steamHome: Boolean = false) {
        // An unknown/overlay focus is not the end of a game visit.
        if ((appId == null && !steamHome) || appId == active) return
        active = appId
        generation++
    }

    fun manualOpen() { manual = generation }

    fun shouldClose(appId: Long?, hasPage: Boolean, busy: Boolean, noticeGame: Long?): Boolean {
        if (appId == null || appId != active || handled == generation || busy) return false
        handled = generation
        return hasPage && noticeGame != appId && manual != generation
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
    LaunchedEffect(appId, confirmedGame, busy) {
        if (pickerGame.shouldClose(appId.takeIf { it == confirmedGame }, pkg != null, busy, jobs.noticeGame)) {
            CompanionUi.libraryOpen.value = false
        }
    }
    // One call site for the list, whether the player opened it or nothing else fits, so it survives opening a package.
    if (CompanionUi.libraryOpen.value || pkg == null) CompanionLibraryPanel(appId, jobs, currentApp, pickerGame)
    else key(pkg.manifest.id, pkg.manifest.version, revision, appId) { CompanionWebPage(pkg, appId!!) }
}
