package com.droiddeck.launcher.session

// Paced resume retries for a session that is still held after a failed suspend or resume.
internal class SuspendRecovery(
    private val maxAttempts: Int = 5,
    private val firstDelayMs: Long = 5_000L,
) {
    private var attempts = 0
    private var nextAt = 0L

    fun due(now: Long): Boolean = attempts < maxAttempts && now >= nextAt

    // A resume request: an explicit one restarts the pacing; either kind may start an attempt only when one is due.
    fun request(explicit: Boolean, now: Long): Boolean {
        if (explicit) reset()
        return due(now)
    }

    // Whether a session that is still held must wait instead of starting another resume now.
    fun holds(held: Boolean, now: Long): Boolean = held && !due(now)

    // The delay before the next attempt is due, or null when no attempt is left.
    fun failed(now: Long): Long? {
        attempts++
        if (attempts >= maxAttempts) return null
        val delay = firstDelayMs shl (attempts - 1)
        nextAt = now + delay
        return delay
    }

    fun reset() {
        attempts = 0
        nextAt = 0L
    }
}
