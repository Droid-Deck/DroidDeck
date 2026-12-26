package com.droiddeck.launcher

import android.os.Handler
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.session.ExperimentalProtons
import com.droiddeck.launcher.session.Onboarding
import com.droiddeck.launcher.session.ProtonExtras
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamClientPrefetch
import com.droiddeck.launcher.ui.ProtonRow
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller

internal class ProtonMenu(
    private val activity: android.app.Activity,
    private val ui: Handler,
    private val onInstalled: () -> Unit = {},
    private val onRemoved: () -> Unit = {},
    private val idle: () -> Boolean = { true },
) {
    private enum class StopReason { NONE, YIELD, PAUSE, CANCEL }

    private object Operation {
        val rows = mutableStateOf<List<ProtonRow>>(emptyList())
        val stage = mutableStateOf<String?>(null)
        val percent = mutableIntStateOf(-1)
        val problem = mutableStateOf<String?>(null)
        val cancellable = mutableStateOf(false)
        val prefetchBusyId = mutableStateOf<String?>(null)
        val prefetchStage = mutableStateOf<String?>(null)
        val prefetchPercent = mutableIntStateOf(-1)
        val prefetchCancellable = mutableStateOf(false)
        val experimental = mutableStateOf<List<String>>(emptyList())
        val experimentalReleases = mutableStateOf<List<ExperimentalProtons.Release>>(emptyList())
        var fetchedReleases = emptyList<ExperimentalProtons.Release>()
        val checking = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var waiting: ProtonMenu? = null
        @Volatile var joined: ProtonMenu? = null
        val autoToggleSeq = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var stopReason = StopReason.NONE
        @Volatile var automaticId: String? = null
        @Volatile var pauseToggleSeq = -1
        @Volatile var selectedTag: String? = null
        @Volatile var prefetchActive = false
        @Volatile var prefetchAuto = false
        @Volatile var prefetchStop = StopReason.NONE
        @Volatile var prefetchPauseSeq = -1
        @Volatile var prefetchSelectedTag: String? = null
    }
    var protonRows by Operation.rows
    var protonBusyId by LauncherJobs::protonBusyId
    var protonStage by Operation.stage
    var protonPercent by Operation.percent
    var protonProblem by Operation.problem
    var protonCancellable by Operation.cancellable
    val displayBusyId: String? get() = protonBusyId ?: Operation.prefetchBusyId.value
    val displayStage: String? get() = if (protonBusyId != null) protonStage else Operation.prefetchStage.value
    val displayPercent: Int get() = if (protonBusyId != null) protonPercent else Operation.prefetchPercent.intValue
    val displayCancellable: Boolean get() = if (protonBusyId != null) protonCancellable else Operation.prefetchCancellable.value
    var experimentalDirs by Operation.experimental
    var experimentalReleases by Operation.experimentalReleases
    companion object {
        const val EXPERIMENTAL = "experimental"
        @VisibleForTesting internal const val AUTO_UPDATE_RETRY_MS = 60_000L
        private const val RESUME_GAP_MS = 30_000L
        private const val PREFS_AUTO = "proton-auto-updates"
        private val REMEMBERED = setOf(ProtonExtras.OWN, ProtonExtras.ANTICHEAT)
        // The older builds the last tidy could not remove (a step that carries their settings over failed): it is
        // not tried again for the same builds, and they do not hold back the updates.
        @VisibleForTesting @Volatile internal var tidyLeft: Set<String> = emptySet()
    }
    @VisibleForTesting internal var latestCheck: (Boolean) -> Boolean = { force -> ProtonExtras.checkLatest(activity, force) }
    @VisibleForTesting internal var experimentalRefresh: () -> List<ExperimentalProtons.Release>? = { ExperimentalProtons.refresh(activity) }
    @VisibleForTesting internal var installer: (ProtonExtras.Tool, java.util.function.BooleanSupplier, (String, Int) -> Unit) -> String? =
        { tool, cancelled, progress ->
            ProtonExtras.install(activity, tool, cancelled, onSelected = { Operation.selectedTag = it }, onProgress = progress)
        }
    @VisibleForTesting internal var prefetcher: (ProtonExtras.Tool, java.util.function.BooleanSupplier, (String, Int) -> Unit) -> String? =
        { tool, cancelled, progress ->
            ProtonExtras.prefetch(activity, tool, cancelled, onSelected = { Operation.prefetchSelectedTag = it }, onProgress = progress)
        }
    @VisibleForTesting internal fun reportSelectedTag(tag: String) { Operation.selectedTag = tag }
    @VisibleForTesting internal fun reportPrefetchSelectedTag(tag: String) { Operation.prefetchSelectedTag = tag }
    @VisibleForTesting internal fun isPrefetchActive(): Boolean = Operation.prefetchActive
    @VisibleForTesting internal fun resetPrefetchForTest() {
        synchronized(Operation) {
            Operation.prefetchActive = false
            Operation.prefetchAuto = false
            Operation.prefetchStop = StopReason.NONE
            Operation.prefetchPauseSeq = -1
            Operation.prefetchSelectedTag = null
        }
        Operation.prefetchBusyId.value = null
        Operation.prefetchStage.value = null
        Operation.prefetchPercent.intValue = -1
        Operation.prefetchCancellable.value = false
    }

    private fun autoPrefs() = activity.getSharedPreferences(PREFS_AUTO, android.content.Context.MODE_PRIVATE)

    private fun targetTagFor(tool: ProtonExtras.Tool): String? =
        ProtonExtras.update(activity, tool) ?: ProtonExtras.missing(activity, tool) ?: ProtonExtras.cachedLatest(activity, tool)

    private fun isPausedFor(tool: ProtonExtras.Tool, tag: String?): Boolean {
        val prefs = autoPrefs()
        if (!prefs.getBoolean("${tool.id}.paused", false)) return false
        val saved = prefs.getString("${tool.id}.pausedTag", null)
        return saved.isNullOrEmpty() || tag == null || ProtonExtras.compareVersions(tag, saved) <= 0
    }

    private fun isDismissedFor(tool: ProtonExtras.Tool, tag: String?): Boolean {
        if (tag == null) return false
        val saved = autoPrefs().getString("${tool.id}.dismissedTag", null) ?: return false
        return ProtonExtras.compareVersions(tag, saved) <= 0
    }

    private fun clearPauseAndDismiss(id: String) {
        autoPrefs().edit()
            .remove("$id.paused")
            .remove("$id.pausedTag")
            .remove("$id.dismissedTag")
            .apply()
    }

    private fun markPaused(id: String, tag: String?) {
        autoPrefs().edit()
            .putBoolean("$id.paused", true)
            .apply { if (tag != null) putString("$id.pausedTag", tag) else remove("$id.pausedTag") }
            .remove("$id.dismissedTag")
            .remove("$id.tag")
            .remove("$id.at")
            .apply()
    }

    private fun markCancelled(id: String, tag: String?) {
        autoPrefs().edit()
            .remove("$id.paused")
            .remove("$id.pausedTag")
            .remove("$id.tag")
            .remove("$id.at")
            .apply { if (tag != null) putString("$id.dismissedTag", tag) else remove("$id.dismissedTag") }
            .apply()
    }

    fun installProton(id: String, automatic: Boolean = false) {
        val tool = ProtonExtras.tools.firstOrNull { it.id == id } ?: return
        if (protonBusyId != null || ProtonExtras.installInProgress || ProtonExtras.prefetching || Operation.prefetchActive || SessionState.running) return
        if (!automatic) {
            ProtonExtras.unqueue(activity, tool)
            clearPauseAndDismiss(id)
        }
        val targetTag = targetTagFor(tool)
        val installingLabel = activity.getString(R.string.pextra_installing, tool.name)
        Operation.stopReason = StopReason.NONE
        Operation.automaticId = if (automatic) id else null
        Operation.pauseToggleSeq = -1
        Operation.selectedTag = targetTag
        protonCancellable = true
        protonBusyId = id
        protonProblem = null
        protonStage = activity.getString(R.string.store_starting)
        protonPercent = -1
        Thread({
            val problem = runCatching {
                installer(tool, { Operation.stopReason != StopReason.NONE }) { label, value ->
                    if (label == installingLabel) ui.post { protonCancellable = false }
                    if (tool.id == ProtonExtras.OWN && Operation.stopReason == StopReason.NONE) {
                        Onboarding.report(Onboarding.Step.PROTON, label, value)
                    }
                    ui.post {
                        if (Operation.stopReason == StopReason.NONE) {
                            protonStage = label
                            protonPercent = value
                        }
                    }
                }
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            val stop = Operation.stopReason
            val interrupted = problem == activity.getString(R.string.pextra_interrupted)
            val yielded = automatic && stop == StopReason.YIELD && interrupted
            val pauseRequested = stop == StopReason.PAUSE
            val cancelRequested = stop == StopReason.CANCEL
            val paused = pauseRequested && interrupted
            val cancelledByUser = cancelRequested && interrupted
            val userStopped = yielded || paused || cancelledByUser
            val recordedTag = Operation.selectedTag ?: targetTag
            var pauseSuperseded = false
            if (problem == null) {
                clearPauseAndDismiss(tool.id)
                if (!automatic && tool.id in REMEMBERED) ProtonExtras.setDeclined(activity, false, tool.id)
            } else if (pauseRequested) {
                synchronized(Operation) {
                    pauseSuperseded = Operation.autoToggleSeq.get() != Operation.pauseToggleSeq &&
                        SessionPrefs.protonAutoUpdates(activity)
                    if (pauseSuperseded) {
                        autoPrefs().edit().remove("${tool.id}.tag").remove("${tool.id}.at").apply()
                    } else {
                        markPaused(tool.id, recordedTag)
                    }
                }
            } else if (cancelRequested) {
                if (ProtonExtras.clearPartialDownload(activity, tool)) {
                    ProtonExtras.unqueue(activity, tool)
                    markCancelled(tool.id, recordedTag)
                }
            } else if (yielded) {
                autoPrefs().edit().remove("${tool.id}.tag").remove("${tool.id}.at").apply()
            } else if (automatic) {
                autoPrefs().edit().putLong("${tool.id}.at", System.currentTimeMillis()).apply()
            }
            if (tool.id == ProtonExtras.OWN) {
                if (problem == null || userStopped) Onboarding.finish(Onboarding.Step.PROTON)
                else Onboarding.fail(
                    Onboarding.Step.PROTON,
                    problem,
                    again = !ProtonExtras.archiveRejected && !pauseRequested && !cancelRequested,
                )
                Onboarding.recheck(activity)
            } else if (tool.id == ProtonExtras.BIONIC && problem == null && ProtonExtras.ownProtonInstalled(activity)) {
                Onboarding.finish(Onboarding.Step.PROTON)
                Onboarding.recheck(activity)
            }
            ui.post {
                protonProblem = problem.takeUnless { userStopped }
                Operation.automaticId = null
                Operation.stopReason = StopReason.NONE
                Operation.selectedTag = null
                protonCancellable = false
                protonBusyId = null
                protonStage = null
                protonPercent = -1
                refreshProtons()
                if (problem != null && !userStopped) {
                    if (automatic) Log.w("ProtonMenu", "auto-update ${tool.id}: $problem")
                    else android.widget.Toast.makeText(activity, problem, android.widget.Toast.LENGTH_LONG).show()
                }
                if (problem == null) onInstalled()
                if ((automatic && !pauseRequested && !cancelRequested) || pauseSuperseded) ensureAutoUpdates()
            }
        }, "install-proton-$id").start()
    }

    /** Pauses an active Proton download, keeping its partial archive on disk for later resume. */
    fun pauseProton(id: String) {
        if (protonBusyId == id) {
            if (!protonCancellable || Operation.stopReason != StopReason.NONE) return
            synchronized(Operation) {
                Operation.pauseToggleSeq = Operation.autoToggleSeq.get()
                Operation.stopReason = StopReason.PAUSE
            }
            protonCancellable = false
            protonStage = activity.getString(R.string.proton_pausing)
            return
        }
        if (id == ProtonExtras.OWN && Operation.prefetchActive) {
            val paused = synchronized(Operation) {
                if (!Operation.prefetchActive || Operation.prefetchStop != StopReason.NONE) false
                else {
                    Operation.prefetchPauseSeq = Operation.autoToggleSeq.get()
                    Operation.prefetchStop = StopReason.PAUSE
                    true
                }
            }
            if (paused) {
                Operation.prefetchCancellable.value = false
                Operation.prefetchStage.value = activity.getString(R.string.proton_pausing)
            }
        }
    }

    /** Cancels an active, paused, or queued Proton download and deletes any partial files kept on disk. */
    fun cancelProton(id: String) {
        val tool = ProtonExtras.tools.firstOrNull { it.id == id } ?: return
        if (protonBusyId == id) {
            if (!protonCancellable || Operation.stopReason != StopReason.NONE) return
            Operation.stopReason = StopReason.CANCEL
            protonCancellable = false
            protonStage = activity.getString(R.string.proton_cancelling)
            return
        }
        if (id == ProtonExtras.OWN && (Operation.prefetchActive || ProtonExtras.prefetching)) {
            val cancelling = synchronized(Operation) {
                if (Operation.prefetchActive && Operation.prefetchStop != StopReason.CANCEL) {
                    Operation.prefetchStop = StopReason.CANCEL
                    true
                } else false
            }
            if (cancelling) {
                Operation.prefetchCancellable.value = false
                Operation.prefetchStage.value = activity.getString(R.string.proton_cancelling)
            }
            return
        }
        if (protonBusyId != null || ProtonExtras.installInProgress || ProtonExtras.prefetching || Operation.prefetchActive || SessionState.running) return
        val tag = targetTagFor(tool)
        val wasPausedOrPartial = isPausedFor(tool, tag) || ProtonExtras.hasPartialDownload(activity, tool)
        if (!ProtonExtras.clearPartialDownload(activity, tool)) return
        ProtonExtras.unqueue(activity, tool)
        if (wasPausedOrPartial) markCancelled(id, tag) else clearPauseAndDismiss(id)
        refreshProtons()
    }

    /** Applies a change to the automatic Proton updates switch. */
    fun setAutoUpdatesEnabled(enabled: Boolean) {
        if (!enabled) {
            ui.removeCallbacks(retryAutoUpdates)
            val autoId = Operation.automaticId
            if (autoId != null && protonBusyId == autoId && protonCancellable) pauseProton(autoId)
            val pausingPrefetch = synchronized(Operation) {
                if (Operation.prefetchActive && Operation.prefetchAuto && Operation.prefetchStop == StopReason.NONE) {
                    Operation.prefetchPauseSeq = Operation.autoToggleSeq.get()
                    Operation.prefetchStop = StopReason.PAUSE
                    true
                } else false
            }
            if (pausingPrefetch) {
                Operation.prefetchCancellable.value = false
                Operation.prefetchStage.value = activity.getString(R.string.proton_pausing)
            }
            return
        }
        synchronized(Operation) {
            Operation.autoToggleSeq.incrementAndGet()
            val edit = autoPrefs().edit()
            for (tool in ProtonExtras.tools) {
                edit.remove("${tool.id}.paused").remove("${tool.id}.pausedTag").remove("${tool.id}.dismissedTag")
            }
            edit.apply()
        }
        refreshProtons()
        ensureAutoUpdates()
    }

    fun removeProton(id: String, dir: String? = null, older: Boolean = false) {
        val tool = ProtonExtras.tools.firstOrNull { it.id == id } ?: return
        if (protonBusyId != null || SessionState.running) return
        protonCancellable = false
        protonBusyId = id
        protonProblem = null
        protonStage = activity.getString(R.string.main_removing_named, dir ?: tool.name)
        protonPercent = -1
        Thread({
            if (older) ProtonExtras.removeOlder(activity, tool) else ProtonExtras.remove(activity, tool, dir)
            if (tool.id in REMEMBERED && ProtonExtras.installedAll(activity, tool).isEmpty()) ProtonExtras.setDeclined(activity, true, tool.id)
            ui.post {
                protonBusyId = null
                protonStage = null
                refreshProtons()
            }
        }, "remove-proton-$id").start()
    }

    fun installExperimental(work: ((String, Int) -> Unit) -> String?) {
        if (protonBusyId != null || ProtonExtras.installInProgress || SessionState.running) return
        protonCancellable = false
        protonBusyId = EXPERIMENTAL
        protonProblem = null
        protonStage = activity.getString(R.string.store_starting)
        protonPercent = -1
        Thread({
            val problem = runCatching {
                work { label, value -> ui.post { protonStage = label; protonPercent = value } }
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            ui.post {
                protonProblem = problem
                protonBusyId = null
                protonStage = null
                protonPercent = -1
                refreshProtons()
                android.widget.Toast.makeText(activity, problem ?: activity.getString(R.string.xproton_installed), android.widget.Toast.LENGTH_LONG).show()
                if (problem == null) onInstalled()
            }
        }, "install-proton-experimental").start()
    }

    fun installExperimentalRelease(release: ExperimentalProtons.Release) {
        installExperimental { progress -> ExperimentalProtons.installRelease(activity, release, progress) }
    }

    fun removeExperimental(dir: String) {
        if (protonBusyId != null || SessionState.running) return
        protonCancellable = false
        protonBusyId = EXPERIMENTAL
        protonProblem = null
        protonStage = activity.getString(R.string.main_removing_named, dir)
        protonPercent = -1
        Thread({
            val removed = runCatching { ExperimentalProtons.remove(activity, dir) }.getOrDefault(false)
            ui.post {
                protonBusyId = null
                protonStage = null
                refreshProtons()
                if (!removed) android.widget.Toast.makeText(activity, activity.getString(R.string.xproton_remove_failed, dir), android.widget.Toast.LENGTH_LONG).show()
            }
        }, "remove-proton-experimental").start()
    }

    private fun refreshExperimental() {
        val installed = ExperimentalProtons.installed(activity)
        experimentalDirs = installed.map { it.dir }
        experimentalReleases = ExperimentalProtons.available(Operation.fetchedReleases, installed)
    }

    fun refreshProtons() {
        refreshExperimental()
        protonRows = ProtonExtras.offered(activity).map {
            val all = ProtonExtras.installedAll(activity, it)
            val update = ProtonExtras.update(activity, it)
            val target = update ?: ProtonExtras.missing(activity, it) ?: ProtonExtras.cachedLatest(activity, it)
            val partial = ProtonExtras.partialDownloadPercent(activity, it)
            val prefetchingOwn = it.id == ProtonExtras.OWN && (Operation.prefetchActive || ProtonExtras.prefetching)
            val paused = protonBusyId != it.id && !prefetchingOwn && (isPausedFor(it, target) || partial != null)
            ProtonRow(
                id = it.id,
                name = if (it.label != 0) activity.getString(it.label) else it.name,
                installed = all.lastOrNull(),
                queued = ProtonExtras.queued(activity, it),
                installedAll = all,
                update = update,
                paused = paused,
                partialPercent = partial,
            )
        }
    }

    fun checkUpdates(force: Boolean = false) {
        if (!Operation.checking.compareAndSet(false, true)) {
            if (activity.isFinishing || activity.isDestroyed) return
            if (force) Operation.waiting = this
            Operation.joined = this
            return
        }
        Thread({
            val asked = runCatching { latestCheck(force) }.getOrDefault(false)
            val experimental = runCatching { experimentalRefresh() }.getOrNull()
            val published = ui.post {
                val screen = Operation.joined ?: this
                Operation.joined = null
                try {
                    val before = experimentalDirs
                    Operation.fetchedReleases = experimental ?: emptyList()
                    if (asked) refreshProtons() else refreshExperimental()
                    if (!experimentalDirs.containsAll(before)) screen.onRemoved()
                } finally {
                    Operation.checking.set(false)
                }
                Operation.waiting?.let { next ->
                    Operation.waiting = null
                    next.checkUpdates(force = true)
                    if (screen !== next) Operation.joined = screen
                }
                screen.ensureAutoUpdates()
                screen.ensureSteamClient()
            }
            if (!published) Operation.checking.set(false)
        }, "proton-updates").start()
    }

    /** Downloads the DroidDeck Proton archive while the runtime installs; the install step later finds it whole. */
    fun prefetchOwn(force: Boolean = false) {
        val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }
        val targetTag = targetTagFor(tool)
        if ((!force && (!SessionPrefs.protonAutoUpdates(activity) || isPausedFor(tool, targetTag) || isDismissedFor(tool, targetTag))) ||
            ProtonExtras.declined(activity) || ProtonExtras.installedAll(activity, tool).isNotEmpty() ||
            ProtonExtras.installInProgress || ProtonExtras.prefetching || Operation.prefetchActive ||
            !AutoComponents.online(activity) || AutoComponents.firstRunHeldBack(activity)) return
        synchronized(Operation) {
            if (Operation.prefetchActive) return
            Operation.prefetchActive = true
            Operation.prefetchAuto = !force
            Operation.prefetchStop = StopReason.NONE
            Operation.prefetchPauseSeq = -1
            Operation.prefetchSelectedTag = targetTag
        }
        Operation.prefetchBusyId.value = tool.id
        Operation.prefetchCancellable.value = true
        Operation.prefetchStage.value = activity.getString(R.string.store_starting)
        Operation.prefetchPercent.intValue = -1
        Thread({
            var problem: String? = null
            var pauseSuperseded = false
            var userStopped = false
            var recordedTag = targetTag
            try {
                problem = runCatching {
                    prefetcher(tool, { Operation.prefetchStop != StopReason.NONE }) { label, value ->
                        if (Operation.prefetchStop == StopReason.NONE) {
                            Onboarding.report(Onboarding.Step.PROTON, label, value)
                            ui.post {
                                if (Operation.prefetchActive && Operation.prefetchStop == StopReason.NONE) {
                                    Operation.prefetchStage.value = label
                                    Operation.prefetchPercent.intValue = value
                                }
                            }
                        }
                    }
                }.getOrElse { it.message ?: it.javaClass.simpleName }
                recordedTag = Operation.prefetchSelectedTag ?: targetTag
                val interrupted = problem == activity.getString(R.string.pextra_interrupted)
                var handledStop = StopReason.NONE
                while (true) {
                    val stop = synchronized(Operation) {
                        val current = Operation.prefetchStop
                        if (handledStop != StopReason.NONE && current == handledStop) {
                            Operation.prefetchActive = false
                            Operation.prefetchAuto = false
                            Operation.prefetchStop = StopReason.NONE
                            Operation.prefetchSelectedTag = null
                            null
                        } else if (current == StopReason.NONE) {
                            Operation.prefetchActive = false
                            Operation.prefetchAuto = false
                            Operation.prefetchStop = StopReason.NONE
                            Operation.prefetchSelectedTag = null
                            StopReason.NONE
                        } else {
                            current
                        }
                    } ?: break
                    if (stop == StopReason.NONE) {
                        if (problem == null) clearPauseAndDismiss(tool.id)
                        break
                    }
                    handledStop = stop
                    if (interrupted || problem == null) userStopped = true
                    if (stop == StopReason.CANCEL) {
                        if (ProtonExtras.clearPartialDownload(activity, tool)) {
                            ProtonExtras.unqueue(activity, tool)
                            markCancelled(tool.id, recordedTag)
                        }
                    } else if (stop == StopReason.PAUSE) {
                        synchronized(Operation) {
                            pauseSuperseded = Operation.autoToggleSeq.get() != Operation.prefetchPauseSeq &&
                                SessionPrefs.protonAutoUpdates(activity)
                            if (pauseSuperseded) {
                                autoPrefs().edit().remove("${tool.id}.tag").remove("${tool.id}.at").apply()
                            } else {
                                markPaused(tool.id, recordedTag)
                            }
                        }
                    }
                }
                if (problem == null || userStopped) Onboarding.finish(Onboarding.Step.PROTON)
                else Onboarding.fail(
                    Onboarding.Step.PROTON,
                    problem,
                    again = !ProtonExtras.archiveRejected && handledStop == StopReason.NONE,
                )
                Onboarding.recheck(activity)
            } finally {
                synchronized(Operation) {
                    Operation.prefetchActive = false
                    Operation.prefetchAuto = false
                    Operation.prefetchStop = StopReason.NONE
                    Operation.prefetchSelectedTag = null
                }
                ui.post {
                    if (!Operation.prefetchActive) {
                        Operation.prefetchBusyId.value = null
                        Operation.prefetchCancellable.value = false
                        Operation.prefetchStage.value = null
                        Operation.prefetchPercent.intValue = -1
                    }
                    refreshProtons()
                    if (pauseSuperseded && !LinuxRuntime.isInstalled(activity)) prefetchOwn()
                    else if ((problem == null && !userStopped) || pauseSuperseded) ensureAutoUpdates()
                }
            }
        }, "proton-prefetch").start()
    }

    /** Tries the DroidDeck Proton again without the usual wait between automatic installs. */
    fun retryOwn() {
        if (!LinuxRuntime.isInstalled(activity)) {
            if (!ProtonExtras.prefetching && !Operation.prefetchActive) prefetchOwn(force = true)
            return
        }
        if (protonBusyId != null) return
        autoPrefs().edit().remove("${ProtonExtras.OWN}.at").apply()
        clearPauseAndDismiss(ProtonExtras.OWN)
        if (SessionPrefs.protonAutoUpdates(activity)) ensureAutoUpdates()
        else installProton(ProtonExtras.OWN, automatic = false)
    }

    /** Fetches Steam's client in the background once the runtime exists, so the first Play does not wait for it. */
    fun ensureSteamClient() {
        if (activity.isFinishing || activity.isDestroyed || !idle() || SessionState.running || LinuxRuntimeInstaller.isBusy() ||
            SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED) || !LinuxRuntime.isInstalled(activity) ||
            !AutoComponents.online(activity) || AutoComponents.firstRunHeldBack(activity) || SteamClientPrefetch.running()) return
        SteamClientPrefetch.start(
            activity,
            { mb -> activity.getString(if (mb > 0) R.string.onboarding_steam_downloading_mb else R.string.onboarding_steam_downloading, mb) },
            activity.getString(R.string.onboarding_steam_failed),
        )
    }

    private val retryAutoUpdates = Runnable { ensureAutoUpdates() }

    internal fun ensureAutoUpdates(now: Long = System.currentTimeMillis()) {
        if (activity.isFinishing || activity.isDestroyed) return
        ui.removeCallbacks(retryAutoUpdates)
        if (!LinuxRuntime.isInstalled(activity)) return
        if (!idle() || protonBusyId != null || ProtonExtras.installInProgress || ProtonExtras.prefetching || Operation.prefetchActive || SessionState.running ||
            LinuxRuntimeInstaller.isBusy() || SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED) ||
            !AutoComponents.online(activity) || AutoComponents.firstRunHeldBack(activity)) {
            if (autoUpdatePending() || ProtonExtras.untidy(activity).let { it.isNotEmpty() && it != tidyLeft }) retryAutoUpdatesLater()
            return
        }
        val untidy = ProtonExtras.untidy(activity)
        val held = ProtonExtras.heldBySave(activity)
        if (held && untidy.isNotEmpty() && untidy != tidyLeft) retryAutoUpdatesLater()
        if (!held && untidy.isNotEmpty() && untidy != tidyLeft) {
            protonCancellable = false
            protonBusyId = ProtonExtras.OWN
            protonProblem = null
            Thread({
                ProtonExtras.tidy(activity)
                val left = ProtonExtras.untidy(activity)
                // a tidy a session start or a save stopped is tried again
                if (!SessionState.running && !ProtonExtras.heldBySave(activity)) tidyLeft = left
                ui.post {
                    protonBusyId = null
                    refreshProtons()
                    ensureAutoUpdates()
                }
            }, "proton-tidy").start()
            return
        }
        if (!SessionPrefs.protonAutoUpdates(activity)) return
        val attempts = autoPrefs()
        val (tool, update) = ProtonExtras.tools.firstNotNullOfOrNull { tool ->
            val update = ProtonExtras.update(activity, tool) ?: ProtonExtras.missing(activity, tool) ?: return@firstNotNullOfOrNull null
            if (isPausedFor(tool, update) || isDismissedFor(tool, update)) return@firstNotNullOfOrNull null
            val previous = attempts.getLong("${tool.id}.at", 0L)
            if (attempts.getString("${tool.id}.tag", null) != update || now - previous !in 0 until (if (ProtonExtras.partlyDownloaded(activity, tool, update)) RESUME_GAP_MS else 15L * 60 * 1000)) tool to update else null
        } ?: run {
            if (autoUpdatePending()) retryAutoUpdatesLater()
            return
        }
        attempts.edit().putString("${tool.id}.tag", update).putLong("${tool.id}.at", now).apply()
        installProton(tool.id, automatic = true)
    }

    fun yieldToLaunch(desktop: Boolean = false) {
        val id = Operation.automaticId ?: return
        if (protonBusyId != id) return
        val tool = ProtonExtras.tools.firstOrNull { it.id == id } ?: return
        val canYield = desktop ||
            ProtonExtras.installedAll(activity, tool).isNotEmpty() ||
            tool.id == ProtonExtras.OWN && ProtonExtras.ownProtonInstalled(activity)
        if (canYield && Operation.stopReason == StopReason.NONE) Operation.stopReason = StopReason.YIELD
    }

    private fun retryAutoUpdatesLater() {
        ui.removeCallbacks(retryAutoUpdates)
        ui.postDelayed(retryAutoUpdates, AUTO_UPDATE_RETRY_MS)
    }

    private fun autoUpdatePending(): Boolean {
        if (!SessionPrefs.protonAutoUpdates(activity)) return false
        return ProtonExtras.tools.any { tool ->
            val update = ProtonExtras.update(activity, tool) ?: ProtonExtras.missing(activity, tool)
            update != null && !isPausedFor(tool, update) && !isDismissedFor(tool, update)
        }
    }
}
