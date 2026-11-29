package com.droiddeck.launcher

import com.droiddeck.launcher.gpu.SteamVr

internal class QuestSteamVrWatch(start: Long) {
    private var startupDeadline = start + STARTUP_MS
    private var lastRunning: Long? = null
    private var graceUntil = start

    // A frozen guest cannot answer the status call, so a status read during a freeze, or one that
    // started before it, says nothing about SteamVR.
    fun stopped(now: Long, status: SteamVr.Status, paused: Boolean): Boolean {
        if (paused) {
            graceUntil = now + RESUME_GRACE_MS
            return false
        }
        if (status == SteamVr.Status.RUNNING) {
            lastRunning = now
            return false
        }
        val deadline = lastRunning?.plus(RUNNING_GRACE_MS) ?: startupDeadline
        return now >= maxOf(deadline, graceUntil)
    }

    companion object {
        const val STARTUP_MS = 30_000L
        const val RUNNING_GRACE_MS = 5_000L
        const val RESUME_GRACE_MS = 15_000L
    }
}
