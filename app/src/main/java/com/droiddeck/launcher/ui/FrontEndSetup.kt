package com.droiddeck.launcher.ui

import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PriorityHigh
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VideogameAsset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import com.droiddeck.launcher.core.AppLanguage
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.PhantomProcessLimit
import com.droiddeck.launcher.core.PhantomProcessStatus
import com.droiddeck.launcher.session.FullscreenMode
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.download.StoreDownloadTier
import com.droiddeck.launcher.R


private val PERFORMANCE_BENCHMARK_METRICS = listOf(
    "fps" to R.string.setup_performance_benchmark_metric_fps,
    "cpu" to R.string.setup_performance_benchmark_metric_cpu,
    "gpu" to R.string.setup_performance_benchmark_metric_gpu,
    "memory" to R.string.setup_performance_benchmark_metric_memory,
    "battery" to R.string.setup_performance_benchmark_metric_battery,
    "thermal" to R.string.setup_performance_benchmark_metric_thermal,
    "display" to R.string.setup_performance_benchmark_metric_display,
    "framegen" to R.string.setup_performance_benchmark_metric_framegen,
)

internal enum class CheckState { OK, WARN, BUSY }

private val OVERVIEW_TAB = SettingsSection.OVERVIEW.ordinal
private val PERFORMANCE_TAB = SettingsSection.PERFORMANCE.ordinal
private val CONTROLLER_TAB = SettingsSection.CONTROLLER.ordinal
private val GLASSES_TAB = SettingsSection.GLASSES.ordinal
private val LAUNCHER_TAB = SettingsSection.LAUNCHER.ordinal
private val DEVELOPER_TAB = SettingsSection.DEVELOPER.ordinal

internal object SetupTabs {
    var openLauncher = false
    var focusTabs = false
    var openOverview = false
    var openSection by mutableStateOf<SettingsSection?>(null)
}

@Composable
internal fun CheckRow(state: CheckState, title: String, detail: String?, divider: Boolean = true, detailLines: Int = 2, action: (@Composable () -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val tint = when (state) {
        CheckState.OK -> pal.good
        CheckState.WARN -> AttentionAmber
        CheckState.BUSY -> pal.signal
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxWidth()
            .background(if (state == CheckState.WARN) AttentionAmber.copy(alpha = 0.07f) else Color.Transparent)
            .heightIn(min = 60.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(28.dp).clip(CircleShape).background(tint.copy(alpha = 0.16f))) {
            Icon(
                when (state) {
                    CheckState.OK -> Icons.Filled.Check
                    CheckState.WARN -> Icons.Filled.PriorityHigh
                    CheckState.BUSY -> Icons.Filled.Refresh
                },
                contentDescription = when (state) {
                    CheckState.OK -> stringResource(R.string.setup_check_done)
                    CheckState.WARN -> stringResource(R.string.setup_check_warn)
                    CheckState.BUSY -> stringResource(R.string.setup_check_busy)                },
                tint = tint, modifier = Modifier.size(16.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
            if (detail != null) Text(detail, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = detailLines, overflow = TextOverflow.Ellipsis)
        }
        if (action != null) action()
    }
    if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
internal fun SetupPanel(
    s: FrontEndState,
    a: FrontEndActions,
    onOpenDeveloperOptions: () -> Unit,
    onRequestWirelessAdb: (Boolean) -> Unit,
    onPairWirelessDebugging: () -> Unit,
) {
    val host = rememberMenuHost()
    val ctx = LocalContext.current
    val frostRow = s.frostSupported && s.theme != Themes.TRUE_BLACK
    var steamOrientation by remember { mutableStateOf(SessionPrefs.orientation(ctx, "steam")) }
    var desktopOrientation by remember { mutableStateOf(SessionPrefs.orientation(ctx, "desktop")) }
    var xwaylandRedraw by remember { mutableStateOf(SessionPrefs.xwaylandRedraw(ctx)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, ctx) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                steamOrientation = SessionPrefs.orientation(ctx, "steam")
                desktopOrientation = SessionPrefs.orientation(ctx, "desktop")
                xwaylandRedraw = SessionPrefs.xwaylandRedraw(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var hideHomeFromRecents by remember { mutableStateOf(com.droiddeck.launcher.core.AppUiPrefs.hideHomeFromRecents(ctx)) }
    var performanceBenchmarkMetrics by remember { mutableStateOf(SessionPrefs.performanceBenchmarkMetrics(ctx)) }
    var processLimitBusy by remember { mutableStateOf(false) }
    var processLimitMessage by remember { mutableStateOf<String?>(null) }
    val setProcessLimit: (Boolean) -> Unit = { enabled ->
        processLimitBusy = true
        processLimitMessage = null
        a.onSetPhantomProcessLimit(enabled) { error ->
            processLimitBusy = false
            if (error == null) {
                a.onRefreshPhantomStatus()
            } else {
                processLimitMessage = ctx.getString(R.string.setup_limit_adb_failed)
                onRequestWirelessAdb(enabled)
            }
        }
    }
    val runtime = when {
        s.busy -> stringResource(R.string.common_working)
        s.removalPending -> stringResource(R.string.setup_retry_removal)
        !s.ready -> stringResource(R.string.setup_install)
        s.available != null && s.available != s.installed -> stringResource(R.string.common_update)
        else -> stringResource(R.string.setup_manage)
    }
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var gpu by remember { mutableStateOf<com.droiddeck.launcher.gpu.GpuInfo?>(null) }
    LaunchedEffect(Unit) { gpu = withContext(Dispatchers.IO) { com.droiddeck.launcher.gpu.GpuInfo.detect() } }
    val venusOk = com.droiddeck.launcher.session.VenusComponent.wanted(ctx)
    val openDriverOk = DeviceSupport.openDriverActive(ctx)
    val gpuOk = gpu?.support == com.droiddeck.launcher.gpu.GpuInfo.Support.TESTED || s.vkBridge ||
        venusOk || openDriverOk
    val gpuPending = gpu == null && !s.vkBridge && !venusOk && !openDriverOk
    val gpuName = remember { DeviceSupport.gpuName(ctx) }
    val limitBlocks = PhantomProcessLimit.blocksSteam(s.phantomProcessStatus)
    val signedIn = s.offlineAccount != null
    var showLimitDetails by rememberSaveable { mutableStateOf(false) }
    var editSgdbKey by remember { mutableStateOf(false) }
    var editDownloadPrefix by remember { mutableStateOf(false) }
    var editDownloadProxy by remember { mutableStateOf(false) }
    if (editSgdbKey) SgdbKeyDialog(s.sgdbUserKey, onSave = { a.onSgdbKey(it); editSgdbKey = false }, onDismiss = { editSgdbKey = false })

    if (editDownloadPrefix) TextEntryDialog(
        stringResource(R.string.setup_download_prefix), s.downloadPrefix,
        onDismiss = { editDownloadPrefix = false },
        onSave = { a.onDownloadPrefix(it); editDownloadPrefix = false },
    )
    if (editDownloadProxy) TextEntryDialog(
        stringResource(R.string.setup_download_proxy), s.downloadProxy,
        onDismiss = { editDownloadProxy = false },
        onSave = { a.onDownloadProxy(it); editDownloadProxy = false },
    )
    val tabs = SettingsSection.entries.map { stringResource(it.title) }
    val launcherTabLayout = rememberLauncherTabLayout()
    val orientation = androidx.compose.ui.platform.LocalConfiguration.current.orientation
    var tab by rememberSaveable { mutableStateOf(SetupTabs.openSection?.ordinal ?: if (SetupTabs.openLauncher) LAUNCHER_TAB else OVERVIEW_TAB) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var logsRefresh by remember { mutableStateOf(0) }
    var deleteSessionLogs by remember { mutableStateOf<java.io.File?>(null) }
    SetupTabs.openLauncher = false
    if (SetupTabs.openOverview) { tab = OVERVIEW_TAB; SetupTabs.openOverview = false }
    LaunchedEffect(SetupTabs.openSection) {
        SetupTabs.openSection?.let { tab = it.ordinal; searching = false; query = "" }
        SetupTabs.openSection = null
    }
    val chipFocus = remember { List(tabs.size) { FocusRequester() } }
    var tabTurned by remember { mutableStateOf(false) }
    remember { SettingsSearchHistory.load(ctx) }
    var fromHistory by remember { mutableStateOf(false) }
    val keepSearch = { if (searching && SettingsIndex.search(ctx, query, frostRow).isNotEmpty()) SettingsSearchHistory.add(ctx, query) }
    val pick: (Int) -> Unit = { i -> keepSearch(); tab = i; tabTurned = true; searching = false; query = ""; if (i == DEVELOPER_TAB) logsRefresh++ }
    val inputModeManager = LocalInputModeManager.current
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            a.onRefreshPhantomStatus()
        }
    }
    LaunchedEffect(tab) {
        if (tabTurned && inputModeManager.inputMode == InputMode.Keyboard) {
            androidx.compose.runtime.withFrameNanos { }
            runCatching { chipFocus[tab].requestFocus() }
        }
    }
    val runtimeOk = s.ready && !s.busy && !s.removalPending
    val checks = listOf(gpuOk, runtimeOk, !limitBlocks, signedIn)
    val passing = checks.count { it }
    var showChecks by rememberSaveable { mutableStateOf(s.vkBridge) }
    Rise(0, Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().bumpers(
                onPrevious = { pick((tab + tabs.size - 1) % tabs.size) },
                onNext = { pick((tab + 1) % tabs.size) },
            ),
        ) {
            val sectionBar: @Composable (Modifier) -> Unit = { m ->
                SettingsPillSearch(
                    m, searching, query, { query = it; fromHistory = false },
                    onOpen = { searching = true }, onClose = { keepSearch(); searching = false; query = "" },
                    keepOpen = SettingsSearchHistory.items.isNotEmpty(), onSearch = keepSearch,
                ) {
                    SheetChips(tabs, tab, chipFocus, useDropdown = { width ->
                        launcherTabLayout.usesDropdown(tabs.size, orientation, tabsAsMenu(width, tabs.size))
                    }, onPick = pick)
                }
            }
            if (orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) {
                PageHeader(stringResource(R.string.setup_title))
                Row(Modifier.fillMaxWidth().padding(bottom = 10.dp)) { sectionBar(Modifier.weight(1f)) }
            } else PageHeader(stringResource(R.string.setup_title)) { sectionBar(Modifier.weight(1f)) }
            val listing = searching && query.isNotBlank()
            val history = searching && query.isBlank() && SettingsSearchHistory.items.isNotEmpty()
            val fixed = tab == CONTROLLER_TAB && !listing && !history
            Column(modifier = Modifier.weight(1f).fillMaxWidth().then(if (fixed) Modifier else Modifier.verticalScroll(rememberScrollState())).padding(bottom = if (fixed) 0.dp else 24.dp)) {
                if (listing) SettingsSearchResults(query, frostRow, focusFirst = fromHistory, onSearched = keepSearch) { section -> pick(section.ordinal) }
                else if (history) SettingsSearchHistoryList(onPick = { fromHistory = true; query = it }) { SettingsSearchHistory.clear(ctx) }
                else when (tab) {
                    OVERVIEW_TAB -> {
                        OnboardingCard(limitBlocks, a.onShowPhantomGate)
                        // Setup's "Safe mode" row, under the GPU row while the bridge is on and can be used here.
                        val bridgeModeRow = !s.adreno && s.vkBridge && com.droiddeck.launcher.core.DeviceSupport.bridgeUsable()
                        val gpuCheck: @Composable (Boolean) -> Unit = { divider ->
                            CheckRow(
                                if (gpuPending) CheckState.BUSY else if (gpuOk) CheckState.OK else CheckState.WARN,
                                when {
                                    gpuPending -> stringResource(R.string.common_checking)
                                    gpu?.support == com.droiddeck.launcher.gpu.GpuInfo.Support.TESTED -> stringResource(R.string.setup_gpu_supported)
                                    gpu?.support == com.droiddeck.launcher.gpu.GpuInfo.Support.UNTESTED -> stringResource(R.string.setup_gpu_untested)
                                    s.vkBridge -> stringResource(R.string.setup_gpu_bridged)
                                    venusOk -> stringResource(R.string.setup_gpu_venus)
                                    openDriverOk -> stringResource(R.string.setup_gpu_open_driver)
                                    else -> stringResource(R.string.setup_gpu_unsupported)
                                },
                                if (gpuPending) gpuName else when (gpu?.support) {
                                    com.droiddeck.launcher.gpu.GpuInfo.Support.TESTED -> stringResource(R.string.setup_gpu_detail, gpu?.displayName(ctx) ?: gpuName, gpuName)
                                    com.droiddeck.launcher.gpu.GpuInfo.Support.UNTESTED ->
                                        if (!s.adreno && s.venus && s.venusHostVulkan != null) stringResource(R.string.setup_gpu_venus_host_too_old, gpu?.displayName(ctx) ?: gpuName, s.venusHostVulkan)
                                        else if (!s.adreno && s.vkBridge && !com.droiddeck.launcher.core.DeviceSupport.bridgeUsable()) stringResource(R.string.setup_gpu_bridge_unusable, gpu?.displayName(ctx) ?: gpuName)
                                        else if (!s.adreno && s.vkBridge && s.bridgeFellBack) stringResource(if (s.bridgeFellBackMemory) R.string.setup_gpu_bridge_no_memory_sharing else R.string.setup_gpu_bridge_fell_back, gpu?.displayName(ctx) ?: gpuName)
                                        else stringResource(R.string.setup_gpu_untested_detail, gpu?.displayName(ctx) ?: gpuName, gpu?.supportText(ctx).orEmpty().replaceFirstChar { it.lowercase() })
                                    else -> if (s.venus && s.venusHostVulkan != null) stringResource(R.string.setup_gpu_venus_host_too_old, gpuName, s.venusHostVulkan)
                                    else if (s.vkBridge && !com.droiddeck.launcher.core.DeviceSupport.bridgeUsable()) stringResource(R.string.setup_gpu_bridge_unusable, gpuName)
                                    else if (s.vkBridge && s.bridgeFellBack) stringResource(if (s.bridgeFellBackMemory) R.string.setup_gpu_bridge_no_memory_sharing else R.string.setup_gpu_bridge_fell_back, gpuName)
                                    else if (s.vkBridge) stringResource(R.string.setup_gpu_bridge_detail, gpuName)
                                    else if (venusOk) stringResource(R.string.setup_gpu_venus_detail, gpuName)
                                    else if (openDriverOk) stringResource(R.string.setup_gpu_open_driver_detail, gpuName)
                                    else stringResource(R.string.setup_gpu_unsupported_detail, gpuName)
                                },
                                divider = divider || bridgeModeRow,
                                action = if (s.adreno) null else { {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SecondaryButton(
                                            stringResource(if (s.venus) R.string.setup_gpu_venus_on else R.string.setup_gpu_venus_off),
                                            enabled = !s.sessionRunning, compact = true, onClick = { a.onVenus(!s.venus) },
                                        )
                                        SecondaryButton(
                                            stringResource(if (s.vkBridge) R.string.setup_gpu_bridge_on else R.string.setup_gpu_bridge_off),
                                            enabled = !s.sessionRunning, compact = true, onClick = { a.onVkBridge(!s.vkBridge) },
                                        )
                                    }
                                } },
                            )
                            if (DeviceSupport.mali()) CheckRow(
                                CheckState.OK,
                                stringResource(R.string.setup_xwayland_redraw),
                                stringResource(R.string.setup_xwayland_redraw_detail),
                                detailLines = 4,
                                divider = divider || bridgeModeRow,
                                action = {
                                    Box {
                                        val key = "xwayland-redraw"
                                        ValueChip(stringResource(xwaylandRedraw.label), host.open == key,
                                            modifier = Modifier.testTag(key)) {
                                            host.open = if (host.open == key) null else key
                                        }
                                        AnchoredMenu(host.open == key, onDismiss = { host.open = null },
                                            title = stringResource(R.string.setup_xwayland_redraw)) { focus ->
                                            SessionPrefs.XwaylandRedraw.entries.forEachIndexed { index, mode ->
                                                MenuItem(stringResource(mode.label), checked = mode == xwaylandRedraw,
                                                    focusRequester = if (index == 0) focus else null) {
                                                    SessionPrefs.setXwaylandRedraw(ctx, mode)
                                                    xwaylandRedraw = mode
                                                    host.open = null
                                                }
                                            }
                                        }
                                    }
                                },
                            )
                            if (bridgeModeRow) CheckRow(
                                CheckState.OK,
                                stringResource(R.string.setup_bridge_safe),
                                stringResource(if (s.vkBridgeSafe) R.string.setup_bridge_safe_on_detail else R.string.setup_bridge_safe_off_detail),
                                divider = divider,
                                action = {
                                    SecondaryButton(
                                        stringResource(if (s.vkBridgeSafe) R.string.setup_bridge_safe_on else R.string.setup_bridge_safe_off),
                                        enabled = !s.sessionRunning, compact = true, onClick = { a.onVkBridgeSafe(!s.vkBridgeSafe) },
                                    )
                                },
                            )
                            if (!s.adreno && s.vkBridge) CheckRow(
                                CheckState.OK,
                                stringResource(R.string.setup_bridge_dxvk),
                                stringResource(if (s.bridgeProtonDxvk) R.string.setup_bridge_dxvk_proton_detail else R.string.setup_bridge_dxvk_auto_detail),
                                divider = divider,
                                action = {
                                    SecondaryButton(
                                        stringResource(if (s.bridgeProtonDxvk) R.string.setup_bridge_dxvk_proton else R.string.setup_bridge_dxvk_auto),
                                        enabled = !s.sessionRunning, compact = true, onClick = { a.onBridgeProtonDxvk(!s.bridgeProtonDxvk) },
                                    )
                                },
                            )
                        }
                        val runtimeCheck: @Composable (Boolean) -> Unit = { divider ->
                            CheckRow(
                                when { s.busy -> CheckState.BUSY; !s.ready -> CheckState.WARN; else -> CheckState.OK },
                                stringResource(R.string.setup_runtime),
                                when {
                                    s.busy -> null
                                    s.removalPending -> stringResource(R.string.runtime_removal_incomplete)
                                    !s.ready -> stringResource(R.string.setup_runtime_missing)
                                    s.available != null && s.available != s.installed -> stringResource(R.string.setup_runtime_update, s.installed ?: stringResource(R.string.setup_installed))
                                    else -> stringResource(R.string.setup_runtime_current, s.installed ?: stringResource(R.string.setup_installed))
                                },
                                divider = divider && !s.busy,
                            ) { SecondaryButton(runtime, enabled = !s.busy && !s.runtimeActionsBlocked && !s.sessionRunning, compact = true, onClick = a.onRuntime) }
                            if (s.busy) {
                                Column(modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                                    Text(
                                        if (s.percent >= 0) stringResource(R.string.setup_runtime_progress, s.stage, s.percent) else s.stage,
                                        fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 5.dp),
                                    )
                                    if (s.percent >= 0) LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth().height(4.dp))
                                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp))
                                }
                                if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                            }
                        }
                        val limitCheck: @Composable (Boolean) -> Unit = { divider ->
                            CheckRow(
                                if (limitBlocks) CheckState.WARN else CheckState.OK,
                                stringResource(R.string.setup_limit),
                                when (s.phantomProcessStatus) {
                                    PhantomProcessStatus.ENABLED -> stringResource(R.string.setup_limit_on)
                                    PhantomProcessStatus.UNSET -> stringResource(R.string.setup_limit_unset)
                                    PhantomProcessStatus.UNREADABLE -> stringResource(R.string.setup_limit_unknown)
                                    else -> PhantomProcessLimit.title(ctx, s.phantomProcessStatus)
                                },
                                divider = divider && !showLimitDetails,
                            ) {
                                if (limitBlocks) PrimaryButton(stringResource(R.string.setup_fix_it), compact = true, onClick = a.onShowPhantomGate)
                                else if (s.phantomProcessStatus != PhantomProcessStatus.NOT_APPLICABLE) {
                                    SecondaryButton(if (showLimitDetails) stringResource(R.string.common_hide) else stringResource(R.string.setup_details), compact = true) { showLimitDetails = !showLimitDetails }
                                }
                            }
                            AnimatedVisibility(showLimitDetails, enter = expandVertically(Motion.sp(1f)) + fadeIn(Motion.sp(1f)), exit = shrinkVertically(Motion.sp(1f)) + fadeOut(Motion.sp(1f))) {
                                Column(modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 14.dp, top = 4.dp, bottom = 10.dp)) {
                                    Text(
                                        if (limitBlocks) PhantomProcessLimit.gateInstructions(ctx, s.phantomProcessStatus)
                                        else PhantomProcessLimit.instructions(ctx, s.phantomProcessStatus),
                                        fontSize = 14.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                    Actions {
                                        if (s.phantomProcessStatus == PhantomProcessStatus.DISABLED) {
                                            SecondaryButton(stringResource(R.string.setup_limit_turn_on), compact = true, enabled = !processLimitBusy) { setProcessLimit(true) }
                                        }
                                    }
                                    if (processLimitBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                                    processLimitMessage?.let { Text(it, fontSize = 14.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp)) }
                                }
                            }
                            if (divider && showLimitDetails) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                        }
                        val accountCheck: @Composable (Boolean) -> Unit = { divider ->
                            CheckRow(
                                if (signedIn) CheckState.OK else CheckState.WARN,
                                stringResource(R.string.setup_account),
                                s.offlineAccount?.let {
                                    when {
                                        it.isEmpty() -> stringResource(if (s.offlineManually) R.string.setup_signed_in_offline_unnamed else R.string.setup_signed_in_unnamed)
                                        s.offlineManually -> stringResource(R.string.setup_signed_in_offline, it)
                                        else -> stringResource(R.string.setup_signed_in, it)
                                    }
                                } ?: stringResource(R.string.setup_sign_in),
                                divider = divider,
                            )
                        }
                        val all = listOf(gpuCheck, runtimeCheck, limitCheck, accountCheck)
                        ReadinessCard(
                            passing, checks.size,
                            listOfNotNull(
                                gpu?.displayName(ctx) ?: gpuName,
                                s.installed?.let { stringResource(R.string.setup_ready_runtime, it) },
                                stringResource(R.string.setup_ready_limit_off)
                                    .takeIf { !limitBlocks && s.phantomProcessStatus != PhantomProcessStatus.UNCOUNTED },
                                s.offlineAccount?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.setup_ready_signed_in, it) },
                            ).joinToString(" · "),
                            open = showChecks, onDetails = { showChecks = !showChecks }, main = true,
                            title = if (gpuPending) stringResource(R.string.common_checking) else null,
                        ) {
                            val shownChecks = all.filterIndexed { i, _ -> checks[i] }
                            shownChecks.forEachIndexed { i, check -> check(i < shownChecks.lastIndex) }
                        }
                        val needsAttention = all.filterIndexed { i, _ -> !checks[i] && i != 1 && !(i == 0 && gpuPending) }
                        if (needsAttention.isNotEmpty()) {
                            SectionTitle(stringResource(R.string.setup_needs_you), null)
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                needsAttention.forEach { check ->
                                    Column(Modifier.fillMaxWidth().clip(Shape14).background(colors.surface).border(1.dp, AttentionAmber.copy(alpha = 0.5f), Shape14)) { check(false) }
                                }
                            }
                        }
                        SettingsGroup(stringResource(R.string.setup_runtime)) { runtimeCheck(false) }
                        SteamIntegrationGroup(s.integration, s.integrationFocus, a.onIntegration, a.onIntegrationAppInfo, a.onIntegrationLocation, collapsible = true)
                    }
                    PERFORMANCE_TAB -> {
                        a.performancePanel { MemoryGroup(s, a, host, onPairWirelessDebugging) }
                    }
                    CONTROLLER_TAB -> {
                        val controller = s.controller
                        if (controller != null && a.controller != null) InputSettingsPage(onBack = { pick(OVERVIEW_TAB) }, embedded = true)
                        if (s.controller == null || a.controller == null) Note(stringResource(R.string.setup_controller_unavailable))
                    }
                    LAUNCHER_TAB -> {
                        val look: @Composable () -> Unit = {
                            SettingsGroup(stringResource(R.string.setup_group_look)) {
                                SettingsRow(stringResource(R.string.setup_theme), stringResource(R.string.setup_theme_hint)) {
                                    Box {
                                        ValueChip(stringResource(Themes.byId(s.theme).label), host.open == "theme") { host.open = if (host.open == "theme") null else "theme" }
                                        AnchoredMenu(host.open == "theme", onDismiss = { if (host.open == "theme") host.open = null }, title = stringResource(R.string.setup_theme)) { firstItemFocus ->
                                            Themes.all.forEachIndexed { index, theme ->
                                                MenuItem(stringResource(theme.label), checked = s.theme == theme.id, focusRequester = if (index == 0) firstItemFocus else null) {
                                                    a.onTheme(theme.id)
                                                    host.open = null
                                                }
                                            }
                                        }
                                    }
                                }
                                LauncherTabLayoutRow(launcherTabLayout, host)
                                if (s.theme == Themes.INNER_GAMER) RgbSpeedRow()
                                if (s.theme == Themes.GRADIENT) GradientColorRows(host)
                                if (s.theme == Themes.CUSTOM) CustomColorRows()
                                if (s.theme == Themes.TRUE_BLACK) HighlightColorRow()
                                if (frostRow) {
                                    ToggleRow(
                                        host, "launcher-frost", stringResource(R.string.setup_frosted_background),
                                        stringResource(R.string.setup_frosted_background_hint), s.launcherFrost, onChange = a.onLauncherFrost,
                                    )
                                    if (s.launcherFrost) {
                                        val ctx = androidx.compose.ui.platform.LocalContext.current
                                        val percent: (Int) -> String = { ctx.getString(R.string.ctrl_percent, it) }
                                        ToggleRow(
                                            host, "launcher-frost-wallpaper", stringResource(R.string.setup_frosted_wallpaper), null,
                                            s.frostWallpaper, onChange = a.onFrostWallpaper,
                                        )
                                        SliderRow(
                                            stringResource(R.string.setup_frost_transparency), stringResource(R.string.setup_frost_transparency_hint),
                                            s.frostTransparency, 0..FROST_MAX, step = FROST_STEP, enabled = s.frostWallpaper, format = percent,
                                            onChange = a.onFrostTransparency,
                                        )
                                        ToggleRow(
                                            host, "launcher-frost-cards", stringResource(R.string.setup_frosted_cards),
                                            stringResource(if (s.frostWallpaper) R.string.setup_frosted_cards_hint else R.string.setup_frosted_cards_needs_wallpaper),
                                            s.frostCards, enabled = s.frostWallpaper, onChange = a.onFrostCards,
                                        )
                                        SliderRow(
                                            stringResource(R.string.setup_frost_card_transparency), stringResource(R.string.setup_frost_card_transparency_hint),
                                            s.frostCardTransparency, 0..FROST_MAX, step = FROST_STEP, enabled = s.frostWallpaper && s.frostCards, format = percent,
                                            onChange = a.onFrostCardTransparency,
                                        )
                                    }
                                }
                                ChoiceRow(
                                    host, "app-scale", stringResource(R.string.setup_app_scale), stringResource(R.string.setup_app_scale_hint),
                                    com.droiddeck.launcher.core.AppUiPrefs.scales.map { percent ->
                                        percent to stringResource(
                                            if (percent == com.droiddeck.launcher.core.AppUiPrefs.DEFAULT_SCALE) R.string.setup_app_scale_default
                                            else R.string.ctrl_percent, percent,
                                        )
                                    }, s.appScale, onPick = a.onAppScale,
                                )
                                ChoiceRow(
                                    host, "launcher-icon", stringResource(R.string.setup_launcher_icon), null,
                                    com.droiddeck.launcher.LauncherIcon.options.map { (style, label) -> style to stringResource(label) },
                                    s.launcherIcon, onPick = a.onLauncherIcon,
                                )
                                ToggleRow(host, "launcher-animations", stringResource(R.string.setup_animations), null,
                                    s.animationsEnabled, onChange = a.onAnimationsEnabled)
                                ToggleRow(host, "low-storage-warning", stringResource(R.string.setup_low_storage_warning), stringResource(R.string.setup_low_storage_warning_hint),
                                    s.lowStorageWarning, onChange = a.onLowStorageWarning)
                                if (com.droiddeck.launcher.discord.DiscordPresence.available) {
                                    val discordContext = androidx.compose.ui.platform.LocalContext.current
                                    var discordPresence by remember { mutableStateOf(SessionPrefs.discordPresence(discordContext)) }
                                    ToggleRow(host, "discord-presence", stringResource(R.string.setup_discord_presence), stringResource(R.string.setup_discord_presence_hint), discordPresence) {
                                        discordPresence = it
                                        com.droiddeck.launcher.discord.DiscordPresence.setEnabled(discordContext, it)
                                    }
                                }
                                val railContext = androidx.compose.ui.platform.LocalContext.current
                                remember { RailLabels.load(railContext) }
                                ToggleRow(host, "rail-labels", stringResource(R.string.setup_rail_labels), stringResource(R.string.setup_rail_labels_hint), RailLabels.shown) { RailLabels.set(railContext, it) }
                                LanguageRow(host, s.language, a.onLanguage)
                                if (s.soundtracksEnabled) ToggleRow(host, "soundtracks-ingame", stringResource(R.string.setup_soundtracks_ingame), stringResource(R.string.setup_soundtracks_ingame_hint), s.soundtracksIngame, onChange = a.onSoundtracksIngame)
                            }
                        }
                        val device: @Composable () -> Unit = {
                            SettingsGroup(stringResource(R.string.setup_group_home_navigation)) {
                                ToggleRow(
                                    host, "home-screen", stringResource(R.string.setup_home),
                                    if (s.homeScreenEnabled) stringResource(R.string.setup_home_on) else stringResource(R.string.setup_home_off),
                                    s.homeScreenEnabled, sideBySide = true,
                                ) { a.onHomeScreen(it) }
                                if (s.homeScreenEnabled) {
                                    ActionRow(stringResource(R.string.setup_default_home), s.defaultHomeLabel ?: stringResource(R.string.setup_choose_home), stringResource(R.string.setup_choose), a.onHomeApp)
                                    ToggleRow(
                                        host, "hide-home-from-recents", stringResource(R.string.setup_hide_home_from_recents),
                                        stringResource(R.string.setup_hide_home_from_recents_hint), hideHomeFromRecents,
                                    ) { hidden ->
                                        hideHomeFromRecents = hidden
                                        com.droiddeck.launcher.core.AppUiPrefs.setHideHomeFromRecents(ctx, hidden)
                                    }
                                    ChoiceRow(
                                        host, "home-page", stringResource(R.string.setup_home_page), stringResource(R.string.setup_home_page_hint),
                                        com.droiddeck.launcher.core.AppUiPrefs.homePageOptions.map { (value, label) -> value to stringResource(label) },
                                        s.homePage, onPick = a.onHomePage,
                                    )
                                }
                                ToggleRow(
                                    host, "page-swipe", stringResource(R.string.setup_page_swipe),
                                    stringResource(R.string.setup_page_swipe_hint), PageSwipe.on, sideBySide = true,
                                ) { on ->
                                    PageSwipe.on = on
                                    com.droiddeck.launcher.core.AppUiPrefs.setPageSwipe(ctx, on)
                                }
                            }
                            SettingsGroup(stringResource(R.string.setup_group_display)) {
                                var sessionDisplay by rememberSaveable { mutableStateOf(false) }
                                val jump = SettingsJump.target
                                val sessionLabels = listOf(
                                    stringResource(R.string.setup_session_orientation),
                                    stringResource(R.string.setup_session_fullscreen),
                                    stringResource(R.string.setup_dual_screen_sessions),
                                )
                                LaunchedEffect(jump) {
                                    if (jump != null && jump.label in sessionLabels) sessionDisplay = true
                                }
                                ChoiceRow(
                                    host, "launcher-orientation", stringResource(R.string.setup_launcher_orientation), null,
                                    com.droiddeck.launcher.core.AppUiPrefs.orientationOptions.map { (value, label) -> value to stringResource(label) },
                                    s.launcherOrientation, onPick = a.onLauncherOrientation, sideBySide = true,
                                )
                                val fullscreenModes = FullscreenMode.entries.map { it to stringResource(it.label) }
                                ChoiceRow(
                                    host, "launcher-fullscreen", stringResource(R.string.setup_launcher_fullscreen),
                                    stringResource(R.string.setup_fullscreen_on),
                                    fullscreenModes, s.launcherFullscreenMode, onPick = a.onLauncherFullscreenMode, sideBySide = true,
                                )
                                s.tpUbwcMode?.let { ubwc ->
                                    ChoiceRow(
                                        host, "tp-ubwc", stringResource(R.string.gpu_ubwc_title), stringResource(R.string.gpu_ubwc_hint),
                                        listOf(
                                            SessionPrefs.TP_UBWC_AUTO to stringResource(R.string.common_auto),
                                            SessionPrefs.TP_UBWC_ON to stringResource(R.string.widgets_on),
                                            SessionPrefs.TP_UBWC_OFF to stringResource(R.string.widgets_off),
                                        ), ubwc, onPick = a.onTpUbwcMode,
                                    )
                                    if (s.tpUbwcRestartRequired) {
                                        if (s.canRestartApp) ActionRow(stringResource(R.string.gpu_ubwc_restart), null, stringResource(R.string.gpu_restart_now), a.onRestartApp)
                                        else Note(stringResource(R.string.gpu_ubwc_restart))
                                    }
                                }
                                val dualModes = listOf(
                                    com.droiddeck.launcher.input.DualScreen.MODE_AUTO to stringResource(R.string.setup_dual_screen_auto),
                                    com.droiddeck.launcher.input.DualScreen.MODE_ON to stringResource(R.string.setup_dual_screen_on),
                                    com.droiddeck.launcher.input.DualScreen.MODE_OFF to stringResource(R.string.setup_dual_screen_off),
                                )
                                if (s.dualScreenDevice) {
                                    ChoiceRow(
                                        host, "dual-screen", stringResource(R.string.setup_dual_screen_launcher), stringResource(R.string.setup_dual_screen_launcher_hint),
                                        dualModes, s.dualScreenMode, onPick = a.onDualScreenMode,
                                    )
                                }
                                AndroidAppDisplayRow(host)
                                ActionRow(
                                    stringResource(R.string.setup_session_display), stringResource(R.string.setup_session_display_hint),
                                    stringResource(if (sessionDisplay) R.string.common_close else R.string.setup_expand_open),
                                    onClick = { sessionDisplay = !sessionDisplay }, sideBySide = true,
                                )
                                if (sessionDisplay) {
                                    ChoiceRow(
                                        host, "orientation", stringResource(R.string.setup_session_orientation), stringResource(R.string.setup_session_orientation_hint),
                                        SessionPrefs.orientationOptions.map { (value, label) -> value to stringResource(label) },
                                        s.orientation, onPick = { value ->
                                            a.onOrientation(value)
                                            steamOrientation = SessionPrefs.orientation(ctx, "steam")
                                            desktopOrientation = SessionPrefs.orientation(ctx, "desktop")
                                        },
                                    )
                                    ChoiceRow(
                                        host, "orientation-steam", stringResource(R.string.setup_session_orientation) + " (Steam)", stringResource(R.string.setup_session_orientation_hint),
                                        SessionPrefs.orientationOptions.map { (value, label) -> value to stringResource(label) },
                                        steamOrientation, onPick = { value ->
                                            steamOrientation = value
                                            SessionPrefs.setOrientation(ctx, "steam", value)
                                        },
                                    )
                                    ChoiceRow(
                                        host, "orientation-desktop", stringResource(R.string.setup_session_orientation) + " (Desktop)", stringResource(R.string.setup_session_orientation_hint),
                                        SessionPrefs.orientationOptions.map { (value, label) -> value to stringResource(label) },
                                        desktopOrientation, onPick = { value ->
                                            desktopOrientation = value
                                            SessionPrefs.setOrientation(ctx, "desktop", value)
                                        },
                                    )
                                    ChoiceRow(
                                        host, "session-fullscreen", stringResource(R.string.setup_session_fullscreen),
                                        stringResource(R.string.setup_fullscreen_on),
                                        fullscreenModes, s.sessionFullscreenMode, onPick = a.onSessionFullscreenMode,
                                    )
                                    if (s.dualScreenDevice) {
                                        ChoiceRow(
                                            host, "dual-screen-sessions", stringResource(R.string.setup_dual_screen_sessions), stringResource(R.string.setup_dual_screen_sessions_hint),
                                            dualModes.take(2) + (com.droiddeck.launcher.input.DualScreen.MODE_SWAPPED to stringResource(R.string.setup_dual_screen_swapped)) + dualModes.drop(2), s.dualScreenSessions, onPick = a.onDualScreenSessions,
                                        )
                                        if (s.dualScreenSessions != com.droiddeck.launcher.input.DualScreen.MODE_OFF) {
                                            ToggleRow(host, "dual-screen-controls", stringResource(R.string.setup_dual_screen_controls),
                                                stringResource(R.string.setup_dual_screen_controls_hint), s.dualScreenControls) { a.onDualScreenControls(it) }
                                        }
                                    }
                                }
                            }
                            SettingsGroup(stringResource(R.string.setup_group_input)) {
                                ToggleRow(
                                    host, "controller-haptics", stringResource(R.string.setup_controller_haptics),
                                    stringResource(R.string.setup_controller_haptics_hint),
                                    s.controllerHaptics, sideBySide = true,
                                ) { a.onControllerHaptics(it) }
                                if (s.dualScreenDevice) {
                                    ToggleRow(host, "android-text-field-keyboard", stringResource(R.string.setup_android_text_field_keyboard),
                                        null, s.androidTextFieldKeyboard, sideBySide = true) { a.onAndroidTextFieldKeyboard(it) }
                                }
                            }
                        }
                        val art: @Composable () -> Unit = {
                            SettingsGroup(stringResource(R.string.setup_group_art)) {
                                ToggleRow(host, "added-art", stringResource(R.string.mode_added_art), stringResource(R.string.mode_added_art_hint), s.addedGamesArt) { a.onAddedGamesArt(it) }
                                ActionRow(
                                    stringResource(R.string.mode_sgdb_key), if (s.sgdbUserKey) stringResource(R.string.mode_sgdb_key_yours) else null,
                                    stringResource(R.string.mode_sgdb_edit), onClick = { editSgdbKey = true },
                                )
                            }
                        }
                        val download: @Composable () -> Unit = {
                            SettingsGroup(stringResource(R.string.setup_group_download)) {
                                ChoiceRow(
                                    host, "download-source", stringResource(R.string.setup_download_source), null,
                                    listOf(
                                        DownloadSource.MODE_AUTO to stringResource(R.string.setup_download_source_auto),
                                        DownloadSource.MODE_DIRECT to stringResource(R.string.setup_download_source_direct),
                                        DownloadSource.MODE_MIRROR to stringResource(R.string.setup_download_source_mirror),
                                        DownloadSource.MODE_CUSTOM to stringResource(R.string.setup_download_source_custom),
                                    ),
                                    s.downloadSource, onPick = a.onDownloadSource,
                                )
                                if (s.downloadSource == DownloadSource.MODE_MIRROR) {
                                    ChoiceRow(
                                        host, "download-mirror", stringResource(R.string.setup_download_mirror), null,
                                        DownloadSource.MIRRORS.map { it.host to it.host },
                                        s.downloadMirror, onPick = a.onDownloadMirror,
                                    )
                                }
                                if (s.downloadSource == DownloadSource.MODE_CUSTOM) {
                                    ActionRow(
                                        stringResource(R.string.setup_download_prefix),
                                        s.downloadPrefix.takeIf { it.isNotEmpty() },
                                        stringResource(R.string.mode_sgdb_edit),
                                        onClick = { editDownloadPrefix = true },
                                    )
                                }
                                ActionRow(
                                    stringResource(R.string.setup_download_proxy),
                                    s.downloadProxy.takeIf { it.isNotEmpty() },
                                    stringResource(R.string.mode_sgdb_edit),
                                    onClick = { editDownloadProxy = true },
                                )
                            }
                        }
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            if (maxWidth >= 840.dp && !LocalNarrowPane.current) Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                                Column(Modifier.weight(1f)) { device() }
                                Column(Modifier.weight(1f)) { look(); art(); download() }
                            } else Column { device(); look(); art(); download() }
                        }
                    }
                    DEVELOPER_TAB -> {
                        var manageLogs by rememberSaveable { mutableStateOf(false) }
                        SettingsGroup(stringResource(R.string.dev_tools_title)) {
                            ToggleRow(host, "developer-tools", stringResource(R.string.dev_tools_show), stringResource(R.string.dev_tools_hint), DeveloperTools.on, sideBySide = true) {
                                DeveloperTools.set(ctx, it)
                            }
                            if (DeveloperTools.on) ToggleRow(host, "agent-commands", stringResource(R.string.setup_agent_commands), stringResource(R.string.setup_agent_commands_hint), s.agentCommands, sideBySide = true) { a.onAgentCommands() }
                            if (DeveloperTools.on && ctx.packageName == DeviceReservation.STANDARD) ActionRow(
                                stringResource(R.string.reservations_title), stringResource(R.string.reservations_hint),
                                stringResource(R.string.reservations_manage),
                                onClick = { ctx.startActivity(android.content.Intent(ctx, ReservationActivity::class.java)) },
                                sideBySide = true,
                            )
                            if (DeveloperTools.on && com.droiddeck.launcher.agent.AgentHost.available) {
                                ToggleRow(host, "agent-pet", stringResource(R.string.rail_agent), stringResource(R.string.dev_harness_overlay_hint), AgentPet.enabled, sideBySide = true) {
                                    AgentPet.set(ctx, it)
                                }
                                if (AgentPet.enabled && !AgentPet.allowed && AgentPet.usesOverlayWindows(com.droiddeck.launcher.session.QuestExperimental.isSupported())) ActionRow(
                                    stringResource(R.string.setup_agent_pet_float), stringResource(R.string.setup_agent_pet_float_hint),
                                    stringResource(R.string.setup_agent_pet_allow), onClick = { AgentPet.requestFloating(ctx) }, sideBySide = true,
                                )
                            }
                        }
                        if (DeveloperTools.on) SettingsGroup(stringResource(R.string.dev_group_previews)) {
                            ActionRow(
                                stringResource(R.string.dev_ui_zoo), stringResource(R.string.dev_ui_zoo_hint), stringResource(R.string.dev_ui_zoo_open),
                                onClick = { DevPreview.zoo = true }, modifier = Modifier.testTag("dev-ui-zoo"), sideBySide = true,
                            )
                            ToggleRow(
                                host, "preview-shortcuts", stringResource(R.string.dev_preview_shortcuts), stringResource(R.string.dev_preview_shortcuts_hint),
                                DevPreview.shortcuts, sideBySide = true,
                            ) { DevPreview.setShortcuts(ctx, it) }
                        }
                        SettingsGroup(stringResource(R.string.dev_group_diagnostics)) {
                            ToggleRow(host, "logs", stringResource(R.string.setup_logs), stringResource(R.string.setup_logs_hint), s.logsEnabled, sideBySide = true) { a.onLogs() }
                            if (DeveloperTools.on) ToggleRow(
                                host, "enhanced-diagnostics", stringResource(R.string.setup_enhanced_diagnostics),
                                stringResource(R.string.setup_enhanced_diagnostics_hint), s.enhancedDiagnosticsArmed, sideBySide = true,
                            ) { a.onEnhancedDiagnostics() }
                            ToggleRow(
                                host, "game-debug-logs", stringResource(R.string.setup_game_debug_logs),
                                stringResource(if (s.gameDebugLogsNeedsRestart) R.string.setup_game_debug_logs_restart else R.string.setup_game_debug_logs_hint),
                                s.gameDebugLogsEnabled,
                                enabled = s.logsEnabled, sideBySide = true,
                            ) { a.onGameDebugLogs() }
                            if (DeveloperTools.on) ToggleRow(host, "vacdiag", stringResource(R.string.setup_vac_diag), stringResource(R.string.setup_vac_diag_hint), s.vacDiagnostics, sideBySide = true) { a.onVacDiagnostics() }
                            if (DeveloperTools.on) ToggleRow(host, "graphics-logs", stringResource(R.string.setup_graphics_logs), stringResource(R.string.setup_graphics_logs_hint), s.graphicsLogs, sideBySide = true) { a.onGraphicsLogs() }
                            if (DeveloperTools.on) ToggleRow(host, "performance-benchmark-logs", stringResource(R.string.setup_performance_benchmark_logs), stringResource(R.string.setup_performance_benchmark_logs_hint), s.performanceBenchmarkLogs, sideBySide = true) { a.onPerformanceBenchmarkLogs() }
                            if (DeveloperTools.on && s.performanceBenchmarkLogs) ChoiceRow(
                                host, "performance-benchmark-interval", stringResource(R.string.setup_performance_benchmark_interval),
                                stringResource(R.string.setup_performance_benchmark_interval_hint),
                                listOf(10, 20, 30, 60).map { it to stringResource(R.string.setup_performance_benchmark_interval_seconds, it) },
                                s.performanceBenchmarkIntervalSeconds, sideBySide = true, onPick = a.onPerformanceBenchmarkIntervalSeconds,
                            )
                            if (DeveloperTools.on && s.performanceBenchmarkLogs) {
                                for ((key, label) in PERFORMANCE_BENCHMARK_METRICS) ToggleRow(
                                    host, "performance-benchmark-metric-$key", stringResource(label),
                                    stringResource(R.string.setup_performance_benchmark_metric_hint),
                                    key in performanceBenchmarkMetrics, sideBySide = true,
                                ) { enabled ->
                                    SessionPrefs.setPerformanceBenchmarkMetric(ctx, key, enabled)
                                    performanceBenchmarkMetrics = SessionPrefs.performanceBenchmarkMetrics(ctx)
                                }
                            }
                            if (DeveloperTools.on && !s.adreno && com.droiddeck.launcher.session.SessionPrefs.steamGpuCompositingAllowed()) ToggleRow(host, "steam-gpu-drawing", stringResource(R.string.setup_steam_gpu_drawing), stringResource(R.string.setup_steam_gpu_drawing_hint), s.steamGpuDrawing, sideBySide = true) { a.onSteamGpuDrawing() }
                        }
                        SettingsGroup(stringResource(R.string.dev_group_log_files)) {
                            if (s.performanceBenchmarkLogs) ActionRow(
                                stringResource(R.string.setup_performance_benchmark_csv),
                                stringResource(R.string.setup_performance_benchmark_csv_hint),
                                stringResource(R.string.drawer_share_logs), a.onSharePerformanceBenchmarkCsv,
                                sideBySide = true,
                            )
                            ActionRow(stringResource(R.string.setup_latest_logs), stringResource(R.string.drawer_logs_hint), stringResource(R.string.drawer_share_logs), a.onShareLogs,
                                progress = com.droiddeck.launcher.session.SessionLogShare.progress, sideBySide = true)
                            ActionRow(
                                stringResource(R.string.setup_saved_logs), stringResource(R.string.dev_log_manage_hint),
                                stringResource(if (manageLogs) R.string.common_close else R.string.setup_manage),
                                onClick = { manageLogs = !manageLogs }, sideBySide = true,
                            )
                            if (manageLogs) {
                                Text(stringResource(R.string.setup_log_sessions), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                                Text(stringResource(R.string.setup_log_export_hint), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp))
                                val sessionLogs = remember(ctx, logsRefresh) { com.droiddeck.launcher.session.SessionLogShare.sessions(ctx).asReversed() }
                                if (sessionLogs.isEmpty()) {
                                    Text(stringResource(R.string.setup_log_empty), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                                }
                                sessionLogs.forEach { folder ->
                                    val active = folder == com.droiddeck.launcher.session.SessionPaths.current()
                                    var details by remember(folder) { mutableStateOf<com.droiddeck.launcher.session.SessionLogShare.Details?>(null) }
                                    LaunchedEffect(folder, logsRefresh) {
                                        details = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            com.droiddeck.launcher.session.SessionLogShare.details(folder)
                                        }
                                    }
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                                        Text(folder.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        details?.let { detail ->
                                            Text(
                                                stringResource(R.string.setup_log_size_date,
                                                    android.text.format.Formatter.formatShortFileSize(ctx, detail.sizeBytes),
                                                    "${android.text.format.DateFormat.getDateFormat(ctx).format(java.util.Date(detail.modifiedAt))} ${android.text.format.DateFormat.getTimeFormat(ctx).format(java.util.Date(detail.modifiedAt))}"),
                                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (active) Text(stringResource(R.string.setup_log_current), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            SecondaryButton(stringResource(R.string.setup_log_share), enabled = com.droiddeck.launcher.session.SessionLogShare.progress == null, compact = true, modifier = Modifier.weight(1f)) { a.onShareSessionLog(folder) }
                                            SecondaryButton(stringResource(R.string.setup_log_save), enabled = com.droiddeck.launcher.session.SessionLogShare.progress == null, compact = true, modifier = Modifier.weight(1f)) { a.onSaveSessionLog(folder) }
                                            SecondaryButton(stringResource(R.string.setup_log_delete), compact = true, enabled = !active, modifier = Modifier.weight(1f)) { deleteSessionLogs = folder }
                                        }
                                    }
                                    androidx.compose.material3.HorizontalDivider()
                                }
                                ActionRow(stringResource(R.string.setup_saved_logs_hint, com.droiddeck.launcher.session.SessionPaths.KEEP_SESSIONS),
                                    null, stringResource(R.string.setup_clear_logs),
                                    onClick = { a.onClearLogs { logsRefresh++ } }, sideBySide = true)
                            }
                        }
                        SettingsGroup(stringResource(R.string.dev_group_reset)) {
                            ActionRow(stringResource(R.string.setup_reset_settings), stringResource(R.string.setup_reset_settings_hint),
                                stringResource(R.string.setup_reset_settings_button), a.onResetSettings, sideBySide = true)
                        }
                    }
                    GLASSES_TAB -> GlassesSetupPanel()
                }
            }
        }
    }
    deleteSessionLogs?.let { folder ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { deleteSessionLogs = null },
            title = { Text(stringResource(R.string.setup_log_delete_title)) },
            text = { Text(stringResource(R.string.setup_log_delete_message, folder.name)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    deleteSessionLogs = null
                    a.onDeleteSessionLog(folder) { logsRefresh++ }
                }) { Text(stringResource(R.string.setup_log_delete)) }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { deleteSessionLogs = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
private fun MemoryGroup(s: FrontEndState, a: FrontEndActions, host: MenuHost, onPairWirelessDebugging: () -> Unit) {
    SettingsGroup(stringResource(R.string.setup_group_memory)) {
        ToggleRow(
            host, "clear-cached-apps", stringResource(R.string.setup_clear_cached),
            stringResource(if (s.adbPaired) R.string.setup_clear_cached_hint else R.string.setup_clear_cached_unpaired),
            s.clearCachedApps, enabled = s.adbPaired || s.clearCachedApps, sideBySide = true,
        ) { a.onClearCachedApps(it) }
        ChoiceRow(
            host, "background-app-limit", stringResource(R.string.setup_bg_limit),
            stringResource(if (s.adbPaired) R.string.setup_bg_limit_hint else R.string.setup_clear_cached_unpaired),
            listOf(
                com.droiddeck.launcher.core.BackgroundAppLimit.OFF to stringResource(R.string.game_env_off),
                4 to stringResource(R.string.setup_bg_limit_4),
                1 to stringResource(R.string.setup_bg_limit_1),
                0 to stringResource(R.string.setup_bg_limit_0),
            ),
            s.backgroundAppLimit, enabled = s.adbPaired || s.backgroundAppLimit != com.droiddeck.launcher.core.BackgroundAppLimit.OFF,
            onPick = a.onBackgroundAppLimit, sideBySide = true,
        )
        if (!s.adbPaired) ActionRow(
            stringResource(R.string.setup_adb_pair), stringResource(R.string.setup_adb_pair_hint),
            stringResource(R.string.setup_adb_pair_button), onPairWirelessDebugging,
        )
    }
}

@Composable
internal fun ReadinessCard(
    passing: Int, total: Int, line: String, open: Boolean, onDetails: () -> Unit, title: String? = null, ready: Boolean = passing == total, main: Boolean = false,
    checks: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)) {
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            val tint = if (ready) pal.good else AttentionAmber
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(52.dp)) {
                androidx.compose.material3.CircularProgressIndicator(
                    progress = { passing / total.toFloat().coerceAtLeast(1f) }, strokeWidth = 4.dp,
                    color = tint, trackColor = tint.copy(alpha = 0.18f), modifier = Modifier.size(52.dp),
                )
                Text("$passing/$total", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title ?: stringResource(if (ready) R.string.setup_ready else R.string.setup_not_ready),
                    fontSize = 17.sp, fontWeight = FontWeight.Bold, color = colors.onBackground,
                )
                if (line.isNotEmpty()) Text(line, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (passing > 0) SecondaryButton(stringResource(if (open) R.string.common_hide else R.string.setup_details), compact = true, main = main, onClick = onDetails)
        }
        AnimatedVisibility(open, enter = expandVertically(Motion.sp(1f)) + fadeIn(Motion.sp(1f)), exit = shrinkVertically(Motion.sp(1f)) + fadeOut(Motion.sp(1f))) {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                checks()
            }
        }
    }
}

@Composable
private fun FrameGenMenu(s: FrontEndState, a: FrontEndActions, host: MenuHost) {
    FrameGenMenu(s.frameGen, s.lossless, a.onFrameGenPick, legacyButtons = true, installLossless = true)
}

internal fun windowsComponentsKey(game: com.droiddeck.launcher.frontend.Library.SteamGame?): String? = game?.takeIf {
    if (it.library == com.droiddeck.launcher.frontend.Library.STEAM_SHORTCUT) it.shortcutDirect
    else it.library == com.droiddeck.launcher.frontend.Library.ADDED || it.appId > 0
}?.profileKey

@Composable
internal fun LaunchSettings(s: FrontEndState, a: FrontEndActions, host: MenuHost, game: com.droiddeck.launcher.frontend.Library.SteamGame? = null, hopRail: String = "games") {
    val columns = if (LocalNarrowPane.current) 2 else 3
    val controller = a.controller
    val context = androidx.compose.ui.platform.LocalContext.current
    val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
    val wincompKey = windowsComponentsKey(game)
    val frameGenProfileKey = game?.profileKey?.takeIf { it.isNotBlank() }
    var gameFrameGenMode by remember(frameGenProfileKey) {
        mutableStateOf(frameGenProfileKey?.let {
            com.droiddeck.launcher.gpu.FrameGen.mode(context, it)
        } ?: s.frameGen)
    }
    var gameFrameGenOverride by remember(frameGenProfileKey) {
        mutableStateOf(frameGenProfileKey?.let {
            com.droiddeck.launcher.gpu.FrameGen.hasGameOverride(context, it)
        } ?: false)
    }
    val scalingFilterChoices = SessionPrefs.upscalerChoices(context)
    var gameUpscaler by remember(frameGenProfileKey) {
        mutableStateOf(frameGenProfileKey?.let {
            SessionPrefs.screenEffectsUpscaler(context, "game:$it")
        } ?: SessionPrefs.upscaler(context))
    }
    var gameUpscalerOverride by remember(frameGenProfileKey) {
        mutableStateOf(frameGenProfileKey?.let { SessionPrefs.hasGameUpscalerOverride(context, it) } ?: false)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, frameGenProfileKey) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                frameGenProfileKey?.let { key ->
                    gameUpscaler = SessionPrefs.screenEffectsUpscaler(context, "game:$key")
                    gameUpscalerOverride = SessionPrefs.hasGameUpscalerOverride(context, key)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var wincompOpen by remember(wincompKey) { mutableStateOf<Boolean?>(null) }
    val localeKey = game?.profileKey?.takeIf { it.isNotBlank() && com.droiddeck.launcher.core.GameEnvironment.validScope(it) }
    val localeState = game?.let { rememberGameLocaleSettings(it) }
    val wincompPicks = remember(wincompKey, wincompOpen) { wincompKey?.let { com.droiddeck.launcher.session.WinComponents.picks(context, it) }.orEmpty() }
    val steamScope = game?.let { com.droiddeck.launcher.session.NoSteamLaunch.scope(it) }
    val steamCard: (@Composable (Modifier) -> Unit)? = if (game != null && localeState != null && steamScope != null) { m ->
        Box(m) { GameSettingsCard(host, game, localeState) }
    } else null
    val frameGenMenuContent: @Composable () -> Unit = {
        FrameGenMenu(
            mode = if (frameGenProfileKey != null) gameFrameGenMode else s.frameGen,
            lossless = s.lossless,
            installLossless = true,
            onPick = { mode ->
                val key = frameGenProfileKey
                if (key == null) {
                    a.onFrameGenPick(mode)
                } else {
                    com.droiddeck.launcher.gpu.FrameGen.setForGame(context, key, mode)
                    gameFrameGenMode = mode
                    gameFrameGenOverride = true
                }
            },
            legacyButtons = true,
            gameProfileId = frameGenProfileKey,
            hasGameOverride = gameFrameGenOverride,
            onResetGame = {
                val key = frameGenProfileKey
                if (key != null) {
                    com.droiddeck.launcher.gpu.FrameGen.clearGame(context, key)
                    gameFrameGenMode = com.droiddeck.launcher.gpu.FrameGen.mode(context)
                    gameFrameGenOverride = false
                }
            },
        )
    }
    val scalingFilterMenuContent: @Composable () -> Unit = {
        val key = frameGenProfileKey
        if (key != null) ScalingFilterMenu(
            mode = gameUpscaler,
            options = scalingFilterChoices,
            hasGameOverride = gameUpscalerOverride,
            onPick = { mode ->
                SessionPrefs.setGameUpscaler(context, key, mode)
                gameUpscaler = SessionPrefs.screenEffectsUpscaler(context, "game:$key")
                gameUpscalerOverride = SessionPrefs.hasGameUpscalerOverride(context, key)
            },
            onResetGame = {
                SessionPrefs.clearGameUpscaler(context, key)
                gameUpscaler = SessionPrefs.upscaler(context)
                gameUpscalerOverride = false
            },
            gameName = game?.name,
        )
    }
    val cards = if (game?.library == com.droiddeck.launcher.frontend.Library.EPIC_LAUNCHER) listOfNotNull(steamCard) else buildList<@Composable (Modifier) -> Unit> {
        add { m ->
            val back = stringResource(R.string.hop_from_games)
            SettingCard(stringResource(R.string.setup_card_components), stringResource(R.string.setup_card_components_hint), "card:components", m.hopSource("card:components")) {
                val at = Hops.sources["card:components"]
                val open = { if (game == null) a.onComponents(true) else a.onGameComponents(game) }
                if (at == null) open()
                else Hops.go(HopOrigin(hopRail, HOP_SURFACE_GAMES, null, "card:components", at, back, dest = "components", page = "components"), open)
            }
        }
        add { m ->
            Box(m) {
                SettingCard(
                    stringResource(R.string.frame_gen_title),
                    if (frameGenProfileKey != null)
                        com.droiddeck.launcher.gpu.FrameGen.label(context, gameFrameGenMode)
                    else s.frameGenLabel,
                    "card:fg", Modifier.fillMaxSize()
                ) {
                    host.open = if (host.open == "fg") null else "fg"
                }

            }
        }
        if (frameGenProfileKey != null) add { m ->
            Box(m) {
                SettingCard(
                    stringResource(R.string.display_filter),
                    scalingFilterChoices.firstOrNull { it.first == gameUpscaler }?.second ?: scalingFilterChoices.first().second,
                    "card:scaling-filter", Modifier.fillMaxSize(),
                ) {
                    host.open = if (host.open == "scaling-filter") null else "scaling-filter"
                }
            }
        }
        if (com.droiddeck.launcher.core.RedmagicPerformance.supported(context)) add { m ->
            RedmagicPerformanceCard(host, frameGenProfileKey, s.adbPaired, m) { value, onClick ->
                SettingCard(stringResource(R.string.redmagic_perf_title), value, "card:redmagic-perf", Modifier.fillMaxSize(), onClick)
            }
        }
        if (controller != null) add { m -> SettingCard(stringResource(R.string.setup_card_controls), stringResource(R.string.setup_card_controls_hint), "card:controls", m, controller.onMapping) }
        if (steamCard != null) add(steamCard)
        val cardStore = com.droiddeck.launcher.stores.Store.byId(game?.source.orEmpty())?.takeIf { it == com.droiddeck.launcher.stores.Store.EPIC || it == com.droiddeck.launcher.stores.Store.GOG }
        if (cardStore != null && game?.gameFiles != null) add { m ->
            Box(m) {
                StoreLaunchCard(host, game.gameFiles!!, cardStore)
            }
        }
        if (wincompKey != null) add { m ->
            SettingCard(
                stringResource(R.string.wincomp_title),
                if (wincompPicks.isEmpty()) stringResource(R.string.wincomp_card_none) else wincompPicks.joinToString(", ") { com.droiddeck.launcher.session.WinComponentNames.of(it) },
                "card:wincomp", m,
            ) { wincompOpen = inputMode.inputMode == androidx.compose.ui.input.InputMode.Keyboard }
        }
        if (localeKey != null && localeState != null) add { m ->
            val localeScope = localeState.scope
            Box(m) {
                SettingCard(
                    stringResource(R.string.game_locale_title),
                    localeState.config?.let { com.droiddeck.launcher.core.GameEnvironment.gameLocale(it, localeScope) }?.let { localeLabel(it) } ?: stringResource(R.string.comp_game_use_general),
                    "card:locale", Modifier.fillMaxSize(),
                ) { host.open = if (host.open == "locale") null else "locale" }
                AnchoredMenu(host.open == "locale", onDismiss = { if (host.open == "locale") host.open = null }, title = stringResource(R.string.game_locale_title)) { first ->
                    fun pick(value: String?) {
                        host.open = null
                        localeState.save { c -> com.droiddeck.launcher.session.GameEnvironmentStore.setGameLocale(c, localeScope, value) }
                    }
                    MenuItem(stringResource(R.string.comp_game_use_general), checked = localeState.config?.let { com.droiddeck.launcher.core.GameEnvironment.gameLocale(it, localeScope) } == null, enabled = !localeState.saving, focusRequester = first) { pick(null) }
                    for (tag in com.droiddeck.launcher.core.GameEnvironment.locales) MenuItem(localeLabel(tag), checked = localeState.config?.let { com.droiddeck.launcher.core.GameEnvironment.gameLocale(it, localeScope) } == tag, enabled = !localeState.saving) { pick(tag) }
                }
            }
        }
    }
    val opened = wincompOpen
    if (opened != null && wincompKey != null && game != null) WinComponentsDialog(
        wincompKey, game.name, game.gameFiles, opened, compat = game.protonPrefix,
        steamAppId = game.appId.takeIf { game.library != com.droiddeck.launcher.frontend.Library.ADDED && game.library != com.droiddeck.launcher.frontend.Library.STEAM_SHORTCUT },
        game = game,
    ) { wincompOpen = null }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        for (row in cards.chunked(columns)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                for (card in row) card(Modifier.weight(1f).fillMaxHeight())
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (host.open == "fg") {
            Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                frameGenMenuContent()
            }
        }
        if (host.open == "scaling-filter") {
            Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                scalingFilterMenuContent()
            }
        }
    }
}

/**
 * An NPU engine was switched on for [scope]: the game moves to DroidDeck-Bionic (installed first when missing), the only
 * Proton the NPU engines run in. Off the main thread; a toast says when the game moved or why it could not.
 */
internal fun moveToBionicForNpu(context: android.content.Context, scope: String) {
    val app = context.applicationContext
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun toast(text: String) { main.post { android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_SHORT).show() } }
    Thread({
        val (result, problem) = com.droiddeck.launcher.session.UpscaleRunner.ensureBionic(app, scope) {
            toast(app.getString(R.string.pextra_installing, "DroidDeck-Bionic"))
        }
        reportBionicMove(app, scope, result, problem, ::toast)
    }, "upscaler-npu-bionic").start()
}

private fun reportBionicMove(app: android.content.Context, scope: String?, result: com.droiddeck.launcher.session.UpscaleRunner.Result,
                             problem: String?, toast: (String) -> Unit) {
    when (result) {
        com.droiddeck.launcher.session.UpscaleRunner.Result.MOVED -> toast(app.getString(R.string.game_upscaler_bionic_next))
        com.droiddeck.launcher.session.UpscaleRunner.Result.FAILED ->
            toast(app.getString(R.string.game_upscaler_bionic_failed, problem ?: "?"))
        // A session runs (or another Proton install does): the move is kept and retried when the front end returns
        // or that install ends.
        com.droiddeck.launcher.session.UpscaleRunner.Result.BUSY -> {
            com.droiddeck.launcher.session.UpscaleRunner.retryPending = ::runPendingBionicMoves
            if (scope != null) {
                com.droiddeck.launcher.session.UpscaleRunner.addPending(app, scope)
                com.droiddeck.launcher.session.UpscaleRunner.retryIfFree(app)
            }
            toast(app.getString(R.string.game_upscaler_bionic_later))
        }
        else -> Unit
    }
}

/** Moves to DroidDeck-Bionic that had to wait for a session to end ([moveToBionicForNpu] got BUSY), off the main thread. */
internal fun runPendingBionicMoves(context: android.content.Context) {
    val app = context.applicationContext
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun toast(text: String) { main.post { android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_SHORT).show() } }
    Thread({
        com.droiddeck.launcher.session.UpscaleRunner.runPending(app,
            onInstall = { toast(app.getString(R.string.pextra_installing, "DroidDeck-Bionic")) },
            onResult = { result, problem ->
                // Still waiting: it stays queued and says nothing more until it can run.
                if (result != com.droiddeck.launcher.session.UpscaleRunner.Result.BUSY) reportBionicMove(app, null, result, problem, ::toast)
            })
    }, "upscaler-npu-bionic-pending").start()
}

internal class GameSettingsState(private val appContext: android.content.Context, val scope: String) {
    var config by mutableStateOf(runCatching { com.droiddeck.launcher.session.GameEnvironmentStore.read(appContext) }.getOrNull())
    var saving by mutableStateOf(false)
    val noSteam: Boolean get() = config?.let { com.droiddeck.launcher.core.GameEnvironment.gameNoSteam(it, scope) } == true

    fun save(change: (android.content.Context) -> com.droiddeck.launcher.core.GameEnvironment.Config?) {
        if (saving) return
        saving = true
        worker.execute {
            val written = runCatching { change(appContext) }
                .onFailure { android.util.Log.w("GameSettingsCard", "could not save the settings of $scope: ${it.message}") }.getOrNull()
            val next = written ?: runCatching { com.droiddeck.launcher.session.GameEnvironmentStore.read(appContext) }.getOrNull()
            com.droiddeck.launcher.stores.StoresState.post {
                config = next
                saving = false
            }
        }
    }

    companion object {
        private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "game-settings").apply { isDaemon = true }
        }
    }
}

@Composable
internal fun rememberGameSettings(scope: String): GameSettingsState {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember(scope) { GameSettingsState(appContext, scope) }
}

@Composable
private fun rememberGameLocaleSettings(game: com.droiddeck.launcher.frontend.Library.SteamGame): GameSettingsState {
    val scope = com.droiddeck.launcher.session.NoSteamLaunch.scope(game)
        ?: game.profileKey.takeIf { it.isNotBlank() && com.droiddeck.launcher.core.GameEnvironment.validScope(it) }
        ?: com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId.toString()
    return rememberGameSettings(scope)
}

@Composable
private fun GameSettingsCard(host: MenuHost, game: com.droiddeck.launcher.frontend.Library.SteamGame, state: GameSettingsState) {
    SettingCard(stringResource(R.string.game_settings_card), stringResource(if (state.noSteam) R.string.game_steam_without else R.string.game_steam_with), "card:$GAME_SETTINGS_MENU", Modifier.fillMaxSize()) {
        host.open = if (host.open == GAME_SETTINGS_MENU) null else GAME_SETTINGS_MENU
    }
    GameSettingsMenus(host, game, state)
}

@Composable
internal fun GameSettingsMenus(host: MenuHost, game: com.droiddeck.launcher.frontend.Library.SteamGame, state: GameSettingsState) {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val colors = MaterialTheme.colorScheme
    val scope = state.scope
    val current = state.config
    val noSteam = state.noSteam
    val fex = current?.let { runCatching { com.droiddeck.launcher.core.GameEnvironment.gameFexPreset(it, scope) }.getOrNull() }
    val sync = current?.let { runCatching { com.droiddeck.launcher.core.GameEnvironment.gameSync(it, scope) }.getOrNull() }
    val ready = current != null && !state.saving
    val launcher = game.library == com.droiddeck.launcher.frontend.Library.EPIC_LAUNCHER
    fun save(change: (android.content.Context) -> com.droiddeck.launcher.core.GameEnvironment.Config?) = state.save(change)
    val key = GAME_SETTINGS_MENU
    val fexKey = "game-settings-fex"
    val syncKey = "game-settings-sync"
    val syncLabels = mapOf(
        com.droiddeck.launcher.session.SessionPrefs.SYNC_NTSYNC to stringResource(R.string.sync_backend_ntsync),
        com.droiddeck.launcher.session.SessionPrefs.SYNC_FSYNC to stringResource(R.string.sync_backend_fsync),
        com.droiddeck.launcher.session.SessionPrefs.SYNC_ESYNC to stringResource(R.string.sync_backend_esync),
        com.droiddeck.launcher.session.SessionPrefs.SYNC_WINESERVER to stringResource(R.string.sync_backend_wineserver),
    )
    val appSync = syncLabels[com.droiddeck.launcher.session.SessionPrefs.syncBackend(appContext)]
    val useDefault = stringResource(R.string.comp_game_use_general)
    val generalFex = com.droiddeck.launcher.core.FexPreset.byId(com.droiddeck.launcher.session.SessionPrefs.fexPreset(appContext))
    val custom = stringResource(R.string.comp_game_fex_custom)
    val customSync = stringResource(R.string.game_sync_custom)
    val resetDone = stringResource(R.string.comp_game_reset_done, game.name)
    val resKey = "game-settings-res"
    val resolution = current?.let { com.droiddeck.launcher.core.GameEnvironment.gameResolution(it, scope) }
    val screen = remember { com.droiddeck.launcher.session.SessionDisplay.screenSize(com.droiddeck.launcher.session.SessionDisplay.panelSize(appContext)) }
    val matchScreen = stringResource(R.string.display_match_screen, screen.first, screen.second)
    val scaledLabels = com.droiddeck.launcher.core.GameResolution.scales.associateWith {
        stringResource(R.string.display_follow_screen_scaled, com.droiddeck.launcher.core.GameResolution.formatScale(it))
    }
    fun sizeLabel(size: Pair<Int, Int>) = "${size.first}×${size.second} · ${com.droiddeck.launcher.core.GameResolution.aspectLabel(size.first, size.second)}"
    fun resolutionLabel(choice: com.droiddeck.launcher.core.GameResolution.Choice?): String = when (choice) {
        null -> matchScreen
        is com.droiddeck.launcher.core.GameResolution.Scaled -> (scaledLabels[choice.scale]
            ?: "÷" + com.droiddeck.launcher.core.GameResolution.formatScale(choice.scale)) +
            " · " + sizeLabel(com.droiddeck.launcher.core.GameResolution.resolve(choice, screen))
        is com.droiddeck.launcher.core.GameResolution.Fixed -> sizeLabel(choice.width to choice.height)
    }
    fun pickResolution(choice: com.droiddeck.launcher.core.GameResolution.Choice?) {
        host.open = key
        save { com.droiddeck.launcher.session.GameEnvironmentStore.setGameResolution(it, scope, choice) }
    }
    var editResolution by remember(scope) { mutableStateOf(false) }
    val companionKey = "game-settings-companion"
    val companionRevision = com.droiddeck.launcher.companion.CompanionStore.revision.intValue
    val companions = remember(companionRevision, game.appId) {
        com.droiddeck.launcher.companion.CompanionStore.forGame(appContext, game.appId.toLong())
    }
    val companionOn = remember(companionRevision, game.appId) {
        com.droiddeck.launcher.companion.CompanionStore.enabledId(appContext, game.appId.toLong())
    }
    var companionBusy by remember(scope) { mutableStateOf<String?>(null) }
    val companionScope = androidx.compose.runtime.rememberCoroutineScope()
    fun pickCompanion(id: String?) {
        if (companionBusy != null) return
        companionBusy = companions.firstOrNull { it.manifest.id == id }?.manifest?.name ?: appContext.getString(R.string.companion_off)
        companionScope.launch {
            val failure = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.droiddeck.launcher.companion.CompanionStore.setEnabled(appContext, game.appId.toLong(), id) }.exceptionOrNull()
            }
            companionBusy = null
            failure?.let { android.widget.Toast.makeText(appContext, it.message ?: it.javaClass.simpleName, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
    val upKey = "game-settings-upscale"
    val upEngineKey = "game-settings-upscale-engine"
    val upSharpKey = "game-settings-upscale-sharp"
    val upRenderKey = "game-settings-upscale-render"
    val upscale = current?.let { com.droiddeck.launcher.core.GameUpscaler.choice(it, scope) }
    // Checked again each time this menu opens: the NPU can be switched on while the app runs (Odin 3 Portal).
    val npuHere = remember(host.open == key) { com.droiddeck.launcher.session.UpscaleComponent.npuArch() != null }
    // The chip's NPU is switched off now (Odin 3 Portal at stock): NPU engines stay listed, marked off, and run on the
    // GPU until it is switched on (droiddeck-game-env checks FastRPC again at each launch).
    val npuOff = remember(host.open == key) { !npuHere && com.droiddeck.launcher.session.UpscaleComponent.npuSwitchedOff() }
    val npuOffLabel = stringResource(R.string.game_upscaler_npu_off)
    // An NPU engine needs DroidDeck-Bionic (offered with Run without proot): the default engine where both are there.
    val npuDefault = remember(host.open == key) { npuDefaultHere(appContext, npuHere, npuOff) }
    val npuPrep = if (upscale != null && upscale.engine.npu && npuHere) rememberNpuPrep() else null
    val upFiles by com.droiddeck.launcher.session.UpscaleComponent.state.collectAsState()
    val modeLabels = mapOf(
        com.droiddeck.launcher.core.GameUpscaler.Mode.AUTO to stringResource(R.string.game_upscaler_auto),
        com.droiddeck.launcher.core.GameUpscaler.Mode.FSR_XESS to stringResource(R.string.game_upscaler_mode_fsr),
        com.droiddeck.launcher.core.GameUpscaler.Mode.DLSS to stringResource(R.string.game_upscaler_mode_dlss),
        com.droiddeck.launcher.core.GameUpscaler.Mode.NATIVE_FSR4 to stringResource(R.string.game_upscaler_mode_native),
    )
    val engineLabels = mapOf(
        com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_LITE_GPU to stringResource(R.string.game_upscaler_engine_fsr4_lite),
        com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_FULL_GPU to stringResource(R.string.game_upscaler_engine_fsr4_full),
        com.droiddeck.launcher.core.GameUpscaler.Engine.XESS to stringResource(R.string.game_upscaler_engine_xess),
        com.droiddeck.launcher.core.GameUpscaler.Engine.BASIC to stringResource(R.string.game_upscaler_engine_basic),
        com.droiddeck.launcher.core.GameUpscaler.Engine.SGSR2 to stringResource(R.string.game_upscaler_engine_sgsr2),
        com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_NPU to stringResource(R.string.game_upscaler_engine_fsr4_npu),
        com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_LITE_NPU to stringResource(R.string.game_upscaler_engine_fsr4_lite_npu),
    )
    val upOff = stringResource(R.string.game_upscaler_off)
    // Render sizes are labelled with real sizes: for the output this game last ran the upscaler at, else the game
    // resolution DroidDeck gives it.
    val renderOutput = remember(host.open == key, resolution, noSteam) {
        com.droiddeck.launcher.session.UpscaleComponent.lastOutput(appContext, scope)
            ?: com.droiddeck.launcher.session.UpscaleComponent.gameOutputGuess(appContext, current, scope)
    }
    val renderGame = stringResource(R.string.game_upscaler_render_game)
    val renderNames = mapOf(
        com.droiddeck.launcher.core.GameUpscaler.RenderSize.QUALITY to stringResource(R.string.game_upscaler_render_quality),
        com.droiddeck.launcher.core.GameUpscaler.RenderSize.BALANCED to stringResource(R.string.game_upscaler_render_balanced),
        com.droiddeck.launcher.core.GameUpscaler.RenderSize.PERFORMANCE to stringResource(R.string.game_upscaler_render_performance),
        com.droiddeck.launcher.core.GameUpscaler.RenderSize.ULTRA to stringResource(R.string.game_upscaler_render_ultra),
    )
    fun renderLabel(render: com.droiddeck.launcher.core.GameUpscaler.RenderSize?): String =
        render?.let { val (w, h) = it.size(renderOutput); "$w×$h · ${renderNames.getValue(it)}" } ?: renderGame
    val filesLabel = when (val f = upFiles) {
        is com.droiddeck.launcher.session.UpscaleComponent.State.Downloading -> stringResource(R.string.game_upscaler_files_downloading, (f.progress * 100).toInt())
        is com.droiddeck.launcher.session.UpscaleComponent.State.Failed -> stringResource(R.string.game_upscaler_files_failed, f.message)
        else -> if (upscale != null && com.droiddeck.launcher.session.UpscaleComponent.ready(appContext,
                com.droiddeck.launcher.session.UpscaleComponent.groups(upscale.engine, npuHere)))
            stringResource(R.string.game_upscaler_files_ready) else stringResource(R.string.game_upscaler_files_missing)
    }
    fun pickUpscale(choice: com.droiddeck.launcher.core.GameUpscaler.Choice?) =
        saveUpscaleChoice(appContext, scope, upscale, choice, npuHere, npuOff) { state.save(it) }
    AnchoredMenu(host.open == key, onDismiss = { if (host.open == key) host.open = null }, title = stringResource(R.string.game_settings_menu_title, game.name)) { first ->
        MenuItem(stringResource(R.string.game_no_steam_title), checked = noSteam, enabled = ready,
            detail = stringResource(R.string.game_no_steam_detail), focusRequester = first) {
            val on = !noSteam
            save { com.droiddeck.launcher.session.GameEnvironmentStore.setGameNoSteam(it, scope, on) }
        }
        if (noSteam) MenuItem(
            stringResource(R.string.game_res_title), checked = false, enabled = ready,
            detail = resolutionLabel(resolution),
            trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
        ) { host.open = resKey }
        if (!launcher) {
            val chosen = com.droiddeck.launcher.core.FexPreset.all.firstOrNull { it.id == fex }
            MenuItem(
                stringResource(R.string.fex_preset_title), checked = false, enabled = ready,
                detail = when {
                    fex == null -> "$useDefault · ${stringResource(generalFex.label)}"
                    chosen == null -> custom
                    else -> stringResource(chosen.label)
                },
                trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
            ) { host.open = fexKey }
            MenuItem(
                stringResource(R.string.sync_backend_title), checked = false, enabled = ready,
                detail = when (sync) {
                    null -> useDefault
                    com.droiddeck.launcher.core.GameEnvironment.CUSTOM_SYNC -> customSync
                    else -> syncLabels[sync]
                },
                trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
            ) { host.open = syncKey }
            MenuItem(
                stringResource(R.string.game_upscaler_title), checked = false, enabled = ready,
                detail = upscale?.let { modeLabels[it.mode] } ?: upOff,
                trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
            ) { host.open = upKey }
            if (upscale != null) {
                MenuItem(
                    stringResource(R.string.game_upscaler_engine), checked = false, enabled = ready,
                    detail = if (upscale.engine.npu && npuOff) "${engineLabels[upscale.engine]} · $npuOffLabel"
                        else engineLabels[com.droiddeck.launcher.core.GameUpscaler.effectiveEngine(upscale.engine, npuHere)],
                    trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
                ) { host.open = upEngineKey }
                MenuItem(
                    stringResource(R.string.game_upscaler_sharpness), checked = false, enabled = ready,
                    detail = stringResource(R.string.game_upscaler_sharpness_value, upscale.sharpness),
                    trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
                ) { host.open = upSharpKey }
                MenuItem(
                    stringResource(R.string.game_upscaler_render), checked = false, enabled = ready,
                    detail = renderLabel(upscale.render),
                    trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
                ) { host.open = upRenderKey }
                if (upscale.mode == com.droiddeck.launcher.core.GameUpscaler.Mode.DLSS || upscale.mode == com.droiddeck.launcher.core.GameUpscaler.Mode.AUTO) {
                    MenuItem(stringResource(R.string.game_upscaler_sigfix), checked = upscale.signatureFix, enabled = ready) {
                        pickUpscale(upscale.copy(signatureFix = !upscale.signatureFix))
                    }
                }
                MenuItem(stringResource(R.string.game_upscaler_files), checked = false, enabled = ready, detail = filesLabel) {
                    com.droiddeck.launcher.session.UpscaleComponent.ensure(appContext,
                        com.droiddeck.launcher.session.UpscaleComponent.groups(upscale.engine, npuHere)) { ok ->
                        if (ok) com.droiddeck.launcher.session.UpscaleNpuCache.afterFiles(appContext, prep = upscale.engine.npu && npuHere)
                    }
                }
                if (upscale.engine.npu && npuHere) {
                    MenuItem(npuPrepLabel(npuPrep), checked = false, enabled = ready && npuPrep?.running == null,
                        trailing = { NpuPrepPill(npuPrepButton(npuPrep), npuPrepFill(npuPrep)) }) {
                        com.droiddeck.launcher.session.UpscaleNpuCache.prepare(appContext)
                    }
                }
            }
        }
        if (companions.isNotEmpty()) MenuItem(
            stringResource(R.string.companion_game_setting), checked = false, enabled = companionBusy == null,
            detail = companionBusy ?: companions.firstOrNull { it.manifest.id == companionOn }?.manifest?.name ?: stringResource(R.string.companion_off),
            trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
        ) { host.open = companionKey }
        MenuItem(stringResource(R.string.game_settings_default), checked = false, enabled = ready,
            detail = stringResource(R.string.game_settings_default_detail)) {
            save {
                val failure = runCatching { com.droiddeck.launcher.session.GameProfileManager.reset(it, scope) }.exceptionOrNull()
                com.droiddeck.launcher.stores.StoresState.post {
                    android.widget.Toast.makeText(
                        it,
                        if (failure == null) resetDone else it.getString(R.string.comp_game_reset_failed, failure.message.orEmpty()),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
                null
            }
        }
    }
    AnchoredMenu(host.open == companionKey, onDismiss = { if (host.open == companionKey) host.open = null },
        title = stringResource(R.string.companion_game_setting)) { first ->
        (listOf<com.droiddeck.launcher.companion.CompanionStore.Installed?>(null) + companions).forEachIndexed { index, pkg ->
            MenuItem(pkg?.manifest?.name ?: stringResource(R.string.companion_off), checked = pkg?.manifest?.id == companionOn,
                enabled = companionBusy == null, focusRequester = if (index == 0) first else null) {
                host.open = key
                pickCompanion(pkg?.manifest?.id)
            }
        }
    }
    AnchoredMenu(host.open == upKey, onDismiss = { if (host.open == upKey) host.open = null }, title = stringResource(R.string.game_upscaler_title)) { first ->
        com.droiddeck.launcher.core.GameUpscaler.Mode.entries.forEachIndexed { index, mode ->
            MenuItem(modeLabels.getValue(mode), checked = upscale?.mode == mode, enabled = ready,
                focusRequester = if (index == 0) first else null) {
                host.open = key
                pickUpscale((upscale ?: com.droiddeck.launcher.core.GameUpscaler.Choice(mode, engine = defaultUpscaleEngine(npuDefault))).copy(mode = mode))
            }
            if (mode == com.droiddeck.launcher.core.GameUpscaler.Mode.AUTO) MenuItem(upOff, checked = upscale == null, enabled = ready) {
                host.open = key
                pickUpscale(null)
            }
        }
    }
    AnchoredMenu(host.open == upEngineKey, onDismiss = { if (host.open == upEngineKey) host.open = null }, title = stringResource(R.string.game_upscaler_engine)) { first ->
        // NPU engines are listed where the NPU works, and marked off where the chip's NPU is switched off; not on chips
        // without one.
        com.droiddeck.launcher.core.GameUpscaler.Engine.entries.filter { !it.npu || npuHere || npuOff }.forEachIndexed { index, engine ->
            MenuItem(engineLabels.getValue(engine), checked = upscale?.engine == engine, enabled = ready && upscale != null,
                detail = npuOffLabel.takeIf { engine.npu && npuOff },
                focusRequester = if (index == 0) first else null) {
                host.open = key
                upscale?.let { pickUpscale(it.copy(engine = engine)) }
            }
        }
    }
    AnchoredMenu(host.open == upRenderKey, onDismiss = { if (host.open == upRenderKey) host.open = null }, title = stringResource(R.string.game_upscaler_render)) { first ->
        MenuItem(renderGame, checked = upscale?.render == null, enabled = ready && upscale != null, focusRequester = first) {
            host.open = key
            upscale?.let { pickUpscale(it.copy(render = null)) }
        }
        com.droiddeck.launcher.core.GameUpscaler.RenderSize.entries.forEach { render ->
            MenuItem(renderLabel(render), checked = upscale?.render == render, enabled = ready && upscale != null) {
                host.open = key
                upscale?.let { pickUpscale(it.copy(render = render)) }
            }
        }
    }
    AnchoredMenu(host.open == upSharpKey, onDismiss = { if (host.open == upSharpKey) host.open = null }, title = stringResource(R.string.game_upscaler_sharpness)) { first ->
        com.droiddeck.launcher.core.GameUpscaler.sharpnessSteps.forEachIndexed { index, value ->
            MenuItem(stringResource(R.string.game_upscaler_sharpness_value, value), checked = upscale?.sharpness == value,
                enabled = ready && upscale != null, focusRequester = if (index == 0) first else null) {
                host.open = key
                upscale?.let { pickUpscale(it.copy(sharpness = value)) }
            }
        }
    }
    AnchoredMenu(host.open == resKey, onDismiss = { if (host.open == resKey) host.open = null }, title = stringResource(R.string.game_res_title)) { first ->
        MenuItem(matchScreen, checked = resolution == null, enabled = ready, focusRequester = first) { pickResolution(null) }
        com.droiddeck.launcher.core.GameResolution.scales.forEach { scale ->
            val choice = com.droiddeck.launcher.core.GameResolution.Scaled(scale)
            MenuItem(scaledLabels.getValue(scale), checked = resolution == choice, enabled = ready,
                detail = sizeLabel(com.droiddeck.launcher.core.GameResolution.resolve(choice, screen))) { pickResolution(choice) }
        }
        com.droiddeck.launcher.core.GameResolution.aspects.forEach { aspect ->
            val sizes = com.droiddeck.launcher.core.GameResolution.sizesFor(aspect, screen)
            MenuItem(aspect.label, checked = resolution in aspect.sizes, enabled = ready,
                detail = sizes.joinToString(" · ") { "${it.width}×${it.height}" },
                trailing = { Text("›", fontSize = 16.sp, color = colors.onSurfaceVariant) },
            ) { host.open = "$resKey-${aspect.label}" }
        }
        val fixed = resolution as? com.droiddeck.launcher.core.GameResolution.Fixed
        val customValue = fixed?.takeIf { f -> com.droiddeck.launcher.core.GameResolution.aspects.none { f in it.sizes } }
        MenuItem(
            if (customValue == null) stringResource(R.string.mode_res_custom) else stringResource(R.string.mode_res_custom_value, customValue.width, customValue.height),
            checked = customValue != null, enabled = ready,
            detail = customValue?.let { com.droiddeck.launcher.core.GameResolution.aspectLabel(it.width, it.height) },
        ) { editResolution = true }
    }
    com.droiddeck.launcher.core.GameResolution.aspects.forEach { aspect ->
        val aspectKey = "$resKey-${aspect.label}"
        AnchoredMenu(host.open == aspectKey, onDismiss = { if (host.open == aspectKey) host.open = null }, title = aspect.label) { first ->
            com.droiddeck.launcher.core.GameResolution.sizesFor(aspect, screen).forEachIndexed { index, size ->
                MenuItem("${size.width}×${size.height}", checked = resolution == size, enabled = ready,
                    focusRequester = if (index == 0) first else null) { pickResolution(size) }
            }
        }
    }
    if (editResolution) CustomResolutionDialog(
        (resolution as? com.droiddeck.launcher.core.GameResolution.Fixed)?.let { it.width to it.height },
        onSave = { value ->
            editResolution = false
            pickResolution(com.droiddeck.launcher.core.GameResolution.Fixed(value.first, value.second))
        },
        onDismiss = { editResolution = false },
    )
    AnchoredMenu(host.open == fexKey, onDismiss = { if (host.open == fexKey) host.open = null }, title = stringResource(R.string.fex_preset_title)) { first ->
        MenuItem(useDefault, checked = fex == null, enabled = ready, detail = stringResource(generalFex.label), focusRequester = first) {
            host.open = key
            save { com.droiddeck.launcher.session.GameEnvironmentStore.setGameFexPreset(it, scope, null) }
        }
        if (fex == com.droiddeck.launcher.core.GameEnvironment.CUSTOM_FEX_PRESET) {
            MenuItem(custom, checked = true, enabled = false) {}
        }
        com.droiddeck.launcher.core.FexPreset.all.forEach { option ->
            MenuItem(stringResource(option.label), checked = fex == option.id, enabled = ready, detail = stringResource(option.detail)) {
                host.open = key
                save { com.droiddeck.launcher.session.GameEnvironmentStore.setGameFexPreset(it, scope, option.id) }
            }
        }
    }
    AnchoredMenu(host.open == syncKey, onDismiss = { if (host.open == syncKey) host.open = null }, title = stringResource(R.string.sync_backend_title)) { first ->
        MenuItem(useDefault, checked = sync == null, enabled = ready, detail = appSync, focusRequester = first) {
            host.open = key
            save { com.droiddeck.launcher.session.GameEnvironmentStore.setGameSync(it, scope, null) }
        }
        if (sync == com.droiddeck.launcher.core.GameEnvironment.CUSTOM_SYNC) {
            MenuItem(customSync, checked = true, enabled = false) {}
        }
        com.droiddeck.launcher.core.GameEnvironment.syncBackends.forEach { option ->
            MenuItem(syncLabels.getValue(option), checked = sync == option, enabled = ready) {
                host.open = key
                save { com.droiddeck.launcher.session.GameEnvironmentStore.setGameSync(it, scope, option) }
            }
        }
    }
}

internal const val GAME_SETTINGS_MENU = "game-settings"

@Composable
private fun StoreLaunchCard(host: MenuHost, folder: java.io.File, store: com.droiddeck.launcher.stores.Store) {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var sidecar by remember(folder) { mutableStateOf(com.droiddeck.launcher.stores.StoreGameSidecar.read(folder)) }
    val options = sidecar?.epic ?: com.droiddeck.launcher.stores.EpicOptions()
    val epic = store == com.droiddeck.launcher.stores.Store.EPIC
    val key = "store-" + store.id
    val value = if (!epic) stringResource(when {
        !com.droiddeck.launcher.stores.gog.GogComet.enabled(appContext) || sidecar?.achievements == false -> R.string.gog_achievements_off
        com.droiddeck.launcher.stores.gog.GogComet.status == "sign-in-needed" -> R.string.gog_achievements_signin
        com.droiddeck.launcher.stores.gog.GogComet.status in listOf("service-unavailable", "credentials-unavailable", "not-installed") -> R.string.gog_achievements_unavailable
        com.droiddeck.launcher.stores.gog.GogComet.status == "uploaded" -> R.string.gog_achievements_uploaded
        com.droiddeck.launcher.stores.gog.GogComet.status == "pending-upload" || com.droiddeck.launcher.stores.gog.GogComet.status == "unlocked-locally" -> R.string.gog_achievements_pending
        else -> R.string.gog_achievements_on
    }) else buildList {
        if (epic && options.offline) add(stringResource(R.string.epic_card_offline))
        else if (epic && options.eos) add(stringResource(R.string.epic_card_eos))
    }.ifEmpty { listOf(stringResource(R.string.epic_card_none)) }.joinToString(" · ")
    fun set(change: (com.droiddeck.launcher.stores.EpicOptions) -> com.droiddeck.launcher.stores.EpicOptions) {
        Thread({
            val written = runCatching { com.droiddeck.launcher.stores.StoreGameSidecar.updateEpic(folder, change) }
                .onFailure { android.util.Log.w("EpicLaunchCard", "could not write ${folder.name}: ${it.message}") }.getOrNull()
            if (written != null) android.util.Log.i("EpicLaunchCard", "epic options ${written.id} eos=${written.epic.eos} offline=${written.epic.offline}")
            else android.util.Log.w("EpicLaunchCard", "epic options not saved for ${folder.name}")
            com.droiddeck.launcher.stores.StoresState.post { sidecar = written ?: com.droiddeck.launcher.stores.StoreGameSidecar.read(folder) }
        }, "epic-options").start()
    }
    SettingCard(store.shortLabel, value, "card:$key", Modifier.fillMaxSize()) {
        host.open = if (host.open == key) null else key
    }
    AnchoredMenu(host.open == key, onDismiss = { if (host.open == key) host.open = null }, title = store.shortLabel) { first ->
        if (!epic) {
            MenuItem(stringResource(R.string.gog_achievements), checked = sidecar?.achievements != false, focusRequester = first,
                detail = if (!com.droiddeck.launcher.stores.gog.GogComet.enabled(appContext)) stringResource(R.string.gog_achievements_enable_store) else null) {
                val on = sidecar?.achievements == false
                Thread({
                    val written = runCatching { com.droiddeck.launcher.stores.StoreGameSidecar.updateAchievements(folder, on) }.getOrNull()
                    com.droiddeck.launcher.stores.StoresState.post { sidecar = written ?: sidecar }
                }, "gog-game-achievements").start()
            }
        }
        if (epic) {
            MenuItem(stringResource(R.string.epic_eos), checked = options.eos, focusRequester = first) { set { it.copy(eos = !it.eos) } }
            MenuItem(stringResource(R.string.epic_offline), checked = options.offline) { set { it.copy(offline = !it.offline) } }
        }
        if (epic) {
        MenuItem(stringResource(R.string.epic_resolve), checked = false) {
            host.open = null
            runCatching {
                appContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(com.droiddeck.launcher.stores.epic.EpicLogin.ACCOUNT_SIGN_IN_URL)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        }
    }
}

@Composable
private fun SettingCard(label: String, value: String, id: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, Motion.sp(0.5f, Spring.StiffnessMedium), label = "cardScale")
    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = modifier.paneItem(id)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .then(if (LocalGlass.current != null) Modifier.glass(Shape14, if (hot) 0.04f else 0f) else Modifier.clip(Shape14).background(colors.surface).then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.10f)) else Modifier))
            .glideBorder(hot, Shape14, pal.signal, if (LocalGlass.current != null) Color.Transparent else pal.line2)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
            .controllerConfirm(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(label, fontSize = 13.sp, color = if (hot) pal.signal else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LanguageRow(host: MenuHost, chosen: String, onPick: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val systemName = AppLanguage.displayName(AppLanguage.system(context))
    val systemLabel = stringResource(R.string.setup_language_system, systemName)
    SettingsRow(stringResource(R.string.setup_language), stringResource(R.string.setup_language_hint)) {
        Box {
            ValueChip(if (chosen == AppLanguage.SYSTEM) stringResource(R.string.setup_language_system_short) else AppLanguage.nativeName(chosen),
                host.open == "language") { host.open = if (host.open == "language") null else "language" }
            AnchoredMenu(host.open == "language", onDismiss = { if (host.open == "language") host.open = null }, title = stringResource(R.string.setup_language)) { firstItemFocus ->
                MenuItem(systemLabel, checked = chosen == AppLanguage.SYSTEM, focusRequester = firstItemFocus) {
                    host.open = null
                    onPick(AppLanguage.SYSTEM)
                }
                AppLanguage.supported.forEach { tag ->
                    MenuItem(AppLanguage.nativeName(tag), checked = chosen == tag) {
                        host.open = null
                        onPick(tag)
                    }
                }
            }
        }
    }
}

@Composable
private fun RgbSpeedRow() {
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    SliderRow(stringResource(R.string.theme_rgb_speed), stringResource(R.string.theme_rgb_speed_hint), Themes.rgbSpeed, 1..Themes.RGB_SPEEDS) { Themes.setRgbSpeed(ctx, it) }
}

@Composable
private fun HighlightColorRow() {
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val highlight = Themes.trueBlackHighlight
    var picking by remember { mutableStateOf(false) }
    val label = stringResource(R.string.theme_true_black_highlight)
    SettingsRow(label, stringResource(R.string.theme_true_black_highlight_hint)) { ColorCube(androidx.compose.ui.graphics.Color(highlight), label) { picking = true } }
    if (picking) ColorPickerDialog(label, highlight, onDismiss = { picking = false }) { argb -> Themes.setTrueBlackHighlight(ctx, argb) }
}

@Composable
private fun GradientColorRows(host: MenuHost) {
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    if (Themes.systemColors != null) {
        ToggleRow(
            host, "gradient-system", stringResource(R.string.theme_gradient_system), stringResource(R.string.theme_gradient_system_hint),
            Themes.gradientFromSystem,
        ) { Themes.setGradientFromSystem(ctx, it) }
        if (Themes.gradientFromSystem) return
    }
    val (primary, secondary) = Themes.gradientColors
    var picking by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val primaryLabel = stringResource(R.string.theme_gradient_primary)
    val secondaryLabel = stringResource(R.string.theme_gradient_secondary)
    SettingsRow(primaryLabel, null) { ColorCube(androidx.compose.ui.graphics.Color(primary), primaryLabel) { picking = 1 } }
    SettingsRow(secondaryLabel, null) { ColorCube(androidx.compose.ui.graphics.Color(secondary), secondaryLabel) { picking = 2 } }
    if (picking != 0) ColorPickerDialog(
        if (picking == 1) primaryLabel else secondaryLabel, if (picking == 1) primary else secondary,
        onDismiss = { picking = 0 },
    ) { argb ->
        if (picking == 1) Themes.setGradient(ctx, argb, secondary) else Themes.setGradient(ctx, primary, argb)
    }
}

@Composable
private fun CustomColorRows() {
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val colors = Themes.customColors
    var picking by remember { mutableStateOf<String?>(null) }

    SettingsRow(stringResource(R.string.theme_custom_rgb), stringResource(R.string.theme_custom_rgb_hint)) {
        ToggleSwitch(Themes.customRgbEnabled, label = stringResource(R.string.theme_custom_rgb)) {
            Themes.setCustomRgbEnabled(ctx, it)
        }
    }
    if (Themes.customRgbEnabled) RgbSpeedRow()

    val rows = listOf(
        Triple("background", stringResource(R.string.theme_custom_background), colors.background),
        Triple("surface", stringResource(R.string.theme_custom_surface), colors.surface),
        Triple("surfaceVariant", stringResource(R.string.theme_custom_surface_variant), colors.surfaceVariant),
        Triple("line", stringResource(R.string.theme_custom_line), colors.line),
        Triple("line2", stringResource(R.string.theme_custom_line2), colors.line2),
        Triple("onBackground", stringResource(R.string.theme_custom_on_background), colors.onBackground),
        Triple("onSurfaceVariant", stringResource(R.string.theme_custom_on_surface_variant), colors.onSurfaceVariant),
        Triple("primary", stringResource(R.string.theme_custom_primary), colors.primary),
        Triple("onPrimary", stringResource(R.string.theme_custom_on_primary), colors.onPrimary),
        Triple("signal", stringResource(R.string.theme_custom_signal), colors.signal),
        Triple("good", stringResource(R.string.theme_custom_good), colors.good),
        Triple("error", stringResource(R.string.theme_custom_error), colors.error),
        Triple("warning", stringResource(R.string.theme_custom_warning), colors.warning),
    )

    rows.forEach { (key, label, argb) ->
        val rgbDriven = Themes.customRgbEnabled && (key == "primary" || key == "onPrimary" || key == "signal")
        SettingsRow(label, if (rgbDriven) stringResource(R.string.theme_custom_rgb_locked) else null) {
            if (rgbDriven) {
                Text(stringResource(R.string.theme_custom_rgb))
            } else {
                ColorCube(Color(argb), label) { picking = key }
            }
        }
    }

    val selected = rows.firstOrNull { it.first == picking }
    if (selected != null) {
        ColorPickerDialog(
            selected.second,
            selected.third,
            onDismiss = { picking = null },
        ) { argb ->
            Themes.setCustomColor(ctx, selected.first, argb)
        }
    }
}

@Composable
internal fun OnboardingCard(limitBlocks: Boolean = false, onSetUpLimit: () -> Unit = {}) {
    val active by com.droiddeck.launcher.session.Onboarding.active.collectAsState()
    val failed by com.droiddeck.launcher.session.Onboarding.failed.collectAsState()
    val facts by com.droiddeck.launcher.session.Onboarding.facts.collectAsState()
    val rows = com.droiddeck.launcher.session.Onboarding.rows(active, failed, facts)
    val firstRun by com.droiddeck.launcher.session.Onboarding.firstRun.collectAsState()
    val settling = firstRun && com.droiddeck.launcher.session.Onboarding.pending(rows)
    if (!settling) return
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val overall = com.droiddeck.launcher.session.Onboarding.overall(rows)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.onboarding_title), fontSize = 17.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
            Text(stringResource(R.string.onboarding_summary, overall), fontSize = 13.sp, color = colors.onSurfaceVariant)
            LinearProgressIndicator(progress = { overall / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(4.dp))
        }
        rows.forEach { row ->
            Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
            Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(when (row.step) {
                            com.droiddeck.launcher.session.Onboarding.Step.RUNTIME -> R.string.onboarding_step_runtime
                            com.droiddeck.launcher.session.Onboarding.Step.PROTON -> R.string.onboarding_step_proton
                            com.droiddeck.launcher.session.Onboarding.Step.STEAM -> R.string.onboarding_step_steam
                        }),
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground,
                    )
                    val detail = when (row.state) {
                        com.droiddeck.launcher.session.Onboarding.State.ACTIVE -> row.label.orEmpty()
                        com.droiddeck.launcher.session.Onboarding.State.FAILED -> stringResource(R.string.onboarding_failed)
                        com.droiddeck.launcher.session.Onboarding.State.WAITING -> stringResource(R.string.onboarding_waiting)
                        com.droiddeck.launcher.session.Onboarding.State.DONE -> stringResource(R.string.onboarding_done)
                    }
                    Text(detail, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (row.state == com.droiddeck.launcher.session.Onboarding.State.ACTIVE) {
                        if (row.percent >= 0) LinearProgressIndicator(progress = { row.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp))
                        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp))
                    }
                }
            }
        }
        if (limitBlocks) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
            Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.setup_limit), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                    Text(stringResource(R.string.onboarding_limit_reason), fontSize = 13.sp, color = colors.onSurfaceVariant)
                }
                PrimaryButton(stringResource(R.string.onboarding_limit_action), compact = true, onClick = onSetUpLimit)
            }
        }
    }
}
