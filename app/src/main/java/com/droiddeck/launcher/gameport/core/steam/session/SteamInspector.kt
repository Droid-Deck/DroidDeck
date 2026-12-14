package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/SteamInspector.kt

import `in`.dragonbra.javasteam.steam.cdn.Client
import `in`.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent
import `in`.dragonbra.javasteam.types.KeyValue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await

/**
 * Reads what Steam publishes for a game, as the signed-in account sees it, to find out what a download should hold. Read only, for the
 * debug receiver: it asks the same questions the library and the downloader ask, and changes nothing on the account.
 */
object SteamInspector {
    /** The files of [manifestId] of [depotId]: name, size and SHA-1 of each, or why they could not be read. */
    suspend fun manifest(session: SteamSession, appId: Int, depotId: Int, manifestId: Long, branch: String = "public"): String = coroutineScope {
        val content = session.client.getHandler(SteamContent::class.java) ?: return@coroutineScope "no content handler"
        val key = session.apps.getDepotDecryptionKey(depotId, appId).await().depotKey
        val servers = content.getServersForSteamPipe(null, 8, this).await()
        val code = content.getManifestRequestCode(depotId, appId, manifestId, branch, null, this).await()
        // Not closed: the client shares the session's HTTP client, and closing it would stop every request GamePort makes afterwards.
        Client(session.client).let { cdn ->
            var failure: Throwable? = null
            for (server in servers) {
                try {
                    val manifest = cdn.downloadManifestFuture(depotId, manifestId, code, server, key).await()
                    return@coroutineScope buildString {
                        appendLine("depot $depotId manifest $manifestId: ${manifest.files.size} file(s), ${manifest.files.sumOf { it.totalSize }} bytes")
                        manifest.files.sortedBy { it.fileName }.forEach { file ->
                            val sha = file.fileHash.joinToString("") { "%02x".format(it) }
                            appendLine("${file.totalSize}  $sha  ${file.fileName}")
                        }
                    }
                } catch (e: Exception) {
                    failure = e
                }
            }
            "could not read the manifest from ${servers.size} server(s): ${failure?.message}"
        }
    }

    /**
     * The files of [manifestId] of [depotId] as (path, size), or null when the manifest could not be read. Public to anyone who owns the game: it is the list the
     * downloader itself reads, so the sizes of what the game should hold are known without downloading any of it.
     */
    suspend fun manifestFiles(session: SteamSession, appId: Int, depotId: Int, manifestId: Long, branch: String = "public"): List<Pair<String, Long>>? =
        manifestEntries(session, appId, depotId, manifestId, branch)?.map { it.path to it.size }

    /**
     * The files of [manifestId] of [depotId] with three of their pieces each (the first, the middle and the last), or null when the manifest could not be read. A
     * piece's checksum is the one JavaSteam checks a downloaded piece against (`Util.validateSteam3FileChecksums`: Adler-32 of the uncompressed bytes, started from 0).
     */
    suspend fun manifestEntries(session: SteamSession, appId: Int, depotId: Int, manifestId: Long, branch: String = "public"): List<com.droiddeck.launcher.gameport.core.steam.ManifestFile>? = coroutineScope {
        runCatching {
            val content = session.client.getHandler(SteamContent::class.java) ?: return@coroutineScope null
            val key = session.apps.getDepotDecryptionKey(depotId, appId).await().depotKey
            val servers = content.getServersForSteamPipe(null, 8, this).await()
            val code = content.getManifestRequestCode(depotId, appId, manifestId, branch, null, this).await()
            val cdn = Client(session.client)
            for (server in servers) {
                val manifest = runCatching { cdn.downloadManifestFuture(depotId, manifestId, code, server, key).await() }.getOrNull() ?: continue
                return@coroutineScope manifest.files.filter { it.totalSize > 0 }.map { file ->
                    val chunks = file.chunks.sortedBy { it.offset }
                    val samples = listOfNotNull(chunks.firstOrNull(), chunks.getOrNull(chunks.size / 2), chunks.lastOrNull()).distinct()
                    com.droiddeck.launcher.gameport.core.steam.ManifestFile(file.fileName, file.totalSize, samples.map { com.droiddeck.launcher.gameport.core.steam.ManifestChunk(it.offset, it.uncompressedLength, it.checksum) })
                }
            }
            null
        }.getOrNull()
    }

    private fun KeyValue.dump(out: StringBuilder, depth: Int) {
        for (child in children) {
            out.append("  ".repeat(depth)).append(child.name)
            if (child.children.isEmpty()) out.append(" = ").appendLine(child.value) else {
                out.appendLine()
                child.dump(out, depth + 1)
            }
        }
    }
}
