package com.droiddeck.launcher

import com.droiddeck.launcher.gpu.SteamVr

internal class QuestSteamVrLaunch {
    var attemptedNs = 0L
        private set
    var needsCleanup = false
        private set
    private var started = false
    private var awaitingRunning: Long? = null

    fun runningRequest(status: SteamVr.Status, paused: Boolean): Long? =
        if (!paused && status == SteamVr.Status.RUNNING) takeUnconfirmed() else null

    fun takeUnconfirmed(): Long? = awaitingRunning.also { awaitingRunning = null }

    fun shouldWatch(result: SteamVr.XrStart): Boolean = result == SteamVr.XrStart.STARTED ||
        (started && result != SteamVr.XrStart.BUSY)

    fun publish(latest: () -> Long, start: (Long) -> SteamVr.XrStart): SteamVr.XrStart {
        while (true) {
            val result = SteamVr.awaitXrStart {
                attemptedNs = latest()
                start(attemptedNs)
            }
            if (result == SteamVr.XrStart.STARTED) {
                started = true
                awaitingRunning = attemptedNs
            }
            needsCleanup = needsCleanup || result.needsCleanup
            if (result == SteamVr.XrStart.FAILED || latest() <= attemptedNs) return result
        }
    }
}

internal class XrSteamVrWatch(start: Long) {
    private val startupDeadline = start + STARTUP_MS
    private var lastRunning: Long? = null
    private var graceUntil = start
    private var wasPaused = false

    // A frozen guest cannot answer the status call, so a status read during a freeze, or one that
    // started before it, says nothing about SteamVR.
    fun stopped(now: Long, status: SteamVr.Status, paused: Boolean): Boolean {
        if (paused) {
            wasPaused = true
            return false
        }
        if (status == SteamVr.Status.UNAVAILABLE) return false
        if (wasPaused) {
            wasPaused = false
            graceUntil = now + RESUME_GRACE_MS
        }
        if (status == SteamVr.Status.RUNNING) {
            lastRunning = now
            graceUntil = now
            return false
        }
        val deadline = lastRunning?.plus(RUNNING_GRACE_MS) ?: startupDeadline
        return now >= maxOf(deadline, graceUntil)
    }

    companion object {
        fun restartAfterStop(started: Long, latest: Long, confirmed: Boolean, sessionAlive: Boolean): Boolean =
            confirmed && sessionAlive && latest > started

        const val STARTUP_MS = 30_000L
        const val RUNNING_GRACE_MS = 5_000L
        const val RESUME_GRACE_MS = 15_000L
    }
}
