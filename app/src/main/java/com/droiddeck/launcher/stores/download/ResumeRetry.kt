package com.droiddeck.launcher.stores.download

import java.io.IOException

/** Repeats a download that continues from its saved bytes when the connection drops. */
internal object ResumeRetry {
    val WAITS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)

    fun run(
        cancelled: () -> Boolean,
        saved: () -> Long,
        log: (String) -> Unit,
        waits: LongArray = WAITS_MS,
        pause: (Long) -> Unit = Thread::sleep,
        attempt: () -> Unit,
    ) {
        var failures = 0
        var most = saved()
        while (true) {
            if (cancelled()) return
            try {
                return attempt()
            } catch (e: IOException) {
                if (cancelled()) return
                val now = saved()
                if (now > most) {
                    most = now
                    failures = 0
                }
                if (failures >= waits.size) throw e
                log("connection lost at $now bytes ($e), trying again")
                var left = waits[failures++]
                while (left > 0) {
                    if (cancelled()) return
                    pause(minOf(left, 250L))
                    left -= 250L
                }
            }
        }
    }
}
