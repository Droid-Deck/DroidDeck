package com.droiddeck.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import android.hardware.input.InputManager
import android.hardware.display.DisplayManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Display
import android.view.SurfaceHolder
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.lifecycle.ViewModelProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.TextureFiltering
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.frontend.LibraryCache
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAchievements
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreLaunchRequests
import com.droiddeck.launcher.stores.epic.EpicClient
import com.droiddeck.launcher.ui.extendIntoCutout
import com.droiddeck.launcher.ui.SessionAchievements
import com.droiddeck.launcher.ui.screenIsOff
import com.droiddeck.launcher.gpu.Cardboard
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.HeadTracker
import com.droiddeck.launcher.glasses.Glasses
import com.droiddeck.launcher.glasses.GlassesScreen
import com.droiddeck.launcher.glasses.GlassesRendering
import com.droiddeck.launcher.glasses.SpatialTracking
import com.droiddeck.launcher.glasses.TrackingRecovery
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.gpu.ScreenEffectLooks
import com.droiddeck.launcher.gpu.ScreenEffects
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.gpu.LosslessInstall
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.input.HomeGuideInput
import com.droiddeck.launcher.input.InputSpace
import com.droiddeck.launcher.input.KeyboardHost
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.input.PhonePointer
import com.droiddeck.launcher.input.SessionClipboard
import com.droiddeck.launcher.input.SessionTextInput
import com.droiddeck.launcher.input.OnScreenControls
import com.droiddeck.launcher.input.OnScreenLayout
import com.droiddeck.launcher.input.InputRouter
import com.droiddeck.launcher.input.InputOutput
import com.droiddeck.launcher.input.InputCommand
import com.droiddeck.launcher.input.quickButton
import com.droiddeck.launcher.input.InputProfiles
import com.droiddeck.launcher.input.InputProfile
import com.droiddeck.launcher.input.InputAction
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.boundedInputGameKey
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputMotion
import com.droiddeck.launcher.input.HeldInput
import com.droiddeck.launcher.input.DeckControls
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.PhysicalShortcuts
import com.droiddeck.launcher.input.PhysicalShortcutRouter
import com.droiddeck.launcher.input.PadMouse
import com.droiddeck.launcher.input.PadState
import com.droiddeck.launcher.input.SteamControllerBle
import com.droiddeck.launcher.input.DirectTouchHold
import com.droiddeck.launcher.input.GestureTouchStreamGate
import com.droiddeck.launcher.input.PalmFilter
import com.droiddeck.launcher.input.PalmGate
import com.droiddeck.launcher.input.PenRouter
import com.droiddeck.launcher.input.AirTrigger
import com.droiddeck.launcher.input.AirTriggerButtons
import com.droiddeck.launcher.input.AirTriggerInput
import com.droiddeck.launcher.input.AirTriggerPrefs
import com.droiddeck.launcher.input.AirTriggerSetup
import com.droiddeck.launcher.input.RedMagicAirTriggers
import com.droiddeck.launcher.input.PenStream
import com.droiddeck.launcher.input.PointerGestures
import com.droiddeck.launcher.input.PointerSpace
import com.droiddeck.launcher.input.pointerSubset
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.input.SecondScreenDisplays
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.input.TouchpadGestures
import com.droiddeck.launcher.input.TouchscreenGestures
import com.droiddeck.launcher.input.ScrollTouchGestures
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.ContentCadence
import com.droiddeck.launcher.session.LoadingState
import com.droiddeck.launcher.hud.DroidDeckHudConfig
import com.droiddeck.launcher.hud.DroidDeckHudHost
import com.droiddeck.launcher.session.PerfMode
import com.droiddeck.launcher.session.SteamRepair
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.GpuClockPin
import com.droiddeck.launcher.session.GameProfileFollowState
import com.droiddeck.launcher.session.GameProfileInventoryCache
import com.droiddeck.launcher.session.GameProfileRefreshState
import com.droiddeck.launcher.session.DesktopKeyboard
import com.droiddeck.launcher.session.FullscreenMode
import com.droiddeck.launcher.session.SessionDisplay
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.GamescopeConvarSync
import com.droiddeck.launcher.session.SessionEvents
import com.droiddeck.launcher.session.SessionArtifacts
import com.droiddeck.launcher.session.SessionLogShare
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPaths
import com.droiddeck.launcher.session.SessionLoadingDecision
import com.droiddeck.launcher.wayland.HdrSupport
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SelectedGameProfile
import com.droiddeck.launcher.session.WinComponents
import com.droiddeck.launcher.ui.CursorOverlay
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.droiddeck.launcher.ui.DrawerActions
import com.droiddeck.launcher.ui.rememberDrawerCornerTap
import com.droiddeck.launcher.ui.LoadingOverlay
import com.droiddeck.launcher.ui.SessionDrawer
import com.droiddeck.launcher.ui.SessionPausedOverlay
import com.droiddeck.launcher.ui.SecondScreenPresentation
import com.droiddeck.launcher.ui.BottomPageActions
import com.droiddeck.launcher.ui.DroidDeckTheme
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor
import com.droiddeck.launcher.xr.AuraXrMenu
import com.droiddeck.launcher.xr.AuraXrMenuPresentation
import java.io.File
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.LatestRequestCoordinator
import com.droiddeck.launcher.ui.SessionDrawerPage
import com.droiddeck.launcher.ui.sessionDrawerPages
import com.droiddeck.launcher.ui.strip
import com.droiddeck.launcher.ui.tabFor
import com.droiddeck.launcher.ui.step
import kotlin.math.abs

private const val SCREEN_EFFECTS_TARGET_AUTO = "auto"
private const val SCREEN_EFFECTS_TARGET_GLOBAL = "global"

class SessionActivity : ComponentActivity(), SurfaceHolder.Callback, com.droiddeck.launcher.ui.AgentPetHost,
    com.droiddeck.launcher.session.xr.XrMenuHost {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        com.droiddeck.launcher.core.AppLanguage.applyTo(this, newBase)
    }

    private lateinit var pip: com.droiddeck.launcher.session.SessionPipController
    private var pipUi by mutableStateOf(false)

    override val petBlocked: Boolean get() = drawerOpenState || pipUi || pcKeyboardOpen
    private var pipAutoEnter by mutableStateOf(false)
    private var unfoldedControls by mutableStateOf(false)
    private var unfoldedControlsWithController by mutableStateOf(false)
    private var adaptiveSticks by mutableStateOf<Boolean?>(null)
    private var directController by mutableStateOf<Boolean?>(null)
    private var quickButtons by mutableStateOf<Map<InputCommand, Boolean>>(emptyMap())
    private var picturePosition by mutableStateOf("center")

    private fun picturePortrait(config: android.content.res.Configuration = resources.configuration): Boolean =
        config.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    private var integerScaling by mutableStateOf(false)
    private var gameZoom by mutableStateOf(SessionState.gameZoom)
    private var avoidNotch = false

    private fun applyNotchInset(insets: android.view.WindowInsets? = window.decorView.rootWindowInsets) {
        if (!::sessionRoot.isInitialized) return
        val cutout = if (avoidNotch && Build.VERSION.SDK_INT >= 28 && SessionState.mode == SessionService.MODE_STEAM &&
            !pipUi && !isInPictureInPictureMode && glassesScreen == null && bottomGame == null && !activeCardboard.enabled)
            insets?.displayCutout else null
        val left = cutout?.safeInsetLeft ?: 0
        val top = cutout?.safeInsetTop ?: 0
        val right = cutout?.safeInsetRight ?: 0
        val bottom = cutout?.safeInsetBottom ?: 0
        if (sessionRoot.paddingLeft == left && sessionRoot.paddingTop == top &&
            sessionRoot.paddingRight == right && sessionRoot.paddingBottom == bottom) return
        sessionRoot.setPadding(left, top, right, bottom)
        uiHandler.post { applyUnfoldedControls() }
    }

    private fun rootContentWidth() = sessionRoot.width - sessionRoot.paddingLeft - sessionRoot.paddingRight

    private fun rootContentHeight() = sessionRoot.height - sessionRoot.paddingTop - sessionRoot.paddingBottom

    private inline fun <T> inSurfaceSpace(event: MotionEvent, block: () -> T): T {
        val dx = if (outputView() === surfaceView) -surfaceView.left.toFloat() else 0f
        val dy = if (outputView() === surfaceView) -surfaceView.top.toFloat() else 0f
        if (dx == 0f && dy == 0f) return block()
        event.offsetLocation(dx, dy)
        try {
            return block()
        } finally {
            event.offsetLocation(-dx, -dy)
        }
    }

    private fun applyGameAlignment() {
        if (!CompositorHost.isStarted) return
        val active = (SessionState.mode == SessionService.MODE_STEAM ||
            SessionState.mode == SessionService.MODE_DESKTOP) &&
            !pipUi && !isInPictureInPictureMode && !activeCardboard.enabled
        val alignment = if (!active) ALIGN_CENTER else when (picturePosition) {
            "top" -> ALIGN_PICTURE_TOP
            "bottom" -> ALIGN_PICTURE_BOTTOM
            "left" -> ALIGN_PICTURE_LEFT
            "right" -> ALIGN_PICTURE_RIGHT
            else -> ALIGN_CENTER
        }
        WaylandCompositor.nativeSetScaleMode(if (active && integerScaling && SessionState.mode == SessionService.MODE_STEAM) SCALE_INTEGER else SCALE_FIT, alignment)
    }
    private var unfoldedPanel by mutableStateOf<OnScreenControls?>(null)
    private var unfoldedColumn: android.widget.LinearLayout? = null
    private var unfoldedKeys: View? = null
    private var unfoldedDeckSurface: com.droiddeck.launcher.ui.InputSurfaceView? = null
    private var swappedInputSurface: com.droiddeck.launcher.ui.InputSurfaceView? = null
    private var unfoldedDeckPanel by mutableStateOf<com.droiddeck.launcher.input.DeckPanel?>(null)
    private var deckPanelLayouts: Map<com.droiddeck.launcher.input.DeckPanel, com.droiddeck.launcher.input.SavedInputLayout?> = emptyMap()
    private lateinit var sessionRoot: FrameLayout
    private var inputRouter: InputRouter? = null
    private var physicalInputBindings: com.droiddeck.launcher.input.PhysicalInputBindings? = null
    private var airTriggerInput: AirTriggerInput? = null
    private var airTriggersOpen = false
    private var airTriggerMenu by mutableStateOf<com.droiddeck.launcher.ui.AirTriggerMenu?>(null)
    private var airTriggerGlow: com.droiddeck.launcher.ui.AirTriggerGlow? = null
    private var inputSettingsOpen by mutableStateOf(false)
    /** Which editor the input window shows; none means the full controller settings. */
    private var inputEditor by mutableStateOf<com.droiddeck.launcher.ui.InputEditorTarget?>(null)
    @Volatile private var inputUsesLocalActions = false
    private var inputUsesPointer = false
    private var inputProfile = InputProfile.defaults(InputProfile.GAME)
    private var stockInputProfile = InputProfile.defaults(InputProfile.GAME)
    private val inputMotion = InputMotion { inputRouter }
    private val heldKeys = HeldInput { code, down -> WaylandCompositor.nativeSendKey(code, if (down) 1 else 0) }
    private val heldButtons = HeldInput(::sendSceneButton)
    private val boundKeys = com.droiddeck.launcher.input.LabelKeys { code, down -> heldKeys.set(4, code, down) }
    private val gestureKeys = com.droiddeck.launcher.input.LabelKeys { code, down -> heldKeys.set(2, code, down) }
    private val inputOutput = object : InputOutput {
        override fun key(code: Int, down: Boolean) = boundKeys.key(code, down)
        override fun button(code: Int, down: Boolean) { heldButtons.set(4, code, down) }
        override fun pointer(dx: Float, dy: Float) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (!menuOwnsController) moveInputPointer(dx, dy)
            } else uiHandler.post {
                if (resumed && !SessionState.suspended && !pipUi && !menuOwnsController && !inputSettingsOpen)
                    moveInputPointer(dx, dy)
            }
        }
        override fun scroll(steps: Int) { sendSceneWheel(steps) }
        override fun scrollHorizontal(steps: Int) { sendSceneWheel(steps, horizontal = true) }
        override fun requestMotion() { inputMotion.request() }
        override fun command(command: InputCommand) = command(command, InputRole.PHYSICAL)
        override fun command(command: InputCommand, role: InputRole) {
            uiHandler.post {
                if (!resumed || isDestroyed || pipUi || SessionState.suspended) return@post
                when (command) {
                    InputCommand.MENU -> { releasePads(); drawerOpen = true }
                    InputCommand.KEYBOARD -> if (role == InputRole.PRIMARY || secondScreenPresentation?.showKeyboard() != true) togglePcKeyboard()
                    InputCommand.STEAM -> tapSteamButton()
                    InputCommand.QUICK_ACCESS -> tapQam()
                    InputCommand.GAME_ZOOM_IN -> {
                        gameZoom = (gameZoom + 0.25f).coerceAtMost(3.0f)
                        SessionState.gameZoom = gameZoom
                        runCatching { WaylandCompositor.nativeSetZoom(gameZoom) }
                    }
                    InputCommand.GAME_ZOOM_OUT -> {
                        gameZoom = (gameZoom - 0.25f).coerceAtLeast(1.0f)
                        SessionState.gameZoom = gameZoom
                        runCatching { WaylandCompositor.nativeSetZoom(gameZoom) }
                    }
                }
            }
        }
    }
    private val guestKeysDown = mutableSetOf<Int>()
    private val guestButtonsDown = mutableMapOf<Int, Boolean>()
    private lateinit var surfaceView: SurfaceView
    private lateinit var sessionOverlay: ComposeView
    private lateinit var loading: LoadingState
    private lateinit var hud: DroidDeckHudHost
    private var padBridge: PadBridge? = null
    private val physicalShortcuts = PhysicalShortcutRouter()
    private var joyConVr: com.droiddeck.launcher.input.JoyConVr? = null
    private var handCamera: com.droiddeck.launcher.handtracking.HandCamera? = null
    private var padMotion: com.droiddeck.launcher.input.PadMotion? = null
    private var resumed by mutableStateOf(false)
    private val deckPadListener: () -> Unit = {
        uiHandler.post {
            updatePadMotion()
            openDeckRing("deck pad changed")
            onScreenControls?.reload()
            bottomInputControls?.reload()
            applyUnfoldedControls()
            leaveDeckPanel()
        }
    }

    private fun openDeckRing(why: String) {
        val deck = SessionState.deckPad
        val opened = if (deck) padBridge?.start() else null
        Log.i(TAG, "deck ring ($why): deck pad $deck" + when (opened) {
            null -> ", left for first input"
            true -> ", ring open"
            false -> ", ring NOT open"
        })
    }

    private fun updatePadMotion() {
        if (resumed && !pipUi && SessionState.deckPad && !SteamControllerBle.connected) padMotion?.start()
        else padMotion?.stop()
    }
    private var steamController: SteamControllerBle? = null
    private var onScreenControls: OnScreenControls? = null
    private var bottomInputControls: OnScreenControls? = null
    private var primaryInputLayout: com.droiddeck.launcher.input.SavedInputLayout? = null
    private var secondaryInputLayout by mutableStateOf<com.droiddeck.launcher.input.SavedInputLayout?>(null)
    private var steamTouchControls: com.droiddeck.launcher.input.SteamTouchControls? = null
    private var steamTouchAvailable by mutableStateOf(false)
    private var steamTouchInUse by mutableStateOf(false)
    private val steamTouchRetry = Runnable { updateOnScreenControls() }
    private var steamTouchOptions: com.droiddeck.launcher.input.SteamTouchConfig.Options? = null
    private var routedTouchMode = SessionPrefs.TOUCH_AUTO
    private var touchRoute: com.droiddeck.launcher.input.TouchRouter.Route? = null
    private var penSettings by mutableStateOf(SessionPrefs.Pen())
    private var penSeen by mutableStateOf(false)
    private var penRoute: PenRouter.Route? = null
    private var penDown = false
    private val penStream = PenStream(WaylandCompositor::nativeSendPen)
    private val palmGate = PalmGate { Log.i(TAG, it) }
    private val palmFilter = PalmFilter(palmGate, ::deliverTouch)
    private val bottomPalmFilter = PalmFilter(palmGate) { bottomGame?.deliverTouch(it) ?: false }
    private var keyboard: KeyboardHost? = null
    private data class HardwarePressKey(val deviceId: Int, val keyCode: Int, val scanCode: Int = 0)
    private enum class HardwareRoute { GUEST, TEXT, SWALLOW }
    private class HardwarePress(val route: HardwareRoute, val downTime: Long, val host: KeyboardHost? = null)
    private val hardwarePresses = HashMap<HardwarePressKey, HardwarePress>()
    private var desktopKeyboardButton: com.droiddeck.launcher.input.DesktopKeyboardButton? = null
    private var lastUserPressMs = 0L
    private var topTakenBackAt = 0L
    private var keepTopShownAt = 0L
    private var topResumed = true
    private val topBackRetry = Runnable { takeTopBack() }
    private var pressDownX = 0f
    private var pressDownY = 0f
    private var pressTravel = 0f
    private var pressMoved = false
    private var controllerSettings by mutableStateOf<ControllerPrefs.Settings?>(null)
    private val sessionClipboard by lazy {
        val queueState = ViewModelProvider(this)[SessionClipboard.DesktopQueueState::class.java]
        SessionClipboard(this, queueState = queueState) {
            window.decorView.hasWindowFocus() || secondScreenPresentation?.window?.decorView?.hasWindowFocus() == true
        }
    }
    private val sessionTextInput by lazy {
        SessionTextInput(this) {
            window.decorView.hasWindowFocus() || secondScreenPresentation?.window?.decorView?.hasWindowFocus() == true
        }
    }
    private var watching = true
    @Volatile private var fexKernelRejectedInSession = false
    private var fexKernelLogPath: String? = null
    private var fexKernelLogOffset = 0L
    private var fexKernelLogTail = ""
    private lateinit var touchpad: TouchpadGestures
    private lateinit var directTouchHold: DirectTouchHold
    private lateinit var twoFingerGestures: com.droiddeck.launcher.input.TwoFingerGestures
    private lateinit var threeFingerTap: com.droiddeck.launcher.input.ThreeFingerTap
    private lateinit var touchscreenGestures: TouchscreenGestures
    private var gestureConfig = com.droiddeck.launcher.input.TouchGestureConfig()
    private var gestureGame by mutableStateOf<String?>(null)
    private var gestureSettingsOpen by mutableStateOf(false)
    private var steamImportAsk by mutableStateOf<com.droiddeck.launcher.session.SteamImportPrompt.Ask?>(null)
    private var steamImportAnswered: String? = null
    private var directHoldBehavior by mutableStateOf(com.droiddeck.launcher.input.TouchGestureConfig.MOUSE_BEHAVIOR_CLICK)
    private var relativeMouseMode by mutableIntStateOf(0)
    private val agentReadyListener: () -> Unit = {
        relativeMouse.restart()
        overlayPlanes.applied = null
        overlayPlanes.restart()
        gamescopeFrameLimit.applied = null
        gamescopeFrameLimit.restart()
    }
    private val appTextFocus get() = wowChat.request != null
    private val wowChat by lazy { com.droiddeck.launcher.ui.WowChat(this, ::sendWowChat, ::cancelWowChat, ::readGameField, ::returnGameField) }
    private var wowChatBottom: SecondScreenPresentation? = null
    private var wowChatOnTop by mutableStateOf(false)
    private var recognizedGesture by mutableStateOf<TouchscreenGestures.Gesture?>(null)
    private var gesturePointerX = 0f
    private var gesturePointerY = 0f
    private var gesturePointerReady = false
    private val gestureTouchStreamGate = GestureTouchStreamGate()
    private val clearRecognizedGesture = Runnable { recognizedGesture = null }
    private val gestureKeysDown = mutableSetOf<Int>()
    private lateinit var scrollTouch: ScrollTouchGestures
    private lateinit var padMouse: PadMouse
    @Volatile private var padMouseOn = false
    private var padMouseCheckedAt = 0L
    private var scrollTouchGesture = false
    private var scrollRestX = 0f
    private var scrollRestY = 0f
    private var touchMode by mutableStateOf(SessionPrefs.TOUCH_AUTO)
    private var cursorPos by mutableStateOf(androidx.compose.ui.geometry.Offset(-100f, -100f))
    private var cursorVisible by mutableStateOf(false)
    private var floodColor by mutableStateOf<Int?>(null)
    private val cursorHide = Runnable { cursorVisible = false }
    private var lastPadInputMs = 0L
    private val cursorBuf = IntArray(WaylandCompositor.CURSOR_BUF_INTS)
    private val cursorPosBuf = IntArray(2)
    private var cursorSerial = 0
    private var clientHidesCursor = false
    private var mouseOwnsCursor = false
    private var pointerLocked = false
    private var desktopGrabTapAt = 0L
    private var desktopGrabTaps = 0
    private var desktopMousePlaced = false
    private val pointerLockListener = WaylandCompositor.PointerLockListener { locked, _, _ ->
        uiHandler.post {
            if (pointerLocked == locked) return@post
            gesturePointerReady = false
            pointerLocked = locked
            Log.i(TAG, "pointer lock " + if (locked) "taken by a program" else "released")
            if (locked) desktopGrabTaps = 0
            if (programLocksPointer()) openEvdevMouse() else closeEvdevMouse()
            padMouseCheckedAt = 0L
            if (::padMouse.isInitialized) padMouseMode()
            if (locked && ::touchpad.isInitialized) {
                drawnRect()?.let { touchpad.place(it.centerX(), it.centerY()) }
                cursorVisible = false
            }
            if (!locked && mouseOwnsCursor) {
                uiHandler.removeCallbacks(cursorResync)
                uiHandler.post(cursorResync)
            }
            updatePointerCapture()
        }
    }
    private var cursorImage by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    private var cursorHotX by mutableStateOf(0)
    private var cursorHotY by mutableStateOf(0)
    private var cursorImageScale by mutableStateOf(1f)
    private var cursorResyncIdle = 0
    private val cursorResync = object : Runnable {
        override fun run() {
            if (syncClientCursor() && clientHidesCursor) {
                cursorVisible = false
                if (!mouseOwnsCursor) return
            }
            if (mouseOwnsCursor) {
                if (pointerLocked) return
                alignCursorToGuest()
                if (!clientHidesCursor) cursorVisible = true
                uiHandler.postDelayed(this, CURSOR_RESYNC_ACTIVE_MS)
                return
            }
            if (!cursorVisible || pointerLocked) return
            if (touchDrivesPointer()) {
                uiHandler.postDelayed(this, CURSOR_RESYNC_IDLE_MS)
                return
            }
            cursorResyncIdle = if (alignCursorToGuest()) 0 else cursorResyncIdle + 1
            // Keep checking cursor serial at a low cadence while visible so delayed client
            // autohide (e.g. fullscreen video players hiding the cursor after 3+ s) takes effect.
            val delay = if (cursorResyncIdle > CURSOR_RESYNC_IDLE_TICKS) CURSOR_RESYNC_IDLE_MS else CURSOR_RESYNC_ACTIVE_MS
            uiHandler.postDelayed(this, delay)
        }
    }

    private fun alignCursorToGuest(): Boolean {
        if (pointerLocked || !CompositorHost.isStarted) return false
        if (!WaylandCompositor.nativeCursorInputPos(cursorPosBuf)) return false
        if (outputView().width <= 0 || outputView().height <= 0) return false
        val x = cursorPosBuf[0] / InputSpace.WIDTH.toFloat() * outputView().width
        val y = cursorPosBuf[1] / InputSpace.HEIGHT.toFloat() * outputView().height
        if (kotlin.math.abs(x - cursorPos.x) < 0.75f && kotlin.math.abs(y - cursorPos.y) < 0.75f) return false
        cursorPos = androidx.compose.ui.geometry.Offset(x, y)
        return true
    }
    private val uiHandler = Handler(Looper.getMainLooper())
    private var backTapOpenedDrawer = false
    private val backTapsAtOnce: Boolean get() = SessionState.mode != SessionService.MODE_STEAM
    private val backTaps = com.droiddeck.launcher.input.BackTaps(
        windowMs = { backDoubleTapMs.toLong() },
        atOnce = { backTapsAtOnce },
        onTap = { performBackAction(double = it) },
        sameAction = { SessionState.mode != SessionService.MODE_STEAM },
    )
    private val backQamInput = com.droiddeck.launcher.input.BackQamInput(
        setPressed = { padBridge?.setBackQamPressed(it) },
        onTap = { performBackAction(double = it) },
        doubleTapMs = { backDoubleTapMs.toLong() },
        onCancel = { padBridge?.cancelBackQam() },
        holds = { backHold },
        atOnce = { backTapsAtOnce },
        sameAction = { SessionState.mode != SessionService.MODE_STEAM },
    )
    private val mouseBackInput = com.droiddeck.launcher.input.MouseBackInput(
        sendRight = { down -> heldButtons.set(32, PointerGestures.BTN_RIGHT, down) },
        mouseAttached = ::externalMouseAttached,
    )
    private var lastExternalMouse: InputDevice? = null
    private val capturedMenuHold = com.droiddeck.launcher.input.MouseMenuHold(
        schedule = { runnable, ms -> uiHandler.postDelayed(runnable, ms) },
        cancel = { uiHandler.removeCallbacks(it) },
        onMenu = { releasePads(); drawerOpen = true },
    )
    private val usbMenuHold = com.droiddeck.launcher.input.MouseMenuHold(
        schedule = { runnable, ms -> uiHandler.postDelayed(runnable, ms) },
        cancel = { uiHandler.removeCallbacks(it) },
        onMenu = { releasePads(); drawerOpen = true },
    )
    private val usbMouse = com.droiddeck.launcher.input.UsbMouse(this, object : com.droiddeck.launcher.input.UsbMouse.Listener {
        override fun onMove(dx: Int, dy: Int) {
            usbMenuHold.onMove(dx, dy)
            onRelativeMouse(dx.toFloat(), dy.toFloat())
        }
        override fun onButton(index: Int, down: Boolean) {
            if (down) lastUserPressMs = android.os.SystemClock.uptimeMillis()
            heldButtons.set(8, USB_MOUSE_BUTTONS[index], down)
            usbMenuHold.onButton(index, down)
        }
        override fun onWheel(steps: Int) = sendSceneWheel(-steps)
        override fun onChanged() = updatePointerCapture()
        override fun onLost() {
            usbMenuHold.reset()
            heldButtons.release(8)
            updatePointerCapture()
            requestRelativeMouse()
        }
    })
    private var pointerCaptureRefused = false
    private var pointerCaptureWanted: Boolean? = null
    // Android grants capture on the focused display, which the phone's own screen is; only sessions shown on
    // another display, like REDMAGIC's cast-mode virtual display, are refused, so only they ask for the USB mouse.
    private val usbMouseFallback = Runnable {
        if (window.decorView.hasPointerCapture() || window.decorView.display?.displayId == android.view.Display.DEFAULT_DISPLAY) return@Runnable
        pointerCaptureRefused = true
        if (usbMouse.grab()) Log.i(TAG, "pointer capture refused; reading the USB mouse directly")
    }
    private var drawerDirectionKey = KeyEvent.KEYCODE_UNKNOWN
    private var drawerDirectionDownTime = 0L
    private var drawerDirectionDeviceId = -1
    private var drawerDirectionRepeatCount = 0
    private val drawerFirstRepeatDelayMs = ViewConfiguration.getKeyRepeatTimeout().toLong()
    private val drawerSlowRepeatIntervalMs = maxOf(
        ViewConfiguration.getKeyRepeatDelay().toLong(), DRAWER_SLOW_REPEAT_FLOOR_MS,
    )
    private val drawerDirectionRepeat = object : Runnable {
        override fun run() {
            if (drawerDirectionKey == KeyEvent.KEYCODE_UNKNOWN) return
            if (auraMenuPresentation != null && InputDevice.getDevice(drawerDirectionDeviceId) == null) {
                releaseDrawerDirection()
                return
            }

            val now = SystemClock.uptimeMillis()
            val heldMs = now - drawerDirectionDownTime
            val progress = ((heldMs - drawerFirstRepeatDelayMs).toFloat() / DRAWER_REPEAT_ACCELERATION_MS)
                .coerceIn(0f, 1f)
            val intervalMs = (
                drawerSlowRepeatIntervalMs +
                    (DRAWER_FAST_REPEAT_INTERVAL_MS - drawerSlowRepeatIntervalMs) * progress
                ).toLong()

            dispatchDrawerKey(KeyEvent.ACTION_DOWN, ++drawerDirectionRepeatCount, now)
            uiHandler.postDelayed(this, intervalMs)
        }
    }
    private val resumeKeysDown = mutableSetOf<Pair<Int, Int>>()
    private val drawerShortcutKeysDown = mutableSetOf<Pair<Int, Int>>()

    private var drawerOpenState by mutableStateOf(false)
    private var auraMenuPresentation by mutableStateOf<AuraXrMenuPresentation?>(null)
    private var auraMenuSessionId: String? = null
    private var typingReturnMode: SecondScreenMode? = null
    private var drawerDocked by mutableStateOf(false)
    /** The menu is open as a floating panel in the immersive Quest view instead of over this window. */
    private var drawerXr by mutableStateOf(false)
    private var drawerPinned by mutableStateOf(false)
    private var drawerLayerOpen = false
    private var keepDrawerPageOnOpen = false
    private var drawerBackRequests by mutableIntStateOf(0)
    private fun openDrawer(page: SessionDrawerPage) {
        drawerPage = page
        keepDrawerPageOnOpen = true
        try {
            drawerOpen = true
        } finally {
            keepDrawerPageOnOpen = false
        }
    }
    private var drawerOpen: Boolean
        get() = drawerOpenState
        set(value) {
            if (value == drawerOpenState) {
                if (!value && drawerPinned) {
                    drawerPinned = false
                    if (drawerDocked) closeDockedMenu()
                    reclaimFocusAfterMenu()
                }
                return
            }
            val wasPinned = drawerPinned
            drawerLayerOpen = false
            drawerPinned = false
            if (value) {
                if (!keepDrawerPageOnOpen && !wasPinned) {
                    drawerPage = com.droiddeck.launcher.ui.defaultDrawerPage(achievementsInFront != null)
                }
                // Reopened before a pending reclaim ran: it waits for this close instead.
                uiHandler.removeCallbacks(focusReclaim)
                directController = com.droiddeck.launcher.session.DirectControllerSwitch.state(this)
                releaseHeldKeys()
                drawerXr = com.droiddeck.launcher.session.xr.XrPanels.showMenu()
                drawerDocked = !drawerXr && dockDrawer() && openDockedMenu()
            }
            drawerOpenState = value
            if (!value && drawerXr) {
                drawerXr = false
                com.droiddeck.launcher.session.xr.XrPanels.hideMenu()
            }
            if (!value && drawerDocked) closeDockedMenu()
            if (!value) reclaimFocusAfterMenu()
        }

    /** The menu or a panel on the other display was touched, which moves system focus to that display. */
    private var menuTouchedElsewhere = false
    private var dockedMenuClosedAt = 0L
    /** The last touch on this activity's window on the other display (the docked menu or a panel). */
    private var otherDisplayTouchedAt = 0L
    private var menuAppLaunchedAt = 0L

    /**
     * Focus left this window. A touch on the menu or a panel on the other display takes it there: while they are up,
     * that is answered when they close. The touch on a close button is reported only after they have gone, so a loss
     * right after a close that a touch there caused is answered at once.
     */
    private fun focusLeftForOtherDisplay() {
        val now = SystemClock.uptimeMillis()
        if (now - otherDisplayTouchedAt >= FOCUS_RECLAIM_WINDOW_MS || now - menuAppLaunchedAt < FOCUS_RECLAIM_WINDOW_MS) return
        if (menuShownOnBottom()) menuTouchedElsewhere = true
        else if (secondScreenPresentation?.isShowing == true) pageTouched()
        else if (now - dockedMenuClosedAt < FOCUS_RECLAIM_WINDOW_MS) {
            menuTouchedElsewhere = true
            reclaimFocusAfterMenu()
        }
    }

    /**
     * A page on the other display (a companion, the stats) stays up for the whole game, so its touches are answered
     * right away instead of when it closes: until then the session would sit at adj 50, which lmkd's critical level
     * kills, and run at about half its frame rate.
     */
    private fun pageTouched() {
        if (menuShownOnBottom() || secondScreenPresentation?.isShowing != true) return
        menuTouchedElsewhere = true
        reclaimFocusAfterMenu()
    }

    /**
     * Touching the menu on the other display gives that display system focus, and when the menu closes the activity
     * left on top there (the device's own launcher on the Thor) keeps it. The session then drops out of Android's
     * top-app group and the game runs at about half its frame rate at the same clocks. So once the menu closes, focus
     * comes back here when the menu's own touch moved it. An app the user opened over there is answered by
     * [otherAppTookFocus] instead.
     */
    private fun reclaimFocusAfterMenu() {
        if (!menuTouchedElsewhere) return
        // A short wait lets the focus change from the same touch land before it is checked.
        uiHandler.removeCallbacks(focusReclaim)
        uiHandler.postDelayed(focusReclaim, FOCUS_RECLAIM_DELAY_MS)
    }

    private val focusReclaim = Runnable {
        menuTouchedElsewhere = false
        if (topResumed || !resumed || !started || isFinishing || drawerOpenState || pipUi ||
            com.droiddeck.launcher.ui.SessionTyping.focused || android.os.Build.VERSION.SDK_INT < 29) return@Runnable
        // The terminal on the other display is typed into there, so it keeps the focus the menu's touch gave it.
        if (secondScreenMode == SecondScreenMode.TERMINAL && secondScreenPresentation?.isShowing == true) return@Runnable
        // A text field on a page there is being typed into.
        if (secondScreenPresentation?.let { it.isShowing && it.currentFocus?.onCheckIsTextEditor() == true } == true) return@Runnable
        // Only the focus the touch gave the page; another app that took it since is otherAppTookFocus's.
        if (secondScreenPresentation?.let { it.isShowing && it.window?.decorView?.hasWindowFocus() != true } == true) {
            Log.i(TAG, "the focus went elsewhere than the touched page; leaving it")
            return@Runnable
        }
        Log.i(TAG, "focus left for the other display; taking it back")
        com.droiddeck.launcher.ui.DualScreenPanel.moveTaskToFront(this, taskId)
    }

    private var otherAppReclaimedAt = 0L
    private var otherAppBackedOff = false

    /**
     * An app on the other display (Cocoon, a browser) took the focus with a touch there. Until the session has it back
     * it sits at adj 50, which the Thor's lmkd kills on any critical event, and runs at about half its frame rate.
     * So it takes the focus back after a few seconds; touches on that app keep working, as each one moves the focus
     * there again. A touch within [OTHER_APP_BACKOFF_MS] of taking it back means the app is in use (a keyboard
     * open there closes when the focus leaves), so then it keeps the focus until the session is next in front.
     */
    private fun otherAppTookFocus() {
        uiHandler.removeCallbacks(otherAppReclaim)
        // In split screen the focus can go to the app beside the session on its own display.
        if (!resumed || pipUi || menuTouchedElsewhere || drawerOpenState || !SessionState.running || isInMultiWindowMode ||
            secondScreenPresentation?.isShowing == true ||
            com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) == null) return
        val now = SystemClock.uptimeMillis()
        if (now - otherDisplayTouchedAt < FOCUS_RECLAIM_WINDOW_MS) return
        if (now - otherAppReclaimedAt < OTHER_APP_BACKOFF_MS) {
            Log.i(TAG, "the app on the other display was touched again; leaving it the focus")
            otherAppBackedOff = true
            return
        }
        uiHandler.postDelayed(otherAppReclaim, OTHER_APP_RECLAIM_MS)
    }

    private val otherAppReclaim = Runnable {
        if (topResumed || !resumed || !started || isFinishing || drawerOpenState || pipUi || isInPictureInPictureMode ||
            isInMultiWindowMode || !SessionState.running || com.droiddeck.launcher.ui.SessionTyping.focused ||
            android.os.Build.VERSION.SDK_INT < 29) return@Runnable
        // A page opened there since (the terminal) answers its own focus, typing included.
        if (secondScreenPresentation?.isShowing == true) return@Runnable
        Log.i(TAG, "an app on the other display has held the focus for ${OTHER_APP_RECLAIM_MS / 1000} s; taking it back")
        otherAppReclaimedAt = SystemClock.uptimeMillis()
        com.droiddeck.launcher.ui.DualScreenPanel.moveTaskToFront(this, taskId)
    }

    /** The menu closed to open an app, or the session is leaving: nothing is taken back. */
    private fun cancelFocusReclaim() {
        uiHandler.removeCallbacks(focusReclaim)
        uiHandler.removeCallbacks(otherAppReclaim)
        menuTouchedElsewhere = false
        dockedMenuClosedAt = 0L
    }

    private val agentDrawerHost = object : com.droiddeck.launcher.agent.AgentDrawer.Host {
        override fun drawer(open: Boolean?, page: String?): org.json.JSONObject {
            val offered = com.droiddeck.launcher.ui.offeredDrawerPages(achievementsInFront != null)
            val targetPage = page?.let { com.droiddeck.launcher.agent.AgentDrawer.pageNamed(it, offered) }
            when (open) {
                true -> if (!drawerOpen) {
                    releasePads()
                    if (targetPage != null) openDrawer(targetPage) else drawerOpen = true
                } else if (targetPage != null) {
                    drawerPage = targetPage
                }
                false -> drawerOpen = false
                null -> if (targetPage != null) drawerPage = targetPage
            }
            return org.json.JSONObject().put("open", drawerOpen).put("docked", drawerDocked)
                .put("page", drawerPage.name.lowercase())
                .put("pages", org.json.JSONArray(offered.map { it.name.lowercase() }))
        }
    }
    private val dockedMenuIdle: Boolean get() = com.droiddeck.launcher.input.DualScreen.menuIdleOnBottom(drawerOpen, drawerDocked, drawerPinned, dockedMenuController)
    private val dockedTouchOnly: Boolean get() = drawerOpen && drawerDocked && !dockedMenuController
    private val menuOwnsController: Boolean get() = com.droiddeck.launcher.input.DualScreen.menuOwnsController(drawerOpen, drawerDocked, dockedMenuController)
    private var quitFrom by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    private var quitFlooded = false
    private var leaving by mutableStateOf(false)
    private var closeAtOnce = false
    private var drawerComponents by mutableStateOf<ComponentsManager.Snapshot?>(null)
    private var drawerDefaultProton by mutableStateOf<String?>(null)
    private val drawerComponentMenu by lazy { ComponentsMenu(this, uiHandler) }
    private var drawerGameProfileId by mutableStateOf<Long?>(null)
    private var drawerGameProfileSelectionMade = false
    private var fpsLimit by mutableStateOf(SessionState.fpsLimit)
    private fun fpsLimitKey(): String? = if (SessionState.running) SessionPrefs.fpsLimitKey(SessionState.mode, SessionState.gameId)
        else SessionPrefs.fpsLimitKey(intent.getStringExtra(SessionService.EXTRA_MODE), intent.getStringExtra(SessionService.EXTRA_GAME_ID))
    private var blackFrameInsertion by mutableStateOf(false)
    private var hdrWanted by mutableStateOf(false)
    private var hdrAvailable by mutableStateOf(false)

    private fun noSteamSession(): Boolean = SessionState.noSteam
    private val drawerGameInventory = GameProfileInventoryCache<Library.SteamGame>()
    @Volatile private var drawerGameInventoryRevision = 0L
    private var drawerGameFexPresetSaving by mutableStateOf(false)
    private var drawerGameNoSteamSaving by mutableStateOf(false)
    private var drawerGameLocaleSaving by mutableStateOf(localeSaveInFlight)
    private val drawerGameProfileFollowState = GameProfileFollowState()
    private data class DrawerGameProfileRefresh(
        val followsSteam: Boolean,
        val requestedAppId: Long?,
        val inventoryRevision: Long,
    )
    private data class DrawerGameProfileResult(
        val profiles: List<Pair<Long, String>>,
        val selectedAppId: Long?,
        val profile: SelectedGameProfile?,
        val error: Exception? = null,
    )
    private var drawerGameProfileRefresh by mutableStateOf(GameProfileRefreshState<DrawerGameProfileResult>())
    private val drawerGameProfileRefreshes = LatestRequestCoordinator<DrawerGameProfileRefresh>()
    private var drawerPage by mutableStateOf(com.droiddeck.launcher.ui.defaultDrawerPage())
    private var drawerControllerActive by mutableStateOf(false)
    private var backHold by mutableStateOf(true)
    private var dockedMenuController by mutableStateOf(false)
    private var sessionFullscreenMode by mutableStateOf(FullscreenMode.ALWAYS)
    private var sessionOrientation by mutableStateOf(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
    private var dualScreenSessionMode by mutableStateOf(com.droiddeck.launcher.input.DualScreen.MODE_AUTO)
    private var backActionsInverted by mutableStateOf(false)
    private var backDoubleTapMs by mutableStateOf(500)
    private var lowLatency by mutableStateOf(SessionPrefs.LOW_LATENCY_DEFAULT)
    private var evdevMouseOn by mutableStateOf(false)
    private var directCursorOn by mutableStateOf(false)
    private var mouseWriter: com.droiddeck.launcher.input.FakeInputWriter? = null
    private var evdevMouseActive = false
    private var lastMouseX = Float.NaN
    private var lastMouseY = Float.NaN
    private var padType by mutableStateOf(SessionPrefs.CONTROLLER_DECK)
    private var pcKeyboardOpen by mutableStateOf(false)
    private var pcKeyboardForField = false
    private var fieldKeyboardOnPrimary = false
    private var pendingFieldKeyboard = false
    private var fieldKeyboardImeShown = false
    private var achievementsInFront by mutableStateOf<AchievementsInFront?>(null)
    private var achievementsOpen by mutableStateOf(false)
    private var hudOn by mutableStateOf(true)
    private var gpuClockPin by mutableStateOf(false)
    private var hudConfig by mutableStateOf<Map<String, String>>(emptyMap())
    private var upscaler by mutableStateOf(0)
    private var upscaleSharpness by mutableStateOf(75)
    private var upscaleFrameGenOrder by mutableStateOf(SessionPrefs.UPSCALE_ORDER_AUTO)
    private var effects by mutableStateOf(ScreenEffects.OFF)
    private var observedScreenEffectsProfileId by mutableStateOf<String?>(null)
    private var screenEffectsTarget by mutableStateOf(SCREEN_EFFECTS_TARGET_AUTO)
    private var screenEffectsProfileRevision by mutableIntStateOf(0)
    private var gameDeadZone by mutableStateOf<Int?>(null)
    private var cardboard by mutableStateOf(Cardboard.OFF)
    private var headTracker: HeadTracker? = null
    private var steamVrStatus by mutableStateOf<SteamVr.Status?>(null)
    private var steamVrPercent by mutableStateOf<Int?>(null)
    private var steamVrSwitchedPicture by mutableStateOf(false)
    private var steamVrSeenRunning = false
    private val steamVrRecovery by lazy { com.droiddeck.launcher.gpu.SteamVrRecovery(this) {
        resumed && !ended && SessionState.running && !isInPictureInPictureMode
    } }
    private var activeCardboard = Cardboard.OFF
    private var glasses by mutableStateOf(Glasses.state.value)
    private var glassesSettings by mutableStateOf(Glasses.settings.value)
    private var glassesScreen: GlassesScreen? = null
    private var glassesOutputActive by mutableStateOf(false)
    private var bottomGame: com.droiddeck.launcher.ui.BottomGameScreen? = null
    private var bottomOutputActive by mutableStateOf(false)
    private var phoneOffRequested by mutableStateOf(false)
    private var phoneOff by mutableStateOf(false)
    private var phonePeeking = false
    private val phonePeekEnd = Runnable {
        phonePeeking = false
        updatePhoneScreen()
    }
    private val topDesktopKeys = mutableSetOf<Pair<Int, Int>>()
    private var bottomRecoveries = 0
    private var gameOnBottom by mutableStateOf(SessionState.gameOnBottom)
    private var bottomSwapAvailable by mutableStateOf(false)
    private var selectedDisplayLabel: String? = null
    private var pausedFrame by mutableStateOf<com.droiddeck.launcher.ui.PausedFrame?>(null)
    private var pausedFrameWanted = false
    private var pauseAnimated by mutableStateOf(false)
    private var freezeAtSaveCount by mutableStateOf<Int?>(null)
    private val freezing get() = freezeAtSaveCount == SessionState.snapshotSaves
    private var leavingFrozen by mutableStateOf(false)
    private var thawing by mutableStateOf(false)
    private var thawImage by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    private var trackingRecovery by mutableStateOf<TrackingRecovery?>(null)
    private var glasses3dForVr = false
    private var ended = false
    private var glassesPresent = false
    private var steamVrAutoTried = false
    private var steamVrInstallTried = false
    private var questInstallingFor: Long? = null
    @Volatile private var steamVrRequestGeneration = 0L
    private var headTracking by mutableStateOf(false)
    private var glassesSlot by mutableStateOf(0)
    private var glassesKey: List<Any?> = emptyList()
    private val glassesScope = kotlinx.coroutines.MainScope()
    private val hasRotationSensor by lazy {
        (getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager).let {
            it.getDefaultSensor(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: it.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR)
        } != null
    }
    private val cardboardPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SessionPrefs.CARDBOARD_KEY) uiHandler.post { applyCardboard(SessionPrefs.cardboard(this)) }
    }
    private val screenEffectsProfilePrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SessionPrefs.SCREEN_EFFECTS_ACTIVE_PROFILE_KEY) uiHandler.post {
            syncActiveScreenEffectsProfile()
        }
    }
    private val hdrPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SessionPrefs.hdrKey(hdrPrefMode())) uiHandler.post { hdrWanted = SessionPrefs.hdr(this, hdrPrefMode()) }
    }
    // On a second screen the launcher can change these while this activity stays resumed.
    private val suspendPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (SessionPrefs.isSuspendKey(key)) uiHandler.post {
            suspendPolicy = SessionPrefs.suspendPolicy(this, SessionState.mode)
            steamDownloadsInBackground = SessionPrefs.steamDownloadsInBackground(this)
        }
    }
    private val shortcutPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == PhysicalShortcuts.KEY) {
            physicalShortcuts.bindings = PhysicalShortcuts.read(this)
        }
    }
    private var textureAnisotropy by mutableStateOf(0)
    private var textureLodBias by mutableStateOf(TextureFiltering.LOD_BIAS_OFF)
    private var drawerTextureAnisotropy by mutableStateOf<Int?>(null)
    private var drawerTextureLodBias by mutableStateOf<String?>(null)
    private var lossless by mutableStateOf(Lossless.State.NONE)
    private var pendingXrStartNs = 0L
    private val xrHandPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val requestedAtNs = pendingXrStartNs
        pendingXrStartNs = 0L
        if (requestedAtNs > 0 && auraMenuPresentation == null && com.droiddeck.launcher.xr.AndroidXrEntry.readiness(this).canProbe)
            launchAndroidXr(requestedAtNs)
    }

    private fun xrAgentReady() = SteamVr.xrAgentReady(this)

    private fun launchAndroidXr(requestedAtNs: Long) {
        if (!xrAgentReady()) return
        ++steamVrRequestGeneration
        auraMenuSessionId = SessionState.sessionId
        auraMenuHost = java.lang.ref.WeakReference(this)
        startActivity(AndroidXrActivity.launchIntent(this).putExtra(SteamVr.XR_REQUEST_NS, requestedAtNs))
    }
    private var frameGen by mutableStateOf(FrameGen.Mode.OFF)
    private var liveFrameGen by mutableStateOf<FrameGen.Profile?>(null)
    private var frameGenActiveGameId by mutableStateOf<Long?>(null)
    private var frameGenActiveGameName by mutableStateOf<String?>(null)
    private var frameGenHasGameOverride by mutableStateOf(false)
    private var frameGenPip = false
    private val frameGenRequests = java.util.concurrent.atomic.AtomicInteger()
    private val frameGenActivityGeneration = synchronized(frameGenGlobalLock) {
        frameGenGlobalGeneration.incrementAndGet()
    }
    @Volatile private var frameGenActivityActive = true
    private val frameGenForcePending = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var lsfgAwaitsInstall = false
    private val losslessCheck = java.util.concurrent.atomic.AtomicBoolean()
    private var losslessTicks = 0
    @Volatile private var frameGenInventoryIds: Set<Long>? = null
    @Volatile private var frameGenInventoryRevision = -1L
    private val frameGenInventoryLock = Any()
    @Volatile private var frameGenInventoryLastAttemptAt = 0L
    private val frameGenInventoryRetryScheduled = java.util.concurrent.atomic.AtomicBoolean()
    private val frameGenInventoryRefreshScheduled = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var frameGenInventoryRefreshDue = false
    @Volatile private var frameGenInventoryMissedAppId = 0L

    @Volatile private var appliedFrameGen: FrameGen.Profile? = null
    private val appliedFrameGenMode get() = appliedFrameGen?.mode
    @Volatile private var appliedFrameGenHz: Float? = null
    private var fexPreset by mutableStateOf("")
    private var suspendPolicy by mutableStateOf(SessionPrefs.SUSPEND_MANUAL)
    private var steamDownloadsInBackground by mutableStateOf(false)
    private var diskSpill by mutableStateOf(false)
    private var oscMode by mutableStateOf(SessionPrefs.OSC_AUTO)
    private var oscRearButtons by mutableStateOf(false)
    private var oscTrackpads by mutableStateOf(false)
    private var onScreenButtonsVisible by mutableStateOf(false)
    private var secondScreenMode by mutableStateOf(SessionState.secondScreenMode)
    private var secondScreenDisplays by mutableStateOf<List<SecondScreenDisplay>>(emptyList())
    private var selectedSecondScreenDisplay by mutableStateOf(SessionState.secondScreenDisplay)
    private var started = false
    private var dualControlsProvisional: Boolean
        get() = SessionState.secondScreenProvisional
        set(value) { SessionState.secondScreenProvisional = value }
    private var sessionActivityDisplayId = Display.DEFAULT_DISPLAY
    private lateinit var displayManager: DisplayManager
    private var secondScreenPresentation: SecondScreenPresentation? = null
    private val inputWindowDisplays = mutableListOf<Int>()
    private val bottomScreenListener: () -> Unit = {
        if (secondScreenPresentation?.display?.displayId?.let(com.droiddeck.launcher.input.DualScreen::taken) == true) closeSecondScreen(reset = false)
        updateBottomGame()
        refreshSecondScreenDisplays()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            notifyActivityDisplayStateChanged(displayId)
            refreshSecondScreenDisplays()
            updateBottomGame()
            updateOnScreenControls()
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (refreshActivityDisplayId() && started) {
                SessionService.setActivityDisplay(this@SessionActivity, sessionActivityDisplayId)
            }
            updateBottomGame()
            refreshSecondScreenDisplays()
            updateOnScreenControls()
        }
        override fun onDisplayChanged(displayId: Int) {
            notifyActivityDisplayStateChanged(displayId)
            followPanelRefresh(displayId)
            updateBottomGame()
            refreshSecondScreenDisplays()
            updateOnScreenControls()
        }
    }

    @Suppress("DEPRECATION")
    private fun currentActivityDisplayId(): Int = windowManager.defaultDisplay.displayId

    private fun refreshActivityDisplayId(): Boolean {
        val current = if (Build.VERSION.SDK_INT >= 30) display?.displayId ?: currentActivityDisplayId()
            else currentActivityDisplayId()
        val changed = sessionActivityDisplayId != current
        sessionActivityDisplayId = current
        SessionState.activityDisplayId = current
        return changed
    }

    private fun notifyActivityDisplayStateChanged(changedDisplayId: Int) {
        val changed = refreshActivityDisplayId()
        if (started && (changed || changedDisplayId == sessionActivityDisplayId)) {
            SessionService.setActivityDisplay(this, sessionActivityDisplayId)
        }
    }

    private val refreshSettingObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            uiHandler.removeCallbacks(panelHeldRetry)
            panelHold.reset()
            applyOutputPacing()
        }
    }

    private fun followPanelRefresh(displayId: Int) {
        if (!CompositorHost.isStarted) return
        val output = bottomGame?.takeIf { bottomOutputActive }?.display ?: glassesScreen?.display
            ?: (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
        if (output.displayId != displayId) return
        applyOutputPacing()
    }
    private var isHomeApp by mutableStateOf(false)
    private var androidApps by mutableStateOf<List<HomeApp.LaunchableApp>>(emptyList())
    private var padConnected by mutableStateOf(false)

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            logInputDevice("connected", deviceId)
            if (!penSeen && InputDevice.getDevice(deviceId)?.let { PenStream.isPenDevice(it.sources) } == true) notePenSeen()
            joyConVr?.refresh()
            if (InputDevice.getDevice(deviceId)?.let(PadBridge::isFromController) != false) padBridge?.controllerAdded()
            refreshControls()
            updatePointerCapture()
            requestRelativeMouse()
            updateHandCamera()
            refreshSecondScreenDisplays()
        }
        override fun onInputDeviceRemoved(deviceId: Int) {
            if (deviceId == drawerDirectionDeviceId) releaseDrawerDirection()
            physicalShortcuts.onDeviceRemoved(deviceId)
            penStream.deviceRemoved(deviceId)
            palmGate.deviceRemoved(deviceId, SystemClock.uptimeMillis())
            Log.i(TAG, "input device $deviceId disconnected")
            dropMouseCursor()
            backQamInput.onDeviceRemoved(deviceId)
            mouseBackInput.onDeviceRemoved(deviceId)
            joyConVr?.refresh()
            physicalInputBindings?.disconnected(deviceId)
            padBridge?.onDeviceRemoved(deviceId)
            if (::padMouse.isInitialized) padMouse.reset()
            refreshControls()
            updatePointerCapture()
            requestRelativeMouse()
            updateHandCamera()
            refreshSecondScreenDisplays()
        }
        override fun onInputDeviceChanged(deviceId: Int) {
            joyConVr?.refresh()
            refreshControls()
            updatePointerCapture()
            requestRelativeMouse()
            refreshSecondScreenDisplays()
        }
    }

    private var runtimeRemovalBlocked = false

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(SteamVr.XR_REQUEST_NS, pendingXrStartNs)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        pendingXrStartNs = savedInstanceState?.getLong(SteamVr.XR_REQUEST_NS) ?: 0L
        setTheme(R.style.SessionTheme)
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) SessionState.inputForAllGames = false
        com.droiddeck.launcher.session.xr.XrPanels.setMenuHost(this)
        AgentGuest.readyListener = agentReadyListener
        com.droiddeck.launcher.agent.AgentAttachments.gameFrame = gameFrame
        // A thaw shows its ice from the first frame: the surface the rest waits for comes a few frames later, and
        // until then the plain loading screen would flash between the launcher's card and the thaw.
        if (!SessionState.running && intent.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false)) {
            com.droiddeck.launcher.ui.FrozenHandoff.thawImageFor(intent.getStringExtra(SessionService.EXTRA_SNAPSHOT_SLOT))?.let { thawImage = it }
            thawing = true
        }
        if (com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.isRemoving() ||
            com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.isMaintaining()) {
            runtimeRemovalBlocked = true
            android.widget.Toast.makeText(this, R.string.session_wait_removal, android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (savedInstanceState == null && SessionState.installing != null && !SessionState.running) {
            runtimeRemovalBlocked = true
            android.widget.Toast.makeText(this, R.string.main_wait_desktop_install, android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (!SessionState.running && com.droiddeck.launcher.stores.steam.SteamStore.blocksSession(intent)) {
            runtimeRemovalBlocked = true
            android.widget.Toast.makeText(this, R.string.steam_store_session_wait, android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (savedInstanceState == null && !SessionState.running && !com.droiddeck.launcher.stores.steam.SteamStore.downloading()) {
            // The Steam client signs in itself; the store's own sign-in must not overlap it.
            Thread({ com.droiddeck.launcher.stores.steam.SteamEngine.forget() }, "steam-store-signout").start()
        }
        if (!SessionState.running && SessionState.phase in setOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
            val mode = intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM
            SessionState.programArgs = intent.getStringArrayExtra(SessionService.EXTRA_PROGRAM_ARGS)?.toList().orEmpty()
            SessionEvents.begin(this, mode, SessionPaths.label(mode, intent.getStringExtra(SessionService.EXTRA_PROGRAM)))
            SessionState.secondScreenAutoOpened = false
            SessionState.bottomMenu = false
            SessionState.secondScreenProvisional = false
            SessionState.secondScreenAutomatic = false
            SessionState.gameOnBottom = SessionPrefs.dualScreenSessionMode(this) == com.droiddeck.launcher.input.DualScreen.MODE_SWAPPED
            gameOnBottom = SessionState.gameOnBottom
        }
        if (!SessionState.running && SessionState.phase in setOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
            SessionState.program = intent.getStringExtra(SessionService.EXTRA_PROGRAM)
            SessionState.programArgs = intent.getStringArrayExtra(SessionService.EXTRA_PROGRAM_ARGS)?.toList().orEmpty()
            SessionState.steamUi = intent.getStringExtra(SessionService.EXTRA_STEAM_UI)
            SessionState.steamUrl = intent.getStringExtra(SessionService.EXTRA_STEAM_URL)
            SessionState.steamVr = intent.getBooleanExtra(EXTRA_STEAMVR, false)
        } else if (intent.getBooleanExtra(EXTRA_STEAMVR, false) && SessionState.mode == SessionService.MODE_STEAM) {
            SessionState.steamVr = true
        }
        if (SessionState.steamVr) Glasses.prepareSteamVrStart()
        if (intent.action == SessionService.ACTION_AGENT_START) {
            SessionEvents.record("agent.start_requested", mapOf("mode" to SessionState.mode))
        }
        com.droiddeck.launcher.gpu.SteamVrHealth.begin(this, SessionState.sessionId)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!SessionState.running) {
            SessionState.fpsLimit = SessionPrefs.savedFpsLimit(this, fpsLimitKey())
        }
        fpsLimit = SessionState.fpsLimit
        com.droiddeck.launcher.power.PowerManager.setTargetListener(fpsTargetListener)
        phoneOffRequested = SessionPrefs.monitorPhoneOff(this)
        applyOutputPacing()
        if (!SessionState.running) {
            SessionState.followScales = SessionPrefs.followScales(this, displayMode(),
                SessionDisplay.panelSize(this), nativeSteamDefault = steamSession())
        }
        applyFollowChoice()
        applyFollowOrientation(resources.configuration)
        sessionFullscreenMode = SessionPrefs.sessionFullscreenMode(this)
        applySessionFullscreen()
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        refreshActivityDisplayId()
        refreshSecondScreenDisplays()

        if (!LinuxRuntime.isInstalled(this)) Log.i(TAG, "the Linux runtime is not installed; the loading screen installs it")

        val root = object : FrameLayout(this) {
            override fun dispatchCapturedPointerEvent(event: MotionEvent): Boolean =
                onCapturedPointer(event) || super.dispatchCapturedPointerEvent(event)
            override fun dispatchPointerCaptureChanged(hasCapture: Boolean) {
                super.dispatchPointerCaptureChanged(hasCapture)
                capturedTouchpad.cancel()
                touchpadButtonOnPad = false
                padBridge?.cancelTouchpadButtons()
                capturedMenuHold.reset()
                heldButtons.release(64)
                Log.i(TAG, "pointer capture " + if (hasCapture) "on" else "off")
                if (hasCapture) {
                    pointerCaptureRefused = false
                    if (usbMouse.active) updatePointerCapture()
                } else {
                    releaseHeldInputOnCaptureLoss()
                    uiHandler.postDelayed(::updatePointerCapture, 250)
                }
            }
            override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): android.view.PointerIcon? =
                if (platformPointerShown == false && PenStream.isPen(event, pointerIndex)) pointerIcon
                else super.onResolvePointerIcon(event, pointerIndex)
        }.apply { defaultFocusHighlightEnabled = false }
        sessionRoot = root
        window.decorView.defaultFocusHighlightEnabled = false
        window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            applyNotchInset(insets)
            @Suppress("DEPRECATION")
            val fitted = (view.systemUiVisibility and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN) == 0
            if (Build.VERSION.SDK_INT >= 30) windowKeyboard = if (fitted) insets.getInsets(android.view.WindowInsets.Type.ime()).bottom else 0
            view.onApplyWindowInsets(insets)
        }
        surfaceView = SurfaceView(this).apply { defaultFocusHighlightEnabled = false }
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView)
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) uiHandler.post { applyUnfoldedControls() }
        }

        val bridge = PadBridge(File(LinuxRuntime.sessionRoot(this), "dev/input"))
        bridge.setStickDeadZone(ControllerPrefs.deadZone(this))
        bridge.setBuiltinPad(SessionState.mode != SessionService.MODE_STEAM || SessionPrefs.builtinPad(this))
        padBridge = bridge
        inputRouter = InputRouter(inputOutput).also { bridge.setInputRouter(it); DeckControls.setRouter(it); physicalInputBindings = com.droiddeck.launcher.input.PhysicalInputBindings(it) }
        if (RedMagicAirTriggers.supported(this)) {
            airTriggerInput = AirTriggerInput(bridge, ::holdOnScreen, ::airTriggerTouched)
            RedMagicAirTriggers.restore(this)
        }
        refreshInputProfile()
        bridge.setOnChordInput(backQamInput::onChordInput)
        SessionState.padBridge = bridge
        if (Build.VERSION.SDK_INT >= 31 &&
            com.droiddeck.launcher.xr.XrPlatform.current(this) != com.droiddeck.xr.XrPlatform.ANDROID_XR) {
            val vr = com.droiddeck.launcher.input.JoyConVr(this, File(filesDir, ".wayland-rt/${com.droiddeck.launcher.input.JoyConVr.FILE}")) { taken, released ->
                if (joyConVr == null) return@JoyConVr
                taken.forEach(bridge::onDeviceRemoved)
                if (released.isNotEmpty()) bridge.syncConnectedControllers()
                updateHandCamera()
            }
            bridge.setExcluded(vr::owns)
            joyConVr = vr
        }
        SteamControllerBle.listener = steamControllerListener
        steamController = SteamControllerBle(this, inputRouter).also { it.start() }
        padMotion = com.droiddeck.launcher.input.PadMotion(this, ::displayRotation)
        SessionState.deckPadListener = deckPadListener
        openDeckRing("activity created")
        bridge.setOnPlayerInput(::onPadInput)
        onScreenControls = OnScreenControls(this, bridge).also { controls ->
            controls.alpha = onScreenOpacityAlpha()
            controls.updateLayout(primaryInputLayout)
            controls.onTouchMiss = miss@{ event ->
                if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.ON_SCREEN_CONTROLS, event)) return@miss
                event.offsetLocation(controls.left - surfaceView.left.toFloat(), controls.top - surfaceView.top.toFloat())
                handleTouch(event)
            }
            root.addView(controls)
        }
        keyboard = KeyboardHost(this, sendKeyEvent = ::dispatchImeKeyEvent, sendText = ::sendImeText).also { host ->
            host.onImeChanged = ::onPrimaryImeChanged
            root.addView(host)
        }
        desktopKeyboardButton = com.droiddeck.launcher.input.DesktopKeyboardButton(this) { openDesktopKeyboardFromButton() }
            .also { root.addView(it) }
        touchpad = TouchpadGestures(PointerGestures.slop(this), pointerListener)
        // Steam's keyboard has its own long press (accents, repeating Backspace) and types nothing on a right click.
        directTouchHold = DirectTouchHold(PointerGestures.slop(this), pointerListener, directTouchSink, ::keyboardCoversPad)
        touchSlop = PointerGestures.slop(this)
        threeFingerTap = com.droiddeck.launcher.input.ThreeFingerTap(PointerGestures.slop(this) * 2)
        twoFingerGestures = com.droiddeck.launcher.input.TwoFingerGestures(PointerGestures.slop(this) * 2,
            object : com.droiddeck.launcher.input.TwoFingerGestures.Listener {
                override fun cancelTouch() {
                    WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                    directTouchHold.cancel()
                    scrollRestX = 0f
                    scrollRestY = 0f
                }
                override fun replay(event: MotionEvent) {
                    drawnRect()?.let { forwardTouch(event, it) }
                }
                override fun rightClick(x: Float, y: Float) {
                    if (!screenTapsClick) return
                    pointerListener.onLongPress()
                    pointerListener.onButton(PointerGestures.BTN_RIGHT, true, x, y)
                    surfaceView.postDelayed({ pointerListener.onButton(PointerGestures.BTN_RIGHT, false, x, y) }, 50L)
                }
                override fun scrollStart(x: Float, y: Float) = scrollListener.onMove(x, y)
                override fun scroll(dx: Float, dy: Float) = fingerScroll(dx, dy)
                override fun scrollEnd() = fingerScrollEnd()
            })
        touchscreenGestures = TouchscreenGestures(
            ViewConfiguration.get(this).scaledTouchSlop.toFloat(), gestureOutput,
        )
        refreshGestureConfig()
        root.isMotionEventSplittingEnabled = true
        surfaceView.setOnTouchListener { _, event ->
            if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && PenStream.penIndex(event) < 0) {
                false
            } else if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.SURFACE, event)) {
                false
            } else handleTouch(event)
        }
        padMouse = PadMouse(padMouseListener)
        bridge.setTouchRoute(object : PadBridge.TouchRoute {
            override fun active(): Boolean = if (Looper.myLooper() == Looper.getMainLooper()) padMouseMode() else padMouseOn
            override fun accept(state: PadState) {
                if (Looper.myLooper() == Looper.getMainLooper()) padMouse.onTouchPad(state)
                else PadState().also { it.copyFrom(state) }.let { copy -> uiHandler.post { padMouse.onTouchPad(copy) } }
            }
        })
        scrollTouch = ScrollTouchGestures(PointerGestures.slop(this),
            android.view.ViewConfiguration.get(this).scaledMinimumFlingVelocity.toFloat(), scrollListener)
        applyPlatformPointer(phonePointerShown())

        loading = LoadingState(this, steam = activeSessionMode() == SessionService.MODE_STEAM)
        if (!SessionState.running) {
            val repair = intent.getBooleanExtra(EXTRA_REPAIR_RUNTIME, false)
            intent.removeExtra(EXTRA_REPAIR_RUNTIME)
            val needRuntime = repair || com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.installedVersion(this) == null
            val needResume = !needRuntime && com.droiddeck.launcher.runtime.DesktopCatalog.interrupted(this).isNotEmpty()
            val needDesktop = intent.getStringExtra(SessionService.EXTRA_MODE) == SessionService.MODE_DESKTOP &&
                (repair || !com.droiddeck.launcher.runtime.DesktopCatalog.desktopInstalled(this))
            val program = intent.getStringExtra(SessionService.EXTRA_PROGRAM)
            val protonUser = (intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM) == SessionService.MODE_STEAM ||
                program == com.droiddeck.launcher.runtime.BattleNet.PROGRAM || program == com.droiddeck.launcher.session.NoSteamLaunch.PROTON_RUN
            val needProton = protonUser && com.droiddeck.launcher.runtime.DesktopCatalog.protonSeedNeeded(this)
            if (needRuntime || needResume || needDesktop || needProton) installThenStart(needRuntime, needDesktop, needProton, needResume)
        }
        hud = DroidDeckHudHost(this)
        hud.onConfigChanged = { hudConfig = DroidDeckHudConfig.load(this) }
        hud.passesTouchAt = ::controlTakesTouchAt
        hud.attach(root, root.childCount)
        hud.onPresentingWindowChanged = {
            CompositorHost.rearmFrameGen { applyFrameGen(force = true) }
        }
        if (SessionState.running && SessionState.firstFrameSeen) {
            loading.visible = false
            hud.start()
        }
        readPrefs()

        intent.getIntExtra(com.droiddeck.launcher.ui.EXTRA_FLOOD, 0).takeIf { it != 0 && loading.visible }?.let {
            floodColor = it
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(it))
        }
        sessionOverlay = createSessionOverlay()
        root.addView(object : FrameLayout(this) {
            override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): android.view.PointerIcon? =
                if (platformPointerShown == true) super.onResolvePointerIcon(event, pointerIndex) else null
        }.apply {
            defaultFocusHighlightEnabled = false
            addView(sessionOverlay)
        })
        if (airTriggerInput != null) airTriggerGlow = com.droiddeck.launcher.ui.AirTriggerGlow(this).also { root.addView(it) }
        setContentView(root)
        glassesScope.launch { Glasses.state.collect {
            glasses = it
            onGlassesChanged()
            updateJoyConTracking()
            updateHandCamera()
        } }
        glassesScope.launch { Glasses.settings.collect {
            glassesSettings = it
            onGlassesChanged()
            updateJoyConTracking()
            updateHandCamera()
        } }
        glassesScope.launch { com.droiddeck.launcher.handtracking.HandTracking.settings.collect { updateHandCamera() } }
        glassesScope.launch {
            var lastRunGameId: String? = null
            while (true) {
                updateTrackingRecovery()
                if (SessionState.mode == SessionService.MODE_RUN) {
                    val gameId = SessionState.gameId
                        ?.takeIf { it.toLongOrNull() != null }
                        ?: intent.getStringExtra(SessionService.EXTRA_GAME_ID)
                            ?.takeIf { it.toLongOrNull() != null }
                    if (gameId != lastRunGameId) {
                        lastRunGameId = gameId
                        if (drawerGameProfileFollowState.followsSteam) {
                            loadFrameGenFor(gameId?.toLongOrNull())
                        }
                        applyFrameGen()
                    }
                } else {
                    lastRunGameId = null
                }
                kotlinx.coroutines.delay(100)
            }
        }
        glassesScope.launch {
            while (true) {
                if (SessionState.running && SessionState.mode == SessionService.MODE_STEAM &&
                    (SessionState.steamVr || steamVrStatus == SteamVr.Status.RUNNING)) {
                    val lost = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.droiddeck.launcher.gpu.SteamVrHealth.deviceLost()
                    }
                    if (lost) steamVrRecovery.detected()
                }
                kotlinx.coroutines.delay(2000)
            }
        }
        pip = com.droiddeck.launcher.session.SessionPipController(this, ::pipBounds, ::showPipUi,
            launchedByAnotherApp = { intent.getBooleanExtra(EXTRA_RETURN_HOME, false) }, gameOnMonitor = ::gameOnMonitor)
        surfaceView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> pip.refresh() }
        pip.refresh()
        handleHomeGuideIntent(intent)

        updateOnScreenControls()
        WaylandCompositor.setFirstFrameListener(firstFrameListener)
        WaylandCompositor.setPointerLockListener(pointerLockListener)
        WaylandCompositor.setOverlayPlanesListener(overlayPlanesListener)
        WaylandCompositor.setRefreshTargetListener(refreshTargetListener)
        WaylandCompositor.setContentRateListener(contentRateListener)
        SessionEvents.markReadyIfPossible()
        SessionState.endListener = endListener
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pipUi) return
                when {
                    ::loading.isInitialized && loading.ended -> finish()
                    // a thaw without a picture shows the plain loading screen, and is still cancelled from it
                    (thawing || intent.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false)) &&
                        ::loading.isInitialized && loading.visible -> SessionService.cancelThaw(this@SessionActivity)
                    inputSettingsOpen -> closeInputEditor()
                    gestureSettingsOpen -> closeGestureSettings()
                    auraMenuPresentation == null && (dockedTouchOnly || backTaps.pending) -> backTaps.tap()
                    drawerOpen -> closeSessionMenu()
                    achievementsOpen -> closeAchievements()
                    pcKeyboardOpen -> closePcKeyboard()
                    auraMenuPresentation != null -> reopenAuraSessionMenu()
                    else -> backTaps.tap()
                }
            }
        })
        watchSession()
        auraMenuSessionId = SessionState.sessionId
        auraMenuHost = java.lang.ref.WeakReference(this)
    }

    /** The keyboard's height in pixels: while this window fits the system bars, Compose inside it sees no keyboard. */
    private var windowKeyboard by androidx.compose.runtime.mutableIntStateOf(0)

    private fun closeSessionMenu() {
        drawerOpen = false
        auraMenuPresentation?.close()
    }

    private fun backgroundSession() {
        val fromAuraMenu = auraMenuPresentation != null
        closeSessionMenu()
        pip.background()
        if (fromAuraMenu) startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        else moveTaskToBack(true)
    }

    private fun toggleSessionMenu() {
        if (drawerOpen) closeSessionMenu() else drawerOpen = true
    }

    private fun reopenAuraSessionMenu() {
        if (auraMenuPresentation != null) drawerOpen = true
    }

    private fun closeGestureSettings() {
        gestureSettingsOpen = false
        reopenAuraSessionMenu()
    }

    private fun closePcKeyboard() {
        pcKeyboardForField = false
        pcKeyboardOpen = false
        reopenAuraSessionMenu()
    }

    private fun showAuraMenu(context: android.content.Context, surface: android.view.Surface,
                             width: Int, height: Int, onClose: () -> Unit): AuraXrMenuPresentation? {
        if (!AuraXrMenu.matchesSession(auraMenuSessionId) || isDestroyed || isFinishing ||
            !::sessionOverlay.isInitialized) return null
        auraMenuPresentation?.close()
        releasePads()
        padBridge?.setInputEnabled(false)
        drawerDocked = false
        drawerPinned = false
        drawerOpen = true
        steamVrAutoTried = true
        lateinit var presentation: AuraXrMenuPresentation
        presentation = try { AuraXrMenuPresentation.create(context, surface, width, height,
            content = { createSessionOverlay(it, presentationMode = true) },
            onKey = ::dispatchAuraMenuKey, onMotion = ::dispatchAuraMenuMotion,
            onBack = {
                when {
                    inputSettingsOpen -> closeInputEditor()
                    gestureSettingsOpen -> closeGestureSettings()
                    achievementsOpen -> closeAchievements()
                    pcKeyboardOpen -> closePcKeyboard()
                    !drawerOpen -> reopenAuraSessionMenu()
                    else -> closeSessionMenu()
                }
            },
            onClosed = {
                if (auraMenuPresentation === presentation) {
                    releaseDrawerDirection()
                    auraMenuPresentation = null
                    drawerOpen = false
                    if (inputSettingsOpen) closeInputEditor()
                    gestureSettingsOpen = false
                    achievementsOpen = false
                    pcKeyboardForField = false
                    pcKeyboardOpen = false
                    padBridge?.setInputEnabled(AuraXrMenu.matchesSession(auraMenuSessionId) && !SessionState.suspended)
                }
                onClose()
            },
        ) } catch (error: RuntimeException) {
            drawerOpen = false
            padBridge?.setInputEnabled(AuraXrMenu.matchesSession(auraMenuSessionId) && !SessionState.suspended)
            Log.w(TAG, "Could not create the immersive DroidDeck menu", error)
            return null
        }
        auraMenuPresentation = presentation
        return try {
            presentation.show()
            presentation
        } catch (error: RuntimeException) {
            presentation.close()
            Log.w(TAG, "Could not show the immersive DroidDeck menu", error)
            null
        }
    }

    private fun dispatchAuraMenuKey(raw: KeyEvent): Boolean {
        val presentation = auraMenuPresentation ?: return false
        if (!AuraXrMenu.matchesSession(auraMenuSessionId)) { presentation.close(); return false }
        val event = com.droiddeck.launcher.input.JoyCon.normalize(raw)
        drawerControllerActive = true
        if (drawerOpen && !drawerLayerOpen &&
            event.keyCode in setOf(KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val pages = sessionDrawerPages(achievementsInFront != null)
                drawerPage = pages.strip().step(pages.tabFor(drawerPage), if (event.keyCode == KeyEvent.KEYCODE_BUTTON_R1) 1 else -1)
            }
            return true
        }
        if (presentation.dispatchWindowKey(event)) return true
        if (event.keyCode in setOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE)) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) presentation.back()
            return true
        }
        if (event.keyCode in setOf(KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BUTTON_START)) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) closeSessionMenu()
        }
        return true
    }

    private fun dispatchAuraMenuMotion(event: MotionEvent): Boolean {
        val presentation = auraMenuPresentation ?: return false
        if (!AuraXrMenu.matchesSession(auraMenuSessionId)) { presentation.close(); return false }
        if (PadBridge.isControllerMotionEvent(event)) {
            if (!drawerControllerActive) presentation.focus()
            drawerControllerActive = true
            if (event.actionMasked == MotionEvent.ACTION_MOVE) dispatchDrawerDirection(event)
            return true
        }
        return false
    }

    private fun createSessionOverlay(viewContext: android.content.Context = this, presentationMode: Boolean = false): ComposeView = ComposeView(viewContext).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        setContent {
            if (!presentationMode) {
                // Keep the sealed card latched on the activity while the Aura presentation owns the visible overlay.
                LaunchedEffect(SessionState.snapshotSealed) { if (SessionState.snapshotSealed) leavingFrozen = true }
                LaunchedEffect(SessionState.running, SessionState.sessionId) {
                    if (SessionState.running) {
                        if (!SessionState.snapshotSealed) leavingFrozen = false
                        gameZoom = SessionState.gameZoom
                        runCatching { WaylandCompositor.nativeSetZoom(gameZoom) }
                    } else {
                        gameZoom = 1.0f
                        SessionState.gameZoom = 1.0f
                        runCatching { WaylandCompositor.nativeSetZoom(1.0f) }
                    }
                }
                val keyboardRequestsSeen = androidx.compose.runtime.remember { intArrayOf(AgentGuest.keyboardRequests) }
                androidx.compose.runtime.LaunchedEffect(AgentGuest.keyboardRequests) {
                    if (AgentGuest.keyboardRequests != keyboardRequestsSeen[0]) {
                        keyboardRequestsSeen[0] = AgentGuest.keyboardRequests
                        openBottomKeyboard()
                    }
                }
                val keyboardDismissalsSeen = androidx.compose.runtime.remember { intArrayOf(AgentGuest.keyboardDismissals) }
                androidx.compose.runtime.LaunchedEffect(AgentGuest.keyboardDismissals) {
                    if (AgentGuest.keyboardDismissals != keyboardDismissalsSeen[0]) {
                        keyboardDismissalsSeen[0] = AgentGuest.keyboardDismissals
                        secondScreenPresentation?.closeFieldKeyboard()
                        dismissFieldKeyboard()
                    }
                }
            }
            if (!presentationMode && auraMenuPresentation != null) return@setContent
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.activity.compose.LocalActivityResultRegistryOwner provides this@SessionActivity,
                com.droiddeck.launcher.ui.LocalPresentationWindow provides presentationMode,
                com.droiddeck.launcher.ui.LocalWindowKeyboard provides if (presentationMode) null else windowKeyboard,
            ) {
            val effectsEditorTarget = if (drawerOpen) screenEffectsTarget else null
            val effectsEditorProfileId = screenEffectsEditorProfileId(effectsEditorTarget)
            if (!presentationMode) androidx.compose.runtime.LaunchedEffect(effectsEditorTarget, effectsEditorProfileId) {
                when (effectsEditorTarget) {
                    SCREEN_EFFECTS_TARGET_AUTO -> syncActiveScreenEffectsProfile()
                    null -> Unit
                    else -> syncScreenEffectsTarget(effectsEditorTarget)
                }
            }
            val cursorHidden = cursorHiddenByUi()
            if (!presentationMode) {
            val uiPointer = phonePointerShown()
            androidx.compose.runtime.SideEffect {
                com.droiddeck.launcher.glasses.GlassesMenuMirror.setSessionMenuVisible(this@SessionActivity,
                    (drawerOpen || achievementsOpen || pcKeyboardOpen) && !pipUi && !drawerXr && steamVrStatus != SteamVr.Status.RUNNING)
            }
            androidx.compose.runtime.SideEffect { applyPlatformPointer(uiPointer) }
            androidx.compose.runtime.DisposableEffect(Unit) {
                onDispose { com.droiddeck.launcher.glasses.GlassesMenuMirror.setSessionMenuVisible(this@SessionActivity, false) }
            }
            androidx.compose.runtime.LaunchedEffect(drawerOpen, pcKeyboardOpen, achievementsOpen, inputSettingsOpen, pipUi, bottomOutputActive, secondScreenMode, wowChatOnTop) { updatePointerCapture() }
            androidx.compose.runtime.LaunchedEffect(bottomOutputActive) { hud.setHidden(pipUi || bottomOutputActive) }
            androidx.compose.runtime.LaunchedEffect(drawerOpen, bottomOutputActive, phoneOffRequested) { updatePhoneScreen() }
            androidx.compose.runtime.LaunchedEffect(pipUi) {
                hud.setHidden(pipUi || bottomOutputActive)
                applyOutputPacing()
                if (pipUi != frameGenPip) {
                    frameGenPip = pipUi
                    if (::surfaceView.isInitialized) applyFrameGen()
                }
            }
            androidx.compose.runtime.LaunchedEffect(AgentGuest.steamKeyboard) { updateOnScreenControls() }
            androidx.compose.runtime.LaunchedEffect(AgentGuest.desktopTextField) { onDesktopTextField(AgentGuest.desktopTextField) }
            androidx.compose.runtime.LaunchedEffect(AgentGuest.gameTextField, AgentGuest.gameProgram) { onGameTextField(AgentGuest.gameTextField) }
            androidx.compose.runtime.LaunchedEffect(wowChat.request) { placeWowChat() }
            androidx.compose.runtime.LaunchedEffect(pipUi, pcKeyboardOpen) { updateDesktopKeyboardButton() }
            androidx.compose.runtime.LaunchedEffect(picturePosition, integerScaling, SessionState.running, pipUi, cardboard.enabled) { applyGameAlignment() }
            }
            DroidDeckTheme {
            if (pipUi) {
                if (SessionState.suspended) androidx.compose.foundation.layout.Box(
                    Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center,
                ) {
                    androidx.compose.material3.Text(getString(R.string.pip_suspended),
                        color = androidx.compose.ui.graphics.Color.White,
                        modifier = Modifier.background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.7f)).padding(6.dp))
                }
            } else {
            com.droiddeck.launcher.ui.FocusGlideHost(androidx.compose.ui.Modifier.fillMaxSize()) {
                if (!presentationMode) {
                CursorOverlay({ cursorPos }, cursorVisible && (!cursorHidden || onlyPcKeyboardOpen()) && !bottomOutputActive,
                    resources.displayMetrics.density,
                    cursorImage, cursorHotX, cursorHotY, cursorImageScale)

                if (bottomOutputActive && !loading.visible) SwappedTopPanel()
                val phonePanel = glassesOutputActive && !loading.visible && !drawerOpen && !pcKeyboardOpen
                if (phonePanel) GlassesPhonePanel(glasses, steamVrStatus == SteamVr.Status.RUNNING, headTracking)
                if (trackingRecovery != null && !drawerOpen && !pcKeyboardOpen && !loading.visible) {
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { com.droiddeck.launcher.ui.TrackingRecoveryView(it) },
                        modifier = Modifier.fillMaxSize(),
                        update = { it.update(trackingRecovery, !glassesOutputActive && glasses.usable && glasses.sbs) },
                    )
                }
                if (!phonePanel && GlassesRendering.usesGlasses(glasses, glassesOutputActive, steamVrStatus == SteamVr.Status.RUNNING) &&
                    headTracking && !drawerOpen && !pcKeyboardOpen && !loading.visible) com.droiddeck.launcher.ui.GlassesRecenterButton(
                    controllerSettings?.tint ?: android.graphics.Color.rgb(90, 160, 255), controllerSettings?.opacity ?: 100,
                    onRecenterJoyCons = if (steamVrStatus == SteamVr.Status.RUNNING &&
                        glasses.usesSpatialControllers(glassesSettings) && glassesSettings.joyConTracking)
                        joyConVr?.let { { it.recenter() } } else null,
                ) { headTracker?.recenter() }
                val showGlassesShortcut = com.droiddeck.launcher.ui.rememberShowGlassesShortcut()
                if (!phonePanel && glasses.present && showGlassesShortcut && !drawerOpen && !pcKeyboardOpen && !loading.visible) com.droiddeck.launcher.ui.GlassesCornerButton(glassesSlot,
                    controllerSettings?.tint ?: android.graphics.Color.rgb(90, 160, 255), controllerSettings?.opacity ?: 100) {
                    openDrawer(com.droiddeck.launcher.ui.SessionDrawerPage.VR)
                }
                if (!drawerOpen && !pcKeyboardOpen && !loading.visible) {
                    if (rememberDrawerCornerTap()) com.droiddeck.launcher.ui.DrawerCornerTap { drawerOpen = true }
                    if (com.droiddeck.launcher.session.QuestExperimental.isSupported())
                        com.droiddeck.launcher.ui.DrawerEdgeSwipe { onBackPressedDispatcher.onBackPressed() }
                }
                }
                if (freezing || SessionState.savingSnapshot || SessionState.snapshotSealed || leavingFrozen) com.droiddeck.launcher.ui.SessionFreezeOverlay(
                    // the last save's progress stays behind until the next save begins
                    pausedFrame, if (SessionState.savingSnapshot) SessionState.snapshotProgress else 0f, SessionState.snapshotSealed || leavingFrozen, "",
                    onCovered = { releaseFreezeHold() },
                )
                if (!presentationMode) {
                if (thawing) com.droiddeck.launcher.ui.SessionThawOverlay(thawImage, ready = !loading.visible, title = "", onCancel = { SessionService.cancelThaw(this@SessionActivity) }) { thawing = false }
                if (loading.visible && !(thawing && !loading.ended)) LoadingOverlay(
                    loading.step, loading.percent, loading.elapsed, loading.hint, loading.ended,
                    topic = loading.topic, readable = loading.readable,
                    title = loadingTitle(), steam = activeSessionMode() == SessionService.MODE_STEAM,
                    onCancel = { SessionService.cancelThaw(this@SessionActivity); finish() },
                    endedDetail = loading.endedDetail,
                    onRetry = { retrySession() },
                    onRepair = if (repairOffered) ({ repairRuntime() }) else null,
                    onAppInfo = if (appInfoOffered) ({ openAppInfo() }) else null,
                    onShareLogs = { shareCurrentSessionLogs() },
                    onClose = { finish() },
                    flood = floodColor?.let { androidx.compose.ui.graphics.Color(it) },
                    onFlooded = {
                        floodColor = null
                        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
                    },
                )
                }
                LaunchedEffect(AgentGuest.focusRevision, secondScreenDisplays.isNotEmpty(), drawerGameInventoryRevision) {
                    val startingActiveEffectsProfileId =
                        SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity)
                    val nextGame = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (SessionState.mode == SessionService.MODE_RUN) SessionState.program?.let { "program:$it" }
                        else {
                            val snapshot = AgentGuest.focus(this@SessionActivity)
                            val focused = snapshot?.optLong("focusedApp")?.takeIf { it > 0 && it != 769L }
                            val windows = snapshot?.optJSONArray("focusableApps")
                            focused?.toString() ?: windows?.let { values ->
                                (0 until values.length()).map { values.optLong(it) }
                                    .filter { it > 0 && it != 769L }.distinct().singleOrNull()?.toString()
                            }
                        }
                    }
                    if (SessionState.mode == SessionService.MODE_STEAM) {
                        val target = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val games = LibraryCache.load(this@SessionActivity)
                            val cachedIds = games.mapNotNull { it.profileKey.toLongOrNull() }.toSet()
                            val inventoryIds = synchronized(frameGenInventoryLock) {
                                frameGenInventoryIds
                            }.orEmpty()
                            val id = AgentGuest.activeSteamAppId(
                                this@SessionActivity, cachedIds + inventoryIds
                            )
                            val activeGame = id?.let { activeId ->
                                games.firstOrNull { it.profileKey == activeId.toString() }
                            }
                            id to activeGame
                        }
                        target.first?.takeIf { SessionState.running }?.let {
                            com.droiddeck.launcher.core.RedmagicPerformance.onActiveGame(this@SessionActivity, it.toString(), starts = false)
                        }
                        if (target.first != frameGenActiveGameId) {
                            val previousActiveGameId = frameGenActiveGameId
                            frameGenActiveGameId = target.first
                            com.droiddeck.launcher.power.PowerManager.setSteamGame(target.first?.toString())
                            if ((target.first != null || previousActiveGameId != null) &&
                                SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity) ==
                                    startingActiveEffectsProfileId
                            ) {
                                val activeEffectsProfileId = target.first?.let {
                                    SessionPrefs.screenEffectsProfileId(
                                        SessionService.MODE_STEAM,
                                        target.second?.gameIdString ?: it.toString(),
                                        null,
                                    )
                                }
                                SessionPrefs.setActiveScreenEffectsProfile(
                                    this@SessionActivity, activeEffectsProfileId,
                                )
                                observedScreenEffectsProfileId = activeEffectsProfileId
                                syncActiveScreenEffectsProfile()
                            }
                            if (drawerGameProfileFollowState.followsSteam) {
                                loadFrameGenFor(target.first)
                            }
                        }
                        frameGenActiveGameName = target.second?.name
                    }
                    if (nextGame != gestureGame) {
                        gestureGame = nextGame
                        refreshGestureConfig()
                        val inputChanges = inputGameKey() != SessionState.inputGame
                        if (inputChanges) releasePads()
                        restoreGamePanel(nextGame)
                        if (inputGameKey() != SessionState.inputGame) refreshInputProfile()
                    }
                    if (
                        SessionState.mode == SessionService.MODE_STEAM &&
                        CompositorHost.isStarted
                    ) {
                        applyFrameGen()
                    }
                    if (secondScreenDisplays.isNotEmpty()) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { com.droiddeck.launcher.session.TelemetryOutput.applyAutomatic(this@SessionActivity, nextGame) }
                    }
                }
                LaunchedEffect(drawerOpen, menuOwnsController, pcKeyboardOpen, achievementsOpen, gestureSettingsOpen, inputSettingsOpen, pipUi, SessionState.suspended, resumed, appTextFocus) {
                    updateOnScreenControls()
                    refreshAirTriggers()
                    if (!presentationMode && (resumed || !com.droiddeck.launcher.xr.XrPlatform.isAuraPuck())) {
                        padBridge?.setInputEnabled(resumed && !menuOwnsController && !pcKeyboardOpen && !achievementsOpen && !gestureSettingsOpen && !inputSettingsOpen && !pipUi && !appTextFocus && !SessionState.suspended)
                    }
                    if (!drawerOpen && backTapOpenedDrawer) {
                        backTaps.cancel()
                        backQamInput.cancelTap()
                        backTapOpenedDrawer = false
                    }
                    val otherPanel = presentationMode || pcKeyboardOpen || achievementsOpen || gestureSettingsOpen || inputSettingsOpen || pipUi || appTextFocus || SessionState.suspended
                    if (drawerOpen || otherPanel) {
                        if (otherPanel || !backTapOpenedDrawer) backTaps.cancel()
                        backQamInput.cancel(keepTap = backTapOpenedDrawer && !otherPanel)
                        com.droiddeck.launcher.input.HomeButtonShortcuts.cancel(this@SessionActivity)
                        cancelTouchGestures()
                    }
                }
                com.droiddeck.launcher.ui.GestureFeedback(recognizedGesture)
                val inputChanged = {
                    controllerSettings = ControllerPrefs.read(this@SessionActivity)
                    applyOnScreenOpacity()
                    oscMode = SessionPrefs.oscMode(this@SessionActivity, SessionState.mode == SessionService.MODE_STEAM)
                    padBridge?.setStickDeadZone(stickDeadZone())
                    joyConVr?.refresh()
                    onScreenControls?.reload()
                    refreshInputProfile()
                    refreshControls()
                }
                if (inputSettingsOpen) when (val target = inputEditor) {
                    null -> com.droiddeck.launcher.ui.InputSettingsDialog(
                        onBack = ::closeInputEditor,
                        onChanged = inputChanged,
                    )
                    else -> com.droiddeck.launcher.ui.InputEditorWindow(target, onDismiss = { closeInputEditor() }, onChanged = inputChanged)
                }
                LaunchedEffect(Unit) {
                    val root = LinuxRuntime.rootDir(this@SessionActivity)
                    while (true) {
                        val ask = if (SessionState.running && SessionState.mode == SessionService.MODE_STEAM) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.droiddeck.launcher.session.SteamImportPrompt.read(root) }
                        } else null
                        steamImportAsk = ask?.takeIf { it.token != steamImportAnswered }
                        kotlinx.coroutines.delay(1500)
                    }
                }
                steamImportAsk?.takeIf { !loading.visible }?.let { ask ->
                    androidx.compose.runtime.key(ask.token) {
                        com.droiddeck.launcher.ui.SteamImportDialog(ask.games) { now ->
                            val root = LinuxRuntime.rootDir(this@SessionActivity)
                            Thread({
                                if (com.droiddeck.launcher.session.SteamImportPrompt.answer(root, ask.token, now)) runOnUiThread {
                                    steamImportAnswered = ask.token
                                    if (steamImportAsk?.token == ask.token) steamImportAsk = null
                                }
                            }, "steam-import-answer").start()
                        }
                    }
                }
                if (wowChat.asking) com.droiddeck.launcher.ui.WowChatChoiceDialog(wowChat)
                if (wowChatOnTop && wowChat.request != null) androidx.compose.foundation.layout.Box(
                    Modifier.fillMaxSize().imePadding(), contentAlignment = androidx.compose.ui.Alignment.BottomCenter,
                ) { com.droiddeck.launcher.ui.WowChatPanel(wowChat) }
                if (gestureSettingsOpen) com.droiddeck.launcher.ui.TouchGestureDialog(
                    game = gestureGame,
                    onDismiss = ::closeGestureSettings,
                    onSaved = { closeGestureSettings(); refreshGestureConfig() },
                )
                androidx.compose.runtime.LaunchedEffect(drawerOpen, menuOwnsController) {
                    if (drawerOpen) {
                        syncLossless()
                        if (menuOwnsController) {
                            releasePads(keepBackTap = backTapOpenedDrawer)
                            androidx.compose.runtime.withFrameNanos { }
                            val requested = focusDrawer()
                            Log.i(TAG, "drawer root focus requested=$requested docked=$drawerDocked")
                        } else {
                            releaseDrawerDirection()
                        }
                    } else {
                        releaseDrawerDirection()
                    }
                }
                val glassesVr = glasses.usable && glasses.canControl
                val steamVrRequested = SessionState.steamVr
                val pollSteamVr = SteamVr.shouldPoll(steamVrStatus, cardboard.enabled,
                    steamVrSwitchedPicture, glassesVr, steamVrRequested) || (drawerOpen && drawerPage == SessionDrawerPage.VR)
                LaunchedEffect(pollSteamVr) {
                    while (pollSteamVr) {
                        val request = steamVrRequestGeneration
                        val session = SessionState.sessionId
                        val now = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            SteamVr.report(this@SessionActivity)
                        }
                        if (request == steamVrRequestGeneration && session == SessionState.sessionId) {
                            steamVrPercent = now.percent
                            onSteamVrStatus(now.status)
                        }
                        kotlinx.coroutines.delay(3000)
                    }
                }
                LaunchedEffect(drawerOpen, achievementsOpen, AgentGuest.focusRevision, StoreAchievements.revision) {
                    if (!drawerOpen && !achievementsOpen) {
                        achievementsInFront = null
                        return@LaunchedEffect
                    }
                    val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { resolveAchievementsInFront() }
                            .onFailure { Log.w(TAG, "achievements in front: ${it.javaClass.simpleName}") }.getOrNull()
                    }
                    achievementsInFront = found
                    if (found == null && achievementsOpen) closeAchievements()
                }
                androidx.compose.runtime.LaunchedEffect(pcKeyboardOpen) { if (pcKeyboardOpen) releasePads(); updateOnScreenControls() }
                LaunchedEffect(pcKeyboardOpen, drawerOpen, achievementsOpen) {
                    if (pcKeyboardOpen || drawerOpen || achievementsOpen) padMouse.reset()
                }
                val panelShown = panelOverGame
                LaunchedEffect(panelShown) { boostGpuClock(panelShown && resumed) }
                if (pcKeyboardOpen) com.droiddeck.launcher.ui.PcKeyboard(
                    sendKey = ::xrSendKey,
                    onAndroidKeyboard = if (presentationMode) null else ({
                        pcKeyboardForField = false
                        pcKeyboardOpen = false
                        togglePrimaryKeyboard()
                    }),
                    onClose = ::closePcKeyboard,
                )
                if (!drawerDocked && !drawerXr) SessionMenu(
                    docked = presentationMode,
                    effectsEditorProfileId = effectsEditorProfileId,
                    effectsEditorTarget = effectsEditorTarget,
                )
                if (drawerOpen && !drawerDocked && !drawerXr && com.droiddeck.launcher.session.QuestExperimental.isSupported())
                    com.droiddeck.launcher.ui.DrawerEdgeSwipe { onBackPressedDispatcher.onBackPressed() }
                LaunchedEffect(achievementsOpen) {
                    if (achievementsOpen) {
                        releasePads()
                        withFrameNanos { }
                        sessionOverlay.requestFocus()
                    }
                }
                achievementsInFront?.takeIf { achievementsOpen }?.let { inFront ->
                    SessionAchievements(inFront.game, inFront.title, onClose = ::closeAchievements)
                }
                com.droiddeck.launcher.ui.AchievementNotificationOverlay()
                LaunchedEffect(SessionState.manualPause, SessionState.suspended) {
                    if (!SessionState.manualPause && !SessionState.suspended) pauseAnimated = false
                }
                SessionPausedOverlay(
                    suspended = pauseOverlayVisible(),
                    engaged = SessionState.resumeRequested || SessionState.resuming,
                    failures = SessionState.resumeFailures,
                    frame = pausedFrame,
                    animateIn = pauseAnimated,
                    title = pausedTitle(),
                    onResume = { SessionService.resume(this@SessionActivity) },
                    onFrameNeeded = ::requestPausedFrame,
                    onHidden = {
                        pausedFrame = null
                        pausedFrameWanted = false
                        pauseAnimated = false
                    },
                )
                if (phoneOff) com.droiddeck.launcher.ui.PhoneScreenCover(::peekPhoneScreen)
                if (leaving) com.droiddeck.launcher.ui.FloodSpread(
                    com.droiddeck.launcher.ui.LocalPalette.current.signal,
                    ball = if (loading.visible) com.droiddeck.launcher.ui.ThrobberSpot.ball else null,
                ) { completeLeave() }
                quitFrom?.let { from ->
                    val error = androidx.compose.material3.MaterialTheme.colorScheme.error
                    com.droiddeck.launcher.ui.LaunchFlood(
                        from, onProgress = {},
                        fromColors = error to androidx.compose.ui.graphics.lerp(error, androidx.compose.ui.graphics.Color.Black, 0.12f),
                        cornerAtRest = 20.dp,
                    ) { finishFlooded() }
                }
            }
        }
        }
        }
        }
    }

    @androidx.compose.runtime.Composable
    override fun XrMenuContent() {
        val effectsEditorTarget = if (drawerOpen) screenEffectsTarget else null
        val effectsEditorProfileId = screenEffectsEditorProfileId(effectsEditorTarget)
        androidx.compose.runtime.LaunchedEffect(effectsEditorTarget, effectsEditorProfileId) {
            when (effectsEditorTarget) {
                SCREEN_EFFECTS_TARGET_AUTO -> syncActiveScreenEffectsProfile()
                null -> Unit
                else -> syncScreenEffectsTarget(effectsEditorTarget)
            }
        }
        SessionMenu(docked = true, effectsEditorProfileId = effectsEditorProfileId, effectsEditorTarget = effectsEditorTarget)
    }

    override fun xrSetMenuOpen(open: Boolean) {
        if (open != drawerOpen) drawerOpen = open
    }

    /**
     * In the immersive Quest view, Stop takes the user back to this window with the session still
     * running, and Stop SteamVR leaves at once instead of after the stop is noticed.
     */
    private fun leaveXrMenu() {
        if (!drawerXr) return
        drawerOpen = false
        com.droiddeck.launcher.session.xr.XrPanels.leaveImmersive()
    }

    override fun xrMenuBack() {
        if (drawerLayerOpen) drawerBackRequests++ else drawerOpen = false
    }

    override fun xrSendKey(code: Int, down: Boolean) = panelKeys.key(code, down)

    private val panelKeys = com.droiddeck.launcher.input.LabelKeys(
        sendText = { text -> if (CompositorHost.isStarted) WaylandCompositor.textInputCommit(text) },
    ) { code, down -> if (CompositorHost.isStarted) sendGuestKey(code, down, 32) }

    override fun xrTypeText(text: String) = xrKeys.type(text)

    override fun xrImmersiveChanged(active: Boolean) {
        if (active) {
            if (immersiveFlatOutput == null) immersiveFlatOutput = SessionState.output
            resizeOutputForWindow(surfaceW, surfaceH)
            return
        }
        val flat = immersiveFlatOutput
        immersiveFlatOutput = null
        if (windowOutput(surfaceW, surfaceH) == null && flat != null) applyOutput(flat)
        else resizeOutputForWindow(surfaceW, surfaceH)
    }

    /** The output's size when the immersive view opened; this window may have no surface while it is up. */
    private var immersiveFlatOutput: SessionDisplay.Output? = null

    override fun xrTapKey(keyCode: Int) = xrKeys.tap(keyCode)

    /** The VR keyboard's keys go straight to the game, past the menu and pad handling a real key passes through. */
    private val xrKeys by lazy {
        KeyboardHost(
            this,
            sendKeyEvent = { event ->
                if (CompositorHost.isStarted && event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0)
                    com.droiddeck.launcher.input.GuestKeys.repeatText(event, sendText = WaylandCompositor::textInputCommit)
                CompositorHost.isStarted && (event.action != KeyEvent.ACTION_DOWN || event.repeatCount == 0) &&
                    com.droiddeck.launcher.input.GuestKeys.send(event, sendText = WaylandCompositor::textInputCommit) { code, pressed -> sendGuestKey(code, pressed, 16) }
            },
            sendText = { text -> if (CompositorHost.isStarted) WaylandCompositor.textInputCommit(text) },
        )
    }

    // The session menu's larger callbacks live outside it: the composable is close to the JVM's size limit for one method.
    private fun launchAndroidApp(app: HomeApp.LaunchableApp, displayId: Int?) {
        drawerOpen = false
        cancelFocusReclaim()
        // Chosen from the menu: the focus it takes counts as a touch after a reclaim, kept until the session is next in
        // front, and the menu touch that chose it is not read as a touch on a page there.
        val reclaimedBefore = otherAppReclaimedAt
        otherAppReclaimedAt = SystemClock.uptimeMillis()
        menuAppLaunchedAt = otherAppReclaimedAt
        try {
            HomeApp.launch(this, app, displayId)
        } catch (_: Exception) {
            otherAppReclaimedAt = reclaimedBefore
            menuAppLaunchedAt = 0L
            val label = secondScreenDisplays.firstOrNull { it.id == displayId }?.label
            val message = when {
                displayId == null || displayId == Display.DEFAULT_DISPLAY -> getString(R.string.android_app_open_failed_primary, app.label)
                label != null -> getString(R.string.android_app_open_failed_on, app.label, label)
                else -> getString(R.string.android_app_open_failed_display, app.label, displayId)
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private val menuOnHud: (Boolean) -> Unit = { on -> SessionPrefs.setHudEnabled(this@SessionActivity, on); hudOn = on; hud.refresh() }
    private val menuOnHudOnlyDuringGame: (Boolean) -> Unit = { on ->
        SessionPrefs.setHudOnlyDuringGame(this@SessionActivity, on)
        hud.refresh()
    }
    private val menuOnGpuClockPin: (Boolean) -> Unit = { on ->
        SessionPrefs.setGpuClockPin(this@SessionActivity, on)
        gpuClockPin = on
        Thread {
            synchronized(GpuClockPin) { GpuClockPin.sync(applicationContext)?.let { Log.i(TAG, it) } }
            runOnUiThread { gpuClockPin = gpuClockHeld() }
        }.start()
    }
    private val menuOnRedmagicMode: (Int?, String?) -> Unit = { mode, game ->
        com.droiddeck.launcher.core.RedmagicPerformance.chooseNow(this@SessionActivity, mode, game)
    }
    private val menuOnHudSetting: (String, String) -> Unit = { key, value -> hudConfig = DroidDeckHudConfig.set(this@SessionActivity, key, value); hud.applyConfig() }
    private val menuOnHudOrder: (Map<String, Boolean>, List<String>) -> Unit = { switches, order -> hudConfig = DroidDeckHudConfig.choose(this@SessionActivity, switches, order); hud.applyConfig() }
    private val menuOnHudReset: () -> Unit = { hudConfig = DroidDeckHudConfig.reset(this@SessionActivity); hud.applyConfig() }
    private val menuOnHudOrderReset: () -> Unit = { hudConfig = DroidDeckHudConfig.clearOrder(this@SessionActivity); hud.applyConfig() }
    private val menuOnGameZoom: (Float) -> Unit = { value ->
        gameZoom = value.coerceIn(1.0f, 3.0f)
        SessionState.gameZoom = gameZoom
        runCatching { WaylandCompositor.nativeSetZoom(gameZoom) }
    }
    private val menuOnPicturePosition: (String) -> Unit = { position ->
        SessionPrefs.setPicturePosition(this@SessionActivity, picturePortrait(), position)
        picturePosition = position
    }
    private val menuOnIntegerScaling: (Boolean) -> Unit = { enabled ->
        SessionPrefs.setIntegerScaling(this@SessionActivity, enabled)
        integerScaling = enabled
        applyGameAlignment()
    }
    private val menuOnUpscaleSharpness: (Int) -> Unit = { pct ->
        SessionPrefs.setUpscaleSharpness(this@SessionActivity, pct); upscaleSharpness = pct
        WaylandCompositor.nativeSetUpscaleSharpness(pct)
    }
    private val menuOnUpscaleFrameGenOrder: (Int) -> Unit = { order ->
        SessionPrefs.setUpscaleFrameGenOrder(this@SessionActivity, order)
        upscaleFrameGenOrder = SessionPrefs.upscaleFrameGenOrder(this@SessionActivity)
        WaylandCompositor.nativeSetUpscaleFrameGenOrder(upscaleFrameGenOrder)
    }
    private val menuOnTextureAnisotropy: (Int?) -> Unit = { value ->
        drawerGameProfileId?.let { appId ->
            SessionPrefs.setGameTextureAnisotropy(this@SessionActivity, appId.toString(), value)
            drawerTextureAnisotropy = value
        } ?: value?.let {
            SessionPrefs.setTextureAnisotropy(this@SessionActivity, it)
            textureAnisotropy = it
        }
    }
    private val menuOnTextureLodBias: (String?) -> Unit = { value ->
        drawerGameProfileId?.let { appId ->
            SessionPrefs.setGameTextureLodBias(this@SessionActivity, appId.toString(), value)
            drawerTextureLodBias = value
        } ?: value?.let {
            SessionPrefs.setTextureLodBias(this@SessionActivity, it)
            textureLodBias = it
        }
    }
    private val menuOnFpsLimit: (Int) -> Unit = { fps ->
        SessionState.fpsLimit = fps
        fpsLimit = fps
        SessionPrefs.saveFpsLimit(this@SessionActivity, fpsLimitKey(), fps)
        applyOutputPacing()
        gamescopeFrameLimit.restart()
    }
    private val menuOnCardboard: (Cardboard) -> Unit = { c -> SessionPrefs.setCardboard(this@SessionActivity, c); applyCardboard(c) }
    private val menuOnGlassesRecenter: () -> Unit = {
        headTracker?.recenter()
        com.droiddeck.launcher.glasses.GlassesMenuMirror.recenter()
    }
    private val menuOnPen: (key: String, value: String) -> Unit = { key, value -> SessionPrefs.setPenSetting(this@SessionActivity, key, value); readPrefs() }
    private val menuOnPenPalm: (Boolean) -> Unit = { on -> SessionPrefs.setPenPalm(this@SessionActivity, on); readPrefs() }
    private val menuOnScreenEffectsProfilesRefresh: () -> Unit = {
        drawerGameInventoryRevision++
        refreshDrawerGameProfile()
    }
    private val menuOnHdr: (Boolean) -> Unit = { on -> com.droiddeck.launcher.session.SessionHdr.set(this@SessionActivity, hdrPrefMode(), on); hdrWanted = on }
    private val menuOnKeyboard: () -> Unit = {
        drawerOpen = false
        pcKeyboardForField = false
        pcKeyboardOpen = false
        togglePrimaryKeyboard()
    }
    private val menuOnDesktopKeyboard: (String) -> Unit = { SessionPrefs.setDesktopKeyboard(this, it) }
    private val menuOnControllerSize: (Int) -> Unit = { percent -> updateControllerPrefs { ControllerPrefs.setSize(this@SessionActivity, percent) } }
    private val menuOnRumble: (Boolean) -> Unit = { on -> updateControllerPrefs { ControllerPrefs.setRumble(this@SessionActivity, on) } }
    private val menuOnDiskSpill: (Boolean) -> Unit = { on -> SessionPrefs.setDiskSpill(this@SessionActivity, on); diskSpill = on }
    private val menuOnTouch: (String) -> Unit = { v -> SessionPrefs.setTouchMode(this@SessionActivity, v); readPrefs() }
    private val menuOnInputSettings: () -> Unit = { leaveImmersiveForDialog(); releasePads(); drawerOpen = false; inputEditor = null; inputSettingsOpen = true }
    private val menuOnInputSelection: (com.droiddeck.launcher.input.InputRole?) -> Unit = { releasePads(); refreshInputProfile() }
    private val menuOnGameDeadZone: (Int?) -> Unit = { percent ->
        inputGameKey()?.let { game ->
            runCatching { com.droiddeck.launcher.input.InputLibraries.update(this) { it.withGameDeadZone(game, inputGameName(), percent) } }
                .onSuccess { gameDeadZone = percent; padBridge?.setStickDeadZone(percent ?: ControllerPrefs.deadZone(this)) }
                .onFailure { Toast.makeText(this, getString(R.string.input_save_failed), Toast.LENGTH_LONG).show() }
        }
    }
    private val menuOnGestureSettings: () -> Unit = { leaveImmersiveForDialog(); drawerOpen = false; gestureSettingsOpen = true }
    private val menuOnDirectHoldBehavior: (String) -> Unit = { value ->
        val base = com.droiddeck.launcher.input.GesturePrefs.read(this@SessionActivity, gestureGame)
        com.droiddeck.launcher.input.GesturePrefs.save(this@SessionActivity, gestureGame, base.copy(directHoldBehavior = value))
        refreshGestureConfig()
    }
    private val menuOnRelativeMouseMode: (Int) -> Unit = { mode ->
        val base = com.droiddeck.launcher.input.GesturePrefs.read(this@SessionActivity, gestureGame)
        com.droiddeck.launcher.input.GesturePrefs.save(this@SessionActivity, gestureGame, base.copy(relativeMouseMode = mode))
        relativeMouseMode = mode
        setRelativeMouse(mode)
    }
    private val menuOnFexPreset: (String) -> Unit = { v -> SessionPrefs.setFexPreset(this@SessionActivity, v); readPrefs() }
    private val menuOnFullscreenMode: (FullscreenMode) -> Unit = { mode ->
        SessionPrefs.setSessionFullscreenMode(this@SessionActivity, mode)
        sessionFullscreenMode = mode
        applySessionFullscreen()
    }
    private val menuOnOrientation: (Int) -> Unit = { value ->
        when (SessionState.mode) {
            SessionService.MODE_STEAM, SessionService.MODE_RUN ->
                SessionPrefs.setOrientation(this@SessionActivity, "steam", value)
            SessionService.MODE_DESKTOP ->
                SessionPrefs.setOrientation(this@SessionActivity, "desktop", value)
            else -> SessionPrefs.setOrientation(this@SessionActivity, value)
        }
        sessionOrientation = value
        applyFollowOrientation(resources.configuration)
    }
    private val menuOnPipAutoEnter: (Boolean) -> Unit = { on ->
        SessionPrefs.setPipAutoEnter(this@SessionActivity, on)
        pipAutoEnter = on
        pip.refresh(true)
    }
    private val menuOnAdaptiveSticks: (Boolean) -> Unit = { on ->
        primaryInputLayout?.let { com.droiddeck.launcher.input.InputLibraries.setAdaptiveSticks(this@SessionActivity, it.id, on) }
        refreshInputProfile()
    }
    private val menuOnDirectController: (Boolean) -> Unit = { on ->
        com.droiddeck.launcher.session.DirectControllerSwitch.set(this@SessionActivity, on)
        directController = on
    }
    private val menuOnOscRearButtons: (Boolean) -> Unit = { shown ->
        SessionPrefs.setOscRearButtons(this@SessionActivity, shown)
        oscRearButtons = shown
        onScreenControls?.reload()
        bottomInputControls?.reload()
    }
    private val menuOnOscTrackpads: (Boolean) -> Unit = { shown ->
        SessionPrefs.setOscTrackpads(this@SessionActivity, shown)
        oscTrackpads = shown
        onScreenControls?.reload()
        bottomInputControls?.reload()
    }
    private val menuOnQuickButton: (com.droiddeck.launcher.input.InputCommand, Boolean) -> Unit = { button, on ->
        primaryInputLayout?.let { com.droiddeck.launcher.input.InputLibraries.setQuickButton(this@SessionActivity, it.id, button, on) }
        refreshInputProfile()
        updateOnScreenControls()
    }
    private val menuOnBackground: () -> Unit = ::backgroundSession
    private val menuOnShareLogs: () -> Unit = { drawerOpen = false; shareCurrentSessionLogs() }
    private val menuOnStop: () -> Unit = {
        if (drawerXr) leaveXrMenu() else {
            drawerOpen = false
            SessionService.stop(this@SessionActivity)
            finish()
        }
    }
    private val menuOnCornerTap: (Boolean) -> Unit = { on -> SessionPrefs.setDrawerCornerTap(this@SessionActivity, on) }
    private val menuOnBlackFrameInsertion: (Boolean) -> Unit = { on ->
        SessionPrefs.setBlackFrameInsertion(this@SessionActivity, on)
        blackFrameInsertion = on
        CompositorHost.setBlackFrameInsertion(on, refreshHz(), compositorFpsLimit(), outputFpsLimit(), outputFrameRateVote(refreshHz()))
    }
    private val menuOnFrameGenPick: (FrameGen.Mode) -> Unit = { mode ->
        val appId = frameGenTargetGameId()

        if (appId == null) FrameGen.set(this@SessionActivity, mode)
        else FrameGen.setForGame(this@SessionActivity, appId.toString(), mode)
        loadFrameGenFor(appId)
        readPrefs()
        applyFrameGen(force = true)
    }
    private val menuOnFrameGenReset: () -> Unit = {
        val appId = frameGenTargetGameId()

        if (appId == null) FrameGen.clearGlobal(this@SessionActivity)
        else FrameGen.clearGame(this@SessionActivity, appId.toString())
        loadFrameGenFor(appId)
        readPrefs()
        applyFrameGen(force = true)
    }
    private val menuOnLsfgFlowScale: () -> Unit = { applyFrameGen(force = true) }
    private val menuOnAirTriggers: (Boolean) -> Unit = { on -> AirTriggerPrefs.setEnabled(this@SessionActivity, on); refreshAirTriggers() }
    private val menuOnAirTriggerButton: (AirTrigger, String) -> Unit = { trigger, id ->
        AirTriggerPrefs.setButton(this@SessionActivity, primaryInputLayout?.id.orEmpty(), trigger, id)
        refreshAirTriggers()
    }
    private val menuOnAirTriggerAction: (AirTrigger, com.droiddeck.launcher.input.AirTriggerAction) -> Unit = { trigger, action ->
        AirTriggerPrefs.setAction(this@SessionActivity, primaryInputLayout?.id.orEmpty(), trigger, action)
        refreshAirTriggers()
    }
    private val menuOnAirTriggerRate: (AirTrigger, com.droiddeck.launcher.input.RapidFireRate) -> Unit = { trigger, rate ->
        AirTriggerPrefs.setRate(this@SessionActivity, primaryInputLayout?.id.orEmpty(), trigger, rate)
        refreshAirTriggers()
    }
    private val menuOnAirTriggerVibration: (Boolean) -> Unit = { on -> AirTriggerPrefs.setVibration(this@SessionActivity, on); refreshAirTriggers() }
    private val menuOnAirTriggerScreenLight: (Boolean) -> Unit = { on -> AirTriggerPrefs.setScreenLight(this@SessionActivity, on); refreshAirTriggers() }
    private val menuOnAirTriggerLed: (com.droiddeck.launcher.input.AirTriggerLed) -> Unit = { led ->
        AirTriggerPrefs.setLed(this@SessionActivity, led)
        if (airTriggersOpen) RedMagicAirTriggers.open(this@SessionActivity)
        refreshAirTriggers()
    }
    private val menuOnControllerOpacity: (Int) -> Unit = { percent ->
        ControllerPrefs.setOnScreenOpacity(this@SessionActivity, percent)
        controllerSettings = ControllerPrefs.read(this@SessionActivity)
        applyOnScreenOpacity()
    }
    private val menuOnPadType: (String) -> Unit = { id ->
        SessionPrefs.setSteamController(this@SessionActivity, id)
        updateSwitchProInput(id)
        com.droiddeck.launcher.session.SteamDeckPad.showPad(SessionPrefs.padType(id))
        com.droiddeck.launcher.input.FakeInputWriter.setPadType(SessionPrefs.padType(id))
        com.droiddeck.launcher.session.InputSysfsComponent.padTypeChanged(SessionPrefs.padType(id))
        padType = id
        onScreenControls?.reload()
        applyUnfoldedControls()
        unfoldedPanel?.reload()
        bottomInputControls?.reload()
    }
    private val menuOnBackHold: (Boolean) -> Unit = { on ->
        SessionPrefs.setBackHold(this@SessionActivity, on)
        backHold = on
    }
    private val menuOnDockedMenuController: (Boolean) -> Unit = { on ->
        SessionPrefs.setDockedMenuController(this@SessionActivity, on)
        dockedMenuController = on
        if (!on && drawerDocked) drawerControllerActive = false
    }
    private val menuOnBackDoubleTapMs: (Int) -> Unit = { ms ->
        SessionPrefs.setBackDoubleTapMs(this@SessionActivity, ms)
        backDoubleTapMs = ms
    }
    private val menuOnBackActionsInverted: (Boolean) -> Unit = { inverted ->
        SessionPrefs.setBackActionsInverted(this@SessionActivity, inverted)
        backActionsInverted = inverted
    }
    private val menuOnLowLatency: (Boolean) -> Unit = { on ->
        SessionPrefs.setLowLatency(this@SessionActivity, on)
        lowLatency = on
        applyLowLatency()
    }
    private val menuOnEvdevMouse: (Boolean) -> Unit = { on ->
        SessionPrefs.setEvdevMouse(this@SessionActivity, on)
        evdevMouseOn = on
        if (on) { if (programLocksPointer()) openEvdevMouse() } else releaseEvdevMouse()
    }
    private val menuOnDirectCursor: (Boolean) -> Unit = { on ->
        SessionPrefs.setDirectCursor(this@SessionActivity, on)
        directCursorOn = on
        if (!on && directTouchCursorHidden()) cursorVisible = false
    }
    private val menuOnOsc: (String) -> Unit = { v ->
        SessionPrefs.setOscMode(this@SessionActivity, v)
        readPrefs()
        updateOnScreenControls()
        if (v == SessionPrefs.OSC_STEAM_TOUCH && com.droiddeck.launcher.input.SteamTouchDevice.current == null)
            Toast.makeText(this@SessionActivity, R.string.osc_style_next_session, Toast.LENGTH_LONG).show()
    }
    private val menuOnSuspendPolicy: (String) -> Unit = { policy ->
        SessionPrefs.setSuspendPolicy(this@SessionActivity, SessionState.mode, policy)
        suspendPolicy = policy
        SessionService.suspendPolicyChanged(this@SessionActivity)
    }
    private val menuOnSteamDownloadsInBackground: (Boolean) -> Unit = { enabled ->
        SessionPrefs.setSteamDownloadsInBackground(this@SessionActivity, enabled)
        steamDownloadsInBackground = enabled
        SessionService.suspendPolicyChanged(this@SessionActivity)
    }

    @androidx.compose.runtime.Composable
    private fun SessionMenu(
        docked: Boolean,
        effectsEditorProfileId: String?,
        effectsEditorTarget: String?,
    ) {
        val effectsTargets = screenEffectsTargetOptions()
        SessionDrawer(drawerOpen || (docked && drawerPinned), drawerPage, drawerControllerActive, onPageChange = { drawerPage = it }, docked = docked,
            backRequest = drawerBackRequests, onLayerChange = { drawerLayerOpen = it }, a = DrawerActions(
            steam = SessionState.mode == SessionService.MODE_STEAM,
            desktop = SessionState.mode == SessionService.MODE_DESKTOP,
            systemPowerVr = com.droiddeck.launcher.gpu.SystemVulkanDriver.usesDefault(
                SessionPrefs.linuxDriver(this@SessionActivity)),
            direct = noSteamSession(),
            title = if (SessionState.mode == SessionService.MODE_RUN)
                com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program) ?: getString(R.string.session_title_game) else null,
            isHomeApp = isHomeApp,
            androidApps = androidApps,
            hudOn = hudOn,
            hudConfig = hudConfig,
            gpuClockPin = gpuClockPin,
            upscaler = upscaler, upscaleSharpness = upscaleSharpness, upscaleFrameGenOrder = upscaleFrameGenOrder,
            effects = effects,
            // The selection as the list names it: a kept game entry may now be listed under its other id.
            screenEffectsTarget = SessionPrefs.listedScreenEffectsTarget(
                screenEffectsTarget, effectsTargets.map { it.first }),
            screenEffectsTargets = effectsTargets,
            screenEffectsCanDelete = screenEffectsProfileRevision.let {
                screenEffectsProfileIdForTarget(screenEffectsTarget)?.let {
                SessionPrefs.hasScreenEffectsOverride(this@SessionActivity, it) ||
                    SessionPrefs.hasScreenEffectsUpscalerOverride(this@SessionActivity, it)
                }
            } == true,
            screenEffectsAppliesToLiveOutput = screenEffectsUpscalerTargetAppliesToLiveOutput(screenEffectsTarget) &&
                screenEffectsTargetAppliesToLiveOutput(screenEffectsTarget),
            cardboard = cardboard,
            cardboardSensor = hasRotationSensor,
            onCardboard = menuOnCardboard,
            onCardboardRecenter = { headTracker?.recenter() },
            glassesPresent = glasses.present,
            glassesOutput = glassesOutputActive,
            onGlassesRecenter = menuOnGlassesRecenter,
            steamVr = steamVrStatus,
            steamVrPercent = steamVrPercent,
            immersiveSteamVr = com.droiddeck.launcher.xr.XrPlatform.current(this@SessionActivity) !=
                com.droiddeck.xr.XrPlatform.NONE,
            onSteamVr = { action -> steamVrAction(action) },
            textureAnisotropy = if (drawerGameProfileId == null) textureAnisotropy else drawerTextureAnisotropy,
            textureLodBias = if (drawerGameProfileId == null) textureLodBias else drawerTextureLodBias,
            frameGen = frameGen,
            // The immersive view switches frame generation off by itself (onXrActive()).
            liveFrameGen = liveFrameGen.takeUnless { drawerXr },
            frameGenTargetGameId = frameGenTargetGameId()?.toString(),
            frameGenTargetGameName = when {
                !drawerGameProfileFollowState.followsSteam ->
                    drawerGameProfileRefresh.data?.profiles
                        ?.firstOrNull { it.first == frameGenTargetGameId() }?.second
                SessionState.mode == SessionService.MODE_STEAM -> frameGenActiveGameName
                SessionState.mode == SessionService.MODE_RUN ->
                    com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program)
                else -> drawerGameProfileRefresh.data?.profiles
                    ?.firstOrNull { it.first == frameGenTargetGameId() }?.second
            },
            hasGameOverride = frameGenHasGameOverride,
            lossless = lossless,
            oscMode = oscMode, suspendPolicy = suspendPolicy,
            steamDownloadsInBackground = steamDownloadsInBackground, diskSpill = diskSpill, touchMode = touchMode,
            micAvailable = SessionState.micAvailable && !SessionState.suspended,
            micEnabled = SessionState.micEnabled,
            onMicEnabled = { SessionService.setMicEnabled(this@SessionActivity, it) },
            touchAuto = getString(if (usingTouchpad()) R.string.session_touch_auto_touchpad else R.string.session_touch_auto_direct),
            pen = penSettings.takeIf { penSeen },
            onPen = menuOnPen,
            onPenPalm = menuOnPenPalm,
            fexPreset = fexPreset,
            secondScreenMode = secondScreenMode,
            secondScreenNone = !bottomOutputActive && !dockDrawer(),
            dualScreenMode = dualScreenSessionMode,
            onDualScreenMode = ::chooseDualScreenSessionMode,
            gameOnBottom = bottomOutputActive,
            gameSwapAvailable = bottomSwapAvailable,
            gameSwapBuiltIn = !::displayManager.isInitialized || displayManager.getDisplay(selectedSecondScreenDisplay)
                ?.let(com.droiddeck.launcher.input.DualScreen::builtIn) ?: true,
            onGameOnBottom = { on -> drawerOpen = false; putGameOnBottom(on) },
            sessionPanelsAvailable = true,
            desktopAvailable = com.droiddeck.launcher.session.BottomDesktop.available(),
            secondScreenDisplays = secondScreenDisplays,
            selectedSecondScreenDisplay = selectedSecondScreenDisplay,
            onHud = menuOnHud,
            onHudOnlyDuringGame = menuOnHudOnlyDuringGame,
            onGpuClockPin = menuOnGpuClockPin,
            onRedmagicMode = menuOnRedmagicMode,
            onHudSetting = menuOnHudSetting,
            onHudOrder = menuOnHudOrder,
            onHudReset = menuOnHudReset,
            onHudOrderReset = menuOnHudOrderReset,
            onHudExport = { exportHudDiagnostics() },
            gameZoomAvailable = SessionState.running,
            gameZoom = gameZoom,
            onGameZoom = menuOnGameZoom,
            picturePosition = picturePosition,
            onPicturePosition = menuOnPicturePosition,
            integerScaling = integerScaling,
            onIntegerScaling = menuOnIntegerScaling,
            onUpscaler = { m -> editUpscaler(m, effectsEditorTarget, effectsEditorProfileId) },
            onPresetUpscaler = { m -> presetUpscaler(m, effectsEditorTarget, effectsEditorProfileId) },
            onUpscaleSharpness = menuOnUpscaleSharpness,
            onUpscaleFrameGenOrder = menuOnUpscaleFrameGenOrder,
            onEffects = { e -> editEffects(e, docked, effectsEditorTarget, effectsEditorProfileId) },
            onScreenEffectsTarget = ::selectScreenEffectsTarget,
            onScreenEffectsReset = {
                val target = effectsEditorTarget ?: screenEffectsTarget
                val profileStillMatches = target != SCREEN_EFFECTS_TARGET_AUTO ||
                    SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity) == effectsEditorProfileId
                if (target == screenEffectsTarget && profileStillMatches) {
                    resetScreenEffectsTarget(target)
                }
            },
            onScreenEffectsDelete = {
                val target = effectsEditorTarget ?: screenEffectsTarget
                val profileStillMatches = target != SCREEN_EFFECTS_TARGET_AUTO ||
                    SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity) == effectsEditorProfileId
                if (target == screenEffectsTarget && profileStillMatches) {
                    deleteScreenEffectsTarget(target)
                }
            },
            onScreenEffectsProfilesRefresh = menuOnScreenEffectsProfilesRefresh,
            onTextureAnisotropy = menuOnTextureAnisotropy,
            onTextureLodBias = menuOnTextureLodBias,
            fpsLimit = fpsLimit,
            onFpsLimit = menuOnFpsLimit,
            cornerTap = rememberDrawerCornerTap(),
            onCornerTap = menuOnCornerTap,
            blackFrameInsertion = blackFrameInsertion,
            blackFrameInsertionAvailable = blackFrameInsertion || blackFrameInsertionAvailable(),
            onBlackFrameInsertion = menuOnBlackFrameInsertion,
            hdr = hdrWanted,
            hdrAvailable = hdrAvailable,
            onHdr = menuOnHdr,
            onFrameGenPick = menuOnFrameGenPick,
            onFrameGenReset = menuOnFrameGenReset,
            onLsfgFlowScale = menuOnLsfgFlowScale,
            onKeyboard = menuOnKeyboard.takeIf { auraMenuPresentation == null },
            onHardwareKeyboard = ::togglePcKeyboard,
            onDesktopKeyboard = menuOnDesktopKeyboard,
            wowChatShown = com.droiddeck.launcher.ui.WowChat.isWow(AgentGuest.gameProgram),
            wowChat = wowChat.remembered,
            onWowChat = wowChat::choose,
            controller = controllerSettings,
            airTriggers = airTriggerMenu,
            onAirTriggers = menuOnAirTriggers,
            onAirTriggerButton = menuOnAirTriggerButton,
            onAirTriggerAction = menuOnAirTriggerAction,
            onAirTriggerRate = menuOnAirTriggerRate,
            onAirTriggerVibration = menuOnAirTriggerVibration,
            onAirTriggerScreenLight = menuOnAirTriggerScreenLight,
            onAirTriggerLed = menuOnAirTriggerLed,
            onControllerSize = menuOnControllerSize,
            onControllerOpacity = menuOnControllerOpacity,
            onRumble = menuOnRumble,
            onSteamMenu = if (SessionState.mode == SessionService.MODE_STEAM) ({ sendSteamGuide() }) else null,
            onQam = if (SessionState.mode == SessionService.MODE_STEAM) ({ triggerSteamQam() }) else null,
            controllerConnected = padConnected,
            achievementsGame = achievementsInFront?.game,
            achievementsTitle = achievementsInFront?.title,
            achievementsProgress = achievementsInFront?.progress,
            padType = if (SessionState.mode == SessionService.MODE_STEAM && SessionState.deckPad) padType else null,
            onPadType = menuOnPadType,
            onSwitchProInput = { updateSwitchProInput(padType) },
            backHold = backHold,
            onBackHold = menuOnBackHold,
            dockedMenuController = dockedMenuController,
            onDockedMenuController = menuOnDockedMenuController,
            backActionsInverted = backActionsInverted,
            backDoubleTapMs = backDoubleTapMs,
            onBackDoubleTapMs = menuOnBackDoubleTapMs,
            onBackActionsInverted = menuOnBackActionsInverted,
            lowLatency = lowLatency,
            onLowLatency = menuOnLowLatency,
            evdevMouse = evdevMouseOn,
            onEvdevMouse = menuOnEvdevMouse,
            directCursor = directCursorOn,
            onDirectCursor = menuOnDirectCursor,
            onOsc = menuOnOsc,
            onSuspendPolicy = menuOnSuspendPolicy,
            onSteamDownloadsInBackground = menuOnSteamDownloadsInBackground,
            onDiskSpill = menuOnDiskSpill,
            onTouch = menuOnTouch,
            onInputSettings = menuOnInputSettings,
            onInputSelection = menuOnInputSelection,
            inputGame = inputGameKey()?.let { it to inputGameName() },
            gameDeadZone = gameDeadZone,
            onGameDeadZone = menuOnGameDeadZone,
            gesturesForGame = com.droiddeck.launcher.ui.gesturesBelongToOneGame(gestureGame),
            onEditButtons = { openInputEditor(InputRole.PHYSICAL) },
            onEditLayout = when {
                oscMode == SessionPrefs.OSC_NEVER -> null
                oscMode == SessionPrefs.OSC_STEAM_TOUCH && SessionState.mode == SessionService.MODE_STEAM ->
                    if (steamTouchAvailable && onScreenButtonsVisible) ({ drawerOpen = false; steamTouchControls?.startEditing() }) else null
                else -> ({ openInputEditor(InputRole.PRIMARY) })
            },
            onGestureSettings = menuOnGestureSettings,
            touchActive = drawerTouchMode(),
            directHoldBehavior = directHoldBehavior,
            onDirectHoldBehavior = menuOnDirectHoldBehavior,
            relativeMouseMode = relativeMouseMode,
            onRelativeMouseMode = menuOnRelativeMouseMode,
            onFexPreset = menuOnFexPreset,
            onSelectMenuMode = ::pickMenuMode,
            onSecondScreenMode = { mode ->
                if (docked) drawerOpen = false
                pickSecondScreenMode(mode)
            },
            onSecondScreenDisplay = ::selectSecondScreenDisplay,
            onLaunchAndroidApp = ::launchAndroidApp,
            pipSupported = com.droiddeck.launcher.session.SessionPipController.supported(this@SessionActivity),
            pipAutoEnter = pipAutoEnter,
            onPip = { pip.enter() },
            onPause = ::pauseNow,
            paused = SessionState.suspended || SessionState.manualPause,
            snapshotsOn = SessionState.snapshotsOn,
            savingSnapshot = SessionState.savingSnapshot,
            onSaveToStorage = ::freezeSession,
            onResume = { SessionService.resume(this@SessionActivity) },
            fullscreenMode = sessionFullscreenMode,
            onFullscreenMode = menuOnFullscreenMode,
            orientation = sessionOrientation,
            onOrientation = menuOnOrientation,
            onPipAutoEnter = menuOnPipAutoEnter,
            unfoldedControls = unfoldedControls,
            onUnfoldedControls = ::chooseUnfoldedControls,
            deckPanel = unfoldedDeckPanel,
            onDeckPanel = ::selectDeckPanel,
            adaptiveSticks = adaptiveSticks.takeIf {
                unfoldedPanel != null || oscMode != SessionPrefs.OSC_NEVER && oscMode != SessionPrefs.OSC_STEAM_QAM && !steamTouchInUse
            },
            onAdaptiveSticks = menuOnAdaptiveSticks,
            directController = directController,
            onDirectController = menuOnDirectController,
            showFloatingSteamControls = SessionState.mode == SessionService.MODE_STEAM && SessionState.deckPad && unfoldedPanel == null &&
                oscMode != SessionPrefs.OSC_NEVER && oscMode != SessionPrefs.OSC_STEAM_QAM &&
                !steamTouchInUse && OnScreenLayout.supportsFloatingSteamControls(padType, primaryInputLayout),
            oscRearButtons = oscRearButtons,
            oscTrackpads = oscTrackpads,
            onOscRearButtons = menuOnOscRearButtons,
            onOscTrackpads = menuOnOscTrackpads,
            quickButtons = quickButtons.takeIf {
                unfoldedPanel != null || oscMode != SessionPrefs.OSC_NEVER && !steamTouchInUse
            }.orEmpty(),
            onQuickButton = menuOnQuickButton,
            unfoldedControlsWithController = unfoldedControlsWithController,
            onUnfoldedControlsWithController = ::chooseUnfoldedControlsWithController,
            onBackground = menuOnBackground,
            onShareLogs = menuOnShareLogs,
            onStop = menuOnStop,
            onStopFrom = { onScreen ->
                if (drawerXr) leaveXrMenu() else {
                    drawerOpen = false
                    if (onScreen == null || com.droiddeck.launcher.ui.Motion.scale == 0f || quitFrom != null) {
                        if (quitFrom == null) { SessionService.stop(this@SessionActivity); finish() }
                    } else {
                        val at = IntArray(2).also { sessionOverlay.getLocationOnScreen(it) }
                        quitFrom = onScreen.translate(-at[0].toFloat(), -at[1].toFloat())
                    }
                }
            },
            onClose = ::closeSessionMenu,
            onDismissScreen = if (auraMenuPresentation != null) ::closeSessionMenu
                else if (docked && !drawerXr) ({ selectSecondScreenMode(SecondScreenMode.NONE) }) else null,
            components = drawerComponents,
            onComponentsRefresh = {
                refreshDrawerComponents()
                drawerComponentMenu.refreshComponentCatalog(force = false)
            },
            componentCatalog = drawerComponentMenu.compCatalog,
            componentCatalogAt = drawerComponentMenu.compCatalogAt,
            componentCatalogChecking = drawerComponentMenu.compChecking,
            componentDownloads = drawerComponentMenu.compDownloads,
            componentDownloadRevision = drawerComponentMenu.compDownloadRevision,
            onComponentCatalogRefresh = { drawerComponentMenu.refreshComponentCatalog() },
            onComponentDownload = drawerComponentMenu::downloadComponent,
            gameProfiles = drawerGameProfileRefresh.data?.profiles.orEmpty(),
            selectedGameProfileId = drawerGameProfileId,
            selectedGameProfile = drawerGameProfileRefresh.data
                ?.takeIf { it.selectedAppId == drawerGameProfileId }?.profile,
            gameProfilesLoaded = drawerGameProfileRefresh.loaded,
            gameProfileRefreshFailed = drawerGameProfileRefresh.failed,
            onSelectedGameProfile = ::selectDrawerGameProfile,
            onGameProfilesPageOpened = {
                drawerGameProfileFollowState.resumeFollowingSteam()
                drawerGameInventoryRevision++
            },
            onSelectedGameProfileRefresh = ::refreshDrawerGameProfile,
            gameFexPresetSaving = drawerGameFexPresetSaving,
            onGameFexPreset = ::setDrawerGameFexPreset,
            gameNoSteamSaving = drawerGameNoSteamSaving,
            onGameNoSteam = ::setDrawerGameNoSteam,
            gameLocaleSaving = drawerGameLocaleSaving,
            onGameLocale = ::setDrawerGameLocale,
            onComponentSwap = { pid, comp, value -> swapDrawerComponent(pid, comp, value) },
            onGameComponent = ::setDrawerGameComponent,
            defaultProtonId = drawerDefaultProton,
            onDefaultProton = ::chooseDrawerDefaultProton,
            onGameProton = ::setDrawerGameProton,
        ))
    }

    private fun editUpscaler(m: Int, effectsEditorTarget: String?, effectsEditorProfileId: String?) {
        val target = effectsEditorTarget ?: screenEffectsTarget
        val activeProfileId =
            SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity)

        if (target == SCREEN_EFFECTS_TARGET_AUTO &&
            activeProfileId != effectsEditorProfileId) {
            Log.w(TAG, "Screen effects profile changed while editing; discarding stale upscaler edit")
            observedScreenEffectsProfileId = activeProfileId
            val activeEffects = SessionPrefs.screenEffects(this@SessionActivity, activeProfileId)
            val activeUpscaler = SessionPrefs.screenEffectsUpscaler(this@SessionActivity, activeProfileId)
            effects = activeEffects
            upscaler = activeUpscaler
            activeEffects.push(activeUpscaler)
        } else {
            val profileId = screenEffectsProfileIdForTarget(target)
            SessionPrefs.setScreenEffectsUpscaler(this@SessionActivity, profileId, m)
            screenEffectsProfileRevision++

            if (target == screenEffectsTarget) {
                upscaler = m
                if (screenEffectsUpscalerTargetAppliesToLiveOutput(target)) {
                    val liveProfileId =
                        SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity)
                    val liveUpscaler =
                        SessionPrefs.screenEffectsUpscaler(this@SessionActivity, liveProfileId)
                    val liveEffects =
                        SessionPrefs.screenEffects(this@SessionActivity, liveProfileId)
                    WaylandCompositor.nativeSetUpscaler(liveUpscaler)
                    WaylandCompositor.nativeSetLookName(
                        ScreenEffectLooks.match(liveEffects, liveUpscaler)?.name
                    )
                    liveEffects.push(liveUpscaler)
                }
            }
        }
    }

    private fun presetUpscaler(m: Int, effectsEditorTarget: String?, effectsEditorProfileId: String?) {
        val target = effectsEditorTarget ?: screenEffectsTarget
        val activeProfileId = if (target == SCREEN_EFFECTS_TARGET_AUTO) {
            SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity)
        } else null

        if (target == SCREEN_EFFECTS_TARGET_AUTO &&
            activeProfileId != effectsEditorProfileId) {
            Log.w(TAG, "Screen effects profile changed while editing; discarding stale upscaler edit")
            observedScreenEffectsProfileId = activeProfileId
            val activeEffects = SessionPrefs.screenEffects(this@SessionActivity, activeProfileId)
            effects = activeEffects
            activeEffects.push(upscaler)
        } else {
            val profileId = screenEffectsProfileIdForTarget(target)
            SessionPrefs.setScreenEffectsUpscaler(this@SessionActivity, profileId, m)
            screenEffectsProfileRevision++
            if (target == screenEffectsTarget) {
                upscaler = m
                if (screenEffectsUpscalerTargetAppliesToLiveOutput(target)) {
                    val liveProfileId =
                        SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity)
                    val liveUpscaler =
                        SessionPrefs.screenEffectsUpscaler(this@SessionActivity, liveProfileId)
                    val liveEffects =
                        SessionPrefs.screenEffects(this@SessionActivity, liveProfileId)
                    WaylandCompositor.nativeSetUpscaler(liveUpscaler)
                    WaylandCompositor.nativeSetLookName(
                        ScreenEffectLooks.match(liveEffects, liveUpscaler)?.name
                    )
                    liveEffects.push(liveUpscaler)
                }
            }
        }
    }

    private fun editEffects(e: ScreenEffects, docked: Boolean, effectsEditorTarget: String?, effectsEditorProfileId: String?) {
        if (drawerOpen || (docked && drawerPinned)) {
            val editorTarget = effectsEditorTarget ?: screenEffectsTarget
            if (editorTarget != screenEffectsTarget) {
                syncScreenEffectsTarget(screenEffectsTarget)
            } else if (editorTarget == SCREEN_EFFECTS_TARGET_AUTO) {
                val activeProfileId =
                    SessionPrefs.activeScreenEffectsProfileId(this@SessionActivity)
                if (activeProfileId != effectsEditorProfileId) {
                    Log.w(TAG, "Screen effects profile changed while editing; discarding stale edit")
                    observedScreenEffectsProfileId = activeProfileId
                    val activeEffects = SessionPrefs.screenEffects(this@SessionActivity, activeProfileId)
                    effects = activeEffects
                    activeEffects.push(upscaler)
                } else {
                    SessionPrefs.setScreenEffects(this@SessionActivity, activeProfileId, e)
                    observedScreenEffectsProfileId = activeProfileId
                    effects = e
                    e.push(upscaler)
                }
            } else if (effectsEditorTarget != null &&
                screenEffectsProfileIdForTarget(editorTarget) != effectsEditorProfileId) {
                // The entry now stands for another profile than the one these controls show (the running game's other
                // id came or went): reload them instead of saving what they showed.
                Log.w(TAG, "Screen effects entry changed profile while editing; discarding stale edit")
                syncScreenEffectsTarget(editorTarget)
            } else {
                val profileId = screenEffectsProfileIdForTarget(editorTarget)
                SessionPrefs.setScreenEffects(this@SessionActivity, profileId, e)
                effects = e
                if (screenEffectsTargetAppliesToLiveOutput(editorTarget)) {
                    val upscalerAppliesToLiveOutput =
                        screenEffectsUpscalerTargetAppliesToLiveOutput(editorTarget)
                    val liveUpscaler = if (upscalerAppliesToLiveOutput) {
                        SessionPrefs.screenEffectsUpscaler(
                            this@SessionActivity,
                            screenEffectsProfileIdForTarget(editorTarget)
                        )
                    } else {
                        SessionPrefs.screenEffectsUpscaler(
                            this@SessionActivity,
                            currentScreenEffectsProfileId()
                        )
                    }
                    e.push(liveUpscaler)
                }
            }
        }
    }

    private fun refreshHomeApp() {
        isHomeApp = HomeApp.isDefault(this)
        androidApps = if (isHomeApp) HomeApp.launchableApps(this) else emptyList()
    }

    private fun sendSteamGuide() {
        if (!dockedTouchOnly || auraMenuPresentation != null) closeSessionMenu()
        padBridge?.triggerSteamMenu()
    }

    @androidx.compose.runtime.Composable
    private fun GlassesPhonePanel(glasses: com.droiddeck.launcher.glasses.GlassesState, vr: Boolean, headTracking: Boolean) {
        val battery by androidx.compose.runtime.produceState<String?>(null) {
            while (true) {
                val b = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
                val level = b?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = b?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
                val tenths = b?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
                value = if (level < 0) null else getString(R.string.glasses_phone_battery, level * 100 / scale.coerceAtLeast(1), tenths / 10)
                kotlinx.coroutines.delay(30_000)
            }
        }
        val pads = com.droiddeck.launcher.input.VrControllers.settings.collectAsState().value
        com.droiddeck.launcher.ui.GlassesPhonePanel(glasses.model, battery, com.droiddeck.launcher.ui.GlassesPhoneActions(
            onRecenter = if (headTracking) ({ headTracker?.recenter() }) else null,
            onRecenterJoyCons = if (vr && glasses.usesSpatialControllers(glassesSettings) && glassesSettings.joyConTracking)
                joyConVr?.let { { it.recenter() } } else null,
            onSteamVrMenu = if (vr && SessionState.mode == SessionService.MODE_STEAM) ({ sendSteamGuide() }) else null,
            onSwitchSticks = if (vr && pads.emulate != com.droiddeck.launcher.input.VrControllers.Emulate.OFF) ({ switchVrSticks() }) else null,
            controllers = getString(when (pads.emulate) {
                com.droiddeck.launcher.input.VrControllers.Emulate.OFF -> R.string.vr_controllers_off
                com.droiddeck.launcher.input.VrControllers.Emulate.INDEX -> R.string.vr_controllers_index
                com.droiddeck.launcher.input.VrControllers.Emulate.TOUCH -> R.string.vr_controllers_touch
                com.droiddeck.launcher.input.VrControllers.Emulate.VIVE -> R.string.vr_controllers_vive
            }),
            onNextControllers = if (vr) ({
                val all = com.droiddeck.launcher.input.VrControllers.Emulate.entries
                com.droiddeck.launcher.input.VrControllers.setEmulate(this, all[(pads.emulate.ordinal + 1) % all.size])
            }) else null,
            onKeyboard = { togglePrimaryKeyboard() },
            onSessionMenu = { drawerOpen = true },
            onStopSteamVr = if (vr) ({ leaveXrMenu(); steamVrAction("stop") }) else null,
            brightness = glasses.brightness,
            brightnessMax = glasses.brightnessMax,
            onBrightness = if (glasses.canControl && glasses.hardwareControls) Glasses::setBrightness else null,
        ))
    }

    private fun switchVrSticks() {
        padBridge?.triggerVrStickSwitch()
    }

    private fun triggerSteamQam() {
        if (!dockedTouchOnly || auraMenuPresentation != null) closeSessionMenu()
        padBridge?.triggerQam()
    }

    private fun closeAchievements() {
        achievementsOpen = false
        reopenAuraSessionMenu()
    }

    private fun resolveAchievementsInFront(): AchievementsInFront? {
        if (!SessionState.running || SessionState.mode != SessionService.MODE_STEAM) return null
        val snapshot = AgentGuest.focus(this) ?: return null
        val games = LibraryCache.load(this)
        val byKey = games.mapNotNull { g -> g.profileKey.toLongOrNull()?.let { it to g } }.toMap()
        val windows = snapshot.optJSONArray("focusableApps")?.let { list -> List(list.length()) { list.optLong(it) } }.orEmpty()
        val focusedId = snapshot.optLong("focusedApp").takeUnless { snapshot.isNull("focusedApp") }
        val appId = com.droiddeck.launcher.session.SessionAchievementGame.activeAppId(focusedId, windows, byKey.keys) ?: return null
        val focused = byKey[appId] ?: return null
        val store = Store.byId(focused.source) ?: return null
        val id = focused.storeId ?: return null
        val source = StoreAchievements.forSource(store.id) ?: return null
        val sidecar = StoreGameSidecar.find(this, store, id) ?: return null
        val game = StoreAchievements.Game.of(sidecar)
        val list = source.cached(this, game) ?: (source.fetch(this, game) as? StoreAchievements.Result.Found)?.list ?: return null
        if (list.isEmpty()) return null
        return AchievementsInFront(game, sidecar.title, list.count { it.unlocked } to list.size)
    }

    private fun togglePcKeyboard() {
        pcKeyboardForField = false
        drawerOpen = false
        if (com.droiddeck.launcher.session.xr.XrPanels.toggleGameKeyboard(pc = true)) return
        setPcKeyboardVisible(!pcKeyboardOpen)
    }

    private fun setPcKeyboardVisible(open: Boolean) {
        if (open == pcKeyboardOpen) return
        if (open) {
            drawerOpen = false
            if (com.droiddeck.launcher.session.xr.XrPanels.showGameKeyboard(pc = true)) return
            hidePrimaryKeyboard()
            onScreenControls?.releaseAll()
            bottomInputControls?.releaseAll()
        }
        pcKeyboardOpen = open
    }

    private fun openDesktopKeyboardFromButton() {
        pcKeyboardForField = false
        if (SessionPrefs.desktopKeyboard(this) == DesktopKeyboard.ANDROID) showPrimaryKeyboard()
        else setPcKeyboardVisible(true)
    }

    private fun showPrimaryKeyboard() {
        pendingFieldKeyboard = false
        fieldKeyboardOnPrimary = false
        if (com.droiddeck.launcher.session.xr.XrPanels.showGameKeyboard(pc = false)) return
        keyboard?.show()
    }

    private fun togglePrimaryKeyboard() {
        pendingFieldKeyboard = false
        fieldKeyboardOnPrimary = false
        if (com.droiddeck.launcher.session.xr.XrPanels.toggleGameKeyboard(pc = false)) return
        keyboard?.toggle()
    }

    private fun hidePrimaryKeyboard() {
        pendingFieldKeyboard = false
        fieldKeyboardOnPrimary = false
        keyboard?.hide()
    }

    private fun onPrimaryImeChanged(visible: Boolean) {
        if (visible) fieldKeyboardImeShown = true
        else if (fieldKeyboardImeShown) {
            fieldKeyboardImeShown = false
            fieldKeyboardOnPrimary = false
            if (resumed) reopenAuraSessionMenu()
        }
        updateDesktopKeyboardButton()
    }

    private fun dismissFieldKeyboard() {
        pendingFieldKeyboard = false
        if (fieldKeyboardOnPrimary) hidePrimaryKeyboard()
    }

    private fun onScreenOpacityAlpha() = ControllerPrefs.onScreenOpacity(this) / 100f

    private fun applyOnScreenOpacity() {
        val alpha = onScreenOpacityAlpha()
        onScreenControls?.alpha = alpha
        bottomInputControls?.alpha = alpha
        unfoldedColumn?.alpha = alpha
        swappedInputSurface?.alpha = alpha
        secondScreenPresentation?.controlsView?.alpha = alpha
        steamTouchControls?.let { it.alpha = if (it.isEditing) 1f else alpha }
    }

    private fun updateControllerPrefs(change: () -> Unit) {
        change()
        controllerSettings = ControllerPrefs.read(this)
        onScreenControls?.reload()
        bottomInputControls?.reload()
        unfoldedPanel?.reload()
    }

    private fun performBackAction(double: Boolean) {
        val isSteam = SessionState.mode == SessionService.MODE_STEAM
        val opensQam = isSteam && (double xor backActionsInverted)
        if (opensQam) triggerSteamQam() else if (!dockedTouchOnly) {
            toggleSessionMenu()
            backTapOpenedDrawer = drawerOpen && !double
        }
    }

    private fun handleHomeGuideIntent(incoming: Intent?) {
        if (incoming?.action != SessionService.ACTION_HOME_GUIDE) return
        incoming.action = null
        setIntent(incoming)
        if (SessionState.suspended) SessionService.resume(this)
        else if (SessionState.running && SessionState.mode == SessionService.MODE_STEAM) sendSteamGuide()
    }


    private fun refreshDrawerComponents() {
        Thread({
            val applied = runCatching { ComponentsManager.applyQueued(this) }.getOrDefault(emptyList())
            val snap = runCatching { ComponentsManager.snapshot(this) }.getOrNull()
            val chosen = snap?.let { s -> runCatching { ProtonDefault.selectedId(this, s.protons.map { it.proton }) }.getOrNull() }
            uiHandler.post {
                drawerComponents = snap
                drawerDefaultProton = chosen
                if (applied.isNotEmpty()) android.widget.Toast.makeText(this, getString(R.string.main_applied, applied.joinToString(", ")), android.widget.Toast.LENGTH_LONG).show()
            }
        }, "drawer-components").start()
    }

    private fun frameGenTargetGameId(): Long? {
        if (!drawerGameProfileFollowState.followsSteam) {
            return drawerGameProfileId
        }
        if (SessionState.mode == SessionService.MODE_RUN) {
            return (
                SessionState.gameId?.toLongOrNull()
                    ?: intent.getStringExtra(SessionService.EXTRA_GAME_ID)?.toLongOrNull()
            )
        }
        if (SessionState.mode == SessionService.MODE_STEAM) {
            return frameGenActiveGameId
        }
        return drawerGameProfileId
    }

    private fun loadFrameGenFor(appId: Long?) {
        val profileId = appId?.toString()
        frameGen = FrameGen.mode(this, profileId)
        frameGenHasGameOverride = appId?.let {
            FrameGen.hasGameOverride(this, it.toString())
        } == true
    }

    private fun selectDrawerGameProfile(appId: Long?) {
        drawerGameProfileFollowState.selectManually()
        drawerGameProfileSelectionMade = true
        drawerGameProfileId = appId
        loadFrameGenFor(frameGenTargetGameId())
        drawerGameProfileRefresh = drawerGameProfileRefresh.retrying()
        readDrawerTextureFiltering(appId)
        refreshDrawerGameProfile()
    }

    private fun readDrawerTextureFiltering(appId: Long?) {
        val choice = appId?.let { SessionPrefs.gameTextureFiltering(this, it.toString()) }
        drawerTextureAnisotropy = choice?.anisotropy
        drawerTextureLodBias = choice?.lodBias
    }

    private fun refreshDrawerGameProfile() {
        val refresh = DrawerGameProfileRefresh(
            drawerGameProfileFollowState.followsSteam,
            drawerGameProfileId,
            drawerGameInventoryRevision,
        )
        if (!drawerGameProfileRefreshes.submit(refresh)) return
        Thread({
            var request = drawerGameProfileRefreshes.takeLatest()
            while (request != null) {
                val current = request
                val result = resolveDrawerGameProfileRefresh(current.value)
                uiHandler.post {
                    if (!drawerGameProfileRefreshes.isLatest(current)) return@post
                    applyDrawerGameProfileRefresh(current.value, result)
                }
                request = drawerGameProfileRefreshes.takeLatest()
            }
        }, "drawer-game-profile").start()
    }

    private fun resolveDrawerGameProfileRefresh(
        refresh: DrawerGameProfileRefresh,
    ): DrawerGameProfileResult {
        return try {
            val games = drawerGameInventory.get(refresh.inventoryRevision) { Library.launchableGames(this) }
            val options = games.mapNotNull { game ->
                game.profileKey.toLongOrNull()?.let { it to game.name }
            }.sortedBy { it.second.lowercase() }
            val installedAppIds = options.mapTo(mutableSetOf()) { it.first }
            val selectedAppId = if (refresh.followsSteam) {
                val activeAppId = AgentGuest.activeSteamAppId(this, installedAppIds)
                val selectedSteamAppId = runCatching { AgentGuest.selectedSteamAppId(this) }
                AgentGuest.selectedOrActiveInstalledSteamAppId(selectedSteamAppId, activeAppId, installedAppIds)
                    ?: SessionState.gameId?.toLongOrNull()
                    ?: refresh.requestedAppId
            } else {
                refresh.requestedAppId
            }
            val profile = selectedAppId?.let { resolveDrawerGameProfile(it, games) }
            DrawerGameProfileResult(options, selectedAppId, profile)
        } catch (error: Exception) {
            DrawerGameProfileResult(emptyList(), refresh.requestedAppId, null, error)
        }
    }

    private fun applyDrawerGameProfileRefresh(
        refresh: DrawerGameProfileRefresh,
        result: DrawerGameProfileResult,
    ) {
        if (result.error != null) {
            if (!drawerGameProfileRefresh.failed) {
                Log.w(TAG, "Could not refresh the selected game profile", result.error)
            }
            drawerGameProfileRefresh = drawerGameProfileRefresh.failed()
            return
        }
        drawerGameProfileRefresh = drawerGameProfileRefresh.succeeded(result)
        if (refresh.followsSteam) {
            if (drawerGameProfileFollowState.followsSteam) {
                drawerGameProfileId = result.selectedAppId
                loadFrameGenFor(result.selectedAppId)
                readDrawerTextureFiltering(result.selectedAppId)
            }
        }
    }

    private fun resolveDrawerGameProfile(
        selectedAppId: Long,
        games: List<Library.SteamGame>,
    ): SelectedGameProfile? {
        val game = games.firstOrNull { it.profileKey == selectedAppId.toString() } ?: return null
        val snapshot = drawerComponents ?: ComponentsManager.snapshot(this)
        val protons = snapshot.protons.map { it.proton }
        val gameChoice = ProtonDefault.gameChoice(this, game.profileKey)
        return SelectedGameProfile.resolve(
            selectedAppId = selectedAppId,
            games = games,
            generalFexPreset = SessionPrefs.fexPreset(this),
            environment = GameEnvironmentStore.read(this),
            snapshot = snapshot,
            generalProtonId = ProtonDefault.selectedId(this, protons),
            gameProtonChoice = gameChoice,
            gameProtonId = ProtonDefault.gameSelectedId(this, game.profileKey, protons),
            gameComponents = ComponentsManager.gameComponents(this, game.profileKey),
            gameWindowsComponents = WinComponents.picks(this, game.profileKey),
            frameGenMode = FrameGen.mode(this, game.profileKey),
            frameGenInherited = !FrameGen.hasGameOverride(this, game.profileKey),
        )
    }

    private fun swapDrawerComponent(protonId: String, comp: String, value: String) {
        Thread({
            val message = runCatching {
                val snap = ComponentsManager.snapshot(this)
                val queued = snap.protons.firstOrNull { it.proton.id == protonId }?.components?.get(comp)?.queued
                val active = snap.protons.firstOrNull { it.proton.id == protonId }?.components?.get(comp)?.activeFile
                val build = snap.protons.firstOrNull { it.proton.id == protonId }?.proton?.version?.let(ComponentsManager::safeName)
                val current = active ?: "orig:$build"
                if (queued != null && value == current) {
                    ComponentsManager.cancelQueued(this, protonId, comp); getString(R.string.comp_swap_cancelled)
                } else if (value.startsWith("orig:")) ComponentsManager.restore(this, protonId, comp, value.removePrefix("orig:"))
                else ComponentsManager.swap(this, protonId, value)
            }.getOrElse { e -> getString(R.string.session_swap_failed, e.message ?: e.javaClass.simpleName) }
            uiHandler.post {
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                refreshDrawerComponents()
            }
        }, "drawer-components-swap").start()
    }

    private fun setDrawerGameComponent(appId: Long, comp: String, file: String?) {
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = runCatching {
                ComponentsManager.setGameComponent(this, appId.toString(), comp, file)
                getString(R.string.comp_game_saved_next, name)
            }.getOrElse { e ->
                getString(R.string.session_profile_save_failed, e.message ?: e.javaClass.simpleName)
            }
            uiHandler.post {
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                refreshDrawerComponents()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-component").start()
    }

    private fun chooseDrawerDefaultProton(protonId: String) {
        val proton = drawerComponents?.protons?.firstOrNull { it.proton.id == protonId }?.proton ?: return
        drawerDefaultProton = protonId
        Thread({
            val message = runCatching {
                when (ProtonDefault.request(this, proton)) {
                    ProtonDefault.Outcome.LIVE -> getString(R.string.comp_default_live, proton.name)
                    ProtonDefault.Outcome.NEXT_START -> getString(R.string.comp_default_next, proton.name)
                    ProtonDefault.Outcome.NOT_RUNNABLE -> getString(R.string.comp_default_not_runnable, proton.name)
                }
            }.getOrElse { e -> getString(R.string.comp_default_failed, e.message ?: e.javaClass.simpleName) }
            uiHandler.post {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerComponents()
                refreshDrawerGameProfile()
            }
        }, "drawer-default-proton").start()
    }

    private fun setDrawerGameProton(appId: Long, protonId: String?) {
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        val proton = protonId?.let { id -> drawerComponents?.protons?.firstOrNull { it.proton.id == id }?.proton ?: return }
        Thread({
            val message = runCatching {
                getString(
                    when (ProtonDefault.requestGame(this, appId.toString(), proton)) {
                        ProtonDefault.Outcome.LIVE -> R.string.comp_game_proton_live
                        ProtonDefault.Outcome.NEXT_START -> R.string.comp_game_proton_next
                        ProtonDefault.Outcome.NOT_RUNNABLE -> R.string.comp_game_proton_not_runnable
                    },
                    name,
                )
            }.getOrElse { e -> getString(R.string.session_profile_save_failed, e.message ?: e.javaClass.simpleName) }
            uiHandler.post {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-proton").start()
    }

    private fun setDrawerGameFexPreset(appId: Long, preset: String?) {
        if (drawerGameFexPresetSaving) return
        drawerGameFexPresetSaving = true
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = try {
                GameEnvironmentStore.setGameFexPreset(this, appId.toString(), preset)
                getString(R.string.comp_game_saved_next, name)
            } catch (error: Exception) {
                Log.w(TAG, "Could not save the game FEX preset for $appId", error)
                getString(R.string.session_profile_save_failed, error.message ?: error.javaClass.simpleName)
            }
            uiHandler.post {
                drawerGameFexPresetSaving = false
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-fex-preset").start()
    }

    private fun setDrawerGameNoSteam(appId: Long, on: Boolean) {
        if (drawerGameNoSteamSaving) return
        drawerGameNoSteamSaving = true
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = try {
                GameEnvironmentStore.setGameNoSteam(this, appId.toString(), on)
                getString(R.string.comp_game_saved_next, name)
            } catch (error: Exception) {
                Log.w(TAG, "Could not save Start without Steam for $appId", error)
                getString(R.string.session_profile_save_failed, error.message ?: error.javaClass.simpleName)
            }
            uiHandler.post {
                drawerGameNoSteamSaving = false
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-no-steam").start()
    }

    private fun syncActiveScreenEffectsProfile() {
        val profileId = SessionPrefs.activeScreenEffectsProfileId(this)
        observedScreenEffectsProfileId = profileId
        val activeEffects = SessionPrefs.screenEffects(this, profileId)
        val activeUpscaler = SessionPrefs.screenEffectsUpscaler(this, profileId)
        if (screenEffectsTarget == SCREEN_EFFECTS_TARGET_AUTO) {
            effects = activeEffects
            upscaler = activeUpscaler
        }
        WaylandCompositor.nativeSetUpscaler(activeUpscaler)
        activeEffects.push(activeUpscaler)
    }

    /**
     * The profile an effects editor showing [target] stands for, and so its key: the session's for Auto, none for
     * Global, and for a game entry its own or, when it is the running game under its other id, the session's. That
     * last one changes while the editor is open when focus detection publishes or drops the running game.
     */
    private fun screenEffectsEditorProfileId(target: String?): String? = target?.let(::screenEffectsProfileIdForTarget)

    private fun screenEffectsProfileIdForTarget(target: String): String? = when (target) {
        SCREEN_EFFECTS_TARGET_AUTO -> currentScreenEffectsProfileId()
        SCREEN_EFFECTS_TARGET_GLOBAL -> null
        else -> SessionPrefs.screenEffectsProfileForEntry(target, currentScreenEffectsProfileId())
    }

    private fun screenEffectsTargetOptions(): List<Pair<String, String>> {
        val installed = LibraryCache.load(this)
            .associate { it.gameIdString to it.name }
        val ids = linkedSetOf<String>()
        ids.addAll(installed.keys)
        SessionPrefs.screenEffectsProfileIds(this).forEach { saved ->
            if (saved.startsWith("game:")) {
                saved.removePrefix("game:").toULongOrNull()?.let { ids.add(it.toString()) }
            }
        }
        currentScreenEffectsProfileId()?.takeIf { it.startsWith("game:") }
            ?.removePrefix("game:")?.toULongOrNull()?.let { ids.add(it.toString()) }
        // An added game's two ids are one profile: list it once, under the library's id when it has one.
        val listed = SessionPrefs.distinctScreenEffectsGameIds(ids)

        return buildList {
            add(SCREEN_EFFECTS_TARGET_AUTO to getString(R.string.screen_effects_target_auto))
            add(SCREEN_EFFECTS_TARGET_GLOBAL to getString(R.string.frame_gen_scope_global))
            listed.sortedBy { installed[it]?.lowercase() ?: it }.forEach { id ->
                add("game:$id" to (installed[id] ?: getString(R.string.game_env_profile, id)))
            }
        }
    }

    private fun screenEffectsUpscalerTargetAppliesToLiveOutput(target: String): Boolean {
        if (target == SCREEN_EFFECTS_TARGET_AUTO) return true
        val selectedProfileId = screenEffectsProfileIdForTarget(target)
        val activeProfileId = currentScreenEffectsProfileId()
        if (SessionPrefs.sameScreenEffectsProfile(selectedProfileId, activeProfileId)) return true
        return selectedProfileId == null &&
            (activeProfileId == null ||
                !SessionPrefs.hasScreenEffectsUpscalerOverride(this, activeProfileId))
    }

    private fun screenEffectsTargetAppliesToLiveOutput(target: String): Boolean {
        if (target == SCREEN_EFFECTS_TARGET_AUTO) return true
        val selectedProfileId = screenEffectsProfileIdForTarget(target)
        val activeProfileId = currentScreenEffectsProfileId()
        if (SessionPrefs.sameScreenEffectsProfile(selectedProfileId, activeProfileId)) return true
        return selectedProfileId == null &&
            (activeProfileId == null || !SessionPrefs.hasScreenEffectsOverride(this, activeProfileId))
    }

    private fun syncScreenEffectsTarget(target: String) {
        if (target == SCREEN_EFFECTS_TARGET_AUTO) {
            syncActiveScreenEffectsProfile()
            return
        }
        val profileId = screenEffectsProfileIdForTarget(target)
        val targetEffects = SessionPrefs.screenEffects(this, profileId)
        val targetUpscaler = SessionPrefs.screenEffectsUpscaler(this, profileId)
        effects = targetEffects
        upscaler = targetUpscaler
        val upscalerAppliesToLiveOutput = screenEffectsUpscalerTargetAppliesToLiveOutput(target)
        val liveUpscaler = if (upscalerAppliesToLiveOutput) {
            targetUpscaler
        } else {
            SessionPrefs.screenEffectsUpscaler(this, currentScreenEffectsProfileId())
        }
        if (upscalerAppliesToLiveOutput) {
            WaylandCompositor.nativeSetUpscaler(liveUpscaler)
        }
        if (screenEffectsTargetAppliesToLiveOutput(target)) {
            WaylandCompositor.nativeSetLookName(ScreenEffectLooks.match(targetEffects, liveUpscaler)?.name)
            targetEffects.push(liveUpscaler)
        } else if (upscalerAppliesToLiveOutput) {
            val liveEffects = SessionPrefs.screenEffects(this, currentScreenEffectsProfileId())
            WaylandCompositor.nativeSetLookName(ScreenEffectLooks.match(liveEffects, liveUpscaler)?.name)
        }
    }

    private fun selectScreenEffectsTarget(target: String) {
        if (target == screenEffectsTarget) return
        screenEffectsTarget = target
        syncScreenEffectsTarget(target)
    }

    private fun resetScreenEffectsTarget(target: String) {
        if (target != screenEffectsTarget) return
        SessionPrefs.resetScreenEffectsProfile(this, screenEffectsProfileIdForTarget(target))
        screenEffectsProfileRevision++
        syncScreenEffectsTarget(target)
    }

    private fun deleteScreenEffectsTarget(target: String) {
        if (target != screenEffectsTarget) return
        val profileId = screenEffectsProfileIdForTarget(target) ?: return
        SessionPrefs.deleteScreenEffectsProfile(this, profileId)
        screenEffectsProfileRevision++
        syncScreenEffectsTarget(target)
    }

    private fun currentScreenEffectsProfileId(): String? {
        if (SessionState.running) {
            return observedScreenEffectsProfileId
                ?: SessionPrefs.activeScreenEffectsProfileId(this)
        }
        val mode = intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM
        val explicitGameId = intent.getStringExtra(SessionService.EXTRA_GAME_ID)
            ?.trim()
            ?.takeIf(com.droiddeck.launcher.frontend.GameLaunchLink::validId)
        val steamUrlGameId = intent.getStringExtra(SessionService.EXTRA_STEAM_URL)
            ?.let { url ->
                when {
                    url.startsWith("steam://rungameid/") ->
                        url.removePrefix("steam://rungameid/")
                    url.startsWith("steam://run/") ->
                        url.removePrefix("steam://run/")
                    else -> null
                }
            }
            ?.takeIf(com.droiddeck.launcher.frontend.GameLaunchLink::validId)
        val gameId = explicitGameId ?: steamUrlGameId

        return SessionPrefs.screenEffectsProfileId(
            mode,
            gameId,
            intent.getStringExtra(SessionService.EXTRA_PROGRAM),
        )
    }
    private fun setDrawerGameLocale(appId: Long, locale: String?) {
        if (drawerGameLocaleSaving) return
        drawerGameLocaleSaving = true
        localeSaveInFlight = true
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = try {
                GameEnvironmentStore.setGameLocale(this, appId.toString(), locale)
                getString(R.string.comp_game_saved_next, name)
            } catch (error: Exception) {
                Log.w(TAG, "Could not save the locale for $appId", error)
                getString(R.string.session_profile_save_failed, error.message ?: error.javaClass.simpleName)
            }
            uiHandler.post {
                localeSaveInFlight = false
                localeSaveResult = message
                drawerGameLocaleSaving = false
                liveInstance?.get()?.let {
                    it.drawerGameLocaleSaving = false
                    it.deliverLocaleSaveResult()
                }
                deliverLocaleSaveResult()
            }
        }, "drawer-game-locale").start()
    }

    private fun deliverLocaleSaveResult() {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val message = localeSaveResult ?: return
        localeSaveResult = null
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        refreshDrawerGameProfile()
    }

    private fun activeSessionMode(): String =
        if (SessionState.running) SessionState.mode
        else intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM

    private fun pausedTitle(): String = when (SessionState.mode) {
        SessionService.MODE_DESKTOP -> getString(R.string.session_desktop_paused)
        SessionService.MODE_RUN -> com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program)
            ?.let { getString(R.string.session_named_paused, it) } ?: getString(R.string.session_program_paused)
        else -> getString(R.string.load_steam_paused)
    }

    private fun loadingTitle(): String = when (activeSessionMode()) {
        SessionService.MODE_DESKTOP -> getString(R.string.session_starting_desktop)
        SessionService.MODE_RUN -> {
            val program = if (SessionState.running) SessionState.program else intent.getStringExtra(SessionService.EXTRA_PROGRAM)
            com.droiddeck.launcher.frontend.Library.nameForProgram(program)?.let { getString(R.string.session_starting_named, it) }
                ?: getString(R.string.session_starting_program)
        }
        else -> if (com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(this) == "x86_64") getString(R.string.load_starting_steam_x64)
            else getString(R.string.load_starting_steam)
    }

    private fun exportHudDiagnostics() {
        glassesScope.launch {
            val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { hud.exportDiagnostics() }
            android.widget.Toast.makeText(this@SessionActivity,
                if (file != null) getString(R.string.hud_export_done, file.path) else getString(R.string.hud_export_failed),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun shareCurrentSessionLogs() {
        val folder = SessionPaths.current() ?: SessionPaths.lastEnded()
        if (folder == null || !folder.isDirectory) {
            Toast.makeText(this, R.string.session_no_logs, Toast.LENGTH_LONG).show()
            return
        }
        if (com.droiddeck.launcher.session.EnhancedDiagnostics.isActive(this, folder)) {
            SessionLogShare.prepareEnhanced(this, { folder }) { zips ->
                if (zips.isEmpty()) {
                    Toast.makeText(this, R.string.session_logs_archive_failed, Toast.LENGTH_LONG).show()
                } else runCatching { shareEnhancedArchives(zips) }
                    .onFailure {
                        Log.w(TAG, "could not share current session logs", it)
                        Toast.makeText(this, R.string.session_logs_share_failed, Toast.LENGTH_LONG).show()
                    }
            }
        } else SessionLogShare.prepare(this, { folder }) { zip ->
            if (zip == null) {
                Toast.makeText(this, R.string.session_logs_archive_failed, Toast.LENGTH_LONG).show()
            } else {
                runCatching { startActivity(SessionLogShare.shareIntent(this, zip)) }
                    .onFailure {
                        Log.w(TAG, "could not share current session logs", it)
                        Toast.makeText(this, R.string.session_logs_share_failed, Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private fun shareEnhancedArchives(zips: List<File>) {
        val choices = zips.map { zip ->
            val label = when {
                zip.name.endsWith("-session.zip") -> getString(R.string.diagnostics_share_session)
                zip.name.endsWith("-graphics.zip") -> getString(R.string.diagnostics_share_graphics)
                else -> getString(R.string.diagnostics_share_games)
            }
            label to listOf(zip)
        } + (getString(R.string.diagnostics_share_all) to zips)
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_share_title)
            .setItems(choices.map { it.first }.toTypedArray()) { _, which ->
                val selected = choices[which].second
                runCatching {
                    startActivity(if (selected.size == 1) SessionLogShare.shareIntent(this, selected.single())
                        else SessionLogShare.shareEnhancedIntent(this, selected))
                }.onFailure {
                    Log.w(TAG, "could not share current session logs", it)
                    Toast.makeText(this, R.string.session_logs_share_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun gpuClockHeld() = SessionPrefs.gpuClockPin(this) && !GpuClockPin.failed

    private val panelOverGame: Boolean get() = ((drawerOpen && !drawerDocked) || achievementsOpen || gestureSettingsOpen || inputSettingsOpen) && !pipUi

    private fun boostGpuClock(on: Boolean) {
        if (!GpuClockPin.boost(on)) return
        Thread { GpuClockPin.sync(applicationContext)?.let { Log.i(TAG, it) } }.start()
    }

    private fun readPrefs() {
        pipAutoEnter = SessionPrefs.pipAutoEnter(this)
        unfoldedControls = SessionPrefs.unfoldedControls(this)
        unfoldedControlsWithController = SessionPrefs.unfoldedControlsWithController(this)
        picturePosition = SessionPrefs.picturePosition(this, picturePortrait())
        integerScaling = SessionPrefs.integerScaling(this)
        avoidNotch = SessionPrefs.avoidNotch(this)
        applyNotchInset()
        hudOn = SessionPrefs.hudEnabled(this)
        gpuClockPin = gpuClockHeld()
        blackFrameInsertion = SessionPrefs.blackFrameInsertion(this)
        hdrWanted = SessionPrefs.hdr(this, hdrPrefMode())
        hdrAvailable = HdrSupport.probe(this, glassesScreen?.display).reason == null
        hudConfig = DroidDeckHudConfig.load(this)
        upscaler = SessionPrefs.screenEffectsUpscaler(this, screenEffectsProfileIdForTarget(screenEffectsTarget))
        upscaleSharpness = SessionPrefs.upscaleSharpness(this)
        upscaleFrameGenOrder = SessionPrefs.upscaleFrameGenOrder(this)
        effects = SessionPrefs.screenEffects(this, screenEffectsProfileIdForTarget(screenEffectsTarget))
        applyCardboard(SessionPrefs.cardboard(this))
        if (SessionPrefs.cardboardSourceBeforeSteamVr(this) >= 0 && !steamVrSwitchedPicture) {
            steamVrSwitchedPicture = true
            steamVrSeenRunning = true
        }
        textureAnisotropy = SessionPrefs.textureAnisotropy(this)
        textureLodBias = SessionPrefs.textureLodBias(this)
        val nextTouchMode = SessionPrefs.touchMode(this)
        if (touchMode != nextTouchMode) {
            cancelPen()
            if (::touchpad.isInitialized) touchpad.cancel()
            if (::directTouchHold.isInitialized) directTouchHold.cancel()
            if (::twoFingerGestures.isInitialized) twoFingerGestures.cancel()
            if (::scrollTouch.isInitialized) scrollTouch.cancel()
            if (CompositorHost.isStarted) {
                WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                listOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE).forEach {
                    heldButtons.set(1, it, false)
                }
            }
            if (nextTouchMode == SessionPrefs.TOUCH_OFF || !usingTouchpad()) cursorVisible = false
        }
        touchMode = nextTouchMode
        val nextPen = SessionPrefs.pen(this)
        if (penSettings != nextPen) cancelPen()
        penSettings = nextPen
        penStream.sideButton = nextPen.button
        palmGate.enabled = nextPen.palm
        if (!penSeen && (SessionPrefs.penSeen(this) || PenStream.penConnected())) notePenSeen()
        val nextRoutedTouchMode = effectiveTouchMode()
        if (routedTouchMode != nextRoutedTouchMode) gestureTouchStreamGate.reset()
        routedTouchMode = nextRoutedTouchMode
        requestRelativeMouse()
        loadFrameGenFor(frameGenTargetGameId())
        fexPreset = SessionPrefs.fexPreset(this)
        suspendPolicy = SessionPrefs.suspendPolicy(this, SessionState.mode)
        steamDownloadsInBackground = SessionPrefs.steamDownloadsInBackground(this)
        diskSpill = SessionPrefs.diskSpill(this)
        oscMode = SessionPrefs.oscMode(this, SessionState.mode == SessionService.MODE_STEAM)
        oscRearButtons = SessionPrefs.oscRearButtons(this)
        oscTrackpads = SessionPrefs.oscTrackpads(this)
        backHold = SessionPrefs.backHold(this)
        dockedMenuController = SessionPrefs.dockedMenuController(this)
        sessionOrientation = SessionPrefs.orientation(this, SessionState.mode)
        dualScreenSessionMode = SessionPrefs.dualScreenSessionMode(this)
        backActionsInverted = SessionPrefs.backActionsInverted(this)
        physicalShortcuts.bindings = PhysicalShortcuts.read(this)
        backDoubleTapMs = SessionPrefs.backDoubleTapMs(this)
        lowLatency = SessionPrefs.lowLatency(this)
        evdevMouseOn = SessionPrefs.evdevMouse(this)
        if (!evdevMouseOn) releaseEvdevMouse()
        directCursorOn = SessionPrefs.directCursor(this)
        padType = SessionPrefs.steamController(this)
        updateSwitchProInput(padType)
    }

    private fun updateSwitchProInput(type: String) {
        val device = if (steamSession() && type == SessionPrefs.CONTROLLER_SWITCH_PRO) SessionPrefs.switchProInputDevice(this) else ""
        padBridge?.setSwitchProInputDevice(device)
    }


    private var localInstalling = false
    private val installingRuntime get() = localInstalling || SessionState.installing != null
    private var repairOffered by mutableStateOf(false)
    private var appInfoOffered by mutableStateOf(false)

    private fun installThenStart(runtime: Boolean, desktop: Boolean, proton: Boolean = false, resume: Boolean = false) {
        if (SessionState.stopRequested) return
        val worker = Any()
        activeInstallWorker = worker
        localInstalling = true
        SessionState.installing = if (runtime) "runtime" else if (resume) "package" else if (desktop) "desktop" else "proton"
        SessionEvents.transition(
            SessionPhase.INSTALLING_RUNTIME,
            "${SessionState.installing}.installing",
            mapOf("component" to SessionState.installing),
        )
        val first = if (runtime || resume) RUNTIME_LINES else if (desktop) DESKTOP_LINES else PROTON_LINES
        val firstLabel = if (first == PROTON_LINES && com.droiddeck.launcher.session.SessionPrefs.ownProtonFirst(this)) {
            getString(R.string.pextra_installing, ownProtonTool().name)
        } else getString(first.downloading)
        loading.say(firstLabel, first.topic, readable = true)
        loading.percent = -1
        Thread({
            var failedComponent: String? = null
            var problem: String? = null
            if (runtime) {
                problem = installRuntime()
                if (problem == null) SessionEvents.record("runtime.ready") else failedComponent = "runtime"
            }
            if (problem == null && resume && !SessionState.stopRequested) {
                if (activeInstallWorker === worker) SessionState.installing = "package"
                SessionEvents.transition(SessionPhase.INSTALLING_RUNTIME, "package.resuming", mapOf("component" to "package"))
                val cancellation = com.droiddeck.launcher.core.Downloader.Cancellation { SessionState.stopRequested }
                SessionState.installCancellation = cancellation
                problem = try {
                    com.droiddeck.launcher.runtime.DesktopCatalog.resumeInterrupted(this, cancellation, progressAsIs())
                        ?.let { getString(R.string.session_package_resume_failed, it) }
                } finally {
                    if (SessionState.installCancellation === cancellation) SessionState.installCancellation = null
                }
                if (problem == null) SessionEvents.record("package.ready") else failedComponent = "package"
            }
            if (problem == null && desktop && !SessionState.stopRequested &&
                !((runtime || resume) && com.droiddeck.launcher.runtime.DesktopCatalog.desktopInstalled(this))) {
                if (activeInstallWorker === worker) SessionState.installing = "desktop"
                SessionEvents.transition(SessionPhase.INSTALLING_RUNTIME, "desktop.installing", mapOf("component" to "desktop"))
                problem = installDesktop()
                if (problem == null) SessionEvents.record("desktop.ready") else failedComponent = "desktop"
            }
            if (problem == null && proton && !SessionState.stopRequested) {
                if (activeInstallWorker === worker) SessionState.installing = "proton"
                SessionEvents.transition(SessionPhase.INSTALLING_RUNTIME, "proton.installing", mapOf("component" to "proton"))
                val protonProblem = installProton()
                if (protonProblem == null) SessionEvents.record("proton.ready")
                else SessionEvents.record("proton.skipped", mapOf("reason" to protonProblem))
            }
            uiHandler.post {
                localInstalling = false
                if (activeInstallWorker === worker) {
                    activeInstallWorker = null
                    SessionState.installing = null
                }
                if (SessionState.stopRequested) {
                    if (activeInstallWorker == null) SessionState.stopRequested = false
                    SessionEvents.transition(SessionPhase.IDLE, "session.cancelled")
                    collectStartArtifacts("session start cancelled")
                    finish()
                    return@post
                }
                if (problem != null) {
                    val code = when (failedComponent) {
                        "runtime" -> "RUNTIME_INSTALL_FAILED"
                        "package" -> "PACKAGE_RESUME_FAILED"
                        else -> "DESKTOP_INSTALL_FAILED"
                    }
                    SessionEvents.fail(code, problem)
                    collectStartArtifacts("session start failed")
                    loading.showEnded(problem)
                    focusEndedScreen()
                    return@post
                }
                loading.percent = -1
                loading.say(getString(R.string.session_starting_session), LoadingState.Topic.SESSION, readable = false)
                outputHolder().let { if (it.surface?.isValid == true) surfaceCreated(it) }
            }
        }, "runtime-install").start()
    }

    private fun collectStartArtifacts(reason: String) {
        val dir = SessionPaths.take() ?: return
        val appContext = applicationContext
        Thread({
            SessionArtifacts.collect(appContext, dir, reason)
            SessionPaths.release(appContext, dir)
        }, "session-failure-artifacts").start()
    }

    private class PackageLines(
        val downloading: Int, val downloadingMb: Int, val checking: Int, val unpacking: Int,
        val topic: LoadingState.Topic, val checkingReadable: Boolean,
    )

    private fun progressFor(what: PackageLines, mb: Long) = object : com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.ProgressListener {
        override fun onProgress(stage: String, percent: Int) =
            onProgress(com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step.OTHER, stage, percent)

        override fun onProgress(step: com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step, stage: String, percent: Int) {
            uiHandler.post {
                loading.percent = percent
                when (step) {
                    com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step.DOWNLOADING -> loading.say(
                        if (percent >= 0 && mb > 0) getString(what.downloadingMb, percent * mb / 100, mb) else getString(what.downloading),
                        what.topic, readable = true,
                    )
                    com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step.VERIFYING ->
                        loading.say(getString(what.checking), what.topic, what.checkingReadable)
                    else -> loading.say(getString(what.unpacking), what.topic, readable = true)
                }
            }
        }
    }

    private fun progressAsIs() = com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.ProgressListener { stage, percent ->
        uiHandler.post {
            loading.percent = percent
            loading.say(stage, LoadingState.Topic.RUNTIME, readable = true)
        }
    }

    private fun installRuntime(): String? {
        val release = com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.fetchRelease()
        if (release == null) {
            SessionEvents.record("runtime.failed", mapOf("step" to "catalog", "reason" to com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.catalogError()))
            return getString(R.string.session_runtime_catalog_unreachable)
        }
        runCatching { com.droiddeck.launcher.runtime.RuntimeInstallService.start(this, release) }
        val ok = com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.install(this, release,
            progressFor(RUNTIME_LINES, release.size / 1_000_000))
        if (ok) {
            com.droiddeck.launcher.session.SessionFiles.ensureDirtStandIn(this)
            return null
        }
        SessionEvents.record("runtime.failed", mapOf("step" to "install", "reason" to com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.installError()))
        return getString(R.string.session_runtime_install_failed)
    }

    private fun installDesktop(): String? {
        uiHandler.post { loading.percent = -1; loading.say(getString(DESKTOP_LINES.downloading), DESKTOP_LINES.topic, readable = true) }
        val entry = com.droiddeck.launcher.runtime.DesktopCatalog.desktopEntry(this)
        val cancellation = com.droiddeck.launcher.core.Downloader.Cancellation { SessionState.stopRequested }
        SessionState.installCancellation = cancellation
        return try {
            val problem = com.droiddeck.launcher.runtime.DesktopCatalog.install(this, entry, cancellation,
                progressFor(DESKTOP_LINES, entry.size / 1_000_000))
            problem?.let { getString(R.string.session_desktop_install_failed, it) }
        } finally {
            if (SessionState.installCancellation === cancellation) SessionState.installCancellation = null
        }
    }

    private fun installProton(): String? {
        if (com.droiddeck.launcher.session.SessionPrefs.ownProtonFirst(this)) return installOwnProton()
        uiHandler.post { loading.percent = -1; loading.say(getString(PROTON_LINES.downloading), PROTON_LINES.topic, readable = true) }
        val catalog = com.droiddeck.launcher.runtime.DesktopCatalog
        val cancellation = com.droiddeck.launcher.core.Downloader.Cancellation { SessionState.stopRequested }
        SessionState.installCancellation = cancellation
        return try {
            val entry = catalog.fetch(catalog.STEAM_SEED_URL, cancellation)?.firstOrNull { it.id == catalog.PROTON_SEED_ID }
                ?: return if (cancellation.asBoolean) "cancelled" else "catalog unreachable"
            catalog.install(this, entry, cancellation, progressFor(PROTON_LINES, entry.size / 1_000_000))
        } finally {
            if (SessionState.installCancellation === cancellation) SessionState.installCancellation = null
        }
    }

    private fun ownProtonTool() = com.droiddeck.launcher.session.ProtonExtras.let { extras ->
        extras.tools.first { it.id == extras.OWN }
    }

    private fun installOwnProton(): String? {
        val extras = com.droiddeck.launcher.session.ProtonExtras
        if (SessionState.stopRequested) return "cancelled"
        if (!com.droiddeck.launcher.runtime.DesktopCatalog.ownProtonMissing(this)) return null
        val cancellation = com.droiddeck.launcher.core.Downloader.Cancellation { SessionState.stopRequested }
        val tool = ownProtonTool()
        val label = getString(R.string.pextra_installing, tool.name)
        uiHandler.post { loading.percent = -1; loading.say(label, PROTON_LINES.topic, readable = true) }
        val installService = com.droiddeck.launcher.runtime.RuntimeInstallService
        val release = installService.holdForPackage(this, label)
        SessionState.installCancellation = cancellation
        return try {
            extras.install(this, tool, cancellation, startingSession = true) { label, percent ->
                installService.packageProgress(label, percent)
                uiHandler.post { loading.percent = percent; loading.say(label, PROTON_LINES.topic, readable = true) }
            }.also { if (it == null) com.droiddeck.launcher.session.Onboarding.recheck(this) }
        } finally {
            release()
            if (SessionState.installCancellation === cancellation) SessionState.installCancellation = null
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (holder !== outputHolder()) return
        if (installingRuntime || SessionState.stopRequested || ended) return
        if (CompositorHost.unusableForNewSession(SessionState.running)) {
            restartForUnusableDisplay()
            return
        }
        if (!SessionState.running) {
            SessionEvents.transition(SessionPhase.STARTING_COMPOSITOR, "compositor.starting")
        }
        val runtimeDir = File(filesDir, ".wayland-rt").apply { mkdirs() }
        FileUtils.copyAsset(this, "wayland/keymap.xkb", File(runtimeDir, "keymap.xkb"))
        com.droiddeck.launcher.input.VrControllers.publish(this)
        com.droiddeck.launcher.session.QuestSteamVrLaunch.publish(this)

        val turnip = TurnipDriver(this)
        com.droiddeck.launcher.gpu.DriverSetupLog.write(this, "surface.driver-setup")
        if (!CompositorHost.isStarted) {
            CompositorHost.displayChoice = SessionPrefs.androidDriver(this)
            com.droiddeck.launcher.gpu.AutoDriverTrial.displayStarting(this, SessionPrefs.androidDriver(this))
        }
        val driverId = if (CompositorHost.isStarted) null else turnip.install()

        val previous = SessionState.output
        val live = windowOutput(holder.surfaceFrame.width(), holder.surfaceFrame.height())
        val output = live ?: if (SessionState.running) previous else glassesOutput() ?: resolvedOutput()
        SessionState.output = output
        val size = output.size
        if (!SessionState.running) SessionState.refreshHz = refreshHz(holder)
        val panel = panelBounds()
        SessionState.upscaleRatio = maxOf(panel.width(), panel.height()).toFloat() / maxOf(size.first, size.second).coerceAtLeast(1)
        Thread({
            runCatching { GameEnvironmentStore.publish(this) }
                .onFailure { Log.e(TAG, "Could not update game environment", it) }
        }, "game-env-publish").start()
        applyGameAlignment()
        val attached = CompositorHost.isStarted
        val probe = if (attached) null else HdrSupport.probe(this, glassesScreen?.display)
        if (probe != null) SessionState.hdrDisplay = probe.reason == null
        val activeProfileId = currentScreenEffectsProfileId()
        val activeUpscaler = SessionPrefs.screenEffectsUpscaler(this, activeProfileId)
        val activeEffects = SessionPrefs.screenEffects(this, activeProfileId)
        WaylandCompositor.nativeSetUpscaler(activeUpscaler)
        WaylandCompositor.nativeSetUpscaleSharpness(SessionPrefs.upscaleSharpness(this))
        WaylandCompositor.nativeSetUpscaleFrameGenOrder(SessionPrefs.upscaleFrameGenOrder(this))
        activeEffects.push(activeUpscaler)
        activeCardboard = effectiveCardboard(SessionPrefs.cardboard(this))
        pushCardboard(activeCardboard)
        WaylandCompositor.nativeSetCardboardPoseFile(File(filesDir, ".wayland-rt/droiddeck-headpose").path)
        com.droiddeck.launcher.glasses.SpatialTracking.attachPublisher(File(filesDir, ".wayland-rt/droiddeck-spatialpose").path)
        if (!SessionState.running) {
            val waylandLog = File(SessionPaths.beginOrCurrent(this), "wayland.log")
            WaylandCompositor.setSessionLogFile(waylandLog)
            try {
                android.system.Os.setenv("DD_WAYLAND_LOG", waylandLog.path, true)
            } catch (e: Exception) {
                Log.w(TAG, "could not point the compositor's log at $waylandLog", e)
            }
        }
        val mode = hdrPrefMode()
        if (probe != null) {
            WaylandCompositor.nativeSetHdrDisplay(
                probe.displayId, probe.name, probe.formats, probe.hdr10,
                probe.maxLuminance, probe.maxAverageLuminance, probe.minLuminance,
                probe.ratioAvailable, probe.ratio, Build.VERSION.SDK_INT,
            )
            val capable = HdrSupport.blocked(this) == null
            val tonemap = capable && probe.reason != null
            SessionState.hdrCapable = capable
            if (capable) {
                try { android.system.Os.setenv("DROIDDECK_WAYLAND_HDR", "1", true) } catch (e: Exception) { Log.w(TAG, "DROIDDECK_WAYLAND_HDR", e) }
            }
            WaylandCompositor.nativeSetHdrRequest(
                if (tonemap) WaylandCompositor.HDR_MODE_TONEMAP else if (capable) WaylandCompositor.HDR_MODE_ON else WaylandCompositor.HDR_MODE_OFF,
                "$mode session settings", capable, false,
            )
            Log.i(TAG, "hdr: " + (if (tonemap) "tone-mapped (${probe.reason})" else if (capable) "available" else "unavailable") + " · display ${probe.formats.ifEmpty { "SDR" }}")
        }
        if (!SessionState.running) {
            val on = SessionState.hdrCapable && SessionPrefs.hdr(this, mode)
            SessionState.hdr = on
            WaylandCompositor.nativeSetHdrOutput(on)
            WaylandCompositor.nativeSetZeroCopy(on || SessionPrefs.zeroCopy(this, mode) && composedOutputFree())
            Log.i(TAG, "hdr: " + (if (on) "on" else "off") + " for this $mode session")
        }
        com.droiddeck.launcher.gpu.DriverSetupLog.write(this, "compositor.start driver=$driverId")
        val outputRefresh = refreshHz(holder)
        CompositorHost.startOrAttach(
            this, holder.surface, runtimeDir.path,
            driverId?.let { turnip.driverPath(it) }, driverId?.let { turnip.libraryName(it) },
            applicationInfo.nativeLibraryDir, size.first, size.second, refreshHz(holder), compositorFpsLimit(), outputFpsLimit(),
            outputFrameRateVote(refreshHz(holder), holder),
        )
        onOutputAttached(holder)
        if (SessionState.running && size != previous.size) {
            Log.i(TAG, "output resized: ${previous.size.first}x${previous.size.second} -> ${size.first}x${size.second} on a new surface")
            WaylandCompositor.nativeResizeOutput(size.first, size.second)
        }
        if (!SessionState.running) SessionEvents.record("compositor.started")
        if (!SessionState.running) {
            if (intent.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false)) {
                // the saved session's own picture, under ice, in place of the loading screen
                val picture = com.droiddeck.launcher.session.SessionSnapshots
                    .saved(this, intent.getStringExtra(SessionService.EXTRA_SNAPSHOT_SLOT))?.frame
                // the launcher already has it, when the thaw flew out of a tile: the first frame is then the same card
                val handed = com.droiddeck.launcher.ui.FrozenHandoff.takeThawImage(intent.getStringExtra(SessionService.EXTRA_SNAPSHOT_SLOT))
                if (handed != null) {
                    thawImage = handed
                    thawing = true
                } else if (picture != null) {
                    thawing = true
                    Thread({
                        val image = runCatching { android.graphics.BitmapFactory.decodeFile(picture.path)?.asImageBitmap() }.getOrNull()
                        uiHandler.post { if (image != null) thawImage = image else thawing = false }
                    }, "snapshot-picture").start()
                } else if (thawImage == null) {
                    thawing = false
                }
            }
            SessionEvents.transition(SessionPhase.STARTING_GUEST, "guest.starting")
            SessionService.start(
                this, intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM,
                intent.getStringExtra(SessionService.EXTRA_PROGRAM),
                intent.getStringExtra(SessionService.EXTRA_STEAM_UI),
                intent.getStringExtra(SessionService.EXTRA_STEAM_URL),
                intent.getStringArrayExtra(SessionService.EXTRA_PROGRAM_ARGS),
                intent.getStringExtra(SessionService.EXTRA_GAME_ID),
                sessionActivityDisplayId,
                frontendSteamGame = intent.getBooleanExtra(SessionService.EXTRA_FRONTEND_STEAM_GAME, false),
                restore = intent.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false),
                restoreSlot = intent.getStringExtra(SessionService.EXTRA_SNAPSHOT_SLOT),
            )
            intent.getStringExtra(EXTRA_PLAYED_GAME)?.let { com.droiddeck.launcher.frontend.Library.recordPlayed(this, it) }
        }
        applyFrameGen()
        applyGameAlignment()
    }

    private var surfaceW = 0
    private var surfaceH = 0

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (holder !== outputHolder()) return
        val resized = surfaceW != 0 && (width != surfaceW || height != surfaceH)
        surfaceW = width
        surfaceH = height
        if (resized) {
            cancelTouchGestures()
            Log.i(TAG, "surface resized to ${width}x$height - rebinding the compositor")
            CompositorHost.resize(holder.surface) { applyFrameGen(force = true) }
            resizeOutputForWindow(width, height)
        }
    }

    private fun windowOutput(width: Int, height: Int): SessionDisplay.Output? {
        if (com.droiddeck.launcher.session.xr.XrPanels.immersiveActive) {
            val flat = immersiveFlatOutput ?: SessionState.output
            return if (steamScreenShown()) SessionDisplay.Output(vrOutputSize(flat.size)) else flat
        }
        if (width <= 0 || height <= 0 || isInPictureInPictureMode) return null
        if (bottomGame != null) return when {
            SessionState.followScreen -> SessionDisplay.followOutput(width, height, false, SessionState.followScale)
            steamMatchesPanel() -> bottomGame?.display?.let { SessionDisplay.Output(SessionDisplay.panelSize(it, portrait = height > width)) }
            resolutionChoice() == SessionDisplay.MATCH_SCREEN -> SessionDisplay.Output((width and 1.inv()) to (height and 1.inv()))
            else -> null
        }
        return if (SessionState.followScreen)
            SessionDisplay.followOutput(width, height, controlsBelowWanted(), SessionState.followScale)
        else if (glassesScreen == null) resolvedOutput() else null
    }

    /** These editors draw in this window, which the immersive view hides, so they open after leaving it. */
    private fun leaveImmersiveForDialog() {
        if (com.droiddeck.launcher.session.xr.XrPanels.immersiveActive) com.droiddeck.launcher.session.xr.XrPanels.leaveImmersive()
    }

    /** Steam's own screen is up with no game holding a window; with no focus report, a game may be running. */
    private fun steamScreenShown(): Boolean {
        if (SessionState.mode != SessionService.MODE_STEAM) return false
        val focus = com.droiddeck.launcher.agent.AgentGuest.focus(this) ?: return false
        return com.droiddeck.launcher.session.xr.XrSteamScreen.shown(
            focus.takeUnless { it.isNull("focusedApp") }?.optLong("focusedApp"),
            focus.optJSONArray("focusableApps")?.let { list -> (0 until list.length()).map { list.optLong(it) } },
        )
    }

    /**
     * SteamVR shows Steam's own screen as its floating Steam window, so in the headset that screen is drawn
     * tall enough for the window to stay sharp. A flat game keeps the flat size, so the output keeps it
     * while one is running.
     */
    private fun vrOutputSize(flat: Pair<Int, Int>): Pair<Int, Int> {
        if (flat.second >= VR_OUTPUT_HEIGHT) return flat
        val width = (flat.first.toLong() * VR_OUTPUT_HEIGHT / flat.second.coerceAtLeast(1)).toInt() and 1.inv()
        return width to VR_OUTPUT_HEIGHT
    }

    private fun resizeOutputForWindow(width: Int, height: Int) {
        applyOutput(windowOutput(width, height) ?: return)
    }

    private fun applyOutput(output: SessionDisplay.Output) {
        if (!CompositorHost.isStarted) return
        val previous = SessionState.output.size
        SessionState.output = output
        val size = output.size
        if (size == previous) return
        Log.i(TAG, "output resized: ${previous.first}x${previous.second} -> ${size.first}x${size.second}")
        val panel = panelBounds()
        SessionState.upscaleRatio = maxOf(panel.width(), panel.height()).toFloat() / maxOf(size.first, size.second).coerceAtLeast(1)
        WaylandCompositor.nativeResizeOutput(size.first, size.second)
    }

    private fun followPortrait(): Boolean = glassesScreen == null && SessionPrefs.portrait(this, SessionState.mode)

    private fun applyFollowChoice() {
        val scale = SessionState.followScales.let { if (followPortrait()) it.second else it.first }
        SessionState.followScreen = scale != null
        SessionState.followScale = scale ?: 1f
    }

    private fun applyFollowOrientation(config: android.content.res.Configuration) {
        val wanted = SessionPrefs.windowOrientation(this, SessionState.followScreen, config.smallestScreenWidthDp, SessionState.mode)
        if (requestedOrientation != wanted) requestedOrientation = wanted
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!pipUi && !isInPictureInPictureMode) applySessionFullscreen(newConfig)
        picturePosition = SessionPrefs.picturePosition(this, picturePortrait(newConfig))
        if (refreshActivityDisplayId() && started) {
            SessionService.setActivityDisplay(this, sessionActivityDisplayId)
            updatePointerCapture()
        }
        cancelTouchGestures()
        updateDesktopKeyboardButton()
        applyFollowChoice()
        applyFollowOrientation(newConfig)
        applyNotchInset()
        applyUnfoldedControls()
        updateOnScreenControls()
        resizeOutputForWindow(surfaceW, surfaceH)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (holder !== outputHolder()) return
        cancelOutputTouches()
        surfaceW = 0
        surfaceH = 0
        glassesOutputActive = false
        bottomOutputActive = false
        if (CompositorHost.isStarted) WaylandCompositor.nativeSetCursorComposite(false)
        CompositorHost.detach(holder.surface)
        bottomGame?.takeIf { it.holder === holder }?.let { screen -> uiHandler.post { recoverBottomOutput(screen) } }
    }

    private fun cancelTouchGestures() {
        if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
        if (::touchpad.isInitialized) touchpad.cancel()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        if (::twoFingerGestures.isInitialized) twoFingerGestures.cancel()
        if (::scrollTouch.isInitialized) scrollTouch.cancel()
        trackpadTwoFingerScroll.cancel()
        mouseHScrollRest.clear()
        if (sessionTouchDown || penDown) dismissTouch = true
        cancelPen()
        scrollTouchGesture = false
        gesturePointerReady = false
    }

    private fun cancelPen(releaseKey: Boolean = false) {
        penStream.cancel(releaseKey)
        penDown = false
        palmGate.forceOut(SystemClock.uptimeMillis())
    }

    private fun notePenSeen() {
        penSeen = true
        SessionPrefs.setPenSeen(this)
    }

    private fun panelBounds(): android.graphics.Rect = if (Build.VERSION.SDK_INT >= 30) {
        windowManager.maximumWindowMetrics.bounds
    } else {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        android.graphics.Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun activeSessionProgram(): String? =
        if (SessionState.running) SessionState.program else intent.getStringExtra(SessionService.EXTRA_PROGRAM)

    private fun displayMode(): String = SessionPrefs.displayMode(this, activeSessionMode(), activeSessionProgram())

    private fun portraitOutput(): Boolean = SessionPrefs.portrait(this, SessionState.mode) && !controlsBelowWanted()

    private fun steamSession(): Boolean = activeSessionMode() == SessionService.MODE_STEAM

    private fun steamMatchesPanel(choice: String = resolutionChoice()): Boolean =
        steamSession() && choice == SessionDisplay.MATCH_SCREEN

    private fun resolvedOutput(): SessionDisplay.Output {
        val choice = resolutionChoice()
        if (steamMatchesPanel(choice)) {
            bottomGame?.display?.let { return SessionDisplay.Output(SessionDisplay.orientedPanelSize(it)) }
            if (controlsBelowWanted()) return SessionDisplay.Output(SessionDisplay.steamControlsSize(rootContentWidth(), rootContentHeight()))
        }
        return SessionDisplay.resolveOutput(SessionDisplay.panelSize(this), choice, portraitOutput())
    }

    private fun resolutionChoice(portrait: Boolean = SessionPrefs.portrait(this, SessionState.mode)): String {
        val mode = displayMode()
        return if (activeSessionMode() == SessionService.MODE_RUN &&
            Library.drawsAtPanel(activeSessionProgram()) && !SessionPrefs.resolutionChosen(this, mode, portrait))
            SessionDisplay.MATCH_SCREEN
        else SessionPrefs.resolutionChoice(this, mode, SessionDisplay.panelSize(this), portrait, nativeSteamDefault = steamSession())
    }

    private fun refreshHz(): Float = refreshHz(null)

    private fun refreshHz(holder: SurfaceHolder?): Float {
        bottomGame?.takeIf { if (holder != null) holder === it.holder else bottomOutputActive }
            ?.hz?.takeIf { it > 1f }?.let { return minOf(it, PerfMode.peakRefreshCap(this)) }
        glassesScreen?.hz?.takeIf { it > 1f }?.let { return it }
        val display = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
        val wanted = window.attributes.preferredDisplayModeId
        val requested = display?.supportedModes?.firstOrNull { wanted != 0 && it.modeId == wanted }?.refreshRate
        // Display.refreshRate reports a per-app frame rate override (Game Mode FPS) instead of the panel's mode.
        val running = if (panelHeld) panelHeldHz else display?.mode?.refreshRate?.takeIf { it > 1f }
        val hz = listOfNotNull(requested, running).minOrNull() ?: 60f
        val capped = minOf(hz, PerfMode.peakRefreshCap(this), mirrorRefreshCap())
        return if (capped > 1f) capped else 60f
    }

    private fun hdrPrefMode(): String = SessionPrefs.prefMode(
        if (SessionState.running) SessionState.mode
        else intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM,
    )

    private fun blackFrameInsertionAvailable(): Boolean {
        // Glasses that present the game run at their own rate, uncapped, as refreshHz() reads them.
        glassesScreen?.display?.let { glasses ->
            return (glasses.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f) >= PerfMode.BFI_MIN_REFRESH_HZ
        }
        val display = bottomGame?.takeIf { bottomOutputActive }?.display
            ?: if (Build.VERSION.SDK_INT >= 30) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
        val peak = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
        return minOf(peak, PerfMode.peakRefreshCap(this)) >= PerfMode.BFI_MIN_REFRESH_HZ
    }

    private fun mirrorRefreshLimit(): Int =
        GlassesRendering.mirrorRefreshLimit(glassesSettings, glasses, glassesScreen != null)

    // Android holds the window to the Game Mode override while the panel runs faster; the guest paces to the panel,
    // so without this cap every frame past the override is drawn and dropped.
    private fun hostFrameCap(): Int {
        if (glassesScreen != null || bottomOutputActive) return 0
        val display = (if (Build.VERSION.SDK_INT >= 30) display else @Suppress("DEPRECATION") windowManager.defaultDisplay) ?: return 0
        return SessionPrefs.hostFrameCap(display.refreshRate, display.mode.refreshRate)
    }

    private fun compositorFpsLimit(): Int = SessionPrefs.compositorFpsLimit(
        mirrorRefreshLimit(), if (noSteamSession()) SessionState.fpsLimit else 0, hostCap = hostFrameCap(),
    )

    private fun outputFpsLimit(): Int =
        SessionPrefs.compositorFpsLimit(mirrorRefreshLimit(), if (noSteamSession()) SessionState.fpsLimit else 0)

    private val panelHold = PerfMode.PanelHold(PANEL_HELD_RETRY_MS)
    private val panelHeldHz get() = panelHold.heldHz
    private val panelHeld get() = panelHold.isHeld
    private val panelHeldCheck = Runnable {
        if (panelHeld || !hasWindowFocus()) return@Runnable
        val held = PerfMode.panelHeldRate(this) ?: return@Runnable
        if (held > 1f) {
            uiHandler.removeCallbacks(panelHeldRetry)
            val available = PerfMode.panelRates(this, mirrorRefreshLimit())
            val target = PerfMode.preferredModeRefreshHz(this)
            panelHold.noteHeld(held, available, target)?.let { delay -> uiHandler.postDelayed(panelHeldRetry, delay) }
            applyOutputPacing()
        } else if (PerfMode.preferredModeRefreshHz(this) > 1f) {
            panelHold.noteAccepted(PerfMode.preferredModeRefreshHz(this))
        }
    }
    private val panelHeldRetry = Runnable {
        if (!isDestroyed && panelHold.beginRetry()) {
            applyOutputPacing()
        }
    }

    private fun mirrorRefreshCap(): Float = mirrorRefreshLimit().takeIf { it > 0 }?.toFloat() ?: Float.POSITIVE_INFINITY

    private fun outputFrameRateVote(hz: Float, holder: SurfaceHolder? = null): Float =
        if (glassesScreen == null && !(if (holder != null) bottomGame?.holder === holder else bottomOutputActive) && !panelHeld) minOf(PerfMode.frameRateVote(this, hz), PerfMode.peakRefreshCap(this), mirrorRefreshCap()) else hz

    private fun applyOutputPacing() {
        val frameGen = appliedFrameGenMode
        pacedFrameGenMode = frameGen
        val ownLimit = outputFpsLimit()
        val frameGenFactor = frameGen?.outputFactor ?: 1
        val frameGenTarget = frameGen?.target ?: 0
        val content = PerfMode.contentRate(
            PerfMode.pacedRate(ownLimit, guestFrameRate, guestRefresh, contentCadence.rate),
            frameGenFactor, frameGenTarget,
        )
        val requested = PerfMode.requestedRefresh(ownLimit, guestRefresh, frameGenFactor, frameGenTarget)
        if (glassesScreen == null && !bottomOutputActive && panelHold.hasHoldState) {
            val ratesChanged = panelHold.onAvailableRatesChanged(PerfMode.panelRates(this, mirrorRefreshLimit()))
            val targetChanged = !ratesChanged &&
                panelHold.onTargetChanged(PerfMode.selectedRefreshHz(this, content, mirrorRefreshLimit(), requested),
                    PerfMode.activeRefreshHz(this))
            val reachedTarget = !ratesChanged && !targetChanged && panelHold.updateRunning(PerfMode.activeRefreshHz(this))
            if (ratesChanged || targetChanged || reachedTarget) {
                uiHandler.removeCallbacks(panelHeldRetry)
            }
            panelHold.armRetry()?.let { delay -> uiHandler.postDelayed(panelHeldRetry, delay) }
        } else if (panelHeld && panelHold.updateRunning(PerfMode.activeRefreshHz(this))) {
            uiHandler.removeCallbacks(panelHeldRetry)
        }
        Log.i(TAG, "perf: " + PerfMode.apply(this, content, mirrorRefreshLimit(), requested, panelHeld))
        uiHandler.removeCallbacks(panelHeldCheck)
        if (!panelHeld) uiHandler.postDelayed(panelHeldCheck, PANEL_HELD_CHECK_MS)
        if (CompositorHost.isStarted) {
            WaylandCompositor.nativeSetPanelRates(
                if (glassesScreen == null && !bottomOutputActive) PerfMode.panelRates(this, mirrorRefreshLimit(), panelHeldHz)
                else IntArray(0),
            )
            val hz = refreshHz()
            val changed = kotlin.math.abs(SessionState.refreshHz - hz) > 0.1f
            CompositorHost.updatePacing(hz, compositorFpsLimit(), outputFpsLimit(), outputFrameRateVote(hz))
            pushCardboard(activeCardboard)
            if (changed && ::surfaceView.isInitialized) applyFrameGen()
        }
    }

    private fun scheduleFrameGenInventoryRefresh() {
        if (!frameGenInventoryRefreshScheduled.compareAndSet(false, true)) return
        uiHandler.postDelayed({
            frameGenInventoryRefreshScheduled.set(false)
            if (frameGenActivityActive && !isFinishing && !isDestroyed) {
                frameGenInventoryRefreshDue = true
                applyFrameGen()
            }
        }, 15_000L)
    }

    /**
     * The frame generation profile for the game in front, with that game for [applyFrameGen] to report once it
     * knows this lookup is still the newest. [gameKnown] is false when a game holds the screen that the
     * inventory does not list yet: that is not "no game", so nothing is reported for it.
     */
    private class FrameGenTarget(val profile: FrameGen.Profile, val game: String?, val gameKnown: Boolean = true)

    private fun activeFrameGenTarget(request: Int): FrameGenTarget {
        if (SessionState.mode == SessionService.MODE_RUN) {
            val gameId = (SessionState.gameId?.toLongOrNull()
                ?: intent.getStringExtra(SessionService.EXTRA_GAME_ID)?.toLongOrNull())?.toString()
            return FrameGenTarget(FrameGen.profile(this, gameId), gameId)
        }

        val cachedIds = LibraryCache.load(this)
            .mapNotNull { it.profileKey.toLongOrNull() }
            .toSet()

        if (frameGenInventoryRefreshDue) {
            val focusedAppId = AgentGuest.focus(this)?.let { snapshot ->
                snapshot.optLong("focusedApp").takeIf { snapshot.has("focusedApp") }
            }
            val stillKnown = synchronized(frameGenInventoryLock) {
                frameGenInventoryRefreshDue = false
                val known = frameGenInventoryIds
                val keep = known != null && focusedAppId != null &&
                    AgentGuest.focusedInstalledSteamAppId(focusedAppId, cachedIds + known) != null
                if (!keep) {
                    frameGenInventoryIds = null
                    frameGenInventoryLastAttemptAt = 0L
                }
                keep
            }
            if (stillKnown) scheduleFrameGenInventoryRefresh()
        }

        var inventoryRevision = drawerGameInventoryRevision
        var scannedNow = false
        var ids = synchronized(frameGenInventoryLock) {
            if (frameGenInventoryRevision != inventoryRevision) {
                frameGenInventoryIds = null
                frameGenInventoryRevision = inventoryRevision
                frameGenInventoryLastAttemptAt = 0L
            }
            frameGenInventoryIds
        }
        if (ids == null) {
            val now = SystemClock.elapsedRealtime()
            val shouldScan = synchronized(frameGenInventoryLock) {
                val currentRevision = drawerGameInventoryRevision
                if (frameGenInventoryRevision != currentRevision) {
                    frameGenInventoryIds = null
                    frameGenInventoryRevision = currentRevision
                    frameGenInventoryLastAttemptAt = 0L
                }
                inventoryRevision = currentRevision
                if (frameGenInventoryIds != null) {
                    false
                } else if (
                    frameGenInventoryLastAttemptAt != 0L &&
                    now - frameGenInventoryLastAttemptAt < 15_000L
                ) {
                    false
                } else {
                    frameGenInventoryLastAttemptAt = now
                    true
                }
            }

            if (shouldScan) {
                val currentIds = runCatching {
                    Library.launchableGames(this, strictRead = true)
                        .mapNotNull { it.profileKey.toLongOrNull() }
                        .toSet()
                }.getOrNull()

                if (currentIds == null) {
                    if (frameGenInventoryRetryScheduled.compareAndSet(false, true)) {
                        uiHandler.postDelayed({
                            frameGenInventoryRetryScheduled.set(false)
                            val retry = synchronized(frameGenInventoryLock) {
                                frameGenInventoryIds == null
                            }
                            if (retry && !isFinishing && !isDestroyed) {
                                applyFrameGen()
                            }
                        }, 15_000L)
                    }
                } else {
                    var published = false
                    synchronized(frameGenInventoryLock) {
                        if (drawerGameInventoryRevision == inventoryRevision &&
                            frameGenInventoryRevision == inventoryRevision
                        ) {
                            ids = cachedIds + currentIds
                            frameGenInventoryIds = ids
                            published = true
                            scannedNow = true
                        }
                    }
                    if (published) {
                        scheduleFrameGenInventoryRefresh()
                        if (frameGenRequests.get() != request) {
                            applyFrameGen()
                        }
                    }
                }
            }

            if (ids == null) {
                ids = synchronized(frameGenInventoryLock) {
                    frameGenInventoryIds
                } ?: emptySet()
            }
        }

        val activeAppId = AgentGuest.activeSteamAppId(
            this, cachedIds + (ids ?: emptySet())
        )
        if (activeAppId == null) {
            val focus = AgentGuest.focus(this)
            val focusedAppId = focus?.optLong("focusedApp", 0L) ?: 0L
            val rescan = !scannedNow && focusedAppId > 0 && synchronized(frameGenInventoryLock) {
                val retained = frameGenInventoryIds
                if (retained != null && focusedAppId !in retained &&
                    focusedAppId != frameGenInventoryMissedAppId
                ) {
                    frameGenInventoryMissedAppId = focusedAppId
                    frameGenInventoryIds = null
                    frameGenInventoryLastAttemptAt = 0L
                    true
                } else {
                    false
                }
            }
            if (rescan) uiHandler.post { if (!isFinishing && !isDestroyed) applyFrameGen() }
            // 769 is Steam's own screen, which is what the guest reports once a game has ended. A report that
            // could not be read says nothing either way.
            return FrameGenTarget(
                FrameGen.Profile(null, FrameGen.Mode.OFF), null,
                gameKnown = focus?.isNull("focusedApp") == false && (focusedAppId <= 0 || focusedAppId == 769L),
            )
        }
        val gameId = activeAppId.toString()
        return FrameGenTarget(FrameGen.profile(this, gameId), gameId)
    }

    private fun applyFrameGen(force: Boolean = false) {
        val request = synchronized(frameGenGlobalLock) {
            if (force) frameGenForcePending.set(true)
            frameGenRequests.incrementAndGet()
        }
        val hz = refreshHz()
        val pip = pipUi && mirrorRefreshLimit() <= 0
        Thread({
            val target = if (pip) null else activeFrameGenTarget(request)
            val profile = target?.profile ?: FrameGen.Profile(null, FrameGen.Mode.OFF)
            val mode = profile.mode
            val needsApply = synchronized(frameGenGlobalLock) {
                if (frameGenActivityGeneration != frameGenGlobalGeneration.get()) return@Thread
                if (request != frameGenRequests.get()) return@Thread
                if (!frameGenActivityActive || isFinishing || isDestroyed) return@Thread
                // Reported under the lock, after the checks: a lookup that a newer one has overtaken says nothing.
                if (target != null && target.gameKnown && SessionState.running) {
                    com.droiddeck.launcher.core.RedmagicPerformance.onActiveGame(this, target.game, starts = false)
                }
                val lastAppliedHz = appliedFrameGenHz
                frameGenForcePending.get() || !profile.canReuse(appliedFrameGen) || lastAppliedHz == null ||
                    kotlin.math.abs(lastAppliedHz - hz) > 0.1f
            }
            val prepared = if (needsApply) FrameGen.prepareApply(this, mode) else null
            val problem = synchronized(frameGenGlobalLock) {
                if (frameGenActivityGeneration != frameGenGlobalGeneration.get()) return@Thread
                if (request != frameGenRequests.get()) return@Thread
                if (!frameGenActivityActive || isFinishing || isDestroyed) return@Thread
                val forcePending = frameGenForcePending.get()
                val lastAppliedHz = appliedFrameGenHz
                if (!forcePending && profile.canReuse(appliedFrameGen) &&
                    lastAppliedHz != null && kotlin.math.abs(lastAppliedHz - hz) <= 0.1f
                ) {
                    appliedFrameGen = profile
                    null
                } else {
                    val ready = prepared ?: return@Thread
                    frameGenForcePending.set(false)
                    lsfgAwaitsInstall = ready.lsfgMissing
                    val profileChanged = !profile.canReuse(appliedFrameGen)
                    FrameGen.applyPrepared(this, ready, hz, profileChanged, profile.lsfgModel).also { problem ->
                        if (problem == null) {
                            appliedFrameGen = profile
                            appliedFrameGenHz = hz
                        } else {
                            appliedFrameGen = null
                            appliedFrameGenHz = null
                        }
                    }
                }
            }
            val state = Lossless.state(this)
            runOnUiThread {
                if (frameGenActivityGeneration != frameGenGlobalGeneration.get()) return@runOnUiThread
                lossless = state
                liveFrameGen = appliedFrameGen
                if (problem != null) Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
                if (appliedFrameGenMode != pacedFrameGenMode) applyOutputPacing()
            }
        }, "frame-gen").start()
    }

    private fun syncLossless() {
        Thread({
            Lossless.sync(this)
            val state = Lossless.state(this)
            runOnUiThread { lossless = state }
        }, "lossless-sync").start()
    }

    /** A game set to LSFG before Lossless Scaling was installed gets it installed, then LSFG turns on by itself. */
    private fun watchLosslessInstall() {
        if (!lsfgAwaitsInstall || !SessionState.running || !losslessCheck.compareAndSet(false, true)) return
        Thread({
            try {
                LosslessInstall.request(this)
                val state = Lossless.state(this)
                runOnUiThread {
                    lossless = state
                    if (state.ready && lsfgAwaitsInstall) {
                        lsfgAwaitsInstall = false
                        applyFrameGen(force = true)
                    }
                }
            } finally {
                losslessCheck.set(false)
            }
        }, "lossless-install-request").start()
    }


    private fun watchSession() {
        val handler = Handler(Looper.getMainLooper())
        var ticks = 0
        val loadingStartedAt = SystemClock.elapsedRealtime()
        val poll = object : Runnable {
            override fun run() {
                if (!watching) return
                recordFexKernelRejection(SessionState.logFile)
                if (::pip.isInitialized) pip.refresh()
                if (SessionState.stopRequested && !SessionState.running && !installingRuntime &&
                    SessionState.phase != SessionPhase.STOPPING) {
                    SessionState.stopRequested = false
                    SessionEvents.transition(SessionPhase.IDLE, "session.cancelled")
                    collectStartArtifacts("session start cancelled")
                    finish()
                    return
                }
                if (loading.visible && !loading.ended && !SessionState.running && !installingRuntime &&
                    SessionLoadingDecision.shouldReturnToLauncher(
                        loadingStartedAt, SystemClock.elapsedRealtime(), SessionState.running, SessionState.phase)) {
                    finish()
                    return
                }
                if (loading.visible && !loading.ended) {
                    if (!installingRuntime) loading.update(this@SessionActivity, SessionState.logFile)
                    if (ticks++ % 2 == 0) loading.tick()
                }
                if (++losslessTicks % LOSSLESS_CHECK_TICKS == 0) watchLosslessInstall()
                handler.postDelayed(this, 500)
            }
        }
        handler.post(poll)
    }

    private fun onSessionEnded(status: Int) {
        recordFexKernelRejection(SessionState.logFile)
        auraMenuPresentation?.close()
        ended = true
        SessionState.closeEndedScreen = closeEndedScreen
        runOnUiThread { com.droiddeck.launcher.session.KeepTopActivity.end() }
        runOnUiThread { refreshAirTriggers() }
        ++steamVrRequestGeneration
        if (isInPictureInPictureMode) {
            runOnUiThread { finish() }
            return
        }
        closeSecondScreen(reset = true)
        updateGlassesScreen()
        updateHeadTracker()
        Thread({
            val hint = sessionExitHint(status)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (status == 0) SessionState.takeRelaunch()?.let { next ->
                    next.putExtra(EXTRA_RETURN_HOME, intent.getBooleanExtra(EXTRA_RETURN_HOME, false))
                    next.putExtra(EXTRA_LINK_TASK, intent.getIntExtra(EXTRA_LINK_TASK, -1))
                    relaunch(next)
                    return@runOnUiThread
                }
                showEnded(status, hint)
            }
        }, "session-end-hint").start()
    }

    // recreate() keeps this window, and Compose content added to it afterwards never recomposes, so the
    // loading screen of the next session stays up over a running session. A new instance gets its own window.
    // This instance finishes first because the activity is singleTask and would otherwise take the intent itself.
    private fun relaunch(next: Intent) {
        closeAtOnce = true
        super.finish()
        startActivity(next)
        overridePendingTransition(0, 0)
    }

    private fun showEnded(status: Int, hint: EndHint?) {
        if (status == 0 && hint?.evenOnSuccess != true) {
            finish()
            return
        }
        val stopped = when (SessionState.mode) {
            SessionService.MODE_RUN -> com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program)
                ?.let { getString(R.string.session_ended_named, it) } ?: getString(R.string.session_ended_program)
            SessionService.MODE_DESKTOP -> getString(R.string.session_ended_desktop)
            else -> getString(R.string.session_ended_named, "Steam")
        }
        repairOffered = hint?.repair == true
        appInfoOffered = hint?.appInfo == true
        loading.showEnded(
            hint?.text ?: stopped,
            getString(R.string.session_ended_detail, status,
                SessionState.logFile?.path?.let { android.text.BidiFormatter.getInstance().unicodeWrap(it, android.text.TextDirectionHeuristics.LTR) }
                    ?: getString(R.string.session_ended_no_log)),
        )
        focusEndedScreen()
    }

    private fun releasePads(keepBackTap: Boolean = false) {
        inputMotion.stop()
        physicalInputBindings?.release()
        airTriggerInput?.release()
        com.droiddeck.launcher.input.HomeButtonShortcuts.cancel(this)
        backQamInput.cancel(keepTap = keepBackTap)
        padBridge?.releaseAll()
        joyConVr?.releaseButtons()
    }

    private fun focusEndedScreen() {
        drawerOpen = false
        releasePads()
        uiHandler.post { sessionOverlay.requestFocus() }
    }

    private fun repairRuntime() {
        val again = Intent(intent).putExtra(EXTRA_REPAIR_RUNTIME, true)
        closeAtOnce = true
        finish()
        startActivity(again)
    }

    private fun restartForUnusableDisplay() {
        val fault = WaylandCompositor.compositorFault()
        val downloading = com.droiddeck.launcher.stores.StoresState.latestDownloads.any { it.isActive }
        Log.w(TAG, "the compositor's GPU device from an earlier session is unusable ($fault); " +
            if (downloading) "a store download is running, so DroidDeck is not restarted" else "restarting DroidDeck for this session")
        SessionEvents.record("compositor.unusable", mapOf("fault" to fault, "restart" to !downloading))
        if (downloading) {
            SessionEvents.fail("DISPLAY_DEVICE_UNUSABLE", fault)
            loading.showEnded(getString(R.string.session_end_present_fault, fault))
            focusEndedScreen()
            return
        }
        val again = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        closeAtOnce = true
        finish()
        startActivity(again)
        Runtime.getRuntime().exit(0)
    }

    private fun openAppInfo() {
        runCatching { startActivity(com.droiddeck.launcher.core.SteamIntegration.appInfo(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun retrySession() {
        val again = Intent(intent)
        closeAtOnce = true
        finish()
        startActivity(again)
    }

    private class EndHint(val text: String, val evenOnSuccess: Boolean = false, val repair: Boolean = false, val appInfo: Boolean = false)

    private fun runtimeDamageHint(): EndHint? {
        val broken = runCatching { com.droiddeck.launcher.runtime.RuntimeHealth.brokenLibraryLinks(this) }.getOrDefault(emptyList())
        if (broken.isEmpty()) return null
        Log.w(TAG, "runtime has ${broken.size} broken library link(s): ${broken.take(8).joinToString()}")
        return EndHint(resources.getQuantityString(R.plurals.session_end_runtime_damaged, broken.size, broken.size, broken.first()), repair = true)
    }

    private fun presentationFault(): String? {
        runCatching { com.droiddeck.launcher.wayland.WaylandCompositor.compositorFault() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        val waylandLog = SessionState.logDirectory?.let { File(it, "wayland.log") }?.takeIf { it.isFile } ?: return null
        return try {
            java.io.RandomAccessFile(waylandLog, "r").use { f ->
                val start = maxOf(0L, waylandLog.length() - 256L * 1024)
                f.seek(start)
                val bytes = ByteArray((waylandLog.length() - start).toInt())
                f.readFully(bytes)
                var fault: String? = null
                String(bytes, Charsets.ISO_8859_1).lineSequence().forEach { line ->
                    val i = line.indexOf("DD_PRESENT_FAULT: ")
                    if (i >= 0) fault = line.substring(i + 18).trim().ifEmpty { null }
                    else if (line.contains("presentation recovered: fault cleared")) fault = null
                }
                fault
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startFailureHint(): EndHint? {
        val code = SessionState.failureCode ?: return null
        if (code == "GUEST_EXIT") return null
        val message = SessionState.failureMessage ?: return null
        return EndHint(message, appInfo = code == com.droiddeck.launcher.session.InetSocketProbe.FAILURE_CODE)
    }

    private fun presentationFaultHint(): EndHint? = presentationFault()?.let {
        EndHint(getString(R.string.session_end_present_fault, it), evenOnSuccess = true)
    }

    private fun sessionExitHint(status: Int): EndHint? {
        val (crashed, killed) = com.droiddeck.launcher.gpu.VkBridgeComponent.endedDuringSession()
        val hint = if (status == 0) bridgeCrashedHint(crashed) ?: bridgeKilledHint(killed) ?: sessionEndHint(SessionState.logFile)
            else runtimeDamageHint() ?: bridgeCrashedHint(crashed) ?: bridgeKilledHint(killed) ?: sessionEndHint(SessionState.logFile) ?: startFailureHint()
        return hint?.takeIf { status != 0 || it.evenOnSuccess }
    }

    private fun bridgeCrashedHint(crashed: com.droiddeck.launcher.gpu.VkBridgeComponent.Crashed?): EndHint? {
        if (crashed == null) return null
        val why = crashed.reason.ifEmpty { getString(R.string.session_end_bridge_exit_status, crashed.status) }
        return EndHint(getString(R.string.session_end_bridge_crashed, why, getString(R.string.report_problem)), evenOnSuccess = true)
    }

    /** The bridge server killed by the system while the session ran (MaliBridge#18): the game ended with it,
     *  so say why instead of closing as if it had ended by itself. */
    private fun bridgeKilledHint(killed: com.droiddeck.launcher.gpu.VkBridgeComponent.Killed?): EndHint? {
        if (killed == null) return null
        return EndHint(if (killed.lowMemory) getString(R.string.session_end_bridge_low_memory)
            else getString(R.string.session_end_bridge_killed, getString(R.string.report_problem)), evenOnSuccess = true)
    }

    @Synchronized
    private fun recordFexKernelRejection(log: File?) {
        if (fexKernelRejectedInSession || log == null || !log.isFile) return
        try {
            val path = log.absolutePath
            if (fexKernelLogPath != path || log.length() < fexKernelLogOffset) {
                fexKernelLogPath = path
                fexKernelLogOffset = 0L
                fexKernelLogTail = ""
            }
            if (log.length() == fexKernelLogOffset) return
            java.io.RandomAccessFile(log, "r").use { file ->
                file.seek(fexKernelLogOffset)
                val buffer = ByteArray(8192)
                while (true) {
                    val count = file.read(buffer)
                    if (count <= 0) break
                    val text = fexKernelLogTail + String(buffer, 0, count, Charsets.ISO_8859_1)
                    if (text.contains(FEX_KERNEL_REJECTED)) {
                        fexKernelRejectedInSession = true
                        break
                    }
                    fexKernelLogTail = text.takeLast(FEX_KERNEL_REJECTED.length - 1)
                }
                fexKernelLogOffset = file.filePointer
            }
        } catch (_: Exception) {
            // Keep the session exit path independent of log read failures.
        }
    }

    private fun fexKernelRejectionHint(): EndHint? {
        if (!fexKernelRejectedInSession) return null
        return EndHint(
            getString(R.string.session_end_fex_kernel, System.getProperty("os.version").orEmpty()),
            evenOnSuccess = true,
        )
    }

    private fun sessionEndHint(log: File?): EndHint? {
        presentationFaultHint()?.let { return it }
        if (log == null || !log.isFile) return fexKernelRejectionHint()
        return try {
            var fexMissing = false
            val size = log.length()
            val text = java.io.RandomAccessFile(log, "r").use { f ->
                val start = maxOf(0L, size - 512L * 1024)
                f.seek(start)
                val bytes = ByteArray((size - start).toInt())
                f.readFully(bytes)
                String(bytes, Charsets.ISO_8859_1)
            }
            text.lineSequence().forEach { line ->
                if (line.startsWith("== droiddeck-session ")) fexMissing = false
                if (line.contains(FEX_MISSING)) fexMissing = true
            }
            val steamSetup = com.droiddeck.launcher.session.SteamClientSetupFailure.find(text.lineSequence())
            val launchFailure = com.droiddeck.launcher.session.SessionLaunchFailure.find(text.lineSequence())
            val fexKernel by lazy {
                if (fexKernelRejectedInSession || com.droiddeck.launcher.session.FexHost.kernelHidesCpuFeatures())
                    getString(R.string.session_end_fex_kernel, System.getProperty("os.version").orEmpty())
                else null
            }
            if (steamSetup != null) {
                val message = getString(if (steamSetup.download) R.string.session_end_steam_download else R.string.session_end_steam_setup)
                val x64Kernel = if (SessionState.steamClientArch == "x86_64") fexKernel else null
                EndHint(listOfNotNull(message, steamSetup.curlError, x64Kernel).joinToString("\n"))
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.INET_SOCKET_BLOCKED) {
                EndHint(getString(R.string.session_end_inet_blocked), appInfo = true)
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.STEAM_ILLEGAL_INSTRUCTION) {
                val message = getString(R.string.session_end_steam_sigill)
                val fallback = when (SessionState.steamClientArch) {
                    "arm64" -> fexKernel ?: getString(R.string.session_end_steam_try_x64)
                    "x86_64" -> fexKernel
                    else -> null
                }
                EndHint(listOfNotNull(message, fallback).joinToString("\n"))
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.VULKAN_DEVICE_MISSING) {
                val gpu = com.droiddeck.launcher.gpu.GpuInfo.detect()
                val family = gpu.family
                val adreno = family != com.droiddeck.launcher.gpu.GpuInfo.Family.NOT_ADRENO &&
                    family != com.droiddeck.launcher.gpu.GpuInfo.Family.POWERVR && !family.mali
                val message = getString(R.string.session_end_vulkan_device)
                EndHint(if (adreno) message else "${gpu.name} (${family.label(gpu.name)})\n$message")
            } else if (fexKernelRejectedInSession) {
                EndHint(fexKernel ?: getString(R.string.session_end_fex_missing, getString(R.string.session_end_program)), evenOnSuccess = true)
            } else if (fexMissing && !(com.droiddeck.launcher.runtime.LinuxFex.installed(this) && com.droiddeck.launcher.runtime.LinuxFex.ready(this))) {
                val what = com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program) ?: getString(R.string.session_end_program)
                EndHint(fexKernel ?: getString(R.string.session_end_fex_missing, what), evenOnSuccess = true)
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.GPU_DEVICE_LOST) {
                val gpu = com.droiddeck.launcher.gpu.GpuInfo.detect()
                val msgRes = if (!com.droiddeck.launcher.core.DeviceSupport.adreno() &&
                    !com.droiddeck.launcher.gpu.SystemVulkanDriver.isAvailable() &&
                    !com.droiddeck.launcher.session.SessionPrefs.venus(this) &&
                    com.droiddeck.launcher.session.VenusComponent.available(this) &&
                    com.droiddeck.launcher.session.VenusComponent.hostVulkanTooOld(this) == null
                ) {
                    R.string.session_end_gpu_device_lost_venus
                } else {
                    R.string.session_end_gpu_device_lost
                }
                EndHint("${gpu.name}\n${getString(msgRes)}")
            } else null
        } catch (e: Exception) {
            fexKernelRejectionHint()
        }
    }


    internal fun dispatchImeKeyEvent(event: KeyEvent): Boolean = dispatchKeyEvent(event, orderedImeKey = true)

    internal fun sendImeText(text: String) {
        val keys = if (SessionState.mode == SessionService.MODE_DESKTOP) com.droiddeck.launcher.input.GuestKeys.softControlKeys(text) else null
        if (keys == null) {
            WaylandCompositor.textInputCommit(text)
            return
        }
        for (evdev in keys) {
            sendGuestKey(evdev, true, 16, orderedImeKey = true)
            sendGuestKey(evdev, false, 16, orderedImeKey = true)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = dispatchKeyEvent(event, orderedImeKey = false)

    private fun dispatchKeyEvent(event: KeyEvent, orderedImeKey: Boolean): Boolean {
        val normalized = com.droiddeck.launcher.input.GuestKeys.normalizeKeyboardEscape(event)
        if (normalized === event) return dispatchSessionKeyEvent(event, orderedImeKey)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            Log.i(TAG, "hardware Esc normalized from Back device=${event.deviceId} scan=${event.scanCode}")
        }
        return dispatchSessionKeyEvent(normalized, orderedImeKey)
    }

    private fun physicalInputAccepted() = resumed && !menuOwnsController && !pcKeyboardOpen && !achievementsOpen &&
        !inputSettingsOpen && !gestureSettingsOpen && !SessionState.suspended && !loading.visible

    private fun dispatchSessionKeyEvent(event: KeyEvent, orderedImeKey: Boolean): Boolean {
        if (com.droiddeck.launcher.ui.AgentPet.handleBack(this, event)) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> {
                val steamVolume =
                    SessionState.mode == SessionService.MODE_STEAM && SessionState.running &&
                    SessionState.firstFrameSeen && !SessionState.suspended && !ended &&
                    !pipUi && !menuOwnsController && !pcKeyboardOpen && !achievementsOpen &&
                    !gestureSettingsOpen && !inputSettingsOpen && !appTextFocus && window.decorView.hasWindowFocus()
                if (steamVolume) {
                    val audio = getSystemService(android.media.AudioManager::class.java)
                    if (com.droiddeck.launcher.input.SteamVolumeKeys.dispatch(event, !audio.isVolumeFixed) { direction ->
                            audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction, 0)
                        }) return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        if (penStream.holdsKey(event) || (penSettings.mode != SessionPrefs.PEN_TOUCH && PenStream.isPenKey(event))) return penStream.onKey(event)
        if (airTriggerInput?.onKey(event) { physicalInputAccepted() && !pipUi && !appTextFocus } == true) return true
        if (appTextFocus) return super.dispatchKeyEvent(event)
        if (!pipUi) {
            if (physicalInputBindings?.onKey(event, physicalInputAccepted()) == true) return true
            if (physicalShortcuts.onKey(
                    event,
                    enabled = resumed && SessionState.running && !SessionState.suspended &&
                        !(menuOwnsController && event.keyCode == KeyEvent.KEYCODE_BUTTON_A) &&
                        !(menuOwnsController && PhysicalShortcuts.isDrawerNavigationKey(event)) &&
                        (event.deviceId to event.keyCode) !in resumeKeysDown &&
                        !(::loading.isInitialized && (loading.visible || loading.ended)) &&
                        !pcKeyboardOpen && !achievementsOpen && !gestureSettingsOpen && !inputSettingsOpen,
                    steam = SessionState.mode == SessionService.MODE_STEAM,
                ) { action ->
                    backTaps.cancel()
                    if (!dockedMenuIdle) drawerControllerActive = true
                    Log.i(TAG, "physical shortcut ${action.name} device=${event.deviceId} key=${event.keyCode} scan=${event.scanCode}")
                    when (action) {
                        PhysicalShortcuts.Action.STEAM -> sendSteamGuide()
                        PhysicalShortcuts.Action.QAM -> triggerSteamQam()
                        PhysicalShortcuts.Action.DROIDDECK -> if (!dockedTouchOnly) toggleSessionMenu()
                    }
                }) return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            Log.i(TAG, String.format(java.util.Locale.ROOT, "back key device=%d (%s) source=0x%x flags=0x%x",
                event.deviceId, event.device?.name, event.source, event.flags))
        }
        val mouseToGuest = !pipUi && !appTextFocus && !drawerOpen && !pcKeyboardOpen && !achievementsOpen && !gestureSettingsOpen && !inputSettingsOpen &&
            !SessionState.suspended && !(::loading.isInitialized && (loading.visible || loading.ended))
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            com.droiddeck.launcher.input.MouseBackInput.isInjectedBack(event)) lastExternalMouse = null
        val mouseBackHandled = mouseBackInput.onKeyEvent(event, mouseToGuest)
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            com.droiddeck.launcher.input.MouseBackInput.isInjectedBack(event) && mouseToGuest) {
            val device = lastExternalMouse
            if (mouseBackHandled && device != null) {
                Log.i(TAG, String.format(java.util.Locale.ROOT,
                    "injected Back right-click mouse=\"%s\" (%04x:%04x, id %d, sources 0x%x, external=%s, virtual=%s)",
                    device.name, device.vendorId, device.productId, device.id, device.sources,
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || device.isExternal, device.isVirtual))
            } else if (!mouseBackHandled) {
                Log.i(TAG, "injected Back no external mouse found")
            }
        }
        if (mouseBackHandled) return true
        val backToQam = !pipUi && !appTextFocus && (!menuOwnsController || backQamInput.awaitingTap) && !pcKeyboardOpen && !achievementsOpen &&
            !inputSettingsOpen && !gestureSettingsOpen &&
            SessionState.mode == SessionService.MODE_STEAM && SessionState.running && SessionState.firstFrameSeen &&
            !SessionState.suspended && padBridge?.canHoldQam() == true
        if (backQamInput.onKeyEvent(event, backToQam)) {
            backTaps.cancel()
            return true
        }
        if (pipUi) return true
        if (event.keyCode == KeyEvent.KEYCODE_BACK && backTapOpenedDrawer && backTaps.pending) {
            when {
                event.action == KeyEvent.ACTION_DOWN -> backTaps.hold()
                event.action == KeyEvent.ACTION_UP && !event.isCanceled -> backTaps.tap()
                event.action == KeyEvent.ACTION_UP -> backTaps.cancel()
            }
            return true
        }
        val pad = com.droiddeck.launcher.input.JoyCon.normalize(event)
        if (pad !== event) return dispatchKeyEvent(pad, orderedImeKey)
        val fromController = PadBridge.isControllerKeyEvent(event)
        if (fromController && (menuOwnsController || pcKeyboardOpen || achievementsOpen || inputSettingsOpen || gestureSettingsOpen || SessionState.suspended)) {
            padBridge?.setInputEnabled(false)
            padBridge?.onKeyEvent(event)
        }
        if (fromController && event.action == KeyEvent.ACTION_DOWN && !dockedMenuIdle) {
            if (menuOwnsController && !drawerControllerActive) focusDrawer()
            drawerControllerActive = true
        }
        if (fromController && event.keyCode == KeyEvent.KEYCODE_BUTTON_B && ::loading.isInitialized && loading.visible && !loading.ended && !drawerOpen) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                SessionService.cancelThaw(this)
                finish()
            }
            return true
        }
        if (::loading.isInitialized && loading.ended) {
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) finish()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val drawerShortcutKey = event.deviceId to event.keyCode
        if (fromController && (event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT || event.keyCode == KeyEvent.KEYCODE_BUTTON_START) &&
            ((menuOwnsController && SessionState.mode == SessionService.MODE_STEAM) || drawerShortcutKey in drawerShortcutKeysDown)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                drawerShortcutKeysDown.add(drawerShortcutKey)
                if (event.repeatCount == 0) {
                    releaseDrawerDirection()
                    if (event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) sendSteamGuide() else triggerSteamQam()
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                drawerShortcutKeysDown.remove(drawerShortcutKey)
            }
            return true
        }
        if (drawerOpen && (menuOwnsController || (!fromController && !(dockedTouchOnly && event.keyCode == KeyEvent.KEYCODE_BACK)))) {
            if (fromController && (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R1)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    // The bumpers walk the tabs on the strip; a page kept inside More counts as the More tab.
                    val pages = sessionDrawerPages(achievementsInFront != null)
                    drawerPage = pages.strip().step(pages.tabFor(drawerPage), if (event.keyCode == KeyEvent.KEYCODE_BUTTON_R1) 1 else -1)
                    releaseDrawerDirection()
                }
                return true
            }
            val handled = dispatchToDrawer(event)
            if (event.action == KeyEvent.ACTION_DOWN) {
                Log.i(TAG, "drawer key=${KeyEvent.keyCodeToString(event.keyCode)} handled=$handled viewFocused=${sessionOverlay.hasFocus()}")
            }
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (!handled && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (drawerLayerOpen) drawerBackRequests++ else closeSessionMenu()
                }
                releaseDrawerDirection()
            }
            return true
        }
        val resumeKey = event.keyCode == KeyEvent.KEYCODE_BUTTON_A || event.keyCode == KeyEvent.KEYCODE_BUTTON_START ||
            event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE || HomeGuideInput.isHome(event.keyCode)
        val resumeKeyId = event.deviceId to event.keyCode
        if (fromController && resumeKey && (SessionState.suspended || resumeKeyId in resumeKeysDown)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                resumeKeysDown.add(resumeKeyId)
                if (event.repeatCount == 0 && SessionState.suspended) SessionService.resume(this)
            } else if (event.action == KeyEvent.ACTION_UP) {
                resumeKeysDown.remove(resumeKeyId)
            }
            return true
        }
        if ((pcKeyboardOpen || achievementsOpen || inputSettingsOpen) && fromController) return super.dispatchKeyEvent(event)
        if (!fromController && event.keyCode != KeyEvent.KEYCODE_BACK && sendToTopDesktop(event)) return true
        if (joyConVr?.onKeyEvent(event) == true) return true
        if (fromController && padMouseMode()) PadBridge.noteControllerKey(event)
        if (fromController && event.keyCode != KeyEvent.KEYCODE_BACK && padMouseMode() && padMouse.onKey(event)) return true
        if (event.keyCode != KeyEvent.KEYCODE_BACK && padBridge?.onKeyEvent(event) == true) return true
        val keyboardKey = event.keyCode != KeyEvent.KEYCODE_BACK ||
            com.droiddeck.launcher.input.GuestKeys.isKeyboardEscape(event.keyCode, event.scanCode)
        if (CompositorHost.isStarted && keyboardKey && !fromController) {
            if (!orderedImeKey && event.deviceId > 0 && routeHardwareKey(event)) return true
            val down = event.action == KeyEvent.ACTION_DOWN
            if (down && event.repeatCount > 0) {
                com.droiddeck.launcher.input.GuestKeys.repeatText(event, sendText = WaylandCompositor::textInputCommit)
                return true
            }
            val owner = if (event.deviceId <= 0) 16 else 8
            if (com.droiddeck.launcher.input.GuestKeys.send(event, sendText = WaylandCompositor::textInputCommit) { code, pressed -> sendGuestKey(code, pressed, owner, orderedImeKey) }) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hardwarePressKey(event: KeyEvent): HardwarePressKey =
        HardwarePressKey(
            event.deviceId,
            event.keyCode,
            if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) event.scanCode else 0,
        )

    private fun visibleAndroidKeyboard(): KeyboardHost? {
        val primary = keyboard
        if (primary != null && primary.visible) return primary
        val second = secondScreenPresentation?.visibleKeyboardHost()
        if (second != null && second.visible) return second
        return null
    }

    /** Keeps the first-down route for a physical press across repeats and release. */
    private fun routeHardwareKey(event: KeyEvent): Boolean {
        val key = hardwarePressKey(event)
        if (event.action == KeyEvent.ACTION_UP) {
            val press = hardwarePresses.remove(key) ?: return false
            press.host?.typeHardwareKey(event)
            return press.route != HardwareRoute.GUEST
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val previous = hardwarePresses[key]
        if (previous != null && previous.downTime == event.downTime) {
            if (event.repeatCount == 0) return previous.route != HardwareRoute.GUEST
            return when (previous.route) {
                HardwareRoute.GUEST -> false
                HardwareRoute.SWALLOW -> true
                HardwareRoute.TEXT -> {
                    val host = previous.host ?: return false
                    if (host.visible) host.typeHardwareKey(event)
                    true
                }
            }
        }
        if (previous != null) hardwarePresses.remove(key)
        val host = visibleAndroidKeyboard()
        if (host != null && host.typeHardwareKey(event)) {
            hardwarePresses[key] = HardwarePress(HardwareRoute.TEXT, event.downTime, host)
            return true
        }
        hardwarePresses[key] = HardwarePress(HardwareRoute.GUEST, event.downTime)
        return false
    }

    private fun sendToTopDesktop(event: KeyEvent): Boolean {
        val key = event.deviceId to event.keyCode
        val owned = if (event.action == KeyEvent.ACTION_UP) topDesktopKeys.remove(key) else topDesktopFocused()
        if (!owned || !super.dispatchKeyEvent(event)) return false
        if (event.action == KeyEvent.ACTION_DOWN) topDesktopKeys += key
        return true
    }

    private fun topDesktopFocused(): Boolean {
        if (!bottomOutputActive) return false
        var view: View? = currentFocus
        while (view != null) {
            if (view is com.droiddeck.launcher.ui.BottomDesktopPanel) return true
            view = view.parent as? View
        }
        return false
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        notePalmPen(event)
        if (pipUi) return true
        notePress(event)
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) recaptureOnClick(event)
        if (PadBridge.isControllerMotionEvent(event) && (menuOwnsController || pcKeyboardOpen || achievementsOpen || inputSettingsOpen || gestureSettingsOpen || SessionState.suspended)) {
            padBridge?.setInputEnabled(false)
            padBridge?.onMotionEvent(event)
        }
        if (menuOwnsController && PadBridge.isControllerMotionEvent(event)) {
            if (!drawerControllerActive) focusDrawer()
            drawerControllerActive = true
            if (event.actionMasked == MotionEvent.ACTION_MOVE &&
                event.isFromSource(InputDevice.SOURCE_JOYSTICK)
            ) {
                dispatchDrawerDirection(event)
            }
            return true
        }
        if (drawerDirectionKey != KeyEvent.KEYCODE_UNKNOWN) releaseDrawerDirection()
        if ((pcKeyboardOpen || achievementsOpen || inputSettingsOpen) && PadBridge.isControllerMotionEvent(event)) return super.dispatchGenericMotionEvent(event)
        if (joyConVr?.onMotionEvent(event) == true) return true
        if (PadBridge.isControllerMotionEvent(event) && padMouseMode() && padMouse.onMotion(event)) return true
        if (padBridge?.onMotionEvent(event) == true) return true
        val pen = PenStream.penIndex(event)
        if (pen >= 0) when (routePen(event, pen)) {
            PenRouter.Route.TOUCH -> {}
            PenRouter.Route.PEN -> {
                if (!appUiOwnsPointer()) return inSurfaceSpace(event) { penSample(event, pen) } || super.dispatchGenericMotionEvent(event)
                if (super.dispatchGenericMotionEvent(event)) {
                    penStream.cancel()
                    return true
                }
                return !touchEditorOpen && inSurfaceSpace(event) { penSample(event, pen) }
            }
            else -> return super.dispatchGenericMotionEvent(event)
        }
        if ((event.isFromSource(android.view.InputDevice.SOURCE_MOUSE) ||
                event.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD)) && !drawerOpen) {
            if (appUiOwnsPointer()) {
                if (super.dispatchGenericMotionEvent(event)) return true
                if (touchEditorOpen) return false
                if (inSurfaceSpace(event) { onMouse(event) }) return true
                return false
            }
            if (inSurfaceSpace(event) { onMouse(event) }) return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTrackballEvent(event: MotionEvent): Boolean =
        onCapturedPointer(event) || super.dispatchTrackballEvent(event)

    private fun controlTakesTouchAt(rawX: Float, rawY: Float): Boolean {
        val at = IntArray(2)
        fun takes(view: View, hit: (Float, Float) -> Boolean): Boolean {
            if (!view.isShown) return false
            view.getLocationOnScreen(at)
            val x = rawX - at[0]
            val y = rawY - at[1]
            return x >= 0f && y >= 0f && x < view.width && y < view.height && hit(x, y)
        }
        return onScreenControls?.let { takes(it, it::takesTouchAt) } == true ||
            steamTouchControls?.let { takes(it, it::takesTouchAt) } == true ||
            unfoldedPanel?.let { takes(it, it::takesTouchAt) } == true ||
            unfoldedDeckSurface?.let { takes(it, it::takesTouchAt) } == true ||
            unfoldedKeys?.let { takes(it) { _, _ -> true } } == true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = palmFilter.dispatch(event)

    private fun deliverTouch(event: MotionEvent): Boolean {
        if (pipUi) return true
        notePress(event)
        if (phoneOffRequested && !phoneOff && gameOnMonitor()) peekPhoneScreen()
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || PenStream.penIndex(event) >= 0)) {
            drawerControllerActive = false
            gestureTouchStreamGate.reset()
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) recaptureOnClick(event)
        return super.dispatchTouchEvent(event)
    }

    private fun notePalmPen(event: MotionEvent) {
        val pen = PenStream.penIndex(event)
        if (pen < 0 || !PalmFilter.armsGate(event, pen)) return
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE ->
                palmGate.onPen(event.eventTime, PalmGate.Pen.HOVER, event.deviceId)
            MotionEvent.ACTION_HOVER_EXIT -> palmGate.leave(event.eventTime)
        }
    }

    private fun dispatchDrawerDirection(event: MotionEvent) {
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val hatActive = maxOf(abs(hatX), abs(hatY)) >= DRAWER_HAT_THRESHOLD
        val joyCon = event.device?.takeIf {
            auraMenuPresentation != null && com.droiddeck.launcher.input.JoyCon.side(it) >= 0
        }
        val axes = joyCon?.let {
            com.droiddeck.launcher.input.JoyCon.stickAxes(com.droiddeck.launcher.input.JoyCon.side(it), it, event.source)
        }
        val x = if (hatActive) hatX else centeredStickAxis(event, axes?.get(0) ?: MotionEvent.AXIS_X)
        val y = if (hatActive) hatY else centeredStickAxis(event, axes?.get(1) ?: MotionEvent.AXIS_Y)
        val directionThreshold = if (drawerDirectionKey == KeyEvent.KEYCODE_UNKNOWN) {
            DRAWER_STICK_ENTER_THRESHOLD
        } else {
            DRAWER_STICK_EXIT_THRESHOLD
        }
        val previousWasHorizontal = drawerDirectionKey == KeyEvent.KEYCODE_DPAD_LEFT ||
            drawerDirectionKey == KeyEvent.KEYCODE_DPAD_RIGHT
        val horizontalWins = if (previousWasHorizontal) {
            abs(x) >= abs(y) * DRAWER_ACTIVE_DIRECTION_MARGIN
        } else {
            abs(x) > abs(y) * DRAWER_DIRECTION_MARGIN
        }
        val keyCode = when {
            maxOf(abs(x), abs(y)) < directionThreshold -> KeyEvent.KEYCODE_UNKNOWN
            horizontalWins && x < 0f -> KeyEvent.KEYCODE_DPAD_LEFT
            horizontalWins -> KeyEvent.KEYCODE_DPAD_RIGHT
            y < 0f -> KeyEvent.KEYCODE_DPAD_UP
            else -> KeyEvent.KEYCODE_DPAD_DOWN
        }
        val now = SystemClock.uptimeMillis()
        if (keyCode == drawerDirectionKey) return
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN && event.deviceId != drawerDirectionDeviceId) return

        Log.i(TAG, "drawer axis source=${event.source} x=$x y=$y direction=$keyCode")
        releaseDrawerDirection()
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return

        drawerDirectionKey = keyCode
        drawerDirectionDeviceId = event.deviceId
        drawerDirectionDownTime = now
        drawerDirectionRepeatCount = 0
        dispatchDrawerKey(KeyEvent.ACTION_DOWN, 0, now)
        uiHandler.postDelayed(drawerDirectionRepeat, drawerFirstRepeatDelayMs)
    }

    private fun centeredStickAxis(event: MotionEvent, axis: Int): Float {
        val value = event.getAxisValue(axis)
        val flat = (event.device?.getMotionRange(axis, event.source)?.flat ?: 0f)
            .coerceIn(0f, 0.95f)
        val magnitude = abs(value)
        if (magnitude <= flat) return 0f

        val centered = ((magnitude - flat) / (1f - flat)).coerceIn(0f, 1f)
        return if (value < 0f) -centered else centered
    }

    private fun releaseDrawerDirection() {
        uiHandler.removeCallbacks(drawerDirectionRepeat)
        if (drawerDirectionKey == KeyEvent.KEYCODE_UNKNOWN) return
        dispatchDrawerKey(KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis())
        drawerDirectionKey = KeyEvent.KEYCODE_UNKNOWN
        drawerDirectionDeviceId = -1
        drawerDirectionRepeatCount = 0
    }

    private fun dispatchDrawerKey(action: Int, repeatCount: Int, eventTime: Long) {
        val event = KeyEvent(
            drawerDirectionDownTime, eventTime, action, drawerDirectionKey,
            repeatCount, 0, drawerDirectionDeviceId, 0, 0, InputDevice.SOURCE_DPAD,
        )
        if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
            Log.i(TAG, "drawer synthetic key=${KeyEvent.keyCodeToString(drawerDirectionKey)} viewFocused=${sessionOverlay.hasFocus()}")
        }
        dispatchToDrawer(event)
    }

    private fun dockedMenu(): SecondScreenPresentation? = secondScreenPresentation?.takeIf { drawerDocked && it.menuShown }

    private fun dispatchToDrawer(event: KeyEvent): Boolean {
        auraMenuPresentation?.let { return it.dispatchWindowKey(event) }
        val bottom = dockedMenu()
        if (bottom != null && event.keyCode != KeyEvent.KEYCODE_BACK) return bottom.dispatchMenuKey(event)
        return super.dispatchKeyEvent(event)
    }

    private fun focusDrawer(): Boolean = auraMenuPresentation?.focus() ?: dockedMenu()?.focusMenu() ?: sessionOverlay.requestFocus()

    private fun dockDrawer(): Boolean {
        if (pipUi || !started || glassesScreen != null || bottomGame != null || !::displayManager.isInitialized) return false
        val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return false
        if (secondScreenDisplays.none { it.id == target.displayId }) return false
        val shown = secondScreenPresentation?.display?.displayId
        return shown == null || shown == target.displayId
    }

    private fun openDockedMenu(): Boolean {
        val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return false
        return try {
            val presentation = secondScreenPresentation ?: secondScreenPresentation(target).also {
                secondScreenPresentation = it
            }
            if (!presentation.isShowing) presentation.show()
            presentation.showMenu(true)
            updateKeyboardRoute()
            com.droiddeck.launcher.session.KeepTopActivity.rearm()
            updateKeepTop()
            presentation.menuShown
        } catch (e: Exception) {
            Log.w(TAG, "could not open the menu on ${target.name}", e)
            if (secondScreenMode == SecondScreenMode.NONE) closeSecondScreen(reset = false)
            false
        }
    }

    private fun closeDockedMenu() {
        dockedMenuClosedAt = SystemClock.uptimeMillis()
        SessionState.bottomMenu = false
        drawerDocked = false
        val presentation = secondScreenPresentation ?: return
        presentation.showMenu(false)
        if (secondScreenMode == SecondScreenMode.NONE) closeSecondScreen(reset = false) else updateKeyboardRoute()
        if (gamePanelPending) uiHandler.post { restoreGamePanel(gestureGame) }
    }


    private val gamescopeConvarRequests = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gamescope-convar").apply { isDaemon = true }
    }
    private fun gamescopeConvar(name: String, applied: Int?, wanted: () -> Int?) = GamescopeConvarSync(
        name, wanted,
        execute = { runCatching { gamescopeConvarRequests.execute(it) } },
        retryLater = { uiHandler.postDelayed(it, 2_000) },
        set = { convar, value -> AgentGuest.setGamescopeConvar(this, convar, value) },
        maxRetries = RELATIVE_MOUSE_MAX_RETRIES,
        applied = applied,
    )

    @Volatile private var desiredRelativeMouseMode = 0
    private val relativeMouse = gamescopeConvar("relative_mouse", null, ::relativeMouseConvar)

    private fun setRelativeMouse(mode: Int) {
        desiredRelativeMouseMode = mode
        relativeMouse.restart()
    }

    private fun requestRelativeMouse() = relativeMouse.request()

    private fun relativeMouseConvar(): Int {
        val wanted = desiredRelativeMouseMode
        val touchpadRoute = com.droiddeck.launcher.input.TouchRouter.decide(com.droiddeck.launcher.input.TouchRouter.Snapshot(
            uiBlocking = false,
            mode = routedTouchMode,
            scrollLayer = false,
            steamSession = SessionState.mode == SessionService.MODE_STEAM,
            steamDesktopUi = SessionState.steamUi == "desktop",
        )) == com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD
        return com.droiddeck.launcher.input.TouchGestureConfig.gamescopeRelativeMouse(wanted, pointerAttached(), touchpadRoute)
    }

    @Volatile private var desiredOverlayPlanes = -1
    private val overlayPlanes = gamescopeConvar("wayland_overlay_planes", -1) { desiredOverlayPlanes }
    private val gamescopeFrameLimit = gamescopeConvar("debug_set_fps_limit", null) {
        SessionPrefs.gamescopeFrameLimit(noSteamSession(), SessionState.fpsLimit)
    }
    @Volatile private var guestRefresh = 0
    @Volatile private var guestFrameRate = 0
    private var pacedFrameGenMode: FrameGen.Mode? = null
    private val contentCadence = ContentCadence()
    private val contentRateListener = WaylandCompositor.ContentRateListener { fps ->
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val changed = if (fps > 0) contentCadence.note(fps, PerfMode.panelRates(this, mirrorRefreshLimit()))
                          else contentCadence.reset()
            if (changed) {
                Log.i(TAG, "perf: steady content rate " + contentCadence.rate + " fps")
                applyOutputPacing()
            }
        }
    }
    private val refreshTargetListener = WaylandCompositor.RefreshTargetListener { refresh, frameRate ->
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (guestRefresh != refresh || guestFrameRate != frameRate) {
                guestRefresh = refresh
                guestFrameRate = frameRate
                applyOutputPacing()
            }
        }
    }

    private val overlayPlanesListener = WaylandCompositor.OverlayPlanesListener { planes ->
        desiredOverlayPlanes = planes
        overlayPlanes.restart()
    }

    private fun refreshGestureConfig() {
        gestureConfig = com.droiddeck.launcher.input.GesturePrefs.read(this, gestureGame)
        directHoldBehavior = gestureConfig.directHoldBehavior
        relativeMouseMode = gestureConfig.relativeMouseMode
        setRelativeMouse(relativeMouseMode)
        gestureTouchStreamGate.reset()
        if (::touchscreenGestures.isInitialized) touchscreenGestures.configure(gestureConfig)
        if (::directTouchHold.isInitialized) directTouchHold.configure(gestureConfig)
        gesturePointerReady = false
        recognizedGesture = null
    }

    private val gestureOutput = object : TouchscreenGestures.Output {
        override fun moveTo(x: Float, y: Float) {
            val rect = pointerSurfaceRect() ?: return
            if (pointerLocked) {
                if (gesturePointerReady) moveBy(x - gesturePointerX, y - gesturePointerY, true)
            } else movePointer(x, y)
            gesturePointerX = if (pointerLocked) x else x.coerceIn(rect.left, rect.right)
            gesturePointerY = if (pointerLocked) y else y.coerceIn(rect.top, rect.bottom)
            gesturePointerReady = true
            cursorVisible = false
        }
        override fun moveBy(dx: Float, dy: Float, relative: Boolean) {
            val rect = (if (pointerLocked) drawnRect() else pointerSurfaceRect()) ?: return
            if (relative || pointerLocked) {
                val scale = sceneScale(rect)
                sendSceneDelta(dx * scale, dy * scale)
            } else moveTo(gesturePointerX + dx, gesturePointerY + dy)
        }
        override fun button(code: Int, down: Boolean) {
            heldButtons.set(16, code, down)
        }
        override fun prepareRelativePan() {
            if (pointerLocked) return
            val rect = pointerSurfaceRect() ?: return
            moveTo(rect.centerX(), rect.centerY())
        }
        override fun key(code: Int, down: Boolean) {
            if (down) gestureKeysDown.add(code) else gestureKeysDown.remove(code)
            gestureKeys.key(code, down)
        }
        override fun wheel(steps: Int) { sendSceneWheel(steps) }
        override fun showKeyboard() { uiHandler.post { touchscreenGestures.cancel(); togglePcKeyboard() } }
        override fun gesture(gesture: TouchscreenGestures.Gesture) {
            recognizedGesture = gesture
            uiHandler.removeCallbacks(clearRecognizedGesture)
            uiHandler.postDelayed(clearRecognizedGesture, 1200)
        }
    }

    private val pointerListener = object : PointerGestures.Listener {
        override fun onMove(x: Float, y: Float) {
            if (pointerLocked) moveLockedPointer(x, y) else movePointer(x, y)
        }
        override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) {
            if (!pointerLocked) movePointer(x, y)
            heldButtons.set(1, button, pressed)
        }
        override fun onWheel(steps: Int) { sendSceneWheel(steps) }
        override fun onScroll(dx: Float, dy: Float) = fingerScroll(dx, dy)
        override fun onScrollEnd() = fingerScrollEnd()
        override fun onThreeFingerTap(): Boolean {
            uiHandler.post { togglePcKeyboard() }
            return true
        }
        override fun onZoom(steps: Int) {
            heldKeys.set(128, KEY_LEFTCTRL, true)
            sendSceneWheel(steps)
            heldKeys.set(128, KEY_LEFTCTRL, false)
        }
        override fun onLongPress() {
            @Suppress("DEPRECATION")
            (getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator)?.vibrate(15)
        }
    }

    private val capturedTouchpadListener: PointerGestures.Listener = object : PointerGestures.Listener by pointerListener {
        override fun onMove(x: Float, y: Float) {
            val rect = drawnRect() ?: return
            val scale = sceneScale(rect)
            capturedTouchpad.place(CAPTURED_PAD_CENTRE, CAPTURED_PAD_CENTRE)
            onRelativeMouse((x - CAPTURED_PAD_CENTRE) * scale, (y - CAPTURED_PAD_CENTRE) * scale)
        }
        override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) {
            heldButtons.set(64, button, pressed)
        }
        override fun onThreeFingerTap(): Boolean = false
    }

    private val capturedTouchpad: TouchpadGestures by lazy {
        TouchpadGestures(PointerGestures.slop(this), capturedTouchpadListener, holdDrags = false).apply {
            bounds = android.graphics.RectF(0f, 0f, CAPTURED_PAD_CENTRE * 2f, CAPTURED_PAD_CENTRE * 2f)
            place(CAPTURED_PAD_CENTRE, CAPTURED_PAD_CENTRE)
        }
    }
    private val capturedPadMatrix = android.graphics.Matrix()
    private var capturedPadTurn = 0
    private val loggedTouchpads = HashSet<Pair<Int, Int>>()

    private val scrollListener = object : ScrollTouchGestures.Listener {
        override fun onMove(x: Float, y: Float) {
            val rect = pointerSurfaceRect() ?: return
            val cx = x.coerceIn(rect.left, rect.right)
            val cy = y.coerceIn(rect.top, rect.bottom)
            WaylandCompositor.nativeSendPointer(1, InputSpace.x(cx, outputView().width), InputSpace.y(cy, outputView().height))
            cursorVisible = false
        }
        override fun onButton(button: Int, pressed: Boolean) {
            heldButtons.set(1, button, pressed)
        }
        override fun onScroll(dx: Float, dy: Float) {
            val rect = pointerSurfaceRect() ?: return
            val out = SessionState.outputSize
            scrollRestX += dx * out.first / rect.width()
            scrollRestY += dy * out.second / rect.height()
            val h = scrollRestX.toInt()
            val v = scrollRestY.toInt()
            if (h == 0 && v == 0) return
            scrollRestX -= h
            scrollRestY -= v
            WaylandCompositor.nativeSendSceneInput(WaylandCompositor.SCENE_AXIS, ScrollTouchGestures.wheelUnits(v, out.second), ScrollTouchGestures.wheelUnits(h, out.first))
        }
        override fun onLongPress() = pointerListener.onLongPress()
    }

    private val padMouseListener = object : PadMouse.Listener {
        override fun active(): Boolean = padMouseMode()
        override fun onScrollStart() {
            scrollRestX = 0f
            scrollRestY = 0f
            val rect = pointerSurfaceRect() ?: return
            val x = rect.left + rect.width() * PAD_SCROLL_POINTER_X
            WaylandCompositor.nativeSendPointer(1, InputSpace.x(x, outputView().width), InputSpace.y(rect.centerY(), outputView().height))
            cursorVisible = false
        }
        override fun onScroll(dx: Float, dy: Float) = scrollListener.onScroll(dx, dy)
        override fun onKey(evdev: Int, pressed: Boolean) = sendGuestKey(evdev, pressed)
        override fun onKeyboard() {
            uiHandler.post { togglePcKeyboard() }
        }
        override fun onNavigate() {
            cursorVisible = false
        }
        override fun scrollSpeed(): Float = (pointerSurfaceRect()?.height() ?: 0f) * PAD_SCROLL_HEIGHTS_PER_S
    }

    private fun padMouseMode(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (inputUsesLocalActions) {
            if (padMouseOn) padMouse.reset()
            padMouseOn = false
            return false
        }
        if (now - padMouseCheckedAt < PAD_MOUSE_CHECK_MS) return padMouseOn
        padMouseCheckedAt = now
        val on = !pointerLocked && EpicClient.launcherFocused(this) && !EpicClient.playing(this)
        if (padMouseOn && !on) padMouse.reset()
        if (!padMouseOn && on) padBridge?.releaseAll()
        padMouseOn = on
        return on
    }

    private fun scrollTouchMode(): Boolean =
        (routedTouchMode == SessionPrefs.TOUCH_AUTO || routedTouchMode == SessionPrefs.TOUCH_DIRECT) && padMouseMode()

    private fun fingerScroll(dx: Float, dy: Float) {
        val rect = pointerSurfaceRect() ?: return
        val out = SessionState.outputSize
        scrollRestX += dx * out.first / rect.width() * AXIS_UNITS_PER_PIXEL
        scrollRestY += dy * out.second / rect.height() * AXIS_UNITS_PER_PIXEL
        val h = scrollRestX.toInt()
        val v = scrollRestY.toInt()
        if (h == 0 && v == 0) return
        scrollRestX -= h
        scrollRestY -= v
        WaylandCompositor.nativeSendSceneInput(WaylandCompositor.SCENE_AXIS_FINGER, v, h)
    }

    private fun fingerScrollEnd() {
        scrollRestX = 0f
        scrollRestY = 0f
        WaylandCompositor.nativeSendSceneInput(WaylandCompositor.SCENE_AXIS_FINGER, 0, 0)
    }

    private fun placeTouchpadAtGuest(rect: android.graphics.RectF) {
        if (pointerLocked || !CompositorHost.isStarted || outputView().width <= 0 || outputView().height <= 0) return
        if (!WaylandCompositor.nativeCursorInputPos(cursorPosBuf)) return
        val x = cursorPosBuf[0] / InputSpace.WIDTH.toFloat() * outputView().width
        val y = cursorPosBuf[1] / InputSpace.HEIGHT.toFloat() * outputView().height
        touchpad.place(x.coerceIn(rect.left, rect.right), y.coerceIn(rect.top, rect.bottom))
    }

    private fun moveLockedPointer(x: Float, y: Float) {
        val rect = drawnRect() ?: return
        val scale = sceneScale(rect)
        sendSceneDelta((x - rect.centerX()) * scale, (y - rect.centerY()) * scale)
        touchpad.place(rect.centerX(), rect.centerY())
        cursorVisible = false
    }

    private fun movePointer(x: Float, y: Float, fromMouse: Boolean = false) {
        val rect = pointerSurfaceRect() ?: return
        val cx = x.coerceIn(rect.left, rect.right)
        val cy = y.coerceIn(rect.top, rect.bottom)
        WaylandCompositor.nativeSendPointer(1, InputSpace.x(cx, outputView().width), InputSpace.y(cy, outputView().height))
        showCursor(cx, cy, fromMouse)
    }

    private fun moveInputPointer(dx: Float, dy: Float) {
        if (pointerLocked) {
            sendSceneDelta(dx, dy)
            cursorVisible = false
            return
        }
        val rect = if (glassesOutputActive) pointerSurfaceRect() else drawnRect()
        val pointerRect = rect ?: return
        val position = cursorPos
        val x = if (position.x >= 0f) position.x.coerceIn(pointerRect.left, pointerRect.right) else pointerRect.centerX()
        val y = if (position.y >= 0f) position.y.coerceIn(pointerRect.top, pointerRect.bottom) else pointerRect.centerY()
        val out = SessionState.outputSize
        val nextX = (x + dx * pointerRect.width() / out.first)
            .coerceIn(pointerRect.left, pointerRect.right)
        val nextY = (y + dy * pointerRect.height() / out.second)
            .coerceIn(pointerRect.top, pointerRect.bottom)
        movePointer(nextX, nextY)
        // Make frame-callback updates visible to drawing before this frame's traversal.
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    private fun onPadInput() {
        if (inputUsesPointer && !pointerLocked) return
        lastPadInputMs = android.os.SystemClock.uptimeMillis()
        uiHandler.removeCallbacks(cursorHide)
        uiHandler.removeCallbacks(cursorResync)
        mouseOwnsCursor = false
        cursorVisible = false
    }

    private fun moveCapturedMouse(dx: Float, dy: Float) {
        val rect = drawnRect() ?: return
        val scale = sceneScale(rect)
        WaylandCompositor.sendPointerDelta(dx, dy)
        showCursor(
            (cursorPos.x + dx / scale).coerceIn(rect.left, rect.right),
            (cursorPos.y + dy / scale).coerceIn(rect.top, rect.bottom),
            fromMouse = true,
        )
    }

    private fun showCursor(x: Float, y: Float, fromMouse: Boolean = false) {
        cursorPos = androidx.compose.ui.geometry.Offset(x, y)
        syncClientCursor()
        mouseOwnsCursor = fromMouse
        uiHandler.removeCallbacks(cursorResync)
        cursorResyncIdle = 0
        if (clientHidesCursor) {
            cursorVisible = false
            if (fromMouse) uiHandler.postDelayed(cursorResync, CURSOR_RESYNC_ACTIVE_MS)
            return
        }
        if (!inputUsesPointer && !fromMouse && directTouchCursorHidden()) { cursorVisible = false; return }
        if (!inputUsesPointer && android.os.SystemClock.uptimeMillis() - lastPadInputMs < CURSOR_PAD_HOLD_MS) return
        cursorVisible = true
        uiHandler.postDelayed(cursorResync, if (fromMouse || !touchDrivesPointer()) CURSOR_RESYNC_ACTIVE_MS else CURSOR_RESYNC_IDLE_MS)
        uiHandler.removeCallbacks(cursorHide)
        if (!fromMouse && SessionState.mode == SessionService.MODE_STEAM && SessionState.steamUi != "desktop") uiHandler.postDelayed(cursorHide, 2500)
    }

    private fun touchDrivesPointer(): Boolean =
        routedTouchMode == SessionPrefs.TOUCH_DIRECT ||
            (routedTouchMode == SessionPrefs.TOUCH_AUTO && !usingTouchpad())

    private fun directTouchCursorHidden(): Boolean = !directCursorOn && touchDrivesPointer()

    private fun syncClientCursor(): Boolean {
        if (!CompositorHost.isStarted) return false
        if (WaylandCompositor.nativeCursorSerial() == cursorSerial) return false
        val n = WaylandCompositor.nativeCursorSnapshot(cursorBuf)
        if (n < 6) return false
        val serial = cursorBuf[0]
        if (serial == 0 || serial == cursorSerial) return false
        cursorSerial = serial
        clientHidesCursor = cursorBuf[1] != 0
        if (clientHidesCursor) return true
        val w = cursorBuf[2]
        val h = cursorBuf[3]
        if (w <= 0 || h <= 0 || n < 6 + w * h) return false
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(cursorBuf, 6, w, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            Log.w(TAG, "cursor bitmap failed", e)
            return false
        }
        cursorImage = bitmap.asImageBitmap()
        cursorHotX = cursorBuf[4]
        cursorHotY = cursorBuf[5]
        val width = surfaceView.width.takeIf { it > 0 }
        val height = surfaceView.height.takeIf { it > 0 }
        val out = SessionState.outputSize
        if (width != null && height != null)
            cursorImageScale = minOf(width / out.first.toFloat(), height / out.second.toFloat())
        return true
    }

    private var dockedToDisplay = false
    private var automaticPanel: Boolean
        get() = SessionState.secondScreenAutomatic
        set(value) { SessionState.secondScreenAutomatic = value }

    private val shownOnDisplayId: Int get() =
        if (Build.VERSION.SDK_INT >= 30) display?.displayId ?: windowManager.defaultDisplay.displayId
        else windowManager.defaultDisplay.displayId

    private fun refreshSecondScreenDisplays() {
        if (!::displayManager.isInitialized) return
        val primaryId = shownOnDisplayId
        val candidates = SecondScreenDisplays.available(displayManager, primaryId)
            .filter { glassesScreen == null || it.id != glasses.displayId }
        val oldIds = secondScreenDisplays.map { it.id }.toSet()
        val oldSelectedDisplay = selectedSecondScreenDisplay
        secondScreenDisplays = candidates
        selectedSecondScreenDisplay = SecondScreenDisplays.replugged(oldSelectedDisplay, selectedDisplayLabel, candidates, gameOnBottom)
        if (selectedSecondScreenDisplay != oldSelectedDisplay) SessionState.secondScreenDisplay = selectedSecondScreenDisplay
        reconcileDock(primaryId)
        val newIds = candidates.map { it.id }.toSet()
        if (secondScreenMode != SecondScreenMode.NONE && oldIds.isNotEmpty() && selectedSecondScreenDisplay !in newIds) {
            bottomSwapAvailable = bottomGame != null
            closeSecondScreen(reset = true)
            SessionState.secondScreenAutoOpened = false
            return
        }
        selectedSecondScreenDisplay = SecondScreenDisplays.selection(selectedSecondScreenDisplay, candidates.map { it.id }, gameOnBottom) {
            SessionState.secondScreenDisplay = it
        }
        candidates.firstOrNull { it.id == selectedSecondScreenDisplay }?.let { selectedDisplayLabel = it.label }
        if (selectedSecondScreenDisplay != oldSelectedDisplay) {
            updateBottomGame()
        }
        bottomSwapAvailable = bottomGame != null || swapDisplay() != null
        if (secondScreenMode != SecondScreenMode.NONE && candidates.isEmpty()) {
            closeSecondScreen(reset = true)
            SessionState.secondScreenAutoOpened = false
        } else if (started && secondScreenMode != SecondScreenMode.NONE && secondScreenPresentation == null) showSecondScreen(secondScreenMode)
        else if (started && !ended && ::loading.isInitialized && !loading.visible) openDualScreenControls()
        updateKeyboardRoute()
    }

    private fun reconcileDock(primaryId: Int) {
        val nowDocked = com.droiddeck.launcher.input.DualScreen.dockedToDisplay(displayManager, primaryId)
        val automaticOnBuiltIn = automaticPanel && secondScreenMode != SecondScreenMode.NONE &&
            displayManager.getDisplay(selectedSecondScreenDisplay)?.let(com.droiddeck.launcher.input.DualScreen::builtIn) == true
        if (com.droiddeck.launcher.input.DualScreen.leavesBottomOnDock(dockedToDisplay, nowDocked, SessionPrefs.dualScreenSessionMode(this), automaticOnBuiltIn)) {
            closeSecondScreen(reset = true)
            SessionState.secondScreenAutoOpened = false
        }
        dockedToDisplay = nowDocked
    }

    private fun openDualScreenControls() {
        if (SessionState.secondScreenAutoOpened || secondScreenMode != SecondScreenMode.NONE || pipUi) return
        if (gameOnBottom && selectedSecondScreenDisplay >= 0 && secondScreenDisplays.none { it.id == selectedSecondScreenDisplay }) return
        if (!SessionPrefs.dualScreenSessionControls(this)) return
        val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return
        if (secondScreenDisplays.none { it.id == target.displayId }) return
        val gameDisplay = bottomGame?.display?.displayId
            ?: if (SessionState.gameOnBottom) bottomGameDisplay()?.displayId else null
        SessionState.secondScreenAutoOpened = true
        if (gameDisplay != null && gameDisplay != target.displayId && secondScreenDisplays.any { it.id == gameDisplay }) {
            panelMode(openingSurface())
        } else {
            val selectionChanged = selectedSecondScreenDisplay != target.displayId
            selectedSecondScreenDisplay = target.displayId
            SessionState.secondScreenDisplay = target.displayId
            if (selectionChanged) updateBottomGame()
            selectSecondScreenMode(openingPanel())
        }
        automaticPanel = secondScreenMode != SecondScreenMode.NONE
        dualControlsProvisional = ::loading.isInitialized && loading.visible
    }

    private val desktopSession get() = activeSessionMode() == SessionService.MODE_DESKTOP

    private fun leaveDeckPanel() {
        if (secondScreenMode == SecondScreenMode.DECK_CONTROLS && !SessionState.deckPad) selectSecondScreenMode(secondScreenMode)
    }

    private fun openingPanel(): SecondScreenMode {
        val global = SessionPrefs.secondScreenPanel(this, desktopSession)
        val saved = bottomGameKey()?.let { SessionPrefs.gameSecondScreenPanel(this, it, global) }
        // A game's own panel counts as applied, so the next game without one returns to the global choice.
        if (saved != null) gamePanelApplied = true
        return SecondScreenMode.opening(saved ?: global, SessionState.deckPad,
            true, com.droiddeck.launcher.session.BottomDesktop.available(), SessionState.mode == SessionService.MODE_STEAM)
    }

    private fun openingSurface() = openingPanel().takeIf { it != SecondScreenMode.MENU } ?: SecondScreenMode.KEYBOARD_TRACKPAD

    private fun menuShownOnBottom() = drawerDocked && (drawerOpen || drawerPinned)

    private fun pinDockedMenu(preservePage: Boolean = false) {
        if (!dockDrawer()) return
        if (!preservePage && !menuShownOnBottom()) {
            drawerPage = com.droiddeck.launcher.ui.defaultDrawerPage(achievementsInFront != null)
        }
        drawerLayerOpen = false
        if (!openDockedMenu()) return
        drawerDocked = true
        drawerOpenState = false
        drawerPinned = true
        updateKeyboardRoute()
    }

    private fun showMenuMode() {
        dualControlsProvisional = false
        selectSecondScreenMode(secondScreenMode.takeIf { it != SecondScreenMode.NONE } ?: SecondScreenMode.KEYBOARD_TRACKPAD)
        if (secondScreenMode != SecondScreenMode.NONE) pinDockedMenu()
    }

    private fun pickMenuMode() {
        typingReturnMode = null
        automaticPanel = false
        SessionPrefs.setSecondScreenPanel(this, desktopSession, SecondScreenMode.MENU.id)
        bottomGameKey()?.let { SessionPrefs.setGameSecondScreenPanel(this, it, SecondScreenMode.MENU.id) }
        gamePanelApplied = bottomGameKey() != null
        drawerOpen = true
    }

    /** What bottom-screen memory is kept under: the game id in direct-run mode when there is one, else the focused game. */
    private fun bottomGameKey(): String? =
        if (SessionState.mode == SessionService.MODE_RUN) SessionState.gameId?.takeIf { it.isNotBlank() }?.let { "game:$it" } ?: gestureGame
        else gestureGame

    private fun inputGameKey(): String? = bottomGameKey()?.let(::boundedInputGameKey)

    /**
     * Opens the effective controls. Button changes for a game are stored as overrides on top of them; an on-screen part is
     * copied for the game only when the editor saves an actual change.
     */
    private fun openInputEditor(role: InputRole) {
        val desktop = activeSessionMode() == SessionService.MODE_DESKTOP
        val game = inputGameKey()?.takeUnless { SessionState.inputForAllGames }
        val name = inputGameName()
        val opened = runCatching {
            val library = com.droiddeck.launcher.input.InputLibraries.read(this)
            val part = library.activePart(desktop, role, game)
            val layout = part.layout?.let { id -> library.layouts.first { it.id == id } }
            if (role != InputRole.PHYSICAL && layout?.editable != true) null
            else com.droiddeck.launcher.ui.InputEditorTarget(
                role, library.activeId(desktop, game), part.bindings, part.layout,
                scope = if (game != null) name else getString(R.string.flow_shared_defaults_of,
                    com.droiddeck.launcher.ui.profileLabel(this, library.profile(library.activeId(desktop, null)))),
                gameEdit = game?.let { com.droiddeck.launcher.ui.GameInputEdit(desktop, it, name, role) },
                wasInherited = game != null && library.games[game]?.parts?.containsKey(role) != true,
            )
        }.onFailure { Toast.makeText(this, it.message ?: getString(R.string.input_save_failed), Toast.LENGTH_LONG).show() }.getOrNull()
        leaveImmersiveForDialog(); releasePads(); drawerOpen = false
        inputEditor = opened
        inputSettingsOpen = true
    }

    private fun closeInputEditor() {
        val target = inputEditor
        inputSettingsOpen = false
        inputEditor = null
        val edit = target?.takeIf { it.wasInherited }?.gameEdit
        if (edit != null) runCatching {
            val library = com.droiddeck.launcher.input.InputLibraries.read(this)
            if (library.games[edit.game]?.parts?.containsKey(edit.role) == true &&
                library.gameChanges(edit.desktop, edit.game, edit.role) == 0)
                com.droiddeck.launcher.input.InputLibraries.update(this) { it.resetGame(edit.game, edit.role) }
        }
        releasePads()
        refreshInputProfile()
        secondScreenPresentation?.refreshControls()
        reopenAuraSessionMenu()
    }

    private fun inputGameName(): String = when (SessionState.mode) {
        SessionService.MODE_RUN -> com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program)
        SessionService.MODE_STEAM -> frameGenActiveGameName
        else -> null
    }?.takeIf { it.isNotBlank() }?.take(80) ?: getString(R.string.session_title_game)

    private fun settleDualScreenControls() {
        if (!dualControlsProvisional || pipUi || !started || (::loading.isInitialized && loading.visible)) return
        dualControlsProvisional = false
        if (secondScreenMode == SecondScreenMode.NONE) return
        val wanted = openingPanel()
        if (wanted == SecondScreenMode.MENU) {
            if (!menuShownOnBottom()) selectSecondScreenMode(wanted) else secondScreenPresentation?.retryTerminal()
        } else if (wanted != secondScreenMode) selectSecondScreenMode(wanted) else secondScreenPresentation?.retryTerminal()
    }

    private fun chooseDualScreenSessionMode(mode: String) {
        if (mode !in com.droiddeck.launcher.input.DualScreen.modes || mode == dualScreenSessionMode) return
        SessionPrefs.setDualScreenSessionMode(this, mode)
        dualScreenSessionMode = mode
        SessionState.secondScreenAutoOpened = false
        val menuOnBottom = drawerDocked
        val menuOnTop = drawerOpenState && !drawerDocked
        if (mode == com.droiddeck.launcher.input.DualScreen.MODE_SWAPPED) {
            putGameOnBottom(true)
        } else if (gameOnBottom && mode != com.droiddeck.launcher.input.DualScreen.MODE_OFF) {
            putGameOnBottom(false)
        }
        if (mode == com.droiddeck.launcher.input.DualScreen.MODE_OFF) {
            if (gameOnBottom) putGameOnBottom(false)
            if (secondScreenMode != SecondScreenMode.NONE || menuOnBottom) closeSecondScreen(reset = true)
            if (menuOnBottom) openDrawer(drawerPage)
        } else if (menuOnTop) {
            // The menu moves to the second screen as the menu itself, not as one of the control panels.
            SessionState.secondScreenAutoOpened = true
            refreshSecondScreenDisplays()
            pinDockedMenu(preservePage = true)
            return
        }
        refreshSecondScreenDisplays()
    }

    private fun selectSecondScreenDisplay(displayId: Int) {
        if (secondScreenDisplays.none { it.id == displayId }) return
        selectedSecondScreenDisplay = displayId
        SessionState.secondScreenDisplay = displayId
        updateBottomGame()
        if (secondScreenMode != SecondScreenMode.NONE) showSecondScreen(secondScreenMode)
    }

    private fun closeBottomPanel() {
        if (dockDrawer()) drawerOpen = true else selectSecondScreenMode(SecondScreenMode.NONE)
    }

    private fun selectSecondScreenMode(mode: SecondScreenMode) {
        dualControlsProvisional = false
        if (mode == SecondScreenMode.NONE) {
            closeSecondScreen(reset = true)
            return
        }
        if (mode == SecondScreenMode.MENU) {
            showMenuMode()
            return
        }
        if (secondScreenDisplays.isEmpty()) {
            panelMode(SecondScreenMode.NONE)
            return
        }
        if (selectedSecondScreenDisplay !in secondScreenDisplays.map { it.id }) {
            if (gameOnBottom && selectedSecondScreenDisplay >= 0) {
                panelMode(mode)
                return
            }
            selectedSecondScreenDisplay = secondScreenDisplays.first().id
        }
        showSecondScreen(mode)
    }

    private fun showSecondScreen(requested: SecondScreenMode) {
        if (pipUi || !started) return
        val mode = when {
            requested == SecondScreenMode.MENU ->
                secondScreenMode.takeIf { it != SecondScreenMode.NONE && it != SecondScreenMode.MENU } ?: SecondScreenMode.KEYBOARD_TRACKPAD
            requested == SecondScreenMode.DECK_CONTROLS && !SessionState.deckPad -> openingSurface()
            else -> requested
        }
        val target = displayManager.getDisplay(selectedSecondScreenDisplay)
        if (target == null || !target.isValid || (target.flags and Display.FLAG_PRESENTATION) == 0) {
            closeSecondScreen(reset = false)
            return
        }
        if (com.droiddeck.launcher.input.DualScreen.taken(target.displayId) || bottomGame?.display?.displayId == target.displayId) {
            if (secondScreenPresentation != null) closeSecondScreen(reset = false)
            panelMode(mode)
            return
        }
        var presentation = secondScreenPresentation
        if (presentation?.display?.displayId != target.displayId) {
            if (target.displayId in inputWindowDisplays) {
                panelMode(mode)
                return
            }
            dropDockedDrawer()
            presentation?.closeControls()
            presentation = secondScreenPresentation(target)
            secondScreenPresentation = presentation
        }
        try {
            if (!presentation.isShowing) presentation.show()
            presentation.showMode(mode)
            panelMode(mode)
            SessionState.secondScreenDisplay = selectedSecondScreenDisplay
            updateKeyboardRoute()
            com.droiddeck.launcher.session.KeepTopActivity.rearm()
            updateKeepTop()
        } catch (e: Exception) {
            Log.w(TAG, "could not show second-screen controls on ${target.name}", e)
            closeSecondScreen(reset = true)
        }
    }

    private fun pickSecondScreenMode(mode: SecondScreenMode) {
        typingReturnMode = null
        automaticPanel = false
        SessionState.bottomMenu = false
        if (mode != SecondScreenMode.NONE) {
            SessionPrefs.setSecondScreenPanel(this, desktopSession, mode.id)
            bottomGameKey()?.let { SessionPrefs.setGameSecondScreenPanel(this, it, mode.id) }
            gamePanelApplied = bottomGameKey() != null
        }
        selectSecondScreenMode(mode)
    }

    private var gamePanelApplied = false
    private var gamePanelPending = false

    private fun restoreGamePanel(game: String?) {
        if (secondScreenMode == SecondScreenMode.NONE || pipUi) return
        // The bottom menu or field keyboard is in the way; the panel is restored once it closes.
        if (typingReturnMode != null || menuShownOnBottom()) {
            gamePanelPending = true
            return
        }
        gamePanelPending = false
        val remembered = game?.let { bottomGameKey() }?.let {
            val saved = SessionPrefs.gameSecondScreenPanel(this, it, SessionPrefs.secondScreenPanel(this, desktopSession))
            val companion = game.toLongOrNull()?.let { app -> com.droiddeck.launcher.companion.CompanionStore.enabledId(this, app) } != null
            // A game with a companion package opens it, unless the player picked another panel for that game.
            if (companion && (!SessionPrefs.hasGameSecondScreenPanel(this, it) || saved == SecondScreenMode.MENU.id)) SecondScreenMode.COMPANION.id
            else saved
        }
        val wanted = when {
            remembered != null -> SecondScreenMode.opening(remembered, SessionState.deckPad, true,
                com.droiddeck.launcher.session.BottomDesktop.available(), SessionState.mode == SessionService.MODE_STEAM)
            gamePanelApplied -> openingPanel()
            else -> return
        }
        gamePanelApplied = remembered != null
        if (wanted != SecondScreenMode.MENU && wanted != secondScreenMode) selectSecondScreenMode(wanted)
    }

    private fun bottomScreenPicker(mode: SecondScreenMode) = com.droiddeck.launcher.ui.ScreenPicker(
        com.droiddeck.launcher.ui.secondScreenModes(false, SessionState.deckPad, true,
            com.droiddeck.launcher.session.BottomDesktop.available()),
        mode, ::pickSecondScreenMode, onMenu = ::pickMenuMode,
    )

    private fun secondScreenPresentation(target: Display) = SecondScreenPresentation(
        this, target,
        onSteamMenu = ::tapSteamButton,
        onQam = ::tapQam,
        onClose = ::closeBottomPanel,
        pad = padBridge,
        onKeyboardClosed = ::bottomKeyboardClosed,
        onMenu = { drawerOpen = true },
        picker = ::bottomScreenPicker,
        panel = ::bottomPanel,
        onTouched = {
            otherDisplayTouchedAt = SystemClock.uptimeMillis()
            pageTouched()
        },
        onMenuTouched = {
            menuTouchedElsewhere = true
            if (drawerPinned) {
                drawerPinned = false
                drawerOpenState = true
                updateKeyboardRoute()
            }
        },
        menu = {
            DroidDeckTheme {
                val effectsEditorTarget =
                    if (drawerOpen || drawerPinned) screenEffectsTarget else null
                val effectsEditorProfileId = screenEffectsEditorProfileId(effectsEditorTarget)
                androidx.compose.runtime.LaunchedEffect(effectsEditorTarget, effectsEditorProfileId) {
                    when (effectsEditorTarget) {
                        SCREEN_EFFECTS_TARGET_AUTO -> syncActiveScreenEffectsProfile()
                        null -> Unit
                        else -> syncScreenEffectsTarget(effectsEditorTarget)
                    }
                }
                SessionMenu(
                    docked = true,
                    effectsEditorProfileId = effectsEditorProfileId,
                    effectsEditorTarget = effectsEditorTarget,
                )
            }
        },
        onSwap = if (bottomSwapAvailable) ({ putGameOnBottom(true) }) else null,
        onDeckPanel = ::selectDeckPanel,
    )

    private fun bottomPanel(mode: SecondScreenMode): (@androidx.compose.runtime.Composable () -> Unit)? =
        if (!mode.sessionPanel) null else ({ DroidDeckTheme { com.droiddeck.launcher.ui.BottomSessionPanel(mode, bottomActions()) } })

    private fun bottomActions() = BottomPageActions(
        takeScreenshot = ::captureScreenshot,
        fps = { if (::hud.isInitialized) hud.liveFps else null },
        runningGame = { gestureGame },
        gameKey = ::bottomGameKey,
        copyRegion = ::copyGameRegion,
        sourceAspect = { gameSource()?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height } ?: (16f / 9f) },
        holdComposed = ::holdComposedOutput,
        maskRegion = ::maskGameRegion,
    )

    private fun captureScreenshot(onDone: (Boolean) -> Unit) = copyGameFrame { bitmap ->
        if (bitmap == null) {
            onDone(false)
            return@copyGameFrame
        }
        Thread {
            val saved = com.droiddeck.launcher.session.BottomScreenshots.save(applicationContext, bitmap)
            bitmap.recycle()
            runOnUiThread { onDone(saved) }
        }.start()
    }

    private val gameFrame: ((android.graphics.Bitmap?) -> Unit) -> Unit = { copyGameFrame(it) }

    /** The game's own surface, without anything DroidDeck draws over it; the caller recycles the bitmap. */
    private fun copyGameFrame(onFrame: (android.graphics.Bitmap?) -> Unit) {
        val source = if (glassesOutputActive) glassesScreen?.surfaceView else if (bottomOutputActive) bottomGame?.surfaceView
            else if (::surfaceView.isInitialized) surfaceView else null
        val width = source?.width ?: 0
        val height = source?.height ?: 0
        if (source == null || width <= 0 || height <= 0 || source.holder.surface?.isValid != true) {
            onFrame(null)
            return
        }
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            onFrame(null)
            return
        }
        withComposedPicture { done ->
            try {
                android.view.PixelCopy.request(source, bitmap, { result ->
                    done()
                    if (result != android.view.PixelCopy.SUCCESS) {
                        bitmap.recycle()
                        onFrame(null)
                    } else onFrame(bitmap)
                }, uiHandler)
            } catch (_: IllegalArgumentException) {
                done()
                bitmap.recycle()
                onFrame(null)
            }
        }
    }

    private fun gameSource(): android.view.SurfaceView? = if (glassesOutputActive) glassesScreen?.surfaceView
        else if (bottomOutputActive) bottomGame?.surfaceView else if (::surfaceView.isInitialized) surfaceView else null

    private fun copyGameRegion(region: android.graphics.RectF?, outWidth: Int, outHeight: Int, onFrame: (android.graphics.Bitmap?) -> Unit) {
        val source = gameSource()
        val width = source?.width ?: 0
        val height = source?.height ?: 0
        if (source == null || width <= 0 || height <= 0 || outWidth <= 0 || outHeight <= 0 || source.holder.surface?.isValid != true) {
            onFrame(null)
            return
        }
        val r = region ?: android.graphics.RectF(0f, 0f, 1f, 1f)
        val src = android.graphics.Rect((r.left * width).toInt(), (r.top * height).toInt(), (r.right * width).toInt(), (r.bottom * height).toInt())
        if (src.width() <= 0 || src.height() <= 0) {
            onFrame(null)
            return
        }
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(outWidth, outHeight, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            onFrame(null)
            return
        }
        withPictureFrame { done ->
            try {
                android.view.PixelCopy.request(source, src, bitmap, { result ->
                    done()
                    if (result == android.view.PixelCopy.SUCCESS) onFrame(bitmap) else {
                        bitmap.recycle()
                        onFrame(null)
                    }
                }, uiHandler)
            } catch (_: IllegalArgumentException) {
                done()
                bitmap.recycle()
                onFrame(null)
            }
        }
    }

    private var pictureHolds = 0

    /** The hold reaches the process-wide compositor, so none may outlive this window. */
    private fun releasePictureHolds() {
        repeat(pictureHolds) { holdComposedOutput(false) }
        pictureHolds = 0
    }

    /** PixelCopy cannot see frames shown on the game's own display layer, so they are composed for the copy. */
    private fun withComposedPicture(copy: (done: () -> Unit) -> Unit) {
        val settled = composedHolds > 0
        holdComposedOutput(true)
        pictureHolds++
        uiHandler.postDelayed({
            withPictureFrame { done ->
                var released = false
                copy {
                    done()
                    if (!released && pictureHolds > 0) {
                        pictureHolds--
                        holdComposedOutput(false)
                    }
                    released = true
                }
            }
        }, if (settled) 0L else FREEZE_COMPOSE_MS)
    }

    /** PixelCopy reads the last queued buffer, which black frame insertion makes black every other refresh. */
    private fun withPictureFrame(copy: (done: () -> Unit) -> Unit) {
        if (!CompositorHost.holdPicture()) return copy {}
        uiHandler.postDelayed({
            var released = false
            copy {
                if (!released) CompositorHost.releasePicture()
                released = true
            }
        }, BFI_PICTURE_SETTLE_MS)
    }

    private fun tapSteamButton() {
        if (SessionState.mode == SessionService.MODE_STEAM) padBridge?.triggerSteamMenu()
    }

    fun inputEditorDisplay(role: InputRole): Display? {
        val main = window.decorView.display
        if (role == InputRole.PRIMARY) return bottomGame?.display ?: main
        if (bottomGame != null) return main
        return com.droiddeck.launcher.input.SecondScreenDisplays.editorCandidates(selectedSecondScreenDisplay,
            secondScreenDisplays.map { it.id }, com.droiddeck.launcher.input.DualScreen::taken).firstNotNullOfOrNull(displayManager::getDisplay)
    }

    /** Where the primary on-screen controls sit on screen, or null when they are docked or on another display. */
    fun inputEditorFrame(): android.graphics.Rect? {
        if (bottomGame != null || unfoldedPanel != null) return null
        // The controls fill this container's padded area, which stays laid out while settings hide them.
        val container = onScreenControls?.parent as? View ?: return null
        val at = IntArray(2).also(container::getLocationOnScreen)
        return android.graphics.Rect(at[0] + container.paddingLeft, at[1] + container.paddingTop,
            at[0] + container.width - container.paddingRight, at[1] + container.height - container.paddingBottom)
            .takeIf { it.width() > 0 && it.height() > 0 }
    }

    /** Calls [onChange] whenever [inputEditorFrame] may have moved or resized; the returned function stops it. */
    fun watchInputEditorFrame(onChange: () -> Unit): () -> Unit {
        val container = onScreenControls?.parent as? View ?: return {}
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> onChange() }
        container.addOnLayoutChangeListener(listener)
        return { container.removeOnLayoutChangeListener(listener) }
    }

    fun inputWindowShown(displayId: Int) { inputWindowDisplays += displayId }

    fun inputWindowClosed(displayId: Int) {
        inputWindowDisplays -= displayId
        if (started && displayId !in inputWindowDisplays && secondScreenMode != SecondScreenMode.NONE && secondScreenPresentation == null) showSecondScreen(secondScreenMode)
    }

    private fun stickDeadZone(): Int =
        inputGameKey()?.let { com.droiddeck.launcher.input.InputLibraries.read(this).games[it]?.deadZone } ?: ControllerPrefs.deadZone(this)

    private fun refreshInputProfile() {
        val library = com.droiddeck.launcher.input.InputLibraries.read(this)
        val desktop = activeSessionMode() == SessionService.MODE_DESKTOP
        val game = inputGameKey()
        SessionState.inputGame = game
        gameDeadZone = game?.let { library.games[it]?.deadZone }
        padBridge?.setStickDeadZone(gameDeadZone ?: ControllerPrefs.deadZone(this))
        inputProfile = library.compileActive(desktop, secondScreenMode.panel(this), game)
        stockInputProfile = library.compileStock(desktop, secondScreenMode.panel(this), game)
        primaryInputLayout = library.activeLayout(desktop, InputRole.PRIMARY, game)
        adaptiveSticks = primaryInputLayout?.adaptiveSticks
        quickButtons = primaryInputLayout?.takeIf { it.editable }?.let { l -> l.quickButtons.associateWith { it !in l.style.hidden } }.orEmpty()
        secondaryInputLayout = library.panelLayout(desktop, secondScreenMode.panel(this), game)
        deckPanelLayouts = com.droiddeck.launcher.input.DeckPanel.entries.associateWith { library.panelLayout(desktop, it.bindings, game) }
        inputUsesLocalActions = InputControl.padControls.any { inputProfile.action(InputRole.PHYSICAL, it) !is InputAction.Native }
        inputUsesPointer = inputProfile.bindings.values.any { bindings ->
            bindings.values.any { it is InputAction.Pointer || it is InputAction.MouseButton || it is InputAction.Scroll }
        } || inputProfile.elements.values.any { bindings ->
            bindings.values.any { it is InputAction.Pointer || it is InputAction.MouseButton || it is InputAction.Scroll }
        } || inputProfile.clicks.values.any { bindings -> bindings.values.any { it is InputAction.MouseButton } }
            || inputProfile.keys.any { it.action is InputAction.MouseButton }
        physicalInputBindings?.configure(inputProfile.keys)
        padBridge?.setInputProfile(inputProfile)
        refreshAirTriggers()
        DeckControls.refresh()
        onScreenControls?.updateLayout(primaryInputLayout)
        bottomInputControls?.updateLayout(primaryInputLayout)
        unfoldedPanel?.updateLayout(primaryInputLayout)
        if (unfoldedPanel != null) applyUnfoldedControls()
        showUnfoldedDeckPanel()
        updateOnScreenPad()
        secondScreenPresentation?.refreshControls()
    }

    private fun refreshAirTriggers() {
        val input = airTriggerInput ?: return
        val layout = primaryInputLayout
        val layoutId = layout?.id.orEmpty()
        val enabled = AirTriggerPrefs.enabled(this)
        val chosen = AirTrigger.entries.associateWith {
            AirTriggerSetup(AirTriggerButtons.resolve(layout, it, AirTriggerPrefs.button(this, layoutId, it)),
                AirTriggerPrefs.action(this, layoutId, it), AirTriggerPrefs.rate(this, layoutId, it))
        }
        val active = enabled && resumed && !ended && !SessionState.suspended
        input.configure(if (active) chosen else emptyMap())
        if (active != airTriggersOpen) {
            airTriggersOpen = active
            if (active) RedMagicAirTriggers.open(this) else RedMagicAirTriggers.restore(this)
        }
        airTriggerMenu = com.droiddeck.launcher.ui.AirTriggerMenu(enabled, chosen.mapValues { it.value.element.id },
            AirTriggerButtons.options(layout).map { it.id to it.name }, AirTriggerPrefs.vibration(this), AirTriggerPrefs.screenLight(this),
            AirTriggerPrefs.led(this), chosen.mapValues { it.value.action }, chosen.mapValues { it.value.rate })
    }

    private fun airTriggerTouched(trigger: AirTrigger, down: Boolean) {
        RedMagicAirTriggers.light(if (down) trigger.pressLight else trigger.releaseLight)
        if (down && AirTriggerPrefs.vibration(this)) com.droiddeck.launcher.ui.ControllerHaptics.click(this)
        airTriggerGlow?.show(trigger, down && AirTriggerPrefs.screenLight(this))
    }

    private fun tapQam() {
        if (SessionState.mode == SessionService.MODE_STEAM) padBridge?.triggerQam()
    }

    private fun selectDeckPanel(panel: com.droiddeck.launcher.input.DeckPanel) {
        if (SessionPrefs.deckPanel(this) == panel) return
        releasePads()
        SessionPrefs.setDeckPanel(this, panel)
        refreshInputProfile()
    }

    private fun chooseUnfoldedControls(on: Boolean) {
        SessionPrefs.setUnfoldedControls(this, on)
        unfoldedControls = on
        applyUnfoldedControls()
    }

    private fun chooseUnfoldedControlsWithController(on: Boolean) {
        SessionPrefs.setUnfoldedControlsWithController(this, on)
        unfoldedControlsWithController = on
        applyUnfoldedControls()
    }

    private fun refreshControls() {
        padConnected = controllerConnected()
        applyUnfoldedControls()
        updateOnScreenControls()
    }

    private fun controlsBelowWanted(): Boolean {
        if (!::sessionRoot.isInitialized || glassesScreen != null || bottomGame != null || cardboard.enabled) return false
        return SessionPrefs.controlsBelowWanted(this, SessionState.mode, rootContentWidth(), rootContentHeight(),
            pipUi || isInPictureInPictureMode)
    }

    private fun applyUnfoldedControls() {
        if (!::sessionRoot.isInitialized) return
        val width = rootContentWidth()
        val height = rootContentHeight()
        val wanted = controlsBelowWanted()
        val outputAspect = when {
            !wanted || SessionState.followScreen -> 0f
            steamMatchesPanel() -> SessionDisplay.STEAM_CONTROLS_ASPECT
            else -> resolvedOutput().size.let { it.first.toFloat() / it.second.coerceAtLeast(1) }
        }
        val gameHeight = if (wanted) com.droiddeck.launcher.session.SessionDisplay.unfoldedGameHeight(width, height, aspect = outputAspect)
            else FrameLayout.LayoutParams.MATCH_PARENT
        val params = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (params.height != gameHeight) {
            surfaceView.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, gameHeight, Gravity.TOP)
            Log.i(TAG, if (wanted) "unfolded controls: game ${width}x$gameHeight, controls ${width}x${height - gameHeight}"
                else "unfolded controls: game full screen")
        }
        val portrait = !com.droiddeck.launcher.session.SessionDisplay.foldable(this)
        val kit = com.droiddeck.launcher.input.PadKit.forOverlay(this, primaryInputLayout)
        val dock = if (SessionState.deckPad && kit?.steam != false)
            com.droiddeck.launcher.input.OnScreenLayout.Dock.deck(portrait, deckPanelLayouts[com.droiddeck.launcher.input.DeckPanel.GAMEPAD])
            else com.droiddeck.launcher.input.OnScreenLayout.Dock(portrait, false)
        var panel = unfoldedPanel
        if (panel != null && (!wanted || panel.dock != dock)) {
            sessionRoot.removeView(unfoldedColumn)
            unfoldedColumn = null
            unfoldedKeys = null
            unfoldedDeckSurface = null
            unfoldedDeckPanel = null
            unfoldedPanel = null
            panel = null
            if (!wanted) updateOnScreenControls()
        }
        if (!wanted) return
        if (panel == null) {
            panel = OnScreenControls(this, padBridge, dock).also { it.updateLayout(primaryInputLayout) }
            val column = android.widget.LinearLayout(this).apply {
                alpha = onScreenOpacityAlpha()
                orientation = android.widget.LinearLayout.VERTICAL
                addView(panel, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                unfoldedKeys = com.droiddeck.launcher.ui.padKeysView(
                    this@SessionActivity, SessionState.mode == SessionService.MODE_STEAM,
                    { releasePads(); drawerOpen = true }, ::tapSteamButton, ::tapQam,
                ).also {
                    addView(it, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
                }
            }
            sessionRoot.addView(column, sessionRoot.indexOfChild(surfaceView) + 1)
            unfoldedColumn = column
            unfoldedPanel = panel
            showUnfoldedDeckPanel()
            updateOnScreenControls()
        }
        unfoldedColumn?.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, height - gameHeight, Gravity.BOTTOM)
    }

    private fun showUnfoldedDeckPanel() {
        val column = unfoldedColumn
        val panel = unfoldedPanel
        val selected = SessionPrefs.deckPanel(this).takeIf { column != null && panel?.dock?.grips == true }
        unfoldedDeckPanel = selected
        val layout = selected?.takeIf { it != com.droiddeck.launcher.input.DeckPanel.GAMEPAD }?.let { deckPanelLayouts[it] }
        if (layout != null && unfoldedDeckSurface?.tag == layout) return
        unfoldedDeckSurface?.let { it.releaseInputs(); column?.removeView(it) }
        unfoldedDeckSurface = null
        if (column == null || panel == null) return
        if (layout == null) { panel.visibility = View.VISIBLE; return }
        panel.releaseAll()
        panel.visibility = View.GONE
        unfoldedDeckSurface = com.droiddeck.launcher.ui.InputSurfaceView(this, padBridge, layout.elements, InputRole.PRIMARY, layout.style, haptics = true).also {
            it.tag = layout
            column.addView(it, column.indexOfChild(panel) + 1, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun bottomKeyboardPresentation(): SecondScreenPresentation? {
        if (!started) return null
        if (secondScreenPresentation?.showsKeyboard != true && dockDrawer()) {
            val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return null
            if (gameOnBottom && selectedSecondScreenDisplay != target.displayId) return null
            if (drawerOpen || drawerPinned) drawerOpen = false
            typingReturnMode = secondScreenMode
            selectedSecondScreenDisplay = target.displayId
            selectSecondScreenMode(SecondScreenMode.KEYBOARD_TRACKPAD)
        }
        return secondScreenPresentation?.takeIf { it.showsKeyboard && it.display != null }
    }

    private fun openBottomKeyboard() {
        val presentation = bottomKeyboardPresentation()
        if (presentation == null) {
            if (keyboardBelongsOnPrimary()) {
                pendingFieldKeyboard = true
                retryFieldKeyboard(hasWindowFocus())
            }
            return
        }
        pendingFieldKeyboard = false
        if (fieldKeyboardOnPrimary) hidePrimaryKeyboard()
        presentation.requestKeyboard(forField = true)
        com.droiddeck.launcher.ui.SessionTyping.focusDisplay(this, presentation.display.displayId)
    }

    private fun keyboardBelongsOnPrimary() = SecondScreenDisplays.keyboardOnPrimary(gameOnBottom, selectedSecondScreenDisplay,
        secondScreenDisplays.map { it.id }, taken = com.droiddeck.launcher.input.DualScreen::taken)

    private fun retryFieldKeyboard(hasFocus: Boolean) {
        if (!pendingFieldKeyboard || !hasFocus || !resumed || pipUi) return
        pendingFieldKeyboard = false
        if (!keyboardBelongsOnPrimary()) return
        fieldKeyboardOnPrimary = true
        fieldKeyboardImeShown = keyboard?.hideMeansDismissal == true
        keyboard?.show()
    }

    private fun onGameTextField(focused: Boolean) {
        if (!focused || !com.droiddeck.launcher.ui.WowChat.isWow(AgentGuest.gameProgram)) wowChat.chatClosed()
        else if (resumed && !pipUi && !pcKeyboardOpen && wowChat.takesGameField &&
            resources.configuration.hardKeyboardHidden != android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO) {
            hidePrimaryKeyboard()
            wowChat.chatOpened()
        }
    }

    private fun placeWowChat() {
        val open = wowChat.request != null
        val shown = wowChatBottom
        wowChatOnTop = false
        if (open && shown == null) {
            val presentation = bottomKeyboardPresentation()
            if (presentation == null) {
                wowChatOnTop = true
                return
            }
            wowChatBottom = presentation
            presentation.showChat(onLost = {
                if (wowChatBottom === presentation) {
                    wowChatBottom = null
                    wowChatOnTop = wowChat.request != null
                }
            }) {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.activity.compose.LocalActivityResultRegistryOwner provides this,
                    androidx.activity.compose.LocalOnBackPressedDispatcherOwner provides this,
                ) { DroidDeckTheme { com.droiddeck.launcher.ui.WowChatPanel(wowChat) } }
            }
            com.droiddeck.launcher.ui.SessionTyping.focusDisplay(this, presentation.display.displayId)
        } else if (!open && shown != null) {
            wowChatBottom = null
            shown.hideChat()
            if (secondScreenPresentation === shown) bottomKeyboardClosed()
        }
    }

    private fun sendWowChat(text: String, replace: Boolean) {
        val host = keyboard ?: return
        if (replace) {
            selectGameField()
            if (text.isEmpty()) host.tap(KeyEvent.KEYCODE_DEL)
        } else {
            endGameField()
        }
        if (text.isEmpty()) host.tap(KeyEvent.KEYCODE_ENTER)
        else WaylandCompositor.textInputCommitAndSubmit(text)
        uiHandler.postDelayed({
            if (AgentGuest.gameTextField && com.droiddeck.launcher.ui.WowChat.isWow(AgentGuest.gameProgram)) endGameField()
        }, FIELD_SETTLE_MS)
    }

    private fun endGameField() {
        orderedImeKeySender(KEY_END, true)
        orderedImeKeySender(KEY_END, false)
    }

    private fun selectGameField(copy: Boolean = false) { WaylandCompositor.nativeSelectGameField(copy) }

    private fun readGameField(done: (String?) -> Unit) {
        val opened = wowChat.request
        val stillOpen = { wowChat.request === opened && AgentGuest.gameTextField }
        sessionClipboard.captureGuest(FIELD_READ_MS, onTimeout = { if (stillOpen()) endGameField() }) { text ->
            if (text != null && stillOpen()) endGameField()
            done(text)
        }
        selectGameField(copy = true)
    }

    private fun returnGameField() {
        if (AgentGuest.gameTextField && com.droiddeck.launcher.ui.WowChat.isWow(AgentGuest.gameProgram)) endGameField()
    }

    private fun cancelWowChat() {
        keyboard?.tap(KeyEvent.KEYCODE_ESCAPE)
    }

    private fun bottomKeyboardClosed() {
        com.droiddeck.launcher.ui.SessionTyping.returnFocus(this, taskId)
        val mode = typingReturnMode ?: return
        typingReturnMode = null
        uiHandler.post {
            if (secondScreenMode == SecondScreenMode.KEYBOARD_TRACKPAD) selectSecondScreenMode(mode)
            if (gamePanelPending) restoreGamePanel(gestureGame)
        }
    }

    private fun updateKeyboardRoute() {
        AgentGuest.routeKeyboard(this, SecondScreenDisplays.routeKeyboard(
            SessionState.mode == SessionService.MODE_STEAM,
            SessionPrefs.androidTextFieldKeyboard(this),
            secondScreenPresentation?.showsKeyboard == true,
            dockDrawer(),
            SecondScreenDisplays.keyboardOnPrimary(gameOnBottom, selectedSecondScreenDisplay,
                secondScreenDisplays.map { it.id }, resumed && !pipUi, com.droiddeck.launcher.input.DualScreen::taken)))
    }

    private fun dropDockedDrawer() {
        if (drawerDocked && (drawerOpenState || drawerPinned)) SessionState.bottomMenu = true
        drawerPinned = false
        if (!drawerDocked) return
        drawerDocked = false
        drawerLayerOpen = false
        drawerOpenState = false
    }

    private fun closeSecondScreen(reset: Boolean) {
        com.droiddeck.launcher.session.KeepTopActivity.release()
        keepTopShownAt = 0L
        dropDockedDrawer()
        val focused = secondScreenPresentation?.window?.decorView?.hasWindowFocus() == true
        secondScreenPresentation?.closeControls()
        secondScreenPresentation = null
        if (focused && started) com.droiddeck.launcher.ui.SessionTyping.returnFocus(this, taskId)
        else com.droiddeck.launcher.ui.SessionTyping.close()
        // Focus leaves the other display only after the panel is gone, too late for the call above to bring it back.
        dockedMenuClosedAt = SystemClock.uptimeMillis()
        if (focused) menuTouchedElsewhere = true
        if (started) reclaimFocusAfterMenu()
        updateKeyboardRoute()
        if (reset) {
            panelMode(SecondScreenMode.NONE)
            automaticPanel = false
            SessionState.bottomMenu = false
        }
    }

    private fun panelMode(mode: SecondScreenMode) {
        val rebind = secondScreenMode.panel(this) != mode.panel(this)
        secondScreenMode = mode
        SessionState.secondScreenMode = mode
        if (rebind) refreshInputProfile()
    }

    private fun effectiveTouchMode(): String {
        val options = steamTouchOptions
        if (options == null || steamTouchControls?.visibility != View.VISIBLE) return SessionPrefs.touchMode(this)
        return when {
            options.inputMode == com.droiddeck.launcher.input.SteamTouchConfig.INPUT_CONTROLLER -> SessionPrefs.TOUCH_OFF
            SessionPrefs.touchMode(this) == SessionPrefs.TOUCH_GESTURES -> SessionPrefs.TOUCH_GESTURES
            options.mouseMode == com.droiddeck.launcher.input.SteamTouchConfig.MOUSE_RELATIVE -> SessionPrefs.TOUCH_PAD
            else -> SessionPrefs.TOUCH_DIRECT
        }
    }

    private fun applyTouchRouting() {
        val next = effectiveTouchMode()
        if (::touchpad.isInitialized) {
            val speed = steamTouchOptions?.trackpadSensitivity?.takeIf { steamTouchControls?.visibility == View.VISIBLE } ?: 1f
            touchpad.sensitivity = 1.15f * speed
        }
        if (next == routedTouchMode) return
        if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
        cancelPen()
        gesturePointerReady = false
        if (::touchpad.isInitialized) touchpad.cancel()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        if (::twoFingerGestures.isInitialized) twoFingerGestures.cancel()
        if (::scrollTouch.isInitialized) scrollTouch.cancel()
        if (CompositorHost.isStarted &&
            (deliversTouches(routedTouchMode) || deliversTouches(next)))
            WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
        if (next == SessionPrefs.TOUCH_OFF) cursorVisible = false
        gestureTouchStreamGate.reset()
        routedTouchMode = next
        requestRelativeMouse()
        if (directTouchCursorHidden()) cursorVisible = false
    }

    private fun deliversTouches(mode: String) =
        mode == SessionPrefs.TOUCH_DIRECT || mode == SessionPrefs.TOUCH_AUTO

    private fun usingTouchpad(): Boolean = when (routedTouchMode) {
        SessionPrefs.TOUCH_PAD -> true
        SessionPrefs.TOUCH_DIRECT -> false
        else -> SessionState.mode != SessionService.MODE_STEAM || SessionState.steamUi == "desktop"
    }

    private fun drawerTouchMode(): String = when (routedTouchMode) {
        SessionPrefs.TOUCH_GESTURES, SessionPrefs.TOUCH_DIRECT,
        SessionPrefs.TOUCH_OFF, SessionPrefs.TOUCH_PAD -> routedTouchMode
        else -> if (usingTouchpad()) SessionPrefs.TOUCH_PAD else SessionPrefs.TOUCH_DIRECT
    }

    private val gamePictureBounds = FloatArray(4)
    private var topPictureMapped = false

    private fun sceneScale(rect: android.graphics.RectF): Float =
        SessionState.outputSize.first / rect.width()

    // Clearing button owners emits releases, so backend transitions share their lock with all mouse writes.
    private fun openEvdevMouse(): Unit = synchronized(heldButtons) {
        if (evdevMouseActive || !evdevMouseOn) return
        val writer = mouseWriter ?: com.droiddeck.launcher.input.FakeInputWriter(
            File(LinuxRuntime.sessionRoot(this), "dev/input").absolutePath,
            com.droiddeck.launcher.input.FakeInputWriter.MOUSE_SLOT,
        ).also { mouseWriter = it }
        if (!writer.open()) return
        heldButtons.clear()
        evdevMouseActive = true
        lastMouseX = Float.NaN
        lastMouseY = Float.NaN
        Log.i(TAG, "raw mouse channel active (pointer locked)")
    }

    private fun closeEvdevMouse(): Unit = synchronized(heldButtons) {
        if (!evdevMouseActive) return
        heldButtons.clear()
        mouseWriter?.softRelease()
        evdevMouseActive = false
        Log.i(TAG, "raw mouse channel idle")
    }

    private fun releaseEvdevMouse(): Unit = synchronized(heldButtons) {
        if (evdevMouseActive) heldButtons.clear()
        evdevMouseActive = false
        mouseWriter?.destroy()
        mouseWriter = null
        Log.i(TAG, "raw mouse channel removed")
    }

    private fun sendSceneDelta(dx: Float, dy: Float): Unit = synchronized(heldButtons) {
        val writer = if (evdevMouseActive) mouseWriter else null
        if (writer != null) writer.writeMouseDelta(dx, dy)
        else WaylandCompositor.sendPointerDelta(dx, dy)
    }

    private fun sendSceneButton(code: Int, down: Boolean): Unit = synchronized(heldButtons) {
        val raw = if (down) evdevMouseActive.also { guestButtonsDown[code] = it }
            else guestButtonsDown.remove(code) ?: evdevMouseActive
        val writer = if (raw) mouseWriter else null
        if (writer != null) writer.writeMouseButton(code.toShort(), down)
        else WaylandCompositor.nativeSendSceneInput(WaylandCompositor.SCENE_BUTTON, code, if (down) 1 else 0)
    }

    private fun sendSceneWheel(steps: Int, horizontal: Boolean = false): Unit = synchronized(heldButtons) {
        val writer = if (evdevMouseActive) mouseWriter else null
        if (writer != null) writer.writeMouseWheel(if (horizontal) 0 else -steps, if (horizontal) steps else 0, WaylandCompositor.WHEEL_STEP_UNITS)
        else if (horizontal) WaylandCompositor.nativeSendSceneInput(WaylandCompositor.SCENE_AXIS, 0, steps * WaylandCompositor.WHEEL_STEP_UNITS)
        else WaylandCompositor.nativeSendSceneInput(WaylandCompositor.SCENE_WHEEL, steps, 0)
    }

    private fun sendMouseDelta(x: Float, y: Float) {
        cursorVisible = false
        val previousX = lastMouseX
        val previousY = lastMouseY
        lastMouseX = x
        lastMouseY = y
        val rect = drawnRect() ?: return
        if (previousX.isNaN() || previousY.isNaN()) return
        val scale = sceneScale(rect)
        sendSceneDelta((x - previousX) * scale, (y - previousY) * scale)
    }

    private fun drawnRect(): android.graphics.RectF? {
        val width = outputView().width.takeIf { it > 0 } ?: return null
        val height = outputView().height.takeIf { it > 0 } ?: return null
        topPictureMapped = CompositorHost.isStarted && WaylandCompositor.nativeGamePictureRect(gamePictureBounds)
        if (topPictureMapped) {
            val rect = android.graphics.RectF(
                gamePictureBounds[0], gamePictureBounds[1],
                gamePictureBounds[2], gamePictureBounds[3]
            )

            val nativeWidth: Int
            val nativeHeight: Int
            if (glassesOutputActive) {
                val mode = glassesScreen?.display?.mode ?: return null
                nativeWidth = mode.physicalWidth.takeIf { it > 0 } ?: return null
                nativeHeight = mode.physicalHeight.takeIf { it > 0 } ?: return null
            } else {
                val nativeSize = IntArray(2)
                if (!WaylandCompositor.nativeOutputSize(nativeSize)) return null
                nativeWidth = nativeSize[0].takeIf { it > 0 } ?: return null
                nativeHeight = nativeSize[1].takeIf { it > 0 } ?: return null
            }
            val scaleX = width.toFloat() / nativeWidth
            val scaleY = height.toFloat() / nativeHeight

            return android.graphics.RectF(
                rect.left * scaleX,
                rect.top * scaleY,
                rect.right * scaleX,
                rect.bottom * scaleY
            )
        }
        val out = SessionState.outputSize
        val scale = minOf(width / out.first.toFloat(), height / out.second.toFloat())
        val drawnW = out.first * scale
        val drawnH = out.second * scale
        val left = (width - drawnW) / 2f
        val top = (height - drawnH) / 2f
        return android.graphics.RectF(left, top, left + drawnW, top + drawnH)
    }

    /**
     * Where the pointer can travel on this view. With the glasses owning the output the view is
     * not showing the picture, so the whole view is the touchpad; using the letterboxed picture
     * rect there would leave the pointer unable to reach the scene edges.
     */
    private fun pointerSurfaceRect(): android.graphics.RectF? {
        val view = outputView()
        return PointerSpace.area(view.width, view.height, glassesOutputActive, drawnRect())
    }

    private var ignoreGameTouch = false
    private var touchEditorOpen by mutableStateOf(false)
    private var lockedSwipeUsed = false
    private var touchSlop = 0f
    private var lockedSwipeX = 0f
    private var lockedSwipeY = 0f
    private var dismissTouch = false
    private var fingersCancelled = false
    private var sessionTouchDown = false
    private var mouseTouchStream = false
    private var mouseTouchLogged = false
    private var screenTapsClick = true

    private fun inputSurfaces() = listOfNotNull(
        onScreenControls?.inputSurface, bottomInputControls?.inputSurface, unfoldedPanel?.inputSurface, unfoldedDeckSurface,
        secondScreenPresentation?.controlsView, swappedInputSurface,
    )

    private fun onScreenLeftMouseButtonShown(): Boolean =
        inputSurfaces().any { it.isShown && inputProfile.showsLeftMouseButton(it.inputRole, it.shownElements, stockInputProfile) }

    private fun holdOnScreen(elementId: String, trigger: AirTrigger, held: Boolean, cancelled: Boolean): Boolean {
        val surfaces = inputSurfaces().filter { it.inputRole == InputRole.PRIMARY }
        if (held) return surfaces.any { it.isShown && it.hold(elementId, trigger.ordinal, true) }
        surfaces.forEach { it.hold(elementId, trigger.ordinal, false, cancelled) }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = inSurfaceSpace(event) { handleTouch(event) }

    private fun handleTouch(event: MotionEvent): Boolean {
        val pen = PenStream.penIndex(event)
        val penRouted = if (pen >= 0) routePen(event, pen).takeIf { it != PenRouter.Route.TOUCH } else null
        if (penRouted == null && touchFromMouse(event)) return onMouse(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sessionTouchDown = true
                dismissTouch = false
                fingersCancelled = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sessionTouchDown = false
        }
        if (drawerOpen && drawerDocked && event.actionMasked == MotionEvent.ACTION_DOWN) {
            drawerLayerOpen = false
            drawerOpenState = false
            drawerPinned = true
            updateKeyboardRoute()
            dismissTouch = true
        }
        if (dismissTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) dismissTouch = false
            return true
        }
        if (penRouted != null) return onPenTouch(event, pen, penRouted)
        if (fingersCancelled) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) fingersCancelled = false
            return true
        }
        if (event.flags and MotionEvent.FLAG_CANCELED != 0 &&
            (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_POINTER_UP)) {
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            try { routeFingers(cancel) } finally { cancel.recycle() }
            fingersCancelled = event.actionMasked == MotionEvent.ACTION_POINTER_UP
            return true
        }
        return routeFingers(event)
    }

    private fun routeFingers(event: MotionEvent): Boolean {
        val uiBlocking = uiBlocksTouch()
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !uiBlocking && routedTouchMode != SessionPrefs.TOUCH_GESTURES) {
            scrollTouchGesture = scrollTouchMode()
            scrollRestX = 0f
            scrollRestY = 0f
        }
        val snapshot = fingerTouchSnapshot(uiBlocking)
        val route = com.droiddeck.launcher.input.TouchRouter.decide(snapshot)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            screenTapsClick = !onScreenLeftMouseButtonShown()
            if (::touchpad.isInitialized) touchpad.clicks = screenTapsClick
            if (::scrollTouch.isInitialized) scrollTouch.clicks = screenTapsClick
        }
        if (route != touchRoute) {
            Log.i(TAG, "touch route $touchRoute -> $route (mode=$routedTouchMode steamUi=${SessionState.steamUi} scrollLayer=$scrollTouchGesture " +
                "source=0x${Integer.toHexString(event.source)} tool=${event.getToolType(0)} device=${event.deviceId})")
            touchRoute = route
        }
        return when (route) {
            com.droiddeck.launcher.input.TouchRouter.Route.BLOCKED,
            com.droiddeck.launcher.input.TouchRouter.Route.OFF -> true
            com.droiddeck.launcher.input.TouchRouter.Route.GESTURES -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) gesturePointerReady = false
                touchscreenGestures.onTouch(event)
            }
            com.droiddeck.launcher.input.TouchRouter.Route.SCROLL -> scrollTouch.onTouch(event)
            else -> {
                if (com.droiddeck.launcher.input.TouchRouter.steamKeyboardZone(snapshot)) {
                    val wasActive = threeFingerTap.active && event.actionMasked != MotionEvent.ACTION_DOWN
                    if (threeFingerTap.onTouch(event)) padBridge?.triggerSteamKeyboard()
                    if (threeFingerTap.active && !wasActive) {
                        if (route == com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD) touchpad.cancel()
                        else {
                            directTouchHold.cancel()
                            WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                        }
                    }
                    if (threeFingerTap.active || wasActive) return true
                }
                if (route == com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD) {
                    touchpadTouch(event)
                } else {
                    dispatchDirectTouch(event)
                }
            }
        }
    }

    private val mouseHScrollRest = HashMap<Int, Float>()

    private fun sendHorizontalScroll(deviceId: Int, axis: Float) {
        if (axis == 0f) return
        val total = (mouseHScrollRest[deviceId] ?: 0f) + axis
        val steps = total.toInt()
        val rem = total - steps
        if (rem == 0f) mouseHScrollRest.remove(deviceId) else mouseHScrollRest[deviceId] = rem
        if (steps != 0) sendSceneWheel(steps, horizontal = true)
    }

    private val trackpadTwoFingerScroll = com.droiddeck.launcher.input.TrackpadTwoFingerScroll(
        object : com.droiddeck.launcher.input.TrackpadTwoFingerScroll.Listener {
            override fun onScroll(dx: Float, dy: Float) = fingerScroll(dx, dy)
            override fun onScrollEnd() = fingerScrollEnd()
            override fun onWheel(steps: Int, horizontal: Boolean) = sendSceneWheel(steps, horizontal)
        }
    )

    private fun touchFromMouse(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
            com.droiddeck.launcher.input.TrackpadTwoFingerScroll.isTwoFingerSwipe(event)) return true
        if (trackpadTwoFingerScroll.ownsStream(event) &&
            (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val origin = com.droiddeck.launcher.input.MousePress.origin(event)
            mouseTouchStream = origin != com.droiddeck.launcher.input.MousePress.Origin.NONE
            if (mouseTouchStream && !mouseTouchLogged) {
                mouseTouchLogged = true
                Log.i(TAG, String.format(java.util.Locale.ROOT, "mouse press on the touch path (source 0x%x, tool %d, device %d, by %s): handled as the mouse",
                    event.source, event.getToolType(0), event.deviceId, origin.name.lowercase(java.util.Locale.ROOT)))
            }
        }
        val mouse = mouseTouchStream
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) mouseTouchStream = false
        return mouse
    }

    private fun uiBlocksTouch(): Boolean =
        drawerOpen || achievementsOpen || gestureSettingsOpen || inputSettingsOpen || pipUi || SessionState.suspended

    private fun fingerTouchSnapshot(uiBlocking: Boolean) = com.droiddeck.launcher.input.TouchRouter.Snapshot(
        uiBlocking = uiBlocking,
        mode = routedTouchMode,
        scrollLayer = scrollTouchGesture,
        steamSession = SessionState.mode == SessionService.MODE_STEAM,
        steamDesktopUi = SessionState.steamUi == "desktop",
    )

    private fun touchpadTouch(event: MotionEvent): Boolean {
        val rect = (if (pointerLocked) drawnRect() else pointerSurfaceRect()) ?: return false
        if (touchpad.bounds != rect) {
            val fresh = touchpad.bounds.width() <= 1f
            touchpad.bounds = rect
            if (fresh) touchpad.place(rect.centerX(), rect.centerY())
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchpad.clicks = !onScreenLeftMouseButtonShown()
            touchpad.desktop = SessionState.mode == SessionService.MODE_DESKTOP
            placeTouchpadAtGuest(rect)
        }
        return touchpad.onTouch(event)
    }

    private fun routePen(event: MotionEvent, pen: Int): PenRouter.Route {
        if (!penSeen) notePenSeen()
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_EXIT) penDown = false
        val own = PenStream.isPenAction(event, pen)
        val starts = own && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
        val route = penRoute.takeIf { penDown && !starts } ?: decidePen()
        if (own) penDown = starts
        return route
    }

    private fun decidePen(): PenRouter.Route {
        val mode = penSettings.mode
        val route = PenRouter.decide(uiBlocksTouch(), mode, glassesOutputActive, programLocksPointer())
        if (route != penRoute) {
            if (penRoute == PenRouter.Route.PEN) penStream.cancel()
            Log.i(TAG, "pen route $penRoute -> $route (mode=$mode)")
            penRoute = route
        }
        return route
    }

    private fun onPenTouch(event: MotionEvent, pen: Int, route: PenRouter.Route): Boolean {
        if (route == PenRouter.Route.RELATIVE && event.pointerCount > 1 &&
            com.droiddeck.launcher.input.TouchRouter.decide(fingerTouchSnapshot(uiBlocksTouch())) ==
            com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD) {
            touchpadTouch(event)
            return true
        }
        if (event.pointerCount > 1) {
            var fingers = 0
            for (index in 0 until event.pointerCount) if (!PenStream.isPen(event, index)) fingers = fingers or (1 shl event.getPointerId(index))
            event.pointerSubset(fingers)?.let { split -> try { handleTouch(split) } finally { split.recycle() } }
        }
        when (route) {
            PenRouter.Route.PEN -> penSample(event, pen)
            PenRouter.Route.RELATIVE -> {
                val split = if (event.pointerCount == 1) MotionEvent.obtain(event) else event.pointerSubset(1 shl event.getPointerId(pen))
                split?.let { try { touchpadTouch(it) } finally { it.recycle() } }
            }
            else -> {}
        }
        return true
    }

    private fun penSample(event: MotionEvent, pen: Int): Boolean {
        val area = pointerSurfaceRect() ?: return false
        val view = outputView()
        if (!penStream.onMotion(event, pen, area, view.width, view.height)) return false
        if (penStream.inProximity) {
            if (pointerLocked) releaseDesktopMouseGrab()
            showCursor(event.getX(pen).coerceIn(area.left, area.right), event.getY(pen).coerceIn(area.top, area.bottom), fromMouse = true)
        }
        return true
    }

    private val directTouchSink = object : DirectTouchHold.Touch {
        override fun down(pointerId: Int, x: Float, y: Float) = sendDirectTouch(0, pointerId, x, y)
        override fun move(pointerId: Int, x: Float, y: Float) = sendDirectTouch(1, pointerId, x, y)
        override fun up(pointerId: Int, x: Float, y: Float) = sendDirectTouch(2, pointerId, x, y)
        override fun cancel() = WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
    }

    private fun sendDirectTouch(action: Int, pointerId: Int, x: Float, y: Float) {
        val rect = drawnRect() ?: return
        val cx = x.coerceIn(rect.left, rect.right)
        val cy = y.coerceIn(rect.top, rect.bottom)
        WaylandCompositor.nativeSendTouch(action, pointerId,
            InputSpace.x(cx, outputView().width), InputSpace.y(cy, outputView().height))
        showCursor(cx, cy)
    }

    private fun dispatchDirectTouch(event: MotionEvent): Boolean {
        val rect = drawnRect() ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN)
            ignoreGameTouch = topPictureMapped && !glassesOutputActive &&
                !rect.contains(event.x, event.y)
        if (ignoreGameTouch) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                directTouchHold.cancel()
                WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) ignoreGameTouch = false
            return true
        }
        // With an on-screen mouse button the press comes from the button, so the pointer has to be there before
        // the two-finger gesture buffer holds the touch-down.
        if (SessionState.mode == SessionService.MODE_DESKTOP && !screenTapsClick && !pointerLocked &&
            event.actionMasked == MotionEvent.ACTION_DOWN) movePointer(event.x, event.y)
        if (SessionState.mode == SessionService.MODE_DESKTOP && twoFingerGestures.onTouch(event)) return true
        return forwardTouch(event, rect)
    }

    private fun forwardTouch(event: MotionEvent, rect: android.graphics.RectF): Boolean {
        val swipeX = lockedSwipeX
        val swipeY = lockedSwipeY
        val deadzone = if (screenTapsClick) touchSlop else 0f
        if (programLocksPointer() && event.actionMasked == MotionEvent.ACTION_MOVE && !lockedSwipeUsed &&
            abs(event.x - swipeX) <= deadzone && abs(event.y - swipeY) <= deadzone) return true
        val anchor = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0 && event.pointerCount > 1) 1 else 0
        lockedSwipeX = event.getX(anchor)
        lockedSwipeY = event.getY(anchor)
        if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) && lockedSwipeUsed) {
            lockedSwipeUsed = false
            directTouchHold.cancel()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) lockedSwipeUsed = false
        if (lockedSwipeUsed && (event.actionMasked != MotionEvent.ACTION_MOVE || !programLocksPointer())) return true
        if (programLocksPointer() && event.actionMasked == MotionEvent.ACTION_MOVE) {
            if (lockedSwipeUsed) directTouchHold.cancelPendingHold() else directTouchHold.cancelTouch()
            lockedSwipeUsed = true
            val scale = sceneScale(rect)
            sendSceneDelta((event.x - swipeX) * scale, (event.y - swipeY) * scale)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!pointerLocked) showCursor(event.x.coerceIn(rect.left, rect.right), event.y.coerceIn(rect.top, rect.bottom))
            if (WaylandCompositor.nativeFocusTakesTouch()) {
                listOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE).forEach {
                    heldButtons.set(1, it, false)
                }
            }
        }
        if (screenTapsClick) directTouchHold.onTouch(event)
        else if (!pointerLocked && (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE))
            movePointer(event.x, event.y)
        return true
    }

    private fun onMouse(event: MotionEvent): Boolean {
        if (!trackpadTwoFingerScroll.active) {
            trackpadTwoFingerScroll.desktop = SessionState.mode == SessionService.MODE_DESKTOP
        }
        if (trackpadTwoFingerScroll.onMotion(event)) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_ENTER ->
                if (evdevMouseActive) sendMouseDelta(event.x, event.y) else movePointer(event.x, event.y, fromMouse = true)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                if (routeTouchpadButton(event)) return true
                if (evdevMouseActive) sendMouseDelta(event.x, event.y) else movePointer(event.x, event.y, fromMouse = true)
                guestMouseButton(event.actionButton)?.let { heldButtons.set(8, it, event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) }
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sendSceneWheel(-Math.round(v))
                sendHorizontalScroll(event.deviceId, event.getAxisValue(MotionEvent.AXIS_HSCROLL))
            }
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {}
            else -> return false
        }
        return true
    }

    private fun isHardwareMouse(d: InputDevice?): Boolean =
        d != null && !d.isVirtual && !d.supportsSource(InputDevice.SOURCE_STYLUS) &&
            (d.supportsSource(InputDevice.SOURCE_MOUSE) || d.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
                d.supportsSource(InputDevice.SOURCE_TOUCHPAD))

    private fun isTouchpad(d: InputDevice?): Boolean =
        d?.supportsSource(InputDevice.SOURCE_TOUCHPAD) == true

    /** Android also sends the Back and Forward buttons as key events, so they are handled as keys. */
    private fun guestMouseButton(actionButton: Int): Int? = when (actionButton) {
        MotionEvent.BUTTON_SECONDARY -> PointerGestures.BTN_RIGHT
        MotionEvent.BUTTON_TERTIARY -> PointerGestures.BTN_MIDDLE
        MotionEvent.BUTTON_BACK, MotionEvent.BUTTON_FORWARD -> null
        else -> PointerGestures.BTN_LEFT
    }

    private fun pointerAttached(): Boolean = usbMouse.active || InputDevice.getDeviceIds().any { id ->
        isHardwareMouse(InputDevice.getDevice(id))
    }

    private fun mouseAttached(): Boolean = usbMouse.active || InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id)
        isHardwareMouse(d) && !isTouchpad(d)
    }

    private fun externalMouseAttached(): Boolean {
        lastExternalMouse = com.droiddeck.launcher.input.MouseBackInput.externalMouse(
            InputDevice.getDeviceIds().map { InputDevice.getDevice(it) })
        return lastExternalMouse != null
    }

    private fun relativeMouseAttached(): Boolean = com.droiddeck.launcher.input.PointerCapture.relativeAllowed(
        isInMultiWindowMode, sessionActivityDisplayId != Display.DEFAULT_DISPLAY) && !glassesOutputActive && mouseAttached()

    private fun sessionOwnsInput() =
        resumed && !drawerOpen && !pcKeyboardOpen && !achievementsOpen && !inputSettingsOpen &&
            !pipUi && !panelOwnsInput() && !touchEditorOpen && !wowChatOnTop

    private fun systemKeysToGuest(): Boolean =
        hasWindowFocus() && sessionOwnsInput() && !glassesOutputActive && !topDesktopFocused() && CompositorHost.isStarted

    private fun gameOnMonitor(): Boolean =
        bottomOutputActive && bottomGame?.display?.let(com.droiddeck.launcher.input.DualScreen::builtIn) == false

    private fun panelOwnsInput(): Boolean = com.droiddeck.launcher.ui.GameScreenSwap.panelOwnsInput(
        bottomOutputActive, !gameOnMonitor(),
        secondScreenMode == SecondScreenMode.DESKTOP && com.droiddeck.launcher.session.BottomDesktop.available())

    private fun updatePhoneScreen() {
        val off = com.droiddeck.launcher.ui.PhoneScreenOff.off(phoneOffRequested, gameOnMonitor(), drawerOpen, phonePeeking)
        if (off == phoneOff) return
        phoneOff = off
        window.attributes = window.attributes.apply {
            screenBrightness = if (off) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        Log.i(TAG, "phone screen " + if (off) "off while the game is on the monitor" else "on")
    }

    private fun peekPhoneScreen() {
        phonePeeking = true
        uiHandler.removeCallbacks(phonePeekEnd)
        uiHandler.postDelayed(phonePeekEnd, com.droiddeck.launcher.ui.PhoneScreenOff.PEEK_MS)
        updatePhoneScreen()
    }

    private fun phoneScreenExtra(): com.droiddeck.launcher.ui.BarExtra? = when {
        !gameOnMonitor() -> null
        phoneOffRequested -> com.droiddeck.launcher.ui.BarExtra(getString(R.string.phone_screen_keep_on),
            vector = androidx.compose.material.icons.Icons.Outlined.LightMode, tag = "phone-screen-keep-on") { requestPhoneOff(false) }
        else -> com.droiddeck.launcher.ui.BarExtra(getString(R.string.phone_screen_off),
            vector = androidx.compose.material.icons.Icons.Filled.DarkMode, tag = "phone-screen-off") { requestPhoneOff(true) }
    }

    private fun requestPhoneOff(on: Boolean) {
        SessionPrefs.setMonitorPhoneOff(this, on)
        phoneOffRequested = on
        phonePeeking = false
        uiHandler.removeCallbacks(phonePeekEnd)
        updatePhoneScreen()
    }

    private fun updatePointerCapture() {
        if (!::surfaceView.isInitialized) return
        applyKeyboardCapture()
        applyPlatformPointer(phonePointerShown())
        val view = window.decorView
        val want = (pointerLocked || relativeMouseAttached()) && sessionOwnsInput() && hasWindowFocus() && pointerAttached()
        if (want != pointerCaptureWanted) {
            pointerCaptureWanted = want
            Log.i(TAG, "pointer capture " + (if (want) "wanted" else "not wanted") + ": locked=$pointerLocked " +
                "mouse=${mouseAttached()} pointer=${pointerAttached()} multiWindow=$isInMultiWindowMode " +
                "display=$sessionActivityDisplayId ownsInput=${sessionOwnsInput()} focus=${hasWindowFocus()}")
        }
        releaseDesktopMouseGrab()
        updateUsbMouse(want)
        if (want == view.hasPointerCapture()) return
        if (want) view.requestPointerCapture() else view.releasePointerCapture()
    }

    private fun updateUsbMouse(want: Boolean) {
        uiHandler.removeCallbacks(usbMouseFallback)
        if (!want || window.decorView.hasPointerCapture()) {
            if (usbMouse.active) {
                usbMouse.release()
                usbMenuHold.reset()
                heldButtons.release(8)
            }
            return
        }
        if (!usbMouse.active) uiHandler.postDelayed(usbMouseFallback, if (pointerCaptureRefused) 0L else POINTER_CAPTURE_GRANT_MS)
    }

    private fun programLocksPointer(): Boolean =
        pointerLocked && SessionState.mode != SessionService.MODE_DESKTOP

    private fun desktopMouseGrabAllowed(): Boolean =
        SessionState.mode == SessionService.MODE_DESKTOP && !penStream.inProximity && relativeMouseAttached() && !panelOwnsInput()

    private fun tapDesktopGrabKey() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - desktopGrabTapAt < DESKTOP_GRAB_TAP_MS) return
        desktopGrabTapAt = now
        desktopGrabTaps++
        WaylandCompositor.nativeSendKey(KEY_RIGHTCTRL, 1)
        uiHandler.postDelayed({ WaylandCompositor.nativeSendKey(KEY_RIGHTCTRL, 0) }, DESKTOP_GRAB_KEY_HOLD_MS)
    }

    private fun grabDesktopMouse() {
        if (!desktopMouseGrabAllowed()) return
        if (desktopGrabTaps >= DESKTOP_GRAB_MAX_TAPS) {
            if (android.os.SystemClock.uptimeMillis() - desktopGrabTapAt < DESKTOP_GRAB_RETRY_MS) return
            desktopGrabTaps = 0
        }
        if (!desktopMousePlaced) {
            desktopMousePlaced = true
            drawnRect()?.let { movePointer(it.centerX(), it.centerY()) }
        }
        tapDesktopGrabKey()
    }

    private fun releaseDesktopMouseGrab() {
        if (pointerLocked && SessionState.mode == SessionService.MODE_DESKTOP && !desktopMouseGrabAllowed()) tapDesktopGrabKey()
    }

    private fun dropMouseCursor() {
        if (!mouseOwnsCursor || pointerAttached()) return
        mouseOwnsCursor = false
        uiHandler.removeCallbacks(cursorResync)
        cursorVisible = false
    }

    /**
     * A click with an uncaptured mouse asks for capture again, as a game on a PC does. Only a click after capture was
     * given up re-decides, so clicks while capture is still pending don't push back the USB mouse fallback.
     */
    private fun recaptureOnClick(event: MotionEvent) {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && pointerCaptureWanted == false) updatePointerCapture()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updatePointerCapture()
    }

    private var platformPointerShown: Boolean? = null

    private fun touchEditorChanged() {
        touchEditorOpen = steamTouchControls?.isEditing == true
        updatePointerCapture()
        applyPlatformPointer(phonePointerShown())
    }

    private fun onlyPcKeyboardOpen(): Boolean =
        pcKeyboardOpen && !drawerOpen && !achievementsOpen && !inputSettingsOpen && !pipUi && !glassesOutputActive && !touchEditorOpen && !wowChatOnTop

    private fun otherUiOwnsPointer(): Boolean =
        pcKeyboardOpen || achievementsOpen || inputSettingsOpen || pipUi || glassesOutputActive || bottomOutputActive || touchEditorOpen || wowChatOnTop

    private fun appUiOwnsPointer(): Boolean = drawerOpen || otherUiOwnsPointer()

    private fun pauseOverlayVisible(): Boolean {
        val autoResume = suspendPolicy == SessionPrefs.SUSPEND_AUTO || suspendPolicy == SessionPrefs.SUSPEND_NATIVE
        return (SessionState.suspended || SessionState.manualPause) && (!autoResume || SessionState.resumeFailed || SessionState.manualPause)
    }

    private fun phonePointerShown(): Boolean = PhonePointer.shown(
        drawerOpen = drawerOpen,
        glassesOutput = glassesOutputActive,
        mouseAttached = glassesOutputActive && pointerAttached(),
        otherPanelOpen = (::loading.isInitialized && loading.visible) || pauseOverlayVisible() || pcKeyboardOpen || achievementsOpen || inputSettingsOpen || pipUi || bottomOutputActive || touchEditorOpen || wowChatOnTop
    )

    /** A touch-only docked menu leaves the game cursor alone, so controller pointer moves stay visible. */
    private fun cursorHiddenByUi(): Boolean = menuOwnsController || otherUiOwnsPointer()

    private fun applyPlatformPointer(shown: Boolean) {
        if (!::sessionRoot.isInitialized || !::surfaceView.isInitialized) return
        if (shown == platformPointerShown) return
        platformPointerShown = shown
        val icon = if (shown) null
            else android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL)
        sessionRoot.pointerIcon = icon
        surfaceView.pointerIcon = icon
    }

    private fun onRelativeMouse(dx: Float, dy: Float) {
        if (pointerLocked) {
            sendSceneDelta(dx, dy)
            cursorVisible = false
        } else {
            grabDesktopMouse()
            moveCapturedMouse(dx, dy)
        }
    }

    private var touchpadButtonOnPad = false

    private fun routeTouchpadButton(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            touchpadButtonOnPad = padBridge?.onTouchpadButton(event) == true
            return touchpadButtonOnPad
        }
        if (!touchpadButtonOnPad) return false
        touchpadButtonOnPad = false
        padBridge?.onTouchpadButton(event)
        return true
    }

    private fun onCapturedPointer(event: MotionEvent): Boolean {
        if (!com.droiddeck.launcher.input.PointerCapture.accepts(event)) return false
        notePress(event)
        val pad = com.droiddeck.launcher.input.PointerCapture.isTouchpad(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                if (pad && event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) capturedTouchpad.buttonPressed()
                if (pad && routeTouchpadButton(event)) return true
                guestMouseButton(event.actionButton)?.let { heldButtons.set(8, it, event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) }
                if (!pad && event.actionButton == MotionEvent.BUTTON_TERTIARY) capturedMenuHold.onButton(
                    com.droiddeck.launcher.input.MouseMenuHold.MIDDLE, event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS)
            }
            else -> if (pad) return onCapturedTouchpad(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val delta = com.droiddeck.launcher.input.PointerCapture.delta(event)
                capturedMenuHold.onTravel(com.droiddeck.launcher.input.PointerCapture.travel(event))
                onRelativeMouse(delta[0], delta[1])
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {}
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sendSceneWheel(-Math.round(v))
                sendHorizontalScroll(event.deviceId, event.getAxisValue(MotionEvent.AXIS_HSCROLL))
            }
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {}
            else -> return false
        }
        return true
    }

    private fun displayRotation(): Int =
        @Suppress("DEPRECATION")
        (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay)?.rotation ?: android.view.Surface.ROTATION_0

    private fun logTouchpad(device: InputDevice?, pad: com.droiddeck.launcher.input.PointerCapture.Touchpad, rotation: Int, turn: Int) {
        if (device == null || !loggedTouchpads.add(device.id to turn)) return
        Log.i(TAG, String.format(java.util.Locale.ROOT,
            "touchpad %04x:%04x: %.0f x %.0f units, %.1f x %.1f per mm, display rotation %d, turned %d",
            device.vendorId, device.productId, pad.width, pad.height, pad.unitsPerMmX, pad.unitsPerMmY, rotation * 90, turn))
    }

    private fun onCapturedTouchpad(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val metrics = resources.displayMetrics
            val pad = com.droiddeck.launcher.input.PointerCapture.touchpad(event.device)
            val rotation = displayRotation()
            capturedPadTurn = pad.turn(rotation)
            val scale = com.droiddeck.launcher.input.PointerCapture.touchpadScale(event, metrics.xdpi / 25.4f, metrics.widthPixels)
            capturedPadMatrix.setScale(scale, scale)
            logTouchpad(event.device, pad, rotation, capturedPadTurn)
            capturedTouchpad.desktop = SessionState.mode == SessionService.MODE_DESKTOP
            if (::touchpad.isInitialized) capturedTouchpad.sensitivity = touchpad.sensitivity
        }
        val scaled = if (capturedPadTurn == 0) MotionEvent.obtain(event)
        else com.droiddeck.launcher.input.PointerCapture.turned(event, capturedPadTurn)
        scaled.transform(capturedPadMatrix)
        val handled = capturedTouchpad.onTouch(scaled)
        scaled.recycle()
        return handled
    }

    private fun logInputDevice(what: String, deviceId: Int) {
        val d = InputDevice.getDevice(deviceId) ?: return
        if (!PadBridge.isFromController(d)) return
        Log.i(TAG, String.format(java.util.Locale.ROOT, "controller %s: \"%s\" (%04x:%04x, id %d, sources 0x%x)",
            what, d.name, d.vendorId, d.productId, d.id, d.sources))
    }

    private fun steamTouch(): com.droiddeck.launcher.input.SteamTouchControls? {
        val device = com.droiddeck.launcher.input.SteamTouchDevice.current ?: return null
        steamTouchControls?.let { view ->
            if (view.device === device) return view
            view.cancelEditing()
            view.releaseAll()
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            steamTouchControls = null
        }
        val root = onScreenControls?.parent as? android.view.ViewGroup ?: return null
        val view = com.droiddeck.launcher.input.SteamTouchControls(this, device,
            onMenu = { drawerOpen = true }, onKeyboard = ::togglePcKeyboard)
        view.visibility = View.GONE
        view.alpha = onScreenOpacityAlpha()
        view.onEditingChanged = { editing ->
            view.alpha = if (editing) 1f else onScreenOpacityAlpha()
            touchEditorChanged()
        }
        view.onOptions = { options ->
            steamTouchOptions = options
            applyTouchRouting()
        }
        view.frame = {
            if (bottomOutputActive) null else drawnRect()?.also { it.offset((surfaceView.left - view.left).toFloat(), (surfaceView.top - view.top).toFloat()) }
        }
        view.onPaste = {
            panelKeys.key(29, true); panelKeys.key(47, true)
            panelKeys.key(47, false); panelKeys.key(29, false)
        }
        view.onSaved = {
            device.plugged = false
            uiHandler.postDelayed({ updateOnScreenControls() }, 700)
        }
        view.onTouchMiss = miss@{ event ->
            if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.ON_SCREEN_CONTROLS, event)) return@miss
            event.offsetLocation(view.left - surfaceView.left.toFloat(), view.top - surfaceView.top.toFloat())
            handleTouch(event)
        }
        root.addView(view, root.indexOfChild(onScreenControls) + 1)
        steamTouchControls = view
        steamTouchAvailable = true
        return view
    }

    private fun updateOnScreenControls() {
        updateOnScreenPad()
        val c = onScreenControls
        glassesSlot = when {
            c == null || c.visibility != View.VISIBLE || c.isPinnedOnly -> 0
            c.isButtonsOnly -> -1
            primaryInputLayout?.let { l -> l.elements.any { it.quickButton == InputCommand.KEYBOARD && !l.style.hides(it) } }
                ?: (controllerSettings?.keyboardButton != false) -> 2
            else -> 1
        }
    }

    private fun updateOnScreenPad() {
        fun hideBottomControls() { bottomInputControls?.takeIf { it.visibility == View.VISIBLE }?.let { it.releaseAll(); it.visibility = View.GONE } }
        val forced = File(Environment.getExternalStorageDirectory(), "Download/droiddeck-osc")
            .takeIf { it.isFile }
            ?.let { FileUtils.readString(it)?.trim()?.lowercase() }
            ?: SessionPrefs.oscMode(this, SessionState.mode == SessionService.MODE_STEAM)
        unfoldedColumn?.let { column ->
            val shown = if (inputSettingsOpen) View.INVISIBLE else View.VISIBLE
            if (column.visibility != shown) { unfoldedPanel?.releaseAll(); unfoldedDeckSurface?.releaseInputs(); column.visibility = shown }
        }
        val controls = onScreenControls ?: return
        fun showPinned() {
            controls.setPinnedOnly(true)
            val pinned = controls.hasPinned && !pipUi && !inputSettingsOpen
            if (!pinned) controls.releaseAll()
            controls.visibility = if (pinned) View.VISIBLE else View.GONE
        }
        if (pipUi || unfoldedPanel != null || pcKeyboardOpen || inputSettingsOpen ||
            (SessionState.mode == SessionService.MODE_STEAM && !SessionPrefs.builtinPad(this))) {
            onScreenButtonsVisible = false
            hideBottomControls()
            showPinned()
            steamTouchControls?.let { it.cancelEditing(); it.releaseAll(); it.visibility = View.GONE }
            com.droiddeck.launcher.input.SteamTouchDevice.current?.plugged = false
            applyTouchRouting()
            return
        }
        val buttonsOnly = forced == SessionPrefs.OSC_STEAM_QAM
        val wantsSteam = forced == SessionPrefs.OSC_STEAM_TOUCH && SessionState.mode == SessionService.MODE_STEAM
        val steam = if (wantsSteam) steamTouch() else null
        steamTouchInUse = steam != null
        if (wantsSteam && steam == null && !isFinishing && !isDestroyed) {
            uiHandler.removeCallbacks(steamTouchRetry)
            uiHandler.postDelayed(steamTouchRetry, 1000)
        }
        if (steam == null) {
            steamTouchControls?.let { it.cancelEditing(); it.releaseAll(); it.visibility = View.GONE }
            com.droiddeck.launcher.input.SteamTouchDevice.current?.plugged = false
            applyTouchRouting()
        }
        controls.setButtonsOnly(buttonsOnly)
        val desktopHostAutoHide = ::displayManager.isInitialized &&
            com.droiddeck.launcher.input.DesktopControlsPolicy.shouldAutoHide(
                this, displayManager, sessionActivityDisplayId, pointerAttached(),
            )
        val show = when (forced) {
            SessionPrefs.OSC_ALWAYS -> true
            SessionPrefs.OSC_STEAM_QAM -> true
            SessionPrefs.OSC_NEVER -> false
            SessionPrefs.OSC_STEAM_TOUCH -> SessionState.mode == SessionService.MODE_STEAM ||
                (!PadBridge.anyControllerConnected() && SessionState.mode != SessionService.MODE_DESKTOP && !desktopHostAutoHide)
            else -> !PadBridge.anyControllerConnected() && !SteamControllerBle.connected &&
                SessionState.mode != SessionService.MODE_DESKTOP && !desktopHostAutoHide
        }
        onScreenButtonsVisible = show
        val drawn = show && !keyboardCoversPad()
        if (steam != null) {
            hideBottomControls()
            showPinned()
            if (!drawn) { steam.cancelEditing(); steam.releaseAll() }
            steam.visibility = if (drawn) View.VISIBLE else View.GONE
            com.droiddeck.launcher.input.SteamTouchDevice.current?.plugged = show
            applyTouchRouting()
            Log.i(TAG, "on-screen controls: Steam's touch controller " + if (drawn) "shown" else "hidden")
            return
        }
        val bottomRoot = bottomGame?.surfaceView?.parent as? android.view.ViewGroup
        if (bottomRoot != null && (drawn || controls.hasPinned)) {
            controls.releaseAll(); controls.visibility = View.GONE
            var bottom = bottomInputControls
            if (bottom?.parent !== bottomRoot) {
                (bottom?.parent as? android.view.ViewGroup)?.removeView(bottom)
                bottom = OnScreenControls(bottomRoot.context, padBridge).also { view ->
                    view.alpha = onScreenOpacityAlpha()
                    view.onTouchMiss = { event -> onBottomGameTouch(event) }
                    bottomRoot.addView(view, android.view.ViewGroup.LayoutParams(-1, -1))
                }
                bottomInputControls = bottom
            }
            bottom.updateLayout(primaryInputLayout)
            bottom.setButtonsOnly(buttonsOnly)
            bottom.setPinnedOnly(!drawn)
            bottom.visibility = View.VISIBLE
            return
        }
        hideBottomControls()
        val wasDrawn = controls.visibility == View.VISIBLE && !controls.isPinnedOnly
        if (!drawn) showPinned() else { controls.setPinnedOnly(false); controls.visibility = View.VISIBLE }
        if (drawn == wasDrawn) return
        Log.i(TAG, "on-screen controls " + when {
            !drawn -> "hidden"
            buttonsOnly -> "Steam + QAM"
            else -> "full pad"
        })
    }

    private fun desktopTextInput() =
        SessionState.mode == SessionService.MODE_DESKTOP && SessionState.running && !pipUi

    private fun notePress(event: MotionEvent) {
        val touch = event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_BUTTON_PRESS -> {
                pressDownX = event.x
                pressDownY = event.y
                pressTravel = 0f
                pressMoved = false
                if (!touch) lastUserPressMs = android.os.SystemClock.uptimeMillis()
            }
            MotionEvent.ACTION_POINTER_DOWN -> pressMoved = true
            MotionEvent.ACTION_MOVE -> if (touch || event.buttonState != 0) {
                val moved = if (event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
                    pressTravel += kotlin.math.hypot(event.x, event.y)
                    pressTravel
                } else {
                    kotlin.math.hypot(event.x - pressDownX, event.y - pressDownY)
                }
                if (moved >= android.view.ViewConfiguration.get(this).scaledTouchSlop * 2f) {
                    pressMoved = true
                    if (!touch) lastUserPressMs = 0L
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val quick = !touch || event.eventTime - event.downTime < android.view.ViewConfiguration.getLongPressTimeout()
                if (!pressMoved && quick) lastUserPressMs = android.os.SystemClock.uptimeMillis()
            }
        }
    }

    private fun onDesktopTextField(focused: Boolean) {
        val host = keyboard
        if (host != null && desktopTextInput()) {
            if (!focused) {
                if (pcKeyboardForField) { pcKeyboardForField = false; setPcKeyboardVisible(false) }
                else if (host.shown) host.hide()
            } else {
                val tapped = android.os.SystemClock.uptimeMillis() - lastUserPressMs < TEXT_FIELD_TAP_MS && resumed
                val hardwareKeyboard = resources.configuration.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO
                when (DesktopKeyboard.decide(SessionPrefs.desktopKeyboard(this), focused, tapped, hardwareKeyboard, pcKeyboardOpen)) {
                    DesktopKeyboard.Action.OPEN_PC -> {
                        if (host.shown) host.hide()
                        pcKeyboardForField = true
                        setPcKeyboardVisible(true)
                    }
                    DesktopKeyboard.Action.OPEN_ANDROID -> host.show()
                    DesktopKeyboard.Action.NOTHING -> Unit
                }
            }
        }
        updateDesktopKeyboardButton()
    }

    private fun updateDesktopKeyboardButton() {
        val button = desktopKeyboardButton ?: return
        val show = com.droiddeck.launcher.input.DesktopKeyboardButton.shouldShow(
            desktopTextInput(), AgentGuest.desktopTextField, pcKeyboardOpen,
            resources.configuration.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO,
            keyboard?.let { it.shown && (Build.VERSION.SDK_INT < 30 || it.imeShowing) } ?: false)
        val visibility = if (show) View.VISIBLE else View.GONE
        if (button.visibility == visibility) return
        if (show) button.applyColors()
        button.visibility = visibility
    }

    private fun keyboardCoversPad() =
        SessionState.mode == SessionService.MODE_STEAM && AgentGuest.steamKeyboard

    private fun releaseHeldInputOnCaptureLoss() {
        if (sessionOwnsInput()) releaseHeldPointerInput() else releaseHeldGuestInput()
    }

    private fun releaseHeldPointerInput() {
        mouseBackInput.cancel()
        cancelPen(releaseKey = true)
        heldButtons.release(1 or 2 or 8 or 16)
    }

    private fun clearHeldKeys() {
        heldKeys.clear()
        listOf(boundKeys, gestureKeys, panelKeys).forEach { it.clear() }
        com.droiddeck.launcher.input.GuestLayout.active?.clearHeld()
    }

    private fun releaseHeldKeys() {
        guestKeysDown.toList().forEach { sendGuestKey(it, false) }
        heldKeys.release(8 or 16 or 32)
        for ((key, press) in hardwarePresses)
            hardwarePresses[key] = HardwarePress(HardwareRoute.SWALLOW, press.downTime, press.host)
        keyboard?.cancelHardwareTyping()
        secondScreenPresentation?.cancelHardwareTyping()
        panelKeys.clear()
        com.droiddeck.launcher.input.GuestLayout.active?.clearHeld()
    }

    private fun releaseHeldGuestInput() {
        releaseHeldPointerInput()
        releaseHeldKeys()
    }

    private fun sendGuestKey(key: Int, down: Boolean, owner: Int = 1, orderedImeKey: Boolean = false) {
        if (down && pipUi) return
        val code = if (key == KEY_RIGHTCTRL && SessionState.mode == SessionService.MODE_DESKTOP) KEY_LEFTCTRL else key
        if (owner == 1) { if (down) guestKeysDown.add(code) else guestKeysDown.remove(code) }
        val orderedSender = if (orderedImeKey || com.droiddeck.launcher.input.GuestLayout.active != null) orderedImeKeySender else null
        heldKeys.set(owner, code, down, orderedSender)
    }

    private val orderedImeKeySender: (Int, Boolean) -> Unit = { code, down ->
        WaylandCompositor.nativeSendKeyOrdered(code, if (down) 1 else 0)
    }

    private fun capturePausedFrame(manual: Boolean = false, onDone: () -> Unit = {}) {
        fun skipped(reason: String) {
            if (manual) SessionEvents.record("pause.frame_skipped", mapOf("reason" to reason))
            onDone()
        }
        if (!SessionState.running || pipUi || isInPictureInPictureMode || glassesOutputActive || bottomOutputActive) {
            return skipped("state running=${SessionState.running} pip=$pipUi glasses=$glassesOutputActive bottom=$bottomOutputActive")
        }
        if (SessionState.suspended && pausedFrame != null) return
        if ((suspendPolicy == SessionPrefs.SUSPEND_NEVER && !manual && !SessionState.manualPause) || !::surfaceView.isInitialized) return skipped("policy")
        if (surfaceView.holder.surface?.isValid != true) return skipped("surface invalid")
        val width = surfaceView.width
        val height = surfaceView.height
        if (width <= 0 || height <= 0) return skipped("size ${width}x$height")
        val scale = minOf(1f, PAUSED_FRAME_MAX_EDGE / maxOf(width, height).toFloat())
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(
                maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888,
            )
        } catch (_: OutOfMemoryError) {
            return skipped("oom")
        }
        val surfaceAt = IntArray(2).also { surfaceView.getLocationInWindow(it) }
        val overlayAt = IntArray(2).also { sessionOverlay.getLocationInWindow(it) }
        val left = surfaceAt[0] - overlayAt[0]
        val top = surfaceAt[1] - overlayAt[1]
        val bounds = android.graphics.Rect(left, top, left + width, top + height)
        val requestedAt = SystemClock.elapsedRealtime()
        withPictureFrame { done ->
            try {
                android.view.PixelCopy.request(surfaceView, bitmap, { result ->
                    done()
                    onDone()
                    if (manual) SessionEvents.record("pause.frame_copy", mapOf(
                        "result" to result, "ms" to SystemClock.elapsedRealtime() - requestedAt,
                        "zeroCopy" to SessionPrefs.zeroCopy(this, SessionState.mode), "size" to "${width}x$height",
                        "lit" to (result == android.view.PixelCopy.SUCCESS && bitmapHasPicture(bitmap)),
                    ))
                    if (result == android.view.PixelCopy.SUCCESS && !isDestroyed) {
                        pausedFrame = com.droiddeck.launcher.ui.PausedFrame(bitmap.asImageBitmap(), bounds)
                        pausedFrameWanted = false
                    } else {
                        bitmap.recycle()
                    }
                }, uiHandler)
            } catch (_: IllegalArgumentException) {
                done()
                bitmap.recycle()
                skipped("copy rejected")
            }
        }
    }

    private fun pauseNow() {
        if (!SessionState.running || SessionState.suspended) return
        pauseAnimated = true
        if (!dockedTouchOnly) drawerOpen = false
        pausedFrame = null
        if (zeroCopyActive()) {
            WaylandCompositor.nativeSetZeroCopy(false)
            val restore = java.util.concurrent.atomic.AtomicBoolean(false)
            pauseCaptures++
            val back = {
                if (restore.compareAndSet(false, true)) {
                    pauseCaptures--
                    if (!isDestroyed && zeroCopyActive()) WaylandCompositor.nativeSetZeroCopy(composedOutputFree())
                }
            }
            uiHandler.postDelayed({ capturePausedFrame(manual = true, onDone = back) }, ZERO_COPY_SETTLE_MS)
            uiHandler.postDelayed({ back() }, ZERO_COPY_RESTORE_MS)
        } else {
            capturePausedFrame(manual = true)
        }
        SessionService.pause(this)
    }

    private var composedHolds = 0
    private var pauseCaptures = 0

    private fun composedOutputFree() = composedHolds == 0 && pauseCaptures == 0
    private var mirrorMask: android.view.View? = null
    private var maskedRegion: android.graphics.RectF? = null
    private var maskDim = false
    private val maskLayout = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeMirrorMask() }

    private fun maskGameRegion(region: android.graphics.RectF?, dim: Boolean) {
        maskedRegion = region
        maskDim = dim
        if (region != null && mirrorMask == null && ::sessionRoot.isInitialized && ::surfaceView.isInitialized) {
            val mask = android.view.View(this).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            sessionRoot.addView(mask, sessionRoot.indexOfChild(surfaceView) + 1, FrameLayout.LayoutParams(0, 0))
            surfaceView.addOnLayoutChangeListener(maskLayout)
            mirrorMask = mask
        }
        placeMirrorMask()
    }

    private fun placeMirrorMask() {
        val mask = mirrorMask ?: return
        val r = maskedRegion
        if (r == null || glassesOutputActive || bottomOutputActive || surfaceView.width <= 0) {
            mask.visibility = android.view.View.GONE
            return
        }
        mask.setBackgroundColor(if (maskDim) 0xB3000000.toInt() else android.graphics.Color.BLACK)
        val w = surfaceView.width
        val h = surfaceView.height
        mask.layoutParams = FrameLayout.LayoutParams(((r.right - r.left) * w).toInt(), ((r.bottom - r.top) * h).toInt(), Gravity.TOP or Gravity.START).apply {
            leftMargin = surfaceView.left - sessionRoot.paddingLeft + (r.left * w).toInt()
            topMargin = surfaceView.top - sessionRoot.paddingTop + (r.top * h).toInt()
        }
        mask.visibility = android.view.View.VISIBLE
    }

    private var freezeHold = false
    private var freezeHoldAttempt = 0

    /** Releases the freeze's hold on the composed output; [attempt] limits it to that freeze's own fallback timer. */
    private fun releaseFreezeHold(attempt: Int = freezeHoldAttempt) {
        if (!freezeHold || attempt != freezeHoldAttempt) return
        freezeHold = false
        holdComposedOutput(false)
    }

    private fun holdComposedOutput(hold: Boolean) {
        val wasHeld = composedHolds > 0
        composedHolds = (composedHolds + if (hold) 1 else -1).coerceAtLeast(0)
        val held = composedHolds > 0
        if (held == wasHeld) return
        WaylandCompositor.nativeSetMirrorCapture(held)
        // Importable HDR is redirected by the compositor hold. Keep its layer-only fallback available.
        if (zeroCopyActive()) WaylandCompositor.nativeSetZeroCopy(composedOutputFree())
    }

    private fun zeroCopyActive(): Boolean =
        CompositorHost.isStarted && !SessionState.hdr && SessionPrefs.zeroCopy(this, SessionState.mode)

    private fun bitmapHasPicture(bitmap: android.graphics.Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        var lit = 0
        for (i in 0 until 64) {
            val c = bitmap.getPixel((w * (i % 8 + 1)) / 9, (h * (i / 8 + 1)) / 9)
            if (android.graphics.Color.red(c) + android.graphics.Color.green(c) + android.graphics.Color.blue(c) > 24) lit++
        }
        return lit >= 3
    }

    /** Saves the session to storage: its picture is taken first, to freeze over while the save runs and to show for it later. */
    private fun freezeSession() {
        if (freezing || SessionState.savingSnapshot || !SessionState.running) return
        freezeAtSaveCount = SessionState.snapshotSaves
        drawerOpen = false
        pausedFrame = null
        val session = SessionState.sessionId
        var asked = false
        // The game's own display (glasses, bottom screen) is captured for the saved picture only.
        var external: android.graphics.Bitmap? = null
        // A game on its own display layer is not in the surface a capture copies: composed into it for the picture.
        holdComposedOutput(true)
        val begin = Runnable {
            if (!asked) {
                asked = true
                // the game goes back to its own layer only once the card covers it: sooner, the emptied surface shows for a frame
                // released once the card has lifted over the whole screen; the fallback covers a capture that never came
                // an earlier attempt's hold still standing is given up here: this attempt took its own above
                releaseFreezeHold()
                freezeHold = true
                val attempt = ++freezeHoldAttempt
                uiHandler.postDelayed({ releaseFreezeHold(attempt) }, FREEZE_HOLD_MS)
                val shown = pausedFrame?.image?.asAndroidBitmap()
                val picture = shown ?: external
                rememberFrozenCard()
                Thread({
                    com.droiddeck.launcher.session.SessionSnapshots.pendingFrame = picture?.let { full ->
                        runCatching {
                            val scale = minOf(1f, PAUSED_FRAME_MAX_EDGE / maxOf(full.width, full.height).toFloat())
                            val bitmap = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(
                                full, maxOf(1, (full.width * scale).toInt()), maxOf(1, (full.height * scale).toInt()), true,
                            ) else full
                            java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
                                .also { if (bitmap !== full) bitmap.recycle() }
                        }.getOrNull()
                    }
                    if (picture != null && picture !== shown) picture.recycle()
                    uiHandler.post {
                        // only for the session the freeze was asked in, and only while it can still be saved
                        if (SessionState.running && SessionState.sessionId == session && SessionState.snapshotsOn &&
                            !SessionState.savingSnapshot) SessionService.saveNow(this)
                        else {
                            com.droiddeck.launcher.session.SessionSnapshots.pendingFrame = null
                            freezeAtSaveCount = null
                        }
                    }
                }, "snapshot-frame").start()
            }
        }
        uiHandler.postDelayed({
            if (asked) return@postDelayed
            if (glassesOutputActive || bottomOutputActive) copyGameFrame { bitmap ->
                if (asked) bitmap?.recycle() else external = bitmap
                uiHandler.post(begin)
            } else capturePausedFrame(manual = true) { uiHandler.post(begin) }
        }, FREEZE_COMPOSE_MS)
        uiHandler.postDelayed(begin, FREEZE_FRAME_WAIT_MS)
    }

    /** Where the frozen card will stand as this window closes, for the launcher to drop it into its tile from there. */
    private fun rememberFrozenCard() {
        val frame = pausedFrame ?: run {
            com.droiddeck.launcher.ui.FrozenHandoff.cardLeft(null, null)
            return
        }
        val w = window.decorView.width.toFloat().coerceAtLeast(1f)
        val h = window.decorView.height.toFloat().coerceAtLeast(1f)
        val b = frame.bounds
        val k = com.droiddeck.launcher.ui.FROST_CARD_SCALE
        val cx = (b.left + b.right) / 2f
        val cy = (b.top + b.bottom) / 2f
        val halfW = b.width() * k / 2f
        val halfH = b.height() * k / 2f
        com.droiddeck.launcher.ui.FrozenHandoff.cardLeft(frame.image, androidx.compose.ui.geometry.Rect((cx - halfW) / w, (cy - halfH) / h, (cx + halfW) / w, (cy + halfH) / h))
    }

    private fun requestPausedFrame() {
        if (pausedFrame != null) return
        pausedFrameWanted = true
        if (resumed && surfaceW > 0) capturePausedFrame()
    }

    private fun pipBounds(): android.graphics.Rect {
        val rect = android.graphics.Rect()
        if (!::surfaceView.isInitialized || !surfaceView.getGlobalVisibleRect(rect)) return rect
        val (w, h) = SessionState.outputSize
        if (w <= 0 || h <= 0) return rect
        val scale = minOf(rect.width().toFloat() / w, rect.height().toFloat() / h)
        val fittedW = (w * scale).toInt()
        val fittedH = (h * scale).toInt()
        rect.inset((rect.width() - fittedW) / 2, (rect.height() - fittedH) / 2)
        return rect
    }

    private fun showPipUi(show: Boolean) {
        pipUi = show
        updateKeyboardRoute()
        if (!show) retryFieldKeyboard(hasWindowFocus())
        if (show) {
            if (::hud.isInitialized) hud.setHidden(true)
            drawerOpen = false
            pcKeyboardForField = false
            pcKeyboardOpen = false
            achievementsOpen = false
            backTaps.cancel()
            releaseDrawerDirection()
            onScreenControls?.releaseAll()
            bottomInputControls?.releaseAll()
            releasePads()
            touchpad.cancel()
            scrollTouch.cancel()
            directTouchHold.cancel()
            twoFingerGestures.cancel()
            cancelPen()
            guestKeysDown.toList().forEach { sendGuestKey(it, false) }
            clearHeldKeys()
            heldButtons.clear()
            hidePrimaryKeyboard()
            sessionClipboard.stop()
            sessionTextInput.stop()
            padMotion?.stop()
            cursorVisible = false
            closeSecondScreen(reset = false)
            onScreenControls?.visibility = View.GONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (CompositorHost.isStarted) {
                WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                listOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE).forEach {
                    heldButtons.set(1, it, false)
                }
                applyGameAlignment()
            }
        } else if (!isFinishing && !isDestroyed) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            updateOnScreenControls()
            if (resumed) { sessionClipboard.start(); sessionTextInput.start(); updatePadMotion() }
            if (started) {
                settleDualScreenControls()
                refreshSecondScreenDisplays()
            }
            if (CompositorHost.isStarted) applyFrameGen()
        }
    }

    override fun onUserLeaveHint() {
        if (::pip.isInitialized) pip.leaving()
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (::pip.isInitialized) pip.changed(inPip)
        if (!inPip && surfaceW > 0) resizeOutputForWindow(surfaceW, surfaceH)
        applyUnfoldedControls()
        updateGlassesScreen()
        updateBottomGame()
    }

    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (::pip.isInitialized && (requestCode >= 0 || intent.component?.packageName == packageName ||
                intent.action in setOf(Intent.ACTION_CHOOSER, Intent.ACTION_SEND, Intent.ACTION_OPEN_DOCUMENT,
                    Intent.ACTION_GET_CONTENT, "android.settings.PICTURE_IN_PICTURE_SETTINGS"))) pip.background()
        super.startActivityForResult(intent, requestCode, options)
    }


    override fun onStart() {
        super.onStart()
        if (runtimeRemovalBlocked) return
        started = true
        if (::hud.isInitialized) hud.setBackgrounded(false)
        refreshActivityDisplayId()
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        com.droiddeck.launcher.input.DualScreen.watchTaken(bottomScreenListener)
        for (name in arrayOf("peak_refresh_rate", "min_refresh_rate")) {
            contentResolver.registerContentObserver(android.provider.Settings.System.getUriFor(name), false, refreshSettingObserver)
        }
        if (panelHold.reset()) {
            uiHandler.removeCallbacks(panelHeldRetry)
            applyOutputPacing()
        }
        reconcileDock(shownOnDisplayId)
        settleDualScreenControls()
        refreshSecondScreenDisplays()
        if (secondScreenMode != SecondScreenMode.NONE) {
            if (secondScreenPresentation == null) showSecondScreen(secondScreenMode)
            if (com.droiddeck.launcher.input.DualScreen.menuReturnsOnStart(openingPanel(), SessionState.bottomMenu, menuShownOnBottom())) pinDockedMenu()
            SessionState.bottomMenu = false
        } else {
            if (SessionState.bottomMenu && !menuShownOnBottom()) pinDockedMenu()
            SessionState.bottomMenu = false
            if (!menuShownOnBottom()) openDualScreenControls()
        }
        startedScreens++
        SessionService.setActivityVisible(this, true, sessionActivityDisplayId)
        Glasses.rescan()
        updateGlassesScreen()
        updateBottomGame()
        updateHandCamera()
    }

    override fun onStop() {
        if (runtimeRemovalBlocked) { super.onStop(); return }
        started = false
        if (::hud.isInitialized) hud.setBackgrounded(true)
        updateHandCamera()
        displayManager.unregisterDisplayListener(displayListener)
        com.droiddeck.launcher.input.DualScreen.unwatchTaken(bottomScreenListener)
        contentResolver.unregisterContentObserver(refreshSettingObserver)
        // Closing the presentation removes the docked Agent page and unregisters its picker.
        if (com.droiddeck.launcher.session.SessionVisibilityPolicy.shouldCloseSecondScreenOnStop(
                screenOff = screenIsOff(),
                dockedDrawerOpen = menuShownOnBottom(),
                attachmentPickerOpen = com.droiddeck.launcher.agent.AgentAttachments.picking,
            )
        ) closeSecondScreen(reset = false)
        sessionTextInput.stop()
        startedScreens = (startedScreens - 1).coerceAtLeast(0)
        updateGlassesScreen()
        updateBottomGame()
        if (startedScreens == 0 && !gameOnMonitor()) SessionService.setActivityVisible(this, false, sessionActivityDisplayId)
        super.onStop()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.action == SessionService.ACTION_AGENT_START) {
            if (SessionState.running || SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
                Log.w(TAG, "ignoring agent start while session phase is ${SessionState.phase}")
                return
            }
            relaunch(android.content.Intent(intent).setClass(this, SessionActivity::class.java))
            return
        }
        if (this.intent.getBooleanExtra(EXTRA_RETURN_HOME, false)) intent.putExtra(EXTRA_RETURN_HOME, true)
        if (!intent.hasExtra(EXTRA_LINK_TASK)) intent.putExtra(EXTRA_LINK_TASK, this.intent.getIntExtra(EXTRA_LINK_TASK, -1))
        setIntent(intent)
        if (::pip.isInitialized) pip.refresh(true)
        if (intent.getBooleanExtra(EXTRA_STEAMVR, false) && SessionState.mode == SessionService.MODE_STEAM) requestSteamVr()
        if (intent.action == SessionService.ACTION_HOME_GUIDE) {
            handleHomeGuideIntent(intent)
        } else if (intent.action == SessionService.ACTION_RESUME) {
            intent.action = null
            SessionService.resume(this)
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post { deliverLocaleSaveResult() }
        com.droiddeck.launcher.agent.AgentDrawer.attach(agentDrawerHost)
        SessionState.freezeScreen = { uiHandler.post { freezeSession() } }
        com.droiddeck.launcher.agent.AgentAttachments.picking = false
        drawerGameInventoryRevision++
        com.droiddeck.launcher.input.SystemKeyCapture.attach(this, ::systemKeysToGuest) { event ->
            com.droiddeck.launcher.input.GuestKeys.send(event) { code, down -> sendGuestKey(code, down, 8) }
        }
        if (refreshActivityDisplayId() && started) {
            SessionService.setActivityDisplay(this, sessionActivityDisplayId)
        }
        if (CompositorHost.isStarted) applyFrameGen(force = true)
        applyFollowOrientation(resources.configuration)
        uiHandler.removeCallbacks(questSteamVrRequest)
        if (com.droiddeck.launcher.session.QuestExperimental.isSupported()) uiHandler.post(questSteamVrRequest)
        if (runtimeRemovalBlocked) return
        sessionFullscreenMode = SessionPrefs.sessionFullscreenMode(this)
        if (!pipUi && !isInPictureInPictureMode) applySessionFullscreen()
        if (!SessionState.suspended) pausedFrame = null
        com.droiddeck.launcher.ui.Motion.refresh(this)
        liveInstance = java.lang.ref.WeakReference(this)
        drawerGameLocaleSaving = localeSaveInFlight
        refreshHomeApp()
        if (intent?.action == SessionService.ACTION_RESUME) {
            intent.action = null
            SessionService.resume(this)
        }
        (getSystemService(INPUT_SERVICE) as? InputManager)
            ?.registerInputDeviceListener(deviceListener, Handler(Looper.getMainLooper()))
        padConnected = controllerConnected()
        padBridge?.setStickDeadZone(stickDeadZone())
        refreshSecondScreenDisplays()
        if (padBridge?.resumeDiscovery() == false && SessionState.guestPid > 1) padBridge?.syncConnectedControllers()
        joyConVr?.refresh()
        onScreenControls?.reload()
        controllerSettings = ControllerPrefs.read(this)
        applyOnScreenOpacity()
        resumed = true
        boostGpuClock(panelOverGame)
        updateKeyboardRoute()
        retryFieldKeyboard(hasWindowFocus())
        updateDesktopKeyboardButton()
        com.droiddeck.launcher.input.HomeButtonShortcuts.attach(this,
            enabled = {
                resumed && window.decorView.hasWindowFocus() && !ended && !drawerOpen && !pcKeyboardOpen &&
                    !achievementsOpen && !gestureSettingsOpen && !inputSettingsOpen && !pipUi && SessionState.running && !SessionState.suspended &&
                    SessionState.mode == SessionService.MODE_STEAM && padBridge != null
            },
            setPressed = { padBridge?.setHomeGuidePressed(it) },
            onCancel = { padBridge?.cancelHomeGuide() },
        )
        updatePointerCapture()
        if (!pipUi) { sessionClipboard.start(); sessionTextInput.start() }
        updatePadMotion()
        ControllerPrefs.prefs(this).registerOnSharedPreferenceChangeListener(shortcutPrefListener)
        SessionPrefs.sessionPrefs(this).registerOnSharedPreferenceChangeListener(screenEffectsProfilePrefListener)
        SessionPrefs.sessionPrefs(this).registerOnSharedPreferenceChangeListener(hdrPrefListener)
        SessionPrefs.sessionPrefs(this).registerOnSharedPreferenceChangeListener(suspendPrefListener)
        observedScreenEffectsProfileId = SessionPrefs.activeScreenEffectsProfileId(this)
        readPrefs()
        observedScreenEffectsProfileId = SessionPrefs.activeScreenEffectsProfileId(this)
        if (CompositorHost.isStarted) {
            syncActiveScreenEffectsProfile()
        } else if (screenEffectsTarget == SCREEN_EFFECTS_TARGET_AUTO) {
            effects = SessionPrefs.screenEffects(this, observedScreenEffectsProfileId)
            upscaler = SessionPrefs.screenEffectsUpscaler(this, observedScreenEffectsProfileId)
        }
        if (screenEffectsTarget != SCREEN_EFFECTS_TARGET_AUTO) {
            val editorProfileId = screenEffectsProfileIdForTarget(screenEffectsTarget)
            effects = SessionPrefs.screenEffects(this, editorProfileId)
            upscaler = SessionPrefs.screenEffectsUpscaler(this, editorProfileId)
        }
        refreshInputProfile()
        refreshControls()
        if (::pip.isInitialized) pip.resumed()
        if (CompositorHost.isStarted) applyFrameGen()
        if ((cursorVisible || mouseOwnsCursor) && !pointerLocked) {
            uiHandler.removeCallbacks(cursorResync)
            uiHandler.postDelayed(cursorResync, if (mouseOwnsCursor) CURSOR_RESYNC_ACTIVE_MS else CURSOR_RESYNC_IDLE_MS)
        }
        SessionPrefs.sessionPrefs(this).registerOnSharedPreferenceChangeListener(cardboardPrefListener)
        if (!inputSettingsOpen && !gestureSettingsOpen && !achievementsOpen && !pcKeyboardOpen) reopenAuraSessionMenu()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        topResumed = isTopResumedActivity
        uiHandler.removeCallbacks(topBackRetry)
        takeTopBack()
        if (!isTopResumedActivity) focusLeftForOtherDisplay()
        if (!isTopResumedActivity) otherAppTookFocus()
        else {
            uiHandler.removeCallbacks(otherAppReclaim)
            // Back in front after leaving an app its focus: the next touch there starts a fresh wait.
            if (otherAppBackedOff) {
                otherAppBackedOff = false
                otherAppReclaimedAt = 0L
            }
        }
        updateKeepTop()
    }

    /** Raised only while the session's activity holds the focus, since that is when it can take the audio focus for the first display. */
    private fun updateKeepTop() {
        val keepTop = com.droiddeck.launcher.session.KeepTopActivity
        if (!started || !resumed || ended || pipUi || isInPictureInPictureMode || isFinishing || runtimeRemovalBlocked) {
            keepTop.end()
            return
        }
        val page = secondScreenPresentation
        if (page?.isShowing != true) {
            keepTop.release()
            keepTopShownAt = 0L
            return
        }
        keepTop.releaseUnless(page.display.displayId)
        if (topResumed && keepTop.holdAudioFocus(applicationContext) && keepTop.show(applicationContext, page.display.displayId)) {
            keepTopShownAt = SystemClock.uptimeMillis()
        }
    }

    private fun takeTopBack() {
        if (topResumed || !resumed || pipUi || (!SessionState.running && !com.droiddeck.launcher.session.KeepTopActivity.up) ||
            com.droiddeck.launcher.ui.SessionTyping.focused) return
        val wait = topTakenBackAt + 250L - SystemClock.uptimeMillis()
        if (wait > 0) {
            uiHandler.postDelayed(topBackRetry, wait)
            return
        }
        // The guard's own start takes the focus without a touch, even under the docked menu. A touch on the page
        // (the terminal) is answered by focusLeftForOtherDisplay instead, and a guard that has gone takes nothing.
        val now = SystemClock.uptimeMillis()
        val keepTop = com.droiddeck.launcher.session.KeepTopActivity
        // In split screen the focus can go to the app beside the session, and an app just opened from the menu was
        // chosen; only a memory stall answers those.
        val chosen = isInMultiWindowMode || now - menuAppLaunchedAt < FOCUS_RECLAIM_WINDOW_MS
        val startWindow = !chosen && now - keepTopShownAt < KEEP_TOP_START_MS && now - otherDisplayTouchedAt >= FOCUS_RECLAIM_WINDOW_MS
        val pressed = com.droiddeck.launcher.core.MemoryStall.now() || (!chosen && bottomPageCovers())
        // Android takes the focus for the guard before its onCreate runs here; only a guard that exists counts.
        if (!pressed && startWindow && keepTop.up && !keepTop.created) {
            uiHandler.postDelayed(topBackRetry, 50L)
            return
        }
        if (!pressed && !(startWindow && keepTop.created)) return
        keepTopShownAt = 0L
        Log.i(TAG, "the other display took the focus; taking it back")
        topTakenBackAt = SystemClock.uptimeMillis()
        com.droiddeck.launcher.ui.DualScreenPanel.moveTaskToFront(this, taskId)
    }

    /**
     * The page on the other display lies over every activity there, so only a touch on the page itself moves the
     * focus there on purpose (answered by [pageTouched]). Any other move is Android restarting that display's
     * launcher after lmkd killed it: on the Thor the focus goes 35 ms after the kill, with no PSI stall to show for
     * it, and the session at 50 is killed 100 to 200 ms later.
     */
    private fun bottomPageCovers() = secondScreenPresentation?.isShowing == true && !menuShownOnBottom() &&
        SystemClock.uptimeMillis() - otherDisplayTouchedAt >= FOCUS_RECLAIM_WINDOW_MS

    override fun onPause() {
        SessionState.freezeScreen = null
        uiHandler.removeCallbacks(questSteamVrRequest)
        questRetryDialog?.dismiss()
        uiHandler.removeCallbacks(topBackRetry)
        cancelFocusReclaim()
        departureCleanup()
        com.droiddeck.launcher.session.KeepTopActivity.end()
        super.onPause()
    }

    private var questRetryDialog: android.app.AlertDialog? = null
    private var questMenuCheck: Long? = null
    private val questSteamVrRequest = object : Runnable {
        private val mailbox = com.droiddeck.launcher.session.QuestSteamVrLaunch
        private var checking = false

        private fun eligible() = resumed && !ended && !isFinishing && !isDestroyed && SessionState.running &&
            !SessionState.stopRequested && SessionState.mode == SessionService.MODE_STEAM

        override fun run() {
            uiHandler.postDelayed(this, 1000)
            val session = SessionState.sessionId ?: return
            if (checking || questMenuCheck == steamVrRequestGeneration || !eligible()) return
            questRetryDialog?.let { dialog ->
                if (mailbox.pendingRetry(this@SessionActivity) == null) dialog.dismiss()
                return
            }
            if (mailbox.takeInterruption(this@SessionActivity)) {
                Toast.makeText(this@SessionActivity, R.string.steamvr_start_interrupted, Toast.LENGTH_LONG).show()
            }
            val offer = mailbox.pendingRetry(this@SessionActivity)
            if (questInstallingFor != offer?.first) questInstallingFor = null
            if (offer != null) {
                val (retry, message) = offer
                if (questInstallingFor == retry) {
                    if (steamVrStatus == SteamVr.Status.INSTALLING) return
                    questInstallingFor = null
                    if (mailbox.opensDirectly(steamVrStatus)) {
                        checkRequest(session, retry)
                        return
                    }
                }
                questRetryDialog = android.app.AlertDialog.Builder(this@SessionActivity)
                    .setTitle(R.string.steamvr_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.store_try_again) { _, _ ->
                        if (session == SessionState.sessionId && eligible()) checkRequest(session, retry)
                    }
                    .setNegativeButton(R.string.common_cancel) { _, _ -> mailbox.cancelRetry(retry) }
                    .setOnCancelListener { mailbox.cancelRetry(retry) }
                    .setOnDismissListener { questRetryDialog = null }
                    .show()
            } else if (mailbox.hasRequest(this@SessionActivity)) checkRequest(session, null)
        }

        private fun checkRequest(session: String, retry: Long?) {
            checking = true
            val generation = steamVrRequestGeneration
            checkQuestHelper(library = true) { helper, status ->
                checking = false
                if (session != SessionState.sessionId || generation != steamVrRequestGeneration || !eligible()) return@checkQuestHelper
                mailbox.takeRequest(this@SessionActivity, helper, retry)?.let { stamp ->
                    if (!mailbox.opensDirectly(status)) {
                        mailbox.receiverChecked(stamp, ready = false)
                        if (status == SteamVr.Status.NOT_INSTALLED || status == SteamVr.Status.INSTALLING) {
                            questInstallingFor = stamp
                            steamVrStatus = SteamVr.Status.INSTALLING
                            if (status == SteamVr.Status.NOT_INSTALLED) {
                                Toast.makeText(this@SessionActivity, R.string.cardboard_steamvr_installing, Toast.LENGTH_LONG).show()
                                steamVrAction("install")
                            }
                        }
                        return@checkQuestHelper
                    }
                    auraMenuPresentation?.close()
                    try {
                        launchQuestXr(stamp)
                    } catch (e: android.content.ActivityNotFoundException) {
                        Log.w(TAG, "Quest activity unavailable", e)
                        mailbox.receiverChecked(stamp, ready = false)
                    }
                }
            }
        }
    }

    private fun checkQuestHelper(library: Boolean = false, done: (SteamVr.QuestHelper, SteamVr.Status?) -> Unit) {
        val app = applicationContext
        steamVrWorker.execute {
            val helper = SteamVr.questHelper(app)
            val status = if (library && helper == SteamVr.QuestHelper.READY) SteamVr.status(app) else null
            uiHandler.post { done(helper, status) }
        }
    }

    private fun departureCleanup() {
        com.droiddeck.launcher.input.SystemKeyCapture.detach(this)
        com.droiddeck.launcher.input.HomeButtonShortcuts.detach(this)
        if (runtimeRemovalBlocked) return
        physicalShortcuts.clear()
        backQamInput.cancel()
        backTaps.cancel()
        mouseBackInput.cancel()
        capturePausedFrame()
        padBridge?.setInputEnabled(false)
        sessionClipboard.stop()
        if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
        if (::touchpad.isInitialized) touchpad.cancel()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        if (::twoFingerGestures.isInitialized) twoFingerGestures.cancel()
        cancelPen(releaseKey = true)
        uiHandler.removeCallbacks(clearRecognizedGesture)
        uiHandler.removeCallbacks(cursorResync)
        val screenOff = screenIsOff()
        if (!screenOff) {
            gestureSettingsOpen = false
            inputSettingsOpen = false
        }
        releasePads()
        clearHeldKeys()
        heldButtons.clear()
        if (!screenOff) {
            val menuUp = menuShownOnBottom()
            if (!com.droiddeck.launcher.agent.AgentAttachments.picking) drawerOpen = false
            if (menuUp) SessionState.bottomMenu = true
            pcKeyboardForField = false
            pcKeyboardOpen = false
            achievementsOpen = false
        }
        (getSystemService(INPUT_SERVICE) as? InputManager)?.unregisterInputDeviceListener(deviceListener)
        padBridge?.pauseDiscovery()
        releaseDrawerDirection()
        onScreenControls?.releaseAll()
        bottomInputControls?.releaseAll()
        if (::scrollTouch.isInitialized) scrollTouch.cancel()
        if (::padMouse.isInitialized) padMouse.reset()
        resumed = false
        refreshAirTriggers()
        boostGpuClock(false)
        updateKeyboardRoute()
        updatePointerCapture()
        updatePadMotion()
        val pendingKeyboard = pendingFieldKeyboard
        hidePrimaryKeyboard()
        pendingFieldKeyboard = pendingKeyboard
        SessionPrefs.sessionPrefs(this).unregisterOnSharedPreferenceChangeListener(cardboardPrefListener)
        SessionPrefs.sessionPrefs(this).unregisterOnSharedPreferenceChangeListener(hdrPrefListener)
        SessionPrefs.sessionPrefs(this).unregisterOnSharedPreferenceChangeListener(suspendPrefListener)
        SessionPrefs.sessionPrefs(this).unregisterOnSharedPreferenceChangeListener(screenEffectsProfilePrefListener)
        ControllerPrefs.prefs(this).unregisterOnSharedPreferenceChangeListener(shortcutPrefListener)
        updateHeadTracker()
    }

    private fun requestSteamVr() {
        SessionState.steamVr = true
        steamVrAutoTried = false
        steamVrInstallTried = false
    }

    private fun launchQuestXr(requestedAtNs: Long) {
        startActivity(android.content.Intent(this, QuestXrActivity::class.java).putExtra(SteamVr.XR_REQUEST_NS, requestedAtNs))
    }

    private fun steamVrAction(action: String, requestedAtNs: Long = SystemClock.elapsedRealtimeNanos()) {
        if (action == "stop") pendingXrStartNs = 0L
        if (action == "start" || action == "stop") {
            auraMenuPresentation?.close()
            if (com.droiddeck.launcher.session.QuestExperimental.isSupported()) {
                com.droiddeck.launcher.session.QuestSteamVrLaunch.menuRequest(requestedAtNs, starting = action == "start")
                questInstallingFor = null
                questRetryDialog?.dismiss()
            }
        }
        if (action == "start" && com.droiddeck.launcher.session.QuestExperimental.isSupported()) {
            val session = SessionState.sessionId ?: return
            val generation = ++steamVrRequestGeneration
            questMenuCheck = generation
            checkQuestHelper { helper, _ ->
                if (questMenuCheck == generation) questMenuCheck = null
                if (session != SessionState.sessionId || generation != steamVrRequestGeneration ||
                    ended || isFinishing || isDestroyed || !SessionState.running || SessionState.stopRequested) return@checkQuestHelper
                if (!resumed) {
                    com.droiddeck.launcher.session.QuestSteamVrLaunch.menuStartInterrupted(requestedAtNs)
                    return@checkQuestHelper
                }
                if (helper == SteamVr.QuestHelper.READY && xrAgentReady()) {
                    try {
                        launchQuestXr(requestedAtNs)
                    } catch (e: android.content.ActivityNotFoundException) {
                        Log.w(TAG, "Quest activity unavailable", e)
                        Toast.makeText(this, R.string.steamvr_start_interrupted, Toast.LENGTH_LONG).show()
                    }
                } else if (helper != SteamVr.QuestHelper.READY) Toast.makeText(this, helper.message, Toast.LENGTH_LONG).show()
            }
            return
        }
        if (action == "start" && com.droiddeck.launcher.xr.XrPlatform.current(this) == com.droiddeck.xr.XrPlatform.ANDROID_XR) {
            val readiness = com.droiddeck.launcher.xr.AndroidXrEntry.readiness(this)
            if (readiness.canProbe) {
                val permission = "android.permission.HAND_TRACKING"
                if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    if (!xrAgentReady()) return
                    pendingXrStartNs = requestedAtNs
                    xrHandPermission.launch(permission)
                } else launchAndroidXr(requestedAtNs)
            } else {
                Log.i(TAG, "Android XR launch blocked: $readiness")
                Toast.makeText(this, R.string.android_xr_not_ready, Toast.LENGTH_LONG).show()
            }
            return
        }
        val request = ++steamVrRequestGeneration
        val session = SessionState.sessionId
        fun currentRequest() = request == steamVrRequestGeneration && session == SessionState.sessionId && !isDestroyed && !ended
        if (action == "start") {
            SessionState.steamVr = true
            steamVrAutoTried = true
        }
        if (action == "stop") {
            SessionState.steamVr = false
            Glasses.cancelSteamVrStart()
            AndroidXrActivity.stopAuraSession(session)
        }
        val glassesAction = glasses.present
        if (!glassesAction && action == "start") {
            switchPictureForSteamVr()
            steamVrSeenRunning = false
        }
        if (!glassesAction && action == "stop") restoreSteamVrPicture()
        if (action == "install") steamVrStatus = SteamVr.Status.INSTALLING
        val app = applicationContext
        runSteamVrAction(action, ::currentRequest) {
            if (session == null) return@runSteamVrAction
            SteamVr.runMenu(session, SystemClock::elapsedRealtime,
                attempt = { SteamVr.menuAction(app, action, requestedAtNs, session) },
                pending = {
                    uiHandler.post {
                        if (session == SessionState.sessionId && request == steamVrRequestGeneration) {
                            val label = app.getString(R.string.glasses_phone_stop_steamvr)
                            Toast.makeText(app, "$label · ${app.getString(R.string.common_working)}", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                enqueueRetry = { retry -> uiHandler.postDelayed({ steamVrWorker.execute(retry) }, 500L) },
            ) { result ->
                val ok = result == SteamVr.MenuResult.DONE
                val now = SteamVr.status(app)
                if (!ok) Log.w(TAG, "SteamVR $action returned $result, status after request: $now")
                uiHandler.post {
                    if (!ok && session == SessionState.sessionId && request == steamVrRequestGeneration) {
                        Toast.makeText(app, SteamVr.menuFailureMessage(action, now, result), Toast.LENGTH_LONG).show()
                    }
                    if (!currentRequest()) return@post
                    if (!ok && now != SteamVr.Status.RUNNING) {
                        Glasses.cancelSteamVrStart()
                        if (!glassesAction && action == "start") restoreSteamVrPicture()
                    }
                    onSteamVrStatus(now)
                }
            }
        }
    }

    private fun runSteamVrAction(action: String, currentRequest: () -> Boolean, run: () -> Unit) {
        if (action != "start") {
            steamVrWorker.execute(run)
            return
        }
        Glasses.prepareSteamVrStart {
            uiHandler.post {
                if (SessionState.steamVr && currentRequest()) steamVrWorker.execute {
                    if (SessionState.steamVr && currentRequest()) run()
                }
            }
        }
    }

    private fun switchPictureForSteamVr() {
        if (cardboard.source != Cardboard.SOURCE_SBS) {
            SessionPrefs.setCardboardSourceBeforeSteamVr(this, cardboard.source)
            val c = cardboard.copy(source = Cardboard.SOURCE_SBS)
            SessionPrefs.setCardboard(this, c)
            applyCardboard(c)
        }
        steamVrSwitchedPicture = SessionPrefs.cardboardSourceBeforeSteamVr(this) >= 0
    }

    private fun usesSpatialControllers() =
        GlassesRendering.usesGlasses(glasses, glassesScreen != null, steamVrStatus == SteamVr.Status.RUNNING) &&
            glasses.usesSpatialControllers(glassesSettings)

    private fun updateJoyConTracking() {
        joyConVr?.setActive(steamVrStatus == SteamVr.Status.RUNNING &&
            (ControllerPrefs.joyConVr(this) ||
                (usesSpatialControllers() && glassesSettings.joyConTracking)))
    }

    private fun updateHandCamera() {
        val joyCons = joyConVr?.holding == true
        val bare = !joyCons && !controllerConnected()
        val want = started && steamVrStatus == SteamVr.Status.RUNNING && (joyCons || bare) &&
            !usesSpatialControllers() &&
            com.droiddeck.launcher.handtracking.HandTracking.wanted(this)
        handCamera?.bareHands = bare
        if (want == (handCamera != null)) return
        if (want) {
            handCamera = com.droiddeck.launcher.handtracking.HandCamera(this,
                File(filesDir, ".wayland-rt/${com.droiddeck.launcher.handtracking.HandCameraShm.FILE}"), preview = false)
                .also {
                    it.bareHands = bare
                    it.start(com.droiddeck.launcher.handtracking.HandTracking.settings.value.side)
                }
        } else {
            handCamera?.stop()
            handCamera = null
        }
    }

    private fun controllerConnected(): Boolean = InputDevice.getDeviceIds().any { id ->
        joyConVr?.owns(id) != true && com.droiddeck.launcher.input.PadBridge.isFromController(InputDevice.getDevice(id))
    }

    private fun onSteamVrStatus(now: SteamVr.Status) {
        if (ended || isDestroyed) return
        val was = steamVrStatus
        steamVrStatus = now
        updateJoyConTracking()
        updateHandCamera()
        autoStartSteamVr(now)
        if ((was == SteamVr.Status.RUNNING) != (now == SteamVr.Status.RUNNING)) applyCardboard(cardboard)
        if (now != SteamVr.Status.UNAVAILABLE) Glasses.setVrActive(now == SteamVr.Status.RUNNING)
        if (glasses.present) onGlassesSteamVr(now)
        if (GlassesRendering.usesGlasses(glasses, glassesScreen != null, now == SteamVr.Status.RUNNING)) {
            return
        }
        if (now == SteamVr.Status.RUNNING && cardboard.enabled && !steamVrSwitchedPicture &&
            cardboard.source != Cardboard.SOURCE_SBS) {
            switchPictureForSteamVr()
            steamVrSeenRunning = true
        }
        if (!steamVrSwitchedPicture) return
        if (now == SteamVr.Status.RUNNING) steamVrSeenRunning = true
        else if (steamVrSeenRunning && now != SteamVr.Status.UNAVAILABLE) restoreSteamVrPicture()
    }

    private fun restoreSteamVrPicture() {
        val before = SessionPrefs.cardboardSourceBeforeSteamVr(this)
        SessionPrefs.setCardboardSourceBeforeSteamVr(this, -1)
        steamVrSwitchedPicture = false
        steamVrSeenRunning = false
        if (before < 0 || cardboard.source == before) return
        val c = cardboard.copy(source = before)
        SessionPrefs.setCardboard(this, c)
        applyCardboard(c)
    }

    private fun applyCardboard(c: Cardboard) {
        val was = activeCardboard
        cardboard = c
        val e = effectiveCardboard(c)
        activeCardboard = e
        applyGameAlignment()
        applyNotchInset()
        if (CompositorHost.isStarted) pushCardboard(e)
        if (e.enabled && !was.enabled) headTracker?.recenter()
        updateHeadTracker()
    }

    private fun pushCardboard(c: Cardboard) {
        val fov = when {
            c.viewer != Cardboard.Viewer.VITURE.id -> 0f
            c.source == Cardboard.SOURCE_SBS || c.source == Cardboard.SOURCE_VR -> glassesSettings.vrFovDeg.toFloat()
            else -> glasses.verticalFovDeg
        }
        panelSizeMm().let { (w, h) -> c.push(w, h, fov, refreshHz()) }
    }

    private fun effectiveCardboard(c: Cardboard): Cardboard = GlassesRendering.cardboard(
        base = c,
        settings = glassesSettings,
        state = glasses,
        outputActive = glassesScreen != null,
        steamVrRunning = steamVrStatus == SteamVr.Status.RUNNING,
    )

    private fun updateHeadTracker() {
        val onGlasses = GlassesRendering.usesGlasses(glasses, glassesScreen != null,
            steamVrStatus == SteamVr.Status.RUNNING)
        SpatialTracking.setOutputUsesGlasses(onGlasses && !ended)
        val c = activeCardboard
        val centerView = onGlasses && c.source == Cardboard.SOURCE_SCREEN
        val want = !ended && (resumed || (glassesScreen != null && started)) && c.enabled && c.headTracking
        val current = headTracker
        if (current != null && (!want || current.usesGlasses != onGlasses || current.centerView != centerView)) {
            current.stop()
            headTracker = null
        }
        if (want) {
            val t = headTracker ?: HeadTracker(this, glasses = onGlasses, centerView = centerView, ::displayRotation).also { headTracker = it }
            t.start()
        }
        headTracking = headTracker != null
    }

    private fun updateTrackingRecovery() {
        val onGlasses = GlassesRendering.usesGlasses(glasses, glassesScreen != null,
            steamVrStatus == SteamVr.Status.RUNNING)
        val spatialView = onGlasses && SpatialTracking.selected && glassesSettings.positionalTracking &&
            (SessionState.steamVr || steamVrStatus == SteamVr.Status.RUNNING ||
                (glassesOutputActive && glassesSettings.headTracking && glassesSettings.picture3d == com.droiddeck.launcher.glasses.GlassesSettings.PICTURE_SCREEN))
        val active = started && !ended && SessionState.running && !loading.visible && !pipUi && spatialView
        if (active) SpatialTracking.refreshStatus()
        trackingRecovery = TrackingRecovery.forSession(active, glasses.canControl, SpatialTracking.status.value)
        glassesScreen?.trackingRecovery?.update(trackingRecovery, glasses.sbs)
    }

    private fun outputHolder(): SurfaceHolder = glassesScreen?.holder ?: bottomGame?.holder ?: surfaceView.holder

    private fun outputView(): SurfaceView = bottomGame?.takeIf { bottomOutputActive }?.surfaceView ?: surfaceView

    private fun onOutputAttached(holder: SurfaceHolder) {
        if (holder !== outputHolder()) return
        glassesOutputActive = glassesScreen?.holder === holder
        bottomOutputActive = bottomGame?.holder === holder
        updateOnScreenPad()
        updatePointerCapture()
        if (bottomOutputActive) bottomRecoveries = 0
        if (::pip.isInitialized) pip.refresh(true)
        if (CompositorHost.isStarted) WaylandCompositor.nativeSetCursorComposite(glassesOutputActive || bottomOutputActive)
        surfaceView.visibility = if (glassesOutputActive || bottomOutputActive) View.INVISIBLE else View.VISIBLE
        Log.i(TAG, "compositor output attached: " +
            if (glassesOutputActive) "glasses display ${glassesScreen?.display?.displayId}"
            else if (bottomOutputActive) "bottom screen display ${bottomGame?.display?.displayId}" else "phone")
        if (pausedFrameWanted) uiHandler.postDelayed({
            if (pausedFrameWanted && pausedFrame == null && resumed) capturePausedFrame()
        }, PAUSED_FRAME_REDRAW_MS)
    }

    private fun restorePhoneOutput(screen: GlassesScreen) {
        if (glassesScreen !== screen) return
        glassesScreen = null
        glassesOutputActive = false
        surfaceW = 0
        surfaceH = 0
        applyNotchInset()
        CompositorHost.detach(screen.holder.surface)
        surfaceView.visibility = View.VISIBLE
        applyOutputPacing()
        if (surfaceView.holder.surface?.isValid == true) surfaceCreated(surfaceView.holder)
    }

    private fun bottomGameDisplay(displayId: Int = selectedSecondScreenDisplay): Display? {
        if (!::displayManager.isInitialized || SessionPrefs.dualScreenSessionMode(this) == com.droiddeck.launcher.input.DualScreen.MODE_OFF) return null
        return com.droiddeck.launcher.input.DualScreen.selectedSessionDisplay(
            this, displayManager, shownOnDisplayId, displayId,
        )
    }

    /** The screen the game can move to: the selected one, or another attached one when that is gone. */
    private fun swapDisplay(): Display? = bottomGameDisplay()
        ?: if (secondScreenDisplays.any { it.id == selectedSecondScreenDisplay }) null
        else secondScreenDisplays.firstNotNullOfOrNull { bottomGameDisplay(it.id) }

    private fun putGameOnBottom(on: Boolean) {
        if (on && bottomGame == null) {
            val target = swapDisplay()
            if (target == null) {
                android.widget.Toast.makeText(this, R.string.swap_screens_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            if (target.displayId != selectedSecondScreenDisplay) {
                selectedSecondScreenDisplay = target.displayId
                SessionState.secondScreenDisplay = target.displayId
            }
        }
        SessionState.gameOnBottom = on
        gameOnBottom = on
        Log.i(TAG, "game screen: " + if (on) "bottom" else "top")
        updateBottomGame()
    }

    private fun updateBottomGame() {
        if (!::surfaceView.isInitialized) return
        val target = bottomGameDisplay()
        val want = com.droiddeck.launcher.ui.GameScreenSwap.wanted(
            requested = gameOnBottom,
            activityStarted = started && !runtimeRemovalBlocked,
            sessionEnded = ended,
            inPip = pipUi || isInPictureInPictureMode,
            glassesOutput = glassesScreen != null,
            bottomScreenFree = target != null,
            gameOnMonitor = gameOnMonitor() && !runtimeRemovalBlocked,
        )
        val shown = if (want) target else null
        val current = bottomGame
        if (current != null && current.display.displayId == shown?.displayId) return
        if (current != null || shown != null) cancelOutputTouches()
        if (current != null) {
            restoreTopOutput(current)
            runCatching { current.dismiss() }
        }
        if (shown != null) {
            closeSecondScreen(reset = false)
            bottomPalmFilter.reset()
            val screen = com.droiddeck.launcher.ui.BottomGameScreen(this, shown, this, ::onBottomGameTouch, ::onBottomGameHover,
                bottomPalmFilter::dispatch)
            bottomGame = screen
            surfaceW = 0
            surfaceH = 0
            applyNotchInset()
            screen.setOnDismissListener {
                if (bottomGame === screen) {
                    restoreTopOutput(screen)
                    refreshSecondScreenDisplays()
                }
            }
            try {
                screen.show()
            } catch (e: Exception) {
                restoreTopOutput(screen)
                runCatching { screen.dismiss() }
                Log.w(TAG, "could not show the game on ${shown.name}", e)
            }
            if (bottomGame === screen) Log.i(TAG, "requested game output on the bottom screen (display ${shown.displayId})")
        }
        refreshSecondScreenDisplays()
    }

    private fun cancelOutputTouches() {
        cancelTouchGestures()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        if (::twoFingerGestures.isInitialized) twoFingerGestures.cancel()
        if (CompositorHost.isStarted && deliversTouches(routedTouchMode)) WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
    }

    private fun recoverBottomOutput(screen: com.droiddeck.launcher.ui.BottomGameScreen) {
        if (bottomGame !== screen || bottomOutputActive || screen.holder.surface?.isValid == true) return
        Log.i(TAG, "bottom screen surface gone - game back on the top screen")
        restoreTopOutput(screen)
        runCatching { screen.dismiss() }
        refreshSecondScreenDisplays()
        if (started && ++bottomRecoveries <= BOTTOM_RECOVERY_TRIES) uiHandler.postDelayed({ updateBottomGame() }, BOTTOM_RECOVERY_MS)
    }

    private fun restoreTopOutput(screen: com.droiddeck.launcher.ui.BottomGameScreen) {
        if (bottomGame !== screen) return
        bottomGame = null
        bottomOutputActive = false
        if (::pip.isInitialized) pip.refresh(true)
        if (!started && startedScreens == 0) SessionService.setActivityVisible(this, false, sessionActivityDisplayId)
        updateOnScreenPad()
        surfaceW = 0
        surfaceH = 0
        applyNotchInset()
        CompositorHost.detach(screen.holder.surface)
        if (glassesScreen != null) return
        surfaceView.visibility = View.VISIBLE
        applyOutputPacing()
        if (surfaceView.holder.surface?.isValid == true) surfaceCreated(surfaceView.holder)
    }

    private fun onBottomGameHover(event: MotionEvent): Boolean {
        notePalmPen(event)
        val pen = PenStream.penIndex(event)
        if (pipUi || pen < 0) return false
        return when (routePen(event, pen)) {
            PenRouter.Route.TOUCH -> false
            PenRouter.Route.PEN -> {
                notePress(event)
                penSample(event, pen)
                true
            }
            else -> true
        }
    }

    private fun onBottomGameTouch(event: MotionEvent): Boolean {
        if (pipUi) return true
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && PenStream.penIndex(event) < 0) return false
        notePress(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            drawerControllerActive = false
            gestureTouchStreamGate.reset()
        }
        if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.SURFACE, event)) return false
        return handleTouch(event)
    }

    @androidx.compose.runtime.Composable
    private fun SwappedTopPanel() {
        val swapBack = { putGameOnBottom(false) }
        val steam = SessionState.mode == SessionService.MODE_STEAM
        val openMenu = { drawerOpen = true }
        fun bar(title: String?, extras: List<com.droiddeck.launcher.ui.BarExtra> = emptyList(), tabs: com.droiddeck.launcher.ui.BarTabs? = null) =
            com.droiddeck.launcher.ui.BottomBarModel(
                title, openMenu, openMenu, if (steam) ({ tapSteamButton() }) else null, if (steam) ({ tapQam() }) else null,
                extras + listOfNotNull(phoneScreenExtra()) + com.droiddeck.launcher.ui.BarExtra(getString(R.string.swap_screens), icon = R.drawable.ic_bottom_swap, onClick = swapBack),
                tabs = tabs,
            )
        val keyboardExtra = com.droiddeck.launcher.ui.BarExtra(getString(R.string.second_show_keyboard), icon = R.drawable.ic_bottom_keyboard) {
            togglePrimaryKeyboard()
        }
        val profileLayout = secondaryInputLayout
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        ) {
            when {
                secondScreenMode == SecondScreenMode.DESKTOP && com.droiddeck.launcher.session.BottomDesktop.available() ->
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { context ->
                            com.droiddeck.launcher.ui.BottomDesktopPanel(context, openMenu, openMenu,
                                (({ tapSteamButton() }) to ({ tapQam() })).takeIf { steam }, swapBack, fullResolution = true,
                                extras = { listOfNotNull(phoneScreenExtra()) })
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                secondScreenMode.controls && (secondScreenMode != SecondScreenMode.DECK_CONTROLS || SessionState.deckPad) ->
                    androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                        when (secondScreenMode) {
                            SecondScreenMode.KEYBOARD_TRACKPAD ->
                                com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(SecondScreenMode.KEYBOARD_TRACKPAD.label), listOf(keyboardExtra)))
                            SecondScreenMode.DECK_CONTROLS -> com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(SecondScreenMode.DECK_CONTROLS.label),
                                tabs = com.droiddeck.launcher.ui.deckPanelTabs(this@SessionActivity, SessionPrefs.deckPanel(this@SessionActivity), ::selectDeckPanel)))
                            else -> com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(secondScreenMode.label)))
                        }
                        androidx.compose.runtime.key(profileLayout) {
                            androidx.compose.ui.viewinterop.AndroidView(
                                factory = { context -> com.droiddeck.launcher.ui.InputSurfaceView(context, padBridge, profileLayout?.elements.orEmpty(),
                                    surfaceStyle = profileLayout?.style ?: com.droiddeck.launcher.input.InputSurfaceStyle()).also {
                                    it.alpha = onScreenOpacityAlpha()
                                    swappedInputSurface = it
                                } },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                onRelease = { if (swappedInputSurface === it) swappedInputSurface = null },
                            )
                        }
                    }
                secondScreenMode == SecondScreenMode.TERMINAL -> androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                    var terminal by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<com.droiddeck.launcher.ui.SessionTerminalPanel?>(null) }
                    com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(SecondScreenMode.TERMINAL.label), listOf(
                        com.droiddeck.launcher.ui.BarExtra(getString(R.string.drawer_keyboard), icon = R.drawable.ic_bottom_keyboard) { terminal?.showKeyboard() },
                    )))
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { context -> com.droiddeck.launcher.ui.SessionTerminalPanel(context).also { terminal = it } },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
                secondScreenMode.sessionPanel -> androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                    com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(secondScreenMode.label)))
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().weight(1f)) {
                        com.droiddeck.launcher.ui.BottomSessionPanel(secondScreenMode, bottomActions())
                    }
                }
                else -> com.droiddeck.launcher.ui.BottomScreenBar(bar(null))
            }
        }
    }

    private fun glassesOutput(): SessionDisplay.Output? {
        if (glassesScreen == null || glasses.width <= 0 || glasses.height <= 0) return null
        val panel = (if (glasses.sbs) glasses.width / 2 else glasses.width) to glasses.height
        val mode = displayMode()
        val display = com.droiddeck.launcher.session.SessionDisplay
        val choice = SessionPrefs.resolutionChoice(this, mode, panel, nativeSteamDefault = steamSession())
        val output = display.resolveOutput(panel, choice)
        val size = output.size
        val fixed = choice != display.MATCH_SCREEN && !display.isFollow(choice) && display.presetHeight(choice) == null
        return if (fixed) SessionDisplay.Output(display.resolve(panel, minOf(size.first, size.second), SessionPrefs.SHAPE_AUTO)) else output
    }

    private fun onGlassesChanged() {
        val g = glasses
        val s = glassesSettings
        val key = listOf(g.present, g.usable, g.displayId, g.sbs, g.sbs90, g.supports30Hz, g.switching3d, g.canControl, g.width, g.height, g.hz, g.resolutions, g.vrActive, s)
        if (key == glassesKey) return
        glassesKey = key
        updateGlassesScreen()
        applyCardboard(cardboard)
        if (!g.switching3d) {
            if (glassesPresent && !g.present) onGlassesUnplugged()
            glassesPresent = g.present
        }
    }

    private fun onGlassesUnplugged() {
        val hadVr = steamVrAutoTried
        steamVrAutoTried = false
        glasses3dForVr = false
        if (hadVr && !cardboard.enabled) steamVrAction("stop")
    }

    private fun autoStartSteamVr(now: SteamVr.Status) {
        if (auraMenuPresentation != null || questInstallingFor != null) return
        if (now == SteamVr.Status.RUNNING) steamVrAutoTried = true
        val action = SteamVr.autoAction(now, SessionState.steamVr, loading.visible,
            SessionState.mode == SessionService.MODE_STEAM, steamVrAutoTried, steamVrInstallTried) ?: return
        if (action == "start") steamVrAutoTried = true else steamVrInstallTried = true
        Log.i(TAG, "requested SteamVR $action (glasses=${glasses.model}, output=$glassesOutputActive, control=${glasses.canControl})")
        if (action == "install") Toast.makeText(this, R.string.cardboard_steamvr_installing, Toast.LENGTH_LONG).show()
        steamVrAction(action)
    }

    private fun updateGlassesScreen() {
        if (!::surfaceView.isInitialized) return
        val g = glasses
        val want = started && !ended && !isInPictureInPictureMode && !runtimeRemovalBlocked && g.usable && glassesSettings.gameOnGlasses
        val target = if (want) Glasses.glassesDisplay()?.takeIf { it.isValid } else null
        val current = glassesScreen
        if (current != null && current.display.displayId == target?.displayId) {
            current.prefer(Glasses.outputHz(), Glasses.outputResolution())
            applyOutputPacing()
            return
        }
        if (current != null) {
            restorePhoneOutput(current)
            runCatching { current.dismiss() }
        }
        if (target != null) {
            bottomGame?.let { restoreTopOutput(it); runCatching { it.dismiss() } }
            val screen = GlassesScreen(this, target, Glasses.outputHz(), this, Glasses.outputResolution())
            glassesScreen = screen
            applyNotchInset()
            applyOutputPacing()
            surfaceW = 0
            surfaceH = 0
            screen.setOnDismissListener {
                if (glassesScreen === screen) {
                    restorePhoneOutput(screen)
                    refreshSecondScreenDisplays()
                    applyCardboard(cardboard)
                }
            }
            try {
                screen.show()
            } catch (e: Exception) {
                restorePhoneOutput(screen)
                runCatching { screen.dismiss() }
                Log.w(TAG, "could not show the game on ${target.name}", e)
                return
            }
            Log.i(TAG, "requested game output on ${g.model} (display ${target.displayId})")
        }
        applyOutputPacing()
        refreshSecondScreenDisplays()
        applyCardboard(cardboard)
        if (target == null) updateBottomGame()
    }

    private fun onGlassesSteamVr(now: SteamVr.Status) {
        val g = glasses
        if (now == SteamVr.Status.RUNNING) {
            if (glassesSettings.auto3d && g.can3d && !g.sbs && !glasses3dForVr) {
                glasses3dForVr = true
                Glasses.set3dForVr(true)
            }
        } else if (glasses3dForVr && now != SteamVr.Status.UNAVAILABLE) {
            glasses3dForVr = false
            Glasses.set3dForVr(false)
        }
    }

    private fun panelSizeMm(): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val landscape = dm.widthPixels >= dm.heightPixels
        val longPx = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
        val shortPx = minOf(dm.widthPixels, dm.heightPixels).toFloat()
        val longDpi = if (landscape) dm.xdpi else dm.ydpi
        val shortDpi = if (landscape) dm.ydpi else dm.xdpi
        return (if (longDpi > 0f) longPx / longDpi * 25.4f else 0f) to (if (shortDpi > 0f) shortPx / shortDpi * 25.4f else 0f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val decor = window.decorView
        decor.requestUnbufferedDispatch(unbufferedSources())
        decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> decor.post { decor.requestUnbufferedDispatch(unbufferedSources()) } }
        decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> decor.post(::applyKeyboardCapture) }
    }

    private fun applyKeyboardCapture() {
        com.droiddeck.launcher.input.KeyboardCapture.apply(window, systemKeysToGuest())
    }

    private fun unbufferedSources() =
        if (lowLatency) UNBUFFERED_SOURCES or InputDevice.SOURCE_CLASS_POINTER else UNBUFFERED_SOURCES

    private fun applyLowLatency() {
        com.droiddeck.launcher.input.FakeInputWriter.setLowLatency(lowLatency)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.decorView.requestUnbufferedDispatch(unbufferedSources())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) com.droiddeck.launcher.input.HomeButtonShortcuts.cancel(this)
        if (!hasFocus) backQamInput.cancel()
        if (!hasFocus) backTaps.cancel()
        if (!hasFocus) mouseBackInput.cancel()
        if (!hasFocus && ::padMouse.isInitialized) padMouse.reset()
        if (runtimeRemovalBlocked) return
        if (!hasFocus) {
            cancelTouchGestures()
            releaseHeldGuestInput()
            touchpadButtonOnPad = false
            padBridge?.cancelTouchpadButtons()
            airTriggerInput?.release()
        }
        // Game Space clears the distribute state when the launcher or Game Space itself comes to the front.
        if (hasFocus && airTriggersOpen) RedMagicAirTriggers.open(this)
        if (hasFocus && !pipUi) {
            retryFieldKeyboard(true)
            applySessionFullscreen()
            refreshClipboard()
        }
        if (hasFocus && !isDestroyed && !panelHeld && PerfMode.preferredModeRefreshHz(this) > 1f) {
            uiHandler.removeCallbacks(panelHeldCheck)
            uiHandler.postDelayed(panelHeldCheck, PANEL_HELD_CHECK_MS)
        }
        updatePointerCapture()
    }

    fun refreshClipboard() {
        if (resumed) sessionClipboard.refresh()
    }

    internal fun hidesSessionSystemBars(orientation: Int): Boolean =
        sessionFullscreenMode.hidesSystemBars(orientation)

    private fun applySessionFullscreen(config: android.content.res.Configuration = resources.configuration) {
        val fullscreen = hidesSessionSystemBars(config.orientation)
        if (fullscreen) window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (fullscreen) (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION) else View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        window.extendIntoCutout(fullscreen)
    }

    private val endListener: (Int) -> Unit = { status -> onSessionEnded(status) }
    private val closeEndedScreen: () -> Unit = {
        closeAtOnce = true
        finish()
    }
    private val steamControllerListener: () -> Unit = { uiHandler.post { updatePadMotion(); refreshControls() } }
    private val fpsTargetListener: (Int) -> Unit = { fps ->
        runOnUiThread {
            val value = if (fps > 0) fps else SessionPrefs.savedFpsLimit(this, fpsLimitKey())
            if (SessionState.fpsLimit != value) {
                SessionState.fpsLimit = value
                fpsLimit = value
                applyOutputPacing()
                gamescopeFrameLimit.restart()
            }
        }
    }
    private val firstFrameListener = Runnable {
        // A thawed session that is up has begun to use its slot's staged GPU memory. First, and in place: nothing
        // here may delay the mark past a save that replaces the slot, which the generation read now stands for.
        com.droiddeck.launcher.session.SessionSnapshots.markUsed(applicationContext, com.droiddeck.launcher.session.SessionSnapshots.thawGeneration())
        SessionEvents.firstFrame()
        if (SessionState.mode == SessionService.MODE_STEAM) SteamRepair.clientShown(this)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            loading.visible = false
            hud.start()
            if (started) {
                settleDualScreenControls()
                openDualScreenControls()
            }
        }
    }

    override fun onDestroy() {
        com.droiddeck.launcher.session.KeepTopActivity.end()
        com.droiddeck.launcher.agent.AgentDrawer.detach(agentDrawerHost)
        com.droiddeck.launcher.power.PowerManager.clearTargetListener(fpsTargetListener)
        if (SteamControllerBle.listener === steamControllerListener) SteamControllerBle.listener = null
        releasePictureHolds()
        releaseFreezeHold()
        auraMenuPresentation?.close()
        if (auraMenuHost?.get() === this) auraMenuHost = null
        com.droiddeck.launcher.session.xr.XrPanels.clearMenuHost(this)
        if (drawerXr) com.droiddeck.launcher.session.xr.XrPanels.hideMenu()
        uiHandler.removeCallbacks(panelHeldCheck)
        uiHandler.removeCallbacks(panelHeldRetry)
        synchronized(frameGenGlobalLock) {
            frameGenActivityActive = false
            frameGenRequests.incrementAndGet()
        }
        if (AgentGuest.readyListener === agentReadyListener) AgentGuest.readyListener = null
        if (com.droiddeck.launcher.agent.AgentAttachments.gameFrame === gameFrame) com.droiddeck.launcher.agent.AgentAttachments.gameFrame = null
        com.droiddeck.launcher.input.HomeButtonShortcuts.detach(this)
        gamescopeConvarRequests.shutdownNow()
        backQamInput.cancel()
        steamVrRecovery.close()
        sessionTextInput.stop()
        uiHandler.removeCallbacks(steamTouchRetry)
        uiHandler.removeCallbacks(cursorResync)
        uiHandler.removeCallbacks(usbMouseFallback)
        usbMouse.close()
        releaseEvdevMouse()
        if (runtimeRemovalBlocked) { super.onDestroy(); return }
        watching = false
        releaseDrawerDirection()
        backTaps.cancel()
        if (::pip.isInitialized) pip.destroyed()
        closeSecondScreen(reset = false)
        glassesScope.cancel()
        glassesScreen?.let { screen -> glassesScreen = null; runCatching { screen.dismiss() } }
        bottomInputControls?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        bottomInputControls = null
        bottomGame?.let { screen ->
            val keptVisible = !started && startedScreens == 0 && gameOnMonitor()
            bottomGame = null
            runCatching { screen.dismiss() }
            if (keptVisible) SessionService.setActivityVisible(this, false, sessionActivityDisplayId)
        }
        headTracker?.stop()
        if (::hud.isInitialized) hud.stop()
        joyConVr?.close()
        joyConVr = null
        handCamera?.stop()
        handCamera = null
        inputMotion.stop()
        padBridge?.setInputEnabled(false)
        physicalInputBindings?.close()
        airTriggerInput?.close()
        airTriggerInput = null
        if (airTriggersOpen) RedMagicAirTriggers.restore(this)
        padBridge?.stop()
        DeckControls.clearRouter(inputRouter)
        inputRouter = null
        cancelPen()
        clearHeldKeys()
        heldButtons.clear()
        steamController?.stop()
        if (SessionState.padBridge === padBridge) SessionState.padBridge = null
        padMotion?.stop()
        if (SessionState.deckPadListener === deckPadListener) SessionState.deckPadListener = null
        if (SessionState.endListener === endListener) SessionState.endListener = null
        if (SessionState.closeEndedScreen === closeEndedScreen) SessionState.closeEndedScreen = null
        WaylandCompositor.clearFirstFrameListener(firstFrameListener)
        WaylandCompositor.clearPointerLockListener(pointerLockListener)
        WaylandCompositor.clearOverlayPlanesListener(overlayPlanesListener)
        WaylandCompositor.clearRefreshTargetListener(refreshTargetListener)
        WaylandCompositor.clearContentRateListener(contentRateListener)
        super.onDestroy()
    }

    private fun finishFlooded() {
        if (isFinishing) return
        val signal = com.droiddeck.launcher.ui.Themes.current(this).signal
        com.droiddeck.launcher.ui.QuitFlood.mark(signal.toArgb())
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(signal.toArgb()))
        quitFlooded = true
        SessionService.stop(this)
        finish()
    }

    override fun finish() {
        if (isFinishing) return
        // a session that was just frozen leaves as its card, which the launcher takes over: no quit flood.
        // Its processes end before the save is in place: it stays on the frozen picture until then.
        if (com.droiddeck.launcher.ui.FrozenHandoff.saving()) {
            uiHandler.postDelayed({ finish() }, 100)
            return
        }
        if (com.droiddeck.launcher.ui.FrozenHandoff.justFroze()) quitFlooded = true
        if (!quitFlooded && !closeAtOnce && com.droiddeck.launcher.ui.Motion.scale != 0f &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            if (!leaving) {
                leaving = true
                uiHandler.postDelayed({ completeLeave() }, LEAVE_TIMEOUT_MS)
            }
            return
        }
        if (!closeAtOnce && intent.getBooleanExtra(EXTRA_RETURN_HOME, false)) {
            com.droiddeck.launcher.ui.QuitFlood.take()
            com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
            closeLinkTasks()
            if (!isTaskRoot) moveTaskToBack(true)
            super.finishAndRemoveTask()
        } else super.finish()
        if (quitFlooded) overridePendingTransition(0, 0)
        else overridePendingTransition(R.anim.session_hold, R.anim.session_sink)
    }

    private fun closeLinkTasks() {
        val linkTask = intent.getIntExtra(EXTRA_LINK_TASK, -1)
        if (linkTask == -1) return
        val tasks = runCatching { getSystemService(android.app.ActivityManager::class.java)?.appTasks }.getOrNull().orEmpty()
        for (task in tasks) {
            runCatching {
                val info = task.taskInfo
                @Suppress("DEPRECATION")
                val id = if (android.os.Build.VERSION.SDK_INT >= 29) info.taskId else info.persistentId
                val base = info.baseIntent
                if (id == linkTask && base.component?.className == FrontEndActivity::class.java.name &&
                    com.droiddeck.launcher.frontend.GameLaunchIntent.accepts(base.action)) task.finishAndRemoveTask()
            }
        }
    }

    private fun completeLeave() {
        if (isFinishing) return
        val signal = com.droiddeck.launcher.ui.Themes.current(this).signal
        com.droiddeck.launcher.ui.QuitFlood.mark(signal.toArgb())
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(signal.toArgb()))
        quitFlooded = true
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLUETOOTH || grantResults.firstOrNull() != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        steamController?.stop()
        steamController = SteamControllerBle(this, inputRouter).also { it.start() }
    }

    companion object {
        private const val LOSSLESS_CHECK_TICKS = 20
        private const val FOCUS_RECLAIM_DELAY_MS = 400L
        private const val FOCUS_RECLAIM_WINDOW_MS = 1500L
        private const val KEEP_TOP_START_MS = 2_000L
        private const val OTHER_APP_RECLAIM_MS = 5_000L
        private const val OTHER_APP_BACKOFF_MS = 10_000L
        private var auraMenuHost: java.lang.ref.WeakReference<SessionActivity>? = null

        fun openAuraMenu(context: android.content.Context, surface: android.view.Surface,
                         width: Int, height: Int, onClose: () -> Unit): AuraXrMenuPresentation? {
            check(Looper.myLooper() == Looper.getMainLooper())
            return auraMenuHost?.get()?.showAuraMenu(context, surface, width, height, onClose)
        }

        @Volatile private var localeSaveInFlight = false
        @Volatile private var localeSaveResult: String? = null
        @Volatile private var liveInstance: java.lang.ref.WeakReference<SessionActivity>? = null
        const val EXTRA_RETURN_HOME = "returnHome"
        private const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
        private const val REQUEST_BLUETOOTH = 31
        private const val VR_OUTPUT_HEIGHT = 1080
        const val EXTRA_LINK_TASK = "linkTask"
        const val EXTRA_STEAMVR = "steamVr"
        const val EXTRA_PLAYED_GAME = "com.droiddeck.launcher.PLAYED_GAME"
        const val EXTRA_REPAIR_RUNTIME = "repairRuntime"
        private const val PANEL_HELD_CHECK_MS = 2_500L
        private const val PANEL_HELD_RETRY_MS = 60_000L
        private const val LEAVE_TIMEOUT_MS = 1_500L
        private const val TEXT_FIELD_TAP_MS = 1_000L
        private const val PAUSED_FRAME_MAX_EDGE = 1920f
        private const val FREEZE_FRAME_WAIT_MS = 700L
        private const val ZERO_COPY_SETTLE_MS = 150L
        private const val ZERO_COPY_RESTORE_MS = 1200L
        private const val BFI_PICTURE_SETTLE_MS = 50L
        private const val FREEZE_COMPOSE_MS = 300L
        // the freeze's composed-output hold when the card never covers the screen (no picture was taken)
        private const val FREEZE_HOLD_MS = 3000L
        private const val PAUSED_FRAME_REDRAW_MS = 150L
        private const val BOTTOM_RECOVERY_MS = 1_000L
        private const val BOTTOM_RECOVERY_TRIES = 3
        private const val TAG = "SessionActivity"
        private val frameGenGlobalLock = Any()
        private val frameGenGlobalGeneration = java.util.concurrent.atomic.AtomicLong(0L)
        private var startedScreens = 0
        @Volatile private var activeInstallWorker: Any? = null
        private const val FEX_MISSING = "droiddeck-fex: x86 Linux programs need"
        private const val FEX_KERNEL_REJECTED = "DROIDDECK_FEX_KERNEL_REJECTED"
        private const val UNBUFFERED_SOURCES = InputDevice.SOURCE_CLASS_JOYSTICK or InputDevice.SOURCE_CLASS_TRACKBALL or InputDevice.SOURCE_CLASS_POSITION
        private const val CURSOR_PAD_HOLD_MS = 1200L
        private const val CURSOR_RESYNC_ACTIVE_MS = 60L
        private const val CURSOR_RESYNC_IDLE_MS = 250L
        private const val CURSOR_RESYNC_IDLE_TICKS = 33
        private const val PAD_MOUSE_CHECK_MS = 500L
        private const val PAD_SCROLL_POINTER_X = 0.985f
        private const val PAD_SCROLL_HEIGHTS_PER_S = 3f
        private const val AXIS_UNITS_PER_PIXEL = 3f
        private const val CAPTURED_PAD_CENTRE = 1_000_000f
        private const val KEY_LEFTCTRL = 29
        private const val KEY_RIGHTCTRL = 97
        private const val KEY_A = 30
        private const val KEY_C = 46
        private const val KEY_END = 107
        private const val FIELD_READ_MS = 600L
        private const val FIELD_SETTLE_MS = 200L
        private const val BTN_SIDE = 0x113
        private const val BTN_EXTRA = 0x114
        private val USB_MOUSE_BUTTONS = intArrayOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE, BTN_SIDE, BTN_EXTRA)
        private const val POINTER_CAPTURE_GRANT_MS = 500L
        private const val DESKTOP_GRAB_TAP_MS = 500L
        private const val DESKTOP_GRAB_MAX_TAPS = 8
        private const val DESKTOP_GRAB_RETRY_MS = 30_000L
        private const val DESKTOP_GRAB_KEY_HOLD_MS = 40L
        private const val RELATIVE_MOUSE_MAX_RETRIES = 5
        private const val DRAWER_HAT_THRESHOLD = 0.5f
        private const val DRAWER_STICK_ENTER_THRESHOLD = 0.55f
        private const val DRAWER_STICK_EXIT_THRESHOLD = 0.35f
        private const val DRAWER_DIRECTION_MARGIN = 1.15f
        private const val DRAWER_ACTIVE_DIRECTION_MARGIN = 0.85f
        private const val DRAWER_SLOW_REPEAT_FLOOR_MS = 240L
        private const val DRAWER_FAST_REPEAT_INTERVAL_MS = 90L
        private const val DRAWER_REPEAT_ACCELERATION_MS = 1_400L
        private val steamVrWorker = java.util.concurrent.ThreadPoolExecutor(0, 1, 30, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue()) { Thread(it, "steamvr") }
        private const val SCALE_FIT = 1
        private const val SCALE_INTEGER = 4
        private const val ALIGN_CENTER = 0
        private const val ALIGN_PICTURE_TOP = 3
        private const val ALIGN_PICTURE_BOTTOM = 4
        private const val ALIGN_PICTURE_LEFT = 5
        private const val ALIGN_PICTURE_RIGHT = 6
        private val RUNTIME_LINES = PackageLines(
            R.string.session_runtime_downloading, R.string.session_runtime_downloading_mb,
            R.string.session_runtime_checking, R.string.session_runtime_unpacking,
            LoadingState.Topic.RUNTIME, checkingReadable = true,
        )
        private val DESKTOP_LINES = PackageLines(
            R.string.session_desktop_downloading, R.string.session_desktop_downloading_mb,
            R.string.session_desktop_checking, R.string.session_desktop_unpacking,
            LoadingState.Topic.DESKTOP, checkingReadable = false,
        )
        private val PROTON_LINES = PackageLines(
            R.string.session_proton_downloading, R.string.session_proton_downloading_mb,
            R.string.session_proton_checking, R.string.session_proton_unpacking,
            LoadingState.Topic.STEAM, checkingReadable = false,
        )
    }
}

private class AchievementsInFront(val game: StoreAchievements.Game, val title: String, val progress: Pair<Int, Int>?)
