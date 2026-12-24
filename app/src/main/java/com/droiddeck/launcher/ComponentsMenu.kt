package com.droiddeck.launcher

import android.os.Handler
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.session.ComponentUpdater
import com.droiddeck.launcher.session.ComponentUpdates
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.FexCatalog
import com.droiddeck.launcher.ui.DriverRow
import com.droiddeck.launcher.ui.DriverSlot
import com.droiddeck.launcher.ui.FexBuildsState
import com.droiddeck.launcher.ui.PairRow
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SessionPrefs

internal class ComponentsMenu(private val activity: android.app.Activity, private val ui: Handler) {
    var compSnapshot by mutableStateOf<ComponentsManager.Snapshot?>(null)
    var compCatalog by mutableStateOf<List<ComponentsManager.CatalogItem>>(emptyList())
    var compCatalogAt by mutableStateOf(0L)
    var compProton by mutableStateOf<String?>(null)
    var compComp by mutableStateOf(com.droiddeck.launcher.ui.COMP_OVERVIEW_TAB)
    var compDefault by mutableStateOf<String?>(null)
    var compChecking by mutableStateOf(false)
    var compBusy by LauncherJobs::compBusy
    var compDownloads: Map<String, Int>
        get() = downloads
        private set(value) { downloads = value }
    val compDownloadRevision: Long get() = downloadRevision
    var compModes by mutableStateOf<Map<String, String>>(emptyMap())
    var compAuto by mutableStateOf<Map<String, List<ComponentUpdater.Status>>>(emptyMap())
    var compAutoHeld by mutableStateOf<Set<String>>(emptySet())
    var compAutoChecking by mutableStateOf(false)
    var fexBuilds by mutableStateOf(FexBuildsState())
    var fexChecking by mutableStateOf(false)
    private var shownDefault: String? = null

    private fun fexBuildsState(catalog: List<ComponentsManager.CatalogItem>, packages: List<ComponentsManager.Package>, checkedAt: Long): FexBuildsState {
        val builds = FexCatalog.cachedBuilds(activity)
        val choice = SessionPrefs.fexChoice(activity)
        val linux = ComponentUpdater.fexLinux(activity)
        val windowsLines = ComponentUpdater.status(activity, "fex")
        val windowsFile = (if (choice.mode == FexCatalog.AUTO) null else FexCatalog.windows(builds, choice, emptySet()))
            ?: windowsLines.firstOrNull { it.line == "fex" }?.current.orEmpty()
        val source = activity.getString(when (choice.mode) {
            FexCatalog.AUTO -> R.string.gpu_src_auto
            FexCatalog.PAIR -> R.string.gpu_src_pair
            else -> R.string.gpu_src_chosen
        })
        val linuxName = linux?.build?.tag?.removePrefix("fex-").orEmpty()
        val windowsName = windowsFile.removeSuffix(".wcp")
        val series = builds.mapNotNull { b -> b.windows?.let { DriverRow(it.file, it.file.removeSuffix(".wcp"), b.tag.removePrefix("fex-"), false) } }
        val stored = packages.filter { it.comp == "fex" && !ComponentsManager.bionicFex(it.file) && series.none { s -> s.id == it.file } }
            .map { DriverRow(it.file, it.file.removeSuffix(".wcp"), it.version, it.file != windowsFile) }
        val nightlies = catalog.filter { it.comp == "fex" && it.release == ComponentsManager.DD_NIGHTLY && !ComponentsManager.bionicFex(it.file) }
            .filter { n -> series.none { it.id == n.file } && stored.none { it.id == n.file } }.map { DriverRow(it.file, it.file.removeSuffix(".wcp"), "", false) }
        return FexBuildsState(
            mode = choice.mode,
            linux = DriverSlot(linuxName, source, status = linux?.build?.let { listOf(it.fex, it.series).filter(String::isNotEmpty).joinToString(" · ") }.orEmpty()),
            windows = DriverSlot(windowsName, source, status = FexCatalog.seriesOf(builds, windowsFile)?.series.orEmpty()),
            pairs = builds.filter { it.windows != null }.mapIndexed { i, b ->
                PairRow(b.tag, b.tag.removePrefix("fex-"), b.fex, b.series, recommended = i == 0, suits = true, complete = true, installed = false,
                    active = choice.mode == FexCatalog.PAIR && choice.pair == b.tag)
            },
            linuxRows = builds.map { b -> DriverRow(b.tag, b.tag.removePrefix("fex-"), listOf(b.fex, b.series).filter(String::isNotEmpty).joinToString(" · "), false) },
            linuxSelected = linux?.build?.tag.orEmpty(),
            windowsRows = series + stored + nightlies,
            windowsSelected = windowsFile,
            auto = listOfNotNull(ComponentUpdater.fexLinuxStatus(activity)) + windowsLines,
            status = if (builds.isEmpty()) activity.getString(R.string.fex_none_listed) else "",
            checkedAt = checkedAt,
            summary = when (choice.mode) {
                FexCatalog.AUTO -> if (linuxName.isEmpty()) activity.getString(R.string.common_auto) else activity.getString(R.string.drivers_summary, activity.getString(R.string.common_auto), linuxName)
                FexCatalog.PAIR -> linuxName
                else -> activity.getString(R.string.gpu_summary_mix, linuxName, windowsName)
            },
        )
    }

    fun chooseFexMode(mode: String) {
        val c = SessionPrefs.fexChoice(activity)
        val shown = fexBuilds
        chooseFex(when (mode) {
            FexCatalog.PAIR -> c.copy(mode = mode, pair = c.pair.ifEmpty { shown.pairs.firstOrNull { it.key == shown.linuxSelected }?.key ?: shown.pairs.firstOrNull()?.key.orEmpty() })
            FexCatalog.MIX -> c.copy(mode = mode, linux = c.linux.ifEmpty { shown.linuxSelected }, windows = c.windows.ifEmpty { shown.windowsSelected })
            else -> c.copy(mode = FexCatalog.AUTO)
        })
    }

    fun chooseFexPair(tag: String) = chooseFex(SessionPrefs.fexChoice(activity).copy(mode = FexCatalog.PAIR, pair = tag))

    fun chooseFexLinux(tag: String) = chooseFex(SessionPrefs.fexChoice(activity).copy(mode = FexCatalog.MIX, linux = tag))

    fun chooseFexWindows(file: String) = chooseFex(SessionPrefs.fexChoice(activity).copy(mode = FexCatalog.MIX, windows = file))

    private fun chooseFex(choice: FexCatalog.Choice) {
        val returningToAuto = choice.mode == FexCatalog.AUTO && SessionPrefs.fexChoice(activity).mode != FexCatalog.AUTO
        SessionPrefs.setFexChoice(activity, choice)
        fexBuilds = fexBuilds.copy(mode = choice.mode, pairs = fexBuilds.pairs.map { it.copy(active = choice.mode == FexCatalog.PAIR && it.key == choice.pair) })
        checkAfterChoice("fex", returningToAuto)
    }

    fun refreshFexBuilds() {
        if (fexChecking) return
        fexChecking = true
        Thread({
            runCatching { FexCatalog.refresh(activity, force = true) }.onFailure { Log.w(TAG, "fex builds", it) }
            val cat = runCatching { ComponentsManager.catalog(activity, true) }.getOrNull()
            ui.post {
                fexChecking = false
                if (cat != null && cat.items.isNotEmpty()) { compCatalog = cat.items; compCatalogAt = cat.fetchedAt }
                checkComponentUpdates(force = true)
            }
        }, "fex-builds").start()
    }

    fun refreshComponents(snapshotFirst: Boolean = false) {
        Thread({
            val defaultsAtStart = defaultChoices
            if (snapshotFirst) runCatching { ComponentsManager.snapshotAll(activity) }
            runCatching { ComponentsManager.applyQueued(activity) }
            val snap = runCatching { ComponentsManager.snapshot(activity) }.onFailure { Log.w(TAG, "components", it) }.getOrNull()
            val cat = runCatching { ComponentsManager.catalog(activity, false) }.getOrNull()
            val chosen = snap?.let { s -> runCatching { ProtonDefault.selectedId(activity, s.protons.map { it.proton }) }.getOrNull() }
            runCatching { ComponentUpdater.settle(activity) }
            val modes = ComponentsManager.COMPONENTS.associateWith { SessionPrefs.componentMode(activity, it) }
            val auto = ComponentsManager.COMPONENTS.associateWith { runCatching { ComponentUpdater.status(activity, it) }.getOrDefault(emptyList()) }
            val held = if (runCatching { ComponentsManager.autoDxvkHeld(activity) }.getOrDefault(false)) setOf("dxvk") else emptySet()
            val fex = runCatching { fexBuildsState(cat?.items.orEmpty(), snap?.packages.orEmpty(), (cat?.fetchedAt ?: 0L) * 1000) }.onFailure { Log.w(TAG, "fex builds", it) }.getOrNull()
            ui.post {
                if (fex != null) fexBuilds = fex
                compModes = modes
                compAuto = auto
                compAutoHeld = held
                compSnapshot = snap ?: ComponentsManager.Snapshot(emptyList(), emptyList())
                if (cat != null && cat.fetchedAt > 0) { compCatalog = cat.items; compCatalogAt = cat.fetchedAt }
                // A Make default started after this read began reconciles the badge itself when it completes.
                if (defaultChoices == defaultsAtStart) compDefault = chosen
                if (chosen != null && chosen != shownDefault) {
                    shownDefault = chosen
                    compProton = chosen
                } else if (compProton == null || snap?.protons?.none { it.proton.id == compProton } == true) {
                    compProton = chosen ?: snap?.protons?.firstOrNull()?.proton?.id
                }
            }
        }, "components").start()
    }

    fun chooseComponentMode(comp: String, mode: String) {
        val returningToAuto = mode == ComponentUpdates.AUTO && SessionPrefs.componentMode(activity, comp) != ComponentUpdates.AUTO
        if (returningToAuto) SessionPrefs.startAutoTakeOver(activity, comp) else SessionPrefs.setComponentMode(activity, comp, mode)
        compModes = compModes + (comp to mode)
        if (mode == ComponentUpdates.AUTO) return checkAfterChoice(comp, returningToAuto)
        Thread({
            runCatching { ComponentUpdater.returnPicks(activity, comp) }.onFailure { Log.w(TAG, "component picks", it) }
            ui.post { refreshComponents() }
        }, "component-picks").start()
    }

    private fun checkAfterChoice(comp: String, returningToAuto: Boolean) {
        if (!returningToAuto) return checkComponentUpdates(force = true)
        Thread({
            runCatching { ComponentUpdater.retry(activity, comp) }.onFailure { Log.w(TAG, "component retry", it) }
            ui.post {
                compModes = compModes + (comp to SessionPrefs.componentMode(activity, comp))
                checkComponentUpdates(force = true)
            }
        }, "component-retry").start()
    }

    private var checkAgain: Boolean? = null

    fun checkComponentUpdates(force: Boolean) {
        if (compAutoChecking) {
            checkAgain = force || checkAgain == true
            return
        }
        compAutoChecking = true
        Thread({
            val notes = runCatching { ComponentUpdater.ensure(activity, force) }.onFailure { Log.w(TAG, "component updates", it) }.getOrDefault(emptyList())
            ui.post {
                compAutoChecking = false
                checkAgain?.let { again ->
                    checkAgain = null
                    checkComponentUpdates(again)
                }
                if (notes.isNotEmpty()) Log.i(TAG, notes.joinToString("; "))
                refreshComponents()
            }
        }, "component-updates").start()
    }

    private var defaultChoices = 0

    fun chooseProton(id: String) {
        val snapshot = compSnapshot ?: return
        val proton = snapshot.protons.firstOrNull { it.proton.id == id }?.proton ?: return
        val choice = ++defaultChoices
        compProton = id
        compDefault = id
        Thread({
            val outcome = runCatching { ProtonDefault.request(activity, proton) }
            val selected = runCatching { ProtonDefault.selectedId(activity, snapshot.protons.map { it.proton }) }.getOrNull()
            val message = outcome.map {
                when (it) {
                    ProtonDefault.Outcome.LIVE -> activity.getString(R.string.comp_default_live, proton.name)
                    ProtonDefault.Outcome.NEXT_START -> activity.getString(R.string.comp_default_next, proton.name)
                    ProtonDefault.Outcome.NOT_RUNNABLE -> activity.getString(R.string.comp_default_not_runnable, proton.name)
                }
            }.getOrElse { e -> activity.getString(R.string.comp_default_failed, e.message ?: e.javaClass.simpleName) }
            ui.post {
                // Only the latest choice settles the badge, from what is on disk, so an overlapping or rejected one can't leave a stale default.
                if (choice == defaultChoices) compDefault = selected
                android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }, "components-default").start()
    }

    fun componentAction(label: String, work: () -> String) {
        if (compBusy != null) return
        compBusy = label
        Thread({
            val message = runCatching(work).getOrElse { e -> activity.getString(R.string.main_action_failed, label, e.message ?: e.javaClass.simpleName) }
            ui.post {
                compBusy = null
                android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                refreshComponents()
            }
        }, "components-action").start()
    }

    fun refreshComponentCatalog(force: Boolean = true) {
        if (compChecking) return
        compChecking = true
        Thread({
            val cat = runCatching { ComponentsManager.catalog(activity, force) }.getOrNull()
            ui.post {
                compChecking = false
                if (cat != null && cat.items.isNotEmpty()) { compCatalog = cat.items; compCatalogAt = cat.fetchedAt }
                else if (force) android.widget.Toast.makeText(activity, activity.getString(R.string.comp_nightlies_unreachable), android.widget.Toast.LENGTH_LONG).show()
            }
        }, "components-catalog").start()
    }

    fun downloadComponent(item: ComponentsManager.CatalogItem) {
        if (compDownloads.containsKey(item.file)) return
        compDownloads = compDownloads + (item.file to -1)
        Thread({
            val message = runCatching {
                val pkg = ComponentsManager.download(activity, item) { pc -> ui.post { if (compDownloads.containsKey(item.file)) compDownloads = compDownloads + (item.file to pc) } }
                activity.getString(R.string.comp_stored, pkg.version)
            }.getOrElse { e -> activity.getString(R.string.comp_download_failed, e.message ?: e.javaClass.simpleName) }
            ui.post {
                compDownloads = compDownloads - item.file
                downloadRevision++
                android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
                refreshComponents()
            }
        }, "components-download").start()
    }

    private companion object {
        const val TAG = "ComponentsMenu"
        var downloads by mutableStateOf<Map<String, Int>>(emptyMap())
        var downloadRevision by mutableStateOf(0L)
    }
}
