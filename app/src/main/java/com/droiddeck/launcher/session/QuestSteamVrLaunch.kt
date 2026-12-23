package com.droiddeck.launcher.session

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.gpu.SteamVr
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * On a Quest, SteamVR has to run inside the immersive activity. A launch from Steam's library happens in the
 * guest, so the guest's SteamVR helper leaves a request in the shared runtime directory for the session to act on.
 */
object QuestSteamVrLaunch {
    private const val DIR = ".wayland-rt/droiddeck-steamvr"
    private const val MARKER = "quest-immersive"
    private const val REQUEST = "xr-request"
    private const val RETRY = "xr-retry-ns"
    private const val FALLBACK = "xr-fallback-ns"
    private const val RESTART_WINDOW_NS = 300_000_000_000L
    private var retryMarker: File? = null
    private var interruptedStart: Long? = null
    @Volatile private var latestClaim = 0L
    private var inFlight: Long? = null
    private var retryOffer: Long? = null
    private var awaitingRuntime: Long? = null
    private var refusal = SteamVr.QuestHelper.UNAVAILABLE

    fun publish(context: Context) {
        val dir = File(context.filesDir, DIR)
        val marker = File(dir, MARKER)
        if (!QuestExperimental.isSupported()) {
            marker.delete()
            return
        }
        runCatching {
            dir.mkdirs()
            marker.writeText("")
        }
    }

    @Synchronized
    fun beginSession(context: Context) {
        val boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
        beginSession(File(context.filesDir, DIR), boot, SessionState.mode == SessionService.MODE_STEAM, SystemClock.elapsedRealtimeNanos())
    }

    @Synchronized
    internal fun beginSession(dir: File, boot: Int?, steam: Boolean, now: Long) {
        interruptedStart = null
        latestClaim = 0L
        inFlight = null
        retryOffer = null
        awaitingRuntime = null
        retryMarker = null
        refusal = SteamVr.QuestHelper.UNAVAILABLE
        val marker = File(dir, RETRY)
        try {
            prepareClock(dir, boot)
            val stamp = readClock(marker)
            if (steam && boot != null && stamp != null && recent(stamp, now) && currentClaim(dir, stamp)) {
                retryMarker = marker
                retryOffer = stamp
            }
        } catch (e: Exception) {
            Log.e("DroidDeckXR", "Could not reset SteamVR request times", e)
        } finally {
            if (retryOffer == null) {
                marker.delete()
                File(dir, FALLBACK).delete()
            }
            File(dir, REQUEST).delete()
        }
    }

    // The guest directory persists across reboots. Uptime records and queued launches do not.
    internal fun prepareClock(dir: File, boot: Int?) {
        dir.mkdirs()
        val marker = File(dir, "clock-boot")
        if (boot != null && readClock(marker) == boot.toLong()) return
        for (name in listOf(RETRY, FALLBACK, "started-ns", "non-quest-started-ns", "menu-launch-ns", "stopped-ns",
            "menu-accepted", "menu-starting", "menu-override", "menu-workers", "menu-failed", "quest-claimed-ns", "quest-request-ns",
            "xr-request-ns", "clock-boot")) {
            val file = File(dir, name)
            check(!file.exists() || file.delete()) { "Cannot reset $name" }
        }
        if (boot != null) {
            val cancelled = File(dir, "android-xr-cancelled")
            check(!cancelled.exists() || cancelled.delete()) { "Cannot reset Android XR cancellations" }
            marker.writeText(boot.toString())
        }
    }

    internal fun readClock(file: File): Long? = runCatching {
        if (!file.isFile) return null
        file.inputStream().use { input ->
            val size = input.channel.size().takeIf { it in 1L..20L } ?: return null
            val bytes = ByteArray(size.toInt())
            java.io.DataInputStream(input).readFully(bytes)
            if (input.read() != -1) return null
            bytes.toString(Charsets.US_ASCII).trimEnd('\n').toLongOrNull()
        }
    }.getOrNull()

    fun hasRequest(context: Context) = File(File(context.filesDir, DIR), REQUEST).isFile

    internal fun takeRequest(context: Context, helper: SteamVr.QuestHelper, retry: Long?): Long? {
        if (!QuestExperimental.isSupported()) return null
        return claimRequest(File(context.filesDir, DIR), retry, ready = {
            if (helper == SteamVr.QuestHelper.INCOMPATIBLE_OVERRIDE) refusal = helper
            helper == SteamVr.QuestHelper.READY && SteamVr.supportsOwnedXr(AgentGuest.hello(context))
        }) {
            android.widget.Toast.makeText(context, com.droiddeck.launcher.R.string.steamvr_restart_and_retry,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Synchronized
    internal fun receiverChecked(stamp: Long, ready: Boolean, restartable: Boolean = false): Boolean {
        if (inFlight != stamp) return false
        inFlight = null
        if (!ready) offerRetry(stamp, restartable)
        return true
    }

    @Synchronized
    internal fun prepareGuest(stamp: Long): Boolean {
        if (stamp < latestClaim) return false
        if (receiverChecked(stamp, ready = true)) return true
        val original = retryOffer ?: awaitingRuntime ?: return true
        val dir = retryMarker?.parentFile ?: return true
        if (original >= stamp) return true
        if (!currentClaim(dir, original)) {
            cancelRetry(original)
            return true
        }
        // A killed guest helper cannot roll back its timestamps. Keep the eligible click until vrserver runs.
        if (awaitingRuntime == original) {
            inFlight = null
            offerRetry(original, restartable = false)
        }
        return publishClock(File(dir, FALLBACK), original)
    }

    private fun publishClock(target: File, stamp: Long): Boolean {
        if (readClock(target) == stamp) return true
        return runCatching {
            val staged = target.toPath().resolveSibling(target.name + ".tmp")
            Files.deleteIfExists(staged)
            try {
                Files.write(staged, stamp.toString().toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
                Files.move(staged, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(staged)
            }
        }.onFailure { Log.w("DroidDeckXR", "Cannot publish ${target.name}", it) }.isSuccess
    }

    @Synchronized
    internal fun runtimeRunning(stamp: Long) = supersedeRetry(stamp)

    internal fun dispatchGuest(stamp: Long, ready: Boolean, start: () -> SteamVr.XrStart): SteamVr.XrStart {
        val result = if (ready && stamp >= latestClaim) start() else SteamVr.XrStart.REJECTED
        guestResult(stamp, result)
        return result
    }

    @Synchronized
    internal fun guestResult(stamp: Long, result: SteamVr.XrStart) {
        when (result) {
            SteamVr.XrStart.STARTED, SteamVr.XrStart.LOCK_TIMEOUT -> Unit
            else -> if (awaitingRuntime == stamp && inFlight == null) offerRetry(stamp, restartable = false)
        }
    }

    private fun offerRetry(stamp: Long, restartable: Boolean) {
        awaitingRuntime = null
        retryOffer = stamp
        if (restartable && retryMarker?.let { publishClock(it, stamp) } != true) {
            Log.w("DroidDeckXR", "SteamVR retry is available in this session but will be lost on restart")
        }
    }

    @Synchronized
    internal fun pendingRetry(dir: File, now: Long = SystemClock.elapsedRealtimeNanos()): Long? {
        val stamp = retryOffer ?: return null
        if (recent(stamp, now) && currentClaim(dir, stamp)) return stamp
        cancelRetry(stamp)
        return null
    }

    @Synchronized
    internal fun cancelRetry(stamp: Long) {
        if (retryOffer != stamp && awaitingRuntime != stamp) return
        if (inFlight == stamp) inFlight = null
        awaitingRuntime = null
        retryOffer = null
        retryMarker?.let {
            it.delete()
            File(it.parentFile, FALLBACK).delete()
        }
    }

    @Synchronized
    internal fun pendingRetry(context: Context): Pair<Long, Int>? =
        pendingRetry(File(context.filesDir, DIR))?.let { it to refusal.message }

    @Synchronized
    internal fun menuRequest(stamp: Long, starting: Boolean) {
        interruptedStart = null
        if (!starting) supersedeRetry(stamp)
    }

    private fun supersedeRetry(stamp: Long) {
        inFlight = inFlight?.takeIf { it > stamp }
        awaitingRuntime = awaitingRuntime?.takeIf { it > stamp }
        retryOffer?.takeIf { it <= stamp }?.let { cancelRetry(it) }
        val marker = retryMarker ?: return
        for (file in listOf(marker, File(marker.parentFile, FALLBACK))) {
            if ((readClock(file) ?: Long.MAX_VALUE) <= stamp) file.delete()
        }
    }

    @Synchronized
    internal fun menuStartInterrupted(stamp: Long) {
        interruptedStart = stamp
    }

    @Synchronized
    internal fun takeInterruption(dir: File): Boolean {
        val stamp = interruptedStart ?: return false
        interruptedStart = null
        return !File(dir, REQUEST).exists() && stamp > (readClock(File(dir, "xr-request-ns")) ?: 0L) &&
            notSuperseded(dir, stamp)
    }

    internal fun takeInterruption(context: Context) = takeInterruption(File(context.filesDir, DIR))

    private fun recent(stamp: Long, now: Long) = stamp in 1..now && now - stamp <= RESTART_WINDOW_NS

    private fun notSuperseded(dir: File, stamp: Long, retry: Boolean = false) =
        notSuperseded(stamp, retry) { readClock(File(dir, it)) ?: 0L }

    internal fun notSuperseded(stamp: Long, retry: Boolean, clock: (String) -> Long): Boolean {
        if (stamp <= clock("stopped-ns") || stamp < clock("non-quest-started-ns")) return false
        val quest = clock("quest-request-ns")
        val started = clock("started-ns")
        val latest = maxOf(started, quest)
        if (stamp > latest || (retry && stamp == latest)) return true
        if (!retry || clock(FALLBACK) != stamp) return false
        if (quest >= started) return true
        // A replacement can publish and roll back both clocks between two reads of the Quest request.
        val confirmedQuest = clock("quest-request-ns")
        if (confirmedQuest >= started) return true
        val confirmedStart = clock("started-ns")
        return confirmedStart <= maxOf(stamp, confirmedQuest) ||
            (confirmedStart != started && confirmedStart <= clock("quest-request-ns"))
    }

    private fun currentClaim(dir: File, stamp: Long) = !File(dir, REQUEST).exists() &&
        readClock(File(dir, "xr-request-ns")) == stamp && notSuperseded(dir, stamp, retry = true)

    @Synchronized
    internal fun claimRequest(dir: File, retry: Long? = null, now: Long? = null,
        ready: () -> Boolean = { true }, rejected: () -> Unit = {}): Long? {
        val request = File(dir, REQUEST)
        val claimed = File(dir, "xr-request-ns")
        if (retry != null) {
            if (inFlight != null || pendingRetry(dir, now ?: SystemClock.elapsedRealtimeNanos()) != retry) return null
        } else {
            if (!request.isFile) return null
            try {
                // The guest checks the claim and publishes the display owner under the same POSIX lock.
                java.io.FileOutputStream(File(dir, "xr-claim.lock"), true).channel.use { channel ->
                    val lock = channel.tryLock() ?: return null
                    lock.use {
                        Files.move(request.toPath(), claimed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            } catch (_: java.nio.channels.OverlappingFileLockException) {
                return null
            } catch (e: java.io.IOException) {
                Log.w("DroidDeckXR", "Could not claim SteamVR request", e)
                return null
            }
        }
        retryOffer = null
        awaitingRuntime = null
        if (retry == null) {
            retryMarker = File(dir, RETRY).also { it.delete() }
            File(dir, FALLBACK).delete()
        }
        refusal = SteamVr.QuestHelper.UNAVAILABLE
        inFlight = null
        val claimedAt = now ?: SystemClock.elapsedRealtimeNanos()
        val stamp = readClock(claimed)?.takeIf { it in 1..claimedAt }
        if (stamp == null) {
            // A legacy empty marker has no click time and must not supersede a later Stop.
            claimed.delete()
            Log.w("DroidDeckXR", "Missing or invalid Quest request time. Restart the Steam session.")
            rejected()
            return null
        }
        val valid = if (retry == null) recent(stamp, claimedAt) else retry == stamp
        if (!valid || !notSuperseded(dir, stamp, retry = retry != null)) {
            retryMarker?.delete()
            return null
        }
        latestClaim = stamp
        if (!ready()) {
            offerRetry(stamp, restartable = true)
            return null
        }
        awaitingRuntime = stamp
        inFlight = stamp
        return stamp
    }

    fun opensDirectly(status: SteamVr.Status?): Boolean =
        status == SteamVr.Status.READY || status == SteamVr.Status.RUNNING
}
