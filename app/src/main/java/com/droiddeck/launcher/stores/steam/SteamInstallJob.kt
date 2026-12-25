package com.droiddeck.launcher.stores.steam

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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

/** Called by the engine on its own threads. */
interface SteamInstallListener {
    fun onProgress(doneBytes: Long, totalBytes: Long, phase: String?)
    fun onLog(line: String)
    fun onComplete(ok: Boolean, result: String?)
}

internal class SteamInstallJob(
    private val app: Context,
    private val appId: Int,
    private val libraryGuest: String,
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    @Volatile private var discard = false
    @Volatile private var furthest = 0L

    override fun run(handle: DownloadQueue.JobHandle): String? {
        started.set(true)
        try {
            return waitingOutTrouble(handle)
        } finally {
            if (discard) SteamStore.discardPartial(app, appId, libraryGuest)
        }
    }

    private class Trouble(val answer: JSONObject) : Exception()

    /** Runs the install again while it only fails for want of a connection; what is on disk is kept. */
    private fun waitingOutTrouble(handle: DownloadQueue.JobHandle): String? {
        var retries = 0
        var reached = 0L
        while (true) {
            if (cancelled.get()) return null
            try {
                return install(handle)
            } catch (trouble: Trouble) {
                if (cancelled.get()) return null
                handle.log("steam: $appId ${trouble.answer.optString("error")}")
                if (furthest > reached) retries = 0
                reached = furthest
                if (!online()) {
                    handle.waitingForNetwork()
                    handle.log("steam: $appId waiting for the network")
                    while (!online()) if (!pause(CANCEL_POLL_MS)) return null
                    retries = 0
                } else {
                    if (retries == SteamTrouble.RETRY_DELAYS_MS.size) throw IllegalStateException(SteamStore.errorText(app, trouble.answer))
                    if (!pause(SteamTrouble.RETRY_DELAYS_MS[retries++])) return null
                }
                SteamEngine.reconnect(cancelled)
            }
        }
    }

    /** False when the job was cancelled or paused meanwhile. */
    private fun pause(ms: Long): Boolean {
        var left = ms
        while (left > 0 && !cancelled.get()) {
            try {
                Thread.sleep(minOf(left, CANCEL_POLL_MS))
            } catch (e: InterruptedException) {
                cancelled.set(true)
            }
            left -= CANCEL_POLL_MS
        }
        return !cancelled.get()
    }

    private fun online(): Boolean {
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = connectivity.activeNetwork ?: return false
        return connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun failed(answer: JSONObject): Nothing {
        if (SteamTrouble.isPassing(answer.optString("error"))) throw Trouble(answer)
        throw IllegalStateException(SteamStore.errorText(app, answer))
    }

    private fun install(handle: DownloadQueue.JobHandle): String? {
        handle.stage(DownloadStage.MANIFEST)
        if (SteamClient.clientMayRun()) throw IllegalStateException(app.getString(R.string.steam_store_close_steam))
        val engine = SteamClient.engineLibraries(app)
        val target = engine.libraries.firstOrNull {
            !it.first.sharedView && SteamClient.sameLibrary(app, it.first, libraryGuest) && SteamClient.writableLibrary(it.second)
        }
            ?: throw IllegalStateException(app.getString(R.string.game_sync_err_steam_library))
        val signIn = SteamEngine.signIn(app, cancelled)
        if (cancelled.get()) return null
        if (!signIn.optBoolean("ok")) {
            SteamStore.signInFailed(app, signIn.optString("error"))
            failed(signIn)
        }
        val language = SteamClient.language(app)
        val (plan, planned) = SteamStore.plan(app, appId, language, cancelled)
        if (cancelled.get()) return null
        if (plan == null) failed(planned)
        val folder = File(target.second, "steamapps/common/${plan.installDir}")
        SteamStore.claimFolder(app, appId, libraryGuest, folder)
        if (plan.installBytes > 0) handle.diskSize(plan.installBytes)
        if (cancelled.get()) return null
        SteamStore.keepWindowsBuild(app, appId, plan, target.second)

        val tier = StoreDownloadTier.current(app)
        val journal = File(app.filesDir, "${SteamStore.JOURNAL}/$appId").apply { mkdirs() }
        handle.log("steam: $appId tier=${tier.id} window=${tier.networkWindow} process_workers=${tier.processWorkers}")
        val done = CountDownLatch(1)
        val succeeded = AtomicBoolean(false)
        val answer = AtomicReference("")
        val listener = object : SteamInstallListener {
            private var stage: DownloadStage? = null
            private var shown = -1L

            override fun onProgress(doneBytes: Long, totalBytes: Long, phase: String?) {
                synchronized(this) {
                    val now = SteamLibraryFolders.stageOf(phase.orEmpty())
                    if (now != stage) {
                        stage = now
                        shown = -1L
                    }
                    if (doneBytes < shown) return
                    shown = doneBytes
                    if (now == DownloadStage.DOWNLOAD) {
                        furthest = maxOf(furthest, doneBytes)
                        handle.progress(doneBytes, totalBytes)
                    } else {
                        handle.stage(now)
                        if (totalBytes > 0) handle.stageProgress(doneBytes, totalBytes, bytes = true)
                    }
                }
            }

            override fun onLog(line: String) { handle.log("steam: $line") }

            override fun onComplete(ok: Boolean, result: String?) {
                answer.set(result.orEmpty())
                succeeded.set(ok)
                done.countDown()
            }
        }
        val (native, refused) = try {
            SteamEngine.start(app, cancelled) {
                SteamNative.nativeStart(
                    appId, language, SteamClient.root(app).absolutePath, target.second.absolutePath, target.first.guest, engine.json,
                    journal.absolutePath, "", tier.networkWindow.coerceIn(1, 128), tier.processWorkers, listener,
                )
            }
        } catch (e: UnsatisfiedLinkError) {
            throw IllegalStateException(SteamEngine.MISSING_TEXT)
        }
        if (refused != null) {
            if (cancelled.get()) return null
            SteamStore.signInFailed(app, refused.optString("error"))
            failed(refused)
        }
        if (native == 0L && done.count > 0L) failed(parse(answer.get()))
        if (native != 0L) {
            try {
                var forwarded = false
                while (true) {
                    val finished = try {
                        done.await(CANCEL_POLL_MS, TimeUnit.MILLISECONDS)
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
        if (succeeded.get() && result.optBoolean("ok", true)) {
            File(folder, SteamStore.CLAIM).delete()
            SteamStore.forgetJournal(app, appId, libraryGuest, target.first.guest)
            return File(target.first.host, "steamapps/common/${plan.installDir}").path
        }
        if (cancelled.get() || result.optString("error") == "cancelled") return null
        failed(result)
    }

    private fun parse(text: String): JSONObject =
        runCatching { JSONObject(text) }.getOrElse { SteamEngine.failure(text.ifBlank { "install failed" }) }

    override fun cancel(deleteFiles: Boolean) {
        // Before the stop is seen: a waiting run cleans up as soon as it sees it.
        if (deleteFiles) discard = true
        cancelled.set(true)
        if (!deleteFiles) return
        if (!started.get()) SteamStore.discardPartial(app, appId, libraryGuest)
    }

    private companion object {
        const val CANCEL_POLL_MS = 250L
    }
}
