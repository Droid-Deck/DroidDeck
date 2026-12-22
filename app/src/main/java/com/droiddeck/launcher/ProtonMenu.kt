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
import com.droiddeck.launcher.session.SteamClientPrefetch
import com.droiddeck.launcher.ui.ProtonRow
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.artifact.GitHubArtifacts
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
    private object Operation {
        val rows = mutableStateOf<List<ProtonRow>>(emptyList())
        val stage = mutableStateOf<String?>(null)
        val percent = mutableIntStateOf(-1)
        val problem = mutableStateOf<String?>(null)
        val inFlightChecks = java.util.concurrent.atomic.AtomicInteger(0)
        val checkRequest = java.util.concurrent.atomic.AtomicInteger(0)
        val experimental = mutableStateOf<List<String>>(emptyList())
        val experimentalReleases = mutableStateOf<List<ExperimentalProtons.Release>>(emptyList())
        var fetchedSource: RepositorySources.Source? = null
        var fetchedReleases = emptyList<ExperimentalProtons.Release>()
        @Volatile var yielding = false
        var automaticTool: ProtonExtras.Tool? = null
    }
    var protonRows by Operation.rows
    var protonBusyId by LauncherJobs::protonBusyId
    var protonStage by Operation.stage
    var protonPercent by Operation.percent
    var protonProblem by Operation.problem
    private val inFlightChecks = Operation.inFlightChecks
    @get:VisibleForTesting internal val checkingForUpdates: Boolean get() = inFlightChecks.get() > 0
    private val checkRequest = Operation.checkRequest
    var experimentalDirs by Operation.experimental
    var experimentalReleases by Operation.experimentalReleases
    companion object {
        const val EXPERIMENTAL = "experimental"
        @VisibleForTesting internal const val AUTO_UPDATE_RETRY_MS = 60_000L
        private val REMEMBERED = setOf(ProtonExtras.OWN, ProtonExtras.ANTICHEAT)
        // The older builds the last tidy could not remove (a step that carries their settings over failed): it is
        // not tried again for the same builds, and they do not hold back the updates.
        @VisibleForTesting @Volatile internal var tidyLeft: Set<String> = emptySet()
    }
    @VisibleForTesting internal var latestCheck: (Boolean) -> Boolean = { force -> ProtonExtras.checkLatest(activity, force) }
    @VisibleForTesting internal var experimentalRefresh: (() -> Boolean) -> List<ExperimentalProtons.Release>? = { current ->
        ExperimentalProtons.refresh(activity, current) { ui.post { onRemoved() } }
    }
    @VisibleForTesting internal var installer: (ProtonExtras.Tool, java.util.function.BooleanSupplier, (String, Int) -> Unit) -> String? =
        { tool, cancelled, progress -> ProtonExtras.install(activity, tool, cancelled, onProgress = progress) }

    fun installProton(id: String, automatic: Boolean = false, retryDirectory: String? = null) {
        if (protonBusyId != null || ProtonExtras.installInProgress || SessionState.running) return
        if (automatic && retryDirectory != null) return
        val tools = if (retryDirectory == null) ProtonExtras.availableTools(activity) else ProtonExtras.displayTools(activity)
        val tool = tools.firstOrNull { it.id == id } ?: return
        if (!automatic && retryDirectory == null) ProtonExtras.unqueue(activity, tool)
        Operation.yielding = false
        Operation.automaticTool = if (automatic) tool else null
        protonBusyId = id
        protonProblem = null
        protonStage = activity.getString(R.string.store_starting)
        protonPercent = -1
        Thread({
            val problem = runCatching {
                fun progress(label: String, value: Int) {
                    if (tool.id == ProtonExtras.OWN) Onboarding.report(Onboarding.Step.PROTON, label, value)
                    ui.post { protonStage = label; protonPercent = value }
                }
                if (retryDirectory == null) installer(tool, { Operation.yielding }, ::progress)
                else ProtonExtras.install(activity, tool, retryDirectory = retryDirectory, onProgress = ::progress)
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            val yielded = automatic && Operation.yielding && problem == activity.getString(R.string.pextra_interrupted)
            if (problem == null && !automatic && tool.id in REMEMBERED) ProtonExtras.setDeclined(activity, false, tool.id)
            if (tool.id == ProtonExtras.OWN) {
                if (problem == null || yielded) Onboarding.finish(Onboarding.Step.PROTON) else Onboarding.fail(Onboarding.Step.PROTON, problem)
                Onboarding.recheck(activity)
            } else if (tool.id == ProtonExtras.BIONIC && problem == null && ProtonExtras.ownProtonInstalled(activity)) {
                Onboarding.finish(Onboarding.Step.PROTON)
                Onboarding.recheck(activity)
            }
            if (yielded) activity.getSharedPreferences("proton-auto-updates", android.content.Context.MODE_PRIVATE).edit()
                .remove("${tool.id}.tag").remove("${tool.id}.at").apply()
            ui.post {
                protonProblem = problem.takeUnless { yielded }
                Operation.automaticTool = null
                protonBusyId = null
                protonStage = null
                protonPercent = -1
                refreshProtons()
                if (problem != null) {
                    if (automatic) Log.w("ProtonMenu", "auto-update ${tool.id}: $problem")
                    else android.widget.Toast.makeText(activity, problem, android.widget.Toast.LENGTH_LONG).show()
                }
                if (problem == null) onInstalled()
                if (automatic) ensureAutoUpdates()
            }
        }, "install-proton-$id").start()
    }

    fun cancelInstall(id: String, directory: String) {
        if (protonBusyId != null || ProtonExtras.installInProgress || SessionState.running) return
        val tool = ProtonExtras.displayTools(activity).firstOrNull { it.id == id } ?: return
        protonBusyId = id
        protonProblem = null
        protonStage = activity.getString(R.string.main_removing_named, tool.name)
        protonPercent = -1
        Thread({
            val cancelled = runCatching { ProtonExtras.cancelPending(activity, tool, directory) }
                .onFailure { Log.w("ProtonMenu", "cancel pending install $id", it) }.getOrDefault(false)
            ui.post {
                protonBusyId = null
                protonStage = null
                if (!cancelled) {
                    protonProblem = activity.getString(R.string.proton_cancel_install_failed)
                    android.widget.Toast.makeText(activity, R.string.proton_cancel_install_failed, android.widget.Toast.LENGTH_LONG).show()
                }
                refreshProtons()
                if (cancelled && id == ProtonExtras.OWN) Onboarding.recheck(activity)
            }
        }, "cancel-proton-$id").start()
    }

    fun removeProton(id: String, dir: String? = null, older: Boolean = false) {
        val tool = ProtonExtras.displayTools(activity).firstOrNull { it.id == id } ?: return
        if (protonBusyId != null || SessionState.running) return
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
                if (removed) onRemoved()
                else android.widget.Toast.makeText(activity, activity.getString(R.string.xproton_remove_failed, dir), android.widget.Toast.LENGTH_LONG).show()
            }
        }, "remove-proton-experimental").start()
    }

    private fun visibleExperimentalSource() = ProtonExtras.sources(activity).firstOrNull {
        it.id == ProtonExtras.ownSourceId && !it.hidden
    }

    private fun refreshExperimental() {
        val installed = ExperimentalProtons.installed(activity)
        experimentalDirs = installed.map { it.dir }
        if (Operation.fetchedSource != visibleExperimentalSource()) {
            Operation.fetchedReleases = emptyList()
            Operation.fetchedSource = null
        }
        experimentalReleases = ExperimentalProtons.available(Operation.fetchedReleases, installed)
    }

    fun refreshProtons() {
        refreshExperimental()
        val available = ProtonExtras.availableTools(activity).map { it.id }.toSet()
        protonRows = ProtonExtras.displayTools(activity).mapNotNull {
            val all = ProtonExtras.installedAll(activity, it)
            val retry = ProtonExtras.pendingPlacement(activity, it)?.directory
            // Receipts from removed sources still identify installed builds, but cannot authorize a retry.
            if (it.id !in available && all.isEmpty() && retry == null) return@mapNotNull null
            ProtonRow(it.id, if (it.label != 0) activity.getString(it.label) else it.name, all.lastOrNull(), ProtonExtras.queued(activity, it), all,
                if (retry == null && it.id in available) ProtonExtras.update(activity, it) else null, retry)
        }
    }

    fun checkUpdates(force: Boolean = false, onComplete: ((String?) -> Unit)? = null) {
        if (!force && inFlightChecks.get() > 0) return
        val id = checkRequest.incrementAndGet()
        inFlightChecks.incrementAndGet()
        Thread({
            val result = runCatching { latestCheck(force) }
            val experimentalResult = runCatching { experimentalRefresh { id == checkRequest.get() } }
            val experimental = experimentalResult.getOrNull()
            val fetchedSource = experimental?.let { it.firstOrNull()?.source ?: visibleExperimentalSource() }
            val posted = ui.post {
                inFlightChecks.decrementAndGet()
                if (id != checkRequest.get()) {
                    onComplete?.invoke(null)
                    return@post
                }
                if (experimental != null) {
                    Operation.fetchedSource = fetchedSource
                    Operation.fetchedReleases = if (fetchedSource != null) experimental else emptyList()
                }
                if (result.getOrDefault(false) || result.isFailure) refreshProtons() else refreshExperimental()
                val feedback = if (force) {
                    val errors = listOfNotNull(result.exceptionOrNull(), experimentalResult.exceptionOrNull())
                    (errors.firstOrNull(GitHubArtifacts::isRateLimited) ?: errors.firstOrNull())
                        ?.let { GitHubArtifacts.failureMessage(activity, it) }
                } else null
                if (feedback != null && onComplete == null) {
                    android.widget.Toast.makeText(activity, feedback, android.widget.Toast.LENGTH_LONG).show()
                }
                onComplete?.invoke(feedback)
                ensureAutoUpdates()
                ensureSteamClient()
            }
            if (!posted) inFlightChecks.decrementAndGet()
        }, "proton-updates").start()
    }

    fun sourcesChanged() {
        checkRequest.incrementAndGet()
        refreshProtons()
        checkUpdates(force = true)
    }

    /** Downloads the DroidDeck Proton archive while the runtime installs; the install step later finds it whole. */
    fun prefetchOwn() {
        val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }
        if (ProtonExtras.declined(activity) || ProtonExtras.installedAll(activity, tool).isNotEmpty() ||
            ProtonExtras.installInProgress || !AutoComponents.online(activity) || AutoComponents.firstRunHeldBack(activity)) return
        Thread({
            val problem = runCatching {
                ProtonExtras.prefetch(activity, tool) { label, value -> Onboarding.report(Onboarding.Step.PROTON, label, value) }
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            if (problem == null) Onboarding.finish(Onboarding.Step.PROTON) else Onboarding.fail(Onboarding.Step.PROTON, problem)
            Onboarding.recheck(activity)
            ui.post { ensureAutoUpdates() }
        }, "proton-prefetch").start()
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
        if (!idle() || protonBusyId != null || ProtonExtras.installInProgress || ProtonExtras.prefetching || SessionState.running ||
            LinuxRuntimeInstaller.isBusy() || SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED) ||
            !AutoComponents.online(activity) || AutoComponents.firstRunHeldBack(activity)) {
            if (autoUpdatePending() || ProtonExtras.untidy(activity).let { it.isNotEmpty() && it != tidyLeft }) retryAutoUpdatesLater()
            return
        }
        val untidy = ProtonExtras.untidy(activity)
        val held = ProtonExtras.heldBySave(activity)
        if (held && untidy.isNotEmpty() && untidy != tidyLeft) retryAutoUpdatesLater()
        if (!held && untidy.isNotEmpty() && untidy != tidyLeft) {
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
        val attempts = activity.getSharedPreferences("proton-auto-updates", android.content.Context.MODE_PRIVATE)
        val (tool, update) = ProtonExtras.availableTools(activity).firstNotNullOfOrNull { tool ->
            val update = ProtonExtras.automaticOffer(activity, tool) ?: return@firstNotNullOfOrNull null
            val previous = attempts.getLong("${tool.id}.at", 0L)
            if (attempts.getString("${tool.id}.tag", null) != update || now - previous !in 0 until 15L * 60 * 1000) tool to update else null
        } ?: run {
            if (autoUpdatePending()) retryAutoUpdatesLater()
            return
        }
        attempts.edit().putString("${tool.id}.tag", update).putLong("${tool.id}.at", now).apply()
        installProton(tool.id, automatic = true)
    }

    fun yieldToLaunch(desktop: Boolean = false) {
        val tool = Operation.automaticTool ?: return
        if (protonBusyId != tool.id) return
        val canYield = desktop ||
            ProtonExtras.installedAll(activity, tool).isNotEmpty() ||
            tool.id == ProtonExtras.OWN && ProtonExtras.ownProtonInstalled(activity)
        if (canYield) Operation.yielding = true
    }

    private fun retryAutoUpdatesLater() {
        ui.removeCallbacks(retryAutoUpdates)
        ui.postDelayed(retryAutoUpdates, AUTO_UPDATE_RETRY_MS)
    }

    private fun autoUpdatePending(): Boolean =
        ProtonExtras.availableTools(activity).any { ProtonExtras.automaticOffer(activity, it) != null }
}
