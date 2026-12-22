package com.droiddeck.launcher.gpu

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SteamGameProcess

object AutoDriverTrial {
    private const val TAG = "AutoDriverTrial"
    private const val PREFS = "gpu_auto_trial"
    const val FAILED_LAUNCHES_BEFORE_ROLLBACK = 2
    const val GAME_PROVEN_MS = 30_000L
    const val GAME_GONE_MS = 6_000L
    private const val WATCH_EVERY_MS = 2_000L

    class Trial(
        val release: String, val name: String,
        val display: String, val linux: String,
        val previousDisplay: String, val previousLinux: String,
        val failed: Int,
    )

    enum class Verdict { NONE, PROVEN, FAILED }

    class GameWatch(private val provenMs: Long = GAME_PROVEN_MS, private val goneMs: Long = GAME_GONE_MS) {
        private var launched = false
        private var launchedAt = -1L
        private var seenAt = -1L
        private var goneAt = -1L

        fun step(now: Long, running: Boolean, shown: Boolean): Verdict {
            if (!running) {
                if (!launched) return Verdict.NONE
                if (goneAt < 0) goneAt = now
                return if (now - goneAt >= goneMs) end() else Verdict.NONE
            }
            if (!launched) launchedAt = now
            launched = true
            seenAt = now
            goneAt = -1L
            return if (shown && now - launchedAt >= provenMs) Verdict.PROVEN else Verdict.NONE
        }

        fun end(shown: Boolean = false): Verdict {
            val failed = launched
            val ran = launched && goneAt < 0 && shown && seenAt - launchedAt >= provenMs
            launched = false
            launchedAt = -1L
            seenAt = -1L
            goneAt = -1L
            return if (ran) Verdict.PROVEN else if (failed) Verdict.FAILED else Verdict.NONE
        }
    }

    @Volatile private var app: Context? = null
    @Volatile private var watching: Trial? = null
    private var watch = GameWatch()
    @Volatile internal var generation = 0
        private set

    fun release(pair: DriverPairs.DriverPair) = "${pair.key}@${pair.version}"

    fun current(context: Context): Trial? {
        val p = prefs(context)
        val release = p.getString("release", null)?.takeUnless(::isDdTurnip) ?: return null
        return Trial(
            release, p.getString("name", "").orEmpty(),
            p.getString("display", "").orEmpty(), p.getString("linux", "").orEmpty(),
            p.getString("previousDisplay", "").orEmpty(), p.getString("previousLinux", "").orEmpty(),
            p.getInt("failed", 0),
        )
    }

    fun begin(context: Context, release: String, name: String, display: String, linux: String, previousDisplay: String, previousLinux: String) {
        if (isDdTurnip(release)) return clear(context)
        prefs(context).edit()
            .putString("release", release).putString("name", name)
            .putString("display", display).putString("linux", linux)
            .putString("previousDisplay", previousDisplay).putString("previousLinux", previousLinux)
            .putInt("failed", 0).putBoolean("displayPending", false)
            .commit()
    }

    fun clear(context: Context) {
        val bad = bad(context)
        prefs(context).edit().clear().putStringSet("bad", bad).commit()
    }

    fun reset(context: Context) {
        synchronized(this) { watching = null; watch = GameWatch(); generation++ }
        prefs(context).edit().clear().commit()
    }

    /** DD-Turnip is Auto's only Adreno driver, so a trial or bad mark an earlier build left on it counts for nothing. */
    fun bad(context: Context): Set<String> = prefs(context).getStringSet("bad", emptySet()).orEmpty().filterNot(::isDdTurnip).toSet()

    private fun isDdTurnip(release: String) = release.startsWith("${DriverPairs.DD_TURNIP}:")

    @Synchronized
    fun displayStarting(context: Context, display: String) {
        val p = prefs(context)
        if (p.getString("release", null) == null || p.getString("display", "") != display) return
        p.edit().putInt("failed", p.getInt("failed", 0) + 1).putBoolean("displayPending", true).commit()
    }

    @Synchronized
    private fun displaySurvived(context: Context) {
        val p = prefs(context)
        if (!p.getBoolean("displayPending", false)) return
        p.edit().putInt("failed", maxOf(0, p.getInt("failed", 0) - 1)).putBoolean("displayPending", false).commit()
    }

    fun sessionStarting(context: Context, display: String, linux: String) {
        val trial = current(context)
        synchronized(this) {
            watching = null
            watch = GameWatch()
            if (trial == null || trial.display != display || trial.linux != linux) return
            app = context.applicationContext
            watching = trial
            val gen = ++generation
            Thread({ watchGames(gen) }, "gpu-driver-trial").apply { isDaemon = true; start() }
        }
    }

    fun sessionReady() {
        val context = app ?: return
        if (watching != null) displaySurvived(context)
    }

    fun sessionEnded() {
        val context = app ?: return
        sessionEnded(context, gameShown())
    }

    internal fun sessionEnded(context: Context, shown: Boolean) {
        val kept = synchronized(this) {
            val trial = watching ?: return
            watching = null
            when (watch.end(shown)) {
                Verdict.PROVEN -> trial
                Verdict.FAILED -> { gameFailed(context, trial); null }
                Verdict.NONE -> null
            }
        }
        displaySurvived(context)
        kept?.let { proven(context, it) }
    }

    private fun watchGames(gen: Int) {
        while (true) {
            runCatching { Thread.sleep(WATCH_EVERY_MS) }
            if (gen != generation || !SessionState.running) return
            if (!observe(System.currentTimeMillis(), gameRunning(), gameShown(), gen)) return
        }
    }

    internal fun observe(now: Long, running: Boolean, shown: Boolean, gen: Int = generation): Boolean {
        val context = app ?: return false
        var kept: Trial? = null
        val verdict = synchronized(this) {
            if (gen != generation) return false
            val trial = watching ?: return false
            watch.step(now, running, shown).also {
                if (it == Verdict.PROVEN) { kept = trial; watching = null }
                if (it == Verdict.FAILED) gameFailed(context, trial)
            }
        }
        if (verdict == Verdict.PROVEN) { kept?.let { proven(context, it) }; return false }
        return true
    }

    private fun gameRunning(): Boolean =
        if (SessionState.mode == SessionService.MODE_RUN) SessionState.running else SteamGameProcess.playing()

    private fun gameShown(): Boolean =
        SessionState.mode != SessionService.MODE_RUN || SessionState.firstFrameSeen

    private fun proven(context: Context, trial: Trial) {
        if (current(context)?.release != trial.release) return
        Log.i(TAG, "${trial.release} ran a game; keeping it")
        clear(context)
        prune(context, setOf(trial.display, trial.linux))
    }

    @Synchronized
    private fun gameFailed(context: Context, trial: Trial) {
        val p = prefs(context)
        if (p.getString("release", null) != trial.release) return
        val failed = p.getInt("failed", 0) + 1
        Log.w(TAG, "${p.getString("release", "")}: a game did not get running ($failed)")
        p.edit().putInt("failed", failed).commit()
    }

    fun rollbackDue(context: Context): Trial? = current(context)?.takeIf { it.failed >= FAILED_LAUNCHES_BEFORE_ROLLBACK }

    fun rollBack(context: Context, trial: Trial) {
        Log.w(TAG, "${trial.release} did not get a game running in ${trial.failed} tries; restoring the previous drivers")
        if (SessionPrefs.androidDriver(context) == trial.display) SessionPrefs.setAndroidDriver(context, trial.previousDisplay)
        if (SessionPrefs.linuxDriver(context) == trial.linux) SessionPrefs.setLinuxDriver(context, trial.previousLinux)
        val bad = bad(context) + trial.release
        prefs(context).edit().clear().putStringSet("bad", bad).commit()
        prune(context, setOf(trial.previousDisplay, trial.previousLinux, SessionPrefs.androidDriver(context), SessionPrefs.linuxDriver(context)))
    }

    fun prune(context: Context, keep: Set<String>) {
        val lm = LinuxVulkanDriverManager(context)
        val td = TurnipDriver(context)
        val owned = SessionPrefs.gpuAutoInstalled(context)
        val pending = HashSet<String>()
        val liveDisplay = CompositorHost.displayChoice.takeIf { CompositorHost.isStarted }
        val liveRuntime = SessionState.runtimeDriver.takeIf { SessionState.running }
        val frozen by lazy { SessionSnapshots.any(context) }
        for (id in owned - keep) {
            val bundle = DriverBundle.containing(context, id, lm.isInstalled(id))
            when {
                bundle != null -> {
                    if (bundle.supersededBy.isNotEmpty() && (DriverBundle.hasInstalledReplacement(context, bundle) ||
                            bundle.androidId == liveDisplay || bundle.linuxId == liveRuntime || frozen)) {
                        pending.add(bundle.androidId)
                        pending.add(bundle.linuxId)
                        continue
                    }
                    if (bundle.androidId in keep || bundle.linuxId in keep) continue
                    DriverBundle.remove(context, bundle); TurnipReleases.forget(context, bundle.id)
                }
                lm.isInstalled(id) -> lm.removeDriver(id)
                else -> td.remove(id)
            }
            TurnipReleases.forget(context, id)
        }
        SessionPrefs.setGpuAutoInstalled(context, owned.intersect(keep + pending))
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
