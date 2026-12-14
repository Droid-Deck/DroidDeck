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
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.session.SessionPrefs

internal var componentsCatalogReader: (
    android.content.Context, Boolean, Set<String>,
) -> ComponentsManager.Catalog = ComponentsManager::catalog

internal class SharedRefreshFeedback(
    private val show: (String) -> Unit,
) {
    private val shown = HashSet<String>()

    fun complete(message: String?) {
        if (message != null && shown.add(message)) show(message)
    }
}

internal class ComponentsMenu(private val activity: android.app.Activity, private val ui: Handler) {
    var compSnapshot by mutableStateOf<ComponentsManager.Snapshot?>(null)
    var compCatalog by mutableStateOf<List<ComponentsManager.CatalogItem>>(emptyList())
    var compCatalogAt by mutableStateOf(0L)
    var compProton by mutableStateOf<String?>(null)
    var compComp by mutableStateOf(com.droiddeck.launcher.ui.COMP_OVERVIEW_TAB)
    var compDefault by mutableStateOf<String?>(null)
    var compChecking by mutableStateOf(false)
    var compBusy by mutableStateOf<String?>(null)
    var compDownloads: Map<String, ComponentsManager.DownloadProgress>
        get() = downloads
        private set(value) { downloads = value }
    val compDownloadRevision: Long get() = downloadRevision
    var compModes by mutableStateOf<Map<String, String>>(emptyMap())
    var compAuto by mutableStateOf<Map<String, List<ComponentUpdater.Status>>>(emptyMap())
    var compAutoHeld by mutableStateOf<Set<String>>(emptySet())
    var compAutoChecking by mutableStateOf(false)
    var fexBuilds by mutableStateOf(FexBuildsState())
    var fexChecking by mutableStateOf(false)
        private set
    private var shownDefault: String? = null
    private var nextCatalogRequest = 0
    private val catalogRequestByComponent = ComponentsManager.COMPONENTS.associateWith { 0 }.toMutableMap()
    private val catalogAppliedByComponent = ComponentsManager.COMPONENTS.associateWith { 0 }.toMutableMap()
    private val catalogAtByComponent = ComponentsManager.COMPONENTS.associateWith { 0L }.toMutableMap()
    private val activeCatalogRequests = HashMap<Int, Boolean>()

    private data class FexPicker(
        val builds: FexBuildsState,
        val installedWindows: Set<String>,
        val installedPairs: Map<String, String>,
        val windowsSources: Map<String, String>,
    )

    private var pickerRequest = 0
    private var picker = FexPicker(FexBuildsState(), emptySet(), emptyMap(), emptyMap())

    private fun refreshFexPicker() {
        val request = ++pickerRequest
        val accepted = compCatalog.filter { it.comp == "fex" }
        val checkedAt = catalogAtByComponent.getValue("fex") * 1000
        Thread({
            val result = runCatching { fexBuildsState(accepted, ComponentsManager.packages(activity), checkedAt) }
                .onFailure { Log.w(TAG, "FEX picker", it) }.getOrNull() ?: return@Thread
            ui.post {
                if (request != pickerRequest) return@post
                picker = result
                fexBuilds = result.builds
            }
        }, "components-fex-picker").start()
    }

    private fun fexBuildsState(catalog: List<ComponentsManager.CatalogItem>, packages: List<ComponentsManager.Package>, checkedAt: Long): FexPicker {
        val builds = FexCatalog.cachedBuilds(activity)
        val choice = SessionPrefs.fexChoice(activity)
        val linux = ComponentUpdater.fexLinux(activity)
        val windowsLines = ComponentUpdater.status(activity, "fex")
        val official = ComponentsManager.officialSourceVisible(activity, "fex")
        val installedLinux = FexCatalog.installedLinuxTag(activity)
        val installed = packages.filter { it.comp == "fex" && !ComponentsManager.bionicFex(it.releaseName) }
        val installedIds = installed.mapTo(HashSet()) { it.file }
        val installedPairs = HashMap<String, String>()
        val available = builds.mapNotNull { build ->
            val item = ComponentsManager.fexWindowsItem(activity, build) ?: return@mapNotNull null
            if (item.localFile in installedIds && ComponentsManager.storedFexWindows(activity, item)) installedPairs[build.tag] = item.localFile
            if (official || build.tag == installedLinux && build.tag in installedPairs) build to item else null
        }
        val windowsFile = when (choice.mode) {
            FexCatalog.PAIR -> available.firstOrNull { it.first.tag == choice.pair }?.second?.localFile
            FexCatalog.MIX -> choice.windows.takeIf { it.isNotEmpty() }
            else -> null
        } ?: windowsLines.firstOrNull { it.line == "fex" }?.current.orEmpty()
        val source = activity.getString(when (choice.mode) {
            FexCatalog.AUTO -> R.string.gpu_src_auto
            FexCatalog.PAIR -> R.string.gpu_src_pair
            else -> R.string.gpu_src_chosen
        })
        val linuxTag = linux?.build?.tag ?: installedLinux.orEmpty()
        val linuxName = linuxTag.removePrefix("fex-")
        val linuxRows = builds.filter { official || it.tag == installedLinux }.map { build ->
            DriverRow(build.tag, build.tag.removePrefix("fex-"), listOf(build.fex, build.series).filter(String::isNotEmpty).joinToString(" · "), false)
        }.toMutableList()
        if (installedLinux != null && linuxRows.none { it.id == installedLinux }) {
            linuxRows.add(DriverRow(installedLinux, installedLinux.removePrefix("fex-"), "", false))
        }
        val windowsName = (available.firstOrNull { it.second.localFile == windowsFile }?.second?.file
            ?: packages.firstOrNull { it.file == windowsFile }?.releaseName
            ?: catalog.firstOrNull { it.localFile == windowsFile }?.file ?: windowsFile).removeSuffix(".wcp")
        val series = available.map { (b, item) -> DriverRow(item.localFile, item.file.removeSuffix(".wcp"), b.tag.removePrefix("fex-"), false) }
        val stored = installed.filter { series.none { s -> s.id == it.file } }
            .map { DriverRow(it.file, it.releaseName.removeSuffix(".wcp"), it.source ?: it.version, it.file != windowsFile) }
        val remote = catalog.filter { !ComponentsManager.bionicFex(it.file) }
            .map { DriverRow(it.localFile, it.file.removeSuffix(".wcp"), it.repository, false) }
        val state = FexBuildsState(
            mode = choice.mode,
            linux = DriverSlot(linuxName, source, status = linux?.build?.let { listOf(it.fex, it.series).filter(String::isNotEmpty).joinToString(" · ") }.orEmpty()),
            windows = DriverSlot(windowsName, source, status = available.firstOrNull { it.second.localFile == windowsFile }?.first?.series.orEmpty()),
            pairs = available.mapIndexed { i, (b, _) ->
                PairRow(b.tag, b.tag.removePrefix("fex-"), b.fex, b.series, recommended = i == 0, suits = true, complete = true, installed = false,
                    active = choice.mode == FexCatalog.PAIR && choice.pair == b.tag)
            },
            linuxRows = linuxRows,
            linuxSelected = linuxTag,
            windowsRows = (series + stored + remote).distinctBy { it.id },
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
        val sources = (catalog + available.map { it.second }).associate { it.localFile to it.repository }
        return FexPicker(state, installedIds, installedPairs, sources)
    }

    fun chooseFexMode(mode: String) {
        val c = SessionPrefs.fexChoice(activity)
        val shown = fexBuilds
        chooseFex(when (mode) {
            FexCatalog.PAIR -> c.copy(mode = mode, pair = shown.pairs.firstOrNull { it.key == c.pair }?.key
                ?: shown.pairs.firstOrNull { it.key == shown.linuxSelected }?.key ?: shown.pairs.firstOrNull()?.key ?: return)
            FexCatalog.MIX -> c.copy(mode = mode, linux = shown.linuxRows.firstOrNull { it.id == c.linux }?.id ?: shown.linuxSelected,
                windows = shown.windowsRows.firstOrNull { it.id == c.windows }?.id
                    ?: shown.windowsRows.firstOrNull { it.id == shown.windowsSelected }?.id.orEmpty())
            else -> c.copy(mode = FexCatalog.AUTO)
        })
    }

    fun chooseFexPair(tag: String) = chooseFex(SessionPrefs.fexChoice(activity).copy(mode = FexCatalog.PAIR, pair = tag))

    fun chooseFexLinux(tag: String) {
        if (fexBuilds.linuxRows.none { it.id == tag }) return
        if (!ComponentsManager.officialSourceVisible(activity, "fex") && FexCatalog.installedLinuxTag(activity) != tag) return
        val choice = SessionPrefs.fexChoice(activity)
        chooseFex(choice.copy(mode = FexCatalog.MIX, linux = tag,
            windows = choice.windows.takeIf { file -> fexBuilds.windowsRows.any { it.id == file } }.orEmpty()))
    }

    fun chooseFexWindows(file: String) = chooseFex(SessionPrefs.fexChoice(activity).copy(mode = FexCatalog.MIX, windows = file))

    private fun chooseFex(choice: FexCatalog.Choice) {
        if (choice.mode == FexCatalog.PAIR) {
            if (fexBuilds.pairs.none { it.key == choice.pair }) return
            val stored = picker.installedPairs[choice.pair]?.let { ComponentsManager.isStored(activity, it) } == true
            if (!ComponentsManager.officialSourceVisible(activity, "fex") &&
                (!stored || FexCatalog.installedLinuxTag(activity) != choice.pair)) return
        }
        if (choice.mode == FexCatalog.MIX && choice.windows.isNotEmpty()) {
            if (fexBuilds.windowsRows.none { it.id == choice.windows }) return
            if (choice.windows !in picker.installedWindows || !ComponentsManager.isStored(activity, choice.windows)) {
                val source = picker.windowsSources[choice.windows] ?: return
                if (ComponentsManager.sources(activity, "fex").none { it.repository == source && !it.hidden }) return
            }
        }
        pickerRequest++
        val selected = if (choice.mode == FexCatalog.MIX && !ComponentsManager.officialSourceVisible(activity, "fex")) {
            choice.copy(linux = FexCatalog.installedLinuxTag(activity).orEmpty())
        } else choice
        SessionPrefs.setFexChoice(activity, selected)
        fexBuilds = fexBuilds.copy(mode = choice.mode, pairs = fexBuilds.pairs.map { it.copy(active = choice.mode == FexCatalog.PAIR && it.key == choice.pair) })
        checkComponentUpdates(force = true)
    }

    fun refreshFexBuilds() {
        if (!fexChecking) refreshComponentCatalog(components = setOf("fex"), applyFexUpdates = true)
    }

    fun refreshComponents(snapshotFirst: Boolean = false) {
        val requested = catalogRequestByComponent.toMap()
        val applied = catalogAppliedByComponent.toMap()
        Thread({
            val defaultsAtStart = defaultChoices
            if (snapshotFirst) runCatching { ComponentsManager.snapshotAll(activity) }
            runCatching { ComponentsManager.applyQueued(activity) }
            val snap = runCatching { ComponentsManager.snapshot(activity) }.onFailure { Log.w(TAG, "components", it) }.getOrNull()
            val cat = runCatching { componentsCatalogReader(activity, false, ComponentsManager.COMPONENTS.toSet()) }.getOrNull()
            val chosen = snap?.let { s -> runCatching { ProtonDefault.selectedId(activity, s.protons.map { it.proton }) }.getOrNull() }
            runCatching { ComponentUpdater.settle(activity) }
            val modes = ComponentsManager.COMPONENTS.associateWith { SessionPrefs.componentMode(activity, it) }
            val auto = ComponentsManager.COMPONENTS.associateWith { runCatching { ComponentUpdater.status(activity, it) }.getOrDefault(emptyList()) }
            val held = if (runCatching { ComponentsManager.autoDxvkHeld(activity) }.getOrDefault(false)) setOf("dxvk") else emptySet()
            ui.post {
                compModes = modes
                compAuto = auto
                compAutoHeld = held
                compSnapshot = snap ?: ComponentsManager.Snapshot(emptyList(), emptyList())
                if (cat != null) {
                    val current = applied.keys.filterTo(LinkedHashSet()) {
                        catalogRequestByComponent[it] == requested[it] && catalogAppliedByComponent[it] == applied[it]
                    }
                    mergeCatalog(cat, current)
                }
                refreshFexPicker()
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
        SessionPrefs.setComponentMode(activity, comp, mode)
        compModes = compModes + (comp to mode)
        if (mode != ComponentUpdates.AUTO) return
        checkComponentUpdates(force = true)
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

    fun refreshComponentCatalog(
        force: Boolean = true,
        components: Set<String> = ComponentsManager.COMPONENTS.toSet(),
        applyFexUpdates: Boolean = false,
        onComplete: ((String?) -> Unit)? = null,
    ) {
        val wanted = components.filterTo(LinkedHashSet()) { component ->
            val owner = catalogRequestByComponent[component] ?: return@filterTo false
            force || activeCatalogRequests[owner] != true
        }
        if (wanted.isEmpty()) return
        val id = ++nextCatalogRequest
        wanted.forEach { catalogRequestByComponent[it] = id }
        activeCatalogRequests[id] = force
        compChecking = true
        if ("fex" in wanted) fexChecking = true
        Thread({
            val result = runCatching { componentsCatalogReader(activity, force, wanted) }
            val cat = result.getOrNull()
            ui.post {
                activeCatalogRequests.remove(id)
                compChecking = catalogRequestByComponent.values.any(activeCatalogRequests::containsKey)
                fexChecking = catalogRequestByComponent.getValue("fex") in activeCatalogRequests
                val current = wanted.filterTo(LinkedHashSet()) { catalogRequestByComponent[it] == id }
                if (cat != null && current.isNotEmpty()) {
                    mergeCatalog(cat, current)
                    if ("fex" in current) refreshFexPicker()
                    current.forEach { catalogAppliedByComponent[it] = id }
                }
                val currentFailures = cat?.failed.orEmpty().filter { failure ->
                    ':' !in failure || current.any { failure.startsWith("$it:") }
                }
                var feedback: String? = null
                if (force && current.isNotEmpty() && (cat == null || currentFailures.isNotEmpty())) {
                    val rateLimited = cat?.let {
                        it.rateLimitedComponents.any(current::contains) ||
                            (it.rateLimited && it.rateLimitedComponents.isEmpty() && currentFailures.isNotEmpty())
                    } == true || result.exceptionOrNull()?.let(GitHubArtifacts::isRateLimited) == true
                    val message = activity.getString(if (rateLimited) R.string.sources_github_rate_limited else R.string.comp_nightlies_unreachable)
                    if (onComplete == null) android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                    else feedback = message
                }
                if (applyFexUpdates && "fex" in current) checkComponentUpdates(force = true)
                onComplete?.invoke(feedback)
            }
        }, "components-catalog").start()
    }

    fun sourcesChanged(component: String) {
        if (component !in ComponentsManager.COMPONENTS) return
        compCatalog = compCatalog.filterNot { it.comp == component }
        if (component == "fex") {
            pickerRequest++
            val official = ComponentsManager.officialSourceVisible(activity, "fex")
            val installed = FexCatalog.installedLinuxTag(activity)
            fexBuilds = fexBuilds.copy(
                linuxRows = fexBuilds.linuxRows.filter { official || it.id == installed },
                linuxSelected = if (official) fexBuilds.linuxSelected else installed.orEmpty(),
                windowsRows = fexBuilds.windowsRows.filter { it.id in picker.installedWindows },
                pairs = fexBuilds.pairs.filter { it.key in picker.installedPairs && (official || installed == it.key) },
            )
        }
        refreshComponentCatalog(force = true, components = setOf(component))
        if (component == "fex") refreshComponents()
    }

    private fun mergeCatalog(catalog: ComponentsManager.Catalog, current: Set<String>) {
        if (current.isEmpty()) return
        compCatalog = (compCatalog.filterNot { it.comp in current } + catalog.items.filter { it.comp in current })
            .distinctBy { it.id }.sortedWith(ComponentsManager.CATALOG_ORDER)
        current.forEach { catalogAtByComponent[it] = catalog.fetchedAt }
        compCatalogAt = catalogAtByComponent.values.maxOrNull() ?: 0L
    }

    fun downloadComponent(item: ComponentsManager.CatalogItem) {
        if (compDownloads.containsKey(item.id)) return
        compDownloads = compDownloads + (item.id to ComponentsManager.DownloadProgress(item.file, -1))
        Thread({
            val message = runCatching {
                val pkg = ComponentsManager.download(activity, item) { percent ->
                    ui.post {
                        val active = compDownloads[item.id] ?: return@post
                        compDownloads = compDownloads + (item.id to active.copy(percent = percent))
                    }
                }
                activity.getString(R.string.comp_stored, pkg.version)
            }.getOrElse { e -> activity.getString(R.string.comp_download_failed, e.message ?: e.javaClass.simpleName) }
            ui.post {
                compDownloads = compDownloads - item.id
                downloadRevision++
                android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
                refreshComponents()
            }
        }, "components-download").start()
    }

    private companion object {
        const val TAG = "ComponentsMenu"
        var downloads by mutableStateOf<Map<String, ComponentsManager.DownloadProgress>>(emptyMap())
        var downloadRevision by mutableStateOf(0L)
    }
}
