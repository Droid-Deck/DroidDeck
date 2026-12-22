package com.droiddeck.launcher.session

/**
 * Tracks the guest (gamescope/Steam) refresh and frame-rate target while ignoring
 * echoes caused by DroidDeck temporarily changing the host display mode for [ContentCadence].
 */
class GuestRefreshTarget(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Volatile
    var refresh: Int = 0
        private set

    @Volatile
    var frameRate: Int = 0
        private set

    private var cadenceRefreshHz: Int = 0
    private var echoSeen: Boolean = false
    private var graceRefreshHz: Int = 0
    private var graceUntilMs: Long = 0L

    fun notePanelTarget(cadenceActive: Boolean, selectedHz: Int, baseHz: Int) {
        val now = clock()
        expireGrace(now)
        if (cadenceActive && selectedHz > 0 && selectedHz != baseHz) {
            if (cadenceRefreshHz != selectedHz) {
                if (cadenceRefreshHz > 0) {
                    graceRefreshHz = cadenceRefreshHz
                    graceUntilMs = now + ECHO_GRACE_MS
                } else if (graceRefreshHz == selectedHz) {
                    graceRefreshHz = 0
                    graceUntilMs = 0L
                }
                cadenceRefreshHz = selectedHz
                echoSeen = false
            }
        } else if (cadenceRefreshHz > 0) {
            graceRefreshHz = cadenceRefreshHz
            graceUntilMs = now + ECHO_GRACE_MS
            cadenceRefreshHz = 0
            echoSeen = false
        }
    }

    /**
     * Records a guest target update from gamescope/Steam.
     * Returns true when [refresh] or [frameRate] changed, or when the user explicitly
     * re-selected the pre-cadence rate while a cadence override was active.
     */
    fun update(newRefresh: Int, newFrameRate: Int): Boolean {
        val cleanRefresh = newRefresh.coerceAtLeast(0)
        val cleanFrameRate = newFrameRate.coerceAtLeast(0)
        val now = clock()
        expireGrace(now)
        if (isCadenceEcho(cleanRefresh, cleanFrameRate)) {
            if (cadenceRefreshHz > 0 && cleanRefresh == cadenceRefreshHz) echoSeen = true
            return false
        }
        if (cleanRefresh == refresh && cleanFrameRate == frameRate) {
            if (cadenceRefreshHz > 0 && echoSeen) {
                clearCadenceTracking()
                return true
            }
            if (cadenceRefreshHz == 0 && graceRefreshHz > 0) {
                graceRefreshHz = 0
                graceUntilMs = 0L
            }
            return false
        }
        refresh = cleanRefresh
        frameRate = cleanFrameRate
        clearCadenceTracking()
        return true
    }

    private fun clearCadenceTracking() {
        cadenceRefreshHz = 0
        echoSeen = false
        graceRefreshHz = 0
        graceUntilMs = 0L
    }

    private fun isCadenceEcho(newRefresh: Int, newFrameRate: Int): Boolean {
        val active = cadenceRefreshHz
        val grace = graceRefreshHz
        if (active <= 0 && grace <= 0) return false
        val unifiedLimiter = frameRate > 0 && frameRate == refresh
        if (newRefresh == 0) {
            return newFrameRate == frameRate ||
                (unifiedLimiter && newFrameRate > 0 && (newFrameRate == active || newFrameRate == grace))
        }
        val matchesEchoHz = newRefresh == active || newRefresh == grace
        if (!matchesEchoHz) return false
        return newFrameRate == frameRate || (unifiedLimiter && newFrameRate == newRefresh)
    }

    private fun expireGrace(now: Long) {
        if (graceRefreshHz > 0 && now >= graceUntilMs) {
            graceRefreshHz = 0
            graceUntilMs = 0L
        }
    }

    companion object {
        const val ECHO_GRACE_MS = 2_500L
    }
}
