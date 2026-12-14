package com.droiddeck.launcher.gameport

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gameport.core.steam.GameDownloader
import com.droiddeck.launcher.stores.download.StoreDownloadTier
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamEngine
import com.droiddeck.launcher.stores.steam.SteamInstallListener
import com.droiddeck.launcher.stores.steam.SteamNative
import com.droiddeck.launcher.stores.steam.SteamStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Game downloads go to DroidDeck's own Steam engine (the Rust one the Steam tab and Recomps use), which is fast and resumes. What it
 * cannot do yet (listing a manifest, a single file of a depot, Workshop items) stays with the JavaSteam downloader.
 */
internal class RustFirstGameDownloader(private val app: Context, private val other: GameDownloader) : GameDownloader by other {
    override suspend fun download(
        appId: Int, depotIds: List<Int>, directory: File, depotBytes: Map<Int, Long>, branch: String, onProgress: (Float, Long) -> Unit,
    ) {
        require(depotIds.isNotEmpty()) { "No Android depot to download." }
        val outcome = withContext(Dispatchers.IO) {
            if (SteamClient.clientMayRun()) throw IllegalStateException(app.getString(R.string.steam_store_close_steam))
            // A fresh sign-in each time: the engine reads the account's licenses once per sign-in, and a free game added since (by this app's other
            // Steam session) would otherwise be unknown to it.
            SteamEngine.forget()
            val signIn = SteamEngine.signIn(app)
            if (!signIn.optBoolean("ok")) {
                SteamStore.signInFailed(app, signIn.optString("error"))
                throw IllegalStateException(SteamStore.errorText(app, signIn))
            }
            directory.mkdirs()
            val journal = File(app.filesDir, "steam-export").apply { mkdirs() }
            val tier = StoreDownloadTier.current(app)
            val done = CompletableDeferred<JSONObject>()
            val listener = object : SteamInstallListener {
                override fun onProgress(doneBytes: Long, totalBytes: Long, phase: String?) {
                    if (phase == "downloading" && totalBytes > 0) onProgress((doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f), doneBytes)
                }

                override fun onComplete(ok: Boolean, result: String?) {
                    val answer = runCatching { JSONObject(result.orEmpty()) }.getOrElse { SteamEngine.failure(result.orEmpty().ifBlank { "download failed" }) }
                    done.complete(if (ok) answer else answer.put("ok", false))
                }
            }
            val handle = try {
                SteamNative.nativeExport(
                    appId, SteamClient.language(app), "android", branch, directory.absolutePath, journal.absolutePath, "",
                    tier.networkWindow.coerceIn(1, 128), tier.processWorkers, depotIds.joinToString(","), listener,
                )
            } catch (e: UnsatisfiedLinkError) {
                throw IllegalStateException(SteamEngine.MISSING_TEXT)
            }
            if (handle == 0L && !done.isCompleted) throw IllegalStateException("Steam did not start the download")
            try {
                done.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (handle != 0L) runCatching { SteamNative.nativeCancel(handle) }
                throw e
            } finally {
                if (handle != 0L) runCatching { SteamNative.nativeRelease(handle) }
            }
        }
        if (!outcome.optBoolean("ok", true)) {
            // An app the engine's planner cannot resolve (a depot it does not list for the account) goes the way GamePort's own downloader does.
            if (outcome.optString("error") == "no_android_depot") {
                android.util.Log.w("GamePortDownload", "the Steam engine found no Android depot for $appId; using the other downloader")
                other.download(appId, depotIds, directory, depotBytes, branch, onProgress)
                return
            }
            throw IllegalStateException(SteamStore.errorText(app, outcome))
        }
    }
}
