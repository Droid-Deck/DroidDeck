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
    private var notifiedRequest: Long? = null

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
        notifiedRequest = null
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

    fun takeRequest(context: Context, staged: Boolean): Long? {
        if (!QuestExperimental.isSupported()) return null
        return claimRequest(File(context.filesDir, DIR), ready = {
            staged && SteamVr.supportsOwnedXr(AgentGuest.hello(context))
        }) {
            android.widget.Toast.makeText(context, com.droiddeck.launcher.R.string.steamvr_restart_and_retry,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Synchronized
    internal fun claimRequest(dir: File, ready: () -> Boolean = { true }, rejected: () -> Unit = {}): Long? {
        val request = File(dir, REQUEST)
        if (!request.isFile) return null
        if (!ready()) {
            val pending = readClock(request) ?: 0L
            if (pending != notifiedRequest) {
                notifiedRequest = pending
                rejected()
            }
            return null
        }
        notifiedRequest = null
        val claimed = File(dir, "xr-request-ns")
        try {
            Files.move(request.toPath(), claimed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.io.IOException) {
            Log.w("DroidDeckXR", "Could not claim SteamVR request", e)
            return null
        }
        val now = SystemClock.elapsedRealtimeNanos()
        val stamp = readClock(claimed)?.takeIf { it in 1..now }
        if (stamp == null) {
            // A legacy empty marker has no click time and must not supersede a later Stop.
            claimed.delete()
            Log.w("DroidDeckXR", "Missing or invalid Quest request time. Restart the Steam session.")
            rejected()
            return null
        }
        return stamp.takeIf { it > (readClock(File(dir, "stopped-ns")) ?: 0L) }
    }
}
