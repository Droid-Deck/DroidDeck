package com.droiddeck.launcher.session

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.droiddeck.launcher.frontend.GameContextHints
import com.droiddeck.launcher.wayland.WaylandCompositor

internal object SessionHealthRecorder {
    enum class Outcome { EARLY, ABNORMAL, KILLED, SLOW, HOT, HEALTHY }

    class Run(val scope: String, private val started: Long) {
        @Volatile var missingSince = 0L
        private var previous = 0L
        private var frames = 0L
        private var slowMillis = 0L
        private var hotMillis = 0L
        private var slow = false
        private var hot = false

        fun sample(now: Long, count: Long, severe: Boolean, active: Boolean, limit: Int) {
            val elapsed = now - previous
            val delta = count - frames
            val playing = active && previous != 0L && elapsed in 1..10_000L && delta > 0
            previous = if (active) now else 0L
            frames = count
            slowMillis = if (playing && limit !in 1..21 && delta * 1000 < 22 * elapsed) slowMillis + elapsed else 0
            hotMillis = if (playing && severe) hotMillis + elapsed else 0
            if (slowMillis >= 30_000) slow = true
            if (hotMillis >= 30_000) hot = true
        }

        fun outcome(now: Long, status: Int?, stopped: Boolean): Outcome? = when {
            stopped -> null
            status == 137 -> Outcome.KILLED
            status != null && status != 0 -> Outcome.ABNORMAL
            now - started < 30_000 -> Outcome.EARLY
            hot -> Outcome.HOT
            slow -> Outcome.SLOW
            status == 0 && now - started >= 60_000 -> Outcome.HEALTHY
            else -> null
        }
    }

    class Tracker(private val context: Context) {
        @Volatile var current: Run? = null
            private set(value) {
                GameContextHints.setActive(value?.scope)
                field = value
            }

        @Volatile private var watchToken = 0

        fun watching(run: Run?, token: Int) = run != null && run === current && token == watchToken

        fun reattach(scope: String, token: Int): Run? {
            val run = current?.takeIf { it.scope == scope } ?: return null
            watchToken = token
            run.missingSince = 0
            return run
        }

        fun begin(scope: String, now: Long, previousRunning: Boolean = false, token: Int = 0): Run {
            watchToken = token
            end(current, null, previousRunning, now)
            return start(context, scope, now).also { current = it }
        }

        fun end(run: Run?, status: Int?, stopped: Boolean, now: Long) {
            if (run == null || current !== run) return
            current = null
            finish(context, run, status, stopped, run.missingSince.takeIf { it > 0 } ?: now)
        }
    }

    fun prefs(context: Context) = context.getSharedPreferences("game-health", Context.MODE_PRIVATE)

    fun last(context: Context, scope: String): Outcome? {
        val saved = prefs(context).getString("last.$scope", null)
        return Outcome.entries.firstOrNull { it.name == saved && it != Outcome.HEALTHY }
    }

    fun memoryDismissed(context: Context, scope: String) = prefs(context).getBoolean("memory.$scope", false)

    fun dismiss(context: Context, scope: String, memory: Boolean) {
        val edit = prefs(context).edit()
        if (memory) edit.putBoolean("memory.$scope", true) else edit.remove("last.$scope")
        edit.apply()
    }

    @Synchronized
    fun reset(context: Context, scope: String) {
        val p = prefs(context)
        val edit = p.edit().remove("last.$scope").remove("memory.$scope")
        if (p.getString("active", null) == scope) edit.remove("active").remove("pid").remove("since")
        edit.apply()
    }

    @Synchronized
    fun resetAll(context: Context) = prefs(context).edit().clear().apply()

    @Synchronized
    fun start(context: Context, scope: String, now: Long): Run {
        prefs(context).edit().putString("active", scope).putInt("pid", Process.myPid())
            .putLong("since", System.currentTimeMillis()).apply()
        return Run(scope, now)
    }

    @Synchronized
    fun finish(context: Context, run: Run, status: Int?, stopped: Boolean, now: Long = SystemClock.elapsedRealtime()) {
        val p = prefs(context)
        if (p.getString("active", null) != run.scope) return
        val edit = p.edit().remove("active").remove("pid").remove("since")
        run.outcome(now, status, stopped)?.let { edit.putString("last.${run.scope}", it.name) }
        edit.apply()
    }

    // A killed launcher never gets a guest exit callback, even with session logging off.
    @Synchronized
    fun recover(context: Context) {
        val p = prefs(context)
        val scope = p.getString("active", null) ?: return
        val pid = p.getInt("pid", 0)
        if (pid == Process.myPid()) return
        val since = p.getLong("since", Long.MAX_VALUE)
        val killed = Build.VERSION.SDK_INT >= 30 && pid > 0 && runCatching {
            val am = context.getSystemService(ActivityManager::class.java)
            val exit = am?.getHistoricalProcessExitReasons(context.packageName, pid, 1)?.firstOrNull()
            exit != null && exit.processName == context.packageName && exit.timestamp >= since &&
                SessionArtifacts.memoryKill(exit.reason, exit.description)
        }.getOrDefault(false)
        val edit = p.edit().remove("active").remove("pid").remove("since")
        if (killed) edit.putString("last.$scope", Outcome.KILLED.name)
        edit.apply()
    }

    fun sample(context: Context, run: Run) {
        val active = SessionState.phase == SessionPhase.READY && !SessionState.suspended &&
            !SessionState.suspending && !SessionState.manualPause
        val severe = active && Build.VERSION.SDK_INT >= 29 && runCatching {
            context.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        }.getOrDefault(false)
        run.sample(SystemClock.elapsedRealtime(), WaylandCompositor.gameFrameCount(), severe, active, GameThreadHints.frameLimit())
    }
}
