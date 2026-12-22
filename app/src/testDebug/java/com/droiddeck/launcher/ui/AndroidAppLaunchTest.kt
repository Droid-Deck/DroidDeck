package com.droiddeck.launcher.ui

import android.app.Application
import android.content.Context
import android.view.Display
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.HomeApp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = Application::class)
class AndroidAppLaunchTest(private val surface: String) {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private val app = HomeApp.LaunchableApp("Test Android app", "com.example.app", "MainActivity", null)
    private var displays by mutableStateOf(listOf(SecondScreenDisplay(7, "External screen"), SecondScreenDisplay(9, "Selected screen")))
    private val launches = mutableListOf<Pair<HomeApp.LaunchableApp, Int?>>()
    private val expectedSecondary get() = if (surface == "launcher") 7 else 9

    @Before fun clear() {
        listOf("app-ui", "session").forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        SessionPrefs.setDrawerSections(context, mapOf("session-apps" to true))
    }

    @Test fun defaultAsksAndUsesTheExistingSecondarySelection() {
        show()
        clickApp()
        assertTrue(launches.isEmpty())
        compose.onNodeWithText(context.getString(R.string.main_secondary)).performClick()
        assertEquals(listOf(app to expectedSecondary), launches)
    }

    @Test fun primaryBypassesTheDialog() {
        AppUiPrefs.setAndroidAppDisplay(context, AppUiPrefs.ANDROID_APP_DISPLAY_PRIMARY)
        show()
        clickApp()
        assertEquals(listOf(app to Display.DEFAULT_DISPLAY), launches)
        compose.onNodeWithText(context.getString(R.string.main_secondary)).assertDoesNotExist()
    }

    @Test fun secondaryBypassesTheDialogAndHandlesDisconnectAndReconnect() {
        AppUiPrefs.setAndroidAppDisplay(context, AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY)
        show()
        clickApp()
        assertEquals(listOf(app to expectedSecondary), launches)
        compose.runOnIdle { displays = emptyList() }
        clickApp()
        assertEquals(app to Display.DEFAULT_DISPLAY, launches.last())
        assertEquals(AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY, AppUiPrefs.androidAppDisplay(context))
        compose.runOnIdle { displays = listOf(SecondScreenDisplay(11, "Reconnected screen")) }
        clickApp()
        assertEquals(app to 11, launches.last())
        assertEquals(3, launches.size)
    }

    @Test fun askWithNoSecondaryKeepsTheImplicitLaunch() {
        displays = emptyList()
        show()
        clickApp()
        assertEquals(listOf(app to null), launches)
    }

    private fun clickApp() {
        val node = compose.onNodeWithText(app.label)
        if (surface == "session") node.performScrollTo()
        node.performClick()
    }

    private fun show() {
        compose.setContent {
            PreviewHost {
                if (surface == "session") SessionDrawer(
                    true, SessionDrawerPage.SESSION, controllerActive = false, onPageChange = {}, a = drawerActions(),
                ) else FrontEndScreen(
                    FrontEndState(
                        installed = null, ready = false, available = null, busy = false, stage = "", percent = -1,
                        desktopInstalled = false, offlineAccount = null, frameGenLabel = "", romsDir = null,
                        logsEnabled = false, steamGames = emptyList(), emulators = emptyList(), running = null,
                        navigate = "android-apps", isHomeApp = true, homeScreenEnabled = true, androidApps = listOf(app),
                        secondScreenDisplays = if (surface == "launcher") displays else emptyList(),
                        ownScreen = if (surface == "launcher-secondary") displays.lastOrNull() else null,
                    ),
                    FrontEndActions(
                        onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
                        onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
                        onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
                        onProtons = {}, onComponents = {}, onPerformance = {}, onRoms = {}, onFiles = {}, onLogs = {},
                        onSetPhantomProcessLimit = { _, _ -> }, onAndroidApp = { app, id -> launches += app to id },
                    ),
                )
            }
        }
    }

    private fun drawerActions() = DrawerActions(
        steam = true, desktop = false, isHomeApp = true, androidApps = listOf(app),
        hudOn = true, onHud = {}, frameGen = FrameGen.Mode.OFF, onFrameGenPick = {}, lossless = Lossless.State.NONE,
        oscMode = SessionPrefs.OSC_AUTO, onOsc = {}, suspendPolicy = SessionPrefs.SUSPEND_MANUAL, onSuspendPolicy = {},
        backActionsInverted = false, onBackActionsInverted = {}, touchMode = SessionPrefs.TOUCH_AUTO, touchAuto = "direct", onTouch = {},
        fexPreset = "", onFexPreset = {}, secondScreenMode = SecondScreenMode.NONE, onSecondScreenMode = {},
        secondScreenDisplays = displays, selectedSecondScreenDisplay = 9, onSecondScreenDisplay = {},
        onKeyboard = {}, onHardwareKeyboard = {}, onSteamMenu = {}, onQam = {},
        onLaunchAndroidApp = { app, id -> launches += app to id }, onBackground = {}, onShareLogs = {}, onStop = {}, onClose = {},
    )

    companion object {
        @JvmStatic @Parameters(name = "{0}")
        fun surfaces() = listOf(arrayOf("launcher"), arrayOf("launcher-secondary"), arrayOf("session"))
    }
}
