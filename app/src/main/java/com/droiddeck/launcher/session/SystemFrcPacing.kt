package com.droiddeck.launcher.session

/**
 * Notices a game whose frames arrive unevenly around a frame rate the system's frame interpolation takes.
 *
 * Qualcomm's GPP interpolation only starts on a steady frame rate it supports, confirmed over several samples. A game
 * whose own frame limiter is uneven (Persona 3 Reload at its own 30, measured: half its frames on time, the rest one or
 * two refreshes early or late) averages that rate without ever holding it, so the interpolation never starts. Capping
 * the game in Steam and setting the game's own limit higher evens it out.
 *
 * Fed from the compositor thread with each new game frame. A window is uneven when its average is within 10 % of 30 or
 * 60 fps but fewer than [ON_TIME_SHARE] of its frames came within an eighth of that period of the previous one. Two
 * uneven windows in a row call [listener], so a loading hitch alone does not.
 */
object SystemFrcPacing {
    private const val WINDOW_NS = 10_000_000_000L
    private const val MIN_FRAMES = 100
    private const val ON_TIME_SHARE = 0.7
    private val LEVELS = intArrayOf(30, 60)

    @Volatile var listener: (() -> Unit)? = null

    private var lastNs = 0L
    private var windowStartNs = 0L
    private var frames = 0
    private val intervals = LongArray(1024)
    private var unevenWindows = 0

    @JvmStatic
    @Synchronized
    fun onGameFrame(nowNs: Long) {
        val previous = lastNs
        lastNs = nowNs
        if (previous == 0L || nowNs - previous >= 1_000_000_000L) {
            // The first frame, or a pause (menu, suspend): start over.
            windowStartNs = nowNs
            frames = 0
            unevenWindows = 0
            return
        }
        if (frames < intervals.size) intervals[frames] = nowNs - previous
        frames++
        if (nowNs - windowStartNs < WINDOW_NS) return
        val uneven = isUneven(intervals, minOf(frames, intervals.size), nowNs - windowStartNs)
        unevenWindows = if (uneven) unevenWindows + 1 else 0
        windowStartNs = nowNs
        frames = 0
        if (unevenWindows >= 2) {
            unevenWindows = 0
            listener?.invoke()
        }
    }

    @Synchronized
    fun reset() {
        lastNs = 0L
        frames = 0
        unevenWindows = 0
    }

    /** Whether [n] frame intervals over [spanNs] average a supported rate without holding it. */
    internal fun isUneven(intervals: LongArray, n: Int, spanNs: Long): Boolean {
        if (n < MIN_FRAMES || spanNs <= 0) return false
        val fps = n * 1e9 / spanNs
        val level = LEVELS.firstOrNull { kotlin.math.abs(fps - it) <= it * 0.1 } ?: return false
        val period = 1e9 / level
        var onTime = 0
        for (i in 0 until n) if (kotlin.math.abs(intervals[i] - period) <= period / 8) onTime++
        return onTime < n * ON_TIME_SHARE
    }
}

/** Games that already showed the pacing tip in this session; outlives the session's activity. */
object SystemFrcTips {
    private var session: String? = null
    private val shown = mutableSetOf<String>()

    /** True the first time [game] asks in [sessionId]. */
    @Synchronized
    fun claim(sessionId: String?, game: String): Boolean {
        if (sessionId != session) {
            session = sessionId
            shown.clear()
        }
        return shown.add(game)
    }
}
