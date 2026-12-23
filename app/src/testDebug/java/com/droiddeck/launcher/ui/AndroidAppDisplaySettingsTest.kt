package com.droiddeck.launcher.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.AppUiPrefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h960dp-port-xhdpi", application = Application::class)
class AndroidAppDisplaySettingsTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun clear() { context.getSharedPreferences("app-ui", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun launcherSettingsOfferTheScreenChoiceWithoutAConnectedDisplayOrRuntime() {
        SetupTabs.openSection = SettingsSection.LAUNCHER
        compose.setContent {
            PreviewHost {
                SetupPanel(sampleState(ready = false), sampleActions, {}, {}, {})
            }
        }
        compose.onNodeWithTag("setting-android-app-display").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.main_secondary)).performClick()
        assertEquals(AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY, AppUiPrefs.androidAppDisplay(context))
    }
}
