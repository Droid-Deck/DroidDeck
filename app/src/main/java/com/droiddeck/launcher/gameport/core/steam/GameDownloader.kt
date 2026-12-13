package com.droiddeck.launcher.gameport.core.steam

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/GameDownloader.kt

import java.io.File

interface GameDownloader {
    /**
     * Downloads exactly the given depots of [appId] (its Android build) into [directory]. [depotBytes] is what each depot weighs (its download size), so the 0..1 progress follows the bytes and not the number of depots; it is
     * the same weight for every depot when it is not given. [onProgress] gets the 0..1 progress and the bytes received from the network so far in this run. Throws if the download fails; cancelling the
     * calling coroutine stops it.
     */
    /**
     * The files Steam publishes for [manifestId] of [depotId] (path and size, directories left out), or null when they cannot be read (offline, not signed in, a depot the
     * account has no right to). The same list the download reads, so what a depot holds is known without fetching any of it.
     */
    suspend fun manifestFiles(appId: Int, depotId: Int, manifestId: Long): List<Pair<String, Long>>? = null

    /**
     * The same list as [manifestFiles], with a few pieces of each file as the manifest describes them (place, length and Adler-32 checksum): enough to tell a file
     * from another of the same size without downloading anything. Null when the list cannot be read.
     */
    suspend fun manifestEntries(appId: Int, depotId: Int, manifestId: Long): List<ManifestFile>? = null

    suspend fun download(
        appId: Int,
        depotIds: List<Int>,
        directory: File,
        depotBytes: Map<Int, Long> = emptyMap(),
        /** The channel (branch) of Steam the build comes from: `public` is the normal one. A channel that asks a password is not downloadable. */
        branch: String = "public",
        onProgress: (fraction: Float, bytesReceived: Long) -> Unit,
    )

    /**
     * Downloads the Workshop item [itemId] of [appId] into [directory]: an item is the depot of its game (the depot has the game's number) at the manifest [manifestId] that the item's record gives. [onProgress] gets the
     * 0..1 progress. Throws if the download fails; cancelling the calling coroutine stops it.
     */
    suspend fun downloadWorkshopItem(appId: Int, itemId: Long, manifestId: Long, directory: File, onProgress: (fraction: Float) -> Unit) {
        error("Workshop items cannot be downloaded here")
    }

    /**
     * Downloads, from the build [manifestId] of [depotId] of [appId], only the files whose path [only] accepts, into [directory]: the APK of an installed game without its data
     * files. [onProgress] gets the 0..1 progress. Throws if the download fails; cancelling the calling coroutine stops it.
     */
    suspend fun downloadFiles(appId: Int, depotId: Int, manifestId: Long, directory: File, only: (String) -> Boolean, onProgress: (fraction: Float) -> Unit) {
        error("Single files cannot be downloaded here")
    }

    /** The Workshop items of [appId] the signed-in account is subscribed to (read only), or null when they cannot be read. */
    suspend fun subscribedWorkshopItems(appId: Int): List<Long>? = null
}

/** A file of a depot's manifest: its path, its size, and some of its pieces ([ManifestChunk]). */
data class ManifestFile(val path: String, val size: Long, val chunks: List<ManifestChunk>)

/** A piece of a file in a depot's manifest: where it starts, its length once uncompressed, and its Adler-32 checksum (both sums started from 0, as JavaSteam computes it). */
data class ManifestChunk(val offset: Long, val length: Int, val adler: Int)
