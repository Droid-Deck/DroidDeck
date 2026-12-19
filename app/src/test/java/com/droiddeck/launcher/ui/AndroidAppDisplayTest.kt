package com.droiddeck.launcher.ui

import android.app.Application
import android.content.Context
import android.view.Display
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.input.SecondScreenDisplay
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AndroidAppDisplayTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private val secondary = SecondScreenDisplay(7, "External screen")

    @Before fun clear() { context.getSharedPreferences("app-ui", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun askKeepsTheDialogWithTwoScreensAndImplicitLaunchWithOneScreen() {
        assertRoute(null, secondary, asks = true)
        assertRoute(null, null)
    }

    @Test fun primaryAlwaysLaunchesOnThePrimaryScreenWithoutAsking() {
        AppUiPrefs.setAndroidAppDisplay(context, AppUiPrefs.ANDROID_APP_DISPLAY_PRIMARY)
        assertRoute(Display.DEFAULT_DISPLAY, secondary)
        assertRoute(Display.DEFAULT_DISPLAY, null)
    }

    @Test fun secondaryUsesTheSuppliedSelectionAndFallsBackWhenDisconnected() {
        AppUiPrefs.setAndroidAppDisplay(context, AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY)
        assertRoute(7, secondary)
        assertRoute(Display.DEFAULT_DISPLAY, null)
        assertEquals(AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY, AppUiPrefs.androidAppDisplay(context))
        assertRoute(9, SecondScreenDisplay(9, "Reconnected screen"))
    }

    @Test fun secondaryScreenSearchFindsTheLauncherSetting() {
        val entry = SettingsIndex.search(context, "android secondary screen", frost = false)
            .single { it.title == R.string.setup_android_app_display }
        assertEquals(SettingsSection.LAUNCHER, entry.section)
    }

    @Test fun settingChangesApplyToTheNextLaunchAndTheRowRestoresTheSavedChoice() {
        AppUiPrefs.setAndroidAppDisplay(context, AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY)
        compose.setContent { DroidDeckTheme { AndroidAppDisplayRow(rememberMenuHost()) } }
        compose.onNodeWithTag("setting-android-app-display").assertExists()
        for ((value, label) in AppUiPrefs.androidAppDisplayOptions) {
            compose.onNodeWithTag("setting-android-app-display").performClick()
            compose.onNode(hasText(context.getString(label)) and isSelectable()).performClick()
            assertEquals(value, AppUiPrefs.androidAppDisplay(context))
            when (value) {
                AppUiPrefs.ANDROID_APP_DISPLAY_ASK -> assertRoute(null, secondary, asks = true)
                AppUiPrefs.ANDROID_APP_DISPLAY_PRIMARY -> assertRoute(Display.DEFAULT_DISPLAY, secondary)
                else -> assertRoute(secondary.id, secondary)
            }
        }
        compose.onNodeWithText(context.getString(R.string.main_secondary)).assertExists()
    }

    private fun assertRoute(expected: Int?, display: SecondScreenDisplay?, asks: Boolean = false) {
        val launches = mutableListOf<Int?>()
        var prompts = 0
        launchAndroidAppOnDisplay(context, display, onLaunch = { launches += it }, onAsk = { prompts++ })
        assertEquals(if (asks) 1 else 0, prompts)
        assertEquals(if (asks) emptyList<Int?>() else listOf(expected), launches)
    }
}
