package com.droiddeck.launcher.session

import android.app.Activity
import android.app.GameManager
import android.app.GameState
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display

object PerfMode {
    private const val TAG = "PerfMode"
    const val BFI_MIN_REFRESH_HZ = 100f

    fun apply(a: Activity, fpsLimit: Int = 0, refreshLimit: Int = 0, requestedRefresh: Int = 0, held: Boolean = false): String {
        val parts = ArrayList<String>(2)

        parts += try {
            val display = display(a)
            if (display == null || Build.VERSION.SDK_INT < 23) "display mode unchanged" else if (held) {
                // A panel held above the request may still come down, as after a touch; dropping the request would keep it up.
                if (a.window.attributes.preferredDisplayModeId != 0 && preferredModeRefreshHz(a) > display.mode.refreshRate - 0.5f) {
                    a.window.attributes = a.window.attributes.apply { preferredDisplayModeId = 0 }
                }
                "display ${display.mode.refreshRate.toInt()} Hz (set by the system)"
            } else {
                val cur = display.mode
                val best = selectMode(display.supportedModes, cur, fpsLimit, refreshCap(a, refreshLimit), requestedRefresh)
                if (best != null && needsChange(display.supportedModes, a.window.attributes.preferredDisplayModeId, best, cur.refreshRate)) {
                    a.window.attributes = a.window.attributes.apply { preferredDisplayModeId = best.modeId }
                    "display ${cur.refreshRate.toInt()} → ${best.refreshRate.toInt()} Hz (mode ${best.modeId})"
                } else "display ${cur.refreshRate.toInt()} Hz"
            }
        } catch (t: Throwable) { Log.w(TAG, "display mode", t); "display mode failed" }

        parts += if (Build.VERSION.SDK_INT >= 31) {
            val gm = a.getSystemService(GameManager::class.java)
            if (gm == null) "no GameManager" else {
                val mode = when (gm.gameMode) {
                    GameManager.GAME_MODE_PERFORMANCE -> "performance"
                    GameManager.GAME_MODE_BATTERY -> "battery"
                    GameManager.GAME_MODE_STANDARD -> "standard"
                    else -> "unsupported"
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    try { gm.setGameState(GameState(false, GameState.MODE_GAMEPLAY_INTERRUPTIBLE)) } catch (t: Throwable) { Log.w(TAG, "game state", t) }
                }
                "game mode $mode"
            }
        } else "game mode needs Android 12"

        return parts.joinToString(" · ")
    }

    fun peakRefreshCap(context: Context): Float {
        val peak = try {
            Settings.System.getFloat(context.contentResolver, "peak_refresh_rate")
        } catch (_: Throwable) { 0f }
        return if (peak >= 1f) peak else Float.POSITIVE_INFINITY
    }

    private fun refreshCap(context: Context, refreshLimit: Int): Float =
        minOf(peakRefreshCap(context), refreshLimit.takeIf { it > 0 }?.toFloat() ?: Float.POSITIVE_INFINITY)

    fun panelRates(a: Activity, refreshLimit: Int = 0, heldHz: Float = 0f): IntArray = try {
        val display = display(a)
        if (display == null || Build.VERSION.SDK_INT < 23) IntArray(0)
        else panelRates(display.supportedModes, display.mode, refreshCap(a, refreshLimit), heldHz)
    } catch (t: Throwable) { Log.w(TAG, "panel rates", t); IntArray(0) }

    internal fun panelRates(modes: Array<Display.Mode>, current: Display.Mode, cap: Float, heldHz: Float = 0f): IntArray =
        if (heldHz > 1f) intArrayOf(Math.round(heldHz))
        else allowedModes(modes, current, cap).map { Math.round(it.refreshRate) }.distinct().sorted().toIntArray()

    fun panelHeldRate(a: Activity): Float? = try {
        val display = display(a) ?: return null
        val wanted = a.window.attributes.preferredDisplayModeId
        val requested = display.supportedModes.firstOrNull { wanted != 0 && it.modeId == wanted }
        if (requested != null && panelHeld(requested.refreshRate, display.mode.refreshRate)) display.mode.refreshRate
        else 0f
    } catch (t: Throwable) { Log.w(TAG, "panel held", t); null }

    internal fun panelHeld(requestedHz: Float, activeHz: Float): Boolean =
        requestedHz > 1f && activeHz > 1f && Math.abs(requestedHz - activeHz) > 0.5f

    fun heldRate(heldHz: Float, runningHz: Float): Float = if (heldHz > 1f) maxOf(heldHz, runningHz) else runningHz

    fun heldRate(a: Activity, heldHz: Float): Float = try {
        display(a)?.mode?.refreshRate?.let { heldRate(heldHz, it) } ?: heldHz
    } catch (t: Throwable) { Log.w(TAG, "held rate", t); heldHz }

    fun frameRateVote(a: Activity, activeHz: Float): Float = try {
        val wanted = a.window.attributes.preferredDisplayModeId
        val requested = display(a)?.supportedModes?.firstOrNull { wanted != 0 && it.modeId == wanted }
        frameRateVote(requested?.refreshRate ?: 0f, activeHz)
    } catch (t: Throwable) { Log.w(TAG, "frame rate vote", t); activeHz }

    internal fun frameRateVote(requestedHz: Float, activeHz: Float): Float =
        requestedHz.takeIf { it > 1f } ?: activeHz

    fun activeRefreshHz(a: Activity): Float = try {
        display(a)?.mode?.refreshRate ?: 0f
    } catch (t: Throwable) { Log.w(TAG, "active refresh", t); 0f }

    fun preferredModeRefreshHz(a: Activity): Float = try {
        val display = display(a) ?: return 0f
        val wanted = a.window.attributes.preferredDisplayModeId
        display.supportedModes.firstOrNull { wanted != 0 && it.modeId == wanted }?.refreshRate ?: 0f
    } catch (t: Throwable) { Log.w(TAG, "preferred mode", t); 0f }

    fun selectedRefreshHz(a: Activity, fpsLimit: Int = 0, refreshLimit: Int = 0, requestedRefresh: Int = 0): Float? = try {
        val display = display(a)
        if (display == null || Build.VERSION.SDK_INT < 23) null
        else selectMode(display.supportedModes, display.mode, fpsLimit, refreshCap(a, refreshLimit), requestedRefresh)?.refreshRate
    } catch (t: Throwable) { Log.w(TAG, "selected refresh", t); null }

    internal class PanelHold(
        private val retryDelayMs: Long = 60_000L,
        private val maxRetries: Int = 1,
    ) {
        var heldHz: Float = 0f
            private set
        val isHeld: Boolean get() = heldHz > 1f
        val hasHoldState: Boolean get() = isHeld || refusals.isNotEmpty()
        private val refusals = HashMap<Int, Int>()
        private var heldAvailableRates: IntArray? = null
        private var heldTargetHz: Float = 0f
        private var seenTargetHz: Float = 0f
        private var retryArmed = false
        private var raised = 0

        fun noteHeld(activeHz: Float, availableRates: IntArray = IntArray(0), targetHz: Float = 0f): Long? {
            if (activeHz <= 1f) return null
            heldHz = activeHz
            if (targetHz > 1f && activeHz > targetHz + 0.5f) raised++
            if (availableRates.isNotEmpty()) {
                val previous = heldAvailableRates
                if (previous != null && !previous.contentEquals(availableRates)) refusals.clear()
                heldAvailableRates = availableRates.copyOf()
            }
            if (targetHz > 1f) {
                heldTargetHz = targetHz
                seenTargetHz = targetHz
            }
            val count = (refusals[Math.round(targetHz)] ?: 0) + 1
            refusals[Math.round(targetHz)] = count
            retryArmed = count <= maxRetries
            return if (retryArmed) retryDelayMs else null
        }

        /** The delay for a retry the held target is still owed and that is not scheduled, or null. */
        fun armRetry(): Long? {
            if (!isHeld || retryArmed || (refusals[Math.round(heldTargetHz)] ?: 0) !in 1..maxRetries) return null
            retryArmed = true
            return retryDelayMs
        }

        fun noteAccepted(targetHz: Float = 0f) {
            heldHz = 0f
            heldTargetHz = 0f
            retryArmed = false
            refusals.remove(Math.round(targetHz))
        }

        fun beginRetry(): Boolean {
            retryArmed = false
            if (!isHeld) return false
            heldHz = 0f
            return true
        }

        fun updateRunning(runningHz: Float): Boolean {
            if (!isHeld || runningHz <= 1f) return false
            if (heldTargetHz > 1f && !panelHeld(heldTargetHz, runningHz)) {
                // A system that raises the panel again and again must not change the game's refresh rate every time.
                if (heldHz > heldTargetHz + 0.5f && raised > maxRetries) return false
                noteAccepted(heldTargetHz)
                return true
            }
            heldHz = heldRate(heldHz, runningHz)
            return false
        }

        fun onAvailableRatesChanged(availableRates: IntArray): Boolean {
            if (!hasHoldState || availableRates.isEmpty()) return false
            val previous = heldAvailableRates
            if (previous == null) {
                heldAvailableRates = availableRates.copyOf()
                return false
            }
            if (previous.contentEquals(availableRates)) return false
            return reset()
        }

        /** True when the change lifts the hold, or restores it because this target was already refused. */
        fun onTargetChanged(targetHz: Float?, runningHz: Float = 0f): Boolean {
            if (!hasHoldState || targetHz == null || targetHz <= 1f) return false
            val previous = seenTargetHz
            seenTargetHz = targetHz
            if (previous <= 1f) {
                if (isHeld) heldTargetHz = targetHz
                return false
            }
            if (Math.abs(previous - targetHz) <= 0.5f) return false
            if (Math.round(targetHz) in refusals) {
                val restore = !isHeld && panelHeld(targetHz, runningHz)
                if (restore) {
                    heldHz = runningHz
                    retryArmed = false
                }
                if (isHeld) heldTargetHz = targetHz
                return restore
            }
            if (!isHeld) return false
            heldHz = 0f
            heldTargetHz = 0f
            retryArmed = false
            return true
        }

        fun reset(): Boolean {
            val hadState = hasHoldState
            heldHz = 0f
            refusals.clear()
            heldAvailableRates = null
            heldTargetHz = 0f
            seenTargetHz = 0f
            retryArmed = false
            raised = 0
            return hadState
        }
    }

    private fun display(a: Activity): Display? =
        if (Build.VERSION.SDK_INT >= 30) a.display else @Suppress("DEPRECATION") a.windowManager.defaultDisplay

    fun pacedRate(ownLimit: Int, limiterRate: Int, limiterRefresh: Int, steadyRate: Int): Int = when {
        ownLimit > 0 -> ownLimit
        limiterRate <= 0 -> steadyRate
        steadyRate <= 0 || limiterRate < limiterRefresh || limiterRefresh <= 0 -> limiterRate
        cadenceFits(limiterRate.toFloat(), steadyRate) -> limiterRate
        else -> steadyRate
    }

    fun contentRate(fps: Int, frameGenFactor: Int, frameGenTarget: Int): Int = when {
        frameGenFactor <= 1 -> fps
        frameGenTarget > 0 -> frameGenTarget
        else -> fps * frameGenFactor
    }

    fun requestedRefresh(ownLimit: Int, guestRefresh: Int, frameGenFactor: Int, frameGenTarget: Int): Int =
        if (ownLimit > 0 || guestRefresh <= 0) 0 else contentRate(guestRefresh, frameGenFactor, frameGenTarget)

    private fun sameResolution(a: Display.Mode, b: Display.Mode): Boolean =
        (a.physicalWidth == b.physicalWidth && a.physicalHeight == b.physicalHeight) ||
            (a.physicalWidth == b.physicalHeight && a.physicalHeight == b.physicalWidth)

    private fun allowedModes(modes: Array<Display.Mode>, current: Display.Mode, cap: Float): List<Display.Mode> =
        modes.filter { sameResolution(it, current) && it.refreshRate <= cap + 0.5f }

    internal fun selectMode(
        modes: Array<Display.Mode>,
        current: Display.Mode,
        fpsLimit: Int,
        cap: Float,
        requestedRefresh: Int = 0,
    ): Display.Mode? {
        val sameSize = modes.filter { sameResolution(it, current) }
        val allowed = allowedModes(modes, current, cap)
        val requested = if (fpsLimit > 0 || requestedRefresh <= 0) null else allowed
            .filter { it.refreshRate >= requestedRefresh - 0.5f }.minByOrNull { it.refreshRate }
        return requested
            ?: allowed.filter { cadenceFits(it.refreshRate, fpsLimit) }.maxByOrNull { it.refreshRate }
            ?: allowed.maxByOrNull { it.refreshRate }
            ?: sameSize.minByOrNull { it.refreshRate }
    }

    internal fun needsChange(
        modes: Array<Display.Mode>,
        preferredId: Int,
        best: Display.Mode,
        currentRate: Float = Float.NaN,
    ): Boolean {
        if (currentRate.isFinite() && Math.abs(currentRate - best.refreshRate) > 0.5f) return true
        val preferred = modes.firstOrNull { preferredId != 0 && it.modeId == preferredId } ?: return true
        return Math.abs(preferred.refreshRate - best.refreshRate) > 0.5f
    }

    fun cadenceFits(hz: Float, fpsLimit: Int): Boolean {
        if (fpsLimit <= 0) return true
        val ratio = hz / fpsLimit
        return ratio >= 0.98f && Math.abs(ratio - Math.round(ratio)) < 0.02f
    }
}
