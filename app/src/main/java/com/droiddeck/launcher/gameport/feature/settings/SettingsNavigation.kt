package com.droiddeck.launcher.gameport.feature.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/settings/app/gameport/feature/settings/SettingsNavigation.kt

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable

@Serializable
/** The settings open on their first category, the Steam account; [updates] opens the Updates category, for the notice of a new version. */
data class SettingsRoute(val account: Boolean = false, val updates: Boolean = false)

fun NavGraphBuilder.settingsScreen(onBack: () -> Unit, onOpenGame: (Int) -> Unit) {
    composable<SettingsRoute> { entry -> SettingsScreen(onBack = onBack, onOpenGame = onOpenGame, startOnUpdates = entry.toRoute<SettingsRoute>().updates) }
}
