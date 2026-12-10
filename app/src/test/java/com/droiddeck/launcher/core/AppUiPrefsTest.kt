package com.droiddeck.launcher.core

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppUiPrefsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("app-ui", Context.MODE_PRIVATE)

    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun androidAppDisplayDefaultsToAskAndPersistsEveryChoice() {
        assertEquals(AppUiPrefs.ANDROID_APP_DISPLAY_ASK, AppUiPrefs.androidAppDisplay(context))
        for ((value, _) in AppUiPrefs.androidAppDisplayOptions) {
            AppUiPrefs.setAndroidAppDisplay(context, value)
            assertEquals(value, prefs.getString("android-app-display", null))
            assertEquals(value, AppUiPrefs.androidAppDisplay(context.createConfigurationContext(context.resources.configuration)))
        }
    }

    @Test fun unknownStoredDisplayDefaultsToAskAndInvalidWritesPreserveTheChoice() {
        prefs.edit().putString("android-app-display", "removed-display").commit()
        assertEquals(AppUiPrefs.ANDROID_APP_DISPLAY_ASK, AppUiPrefs.androidAppDisplay(context))
        AppUiPrefs.setAndroidAppDisplay(context, AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY)
        assertThrows(IllegalArgumentException::class.java) { AppUiPrefs.setAndroidAppDisplay(context, "removed-display") }
        assertEquals(AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY, AppUiPrefs.androidAppDisplay(context))
    }
}
