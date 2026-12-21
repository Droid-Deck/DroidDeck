package com.droiddeck.launcher.session

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File

/**
 * On a Quest, SteamVR has to run inside the immersive activity. A launch from Steam's library happens in the
 * guest, so the guest's SteamVR helper leaves a request in the shared runtime directory for the session to act on.
 */
object QuestSteamVrLaunch {
    private const val DIR = ".wayland-rt/droiddeck-steamvr"
    private const val MARKER = "quest-immersive"
    private const val REQUEST = "xr-request"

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

    fun beginSession(context: Context) {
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
        if (boot != null && marker.isFile && marker.readText() == boot.toString()) return
        for (name in listOf("started-ns", "stopped-ns", "clock-boot")) {
            val file = File(dir, name)
            check(!file.exists() || file.delete()) { "Cannot reset $name" }
        }
        if (boot != null) marker.writeText(boot.toString())
    }

    fun takeRequest(context: Context): Long? {
        if (!QuestExperimental.isSupported()) return null
        val request = File(context.filesDir, "$DIR/$REQUEST")
        val claimed = File(request.parentFile, "xr-request.claimed")
        if (!request.renameTo(claimed)) return null
        return try {
            val now = SystemClock.elapsedRealtimeNanos()
            runCatching { claimed.readText().trim().toLongOrNull() }.getOrNull()?.takeIf { it in 1..now }
        } finally {
            claimed.delete()
        }
    }
}
