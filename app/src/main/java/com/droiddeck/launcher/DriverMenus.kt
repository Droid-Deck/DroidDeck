package com.droiddeck.launcher

import android.app.Activity
import android.content.Context
import java.io.File
import java.io.IOException
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Handler
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import com.droiddeck.launcher.gpu.AutoDriverTrial
import com.droiddeck.launcher.gpu.DriverBundle
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.gpu.DriverPairs
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.gpu.LinuxVulkanDriver
import com.droiddeck.launcher.gpu.LinuxVulkanDriverManager
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.gpu.TurnipReleases
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.QuestExperimental
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.ui.DriverRow
import com.droiddeck.launcher.ui.DriverSlot
import com.droiddeck.launcher.ui.GPU_MODE_AUTO
import com.droiddeck.launcher.ui.GPU_MODE_MIX
import com.droiddeck.launcher.ui.GPU_MODE_PAIR
import com.droiddeck.launcher.ui.GpuDriversState
import com.droiddeck.launcher.ui.PairRow
import com.droiddeck.launcher.wayland.CompositorHost

internal class DriverMenus(private val activity: Activity, private val ui: Handler) {
    var linuxRows by mutableStateOf<List<DriverRow>>(emptyList())
    var linuxDownloads by mutableStateOf<List<com.droiddeck.launcher.ui.DownloadRow>>(emptyList())
    var androidDownloads by mutableStateOf<List<com.droiddeck.launcher.ui.DownloadRow>>(emptyList())
    var releaseStatus by mutableStateOf("")
    var releaseChecking by mutableStateOf(false)
    var canRestoreBundled by mutableStateOf(false)
    private val releaseProgress = HashMap<String, Int>()
    @VisibleForTesting internal var releaseRefresher: () -> TurnipReleases.Check = { TurnipReleases.refresh(activity) }
    var linuxSelected by mutableStateOf("")
    var gpu: GpuInfo = GpuInfo.detect()
        private set
    var mode by mutableStateOf(SessionPrefs.GPU_DRIVERS_AUTO)
    var pairRows by mutableStateOf<List<PairRow>>(emptyList())
    var pairBusy by mutableStateOf<String?>(null)
    var pairPercent by mutableIntStateOf(-1)
    var autoStatus by mutableStateOf("")
    var activeBundle by mutableStateOf<String?>(null)
    private var lastAutoCheck = 0L
    private var sourceRefreshPending = false
    private var pairModeOpen by mutableStateOf(false)
    var restartPending by mutableStateOf(false)
        private set
    private var runtimePending by mutableStateOf(false)
    private var sessionRunning by mutableStateOf(false)
    var tpUbwcMode: String by mutableStateOf(SessionPrefs.TP_UBWC_AUTO)
        private set

    val uiMode: String get() = when (mode) {
        SessionPrefs.GPU_DRIVERS_AUTO -> GPU_MODE_AUTO
        SessionPrefs.GPU_DRIVERS_MIX -> GPU_MODE_MIX
        else -> if (pairModeOpen || pairRows.any { it.active }) GPU_MODE_PAIR else GPU_MODE_MIX
    }

    fun state() = GpuDriversState(
        gpuName = gpu.displayName(activity), gpuFamily = if (gpu.name.contains("Xclipse", ignoreCase = true)) gpu.family.label(gpu.name) else gpu.family.label(activity), soc = gpu.soc, supportText = gpu.supportText(activity, com.droiddeck.launcher.core.DeviceSupport.vkBridge(activity)),
        supported = gpu.support == GpuInfo.Support.TESTED, unsupported = gpu.support == GpuInfo.Support.UNSUPPORTED,
        auto = mode == SessionPrefs.GPU_DRIVERS_AUTO, pairs = pairRows, busy = pairBusy, percent = pairPercent,
        autoStatus = autoStatus, releaseStatus = releaseStatus.ifEmpty { activity.getString(R.string.drivers_not_checked) }, checking = releaseChecking,
        linuxRows = linuxRows, linuxSelected = linuxSelected, androidRows = androidRows, androidSelected = androidSelected,
        linuxDownloads = linuxDownloads, androidDownloads = androidDownloads, canRestoreBundled = canRestoreBundled,
        activeBundle = activeBundle, powerVr = gpu.family == GpuInfo.Family.POWERVR,
        systemPowerVr = SystemVulkanDriver.usesDefault(linuxSelected),
        mode = uiMode, display = displaySlot(), runtime = runtimeSlot(),
        canRestart = !sessionRunning,
        checkedAt = TurnipReleases.cached(activity)?.checkedAt ?: 0L,
        sourceKey = TurnipReleases.SOURCE_SCOPE,
        sourceBuiltIns = TurnipReleases.sourceBuiltIns(),
    )

    fun tpUbwcModeForDevice(): String? = tpUbwcMode.takeIf { gpu.model == 740 }

    fun tpUbwcRestartRequired(): Boolean = com.droiddeck.launcher.gpu.TpUbwcHint.restartRequired(activity)

    fun chooseTpUbwcMode(mode: String) {
        if (gpu.model != 740) return
        SessionPrefs.setTpUbwcMode(activity, mode)
        com.droiddeck.launcher.gpu.TpUbwcHint.prefetch(activity)
        tpUbwcMode = mode
    }

    private fun slotSource(chosenDefault: Boolean, defaultLabel: Int): String = activity.getString(when {
        uiMode == GPU_MODE_AUTO -> R.string.gpu_src_auto
        uiMode == GPU_MODE_PAIR && pairRows.any { it.active } -> R.string.gpu_src_pair
        activeBundle != null -> R.string.gpu_src_bundle
        chosenDefault -> defaultLabel
        else -> R.string.gpu_src_chosen
    })

    private fun displaySlot(): DriverSlot {
        val row = androidRows.firstOrNull { it.id == androidSelected }
        val live = androidRows.firstOrNull { it.id == CompositorHost.displayChoice }?.name
        return DriverSlot(
            name = row?.name ?: activity.getString(R.string.gpu_auto_by_gpu),
            source = slotSource(androidSelected == TurnipDriver.AUTO, R.string.gpu_src_by_gpu),
            pending = restartPending,
            status = when {
                restartPending -> activity.getString(R.string.gpu_display_pending, live ?: activity.getString(R.string.gpu_previous_driver))
                CompositorHost.isStarted -> activity.getString(R.string.gpu_display_live)
                else -> activity.getString(R.string.gpu_display_next)
            },
        )
    }

    private fun runtimeSlot(): DriverSlot {
        val row = linuxRows.firstOrNull { it.id == linuxSelected }
        val live = SessionState.runtimeDriver?.let { id -> linuxRows.firstOrNull { it.id == id }?.name }
        return DriverSlot(
            name = row?.name ?: activity.getString(R.string.gpu_runtime_default),
            source = slotSource(linuxSelected.isEmpty(), R.string.gpu_src_default),
            pending = runtimePending,
            status = when {
                runtimePending -> activity.getString(R.string.gpu_runtime_pending, live ?: activity.getString(R.string.gpu_previous_driver))
                sessionRunning -> activity.getString(R.string.gpu_runtime_live)
                else -> activity.getString(R.string.gpu_runtime_hint)
            },
        )
    }

    var restartBlocked: () -> Boolean = { SessionState.running }
    var onRouteChanged: () -> Unit = {}

    fun loadTpUbwcMode() {
        tpUbwcMode = SessionPrefs.tpUbwcMode(activity)
    }

    fun restartApp() {
        if (restartBlocked()) return
        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName) ?: return
        activity.startActivity(android.content.Intent.makeRestartActivityTask(launch.component)
            .putExtra(com.droiddeck.launcher.stores.download.StoreDownloadService.EXTRA_NAV, "components"))
        Runtime.getRuntime().exit(0)
    }
    var androidRows by mutableStateOf<List<DriverRow>>(emptyList())
    var androidSelected by mutableStateOf("")

    fun refreshDrivers() {
        DriverBundle.retireReplacements(activity, CompositorHost.displayChoice.takeIf { CompositorHost.isStarted })
        tpUbwcMode = SessionPrefs.tpUbwcMode(activity)
        val lm = LinuxVulkanDriverManager(activity)
        fun origin(id: String) = if (TurnipReleases.isDownloaded(activity, id)) DriverRow.DOWNLOADED else DriverRow.IMPORTED
        val bundles = DriverBundle.all(activity)
        fun bundleRow(id: String, linux: Boolean) = bundles.firstOrNull { (if (linux) it.linuxId else it.androidId) == id }?.let {
            DriverRow(id, it.label, activity.getString(if (linux) R.string.drivers_bundle_sets_display else R.string.drivers_bundle_sets_runtime), true, DriverRow.BUNDLE)
        }
        linuxRows = LinuxVulkanDriver.optionValues(activity).map { id ->
            if (id.isEmpty()) DriverRow("", activity.getString(if (gpu.family == GpuInfo.Family.POWERVR) R.string.gpu_system_powervr else R.string.gpu_runtime_default), activity.getString(R.string.drivers_runtime_builtin), false)
            else bundleRow(id, linux = true) ?: DriverRow(
                id, lm.getDriverName(id),
                listOfNotNull(
                    lm.getDriverVersion(id).takeIf { it.isNotEmpty() },
                    lm.getMinGlibc(id).takeIf { it.isNotEmpty() }?.let { "glibc $it+" },
                ).joinToString(" · "),
                true, origin(id),
            )
        }
        linuxSelected = SessionPrefs.linuxDriver(activity)
        mode = SessionPrefs.gpuDriverMode(activity)
        val td = TurnipDriver(activity)
        val auto = td.autoId()
        androidRows = buildList {
            add(DriverRow(
                TurnipDriver.AUTO, activity.getString(R.string.gpu_auto_by_gpu),
                if (auto == "system") activity.getString(R.string.drivers_system_vulkan) else activity.getString(R.string.drivers_bundled, td.displayName(auto)),
                false,
            ))
            for (id in td.visibleBundled()) add(DriverRow(id, td.displayName(id), td.driverVersion(id), true, DriverRow.BUNDLED))
            for (id in td.enumerateImported()) add(bundleRow(id, linux = false) ?: DriverRow(id, td.displayName(id), td.driverVersion(id), true, origin(id)))
        }
        canRestoreBundled = td.hiddenBundled().isNotEmpty()
        androidSelected = SessionPrefs.androidDriver(activity)
        activeBundle = DriverBundle.active(activity)?.label
        restartPending = CompositorHost.isStarted && CompositorHost.displayChoice.let { it != null && it != androidSelected }
        sessionRunning = SessionState.running
        runtimePending = sessionRunning && SessionState.runtimeDriver.let { it != null && it != linuxSelected }
        refreshReleaseRows()
        refreshPairs()
        onRouteChanged()
    }

    fun summary(): String {
        val active = pairRows.firstOrNull { it.active }?.name ?: activeBundle
            ?: if (SystemVulkanDriver.usesDefault(linuxSelected) && androidSelected == TurnipDriver.AUTO) activity.getString(R.string.gpu_system_powervr) else null
        val display = displaySlot().name
        val base = when {
            uiMode == GPU_MODE_AUTO -> activity.getString(R.string.drivers_summary, activity.getString(R.string.common_auto), active ?: display)
            uiMode == GPU_MODE_PAIR && active != null -> activity.getString(R.string.drivers_summary, activity.getString(R.string.gpu_mode_pair_short), active)
            else -> activity.getString(R.string.drivers_summary, activity.getString(R.string.gpu_mode_mix_short),
                runtimeSlot().name.let { if (it == display) it else activity.getString(R.string.gpu_summary_mix, display, it) })
        }
        return if (restartPending) activity.getString(R.string.gpu_summary_restart, base) else base
    }

    fun refreshPairs() {
        val lm = LinuxVulkanDriverManager(activity)
        val td = TurnipDriver(activity)
        val pairs = DriverPairs.from(TurnipReleases.cached(activity))
        val rows = pairs.map { p ->
            val nad = DriverPairs.isNonAdreno(p.key)
            val bundle = p.bundle?.let { if (nad) installedBundleAnyBuild(it) else installedBundle(it) }
            val displayId = if (p.bundle != null) bundle?.androidId else p.display?.let { TurnipReleases.installedId(activity, it, td::isInstalled) }
            val linuxId = if (p.bundle != null) bundle?.linuxId else p.linux?.let { TurnipReleases.installedId(activity, it, lm::isInstalled) }
            val mb = p.assets.sumOf { it.size } / 1_048_576.0
            val update = nad && bundle != null && p.bundle?.let { TurnipReleases.updateAvailable(activity, it) } == true
            val builtOn = if (nad) p.bundle?.builtOn.orEmpty() else ""
            val version = when {
                !nad -> p.version
                bundle != null -> bundle.version.ifEmpty { p.version }
                builtOn.isNotEmpty() -> activity.getString(R.string.drivers_built_on, builtOn)
                else -> p.version
            }
            PairRow(
                key = p.key, name = p.name, version = version, update = if (update) builtOn.takeIf { it.isNotEmpty() }?.let { activity.getString(R.string.drivers_built_on, it) } ?: p.version else null,
                detail = if (!p.complete) activity.getString(R.string.drivers_half_published) else activity.getString(R.string.drivers_pair_size, mb),
                recommended = false, suits = p.suits(gpu), complete = p.complete,
                installed = displayId != null && linuxId != null,
                active = displayId != null && linuxId != null && SessionPrefs.linuxDriver(activity) == linuxId &&
                    (SessionPrefs.androidDriver(activity) == displayId ||
                        // A Mali pair under Auto: the display is the phone's own driver.
                        (gpu.family.mali && DriverPairs.isNonAdreno(p.key) && SessionPrefs.androidDriver(activity) == TurnipDriver.AUTO)),
            )
        }
        val recommended = if (QuestExperimental.isSupported()) null else DriverPairs.recommendedKey(gpu, pairs)
        pairRows = rows.map { if (it.key == recommended) it.copy(recommended = true) else it }.sortedByDescending { it.recommended }
    }

    fun chooseMode(next: String) {
        pairModeOpen = next == GPU_MODE_PAIR
        setMode(auto = next == GPU_MODE_AUTO, mix = next == GPU_MODE_MIX)
    }

    fun setMode(auto: Boolean, mix: Boolean = false) {
        val returningToAuto = auto && SessionPrefs.gpuDriverMode(activity) != SessionPrefs.GPU_DRIVERS_AUTO
        mode = when {
            auto -> SessionPrefs.GPU_DRIVERS_AUTO
            mix -> SessionPrefs.GPU_DRIVERS_MIX
            else -> SessionPrefs.GPU_DRIVERS_MANUAL
        }
        SessionPrefs.setGpuDriverMode(activity, mode)
        autoStatus = ""
        if (returningToAuto) {
            AutoDriverTrial.reset(activity)
            lastAutoCheck = 0L
        }
        if (auto) ensureAuto(force = false)
    }

    fun checkOnOpen() {
        if (SessionPrefs.gpuDriverMode(activity) == SessionPrefs.GPU_DRIVERS_AUTO) ensureAuto(force = false)
        else if (!releaseChecking && releasesStale() && com.droiddeck.launcher.frontend.AutoComponents.isOnline(activity)) checkLatestTurnip()
    }

    fun sourcesChanged() {
        refreshDrivers()
        autoStatus = ""
        lastAutoCheck = 0L
        sourceRefreshPending = true
        if (!releaseChecking) checkLatestTurnip()
    }

    fun refreshSources() {
        if (mode == SessionPrefs.GPU_DRIVERS_AUTO) ensureAuto(force = true)
        else checkLatestTurnip()
    }

    private fun releasesStale(): Boolean {
        val cached = TurnipReleases.cached(activity)
        return cached == null || System.currentTimeMillis() - cached.checkedAt > RELEASE_CHECK_INTERVAL_MS ||
            cached.assets.none { it.pair.isNotEmpty() } ||
            // A list checked before this device's open non-Adreno drivers were offered has none of them.
            (!DeviceSupport.adreno() && cached.assets.none { DriverPairs.isNonAdreno(it.pair) })
    }

    /** A frozen session has the driver mapped by path, so it holds drivers in place like a running one. */
    private fun held() = SessionState.running || com.droiddeck.launcher.session.SessionSnapshots.any(activity)

    fun ensureAuto(force: Boolean) {
        mode = SessionPrefs.gpuDriverMode(activity)
        if (mode != SessionPrefs.GPU_DRIVERS_AUTO || pairBusy != null || releaseChecking) return
        if (held()) {
            if (force) autoStatus = activity.getString(R.string.drivers_auto_waits_for_session)
            return
        }
        if (gpu.family == GpuInfo.Family.POWERVR && !SystemVulkanDriver.isXclipse()) {
            // Auto owns both choices. Manual imports remain available when Manual is selected.
            SessionPrefs.ensurePowerVrAutoDrivers(activity)
            autoStatus = activity.getString(R.string.drivers_powervr_builtin)
            refreshDrivers()
            return
        }
        // A Mali pair set by an earlier build put its PanVK Android half on the display, which fails
        // on Mali gralloc. Under Auto the display is the phone's own driver (Android's loader).
        if (gpu.family.mali) {
            // Builds before 0.5.0-nad1 turned the bridge on under Auto without recording it, and
            // left it on for good (it wins over the pair). Under Auto that switch is taken as Auto's.
            if (!SessionPrefs.maliFallbackKnown(activity))
                SessionPrefs.setMaliFallbackByAuto(
                    activity,
                    MaliAutoRoute.initialOwnership(
                        SessionPrefs.vkBridge(activity), bridgeExplicit(),
                        SessionPrefs.venus(activity), venusExplicit(),
                    ),
                )
            // A lone imported PanVK Android driver set by hand stalls the display the same way
            // ("black screen with the start-up logo"), so under Auto any imported display goes.
            val display = SessionPrefs.androidDriver(activity)
            if (display != TurnipDriver.AUTO) {
                SessionPrefs.setAndroidDriver(activity, TurnipDriver.AUTO)
                Log.i(TAG, "auto: Mali display back on the phone's own driver (was $display)")
            }
        }
        AutoDriverTrial.rollbackDue(activity)?.let { trial ->
            AutoDriverTrial.rollBack(activity, trial)
            autoStatus = activity.getString(R.string.drivers_rolled_back, trial.name)
            // The drivers before the trial on a Mali are the runtime's Turnip, which finds no GPU there.
            if (gpu.family.mali && maliHasNoRoute()) useMaliFallback(trial.name)
            refreshDrivers()
            return
        }
        if (!force && System.currentTimeMillis() - lastAutoCheck < RELEASE_CHECK_INTERVAL_MS) return
        lastAutoCheck = System.currentTimeMillis()
        val displayChanged = SessionPrefs.androidDriver(activity) != QuestExperimental.defaultAndroidDriver()
        if (QuestExperimental.applyAutoDrivers(activity)) {
            autoStatus = activity.getString(
                if (displayChanged && CompositorHost.isStarted) R.string.drivers_using_quest_restart else R.string.drivers_using_quest,
            )
            refreshDrivers()
            return
        }
        if (gpu.family.mali && !DriverPairs.autoEligible(gpu) &&
            com.droiddeck.launcher.gpu.VulkanInfo.cachedOrNull() == null) {
            releaseChecking = true
            autoStatus = activity.getString(R.string.drivers_checking_latest)
            Thread({
                com.droiddeck.launcher.gpu.VulkanInfo.query()
                ui.post {
                    releaseChecking = false
                    gpu = GpuInfo.detect()
                    Log.i(TAG, "auto: Mali named by its driver: ${gpu.name} -> ${gpu.family}")
                    lastAutoCheck = 0L
                    if (sourceRefreshPending) checkLatestTurnip() else ensureAuto(force)
                }
            }, "gpu-name").start()
            return
        }
        Log.i(TAG, "auto: ${gpu.name} (${gpu.family}) eligible=${DriverPairs.autoEligible(gpu)}")
        if (gpu.family.mali && !DriverPairs.autoEligible(gpu)) {
            // No PanVK build covers this Mali (e.g. the G1 series, arch v14): the phone's own driver.
            autoStatus = useMaliFallback(null)
            refreshDrivers()
            return
        }
        if (!DriverPairs.autoEligible(gpu)) {
            autoStatus = activity.getString(R.string.drivers_none_to_set, gpu.supportText(activity, com.droiddeck.launcher.core.DeviceSupport.vkBridge(activity)).lowercase())
            return
        }
        releaseChecking = true
        autoStatus = activity.getString(R.string.drivers_checking_latest)
        Thread({
            val result = if (force || releasesStale()) runCatching { releaseRefresher() } else null
            val failure = result?.exceptionOrNull()
            val rateLimited = result?.getOrNull()?.rateLimited == true || failure?.let(GitHubArtifacts::isRateLimited) == true
            val problem = if (rateLimited) activity.getString(R.string.sources_github_rate_limited)
                else failure?.message?.takeIf { it.isNotBlank() }
            val holdBack = !force && com.droiddeck.launcher.frontend.AutoComponents.constrained(activity)
            runCatching { com.droiddeck.launcher.gpu.VulkanInfo.query() }
            ui.post {
                releaseChecking = false
                if (gpu.family == GpuInfo.Family.POWERVR) gpu = GpuInfo.detect()
                refreshReleaseRows()
                refreshPairs()
                if (sourceRefreshPending) {
                    checkLatestTurnip()
                    return@post
                }
                if (force && rateLimited) android.widget.Toast.makeText(activity, problem, android.widget.Toast.LENGTH_LONG).show()
                if (SessionPrefs.gpuDriverMode(activity) != SessionPrefs.GPU_DRIVERS_AUTO) return@post
                val cached = TurnipReleases.cached(activity)
                val pairs = DriverPairs.from(cached)
                val key = DriverPairs.recommendedKey(gpu, pairs)
                val pair = pairs.firstOrNull { it.key == key }
                val row = pairRows.firstOrNull { it.key == key }
                val repository = pair?.bundle?.repository?.takeIf { it.isNotEmpty() }
                    ?: if (gpu.family.mali || gpu.family == GpuInfo.Family.POWERVR) TurnipReleases.NON_ADRENO_REPO
                    else TurnipReleases.DD_TURNIP_REPO
                val sourceFailed = repository in (result?.getOrNull()?.failed ?: cached?.failed.orEmpty())
                val checkFailed = failure != null || sourceFailed
                val reason = problem ?: when {
                    repository == TurnipReleases.NON_ADRENO_REPO -> TurnipReleases.NON_ADRENO_LABEL
                    sourceFailed -> pair?.bundle?.source ?: repository
                    else -> activity.getString(R.string.setup_offline)
                }
                when {
                    row?.active == true -> {
                        if (MaliAutoRoute.shouldEnd(
                                SessionPrefs.maliFallbackByAuto(activity), gpu.family.mali,
                                pair?.key?.let { DriverPairs.isNonAdreno(it) } == true,
                            )) endMaliFallback()
                        autoStatus = if (checkFailed) activity.getString(R.string.drivers_up_to_date_check_failed, reason)
                            else activity.getString(R.string.upd_current_status)
                    }
                    gpu.family == GpuInfo.Family.POWERVR && (pair == null || !pair.complete) -> {
                        if (gpu.name.contains("Xclipse", ignoreCase = true) && DriverPairs.xclipseNeedsUpstream(gpu.name)) {
                            if (!SessionState.running) SessionPrefs.ensurePowerVrAutoDrivers(activity, powerVr = true, autoOwnedOnly = true)
                        } else {
                            SessionPrefs.ensurePowerVrAutoDrivers(activity)
                        }
                        autoStatus = if (checkFailed) activity.getString(R.string.upd_couldnt_check, reason)
                            else activity.getString(R.string.drivers_powervr_builtin)
                        refreshDrivers()
                    }
                    gpu.family.mali && (pair == null || !pair.complete) && checkFailed -> {
                        // The list could not be read: nothing is known to be missing, so a working route stays.
                        // With no open driver, Venus or bridge the session would run the runtime's Turnip,
                        // which finds no GPU on a Mali, so the stand-in goes on anyway.
                        autoStatus = activity.getString(R.string.upd_couldnt_check, reason)
                        if (maliHasNoRoute()) {
                            useMaliFallback(null)
                            refreshDrivers()
                        }
                    }
                    gpu.family.mali && (pair == null || !pair.complete) -> {
                        // No open driver for this Mali published yet: the phone's own driver until it is.
                        autoStatus = useMaliFallback(key?.let { DriverPairs.nonAdrenoName(it) } ?: gpu.name)
                        refreshDrivers()
                    }
                    pair == null || !pair.complete ->
                        autoStatus = if (checkFailed) activity.getString(R.string.upd_couldnt_check, reason)
                            else activity.getString(R.string.drivers_recommended_unpublished)
                    AutoDriverTrial.release(pair) in AutoDriverTrial.bad(activity) -> {
                        autoStatus = activity.getString(R.string.drivers_skipping_bad, pair.name, pair.version)
                        if (gpu.family.mali && maliHasNoRoute()) {
                            useMaliFallback(pair.name)
                            refreshDrivers()
                        }
                    }
                    held() -> autoStatus = activity.getString(R.string.drivers_auto_waits_for_session)
                    holdBack && row?.installed != true -> autoStatus = activity.getString(R.string.drivers_auto_waits_for_network, pair.name, pair.version)
                    else -> installPair(pair, auto = true)
                }
            }
        }, "gpu-driver-auto").start()
    }

    private fun bridgeExplicit(): Boolean =
        MaliAutoRoute.userChoice(SessionPrefs.vkBridgeExplicit(activity), SessionPrefs.maliFallbackByAuto(activity), MaliAutoRoute.BRIDGE)

    private fun venusExplicit(): Boolean =
        MaliAutoRoute.userChoice(SessionPrefs.venusExplicit(activity), SessionPrefs.maliFallbackByAuto(activity), MaliAutoRoute.VENUS)

    /**
     * A Mali with no open driver pair to install ([missing] names the unpublished pair, or null when
     * no PanVK build covers this GPU) runs through the phone's own driver: Mali (Venus) where this
     * apk carries it (Steam runs on it from the G57 to the G1 series), the Mali bridge otherwise.
     * Venus needs Vulkan 1.2 from the phone's driver; the bridge raises a Vulkan 1.1 driver
     * (r32p1 on the G77, G78 and G610) for gamescope itself, so there the bridge stands in.
     * The Linux driver choice is left alone (it is the bridge's fallback), and Auto
     * switches only its own choice off again once a pair is installed ([endMaliFallback]).
     */
    private fun useMaliFallback(missing: String?): String {
        val oldVulkan = com.droiddeck.launcher.session.VenusComponent.hostVulkanTooOld(activity)
        val venusByUser = venusExplicit()
        val venusAvailable = com.droiddeck.launcher.session.VenusComponent.available(activity) && oldVulkan == null
        val bridgeNoFrame = SessionPrefs.bridgeNoFrame(activity) && venusAvailable
        val venus = venusAvailable && (if (venusByUser) SessionPrefs.venus(activity) else bridgeNoFrame || MaliAutoRoute.venusStandsIn(
            true, true, SessionPrefs.venus(activity), venusByUser, gpu.name,
        ))
        if (oldVulkan != null) Log.i(TAG, "auto: Mali driver reports Vulkan $oldVulkan; Venus needs 1.2, the bridge stands in")
        val ownership = MaliAutoRoute.fallbackOwnership(
            venus,
            SessionPrefs.vkBridge(activity), bridgeExplicit(),
            SessionPrefs.venus(activity), venusByUser,
        )
        if (venus && !SessionPrefs.venus(activity)) {
            SessionPrefs.setVenus(activity, true)
            if (SessionPrefs.vkBridge(activity) && !bridgeExplicit())
                SessionPrefs.setVkBridge(activity, false)
            SessionPrefs.setMaliFallbackByAuto(activity, ownership)
        } else if (!venus) {
            val venusOff = SessionPrefs.venus(activity) && !venusByUser
            val bridgeOn = !SessionPrefs.vkBridge(activity)
            if (venusOff) SessionPrefs.clearVenus(activity)
            if (bridgeOn) SessionPrefs.setVkBridge(activity, true)
            if (venusOff || bridgeOn || ownership != MaliAutoRoute.NONE) SessionPrefs.setMaliFallbackByAuto(activity, ownership)
        } else if (ownership != MaliAutoRoute.NONE) {
            SessionPrefs.setMaliFallbackByAuto(activity, ownership)
        }
        val route = activity.getString(if (venus) R.string.drivers_route_venus else R.string.drivers_route_bridge)
        Log.i(TAG, "auto: Mali stand-in route $route (missing pair: ${missing ?: "none covers ${gpu.name}"})")
        if (oldVulkan != null) return activity.getString(R.string.drivers_mali_old_vulkan_bridge, missing ?: gpu.name, oldVulkan)
        if (bridgeNoFrame && venus) return activity.getString(R.string.drivers_mali_venus_auto)
        return if (missing == null) activity.getString(R.string.drivers_mali_no_pair_auto, route)
        else activity.getString(R.string.drivers_mali_unpublished_auto, missing, route)
    }

    /** Neither an installed open Linux driver nor Venus or the bridge: the runtime's Turnip would run. */
    private fun maliHasNoRoute(): Boolean {
        if (SessionPrefs.vkBridge(activity)) return false
        // Venus on a Vulkan 1.1 driver does not start (VenusComponent.wanted), so it is no route.
        if (SessionPrefs.venus(activity) && com.droiddeck.launcher.session.VenusComponent.hostVulkanTooOld(activity) == null) return false
        val linux = SessionPrefs.linuxDriver(activity)
        return linux.isEmpty() || !LinuxVulkanDriverManager(activity).isInstalled(linux)
    }

    /** A pair is installed for this Mali: the route Auto switched on in its place goes off again. */
    private fun endMaliFallback() {
        when (SessionPrefs.maliFallbackByAuto(activity)) {
            "venus" -> SessionPrefs.clearVenus(activity)
            "bridge" -> SessionPrefs.setVkBridge(activity, false)
            else -> return
        }
        Log.i(TAG, "auto: pair installed; ${SessionPrefs.maliFallbackByAuto(activity)} (Auto's stand-in) off")
        SessionPrefs.setMaliFallbackByAuto(activity, "")
    }

    fun selectPair(key: String) {
        if (pairBusy != null) return
        val pair = DriverPairs.from(TurnipReleases.cached(activity)).firstOrNull { it.key == key && it.complete } ?: return
        installPair(pair, auto = false)
    }

    /** A newer build of an installed open non-Adreno pair: replaced in place, still selected if it was. */
    fun updatePair(key: String) {
        if (pairBusy != null) return
        val pair = DriverPairs.from(TurnipReleases.cached(activity)).firstOrNull { it.key == key && it.complete } ?: return
        val wasActive = pairRows.firstOrNull { it.key == key }?.active == true
        installPair(pair, auto = wasActive && mode == SessionPrefs.GPU_DRIVERS_AUTO, force = true, select = wasActive)
    }

    private fun installPair(pair: DriverPairs.DriverPair, auto: Boolean, force: Boolean = false, select: Boolean = true) {
        if (!pair.complete) return
        val initialMode = SessionPrefs.gpuDriverMode(activity)
        if (auto && initialMode != SessionPrefs.GPU_DRIVERS_AUTO) return
        pairBusy = pair.key
        pairPercent = 0
        if (auto) autoStatus = activity.getString(R.string.drivers_downloading_pair, pair.name, pair.version)
        Thread({
            var downloaded = false
            val result = runCatching {
                val zips = pair.assets
                val ids = zips.mapIndexed { i, asset ->
                    (if (force) null else installedIdOf(asset))
                        ?: installAsset(asset) { pct -> ui.post { pairPercent = (i * 100 + pct) / zips.size } }.also { downloaded = true }
                }
                if (pair.bundle != null) {
                    val bundle = DriverBundle.get(activity, ids.single()) ?: throw IOException("Installed driver bundle disappeared")
                    DriverBundle.InstalledPair(bundle)
                } else DriverBundle.InstalledPair(ids[0], ids[1])
            }
            ui.post {
                pairBusy = null
                pairPercent = -1
                result.onSuccess { installed ->
                    if (!select) {
                        android.widget.Toast.makeText(activity, activity.getString(R.string.drivers_pair_updated, pair.name), android.widget.Toast.LENGTH_LONG).show()
                        return@onSuccess
                    }
                    if (SessionPrefs.gpuDriverMode(activity) != initialMode) return@onSuccess
                    if (auto && held()) {
                        lastAutoCheck = 0L
                        autoStatus = activity.getString(R.string.drivers_auto_waits_for_session)
                        return@onSuccess
                    }
                    // A Mali pair under Auto: the compositor draws on the phone's own Mali driver
                    // (dma-buf, modifiers and AHB all work there) and the guest runs the pair's
                    // PanVK. Its Android half stays installed for a manual pick.
                    // The same when the pair is picked by hand: a PanVK Android half on the display
                    // stalls Mali gralloc ("Waiting for Steam's first frame"); it stays a manual pick
                    // under "Runtime and display drivers separately".
                    val useSystemDisplay = gpu.family.mali && DriverPairs.isNonAdreno(pair.key)
                    val activation = DriverBundle.activatePair(activity, installed, useSystemDisplay, pair.takeIf { auto })
                    if (activation == null) {
                        val message = activity.getString(R.string.gpu_unavailable)
                        if (auto) {
                            lastAutoCheck = 0L
                            autoStatus = message
                        } else android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                        return@onSuccess
                    }
                    if (!auto && !force) {
                        pairModeOpen = true
                        if (mode != SessionPrefs.GPU_DRIVERS_MANUAL) setMode(auto = false)
                    }
                    // A route Auto switched on in place of a missing pair goes off now that one is
                    // here. A Mali bridge or Venus switch the user set stays: it wins for the session
                    // (DeviceSupport.vkBridge, VenusComponent.wanted) and the pair waits.
                    if (MaliAutoRoute.shouldEnd(
                            SessionPrefs.maliFallbackByAuto(activity), gpu.family.mali, DriverPairs.isNonAdreno(pair.key),
                        )) endMaliFallback()
                    val restart = activation.displayChanged && CompositorHost.isStarted
                    if (auto) {
                        val live = setOfNotNull(CompositorHost.displayChoice.takeIf { CompositorHost.isStarted })
                        if (!held()) AutoDriverTrial.prune(activity, activation.keep + live)
                        autoStatus = activity.getString(
                            if (downloaded) { if (restart) R.string.drivers_updated_to_restart else R.string.drivers_updated_to }
                            else { if (restart) R.string.drivers_switched_to_restart else R.string.drivers_switched_to },
                            pair.name, pair.version,
                        )
                    } else {
                        android.widget.Toast.makeText(activity, activity.getString(if (restart) R.string.drivers_using_restart else R.string.drivers_using, pair.name, pair.version), android.widget.Toast.LENGTH_LONG).show()
                    }
                }.onFailure { e ->
                    Log.w(TAG, "driver pair ${pair.key}", e)
                    val why = if (e is IllegalArgumentException) e.message else activity.getString(R.string.comp_download_failed, e.message)
                    if (auto) autoStatus = why ?: activity.getString(R.string.user_apps_download_failed)
                    else android.widget.Toast.makeText(activity, why, android.widget.Toast.LENGTH_LONG).show()
                }
                refreshDrivers()
            }
        }, "gpu-driver-pair").start()
    }

    private fun installedBundle(asset: TurnipReleases.Asset): DriverBundle.Bundle? =
        TurnipReleases.installedId(activity, asset) { DriverBundle.get(activity, it) != null }?.let { DriverBundle.get(activity, it) }

    private fun installedBundleAnyBuild(asset: TurnipReleases.Asset): DriverBundle.Bundle? =
        TurnipReleases.installedIdAnyBuild(activity, asset) { DriverBundle.get(activity, it) != null }?.let { DriverBundle.get(activity, it) }

    private fun installedIdOf(asset: TurnipReleases.Asset): String? = when {
        asset.bundle -> installedBundle(asset)?.id
        asset.linux -> TurnipReleases.installedId(activity, asset, LinuxVulkanDriverManager(activity)::isInstalled)
        else -> TurnipReleases.installedId(activity, asset, TurnipDriver(activity)::isInstalled)
    }

    private fun installAsset(asset: TurnipReleases.Asset, progress: (Int) -> Unit): String {
        var file: File? = null
        try {
            require(asset.sourceId.isNotEmpty()) { "Driver release has no source identity" }
            val sourceGeneration = RepositorySources.generation(
                activity, TurnipReleases.SOURCE_SCOPE, TurnipReleases.sourceBuiltIns(),
            )
            val archive = TurnipReleases.download(activity, asset, progress)
            file = archive
            return synchronized(remoteDriverInstallLock) {
                val previousBundle = asset.takeIf { it.bundle }?.let(::installedBundleAnyBuild)
                val uri = Uri.fromFile(archive)
                val id = when {
                    asset.bundle -> DriverBundle.install(activity, uri, asset).id
                    asset.linux -> LinuxVulkanDriverManager(activity).installDriver(uri, asset.name)
                    else -> TurnipDriver(activity).installFromZip(uri, asset.name)
                }
                val rollback: () -> Unit = {
                    when {
                        asset.bundle -> DriverBundle.get(activity, id)?.let { DriverBundle.remove(activity, it) }
                        asset.linux -> LinuxVulkanDriverManager(activity).removeDriver(id)
                        else -> TurnipDriver(activity).remove(id)
                    }
                }
                finishRemoteDriverInstall(
                    activity, asset.sourceId, sourceGeneration,
                    rollback = rollback,
                    record = {
                        val bundle = if (asset.bundle) DriverBundle.get(activity, id)
                            ?: throw IOException("Installed driver bundle disappeared") else null
                        TurnipReleases.recordDownload(activity, asset, id)
                        if (bundle != null) {
                            // Only the selection callback may change either half of a driver pair.
                            DriverBundle.finishRemoteReplacement(activity, bundle, previousBundle?.id, deferSelection = true)
                        }
                    },
                )
                id
            }
        } finally {
            file?.let { com.droiddeck.launcher.core.FileUtils.delete(it) }
        }
    }

    fun importDriver(uri: Uri, linux: Boolean?) {
        val name = activity.displayNameOf(uri)
        Thread({
            var bundle: DriverBundle.Bundle? = null
            val problem = try {
                when {
                    DriverBundle.isBundle(activity, uri) -> bundle = DriverBundle.install(activity, uri)
                    linux == true -> LinuxVulkanDriverManager(activity).installDriver(uri, name)
                    linux == false -> TurnipDriver(activity).installFromZip(uri, name)
                    else -> try {
                        TurnipDriver(activity).installFromZip(uri, name)
                    } catch (display: IllegalArgumentException) {
                        try {
                            LinuxVulkanDriverManager(activity).installDriver(uri, name)
                        } catch (runtime: IllegalArgumentException) {
                            throw IllegalArgumentException(activity.getString(R.string.drivers_not_a_driver))
                        }
                    }
                }
                null
            } catch (e: IllegalArgumentException) {
                e.message
            } catch (e: Exception) {
                Log.w(TAG, "driver import", e)
                activity.getString(R.string.drivers_import_failed, e.message)
            }
            ui.post {
                val done = bundle?.let { imported ->
                    useBundle(imported)?.also { DriverBundle.finishLocalReplacement(activity, imported) }
                        ?: activity.getString(R.string.gpu_unavailable)
                } ?: name?.let { activity.getString(R.string.comp_imported, it) } ?: activity.getString(R.string.drivers_imported_unnamed)
                android.widget.Toast.makeText(
                    activity, problem ?: done,
                    if (problem != null || bundle != null) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_SHORT,
                ).show()
                refreshDrivers()
            }
        }, "import-driver").start()
    }

    fun selectDriver(id: String, linux: Boolean) {
        if (!linux && id == TurnipDriver.AUTO) {
            DriverBundle.selectDisplay(activity, id)
            pairModeOpen = false
            lastAutoCheck = 0L
            setMode(auto = true)
            refreshDrivers()
            return
        }
        val bundle = DriverBundle.containing(activity, id, linux)
        val rows = if (linux) linuxRows else androidRows
        if (bundle != null || rows.any { it.id == id && it.tag == DriverRow.BUNDLE }) {
            if (bundle == null || useBundle(bundle, explicitAndroidPick = !linux) == null) {
                android.widget.Toast.makeText(activity, R.string.gpu_unavailable, android.widget.Toast.LENGTH_LONG).show()
                refreshDrivers()
                return
            }
        } else if (linux) SessionPrefs.setLinuxDriver(activity, id)
        else DriverBundle.selectDisplay(activity, id)
        pairModeOpen = false
        setMode(auto = false, mix = true)
        refreshDrivers()
    }

    private fun useBundle(bundle: DriverBundle.Bundle, explicitAndroidPick: Boolean = false): String? {
        val displayBefore = SessionPrefs.androidDriver(activity)
        if (!DriverBundle.select(activity, bundle, explicitAndroidPick)) return null
        val displayChanged = displayBefore != SessionPrefs.androidDriver(activity)
        if (mode == SessionPrefs.GPU_DRIVERS_AUTO) setMode(auto = false, mix = true)
        return activity.getString(
            if (displayChanged && CompositorHost.isStarted) R.string.drivers_using_bundle_restart else R.string.drivers_using_bundle,
            bundle.label,
        )
    }

    fun deleteDriver(id: String, linux: Boolean) {
        val bundle = DriverBundle.containing(activity, id, linux)
        if (bundle != null) {
            DriverBundle.remove(activity, bundle)
            TurnipReleases.forget(activity, bundle.id)
            android.widget.Toast.makeText(activity, activity.getString(R.string.drivers_deleted_bundle, bundle.label), android.widget.Toast.LENGTH_SHORT).show()
            refreshDrivers()
            return
        }
        if (linux) {
            LinuxVulkanDriverManager(activity).removeDriver(id)
            if (SessionPrefs.linuxDriver(activity) == id) SessionPrefs.setLinuxDriver(activity, "")
        } else {
            val td = TurnipDriver(activity)
            if (id in TurnipDriver.BUNDLED) td.hideBundled(id) else td.remove(id)
            if (SessionPrefs.androidDriver(activity) == id) SessionPrefs.setAndroidDriver(activity, TurnipDriver.AUTO)
        }
        TurnipReleases.forget(activity, id)
        android.widget.Toast.makeText(activity, activity.getString(R.string.drivers_deleted, id), android.widget.Toast.LENGTH_SHORT).show()
        refreshDrivers()
    }

    fun refreshReleaseRows() {
        val check = TurnipReleases.cached(activity)
        fun rows(linux: Boolean) = check?.assets.orEmpty()
            .filter { it.bundle || it.linux == linux }
            .filter { a -> installedIdOf(a) == null }
            .map { a ->
                val mb = activity.getString(R.string.common_size_mb, a.size / 1_048_576.0)
                com.droiddeck.launcher.ui.DownloadRow(a.id, "${a.source} ${a.tag}", "${a.label} · $mb", releaseProgress[a.id])
            }
        linuxDownloads = rows(linux = true)
        androidDownloads = rows(linux = false)
        if (!releaseChecking) releaseStatus = when (check) {
            null -> activity.getString(R.string.drivers_not_checked)
            else -> {
                val latest = check.latest.joinToString(" · ") { "${it.first} ${it.second}" }
                if (check.failed.isEmpty()) activity.getString(R.string.drivers_release_status, latest, ago(check.checkedAt))
                else activity.getString(R.string.drivers_release_status_failed, latest, check.failed.joinToString(), ago(check.checkedAt))
            }
        }
    }

    private fun ago(t: Long): String {
        val m = ((System.currentTimeMillis() - t) / 60_000).coerceAtLeast(0)
        return when {
            m < 1 -> activity.getString(R.string.upd_just_now)
            m < 60 -> activity.resources.getQuantityString(R.plurals.drivers_ago_minutes, m.toInt(), m)
            m < 48 * 60 -> activity.resources.getQuantityString(R.plurals.drivers_ago_hours, (m / 60).toInt(), m / 60)
            else -> activity.resources.getQuantityString(R.plurals.drivers_ago_days, (m / (24 * 60)).toInt(), m / (24 * 60))
        }
    }

    fun checkLatestTurnip() {
        if (releaseChecking) return
        sourceRefreshPending = false
        releaseChecking = true
        releaseStatus = activity.getString(R.string.drivers_checking_sources)
        Thread({
            val result = runCatching { releaseRefresher() }
            result.exceptionOrNull()?.let { Log.w(TAG, "latest Turnip check", it) }
            val rateLimited = result.getOrNull()?.rateLimited == true || result.exceptionOrNull()?.let(GitHubArtifacts::isRateLimited) == true
            val problem = if (rateLimited) activity.getString(R.string.sources_github_rate_limited)
                else result.exceptionOrNull()?.let { GitHubArtifacts.failureMessage(activity, it) }
            ui.post {
                releaseChecking = false
                refreshReleaseRows()
                refreshPairs()
                if (problem != null) releaseStatus = activity.getString(R.string.upd_couldnt_check, problem)
                if (rateLimited) android.widget.Toast.makeText(activity, problem, android.widget.Toast.LENGTH_LONG).show()
                if (sourceRefreshPending) checkLatestTurnip()
            }
        }, "turnip-release-check").start()
    }

    fun downloadReleaseDriver(assetId: String) {
        val asset = releaseAssetById(TurnipReleases.cached(activity)?.assets.orEmpty(), assetId) ?: return
        if (releaseProgress.containsKey(assetId)) return
        releaseProgress[assetId] = 0
        refreshReleaseRows()
        Thread({
            val problem = try {
                installAsset(asset) { pct ->
                    ui.post { releaseProgress[assetId] = pct; refreshReleaseRows() }
                }
                null
            } catch (e: IllegalArgumentException) {
                e.message
            } catch (e: Exception) {
                Log.w(TAG, "release driver download", e)
                activity.getString(R.string.comp_download_failed, e.message)
            }
            ui.post {
                releaseProgress.remove(assetId)
                val installed = activity.getString(
                    if (asset.bundle) R.string.drivers_installed_pick_either else R.string.drivers_installed_pick,
                    asset.name.removeSuffix(".zip"),
                )
                android.widget.Toast.makeText(
                    activity, problem ?: installed,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                refreshDrivers()
            }
        }, "download-turnip").start()
    }

    private companion object {
        const val TAG = "MainActivity"
        const val RELEASE_CHECK_INTERVAL_MS = 3_600_000L
    }
}

private val remoteDriverInstallLock = Any()

internal fun releaseAssetById(assets: List<TurnipReleases.Asset>, id: String): TurnipReleases.Asset? =
    assets.firstOrNull { it.id == id }

internal fun finishRemoteDriverInstall(
    context: Context,
    sourceId: String,
    sourceGeneration: Long,
    rollback: () -> Unit,
    record: () -> Unit,
) {
    try {
        RepositorySources.whileCurrent(
            context, TurnipReleases.SOURCE_SCOPE, TurnipReleases.sourceBuiltIns(), sourceId, sourceGeneration,
        ) { record() }
    } catch (error: IOException) {
        rollback()
        throw error
    }
}

internal fun Context.displayNameOf(uri: Uri): String? = if (uri.scheme == "file") uri.lastPathSegment else try {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
} catch (e: Exception) {
    null
}
