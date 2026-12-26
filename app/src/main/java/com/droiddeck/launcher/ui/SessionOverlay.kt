package com.droiddeck.launcher.ui

import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PictureInPictureAlt
import androidx.compose.material.icons.automirrored.outlined.ExitToApp
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clipToBounds
import android.view.Display
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.rememberUpdatedState
import android.view.KeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.HomeApp
import com.droiddeck.launcher.input.AirTrigger
import com.droiddeck.launcher.input.AirTriggerAction
import com.droiddeck.launcher.input.AirTriggerLed
import com.droiddeck.launcher.input.RapidFireRate
import com.droiddeck.launcher.input.ControllerPrefs
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.session.ProfileValue
import com.droiddeck.launcher.session.SelectedGameProfile
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.FexPreset
import com.droiddeck.launcher.core.TextureFiltering
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.gpu.ScreenEffectLooks
import com.droiddeck.launcher.gpu.Cardboard
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.gpu.ScreenEffects
import com.droiddeck.launcher.session.DesktopKeyboard
import com.droiddeck.launcher.session.FullscreenMode
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.input.PC_KEY_GROUP_IDS
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.input.TouchGestureConfig.Companion.MOUSE_BEHAVIOR_CLICK
import com.droiddeck.launcher.input.TouchGestureConfig.Companion.MOUSE_BEHAVIOR_HOLD
import com.droiddeck.launcher.input.TouchGestureConfig.Companion.MOUSE_BEHAVIOR_NONE
import kotlinx.coroutines.flow.collect
import java.util.Locale

internal val SessionDrawerPage.title: Int get() = when (this) {
    SessionDrawerPage.CONTROLLER -> R.string.drawer_page_controller
    SessionDrawerPage.DISPLAY -> R.string.drawer_page_display
    SessionDrawerPage.HUD -> R.string.drawer_page_performance
    SessionDrawerPage.POWER -> R.string.drawer_page_power
    SessionDrawerPage.FRAMEGEN -> R.string.frame_gen_title
    SessionDrawerPage.VR -> R.string.drawer_page_vr
    SessionDrawerPage.EFFECTS -> R.string.drawer_page_effects
    SessionDrawerPage.GAMES -> R.string.drawer_page_game
    SessionDrawerPage.TASKS -> R.string.drawer_page_tasks
    SessionDrawerPage.ACHIEVEMENTS -> R.string.achievements_title
    SessionDrawerPage.AGENT -> R.string.rail_agent
    SessionDrawerPage.SESSION -> R.string.mode_session
    SessionDrawerPage.MORE -> R.string.drawer_page_more
}

internal val SessionDrawerPage.icon get() = when (this) {
    SessionDrawerPage.CONTROLLER -> Icons.Outlined.SportsEsports
    SessionDrawerPage.DISPLAY -> Icons.Outlined.DesktopWindows
    SessionDrawerPage.HUD -> Icons.Outlined.Speed
    SessionDrawerPage.POWER -> Icons.Outlined.Bolt
    SessionDrawerPage.FRAMEGEN -> Icons.Outlined.Layers
    SessionDrawerPage.VR -> VrHeadsetIcon
    SessionDrawerPage.EFFECTS -> Icons.Outlined.AutoFixHigh
    SessionDrawerPage.GAMES -> Icons.Outlined.Layers
    SessionDrawerPage.TASKS -> Icons.Outlined.Memory
    SessionDrawerPage.ACHIEVEMENTS -> Icons.Outlined.EmojiEvents
    SessionDrawerPage.AGENT -> Icons.Outlined.Terminal
    SessionDrawerPage.SESSION -> Icons.Outlined.Settings
    SessionDrawerPage.MORE -> Icons.Outlined.MoreHoriz
}

private class DrawerFocus {
    private val requesters = HashMap<String, FocusRequester>()
    private val last = mutableMapOf<SessionDrawerPage, String>()
    var focused by mutableStateOf<String?>(null)
        private set

    private val sectionOrder = mutableMapOf<SessionDrawerPage, LinkedHashSet<String>>()

    private fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }

    fun sections(page: SessionDrawerPage): List<String> = sectionOrder[page]?.toList().orEmpty()

    fun track(page: SessionDrawerPage, key: String): Modifier = Modifier.focusRequester(requester(key)).also {
        if (key.startsWith("section-")) sectionOrder.getOrPut(page) { LinkedHashSet() }.add(key)
    }.onFocusChanged {
        if (it.isFocused) {
            last[page] = key
            focused = key
        } else if (focused == key) focused = null
    }

    fun target(page: SessionDrawerPage) = last[page]
    fun request(key: String) = runCatching { requester(key).requestFocus() }
    fun forget(page: SessionDrawerPage) { last.remove(page) }
}

data class AirTriggerMenu(
    val enabled: Boolean, val selected: Map<AirTrigger, String>, val buttons: List<Pair<String, String>>,
    val vibration: Boolean = false, val screenLight: Boolean = false, val led: AirTriggerLed = AirTriggerLed.STEADY,
    val actions: Map<AirTrigger, AirTriggerAction> = emptyMap(), val rates: Map<AirTrigger, RapidFireRate> = emptyMap(),
)

class DrawerActions(
    val hexen: com.droiddeck.launcher.Hexen? = null,
    val steam: Boolean,
    val desktop: Boolean,
    val direct: Boolean = false,
    val title: String? = null,
    val isHomeApp: Boolean,
    val androidApps: List<HomeApp.LaunchableApp>,
    val hudOn: Boolean,
    val hudConfig: Map<String, String> = emptyMap(),
    val gpuClockPin: Boolean = false,
    val frameGen: FrameGen.Mode,
    val liveFrameGen: FrameGen.Profile? = null,
    val frameGenTargetGameId: String? = null,
    val frameGenTargetGameName: String? = null,
    val hasGameOverride: Boolean = false,
    val lossless: Lossless.State,
    /** Opening frame generation installs Lossless Scaling when it is missing; previews leave it off. */
    val installLossless: Boolean = true,
    val oscMode: String,
    val suspendPolicy: String,
    val steamDownloadsInBackground: Boolean = false,
    val diskSpill: Boolean = false,
    val micAvailable: Boolean = false,
    val micEnabled: Boolean = false,
    val onMicEnabled: (Boolean) -> Unit = {},
    val backHold: Boolean = true,
    val onBackHold: (Boolean) -> Unit = {},
    val dockedMenuController: Boolean = false,
    val onDockedMenuController: (Boolean) -> Unit = {},
    val backActionsInverted: Boolean,
    val backDoubleTapMs: Int = 500,
    val onBackDoubleTapMs: (Int) -> Unit = {},
    val padType: String? = null,
    val onPadType: (String) -> Unit = {},
    val onSwitchProInput: () -> Unit = {},
    val touchMode: String,
    val touchAuto: String,
    val pen: SessionPrefs.Pen? = null,
    val onPen: (key: String, value: String) -> Unit = { _, _ -> },
    val onPenPalm: (Boolean) -> Unit = {},
    val fexPreset: String,
    val upscaler: Int = 0,
    val upscaleSharpness: Int = 75,
    val upscaleFrameGenOrder: Int = SessionPrefs.UPSCALE_ORDER_AUTO,
    val integerScaling: Boolean = false,
    val onIntegerScaling: (Boolean) -> Unit = {},
    val picturePosition: String = "center",
    val onPicturePosition: (String) -> Unit = {},
    val gameZoomAvailable: Boolean = false,
    val gameZoom: Float = 1.0f,
    val onGameZoom: (Float) -> Unit = {},
    val effects: ScreenEffects = ScreenEffects.OFF,
    val screenEffectsTarget: String = "auto",
    val screenEffectsTargets: List<Pair<String, String>> = emptyList(),
    val screenEffectsCanDelete: Boolean = false,
    val screenEffectsAppliesToLiveOutput: Boolean = true,
    val cardboard: Cardboard = Cardboard.OFF,
    val cardboardSensor: Boolean = false,
    val steamVr: SteamVr.Status? = null,
    val steamVrPercent: Int? = null,
    val glassesPresent: Boolean = false,
    val glassesOutput: Boolean = false,
    val immersiveSteamVr: Boolean = false,
    val textureAnisotropy: Int? = 0,
    val textureLodBias: String? = TextureFiltering.LOD_BIAS_OFF,
    val secondScreenMode: SecondScreenMode,
    val secondScreenNone: Boolean = true,
    val dualScreenMode: String = com.droiddeck.launcher.input.DualScreen.MODE_AUTO,
    val onDualScreenMode: (String) -> Unit = {},
    val gameOnBottom: Boolean = false,
    val gameSwapAvailable: Boolean = false,
    val gameSwapBuiltIn: Boolean = true,
    val onGameOnBottom: (Boolean) -> Unit = {},
    val sessionPanelsAvailable: Boolean = false,
    val desktopAvailable: Boolean = false,
    val secondScreenDisplays: List<SecondScreenDisplay>,
    val selectedSecondScreenDisplay: Int,
    val onHud: (Boolean) -> Unit,
    val onHudOnlyDuringGame: (Boolean) -> Unit = {},
    val onHudSetting: (String, String) -> Unit = { _, _ -> },
    val onGpuClockPin: (Boolean) -> Unit = {},
    /** A REDMAGIC performance mode picked for [game], or for the default when it is null. */
    val onRedmagicMode: (mode: Int?, game: String?) -> Unit = { _, _ -> },
    val onHudOrder: (Map<String, Boolean>, List<String>) -> Unit = { _, _ -> },
    val onHudOrderReset: () -> Unit = {},
    val onHudReset: () -> Unit = {},
    val onHudExport: () -> Unit = {},
    val onFrameGenPick: (FrameGen.Mode) -> Unit,
    val onFrameGenReset: () -> Unit = {},
    val onLsfgFlowScale: () -> Unit = {},
    val fpsLimit: Int = 0,
    val onFpsLimit: (Int) -> Unit = {},
    val cornerTap: Boolean = false,
    val onCornerTap: (Boolean) -> Unit = {},
    val blackFrameInsertion: Boolean = false,
    val blackFrameInsertionAvailable: Boolean = false,
    val onBlackFrameInsertion: (Boolean) -> Unit = {},
    val hdr: Boolean = false,
    val hdrAvailable: Boolean = false,
    val onHdr: (Boolean) -> Unit = {},
    val onKeyboard: () -> Unit,
    val onHardwareKeyboard: () -> Unit,
    val onDesktopKeyboard: (String) -> Unit = {},
    val wowChatShown: Boolean = false,
    val wowChat: String? = null,
    val onWowChat: (String?) -> Unit = {},
    val onSteamMenu: (() -> Unit)?,
    val onQam: (() -> Unit)?,
    val controllerConnected: Boolean = false,
    val achievementsGame: com.droiddeck.launcher.stores.StoreAchievements.Game? = null,
    val achievementsTitle: String? = null,
    val achievementsProgress: Pair<Int, Int>? = null,
    val onOsc: (String) -> Unit,
    val controller: com.droiddeck.launcher.input.ControllerPrefs.Settings? = null,
    val onControllerSize: (Int) -> Unit = {},
    val onControllerOpacity: (Int) -> Unit = {},
    val onRumble: (Boolean) -> Unit = {},
    val airTriggers: AirTriggerMenu? = null,
    val onAirTriggers: (Boolean) -> Unit = {},
    val onAirTriggerButton: (AirTrigger, String) -> Unit = { _, _ -> },
    val onAirTriggerAction: (AirTrigger, AirTriggerAction) -> Unit = { _, _ -> },
    val onAirTriggerRate: (AirTrigger, RapidFireRate) -> Unit = { _, _ -> },
    val onAirTriggerVibration: (Boolean) -> Unit = {},
    val onAirTriggerScreenLight: (Boolean) -> Unit = {},
    val onAirTriggerLed: (AirTriggerLed) -> Unit = {},
    val onSuspendPolicy: (String) -> Unit,
    val onSteamDownloadsInBackground: (Boolean) -> Unit = {},
    val onDiskSpill: (Boolean) -> Unit = {},
    val onBackActionsInverted: (Boolean) -> Unit,
    val lowLatency: Boolean = SessionPrefs.LOW_LATENCY_DEFAULT,
    val onLowLatency: (Boolean) -> Unit = {},
    val evdevMouse: Boolean = false,
    val onEvdevMouse: (Boolean) -> Unit = {},
    val relativeMouseMode: Int = 0,
    val onRelativeMouseMode: (Int) -> Unit = {},
    val directCursor: Boolean = false,
    val onDirectCursor: (Boolean) -> Unit = {},
    val onTouch: (String) -> Unit,
    val onInputSettings: () -> Unit = {},
    val onInputSelection: (com.droiddeck.launcher.input.InputRole?) -> Unit = {},
    /** The game in front, as its key and name, when its controls can differ from the profile's. */
    val inputGame: Pair<String, String>? = null,
    /** The game in front's own stick dead zone; null follows the global one. */
    val gameDeadZone: Int? = null,
    val onGameDeadZone: (Int?) -> Unit = {},
    val gesturesForGame: Boolean = false,
    val onEditButtons: () -> Unit = {},
    val onEditLayout: (() -> Unit)? = null,
    val onGestureSettings: () -> Unit = {},
    val touchActive: String = "",
    val directHoldBehavior: String = MOUSE_BEHAVIOR_CLICK,
    val onDirectHoldBehavior: (String) -> Unit = {},
    val onFexPreset: (String) -> Unit,
    val onUpscaler: (Int) -> Unit = {},
    val onPresetUpscaler: (Int) -> Unit = onUpscaler,
    val onUpscaleSharpness: (Int) -> Unit = {},
    val onUpscaleFrameGenOrder: (Int) -> Unit = {},
    val onEffects: (ScreenEffects) -> Unit = {},
    val onScreenEffectsTarget: (String) -> Unit = {},
    val onScreenEffectsReset: () -> Unit = {},
    val onScreenEffectsDelete: () -> Unit = {},
    val onScreenEffectsProfilesRefresh: () -> Unit = {},
    val onCardboard: (Cardboard) -> Unit = {},
    val onCardboardRecenter: () -> Unit = {},
    val onGlassesRecenter: () -> Unit = {},
    val onSteamVr: (String) -> Unit = {},
    val onTextureAnisotropy: (Int?) -> Unit = {},
    val onTextureLodBias: (String?) -> Unit = {},
    val onSelectMenuMode: () -> Unit = {},
    val onSecondScreenMode: (SecondScreenMode) -> Unit,
    val onSecondScreenDisplay: (Int) -> Unit,
    val onLaunchAndroidApp: (HomeApp.LaunchableApp, Int?) -> Unit,
    val onBackground: () -> Unit,
    val pipSupported: Boolean = false,
    val pipAutoEnter: Boolean = false,
    val onPip: () -> Unit = {},
    val onPause: () -> Unit = {},
    val paused: Boolean = false,
    /** The session can be saved to storage (it started with snapshots on); null hides it. */
    val snapshotsOn: Boolean = false,
    val savingSnapshot: Boolean = false,
    val onSaveToStorage: () -> Unit = {},
    /** The snapshots setting, for Steam sessions; null hides it. */
    val orientation: Int = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
    val onOrientation: (Int) -> Unit = {},
    val fullscreenMode: FullscreenMode = FullscreenMode.ALWAYS,
    val onFullscreenMode: (FullscreenMode) -> Unit = {},
    val onResume: () -> Unit = {},
    val onPipAutoEnter: (Boolean) -> Unit = {},
    val unfoldedControls: Boolean? = null,
    val adaptiveSticks: Boolean? = null,
    val onAdaptiveSticks: (Boolean) -> Unit = {},
    /** dd-directcontroller's mode for the running game; null = the game does not use it. */
    val directController: Boolean? = null,
    val onDirectController: (Boolean) -> Unit = {},
    val showFloatingSteamControls: Boolean = false,
    val oscRearButtons: Boolean = false,
    val oscTrackpads: Boolean = false,
    val onOscRearButtons: (Boolean) -> Unit = {},
    val onOscTrackpads: (Boolean) -> Unit = {},
    val quickButtons: Map<com.droiddeck.launcher.input.InputCommand, Boolean> = emptyMap(),
    val onQuickButton: (com.droiddeck.launcher.input.InputCommand, Boolean) -> Unit = { _, _ -> },
    val onUnfoldedControls: (Boolean) -> Unit = {},
    val deckPanel: com.droiddeck.launcher.input.DeckPanel? = null,
    val onDeckPanel: (com.droiddeck.launcher.input.DeckPanel) -> Unit = {},
    val unfoldedControlsWithController: Boolean = false,
    val onUnfoldedControlsWithController: (Boolean) -> Unit = {},
    val onShareLogs: () -> Unit,
    val onStop: () -> Unit,
    val onStopFrom: ((androidx.compose.ui.geometry.Rect?) -> Unit)? = null,
    val onClose: () -> Unit,
    val onDismissScreen: (() -> Unit)? = null,
    val components: ComponentsManager.Snapshot? = null,
    val systemPowerVr: Boolean = false,
    val onComponentsRefresh: () -> Unit = {},
    val componentCatalog: List<ComponentsManager.CatalogItem> = emptyList(),
    val componentCatalogAt: Long = 0,
    val componentCatalogChecking: Boolean = false,
    val componentDownloads: Map<String, Int> = emptyMap(),
    val componentDownloadRevision: Long = 0,
    val onComponentCatalogRefresh: () -> Unit = {},
    val onComponentDownload: (ComponentsManager.CatalogItem) -> Unit = {},
    val gameProfiles: List<Pair<Long, String>> = emptyList(),
    val selectedGameProfileId: Long? = null,
    val selectedGameProfile: SelectedGameProfile? = null,
    val gameProfilesLoaded: Boolean = false,
    val gameProfileRefreshFailed: Boolean = false,
    val onSelectedGameProfile: (Long?) -> Unit = {},
    val onGameProfilesPageOpened: () -> Unit = {},
    val onSelectedGameProfileRefresh: () -> Unit = {},
    val gameFexPresetSaving: Boolean = false,
    val onGameFexPreset: (Long, String?) -> Unit = { _, _ -> },
    val gameNoSteamSaving: Boolean = false,
    val onGameNoSteam: (Long, Boolean) -> Unit = { _, _ -> },
    val gameLocaleSaving: Boolean = false,
    val onGameLocale: (Long, String?) -> Unit = { _, _ -> },
    val onComponentSwap: (protonId: String, comp: String, value: String) -> Unit = { _, _, _ -> },
    val onGameComponent: (appId: Long, comp: String, file: String?) -> Unit = { _, _, _ -> },
    val defaultProtonId: String? = null,
    val onDefaultProton: (protonId: String) -> Unit = {},
    val onGameProton: (appId: Long, protonId: String?) -> Unit = { _, _ -> },
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SessionDrawer(open: Boolean, requestedPage: SessionDrawerPage, controllerActive: Boolean, onPageChange: (SessionDrawerPage) -> Unit, a: DrawerActions, docked: Boolean = false,
    backRequest: Int = 0, onLayerChange: (Boolean) -> Unit = {}) {
    val pages = sessionDrawerPages(a.achievementsGame != null)
    val page = requestedPage.takeIf { it in pages } ?: pages.first()
    var managing by rememberSaveable { mutableStateOf(false) }
    var releaseSignal by remember { mutableStateOf(0) }
    val drawerContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(requestedPage, pages) { if (page != requestedPage) onPageChange(page) }
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val host = rememberMenuHost()
    val (glasses, glassesSettings) = rememberGlasses()
    remember { DrawerSectionState.load(drawerContext) }
    var appToChooseDisplay by remember { mutableStateOf<HomeApp.LaunchableApp?>(null) }
    var confirmStop by remember { mutableStateOf(false) }
    var airTriggersShown by remember { mutableStateOf(false) }
    var sheetCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val widthContext = LocalContext.current
    var savedWidth by remember { mutableStateOf(SessionPrefs.drawerWidthDp(widthContext)) }
    var stopCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val pageScroll = remember { SessionDrawerPage.entries.associateWith { ScrollState(0) } }
    val veil by animateFloatAsState(if (open) 1f else 0f, Motion.tw(260), label = "veil")
    val focus = remember { DrawerFocus() }
    val inputModeManager = LocalInputModeManager.current
    val focusManager = LocalFocusManager.current
    // A page kept inside More is one step deeper than the strip: back returns to More before it closes the menu.
    val insideMore = page in pages.inMore()
    val airPanel = airTriggersShown && page == SessionDrawerPage.CONTROLLER && a.airTriggers != null
    BackHandler(enabled = open) {
        when {
            host.open != null -> host.open = null
            airPanel -> airTriggersShown = false
            insideMore -> onPageChange(SessionDrawerPage.MORE)
            else -> a.onClose()
        }
    }
    BackHandler(enabled = open && confirmStop) { confirmStop = false }
    val layerOpen = open && (host.open != null || appToChooseDisplay != null || confirmStop || insideMore || airPanel)
    LaunchedEffect(layerOpen) { onLayerChange(layerOpen) }
    var seenBackRequest by remember { mutableStateOf(backRequest) }
    LaunchedEffect(backRequest) {
        if (backRequest == seenBackRequest) return@LaunchedEffect
        seenBackRequest = backRequest
        when {
            confirmStop -> confirmStop = false
            appToChooseDisplay != null -> appToChooseDisplay = null
            host.open != null -> host.open = null
            airPanel -> airTriggersShown = false
            insideMore -> onPageChange(SessionDrawerPage.MORE)
        }
    }
    LaunchedEffect(page) { host.open = null; appToChooseDisplay = null; managing = false; airTriggersShown = false }
    var airPanelFocused by remember { mutableStateOf(airPanel) }
    LaunchedEffect(airPanel) {
        val moved = airPanel != airPanelFocused
        airPanelFocused = airPanel
        if (!moved || !open || !controllerActive) return@LaunchedEffect
        val target = if (airPanel) "air-triggers-toggle" else "air-triggers"
        repeat(24) {
            androidx.compose.runtime.withFrameNanos { }
            focus.request(target)
            if (focus.focused == target) return@LaunchedEffect
        }
    }
    LaunchedEffect(host.open) {
        if (host.open == "frame-generation") repeat(24) {
            androidx.compose.runtime.withFrameNanos { }
            focus.request("frame-generation")
            if (focus.focused == "frame-generation") return@LaunchedEffect
        }
    }
    LaunchedEffect(a.selectedGameProfileId) {
        if (host.open == "fex" || host.open == "locale") host.open = null
    }
    LaunchedEffect(open, page, a.componentDownloadRevision) {
        if (open && page == SessionDrawerPage.GAMES) {
            a.onGameProfilesPageOpened()
            a.onComponentsRefresh()
            while (true) {
                a.onSelectedGameProfileRefresh()
                delay(1_000)
            }
        }
    }
    LaunchedEffect(open, page) {
        if (open && page == SessionDrawerPage.EFFECTS) a.onScreenEffectsProfilesRefresh()
    }
    LaunchedEffect(open, controllerActive) {
        if (open && !controllerActive) focusManager.clearFocus(force = true)
    }
    var focusedPage by remember { mutableStateOf(page) }
    LaunchedEffect(open, page, controllerActive, host.open, appToChooseDisplay, confirmStop) {
        if (!open) {
            host.open = null
            confirmStop = false
        } else if (controllerActive) {
            inputModeManager.requestInputMode(InputMode.Keyboard)
            if (host.open != null || appToChooseDisplay != null || confirmStop) return@LaunchedEffect
            val turned = page != focusedPage
            focusedPage = page
            if (turned) focus.forget(page)
            val target = focus.target(page) ?: page.firstControl
            repeat(24) {
                androidx.compose.runtime.withFrameNanos { }
                focus.request(target)
                if (focus.focused == target) return@LaunchedEffect
            }
            focus.forget(page)
            // Which sections a page shows depends on the session, so the first one shown takes focus.
            for (key in listOf(page.firstControl) + focus.sections(page)) repeat(2) {
                androidx.compose.runtime.withFrameNanos { }
                focus.request(key)
                if (focus.focused == key) return@LaunchedEffect
            }
        }
    }
    if (!docked && (open || veil > 0.01f)) {
        val closeLabel = stringResource(R.string.common_close)
        Box(
            modifier = Modifier.fillMaxSize()
                .focusProperties { canFocus = false }
                .semantics { contentDescription = closeLabel }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = closeLabel) { host.open = null; a.onClose() },
        )
    }
    androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxSize().exposeTestTags(), contentAlignment = Alignment.CenterEnd) {
        val short = maxHeight < 440.dp
        // At full width the handle's strip sits on the screen's left edge, so the sheet can still be dragged back.
        val maxSheet = (maxWidth - DRAWER_HANDLE_STRIP).coerceAtLeast(0.dp)
        val minSheet = minOf(DRAWER_MIN_WIDTH, maxSheet)
        val defaultSheet = minOf(420.dp, maxWidth * 0.92f)
        val sheetWidth = if (docked) maxWidth else (savedWidth?.dp ?: defaultSheet).coerceIn(minSheet, maxSheet)
        val narrow = sheetWidth < 320.dp
        AnimatedVisibility(
            open,
            enter = if (docked) fadeIn(Motion.tw(160)) else slideInHorizontally(Motion.sp(0.8f, Spring.StiffnessLow)) { it } + fadeIn(Motion.tw(220)),
            exit = if (docked) fadeOut(Motion.tw(140)) else slideOutHorizontally(Motion.tw(240)) { it } + fadeOut(Motion.tw(200)),
        ) {
            FocusGlideHost(Modifier.fillMaxHeight().width(if (docked) sheetWidth else sheetWidth + DRAWER_HANDLE_STRIP)) { Box(Modifier.fillMaxSize().onGloballyPositioned { sheetCoords = it }) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = if (docked) 0.dp else DRAWER_HANDLE_STRIP)
                    .background(if (docked) pal.background else pal.background.copy(alpha = 0.97f))
                    .blockTouches()
                    .focusGroup()
                    .controllerBack {
                        when {
                            host.open != null -> host.open = null
                            airPanel -> airTriggersShown = false
                            managing -> DrawerPages.heldFrom?.let { held ->
                                DrawerPages.rearrange(drawerContext, held)
                                releaseSignal++
                            } ?: run { managing = false }
                            insideMore -> onPageChange(SessionDrawerPage.MORE)
                            else -> a.onClose()
                        }
                    }
                    .padding(12.dp),
            ) {
                val showPicker = a.secondScreenDisplays.isNotEmpty()
                val roomyHeader = sheetWidth >= if (showPicker) 560.dp else 408.dp
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        .then(if (roomyHeader) Modifier else Modifier.horizontalScroll(rememberScrollState())),
                ) {
                    SteamActionPill(
                        stringResource(R.string.common_close), Icons.Outlined.Close, focus.track(page, "close"),
                    ) { host.open = null; (a.onDismissScreen ?: a.onClose)() }
                    if (showPicker) Box(if (roomyHeader) Modifier.weight(1f) else Modifier) {
                        ScreenPickerChip(
                            ScreenPicker(
                                secondScreenModes(a.secondScreenNone, com.droiddeck.launcher.session.SessionState.deckPad, a.sessionPanelsAvailable, a.desktopAvailable),
                                a.secondScreenMode, onPick = { host.open = null; a.onSecondScreenMode(it) },
                                onMenu = if (docked) ({ host.open = null; a.onSelectMenuMode() }) else null, menuShown = docked,
                            ),
                            focus.track(page, "screen").testTag("drawer-screen-picker"),
                        )
                    } else if (roomyHeader) Spacer(Modifier.weight(1f))
                    val steamActions = a.steam && a.onSteamMenu != null && a.onQam != null
                    val qamInteraction = remember { MutableInteractionSource() }
                    var qamStartedOnPress by remember { mutableStateOf(false) }
                    if (steamActions) LaunchedEffect(qamInteraction) {
                        qamInteraction.interactions.collect { interaction ->
                            if (interaction is PressInteraction.Press) {
                                qamStartedOnPress = true
                                host.open = null
                                a.onQam?.invoke()
                            } else if (interaction is PressInteraction.Cancel) {
                                qamStartedOnPress = false
                            }
                        }
                    }
                    BarActions(
                        onMenu = null, menuActive = false,
                        onSteam = if (steamActions) ({ host.open = null; a.onSteamMenu?.invoke() }) else null,
                        onQam = if (steamActions) ({
                            host.open = null
                            if (!qamStartedOnPress) a.onQam?.invoke()
                            qamStartedOnPress = false
                        }) else null,
                        menuModifier = focus.track(page, "menu"),
                        steamModifier = focus.track(page, "steam"),
                        qamModifier = focus.track(page, "qam"),
                        qamInteraction = qamInteraction,
                        onQamConfirm = { host.open = null; a.onQam?.invoke() },
                        showShortcuts = !docked,
                    )
                }
                    StopSessionButton(modifier = focus.track(page, "stop").onGloballyPositioned { stopCoords = it }) { host.open = null; confirmStop = true }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                ) {
                    DrawerBumper("LB", stringResource(R.string.drawer_prev_page), modifier = focus.track(page, "prev")) {
                        host.open = null; onPageChange(pages.strip().step(pages.tabFor(page), -1))
                    }
                    DrawerPageTabs(page = pages.tabFor(page), pages = pages.strip(), compact = true, modifier = Modifier.weight(1f)) { index -> host.open = null; onPageChange(index) }
                    DrawerBumper("RB", stringResource(R.string.drawer_next_page), modifier = focus.track(page, "next")) {
                        host.open = null; onPageChange(pages.strip().step(pages.tabFor(page), 1))
                    }
                }
                if (insideMore && !managing && !airPanel) DrawerMoreBack(stringResource(page.title), focus.track(page, "more-back")) { host.open = null; onPageChange(SessionDrawerPage.MORE) }
                if (airPanel && !managing) DrawerMoreBack(stringResource(R.string.air_triggers_title), focus.track(page, "air-triggers-back"),
                    parent = stringResource(page.title)) { host.open = null; airTriggersShown = false }
                if (managing) ManageDrawerPages(
                    offeredDrawerPages(a.achievementsGame != null),
                    Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp, start = 14.dp, end = 14.dp),
                    releaseSignal,
                ) { managing = false } else {
                // The agent's chat scrolls itself and keeps its composer at the bottom, so it takes the height left.
                if (page == SessionDrawerPage.AGENT) AgentPageWithControls(
                    Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp, start = 14.dp, end = 14.dp),
                    inputModifier = focus.track(page, "agent-input"),
                    visible = open,
                    startTyping = false,
                    showControlsWithoutKeyboard = true,
                ) else Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(pageScroll.getValue(page)),
                ) {
                    val track: (String) -> Modifier = { key -> focus.track(page, key) }
                    val sections = remember(page) { DrawerSections(drawerContext, track) }
                    CompositionLocalProvider(LocalChipMinWidth provides 96.dp, LocalCompactSettings provides true, LocalDrawerSections provides sections) {
                    DrawerColumns(two = sheetWidth >= DRAWER_TWO_COLUMN_WIDTH && page.inColumns) {
                    when (page) {
                        SessionDrawerPage.CONTROLLER -> {
                            val airTriggers = a.airTriggers
                            if (airPanel && airTriggers != null) AirTriggersPanel(host, airTriggers, a, track)
                            else DrawerControllerPage(host, a, a.controllerConnected || controllerActive, track) { host.open = null; airTriggersShown = true }
                        }
                        SessionDrawerPage.HUD -> DrawerPerformancePage(host, a, track)
                        SessionDrawerPage.POWER -> DrawerPowerPage(host, a, track)
                        SessionDrawerPage.FRAMEGEN -> DrawerFrameGenPage(host, a, track)
                        SessionDrawerPage.DISPLAY -> DrawerDisplayPage(host, a, track)
                        SessionDrawerPage.EFFECTS -> ScreenEffectsGroup(host, a, track)
                        SessionDrawerPage.GAMES -> DrawerGamePage(host, a, track)
                        SessionDrawerPage.TASKS -> TasksPage { key -> focus.track(page, key) }
                        SessionDrawerPage.VR -> DrawerVrPage(host, a, glasses, glassesSettings, track)
                        SessionDrawerPage.SESSION -> DrawerSessionPage(host, a, track) { app ->
                            host.open = null
                            launchAndroidAppOnDisplay(
                                drawerContext, a.secondScreenDisplays.firstOrNull { it.id == a.selectedSecondScreenDisplay }
                                    ?: a.secondScreenDisplays.firstOrNull(),
                                onLaunch = { a.onLaunchAndroidApp(app, it) }, onAsk = { appToChooseDisplay = app },
                            )
                        }
                        SessionDrawerPage.MORE -> DrawerMorePage(host, pages.inMore(), a, { host.open = null; onPageChange(it) }, { host.open = null; managing = true }, track)
                        SessionDrawerPage.ACHIEVEMENTS -> a.achievementsGame?.let { DrawerAchievementsPage(it, a.achievementsTitle, track) }
                        SessionDrawerPage.AGENT -> Unit
                    }
                    }
                } }
                }
            }
            if (!docked) DrawerResizeHandle(
                width = sheetWidth, min = minSheet, max = maxSheet,
                onWidth = { savedWidth = it.value.roundToInt() },
                onCommit = { savedWidth?.let { SessionPrefs.setDrawerWidthDp(widthContext, it) } },
                modifier = Modifier.align(Alignment.CenterStart).then(focus.track(page, "resize")),
            )
            StopConfirm(
                open = confirmStop,
                pill = sheetCoords?.let { sc -> stopCoords?.takeIf { it.isAttached && sc.isAttached }?.let { sc.localBoundingBoxOf(it, clipBounds = false) } },
                controllerActive = controllerActive,
                onCancel = { confirmStop = false },
                onStop = { onScreen ->
                    confirmStop = false
                    val from = a.onStopFrom
                    if (from != null) from(onScreen) else a.onStop()
                },
            )
            } }
        }
    }

    appToChooseDisplay?.let { app ->
        val secondaryDisplay = a.secondScreenDisplays.firstOrNull { it.id == a.selectedSecondScreenDisplay }
            ?: a.secondScreenDisplays.firstOrNull()
        ChooseAppDisplayDialog(
            app = app,
            secondaryDisplay = secondaryDisplay,
            onPrimary = {
                appToChooseDisplay = null
                a.onLaunchAndroidApp(app, Display.DEFAULT_DISPLAY)
            },
            onSecondary = {
                appToChooseDisplay = null
                secondaryDisplay?.let { a.onLaunchAndroidApp(app, it.id) }
            },
            onDismiss = { appToChooseDisplay = null },
        )
    }
}

@Composable
private fun DrawerControllerPage(host: MenuHost, a: DrawerActions, padConnected: Boolean, track: (String) -> Modifier, onAirTriggers: () -> Unit) {
    val on = stringResource(R.string.widgets_on)
    val off = stringResource(R.string.widgets_off)
    val padTag = if (padConnected) stringResource(R.string.drawer_tag_controller) else null
    val noPadTag = if (padConnected) null else stringResource(R.string.drawer_tag_no_controller)
    DrawerControlsGroup(host, a, track)
    val c = a.controller
    val padTypes = listOf(SessionPrefs.CONTROLLER_DECK to stringResource(R.string.mode_controller_deck),
        SessionPrefs.CONTROLLER_STEAM to stringResource(R.string.mode_controller_steam),
        SessionPrefs.CONTROLLER_DS4 to stringResource(R.string.mode_controller_ds4),
        SessionPrefs.CONTROLLER_DUALSENSE to stringResource(R.string.mode_controller_dualsense),
        SessionPrefs.CONTROLLER_SWITCH_PRO to stringResource(R.string.mode_controller_switch_pro),
        SessionPrefs.CONTROLLER_XBOX360 to stringResource(R.string.mode_controller_x360))
    val rumbleLabel = stringResource(R.string.ctrl_rumble)
    val airTriggers = a.airTriggers
    val airTriggersLabel = stringResource(R.string.air_triggers_title)
    val directControllerLabel = stringResource(R.string.ctrl_direct_controller)
    if (a.padType != null || c != null || airTriggers != null || a.directController != null) SettingsGroup(
        stringResource(R.string.input_device_settings), key = "controller-pad", tag = padTag,
        detail = summary(a.padType?.let { padTypes.labelOf(it) }, c?.let { "$rumbleLabel ${if (it.rumble) on else off}" },
            airTriggers?.let { "$airTriggersLabel ${if (it.enabled) on else off}" },
            a.directController?.let { "$directControllerLabel ${if (it) on else off}" }),
    ) {
        a.padType?.let { type ->
            ChoiceRow(host, "pad-type", stringResource(R.string.input_virtual_controller), stringResource(R.string.input_virtual_controller_hint),
                padTypes, type, chipModifier = track("pad-type"), onPick = a.onPadType)
            if (type == SessionPrefs.CONTROLLER_SWITCH_PRO) SwitchProInputRow(host, track("switch-pro-input"), a.onSwitchProInput)
        }
        c?.let {
            ToggleRow(host, "rumble", rumbleLabel, null, it.rumble, chipModifier = track("rumble"), onChange = a.onRumble)
            if (a.inputGame != null) {
                val following = stringResource(R.string.game_settings_default) + " (" + stringResource(R.string.ctrl_percent, it.deadZone) + ")"
                ChoiceRow(host, "game-dead-zone", stringResource(R.string.ctrl_dead_zone), stringResource(R.string.flow_scope_this_game),
                    listOf(GAME_DEAD_ZONE_DEFAULT to following) + ControllerPrefs.deadZones.map { zone -> zone to stringResource(R.string.ctrl_percent, zone) },
                    a.gameDeadZone ?: GAME_DEAD_ZONE_DEFAULT, chipModifier = track("game-dead-zone")) { picked ->
                    a.onGameDeadZone(picked.takeUnless { it == GAME_DEAD_ZONE_DEFAULT })
                }
            }
        }
        a.directController?.let {
            ToggleRow(host, "direct-controller", directControllerLabel, null, it, chipModifier = track("direct-controller"), onChange = a.onDirectController)
        }
        airTriggers?.let {
            ActionRow(airTriggersLabel, if (it.enabled) on else off, stringResource(R.string.air_triggers_open), onAirTriggers,
                modifier = track("air-triggers"))
        }
    }
    val oscValue = if (!a.steam && a.oscMode == SessionPrefs.OSC_STEAM_TOUCH) SessionPrefs.OSC_AUTO else a.oscMode
    val source = touchSource(oscValue)
    val sources = listOfNotNull(if (a.steam) TOUCH_STEAM to stringResource(R.string.osc_steam_touch) else null,
        TOUCH_DROIDDECK to stringResource(R.string.flow_touch_droiddeck), TOUCH_OFF to stringResource(R.string.widgets_off))
    val shows = listOfNotNull(SessionPrefs.OSC_AUTO to stringResource(R.string.common_auto), SessionPrefs.OSC_ALWAYS to stringResource(R.string.common_always),
        if (a.steam) SessionPrefs.OSC_STEAM_QAM to stringResource(R.string.flow_show_steam_qam) else null)
    SettingsGroup(stringResource(R.string.flow_touch_controls), key = "controller-osc", tag = noPadTag,
        detail = summary(sources.labelOf(source), if (source == TOUCH_DROIDDECK) shows.labelOf(oscValue) else null, c?.let { "${it.size}%" }, c?.let { "${it.onScreenOpacity}%" })) {
        ChoiceRow(host, "osc", stringResource(R.string.flow_touch_type), stringResource(R.string.flow_scope_every_game), sources, source, chipModifier = track("osc")) { picked ->
            if (picked != source) a.onOsc(touchMode(picked))
        }
        if (source == TOUCH_DROIDDECK) ChoiceRow(host, "osc-show", stringResource(R.string.flow_show), stringResource(R.string.mode_osc_note), shows, oscValue,
            chipModifier = track("osc-show"), onPick = a.onOsc)
        c?.let {
            SliderRow(stringResource(R.string.flow_size_overall), null, it.size, 80..125, step = 5,
                format = { v -> "$v%" }, modifier = track("controller-size"), onChange = a.onControllerSize)
            SliderRow(stringResource(R.string.ctrl_opacity), null, it.onScreenOpacity, ControllerPrefs.onScreenOpacityRange, step = 5,
                format = { v -> "$v%" }, modifier = track("controller-opacity").testTag("controller-opacity"),
                onChange = a.onControllerOpacity)
        }
        a.adaptiveSticks?.let { adaptive ->
            ToggleRow(host, "adaptive-sticks", stringResource(R.string.ctrl_adaptive), null, adaptive,
                chipModifier = track("adaptive-sticks"), onChange = a.onAdaptiveSticks)
        }
        if (a.showFloatingSteamControls) {
            ToggleRow(host, "rear-buttons", stringResource(R.string.osc_rear_buttons), null, a.oscRearButtons,
                chipModifier = track("rear-buttons"), onChange = a.onOscRearButtons)
            ToggleRow(host, "trackpads", stringResource(R.string.osc_trackpads), null, a.oscTrackpads,
                chipModifier = track("trackpads"), onChange = a.onOscTrackpads)
        }
        for ((button, shown) in a.quickButtons) {
            val key = "quick-${button.name.lowercase()}"
            ToggleRow(host, key, stringResource(quickButtonLabel(button)), null, shown,
                chipModifier = track(key)) { a.onQuickButton(button, it) }
        }
        if (a.steam && a.unfoldedControls != null) ToggleRow(host, "unfolded-controls", stringResource(R.string.unfolded_controls),
            stringResource(R.string.unfolded_controls_hint), a.unfoldedControls,
            chipModifier = track("unfolded-controls"), onChange = a.onUnfoldedControls)
        a.deckPanel?.let { panel ->
            ChoiceRow(host, "deck-panel", stringResource(R.string.ctrl_layout), null,
                com.droiddeck.launcher.input.DeckPanel.entries.map { it to stringResource(it.label) }, panel,
                chipModifier = track("deck-panel"), onPick = a.onDeckPanel)
        }
        if (a.steam && a.unfoldedControls == true) ToggleRow(host, "unfolded-controls-with-controller",
            stringResource(R.string.unfolded_controls_with_controller),
            stringResource(R.string.unfolded_controls_with_controller_hint), a.unfoldedControlsWithController,
            chipModifier = track("unfolded-controls-with-controller"),
            onChange = a.onUnfoldedControlsWithController)
    }
    val touchChoices = listOf(SessionPrefs.TOUCH_AUTO to stringResource(R.string.drawer_touch_auto, a.touchAuto), SessionPrefs.TOUCH_PAD to stringResource(R.string.mode_touch_touchpad), SessionPrefs.TOUCH_DIRECT to stringResource(R.string.mode_touch_direct), SessionPrefs.TOUCH_GESTURES to stringResource(R.string.mode_touch_gestures), SessionPrefs.TOUCH_OFF to stringResource(R.string.widgets_off))
    SettingsGroup(stringResource(R.string.flow_mouse_touch), key = "controller-touch", tag = noPadTag, detail = touchChoices.labelOf(a.touchMode)) {
        ChoiceRow(host, "touch", stringResource(R.string.input_touchscreen), stringResource(R.string.input_touchscreen_hint) + " " + stringResource(R.string.flow_scope_every_game),
            touchChoices, a.touchMode, chipModifier = track("touch"), onPick = a.onTouch)
        if (a.touchActive == SessionPrefs.TOUCH_PAD) RelativeMouseRow(host, a, track("relative-mouse"))
        if (a.touchActive == SessionPrefs.TOUCH_DIRECT)
            ToggleRow(host, "direct-cursor", stringResource(R.string.input_touch_cursor),
                stringResource(R.string.input_touch_cursor_hint), a.directCursor,
                chipModifier = track("direct-cursor"), onChange = a.onDirectCursor)
        when (a.touchActive) {
            SessionPrefs.TOUCH_GESTURES -> ActionRow(stringResource(R.string.gesture_settings), null,
                stringResource(R.string.ctrl_edit), a.onGestureSettings, modifier = track("gesture-settings"))
            SessionPrefs.TOUCH_DIRECT -> ChoiceRow(host, "long-press", stringResource(R.string.input_touch_hold), perGame(a, stringResource(R.string.input_touch_hold_hint)),
                listOf(MOUSE_BEHAVIOR_NONE to stringResource(R.string.gesture_hold_left),
                    MOUSE_BEHAVIOR_CLICK to stringResource(R.string.gesture_right_click),
                    MOUSE_BEHAVIOR_HOLD to stringResource(R.string.gesture_hold_right)),
                a.directHoldBehavior, chipModifier = track("long-press"), onPick = a.onDirectHoldBehavior)
        }
        ToggleRow(host, "evdev-mouse", stringResource(R.string.drawer_evdev_mouse), null, a.evdevMouse,
            chipModifier = track("evdev-mouse"), onChange = a.onEvdevMouse)
        if (a.touchActive != SessionPrefs.TOUCH_PAD) RelativeMouseRow(host, a, track("relative-mouse"))
    }
    a.pen?.let { PenSettingsGroup(host, it, track = track, onPick = a.onPen, onPalm = a.onPenPalm) }
    val backOrders = listOf(false to stringResource(SessionPrefs.BACK_MENU_THEN_QAM), true to stringResource(SessionPrefs.BACK_QAM_THEN_MENU))
    SettingsGroup(stringResource(R.string.shortcuts_title), key = "controller-shortcuts",
        detail = if (a.steam) summary(backOrders.labelOf(a.backActionsInverted), stringResource(R.string.back_tap_ms, a.backDoubleTapMs)) else null) {
        if (a.steam) ToggleRow(host, "back-hold", stringResource(R.string.back_hold),
            stringResource(R.string.back_hold_hint), a.backHold,
            chipModifier = track("back-hold"), onChange = a.onBackHold)
        if (a.steam) ChoiceRow(host, "back-actions", stringResource(R.string.input_back_taps), stringResource(R.string.input_back_taps_hint),
            backOrders, a.backActionsInverted, chipModifier = track("back-actions"), onPick = a.onBackActionsInverted)
        if (a.steam) ChoiceRow(host, "back-double-tap", stringResource(R.string.back_double_tap_window), null,
            SessionPrefs.BACK_DOUBLE_TAP_MS_OPTIONS.map { it to stringResource(R.string.back_tap_ms, it) },
            a.backDoubleTapMs, chipModifier = track("back-double-tap"), onPick = a.onBackDoubleTapMs)
        PhysicalShortcutRows(modifierFor = { track("physical-shortcut-${it.name}") })
        if (a.secondScreenDisplays.isNotEmpty()) ToggleRow(host, "docked-menu-controller", stringResource(R.string.drawer_docked_menu_controller),
            null, a.dockedMenuController,
            chipModifier = track("docked-menu-controller"), onChange = a.onDockedMenuController)
        ToggleRow(host, "corner-tap", stringResource(R.string.drawer_corner_tap),
            stringResource(R.string.drawer_corner_tap_hint), a.cornerTap,
            chipModifier = track("corner-tap"), onChange = a.onCornerTap)
    }
    val keyboardContext = LocalContext.current
    remember { PcKeyboardPrefs.load(keyboardContext) }
    SettingsGroup(stringResource(R.string.drawer_section_keyboard_layout), key = "controller-keyboard",
        detail = summary("${PcKeyboardPrefs.size}%", "${PcKeyboardPrefs.opacity}%")) {
        var desktopKeyboardDefault by remember { mutableStateOf(SessionPrefs.desktopKeyboard(keyboardContext)) }
        ChoiceRow(host, "desktop-keyboard", stringResource(R.string.drawer_desktop_keyboard), null,
            listOf(
                DesktopKeyboard.PC to stringResource(R.string.drawer_pc_keyboard),
                DesktopKeyboard.ANDROID to stringResource(R.string.drawer_android_keyboard),
                DesktopKeyboard.NONE to stringResource(R.string.drawer_desktop_keyboard_none),
            ),
            desktopKeyboardDefault, chipModifier = track("desktop-keyboard")) {
            desktopKeyboardDefault = it
            a.onDesktopKeyboard(it)
        }
        if (a.wowChatShown) ChoiceRow(
            host, "wow-chat", stringResource(R.string.wow_chat_title), null,
            listOf(
                null to stringResource(R.string.wow_chat_ask),
                SessionPrefs.WOW_CHAT_VOICE to stringResource(R.string.wow_chat_voice),
                SessionPrefs.WOW_CHAT_KEYBOARD to stringResource(R.string.pckb_android),
                SessionPrefs.WOW_CHAT_GAME to stringResource(R.string.wow_chat_game),
            ),
            a.wowChat, chipModifier = track("wow-chat"), onPick = a.onWowChat,
        )
        SliderRow(
            stringResource(R.string.pckb_size), stringResource(R.string.pckb_size_hint),
            PcKeyboardPrefs.size, SessionPrefs.PC_KEYBOARD_SIZE_RANGE, step = 1,
            format = { "$it%" }, modifier = track("pckb-size"),
            onChange = { PcKeyboardPrefs.setSize(keyboardContext, it) })
        SliderRow(
            stringResource(R.string.pckb_opacity), stringResource(R.string.pckb_opacity_hint),
            PcKeyboardPrefs.opacity, SessionPrefs.PC_KEYBOARD_OPACITY_RANGE, step = 5,
            format = { "$it%" }, modifier = track("pckb-opacity"),
            onChange = { PcKeyboardPrefs.setOpacity(keyboardContext, it) })
        MultiRow(
            host, "pckb-hidden", stringResource(R.string.pckb_hidden_keys),
            stringResource(R.string.pckb_hidden_keys_hint),
            listOf(
                0 to stringResource(R.string.pckb_group_function),
                1 to stringResource(R.string.pckb_group_nav),
                2 to stringResource(R.string.pckb_group_arrows),
            ),
            PC_KEY_GROUP_IDS.filterValues { it in PcKeyboardPrefs.hiddenKeys }.keys,
            onToggle = { id, shown -> PcKeyboardPrefs.toggleHiddenKey(keyboardContext, PC_KEY_GROUP_IDS.getValue(id), shown) })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        DrawerOutlineButton(stringResource(R.string.drawer_pc_keyboard), modifier = Modifier.weight(1f).height(48.dp).then(track("hardware"))) {
            host.open = null; a.onHardwareKeyboard()
        }
        DrawerOutlineButton(stringResource(R.string.drawer_android_keyboard), modifier = Modifier.weight(1f).height(48.dp).then(track("android"))) {
            host.open = null; a.onKeyboard()
        }
    }
}

@Composable
private fun DrawerPerformancePage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val offLabel = stringResource(R.string.frame_gen_off)
    val limit = if (a.direct && a.fpsLimit > 0) "${stringResource(R.string.drawer_frame_limit)} ${a.fpsLimit}" else null
    SettingsGroup(stringResource(R.string.drawer_section_pacing), key = "performance-pacing", detail = summary(limit)) {
        if (a.direct) SliderRow(
            stringResource(R.string.drawer_frame_limit), stringResource(R.string.drawer_frame_limit_note),
            a.fpsLimit.takeIf { it > 0 } ?: SessionPrefs.FPS_LIMIT_OFF,
            SessionPrefs.FPS_LIMIT_OFF..SessionPrefs.FPS_LIMIT_MAX, step = 5,
            format = { if (it <= SessionPrefs.FPS_LIMIT_OFF) offLabel else it.toString() },
            modifier = track("fps-limit"),
            onChange = { a.onFpsLimit(if (it <= SessionPrefs.FPS_LIMIT_OFF) 0 else it) })
        if (a.steam && !a.direct && a.onQam != null) SettingsRow(
            stringResource(R.string.drawer_frame_limit), stringResource(R.string.drawer_frame_limit_steam_hint),
        ) {
            DrawerOutlineButton(stringResource(R.string.drawer_open_steam_qam), modifier = track("fps-limit-steam")) {
                host.open = null
                a.onQam?.invoke()
            }
        }
        if (a.blackFrameInsertionAvailable) ToggleRow(host, "bfi", stringResource(R.string.drawer_bfi),
            stringResource(R.string.drawer_bfi_note), a.blackFrameInsertion,
            chipModifier = track("bfi"), onChange = a.onBlackFrameInsertion)
        ToggleRow(host, "low-latency", stringResource(R.string.drawer_low_latency),
            stringResource(R.string.drawer_low_latency_hint), a.lowLatency,
            chipModifier = track("low-latency"), onChange = a.onLowLatency)
    }
    DroidDeckHudSettings(host, a, track)
}



@Composable
private fun DrawerFrameGenSettings(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val fgLabel = FrameGen.label(LocalContext.current, a.frameGen)
    val scope = if (a.frameGenTargetGameId != null)
        "${stringResource(R.string.frame_gen_scope_game)} · ${a.frameGenTargetGameName ?: "ID ${a.frameGenTargetGameId}"}"
    else stringResource(R.string.frame_gen_scope_global)

    SettingsGroup(stringResource(R.string.frame_gen_title), compact = true, key = "frame-generation", detail = summary(fgLabel, scope)) {
        FrameGenMenu(
            mode = a.frameGen,
            lossless = a.lossless,
            installLossless = a.installLossless,
            onPick = a.onFrameGenPick,

            gameProfileId = a.frameGenTargetGameId,
            hasGameOverride = a.hasGameOverride,
            onResetGame = a.onFrameGenReset,
            onLsfgFlowScale = a.onLsfgFlowScale,
            liveProfile = a.liveFrameGen,
            focusModifier = track("frame-generation"),
            sessionHost = host,
        )
    }
}

@Composable
private fun DrawerFrameGenPage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    DrawerFrameGenSettings(host, a, track)
    val effect = a.hexen ?: return
    val on = stringResource(if (effect.enabled) R.string.hexen_on else R.string.hexen_off)
    val ready = com.droiddeck.launcher.HexenPack.ready(LocalContext.current, effect.gpu, effect.detail)
    SettingsGroup(stringResource(R.string.hexen_title), compact = true, key = "hexen",
        detail = if (!ready) stringResource(R.string.hexen_setup) else summary(on, "${effect.strength}%")) {
        if (effect.hasNpu) ChoiceRow(host, "hexen-backend", stringResource(R.string.hexen_backend), null,
            listOf(false to "NPU", true to "GPU"), effect.gpu,
            chipModifier = track("hexen-backend"), onPick = effect::select)
        SettingsRow(stringResource(R.string.hexen_effect),
            if (!ready) stringResource(R.string.hexen_missing)
            else effect.status.ifEmpty { stringResource(R.string.hexen_hint) }) {
            PadTextButton(onClick = effect::toggle, enabled = ready || effect.enabled, modifier = track("hexen")) { Text(on) }
        }
        if (ready) {
            if (!effect.gpu && effect.hasDetail) ChoiceRow(host, "hexen-field", stringResource(R.string.hexen_field),
                stringResource(R.string.hexen_detail_cost),
                listOf(false to "128 × 64", true to "320 × 192"), effect.detail,
                chipModifier = track("hexen-field"), onPick = effect::chooseDetail)
            ChoiceRow(host, "hexen-strength", stringResource(R.string.hexen_strength), null,
                com.droiddeck.launcher.hexenStrengths.map { it to "$it%" }, effect.strength,
                chipModifier = track("hexen-strength"), onPick = effect::adjust)
            ChoiceRow(host, "hexen-view", stringResource(R.string.hexen_view), null,
                listOf(false to stringResource(R.string.hexen_full), true to stringResource(R.string.hexen_split)),
                effect.split, chipModifier = track("hexen-view"), onPick = effect::compare)
            if (!effect.gpu) ChoiceRow(host, "hexen-rate", stringResource(R.string.hexen_rate), null,
                listOf(5, 10, 15, 20, 30).map { it to "$it Hz" }, effect.rate,
                chipModifier = track("hexen-rate"), onPick = effect::setLimit)
            if (!effect.gpu) ToggleRow(host, "hexen-motion", stringResource(R.string.hexen_motion),
                null, effect.stabilize, chipModifier = track("hexen-motion"), onChange = effect::setStabilization)
            if (effect.gpu) {
                ChoiceRow(host, "hexen-duty", stringResource(R.string.hexen_duty), stringResource(R.string.hexen_gpu_cost),
                    listOf(0 to stringResource(R.string.hexen_manual), 10 to "10%", 20 to "20%", 35 to "35%"),
                    effect.duty, chipModifier = track("hexen-duty"), onPick = effect::chooseDuty)
                if (effect.duty == 0 && effect.enabled) SettingsRow(stringResource(R.string.hexen_manual), null) {
                    PadTextButton(onClick = effect::refreshLighting, modifier = track("hexen-refresh")) {
                        Text(stringResource(R.string.hexen_refresh))
                    }
                }
            }
            SettingsRow(stringResource(R.string.hexen_float), null) {
                PadTextButton(onClick = effect::toggleStats, modifier = track("hexen-stats")) {
                    Text(stringResource(if (effect.showStats) R.string.hexen_on else R.string.hexen_off))
                }
            }
        }
    }
}


@Composable
private fun DrawerDisplayPage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val orientations = SessionPrefs.orientationOptions.map { (value, label) -> value to stringResource(label) }
    SettingsGroup(stringResource(R.string.drawer_page_display), key = "display",
        detail = summary(if (a.gameZoomAvailable) "${(a.gameZoom * 100.0f).toInt()}%" else null, orientations.labelOf(a.orientation))) {
        if (a.gameZoomAvailable) GameZoomRow(a.gameZoom, track, a.onGameZoom)
        ChoiceRow(host, "orientation", stringResource(R.string.setup_session_orientation), null,
            orientations, a.orientation, chipModifier = track("orientation"), onPick = a.onOrientation)
        ChoiceRow(host, "session-fullscreen", stringResource(R.string.setup_session_fullscreen),
            stringResource(R.string.setup_fullscreen_on),
            FullscreenMode.entries.map { it to stringResource(it.label) }, a.fullscreenMode,
            chipModifier = track("session-fullscreen"), onPick = a.onFullscreenMode)
        if (a.steam) PicturePositionRow(host, a.picturePosition, track("picture-position"), onPick = a.onPicturePosition)
    }
    val filters = SessionPrefs.upscalerChoices(LocalContext.current)
    val integer = stringResource(if (a.integerScaling) R.string.display_scaling_integer else R.string.display_scaling_fit)
    SettingsGroup(stringResource(R.string.display_image_scaling), key = "display-scaling",
        detail = summary(filters.labelOf(a.upscaler), integer.takeIf { a.steam })) {
        if (a.steam) SettingsRow(stringResource(R.string.display_integer_scaling), null) {
            PadTextButton(onClick = { a.onIntegerScaling(!a.integerScaling) }, modifier = track("integer-scaling")) { Text(integer) }
        }
        ChoiceRow(host, "upscaler", stringResource(R.string.display_filter), null, filters, a.upscaler,
            note = stringResource(R.string.display_filter_note),
            chipModifier = track("upscaler"), onPick = a.onUpscaler)
        if (SessionPrefs.upscalerHasSharpness(a.upscaler)) SliderRow(
            stringResource(R.string.display_sharpness), null, a.upscaleSharpness, 0..100, step = 5,
            format = { "$it%" }, modifier = track("upscale-sharpness"), onChange = a.onUpscaleSharpness)
        if (SessionPrefs.upscalerIsSpatial(a.upscaler) && a.frameGen.engine != FrameGen.ENGINE_OFF) {
            val autoAfter = SessionPrefs.autoUpscaleOrderHint(
                a.upscaler,
                // What the compositor runs: a profile picked in the menu, or the game selected in Steam, need not be it.
                a.liveFrameGen?.mode,
                // SteamVR runs the Cardboard pass too, and so does every glasses picture but a flat one in 2D mode.
                // Which of them is on is not read here, so "after" is not named while glasses are plugged in.
                // "Before" still is where Auto picks it: that line is true with or without the pass.
                afterMayBeUnavailable = a.effects.any || a.cardboard.enabled || a.glassesPresent ||
                    a.steamVr == SteamVr.Status.RUNNING,
                appliesToLiveOutput = a.screenEffectsAppliesToLiveOutput,
                lsfg4 = FrameGen.lsfgModel(LocalContext.current) == FrameGen.LSFG_MODEL_4,
            )
            val orderHint = if (a.upscaleFrameGenOrder == SessionPrefs.UPSCALE_ORDER_AUTO) autoAfter?.let {
                stringResource(if (it) R.string.display_upscale_order_auto_after else R.string.display_upscale_order_auto_before)
            } else null
            ChoiceRow(
                host, "upscale-framegen-order", stringResource(R.string.display_upscale_order), orderHint,
                SessionPrefs.upscaleOrderChoices(LocalContext.current), a.upscaleFrameGenOrder,
                note = stringResource(R.string.display_upscale_order_note),
                chipModifier = track("upscale-framegen-order"), onPick = a.onUpscaleFrameGenOrder,
            )
        }
    }
    SecondScreenGroup(host, a, track)
}

private const val GAME_DEAD_ZONE_DEFAULT = -1
private const val GAME_ZOOM_MIN = 100
private const val GAME_ZOOM_MAX = 300
private const val GAME_ZOOM_STEP = 25
private const val GAME_ZOOM_INTERVALS = (GAME_ZOOM_MAX - GAME_ZOOM_MIN) / GAME_ZOOM_STEP

@Composable
internal fun GameZoomRow(
    zoom: Float,
    track: (String) -> Modifier,
    onZoom: (Float) -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val label = stringResource(R.string.game_zoom_title)
    val percent = (zoom * 100f).roundToInt().coerceIn(GAME_ZOOM_MIN, GAME_ZOOM_MAX)
    val value = stringResource(R.string.game_zoom_value, percent)
    fun detent(value: Float): Int = ((value - GAME_ZOOM_MIN) / GAME_ZOOM_STEP).roundToInt()
    val selectedDetent = detent(percent.toFloat())
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme

    fun chooseDetent(index: Int) {
        val next = GAME_ZOOM_MIN + index.coerceIn(0, GAME_ZOOM_INTERVALS) * GAME_ZOOM_STEP
        if (next != percent) onZoom(next / 100f)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                color = colors.onSurface, modifier = Modifier.testTag("game-zoom-value"))
        }
        Slider(
            value = (GAME_ZOOM_MIN + selectedDetent * GAME_ZOOM_STEP).toFloat(),
            onValueChange = { chooseDetent(detent(it)) },
            valueRange = GAME_ZOOM_MIN.toFloat()..GAME_ZOOM_MAX.toFloat(),
            steps = GAME_ZOOM_INTERVALS - 1,
            interactionSource = source,
            modifier = track("game-zoom-slider").fillMaxWidth().heightIn(min = 48.dp)
                .glideBorder(focused, RoundedCornerShape(10.dp), pal.signal)
                .testTag("game-zoom-slider")
                .semantics { contentDescription = label; stateDescription = value }
                .onPreviewKeyEvent { event ->
                    val delta = when (event.key) {
                        Key.DirectionLeft -> if (rtl) 1 else -1
                        Key.DirectionRight -> if (rtl) -1 else 1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        chooseDetent(selectedDetent + delta)
                    }
                    true
                },
        )
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
private fun DrawerGamePage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val colors = MaterialTheme.colorScheme
    if (a.steam || a.direct) SelectedGameProfileGroup(host, a, track)
    if (a.steam || a.direct) SettingsGroup(stringResource(R.string.drawer_section_compat), key = "game-compat") {
        DrawerFexPresetRow(host, a, track("fex"))
        DrawerNoSteamRow(host, a, track("no-steam"))
        DrawerLocaleRow(host, a, track("locale"))
        GameEnvironmentRow(
            modifier = track("game-env"),
            showHint = false,
            initialScope = a.selectedGameProfileId?.toString().orEmpty(),
        )
        Text(stringResource(R.string.fex_next_launch), fontSize = 12.sp,
            color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp))
    }
    TextureFilteringGroup(host, a, track)
    if (a.steam || a.direct) DrawerUpscalerGroup(host, a, track)
    ComponentsDrawerPage(host, a, track)
    ComponentDownloadsDrawerGroup(
        host = host,
        catalog = a.componentCatalog,
        catalogAt = a.componentCatalogAt,
        checking = a.componentCatalogChecking,
        packages = a.components?.packages.orEmpty(),
        downloads = a.componentDownloads,
        onRefresh = a.onComponentCatalogRefresh,
        onDownload = a.onComponentDownload,
        track = track,
    )
}

@Composable
private fun DrawerVrPage(host: MenuHost, a: DrawerActions, glasses: com.droiddeck.launcher.glasses.GlassesState,
    glassesSettings: com.droiddeck.launcher.glasses.GlassesSettings, track: (String) -> Modifier) {
    val running = a.steamVr == SteamVr.Status.RUNNING
    if (a.glassesPresent) {
        GlassesGroups(host, glasses, glassesSettings, track, onRecenter = a.onGlassesRecenter,
            outputActive = a.glassesOutput, steamVrRunning = running)
        VrControllerGroups(host, track)
    }
    SteamVrGroup(a, track)
    if (!a.glassesOutput) CardboardGroup(host, a, track)
}

@Composable
private fun DrawerSessionPage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier, onLaunch: (HomeApp.LaunchableApp) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DrawerActionButton(stringResource(if (a.paused) R.string.resume_session else R.string.drawer_pause_game),
            if (a.paused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause, modifier = track("pause")) {
            host.open = null
            if (a.paused) a.onResume() else a.onPause()
        }
        if (a.snapshotsOn) DrawerActionButton(
            stringResource(if (a.savingSnapshot) R.string.snapshot_saving else R.string.drawer_save_quit),
            Icons.Outlined.Save, modifier = track("save-quit"),
        ) {
            if (!a.savingSnapshot) {
                host.open = null
                a.onSaveToStorage()
            }
        }
        if (a.pipSupported) DrawerActionButton(stringResource(R.string.pip_title), Icons.Outlined.PictureInPictureAlt, modifier = track("pip")) {
            host.open = null
            a.onPip()
        }
    }
    val suspendChoices = listOf(
        SessionPrefs.SUSPEND_AUTO to stringResource(R.string.common_auto),
        SessionPrefs.SUSPEND_MANUAL to stringResource(R.string.mode_suspend_manual),
        SessionPrefs.SUSPEND_NEVER to stringResource(R.string.common_never),
    ) + if (a.steam) listOf(SessionPrefs.SUSPEND_NATIVE to stringResource(R.string.mode_suspend_native)) else emptyList()
    SettingsGroup(stringResource(R.string.drawer_session_behavior), key = "session-behavior",
        detail = summary(stringResource(R.string.mode_suspend) + " " + suspendChoices.labelOf(a.suspendPolicy).orEmpty())) {
        if (a.micAvailable) ToggleRow(host, "microphone", stringResource(R.string.mode_mic),
            stringResource(R.string.drawer_mic_hint), a.micEnabled,
            chipModifier = track("microphone"), onChange = a.onMicEnabled)
        SuspendPolicyRow(
            host, stringResource(R.string.mode_suspend), null, suspendChoices, a.suspendPolicy,
            note = stringResource(if (a.steam) R.string.mode_suspend_steam_note else R.string.mode_suspend_note),
            steam = a.steam, chipModifier = track("suspend"), onPick = a.onSuspendPolicy,
        )
        if (a.steam && a.suspendPolicy != SessionPrefs.SUSPEND_NEVER) ToggleRow(
            host, "background-downloads", stringResource(R.string.mode_background_downloads),
            stringResource(R.string.mode_background_downloads_hint), a.steamDownloadsInBackground,
            chipModifier = track("background-downloads"), onChange = a.onSteamDownloadsInBackground,
        )
        if (SessionPrefs.DISK_SPILL_AVAILABLE && (a.suspendPolicy != SessionPrefs.SUSPEND_NEVER || a.diskSpill)) ToggleRow(
            host, "disk-spill", stringResource(R.string.mode_disk_spill),
            stringResource(R.string.mode_disk_spill_hint), a.diskSpill,
            chipModifier = track("disk-spill"), onChange = a.onDiskSpill,
        )
        if (a.pipSupported) ToggleRow(host, "pip-auto", stringResource(R.string.pip_auto), null,
            a.pipAutoEnter, chipModifier = track("pip-auto"), onChange = a.onPipAutoEnter)
    }
    if (a.isHomeApp) SettingsGroup(stringResource(R.string.drawer_android_apps), key = "session-apps",
        detail = a.androidApps.take(3).joinToString(", ") { it.label }) {
        if (a.androidApps.isEmpty()) {
            Text(stringResource(R.string.drawer_no_apps), fontSize = 12.sp, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
        } else for (app in a.androidApps) {
            MenuItem(
                app.label, checked = false,
                modifier = track("app:${app.packageName}/${app.className}"),
                leading = {
                    app.icon?.let { icon ->
                        Image(bitmap = icon.asImageBitmap(), contentDescription = null,
                            modifier = Modifier.size(26.dp).clip(RoundedCornerShape(6.dp)))
                    }
                },
            ) { onLaunch(app) }
        }
    }
    // Players reach for Share logs while something is going wrong, so Support never folds.
    CompositionLocalProvider(LocalDrawerSections provides null) { SettingsGroup(stringResource(R.string.drawer_support)) {
        SettingsRow(stringResource(R.string.report_problem), stringResource(R.string.report_problem_hint)) {
            DrawerOutlineButton(stringResource(R.string.drawer_share_logs), modifier = track("share-logs"),
                progress = com.droiddeck.launcher.session.SessionLogShare.progress) {
                host.open = null
                a.onShareLogs()
            }
        }
    } }
    if (!a.isHomeApp) Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        DrawerActionButton(stringResource(R.string.drawer_background), Icons.AutoMirrored.Outlined.ExitToApp,
            modifier = track("background")) { host.open = null; a.onBackground() }
    }
}

private fun <T> List<Pair<T, String>>.labelOf(value: T): String? = firstOrNull { it.first == value }?.second

private fun summary(vararg parts: String?): String = parts.filterNot { it.isNullOrEmpty() }.joinToString(" · ")

internal const val TOUCH_STEAM = "steam"
internal const val TOUCH_DROIDDECK = "droiddeck"
internal const val TOUCH_OFF = "off"

/** Which touch controls a stored mode draws: Steam's, DroidDeck's, or none. How DroidDeck's show is the rest of the mode. */
internal fun touchSource(mode: String) = when (mode) {
    SessionPrefs.OSC_STEAM_TOUCH -> TOUCH_STEAM
    SessionPrefs.OSC_NEVER -> TOUCH_OFF
    else -> TOUCH_DROIDDECK
}

internal fun touchMode(source: String) = when (source) {
    TOUCH_STEAM -> SessionPrefs.OSC_STEAM_TOUCH
    TOUCH_OFF -> SessionPrefs.OSC_NEVER
    else -> SessionPrefs.OSC_AUTO
}

@Composable
private fun DrawerActionButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(8.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 52.dp).clip(shape)
            .background(if (hot) pal.signal.copy(alpha = 0.16f) else colors.surfaceVariant)
            .glideBorder(hot, shape, pal.signal)
            .hoverable(source).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = source, indication = LocalIndication.current, onClick = onClick)
            .controllerConfirm(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onBackground, modifier = Modifier.size(22.dp))
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
    }
}

@Composable
internal fun DrawerOutlineButton(text: String, modifier: Modifier = Modifier, progress: Float? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    OutlinedButton(
        onClick = onClick,
        interactionSource = source,
        modifier = modifier.controllerConfirm(onClick = onClick).focusGlide(RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        border = BorderStroke(1.dp, colors.outline),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = if (hot) pal.signal.copy(alpha = 0.16f) else Color.Transparent),
    ) { ProgressLabel({ m -> Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = m) }, progress, fontSize = 13.sp) }
}

@Composable
private fun StopSessionButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val fill by animateColorAsState(if (hot) colors.error.copy(alpha = 0.18f) else Color.Transparent, Motion.tw(220), label = "dangerFill")
    val shape = androidx.compose.foundation.shape.CircleShape
    val stopDescription = stringResource(R.string.stop_session)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
        modifier = modifier.size(44.dp).semantics { contentDescription = stopDescription }.testTag("drawer-stop")
            .clip(shape).background(fill).glideBorder(hot, shape, colors.error.copy(alpha = 0.9f), colors.error.copy(alpha = 0.55f))
            .hoverable(src).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onClick)
            .controllerConfirm(onClick = onClick),
    ) {
        Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, tint = colors.error, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun SteamActionPill(
    description: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    onConfirm: (() -> Unit)? = null,
    shortcut: String? = null,
    onClick: () -> Unit,
) = BarButton(description, modifier, vector = icon, shortcut = shortcut, interactionSource = interactionSource, onConfirm = onConfirm, onClick = onClick)

@Composable
private fun DrawerBumper(label: String, description: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val ring = RoundedCornerShape(10.dp)
    val cap = RoundedCornerShape(7.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(44.dp).clip(ring)
            .glideBorder(hot, ring, pal.signal)
            .hoverable(src).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = null, onClick = onClick)
            .controllerConfirm(onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        Text(
            label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (hot) colors.onBackground else colors.onSurfaceVariant,
            modifier = Modifier.clip(cap).background(colors.surfaceVariant).border(1.dp, pal.line2, cap).padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun DrawerPageTabs(page: SessionDrawerPage, pages: List<SessionDrawerPage>, modifier: Modifier = Modifier, compact: Boolean = false, onSelect: (SessionDrawerPage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val count = pages.size
    val selectedIndex = pages.indexOf(page)
    val middle = (count - 1) / 2f
    val motion = Motion.tw<Float>(340, easing = FastOutSlowInEasing)
    androidx.compose.foundation.layout.BoxWithConstraints(
        contentAlignment = Alignment.Center,
        modifier = modifier.height(if (compact) 44.dp else 64.dp).clipToBounds().selectableGroup(),
    ) {
        val tab = if (compact) 36f else 44f
        val scrolling = maxWidth < (tab + (count - 1) * 24f).dp
        val scroll = rememberScrollState()
        val density = LocalDensity.current.density
        LaunchedEffect(scrolling, selectedIndex, maxWidth) {
            if (scrolling) scroll.animateScrollTo(((selectedIndex * (tab + 4f) + tab / 2f - maxWidth.value / 2f) * density).roundToInt().coerceAtLeast(0))
        }
        val spacing = ((maxWidth.value - tab) / ((count - 1) * (1f + DRAWER_TAB_LEAN_DP / DRAWER_TAB_SPACING_DP))).coerceIn(24f, DRAWER_TAB_SPACING_DP)
        val leanStep = DRAWER_TAB_LEAN_DP * spacing / DRAWER_TAB_SPACING_DP
        val lean by animateFloatAsState(-(selectedIndex - middle) * leanStep, motion, label = "tabLean")
        @Composable fun tabs() { pages.forEachIndexed { index, item ->
            androidx.compose.runtime.key(item) {
                val selected = item == page
                val source = remember { MutableInteractionSource() }
                val focused = source.collectIsFocusedAsState().value
                val scale by animateFloatAsState(if (selected || scrolling) 1f else DRAWER_TAB_SIDE_SCALE, motion, label = "tabScale")
                val alpha by animateFloatAsState(if (selected || scrolling) 1f else DRAWER_TAB_SIDE_ALPHA, motion, label = "tabAlpha")
                val glow by animateFloatAsState(if (selected) 1f else 0f, motion, label = "tabGlow")
                val pageDescription = stringResource(R.string.drawer_page_desc, stringResource(item.title))
                val tint by animateColorAsState(if (selected) colors.onBackground else colors.onSurfaceVariant, Motion.tw(340, easing = FastOutSlowInEasing), label = "tabTint")
                val select = { onSelect(item) }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .then(if (scrolling) Modifier else Modifier.offset(x = ((index - middle) * spacing + lean).dp))
                        .size(tab.dp)
                        .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha }
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            Brush.radialGradient(
                                listOf(pal.signal.copy(alpha = 0.34f * glow), pal.signal.copy(alpha = 0.10f * glow), Color.Transparent),
                            ),
                        )
                        .glideBorder(focused, RoundedCornerShape(16.dp), colors.onBackground)
                        .semantics { contentDescription = pageDescription }
                        .testTag("drawer-tab-${item.name.lowercase()}")
                        .hoverable(source)
                        .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.Tab, interactionSource = source, indication = LocalIndication.current, onClick = select)
                        .controllerConfirm(onClick = select),
                ) {
                    if (item == SessionDrawerPage.FRAMEGEN) {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_frame_generation),
                            contentDescription = null,
                            tint = tint,
                            modifier = Modifier.size(if (compact) 22.dp else 30.dp),
                        )
                    } else {
                        Icon(item.icon, contentDescription = null, tint = tint, modifier = Modifier.size(if (compact) 22.dp else 30.dp))
                    }
                }
            }
        }
        }
        if (scrolling) Row(Modifier.fillMaxWidth().horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(4.dp)) { tabs() }
        else tabs()
    }
}

private const val LOOK_CUSTOM = "custom"

/** The row above a page kept inside More, or a panel inside a page, that goes back to where it was opened from. */
@Composable
private fun DrawerMoreBack(title: String, modifier: Modifier, parent: String = stringResource(R.string.drawer_page_more), onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(12.dp)
    val label = stringResource(R.string.drawer_more_back, parent)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.padding(top = 8.dp, start = 14.dp, end = 14.dp).fillMaxWidth().heightIn(min = 44.dp).clip(shape)
            .background(if (hot) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
            .glideBorder(hot, shape, pal.signal)
            .testTag("drawer-more-back")
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, role = androidx.compose.ui.semantics.Role.Button, onClick = onBack)
            .controllerConfirm(onClick = onBack)
            .semantics { contentDescription = label }
            .padding(horizontal = 8.dp),
    ) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Text(parent, fontSize = 13.sp, color = colors.onSurfaceVariant)
        Text("·", fontSize = 13.sp, color = colors.onSurfaceVariant)
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1)
    }
}

@Composable
private fun AirTriggersPanel(host: MenuHost, t: AirTriggerMenu, a: DrawerActions, track: (String) -> Modifier) {
    CompositionLocalProvider(LocalDrawerSections provides null) { SettingsGroup(stringResource(R.string.air_triggers_title)) {
        ToggleRow(host, "air-triggers-toggle", stringResource(R.string.air_triggers_use), stringResource(R.string.air_triggers_use_hint), t.enabled,
            chipModifier = track("air-triggers-toggle"), onChange = a.onAirTriggers)
        ToggleRow(host, "air-triggers-vibration", stringResource(R.string.air_triggers_vibration), stringResource(R.string.air_triggers_vibration_hint),
            t.vibration, enabled = t.enabled, chipModifier = track("air-triggers-vibration"), onChange = a.onAirTriggerVibration)
        ToggleRow(host, "air-triggers-screen-light", stringResource(R.string.air_triggers_screen_light), stringResource(R.string.air_triggers_screen_light_hint),
            t.screenLight, enabled = t.enabled, chipModifier = track("air-triggers-screen-light"), onChange = a.onAirTriggerScreenLight)
        val leds = listOf(AirTriggerLed.OFF to R.string.air_triggers_led_off, AirTriggerLed.STEADY to R.string.air_triggers_led_steady,
            AirTriggerLed.PULSE to R.string.air_triggers_led_pulse).map { (led, text) -> led to stringResource(text) }
        ChoiceRow(host, "air-triggers-led", stringResource(R.string.air_triggers_led), null, leds, t.led,
            enabled = t.enabled, chipModifier = track("air-triggers-led"), onPick = a.onAirTriggerLed)
        for (trigger in AirTrigger.entries) {
            val key = "air-trigger-${trigger.name.lowercase()}"
            val left = trigger == AirTrigger.LEFT
            val label = stringResource(if (left) R.string.air_trigger_left else R.string.air_trigger_right)
            ChoiceRow(host, key, label, stringResource(R.string.air_trigger_button_hint), t.buttons, t.selected.getValue(trigger),
                enabled = t.enabled, chipModifier = track(key)) { a.onAirTriggerButton(trigger, it) }
            AirTriggerActionRow(host, "$key-action", stringResource(if (left) R.string.air_trigger_left_action else R.string.air_trigger_right_action),
                t.actions[trigger] ?: AirTriggerAction.TAP, t.rates[trigger] ?: RapidFireRate.NORMAL, t.enabled, track("$key-action"),
                onAction = { a.onAirTriggerAction(trigger, it) }, onRate = { a.onAirTriggerRate(trigger, it) })
        }
    } }
}

@Composable
private fun AirTriggerActionRow(
    host: MenuHost, key: String, label: String, action: AirTriggerAction, rate: RapidFireRate, enabled: Boolean, chipModifier: Modifier,
    onAction: (AirTriggerAction) -> Unit, onRate: (RapidFireRate) -> Unit,
) {
    val open = host.open == key
    var rateOpen by remember { mutableStateOf(false) }
    LaunchedEffect(open) { if (!open) rateOpen = false }
    val actions = listOf(AirTriggerAction.TAP to R.string.air_trigger_action_tap, AirTriggerAction.LATCH to R.string.air_trigger_action_hold,
        AirTriggerAction.RAPID to R.string.air_trigger_action_rapid).map { (value, text) -> value to stringResource(text) }
    val rates = listOf(R.string.air_trigger_rate_low, R.string.air_trigger_rate_normal, R.string.air_trigger_rate_high).map { stringResource(it) }
    val rapidLabel = actions.last().second
    val frequency = stringResource(R.string.air_trigger_rapid_frequency)
    SettingsRow(label, null, highlighted = open) { Box {
        ValueChip(actions.first { it.first == action }.second, open, enabled, modifier = chipModifier.testTag("setting-$key")) {
            host.open = if (open) null else key
        }
        AnchoredMenu(open, onDismiss = { if (host.open == key) host.open = null }, title = if (rateOpen) null else label) { first ->
            val arrowFocus = remember { FocusRequester() }
            val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
            var shown by remember { mutableStateOf(rateOpen) }
            LaunchedEffect(rateOpen) {
                if (shown == rateOpen) return@LaunchedEffect
                shown = rateOpen
                withFrameNanos { }
                if (keyboard) runCatching { (if (rateOpen) first else arrowFocus).requestFocus() }
            }
            if (rateOpen) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 10.dp)) {
                    Text(rapidLabel.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    MenuGlyphButton("✕", stringResource(R.string.common_close), Modifier.testTag("$key-rate-close")) { rateOpen = false }
                }
                ValueSlider(rate.ordinal, 0..RapidFireRate.entries.lastIndex, 1, true, frequency, { rates[it] },
                    modifier = Modifier.focusRequester(first).testTag("$key-rate")) { if (it != rate.ordinal) onRate(RapidFireRate.entries[it]) }
            } else actions.forEachIndexed { index, (value, text) ->
                val pick = { onAction(value); host.open = null }
                if (value != AirTriggerAction.RAPID) MenuItem(text, checked = value == action, focusRequester = if (index == 0) first else null, onClick = pick)
                else Row(verticalAlignment = Alignment.CenterVertically) {
                    MenuItem(text, checked = value == action, modifier = Modifier.weight(1f), onClick = pick)
                    MenuGlyphButton("›", stringResource(R.string.air_trigger_rapid_settings),
                        Modifier.focusRequester(arrowFocus).testTag("$key-rate-open")) { rateOpen = true }
                }
            }
        }
    } }
}

@Composable
private fun MenuGlyphButton(glyph: String, description: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(8.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(40.dp).clip(shape)
            .background(if (hot) Color.White.copy(alpha = 0.07f) else Color.Transparent)
            .glideBorder(hot, shape, pal.signal)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
            .controllerConfirm(onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        Text(glyph, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
    }
}

/** The pages kept inside More, and the way into arranging which pages sit on the strip and which here. */
@Composable
private fun DrawerMorePage(host: MenuHost, pages: List<SessionDrawerPage>, a: DrawerActions, onOpen: (SessionDrawerPage) -> Unit, onEdit: () -> Unit, track: (String) -> Modifier) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    // The list of pages is the page itself, so it never folds.
    CompositionLocalProvider(LocalDrawerSections provides null) { SettingsGroup(stringResource(R.string.drawer_page_more)) {
        if (pages.isEmpty()) Text(
            stringResource(R.string.drawer_more_empty), fontSize = 13.sp, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
        for (item in pages) {
            val source = remember { MutableInteractionSource() }
            val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
            val shape = RoundedCornerShape(12.dp)
            val open = { onOpen(item) }
            Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape)
                    .background(if (hot) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
                    .glideBorder(hot, shape, pal.signal)
                    .then(track("more-${item.name.lowercase()}"))
                    .testTag("drawer-more-${item.name.lowercase()}")
                    .hoverable(source)
                    .clickable(interactionSource = source, indication = null, role = androidx.compose.ui.semantics.Role.Button, onClick = open)
                    .controllerConfirm(onClick = open)
                    .padding(horizontal = 14.dp),
            ) {
                Icon(item.icon, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
                Text(stringResource(item.title), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, modifier = Modifier.weight(1f))
                if (item == SessionDrawerPage.ACHIEVEMENTS) a.achievementsProgress?.takeIf { it.second > 0 }?.let { (done, total) ->
                    Text(stringResource(R.string.achievements_count_short, done, total), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = pal.signal)
                }
            }
        }
    } }
    Spacer(Modifier.height(10.dp))
    DrawerOutlineButton(stringResource(R.string.drawer_manage_pages), modifier = track("more-edit").testTag("drawer-more-edit"), onClick = onEdit)
}

@Composable
private fun ScreenEffectsGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val e = a.effects
    val preset = ScreenEffectLooks.match(e, a.upscaler)
    val lookLabel = preset?.let { stringResource(it.label) } ?: stringResource(R.string.drawer_look_custom)
    SettingsGroup(stringResource(R.string.drawer_effects), key = "effects-look",
        detail = summary(lookLabel, a.screenEffectsTargets.labelOf(a.screenEffectsTarget))) {
        ChoiceRow(
            host, "effects-profile", stringResource(R.string.screen_effects_target),
            stringResource(R.string.screen_effects_target_hint), a.screenEffectsTargets,
            a.screenEffectsTarget, chipModifier = track("effects-profile"),
            onPick = a.onScreenEffectsTarget,
        )
        ActionRow(
            stringResource(R.string.screen_effects_reset),
            stringResource(R.string.screen_effects_reset_hint),
            stringResource(R.string.hud_reset_button),
            a.onScreenEffectsReset,
            modifier = track("effects-reset"),
        )
        if (a.screenEffectsCanDelete) ActionRow(
            stringResource(R.string.screen_effects_delete),
            stringResource(R.string.screen_effects_delete_hint),
            stringResource(R.string.common_delete),
            a.onScreenEffectsDelete,
            modifier = track("effects-delete"),
        )
        val presets = ScreenEffectLooks.LOOKS.map { it.name to stringResource(it.label) }
        ChoiceRow(host, "look", stringResource(R.string.drawer_look), null,
            if (preset == null) listOf(LOOK_CUSTOM to stringResource(R.string.drawer_look_custom)) + presets else presets,
            preset?.name ?: LOOK_CUSTOM, chipModifier = track("look")) { name ->
            ScreenEffectLooks.LOOKS.firstOrNull { it.name == name }?.let { picked ->
                picked.scalingMode?.let(a.onPresetUpscaler)
                a.onEffects(picked.effects)
            }
        }
        ChoiceRow(host, "antialiasing", stringResource(R.string.drawer_antialiasing), null,
            listOf(
                "off" to stringResource(R.string.frame_gen_off),
                "fxaa" to stringResource(R.string.drawer_fxaa),
                "smaa" to stringResource(R.string.drawer_smaa),
            ),
            when (e.aaMode) {
                ScreenEffects.AA_FXAA -> "fxaa"
                ScreenEffects.AA_SMAA -> "smaa"
                else -> "off"
            }, chipModifier = track("antialiasing")) { mode ->
            val aaMode = when (mode) {
                "fxaa" -> ScreenEffects.AA_FXAA
                "smaa" -> ScreenEffects.AA_SMAA
                else -> ScreenEffects.AA_OFF
            }
            a.onEffects(e.copy(aaMode = aaMode))
        }
        ToggleRow(host, "toon", stringResource(R.string.drawer_toon), null, e.toon, chipModifier = track("toon")) { a.onEffects(e.copy(toon = it)) }
        ChoiceRow(host, "crt", stringResource(R.string.drawer_crt), null,
            listOf(
                "off" to stringResource(R.string.frame_gen_off),
                "classic" to stringResource(R.string.drawer_crt_classic),
                "new_pixie" to stringResource(R.string.drawer_crt_new_pixie),
                "guest" to stringResource(R.string.drawer_crt_guest),
                "lottes" to stringResource(R.string.drawer_crt_lottes),
                "pvm" to stringResource(R.string.drawer_crt_pvm),
                "hyllian" to stringResource(R.string.drawer_crt_hyllian),
                "geom" to stringResource(R.string.drawer_crt_geom),
                "lcd" to stringResource(R.string.drawer_crt_lcd),
            ),
            when (e.crtMode) {
                ScreenEffects.CRT_CLASSIC -> "classic"
                ScreenEffects.CRT_NEW_PIXIE -> "new_pixie"
                ScreenEffects.CRT_GUEST -> "guest"
                ScreenEffects.CRT_LOTTES -> "lottes"
                ScreenEffects.CRT_PVM -> "pvm"
                ScreenEffects.CRT_HYLLIAN -> "hyllian"
                ScreenEffects.CRT_GEOM -> "geom"
                ScreenEffects.CRT_LCD -> "lcd"
                else -> "off"
            }, chipModifier = track("crt")) { mode ->
            val crtMode = when (mode) {
                "classic" -> ScreenEffects.CRT_CLASSIC
                "new_pixie" -> ScreenEffects.CRT_NEW_PIXIE
                "guest" -> ScreenEffects.CRT_GUEST
                "lottes" -> ScreenEffects.CRT_LOTTES
                "pvm" -> ScreenEffects.CRT_PVM
                "hyllian" -> ScreenEffects.CRT_HYLLIAN
                "geom" -> ScreenEffects.CRT_GEOM
                "lcd" -> ScreenEffects.CRT_LCD
                else -> ScreenEffects.CRT_OFF
            }
            a.onEffects(e.copy(crtMode = crtMode))
        }
        if (e.crtMode != ScreenEffects.CRT_OFF) {
            ToggleRow(host, "crt-curvature", stringResource(R.string.drawer_crt_curvature), null, e.crtCurvature, chipModifier = track("crt-curvature")) {
                a.onEffects(e.copy(crtCurvature = it))
            }
        }
        ToggleRow(host, "ntsc", stringResource(R.string.drawer_ntsc), null, e.ntsc, chipModifier = track("ntsc")) { a.onEffects(e.copy(ntsc = it)) }
        if (a.hdrAvailable) ToggleRow(host, "hdr", stringResource(R.string.mode_hdr), null, a.hdr,
            chipModifier = track("hdr"), onChange = a.onHdr)
        else ToggleRow(host, "fake-hdr", stringResource(R.string.drawer_fake_hdr), null, e.hdr, chipModifier = track("fake-hdr")) { a.onEffects(e.copy(hdr = it)) }
    }
    val tuned = listOfNotNull(
        stringResource(R.string.drawer_cas).takeIf { e.cas }, stringResource(R.string.drawer_deband).takeIf { e.deband },
    )
    SettingsGroup(stringResource(R.string.drawer_section_tuning), key = "effects-tune",
        tag = if (preset == null) stringResource(R.string.drawer_tag_custom) else null, detail = summary(*tuned.toTypedArray())) {
        run {
            ToggleRow(host, "cas", stringResource(R.string.drawer_cas), null, e.cas, chipModifier = track("cas")) { a.onEffects(e.copy(cas = it)) }
            if (e.cas) SliderRow(stringResource(R.string.drawer_cas_level), null, e.casLevel, 0..100, step = 5,
                format = { "$it%" }, modifier = track("cas-level")) { a.onEffects(e.copy(casLevel = it)) }
            ToggleRow(host, "deband", stringResource(R.string.drawer_deband), null, e.deband, chipModifier = track("deband")) { a.onEffects(e.copy(deband = it)) }
            if (e.deband) SliderRow(stringResource(R.string.drawer_deband_strength), null, e.debandStrength, 0..200, step = 5,
                format = { "$it%" }, modifier = track("deband-strength")) { a.onEffects(e.copy(debandStrength = it)) }
            SliderRow(stringResource(R.string.drawer_brightness), null, e.brightness, -100..100, step = 2,
                format = ::signed, modifier = track("brightness")) { a.onEffects(e.copy(brightness = it)) }
            SliderRow(stringResource(R.string.drawer_contrast), null, e.contrast, -100..100, step = 2,
                format = ::signed, modifier = track("contrast")) { a.onEffects(e.copy(contrast = it)) }
            SliderRow(stringResource(R.string.drawer_gamma), null, (e.gamma * 100f).roundToInt(), 50..300, step = 5,
                format = { String.format(Locale.US, "%.2f", it / 100f) }, modifier = track("gamma")) { a.onEffects(e.copy(gamma = it / 100f)) }
            SliderRow(stringResource(R.string.drawer_saturation), null, e.saturation, 0..200, step = 5,
                format = { "$it%" }, modifier = track("saturation")) { a.onEffects(e.copy(saturation = it)) }
        }
    }
}

@Composable
private fun CardboardGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val c = a.cardboard
    SettingsGroup(stringResource(R.string.cardboard_title), key = "vr-cardboard",
        detail = stringResource(if (c.enabled) R.string.widgets_on else R.string.widgets_off)) {
        ToggleRow(host, "cardboard", stringResource(R.string.cardboard_mode), stringResource(R.string.cardboard_mode_hint),
            c.enabled, chipModifier = track("cardboard")) { a.onCardboard(c.copy(enabled = it)) }
        if (!c.enabled) return@SettingsGroup
        ChoiceRow(host, "cardboard-source", stringResource(R.string.cardboard_source), null,
            listOf(Cardboard.SOURCE_SCREEN to stringResource(R.string.cardboard_source_screen),
                Cardboard.SOURCE_SBS to stringResource(R.string.cardboard_source_sbs)),
            c.source, chipModifier = track("cardboard-source")) { a.onCardboard(c.copy(source = it)) }
        ChoiceRow(host, "cardboard-viewer", stringResource(R.string.cardboard_viewer), null,
            listOf(Cardboard.Viewer.CARDBOARD_V2.id to stringResource(R.string.cardboard_viewer_v2),
                Cardboard.Viewer.CARDBOARD_V1.id to stringResource(R.string.cardboard_viewer_v1),
                Cardboard.Viewer.NONE.id to stringResource(R.string.cardboard_viewer_none)),
            c.viewer, chipModifier = track("cardboard-viewer")) { a.onCardboard(c.copy(viewer = it)) }
        SliderRow(stringResource(R.string.cardboard_ipd), null, c.ipdMm, 50..80, step = 1,
            format = { "$it mm" }, modifier = track("cardboard-ipd")) { a.onCardboard(c.copy(ipdMm = it)) }
        if (c.source == Cardboard.SOURCE_SCREEN) {
            SliderRow(stringResource(R.string.cardboard_screen_width), null, c.screenWidthDm, 5..200, step = 5,
                format = { String.format(Locale.US, "%.1f m", it / 10f) }, modifier = track("cardboard-width")) { a.onCardboard(c.copy(screenWidthDm = it)) }
            SliderRow(stringResource(R.string.cardboard_screen_distance), null, c.screenDistanceDm, 5..200, step = 5,
                format = { String.format(Locale.US, "%.1f m", it / 10f) }, modifier = track("cardboard-distance")) { a.onCardboard(c.copy(screenDistanceDm = it)) }
        }
        ToggleRow(host, "cardboard-tracking", stringResource(R.string.cardboard_head_tracking),
            if (a.cardboardSensor) null else stringResource(R.string.cardboard_no_sensor),
            c.headTracking && a.cardboardSensor, enabled = a.cardboardSensor, chipModifier = track("cardboard-tracking")) {
            a.onCardboard(c.copy(headTracking = it))
        }
        if (c.headTracking && a.cardboardSensor)
            ActionRow(stringResource(R.string.cardboard_recenter), null, stringResource(R.string.cardboard_recenter_button), a.onCardboardRecenter)
    }
}

@Composable
private fun SteamVrGroup(a: DrawerActions, track: (String) -> Modifier) {
    SettingsGroup(stringResource(R.string.steamvr_title), key = "vr-steamvr",
        tag = if (a.steamVr == SteamVr.Status.RUNNING) stringResource(R.string.drawer_tag_running) else null) {
        val vrLabel = stringResource(R.string.cardboard_steamvr)
        val enterLabel = stringResource(if (a.immersiveSteamVr) R.string.steamvr_enter else R.string.cardboard_steamvr_start)
        @Composable fun button(label: String, text: String, action: String) {
            SettingsRow(label, null) {
                SecondaryButton(text, modifier = track("steamvr"), onClick = { a.onSteamVr(action) })
            }
        }
        when (a.steamVr) {
            SteamVr.Status.NOT_INSTALLED -> button(vrLabel, stringResource(R.string.cardboard_steamvr_install), "install")
            SteamVr.Status.INSTALLING -> SteamVrInstalling(vrLabel, a.steamVrPercent)
            SteamVr.Status.READY -> button(vrLabel, enterLabel, "start")
            SteamVr.Status.RUNNING -> {
                if (a.immersiveSteamVr) button(vrLabel, enterLabel, "start")
                SettingsRow(vrLabel, null) {
                    SecondaryButton(stringResource(R.string.cardboard_steamvr_stop),
                        modifier = track(if (a.immersiveSteamVr) "steamvr-stop" else "steamvr"), onClick = { a.onSteamVr("stop") })
                }
            }
            SteamVr.Status.UNAVAILABLE -> SettingsRow(vrLabel, stringResource(R.string.cardboard_steamvr_unavailable)) {}
            null -> SettingsRow(vrLabel, stringResource(R.string.steamvr_checking)) {}
        }
    }
}

@Composable
private fun SteamVrInstalling(label: String, percent: Int?) {
    SettingsRow(label, stringResource(R.string.cardboard_steamvr_installing)) {
        if (percent != null) Text(stringResource(R.string.ctrl_percent, percent), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SteamVrRow(a: DrawerActions) {
    val vrLabel = stringResource(R.string.cardboard_steamvr)
    when (a.steamVr) {
        SteamVr.Status.NOT_INSTALLED -> ActionRow(vrLabel, null, stringResource(R.string.cardboard_steamvr_install), { a.onSteamVr("install") })
        SteamVr.Status.INSTALLING -> SteamVrInstalling(vrLabel, a.steamVrPercent)
        SteamVr.Status.READY -> ActionRow(vrLabel, null, stringResource(R.string.cardboard_steamvr_start), { a.onSteamVr("start") })
        SteamVr.Status.RUNNING -> ActionRow(vrLabel, null, stringResource(R.string.cardboard_steamvr_stop), { a.onSteamVr("stop") })
        SteamVr.Status.UNAVAILABLE -> SettingsRow(vrLabel, stringResource(R.string.cardboard_steamvr_unavailable)) {}
        null -> {}
    }
}

internal fun secondScreenModes(none: Boolean, deckPad: Boolean, sessionPanels: Boolean, desktop: Boolean,
    steam: Boolean = com.droiddeck.launcher.session.SessionState.mode == com.droiddeck.launcher.session.SessionService.MODE_STEAM): List<SecondScreenMode> =
    (if (none) listOf(SecondScreenMode.NONE) else emptyList()) + listOf(SecondScreenMode.KEYBOARD_TRACKPAD, SecondScreenMode.TERMINAL) +
        (if (deckPad) listOf(SecondScreenMode.DECK_CONTROLS) else emptyList()) + listOf(SecondScreenMode.CUSTOM_CONTROLS) +
        (if (sessionPanels) SecondScreenMode.dashboardPanels else emptyList()) +
        (if (sessionPanels && steam) listOf(SecondScreenMode.STEAM_QAM, SecondScreenMode.ART) else emptyList()) +
        (if (sessionPanels) listOf(SecondScreenMode.GUIDES, SecondScreenMode.FILES, SecondScreenMode.MIRROR, SecondScreenMode.COMPANION) else emptyList()) +
        (if (desktop) listOf(SecondScreenMode.DESKTOP) else emptyList())

private val DRAWER_MIN_WIDTH = 300.dp
private val DRAWER_HANDLE_STRIP = 24.dp
private val DRAWER_COLUMN_GAP = 10.dp
// Two columns once each would be as wide as the narrowest single-column sheet.
private val DRAWER_TWO_COLUMN_WIDTH = DRAWER_MIN_WIDTH * 2 + DRAWER_COLUMN_GAP

private val SessionDrawerPage.inColumns: Boolean
    get() = this != SessionDrawerPage.MORE && this != SessionDrawerPage.ACHIEVEMENTS

/**
 * On a wide sheet, lays a page's groups out in two columns, the first half on the left. The split is by count, not
 * height, so a group keeps its column while others fold and unfold.
 */
@Composable
internal fun DrawerColumns(two: Boolean, content: @Composable () -> Unit) {
    // Keep a single composition so resizing only remeasures existing children.
    Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
        val width = constraints.maxWidth
        if (!two || measurables.size < 2) {
            val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
            return@Layout layout(width, placeables.sumOf { it.height }) {
                var y = 0
                placeables.forEach { it.placeRelative(0, y); y += it.height }
            }
        }
        val gap = DRAWER_COLUMN_GAP.roundToPx()
        val column = ((width - gap) / 2).coerceAtLeast(0)
        val child = Constraints(maxWidth = column)
        val placeables = measurables.map { it.measure(child) }
        val half = (placeables.size + 1) / 2
        val left = placeables.take(half)
        val right = placeables.drop(half)
        layout(width, maxOf(left.sumOf { it.height }, right.sumOf { it.height })) {
            var y = 0
            left.forEach { it.placeRelative(0, y); y += it.height }
            y = 0
            right.forEach { it.placeRelative(column + gap, y); y += it.height }
        }
    }
}

/** A grip on the sheet's left edge: dragging it, or pressing left and right on a controller, resizes the sheet. */
@Composable
private fun DrawerResizeHandle(width: Dp, min: Dp, max: Dp, onWidth: (Dp) -> Unit, onCommit: () -> Unit, modifier: Modifier) {
    val pal = LocalPalette.current
    val density = LocalDensity.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    var dragging by remember { mutableStateOf(false) }
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val current by rememberUpdatedState(width)
    val lower by rememberUpdatedState(min)
    val upper by rememberUpdatedState(max)
    val change by rememberUpdatedState(onWidth)
    val commit by rememberUpdatedState(onCommit)
    val hot = focused || dragging
    val label = stringResource(R.string.drawer_resize)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.width(24.dp).height(96.dp)
            .onGloballyPositioned { coords = it }
            // On the screen's edge, Android's back swipe would take the drag.
            .systemGestureExclusion()
            .focusable(true, source)
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                val wider = key.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                if (!wider && key.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) false
                else {
                    if (key.action == KeyEvent.ACTION_DOWN) {
                        change((current + if (wider) 24.dp else (-24).dp).coerceIn(lower, upper))
                        commit()
                    }
                    true
                }
            }
            // The handle moves with the finger as the sheet resizes, so the drag is measured on the screen.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var last = (coords?.positionInRoot()?.x ?: 0f) + down.position.x
                    // Several moves can arrive before the sheet recomposes, so the width is accumulated here.
                    var live = current
                    dragging = true
                    do {
                        val event = awaitPointerEvent()
                        val pointer = event.changes.firstOrNull() ?: break
                        val x = (coords?.positionInRoot()?.x ?: 0f) + pointer.position.x
                        val delta = with(density) { (x - last).toDp() }
                        last = x
                        if (delta != 0.dp) {
                            live = (live - delta).coerceIn(lower, upper)
                            change(live)
                        }
                        pointer.consume()
                    } while (event.changes.any { it.pressed })
                    dragging = false
                    commit()
                }
            }
            .semantics {
                contentDescription = label
                stateDescription = "${width.value.roundToInt()} dp"
            },
    ) {
        Box(
            Modifier.width(if (hot) 6.dp else 4.dp).height(56.dp).clip(CircleShape)
                .background(if (hot) pal.signal else pal.onSurfaceVariant.copy(alpha = 0.55f)),
        )
    }
}

@Composable
private fun SecondScreenGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val choosesDisplay = a.secondScreenDisplays.size > 1
    val swapsGame = a.gameSwapAvailable || a.gameOnBottom
    val hasSecondScreen = a.secondScreenDisplays.isNotEmpty()
    if (!hasSecondScreen && !choosesDisplay && !swapsGame) return
    SettingsGroup(stringResource(R.string.drawer_second_screen), key = "display-second",
        tag = if (hasSecondScreen) stringResource(R.string.drawer_tag_attached) else null) {
        if (hasSecondScreen) ChoiceRow(host, "dual-screen-mode", stringResource(R.string.setup_dual_screen_sessions), null,
            listOf(
                com.droiddeck.launcher.input.DualScreen.MODE_AUTO to stringResource(R.string.setup_dual_screen_auto),
                com.droiddeck.launcher.input.DualScreen.MODE_ON to stringResource(R.string.setup_dual_screen_on),
                com.droiddeck.launcher.input.DualScreen.MODE_SWAPPED to stringResource(R.string.setup_dual_screen_swapped),
                com.droiddeck.launcher.input.DualScreen.MODE_OFF to stringResource(R.string.setup_dual_screen_off),
            ), a.dualScreenMode, chipModifier = track("dual-screen-mode"), onPick = a.onDualScreenMode)
        if (swapsGame) ChoiceRow(host, "game-screen", stringResource(R.string.swap_game_screen), null,
            if (a.gameSwapBuiltIn) listOf(false to stringResource(R.string.swap_game_screen_top), true to stringResource(R.string.swap_game_screen_bottom))
            else listOf(false to stringResource(R.string.main_primary), true to stringResource(R.string.main_secondary)),
            a.gameOnBottom, chipModifier = track("game-screen"), onPick = a.onGameOnBottom)
        if (choosesDisplay) ChoiceRow(host, "second-screen-display", stringResource(R.string.drawer_page_display), null,
            a.secondScreenDisplays.map { it.id to it.label }, a.selectedSecondScreenDisplay,
            chipModifier = track("second-screen-display"), onPick = a.onSecondScreenDisplay)
    }
}
/** A launcher program (emulator, Proton run, Flatpak) keys the gestures of every game it runs; only a Steam app id is one game. */
internal fun gesturesBelongToOneGame(gestureKey: String?) = gestureKey != null && !gestureKey.startsWith("program:")

/** Touch gestures are saved per game while one runs, unlike the rest of the touch settings beside them. */
@Composable
private fun perGame(a: DrawerActions, hint: String?): String? =
    if (!a.gesturesForGame) hint else listOfNotNull(hint, stringResource(R.string.flow_scope_this_game)).joinToString(" ")

@Composable
private fun RelativeMouseRow(host: MenuHost, a: DrawerActions, modifier: Modifier) {
    ChoiceRow(host, "relative-mouse", stringResource(R.string.drawer_relative_mouse), perGame(a, null),
        listOf(com.droiddeck.launcher.input.TouchGestureConfig.RELATIVE_MOUSE_AUTO to stringResource(R.string.drawer_relative_mouse_auto),
            com.droiddeck.launcher.input.TouchGestureConfig.RELATIVE_MOUSE_ON to stringResource(R.string.drawer_relative_mouse_on),
            com.droiddeck.launcher.input.TouchGestureConfig.RELATIVE_MOUSE_OFF to stringResource(R.string.drawer_relative_mouse_off)),
        a.relativeMouseMode, chipModifier = modifier, onPick = a.onRelativeMouseMode)
}

@Composable
private fun DrawerFexPresetRow(host: MenuHost, a: DrawerActions, modifier: Modifier) {
    val appId = a.selectedGameProfileId
    val profile = a.selectedGameProfile?.takeIf { it.appId == appId }
    val inherited = profile?.fexPreset?.inherited == true
    val hint = if (profile == null) null else stringResource(
        if (inherited) R.string.comp_game_fex_inherited else R.string.comp_game_fex_override,
    )
    SettingsRow(stringResource(R.string.fex_preset_title), hint, highlighted = host.open == "fex") {
        if (appId != null && profile == null) {
            ValueChip("-", false, enabled = false, modifier = modifier) {}
        } else {
            FexPresetChip(
                preset = profile?.fexPreset?.value ?: a.fexPreset,
                inherited = inherited,
                open = host.open == "fex",
                enabled = !a.gameFexPresetSaving,
                onToggle = { host.open = if (host.open == "fex") null else "fex" },
                onDismiss = { if (host.open == "fex") host.open = null },
                onPick = { preset ->
                    if (appId == null) {
                        preset?.let(a.onFexPreset)
                    } else {
                        a.onGameFexPreset(appId, preset)
                    }
                },
                allowInheritance = appId != null,
                generalPreset = a.fexPreset,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun DrawerNoSteamRow(host: MenuHost, a: DrawerActions, modifier: Modifier) {
    val appId = a.selectedGameProfileId ?: return
    val profile = a.selectedGameProfile?.takeIf { it.appId == appId } ?: return
    ToggleRow(
        host, "no-steam", stringResource(R.string.game_no_steam_title), stringResource(R.string.game_no_steam_detail),
        profile.startWithoutSteam, enabled = !a.gameNoSteamSaving, chipModifier = modifier,
    ) { on -> a.onGameNoSteam(appId, on) }
}

@Composable
private fun DrawerLocaleRow(host: MenuHost, a: DrawerActions, modifier: Modifier) {
    val appId = a.selectedGameProfileId ?: return
    val profile = a.selectedGameProfile?.takeIf { it.appId == appId } ?: return
    val options: List<Pair<String?, String>> = listOf(null to stringResource(R.string.comp_game_use_general)) +
        GameEnvironment.locales.map { it to localeLabel(it) } +
        listOfNotNull(profile.locale?.takeIf { it !in GameEnvironment.locales }?.let { it to it })
    ChoiceRow(
        host, "locale", stringResource(R.string.game_locale_title), null, options, profile.locale,
        enabled = !a.gameLocaleSaving, chipModifier = modifier,
    ) { locale -> if (locale != profile.locale) a.onGameLocale(appId, locale) }
}

@Composable
private fun TextureFilteringGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val inherited = a.selectedGameProfileId != null
    val anisotropyChoices: List<Pair<Int?, String>> =
        (if (inherited) listOf(null to stringResource(R.string.comp_game_use_general)) else emptyList()) +
            SessionPrefs.textureAnisotropyChoices(LocalContext.current).map { (value, label) -> value as Int? to label }
    val lodBiasChoices: List<Pair<String?, String>> =
        (if (inherited) listOf(null to stringResource(R.string.comp_game_use_general)) else emptyList()) +
            SessionPrefs.textureLodBiasChoices(LocalContext.current).map { (value, label) -> value as String? to label }
    SettingsGroup(stringResource(R.string.drawer_texture), key = "game-textures",
        detail = summary(anisotropyChoices.labelOf(a.textureAnisotropy), lodBiasChoices.labelOf(a.textureLodBias))) {
        ChoiceRow(host, "anisotropy", stringResource(R.string.drawer_anisotropy), null,
            anisotropyChoices, a.textureAnisotropy, chipModifier = track("anisotropy"), onPick = a.onTextureAnisotropy)
        ChoiceRow(host, "texture-sharpness", stringResource(R.string.drawer_texture_sharpness), null,
            lodBiasChoices, a.textureLodBias, note = stringResource(R.string.drawer_texture_sharpness_note),
            chipModifier = track("texture-sharpness"), onPick = a.onTextureLodBias)
    }
}

/**
 * The selected game's in-game upscaler. Mode (Auto / Off / FSR and XeSS / DLSS / Native) applies at the next launch;
 * engine and sharpness switch live (the layer polls its control file); Prepare NPU builds the NPU graphs. Shown while a
 * game runs with the upscaler, when it is switched on for this game, or when droiddeck-game-env's launch scan found
 * DLSS / XeSS / FSR files in its folder, also when it started without the upscaler (ported from Bannerlator b9c9800c).
 */
@Composable
private fun DrawerUpscalerGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val appId = a.selectedGameProfileId ?: return
    val context = LocalContext.current.applicationContext
    val scope = appId.toString()
    val stored = remember(scope) { runCatching { com.droiddeck.launcher.session.GameEnvironmentStore.read(context) }.getOrNull() } ?: return
    var choice by remember(scope) { mutableStateOf(com.droiddeck.launcher.core.GameUpscaler.choice(stored, scope)) }
    var saveFailed by remember(scope) { mutableStateOf<String?>(null) }
    val saveRequests = remember(scope) { java.util.concurrent.atomic.AtomicInteger() }
    // Checked every second with the status: the NPU can be switched on (or off) while the session runs (Odin 3 Portal).
    var npuHere by remember { mutableStateOf(com.droiddeck.launcher.session.UpscaleComponent.npuArch() != null) }
    var npuOff by remember { mutableStateOf(!npuHere && com.droiddeck.launcher.session.UpscaleComponent.npuSwitchedOff()) }
    var status by remember { mutableStateOf<com.droiddeck.launcher.core.GameUpscaler.Status?>(null) }
    var waiting by remember { mutableStateOf(false) }
    var hasFiles by remember(scope) { mutableStateOf(false) }
    // Render size labels: the running game's live output only when it is the selected profile's game, else what was
    // recorded for this game (refreshed every second), else the game resolution DroidDeck sets.
    var liveOutput by remember(scope) { mutableStateOf<Pair<Int, Int>?>(null) }
    var savedOutput by remember(scope) { mutableStateOf<Pair<Int, Int>?>(null) }
    val outputGuess = remember(scope) { com.droiddeck.launcher.session.UpscaleComponent.gameOutputGuess(context, stored, scope) }
    LaunchedEffect(scope) {
        while (true) {
            val now = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Triple(
                    com.droiddeck.launcher.session.UpscaleComponent.status(context),
                    com.droiddeck.launcher.session.UpscaleComponent.waiting(context),
                    com.droiddeck.launcher.session.UpscaleComponent.launchScan(context)?.takeIf { it.appId == scope }?.files?.isNotEmpty() == true,
                )
            }
            status = now.first
            val outputs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.droiddeck.launcher.session.UpscaleComponent.noteOutput(context, now.first)
                val running = com.droiddeck.launcher.session.UpscaleComponent.launchScan(context)?.appId == scope
                val live = now.first?.takeIf { running && it.active }?.let { com.droiddeck.launcher.session.UpscaleComponent.parseSize(it.output) }
                live to com.droiddeck.launcher.session.UpscaleComponent.lastOutput(context, scope)
            }
            liveOutput = outputs.first
            savedOutput = outputs.second
            waiting = now.second
            hasFiles = now.third
            val npu = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val usable = com.droiddeck.launcher.session.UpscaleComponent.npuArch() != null
                usable to (!usable && com.droiddeck.launcher.session.UpscaleComponent.npuSwitchedOff())
            }
            npuHere = npu.first
            npuOff = npu.second
            delay(1000)
        }
    }
    val active = status?.active == true
    // Opt-in: shown for a game with a stored choice (Off included, so it can be changed back), one whose folder has
    // upscaler DLLs (to switch it on for the next launch), or one the layer runs in.
    val picked = stored.games[scope]?.containsKey(com.droiddeck.launcher.core.GameUpscaler.MODE) == true
    if (!active && !waiting && !picked && !hasFiles) return
    val current = choice
    val modes: List<Pair<com.droiddeck.launcher.core.GameUpscaler.Mode?, String>> = listOf(
        com.droiddeck.launcher.core.GameUpscaler.Mode.AUTO to stringResource(R.string.game_upscaler_auto),
        null to stringResource(R.string.game_upscaler_off),
        com.droiddeck.launcher.core.GameUpscaler.Mode.FSR_XESS to stringResource(R.string.game_upscaler_mode_fsr),
        com.droiddeck.launcher.core.GameUpscaler.Mode.DLSS to stringResource(R.string.game_upscaler_mode_dlss),
        com.droiddeck.launcher.core.GameUpscaler.Mode.NATIVE_FSR4 to stringResource(R.string.game_upscaler_mode_native),
    )
    val npuOffLabel = stringResource(R.string.game_upscaler_npu_off)
    val engines = com.droiddeck.launcher.core.GameUpscaler.Engine.entries.filter { !it.npu || npuHere || npuOff }.map { engine ->
        engine to stringResource(when (engine) {
            com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_LITE_GPU -> R.string.game_upscaler_engine_fsr4_lite
            com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_FULL_GPU -> R.string.game_upscaler_engine_fsr4_full
            com.droiddeck.launcher.core.GameUpscaler.Engine.XESS -> R.string.game_upscaler_engine_xess
            com.droiddeck.launcher.core.GameUpscaler.Engine.BASIC -> R.string.game_upscaler_engine_basic
            com.droiddeck.launcher.core.GameUpscaler.Engine.SGSR2 -> R.string.game_upscaler_engine_sgsr2
            com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_NPU -> R.string.game_upscaler_engine_fsr4_npu
            com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_LITE_NPU -> R.string.game_upscaler_engine_fsr4_lite_npu
        }).let { label -> if (engine.npu && npuOff) "$label · $npuOffLabel" else label }
    }
    val sharpness = com.droiddeck.launcher.core.GameUpscaler.sharpnessSteps.map { it to stringResource(R.string.game_upscaler_sharpness_value, it) }
    // Render sizes labelled with the size the running game is upscaled to (else the one it last ran at); the choice
    // reaches the game at its next launch, when it asks the upscaler how small to draw.
    val renderOutput = liveOutput ?: savedOutput ?: outputGuess
    val renderSizes: List<Pair<com.droiddeck.launcher.core.GameUpscaler.RenderSize?, String>> =
        listOf<Pair<com.droiddeck.launcher.core.GameUpscaler.RenderSize?, String>>(null to stringResource(R.string.game_upscaler_render_game)) +
            com.droiddeck.launcher.core.GameUpscaler.RenderSize.entries.map { render ->
                val name = stringResource(when (render) {
                    com.droiddeck.launcher.core.GameUpscaler.RenderSize.QUALITY -> R.string.game_upscaler_render_quality
                    com.droiddeck.launcher.core.GameUpscaler.RenderSize.BALANCED -> R.string.game_upscaler_render_balanced
                    com.droiddeck.launcher.core.GameUpscaler.RenderSize.PERFORMANCE -> R.string.game_upscaler_render_performance
                    com.droiddeck.launcher.core.GameUpscaler.RenderSize.ULTRA -> R.string.game_upscaler_render_ultra
                })
                render to render.size(renderOutput).let { (w, h) -> "$w×$h · $name" }
            }
    val waitingText = stringResource(R.string.game_upscaler_waiting)
    /** Saved for the game; when it is the game running, its layer follows engine and sharpness at once, and stays on in Auto. */
    fun applyChoice(next: com.droiddeck.launcher.core.GameUpscaler.Choice?) {
        // An NPU engine switched on moves the game to DroidDeck-Bionic from its next start (the only Proton it runs in).
        if (next != null && next.engine.npu && (npuHere || npuOff) && current?.engine?.npu != true) moveToBionicForNpu(context, scope)
        choice = next
        saveFailed = null
        val request = saveRequests.incrementAndGet()
        val live = next ?: current ?: com.droiddeck.launcher.core.GameUpscaler.Choice(com.droiddeck.launcher.core.GameUpscaler.Mode.AUTO)
        com.droiddeck.launcher.session.UpscaleComponent.inOrder {
            var engine: com.droiddeck.launcher.core.GameUpscaler.Engine? = live.engine
            // Off is always sent (the layer ignores the engine while switched off); the XeSS guard is for switching on.
            if (next != null && engine == com.droiddeck.launcher.core.GameUpscaler.Engine.XESS) {
                // Without Intel's runtime in its prefix the game would fall back to FSR 3: it keeps its engine until
                // the next launch, which gets the runtime fetched here. Nothing is written when that engine is unknown.
                if (!com.droiddeck.launcher.session.UpscaleComponent.xessPlaced(context))
                    engine = com.droiddeck.launcher.session.UpscaleComponent.liveEngine(context)
            }
            // Switching on fetches what the engine needs (upscaler files, Intel's runtime, NPU files and graphs), as when it
            // is picked before the game (FrontEndSetup); a game started with the upscaler off gets it at its next launch.
            if (next != null)
                com.droiddeck.launcher.session.UpscaleComponent.ensure(context,
                    com.droiddeck.launcher.session.UpscaleComponent.groups(live.engine, npuHere)) { ok ->
                    if (ok && live.engine.npu && npuHere) com.droiddeck.launcher.session.UpscaleNpuCache.afterFiles(context, prep = true)
                }
            // The control file belongs to the game started last (droiddeck-game-env writes it at each launch): another
            // game's profile is only saved.
            if (com.droiddeck.launcher.session.UpscaleComponent.launchScan(context)?.appId != scope) engine = null
            engine?.let { com.droiddeck.launcher.session.UpscaleComponent.writeControl(context, it, live.sharpness, live.npuSync, enabled = next != null) }
            val failure = runCatching { com.droiddeck.launcher.session.GameEnvironmentStore.setGameUpscaler(context, scope, next) }.exceptionOrNull()
            // The live change stays; the rows go back to what the profile still holds, unless a newer pick followed.
            val saved = failure?.let { runCatching { com.droiddeck.launcher.core.GameUpscaler.choice(com.droiddeck.launcher.session.GameEnvironmentStore.read(context), scope) } }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                // Only the latest pick shows its result: an older save's error or rollback would sit beside a newer choice.
                if (saveRequests.get() == request) {
                    saveFailed = failure?.let { it.message ?: it.javaClass.simpleName }
                    saved?.onSuccess { choice = it }
                }
            }
        }
    }
    SettingsGroup(stringResource(R.string.game_upscaler_title)) {
        ChoiceRow(host, "upscale-mode", stringResource(R.string.game_upscaler_mode),
            saveFailed?.let { stringResource(R.string.comp_game_save_failed, it) },
            modes, current?.mode, chipModifier = track("upscale-mode")) { mode ->
            // A first choice takes the NPU engine where it can run (NPU there or switched off, DroidDeck-Bionic offered).
            val first = (npuHere || npuOff) && com.droiddeck.launcher.runtime.NativeGuest.enabled(context)
            applyChoice(mode?.let {
                (current ?: com.droiddeck.launcher.core.GameUpscaler.Choice(it,
                    engine = if (first) com.droiddeck.launcher.core.GameUpscaler.Engine.FSR4_LITE_NPU
                    else com.droiddeck.launcher.core.GameUpscaler.DEFAULT_ENGINE)).copy(mode = it)
            })
        }
        if (current == null) return@SettingsGroup
        ChoiceRow(host, "upscale-engine", stringResource(R.string.game_upscaler_engine),
            status?.takeIf { it.active }?.let { "${it.backendTag} · ${it.render} → ${it.output} · " + (it.ms?.let { ms -> String.format(java.util.Locale.ROOT, "%.1f", ms) } ?: "—") + " ms" }
                ?: waitingText.takeIf { waiting },
            engines, current.engine, chipModifier = track("upscale-engine")) { engine -> applyChoice(current.copy(engine = engine)) }
        ChoiceRow(host, "upscale-sharpness", stringResource(R.string.game_upscaler_sharpness), null,
            sharpness, current.sharpness, chipModifier = track("upscale-sharpness")) { value -> applyChoice(current.copy(sharpness = value)) }
        ChoiceRow(host, "upscale-render", stringResource(R.string.game_upscaler_render), null,
            renderSizes, current.render, chipModifier = track("upscale-render")) { render -> applyChoice(current.copy(render = render)) }
        if (current.engine.npu && npuHere) {
            val prep = rememberNpuPrep()
            ActionRow(npuPrepLabel(prep), null, npuPrepButton(prep), onClick = { com.droiddeck.launcher.session.UpscaleNpuCache.prepare(context) },
                modifier = track("upscale-npu-prep"), fill = npuPrepFill(prep), enabled = prep?.running == null)
        }
    }
}

private fun signed(v: Int) = if (v > 0) "+$v" else "$v"

@Composable
private fun SelectedGameProfileGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val colors = MaterialTheme.colorScheme
    val options: List<Pair<Long?, String>> = listOf(null to stringResource(R.string.comp_scope_general)) +
        a.gameProfiles.map { (id, name) -> Pair(id, name) }
    val profile = a.selectedGameProfile
    SettingsGroup(stringResource(R.string.drawer_selected_profile), key = "game-profile", detail = options.labelOf(a.selectedGameProfileId)) {
        DrawerStackedChoice(
            host = host,
            key = "game-profile",
            label = stringResource(R.string.comp_profile),
            hint = if (a.selectedGameProfileId == null) stringResource(R.string.comp_scope_general_detail)
            else stringResource(R.string.drawer_profile_inspect_hint),
            options = options,
            selected = a.selectedGameProfileId,
            chipModifier = track("game-profile"),
            onPick = a.onSelectedGameProfile,
        )
        if (a.gameProfileRefreshFailed) {
            Text(
                stringResource(
                    if (a.gameProfilesLoaded) {
                        R.string.drawer_profile_refresh_failed_stale
                    } else {
                        R.string.drawer_profile_refresh_failed_initial
                    },
                ),
                fontSize = 13.sp,
                color = colors.error,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
        if (a.selectedGameProfileId == null) return@SettingsGroup
        if (profile == null) {
            if (!a.gameProfileRefreshFailed) Text(
                stringResource(R.string.drawer_selected_profile_none),
                fontSize = 13.sp,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(14.dp),
            )
            return@SettingsGroup
        }
        val hasOverrides = profile.hasOverrides ||
            a.textureAnisotropy != null ||
            a.textureLodBias != null
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp)) {
            Text(
                stringResource(
                    if (hasOverrides) R.string.drawer_profile_custom
                    else R.string.drawer_profile_default,
                ),
                fontSize = 12.sp,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(bottom = if (hasOverrides) 5.dp else 0.dp),
            )
            if (!profile.fexPreset.inherited) {
                ProfileSummaryRow(stringResource(R.string.comp_game_fex), fexProfileLabel(profile.fexPreset))
            }
            if (!profile.frameGenInherited) {
                ProfileSummaryRow(
                    stringResource(R.string.frame_gen_title),
                    FrameGen.label(LocalContext.current, profile.frameGen),
                )
            }
            if (!profile.proton.inherited) {
                ProfileSummaryRow(stringResource(R.string.comp_proton), profileValueLabel(profile.proton))
            }
            for (component in ComponentsManager.COMPONENTS) {
                val value = profile.components.getValue(component)
                if (!value.inherited) {
                    ProfileSummaryRow(
                        ComponentsManager.LABEL.getValue(component),
                        if (ComponentsManager.runtimeManaged(component, a.systemPowerVr)) stringResource(R.string.gpu_system_powervr)
                        else profileValueLabel(value),
                    )
                }
            }
            if (profile.startWithoutSteam) {
                ProfileSummaryRow(stringResource(R.string.game_no_steam_title), stringResource(R.string.game_no_steam_on))
            }
            profile.locale?.let { ProfileSummaryRow(stringResource(R.string.game_locale_title), localeLabel(it)) }
            if (profile.environmentOverrides > 0) {
                ProfileSummaryRow(
                    stringResource(R.string.game_env_title),
                    pluralStringResource(
                        R.plurals.drawer_profile_environment_overrides,
                        profile.environmentOverrides,
                        profile.environmentOverrides,
                    ),
                )
            }
            if (profile.windowsComponentNames.isNotEmpty()) {
                ProfileSummaryRow(
                    stringResource(R.string.wincomp_title),
                    profile.windowsComponentNames.joinToString(", "),
                )
            }
            a.textureAnisotropy?.let { value ->
                ProfileSummaryRow(
                    stringResource(R.string.drawer_anisotropy),
                    SessionPrefs.textureAnisotropyChoices(LocalContext.current)
                        .firstOrNull { it.first == value }?.second.orEmpty(),
                )
            }
            a.textureLodBias?.let { value ->
                ProfileSummaryRow(
                    stringResource(R.string.drawer_texture_sharpness),
                    SessionPrefs.textureLodBiasChoices(LocalContext.current)
                        .firstOrNull { it.first == value }?.second.orEmpty(),
                )
            }
        }
    }
}

@Composable
private fun fexProfileLabel(value: ProfileValue): String {
    return when (value.value) {
        GameEnvironment.CUSTOM_FEX_PRESET -> stringResource(R.string.comp_game_fex_custom)
        else -> stringResource(FexPreset.byId(value.value).label)
    }
}

@Composable
private fun profileValueLabel(value: ProfileValue) =
    value.value.ifEmpty { stringResource(R.string.comp_no_proton_short) }

@Composable
private fun ProfileSummaryRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 3.dp)) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(96.dp))
        Text(
            value,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ComponentsDrawerPage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val colors = MaterialTheme.colorScheme
    val snap = a.components
    if (snap == null) {
        SettingsGroup(stringResource(R.string.drawer_page_components), key = "game-components") {
            Text(stringResource(R.string.comp_reading), fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(14.dp))
        }
        return
    }
    val gameProfile = a.selectedGameProfileId?.let { appId ->
        a.selectedGameProfile?.takeIf { it.appId == appId }
    }
    if (a.selectedGameProfileId != null) {
        if (gameProfile == null) {
            SettingsGroup(stringResource(R.string.drawer_page_components), key = "game-components") {
                Text(
                    stringResource(R.string.comp_reading),
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(14.dp),
                )
            }
            return
        }
        DrawerComponentSettingsGroup(stringResource(R.string.drawer_game_components_note, gameProfile.name)) {
            DrawerStackedChoice(
                host = host,
                key = "game-cmp-proton",
                label = stringResource(R.string.comp_proton),
                hint = if (gameProfile.proton.inherited && gameProfile.proton.value.isNotEmpty()) {
                    stringResource(R.string.drawer_component_inherited, gameProfile.proton.value)
                } else {
                    null
                },
                options = listOf<Pair<String?, String>>(null to stringResource(R.string.comp_game_use_general)) +
                    snap.protons.map { it.proton.id to it.proton.name },
                selected = if (gameProfile.proton.inherited) null else gameProfile.protonId,
                chipModifier = track("cmp-proton"),
                onPick = { id -> a.onGameProton(gameProfile.appId, id) },
            )
            val gameTool = snap.protons.firstOrNull { it.proton.id == gameProfile.protonId }?.proton?.dir?.name
            for (comp in ComponentsManager.COMPONENTS) {
                val value = gameProfile.components.getValue(comp)
                val managedDxvk = ComponentsManager.runtimeManaged(comp, a.systemPowerVr)
                val options: List<Pair<String?, String>> =
                    listOf(null to stringResource(R.string.comp_game_use_general)) +
                        if (managedDxvk) emptyList() else ComponentsManager.forTool(
                            comp, gameTool, snap.packages.filter { it.comp == comp }, gameProfile.componentFiles[comp],
                        ) { it.file }.map { it.file to it.version }
                DrawerStackedChoice(
                    host = host,
                    key = "game-cmp-$comp",
                    label = ComponentsManager.LABEL.getValue(comp),
                    hint = if (managedDxvk) stringResource(R.string.cmgr_powervr_dxvk_managed) else if (value.inherited) {
                        stringResource(R.string.drawer_component_inherited, value.value)
                    } else {
                        null
                    },
                    options = options,
                    selected = gameProfile.componentFiles[comp],
                    enabled = !managedDxvk || gameProfile.componentFiles[comp] != null,
                    valueLabel = if (managedDxvk) stringResource(R.string.gpu_system_powervr) else null,
                    chipModifier = track("cmp-$comp"),
                    onPick = { file -> a.onGameComponent(gameProfile.appId, comp, file) },
                )
            }
        }
        return
    }
    val running = snap.protons.filter { it.inUseByGame }
    val view = snap.protons.firstOrNull { it.proton.id == a.defaultProtonId } ?: running.firstOrNull() ?: snap.protons.firstOrNull()
    SettingsGroup(stringResource(R.string.drawer_running_now), key = "game-running-now") {
        val src = remember { MutableInteractionSource() }
        val hot = src.collectIsFocusedAsState().value
        val pal = LocalPalette.current
        Column(
            modifier = Modifier.fillMaxWidth().then(track("cmp-running"))
                .glideBorder(hot, Shape12, pal.signal)
                .focusable(interactionSource = src)
                .background(if (hot) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            if (running.isEmpty()) {
                Text(stringResource(R.string.drawer_no_game), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                Text(stringResource(R.string.comp_applies_long), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            } else for (r in running) {
                Text(r.proton.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                for (comp in ComponentsManager.COMPONENTS) {
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 3.dp)) {
                        Text(ComponentsManager.LABEL.getValue(comp), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.width(96.dp))
                        Text(
                            if (ComponentsManager.runtimeManaged(comp, a.systemPowerVr)) stringResource(R.string.gpu_system_powervr)
                            else r.components.getValue(comp).inUse,
                            fontSize = 12.sp, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
    if (view == null) {
        SettingsGroup(stringResource(R.string.drawer_page_components), key = "game-components") {
            Text(stringResource(R.string.drawer_no_proton), fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(14.dp))
        }
        return
    }
    val p = view.proton
    DrawerComponentSettingsGroup(stringResource(R.string.drawer_components_note)) {
        DrawerStackedChoice(
            host, "cmp-proton", stringResource(R.string.comp_proton),
            listOfNotNull(
                p.version,
                stringResource(R.string.drawer_game_running).takeIf { view.inUseByGame },
                view.reappliedAt.takeIf { it > 0 }?.let { stringResource(R.string.drawer_reapplied, java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(it * 1000))) },
            ).joinToString(" · "),
            snap.protons.map { it.proton.id to it.proton.name }, p.id,
            chipModifier = track("cmp-proton"), onPick = { if (it != p.id) a.onDefaultProton(it) },
        )
        val originalLabel = stringResource(R.string.drawer_original)
        val build = ComponentsManager.safeName(p.version)
        for (comp in ComponentsManager.COMPONENTS) {
            val st = view.components.getValue(comp)
            val managedDxvk = ComponentsManager.runtimeManaged(comp, a.systemPowerVr)
            val originals = view.originals.filter { it.comp == comp }
            val options = originals.map { "orig:${it.protonVersion}" to (if (it.protonVersion == build) originalLabel else stringResource(R.string.comp_original, it.protonVersion)) } +
                ComponentsManager.forTool(comp, p.dir.name, snap.packages.filter { it.comp == comp }, st.activeFile) { it.file }.map { it.file to it.version }
            if (options.isEmpty() && !managedDxvk) continue
            val current = st.activeFile ?: "orig:$build"
            val shown = options.firstOrNull { it.first == current }?.second
            DrawerStackedChoice(
                host, "cmp-$comp", ComponentsManager.LABEL.getValue(comp),
                if (managedDxvk) stringResource(R.string.cmgr_powervr_dxvk_managed) +
                    (st.queued?.let { "\n" + stringResource(R.string.cmgr_powervr_dxvk_queued, it) } ?: "")
                else st.queued?.let { stringResource(R.string.comp_next_queued, it) } ?: st.inUse.takeIf { it != shown },
                options, current,
                enabled = !managedDxvk,
                valueLabel = if (managedDxvk) stringResource(R.string.gpu_system_powervr) else null,
                note = if (view.inUseByGame) stringResource(R.string.comp_waits_long) else stringResource(R.string.comp_applies_long),
                chipModifier = track("cmp-$comp"),
                onPick = { v -> if (v != current || st.queued != null) a.onComponentSwap(p.id, comp, v) },
            )
        }
    }
}

@Composable
internal fun DrawerComponentSettingsGroup(note: String, content: @Composable ColumnScope.() -> Unit) {
    // The note stays visible when collapsed, but both belong to one drawer column item.
    Column(Modifier.fillMaxWidth()) {
        SettingsGroup(stringResource(R.string.drawer_page_components), key = "game-components", content = content)
        Text(note, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp))
    }
}

@Composable
internal fun ComponentDownloadsDrawerGroup(
    host: MenuHost,
    catalog: List<ComponentsManager.CatalogItem>,
    catalogAt: Long,
    checking: Boolean,
    packages: List<ComponentsManager.Package>,
    downloads: Map<String, Int>,
    onRefresh: () -> Unit,
    onDownload: (ComponentsManager.CatalogItem) -> Unit,
    track: (String) -> Modifier = { Modifier },
) {
    val colors = MaterialTheme.colorScheme
    val installed = packages.map { it.file }.toSet()
    val nightlyPicked = remember { mutableStateMapOf<String, Boolean>() }
    SettingsGroup(stringResource(R.string.drawer_component_downloads), key = "game-downloads",
        tag = if (downloads.isNotEmpty()) stringResource(R.string.drawer_tag_downloading) else null) {
        Text(stringResource(R.string.drawer_component_downloads_hint), fontSize = 12.sp,
            color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
        SettingsRow(stringResource(R.string.comp_nightlies_checked,
            if (catalogAt > 0) java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                .format(java.util.Date(catalogAt * 1000)) else stringResource(R.string.comp_never)), null, stacked = true) {
            ValueChip(stringResource(if (checking) R.string.common_checking else R.string.stores_refresh),
                false, enabled = !checking, modifier = track("cmp-download-refresh"), onClick = onRefresh)
        }
        for (comp in ComponentsManager.COMPONENTS) {
            val key = "cmp-download-$comp"
            val items = catalog.filter { it.comp == comp }
            val open = host.open == key
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(ComponentsManager.LABEL.getValue(comp), fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                Box(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    ValueChip(stringResource(R.string.drawer_component_choose_download), open,
                        enabled = items.isNotEmpty(), modifier = track(key).fillMaxWidth()) {
                        host.open = if (open) null else key
                    }
                    AnchoredMenu(open, onDismiss = { if (host.open == key) host.open = null },
                        title = ComponentsManager.LABEL.getValue(comp)) { firstItemFocus ->
                        val pairs = ComponentsManager.nightlyPairs(items)
                        val rows = items.filter { it !in pairs.values }
                        fun shown(row: ComponentsManager.CatalogItem) = pairs[row]?.takeIf { nightlyPicked[row.file] == true } ?: row
                        val firstAvailable = rows.firstOrNull { shown(it).let { s -> ComponentsManager.safeName(s.file) !in installed && s.file !in downloads } }
                        rows.forEach { row ->
                            val item = shown(row)
                            val nightly = pairs[row]
                            val stored = ComponentsManager.safeName(item.file) in installed
                            val progress = downloads[item.file]
                            val choose = @Composable { rowModifier: Modifier ->
                                MenuItem(item.file.removeSuffix(".wcp"), checked = stored,
                                    enabled = !stored && progress == null,
                                    detail = when {
                                        stored -> stringResource(R.string.wincomp_downloaded)
                                        progress != null -> if (progress < 0) stringResource(R.string.wincomp_downloading, item.file.removeSuffix(".wcp")) else "$progress%"
                                        else -> item.release + " · " + stringResource(R.string.common_size_mb, item.size / 1048576.0)
                                    },
                                    focusRequester = if (row == firstAvailable) firstItemFocus else null,
                                    modifier = rowModifier,
                                ) {
                                    onDownload(item)
                                    host.open = null
                                }
                            }
                            if (nightly == null) choose(Modifier)
                            else Row(verticalAlignment = Alignment.CenterVertically) {
                                choose(Modifier.weight(1f))
                                TabStrip(
                                    listOf(stringResource(R.string.comp_channel_stable), stringResource(R.string.comp_channel_nightly)),
                                    selected = if (item === nightly) 1 else 0,
                                    onSelect = { nightlyPicked[row.file] = it == 1 },
                                    bumpers = false, compact = true, modifier = Modifier.padding(start = 6.dp, end = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (catalog.isEmpty() && !checking) Text(
            stringResource(if (catalogAt == 0L) R.string.comp_refresh_to_list else R.string.comp_nothing_new),
            fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(14.dp),
        )
        for ((file, progress) in downloads) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.wincomp_downloading, file.removeSuffix(".wcp")),
                    fontSize = 12.sp, color = colors.onSurfaceVariant)
                if (progress < 0) LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                else {
                    Text("$progress%", fontSize = 12.sp, color = colors.onSurfaceVariant)
                    LinearProgressIndicator(progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun <T> DrawerStackedChoice(
    host: MenuHost, key: String, label: String, hint: String?,
    options: List<Pair<T, String>>, selected: T, note: String? = null,
    chipModifier: Modifier = Modifier, enabled: Boolean = true, valueLabel: String? = null, onPick: (T) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val open = host.open == key && enabled
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(if (open) pal.signal.copy(alpha = 0.10f) else Color.Transparent)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
        Box(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
            ValueChip(valueLabel ?: options.firstOrNull { it.first == selected }?.second ?: "-", open, enabled = enabled, modifier = chipModifier.fillMaxWidth()) {
                host.open = if (open) null else key
            }
            AnchoredMenu(open, onDismiss = { if (host.open == key) host.open = null }, title = label, note = note) { firstItemFocus ->
                options.forEachIndexed { index, (value, text) ->
                    MenuItem(text, checked = value == selected, focusRequester = if (index == 0) firstItemFocus else null) {
                        onPick(value)
                        host.open = null
                    }
                }
            }
        }
        if (hint != null) Text(hint, fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 5.dp))
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

private const val DRAWER_TAB_SPACING_DP = 48f

private const val DRAWER_TAB_LEAN_DP = 8f

private const val DRAWER_TAB_SIDE_SCALE = 0.8f

private const val DRAWER_TAB_SIDE_ALPHA = 0.8f

private val StepPull = 6.dp
private val StepBoxCorner = 16.dp
private val StepFillet = 10.dp
private val StepBoxMaxWidth = 264.dp

@Composable
private fun StopConfirm(
    open: Boolean,
    pill: Rect?,
    controllerActive: Boolean,
    onCancel: () -> Unit,
    onStop: (Rect?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val left = remember { Animatable(0f) }
    val bottom = remember { Animatable(0f) }
    val tint = remember { Animatable(0f) }
    val dim = remember { Animatable(0f) }
    val items = remember { List(3) { Animatable(0f) } }
    var shown by remember { mutableStateOf(false) }
    var grown by remember { mutableStateOf(false) }
    var content by remember { mutableStateOf<IntSize?>(null) }
    val cancelFocus = remember { FocusRequester() }
    var stopFocused by remember { mutableStateOf(false) }
    var cancelFocused by remember { mutableStateOf(false) }
    var stopCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val view = LocalView.current
    if (!open && !shown) return
    val pull = with(density) { StepPull.toPx() }

    LaunchedEffect(open, pill, content) {
        val p = pill ?: return@LaunchedEffect
        val c = content ?: return@LaunchedEffect
        val boxLeft = (p.right - c.width).coerceAtLeast(0f)
        val boxBottom = p.bottom + pull + c.height
        if (open) {
            shown = true
            if (!grown) {
                left.snapTo(p.left); bottom.snapTo(p.bottom); tint.snapTo(0f)
                items.forEach { it.snapTo(0f) }
                grown = true
            }
            coroutineScope {
                launch { dim.animateTo(1f, Motion.tw(260)) }
                launch { tint.animateTo(1f, Motion.tw(200)) }
                launch { bottom.animateTo(boxBottom, Motion.sp(0.7f, 380f)) }
                launch { delay(Motion.ms(110).toLong()); left.animateTo(boxLeft, Motion.sp(0.55f, 300f)) }
                items.forEachIndexed { i, a ->
                    launch { delay(Motion.ms(260 + i * 55).toLong()); a.animateTo(1f, Motion.tw(220)) }
                }
                if (controllerActive) launch {
                    delay(Motion.ms(300).toLong())
                    withFrameNanos { }
                    runCatching { cancelFocus.requestFocus() }
                }
            }
        } else if (grown) {
            coroutineScope {
                items.forEach { launch { it.animateTo(0f, Motion.tw(90)) } }
                launch { delay(Motion.ms(60).toLong()); dim.animateTo(0f, Motion.tw(300)) }
                launch { delay(Motion.ms(60).toLong()); left.animateTo(p.left, Motion.sp(1f, 420f)) }
                launch { delay(Motion.ms(160).toLong()); bottom.animateTo(p.bottom, Motion.sp(1f, 380f)) }
                launch { delay(Motion.ms(200).toLong()); tint.animateTo(0f, Motion.tw(200)) }
            }
            grown = false
            shown = false
            content = null
        }
    }
    LaunchedEffect(open, controllerActive) {
        if (!open || !controllerActive || stopFocused || cancelFocused) return@LaunchedEffect
        delay(Motion.ms(300).toLong())
        withFrameNanos { }
        if (stopFocused || cancelFocused) return@LaunchedEffect
        runCatching { cancelFocus.requestFocus() }
    }
    val p = pill ?: return

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = dim.value }.background(Color(0x59000000))
                .focusProperties { canFocus = false }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = open, onClick = onCancel),
        )
        val path = remember { Path() }
        val boxCorner = with(density) { StepBoxCorner.toPx() }
        val fillet = with(density) { StepFillet.toPx() }
        val rim = with(density) { 1.4.dp.toPx() }
        val restFill = colors.surface
        val hotFill = lerp(colors.surface, colors.error, 0.22f)
        Canvas(Modifier.fillMaxSize()) {
            if (!grown) return@Canvas
            stepPath(path, p, left.value, bottom.value, p.bottom + pull, boxCorner, fillet)
            drawPath(path, lerp(hotFill, restFill, tint.value))
            drawPath(path, colors.error.copy(alpha = lerp(0.9f, 0.55f, tint.value)), style = Stroke(rim))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.offset { IntOffset(p.left.roundToInt(), p.top.roundToInt()) }
                .size(with(density) { p.width.toDp() }, with(density) { p.height.toDp() })
                .padding(start = 12.dp, end = 14.dp),
        ) {
            Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, tint = colors.error, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.drawer_stop), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.error, maxLines = 1, softWrap = false)
        }
        val maxW = with(density) { StepBoxMaxWidth.toPx() }.coerceAtMost(p.right)
        Column(
            modifier = Modifier
                .offset { IntOffset((p.right - (content?.width ?: maxW.roundToInt())).roundToInt(), (p.bottom + pull).roundToInt()) }
                .width(with(density) { maxW.toDp() })
                .onSizeChanged { if (content != it) content = it }
                .controllerBack(onCancel)
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (e.key) {
                        Key.DirectionUp, Key.DirectionDown -> true
                        Key.DirectionLeft -> cancelFocused
                        Key.DirectionRight -> stopFocused
                        else -> false
                    }
                }
                .padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 12.dp),
        ) {
            Text(
                stringResource(R.string.drawer_stop_title), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = colors.onBackground,
                modifier = Modifier.graphicsLayer { alpha = items[0].value; translationY = (1f - items[0].value) * 6.dp.toPx() },
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            ) {
                ConfirmChoice(
                    stringResource(R.string.common_cancel), danger = false, enabled = open,
                    modifier = Modifier.graphicsLayer { alpha = items[1].value; translationY = (1f - items[1].value) * 6.dp.toPx() }
                        .focusRequester(cancelFocus).onFocusChanged { cancelFocused = it.isFocused }.testTag("drawer-stop-cancel"),
                    onClick = onCancel,
                )
                ConfirmChoice(
                    stringResource(R.string.drawer_stop), danger = true, enabled = open,
                    modifier = Modifier.graphicsLayer { alpha = items[2].value; translationY = (1f - items[2].value) * 6.dp.toPx() }
                        .onFocusChanged { stopFocused = it.isFocused }
                        .onGloballyPositioned { stopCoords = it }.testTag("drawer-stop-confirm"),
                ) {
                    val at = IntArray(2).also { view.rootView.getLocationOnScreen(it) }
                    onStop(stopCoords?.takeIf { it.isAttached }?.boundsInWindow()?.translate(at[0].toFloat(), at[1].toFloat()))
                }
            }
        }
    }
}

@Composable
private fun ConfirmChoice(label: String, danger: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(20.dp)
    val accent = if (danger) colors.error else pal.signal
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.heightIn(min = 40.dp).clip(shape)
            .background(if (hot) accent.copy(alpha = if (danger) 0.18f else 0.14f) else Color.Transparent)
            .glideBorder(hot, shape, accent)
            .hoverable(src)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = LocalIndication.current, enabled = enabled, onClick = onClick)
            .controllerConfirm(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (danger) colors.error else colors.onBackground)
    }
}
