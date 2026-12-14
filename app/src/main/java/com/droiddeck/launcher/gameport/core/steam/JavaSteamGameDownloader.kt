package com.droiddeck.launcher.gameport.core.steam

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/JavaSteamGameDownloader.kt

import com.droiddeck.launcher.gameport.core.steam.session.SteamSessionHolder
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** What JavaSteam still does for the installs: reading a depot's manifest and fetching single files of it. Whole games go to DroidDeck's Rust engine. */
class JavaSteamGameDownloader(
    private val sessions: SteamSessionHolder,
) : GameDownloader {
    override suspend fun manifestFiles(appId: Int, depotId: Int, manifestId: Long): List<Pair<String, Long>>? = withContext(Dispatchers.IO) {
        val session = sessions.current.value ?: return@withContext null
        com.droiddeck.launcher.gameport.core.steam.session.SteamInspector.manifestFiles(session, appId, depotId, manifestId)
    }

    override suspend fun manifestEntries(appId: Int, depotId: Int, manifestId: Long): List<ManifestFile>? = withContext(Dispatchers.IO) {
        val session = sessions.current.value ?: return@withContext null
        com.droiddeck.launcher.gameport.core.steam.session.SteamInspector.manifestEntries(session, appId, depotId, manifestId)
    }

    override suspend fun download(appId: Int, depotIds: List<Int>, directory: File, depotBytes: Map<Int, Long>, branch: String, onProgress: (Float, Long) -> Unit) {
        error("Whole games are downloaded by the Steam engine")
    }

    override suspend fun downloadFiles(appId: Int, depotId: Int, manifestId: Long, directory: File, only: (String) -> Boolean, onProgress: (Float) -> Unit) {
        withContext(Dispatchers.IO) {
            val session = sessions.current.value
                ?: kotlinx.coroutines.withTimeoutOrNull(SESSION_WAIT_MS) { sessions.current.filterNotNull().first() }
                ?: error("Not signed in to Steam")
            require(manifestId > 0L) { "Steam gave no build to read" }
            directory.mkdirs()
            com.droiddeck.launcher.gameport.core.steam.session.DepotFileFetch.fetch(session, appId, depotId, manifestId, directory, onProgress, only)
        }
    }
}

private const val SESSION_WAIT_MS = 30_000L
