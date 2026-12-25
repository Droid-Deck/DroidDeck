package com.droiddeck.launcher.stores.steam

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import com.droiddeck.launcher.stores.download.StoreDownloadTier
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Downloads an owned game's depots for [os] and [branch] straight into [target], for a port that reads the game's
 * files from there (a macOS build, an older version, or simply the port's own folder instead of a Steam library).
 * Nothing is registered with Steam; a stopped download resumes from the engine's journal.
 */
internal class SteamExportJob(
    private val app: Context,
    private val appId: Int,
    private val os: String,
    private val branch: String,
    private val target: File,
    private val starting: () -> Unit = {},
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)

    override fun run(handle: DownloadQueue.JobHandle): String? {
        handle.stage(DownloadStage.MANIFEST)
        if (SteamClient.clientMayRun()) throw IllegalStateException(app.getString(R.string.steam_store_close_steam))
        val signIn = SteamEngine.signIn(app, cancelled)
        if (cancelled.get()) return null
        if (!signIn.optBoolean("ok")) {
            SteamStore.signInFailed(app, signIn.optString("error"))
            throw IllegalStateException(SteamStore.errorText(app, signIn))
        }
        val language = SteamClient.language(app)
        val plan = SteamEngine.planFor(app, appId, language, os, branch, cancelled)
        if (cancelled.get()) return null
        if (!plan.optBoolean("ok")) throw IllegalStateException(SteamStore.errorText(app, plan))
        plan.optLong("installBytes").takeIf { it > 0 }?.let { handle.diskSize(it) }
        if (cancelled.get()) return null
        starting()
        if (!target.isDirectory && !target.mkdirs()) throw IllegalStateException("could not create $target")
        val tier = StoreDownloadTier.current(app)
        val journal = File(app.filesDir, "steam-export").apply { mkdirs() }
        handle.log("steam export: $appId os=$os branch=$branch -> $target")
        val done = CountDownLatch(1)
        val succeeded = AtomicBoolean(false)
        val answer = AtomicReference("")
        val listener = object : SteamInstallListener {
            override fun onProgress(doneBytes: Long, totalBytes: Long, phase: String?) {
                when (phase) {
                    "downloading" -> if (totalBytes > 0) handle.progress(doneBytes, totalBytes)
                    "links" -> handle.stage(DownloadStage.INSTALL)
                    else -> handle.stage(DownloadStage.MANIFEST)
                }
            }

            override fun onLog(line: String) { handle.log("steam export: $line") }

            override fun onComplete(ok: Boolean, result: String?) {
                answer.set(result.orEmpty())
                succeeded.set(ok)
                done.countDown()
            }
        }
        val (native, refused) = try {
            SteamEngine.start(app, cancelled) {
                SteamNative.nativeExport(
                    appId, language, os, branch, target.absolutePath, journal.absolutePath, "",
                    tier.networkWindow.coerceIn(1, 128), tier.processWorkers, listener,
                )
            }
        } catch (e: UnsatisfiedLinkError) {
            throw IllegalStateException(SteamEngine.MISSING_TEXT)
        }
        if (refused != null) {
            if (cancelled.get()) return null
            SteamStore.signInFailed(app, refused.optString("error"))
            throw IllegalStateException(SteamStore.errorText(app, refused))
        }
        if (native == 0L && done.count > 0L) throw IllegalStateException(SteamStore.errorText(app, parse(answer.get())))
        if (native != 0L) {
            try {
                var forwarded = false
                while (true) {
                    val finished = try {
                        done.await(500, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        cancelled.set(true)
                        false
                    }
                    if (finished) break
                    if (!forwarded && cancelled.get()) {
                        runCatching { SteamNative.nativeCancel(native) }
                        forwarded = true
                    }
                }
            } finally {
                runCatching { SteamNative.nativeRelease(native) }
            }
        }
        val result = parse(answer.get())
        if (succeeded.get() && result.optBoolean("ok", true)) return target.path
        if (cancelled.get() || result.optString("error") == "cancelled") return null
        throw IllegalStateException(SteamStore.errorText(app, result))
    }

    private fun parse(text: String): JSONObject =
        runCatching { JSONObject(text) }.getOrElse { SteamEngine.failure(text.ifBlank { "download failed" }) }

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
    }
}
