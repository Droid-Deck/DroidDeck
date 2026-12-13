package com.droiddeck.launcher.gameport.feature.auth

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/auth/app/gameport/feature/auth/AuthNavigation.kt

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import kotlinx.serialization.Serializable

@Serializable
data object AuthRoute

fun NavGraphBuilder.authScreen() {
    composable<AuthRoute> { AuthScreen() }
}
