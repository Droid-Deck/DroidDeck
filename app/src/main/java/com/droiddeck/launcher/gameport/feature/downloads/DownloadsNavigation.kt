package com.droiddeck.launcher.gameport.feature.downloads

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/downloads/app/gameport/feature/downloads/DownloadsNavigation.kt

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import kotlinx.serialization.Serializable

@Serializable
data object DownloadsRoute

fun NavGraphBuilder.downloadsScreen(onBack: () -> Unit, onGameClick: (Int) -> Unit) {
    composable<DownloadsRoute> { DownloadsScreen(onBack = onBack, onGameClick = onGameClick) }
}
