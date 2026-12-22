package com.droiddeck.launcher.session

/**
 * Tracks the guest (gamescope/Steam) refresh and frame-rate target while ignoring
 * echoes caused by DroidDeck temporarily changing the host display mode for [ContentCadence].
 */
class GuestRefreshTarget(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Snapshot(val refresh: Int, val frameRate: Int)

    @Volatile
    var refresh: Int = 0
        private set

    @Volatile
    var frameRate: Int = 0
        private set

    private var ownerId: Int = 0
    private var cadenceRefreshHz: Int = 0
    private var echoSeen: Boolean = false
    private var graceRefreshHz: Int = 0
    private var graceUntilMs: Long = 0L
    private var graceEchoSeen: Boolean = false
    private var pendingWithdrawal: Boolean = false
    private var pendingWithdrawalFrameRate: Int = 0
    private var pendingWithdrawalAtMs: Long = 0L

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(refresh, frameRate)

    @Synchronized
    fun notePanelTarget(cadenceActive: Boolean, selectedHz: Int, baseHz: Int) {
        val now = clock()
        expireGrace(now)
        if (cadenceActive && selectedHz > 0 && selectedHz != baseHz) {
            if (cadenceRefreshHz != selectedHz) {
                if (cadenceRefreshHz > 0) {
                    graceRefreshHz = cadenceRefreshHz
                    graceUntilMs = now + ECHO_GRACE_MS
                    graceEchoSeen = echoSeen
                } else if (graceRefreshHz == selectedHz) {
                    clearGrace()
                }
                cadenceRefreshHz = selectedHz
                echoSeen = false
            }
        } else if (cadenceRefreshHz > 0) {
            graceRefreshHz = cadenceRefreshHz
            graceUntilMs = now + ECHO_GRACE_MS
            graceEchoSeen = echoSeen
            cadenceRefreshHz = 0
            echoSeen = false
        }
    }

    /**
     * Records a guest target update from gamescope/Steam.
     * [owner] identifies the Wayland resource sending the request (`0` when the owning
     * resource was destroyed).
     * Returns true when [refresh] or [frameRate] changed, or when the user explicitly
     * re-selected the pre-cadence rate while a cadence override was active.
     */
    @Synchronized
    fun update(newRefresh: Int, newFrameRate: Int, owner: Int = DEFAULT_OWNER): Boolean {
        val now = clock()
        expireGrace(now)
        if (owner == OWNER_DESTROYED) {
            val changed = refresh != 0 || frameRate != 0
            refresh = 0
            frameRate = 0
            ownerId = 0
            clearCadenceTracking()
            clearPendingWithdrawal()
            return changed
        }
        val cleanRefresh = newRefresh.coerceAtLeast(0)
        val cleanFrameRate = newFrameRate.coerceAtLeast(0)
        var flushedWithdrawal = false
        if (pendingWithdrawal && now >= pendingWithdrawalAtMs) {
            flushedWithdrawal = applyPendingWithdrawal(now)
        }
        val ownerChanged = ownerId != 0 && owner != ownerId
        if (!ownerChanged) {
            if (isZeroRefreshEcho(cleanRefresh, cleanFrameRate)) {
                if (cleanRefresh == refresh && cleanFrameRate == frameRate) {
                    clearPendingWithdrawal()
                    if (cleanRefresh == 0 && cleanFrameRate == 0) ownerId = 0
                    if (cadenceRefreshHz == 0 && graceRefreshHz > 0 && graceEchoSeen) {
                        clearGrace()
                    }
                    return flushedWithdrawal
                }
                if (!pendingWithdrawal || pendingWithdrawalFrameRate != cleanFrameRate) {
                    pendingWithdrawal = true
                    pendingWithdrawalFrameRate = cleanFrameRate
                    pendingWithdrawalAtMs = now + WITHDRAWAL_DEFER_MS
                }
                return flushedWithdrawal
            }
            if (isCadenceRateEcho(cleanRefresh, cleanFrameRate)) {
                clearPendingWithdrawal()
                if (cadenceRefreshHz > 0 && cleanRefresh == cadenceRefreshHz) echoSeen = true
                if (graceRefreshHz > 0 && cleanRefresh == graceRefreshHz) graceEchoSeen = true
                return flushedWithdrawal
            }
        }
        clearPendingWithdrawal()
        if (cleanRefresh == refresh && cleanFrameRate == frameRate) {
            ownerId = if (cleanRefresh > 0 || cleanFrameRate > 0) owner else 0
            if (cadenceRefreshHz > 0 && (echoSeen || ownerChanged)) {
                clearCadenceTracking()
                return true
            }
            if (cadenceRefreshHz == 0 && graceRefreshHz > 0 && (graceEchoSeen || ownerChanged)) {
                clearGrace()
            }
            return flushedWithdrawal
        }
        refresh = cleanRefresh
        frameRate = cleanFrameRate
        ownerId = if (cleanRefresh > 0 || cleanFrameRate > 0) owner else 0
        clearCadenceTracking()
        return true
    }

    @Synchronized
    fun pendingWithdrawalDelayMs(): Long? {
        if (!pendingWithdrawal) return null
        return (pendingWithdrawalAtMs - clock()).coerceAtLeast(1L)
    }

    @Synchronized
    fun flushPendingWithdrawal(): Boolean {
        val now = clock()
        expireGrace(now)
        if (!pendingWithdrawal || now < pendingWithdrawalAtMs) return false
        return applyPendingWithdrawal(now)
    }

    private fun applyPendingWithdrawal(now: Long): Boolean {
        val targetFrameRate = pendingWithdrawalFrameRate
        val changed = refresh != 0 || frameRate != targetFrameRate
        refresh = 0
        frameRate = targetFrameRate
        if (targetFrameRate == 0) ownerId = 0
        if (cadenceRefreshHz > 0) {
            graceRefreshHz = cadenceRefreshHz
            graceUntilMs = now + ECHO_GRACE_MS
            graceEchoSeen = echoSeen
            cadenceRefreshHz = 0
            echoSeen = false
        }
        clearPendingWithdrawal()
        return changed
    }

    private fun clearGrace() {
        graceRefreshHz = 0
        graceUntilMs = 0L
        graceEchoSeen = false
    }

    private fun clearCadenceTracking() {
        cadenceRefreshHz = 0
        echoSeen = false
        clearGrace()
    }

    private fun clearPendingWithdrawal() {
        pendingWithdrawal = false
        pendingWithdrawalFrameRate = 0
        pendingWithdrawalAtMs = 0L
    }

    private fun isZeroRefreshEcho(newRefresh: Int, newFrameRate: Int): Boolean {
        if (newRefresh != 0) return false
        val active = cadenceRefreshHz
        val grace = graceRefreshHz
        if (active <= 0 && grace <= 0) return false
        val unifiedLimiter = frameRate > 0 && frameRate == refresh
        return newFrameRate == frameRate ||
            (unifiedLimiter && newFrameRate > 0 && (newFrameRate == active || newFrameRate == grace))
    }

    private fun isCadenceRateEcho(newRefresh: Int, newFrameRate: Int): Boolean {
        if (newRefresh <= 0) return false
        val active = cadenceRefreshHz
        val grace = graceRefreshHz
        if (active <= 0 && grace <= 0) return false
        val matchesEchoHz = newRefresh == active || newRefresh == grace
        if (!matchesEchoHz) return false
        val unifiedLimiter = frameRate > 0 && frameRate == refresh
        return newFrameRate == frameRate || (unifiedLimiter && newFrameRate == newRefresh)
    }

    private fun expireGrace(now: Long) {
        if (graceRefreshHz > 0 && now >= graceUntilMs) {
            clearGrace()
        }
    }

    companion object {
        const val ECHO_GRACE_MS = 2_500L
        const val WITHDRAWAL_DEFER_MS = 500L
        const val OWNER_DESTROYED = 0
        const val DEFAULT_OWNER = 1
    }
}
