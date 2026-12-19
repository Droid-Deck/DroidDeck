package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.companion.CompanionStore

internal class CompanionPickerGame {
    private var lastGame: Long? = null

    fun shouldClose(appId: Long?, hasPage: Boolean, hasPackageStatus: Boolean): Boolean {
        if (appId == null || appId == lastGame) return false
        lastGame = appId
        return hasPage && !hasPackageStatus
    }
}

@Composable
internal fun CompanionPanel(runningGame: () -> Long?) {
    val appId = runningGame()
    val jobs = rememberCompanionJobs()
    val pickerGame = remember { CompanionPickerGame() }
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    val pkg = remember(appId, revision) { appId?.let { CompanionStore.enabledFor(context, it) } }
    // Only dismiss a transient picker; busy work and its completion notice stay put.
    LaunchedEffect(appId) {
        if (pickerGame.shouldClose(appId, pkg != null, jobs.status != null)) {
            CompanionUi.libraryOpen.value = false
        }
    }
    // One call site for the list, whether the player opened it or nothing else fits, so it survives opening a package.
    if (CompanionUi.libraryOpen.value || pkg == null) CompanionLibraryPanel(appId, jobs)
    else key(pkg.manifest.id, pkg.manifest.version, revision, appId) { CompanionWebPage(pkg, appId!!) }
}
