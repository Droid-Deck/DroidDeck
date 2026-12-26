package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.RuntimeInstallService
import kotlinx.coroutines.flow.MutableStateFlow

/** What first run installs by itself, in the order it is needed, and how far each part has got. */
object Onboarding {
    enum class Step { RUNTIME, PROTON, STEAM }

    data class Progress(val label: String, val percent: Int)

    data class Facts(val runtime: Boolean = true, val proton: Boolean = true, val steam: Boolean = true)

    enum class State { DONE, ACTIVE, WAITING, FAILED }

    data class Row(val step: Step, val state: State, val label: String?, val percent: Int)

    val active = MutableStateFlow<Map<Step, Progress>>(emptyMap())
    val failed = MutableStateFlow<Map<Step, String>>(emptyMap())
    val facts = MutableStateFlow(Facts())

    @Volatile private var appContext: Context? = null
    private var hold: (() -> Unit)? = null

    /** The setup screens belong to the first run; later runtime, Proton and Steam client updates keep the usual Play button. */
    val firstRun = MutableStateFlow(true)

    /** Called once, when this process finishes the first-run downloads itself; not when everything was already in place. */
    @Volatile var onFirstRunReady: (() -> Unit)? = null
    @Volatile private var worked = false

    /** Starts a failed step again; set by the screen that owns the steps. */
    @Volatile var onRetry: ((Step) -> Unit)? = null
    private val retry: SetupRetry = SetupRetry(start = ::again, onGiveUp = { keepAlive() }, held = ::heldBack, onHeld = { keepAlive() })
    private val reached = HashMap<Step, Int>()
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val letGo = Runnable { release() }
    private var lettingGo = false

    private fun again(step: Step) {
        onRetry?.invoke(step) ?: run {
            retry.clear()
            keepAlive()
        }
    }

    /** Without a network Android calls it metered, but then setup waits for one instead. */
    private fun heldBack(): Boolean = appContext?.let { AutoComponents.online(it) && AutoComponents.firstRunHeldBack(it) } == true

    /** The app is in front again, where Android allows the foreground start it refused in the background. */
    @Synchronized fun resumed() {
        if (hold != null) appContext?.let { RuntimeInstallService.cover(it) }
    }

    fun attach(context: Context) {
        appContext = context.applicationContext
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var done = prefs.getBoolean(KEY_FIRST_RUN_DONE, false)
        if (!done && runCatching { installedAndReady(context) }.getOrDefault(false)) {
            done = true
            prefs.edit().putBoolean(KEY_FIRST_RUN_DONE, true).apply()
        }
        firstRun.value = !done
    }

    /** Everything first run installs is in place, with the same Proton rule as [recheck]. */
    private fun installedAndReady(context: Context): Boolean =
        LinuxRuntime.isInstalled(context) && !SteamClientPrefetch.pending(context) &&
            (ProtonExtras.declined(context) || ProtonExtras.ownProtonInstalled(context))

    private const val HAND_OVER_MS = 60_000L
    private const val PREFS = "onboarding"
    private const val KEY_FIRST_RUN_DONE = "first_run_done"

    private fun markFirstRunDone() {
        val context = appContext ?: return
        val live = firstRun.value && worked
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_FIRST_RUN_DONE, true).apply()
        firstRun.value = false
        if (live) onFirstRunReady?.invoke()
    }

    /** Keeps the process in the foreground, with one notification, from the first step until the last one is done or no longer retried. */
    @Synchronized private fun keepAlive() {
        val context = appContext ?: return
        val running = active.value
        if (running.isNotEmpty() || retry.waiting()) {
            if (lettingGo) main.removeCallbacks(letGo)
            lettingGo = false
            if (hold == null) hold = RuntimeInstallService.holdForPackage(context, context.getString(R.string.onboarding_title))
            RuntimeInstallService.packageIdle(running.isEmpty() && retry.heldBack())
            val rows = rows(running, failed.value, facts.value)
            RuntimeInstallService.packageProgress(running.values.firstOrNull()?.label ?: context.getString(R.string.onboarding_failed), overall(rows))
        } else if (hold != null && firstRun.value && worked && pending(rows(running, failed.value, facts.value))) {
            // The next step starts shortly, and Android would refuse a new foreground start from the background.
            if (!lettingGo) main.postDelayed(letGo, HAND_OVER_MS)
            lettingGo = true
        } else release()
    }

    @Synchronized private fun release() {
        if (lettingGo) main.removeCallbacks(letGo)
        lettingGo = false
        if (hold != null) RuntimeInstallService.packageIdle(false)
        hold?.invoke()
        hold = null
    }

    @Synchronized fun recheck(context: Context) {
        val runtime = LinuxRuntime.isInstalled(context)
        facts.value = Facts(
            runtime = runtime,
            proton = ProtonExtras.declined(context) || ProtonExtras.ownProtonInstalled(context),
            steam = runtime && !SteamClientPrefetch.pending(context),
        )
        settle()
    }

    /** A new attempt starts from zero once everything is ready, whichever screen is showing. */
    @Synchronized fun settle() {
        if (!pending(rows(active.value, failed.value, facts.value))) {
            resetProgress()
            retry.clear()
            markFirstRunDone()
            keepAlive()
        }
    }

    fun report(step: Step, label: String, percent: Int) {
        worked = true
        synchronized(this) {
            val before = reached[step] ?: 0
            if (percent > before) reached[step] = percent
            retry.running(step, moved = percent > before)
        }
        failed.value = failed.value - step
        active.value = active.value + (step to Progress(label, percent))
        keepAlive()
    }

    fun finish(step: Step) {
        retry.running(step, moved = true)
        active.value = active.value - step
        failed.value = failed.value - step
        keepAlive()
    }

    /** A step that could not even begin, for example without a network, is tried again like a failed one. */
    fun cannotStart(step: Step) {
        worked = true
        fail(step, "")
    }

    fun fail(step: Step, message: String, again: Boolean = true) {
        active.value = active.value - step
        failed.value = failed.value + (step to message)
        if (!again) retry.drop(step) else appContext?.takeIf { firstRun.value && worked }?.let { retry.failed(it, step) }
        keepAlive()
    }

    fun rows(active: Map<Step, Progress>, failed: Map<Step, String>, facts: Facts): List<Row> = Step.entries.map { step ->
        val ready = when (step) { Step.RUNTIME -> facts.runtime; Step.PROTON -> facts.proton; Step.STEAM -> facts.steam }
        val progress = active[step]
        when {
            progress != null -> Row(step, State.ACTIVE, progress.label, progress.percent)
            failed[step] != null -> Row(step, State.FAILED, failed[step], kept(step))
            ready -> Row(step, State.DONE, null, 100)
            else -> Row(step, State.WAITING, null, -1)
        }
    }

    @Synchronized private fun kept(step: Step): Int = reached[step] ?: -1

    fun pending(rows: List<Row>): Boolean = rows.any { it.state != State.DONE }

    /** Whether first-run downloads are under way, as the home screen decides it. */
    fun settling(): Boolean = firstRun.value && active.value.isNotEmpty() && pending(rows(active.value, failed.value, facts.value))

    @Volatile private var highWater = 0

    @Synchronized internal fun resetProgress() {
        highWater = 0
        reached.clear()
    }

    /**
     * The aggregate fraction of the whole first-run work, weighting each step by what it downloads: about 290 MB, 630 MB and 1,050 MB.
     * Steps download first and install later, restarting their own percent, so the figure only moves forward until everything is done.
     */
    @Synchronized fun overall(rows: List<Row>): Int {
        val measured = measure(rows)
        if (!pending(rows)) {
            highWater = 0
            return measured
        }
        highWater = maxOf(highWater, measured)
        return highWater
    }

    internal fun measure(rows: List<Row>): Int {
        val weights = mapOf(Step.RUNTIME to 20, Step.PROTON to 30, Step.STEAM to 50)
        val total = weights.values.sum()
        val got = rows.sumOf { row ->
            val w = weights.getValue(row.step)
            when (row.state) {
                State.DONE -> w
                State.ACTIVE, State.FAILED -> if (row.percent >= 0) w * row.percent / 100 else 0
                else -> 0
            }
        }
        return got * 100 / total
    }
}
