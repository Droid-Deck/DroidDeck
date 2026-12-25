package com.droiddeck.launcher

import androidx.compose.foundation.layout.fillMaxSize
import android.Manifest
import android.app.ActivityOptions
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import java.io.File
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.DesktopCatalog
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import com.droiddeck.launcher.runtime.DeckyManager
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.ui.PackageRow
import com.droiddeck.launcher.ui.exposeTestTags
import com.droiddeck.launcher.session.OfflineMode
import com.droiddeck.launcher.session.ProtonExtras
import com.droiddeck.launcher.session.ComponentUpdater
import com.droiddeck.launcher.session.ComponentUpdates
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.ui.ComponentsPage
import com.droiddeck.launcher.session.GameSaves
import com.droiddeck.launcher.session.SessionLogShare
import com.droiddeck.launcher.session.SessionPaths
import com.droiddeck.launcher.session.FullscreenMode
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamRepair
import com.droiddeck.launcher.session.LaunchCoordinator
import com.droiddeck.launcher.session.LaunchTicket
import com.droiddeck.launcher.core.CpuCores
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.PhantomProcessLimit
import com.droiddeck.launcher.core.PhantomProcessStatus
import com.droiddeck.launcher.core.WirelessAdbFix
import com.droiddeck.launcher.core.WifiDiscovery
import com.droiddeck.launcher.core.SteamIntegration
import com.droiddeck.launcher.ui.SteamIntegrationFocusRequest
import com.droiddeck.launcher.core.WirelessAdbPairingService
import com.droiddeck.launcher.ui.CoreRow
import com.droiddeck.launcher.ui.PerformancePage
import com.droiddeck.launcher.ui.ModeSettings
import com.droiddeck.launcher.ui.ModeSettingsActions
import com.droiddeck.launcher.ui.ConfirmDialog
import com.droiddeck.launcher.ui.ControllerActions
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.ui.FrontEndScreen
import com.droiddeck.launcher.ui.FrontEndState
import com.droiddeck.launcher.ui.FrontEndActions
import com.droiddeck.launcher.frontend.CoverArt
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.frontend.GameFiles
import com.droiddeck.launcher.frontend.GameFileSync
import com.droiddeck.launcher.frontend.GameLaunchIntent
import com.droiddeck.launcher.ui.DroidDeckTheme
import com.droiddeck.launcher.ui.RomsDialog
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.session.SessionArtifacts
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.session.SteamLibraries
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.input.SecondScreenDisplays

class FrontEndActivity : ComponentActivity(), com.droiddeck.launcher.ui.AgentPetHost {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        com.droiddeck.launcher.core.AppLanguage.applyTo(this, newBase)
    }

    private val ui = Handler(Looper.getMainLooper())
    private val drivers = DriverMenus(this, ui)
    private val components = ComponentsMenu(this, ui)
    private val decky = DeckyMenu(this, ui)
    private val updates = UpdatesMenu(this, ui)
    private val protons = ProtonMenu(
        this, ui,
        idle = { !busy && saveBusy == null && flood == null && compatLaunch == null && pkgStage == null && components.compBusy == null },
        onInstalled = { if (!OfflineMode.enabled(this)) components.checkComponentUpdates(force = false) },
        onRemoved = { components.refreshComponents() },
    )

    private var installed by mutableStateOf<String?>(null)
    private var flood by mutableStateOf<PendingFlood?>(null)
    private var floodProgress by androidx.compose.runtime.mutableFloatStateOf(0f)
    private class PendingFlood(val from: androidx.compose.ui.geometry.Rect, val intent: Intent)
    private class CompatLaunch(val intent: Intent, val loading: com.droiddeck.launcher.session.LoadingState, var menuInstall: Boolean)
    private var compatLaunch by mutableStateOf<CompatLaunch?>(null)
    private var compatFlood by mutableStateOf<androidx.compose.ui.graphics.Color?>(null)
    private var compatLaunchPoll: Runnable? = null
    private var compatLaunchVisible = false
    private var returning by mutableStateOf<ReturningFlood?>(null)
    /** A frozen session tile lifting out of the Frozen tab to be thawed. */
    private class ThawFlight(
        val slot: String,
        val image: androidx.compose.ui.graphics.ImageBitmap?,
        val from: androidx.compose.ui.geometry.Rect,
        var ticket: com.droiddeck.launcher.session.LaunchTicket,
    )
    private var thawFlight by mutableStateOf<ThawFlight?>(null)
    // Counts session windows opened: a start can be put off (a compatibility tool installing) or refused.
    private var sessionLaunches = 0
    private class ReturningFlood(val color: Int, val to: androidx.compose.ui.geometry.Rect?)
    private var ready by mutableStateOf(false)
    private var removalPending by mutableStateOf(false)
    private var available by mutableStateOf<LinuxRuntimeInstaller.Release?>(null)
    private var catalogFresh = false
    private var componentsQueueBusy by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var stage by mutableStateOf("")
    private var percent by mutableIntStateOf(-1)
    private var failed by mutableStateOf(false)
    private var frameGenLabel by mutableStateOf("")
    private var frameGenMode by mutableStateOf(FrameGen.Mode.OFF)
    private var lossless by mutableStateOf(Lossless.State.NONE)
    private var showRemove by mutableStateOf(false)
    private var showRuntimeActions by mutableStateOf<LinuxRuntimeInstaller.Release?>(null)
    private var pendingSwitch by mutableStateOf<Intent?>(null)
    private var switchingTo: Intent? = null
    private var switchPoll: Runnable? = null
    private var switchDeadline = 0L
    private var showResetSettings by mutableStateOf(false)
    private var lowSpace by mutableStateOf<Long?>(null)
    private var showNonAdreno by mutableStateOf<LinuxRuntimeInstaller.Release?>(null)
    private var glThread by mutableStateOf(true)
    private var noGlError by mutableStateOf(true)
    private var returnAfterGame by mutableStateOf(true)
    private var valveProtonOnDemand by mutableStateOf(true)
    private var shaderPrecache by mutableStateOf<Boolean?>(null)
    private var steamRepairQueued by mutableStateOf(false)
    private var mangoapp by mutableStateOf(true)
    private var steamController by mutableStateOf(SessionPrefs.CONTROLLER_DECK)
    private var showComponents by mutableStateOf(false)
    private var focusComponentsContent by mutableStateOf(true)
    private var componentsGameKey by mutableStateOf<String?>(null)
    private var showMapping by mutableStateOf(false)
    private var saveBusy by LauncherJobs::saveBusy
    private var controllerSettings by mutableStateOf<ControllerPrefs.Settings?>(null)
    private var catalog by mutableStateOf<List<DesktopCatalog.Entry>?>(null)
    private var catalogLoading by mutableStateOf(false)
    private var packageRows by mutableStateOf<List<PackageRow>?>(null)
    private object PackageOperation {
        val id = mutableStateOf<String?>(null)
        val stage = mutableStateOf<String?>(null)
        val percent = mutableIntStateOf(-1)
    }
    private var pkgId by PackageOperation.id
    private var pkgStage by PackageOperation.stage
    private var pkgPercent by PackageOperation.percent
    private var desktopInstalled by mutableStateOf(false)
    private var desktopPresent by mutableStateOf(false)
    private var battleNetInstalled by mutableStateOf(false)
    private var offlineAccount by mutableStateOf<String?>(null)
    private var offlineManually by mutableStateOf(false)
    private var offlineMode by mutableStateOf(OfflineMode.Mode.AUTO)
    private var showPerformance by mutableStateOf(false)
    private var clientOverride by mutableStateOf(false)
    private var clientCores by mutableStateOf<Set<Int>>(emptySet())
    private var gameCores by mutableStateOf<Set<Int>>(emptySet())
    private var tuSysmem by mutableStateOf(false)
    private var zinkLazy by mutableStateOf(false)
    private var vkBridge by mutableStateOf(false)
    private var venus by mutableStateOf(false)
    private var venusHostVulkan by mutableStateOf<String?>(null)
    private var vkBridgeSafe by mutableStateOf(true)
    private var bridgeProtonDxvk by mutableStateOf(false)
    private val adrenoGpu by lazy { com.droiddeck.launcher.core.DeviceSupport.adreno() }
    private var noXalia by mutableStateOf(true)
    private var fastSync by mutableStateOf(false)
    private var syncFallback by mutableStateOf(true)
    private var fsyncFirst by mutableStateOf(false)
    private var gamescopeRealtime by mutableStateOf(false)
    private var paceCores by mutableStateOf(true)
    private var gpuClockPin by mutableStateOf(false)
    private var steamUiLite by mutableStateOf(SessionPrefs.STEAM_UI_AUTO)
    private var steamDownloadPause by mutableStateOf(SessionPrefs.STEAM_UI_AUTO)
    private var desktopAsUser by mutableStateOf(false)
    private var cursorComposite by mutableStateOf(true)
    private var guestHostname by mutableStateOf(SessionPrefs.DEFAULT_GUEST_HOSTNAME)
    private var phantomWarning by mutableStateOf<String?>(null)
    private var phantomProcessStatus by mutableStateOf(PhantomProcessStatus.NOT_APPLICABLE)
    private var showPhantomGate by mutableStateOf(false)
    private var directAudio by mutableStateOf(false)
    private var picturePositionLandscape by mutableStateOf("center")
    private var picturePositionPortrait by mutableStateOf("top")
    private var integerScaling by mutableStateOf(false)
    private var stretch16x9 by mutableStateOf(false)
    private var avoidNotch by mutableStateOf(false)
    private var forceSoftwareRendering by mutableStateOf(false)
    private var orientation by mutableStateOf(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
    private var launcherOrientation by mutableStateOf(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER)
    private var homePage by mutableStateOf(com.droiddeck.launcher.core.AppUiPrefs.HOME_PAGE_STEAM)
    private var launcherFullscreenMode by mutableStateOf(FullscreenMode.ALWAYS)
    private var sessionFullscreenMode by mutableStateOf(FullscreenMode.ALWAYS)
    private var launcherFrost by mutableStateOf(false)
    private var frostWallpaper by mutableStateOf(true)
    private var frostCards by mutableStateOf(true)
    private var frostTransparency by mutableStateOf(com.droiddeck.launcher.ui.FROST_WALLPAPER_DEFAULT)
    private var frostCardTransparency by mutableStateOf(com.droiddeck.launcher.ui.FROST_DEFAULT)
    private val frost = com.droiddeck.launcher.ui.LauncherFrost(this)
    private var controllerHaptics by mutableStateOf(true)
    private var downloadSource by mutableStateOf(DownloadSource.MODE_AUTO)
    private var downloadMirror by mutableStateOf("")
    private var downloadPrefix by mutableStateOf("")
    private var downloadProxy by mutableStateOf("")
    private var animationsEnabled by mutableStateOf(true)
    private var lowStorageWarning by mutableStateOf(true)
    private var launcherIcon by mutableStateOf(LauncherIcon.DARK)
    private var soundtracksIngame by mutableStateOf(false)
    private var soundtracks by mutableStateOf<List<Library.SteamGame>>(emptyList())
    private var soundtracksLoaded by mutableStateOf(false)
    private var gameStoresSpeedTier by mutableStateOf("fast")
    private var navRequest by mutableStateOf<String?>(null)
    private val launchCoordinator = LaunchCoordinator<Intent, com.droiddeck.launcher.frontend.GameRequest>()
    private var preparingLaunches by mutableStateOf(emptyMap<String, LaunchTicket>())
    private var storesShowMature by mutableStateOf(false)
    private var storesSort by mutableStateOf(SessionPrefs.STORES_SORTS.first())
    private var storesView by mutableStateOf(SessionPrefs.DEFAULT_STORES_VIEW)
    private var mic by mutableStateOf(false)
    private var wifiDiscovery by mutableStateOf(false)
    private var wifiDiscoveryPermission by mutableStateOf(false)
    private var wifiDiscoveryLocation by mutableStateOf(false)
    private var wifiDiscoveryAsked by mutableStateOf(false)
    private var wifiDiscoveryBlocked by mutableStateOf(false)
    private var integrationState by mutableStateOf(SteamIntegration.State())
    private var integrationFocus by mutableStateOf<SteamIntegrationFocusRequest?>(null)
    private var pendingSessionLogExport: File? = null
    private val wifiLocationReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            refreshWifiDiscovery()
        }
    }
    private val dateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            refreshAndroidApps()
        }
    }
    private val mediaRefresh = Runnable {
        refresh()
        refreshAddedGames()
    }
    private val mediaReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            usbScan++
            ui.removeCallbacks(mediaRefresh)
            ui.postDelayed(mediaRefresh, MEDIA_SETTLE_MS)
        }
    }
    private val wifiLocationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        SessionPrefs.setWifiDiscoveryEnabled(this, WifiDiscovery.permissionGranted(this))
        refreshWifiDiscovery()
    }
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted && !shouldShowRequestPermissionRationale(android.Manifest.permission.BLUETOOTH_CONNECT)) {
            integrationSettings(SteamIntegration.appInfo(this))
        }
        integrationState = readIntegration()
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        com.droiddeck.launcher.handtracking.HandTracking.refreshPermission(this)
    }
    private var placementCheck by mutableStateOf<Boolean?>(null)
    private val wifiPermissionSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        SessionPrefs.setWifiDiscoveryEnabled(this, WifiDiscovery.permissionGranted(this))
        refreshWifiDiscovery()
    }

    private val pickComponent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedUri(r.data)?.let { importComponent(it) }
    }
    private val pickLinuxDriver = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedUri(r.data)?.let { drivers.importDriver(it, linux = true) }
    }
    private val pickAndroidDriver = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedUri(r.data)?.let { drivers.importDriver(it, linux = false) }
    }
    private val pickDeckyPluginZip = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let { decky.importPluginZip(it) }
    }
    private val pickBootMovie = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let { importBootMovie(it) }
    }
    private val pickAnyDriver = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedUri(r.data)?.let { drivers.importDriver(it, linux = null) }
    }
    private val pickExperimentalProton = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let { zip ->
            protons.installExperimental { progress -> com.droiddeck.launcher.session.ExperimentalProtons.installFromFile(this, zip, progress) }
        }
    }
    private var savePickerOwner = java.util.UUID.randomUUID().toString()
    private val pickSaveZip = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val then = LauncherJobs.takeSavePick(savePickerOwner, LauncherJobs.SavePicker.ZIP) ?: return@registerForActivityResult
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let { then(this, it) }
    }
    private val pickSaveDir = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val then = LauncherJobs.takeSavePick(savePickerOwner, LauncherJobs.SavePicker.DIRECTORY) ?: return@registerForActivityResult
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let { then(this, it) }
    }
    private val pickSessionLogExport = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val folder = pendingSessionLogExport.also { pendingSessionLogExport = null } ?: return@registerForActivityResult
        if (uri != null) {
            SessionLogShare.prepare(this, { folder }) { zip ->
                if (zip == null) {
                    android.widget.Toast.makeText(this, R.string.setup_log_export_failed, android.widget.Toast.LENGTH_LONG).show()
                } else Thread({
                    val saved = runCatching {
                        contentResolver.openOutputStream(uri)?.use { output -> zip.inputStream().buffered().use { it.copyTo(output) } }
                            ?: error("Could not open destination")
                    }.isSuccess
                    ui.post {
                        android.widget.Toast.makeText(this,
                            if (saved) R.string.setup_log_export_saved else R.string.setup_log_export_failed,
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                }, "save-session-logs").start()
            }
        }
    }

    private fun refreshWifiDiscovery() {
        wifiDiscoveryPermission = WifiDiscovery.permissionGranted(this)
        wifiDiscoveryLocation = WifiDiscovery.locationEnabled(this)
        wifiDiscoveryAsked = SessionPrefs.wifiDiscoveryAsked(this)
        wifiDiscoveryBlocked = !wifiDiscoveryPermission && wifiDiscoveryAsked &&
            WifiDiscovery.permissions.none { shouldShowRequestPermissionRationale(it) }
        if (!wifiDiscoveryPermission && SessionPrefs.wifiDiscoveryEnabled(this)) {
            SessionPrefs.setWifiDiscoveryEnabled(this, false)
        }
        wifiDiscovery = SessionPrefs.wifiDiscoveryEnabled(this)
        integrationState = readIntegration()
    }

    private var shortcutsTried = false

    private fun readIntegration() = SteamIntegration.read(this)
        .copy(locationBlocked = wifiDiscoveryBlocked, shortcutsTried = shortcutsTried)

    private fun openIntegration(feature: SteamIntegration.Feature? = null) {
        refreshWifiDiscovery()
        integrationState = readIntegration()
        integrationFocus = SteamIntegrationFocusRequest(feature)
        navRequest = "setup:integration"
    }

    private fun readIntegrationIntent(incoming: Intent) {
        if (incoming.action != SteamIntegration.ACTION_SETUP) return
        openIntegration(incoming.getStringExtra(SteamIntegration.EXTRA_FEATURE)?.let {
            runCatching { SteamIntegration.Feature.valueOf(it) }.getOrNull()
        })
    }

    private fun integrationSettings(intent: Intent, fallback: String = android.provider.Settings.ACTION_SETTINGS) {
        try { startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) { startActivity(Intent(fallback)) }
        catch (_: SecurityException) { startActivity(Intent(fallback)) }
    }

    private fun configureIntegration(feature: SteamIntegration.Feature) {
        when (feature) {
            SteamIntegration.Feature.WIFI -> {
                if (wifiDiscovery && wifiDiscoveryPermission) {
                    SessionPrefs.setWifiDiscoveryEnabled(this, false)
                } else if (wifiDiscoveryPermission) {
                    SessionPrefs.setWifiDiscoveryEnabled(this, true)
                } else {
                    SessionPrefs.setWifiDiscoveryAsked(this)
                    wifiLocationPermission.launch(WifiDiscovery.permissions)
                }
                refreshWifiDiscovery()
            }
            SteamIntegration.Feature.BRIGHTNESS -> integrationSettings(SteamIntegration.brightnessSettings(this))
            SteamIntegration.Feature.HOME -> if (HomeApp.isDefault(this)) HomeApp.openSystemHomeSettings(this) else offerHomeScreen()
            SteamIntegration.Feature.SHORTCUTS -> {
                if (integrationState.shortcuts) openShortcutSettings() else installShortcuts()
            }
            SteamIntegration.Feature.BLUETOOTH -> {
                if (SteamIntegration.bluetoothAllowed(this)) integrationSettings(SteamIntegration.appInfo(this))
                else bluetoothPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
    }

    private fun openShortcutSettings() =
        integrationSettings(SteamIntegration.shortcutSettings(this), android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)

    private fun installShortcuts() {
        if (ShortcutsInstall.running) return
        ShortcutsInstall.running = true
        Thread({
            val result = runCatching {
                val apk = SteamIntegration.bundledShortcuts(this)
                when {
                    SteamIntegration.shortcutsInstalled(this, apk) -> {
                        ShortcutsInstall.running = false
                        ui.post { shortcutsReady() }
                    }
                    !com.droiddeck.launcher.update.SelfInstaller.canInstall(this) -> {
                        ShortcutsInstall.running = false
                        ui.post { integrationSettings(com.droiddeck.launcher.update.SelfInstaller.permissionIntent(this)) }
                    }
                    else -> com.droiddeck.launcher.update.SelfInstaller.install(this, apk, com.droiddeck.shortcuts.Relay.PACKAGE,
                        SteamIntegration.SHORTCUTS_STATUS) { id -> ShortcutsInstall.session = id }
                }
            }
            result.onFailure { e ->
                ShortcutsInstall.running = false
                ui.post { shortcutsFailed(e.message) }
            }
        }, "shortcuts-install").start()
    }

    private fun shortcutsReady() {
        shortcutsTried = true
        Thread({
            val deadline = android.os.SystemClock.uptimeMillis() + 3000
            while (!SteamIntegration.shortcutsListed(this) && android.os.SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
            ui.post { openShortcutSettings() }
        }, "shortcuts-listed").start()
    }

    private fun shortcutsFailed(message: String?) {
        android.widget.Toast.makeText(this, message?.let { getString(R.string.integration_shortcuts_install_failed_with, it) }
            ?: getString(R.string.integration_shortcuts_install_failed), android.widget.Toast.LENGTH_LONG).show()
    }

    private val shortcutsInstallStatus = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            val session = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_SESSION_ID, -1)
            if (session < 0 || session != ShortcutsInstall.session) return
            val status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,
                android.content.pm.PackageInstaller.STATUS_FAILURE)
            if (status != android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
                ShortcutsInstall.session = -1
                ShortcutsInstall.running = false
            }
            when (status) {
                android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    val safe = confirm?.let { com.droiddeck.launcher.update.SelfInstaller.safeConfirmIntent(this@FrontEndActivity, it) }
                    if (safe == null || runCatching { startActivity(safe) }.isFailure) shortcutsFailed(null)
                }
                android.content.pm.PackageInstaller.STATUS_SUCCESS -> shortcutsReady()
                else -> shortcutsFailed(intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE))
            }
        }
    }

    private fun openAppInfo() = integrationSettings(SteamIntegration.shortcutsAppInfo())

    private fun openWifiDiscoverySettings() {
        if (!WifiDiscovery.permissionGranted(this)) {
            wifiPermissionSettings.launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        } else {
            startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }

    private fun syncLossless() {
        Thread({
            Lossless.sync(this)
            val state = Lossless.state(this)
            ui.post { lossless = state }
        }, "lossless-sync").start()
    }

    private fun importBootMovie(file: File) {
        bootMovieImporting = true
        bootMovieProgress = -1
        Thread({
            val result = com.droiddeck.launcher.session.BootMovie.import(
                this, file,
                onStart = { ui.post { android.widget.Toast.makeText(this, getString(R.string.boot_movie_converting_started, file.name), android.widget.Toast.LENGTH_LONG).show() } },
                onProgress = { percent -> ui.post { bootMovieProgress = percent } },
            )
            val message = when (result) {
                is com.droiddeck.launcher.session.BootMovie.Import.Done -> getString(
                    if (result.audioDropped) R.string.boot_movie_imported_silent else R.string.boot_movie_imported, result.name)
                com.droiddeck.launcher.session.BootMovie.Import.TooLong ->
                    getString(R.string.boot_movie_too_long, com.droiddeck.launcher.session.BootMovie.MAX_CONVERT_SECONDS)
                is com.droiddeck.launcher.session.BootMovie.Import.Unsupported -> getString(R.string.boot_movie_unsupported)
                com.droiddeck.launcher.session.BootMovie.Import.Failed -> getString(R.string.boot_movie_import_failed)
            }
            ui.post {
                bootMovieImporting = false
                bootMovieProgress = -1
                loadBootMovie()
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }, "boot-movie-import").start()
    }

    private fun loadBootMovie() {
        bootMovie = com.droiddeck.launcher.session.BootMovie.choice(this)
        bootMovieSound = SessionPrefs.bootMovieSound(this)
        bootMovieCustomName = com.droiddeck.launcher.session.BootMovie.customName(this)
    }

    private fun pickSave(picker: LauncherJobs.SavePicker, intent: Intent, then: (FrontEndActivity, File) -> Unit) {
        if (!LauncherJobs.beginSavePick(savePickerOwner, picker, then)) return
        try {
            when (picker) {
                LauncherJobs.SavePicker.ZIP -> pickSaveZip.launch(intent)
                LauncherJobs.SavePicker.DIRECTORY -> pickSaveDir.launch(intent)
            }
        } catch (e: Exception) {
            LauncherJobs.takeSavePick(savePickerOwner, picker)
            throw e
        }
    }

    private fun importSaves(name: String, game: () -> GameSaves.Game) {
        if (SessionState.running) {
            android.widget.Toast.makeText(this, R.string.main_saves_close_session, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        pickSave(LauncherJobs.SavePicker.ZIP,
            InAppFilePicker.buildIntent(this, listOf("zip"), getString(R.string.main_saves_pick_zip, name), GameSaves.savesDir().parentFile?.parentFile?.path)) { a, zip ->
            a.saveAction(a.getString(R.string.main_saves_importing, name)) {
                val (written, backup) = GameSaves.import(a, game(), zip)
                val kind = GameSaves.layoutOf(zip)?.label(a) ?: a.getString(R.string.saves_zip)
                a.resources.getQuantityString(
                    if (backup != null) R.plurals.main_saves_imported_backup else R.plurals.main_saves_imported,
                    written, written, kind, name,
                )
            }
        }
    }

    private fun importAddons(name: String, target: com.droiddeck.launcher.runtime.WowAddons.Target) {
        if (SessionState.running) {
            android.widget.Toast.makeText(this, R.string.main_addons_close_session, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val downloads = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).path
        pickSave(LauncherJobs.SavePicker.ZIP,
            InAppFilePicker.buildIntent(this, listOf("zip", "rar", "7z"), getString(R.string.main_addons_pick_zip, name), downloads)) { a, zip ->
            a.saveAction(a.getString(R.string.main_addons_importing, name)) {
                if (SessionState.running) return@saveAction a.getString(R.string.main_addons_close_session)
                val imported = try {
                    com.droiddeck.launcher.runtime.WowAddons.import(zip, target, context = a)
                } catch (_: com.droiddeck.launcher.runtime.WowAddons.TooLarge) {
                    return@saveAction a.getString(R.string.main_addons_too_large, zip.name)
                }
                if (imported.isEmpty()) a.getString(R.string.main_addons_none, zip.name)
                else a.resources.getQuantityString(R.plurals.main_addons_imported, imported.size, imported.size, target.flavor)
            }
        }
    }

    private fun exportSaves(name: String, layout: GameSaves.Layout, game: () -> GameSaves.Game) {
        GameSaves.savesDir().mkdirs()
        pickSave(LauncherJobs.SavePicker.DIRECTORY,
            InAppFilePicker.buildDirIntent(this, getString(R.string.main_saves_pick_folder, name, layout.label(this)), GameSaves.savesDir().path)) { a, dir ->
            a.saveAction(a.getString(R.string.main_saves_exporting, name)) {
                val (zip, count) = GameSaves.export(a, game(), layout, dir)
                a.resources.getQuantityString(R.plurals.main_saves_exported, count, count, layout.label(a), zip.path.removePrefix("/storage/emulated/0/"))
            }
        }
    }
    private fun addGameExe(path: String) {
        val exe = java.io.File(path)
        Thread({
            val result = try { com.droiddeck.launcher.frontend.AddedGames.addExe(this, exe) } catch (e: Exception) {
                Log.w(TAG, "add game: ${e.message}"); com.droiddeck.launcher.frontend.AddedGames.AddResult.NotFound
            }
            val game = when (result) {
                is com.droiddeck.launcher.frontend.AddedGames.AddResult.Added -> result.game
                is com.droiddeck.launcher.frontend.AddedGames.AddResult.Existing -> result.game
                is com.droiddeck.launcher.frontend.AddedGames.AddResult.Switched -> result.game
                else -> null
            }
            ui.post {
                if (game == null) {
                    if (result is com.droiddeck.launcher.frontend.AddedGames.AddResult.Unreachable)
                        android.widget.Toast.makeText(this, R.string.games_add_unreachable, android.widget.Toast.LENGTH_LONG).show()
                    return@post
                }
                updateAddedGames(listOf(game.folder.path), then = { fetchAddedGameArt() })
                navRequest = "app:${game.steamAppId ?: game.appId.toInt()}"
            }
        }, "add-game-exe").start()
    }
    private var addedGamesArt by mutableStateOf(true)
    @Volatile private var artFetchRunning = false
    private var sgdbUserKey by mutableStateOf(false)
    private val pickRomsDir = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedPath(r.data)?.let { path ->
            SessionPrefs.setRomsDir(this, path)
            romsDir = path
        }
    }
    private var settingsMode by mutableStateOf<String?>(null)
    // The in-game menu on the other screen can change these while this sheet stays open.
    private val suspendPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (SessionPrefs.isSuspendKey(key)) ui.post {
            settingsMode?.let { suspendPolicy = SessionPrefs.suspendPolicy(this, it) }
            steamDownloadsInBackground = SessionPrefs.steamDownloadsInBackground(this)
        }
    }
    private var resolution by mutableStateOf(com.droiddeck.launcher.session.SessionDisplay.DEFAULT_RESOLUTION)
    private var resolutionPortrait by mutableStateOf(com.droiddeck.launcher.session.SessionDisplay.LINK_LANDSCAPE)
    private var fexPreset by mutableStateOf("")
    private var forceSsbs by mutableStateOf(false)
    private var steamClientArch by mutableStateOf("arm64")
    private var startupSession by mutableStateOf(SessionPrefs.STARTUP_OFF)
    private var bootMovie by mutableStateOf(com.droiddeck.launcher.session.BootMovie.DEFAULT)
    private var bootMovieSound by mutableStateOf(true)
    private var bootMovieCustomName by mutableStateOf<String?>(null)
    private var bootMovieImporting by mutableStateOf(false)
    private var bootMovieProgress by mutableStateOf(-1)
    private var theme by mutableStateOf("graphite")
    private var appScale by mutableStateOf(com.droiddeck.launcher.core.AppUiPrefs.DEFAULT_SCALE)
    private var hdrOn by mutableStateOf(false)
    private var zeroCopyOn by mutableStateOf(true)
    private var producerAcquireFences by mutableStateOf(false)
    private var upscaler by mutableStateOf(0)
    private var upscaleSharpness by mutableStateOf(75)
    private var upscaleFrameGenOrder by mutableStateOf(SessionPrefs.UPSCALE_ORDER_AUTO)
    private var hdrReason by mutableStateOf<String?>(null)
    private var hdrDisplay by mutableStateOf(true)
    private var touchMode by mutableStateOf(SessionPrefs.TOUCH_AUTO)
    private var pen by mutableStateOf<SessionPrefs.Pen?>(null)
    private var suspendPolicy by mutableStateOf(SessionPrefs.SUSPEND_MANUAL)
    private var steamDownloadsInBackground by mutableStateOf(false)
    private var sessionSnapshots by mutableStateOf(false)
    // every session saved to storage, newest first: the Frozen tab lists them
    private var frozenSessions by mutableStateOf<List<com.droiddeck.launcher.session.SessionSnapshots.Saved>>(emptyList())
    private var frozenPictures by mutableStateOf<Map<String, androidx.compose.ui.graphics.ImageBitmap>>(emptyMap())
    private var diskSpill by mutableStateOf(false)
    private var oscMode by mutableStateOf(SessionPrefs.OSC_AUTO)
    private var backHold by mutableStateOf(true)
    private var backActionsInverted by mutableStateOf(false)
    private var gameStorage by mutableStateOf("")
    private var slowUsb by mutableStateOf<com.droiddeck.launcher.session.UsbLink.SlowDrive?>(null)
    private var usbScan = 0
    private var slowUsbNever by mutableStateOf(false)

    private fun showSlowUsb(drive: com.droiddeck.launcher.session.UsbLink.SlowDrive?) {
        val off = slowUsbNever
        if (off) SessionPrefs.setSlowUsbWarningOff(this)
        slowUsbNever = false
        slowUsb = drive.takeUnless { off }
    }
    private var storageDiagnostics by mutableStateOf(false)
    private var storageOptions by mutableStateOf<List<GameStorage.Option>>(emptyList())
    private var storageFat32 by mutableStateOf(false)
    private val pickGameStorage = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedPath(r.data)?.let { path -> setGameStorage(path, GameStorage.labelFor(this, path)) }
    }
    private var steamLibraries by mutableStateOf<List<SteamLibraries.Entry>>(emptyList())
    private var foundSteamLibraries by mutableStateOf<List<SteamLibraries.Found>>(emptyList())
    private var allFilesAccessMissing by mutableStateOf(false)
    private var steamLibraryScan = 0
    private val pickSteamLibrary = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = if (r.resultCode == RESULT_OK) InAppFilePicker.pickedPath(r.data) else null
        if (path != null) addSteamLibrary(path)
    }

    private fun addSteamLibrary(path: String) {
        Thread({
            val result = SteamLibraries.add(this, path)
            val fat32 = result is SteamLibraries.AddResult.Added && GameStorage.isFat32(result.entry.path)
            ui.post {
                steamLibraries = SteamLibraries.list(this)
                refreshFoundSteamLibraries()
                refresh()
                when {
                    result is SteamLibraries.AddResult.Refused ->
                        android.widget.Toast.makeText(this, getString(R.string.main_storage_not_usable, result.reason), android.widget.Toast.LENGTH_LONG).show()
                    result is SteamLibraries.AddResult.Added && result.entry.path != path ->
                        android.widget.Toast.makeText(this, getString(R.string.libraries_used_inner, result.entry.label), android.widget.Toast.LENGTH_LONG).show()
                }
                if (fat32) android.widget.Toast.makeText(this, R.string.main_storage_fat32, android.widget.Toast.LENGTH_LONG).show()
            }
        }, "steam-library-add").start()
    }

    private fun refreshFoundSteamLibraries() {
        allFilesAccessMissing = com.droiddeck.launcher.files.AllFilesAccess.missing()
        val scan = ++steamLibraryScan
        Thread({
            val found = SteamLibraries.found(this)
            ui.post { if (scan == steamLibraryScan) foundSteamLibraries = found }
        }, "steam-library-scan").start()
    }
    private var romsDir by mutableStateOf<String?>(null)
    private var steamGames by mutableStateOf<List<Library.SteamGame>>(emptyList())
    private var steamGamesX64 by mutableStateOf(false)
    @Volatile private var componentSweepDone = false
    @Volatile private var componentSweepSession: String? = null
    private var emulatorList by mutableStateOf<List<Library.Emulator>>(emptyList())
    private var runningLabel by mutableStateOf<String?>(null)
    private var logsEnabled by mutableStateOf(true)
    private var enhancedDiagnosticsArmed by mutableStateOf(false)
    private var gameDebugLogsEnabled by mutableStateOf(false)
    private var gameDebugLogsNeedsRestart by mutableStateOf(false)
    private var vacDiagnostics by mutableStateOf(false)
    private var agentCommands by mutableStateOf(false)
    private var graphicsLogs by mutableStateOf(false)
    private var buildWatermark by mutableStateOf(true)
    private var steamGpuDrawing by mutableStateOf(false)
    private var bridgeFellBack by mutableStateOf(false)
    private var bridgeFellBackMemory by mutableStateOf(false)
    private var clearCachedApps by mutableStateOf(false)
    private var adbPaired by mutableStateOf(false)
    private var backgroundAppLimit by mutableStateOf(com.droiddeck.launcher.core.BackgroundAppLimit.OFF)
    private var showRoms by mutableStateOf(false)
    private var homeAppSelected by mutableStateOf(false)
    private var homeScreenEnabled by mutableStateOf(false)
    private var defaultHomeLabel by mutableStateOf<String?>(null)
    private var androidApps by mutableStateOf<List<HomeApp.LaunchableApp>>(emptyList())
    private var androidAppsListing = 0
    private val packageCallback = object : android.content.pm.LauncherApps.Callback() {
        private fun changed() {
            refreshAndroidApps()
            if (HomeWidgets.providers != null) HomeWidgets.refreshProviders(this@FrontEndActivity)
        }
        override fun onPackageRemoved(packageName: String, user: android.os.UserHandle) = changed()
        override fun onPackageAdded(packageName: String, user: android.os.UserHandle) = changed()
        override fun onPackageChanged(packageName: String, user: android.os.UserHandle) = changed()
        override fun onPackagesAvailable(packageNames: Array<out String>, user: android.os.UserHandle, replacing: Boolean) = changed()
        override fun onPackagesUnavailable(packageNames: Array<out String>, user: android.os.UserHandle, replacing: Boolean) = changed()
        override fun onShortcutsChanged(packageName: String, shortcuts: MutableList<android.content.pm.ShortcutInfo>, user: android.os.UserHandle) {
            if (homeAppSelected) HomePins.refresh(this@FrontEndActivity)
        }
    }
    private var secondScreenDisplays by mutableStateOf<List<SecondScreenDisplay>>(emptyList())
    private var ownScreen by mutableStateOf<SecondScreenDisplay?>(null)
    private var dualDisplayId by mutableStateOf(-1)
    private var dualScreenDevice by mutableStateOf(false)
    private var dualScreenMode by mutableStateOf(com.droiddeck.launcher.input.DualScreen.MODE_AUTO)
    private var dualScreenSessions by mutableStateOf(com.droiddeck.launcher.input.DualScreen.MODE_AUTO)
    private var dualScreenControls by mutableStateOf(true)
    private var androidTextFieldKeyboard by mutableStateOf(false)
    private var launcherStarted = false
    private lateinit var displayManager: DisplayManager
    private val secondScreenDisplayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshSecondScreenDisplays()
        override fun onDisplayRemoved(displayId: Int) = refreshSecondScreenDisplays()
        override fun onDisplayChanged(displayId: Int) = refreshSecondScreenDisplays()
    }
    private val bottomScreenListener: () -> Unit = { refreshSecondScreenDisplays() }
    private val secondScreenTouchListener = object : android.hardware.input.InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshSecondScreenDisplays()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshSecondScreenDisplays()
        override fun onInputDeviceChanged(deviceId: Int) = refreshSecondScreenDisplays()
    }

    private val homeRoleRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        homeChoiceOpen = false
        HomeApp.releaseUnusedHomeEntry(this)
        refreshHomeAppState()
    }
    private val gameSpaceAdd = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        homeChoiceOpen = false
        if (HomeApp.inGameSpace(this)) enableHomeScreen()
        else refreshHomeAppState()
    }
    private var homeChoiceOpen = false
    private var gameSpaceOffered = false

    override fun startActivity(intent: Intent?) {
        val compat = protons.protonBusyId != null || ProtonExtras.installInProgress
        val checkBusy = intent?.component?.className == SessionActivity::class.java.name &&
            SessionLaunchGate.shouldCheckBusyState(intent, SessionState.running)
        if (checkBusy) {
            if (compatLaunch != null) return
            when {
                busy || LinuxRuntimeInstaller.isBusy() || saveBusy != null -> {
                    android.widget.Toast.makeText(this, R.string.main_wait_runtime, android.widget.Toast.LENGTH_SHORT).show()
                    return
                }
                SessionState.installing != null && !SessionState.running -> {
                    android.widget.Toast.makeText(this, R.string.main_wait_desktop_install, android.widget.Toast.LENGTH_SHORT).show()
                    return
                }
                compat -> Unit
                pkgStage != null -> {
                    android.widget.Toast.makeText(this, R.string.main_wait_desktop_install, android.widget.Toast.LENGTH_SHORT).show()
                    return
                }
            }
        }
        if (intent?.component?.className == SessionActivity::class.java.name) {
            if (flood != null) return
            val from = com.droiddeck.launcher.ui.LaunchOrigin.take()
            if (from != null && !SessionState.running && com.droiddeck.launcher.ui.Motion.scale != 0f) {
                flood = PendingFlood(from, intent)
                return
            }
            com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
            if (checkBusy && compat) {
                waitForCompat(intent)
                return
            }
        }
        super.startActivity(intent)
        if (intent?.component?.className == SessionActivity::class.java.name) {
            sessionLaunches++
            // a thaw arrives as the card it was frozen as, not as a rising window
            if (intent.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false)) overridePendingTransition(0, 0)
            else overridePendingTransition(R.anim.session_rise, R.anim.session_hold)
        }
    }

    private fun launchFlooded(f: PendingFlood) {
        if (flood !== f) return
        if (busy || LinuxRuntimeInstaller.isBusy() || (SessionState.installing != null && !SessionState.running) ||
            protons.protonBusyId != null || ProtonExtras.installInProgress || pkgStage != null || saveBusy != null) {
            flood = null
            floodProgress = 0f
            com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
            if (saveBusy != null) android.widget.Toast.makeText(this, R.string.main_wait_runtime, android.widget.Toast.LENGTH_SHORT).show()
            else if (!busy && !LinuxRuntimeInstaller.isBusy() && !(SessionState.installing != null && !SessionState.running) &&
                (protons.protonBusyId != null || ProtonExtras.installInProgress)) {
                compatFlood = com.droiddeck.launcher.ui.Themes.byId(theme).signal
                waitForCompat(f.intent)
            }
            return
        }
        val signal = com.droiddeck.launcher.ui.Themes.byId(theme).signal
        super.startActivity(f.intent.putExtra(com.droiddeck.launcher.ui.EXTRA_FLOOD, signal.toArgb()))
        overridePendingTransition(0, 0)
    }

    private fun waitForCompat(next: Intent, menuInstall: Boolean = protons.protonBusyId != null) {
        if (compatLaunch != null) return
        protons.yieldToLaunch(desktop = next.getStringExtra(SessionService.EXTRA_MODE) == SessionService.MODE_DESKTOP)
        com.droiddeck.launcher.ui.LaunchOrigin.take()
        com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
        val waiting = CompatLaunch(Intent(next), com.droiddeck.launcher.session.LoadingState(this), menuInstall)
        compatLaunch = waiting
        val poll = object : Runnable {
            override fun run() {
                if (isDestroyed || isFinishing || compatLaunch !== waiting) return
                if (protons.protonBusyId != null || ProtonExtras.installInProgress) {
                    waiting.menuInstall = waiting.menuInstall || protons.protonBusyId != null
                    val percent = if (protons.protonBusyId != null) protons.protonPercent else -1
                    val stage = protons.protonStage ?: getString(R.string.load_compat_wait)
                    waiting.loading.say(if (percent >= 0) getString(R.string.load_compat_progress, stage, percent) else stage,
                        com.droiddeck.launcher.session.LoadingState.Topic.RUNTIME, readable = true)
                    waiting.loading.percent = percent
                    waiting.loading.tick()
                    ui.postDelayed(this, 250)
                    return
                }
                if (!compatLaunchVisible) { ui.postDelayed(this, 250); return }
                val problem = protons.protonProblem.takeIf { waiting.menuInstall }
                if (problem == null && (busy || LinuxRuntimeInstaller.isBusy() || saveBusy != null || (SessionState.installing != null && !SessionState.running) || pkgStage != null)) {
                    waiting.loading.say(pkgStage ?: saveBusy ?: stage.takeIf { it.isNotBlank() } ?: getString(R.string.main_wait_runtime),
                        com.droiddeck.launcher.session.LoadingState.Topic.RUNTIME, readable = true)
                    waiting.loading.percent = if (pkgStage != null) pkgPercent else if (saveBusy != null) -1 else percent
                    waiting.loading.tick()
                    ui.postDelayed(this, 250)
                    return
                }
                compatLaunchPoll = null
                if (problem != null) waiting.loading.showEnded(problem)
                else {
                    compatLaunch = null
                    startActivity(waiting.intent)
                }
            }
        }
        compatLaunchPoll = poll
        poll.run()
    }

    private fun cancelCompatLaunch() {
        compatLaunchPoll?.let(ui::removeCallbacks)
        compatLaunchPoll = null
        compatLaunch = null
        compatFlood = null
    }

    private fun restoreCompatLaunch(state: Bundle) {
        savedIntent(state, KEY_COMPAT_LAUNCH)?.let { next ->
            val problem = state.getString(KEY_COMPAT_PROBLEM)
            if (problem == null) waitForCompat(next, state.getBoolean(KEY_COMPAT_MENU_INSTALL))
            else compatLaunch = CompatLaunch(next,
                com.droiddeck.launcher.session.LoadingState(this).apply { showEnded(problem) }, false)
        }
    }

    private fun saveCompatLaunch(state: Bundle) {
        compatLaunch?.let {
            state.putParcelable(KEY_COMPAT_LAUNCH, it.intent)
            state.putBoolean(KEY_COMPAT_MENU_INSTALL, it.menuInstall)
            if (it.loading.ended) state.putString(KEY_COMPAT_PROBLEM, it.loading.step)
        }
    }

    private var shortcutPicker by mutableStateOf(false)
    private var shortcutLibraryScanning by mutableStateOf(false)
    @Volatile private var libraryScanGeneration = 0
    private class SoundtrackRemoval(val op: Int, var scan: Int, var settled: Boolean)
    private val soundtrackRemovals = HashMap<String, SoundtrackRemoval>()
    private var soundtrackOp = 0
    private var soundtrackAddScan = -1
    private val soundtrackWork = java.util.concurrent.ThreadPoolExecutor(
        // One at a time, in order. No core thread: an idle one stays behind each recreated activity until the executor is collected.
        0, 1, 10, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
    ) { r -> Thread(r, "soundtrack-work").apply { isDaemon = true } }
    @Volatile private var lastComponentRestore = 0L
    @Volatile private var componentRestoreRetry = false
    private val componentRestoreLock = Any()

    private fun retryComponentRestore() {
        val run = synchronized(componentRestoreLock) {
            componentRestoreRetry = false
            val now = android.os.SystemClock.elapsedRealtime()
            (!isDestroyed && now - lastComponentRestore >= COMPONENT_RESTORE_MS).also { if (it) lastComponentRestore = now }
        }
        if (run) Thread({
            runCatching { com.droiddeck.launcher.frontend.AutoComponents.restoreMissing(this) }.onFailure { Log.w(TAG, "components: restore failed", it) }
        }, "components-restore").start()
    }
    private var gameLinkReading = false
    private var gameLinkTried = false
    private var gameSyncFolder by mutableStateOf<String?>(null)
    private fun pickGameExport(game: Library.SteamGame?) {
        pickSave(LauncherJobs.SavePicker.DIRECTORY,
            InAppFilePicker.buildDirIntent(this, getString(R.string.game_file_folder), gameSyncFolder)) { a, folder ->
            a.saveAction(a.getString(R.string.game_frontend_files)) {
                var skipped: String? = null
                val saved = if (game != null) GameFiles.export(a, folder, game)
                else {
                    skipped = GameFileSync.skippedMessage(a, GameFileSync.enable(a, folder))
                    folder
                }
                a.ui.post {
                    a.gameSyncFolder = GameFileSync.folder(a)
                }
                skipped ?: a.getString(R.string.game_file_exported, saved.path)
            }
        }
    }

    private fun switchLauncherIcon(style: String): Boolean {
        val before = LauncherIcon.current(this)
        LauncherIcon.set(this, style)
        launcherIcon = LauncherIcon.current(this)
        if (launcherIcon == before) return false
        restartLauncher()
        return true
    }

    // recreate() leaves this activity's window drawing nothing and ignoring input on some devices (#2668).
    private fun restartLauncher() {
        val handoff = LauncherHandoff.put(Bundle().also(::saveLauncherState))
        switchPoll?.let { ui.removeCallbacks(it) }
        switchPoll = null
        switchingTo = null
        queuedLaunch.clear()
        cancelCompatLaunch()
        startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(LauncherIcon.activity(this))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(com.droiddeck.launcher.stores.download.StoreDownloadService.EXTRA_NAV, "setup:launcher")
            .putExtra(EXTRA_RESTARTED, true).putExtra(EXTRA_HANDOFF, handoff))
        finishAndRemoveTask()
    }

    /** The intent for a launcher that carries on from [saved] without running this one's link or game again. */
    internal fun successor(saved: Bundle): Intent = Intent(this, FrontEndActivity::class.java)
        .putExtra(EXTRA_RESTARTED, true).putExtra(EXTRA_HANDOFF, LauncherHandoff.put(saved))

    private fun readGameIntent(request: Intent, fresh: Boolean = true) {
        acceptHandoff(request)
        readRecovery()
        request.getStringExtra(com.droiddeck.launcher.stores.download.StoreDownloadService.EXTRA_NAV)?.let { navRequest = it; request.removeExtra(com.droiddeck.launcher.stores.download.StoreDownloadService.EXTRA_NAV) }
        request.data?.takeIf { com.droiddeck.launcher.nexus.NexusOAuth.available && com.droiddeck.launcher.nexus.NexusOAuth.isCallback(it) }?.let { uri ->
            if (fresh && request.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) com.droiddeck.launcher.nexus.NexusOAuth.receive(this, uri)
            navRequest = com.droiddeck.launcher.ui.NEXUS_TAB
            shortcutLaunch = true
            request.data = null
            request.action = Intent.ACTION_MAIN
            gameLinkReading = false
            syncDualPanel()
            return
        }
        request.data?.takeIf { com.droiddeck.launcher.nexus.NexusOAuth.available }?.let(com.droiddeck.launcher.nexus.NexusInstaller::parseLink)?.let { link ->
            com.droiddeck.launcher.nexus.NexusInstaller.incoming = link
            navRequest = com.droiddeck.launcher.ui.NEXUS_TAB
            shortcutLaunch = true
            request.data = null
            request.action = Intent.ACTION_MAIN
            gameLinkReading = false
            syncDualPanel()
            return
        }
        com.droiddeck.launcher.update.UpdateLink.parse(request.data)?.let { link ->
            shortcutLaunch = true
            request.data = null
            request.action = Intent.ACTION_MAIN
            gameLinkReading = false
            if (fresh && request.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
                navRequest = "updates"
                updates.open(link)
            }
            syncDualPanel()
            return
        }
        request.data?.takeIf { it.scheme == "droiddeck" && it.host == "settings" }?.let { uri ->
            val section = uri.pathSegments.firstOrNull()
            val tabs = setOf("storage", "sync", "downloads", "decky", "boot-movies", "npu") +
                if (com.droiddeck.launcher.nexus.NexusOAuth.available) setOf("nexus") else emptySet()
            navRequest = if (section in tabs) section
                else "settings:" + (com.droiddeck.launcher.ui.SettingsSection.of(section) ?: com.droiddeck.launcher.ui.SettingsSection.OVERVIEW).key
            shortcutLaunch = true
            request.data = null
            request.action = Intent.ACTION_MAIN
            gameLinkReading = false
            syncDualPanel()
            return
        }
        if (navRequest == com.droiddeck.launcher.core.AppUiPrefs.HOME_PAGE_APPS) {
            homeAppSelected = HomeApp.isHomeScreenEnabled(this) && HomeApp.isDefault(this)
            if (!homeAppSelected) navRequest = null
        }
        shortcutPicker = request.action == Intent.ACTION_CREATE_SHORTCUT
        if (shortcutPicker) {
            steamGames = emptyList()
            shortcutLibraryScanning = true
        } else shortcutLibraryScanning = false
        gameLinkReading = false
        gameLinkTried = false
        shortcutLaunch = false
        val userAppKey = com.droiddeck.launcher.frontend.UserAppShortcuts.read(request)
        if (userAppKey != null) {
            shortcutLaunch = true
            request.data = null
            request.action = Intent.ACTION_MAIN
            handleUserAppLink(userAppKey, request)
            return
        }
        val soundtrackId = com.droiddeck.launcher.frontend.SoundtrackShortcuts.read(request)
        if (soundtrackId != null) {
            shortcutLaunch = true
            navRequest = if ("soundtracks" !in com.droiddeck.launcher.ui.NavTabs.hidden) "sound:$soundtrackId" else "app:$soundtrackId"
            request.data = null
            request.action = Intent.ACTION_MAIN
            return
        }
        if (GameLaunchIntent.accepts(request.action)) {
            val ticket = launchCoordinator.beginLink(request)
            gameLinkReading = true
            com.droiddeck.launcher.ui.DualScreenPanel.hide(taskId)
            val copy = Intent(request)
            Thread({
                val game = GameLaunchIntent.read(this, copy)
                ui.post {
                    if (intent === request && !isDestroyed) {
                        gameLinkReading = false
                        if (!launchCoordinator.resolve(ticket, game)) {
                            clearGameLinkIntent(request)
                            syncDualPanel()
                            return@post
                        }
                        if (game == null) {
                            launchCoordinator.consume(ticket)
                            syncDualPanel()
                            android.widget.Toast.makeText(this, R.string.game_link_invalid, android.widget.Toast.LENGTH_LONG).show()
                        } else {
                            handleGameLink(steamGames, scanned = false, ticket = ticket)
                            refresh()
                        }
                    }
                }
            }, "game-launch-file").start()
        }
    }

    private fun beginUiLaunch(): LaunchTicket {
        val dropped = launchCoordinator.pendingLink()
        val ticket = launchCoordinator.beginLaunch()
        clearUncommittedUiLaunch()
        if (dropped != null) {
            gameLinkReading = false
            if (intent === dropped.owner) clearGameLinkIntent(dropped.owner)
            syncDualPanel()
        }
        return ticket
    }

    private fun clearGameLinkIntent(link: Intent) {
        link.data = null
        link.action = Intent.ACTION_MAIN
        link.removeExtra(GameLaunchIntent.EXTRA_APP_ID)
    }

    private fun launchGame(
        game: Library.SteamGame,
        returnHome: Boolean = false,
        onHandled: () -> Unit = {},
        onSettled: () -> Unit = {},
        ticket: LaunchTicket? = null,
    ) {
        if (!SessionPrefs.soundtracksIngame(this)) com.droiddeck.launcher.playback.SoundtrackController.pause(this)
        if (pkgStage != null) {
            ticket?.let(launchCoordinator::releaseHandling)
            onHandled()
            android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val request = ticket ?: beginUiLaunch()
        if (!launchCoordinator.isCurrent(request)) {
            onHandled()
            return
        }
        val files = game.gameFiles?.takeIf { game.source == com.droiddeck.launcher.stores.Store.XBOX.id }
        val steamClient = Library.fromSteamClient(game)
        if (files == null && !steamClient) {
            startAndSettle(game, returnHome, onHandled, request, onSettled)
            return
        }
        val app = applicationContext
        Thread({
            val refused = files != null && com.droiddeck.launcher.stores.xbox.XboxManifest.needsAppModel(files)
            val uncached = steamClient && !com.droiddeck.launcher.session.NoSteamLaunch.enabled(app, game) &&
                com.droiddeck.launcher.session.OfflineMode.lacksAppInfo(app, game.appId)
            ui.post {
                when {
                    !launchCoordinator.isCurrent(request) || isFinishing || isDestroyed -> {
                        launchCoordinator.releaseHandling(request)
                        onHandled()
                    }
                    refused -> {
                        onHandled()
                        android.widget.Toast.makeText(this, getString(R.string.game_needs_app_model, game.name), android.widget.Toast.LENGTH_LONG).show()
                        onSettled()
                    }
                    else -> {
                        if (uncached) android.widget.Toast.makeText(this, getString(R.string.game_steam_offline_uncached, game.name), android.widget.Toast.LENGTH_LONG).show()
                        startAndSettle(game, returnHome, onHandled, request, onSettled)
                    }
                }
            }
        }, "game-launch-check").start()
    }

    private fun startGame(game: Library.SteamGame, returnHome: Boolean, onHandled: () -> Unit, ticket: LaunchTicket): Boolean {
        if (com.droiddeck.launcher.session.NoSteamLaunch.enabled(this, game)) return launchWithoutSteam(game, returnHome, onHandled, ticket)
        onHandled()
        return startWithSteam(game, returnHome)
    }

    /** Starts the game, then settles its launch. */
    private fun startAndSettle(
        game: Library.SteamGame, returnHome: Boolean, onHandled: () -> Unit, ticket: LaunchTicket, onSettled: () -> Unit,
    ) {
        fun settle(started: Boolean) = if (started) onSettled() else launchCoordinator.releaseHandling(ticket)
        // Steam starts the game, so the session gets its trainers here, as in launchWithoutSteam.
        val app = applicationContext
        val folder = game.gameFiles?.path
        val wantsTrainers = folder != null &&
            runCatching { com.droiddeck.launcher.frontend.Trainers.load(app, folder).any { it.enabled } }.getOrDefault(false)
        if (!wantsTrainers || !com.droiddeck.launcher.session.NoSteamLaunch.needsAddedGame(game) ||
            com.droiddeck.launcher.session.NoSteamLaunch.enabled(this, game)) {
            settle(startGame(game, returnHome, onHandled, ticket))
            return
        }
        Thread({
            val added = runCatching { com.droiddeck.launcher.session.NoSteamLaunch.addedGame(app, game) }.getOrNull()
            val trainers = runCatching {
                added?.let { com.droiddeck.launcher.frontend.Trainers.entriesJson(app, it) }.orEmpty()
            }.getOrDefault("")
            val trainerGame = added?.let { com.droiddeck.launcher.frontend.Trainers.gameExe(app, it) }.orEmpty()
            ui.post {
                onHandled()
                settle(launchCoordinator.isCurrent(ticket) && !isFinishing && !isDestroyed &&
                    startWithSteam(game, returnHome, trainers, trainerGame))
            }
        }, "game-trainers").start()
    }

    private fun startWithSteam(
        game: Library.SteamGame, returnHome: Boolean, trainers: String? = null, trainerGame: String? = null,
    ): Boolean {
        if (SessionState.running && !SessionState.closing) {
            if (SessionState.mode != SessionService.MODE_STEAM) {
                android.widget.Toast.makeText(this, R.string.game_link_session_busy, android.widget.Toast.LENGTH_LONG).show()
                return true
            }
            val steamVr = game.gameIdString == com.droiddeck.launcher.gpu.SteamVr.APP_ID
            if (!steamVr && !SessionService.launchGame(this, game.gameIdString, trainers, trainerGame)) {
                android.widget.Toast.makeText(this, R.string.game_link_failed, android.widget.Toast.LENGTH_LONG).show()
                return false
            }
            Library.recordPlayed(this, game)
            startActivity(Intent(this, SessionActivity::class.java).setAction(SessionService.ACTION_RESUME)
                .putExtra(SessionActivity.EXTRA_STEAMVR, steamVr)
                .returnTo(returnHome)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            return true
        }
        val next = Intent(this, SessionActivity::class.java)
            .returnTo(returnHome)
            .apply {
                if (game.gameIdString == com.droiddeck.launcher.gpu.SteamVr.APP_ID) {
                    putExtra(SessionActivity.EXTRA_STEAMVR, true)
                } else {
                    putExtra(SessionService.EXTRA_STEAM_URL,
                        com.droiddeck.launcher.frontend.GameLaunchLink.steamUrl(game.gameIdString))
                    putExtra(SessionService.EXTRA_FRONTEND_STEAM_GAME, true)
                }
                if (trainers != null) putExtra(SessionService.EXTRA_TRAINERS, trainers)
                if (trainerGame != null) putExtra(SessionService.EXTRA_TRAINER_GAME, trainerGame)
            }
            .playing(game)
        return startSession(next, steamSession = true)
    }

    private fun Intent.playing(game: Library.SteamGame): Intent =
        apply { if (game.library == Library.ADDED || game.library == Library.STEAM_SHORTCUT) putExtra(SessionActivity.EXTRA_PLAYED_GAME, game.gameIdString) }

    private fun recordPlayed(intent: Intent) {
        intent.getStringExtra(SessionActivity.EXTRA_PLAYED_GAME)?.let { Library.recordPlayed(this, it) }
    }

    private fun Intent.returnTo(returnHome: Boolean): Intent {
        val task = taskId
        return putExtra(SessionActivity.EXTRA_RETURN_HOME, returnHome)
            .apply { if (returnHome) putExtra(SessionActivity.EXTRA_LINK_TASK, task) }
    }

    private fun launchWithoutSteam(
        game: Library.SteamGame,
        returnHome: Boolean,
        onHandled: () -> Unit = {},
        ticket: LaunchTicket? = null,
    ): Boolean {
        if (pkgStage != null) {
            onHandled()
            android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        val app = applicationContext
        val request = ticket ?: beginUiLaunch()
        if (!launchCoordinator.isCurrent(request)) {
            onHandled()
            return false
        }
        Thread({
            val added = if (com.droiddeck.launcher.session.NoSteamLaunch.needsAddedGame(game)) runCatching { com.droiddeck.launcher.session.NoSteamLaunch.addedGame(app, game) }.getOrNull() else null
            val shortcut = if (game.library == Library.STEAM_SHORTCUT) runCatching { com.droiddeck.launcher.frontend.SteamShortcuts.entry(app, game) }.getOrNull() else null
            val command = com.droiddeck.launcher.session.NoSteamLaunch.command(game, added, shortcut)
            val trainers = runCatching {
                added?.let { com.droiddeck.launcher.frontend.Trainers.entriesJson(app, it) }.orEmpty()
            }.getOrDefault("")
            val trainerGame = added?.let { com.droiddeck.launcher.frontend.Trainers.gameExe(app, it) }.orEmpty()
            ui.post {
                onHandled()
                if (!launchCoordinator.isCurrent(request) || isFinishing || isDestroyed) {
                    launchCoordinator.releaseHandling(request)
                    return@post
                }
                // The shortcut can no longer be started directly, such as when its ID became shared; Steam still can.
                if (command == null && game.library == Library.STEAM_SHORTCUT) {
                    if (!startWithSteam(game, returnHome, trainers, trainerGame)) launchCoordinator.releaseHandling(request)
                    return@post
                }
                if (command == null) {
                    launchCoordinator.releaseHandling(request)
                    android.widget.Toast.makeText(this, R.string.game_link_failed, android.widget.Toast.LENGTH_LONG).show()
                    return@post
                }
                com.droiddeck.launcher.session.NoSteamLaunch.remember(command)
                val next = Intent(this, SessionActivity::class.java)
                    .returnTo(returnHome)
                    .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_RUN)
                    .putExtra(SessionService.EXTRA_PROGRAM, command.program)
                    .putExtra(SessionService.EXTRA_PROGRAM_ARGS, command.args.toTypedArray())
                    .putExtra(SessionService.EXTRA_GAME_ID, com.droiddeck.launcher.session.NoSteamLaunch.scope(game))
                    .putExtra(SessionService.EXTRA_TRAINERS, trainers)
                    .putExtra(SessionService.EXTRA_TRAINER_GAME, trainerGame)
                    .playing(game)
                when {
                    !SessionState.running || SessionState.closing -> startSessionOrWait(next)
                    command.program == com.droiddeck.launcher.session.NoSteamLaunch.BATTLENET && handToBattleNet(command.args, next, request, returnHome) -> {}
                    SessionState.mode == SessionService.MODE_RUN && SessionState.program == command.program && SessionState.programArgs == command.args -> {
                        recordPlayed(next)
                        startActivity(Intent(this, SessionActivity::class.java).setAction(SessionService.ACTION_RESUME)
                            .returnTo(returnHome)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    }
                    else -> pendingSwitch = next
                }
            }
        }, "no-steam-launch").start()
        return true
    }

    private fun opensEpicLauncher(next: Intent): Boolean =
        next.getStringExtra(SessionService.EXTRA_PROGRAM) == com.droiddeck.launcher.session.NoSteamLaunch.EPIC ||
            next.getStringExtra(SessionService.EXTRA_STEAM_URL) == com.droiddeck.launcher.frontend.GameLaunchLink.steamUrl(
                com.droiddeck.launcher.stores.epic.EpicClient.gameId(com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId))

    private fun uninstallEpicLauncher() {
        if (com.droiddeck.launcher.stores.epic.EpicClient.uninstalling) return
        com.droiddeck.launcher.stores.epic.EpicClient.uninstalling = true
        pendingSwitch?.takeIf(::opensEpicLauncher)?.let { pendingSwitch = null }
        switchingTo?.takeIf(::opensEpicLauncher)?.let {
            switchPoll?.let { poll -> ui.removeCallbacks(poll) }
            switchPoll = null
            switchingTo = null
        }
        if (SessionState.running) SessionService.stop(this)
        val app = applicationContext
        val deadline = android.os.SystemClock.uptimeMillis() + SESSION_SWITCH_WAIT_MS
        Thread({
            while ((SessionState.running || SessionState.phase !in SESSION_ENDED) && android.os.SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(SESSION_SWITCH_POLL_MS)
            }
            val ended = !SessionState.running && SessionState.phase in SESSION_ENDED
            val done = try {
                ended && com.droiddeck.launcher.stores.epic.EpicClient.uninstall(app)
            } finally {
                com.droiddeck.launcher.stores.epic.EpicClient.uninstalling = false
            }
            ui.post {
                if (!isDestroyed) refresh()
                android.widget.Toast.makeText(app, if (done) R.string.epic_client_uninstalled else R.string.epic_client_uninstall_failed,
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }, "epic-uninstall").start()
    }

    private fun openEpicLauncher(): Boolean {
        if (com.droiddeck.launcher.stores.epic.EpicClient.uninstalling) {
            android.widget.Toast.makeText(this, R.string.epic_client_uninstalling, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        if (pkgStage != null) {
            android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        val ticket = beginUiLaunch()
        if (!com.droiddeck.launcher.stores.epic.EpicClient.launcherRunning(this) && !com.droiddeck.launcher.stores.epic.EpicClient.fexReady(this)) {
            com.droiddeck.launcher.stores.epic.EpicClient.requestFex(this)
            android.widget.Toast.makeText(this, R.string.epic_client_needs_fex, android.widget.Toast.LENGTH_LONG).show()
            if (!SessionState.running || SessionState.closing) startSteamSession()
            else if (SessionState.mode == SessionService.MODE_STEAM) startActivity(Intent(this, SessionActivity::class.java)
                .setAction(SessionService.ACTION_RESUME).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            return true
        }
        if (com.droiddeck.launcher.session.NoSteamLaunch.enabled(this, com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId)) {
            com.droiddeck.launcher.stores.epic.EpicClient.launcherEntry(this, Library.EPIC_LAUNCHER_NAME)?.let { return launchWithoutSteam(it, false) }
        }
        val launcher = Intent(this, SessionActivity::class.java)
            .putExtra(SessionActivity.EXTRA_RETURN_HOME, false)
            .putExtra(SessionService.EXTRA_STEAM_URL, com.droiddeck.launcher.frontend.GameLaunchLink.steamUrl(
                com.droiddeck.launcher.stores.epic.EpicClient.gameId(com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId)))
        if (SessionState.running && SessionState.mode == SessionService.MODE_STEAM && !SessionState.closing) {
            val app = applicationContext
            val shortcut = com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId
            val listed = com.droiddeck.launcher.frontend.AddedGames.inSteam(app, shortcut)
            if (listed && !SessionService.launchGame(this, com.droiddeck.launcher.stores.epic.EpicClient.gameId(shortcut))) {
                android.widget.Toast.makeText(this, R.string.game_link_failed, android.widget.Toast.LENGTH_LONG).show()
                return false
            }
            startActivity(Intent(this, SessionActivity::class.java).setAction(SessionService.ACTION_RESUME)
                .putExtra(SessionActivity.EXTRA_RETURN_HOME, false)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            if (!listed) Thread({
                com.droiddeck.launcher.frontend.AddedGamesPublisher.republish(app)
                val id = com.droiddeck.launcher.stores.epic.EpicClient.steamLauncherId(app) ?: shortcut
                ui.post {
                    if (!isDestroyed && launchCoordinator.isCurrent(ticket)) {
                        SessionService.launchGame(app, com.droiddeck.launcher.stores.epic.EpicClient.gameId(id))
                    }
                }
            }, "epic-launcher-open").start()
            return true
        }
        if (SessionState.running && !SessionState.closing) {
            pendingSwitch = launcher
            return true
        }
        return startSessionOrWait(launcher)
    }

    private fun startSessionOrWait(next: Intent): Boolean {
        val started = startSession(next, steamSession = next.hasExtra(SessionService.EXTRA_STEAM_URL) ||
            next.getStringExtra(SessionService.EXTRA_PROGRAM) in setOf(com.droiddeck.launcher.session.NoSteamLaunch.PROTON_RUN, com.droiddeck.launcher.session.NoSteamLaunch.BATTLENET))
        if (!started && (busy || LinuxRuntimeInstaller.isBusy())) android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
        return started
    }

    private fun startAfterSession(next: Intent) {
        if (com.droiddeck.launcher.stores.steam.SteamStore.blocksSession(next)) {
            android.widget.Toast.makeText(this, R.string.steam_store_session_wait, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        SessionService.stop(this)
        awaitSessionEnd(next, android.os.SystemClock.uptimeMillis() + SESSION_SWITCH_WAIT_MS)
    }

    private fun awaitSessionEnd(next: Intent, deadline: Long, source: String? = next.getStringExtra(com.droiddeck.launcher.session.DesktopLock.EXTRA_UNLOCK_SOURCE)) {
        switchingTo = next
        switchDeadline = deadline
        switchPoll?.let { ui.removeCallbacks(it) }
        val poll = object : Runnable {
            override fun run() {
                if (isDestroyed) return
                if (source != null && SessionState.instanceId != source) {
                    switchPoll = null
                    switchingTo = null
                    return
                }
                val waiting = SessionState.running || SessionState.phase !in SESSION_ENDED ||
                    !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                val closeScreen = SessionState.closeEndedScreen.takeUnless { waiting }
                if (waiting || closeScreen != null) {
                    if (android.os.SystemClock.uptimeMillis() < deadline) {
                        closeScreen?.invoke()
                        ui.postDelayed(this, SESSION_SWITCH_POLL_MS)
                    } else {
                        switchPoll = null
                        switchingTo = null
                        android.widget.Toast.makeText(this@FrontEndActivity, R.string.game_link_session_busy, android.widget.Toast.LENGTH_LONG).show()
                    }
                    return
                }
                switchPoll = null
                switchingTo = null
                if (com.droiddeck.launcher.stores.epic.EpicClient.uninstalling && opensEpicLauncher(next)) return
                startSessionOrWait(next)
            }
        }
        switchPoll = poll
        ui.postDelayed(poll, SESSION_SWITCH_POLL_MS)
    }

    private fun handleGameLink(games: List<Library.SteamGame>, scanned: Boolean = true, ticket: LaunchTicket? = null) {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val link = launchCoordinator.pendingLink() ?: return
        if (ticket != null && link.ticket !== ticket) return
        val request = link.request ?: return
        if (launchCoordinator.isHandling(link.ticket)) return
        if (ticket == null && !link.ownedBy(intent)) {
            // A refresh may only finish the link that belongs to the intent this activity shows.
            launchCoordinator.consume(link.ticket)
            return
        }
        val game = request.find(games, byTitle = scanned)
        if (!scanned && game == null) return
        gameLinkTried = true
        ui.postDelayed({
            if (!isDestroyed && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) syncDualPanel()
        }, LINK_PANEL_MS)
        val linkIntent = link.owner
        fun consume() {
            if (!launchCoordinator.consume(link.ticket)) return
            if (intent === linkIntent) clearGameLinkIntent(linkIntent)
        }
        if (game == null) {
            consume()
            syncDualPanel()
            android.widget.Toast.makeText(this,
                if (request.program != null) R.string.game_link_program_unknown else R.string.game_link_missing,
                android.widget.Toast.LENGTH_LONG).show()
        } else {
            if (!launchCoordinator.beginHandling(link.ticket)) return
            prepareAndLaunch(game, game.launchKey, link.ticket, returnHome = true, onSettled = ::consume)
        }
    }

    private fun launchUserApp(app: com.droiddeck.launcher.runtime.UserApps.App) = whenUnlocked {
        app.args.firstOrNull()?.let { Library.flatpakNames[it] = app.name }
        launchProgram(app.program, app.args.toTypedArray(), desktopProgram = true)
    }

    private fun openFlatpakApp(id: String, name: String) = whenUnlocked {
        Library.flatpakNames[id] = name
        launchProgram(com.droiddeck.launcher.runtime.FlatpakManager.LAUNCHER, arrayOf(id), desktopProgram = true)
    }

    private fun handleUserAppLink(key: String, request: Intent) {
        val context = applicationContext
        Thread({
            val app = runCatching { com.droiddeck.launcher.runtime.UserApps.list(context) }.getOrDefault(emptyList())
                .firstOrNull { it.key == key }
            ui.post {
                if (intent !== request || isFinishing || isDestroyed) return@post
                if (app == null) android.widget.Toast.makeText(this, R.string.user_apps_gone, android.widget.Toast.LENGTH_LONG).show()
                else launchUserApp(app)
            }
        }, "user-app-link").start()
    }

    private fun chooseGameShortcut(game: Library.SteamGame) {
        setResult(RESULT_OK, com.droiddeck.launcher.frontend.GameShortcuts.result(this, game))
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        restoreSavePickerOwner(savedInstanceState)
        setTheme(R.style.AppTheme)
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        SessionPrefs.sessionPrefs(this).registerOnSharedPreferenceChangeListener(suspendPrefListener)
        drivers.restartBlocked = ::runtimeChangesBlocked
        drivers.onRouteChanged = { ui.post { refreshSteamGpuDrawing() } }
        drivers.loadTpUbwcMode()
        // Frozen sessions of another app build cannot be thawed; without this they would sit unseen and keep their space.
        if (savedInstanceState == null && !SessionState.running) Thread({ com.droiddeck.launcher.session.SessionSnapshots.sweep(this) }, "snapshot-sweep").start()
        val handoff = if (savedInstanceState == null) LauncherHandoff.take(intent.getStringExtra(EXTRA_HANDOFF)) else null
        val saved = savedInstanceState ?: handoff
        pendingSessionLogExport = saved?.getString(KEY_PENDING_SESSION_LOG_EXPORT)?.let(::File)
        queuedLaunch.restore(
            saved?.let { androidx.core.os.BundleCompat.getParcelable(it, STATE_PENDING_GATE_LAUNCH, Intent::class.java) },
            saved?.getLong(STATE_PENDING_GATE_LAUNCH_AT, 0L) ?: 0L, System.currentTimeMillis(),
        )
        homeChoiceOpen = saved?.getBoolean(STATE_HOME_CHOICE_OPEN) == true
        gameSpaceOffered = saved?.getBoolean(STATE_GAME_SPACE_OFFERED) == true
        if (savedInstanceState == null) readIntegrationIntent(intent)
        val shortcutsFilter = android.content.IntentFilter(SteamIntegration.SHORTCUTS_STATUS)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(shortcutsInstallStatus, shortcutsFilter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(shortcutsInstallStatus, shortcutsFilter)
        if (GameLaunchIntent.accepts(intent.action) &&
            GameLaunchIntent.replayed(intent, savedInstanceState != null, savedInstanceState?.getString(STATE_PROCESS), PROCESS))
            clearGameLinkIntent(intent)
        readGameIntent(intent, fresh = savedInstanceState == null)
        // A Lab build is usually the agent's work, so the app comes back where the agent is.
        if (savedInstanceState == null && navRequest == null && com.droiddeck.launcher.lab.LabOverlay.promoted && com.droiddeck.launcher.agent.AgentTab.visible) navRequest = "agent"
        gameSyncFolder = GameFileSync.folder(this)
        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        refreshPhantomStatus()
        if (!SessionState.running) com.droiddeck.launcher.core.BackgroundAppLimit.restoreAsync(this)
        theme = SessionPrefs.theme(this)
        frameGenLabel = getString(R.string.frame_gen_off)
        frameGenMode = FrameGen.Mode.OFF
        appScale = com.droiddeck.launcher.core.AppUiPrefs.scale(this)
        val (cached, cachedX64) = com.droiddeck.launcher.frontend.LibraryCache.snapshot(this)
        steamGames = if (shortcutPicker) emptyList() else cached.filter { it.library != Library.STEAM_SHORTCUT }
        steamGamesX64 = cachedX64
        backActionsInverted = SessionPrefs.backActionsInverted(this)
        orientation = SessionPrefs.orientation(this)
        launcherOrientation = com.droiddeck.launcher.core.AppUiPrefs.orientation(this)
        requestedOrientation = launcherOrientation
        launcherFullscreenMode = SessionPrefs.launcherFullscreenMode(this)
        sessionFullscreenMode = SessionPrefs.sessionFullscreenMode(this)
        applyLauncherFullscreen()
        homePage = com.droiddeck.launcher.core.AppUiPrefs.homePage(this)
        launcherFullscreenMode = SessionPrefs.launcherFullscreenMode(this)
        sessionFullscreenMode = SessionPrefs.sessionFullscreenMode(this)
        launcherFrost = SessionPrefs.launcherFrost(this)
        frostWallpaper = SessionPrefs.frostWallpaper(this)
        frostCards = SessionPrefs.frostCards(this)
        frostTransparency = SessionPrefs.frostTransparency(this)
        frostCardTransparency = SessionPrefs.frostCardTransparency(this)
        frost.start()
        frost.prepare(launcherFrost && frostWallpaper)
        frost.show(frostShown())
        controllerHaptics = SessionPrefs.controllerHaptics(this)
        downloadSource = DownloadSource.mode(this)
        downloadMirror = DownloadSource.mirror(this)
        downloadPrefix = DownloadSource.custom(this)
        downloadProxy = DownloadSource.proxyHostPort(this)
        DownloadSource.probe()
        animationsEnabled = SessionPrefs.animationsEnabled(this)
        lowStorageWarning = SessionPrefs.lowStorageWarning(this)
        LauncherIcon.repair(this, intent?.component)
        launcherIcon = LauncherIcon.current(this)
        soundtracksIngame = SessionPrefs.soundtracksIngame(this)
        gameStoresSpeedTier = SessionPrefs.gameStoresSpeedTier(this)
        storesShowMature = SessionPrefs.storesShowMature(this)
        storesSort = SessionPrefs.storesSort(this)
        storesView = SessionPrefs.storesView(this)
        applyLauncherFullscreen()
        watchSystemBars()
        window.decorView.defaultFocusHighlightEnabled = false
        updates.start()
        setContent {
            val prootPack by com.droiddeck.launcher.core.AddonPack.PROOT.state.collectAsState()
            androidx.compose.runtime.LaunchedEffect(prootPack) {
                if (prootPack == com.droiddeck.launcher.core.AddonPack.State.Ready && installed == null) refresh()
            }
            val appsTabShown = "android-apps" !in com.droiddeck.launcher.ui.NavTabs.hidden
            androidx.compose.runtime.LaunchedEffect(appsTabShown) { if (appsTabShown && androidApps.isEmpty()) refreshAndroidApps() }
            val frostShown = frostShown()
            androidx.compose.runtime.LaunchedEffect(frostShown) { frost.show(frostShown) }
            val frostChoice = if (frostShown) com.droiddeck.launcher.ui.FrostChoice(frostTransparency, frostCards, frostCardTransparency) else null
            DroidDeckTheme(theme, appScale = appScale, frost = frostChoice) {
            val palette = com.droiddeck.launcher.ui.LocalPalette.current
            val veil = com.droiddeck.launcher.ui.LocalFrost.current
            val ground = if (frost.prepared) androidx.compose.ui.Modifier.background(veil ?: palette.background) else androidx.compose.ui.Modifier
            com.droiddeck.launcher.ui.FocusGlideHost(androidx.compose.ui.Modifier.fillMaxSize().then(ground).exposeTestTags()) {
                if (decky.deckyPendingZip != null) com.droiddeck.launcher.ui.DeckyZipWarningDialog(
                    onConfirm = { decky.confirmPluginZip() }, onCancel = { decky.cancelPluginZip() },
                )
                slowUsb?.let { drive ->
                    com.droiddeck.launcher.ui.SlowUsbDialog(drive, slowUsbNever, { slowUsbNever = it }) {
                        com.droiddeck.launcher.session.UsbLink.markShown(this, drive)
                        showSlowUsb(null)
                        checkUsbLink()
                    }
                }
                val page: (@Composable () -> Unit)? = when {
                    showPerformance -> { { PerformanceHost() } }
                    showComponents -> { { ComponentsHost() } }
                    showMapping -> { { MappingHost() } }
                    else -> null
                }
                com.droiddeck.launcher.ui.FloodBehind({ floodProgress }) {
                FrontEndScreen(
                    FrontEndState(
                        installed = installed, ready = ready, available = available?.version, removalPending = removalPending, runtimeActionsBlocked = runtimeChangesBlocked(),
                        vkBridge = vkBridge, venus = venus, venusHostVulkan = venusHostVulkan, vkBridgeSafe = vkBridgeSafe, bridgeProtonDxvk = bridgeProtonDxvk, adreno = adrenoGpu,
                        shortcutPicker = shortcutPicker,
                        preparingGames = preparingLaunches.keys,
                        shortcutLibraryScanning = shortcutLibraryScanning,
                        gameSyncFolder = gameSyncFolder,
                        busy = busy, stage = stage, percent = percent,
                        desktopInstalled = desktopInstalled, desktopPresent = desktopPresent,
                        offlineAccount = offlineAccount, offlineMode = offlineMode, offlineManually = offlineManually,
                        frameGenLabel = frameGenLabel, romsDir = romsDir, logsEnabled = logsEnabled,
                        enhancedDiagnosticsArmed = enhancedDiagnosticsArmed,
                        gameDebugLogsEnabled = gameDebugLogsEnabled, gameDebugLogsNeedsRestart = gameDebugLogsNeedsRestart,
                        vacDiagnostics = vacDiagnostics, agentCommands = agentCommands,
                        graphicsLogs = graphicsLogs, steamGpuDrawing = steamGpuDrawing, bridgeFellBack = bridgeFellBack, bridgeFellBackMemory = bridgeFellBackMemory,
                        buildWatermark = buildWatermark,
                        clearCachedApps = clearCachedApps, adbPaired = adbPaired, backgroundAppLimit = backgroundAppLimit,
                        tpUbwcMode = drivers.tpUbwcModeForDevice(), tpUbwcRestartRequired = drivers.tpUbwcRestartRequired(), canRestartApp = !runtimeChangesBlocked(),
                        steamGames = steamGames, steamGamesX64 = steamGamesX64, emulators = emulatorList, running = runningLabel,
                        frozenSessions = frozenSessions.map {
                            com.droiddeck.launcher.ui.FrozenEntry(
                                it.id, frozenName(it), it.savedAt, it.bytes, frozenPictures["${it.id}@${it.savedAt}"], it.gameId,
                                held = SessionState.running && it.id == com.droiddeck.launcher.session.SessionSnapshots.held,
                            )
                        },
                        sessionSnapshots = sessionSnapshots,
                        frameGen = FrameGen.mode(this),
                        lossless = lossless,
                        pageKey = if (showPerformance) "performance" else if (showComponents) "components" else if (showMapping) "controller-mapping" else null,
                        theme = theme,
                        language = com.droiddeck.launcher.core.AppLanguage.chosen(this),
                        appScale = appScale,
                        isHomeApp = homeAppSelected,
                        homeScreenEnabled = homeScreenEnabled,
                        defaultHomeLabel = defaultHomeLabel,
                        integration = integrationState,
                        integrationFocus = integrationFocus,
                        androidApps = androidApps,
                        secondScreenDisplays = secondScreenDisplays,
                        ownScreen = ownScreen,
                        dualScreen = dualDisplayId >= 0 && com.droiddeck.launcher.ui.DualScreenPanel.available,
                        dualScreenDevice = dualScreenDevice,
                        dualScreenMode = dualScreenMode,
                        dualScreenSessions = dualScreenSessions,
                        dualScreenControls = dualScreenControls,
                        androidTextFieldKeyboard = androidTextFieldKeyboard,
                        packages = packageRows,
                        packageCatalogLoading = catalogLoading,
                        packageBusyId = pkgId,
                        packageStage = pkgStage,
                        packagePercent = pkgPercent,
                        sessionRunning = SessionState.running,
                        battleNetInstalled = battleNetInstalled,
                        backActionsInverted = backActionsInverted,
                        buildLabel = BuildConfig.BUILD_LABEL,
                        oscMode = oscMode,
                        controller = controllerSettings,
                        updates = updates.state(),
                        phantomProcessStatus = phantomProcessStatus,
                        showPhantomGate = showPhantomGate,
                        orientation = orientation,
                        launcherOrientation = launcherOrientation,
                        homePage = homePage,
                        launcherFullscreenMode = launcherFullscreenMode,
                        sessionFullscreenMode = sessionFullscreenMode,
                        launcherFrost = launcherFrost,
                        frostWallpaper = frostWallpaper,
                        frostCards = frostCards,
                        frostTransparency = frostTransparency,
                        frostCardTransparency = frostCardTransparency,
                        frostSupported = frost.supported,
                        controllerHaptics = controllerHaptics,
                        downloadSource = downloadSource,
                        downloadMirror = downloadMirror,
                        downloadPrefix = downloadPrefix,
                        downloadProxy = downloadProxy,
                        animationsEnabled = animationsEnabled,
                        lowStorageWarning = lowStorageWarning,
                        launcherIcon = launcherIcon,
                        soundtracksEnabled = "soundtracks" !in com.droiddeck.launcher.ui.NavTabs.hidden,
                        soundtracksIngame = soundtracksIngame,
                        soundtracks = soundtracks,
                        soundtracksLoaded = soundtracksLoaded,
                        gameStoresSpeedTier = gameStoresSpeedTier,
                        navigate = navRequest,
                        addedGamesArt = addedGamesArt,
                        sgdbUserKey = sgdbUserKey,
                        storesShowMature = storesShowMature,
                        storesSort = storesSort,
                        storesView = storesView,
                        storeDownloadsActive = com.droiddeck.launcher.stores.StoresState.activeDownloads,
                    ),
                    FrontEndActions(
                        onPlay = { playSteam() },
                        onQueuePlaySteam = {
                            queuedLaunch.queue(Intent(this, SessionActivity::class.java).putExtra(SessionActivity.EXTRA_STEAMVR, false), System.currentTimeMillis())
                        },
                        onPlaySteamVr = { playSteamVr() },
                        onSteamUrl = { url ->
                            if (!SessionState.running) {
                                beginUiLaunch()
                                startSession(
                                    Intent(this, SessionActivity::class.java).putExtra(SessionService.EXTRA_STEAM_URL, url), steamSession = true,
                                )
                            }
                        },
                        onPlayDesktopUi = {
                            whenUnlocked {
                                beginUiLaunch()
                                startSession(Intent(this, SessionActivity::class.java)
                                    .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_STEAM)
                                    .putExtra(SessionService.EXTRA_STEAM_UI, "desktop"), steamSession = true)
                            }
                        },
                        onSteamGame = { g ->
                            if (shortcutPicker) chooseGameShortcut(g)
                            else if (g.launchKey !in preparingLaunches) prepareAndLaunch(g, g.launchKey)
                        },
                        onStoreGame = { store, id ->
                            val key = "${store.id}:$id"
                            if (pkgStage != null) {
                                android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
                            } else if (key !in preparingLaunches) {
                                val ticket = beginUiLaunch()
                                preparingLaunches = preparingLaunches + (key to ticket)
                                val app = applicationContext
                                Thread({
                                    val g = runCatching { com.droiddeck.launcher.stores.StoreLaunch.installedGame(app, store, id) }.getOrNull()
                                    runOnUiThread {
                                        if (g != null && launchCoordinator.isCurrent(ticket) && !isFinishing && !isDestroyed) {
                                            prepareAndLaunch(g, key, ticket)
                                        } else {
                                            finishPreparing(key, ticket)
                                            if (g == null && launchCoordinator.isCurrent(ticket) && !isFinishing && !isDestroyed) android.widget.Toast.makeText(this, R.string.stores_launch_not_registered, android.widget.Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }, "store-play").start()
                            }
                        },
                        onEpicLauncher = { openEpicLauncher() },
                        onUninstallEpicLauncher = { uninstallEpicLauncher() },
                        onGameShortcut = { g ->
                            if (g.soundtrack) com.droiddeck.launcher.frontend.SoundtrackShortcuts.pin(this, g)
                            else com.droiddeck.launcher.frontend.GameShortcuts.pin(this, g)
                        },
                        onExportGameFile = { g -> pickGameExport(g) },
                        onSyncGameFiles = { pickGameExport(null) },
                        onAddGameExe = { path -> addGameExe(path) },
                        onAddedGamesChanged = { folders ->
                            val known = steamGames.mapNotNull { it.gameFiles?.path }.toSet()
                            updateAddedGames(folders, then = { if (folders.any { it !in known }) fetchAddedGameArt() })
                        },
                        onSteamGameArtChanged = { appId -> refreshSteamGameArt(appId) },
                        onAddedGameRemoved = { folder, appId, name -> removeAddedGame(folder, appId, name) },
                        onGameRemoved = { g -> removeGame(g) },
                        onAddedGamesArt = { on -> SessionPrefs.setAddedGamesArt(this, on); addedGamesArt = on; if (on) refreshAddedGames() },
                        onSgdbKey = { key ->
                            Thread({
                                com.droiddeck.launcher.frontend.SteamGridDb.setUserKey(this, key)
                                ui.post { sgdbUserKey = key.isNotBlank(); refreshAddedGames() }
                            }, "sgdb-key").start()
                        },
                        onStopGameFileSync = {
                            Thread({
                                GameFileSync.disable(this)
                                ui.post { gameSyncFolder = null }
                            }, "game-file-stop-sync").start()
                        },
                        onCopyGameLink = { g ->
                            val link = if (g.soundtrack) com.droiddeck.launcher.frontend.SoundtrackShortcuts.uri(g.appId)
                            else com.droiddeck.launcher.frontend.GameLaunchLink.uri(g.gameIdString)
                            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(g.name, link))
                            android.widget.Toast.makeText(this, R.string.game_link_copied, android.widget.Toast.LENGTH_SHORT).show()
                        },
                        onDesktop = { startDesktopSession() },
                        onEmulator = { e -> launchProgram(e.program) },
                        onUserApp = { app -> launchUserApp(app) },
                        onUserAppShortcut = { app -> com.droiddeck.launcher.frontend.UserAppShortcuts.pin(this, app) },
                        onBattleNet = { openBattleNet() },
                        onFlatpakApp = { id, name -> openFlatpakApp(id, name) },
                        onRom = { g ->
                            val e = emulatorList.first { it.id == g.emulatorId }
                            if (!SessionPrefs.soundtracksIngame(this)) com.droiddeck.launcher.playback.SoundtrackController.pause(this)
                            launchProgram(e.program, Library.launchArgs(e.id, g.guestPath).toTypedArray())
                        },
                        onThawSlot = { slot -> if (!SessionState.running) thawFrom(slot) },
                        onDiscardSlot = { slot -> discardFrozen(slot) },
                        onSessionSnapshots = { on -> SessionPrefs.setSessionSnapshots(this, on); sessionSnapshots = on },
                        onResume = {
                            beginUiLaunch()
                            startActivity(Intent(this, SessionActivity::class.java))
                        },
                        onSteamSettings = { loadModeSettings(SessionService.MODE_STEAM) },
                        onRemoveDesktop = { removeDesktop() },
                        onDesktopSettings = { loadModeSettings(SessionService.MODE_DESKTOP) },
                        modeSheet = { mode, tab, extras -> ModeSheetHost(mode, tab, extras) },
                        onInstallPackage = { id -> installPackage(id) },
                        onRemovePackage = { id -> removePackage(id) },
                        onRuntime = { onRuntimeButton() },
                        onVkBridge = { on ->
                            SessionPrefs.setVkBridge(this, on); SessionPrefs.setMaliFallbackByAuto(this, ""); vkBridge = on
                            refreshSteamGpuDrawing()
                            if (!on) com.droiddeck.launcher.session.ComponentsManager.settleAutoDxvk(this)
                        },
                        onVenus = { on ->
                            SessionPrefs.setVenus(this, on)
                            SessionPrefs.setMaliFallbackByAuto(this, "")
                            venus = on
                            refreshSteamGpuDrawing()
                            if (on && !com.droiddeck.launcher.core.DeviceSupport.adreno()) Thread({
                                com.droiddeck.launcher.gpu.VulkanInfo.query()["api"]?.let { SessionPrefs.setHostVulkanApi(this, it) }
                                runOnUiThread {
                                    venusHostVulkan = com.droiddeck.launcher.session.VenusComponent.hostVulkanTooOld(this)
                                    refreshSteamGpuDrawing()
                                }
                            }, "venus-host-vulkan").start()
                        },
                        onVkBridgeSafe = { on -> SessionPrefs.setVkBridgeSafe(this, on); vkBridgeSafe = on },
                        onBridgeProtonDxvk = { on ->
                            SessionPrefs.setBridgeProtonDxvk(this, on); bridgeProtonDxvk = on
                            if (on) com.droiddeck.launcher.session.ComponentsManager.settleAutoDxvk(this)
                        },
                        onFrameGenPick = { mode ->
                            FrameGen.set(this, mode)
                            frameGenMode = FrameGen.mode(this)
                            frameGenLabel = FrameGen.label(this)
                        },
                        onProtons = { openProtons() },
                        onComponents = { focusContent -> openComponents(focusContent) },
                        onGameComponents = { game -> openComponents(gameKey = game.profileKey) },
                        onComponentsTab = { tab -> openComponents(focusContent = true, tab = tab) },
                        onSaveImport = { sg -> importSaves(sg.name) { GameSaves.game(this@FrontEndActivity, sg) } },
                        onAddonImport = { sg, target -> importAddons(sg.name, target) },
                        onAddonDelete = { target, name ->
                            saveAction(getString(R.string.main_addons_deleting, name)) {
                                com.droiddeck.launcher.ui.deleteAddon(this, target, name)
                                getString(R.string.main_addons_deleted, name)
                            }
                        },
                        onSaveExport = { sg, layout -> exportSaves(sg.name, layout) { GameSaves.game(this@FrontEndActivity, sg) } },
                        onPerformance = { refreshCores(); showComponents = false; showMapping = false; showPerformance = true },
                        performancePanel = { memory -> PerformanceHost(embedded = true, memory = memory) },
                        onRoms = { showRoms = true },
                        onFiles = { startActivity(Intent(this, com.droiddeck.launcher.files.FileManagerActivity::class.java)) },
                        onBrowseFiles = { dir ->
                            startActivity(Intent(this, com.droiddeck.launcher.files.FileManagerActivity::class.java)
                                .putExtra(com.droiddeck.launcher.files.FileManagerActivity.EXTRA_START_DIR, dir.absolutePath))
                        },
                        onLogs = {
                            val changed = SessionPrefs.setLogsEnabled(this, !SessionPrefs.logsEnabled(this))
                            if (!changed) android.widget.Toast.makeText(
                                this, R.string.setup_logging_update_failed, android.widget.Toast.LENGTH_LONG,
                            ).show()
                            logsEnabled = SessionPrefs.logsEnabled(this)
                            gameDebugLogsEnabled = SessionPrefs.gameDebugLogsEnabled(this)
                            gameDebugLogsNeedsRestart = gameDebugLogsNeedsRestart()
                        },
                        onEnhancedDiagnostics = {
                            val requested = !com.droiddeck.launcher.session.EnhancedDiagnostics.isArmed(this)
                            if (!com.droiddeck.launcher.session.EnhancedDiagnostics.setArmed(this, requested)) {
                                android.widget.Toast.makeText(
                                    this, R.string.setup_logging_update_failed, android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                            enhancedDiagnosticsArmed = com.droiddeck.launcher.session.EnhancedDiagnostics.isArmed(this)
                        },
                        onGameDebugLogs = {
                            val changed = SessionPrefs.setGameDebugLogsEnabled(this, !SessionPrefs.gameDebugLogsEnabled(this))
                            if (!changed) android.widget.Toast.makeText(
                                this, R.string.setup_logging_update_failed, android.widget.Toast.LENGTH_LONG,
                            ).show()
                            gameDebugLogsEnabled = SessionPrefs.gameDebugLogsEnabled(this)
                            gameDebugLogsNeedsRestart = gameDebugLogsNeedsRestart()
                        },
                        onSteamGpuDrawing = {
                            SessionPrefs.setSteamGpuCompositing(this, !SessionPrefs.steamGpuDrawingShown(this))
                            refreshSteamGpuDrawing()
                        },
                        onGraphicsLogs = {
                            SessionPrefs.setDetailedGraphicsLogs(this, !SessionPrefs.detailedGraphicsLogs(this))
                            graphicsLogs = SessionPrefs.detailedGraphicsLogs(this)
                        },
                        onBuildWatermark = {
                            SessionPrefs.setBuildWatermarkEnabled(this, !SessionPrefs.buildWatermarkEnabled(this))
                            buildWatermark = SessionPrefs.buildWatermarkEnabled(this)
                            com.droiddeck.launcher.ui.BuildWatermark.refresh(this)
                        },
                        onVacDiagnostics = {
                            SessionPrefs.setVacDiagnostics(this, !SessionPrefs.vacDiagnostics(this))
                            vacDiagnostics = SessionPrefs.vacDiagnostics(this)
                        },
                        onAgentCommands = {
                            com.droiddeck.launcher.agent.AgentAccess.setCommandsEnabled(this, !com.droiddeck.launcher.agent.AgentAccess.commandsEnabled(this))
                            agentCommands = com.droiddeck.launcher.agent.AgentAccess.commandsEnabled(this)
                        },
                        onClearCachedApps = { on -> SessionPrefs.setClearCachedApps(this, on); clearCachedApps = on },
                        onTpUbwcMode = { drivers.chooseTpUbwcMode(it) },
                        onRestartApp = { drivers.restartApp() },
                        onBackgroundAppLimit = { limit ->
                            SessionPrefs.setBackgroundAppLimit(this, limit); backgroundAppLimit = limit
                            if (limit == com.droiddeck.launcher.core.BackgroundAppLimit.OFF) com.droiddeck.launcher.core.BackgroundAppLimit.restoreAsync(this)
                        },
                        onShareLogs = {
                            val folder = SessionLogShare.latest(this)
                            if (folder == null) {
                                android.widget.Toast.makeText(this, R.string.main_no_logs_yet, android.widget.Toast.LENGTH_LONG).show()
                            } else if (com.droiddeck.launcher.session.EnhancedDiagnostics.isActive(this, folder)) {
                                SessionLogShare.prepareEnhanced(this, { folder }) { zips ->
                                    if (zips.isEmpty()) android.widget.Toast.makeText(this, R.string.main_no_logs_yet, android.widget.Toast.LENGTH_LONG).show()
                                    else shareEnhancedArchives(zips)
                                }
                            } else {
                                SessionLogShare.prepare(this, { folder }) { zip ->
                                    if (zip == null) android.widget.Toast.makeText(this, R.string.main_no_logs_yet, android.widget.Toast.LENGTH_LONG).show()
                                    else startActivity(SessionLogShare.shareIntent(this, zip))
                                }
                            }
                        },
                        onShareSessionLog = { folder ->
                            SessionLogShare.prepare(this, { folder }) { zip ->
                                if (zip == null) android.widget.Toast.makeText(this, R.string.main_no_logs_yet, android.widget.Toast.LENGTH_LONG).show()
                                else startActivity(SessionLogShare.shareIntent(this, zip))
                            }
                        },
                        onSaveSessionLog = { folder ->
                            pendingSessionLogExport = folder
                            pickSessionLogExport.launch("DroidDeck-${folder.name}.zip")
                        },
                        onDeleteSessionLog = { folder, done ->
                            Thread({
                                val deleted = runCatching { SessionLogShare.deleteSession(this, folder) }.getOrDefault(false)
                                ui.post {
                                    if (!deleted) android.widget.Toast.makeText(this, R.string.setup_log_delete_failed, android.widget.Toast.LENGTH_SHORT).show()
                                    done()
                                }
                            }, "delete-session-logs").start()
                        },
                        onClearLogs = { done ->
                            Thread({
                                val cleared = runCatching { SessionArtifacts.clearAll(this) }.getOrDefault(0)
                                ui.post {
                                    android.widget.Toast.makeText(this,
                                        if (cleared == 0) getString(R.string.main_no_logs_to_clear) else resources.getQuantityString(R.plurals.main_logs_cleared, cleared, cleared),
                                        android.widget.Toast.LENGTH_SHORT).show()
                                    done()
                                }
                            }, "clear-logs").start()
                        },
                        onResetSettings = {
                            if (SessionState.running) android.widget.Toast.makeText(this, R.string.setup_reset_settings_session_running, android.widget.Toast.LENGTH_LONG).show()
                            else showResetSettings = true
                        },
                        onOfflineMode = { selected ->
                            if (selected != offlineMode) OfflineMode.setMode(this, selected)
                            offlineMode = OfflineMode.mode(this)
                            offlineManually = OfflineMode.enabled(this)
                        },
                        onPageBack = { showPerformance = false; showComponents = false; showMapping = false },
                        onSoundtracksIngame = { on ->
                            SessionPrefs.setSoundtracksIngame(this, on)
                            soundtracksIngame = on
                            com.droiddeck.launcher.playback.SoundtrackController.setIngame(this, on)
                        },
                        onSoundtrackAdded = { folder -> addSoundtrack(folder) },
                        onSoundtracksChanged = { refreshAddedSoundtracks() },
                        onSoundtrackRemoved = { g -> removeSoundtrack(g) },
                        onTheme = { id -> SessionPrefs.setTheme(this, id); theme = id },
                        onLauncherIcon = { style -> switchLauncherIcon(style) },
                        onLanguage = { tag ->
                            if (tag != com.droiddeck.launcher.core.AppLanguage.chosen(this)) {
                                com.droiddeck.launcher.core.AppLanguage.setChosen(this, tag)
                                restartLauncher()
                            }
                        },
                        onAppScale = { percent ->
                            com.droiddeck.launcher.core.AppUiPrefs.setScale(this, percent)
                            appScale = com.droiddeck.launcher.core.AppUiPrefs.scale(this)
                        },
                        onOrientation = { value ->
                            SessionPrefs.setOrientation(this, value)
                            orientation = value
                        },
                        onLauncherOrientation = { value ->
                            com.droiddeck.launcher.core.AppUiPrefs.setOrientation(this, value)
                            launcherOrientation = value
                            requestedOrientation = value
                        },
                        onHomePage = { value ->
                            com.droiddeck.launcher.core.AppUiPrefs.setHomePage(this, value)
                            homePage = value
                        },
                        onControllerHaptics = { on -> SessionPrefs.setControllerHaptics(this, on); controllerHaptics = on },
                        onLauncherFullscreenMode = { mode ->
                            SessionPrefs.setLauncherFullscreenMode(this, mode)
                            launcherFullscreenMode = mode
                            applyLauncherFullscreen()
                        },
                        onSessionFullscreenMode = { mode ->
                            SessionPrefs.setSessionFullscreenMode(this, mode)
                            sessionFullscreenMode = mode
                        },
                        onLauncherFrost = { on ->
                            SessionPrefs.setLauncherFrost(this, on)
                            launcherFrost = on
                            if (on && frostWallpaper && !frost.prepared) restartLauncher()
                        },
                        onFrostWallpaper = { on ->
                            SessionPrefs.setFrostWallpaper(this, on)
                            frostWallpaper = on
                            if (on && !frost.prepared) restartLauncher()
                        },
                        onFrostCards = { on ->
                            SessionPrefs.setFrostCards(this, on)
                            frostCards = on
                        },
                        onFrostTransparency = { percent ->
                            SessionPrefs.setFrostTransparency(this, percent)
                            frostTransparency = SessionPrefs.frostTransparency(this)
                        },
                        onFrostCardTransparency = { percent ->
                            SessionPrefs.setFrostCardTransparency(this, percent)
                            frostCardTransparency = SessionPrefs.frostCardTransparency(this)
                        },
                        onGameStoresSpeedTier = { tier -> SessionPrefs.setGameStoresSpeedTier(this, tier); gameStoresSpeedTier = tier },
                        onNavigated = { navRequest = null },
                        onStoresShowMature = { show -> SessionPrefs.setStoresShowMature(this, show); storesShowMature = show },
                        onStoresSort = { sort -> SessionPrefs.setStoresSort(this, sort); storesSort = sort },
                        onStoresView = { view -> SessionPrefs.setStoresView(this, view); storesView = view },
                        onLibraryChanged = { refreshAddedGames(); refresh() },
                        onDualScreenMode = { mode ->
                            SessionPrefs.setDualScreenMode(this, mode)
                            refreshSecondScreenDisplays()
                        },
                        onDualScreenSessions = { mode ->
                            SessionPrefs.setDualScreenSessionMode(this, mode)
                            refreshSecondScreenDisplays()
                        },
                        onDualScreenControls = { on ->
                            SessionPrefs.setDualScreenSessionControls(this, on)
                            dualScreenControls = on
                        },
                        onAndroidTextFieldKeyboard = { on ->
                            SessionPrefs.setAndroidTextFieldKeyboard(this, on)
                            androidTextFieldKeyboard = on
                        },
                        onLowStorageWarning = { on ->
                            SessionPrefs.setLowStorageWarning(this, on)
                            lowStorageWarning = on
                        },
                        onAnimationsEnabled = { on ->
                            SessionPrefs.setAnimationsEnabled(this, on)
                            animationsEnabled = on
                            com.droiddeck.launcher.ui.Motion.refresh(this)
                        },
                        onDownloadSource = { mode ->
                            DownloadSource.setMode(this, mode)
                            downloadSource = mode
                        },
                        onDownloadMirror = { host ->
                            DownloadSource.setMirror(this, host)
                            downloadMirror = host
                        },
                        onDownloadPrefix = { prefix ->
                            DownloadSource.setCustom(this, prefix)
                            downloadPrefix = DownloadSource.custom(this)
                        },
                        onDownloadProxy = { value ->
                            DownloadSource.setProxy(this, value)
                            downloadProxy = DownloadSource.proxyHostPort(this)
                        },
                        onHomeApp = { manageHomeApp() },
                        onIntegration = { integrationFocus = null; configureIntegration(it) },
                        onIntegrationAppInfo = ::openAppInfo,
                        onIntegrationLocation = ::openWifiDiscoverySettings,
                        onHomeScreen = { on ->
                            if (on && HomeApp.hasGameSpace(this)) offerHomeScreen()
                            else {
                                HomeApp.setHomeScreenEnabled(this, on)
                                refreshHomeAppState()
                            }
                        },
                        onAppIconsChanged = { refreshAndroidApps() },
                        onAndroidApp = { app, displayId -> launchAndroidApp(app, displayId) },
                        onBackActionsInverted = { inverted ->
                            SessionPrefs.setBackActionsInverted(this, inverted)
                            backActionsInverted = inverted
                        },
                        onRefreshPhantomStatus = { refreshPhantomStatus() },
                        onOpenDeveloperOptions = { displayId -> openDeveloperOptions(displayId) },
                        onSetPhantomProcessLimit = { enabled, complete ->
                            Thread({
                                val result = runCatching { WirelessAdbFix.setUsingSavedPairing(this@FrontEndActivity, enabled) }
                                val error = result.exceptionOrNull()?.let { it.localizedMessage ?: getString(R.string.main_wadb_unavailable) }
                                ui.post {
                                    if (error == null) refreshPhantomStatus()
                                    complete(error)
                                }
                            }, "wireless-adb-setting").start()
                        },
                        onCopyPhantomCommand = { enabled ->
                            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
                                ClipData.newPlainText(getString(R.string.main_adb_clip_label), PhantomProcessLimit.adbCommand(enabled)),
                            )
                            android.widget.Toast.makeText(this, R.string.main_adb_copied, android.widget.Toast.LENGTH_SHORT).show()
                        },
                        onDismissPhantomGate = { queuedLaunch.clear(); showPhantomGate = false },
                        onShowPhantomGate = {
                            refreshPhantomStatus()
                            showPhantomGate = true
                        },
                        onStartWirelessAdbPairing = { enabled -> WirelessAdbPairingService.start(this, enabled) },
                        onStartPairingGuide = { displayId, toggleOnly -> PairingGuideActivity.start(this, displayId, toggleOnly) },
                        onEnsureNotifications = { done -> ensureNotifications(done) },
                        updates = updates.actions(),
                        controller = ControllerActions(
                            onMapping = { showPerformance = false; showComponents = false; showMapping = true },
                        ),
                    ),
                    page = page,
                )
                }
                if (showRoms) RomsDialog(
                    path = romsDir,
                    onChoose = {
                        showRoms = false
                        pickRomsDir.launch(InAppFilePicker.buildDirIntent(this, getString(R.string.main_pick_roms), romsDir))
                    },
                    onClear = { SessionPrefs.setRomsDir(this, ""); romsDir = null; showRoms = false },
                    onDismiss = { showRoms = false },
                )
                showNonAdreno?.let { release ->
                    ConfirmDialog(
                        title = androidx.compose.ui.res.stringResource(R.string.main_non_adreno_title),
                        text = androidx.compose.ui.res.stringResource(R.string.main_non_adreno_text, com.droiddeck.launcher.core.DeviceSupport.gpuName(this@FrontEndActivity), release.size / 1e6),
                        confirm = androidx.compose.ui.res.stringResource(R.string.main_install_anyway),
                        onConfirm = { showNonAdreno = null; install(release) },
                        onDismiss = { showNonAdreno = null },
                    )
                }
                pendingSwitch?.let { next ->
                    ConfirmDialog(
                        title = androidx.compose.ui.res.stringResource(R.string.drawer_stop_title),
                        text = runningLabel ?: "",
                        confirm = androidx.compose.ui.res.stringResource(R.string.drawer_stop),
                        onConfirm = { pendingSwitch = null; startAfterSession(next) },
                        onDismiss = { pendingSwitch = null },
                    )
                }
                showRuntimeActions?.let { release ->
                    com.droiddeck.launcher.ui.RuntimeActionsDialog(
                        onRepair = { showRuntimeActions = null; if (!runtimeChangesBlocked()) install(release) },
                        onRemove = { showRuntimeActions = null; showRemove = true },
                        onDismiss = { showRuntimeActions = null },
                    )
                }
                if (showRemove) ConfirmDialog(
                    title = androidx.compose.ui.res.stringResource(R.string.main_remove_runtime_title),
                    text = androidx.compose.ui.res.stringResource(R.string.main_remove_runtime_text),
                    confirm = androidx.compose.ui.res.stringResource(R.string.store_remove),
                    onConfirm = { showRemove = false; removeRuntime() },
                    onDismiss = { showRemove = false },
                )
                pinAsk?.let { ask ->
                    androidx.compose.runtime.key(ask) {
                        com.droiddeck.launcher.ui.TextEntryDialog(
                            title = androidx.compose.ui.res.stringResource(ask.title), initial = "", number = true, secret = true,
                            confirm = androidx.compose.ui.res.stringResource(R.string.common_ok),
                            onSubmit = { pin -> if (pinAsk === ask) { pinAsk = null; ask.onPin(pin) } }, onDismiss = { if (pinAsk === ask) { pinAsk = null; ask.onCancel() } }, id = "desktop-lock",
                        )
                    }
                }
                lowSpace?.let { free ->
                    com.droiddeck.launcher.ui.LowSpaceDialog(
                        free,
                        warn = lowStorageWarning,
                        onWarnChange = { on -> SessionPrefs.setLowStorageWarning(this, on); lowStorageWarning = on },
                        onFreeUp = { lowSpace = null; com.droiddeck.launcher.storage.StorageState.requestOpen() },
                        onPlay = { lowSpace = null; com.droiddeck.launcher.storage.StorageState.lowSpaceDismissed = true; startSteamSession() },
                        onDismiss = { lowSpace = null },
                    )
                }
                com.droiddeck.launcher.ui.HandCameraHost(
                    check = placementCheck,
                    onAskPermission = { cameraPermission.launch(Manifest.permission.CAMERA) },
                    onPlay = { placementCheck = null; startSteamSession(steamVr = true) },
                    onClose = { placementCheck = null },
                )
                if (showResetSettings) com.droiddeck.launcher.ui.ResetSettingsDialog(
                    onConfirm = { gameProfiles -> resetSettings(gameProfiles) },
                    onDismiss = { showResetSettings = false },
                )
                thawFlight?.let { t ->
                    com.droiddeck.launcher.ui.FrozenThawFlight(t.image, t.from) {
                        if (!launchCoordinator.isCurrent(t.ticket)) {
                            thawFlight = null
                            com.droiddeck.launcher.ui.FrozenHandoff.inFlight = null
                            return@FrozenThawFlight
                        }
                        com.droiddeck.launcher.ui.FrozenHandoff.handThaw(t.slot, t.image)
                        val opened = sessionLaunches
                        // the card stays up only for a session window that opens now
                        if (!thawSession(t.slot, t.ticket) || sessionLaunches == opened) { thawFlight = null; com.droiddeck.launcher.ui.FrozenHandoff.inFlight = null }
                    }
                }
                com.droiddeck.launcher.ui.FrozenHandoff.landing?.let { l ->
                    com.droiddeck.launcher.ui.FrozenLanding(l) {
                        com.droiddeck.launcher.ui.FrozenHandoff.landing = null
                        com.droiddeck.launcher.ui.FrozenHandoff.inFlight = null
                    }
                }
                flood?.let { f -> com.droiddeck.launcher.ui.LaunchFlood(f.from, onProgress = { floodProgress = it }) { launchFlooded(f) } }
                returning?.let { r ->
                    com.droiddeck.launcher.ui.FloodReturn(androidx.compose.ui.graphics.Color(r.color), r.to, onProgress = { floodProgress = it }) {
                        returning = null
                        floodProgress = 0f
                        com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
                    }
                }
                androidx.activity.compose.BackHandler(compatLaunch != null) { cancelCompatLaunch() }
                compatLaunch?.loading?.let { loading ->
                    if (!loading.ended) com.droiddeck.launcher.ui.VeilRing()
                    com.droiddeck.launcher.ui.LoadingOverlay(
                        loading.step, loading.percent, loading.elapsed, getString(R.string.load_compat_hint), loading.ended,
                        loading.topic, loading.readable, title = getString(R.string.load_compat_title),
                        onCancel = ::cancelCompatLaunch, onClose = ::cancelCompatLaunch,
                        flood = compatFlood, onFlooded = { compatFlood = null },
                    )
                }
            }
        }
        }

        if (savedInstanceState == null) ui.post { startSteamAtStartupIfEnabled(cold = true) }
        saved?.let { state ->
            restoreCompatLaunch(state)
            pendingSwitch = savedIntent(state, KEY_PENDING_SWITCH)
            restorePendingUnlock(state)
            savedIntent(state, KEY_SWITCHING_TO)?.let { awaitSessionEnd(it, state.getLong(KEY_SWITCH_DEADLINE)) }
        }

        val wanted = ArrayList<String>()
        // From Android 11, shared storage outside the app's own folders is all-files access, which the file picker asks for when a shared drive is opened.
        if (Build.VERSION.SDK_INT < 30 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (SessionPrefs.micEnabled(this) && !SessionPrefs.micAsked(this)
            && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.RECORD_AUDIO)
            SessionPrefs.setMicAsked(this)
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
        com.droiddeck.launcher.session.Onboarding.onFirstRunReady = firstRunReady
        com.droiddeck.launcher.session.Onboarding.onRetry = retryStep
        Thread({ com.droiddeck.launcher.stores.StoreAccounts.encryptAll(this) }, "store-credentials").start()
        if (!SessionState.running) Thread({
            com.droiddeck.launcher.session.LogMigration.run(this)
            com.droiddeck.launcher.frontend.GamesFolderMigration.run(this)
            SessionLogShare.clear(this)
            SessionArtifacts.finishAbandoned(this)
            if (SessionPrefs.takeMemoryKillNotice(this)) runOnUiThread {
                android.widget.Toast.makeText(this, R.string.session_killed_for_memory, android.widget.Toast.LENGTH_LONG).show()
            }
            SessionArtifacts.scrubOlder(this)
            SessionArtifacts.prune(this)
        }, "finish-abandoned").start()
    }

    override val petBlocked: Boolean get() = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        supersedeUncommittedLaunch()
        if (intent.action == SteamIntegration.ACTION_SETUP) {
            gameLinkReading = false
            syncDualPanel()
            readIntegrationIntent(intent)
            return
        }
        readGameIntent(intent)
        refresh()
        startSteamAtStartupIfEnabled()
    }

    /**
     * A replacement activity intent invalidates accepted launches. What waits on the user or the device is dropped
     * only for an intent that asks for something else, not for one that just brings the launcher forward.
     */
    private fun supersedeUncommittedLaunch() {
        launchCoordinator.cancelAll()
        pinAsk = null
        pendingUnlock = null
        if (intent.action == SteamIntegration.ACTION_SETUP || GameLaunchIntent.accepts(intent.action)) {
            clearUndispatchedLaunch()
        } else {
            thawFlight?.let { it.ticket = launchCoordinator.beginLaunch() }
        }
    }

    private fun clearUncommittedUiLaunch() {
        queuedLaunch.clear()
        showPhantomGate = false
        clearUndispatchedLaunch()
    }

    private fun clearUndispatchedLaunch() {
        pinAsk = null
        pendingUnlock = null
        switchPoll?.let { ui.removeCallbacks(it) }
        switchPoll = null
        switchingTo = null
        pendingSwitch = null
        cancelCompatLaunch()
        if (flood != null) {
            flood = null
            floodProgress = 0f
            com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
        }
        if (thawFlight != null) {
            thawFlight = null
            com.droiddeck.launcher.ui.FrozenHandoff.inFlight = null
        }
    }

    private var shortcutLaunch = false

    // A restarted launcher starts before the old one stops, so each clears the hooks only if they are still its own.
    private val libraryHook: () -> Unit = { refreshAddedGames(); refresh() }
    private val battleNetHook: (List<String>) -> Unit = { args -> openBattleNet(args) }

    private fun startSteamAtStartupIfEnabled(cold: Boolean = false) {
        if (shortcutLaunch || pendingUnlock != null || pinAsk != null || intent.getBooleanExtra(EXTRA_RESTARTED, false)) return
        if (intent.action != Intent.ACTION_MAIN && !(cold && intent.action == null)) return
        if (isFinishing || isDestroyed) return
        // The automatic start must not replace a start the user already asked for.
        if (switchingTo != null || pendingSwitch != null || flood != null || compatLaunch != null || thawFlight != null ||
            queuedLaunch.current(System.currentTimeMillis()) != null) return
        when (SessionPrefs.startupSession(this)) {
            SessionPrefs.STARTUP_STEAM -> startSteamSession()
            SessionPrefs.STARTUP_DESKTOP -> startDesktopSession()
        }
    }

    private class PinAsk(@androidx.annotation.StringRes val title: Int, val onCancel: () -> Unit = {}, val onPin: (String) -> Unit)

    private var activePinAsk by mutableStateOf<PinAsk?>(null)
    private var pinGeneration = 0
    private var pinAsk: PinAsk?
        get() = activePinAsk
        set(value) { pinGeneration++; activePinAsk = value }

    private fun pinWork(work: () -> Boolean, onFailure: () -> Unit = {}, settled: () -> Unit = {}, done: (Boolean) -> Unit) {
        val generation = pinGeneration
        Thread({
            val result = runCatching(work)
            ui.post {
                settled()
                if (!isDestroyed && !isFinishing && generation == pinGeneration) {
                    result.fold(done) { onFailure(); pinToast(R.string.game_env_error) }
                }
            }
        }, "desktop-pin").start()
    }
    private var desktopLock by mutableStateOf(false)
    private var pendingUnlock: com.droiddeck.launcher.session.DesktopLock.Handoff? = null

    private fun pinToast(@androidx.annotation.StringRes text: Int) =
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()

    private fun whenUnlocked(action: () -> Unit) {
        if (!com.droiddeck.launcher.session.DesktopLock.enabled(this)) return action()
        beginUiLaunch()
        pinAsk = PinAsk(R.string.desktop_lock_enter) { pin ->
            pinWork({ com.droiddeck.launcher.session.DesktopLock.matches(this, pin) }) { matched ->
                if (matched) action() else pinToast(R.string.desktop_lock_wrong)
            }
        }
    }

    private fun acceptHandoff(request: Intent) {
        com.droiddeck.launcher.session.DesktopLock.handoff(request)
            ?.takeIf { com.droiddeck.launcher.session.DesktopLock.currentSession(it.source, SessionState.instanceId, SessionState.running) }
            ?.let(::askHandoff)
    }

    private fun readRecovery() {
        val next = com.droiddeck.launcher.session.DesktopLock.takeRecovery() ?: return
        whenUnlocked {
            beginUiLaunch()
            startSession(next, steamSession = next.getStringExtra(SessionService.EXTRA_STEAM_UI) == "desktop")
        }
    }

    private fun askHandoff(request: com.droiddeck.launcher.session.DesktopLock.Handoff) {
        if (!com.droiddeck.launcher.session.DesktopLock.enabled(this)) {
            pendingUnlock = null
            return
        }
        pendingUnlock = request
        pinAsk = PinAsk(R.string.desktop_lock_enter, onCancel = { if (pendingUnlock === request) pendingUnlock = null }) { pin ->
            pinWork({ com.droiddeck.launcher.session.DesktopLock.matches(this, pin) },
                onFailure = { if (pendingUnlock === request) pendingUnlock = null }) { matched ->
                if (pendingUnlock !== request) return@pinWork
                pendingUnlock = null
                if (!matched) pinToast(R.string.desktop_lock_wrong)
                else if (com.droiddeck.launcher.session.DesktopLock.currentSession(request.source, SessionState.instanceId, SessionState.running)) {
                    switchSession(request)
                }
            }
        }
    }

    private fun switchSession(request: com.droiddeck.launcher.session.DesktopLock.Handoff) {
        val next = request.session(this)
        val refusal = if (busy || LinuxRuntimeInstaller.isBusy()) R.string.main_wait_install_game else sessionRefusal(next, running = false)
        if (refusal != null) return pinToast(refusal)
        SessionService.stop(this, request.source)
        awaitSessionEnd(next, android.os.SystemClock.uptimeMillis() + SESSION_SWITCH_WAIT_MS, request.source)
    }

    private fun syncDesktopLock() {
        desktopLock = com.droiddeck.launcher.session.DesktopLock.enabled(this)
    }

    private fun toggleDesktopLock(on: Boolean) {
        val lock = com.droiddeck.launcher.session.DesktopLock
        syncDesktopLock()
        if (on == desktopLock) return
        pinAsk = if (on) PinAsk(R.string.desktop_lock_new) { pin ->
            if (!lock.validPin(pin)) pinToast(R.string.desktop_lock_invalid)
            else pinAsk = PinAsk(R.string.desktop_lock_confirm) { again ->
                if (again != pin) pinToast(R.string.desktop_lock_mismatch)
                else pinWork({ lock.set(this, pin) }, settled = ::syncDesktopLock) { syncDesktopLock() }
            }
        } else PinAsk(R.string.desktop_lock_enter) { pin ->
            pinWork({ lock.clear(this, pin) }, settled = ::syncDesktopLock) { cleared ->
                if (!cleared) pinToast(R.string.desktop_lock_wrong)
            }
        }
    }

    private fun playSteam() {
        val storage = com.droiddeck.launcher.storage.StorageState
        val free = storage.freeBytes(this)
        if (storage.shouldWarnLowSpace(SessionPrefs.lowStorageWarning(this), storage.lowSpaceDismissed, SessionState.running, free)) {
            lowSpace = free
            storage.refresh(this)
        } else startSteamSession()
    }

    private fun playSteamVr() {
        val tracking = com.droiddeck.launcher.glasses.Glasses.settings.value
        if (com.droiddeck.launcher.xr.XrPlatform.current(this) == com.droiddeck.xr.XrPlatform.NONE &&
            !com.droiddeck.launcher.glasses.Glasses.state.value.usesSpatialControllers(tracking) &&
            com.droiddeck.launcher.handtracking.HandTracking.wanted(this)) placementCheck = true
        else startSteamSession(steamVr = true)
    }

    private fun startDesktopSession() = whenUnlocked {
        beginUiLaunch()
        startSession(Intent(this, SessionActivity::class.java)
            .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_DESKTOP))
    }

    private fun startSteamSession(steamVr: Boolean = false) {
        beginUiLaunch()
        startSession(Intent(this, SessionActivity::class.java).putExtra(SessionActivity.EXTRA_STEAMVR, steamVr), steamSession = true, queueIfBlocked = !steamVr)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        com.droiddeck.launcher.session.PipGuard.stayInTask(this, intent)
        val outside = com.droiddeck.launcher.ui.DualScreenPanel.shownOn >= 0 &&
            com.droiddeck.launcher.ui.DualScreenPanel.opensOutside(packageName, intent.component?.packageName ?: intent.`package` ?: intent.resolveActivity(packageManager)?.packageName)
        if (outside) {
            com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, true)
            window.decorView.postDelayed({ if (hasWindowFocus()) com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, false) }, 1500)
        }
        val launchDisplay = if (outside && options == null) com.droiddeck.launcher.ui.DualScreenPanel.outsideLaunchDisplay(ownDisplayId()) else null
        try {
            super.startActivityForResult(intent, requestCode, launchDisplay?.let { ActivityOptions.makeBasic().setLaunchDisplayId(it).toBundle() } ?: options)
        } catch (e: RuntimeException) {
            if (outside) com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, false)
            throw e
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            triggerKeys.cancel()
            stopRightStickScroll()
        }
        if (hasFocus) {
            com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, false)
            applyLauncherFullscreen()
            com.droiddeck.launcher.stores.epic.EpicCodeLogin.resumed(this)
        }
    }

    private fun frostShown(): Boolean =
        launcherFrost && frostWallpaper && frost.prepared && frost.available && theme != com.droiddeck.launcher.ui.Themes.TRUE_BLACK

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLauncherFullscreen(newConfig)
    }

    private fun applyLauncherFullscreen(config: android.content.res.Configuration = resources.configuration) {
        val launcherFullscreen = launcherFullscreenMode.hidesSystemBars(config.orientation)
        ui.removeCallbacks(rehideSystemBars)
        // Sticky immersive draws swiped-in bars over the bottom tabs without reporting insets (#3963).
        // Plain immersive reports them, and without LAYOUT_STABLE the insets read zero while hidden.
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (launcherFullscreen) {
            (View.SYSTEM_UI_FLAG_IMMERSIVE
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        } else {
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (launcherFullscreen) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
            }
        }
    }

    private var systemBarsShown = false
    private var touchHeld = false

    // A step's pop-out is placed against where its pill was when it opened, so the bars must not move the
    // launcher while one is open, nor while a finger is down.
    private fun stepOpen() = com.droiddeck.launcher.ui.Steps.step != null || com.droiddeck.launcher.ui.StoresMotion.step != null

    private val rehideSystemBars = Runnable {
        if (touchHeld || stepOpen()) scheduleSystemBarsRehide() else applyLauncherFullscreen()
    }

    private fun scheduleSystemBarsRehide() {
        ui.removeCallbacks(rehideSystemBars)
        ui.postDelayed(rehideSystemBars, SYSTEM_BARS_REHIDE_MS)
    }

    private fun watchSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.setOnSystemUiVisibilityChangeListener { visibility ->
            val shown = visibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION == 0 &&
                launcherFullscreenMode.hidesSystemBars(resources.configuration.orientation)
            if (shown && !systemBarsShown) {
                com.droiddeck.launcher.ui.Steps.fold()
                com.droiddeck.launcher.ui.StoresMotion.fold()
            }
            systemBarsShown = shown
            if (shown) scheduleSystemBarsRehide()
        }
    }

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDragged = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                com.droiddeck.launcher.ui.ScreenTaps.count++
                touchHeld = true
                touchDownX = event.rawX
                touchDownY = event.rawY
                touchDragged = false
            }
            // A drag that wanders back to where it began is still a drag, not a tap.
            MotionEvent.ACTION_MOVE -> if (!touchDragged &&
                kotlin.math.hypot(event.rawX - touchDownX, event.rawY - touchDownY) > ViewConfiguration.get(this).scaledTouchSlop
            ) touchDragged = true
            MotionEvent.ACTION_CANCEL -> touchDragged = true
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touchHeld = false
            if (systemBarsShown) scheduleSystemBarsRehide()
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) leaveTextFieldOnOutsideTap(event)
        return handled
    }

    private fun leaveTextFieldOnOutsideTap(event: MotionEvent) {
        val field = currentFocus as? EditText ?: return
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        if (touchDragged || kotlin.math.hypot(event.rawX - touchDownX, event.rawY - touchDownY) > slop) return
        com.droiddeck.launcher.ui.releaseTextField(field, IntArray(2).also(field::getLocationOnScreen), event.rawX, event.rawY)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        com.droiddeck.launcher.input.PadBridge.noteControllerKey(event)
        if (com.droiddeck.launcher.ui.AgentPet.handleBack(this, event)) return true
        if (compatLaunch != null) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
                if (event.action == KeyEvent.ACTION_UP) cancelCompatLaunch()
                return true
            }
            if (!compatLaunch!!.loading.ended && event.keyCode !in listOf(
                    KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) return true
        }
        if (!triggerKeys.synthesizing && triggerKeys.nativeKey(event)) return true
        val confirm = event.keyCode == KeyEvent.KEYCODE_BUTTON_A
        // A release still ends the confirm hold even if a mapping capture consumes it.
        if (confirm && event.action != KeyEvent.ACTION_DOWN) com.droiddeck.launcher.ui.HeldKeys.confirm = false
        if (com.droiddeck.launcher.ui.ButtonCapture.offer(event)) return true
        val tabStep = com.droiddeck.launcher.ui.dualPageStep(event)
        val tabs = com.droiddeck.launcher.ui.MainTabSteps.handler
        if (tabStep == null && event.action == KeyEvent.ACTION_DOWN) com.droiddeck.launcher.ui.MainTabSteps.otherKeys++
        if (tabStep != null && tabs != null) {
            if (controllerHaptics) com.droiddeck.launcher.ui.ControllerHaptics.onKey(this, event)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) tabs(tabStep)
            return true
        }
        if (controllerHaptics) com.droiddeck.launcher.ui.ControllerHaptics.onKey(this, event)
        if (confirm && event.action == KeyEvent.ACTION_DOWN) com.droiddeck.launcher.ui.HeldKeys.confirm = true
        if (showComponents && (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R1)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                components.compComp = com.droiddeck.launcher.ui.layerStep(components.compComp, if (event.keyCode == KeyEvent.KEYCODE_BUTTON_R1) 1 else -1)
            }
            return true
        }
        return try {
            super.dispatchKeyEvent(event) || com.droiddeck.launcher.ui.PageBumpers.handle(event)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("active focus target") != true) throw e
            android.util.Log.w("MainActivity", "key ${event.keyCode} dropped: ${e.message}")
            true
        }
    }

    private val triggerKeys = com.droiddeck.launcher.input.TriggerKeys { dispatchKeyEvent(it) }

    internal fun onMenuMotion(event: MotionEvent) = triggerKeys.onMotion(event)

    private val rightStickLayouts = HashMap<Int, Boolean>()
    private val rightStickScrollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var rightStickScrollDeviceId = -1
    private var rightStickScrollReinjected = false
    private var rightStickScrollDeflection = 0f
    private var rightStickScrollScheduled = false
    private var rightStickNextDispatchAt = 0L
    private val rightStickScrollTick = object : Runnable {
        override fun run() {
            val deviceId = rightStickScrollDeviceId
            if (!hasWindowFocus() || (compatLaunch != null && !compatLaunch!!.loading.ended) ||
                deviceId == -1 ||
                android.view.InputDevice.getDevice(deviceId) == null ||
                kotlin.math.abs(rightStickScrollDeflection) < 0.55f) {
                stopRightStickScroll()
                return
            }
            rightStickScrollScheduled = false
            dispatchRightStickScroll(rightStickScrollDeflection, deviceId)
            rightStickNextDispatchAt = android.os.SystemClock.uptimeMillis() + 130L
            rightStickScrollHandler.postDelayed(this, 130L)
            rightStickScrollScheduled = true
        }
    }

    private fun stopRightStickScroll() {
        rightStickScrollHandler.removeCallbacks(rightStickScrollTick)
        rightStickScrollDeviceId = -1
        rightStickScrollDeflection = 0f
        rightStickScrollScheduled = false
    }

    private fun dispatchRightStickScroll(value: Float, deviceId: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val root = window.decorView
        if (root.width <= 0 || root.height <= 0) return
        val properties = android.view.MotionEvent.PointerProperties().apply {
            id = 0
            toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE
        }
        val coordinates = android.view.MotionEvent.PointerCoords().apply {
            x = root.width * 0.65f
            y = root.height * 0.5f
            setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, -value * 3f)
        }
        val scroll = android.view.MotionEvent.obtain(
            now, now, android.view.MotionEvent.ACTION_SCROLL, 1,
            arrayOf(properties), arrayOf(coordinates), 0, 0, 1f, 1f,
            deviceId, 0, android.view.InputDevice.SOURCE_MOUSE, 0,
        )
        try {
            super.dispatchGenericMotionEvent(scroll)
        } finally {
            scroll.recycle()
        }
    }

    private fun scrollPageWithRightStick(event: android.view.MotionEvent) {
        if (event.actionMasked != android.view.MotionEvent.ACTION_MOVE) return
        val reinjected = event.deviceId == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD &&
            event.isFromSource(android.view.InputDevice.SOURCE_JOYSTICK)
        if (!com.droiddeck.launcher.input.PadBridge.isControllerMotionEvent(event)) {
            if (reinjected && rightStickScrollReinjected) stopRightStickScroll()
            return
        }
        val device = com.droiddeck.launcher.input.PadBridge.motionDevice(event) ?: return
        val rxRy = com.droiddeck.launcher.input.PadBridge.rightStickUsesRxRy(event, device, rightStickLayouts)
            ?: run {
                if (rightStickScrollDeviceId == device.id) stopRightStickScroll()
                return
            }
        val axis = if (rxRy) android.view.MotionEvent.AXIS_RY else android.view.MotionEvent.AXIS_RZ
        val value = event.getAxisValue(axis)
        if (kotlin.math.abs(value) < 0.55f) {
            if (rightStickScrollDeviceId == device.id) stopRightStickScroll()
            return
        }
        rightStickScrollDeviceId = device.id
        rightStickScrollReinjected = reinjected
        rightStickScrollDeflection = value
        if (!rightStickScrollScheduled) {
            val delay = (rightStickNextDispatchAt - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
            rightStickScrollHandler.postDelayed(rightStickScrollTick, delay)
            rightStickScrollScheduled = true
        }
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (compatLaunch != null && !compatLaunch!!.loading.ended &&
            com.droiddeck.launcher.input.PadBridge.isControllerMotionEvent(event)) {
            stopRightStickScroll()
            return true
        }
        triggerKeys.onMotion(event)
        scrollPageWithRightStick(event)
        return super.dispatchGenericMotionEvent(event)
    }

    @Volatile private var inFront = false
    private var autoSteamPending = false

    /** Runs on the worker thread that finishes setup, so the foreground state is read as setup completes, not when the UI thread gets to it. */
    private val firstRunReady: () -> Unit = {
        val front = inFront
        runOnUiThread { if (front) autoStartSteam() }
    }

    private val retryStep: (com.droiddeck.launcher.session.Onboarding.Step) -> Unit = { step ->
        when (step) {
            com.droiddeck.launcher.session.Onboarding.Step.RUNTIME ->
                if (catalogFresh) autoUpdateRuntime(again = true) else if (!busy) Thread({ checkCatalog() }, "catalog").start()
            com.droiddeck.launcher.session.Onboarding.Step.PROTON -> protons.retryOwn()
            com.droiddeck.launcher.session.Onboarding.Step.STEAM -> protons.ensureSteamClient()
        }
    }

    private fun autoStartSteam() {
        if (isFinishing || isDestroyed || SessionState.running || !inFront) return
        if (busy) autoSteamPending = true else playSteam()
    }

    override fun onPause() {
        inFront = false
        updates.onPause()
        stopRightStickScroll()
        compatLaunchVisible = false
        if (android.os.Build.VERSION.SDK_INT >= 29) com.droiddeck.launcher.ui.DualScreenPanel.ownerPaused(taskId, true)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        com.droiddeck.launcher.session.Onboarding.resumed()
        if (!com.droiddeck.launcher.session.SessionState.running) com.droiddeck.launcher.ui.runPendingBionicMoves(this)
        if (!com.droiddeck.launcher.session.SessionState.running) com.droiddeck.launcher.core.RedmagicPerformance.recoverAsync(this)
        com.droiddeck.launcher.power.PowerManager.syncGameSpaceFan(this)
        if (!homeChoiceOpen) {
            HomeApp.releaseUnusedHomeEntry(this)
            refreshHomeAppState()
        }
        if (settingsMode == SessionService.MODE_STEAM) refreshFoundSteamLibraries()
        settingsMode?.let { mode ->
            hdrOn = SessionPrefs.hdr(this, mode)
            suspendPolicy = SessionPrefs.suspendPolicy(this, mode)
            steamDownloadsInBackground = SessionPrefs.steamDownloadsInBackground(this)
            if (mode == SessionService.MODE_STEAM) loadPicturePositions()
        }
        compatLaunchVisible = true
        com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, false)
        com.droiddeck.launcher.ui.DualScreenPanel.ownerPaused(taskId, false)
        orientation = SessionPrefs.orientation(this)
        launcherOrientation = com.droiddeck.launcher.core.AppUiPrefs.orientation(this)
        requestedOrientation = launcherOrientation
        homePage = com.droiddeck.launcher.core.AppUiPrefs.homePage(this)
        refreshWifiDiscovery()
        com.droiddeck.launcher.stores.StoresState.refresh(this)
        com.droiddeck.launcher.ports.PortsState.checkInBackground(this)
        com.droiddeck.launcher.stores.StoresState.libraryListener = libraryHook
        com.droiddeck.launcher.stores.battlenet.BattleNetClient.opener = battleNetHook
        com.droiddeck.launcher.ui.Motion.refresh(this)
        thawFlight = null
        com.droiddeck.launcher.ui.FrozenHandoff.inFlight = null
        com.droiddeck.launcher.ui.FrozenHandoff.takeExit()?.let { landing ->
            // the session just froze: its card lands on the Frozen tab, the launcher sliding in around it
            if (com.droiddeck.launcher.ui.Motion.scale != 0f) {
                com.droiddeck.launcher.ui.FrozenHandoff.enter = 0f
                com.droiddeck.launcher.ui.FrozenHandoff.inFlight = landing.slot
                com.droiddeck.launcher.ui.FrozenHandoff.landing = landing
            }
            com.droiddeck.launcher.ui.FrozenHandoff.openPending = true
            com.droiddeck.launcher.ui.FrozenHandoff.openRequests++
        }
        com.droiddeck.launcher.ui.QuitFlood.take()?.let { c ->
            returning = ReturningFlood(c, com.droiddeck.launcher.ui.LaunchOrigin.takeReturn())
        }
        refreshPhantomStatus()
        syncLossless()
        updates.onResume()
        drivers.checkOnOpen()
        resumeInterruptedPackages()
        protons.checkUpdates()
        catalogFresh = false
        if (!SessionState.running && !componentsQueueBusy && !LinuxRuntimeInstaller.isBusy()) {
            componentsQueueBusy = true
            Thread({
                val applied = runCatching { ComponentsManager.applyQueued(this) }.getOrDefault(emptyList())
                if (applied.isNotEmpty()) ui.post {
                    android.widget.Toast.makeText(this, getString(R.string.main_applied, applied.joinToString(", ")), android.widget.Toast.LENGTH_LONG).show()
                }
                if (!OfflineMode.enabled(this)) {
                    val updated = runCatching { ComponentUpdater.ensure(this, force = false) }
                        .onFailure { android.util.Log.w("ComponentUpdater", "automatic component updates", it) }.getOrDefault(emptyList())
                    if (updated.isNotEmpty()) android.util.Log.i("ComponentUpdater", updated.joinToString("; "))
                }
                ui.post {
                    componentsQueueBusy = false
                    if (showComponents) components.refreshComponents()
                    autoUpdateRuntime()
                }
            }, "components-queue").start()
        } else if (showComponents) components.refreshComponents()
        oscMode = SessionPrefs.oscMode(this)
        refreshController()
        refreshHomeAppState()
        refreshSecondScreenDisplays()
        refresh()
        decky.deckyInstalled = DeckyManager.installed(this)
        DeckyManager.syncCefMarker(this)
        decky.deckySupervisor = DeckyManager.supervisorEnabled(this)
        refreshAddedGames()
        if (catalog == null) loadDesktopCatalog()
        if (!busy) Thread({ checkCatalog() }, "catalog").start()
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(wifiLocationReceiver, android.content.IntentFilter(android.location.LocationManager.MODE_CHANGED_ACTION))
        registerReceiver(dateReceiver, android.content.IntentFilter(Intent.ACTION_DATE_CHANGED))
        registerReceiver(mediaReceiver, android.content.IntentFilter().apply {
            for (action in listOf(Intent.ACTION_MEDIA_MOUNTED, Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_REMOVED,
                Intent.ACTION_MEDIA_EJECT, Intent.ACTION_MEDIA_BAD_REMOVAL)) addAction(action)
            addDataScheme("file")
        })
        displayManager.registerDisplayListener(secondScreenDisplayListener, ui)
        com.droiddeck.launcher.input.DualScreen.watchTaken(bottomScreenListener)
        getSystemService(android.hardware.input.InputManager::class.java)?.registerInputDeviceListener(secondScreenTouchListener, ui)
        launcherStarted = true
        refreshSecondScreenDisplays()
        getSystemService(android.content.pm.LauncherApps::class.java).registerCallback(packageCallback, ui)
        HomeWidgets.startListening(this)
        resumePinPrompt()
    }

    private fun restorePendingUnlock(state: Bundle) {
        com.droiddeck.launcher.session.DesktopLock.handoff(state.getString(KEY_UNLOCK_MODE),
            state.getString(KEY_UNLOCK_UI), state.getString(KEY_UNLOCK_URL))?.copy(source = state.getString(KEY_UNLOCK_SOURCE))?.let(::askHandoff)
    }

    private fun resumePinPrompt() {
        pendingUnlock?.let(::askHandoff)
    }

    private fun stopPinPrompt() {
        pinAsk = null
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (HomeWidgets.onActivityResult(this, requestCode, resultCode)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveLauncherState(outState)
    }

    private fun saveLauncherState(outState: Bundle) {
        outState.putString(STATE_PROCESS, PROCESS)
        outState.putBoolean(STATE_HOME_CHOICE_OPEN, homeChoiceOpen)
        outState.putBoolean(STATE_GAME_SPACE_OFFERED, gameSpaceOffered)
        pendingSessionLogExport?.let { outState.putString(KEY_PENDING_SESSION_LOG_EXPORT, it.absolutePath) }
        queuedLaunch.launch?.let {
            outState.putParcelable(STATE_PENDING_GATE_LAUNCH, it)
            outState.putLong(STATE_PENDING_GATE_LAUNCH_AT, queuedLaunch.queuedAt)
        }
        if (slowUsbNever) SessionPrefs.setSlowUsbWarningOff(this)
        outState.putString(KEY_SAVE_PICKER_OWNER, savePickerOwner)
        saveCompatLaunch(outState)
        pendingSwitch?.let { outState.putParcelable(KEY_PENDING_SWITCH, it) }
        pendingUnlock?.let {
            outState.putString(KEY_UNLOCK_MODE, it.mode)
            outState.putString(KEY_UNLOCK_UI, it.ui)
            outState.putString(KEY_UNLOCK_URL, it.url)
            outState.putString(KEY_UNLOCK_SOURCE, it.source)
        }
        switchingTo?.let {
            outState.putParcelable(KEY_SWITCHING_TO, it)
            outState.putLong(KEY_SWITCH_DEADLINE, switchDeadline)
        }
    }

    private fun savedIntent(state: Bundle, key: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) state.getParcelable(key, Intent::class.java)
        else @Suppress("DEPRECATION") state.getParcelable(key)

    private fun restoreSavePickerOwner(state: Bundle?) {
        state?.getString(KEY_SAVE_PICKER_OWNER)?.let { savePickerOwner = it }
    }

    private fun finishPreparing(key: String, ticket: LaunchTicket) {
        if (preparingLaunches[key] === ticket) preparingLaunches = preparingLaunches - key
    }

    private fun prepareAndLaunch(
        g: Library.SteamGame,
        key: String,
        ticket: LaunchTicket? = null,
        returnHome: Boolean = false,
        onSettled: () -> Unit = {},
    ) {
        if (pkgStage != null) {
            ticket?.let {
                launchCoordinator.releaseHandling(it)
                finishPreparing(key, it)
            }
            android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val request = ticket ?: beginUiLaunch()
        if (!launchCoordinator.isCurrent(request)) {
            finishPreparing(key, request)
            return
        }
        preparingLaunches = preparingLaunches + (key to request)
        val done = { finishPreparing(key, request) }
        com.droiddeck.launcher.frontend.AutoComponents.beforeLaunch(this, g, onBlocked = { done(); onSettled() }) {
            if (!launchCoordinator.isCurrent(request) || isFinishing || isDestroyed) { done(); return@beforeLaunch }
            com.droiddeck.launcher.stores.StoreLaunch.prepare(this, g) {
                if (launchCoordinator.isCurrent(request) && !isFinishing && !isDestroyed) launchGame(g, returnHome, done, onSettled, request)
                else done()
            }
        }
    }

    override fun onDestroy() {
        SessionPrefs.sessionPrefs(this).unregisterOnSharedPreferenceChangeListener(suspendPrefListener)
        // The queued launch was saved before this; a restored activity keeps its copy, and this one must not start it too.
        if (com.droiddeck.launcher.session.Onboarding.onFirstRunReady === firstRunReady) com.droiddeck.launcher.session.Onboarding.onFirstRunReady = null
        if (com.droiddeck.launcher.session.Onboarding.onRetry === retryStep) com.droiddeck.launcher.session.Onboarding.onRetry = null
        queuedLaunchRunner.destroy()
        ui.removeCallbacks(rehideSystemBars)
        triggerKeys.cancel()
        launchCoordinator.cancelAll()
        if (isFinishing) LauncherJobs.abandonSavePick(savePickerOwner)
        cancelCompatLaunch()
        updates.unregister()
        frost.stop()
        runCatching { unregisterReceiver(shortcutsInstallStatus) }
        super.onDestroy()
    }

    override fun onRestart() {
        super.onRestart()
        homeChoiceOpen = false
    }

    override fun onStop() {
        stopPinPrompt()
        if (!homeChoiceOpen) HomeApp.releaseUnusedHomeEntry(this)
        unregisterReceiver(wifiLocationReceiver)
        unregisterReceiver(dateReceiver)
        unregisterReceiver(mediaReceiver)
        getSystemService(android.content.pm.LauncherApps::class.java).unregisterCallback(packageCallback)
        HomeWidgets.stopListening(this)
        ui.removeCallbacks(mediaRefresh)
        if (com.droiddeck.launcher.stores.StoresState.libraryListener === libraryHook) com.droiddeck.launcher.stores.StoresState.libraryListener = null
        if (com.droiddeck.launcher.stores.battlenet.BattleNetClient.opener === battleNetHook) com.droiddeck.launcher.stores.battlenet.BattleNetClient.opener = null
        displayManager.unregisterDisplayListener(secondScreenDisplayListener)
        com.droiddeck.launcher.input.DualScreen.unwatchTaken(bottomScreenListener)
        getSystemService(android.hardware.input.InputManager::class.java)?.unregisterInputDeviceListener(secondScreenTouchListener)
        launcherStarted = false
        com.droiddeck.launcher.ui.DualScreenPanel.hide(taskId)
        flood = null
        returning = null
        floodProgress = 0f
        com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
        super.onStop()
    }

    private fun refreshHomeAppState() {
        homeScreenEnabled = HomeApp.isHomeScreenEnabled(this)
        homeAppSelected = homeScreenEnabled && HomeApp.isDefault(this)
        defaultHomeLabel = HomeApp.defaultLabel(this)
        com.droiddeck.launcher.ui.NavTabs.syncHomeApps(this, homeAppSelected)
        refreshAndroidApps()
        integrationState = readIntegration()
    }

    private fun refreshAndroidApps() {
        if (!homeAppSelected && "android-apps" in com.droiddeck.launcher.ui.NavTabs.hidden) {
            ++androidAppsListing
            androidApps = emptyList()
            return
        }
        val seq = ++androidAppsListing
        if (homeAppSelected) HomePins.refresh(this)
        Thread({
            val apps = runCatching { HomeApp.launchableApps(this) }.getOrDefault(emptyList())
            ui.post { if (seq == androidAppsListing) androidApps = apps }
        }, "home-apps").start()
    }

    private fun refreshSecondScreenDisplays() {
        if (!::displayManager.isInitialized) return
        val ownDisplayId = ownDisplayId()
        dualScreenMode = SessionPrefs.dualScreenMode(this)
        secondScreenDisplays = SecondScreenDisplays.available(displayManager, ownDisplayId)
        ownScreen = ownDisplayId.takeIf { it != Display.DEFAULT_DISPLAY }?.let { id ->
            displayManager.getDisplay(id)?.takeIf { it.isValid }?.let { SecondScreenDisplay(id, "${it.name} · ${it.mode.physicalWidth}×${it.mode.physicalHeight}") }
        }
        dualScreenDevice = com.droiddeck.launcher.input.DualScreen.anyDisplay(displayManager, ownDisplayId) != null
        dualScreenSessions = SessionPrefs.dualScreenSessionMode(this)
        dualScreenControls = SessionPrefs.dualScreenSessionControls(this)
        androidTextFieldKeyboard = SessionPrefs.androidTextFieldKeyboard(this)
        val target = com.droiddeck.launcher.input.DualScreen.display(this, displayManager, ownDisplayId)
        dualDisplayId = target?.displayId ?: -1
        syncDualPanel()
    }

    private fun ownDisplayId(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 30) display?.displayId ?: android.view.Display.DEFAULT_DISPLAY else @Suppress("DEPRECATION") windowManager.defaultDisplay.displayId

    private fun syncDualPanel() {
        if (launchPending()) return
        if (launcherStarted && dualDisplayId >= 0) com.droiddeck.launcher.ui.DualScreenPanel.show(this, dualDisplayId, taskId)
        else com.droiddeck.launcher.ui.DualScreenPanel.hide(taskId)
    }

    private fun launchPending(): Boolean = gameLinkReading || (launchCoordinator.hasPending() && !gameLinkTried)

    private fun launchAndroidApp(app: HomeApp.LaunchableApp, displayId: Int?) {
        val onOwnScreen = displayId == null || displayId == (display?.displayId ?: Display.DEFAULT_DISPLAY)
        if (onOwnScreen) com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, true)
        val open = {
            try {
                HomeApp.launch(this, app, displayId)
            } catch (_: Exception) {
                com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(taskId, false)
                val label = secondScreenDisplays.firstOrNull { it.id == displayId }?.label
                val message = when {
                    displayId == null || displayId == Display.DEFAULT_DISPLAY -> getString(R.string.android_app_open_failed_primary, app.label)
                    label != null -> getString(R.string.android_app_open_failed_on, app.label, label)
                    else -> getString(R.string.android_app_open_failed_display, app.label, displayId)
                }
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        if (displayId != null && displayId == com.droiddeck.launcher.ui.DualScreenPanel.shownOn) {
            com.droiddeck.launcher.ui.DualScreenPanel.makeRoomForApp(this, displayId, open)
        } else {
            open()
        }
    }

    private fun offerHomeScreen() {
        if (!gameSpaceOffered && HomeApp.hasGameSpace(this) && !HomeApp.inGameSpace(this)) {
            gameSpaceOffered = true
            val opened = runCatching { gameSpaceAdd.launch(HomeApp.gameSpaceAddIntent()) }.isSuccess
            if (opened) {
                homeChoiceOpen = true
                android.widget.Toast.makeText(this, R.string.setup_home_game_space_first, android.widget.Toast.LENGTH_LONG).show()
                return
            }
        }
        enableHomeScreen()
    }

    private fun enableHomeScreen() {
        HomeApp.setHomeScreenEnabled(this, true)
        refreshHomeAppState()
        manageHomeApp()
    }

    private fun manageHomeApp() {
        homeChoiceOpen = true
        val request = HomeApp.roleRequestIntent(this)
        if (request != null) {
            homeRoleRequest.launch(request)
        } else if (runCatching { homeRoleRequest.launch(HomeApp.settingsIntent()) }.isFailure) {
            homeChoiceOpen = false
        }
    }

    private fun loadDesktopCatalog() {
        if (catalogLoading || catalog != null) return
        catalogLoading = true
        Thread({
            val fetched = DesktopCatalog.fetch()
            ui.post {
                catalog = fetched
                catalogLoading = false
                refreshPackages()
            }
        }, "catalog-desktop").start()
    }

    private fun saveAction(label: String, work: () -> String) {
        if (busy || LinuxRuntimeInstaller.isBusy() || saveBusy != null) return
        saveBusy = label
        Thread({
            val message = runCatching(work).getOrElse { e -> getString(R.string.main_action_failed, label, e.message ?: e.javaClass.simpleName) }
            ui.post {
                saveBusy = null
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }, "game-saves-action").start()
    }

    private fun openProtons() = openComponents(focusContent = true, tab = com.droiddeck.launcher.ui.PROTON_TAB)

    private fun refreshController() {
        controllerSettings = ControllerPrefs.read(this)
    }

    @Composable
    private fun MappingHost() {
        com.droiddeck.launcher.ui.InputSettingsPage(onBack = { showMapping = false })
    }

    private fun openComponents(focusContent: Boolean = true, tab: String? = null, gameKey: String? = null) {
        focusComponentsContent = focusContent
        componentsGameKey = gameKey
        if (tab != null) components.compComp = tab
        showPerformance = false
        showMapping = false
        showComponents = true
        fexPreset = SessionPrefs.fexPreset(this)
        forceSsbs = SessionPrefs.forceSsbs(this)
        fastSync = SessionPrefs.fastSync(this)
        fsyncFirst = SessionPrefs.fsyncFirst(this)
        syncFallback = SessionPrefs.syncFallback(this)
        components.refreshComponents(snapshotFirst = true)
        drivers.refreshDrivers()
        protons.refreshProtons()
        protons.checkUpdates()
    }

    private fun importComponent(uri: Uri) {
        val name = displayNameOf(uri) ?: "imported.wcp"
        components.componentAction(getString(R.string.comp_busy_importing)) {
            val tmp = File.createTempFile("component-import", ".wcp", cacheDir)
            try {
                contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: error(getString(R.string.comp_cannot_read))
                getString(R.string.comp_imported, ComponentUpdater.importPackage(this, tmp, name).version)
            } finally { tmp.delete() }
        }
    }

    @Composable
    private fun ComponentsHost() {
        ComponentsPage(
            snapshot = components.compSnapshot,
            catalog = components.compCatalog,
            catalogAt = components.compCatalogAt,
            protonId = components.compProton,
            comp = components.compComp,
            checking = components.compChecking,
            busy = if (busy) stage else components.compBusy,
            downloads = components.compDownloads,
            requestInitialFocus = focusComponentsContent,
            onProton = { components.chooseProton(it) },
            onViewProton = { components.compProton = it },
            defaultProtonId = components.compDefault,
            onComp = { components.compComp = it },
            onSwap = { file -> components.compProton?.let { pid -> val comp = components.compComp; components.componentAction(getString(R.string.comp_busy_swapping)) { ComponentsManager.chooseByHand(this, pid, comp) { ComponentsManager.swap(this, pid, file) } } } },
            onRestore = { version -> components.compProton?.let { pid -> val comp = components.compComp; components.componentAction(getString(R.string.comp_busy_restoring)) { ComponentsManager.chooseByHand(this, pid, comp) { ComponentsManager.restore(this, pid, comp, version) } } } },
            onCancelQueued = { components.compProton?.let { pid -> val comp = components.compComp; components.componentAction(getString(R.string.comp_busy_cancelling)) { ComponentsManager.chooseByHand(this, pid, comp) { ComponentsManager.cancelQueued(this, pid, comp); getString(R.string.comp_swap_cancelled) } } } },
            onDeletePackage = { file -> components.componentAction(getString(R.string.comp_busy_deleting)) { ComponentsManager.deletePackage(this, file) } },
            onDeleteOriginal = { version -> components.compProton?.let { pid -> val comp = components.compComp; components.componentAction(getString(R.string.comp_busy_deleting)) { ComponentsManager.deleteOriginal(this, pid, comp, version) } } },
            onDownload = { components.downloadComponent(it) },
            onRefresh = {
                components.refreshComponentCatalog()
                if (components.compModes.values.any { it == ComponentUpdates.AUTO }) components.checkComponentUpdates(force = true)
            },
            compModes = components.compModes,
            compAuto = components.compAuto,
            compAutoHeld = components.compAutoHeld,
            compAutoChecking = components.compAutoChecking,
            onCompMode = { comp, mode -> components.chooseComponentMode(comp, mode) },
            fex = components.fexBuilds.copy(checking = components.fexChecking || components.compAutoChecking),
            fexActions = com.droiddeck.launcher.ui.FexBuildsActions(
                onMode = { m -> components.chooseFexMode(m) },
                onPair = { tag -> components.chooseFexPair(tag) },
                onLinux = { tag -> components.chooseFexLinux(tag) },
                onWindows = { file -> components.chooseFexWindows(file) },
                onRefresh = { components.refreshFexBuilds() },
            ),
            onImport = { pickComponent.launch(InAppFilePicker.buildIntent(this, WCP_EXT, getString(R.string.comp_pick_wcp))) },
            onBack = { if (!com.droiddeck.launcher.ui.Hops.back { showComponents = false }) showComponents = false },
            games = steamGames.filter { it.library != Library.STEAM_SHORTCUT || it.shortcutDirect },
            initialGameKey = componentsGameKey,
            onUpscaler = { game ->
                com.droiddeck.launcher.ui.NpuPageNav.openGame = game.profileKey
                showComponents = false
                navRequest = "npu"
            },
            generalFexPreset = fexPreset,
            gpu = drivers.state(),
            gpuActions = com.droiddeck.launcher.ui.GpuDriversActions(
                onAuto = { on -> drivers.setMode(on) },
                onPair = { key -> drivers.selectPair(key) },
                onPairUpdate = { key -> drivers.updatePair(key) },
                onRefresh = { if (drivers.mode == SessionPrefs.GPU_DRIVERS_AUTO) drivers.ensureAuto(force = true) else drivers.checkLatestTurnip() },
                onSelectLinux = { id -> drivers.selectDriver(id, linux = true) },
                onSelectAndroid = { id -> drivers.selectDriver(id, linux = false) },
                onRemoveLinux = { id -> drivers.deleteDriver(id, linux = true) },
                onRemoveAndroid = { id -> drivers.deleteDriver(id, linux = false) },
                onDownloadDriver = { name -> drivers.downloadReleaseDriver(name) },
                onImportLinux = { pickLinuxDriver.launch(InAppFilePicker.buildIntent(this, ZIP_EXT, getString(R.string.drivers_pick_linux))) },
                onImportAndroid = { pickAndroidDriver.launch(InAppFilePicker.buildIntent(this, ZIP_EXT, getString(R.string.drivers_pick_android))) },
                onImportZip = { pickAnyDriver.launch(InAppFilePicker.buildIntent(this, ZIP_EXT, getString(R.string.drivers_pick_any))) },
                onRestoreBundled = { TurnipDriver(this).restoreBundled(); drivers.refreshDrivers() },
                onMode = { m -> drivers.chooseMode(m) },
                onRestart = { drivers.restartApp() },
            ),
            protons = com.droiddeck.launcher.ui.ProtonsState(
                rows = protons.protonRows, busyId = protons.protonBusyId, stage = protons.protonStage, percent = protons.protonPercent,
                runtimeReady = ready && !busy, sessionRunning = SessionState.running, experimental = protons.experimentalDirs,
                experimentalReleases = protons.experimentalReleases,
            ),
            protonActions = com.droiddeck.launcher.ui.ProtonsActions(
                onInstall = { id -> protons.installProton(id) },
                onCancel = { id -> ProtonExtras.tools.firstOrNull { it.id == id }?.let { ProtonExtras.unqueue(this, it) }; protons.refreshProtons() },
                onRemove = { id, dir -> protons.removeProton(id, dir) },
                onRemoveOlder = { id -> protons.removeProton(id, older = true) },
                onExperimentalFile = {
                    pickExperimentalProton.launch(InAppFilePicker.buildIntent(this, EXPERIMENTAL_PROTON_EXT, getString(R.string.xproton_install_file),
                        android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).path))
                },
                onExperimentalRelease = { release -> protons.installExperimentalRelease(release) },
                onRemoveExperimental = { dir -> protons.removeExperimental(dir) },
            ),
            protonOptions = {
                com.droiddeck.launcher.ui.ProtonOptions(
                    syncBackend = SessionPrefs.syncBackendOf(fastSync, fsyncFirst, syncFallback), fexPreset = fexPreset, forceSsbs = forceSsbs,
                    onSyncBackend = { id ->
                        SessionPrefs.setSyncBackend(this, id)
                        fastSync = SessionPrefs.fastSync(this)
                        fsyncFirst = SessionPrefs.fsyncFirst(this)
                        syncFallback = SessionPrefs.syncFallback(this)
                    },
                    onFexPreset = { id -> SessionPrefs.setFexPreset(this, id); fexPreset = id },
                    onForceSsbs = { on -> SessionPrefs.setForceSsbs(this, on); forceSsbs = on },
                )
            },
        )
        androidx.compose.runtime.LaunchedEffect(components.compDownloadRevision) { components.refreshComponents() }
        androidx.compose.runtime.LaunchedEffect(protons.protonBusyId) {
            if (protons.protonBusyId == null) {
                components.refreshComponents()
                protons.refreshProtons()
            }
        }
    }

    private fun refreshPackages() {
        packageRows = catalog?.map { PackageRow(it.id, it.kind, it.notes) }
        desktopInstalled = DesktopCatalog.desktopInstalled(this)
        desktopPresent = DesktopCatalog.desktopPresent(this)
    }

    private fun openBattleNet(args: List<String> = emptyList()) {
        if (pkgStage != null) {
            android.widget.Toast.makeText(this, R.string.main_wait_install_game, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val ticket = beginUiLaunch()
        val app = applicationContext
        Thread({
            val full = if (args.firstOrNull() == "--library") args else com.droiddeck.launcher.stores.battlenet.BattleNetClient.library(app) + args
            ui.post {
                if (isDestroyed || !launchCoordinator.isCurrent(ticket)) return@post
                val next = Intent(this, SessionActivity::class.java)
                    .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_RUN)
                    .putExtra(SessionService.EXTRA_PROGRAM, com.droiddeck.launcher.session.NoSteamLaunch.BATTLENET)
                    .putExtra(SessionService.EXTRA_PROGRAM_ARGS, full.toTypedArray())
                when {
                    !SessionState.running || SessionState.closing -> startSessionOrWait(next)
                    handToBattleNet(full, next, ticket) -> {}
                    else -> pendingSwitch = next
                }
            }
        }, "battlenet-open").start()
    }

    private fun handToBattleNet(args: List<String>, next: Intent, ticket: LaunchTicket, returnHome: Boolean = false): Boolean {
        if (SessionState.mode != SessionService.MODE_RUN || SessionState.program != com.droiddeck.launcher.session.NoSteamLaunch.BATTLENET) return false
        val library = args.takeIf { it.firstOrNull() == "--library" }?.getOrNull(1)
        val sessionLibrary = SessionState.programArgs.takeIf { it.firstOrNull() == "--library" }?.getOrNull(1)
        if (library != null && sessionLibrary != null && library != sessionLibrary) return false
        val request = if (library != null) args.drop(2) else args
        val app = applicationContext
        Thread({
            val handed = request.isEmpty() || com.droiddeck.launcher.stores.battlenet.BattleNetClient.request(LinuxRuntime.sessionRoot(app), request)
            ui.post {
                if (isDestroyed || !launchCoordinator.isCurrent(ticket)) return@post
                if (!handed) pendingSwitch = next
                else {
                    recordPlayed(next)
                    startActivity(Intent(this, SessionActivity::class.java).setAction(SessionService.ACTION_RESUME)
                        .returnTo(returnHome)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
            }
        }, "battlenet-request").start()
        return true
    }

    private fun launchProgram(path: String, args: Array<String>? = null, desktopProgram: Boolean = false) {
        beginUiLaunch()
        startActivity(Intent(this, SessionActivity::class.java)
            .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_RUN)
            .putExtra(SessionService.EXTRA_PROGRAM, path)
            .putExtra(com.droiddeck.launcher.session.DesktopLock.EXTRA_GATED, desktopProgram)
            .apply { if (args != null) putExtra(SessionService.EXTRA_PROGRAM_ARGS, args) })
    }

    private fun resumeInterruptedPackages() {
        if (runtimeChangesBlocked()) return
        val first = DesktopCatalog.interrupted(this).firstOrNull()
        if (first == null) {
            Thread({ DesktopCatalog.pruneDownloads(this) }, "prune-pkg").start()
            return
        }
        pkgId = first.id; pkgStage = getString(R.string.deskpkg_installing, first.name); pkgPercent = -1
        Thread({
            val problem = DesktopCatalog.resumeInterrupted(this) { stage, percent ->
                ui.post { pkgStage = stage; pkgPercent = percent }
            }
            ui.post {
                pkgStage = null; pkgId = null
                if (problem != null) android.widget.Toast.makeText(this, getString(R.string.main_pkg_problem, first.name, problem), android.widget.Toast.LENGTH_LONG).show()
                refreshPackages()
                refresh()
            }
        }, "resume-pkg").start()
    }

    private fun installPackage(id: String) {
        val entry = catalog?.firstOrNull { it.id == id } ?: return
        if (busy || LinuxRuntimeInstaller.isBusy() || pkgStage != null || SessionState.running) return
        pkgId = id; pkgStage = getString(R.string.store_starting); pkgPercent = -1
        Thread({
            val problem = DesktopCatalog.install(this, entry) { stage, percent ->
                ui.post { pkgStage = stage; pkgPercent = percent }
            }
            ui.post {
                pkgStage = null; pkgId = null
                if (problem != null) android.widget.Toast.makeText(this, getString(R.string.main_pkg_problem, entry.name, problem), android.widget.Toast.LENGTH_LONG).show()
                refreshPackages()
                refresh()
            }
        }, "install-pkg").start()
    }

    private fun removePackage(id: String) {
        val entry = catalog?.firstOrNull { it.id == id } ?: return
        if (busy || LinuxRuntimeInstaller.isBusy() || pkgStage != null || SessionState.running) return
        pkgId = id; pkgStage = getString(if (entry.kind == "appimage") R.string.main_removing_named else R.string.main_forgetting_named, entry.name); pkgPercent = -1
        Thread({
            DesktopCatalog.remove(this, entry)
            ui.post {
                pkgStage = null; pkgId = null
                refreshPackages()
                refresh()
            }
        }, "remove-pkg").start()
    }

    @Composable
    private fun ModeSheetHost(mode: String, tab: String, extras: com.droiddeck.launcher.ui.SheetExtras) {
        if (settingsMode != mode) return
        com.droiddeck.launcher.ui.ModeSheetRows(
            ModeSettings(
                mode = mode, resolution = resolution, resolutionPortrait = resolutionPortrait,
                panelSize = com.droiddeck.launcher.session.SessionDisplay.panelSize(this),
                hdr = hdrOn, hdrReason = hdrReason, hdrDisplay = hdrDisplay, zeroCopy = zeroCopyOn,
                producerAcquireFences = producerAcquireFences.takeIf {
                    mode == SessionService.MODE_STEAM &&
                        com.droiddeck.launcher.runtime.FrameAcquireWorkerProbe.available(this)
                },
                upscaler = upscaler, upscaleSharpness = upscaleSharpness,
                upscaleFrameGenOrder = upscaleFrameGenOrder, frameGen = frameGenMode,
                gpuDrivers = drivers.summary(),
                touchMode = touchMode,
                pen = pen,
                suspendPolicy = suspendPolicy,
                steamDownloadsInBackground = steamDownloadsInBackground,
                diskSpill = diskSpill,
                pipSupported = com.droiddeck.launcher.session.SessionPipController.supported(this),
                pipAutoEnter = pipAutoEnter,
                unfoldedControls = if (mode == SessionService.MODE_STEAM) unfoldedControls else null,
                unfoldedControlsWithController = unfoldedControlsWithController,
                oscMode = if (mode == SessionService.MODE_STEAM) oscMode else null,
                backHold = backHold,
                backActionsInverted = backActionsInverted,
                directAudio = if (mode == SessionService.MODE_STEAM) directAudio else null,
                picturePositionLandscape = picturePositionLandscape.takeIf { mode == SessionService.MODE_STEAM || mode == SessionService.MODE_DESKTOP },
                picturePositionPortrait = picturePositionPortrait.takeIf { mode == SessionService.MODE_STEAM || mode == SessionService.MODE_DESKTOP },
                integerScaling = if (mode == SessionService.MODE_STEAM) integerScaling else null,
                stretch16x9 = if (mode == SessionService.MODE_STEAM) stretch16x9 else null,
                avoidNotch = if (mode == SessionService.MODE_STEAM) avoidNotch else null,
                forceSoftwareRendering = if (mode == SessionService.MODE_DESKTOP && desktopInstalled) forceSoftwareRendering else null,
                forceSoftwareRenderingConflicted = mode == SessionService.MODE_DESKTOP && com.droiddeck.launcher.runtime.DesktopCompositor.conflicted(this),
                mic = if (mode == SessionService.MODE_STEAM) mic else null,
                gameStorage = if (mode == SessionService.MODE_STEAM) gameStorage else null,
                storageOptions = storageOptions,
                storageFat32 = storageFat32,
                steamLibraries = steamLibraries,
                foundSteamLibraries = foundSteamLibraries,
                allFilesAccessMissing = allFilesAccessMissing,
                storageDiagnostics = mode == SessionService.MODE_STEAM && storageDiagnostics,
                fexPreset = if (mode == SessionService.MODE_STEAM) fexPreset else null,
                forceSsbs = forceSsbs,
                syncBackend = if (mode == SessionService.MODE_STEAM) SessionPrefs.syncBackendOf(fastSync, fsyncFirst, syncFallback) else null,
                steamClientArch = if (mode == SessionService.MODE_STEAM) steamClientArch else null,
                returnAfterGame = if (mode == SessionService.MODE_STEAM) returnAfterGame else null,
                shaderPrecache = if (mode == SessionService.MODE_STEAM) shaderPrecache else null,
                valveProtonOnDemand = if (mode == SessionService.MODE_STEAM) valveProtonOnDemand else null,
                steamRepairQueued = steamRepairQueued,
                mangoapp = mangoapp,
                steamController = if (mode == SessionService.MODE_STEAM) steamController else null,
                startupSession = startupSession,
                desktopLock = desktopLock,
                bootMovie = if (mode == SessionService.MODE_STEAM) bootMovie else null,
                bootMovieSound = bootMovieSound,
                bootMovieCustomName = bootMovieCustomName,
                bootMovieImporting = bootMovieImporting,
                bootMovieProgress = bootMovieProgress,
                integration = if (mode == SessionService.MODE_STEAM) integrationState else null,
                deckyInstalled = if (mode == SessionService.MODE_STEAM) decky.deckyInstalled else null,
                deckyLatestRelease = if (mode == SessionService.MODE_STEAM) decky.deckyLatest else null,
                deckyBranch = decky.deckyBranch,
                deckyChecking = decky.deckyChecking, deckyStage = decky.deckyStage, deckyPercent = decky.deckyPercent,
                deckyDownloadingBinary = decky.deckyDownloadingBinary,
                deckyEnabled = decky.deckySupervisor, deckySessionRunning = SessionState.running,
                deckyPlugins = decky.deckyPlugins, deckyStore = decky.deckyStore, deckyStoreFailed = decky.deckyStoreFailed,
            ),
            ModeSettingsActions(
                onIntegration = ::configureIntegration,
                onIntegrationAppInfo = ::openAppInfo,
                onIntegrationLocation = ::openWifiDiscoverySettings,
                onResolution = { value -> SessionPrefs.setResolutionChoice(this, mode, value); loadResolutions(mode) },
                onResolutionPortrait = { value -> SessionPrefs.setResolutionChoice(this, mode, value, portrait = true); loadResolutions(mode) },
                onHdr = { on -> com.droiddeck.launcher.session.SessionHdr.set(this, mode, on); hdrOn = on },
                onZeroCopy = { on ->
                    SessionPrefs.setZeroCopy(this, mode, on); zeroCopyOn = on
                    if (com.droiddeck.launcher.wayland.CompositorHost.isStarted && !SessionState.hdr &&
                        SessionPrefs.prefMode(SessionState.mode) == SessionPrefs.prefMode(mode))
                        com.droiddeck.launcher.wayland.WaylandCompositor.nativeSetZeroCopy(on)
                },
                onProducerAcquireFences = {
                    SessionPrefs.setProducerAcquireFences(this, it)
                    producerAcquireFences = it
                },
                onGpuDrivers = { openComponents(focusContent = true, tab = com.droiddeck.launcher.ui.GPU_TAB) },
                onUpscaler = { m -> SessionPrefs.setUpscaler(this, m); upscaler = m },
                onUpscaleSharpness = { pct -> SessionPrefs.setUpscaleSharpness(this, pct); upscaleSharpness = pct },
                onUpscaleFrameGenOrder = { order ->
                    SessionPrefs.setUpscaleFrameGenOrder(this, order)
                    upscaleFrameGenOrder = SessionPrefs.upscaleFrameGenOrder(this)
                    if (com.droiddeck.launcher.wayland.CompositorHost.isStarted)
                        com.droiddeck.launcher.wayland.WaylandCompositor.nativeSetUpscaleFrameGenOrder(upscaleFrameGenOrder)
                },
                onTouch = { t -> SessionPrefs.setTouchMode(this, t); touchMode = t },
                onPen = { key, value -> SessionPrefs.setPenSetting(this, key, value); pen = SessionPrefs.pen(this) },
                onPenPalm = { on -> SessionPrefs.setPenPalm(this, on); pen = SessionPrefs.pen(this) },
                onSuspendPolicy = { policy ->
                    SessionPrefs.setSuspendPolicy(this, mode, policy)
                    suspendPolicy = policy
                    if (SessionPrefs.prefMode(SessionState.mode) == SessionPrefs.prefMode(mode)) SessionService.suspendPolicyChanged(this)
                },
                onSteamDownloadsInBackground = { enabled ->
                    SessionPrefs.setSteamDownloadsInBackground(this, enabled)
                    steamDownloadsInBackground = enabled
                    if (SessionPrefs.prefMode(SessionState.mode) == SessionService.MODE_STEAM) SessionService.suspendPolicyChanged(this)
                },
                onDiskSpill = { on -> SessionPrefs.setDiskSpill(this, on); diskSpill = on },
                onPipAutoEnter = { on -> SessionPrefs.setPipAutoEnter(this, on); pipAutoEnter = on },
                onUnfoldedControls = { on -> SessionPrefs.setUnfoldedControls(this, on); unfoldedControls = on },
                onUnfoldedControlsWithController = { on ->
                    SessionPrefs.setUnfoldedControlsWithController(this, on); unfoldedControlsWithController = on
                },
                onOsc = { o -> SessionPrefs.setOscMode(this, o); oscMode = o },
                onInputSettings = { showPerformance = false; showComponents = false; showMapping = true },
                onBackHold = { on -> SessionPrefs.setBackHold(this, on); backHold = on },
                onBackActionsInverted = { inverted ->
                    SessionPrefs.setBackActionsInverted(this, inverted)
                    backActionsInverted = inverted
                },
                onDirectAudio = { on -> SessionPrefs.setDirectAudio(this, on); directAudio = on },
                onPicturePosition = { portrait, value ->
                    SessionPrefs.setPicturePosition(this, portrait, value)
                    if (portrait) picturePositionPortrait = value else picturePositionLandscape = value
                },
                onIntegerScaling = { on -> SessionPrefs.setIntegerScaling(this, on); integerScaling = on },
                onStretch16x9 = { on -> SessionPrefs.setStretch16x9(this, on); stretch16x9 = on },
                onAvoidNotch = { on -> SessionPrefs.setAvoidNotch(this, on); avoidNotch = on },
                onForceSoftwareRendering = { on ->
                    val compositor = com.droiddeck.launcher.runtime.DesktopCompositor
                    if (!compositor.setForceSoftware(this, on))
                        android.widget.Toast.makeText(this, R.string.display_software_rendering_failed, android.widget.Toast.LENGTH_LONG).show()
                    forceSoftwareRendering = compositor.forceSoftware(this)
                },
                onMic = { on ->
                    SessionPrefs.setMicEnabled(this, on)
                    mic = on
                    if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
                    }
                },
                onGameStorage = { path, label -> setGameStorage(path, label) },
                onPickGameStorageFolder = {
                    pickGameStorage.launch(InAppFilePicker.buildDirIntent(this, getString(R.string.main_pick_game_storage), gameStorage.ifEmpty { null }))
                },
                onAddSteamLibrary = {
                    pickSteamLibrary.launch(InAppFilePicker.buildDirIntent(this, getString(R.string.libraries_pick), null))
                },
                onAddFoundSteamLibrary = { path -> addSteamLibrary(path) },
                onAllowAllFilesAccess = { com.droiddeck.launcher.files.AllFilesAccess.open(this) },
                onRenameSteamLibrary = { id, label ->
                    SteamLibraries.rename(this, id, label)
                    steamLibraries = SteamLibraries.list(this)
                    refresh()
                },
                onRemoveSteamLibrary = { id ->
                    SteamLibraries.remove(this, id)
                    steamLibraries = SteamLibraries.list(this)
                    refresh()
                    refreshFoundSteamLibraries()
                },
                onStorageDiagnostics = { on ->
                    SessionPrefs.setStorageDiagnosticsEnabled(this, on)
                    storageDiagnostics = on
                },
                onFexPreset = { id -> SessionPrefs.setFexPreset(this, id); fexPreset = id },
                onForceSsbs = { on -> SessionPrefs.setForceSsbs(this, on); forceSsbs = on },
                onSyncBackend = { id ->
                    SessionPrefs.setSyncBackend(this, id)
                    fastSync = SessionPrefs.fastSync(this)
                    fsyncFirst = SessionPrefs.fsyncFirst(this)
                    syncFallback = SessionPrefs.syncFallback(this)
                },
                onSteamRepair = { steamRepairQueued = SteamRepair.queue(this) },
                onSteamClientArch = { id ->
                    SessionPrefs.setSteamClientArch(this, id)
                    steamClientArch = id
                    loadShaderPrecache(mode)
                    refresh()
                },
                onMangoapp = { on -> SessionPrefs.setMangoapp(this, on); mangoapp = on },
                onReturnAfterGame = { on -> SessionPrefs.setReturnAfterGame(this, on); returnAfterGame = on },
                onShaderPrecache = { on -> SessionPrefs.setShaderPrecache(this, on); shaderPrecache = on },
                onValveProtonOnDemand = { on -> SessionPrefs.setValveProtonOnDemand(this, on); valveProtonOnDemand = on },
                onSteamController = { id -> SessionPrefs.setSteamController(this, id); steamController = id },
                onDesktopLock = { on -> toggleDesktopLock(on) },
                onStartupSession = { id ->
                    SessionPrefs.setStartupSession(this, id)
                    startupSession = id
                },
                onBootMovie = { id -> com.droiddeck.launcher.session.BootMovie.select(this, id); loadBootMovie() },
                onBootMovieSound = { on -> SessionPrefs.setBootMovieSound(this, on); bootMovieSound = on },
                onImportBootMovie = {
                    pickBootMovie.launch(InAppFilePicker.buildIntent(this, com.droiddeck.launcher.session.BootMovie.PICKER_EXTENSIONS, getString(R.string.boot_movie_pick)))
                },
                onBootMovieChanged = { loadBootMovie() },
                onDeckyInstall = { release -> decky.installDecky(release) },
                onDeckyCheck = { decky.refreshDecky() },
                onDeckyBranch = { branch -> decky.switchDeckyBranch(branch) },
                onDeckyEnabled = { enabled -> DeckyManager.setSupervisorEnabled(this, enabled); decky.deckySupervisor = enabled },
                onDeckyUninstall = {
                    DeckyManager.uninstall(this, wipeData = false)
                    decky.deckyInstalled = null
                    decky.deckySupervisor = false
                },
                onDeckyStoreRefresh = { decky.refreshStore() },
                onDeckyStoreInstall = { plugin -> decky.installStorePlugin(plugin) },
                onDeckyRemove = { plugin -> decky.removePlugin(plugin) },
                onPickDeckyPluginZip = {
                    pickDeckyPluginZip.launch(InAppFilePicker.buildIntent(this, ZIP_EXT, getString(R.string.main_pick_decky_zip)))
                },
                onDismiss = {},
            ),
            tab, extras,
        )
    }

    @Composable
    private fun PerformanceHost(embedded: Boolean = false, memory: @Composable () -> Unit = {}) {
        if (embedded) androidx.compose.runtime.LaunchedEffect(Unit) { refreshCores() }
        PerformancePage(
            cores = CpuCores.all.map { c -> CoreRow(c, "cpu$c" + (CpuCores.maxGhz(c)?.let { String.format(java.util.Locale.US, " · %.1f GHz", it) } ?: "")) },
            clientOverride = clientOverride, clientCores = clientCores, gameCores = gameCores, paceCores = paceCores,
            tuSysmem = tuSysmem, zinkLazy = zinkLazy, glThread = glThread, noGlError = noGlError, noXalia = noXalia,
            fastSync = fastSync,
            syncFallback = syncFallback,
            fsyncFirst = fsyncFirst,
            gamescopeRealtime = gamescopeRealtime,
            gpuClockPin = gpuClockPin,
            steamUiLite = steamUiLite,
            steamDownloadPause = steamDownloadPause,
            nativeDesktopAvailable = com.droiddeck.launcher.runtime.NativeGuest.nextSession(this), desktopAsUser = desktopAsUser, cursorComposite = cursorComposite,
            guestHostname = guestHostname, phantomWarning = phantomWarning,
            onClientOverride = { on -> SessionPrefs.setClientCpusOverride(this, on); clientOverride = on },
            onPaceCores = { on -> SessionPrefs.setPaceCores(this, on); paceCores = on },
            onTuSysmem = { on -> SessionPrefs.setTuSysmem(this, on); tuSysmem = on },
            onZinkLazy = { on -> SessionPrefs.setZinkLazy(this, on); zinkLazy = on },
            onGlThread = { on -> SessionPrefs.setGlThread(this, on); glThread = on },
            onNoGlError = { on -> SessionPrefs.setNoGlError(this, on); noGlError = on },
            onNoXalia = { on -> SessionPrefs.setNoXalia(this, on); noXalia = on },
            onFastSync = { on -> SessionPrefs.setFastSync(this, on); fastSync = on },
            onSyncFallback = { on -> SessionPrefs.setSyncFallback(this, on); syncFallback = on },
            onFsyncFirst = { on -> SessionPrefs.setFsyncFirst(this, on); fsyncFirst = on },
            onGamescopeRealtime = { on -> SessionPrefs.setGamescopeRealtime(this, on); gamescopeRealtime = on },
            onGpuClockPin = { on -> SessionPrefs.setGpuClockPin(this, on); gpuClockPin = on },
            onSteamUiLite = { value -> SessionPrefs.setSteamUiLite(this, value); steamUiLite = value },
            onSteamDownloadPause = { value -> SessionPrefs.setSteamDownloadPause(this, value); steamDownloadPause = value },
            onDesktopAsUser = { on -> SessionPrefs.setDesktopAsUser(this, on); desktopAsUser = on },
            onCursorComposite = { on -> SessionPrefs.setCursorComposite(this, on); cursorComposite = on },
            onGuestHostname = { name -> SessionPrefs.setGuestHostname(this, name) },
            onClientCore = { core, on ->
                clientCores = if (on) clientCores + core else clientCores - core
                SessionPrefs.setClientCpus(this, CpuCores.format(clientCores))
            },
            onGameCore = { core, on ->
                gameCores = if (on) gameCores + core else gameCores - core
                SessionPrefs.setGameCpus(this, CpuCores.format(gameCores))
            },
            onDismiss = { showPerformance = false },
            embedded = embedded,
            memory = memory,
            games = steamGames,
        )
    }

    private fun updateAddedGames(folders: List<String>, then: () -> Unit = {}) {
        if (folders.isEmpty()) return
        Thread({
            val fresh = folders.mapNotNull { f ->
                com.droiddeck.launcher.frontend.AddedGames.single(this, f)?.let { com.droiddeck.launcher.frontend.Library.addedGame(this, it) }
            }
            fresh.forEach { com.droiddeck.launcher.frontend.AutoComponents.refreshLater(this, it) }
            ui.post {
                val paths = folders.toSet()
                steamGames = (steamGames.filterNot { it.library == Library.ADDED && it.gameFiles?.path in paths } + fresh).distinctBy { it.gameId }
                then()
            }
        }, "added-games-update").start()
    }

    private val steamArtRefreshes = HashMap<Int, Int>()

    private fun refreshSteamGameArt(appId: Int) {
        val version = (steamArtRefreshes[appId] ?: 0) + 1
        steamArtRefreshes[appId] = version
        val shortcut = steamGames.firstOrNull { it.appId == appId && it.library == Library.STEAM_SHORTCUT }
        Thread({
            val fresh = if (shortcut != null) com.droiddeck.launcher.frontend.SteamShortcuts.reload(this, shortcut) ?: return@Thread
                else com.droiddeck.launcher.frontend.Library.steamGames(this, soundtracks = true).firstOrNull { it.appId == appId } ?: return@Thread
            ui.post {
                if (steamArtRefreshes[appId] != version) return@post
                if (shortcut != null) steamGames = steamGames.map { if (it.appId == appId && it.library == Library.STEAM_SHORTCUT) fresh else it }
                else if (fresh.soundtrack) soundtracks = soundtracks.map { if (it.appId == appId && it.library != Library.ADDED) fresh else it }
                else steamGames = steamGames.map { if (it.appId == appId && it.library != Library.ADDED && it.library != Library.STEAM_SHORTCUT) fresh else it }
            }
        }, "steam-art-update").start()
    }

    private fun addSoundtrack(folder: java.io.File) {
        val op = ++soundtrackOp
        soundtrackAddScan = libraryScanGeneration
        soundtrackWork.execute {
            val added = com.droiddeck.launcher.frontend.AddedSoundtracks.add(this, folder)
            val list = com.droiddeck.launcher.frontend.AddedSoundtracks.games(this)
            ui.post {
                if (added) {
                    soundtrackRemovals[folder.path]?.takeIf { it.op < op }?.let {
                        soundtrackRemovals.remove(folder.path)
                        com.droiddeck.launcher.playback.SoundtrackController.allow(listOf(folder.path))
                    }
                    val visible = list.filterNot { s -> s.gameFiles?.path?.let { soundtrackRemovals[it] }?.let { it.op > op } == true }
                    soundtracks = soundtracks.filter { it.library != Library.ADDED } + visible
                } else android.widget.Toast.makeText(this, R.string.soundtracks_add_empty, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshAddedSoundtracks() {
        val op = soundtrackOp
        soundtrackWork.execute {
            val list = com.droiddeck.launcher.frontend.AddedSoundtracks.games(this)
            ui.post {
                if (op != soundtrackOp) return@post
                val visible = list.filterNot { s -> s.gameFiles?.path?.let { soundtrackRemovals[it] } != null }
                soundtracks = soundtracks.filter { it.library != Library.ADDED } + visible
            }
        }
    }

    private fun removeSoundtrack(g: Library.SteamGame) {
        val path = g.gameFiles?.path
        val added = g.library == Library.ADDED
        val target = if (added) null else com.droiddeck.launcher.frontend.GameRemoval.steamFiles(g) ?: return
        com.droiddeck.launcher.playback.SoundtrackController.stopIf(this, g.gameFiles)
        val marker = SoundtrackRemoval(++soundtrackOp, libraryScanGeneration, added)
        path?.let { soundtrackRemovals[it] = marker }
        if (target == null) {
            soundtracks = soundtracks.filterNot { it.appId == g.appId && it.library == Library.ADDED }
            soundtrackWork.execute {
                val removed = com.droiddeck.launcher.frontend.AddedSoundtracks.remove(this, path.orEmpty())
                val list = if (removed) emptyList() else com.droiddeck.launcher.frontend.AddedSoundtracks.games(this)
                if (!removed) ui.post {
                    if (path != null && soundtrackRemovals[path] === marker) {
                        soundtrackRemovals.remove(path)
                        com.droiddeck.launcher.playback.SoundtrackController.allow(listOf(path))
                    }
                    soundtracks = soundtracks.filter { it.library != Library.ADDED } + list.filterNot { s -> s.gameFiles?.path?.let { soundtrackRemovals[it] } != null }
                    android.widget.Toast.makeText(this, getString(R.string.gfiles_remove_failed, g.name), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        soundtrackWork.execute {
            val deleted = com.droiddeck.launcher.frontend.GameRemoval.delete(target)
            ui.post {
                if (deleted) {
                    marker.scan = libraryScanGeneration
                    marker.settled = true
                } else {
                    if (path != null && soundtrackRemovals[path] === marker) {
                        soundtrackRemovals.remove(path)
                        com.droiddeck.launcher.playback.SoundtrackController.allow(listOf(path))
                    }
                    android.widget.Toast.makeText(this, getString(R.string.gfiles_remove_failed, g.name), android.widget.Toast.LENGTH_SHORT).show()
                }
                refresh()
            }
        }
    }

    private fun removeGame(g: Library.SteamGame) {
        if (g.soundtrack) { removeSoundtrack(g); return }
        val folder = g.gameFiles
        when (com.droiddeck.launcher.frontend.GameRemoval.kind(g)) {
            com.droiddeck.launcher.frontend.GameRemoval.Kind.LAUNCHER, com.droiddeck.launcher.frontend.GameRemoval.Kind.FOREIGN -> Unit
            com.droiddeck.launcher.frontend.GameRemoval.Kind.SHORTCUT -> if (folder != null) removeAddedGame(folder.path, g.gameId, g.name)
            com.droiddeck.launcher.frontend.GameRemoval.Kind.STORE -> {
                val installed = com.droiddeck.launcher.frontend.GameRemoval.storeGame(g)
                if (installed != null) {
                    com.droiddeck.launcher.stores.StoresState.uninstall(this, installed) { refreshAddedGames(); refresh() }
                    return
                }
                if (g.library == Library.ADDED) {
                    if (folder != null) removeAddedGame(folder.path, g.gameId, g.name)
                    return
                }
                val target = com.droiddeck.launcher.frontend.GameRemoval.steamFiles(g) ?: return
                if (Library.fromSteamClient(g)) {
                    com.droiddeck.launcher.stores.steam.SteamStore.uninstall(this, g.appId, target.manifest, fallback = { com.droiddeck.launcher.frontend.GameRemoval.delete(target) }) { refreshAddedGames(); refresh() }
                    return
                }
                Thread({
                    com.droiddeck.launcher.frontend.GameRemoval.delete(target)
                    ui.post { refreshAddedGames(); refresh() }
                }, "game-remove").start()
            }
        }
    }

    private fun removeAddedGame(folder: String, appId: Long?, name: String) {
        steamGames = steamGames.filterNot { it.library == Library.ADDED && it.gameFiles?.path == folder }
        Thread({ com.droiddeck.launcher.frontend.AddedGames.remove(this, java.io.File(folder), appId, name) }, "added-game-remove").start()
    }

    private fun refreshAddedGames() {
        checkUsbLink()
        sgdbKeyKnown()
        fetchAddedGameArt()
    }

    private fun sgdbKeyKnown() {
        Thread({
            val set = com.droiddeck.launcher.frontend.SteamGridDb.userKey(this).isNotEmpty()
            ui.post { sgdbUserKey = set }
        }, "sgdb-key-state").start()
    }

    private fun fetchAddedGameArt() {
        if (SessionPrefs.addedGamesArt(this) && !artFetchRunning) {
            artFetchRunning = true
            Thread({
                try {
                    val games = com.droiddeck.launcher.frontend.AddedGames.scan(this)
                    if (com.droiddeck.launcher.frontend.AddedGameArt.fetchMissing(this, games)) ui.post { refresh() }
                } finally {
                    artFetchRunning = false
                }
            }, "added-art").start()
        }
    }

    private var pipAutoEnter by mutableStateOf(false)
    private var unfoldedControls by mutableStateOf(false)
    private var unfoldedControlsWithController by mutableStateOf(false)
    private var shaderPrecacheGeneration = 0

    private fun loadShaderPrecache(mode: String) {
        val generation = ++shaderPrecacheGeneration
        shaderPrecache = null
        if (mode != SessionService.MODE_STEAM) return
        Thread({
            val precache = SessionPrefs.shaderPrecache(this)
            ui.post {
                if (!isDestroyed && generation == shaderPrecacheGeneration) shaderPrecache = precache
            }
        }, "shader-precache").start()
    }

    private fun loadResolutions(mode: String) {
        val panel = com.droiddeck.launcher.session.SessionDisplay.panelSize(this)
        resolution = SessionPrefs.resolutionStored(this, mode, panel, false)
        resolutionPortrait = SessionPrefs.resolutionStored(this, mode, panel, true)
    }

    private fun loadPicturePositions() {
        picturePositionLandscape = SessionPrefs.picturePosition(this, portrait = false)
        picturePositionPortrait = SessionPrefs.picturePosition(this, portrait = true)
    }

    private fun loadModeSettings(mode: String) {
        pipAutoEnter = SessionPrefs.pipAutoEnter(this)
        unfoldedControls = SessionPrefs.unfoldedControls(this)
        unfoldedControlsWithController = SessionPrefs.unfoldedControlsWithController(this)
        loadResolutions(mode)
        fexPreset = SessionPrefs.fexPreset(this)
        forceSsbs = SessionPrefs.forceSsbs(this)
        fastSync = SessionPrefs.fastSync(this)
        fsyncFirst = SessionPrefs.fsyncFirst(this)
        syncFallback = SessionPrefs.syncFallback(this)
        steamClientArch = SessionPrefs.steamClientArch(this)
        steamRepairQueued = SteamRepair.queued(this)
        mangoapp = SessionPrefs.mangoapp(this)
        returnAfterGame = SessionPrefs.returnAfterGame(this)
        valveProtonOnDemand = SessionPrefs.valveProtonOnDemand(this)
        loadShaderPrecache(mode)
        steamController = SessionPrefs.steamController(this)
        startupSession = SessionPrefs.startupSession(this)
        syncDesktopLock()
        loadBootMovie()
        hdrOn = SessionPrefs.hdr(this, mode)
        zeroCopyOn = SessionPrefs.zeroCopy(this, mode)
        producerAcquireFences = SessionPrefs.producerAcquireFences(this)
        upscaler = SessionPrefs.upscaler(this)
        upscaleSharpness = SessionPrefs.upscaleSharpness(this)
        upscaleFrameGenOrder = SessionPrefs.upscaleFrameGenOrder(this)
        frameGenMode = FrameGen.mode(this)
        hdrReason = com.droiddeck.launcher.wayland.HdrSupport.blocked(this)
        hdrDisplay = com.droiddeck.launcher.wayland.HdrSupport.probe(this).reason == null
        touchMode = SessionPrefs.touchMode(this)
        if (!SessionPrefs.penSeen(this) && com.droiddeck.launcher.input.PenStream.penConnected()) SessionPrefs.setPenSeen(this)
        pen = SessionPrefs.pen(this).takeIf { SessionPrefs.penSeen(this) }
        suspendPolicy = SessionPrefs.suspendPolicy(this, mode)
        steamDownloadsInBackground = SessionPrefs.steamDownloadsInBackground(this)
        sessionSnapshots = SessionPrefs.sessionSnapshots(this)
        diskSpill = SessionPrefs.diskSpill(this)
        oscMode = SessionPrefs.oscMode(this)
        backHold = SessionPrefs.backHold(this)
        backActionsInverted = SessionPrefs.backActionsInverted(this)
        directAudio = SessionPrefs.directAudio(this)
        loadPicturePositions()
        integerScaling = SessionPrefs.integerScaling(this)
        stretch16x9 = SessionPrefs.stretch16x9(this)
        avoidNotch = SessionPrefs.avoidNotch(this)
        forceSoftwareRendering = com.droiddeck.launcher.runtime.DesktopCompositor.forceSoftware(this)
        mic = SessionPrefs.micEnabled(this)
        refreshWifiDiscovery()
        gameStorage = SessionPrefs.gameStorage(this)
        steamLibraries = SteamLibraries.list(this)
        if (mode == SessionService.MODE_STEAM) refreshFoundSteamLibraries()
        storageDiagnostics = SessionPrefs.storageDiagnosticsEnabled(this)
        settingsMode = mode
        Thread({
            drivers.refreshDrivers()
            val storage = GameStorage.options(this)
            val fat32 = GameStorage.effective(this)?.path?.let(GameStorage::isFat32) == true
            val deckyInstalled = if (mode == SessionService.MODE_STEAM) DeckyManager.installed(this) else null
            val deckySupervisor = mode == SessionService.MODE_STEAM && DeckyManager.supervisorEnabled(this)
            ui.post {
                storageOptions = storage
                storageFat32 = fat32
                if (mode == SessionService.MODE_STEAM) {
                    decky.deckyInstalled = deckyInstalled
                    decky.deckySupervisor = deckySupervisor
                    decky.refreshDecky()
                    decky.refreshPlugins()
                }
                fetchAddedGameArt()
            }
        }, "mode-settings").start()
    }

    private fun setGameStorage(path: String, label: String) {
        if (path.isNotEmpty() && path != SessionPrefs.GAME_STORAGE_OFF) {
            val problem = GameStorage.prepare(this, path)
            if (problem != null) {
                android.widget.Toast.makeText(this, getString(R.string.main_storage_not_usable, problem), android.widget.Toast.LENGTH_LONG).show()
                return
            }
        }
        SessionPrefs.setGameStorage(this, path, label)
        gameStorage = path
        val effective = GameStorage.effective(this)?.path
        storageFat32 = effective?.let(GameStorage::isFat32) == true
        if (storageFat32) android.widget.Toast.makeText(this, R.string.main_storage_fat32, android.widget.Toast.LENGTH_LONG).show()
        val removed = SessionPrefs.removedAddedGames(this)
        com.droiddeck.launcher.frontend.AddedGamesPublisher.later(this) {
            if (path != SessionPrefs.GAME_STORAGE_OFF) {
                var restoreError: Throwable? = null
                val restored = com.droiddeck.launcher.frontend.AddedGames.restoreStorage(applicationContext, path, effective, removed) { e ->
                    if (restoreError == null) restoreError = e
                }
                ui.post {
                    if (isDestroyed) return@post
                    restoreError?.let { e ->
                        android.widget.Toast.makeText(
                            this,
                            getString(R.string.main_storage_not_usable, e.message ?: e.javaClass.simpleName),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                    if (restored.isNotEmpty()) refresh()
                }
                com.droiddeck.launcher.frontend.AddedGames.syncRestoredShortcuts(applicationContext, restored)
            }
        }
        checkUsbLink()
        if (settingsMode == SessionService.MODE_STEAM) refreshFoundSteamLibraries()
        refresh()
    }

    private fun checkUsbLink() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { ui.post { checkUsbLink() }; return }
        val scan = ++usbScan
        Thread({
            val drive = runCatching { com.droiddeck.launcher.session.UsbLink.slowLibrary(this) }.getOrNull()
            ui.post {
                if (scan != usbScan || isFinishing) return@post
                val due = drive?.takeIf { com.droiddeck.launcher.session.UsbLink.stillDue(this, it) }
                if (due == null) { if (slowUsb != null) showSlowUsb(null) } else if (slowUsb?.key != due.key) showSlowUsb(due)
            }
        }, "usb-link").start()
    }

    private fun refreshCores() {
        clientOverride = SessionPrefs.clientCpusOverride(this)
        glThread = SessionPrefs.glThread(this)
        noGlError = SessionPrefs.noGlError(this)
        clientCores = CpuCores.parse(SessionPrefs.clientCpus(this)).ifEmpty { CpuCores.all.toSet() }
        gameCores = CpuCores.parse(SessionPrefs.gameCpus(this)).ifEmpty { CpuCores.all.toSet() }
        tuSysmem = SessionPrefs.tuSysmem(this)
        zinkLazy = SessionPrefs.zinkLazy(this)
        vkBridge = SessionPrefs.vkBridge(this)
        venus = SessionPrefs.venus(this)
        venusHostVulkan = com.droiddeck.launcher.session.VenusComponent.hostVulkanTooOld(this)
        vkBridgeSafe = SessionPrefs.vkBridgeSafe(this)
        bridgeProtonDxvk = SessionPrefs.bridgeProtonDxvk(this)
        noXalia = SessionPrefs.noXalia(this)
        fastSync = SessionPrefs.fastSync(this)
        syncFallback = SessionPrefs.syncFallback(this)
        fsyncFirst = SessionPrefs.fsyncFirst(this)
        gamescopeRealtime = SessionPrefs.gamescopeRealtime(this)
        paceCores = SessionPrefs.paceCores(this)
        gpuClockPin = SessionPrefs.gpuClockPin(this)
        steamUiLite = SessionPrefs.steamUiLite(this)
        steamDownloadPause = SessionPrefs.steamDownloadPause(this)
        desktopAsUser = SessionPrefs.desktopAsUser(this)
        cursorComposite = SessionPrefs.cursorComposite(this)
        guestHostname = SessionPrefs.guestHostname(this)
        refreshPhantomStatus()
    }

    private fun gameDebugLogsNeedsRestart(): Boolean =
        SessionPrefs.logsEnabled(this) && SessionPrefs.gameDebugLogsEnabled(this) &&
            !SessionPaths.currentSessionLogsRetained(this)

    private fun shareEnhancedArchives(zips: List<java.io.File>) {
        if (isFinishing || isDestroyed) return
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
                    android.util.Log.w("SessionLogShare", "could not share latest session logs", it)
                    android.widget.Toast.makeText(this, R.string.session_logs_share_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshSteamGpuDrawing() {
        steamGpuDrawing = SessionPrefs.steamGpuDrawingShown(this)
    }

    private fun refresh() {
        val listX64 = SessionPrefs.activeSteamClientArch(this) == "x86_64"
        if (listX64 != steamGamesX64) {
            steamGamesX64 = listX64
            steamGames = steamGames.filterNot { Library.fromSteamClient(it) || it.library == Library.STEAM_SHORTCUT || (it.library == Library.ADDED && it.gameId in 1..0xFFFFFFFFL) }
        }
        if (!busy && LinuxRuntimeInstaller.isBusy()) followRuntimeOperation { LinuxRuntimeInstaller.attach(it) }
        if (showComponents) drivers.refreshDrivers()
        addedGamesArt = SessionPrefs.addedGamesArt(this)
        desktopInstalled = DesktopCatalog.desktopInstalled(this)
        desktopPresent = DesktopCatalog.desktopPresent(this)
        battleNetInstalled = com.droiddeck.launcher.runtime.BattleNet.installed(this)
        offlineAccount = OfflineMode.account(this)
        offlineManually = OfflineMode.enabled(this)
        offlineMode = OfflineMode.mode(this)
        installed = LinuxRuntimeInstaller.installedVersion(this)
        ready = LinuxRuntime.isInstalled(this)
        vkBridge = SessionPrefs.vkBridge(this)
        venus = SessionPrefs.venus(this)
        venusHostVulkan = com.droiddeck.launcher.session.VenusComponent.hostVulkanTooOld(this)
        vkBridgeSafe = SessionPrefs.vkBridgeSafe(this)
        bridgeProtonDxvk = SessionPrefs.bridgeProtonDxvk(this)
        removalPending = LinuxRuntimeInstaller.hasRemovalPending(this)
        ui.post { autoUpdateRuntime() }
        Thread({ com.droiddeck.launcher.session.Onboarding.recheck(this) }, "onboarding-recheck").start()
        frameGenMode = FrameGen.mode(this)
        frameGenLabel = FrameGen.label(this)
        romsDir = SessionPrefs.romsDir(this).takeIf { it.isNotEmpty() }
        logsEnabled = SessionPrefs.logsEnabled(this)
        enhancedDiagnosticsArmed = com.droiddeck.launcher.session.EnhancedDiagnostics.isArmed(this)
        gameDebugLogsEnabled = SessionPrefs.gameDebugLogsEnabled(this)
        gameDebugLogsNeedsRestart = gameDebugLogsNeedsRestart()
        vacDiagnostics = SessionPrefs.vacDiagnostics(this)
        agentCommands = com.droiddeck.launcher.agent.AgentAccess.commandsEnabled(this)
        graphicsLogs = SessionPrefs.detailedGraphicsLogs(this)
        buildWatermark = SessionPrefs.buildWatermarkEnabled(this)
        refreshSteamGpuDrawing()
        bridgeFellBack = SessionPrefs.bridgeFellBack(this)
        bridgeFellBackMemory = SessionPrefs.bridgeFellBackForMemory(this)
        clearCachedApps = SessionPrefs.clearCachedApps(this)
        adbPaired = WirelessAdbFix.hasSavedPairing(this)
        backgroundAppLimit = SessionPrefs.backgroundAppLimit(this)
        sessionSnapshots = SessionPrefs.sessionSnapshots(this)
        frozenSessions = com.droiddeck.launcher.session.SessionSnapshots.all(this)
        // decoded pictures are kept for the newest slots only: an older one shows the snowflake, so the memory
        // they hold has a limit however many sessions are frozen
        val pictured = frozenSessions.filter { it.frame != null }.take(MAX_FROZEN_PICTURES).associate { "${it.id}@${it.savedAt}" to it.frame!! }
        if (pictured.keys != frozenPictures.keys) {
            val kept = frozenPictures.filterKeys { it in pictured }
            Thread({
                // pictures already decoded are kept; only new slots are read
                val images = pictured.mapNotNull { (key, file) ->
                    (kept[key] ?: decodeFrozenPicture(file.path))?.let { key to it }
                }.toMap()
                ui.post {
                    val now = frozenSessions.filter { it.frame != null }.take(MAX_FROZEN_PICTURES).mapTo(HashSet()) { "${it.id}@${it.savedAt}" }
                    if (now == pictured.keys) frozenPictures = images
                }
            }, "snapshot-pictures").start()
        }
        runningLabel = if (SessionState.running) when (SessionState.mode) {
            SessionService.MODE_DESKTOP -> getString(R.string.rail_desktop)
            SessionService.MODE_RUN -> Library.nameForProgram(SessionState.program)
                ?: SessionState.program?.substringAfterLast('/')?.substringBefore('.') ?: getString(R.string.main_running_program)
            else -> "Steam"
        } else null
        val scanGeneration = ++libraryScanGeneration
        val artRefreshesAtStart = HashMap(steamArtRefreshes)
        if (shortcutPicker) shortcutLibraryScanning = true
        if (!OfflineMode.enabled(this)) {
            Thread({ com.droiddeck.launcher.session.FexCatalog.refresh(this) }, "fex-catalog").start()
        }
        Thread({
            val emus = Library.emulators(this) { id -> DesktopCatalog.installed(this, id) != null }
            ui.post { if (scanGeneration == libraryScanGeneration) emulatorList = emus }
            if (ready) {
                if (!SessionState.running) com.droiddeck.launcher.session.ShaderPrecompManager.request(this)
                val quick = runCatching { Library.steamGames(this) }.getOrNull()
                val claimed = quick?.let { runCatching { Library.claimedFolders(it) }.getOrDefault(emptySet()) }.orEmpty()
                if (quick != null) ui.post {
                    if (scanGeneration == libraryScanGeneration && steamGames.isNotEmpty()) {
                        val before = steamGames.map { it.gameId }.toSet()
                        val fresh = quick.filter { it.gameId !in before }
                        if (fresh.isNotEmpty()) {
                            steamGames = Library.mergeQuickSteamGames(quick, steamGames, claimed)
                            fresh.forEach { com.droiddeck.launcher.frontend.AutoComponents.queueGame(this, it, asked = false) }
                        }
                    }
                }
            }
            val scannedArch = SessionPrefs.activeSteamClientArch(this)
            val scannedX64 = scannedArch == "x86_64"
            val scannedSoundtracks = runCatching {
                (if (ready || com.droiddeck.launcher.runtime.LinuxRuntime.hasRootfs(this)) Library.soundtracks(this, scannedArch) else emptyList()) +
                    com.droiddeck.launcher.frontend.AddedSoundtracks.games(this)
            }.getOrDefault(emptyList())
            ui.post {
                if (scanGeneration == libraryScanGeneration) {
                    val scanned = if (scanGeneration <= soundtrackAddScan) scannedSoundtracks + soundtracks.filter { cur -> cur.library == Library.ADDED && scannedSoundtracks.none { it.library == Library.ADDED && it.appId == cur.appId } } else scannedSoundtracks
                    val kept = scanned.filterNot { s -> s.gameFiles?.path?.let { p -> soundtrackRemovals[p]?.let { m -> !m.settled || s.library == Library.ADDED || scanGeneration <= m.scan } } == true }
                    com.droiddeck.launcher.playback.SoundtrackController.allow(kept.mapNotNull { it.gameFiles?.path })
                    soundtracks = kept
                    soundtracksLoaded = true
                }
            }
            val games = if (ready || com.droiddeck.launcher.runtime.LinuxRuntime.hasRootfs(this)) Library.launchableGames(this, arch = scannedArch) else emptyList()
            val all = games.distinctBy { it.gameId }
            if (ready && scanGeneration == libraryScanGeneration) com.droiddeck.launcher.frontend.LibraryCache.save(this, all, scannedX64)
            val endedSession = SessionState.sessionId.takeIf { !SessionState.running && it != null && it != componentSweepSession }
            val sweepDue = ready && (!componentSweepDone || endedSession != null)
            if (sweepDue) {
                componentSweepDone = true
                endedSession?.let { componentSweepSession = it }
            }
            val restoreDue = synchronized(componentRestoreLock) {
                val now = android.os.SystemClock.elapsedRealtime()
                val due = ready && (lastComponentRestore == 0L || now - lastComponentRestore >= COMPONENT_RESTORE_MS)
                if (due) {
                    lastComponentRestore = now
                } else if (ready && !componentRestoreRetry) {
                    componentRestoreRetry = true
                    ui.postDelayed({ retryComponentRestore() }, (COMPONENT_RESTORE_MS - (now - lastComponentRestore)).coerceAtLeast(0L))
                }
                due
            }
            if (restoreDue || sweepDue) ui.postDelayed({
                Thread({
                    if (restoreDue) runCatching { com.droiddeck.launcher.frontend.AutoComponents.restoreMissing(this) }.onFailure { Log.w(TAG, "components: restore failed", it) }
                    if (sweepDue) com.droiddeck.launcher.frontend.AutoComponents.sweep(this, all)
                }, "components-restore").start()
            }, 10_000)
            ui.post {
                if (scanGeneration == libraryScanGeneration) {
                    val current = steamGames.filter { it.library != Library.ADDED }.associateBy { it.appId }
                    steamGamesX64 = scannedX64
                    steamGames = all.map { g ->
                        val newer = current[g.appId]
                        if (newer != null && g.library != Library.ADDED && steamArtRefreshes[g.appId] != artRefreshesAtStart[g.appId]) g.withArt(newer.art, newer.hero, newer.icon, newer.logo) else g
                    }
                    shortcutLibraryScanning = false
                    handleGameLink(all)
                }
            }
            if (!OfflineMode.enabled(this) && CoverArt.fetchMissing(this, emus.flatMap { it.games })) {
                val refreshed = Library.emulators(this) { id -> DesktopCatalog.installed(this, id) != null }
                ui.post { emulatorList = refreshed }
            }
        }, "library").start()
    }

    private fun onRuntimeButton() {
        if (runtimeChangesBlocked()) return
        val release = available
        if (removalPending) {
            showRemove = true
            return
        }
        if (installed != null && release?.version == installed) {
            showRuntimeActions = release
            return
        }
        if (release == null) {
            Thread({ checkCatalog() }, "catalog").start()
            return
        }
        if (installed == null && !com.droiddeck.launcher.core.DeviceSupport.canDraw(this)) { showNonAdreno = release; return }
        install(release)
    }

    /** Thaws [slot] out of its tile: the tile picture flies up into the card the session thaws from. */
    private fun thawFrom(slot: String) {
        // a card already in the air owns the launch: a second Thaw (a pad can still press one) waits for it
        if (thawFlight != null) return
        val ticket = beginUiLaunch()
        // the Thaw button marked itself as a launch to flood from: this is the card, not a play button
        com.droiddeck.launcher.ui.LaunchOrigin.take()
        com.droiddeck.launcher.ui.LaunchOrigin.flooding = null
        val tile = com.droiddeck.launcher.ui.FrozenHandoff.tiles[slot]
        val image = frozenSessions.firstOrNull { it.id == slot }?.let { frozenPictures["${it.id}@${it.savedAt}"] }
        if (tile == null || image == null || com.droiddeck.launcher.ui.Motion.scale == 0f) {
            com.droiddeck.launcher.ui.FrozenHandoff.handThaw(slot, image)
            thawSession(slot, ticket)
            return
        }
        com.droiddeck.launcher.ui.FrozenHandoff.inFlight = slot
        thawFlight = ThawFlight(slot, image, tile, ticket)
    }

    /**
     * A frozen session's picture for the list and the card it flies out of, kept decoded for every slot while
     * the launcher lives: read at 1024 px or less on its long edge, a quarter of what a full-size one holds.
     */
    private fun decodeFrozenPicture(path: String): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        android.graphics.BitmapFactory.decodeFile(path, options)?.asImageBitmap()
    }.getOrNull()

    private fun thawSession(
        slot: String? = frozenSessions.firstOrNull()?.id,
        ticket: com.droiddeck.launcher.session.LaunchTicket? = null,
    ): Boolean {
        if (ticket != null) {
            if (!launchCoordinator.isCurrent(ticket)) return false
        } else {
            beginUiLaunch()
        }
        return startSession(Intent(this, SessionActivity::class.java)
            .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_STEAM)
            .putExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, true)
            .putExtra(SessionService.EXTRA_SNAPSHOT_SLOT, slot), steamSession = true)
    }

    private fun discardFrozen(slot: String) {
        if (slot == com.droiddeck.launcher.session.SessionSnapshots.held) return
        val app = applicationContext
        frozenSessions = frozenSessions.filter { it.id != slot }
        Thread({
            com.droiddeck.launcher.session.SessionSnapshots.purge(app, slot)
            ui.post { if (!isDestroyed) refresh() }
        }, "snapshot-discard").start()
    }

    /** The name a frozen session goes by: the game that was in front, else the session itself. */
    private fun frozenName(saved: com.droiddeck.launcher.session.SessionSnapshots.Saved): String =
        steamGames.firstOrNull { it.gameIdString == saved.gameId || Integer.toUnsignedString(it.appId) == saved.gameId }?.name ?: "Steam"

    @androidx.annotation.StringRes
    private fun sessionRefusal(intent: Intent, running: Boolean): Int? = when {
        SessionState.installing != null && !running -> R.string.main_wait_desktop_install
        com.droiddeck.launcher.storage.StorageState.cleaning -> R.string.storage_cleanup_busy
        !running && com.droiddeck.launcher.stores.steam.SteamStore.blocksSession(intent) -> R.string.steam_store_session_wait
        else -> null
    }

    private fun startSession(intent: Intent, steamSession: Boolean = false, queueIfBlocked: Boolean = false): Boolean {
        if (busy || LinuxRuntimeInstaller.isBusy()) return false
        val screenLeft = SessionState.phase in SESSION_ENDED && SessionState.closeEndedScreen != null
        if (SessionState.closing || (!SessionState.running && (SessionState.phase == SessionPhase.STOPPING || screenLeft))) {
            awaitSessionEnd(intent, android.os.SystemClock.uptimeMillis() + SESSION_CLOSE_WAIT_MS)
            return true
        }
        if (saveBusy != null && SessionLaunchGate.shouldCheckBusyState(intent, SessionState.running)) {
            android.widget.Toast.makeText(this, R.string.main_wait_runtime, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        sessionRefusal(intent, SessionState.running)?.let {
            android.widget.Toast.makeText(this, it, android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        refreshPhantomStatus()
        if (steamSession && PhantomProcessLimit.blocksSteam(phantomProcessStatus)) {
            if (queueIfBlocked) queuedLaunch.queue(intent, System.currentTimeMillis())
            showPhantomGate = true
            return false
        }
        val warn = installed == null && !com.droiddeck.launcher.core.DeviceSupport.canDraw(this)
        if (warn && available != null) { showNonAdreno = available; return false }
        startActivity(intent)
        return true
    }

    private var notificationsDone: ((Boolean) -> Unit)? = null

    private fun ensureNotifications(done: (Boolean) -> Unit) {
        if (WirelessAdbPairingService.notificationsEnabled(this)) {
            done(true)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationsDone = done
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        openNotificationSettings()
        done(false)
    }

    private fun openNotificationSettings() {
        android.widget.Toast.makeText(this, R.string.gate_notifications_toast, android.widget.Toast.LENGTH_LONG).show()
        val appAllowed = getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() != false
        val intent = if (appAllowed && WirelessAdbPairingService.channelBlocked(this)) {
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, WirelessAdbPairingService.channelId())
        } else {
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        }
        startActivity(intent.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        val done = notificationsDone ?: return
        notificationsDone = null
        val granted = WirelessAdbPairingService.notificationsEnabled(this)
        if (!granted) openNotificationSettings()
        done(granted)
    }

    private val queuedLaunch = com.droiddeck.launcher.session.QueuedLaunch<Intent>(GATE_LAUNCH_MS)
    private val queuedLaunchRunner = com.droiddeck.launcher.session.QueuedLaunchRunner(
        queue = queuedLaunch,
        now = System::currentTimeMillis,
        blocked = { PhantomProcessLimit.blocksSteam(phantomProcessStatus) },
        busy = ::steamStartBusy,
        schedule = { delay, task -> if (delay <= 0L) ui.post(task) else ui.postDelayed(task, delay) },
        unschedule = ui::removeCallbacks,
        start = { launch -> startSession(launch, steamSession = true, queueIfBlocked = true) },
        retryMs = GATE_LAUNCH_RETRY_MS,
    )

    /** The conditions under which a Steam start waits instead of being refused: setup, a runtime or desktop install, save work, a storage cleanup, or a Steam store download. */
    private fun steamStartBusy(): Boolean = busy || LinuxRuntimeInstaller.isBusy() || saveBusy != null || com.droiddeck.launcher.session.Onboarding.settling() ||
        (SessionState.installing != null && !SessionState.running) || com.droiddeck.launcher.storage.StorageState.cleaning ||
        (!SessionState.running && com.droiddeck.launcher.stores.steam.SteamStore.downloading())

    private fun refreshPhantomStatus() {
        phantomProcessStatus = PhantomProcessLimit.read(this)
        if (queuedLaunch.launch != null && !PhantomProcessLimit.blocksSteam(phantomProcessStatus)) showPhantomGate = false
        queuedLaunchRunner.poke()
        adbPaired = WirelessAdbFix.hasSavedPairing(this)
        phantomWarning = if (PhantomProcessLimit.blocksSteam(phantomProcessStatus)) {
            getString(
                R.string.phantom_warning, PhantomProcessLimit.title(this, phantomProcessStatus),
                PhantomProcessLimit.instructions(this, phantomProcessStatus), PhantomProcessLimit.adbCommand(),
            )
        } else null
    }

    private fun openDeveloperOptions(displayId: Int?) {
        val highlight = if (PhantomProcessLimit.hasDeveloperToggle() &&
            WirelessAdbPairingService.stage.value == WirelessAdbPairingService.Stage.Idle) "disable_phantom_process_monitor" else "toggle_adb_wireless"
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (highlight != null) putExtra(":settings:fragment_args_key", highlight) }
        try {
            if (displayId == null) startActivity(intent)
            else startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
        } catch (error: Exception) {
            if (displayId != null) {
                runCatching { startActivity(intent) }
                android.widget.Toast.makeText(this, R.string.main_settings_main_screen, android.widget.Toast.LENGTH_LONG).show()
            } else {
                startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                android.widget.Toast.makeText(this, R.string.main_open_dev_options, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun runtimeChangesBlocked(): Boolean =
        busy || LinuxRuntimeInstaller.isBusy() || SessionState.running ||
            SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED) ||
            protons.protonBusyId != null || ProtonExtras.installInProgress || pkgStage != null || componentsQueueBusy ||
            components.compBusy != null || saveBusy != null || com.droiddeck.launcher.store.UserAppsState.working != null

    private fun removeDesktop() {
        if (runtimeChangesBlocked()) return
        val operation = LinuxRuntimeInstaller.beginMaintenance(this, getString(R.string.desktop_removing)) ?: return
        com.droiddeck.launcher.runtime.RuntimeInstallService.keepRemovalAlive(this)
        followRuntimeOperation { listener ->
            operation.run(listener) { progress -> DesktopCatalog.removeDesktop(this, progress) }
        }
    }

    private fun resetSettings(gameProfiles: Boolean) {
        if (SessionState.running) return
        val scopes = steamGames.map { it.profileKey }
        Thread({
            val ok = com.droiddeck.launcher.session.SettingsReset.resetAll(this, gameProfiles, scopes)
            ui.post {
                com.droiddeck.launcher.ui.DrawerPages.load(applicationContext)
                if (isDestroyed) return@post
                com.droiddeck.launcher.core.AppLanguage.setChosen(this, com.droiddeck.launcher.core.AppLanguage.SYSTEM)
                if (!ok) android.widget.Toast.makeText(this, R.string.setup_reset_settings_partial, android.widget.Toast.LENGTH_LONG).show()
                com.droiddeck.launcher.ui.Motion.refresh(this)
                com.droiddeck.launcher.ui.DeveloperTools.load(this)
                com.droiddeck.launcher.ui.NavTabs.load(this)
                if (!switchLauncherIcon(LauncherIcon.DARK)) restartLauncher()
            }
        }, "reset-settings").start()
    }

    private fun removeRuntime() {
        if (runtimeChangesBlocked()) return
        val removal = LinuxRuntimeInstaller.beginUninstall(this) ?: return
        com.droiddeck.launcher.runtime.RuntimeAutoUpdate.seed(this)
        ready = false
        com.droiddeck.launcher.runtime.RuntimeInstallService.keepRemovalAlive(this)
        followRuntimeOperation { removal.run(it) }
    }

    private fun install(release: LinuxRuntimeInstaller.Release) {
        com.droiddeck.launcher.runtime.RuntimeInstallService.start(this, release)
        followRuntimeOperation(onboarding = true) { listener -> LinuxRuntimeInstaller.install(this, release, listener) }
    }

    private fun followRuntimeOperation(onboarding: Boolean = false, run: (LinuxRuntimeInstaller.ProgressListener) -> Boolean?) {
        busy = true
        failed = false
        stage = getString(if (LinuxRuntimeInstaller.isMaintaining()) R.string.desktop_removing else if (LinuxRuntimeInstaller.isRemoving()) R.string.main_removing_runtime else R.string.store_starting)
        percent = -1
        Thread({
            val ok = run(LinuxRuntimeInstaller.ProgressListener { s, p ->
                if (onboarding) com.droiddeck.launcher.session.Onboarding.report(com.droiddeck.launcher.session.Onboarding.Step.RUNTIME, s, p)
                ui.post { stage = s; percent = p }
            })
            if (onboarding) {
                if (ok == false) com.droiddeck.launcher.session.Onboarding.fail(com.droiddeck.launcher.session.Onboarding.Step.RUNTIME, LinuxRuntimeInstaller.removalError() ?: "")
                else com.droiddeck.launcher.session.Onboarding.finish(com.droiddeck.launcher.session.Onboarding.Step.RUNTIME)
            }
            com.droiddeck.launcher.session.Onboarding.recheck(this)
            ui.post {
                busy = false
                if (ok != null) failed = !ok
                if (ok == false) LinuxRuntimeInstaller.removalError()?.let {
                    android.widget.Toast.makeText(this, it, android.widget.Toast.LENGTH_LONG).show()
                }
                refresh()
                com.droiddeck.launcher.agent.AgentHost.refresh(this)
                if (ok == true && LinuxRuntime.isInstalled(this)) { protons.checkUpdates(); protons.ensureSteamClient() }
                if (autoSteamPending) { autoSteamPending = false; autoStartSteam() }
            }
        }, "runtime-operation").start()
    }

    private fun autoUpdateRuntime(again: Boolean = false) {
        val release = available?.takeIf { catalogFresh } ?: return
        val allowed = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) || again && com.droiddeck.launcher.runtime.RuntimeInstallService.inForeground()
        if (!allowed || runtimeChangesBlocked() || removalPending) return
        if (com.droiddeck.launcher.session.SessionSnapshots.any(this)) return
        if (installed != null) com.droiddeck.launcher.runtime.RuntimeAutoUpdate.seed(this)
        if (release.version == installed) return
        if (installed == null && (OfflineMode.enabled(this) || !com.droiddeck.launcher.core.DeviceSupport.canDraw(this) ||
                !com.droiddeck.launcher.frontend.AutoComponents.online(this) || com.droiddeck.launcher.frontend.AutoComponents.firstRunHeldBack(this))) return
        if (com.droiddeck.launcher.runtime.RuntimeAutoUpdate.claim(this, installed, release.version, downloadGapMs = if (again) 0L else com.droiddeck.launcher.runtime.RuntimeAutoUpdate.DOWNLOAD_RETRY_MS)) {
            Log.i(TAG, "runtime: installing ${release.version} over ${installed ?: "nothing"} by itself")
            if (installed == null) protons.prefetchOwn()
            install(release)
        }
    }

    private fun checkCatalog() {
        val release = LinuxRuntimeInstaller.fetchRelease()
        Log.i(TAG, "catalog: " + (release?.version ?: "unreachable"))
        ui.post {
            if (isDestroyed) return@post
            if (release == null) {
                if (!catalogFresh && !LinuxRuntime.isInstalled(this) && !OfflineMode.enabled(this) && com.droiddeck.launcher.core.DeviceSupport.canDraw(this) &&
                    com.droiddeck.launcher.runtime.RuntimeAutoUpdate.installsItself(this))
                    com.droiddeck.launcher.session.Onboarding.cannotStart(com.droiddeck.launcher.session.Onboarding.Step.RUNTIME)
                return@post
            }
            available = release
            catalogFresh = true
            autoUpdateRuntime(again = true)
        }
    }

    companion object {
        private const val SYSTEM_BARS_REHIDE_MS = 3000L

        /** Frozen sessions whose picture is kept decoded (about 2 MiB each); older ones show the snowflake. */
        private const val MAX_FROZEN_PICTURES = 8

        private val PROCESS = java.util.UUID.randomUUID().toString()
        private const val STATE_PROCESS = "process"
        private const val REQUEST_NOTIFICATIONS = 7103
        private const val EXTRA_RESTARTED = "com.droiddeck.launcher.extra.RESTARTED"
        internal const val EXTRA_HANDOFF = "com.droiddeck.launcher.extra.HANDOFF"
        private const val STATE_HOME_CHOICE_OPEN = "home_choice_open"
        private const val STATE_PENDING_GATE_LAUNCH = "pending_gate_launch"
        private const val STATE_PENDING_GATE_LAUNCH_AT = "pending_gate_launch_at"
        private const val GATE_LAUNCH_MS = 15 * 60_000L
        private const val GATE_LAUNCH_RETRY_MS = 2_000L
        private const val KEY_PENDING_SESSION_LOG_EXPORT = "pending_session_log_export"
        private const val STATE_GAME_SPACE_OFFERED = "game_space_offered"
        private const val TAG = "MainActivity"
        private const val MEDIA_SETTLE_MS = 1500L
        private const val COMPONENT_RESTORE_MS = 60_000L
        private const val LINK_PANEL_MS = 1500L
        private const val SESSION_SWITCH_WAIT_MS = 30_000L
        private const val SESSION_CLOSE_WAIT_MS = 120_000L
        private const val SESSION_SWITCH_POLL_MS = 250L
        private const val KEY_SAVE_PICKER_OWNER = "save_picker_owner"
        private const val KEY_PENDING_SWITCH = "pending_switch"
        private const val KEY_COMPAT_LAUNCH = "compat_launch"
        private const val KEY_COMPAT_MENU_INSTALL = "compat_menu_install"
        private const val KEY_COMPAT_PROBLEM = "compat_problem"
        private const val KEY_SWITCHING_TO = "switching_to"
        private const val KEY_SWITCH_DEADLINE = "switch_deadline"
        private const val KEY_UNLOCK_MODE = "desktop_unlock_mode"
        private const val KEY_UNLOCK_UI = "desktop_unlock_ui"
        private const val KEY_UNLOCK_SOURCE = "desktop_unlock_source"
        private const val KEY_UNLOCK_URL = "desktop_unlock_url"
        private val SESSION_ENDED = setOf(SessionPhase.IDLE, SessionPhase.FAILED)
        private val ZIP_EXT = listOf("zip")
        private val EXPERIMENTAL_PROTON_EXT = listOf("zip", "7z", "tar", "gz", "xz", "zst", "bz2", "tgz", "txz", "tbz2", "tzst")
        private val WCP_EXT = listOf("wcp")
    }
}

// The install session outlives the activity when Android recreates it mid-install.
private object ShortcutsInstall {
    @Volatile var session = -1
    @Volatile var running = false
}
