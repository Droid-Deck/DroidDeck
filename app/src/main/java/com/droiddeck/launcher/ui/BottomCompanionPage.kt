package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.companion.CompanionStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val GAME_POLL_MS = 2_000L

internal class CompanionPanelState {
    var libraryOpen by mutableStateOf(false)
        private set
    @Volatile var gameLaunch = 0L
        private set

    @Synchronized
    fun onGameChanged() {
        gameLaunch++
        libraryOpen = false
    }

    @Synchronized
    fun toggleLibrary() {
        libraryOpen = !libraryOpen
    }

    @Synchronized
    fun finishPackageChange(launch: Long, keepLibraryOpen: Boolean) {
        if (launch == gameLaunch) libraryOpen = keepLibraryOpen
    }
}

@Composable
internal fun CompanionPanel(runningGame: () -> String?) {
    var appId by remember { mutableStateOf(runningGame()?.toLongOrNull()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            appId = runningGame()?.toLongOrNull()
            delay(GAME_POLL_MS)
        }
    }
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    val pkg = remember(appId, revision) { appId?.let { CompanionStore.enabledFor(context, it) } }
    // One call site for the list, whether the player opened it or nothing else fits, so it survives opening a package.
    if (pkg != null && !CompanionUi.panel.libraryOpen) {
        key(pkg.manifest.id, pkg.manifest.version, revision, appId) { CompanionWebPage(pkg, appId!!) }
    } else {
        CompanionLibraryPanel(appId)
    }
}
