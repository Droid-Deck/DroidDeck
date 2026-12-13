package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/LaunchOptionsFetch.kt

import com.droiddeck.launcher.gameport.core.model.LaunchOption
import `in`.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest
import kotlinx.coroutines.future.await

/** The arguments Steam lists for starting [appId], or null when Steam gives nothing for the app. */
suspend fun SteamSession.launchOptions(appId: Int): List<LaunchOption>? {
    val tokens = apps.picsGetAccessTokens(listOf(appId), emptyList()).await().appTokens
    val info = apps.picsGetProductInfo(listOf(PICSRequest(appId, tokens[appId] ?: 0L)), emptyList()).await()
    val app = info.results.flatMap { it.apps.values }.firstOrNull { it.id == appId } ?: return null
    return LaunchOptionsReader.read(app.keyValues["config"]["launch"])
}
