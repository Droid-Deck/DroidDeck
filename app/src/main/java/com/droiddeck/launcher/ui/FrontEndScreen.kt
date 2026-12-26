package com.droiddeck.launcher.ui

import androidx.compose.ui.input.pointer.pointerInput
import java.io.File
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import android.provider.Settings
import android.view.Display
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import com.droiddeck.launcher.HomeApp
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.PhantomProcessLimit
import com.droiddeck.launcher.core.PhantomProcessStatus
import com.droiddeck.launcher.session.FullscreenMode
import com.droiddeck.launcher.session.SessionPrefs
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull

class FrontEndState(
    val installed: String?,
    val ready: Boolean,
    val available: String?,
    val busy: Boolean,
    val stage: String,
    val percent: Int,
    val desktopInstalled: Boolean,
    val desktopPresent: Boolean = desktopInstalled,
    val offlineAccount: String?,
    val offlineManually: Boolean = false,
    val offlineMode: com.droiddeck.launcher.session.OfflineMode.Mode = com.droiddeck.launcher.session.OfflineMode.Mode.AUTO,
    val frameGenLabel: String,
    val romsDir: String?,
    val logsEnabled: Boolean,
    val enhancedDiagnosticsArmed: Boolean = false,
    val gameDebugLogsEnabled: Boolean = false,
    val gameDebugLogsNeedsRestart: Boolean = false,
    val vacDiagnostics: Boolean = false,
    val agentCommands: Boolean = false,
    val graphicsLogs: Boolean = false,
    val buildWatermark: Boolean = true,
    val steamGpuDrawing: Boolean = false,
    val bridgeFellBack: Boolean = false,
    val bridgeFellBackMemory: Boolean = false,
    val clearCachedApps: Boolean = false,
    val adbPaired: Boolean = false,
    val backgroundAppLimit: Int = -1,
    val tpUbwcMode: String? = null,
    val tpUbwcRestartRequired: Boolean = false,
    val canRestartApp: Boolean = false,
    val steamGames: List<Library.SteamGame>,
    val steamGamesX64: Boolean = false,
    val emulators: List<Library.Emulator>,
    val running: String?,
    val frozenSessions: List<FrozenEntry> = emptyList(),
    val sessionSnapshots: Boolean = false,
    val frameGen: FrameGen.Mode = FrameGen.Mode.OFF,
    val lossless: Lossless.State = Lossless.State.NONE,
    val shortcutPicker: Boolean = false,
    val preparingGames: Set<String> = emptySet(),
    val shortcutLibraryScanning: Boolean = false,
    val gameSyncFolder: String? = null,
    val pageKey: String? = null,
    val theme: String = Themes.GRAPHITE,
    val language: String = "",
    val appScale: Int = com.droiddeck.launcher.core.AppUiPrefs.DEFAULT_SCALE,
    val isHomeApp: Boolean = false,
    val homeScreenEnabled: Boolean = false,
    val defaultHomeLabel: String? = null,
    val integration: com.droiddeck.launcher.core.SteamIntegration.State = com.droiddeck.launcher.core.SteamIntegration.State(),
    val integrationFocus: SteamIntegrationFocusRequest? = null,
    val androidApps: List<HomeApp.LaunchableApp> = emptyList(),
    val secondScreenDisplays: List<SecondScreenDisplay> = emptyList(),
    val ownScreen: SecondScreenDisplay? = null,
    val dualScreen: Boolean = false,
    val dualScreenDevice: Boolean = false,
    val dualScreenMode: String = com.droiddeck.launcher.input.DualScreen.MODE_AUTO,
    val dualScreenSessions: String = com.droiddeck.launcher.input.DualScreen.MODE_AUTO,
    val dualScreenControls: Boolean = true,
    val androidTextFieldKeyboard: Boolean = false,
    val packages: List<PackageRow>? = null,
    val packageCatalogLoading: Boolean = false,
    val packageBusyId: String? = null,
    val packageStage: String? = null,
    val packagePercent: Int = -1,
    val sessionRunning: Boolean = false,
    val battleNetInstalled: Boolean = false,
    val removalPending: Boolean = false,
    val runtimeActionsBlocked: Boolean = false,
    val backActionsInverted: Boolean = false,
    val buildLabel: String = "local",
    val oscMode: String = SessionPrefs.OSC_AUTO,
    val controller: com.droiddeck.launcher.input.ControllerPrefs.Settings? = null,
    val phantomProcessStatus: PhantomProcessStatus = PhantomProcessStatus.NOT_APPLICABLE,
    val adreno: Boolean = true,
    val vkBridge: Boolean = false,
    val venus: Boolean = false,
    val venusHostVulkan: String? = null,
    val vkBridgeSafe: Boolean = true,
    val bridgeProtonDxvk: Boolean = false,
    val showPhantomGate: Boolean = false,
    val orientation: Int = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
    val launcherOrientation: Int = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER,
    val homePage: String = com.droiddeck.launcher.core.AppUiPrefs.HOME_PAGE_STEAM,
    val launcherFullscreenMode: FullscreenMode = FullscreenMode.ALWAYS,
    val sessionFullscreenMode: FullscreenMode = FullscreenMode.ALWAYS,
    val launcherFrost: Boolean = false,
    val frostWallpaper: Boolean = true,
    val frostCards: Boolean = true,
    val frostTransparency: Int = FROST_WALLPAPER_DEFAULT,
    val frostCardTransparency: Int = FROST_DEFAULT,
    val frostSupported: Boolean = false,
    val controllerHaptics: Boolean = true,
    val downloadSource: String = DownloadSource.MODE_AUTO,
    val downloadMirror: String = "",
    val downloadPrefix: String = "",
    val downloadProxy: String = "",
    val animationsEnabled: Boolean = true,
    val lowStorageWarning: Boolean = true,
    val launcherIcon: String = com.droiddeck.launcher.LauncherIcon.DARK,
    val soundtracksEnabled: Boolean = true,
    val soundtracksIngame: Boolean = false,
    val soundtracks: List<Library.SteamGame> = emptyList(),
    val soundtracksLoaded: Boolean = true,
    val gameStoresSpeedTier: String = "fast",
    val navigate: String? = null,
    val addedGamesArt: Boolean = true,
    val sgdbUserKey: Boolean = false,
    val storesShowMature: Boolean = false,
    val storesSort: String = SessionPrefs.STORES_SORTS.first(),
    val storesView: String = SessionPrefs.DEFAULT_STORES_VIEW,
    val storeDownloadsActive: Int = 0,
    val updates: UpdatesState = UpdatesState(),
)

class FrontEndActions(
    val onPlay: () -> Unit,
    val onPlaySteamVr: () -> Unit = {},
    val onPlayDesktopUi: () -> Unit,
    val onSteamUrl: (String) -> Unit = {},
    val onSteamGame: (Library.SteamGame) -> Unit,
    val onStoreGame: (com.droiddeck.launcher.stores.Store, String) -> Unit = { _, _ -> },
    val onGameShortcut: (Library.SteamGame) -> Unit = {},
    val onExportGameFile: (Library.SteamGame) -> Unit = {},
    val onSyncGameFiles: () -> Unit = {},
    val onAddGameExe: (path: String) -> Unit = {},
    val onAddedGamesChanged: (folders: List<String>) -> Unit = {},
    val onSteamGameArtChanged: (appId: Int) -> Unit = {},
    val onAddedGameRemoved: (folder: String, appId: Long?, name: String) -> Unit = { _, _, _ -> },
    val onGameRemoved: (Library.SteamGame) -> Unit = {},
    val onAddedGamesArt: (Boolean) -> Unit = {},
    val onSgdbKey: (String) -> Unit = {},
    val onStopGameFileSync: () -> Unit = {},
    val onCopyGameLink: (Library.SteamGame) -> Unit = {},
    val onEpicLauncher: () -> Unit = {},
    val onUninstallEpicLauncher: () -> Unit = {},
    val onDesktop: () -> Unit,
    val onEmulator: (Library.Emulator) -> Unit,
    val onFlatpakApp: (String, String) -> Unit = { _, _ -> },
    val onUserApp: (com.droiddeck.launcher.runtime.UserApps.App) -> Unit = {},
    val onUserAppShortcut: (com.droiddeck.launcher.runtime.UserApps.App) -> Unit = {},
    val onBattleNet: () -> Unit = {},
    val onRom: (Library.Rom) -> Unit,
    val onResume: () -> Unit,
    val onThawSlot: (String) -> Unit = {},
    val onDiscardSlot: (String) -> Unit = {},
    val onSessionSnapshots: (Boolean) -> Unit = {},
    val onSteamSettings: () -> Unit,
    val onDesktopSettings: () -> Unit,
    val modeSheet: @Composable (mode: String, tab: String, extras: SheetExtras) -> Unit = { _, _, _ -> },
    val onRemoveDesktop: () -> Unit = {},
    val onInstallPackage: (String) -> Unit,
    val onRemovePackage: (String) -> Unit,
    val onRuntime: () -> Unit,
    val onVkBridge: (Boolean) -> Unit = {},
    val onVenus: (Boolean) -> Unit = {},
    val onVkBridgeSafe: (Boolean) -> Unit = {},
    val onBridgeProtonDxvk: (Boolean) -> Unit = {},
    val onFrameGenPick: (FrameGen.Mode) -> Unit,
    val onProtons: () -> Unit,
    val onComponents: (focusContent: Boolean) -> Unit,
    val onGameComponents: (Library.SteamGame) -> Unit = { onComponents(true) },
    val onComponentsTab: (String) -> Unit = {},
    val onSaveImport: (Library.SteamGame) -> Unit = {},
    val onAddonImport: (Library.SteamGame, com.droiddeck.launcher.runtime.WowAddons.Target) -> Unit = { _, _ -> },
    val onAddonDelete: (com.droiddeck.launcher.runtime.WowAddons.Target, String) -> Unit = { _, _ -> },
    val onSaveExport: (Library.SteamGame, com.droiddeck.launcher.session.GameSaves.Layout) -> Unit = { _, _ -> },
    val onPerformance: () -> Unit,
    val performancePanel: @Composable (memory: @Composable () -> Unit) -> Unit = { memory -> memory() },
    val onRoms: () -> Unit,
    val onFiles: () -> Unit,
    val onBrowseFiles: (File) -> Unit = {},
    val onLogs: () -> Unit,
    val onEnhancedDiagnostics: () -> Unit = {},
    val onGameDebugLogs: () -> Unit = {},
    val onVacDiagnostics: () -> Unit = {},
    val onAgentCommands: () -> Unit = {},
    val onGraphicsLogs: () -> Unit = {},
    val onBuildWatermark: () -> Unit = {},
    val onSteamGpuDrawing: () -> Unit = {},
    val onClearCachedApps: (Boolean) -> Unit = {},
    val onTpUbwcMode: (String) -> Unit = {},
    val onRestartApp: () -> Unit = {},
    val onBackgroundAppLimit: (Int) -> Unit = {},
    val onShareLogs: () -> Unit = {},
    val onShareSessionLog: (File) -> Unit = {},
    val onSaveSessionLog: (File) -> Unit = {},
    val onDeleteSessionLog: (File, () -> Unit) -> Unit = { _, done -> done() },
    val onClearLogs: (() -> Unit) -> Unit = {},
    val onResetSettings: () -> Unit = {},
    val onOfflineMode: (com.droiddeck.launcher.session.OfflineMode.Mode) -> Unit = {},
    val onPageBack: () -> Unit = {},
    val onTheme: (String) -> Unit = {},
    val onLanguage: (String) -> Unit = {},
    val onAppScale: (Int) -> Unit = {},
    val onLauncherIcon: (String) -> Unit = {},
    val onOrientation: (Int) -> Unit = {},
    val onLauncherOrientation: (Int) -> Unit = {},
    val onHomePage: (String) -> Unit = {},
    val onLauncherFullscreenMode: (FullscreenMode) -> Unit = {},
    val onSessionFullscreenMode: (FullscreenMode) -> Unit = {},
    val onLauncherFrost: (Boolean) -> Unit = {},
    val onFrostWallpaper: (Boolean) -> Unit = {},
    val onFrostCards: (Boolean) -> Unit = {},
    val onFrostTransparency: (Int) -> Unit = {},
    val onFrostCardTransparency: (Int) -> Unit = {},
    val onControllerHaptics: (Boolean) -> Unit = {},
    val onAnimationsEnabled: (Boolean) -> Unit = {},
    val onLowStorageWarning: (Boolean) -> Unit = {},
    val onDualScreenMode: (String) -> Unit = {},
    val onDualScreenSessions: (String) -> Unit = {},
    val onDualScreenControls: (Boolean) -> Unit = {},
    val onAndroidTextFieldKeyboard: (Boolean) -> Unit = {},
    val onDownloadSource: (String) -> Unit = {},
    val onDownloadMirror: (String) -> Unit = {},
    val onDownloadPrefix: (String) -> Unit = {},
    val onDownloadProxy: (String) -> Unit = {},
    val onSoundtracksIngame: (Boolean) -> Unit = {},
    val onSoundtrackAdded: (java.io.File) -> Unit = {},
    val onSoundtracksChanged: () -> Unit = {},
    val onSoundtrackRemoved: (Library.SteamGame) -> Unit = {},
    val onGameStoresSpeedTier: (String) -> Unit = {},
    val onNavigated: () -> Unit = {},
    val onStoresShowMature: (Boolean) -> Unit = {},
    val onStoresSort: (String) -> Unit = {},
    val onStoresView: (String) -> Unit = {},
    val onLibraryChanged: () -> Unit = {},
    val onHomeApp: () -> Unit = {},
    val onHomeScreen: (Boolean) -> Unit = {},
    val onAppIconsChanged: () -> Unit = {},
    val onIntegration: (com.droiddeck.launcher.core.SteamIntegration.Feature) -> Unit = {},
    val onIntegrationAppInfo: () -> Unit = {},
    val onIntegrationLocation: () -> Unit = {},
    val onAndroidApp: (HomeApp.LaunchableApp, Int?) -> Unit = { _, _ -> },
    val onBackActionsInverted: (Boolean) -> Unit = {},
    val onRefreshPhantomStatus: () -> Unit = {},
    val onOpenDeveloperOptions: (Int?) -> Unit = {},
    val onSetPhantomProcessLimit: (Boolean, (String?) -> Unit) -> Unit,
    val onCopyPhantomCommand: (Boolean) -> Unit = {},
    val onDismissPhantomGate: () -> Unit = {},
    val onStartWirelessAdbPairing: (Boolean?) -> Unit = {},
    val onStartPairingGuide: (Int?, Boolean) -> Boolean = { _, _ -> false },
    val onShowPhantomGate: () -> Unit = {},
    val onQueuePlaySteam: () -> Unit = {},
    val onEnsureNotifications: ((Boolean) -> Unit) -> Unit = { it(true) },
    val controller: ControllerActions? = null,
    val updates: UpdatesActions = UpdatesActions(),
)

internal object Motion {
    var scale by mutableStateOf(1f)
        private set
    fun refresh(context: android.content.Context) {
        scale = if (SessionPrefs.animationsEnabled(context))
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        else 0f
    }
    val Ease = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
    fun ms(base: Int) = (base * scale).roundToInt()
    fun <T> tw(base: Int, delay: Int = 0, easing: Easing = Ease): FiniteAnimationSpec<T> = if (scale == 0f) snap() else tween(base, delay, easing)
    fun <T> sp(damping: Float = 0.7f, stiffness: Float = Spring.StiffnessMediumLow): FiniteAnimationSpec<T> =
        if (scale == 0f) snap() else spring(damping, stiffness)
}

internal val Shape12 = RoundedCornerShape(12.dp)

internal fun hueOf(name: String) = (name.hashCode().toUInt() % 360u).toFloat()

internal fun tint(h: Float, s: Float = 0.7f, v: Float = 0.58f) = Color.hsv(h, s, v)

internal fun artBrush(h: Float) = Brush.linearGradient(listOf(tint(h), tint((h + 32f) % 360f, 0.65f, 0.30f), tint((h + 64f) % 360f, 0.6f, 0.14f)))

@Composable
internal fun Rise(i: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val state = remember { MutableTransitionState(false) }.apply { targetState = true }
    AnimatedVisibility(
        visibleState = state, modifier = modifier,
        enter = fadeIn(Motion.tw(450, i * 60)) + slideInVertically(Motion.tw(450, i * 60)) { it / 3 },
        exit = fadeOut(Motion.tw(120)),
        label = "rise",
    ) { content() }
}

@Composable
internal fun Modifier.shine(trigger: Boolean, strength: Float = 0.22f): Modifier {
    val x = remember { Animatable(-1f) }
    LaunchedEffect(trigger) { if (trigger) { x.snapTo(-1f); x.animateTo(1f, Motion.tw(800)) } }
    return drawWithContent {
        drawContent()
        val p = x.value
        if (p > -1f && p < 1f) {
            val w = size.width
            val c = w * 0.5f + p * w * 0.9f
            drawRect(
                Brush.linearGradient(
                    listOf(Color.Transparent, Color.White.copy(alpha = strength), Color.Transparent),
                    start = Offset(c - w * 0.35f, 0f), end = Offset(c + w * 0.35f, size.height),
                ),
            )
        }
    }
}

internal val LocalRailPage = androidx.compose.runtime.compositionLocalOf { false }

private class RailTurn(var bottom: Boolean) {
    var focused: String? = null
    var page: Pair<String, String?>? = null
    var shown: Pair<String, String?>? = null
}

internal enum class FrontFocusSlot { PRIMARY, FIRST_TILE, ITEM, RAIL }

internal class FrontFocus {
    val rail = HashMap<String, FocusRequester>()
    val primary = FocusRequester()
    var primaryAttached by mutableStateOf(0)
    var focusedRail by mutableStateOf<String?>(null)
    fun railFor(key: String): FocusRequester = rail.getOrPut(key) { FocusRequester() }
    val railAttached = HashMap<String, Int>()
    fun railEntry(key: String): FocusRequester = if ((railAttached[key] ?: 0) > 0) railFor(key) else FocusRequester.Default
    val items = HashMap<String, FocusRequester>()
    val attached = HashMap<String, Int>()
    var last by mutableStateOf<String?>(null)
    val firstTile = FocusRequester()
    var firstTileAttached = 0
    fun adjust(slot: FrontFocusSlot, key: String, delta: Int) {
        when (slot) {
            FrontFocusSlot.PRIMARY -> primaryAttached = (primaryAttached + delta).coerceAtLeast(0)
            FrontFocusSlot.FIRST_TILE -> firstTileAttached = (firstTileAttached + delta).coerceAtLeast(0)
            FrontFocusSlot.ITEM -> {
                val next = (attached[key] ?: 0) + delta
                if (next > 0) attached[key] = next else attached.remove(key)
            }
            FrontFocusSlot.RAIL -> {
                val next = (railAttached[key] ?: 0) + delta
                if (next > 0) railAttached[key] = next else railAttached.remove(key)
            }
        }
    }
    fun paneEntry(): FocusRequester {
        val id = last
        return when {
            id == PRIMARY && primaryAttached > 0 -> primary
            id != null && id != PRIMARY && (attached[id] ?: 0) > 0 -> items[id] ?: FocusRequester.Default
            primaryAttached > 0 -> primary
            else -> FocusRequester.Default
        }
    }
    companion object { const val PRIMARY = "\u0000primary" }
}

// Placed after focusRequester() so attach runs after the requester registers and detach runs
// before it unregisters, synchronously inside LayoutNode detach prior to FocusInvalidationManager.
internal fun Modifier.frontFocusAttach(focus: FrontFocus, slot: FrontFocusSlot, key: String = ""): Modifier =
    this then FrontFocusAttachElement(focus, slot, key)

private data class FrontFocusAttachElement(
    val focus: FrontFocus,
    val slot: FrontFocusSlot,
    val key: String,
) : androidx.compose.ui.node.ModifierNodeElement<FrontFocusAttachNode>() {
    override fun create() = FrontFocusAttachNode(focus, slot, key)
    override fun update(node: FrontFocusAttachNode) = node.rebind(focus, slot, key)
    override fun androidx.compose.ui.platform.InspectorInfo.inspectableProperties() {
        name = "frontFocusAttach"
        properties["slot"] = slot
        properties["key"] = key
    }
}

private class FrontFocusAttachNode(
    private var focus: FrontFocus,
    private var slot: FrontFocusSlot,
    private var key: String,
) : Modifier.Node() {
    private var counted = false

    override fun onAttach() {
        if (!counted) {
            focus.adjust(slot, key, 1)
            counted = true
        }
    }

    override fun onDetach() {
        if (counted) {
            focus.adjust(slot, key, -1)
            counted = false
        }
    }

    fun rebind(nextFocus: FrontFocus, nextSlot: FrontFocusSlot, nextKey: String) {
        if (focus === nextFocus && slot == nextSlot && key == nextKey) return
        if (counted) focus.adjust(slot, key, -1)
        focus = nextFocus
        slot = nextSlot
        key = nextKey
        if (counted) focus.adjust(slot, key, 1)
    }
}

@Composable
internal fun Modifier.downToFirstTile(): Modifier {
    if (LocalSheetBeat.current != null) return this
    val ff = LocalFrontFocus.current ?: return this
    return this.focusProperties { down = if (ff.firstTileAttached > 0) ff.firstTile else FocusRequester.Default }
}

@Composable
internal fun Modifier.firstTile(): Modifier {
    val ff = LocalFrontFocus.current ?: return this
    return this.focusRequester(ff.firstTile).frontFocusAttach(ff, FrontFocusSlot.FIRST_TILE)
}

@Composable
internal fun Modifier.paneItem(id: String): Modifier {
    val ff = LocalFrontFocus.current ?: return this
    val req = remember(ff, id) { ff.items.getOrPut(id) { FocusRequester() } }
    return this.focusRequester(req).frontFocusAttach(ff, FrontFocusSlot.ITEM, id).onFocusChanged { if (it.isFocused) ff.last = id }
}

internal val LocalFrontFocus = staticCompositionLocalOf<FrontFocus?> { null }

private const val PAGE_EXIT_MS = 200

internal suspend fun focusWithinFrames(done: () -> Boolean, target: () -> FocusRequester) {
    repeat(30) {
        androidx.compose.runtime.withFrameNanos { }
        if (done()) return
        if (runCatching { target().requestFocus() }.isSuccess && done()) return
    }
}

internal suspend fun holdFocus(held: () -> Boolean, target: () -> FocusRequester?) {
    val since = MainTabSteps.otherKeys
    repeat(RAIL_HOLD_FRAMES) { frame ->
        androidx.compose.runtime.withFrameNanos { }
        if (MainTabSteps.otherKeys != since) return
        if (frame == 0 || !held()) runCatching { target()?.requestFocus() }
    }
}

internal suspend fun focusSoon(target: () -> FocusRequester) {
    repeat(30) {
        androidx.compose.runtime.withFrameNanos { }
        if (runCatching { target().requestFocus() }.isSuccess) return
    }
}

@Composable
fun FrontEndScreen(s: FrontEndState, a: FrontEndActions, page: (@Composable () -> Unit)? = null) {
    val frontFocus = remember { FrontFocus() }
    androidx.compose.runtime.SideEffect { RunningBuild.channel = s.updates.follow.channel }
    val textInput = androidx.compose.ui.platform.LocalTextInputService.current
    val focusManager = LocalFocusManager.current
    val bottomTextInput = remember(textInput, focusManager) {
        textInput?.let {
            androidx.compose.ui.text.input.TextInputService(BottomScreenTextInput(it) { focusManager.clearFocus() })
        }
    }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                e.changes.firstOrNull { it.pressed && !it.previousPressed }?.let { StoresMotion.touched(it.position) }
            }
        }
    }) {
        CompositionLocalProvider(
            LocalFrontFocus provides frontFocus,
            LocalNarrowPane provides (maxWidth < NarrowPaneWidth),
            androidx.compose.ui.platform.LocalTextInputService provides (if (s.dualScreen) bottomTextInput else textInput),
            LocalBottomTyping provides s.dualScreen,
        ) { FrontEndScreenBody(s, a, page, frontFocus) }
        DownloadFlights()
    }
}

private val SETTINGS_NAV = SettingsSection.entries.map { "settings:${it.key}" }.toSet() + "settings"

/** The tab a page request starts on: focus lands on the first tab shown and opens it, which would undo the request. */
internal fun tabForRequest(target: String): String? = when (target) {
    "stores:downloads" -> "downloads"
    "components" -> null
    com.droiddeck.launcher.sync.SyncthingService.NAV -> "sync"
    "setup:launcher", "setup:integration", in SETTINGS_NAV -> "setup"
    else -> target
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun FrontEndScreenBody(s: FrontEndState, a: FrontEndActions, page: (@Composable () -> Unit)?, frontFocus: FrontFocus) {
    var selected by rememberSaveable {
        mutableStateOf(if (s.shortcutPicker) "games" else s.navigate?.let(::tabForRequest) ?: if (NavTabs.place(s, "steam") == TabPlace.HIDDEN) navigationKeys(s).first { it != "components" } else "steam")
    }
    LaunchedEffect(s.shortcutPicker) { if (s.shortcutPicker) selected = "games" }
    LaunchedEffect(s.navigate) {
        val target = s.navigate ?: return@LaunchedEffect
        when (target) {
            "stores:downloads" -> selected = "downloads"
            "components" -> a.onComponents(true)
            // A page open over the rail (Components, Performance) would keep covering the NPU tab.
            "npu", "updates" -> { if (s.pageKey != null) a.onPageBack(); selected = target }
            "setup:launcher" -> { SetupTabs.openSection = SettingsSection.LAUNCHER; selected = "setup" }
            com.droiddeck.launcher.sync.SyncthingService.NAV -> com.droiddeck.launcher.sync.Syncthing.requestOpen()
            "setup:integration" -> { SetupTabs.openOverview = true; selected = "setup" }
            in SETTINGS_NAV -> { SetupTabs.openSection = SettingsSection.of(target.removePrefix("settings:")) ?: SettingsSection.OVERVIEW; selected = "setup" }
            com.droiddeck.launcher.core.AppUiPrefs.HOME_PAGE_APPS -> {
                // Home lands on the apps page itself, so a page open over the rail (Components, Performance) closes first.
                if (s.pageKey != null) a.onPageBack()
                Hops.origin = null
                Hops.restore = null
                Hops.sinking = null
                selected = target
            }
            else -> selected = target
        }
        a.onNavigated()
    }
    LaunchedEffect(com.droiddeck.launcher.stores.StoresState.openGameRequest) {
        if (com.droiddeck.launcher.stores.StoresState.openGameRequest != null) selected = "stores"
    }
    var showDeveloperDisplayChoice by rememberSaveable { mutableStateOf(false) }
    var developerChoiceGuided by rememberSaveable { mutableStateOf(false) }
    var developerChoiceToggle by rememberSaveable { mutableStateOf(false) }
    var guidedLimitEnabled by rememberSaveable { mutableStateOf<Boolean?>(false) }
    var appToChooseDisplay by remember { mutableStateOf<HomeApp.LaunchableApp?>(null) }
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val ctx = LocalContext.current
    val phantomGateVisible = s.showPhantomGate && PhantomProcessLimit.blocksSteam(s.phantomProcessStatus)
    val processSettingsPageVisible = phantomGateVisible || showDeveloperDisplayChoice
    val requestDeveloperOptions = {
        developerChoiceGuided = false
        developerChoiceToggle = false
        if (s.secondScreenDisplays.isEmpty()) a.onOpenDeveloperOptions(null)
        else showDeveloperDisplayChoice = true
    }
    val openDeveloperOptionsOn: (Int?) -> Unit = { displayId ->
        if (developerChoiceGuided) a.onStartWirelessAdbPairing(guidedLimitEnabled)
        val guided = developerChoiceGuided || developerChoiceToggle
        if (!guided || !a.onStartPairingGuide(displayId, developerChoiceToggle)) a.onOpenDeveloperOptions(displayId)
        developerChoiceGuided = false
        developerChoiceToggle = false
    }
    val requestChildProcessToggle = {
        if (!PhantomProcessLimit.hasDeveloperToggle() || com.droiddeck.launcher.core.GlobalSettings.developerOptionsOn(ctx)) {
            requestDeveloperOptions()
        } else {
            developerChoiceGuided = false
            developerChoiceToggle = true
            if (s.secondScreenDisplays.isEmpty()) openDeveloperOptionsOn(null)
            else showDeveloperDisplayChoice = true
        }
    }
    val startGuidedPairing: (Boolean?) -> Unit = { enabled ->
        a.onEnsureNotifications { granted ->
            if (granted) {
                guidedLimitEnabled = enabled
                developerChoiceGuided = true
                if (s.secondScreenDisplays.isEmpty()) openDeveloperOptionsOn(null)
                else showDeveloperDisplayChoice = true
            }
        }
    }
    val childProcessRequest = androidx.compose.runtime.rememberUpdatedState {
        if (PhantomProcessLimit.hasDeveloperToggle()) requestChildProcessToggle() else a.onShowPhantomGate()
    }
    DisposableEffect(Unit) {
        val handler: () -> Unit = { childProcessRequest.value() }
        ChildProcessSetup.request = handler
        onDispose { if (ChildProcessSetup.request === handler) ChildProcessSetup.request = null }
    }
    var applyingSavedPairing by remember { mutableStateOf(false) }
    val fixPhantomLimit = {
        if (!s.adbPaired || !com.droiddeck.launcher.core.GlobalSettings.wirelessDebuggingOn(ctx)) startGuidedPairing(false)
        else if (!applyingSavedPairing) {
            applyingSavedPairing = true
            a.onSetPhantomProcessLimit(false) { error ->
                applyingSavedPairing = false
                if (error != null) startGuidedPairing(false)
            }
        }
    }
    val pairingStateVersion by com.droiddeck.launcher.core.WirelessAdbFix.pairingStateVersion.collectAsState()
    LaunchedEffect(pairingStateVersion) {
        if (pairingStateVersion > 0) a.onRefreshPhantomStatus()
    }
    LaunchedEffect(s.showPhantomGate, s.phantomProcessStatus) {
        if (phantomGateVisible) {
            while (true) {
                kotlinx.coroutines.delay(2_000)
                a.onRefreshPhantomStatus()
            }
        }
    }
    var railComponents by remember { mutableStateOf(false) }
    LaunchedEffect(s.pageKey) { if (s.pageKey != "components") railComponents = false }
    val inputModeManager = LocalInputModeManager.current
    // Touch keeps the page's own Back, and so does the dual-screen launcher, whose rail is on the other display.
    val railPage = railComponents && !s.dualScreen && s.pageKey == "components" && inputModeManager.inputMode == InputMode.Keyboard
    val pageBack = { if (!Hops.back(a.onPageBack)) a.onPageBack() }
    BackHandler(enabled = !processSettingsPageVisible && s.pageKey != null && page != null && !railPage) { pageBack() }
    LaunchedEffect(s.pageKey, selected) { Hops.forget(s.pageKey ?: selected) }
    BackHandler(enabled = !processSettingsPageVisible && s.pageKey == null && Hops.origin?.page == selected) {
        val rail = Hops.origin?.rail ?: return@BackHandler
        Hops.back { selected = rail }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    remember(density) { Hops.density = density; true }
    BackHandler(
        enabled = !processSettingsPageVisible && (s.pageKey == null || page == null) &&
            (selected.startsWith("emu:") || selected.startsWith("rom:") || selected.startsWith("user:") || selected == "store"),
    ) {
        selected = if (selected.startsWith("rom:")) "emu:" + selected.removePrefix("rom:").substringBefore(':') else "desktop"
    }
    val backToMore = s.pageKey == null && Hops.origin == null && selected in NavTabs.more(s)
    BackHandler(enabled = !processSettingsPageVisible && backToMore) {
        selected = NavTabs.MORE
    }
    LaunchedEffect(s.soundtracksEnabled) {
        if (!s.soundtracksEnabled && (selected == "soundtracks" || selected.startsWith("sound:"))) selected = "games"
    }
    val frozenAvailable = NavTabs.available(s, "frozen")
    LaunchedEffect(frozenAvailable, FrozenHandoff.landing) {
        if (!frozenAvailable && selected == "frozen" && FrozenHandoff.landing == null)
            selected = if (NavTabs.place(s, "steam") == TabPlace.HIDDEN) navigationKeys(s).first { it != "components" } else "steam"
    }
    LaunchedEffect(s.steamGames.isEmpty(), s.soundtracks, s.soundtracksLoaded) {
        if (s.steamGames.isEmpty() && selected.startsWith("app:")) {
            val id = GameRef.parse(selected).appId
            if (id != null && s.soundtracks.none { it.appId == id } && s.soundtracksLoaded) selected = "games"
        }
    }
    remember { Motion.refresh(ctx); true }

    val openTab = when {
        Hops.origin != null && s.pageKey == Hops.origin?.page -> Hops.origin!!.dest
        s.pageKey == "performance" -> "setup"
        s.pageKey == "controller-mapping" -> "setup"
        selected.startsWith("app:") -> "games"
        selected.startsWith("sound:") -> "soundtracks"
        selected.startsWith("emu:") || selected.startsWith("rom:") || selected.startsWith("user:") || selected == "store" -> "desktop"
        else -> s.pageKey ?: selected
    }
    val railSelection = if (openTab in NavTabs.more(s)) NavTabs.MORE else openTab
    androidx.compose.runtime.SideEffect { MoreTabs.inside = railSelection == NavTabs.MORE && openTab != NavTabs.MORE }
    val railSelectionNow = androidx.compose.runtime.rememberUpdatedState(railSelection)
    var railPicks by remember { mutableStateOf(0) }
    val showRailPage: (String, Boolean) -> Unit = { key, focusContent ->
        if (key == "components") {
            railComponents = true
            if (focusContent) ComponentsEntry.asks++
            a.onComponents(focusContent)
        }
        else {
            if (s.pageKey != null) a.onPageBack()
            Hops.origin = null
            Hops.restore = null
            Hops.sinking = null
            selected = key
        }
    }
    LaunchedEffect(FrozenHandoff.openRequests) {
        if (FrozenHandoff.openPending) {
            FrozenHandoff.openPending = false
            showRailPage("frozen", false)
        }
    }
    LaunchedEffect(com.droiddeck.launcher.storage.StorageState.openRequests) {
        if (com.droiddeck.launcher.storage.StorageState.openPending) {
            com.droiddeck.launcher.storage.StorageState.openPending = false
            showRailPage("storage", true)
        }
    }
    LaunchedEffect(com.droiddeck.launcher.sync.Syncthing.openRequests) {
        if (com.droiddeck.launcher.sync.Syncthing.openPending) {
            com.droiddeck.launcher.sync.Syncthing.openPending = false
            showRailPage("sync", true)
        }
    }
    LaunchedEffect(com.droiddeck.launcher.stores.StoresState.openDownloads) {
        if (com.droiddeck.launcher.stores.StoresState.openDownloads) {
            com.droiddeck.launcher.stores.StoresState.openDownloads = false
            showRailPage("downloads", true)
        }
    }
    LaunchedEffect(RailRequest.key) {
        RailRequest.key?.let { showRailPage(it, true) }
        RailRequest.key = null
    }
    LaunchedEffect(SetupTabs.openSection) {
        if (SetupTabs.openSection != null && (railSelection != "setup" || s.pageKey != null)) showRailPage("setup", true)
    }
    LaunchedEffect(DevPreview.openSteam) {
        if (!DevPreview.openSteam) return@LaunchedEffect
        DevPreview.openSteam = false
        showRailPage("steam", true)
    }
    LaunchedEffect(DevPreview.openLibrary) {
        if (!DevPreview.openLibrary) return@LaunchedEffect
        DevPreview.openLibrary = false
        LibraryView.source = LIBRARY_ALL
        showRailPage("games", true)
    }
    val onRailFocus: (String) -> Unit = { key ->
        if (key != railSelection) showRailPage(key, false)
    }
    val onRailSelect: (String) -> Unit = { key ->
        showRailPage(key, true)
        railPicks++
    }
    val window = LocalWindowInfo.current
    val androidContext = androidx.compose.ui.platform.LocalContext.current
    var anyFocused by remember { mutableStateOf(false) }
    val paneRequester = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    suspend fun focusDualPane() {
        repeat(30) {
            withFrameNanos { }
            if (anyFocused) return
            runCatching { paneRequester.requestFocus() }
            if (anyFocused) return
            focusManager.moveFocus(FocusDirection.Down)
            if (anyFocused) return
        }
    }
    val launcherFullscreen = s.launcherFullscreenMode.hidesSystemBars(
        androidx.compose.ui.platform.LocalConfiguration.current.orientation,
    )
    val insets = if (launcherFullscreen) WindowInsets.systemBars.union(WindowInsets.displayCutout) else WindowInsets.systemBars
    // Bars a swipe brings in for a few seconds must not flip the tabs between the bottom and the side.
    val passingBars = (if (launcherFullscreen) insets.exclude(WindowInsets.displayCutout) else WindowInsets(0)).asPaddingValues()
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(if (LocalFrost.current != null) Color.Transparent else colors.background)
            .windowInsetsPadding(insets)
            .onFocusChanged { anyFocused = it.hasFocus },
    ) {
        val bottomNavigation = maxHeight + passingBars.calculateTopPadding() + passingBars.calculateBottomPadding() >
            maxWidth + passingBars.calculateLeftPadding(layoutDirection) + passingBars.calculateRightPadding(layoutDirection)
        val railTurn = remember { RailTurn(bottomNavigation) }
        if (railTurn.bottom != bottomNavigation) {
            railTurn.bottom = bottomNavigation
            railTurn.focused = frontFocus.focusedRail
            railTurn.page = railTurn.shown
        }
        val pageIdentity = selected to s.pageKey
        val pageIdentityNow = androidx.compose.runtime.rememberUpdatedState(pageIdentity)
        val processSettingsPageNow = androidx.compose.runtime.rememberUpdatedState(processSettingsPageVisible)
        androidx.compose.runtime.SideEffect { railTurn.shown = pageIdentity }
        LaunchedEffect(bottomNavigation) {
            val key = railTurn.focused ?: return@LaunchedEffect
            railTurn.focused = null
            val pageAtTurn = railTurn.page
            repeat(30) {
                withFrameNanos { }
                // Focusing a tab opens it, so a page opened since the turn keeps its place.
                if (processSettingsPageNow.value || pageIdentityNow.value != pageAtTurn || RailRequest.key != null ||
                    inputModeManager.inputMode != InputMode.Keyboard
                ) return@LaunchedEffect
                if (anyFocused && frontFocus.focusedRail == key) return@LaunchedEffect
                runCatching { frontFocus.railEntry(key).requestFocus() }
                if (anyFocused && frontFocus.focusedRail == key) return@LaunchedEffect
            }
        }
        LaunchedEffect(processSettingsPageVisible) {
            if (processSettingsPageVisible) return@LaunchedEffect
            snapshotFlow { window.isWindowFocused }.first { it }
            if (inputModeManager.inputMode != InputMode.Keyboard) inputModeManager.requestInputMode(InputMode.Keyboard)
            if (s.dualScreen && frontFocus.primaryAttached == 0) focusDualPane()
            else focusWithinFrames({ anyFocused }) { if (frontFocus.primaryAttached > 0) frontFocus.primary else frontFocus.railEntry(railSelection) }
        }
        var openPage by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(s.pageKey) {
            val closed = openPage != null && s.pageKey == null
            openPage = s.pageKey
            if (!closed || frontFocus.focusedRail != null || processSettingsPageVisible || inputModeManager.inputMode != InputMode.Keyboard) return@LaunchedEffect
            withFrameNanos { }
            runCatching { frontFocus.paneEntry().requestFocus() }
        }
        LaunchedEffect(selected, s.pageKey, processSettingsPageVisible) {
            if (processSettingsPageVisible) return@LaunchedEffect
            kotlinx.coroutines.delay(Motion.ms(PAGE_EXIT_MS).toLong())
            if (inputModeManager.inputMode != InputMode.Keyboard) return@LaunchedEffect
            if (s.pageKey == "performance") {
                val back = "back:${androidContext.getString(R.string.mode_back)}"
                focusWithinFrames({ frontFocus.last == back && anyFocused && frontFocus.focusedRail == null }) {
                    frontFocus.items[back] ?: FocusRequester.Default
                }
                return@LaunchedEffect
            }
            if (anyFocused) return@LaunchedEffect
            if (s.dualScreen && frontFocus.primaryAttached == 0) focusDualPane()
            else focusWithinFrames({ anyFocused }) { if (frontFocus.primaryAttached > 0) frontFocus.primary else frontFocus.railEntry(railSelection) }
        }
        LaunchedEffect(railPicks) {
            if (railPicks == 0 || processSettingsPageVisible) return@LaunchedEffect
            kotlinx.coroutines.delay(Motion.ms(PAGE_EXIT_MS).toLong())
            if (inputModeManager.inputMode != InputMode.Keyboard) return@LaunchedEffect
            val entry = withTimeoutOrNull(1_000) { snapshotFlow { frontFocus.primaryAttached > 0 }.first { it } }
            if (entry == null) {
                if (s.dualScreen) focusDualPane()
                return@LaunchedEffect
            }
            focusWithinFrames({ frontFocus.focusedRail == null && anyFocused }) { frontFocus.paneEntry() }
        }
        val paneFocus = Modifier
            .focusRequester(paneRequester)
            .focusProperties {
                // Bottom-screen taps can trigger window focus search midway through a page swap.
                // Let Compose find an attached target until the new pane's explicit focus pass.
                enter = { if (s.dualScreen) FocusRequester.Default else frontFocus.paneEntry() }
                exit = { direction ->
                    if (!s.dualScreen && bottomNavigation && direction == FocusDirection.Down) frontFocus.railEntry(railSelection)
                    else FocusRequester.Default
                }
            }
            .focusGroup()
        val railFocus = Modifier
            .focusProperties {
                enter = { frontFocus.railEntry(railSelection) }
                if (bottomNavigation) up = frontFocus.paneEntry()
            }
            .focusGroup()
        LaunchedEffect(Hops.restore) {
            val r = Hops.restore ?: return@LaunchedEffect
            if (r.surface == HOP_SURFACE_SHEET) return@LaunchedEffect
            Hops.restore = null
            if (r.rail != selected && !(r.rail == "games" && selected.startsWith("app:")) && !(r.rail == "soundtracks" && selected.startsWith("sound:"))) selected = r.rail
            kotlinx.coroutines.delay(Motion.ms(PAGE_EXIT_MS).toLong())
            if (inputModeManager.inputMode != InputMode.Keyboard) return@LaunchedEffect
            frontFocus.last = r.control
            focusWithinFrames({ frontFocus.last == r.control && anyFocused }) { frontFocus.items[r.control] ?: frontFocus.paneEntry() }
        }
        var screenAt by remember { mutableStateOf(Offset.Zero) }
        if (s.dualScreen) DualPanelPublisher(s, railSelection, openTab, { key ->
            if (processSettingsPageVisible) return@DualPanelPublisher
            if (inputModeManager.inputMode != InputMode.Keyboard) inputModeManager.requestInputMode(InputMode.Keyboard)
            focusManager.clearFocus(force = true)
            onRailSelect(key)
        }, a)
        val stepScope = androidx.compose.runtime.rememberCoroutineScope()
        val pageKeyNow = androidx.compose.runtime.rememberUpdatedState(s.pageKey)
        var railHold by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        val stepView = androidx.compose.ui.platform.LocalView.current
        val tabStep = androidx.compose.runtime.rememberUpdatedState { step: Int ->
            if (!processSettingsPageVisible) {
                val keys = navigationKeys(s)
                keys.getOrNull(keys.indexOf(railSelectionNow.value) + step)?.let { key ->
                    releaseFocusedTextField(stepView)
                    OpenMenus.leaveAll(withPage = true)
                    PageSwipe.direction = step
                    if (s.dualScreen) { onRailSelect(key); return@let }
                    showRailPage(key, false)
                    if (inputModeManager.inputMode != InputMode.Keyboard) inputModeManager.requestInputMode(InputMode.Keyboard)
                    val since = MainTabSteps.otherKeys
                    val owner = selected
                    val ownPage = if (key == "components") "components" else null
                    railHold?.cancel()
                    // Pages focus their own first control as they appear; the ring stays on the rail until another key moves it.
                    railHold = stepScope.launch {
                        var pageShown = false
                        repeat(RAIL_HOLD_FRAMES) {
                            withFrameNanos { }
                            if (MainTabSteps.otherKeys != since || selected != owner) return@launch
                            if (pageKeyNow.value == ownPage) pageShown = true else if (pageShown) return@launch
                            if (frontFocus.focusedRail != key) runCatching { frontFocus.railEntry(key).requestFocus() }
                        }
                    }
                }
            }
        }
        DisposableEffect(Unit) {
            val handler: (Int) -> Unit = { tabStep.value(it) }
            MainTabSteps.handler = handler
            onDispose { if (MainTabSteps.handler === handler) MainTabSteps.handler = null }
        }
        CompositionLocalProvider(LocalShowSection provides { key -> selected = key }, LocalRailPage provides railPage) {
        val swipeContext = androidx.compose.ui.platform.LocalContext.current
        remember { com.droiddeck.launcher.core.AppUiPrefs.pageSwipe(swipeContext).also { PageSwipe.on = it } }
        val agentKeyboardOpen = openTab == "agent" && WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
        LauncherLayout(
            bottomNavigation && !s.dualScreen, pal.line,
            Modifier.fillMaxSize().onGloballyPositioned { screenAt = it.positionInRoot() }
                .then(if (openTab == "agent") Modifier.imePadding() else Modifier),
            navigation = {
                if (s.dualScreen || (bottomNavigation && agentKeyboardOpen)) Unit
                else if (bottomNavigation) BottomBar(s, railSelection, onRailSelect, onRailFocus, a,
                    railFocus.offset { IntOffset(0, ((1f - FrozenHandoff.enter) * 160.dp.toPx()).roundToInt()) })
                else SideRail(s, railSelection, onRailSelect, onRailFocus, a,
                    railFocus.fillMaxHeight().offset { IntOffset((-(1f - FrozenHandoff.enter) * 100.dp.toPx()).roundToInt(), 0) })
            },
        ) {
                Pane(
                    s, selected, a, page,
                    Modifier.fillMaxSize()
                        // after a freeze the page comes in from the right edge, behind the card landing in it
                        .offset { IntOffset(((1f - FrozenHandoff.enter) * 240.dp.toPx()).roundToInt(), 0) }
                        .then(paneFocus).pageSwipe({ !processSettingsPageVisible && appToChooseDisplay == null }, edgeGuard = { !bottomNavigation }) { dir ->
                        val keys = navigationKeys(s)
                        val at = keys.indexOf(railSelectionNow.value)
                        if (at >= 0) keys.getOrNull(at + dir)?.let { key ->
                            PageSwipe.direction = dir
                            showRailPage(key, false)
                        }
                    },
                    { selected = it },
                    onAndroidAppClick = { app ->
                        launchAndroidAppOnDisplay(
                            androidContext, s.secondScreenDisplays.firstOrNull() ?: s.ownScreen,
                            onLaunch = { a.onAndroidApp(app, it) }, onAsk = { appToChooseDisplay = app },
                        )
                    },
                    onOpenDeveloperOptions = requestChildProcessToggle,
                    onPairWirelessDebugging = { startGuidedPairing(if (s.adbPaired) null else false) },
                    onRequestWirelessAdb = { enabled -> startGuidedPairing(enabled) },
                )
        }

        }
        FlightsLayer(screenAt)
        GamesDialogs(a, s.steamGames)
        StoreTheme(com.droiddeck.launcher.stores.Store.XBOX) { XboxStoreDialogs() }
        com.droiddeck.launcher.stores.StoresState.pendingInstall?.let { item -> StoreTheme(item.store) { InstallWhere(item) } }
        com.droiddeck.launcher.stores.StoresState.itchPicking?.let { item -> StoreTheme(item.store) { ItchBuildPicker(item) { com.droiddeck.launcher.stores.StoresState.itchPicking = null } } }
        com.droiddeck.launcher.stores.StoresState.gameJoltPicking?.let { item -> StoreTheme(item.store) { GameJoltBuildPicker(item) { com.droiddeck.launcher.stores.StoresState.gameJoltPicking = null } } }
        com.droiddeck.launcher.stores.StoresState.humblePicking?.let { item -> StoreTheme(item.store) { HumbleBuildPicker(item) { com.droiddeck.launcher.stores.StoresState.humblePicking = null } } }
        com.droiddeck.launcher.stores.StoresState.steamPicking?.let { item -> StoreTheme(item.store) { SteamInstallWhereDialog(item) { com.droiddeck.launcher.stores.StoresState.steamPicking = null } } }
        StepsLayer(screenAt)
        UiZooSheet()
        SessionDrawerPreview(s.secondScreenDisplays)

        appToChooseDisplay?.let { app ->
            val secondaryDisplay = s.secondScreenDisplays.firstOrNull() ?: s.ownScreen
            ChooseAppDisplayDialog(
                app = app,
                secondaryDisplay = secondaryDisplay,
                onPrimary = {
                    appToChooseDisplay = null
                    a.onAndroidApp(app, Display.DEFAULT_DISPLAY)
                },
                onSecondary = {
                    appToChooseDisplay = null
                    secondaryDisplay?.let { a.onAndroidApp(app, it.id) }
                },
                onDismiss = { appToChooseDisplay = null },
            )
        }
        if (phantomGateVisible) {
            Box(Modifier.fillMaxSize().background(colors.background)) {
                PhantomProcessGatePage(
                    status = s.phantomProcessStatus,
                    onDismiss = a.onDismissPhantomGate,
                    onOpenDeveloperOptions = requestChildProcessToggle,
                    applyingSavedPairing = applyingSavedPairing,
                    onFixWithWirelessDebugging = fixPhantomLimit,
                    onCopyCommand = { a.onCopyPhantomCommand(false) },
                )
            }
        }
        if (showDeveloperDisplayChoice) {
            DeveloperDisplayChoiceDialog(
                displays = s.secondScreenDisplays.map { display ->
                    display.id to if (s.secondScreenDisplays.size == 1) stringResource(R.string.screen_bottom) else display.label
                },
                onMainScreen = {
                    showDeveloperDisplayChoice = false
                    openDeveloperOptionsOn(null)
                },
                onSecondaryScreen = { displayId ->
                    showDeveloperDisplayChoice = false
                    openDeveloperOptionsOn(displayId)
                },
                onDismiss = {
                    showDeveloperDisplayChoice = false
                    developerChoiceGuided = false
                    developerChoiceToggle = false
                },
            )
        }
    }
    val hasBackTarget = backToMore || (s.pageKey != null && page != null && !railPage) ||
        (s.pageKey == null && Hops.origin?.page == selected) ||
        ((s.pageKey == null || page == null) &&
            (selected.startsWith("emu:") || selected.startsWith("rom:") || selected.startsWith("user:") || selected == "store"))
    val exitArmed = !processSettingsPageVisible && !hasBackTarget
    LaunchedEffect(exitArmed, selected) { ExitGesture.reset() }
    BackHandler(enabled = exitArmed && DevPreview.drawer == null) {
        when (ExitGesture.back()) {
            2 -> android.widget.Toast.makeText(ctx, R.string.exit_hint_back, android.widget.Toast.LENGTH_SHORT).show()
            3 -> {
                ExitGesture.reset()
                ctx.finishTask()
            }
            else -> {
                if (inputModeManager.inputMode != InputMode.Keyboard) inputModeManager.requestInputMode(InputMode.Keyboard)
                ComponentsEntry.returns++
                runCatching { frontFocus.railEntry(railSelection).requestFocus() }
            }
        }
    }
}

internal object ChildProcessSetup {
    @Volatile var request: (() -> Unit)? = null
}

internal object MainTabSteps {
    @Volatile var handler: ((Int) -> Unit)? = null
    @Volatile var otherKeys = 0
}

private const val RAIL_HOLD_FRAMES = 60
