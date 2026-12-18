package com.droiddeck.launcher.glasses

import android.os.SystemClock

internal class ViturePoseErrors(private val carina: Boolean) {
    private var failures = 0
    private var firstFailureMs = 0L

    fun shouldClose(result: Long, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (result != -2L && result != -3L && result != -10L && result != -11L) {
            failures = 0
            return false
        }
        if (failures++ == 0) firstFailureMs = nowMs
        // Carina can report USB_EXEC while the tracking engine starts, even as USB commands succeed.
        if (carina && result == -3L && nowMs - firstFailureMs < 2_000L) return false
        return failures >= 10
    }
}
