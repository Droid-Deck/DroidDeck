package com.droiddeck.launcher.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.session.Onboarding.Step

/** Starts first-run steps again after a failure: with growing waits, or as soon as the network returns. */
internal class SetupRetry(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val later: (Long, Runnable) -> Unit = { delay, task -> main.postDelayed(task, delay) },
    private val drop: (Runnable) -> Unit = { main.removeCallbacks(it) },
    private val start: (Step) -> Unit,
    private val onGiveUp: () -> Unit,
    private val held: () -> Boolean = { false },
    private val onHeld: () -> Unit = {},
) {
    private val tries = HashMap<Step, Int>()
    private val dueAt = HashMap<Step, Long>()
    private val asked = HashSet<Step>()
    private var movedAt = 0L
    private var holdingBack = false
    private var watched: ConnectivityManager? = null
    private var wasOffline = false
    private var planned = false
    private val tick = Runnable { run() }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = offline()
        override fun onAvailable(network: Network) = networkBack()

        // Android can also cut one app off, for example with Data Saver, while the network itself stays.
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = if (blocked) offline() else networkBack()
    }

    @Synchronized fun waiting(): Boolean = dueAt.isNotEmpty()

    /** Whether every start waits for a metered network or battery saver to end. */
    @Synchronized fun heldBack(): Boolean = holdingBack && dueAt.isNotEmpty()

    @Synchronized fun failed(context: Context, step: Step) {
        if (tries.isEmpty() && dueAt.isEmpty()) movedAt = clock()
        val tried = tries[step] ?: 0
        tries[step] = tried + 1
        dueAt[step] = clock() + WAITS_MS[tried.coerceAtMost(WAITS_MS.lastIndex)]
        watch(context)
        plan()
    }

    /** The step runs again; [moved] when it also got further than before. */
    @Synchronized fun running(step: Step, moved: Boolean) {
        dueAt.remove(step)
        // The start that led here was counted when it was asked for; its failure counts by itself.
        if (asked.remove(step)) tries[step] = (tries[step] ?: 1) - 1
        if (moved) {
            tries.remove(step)
            movedAt = clock()
        }
        if (dueAt.isEmpty()) unwatch()
    }

    /** [step] failed for good and is not started again. */
    @Synchronized fun drop(step: Step) {
        tries.remove(step)
        dueAt.remove(step)
        asked.remove(step)
        if (dueAt.isEmpty()) unwatch()
    }

    @Synchronized fun clear() {
        tries.clear()
        dueAt.clear()
        asked.clear()
        holdingBack = false
        unplan()
        unwatch()
    }

    @Synchronized internal fun offline() { wasOffline = true }

    internal fun networkBack() {
        synchronized(this) {
            if (!wasOffline && !holdingBack) return
            wasOffline = false
            // Held back is not stuck, so the limit counts from here.
            if (holdingBack) movedAt = clock()
            holdingBack = false
            val soon = clock() + NETWORK_SETTLE_MS
            dueAt.keys.toList().forEach { dueAt[it] = soon }
            plan()
        }
        onHeld()
    }

    private fun run() {
        val due = synchronized(this) {
            val now = clock()
            val wasHeld = holdingBack
            holdingBack = dueAt.isNotEmpty() && held()
            if (wasHeld && !holdingBack) movedAt = now
            if (dueAt.isNotEmpty() && now - movedAt > GIVE_UP_MS) {
                clear()
                null
            } else if (holdingBack) {
                dueAt.filterValues { it <= now }.keys.toList().forEach { dueAt[it] = now + HELD_CHECK_MS }
                plan()
                emptyList()
            } else {
                dueAt.filterValues { it <= now }.keys.toList().onEach { step ->
                    // A start that a busy app turns down is asked for again.
                    dueAt[step] = now + WAITS_MS[(tries[step] ?: 1).coerceAtMost(WAITS_MS.lastIndex)]
                    tries[step] = (tries[step] ?: 0) + 1
                    asked += step
                }.also { plan() }
            }
        }
        if (due == null) {
            Log.i(TAG, "no progress for ${GIVE_UP_MS / 60_000} minutes; setup continues when the app is opened")
            onGiveUp()
            return
        }
        onHeld()
        due.forEach { step ->
            Log.i(TAG, "trying $step again")
            start(step)
        }
    }

    private fun unplan() {
        if (planned) drop(tick)
        planned = false
    }

    private fun plan() {
        unplan()
        val next = dueAt.values.minOrNull() ?: return
        planned = true
        later((next - clock()).coerceAtLeast(0L), tick)
    }

    private fun watch(context: Context) {
        if (watched != null) return
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        wasOffline = manager.activeNetwork == null
        runCatching { manager.registerDefaultNetworkCallback(network) }.onSuccess { watched = manager }
            .onFailure { Log.w(TAG, "network callback", it) }
    }

    private fun unwatch() {
        watched?.let { runCatching { it.unregisterNetworkCallback(network) } }
        watched = null
    }

    companion object {
        private const val TAG = "SetupRetry"
        private val main by lazy { Handler(Looper.getMainLooper()) }
        internal val WAITS_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L)
        internal const val NETWORK_SETTLE_MS = 1_000L
        internal const val GIVE_UP_MS = 30 * 60_000L
        internal const val HELD_CHECK_MS = 15_000L
    }
}
