package com.droiddeck.launcher.gameport.app

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): app/app/gameport/MainActivity.kt

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.droiddeck.launcher.gameport.core.designsystem.GamePortTheme
import com.droiddeck.launcher.gameport.core.settings.AppLocale
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import com.droiddeck.launcher.gameport.core.settings.UserSettings
import javax.inject.Inject

class MainActivity : ComponentActivity() {
    @Inject lateinit var settings: UserSettings

    @Inject lateinit var appUpdater: com.droiddeck.launcher.gameport.core.install.AppUpdater

    @Inject lateinit var logRetention: com.droiddeck.launcher.gameport.core.sync.LogRetention

    @Inject lateinit var device: com.droiddeck.launcher.gameport.core.device.DeviceProfile

    @Inject lateinit var achievements: com.droiddeck.launcher.gameport.core.sync.AchievementNotifier

    @Inject lateinit var alertStore: com.droiddeck.launcher.gameport.core.settings.AndroidAlertStore

    @Inject lateinit var installer: com.droiddeck.launcher.gameport.core.install.GameInstallRepository

    /** The game whose Workshop page was asked for from outside (a game's "browse" button), until the screen has opened it. */
    private val workshopRequest = androidx.compose.runtime.mutableStateOf<Int?>(null)

    /** The mock-up of a game's page, asked for with `--ez mockup true` and only by a debug build. */
    private val mockupRequest = androidx.compose.runtime.mutableStateOf(false)

    private fun wantsMockup(intent: android.content.Intent?) =
        intent?.getBooleanExtra("mockup", false) == true && applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0

    private val notificationPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    /**
     * Android 13 and later show no notification until it is allowed, and GamePort's (a new Android version of a game, an achievement) would stay silent. The system's own window is shown
     * once per start, only when alerts are on and the device has not answered yet; the system stops showing it after two refusals.
     */
    private fun askForNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        lifecycleScope.launch {
            alertStore.display.first { it != com.droiddeck.launcher.gameport.core.model.AlertDisplay.OFF }
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                runCatching { notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLocale.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acknowledgeAchievement(intent)
        // A turn of the screen starts the activity again with the same intent: the page is not opened a second time.
        if (savedInstanceState == null) workshopRequest.value = workshopAppId(intent)
        // (Read every time: a phone turns the screen at start-up, which starts the activity again, and the page asked for must survive it.)
        mockupRequest.value = wantsMockup(intent)
        // Looks for a newer GamePort when the last look is old enough (and the player has not turned it off).
        appUpdater.checkIfDue()
        // Logs kept for problem reports: a week at most, and not for a game that was uninstalled.
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { logRetention.run() }
        // The manifest starts every device in landscape, which is what a headset's panel needs (it cuts a portrait one off);
        // a phone or a tablet is then let turn as it is held.
        if (!device.isHeadset) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        askForNotifications()
        enableEdgeToEdge()
        setContent {
            val display by settings.display.collectAsState()
            GamePortTheme(accent = Color(display.accent), gradientStart = Color(display.gradientStart), gradientEnd = Color(display.gradientEnd)) {
                GamePortApp(
                    openWorkshop = workshopRequest.value, onWorkshopOpened = { workshopRequest.value = null },
                    openMockup = mockupRequest.value, onMockupOpened = { mockupRequest.value = false },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The player is here to see Android's window: the copies that renamed installs left behind are removed now, not while nobody wears the headset.
        installer.removeLeftoverCopies()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        acknowledgeAchievement(intent)
        workshopAppId(intent)?.let { workshopRequest.value = it }
        if (wantsMockup(intent)) mockupRequest.value = true
    }

    /** GamePort was opened from the notification of an achievement: it is not brought back any more. */
    private fun acknowledgeAchievement(intent: android.content.Intent?) {
        intent?.getStringExtra(com.droiddeck.launcher.gameport.core.sync.AchievementNotifier.EXTRA_OPENED)?.let(achievements::opened)
    }
}
