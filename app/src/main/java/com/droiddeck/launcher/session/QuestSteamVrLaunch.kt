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
    private var inFlight: Long? = null
    private var retryOffer: Long? = null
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
        inFlight = null
        retryOffer = null
        val dir = File(context.filesDir, DIR)
        File(dir, REQUEST).delete()
        val boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
        runCatching { prepareClock(dir, boot) }
            .onFailure { Log.e("DroidDeckXR", "Could not reset SteamVR request times", it) }
    }

    // The guest runtime directory persists across device reboots. Only the ordering records use uptime.
    internal fun prepareClock(dir: File, boot: Int?) {
        dir.mkdirs()
        val marker = File(dir, "clock-boot")
        if (boot != null && readClock(marker) == boot.toLong()) return
        for (name in listOf("started-ns", "menu-launch-ns", "stopped-ns", "quest-claimed-ns", "quest-request-ns", "xr-request-ns", "clock-boot")) {
            val file = File(dir, name)
            check(!file.exists() || file.delete()) { "Cannot reset $name" }
        }
        if (boot != null) marker.writeText(boot.toString())
    }

    internal fun readClock(file: File): Long? = runCatching {
        if (!file.isFile) return null
        val size = file.length().takeIf { it in 1L..20L } ?: return null
        val bytes = ByteArray(size.toInt())
        file.inputStream().use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            if (input.read() != -1) return null
        }
        bytes.toString(Charsets.US_ASCII).trimEnd('\n').toLongOrNull()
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
    internal fun receiverChecked(stamp: Long, ready: Boolean): Boolean {
        if (inFlight != stamp) return false
        inFlight = null
        if (!ready) retryOffer = stamp
        return true
    }

    @Synchronized
    internal fun pendingRetry(dir: File): Long? {
        val stamp = retryOffer ?: return null
        if (currentClaim(dir, stamp)) return stamp
        retryOffer = null
        return null
    }

    @Synchronized
    internal fun cancelRetry(stamp: Long) {
        if (retryOffer == stamp) retryOffer = null
    }

    @Synchronized
    internal fun pendingRetry(context: Context): Pair<Long, Int>? =
        pendingRetry(File(context.filesDir, DIR))?.let { it to refusal.message }

    private fun currentClaim(dir: File, stamp: Long) = !File(dir, REQUEST).exists() &&
        readClock(File(dir, "xr-request-ns")) == stamp &&
        stamp > (readClock(File(dir, "stopped-ns")) ?: 0L) && stamp > (readClock(File(dir, "started-ns")) ?: 0L)

    @Synchronized
    internal fun claimRequest(dir: File, retry: Long? = null, ready: () -> Boolean = { true }, rejected: () -> Unit = {}): Long? {
        val request = File(dir, REQUEST)
        val claimed = File(dir, "xr-request-ns")
        if (retry != null) {
            if (inFlight != null || pendingRetry(dir) != retry) return null
        } else {
            if (!request.isFile) return null
            try {
                Files.move(request.toPath(), claimed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: java.io.IOException) {
                Log.w("DroidDeckXR", "Could not claim SteamVR request", e)
                return null
            }
        }
        retryOffer = null
        refusal = SteamVr.QuestHelper.UNAVAILABLE
        inFlight = null
        val now = SystemClock.elapsedRealtimeNanos()
        val stamp = readClock(claimed)?.takeIf { it in 1..now }
        if (stamp == null) {
            // A legacy empty marker has no click time and must not supersede a later Stop.
            claimed.delete()
            Log.w("DroidDeckXR", "Missing or invalid Quest request time. Restart the Steam session.")
            rejected()
            return null
        }
        if (stamp <= (readClock(File(dir, "stopped-ns")) ?: 0L)) return null
        if (!ready()) {
            retryOffer = stamp
            return null
        }
        inFlight = stamp
        return stamp
    }
}
