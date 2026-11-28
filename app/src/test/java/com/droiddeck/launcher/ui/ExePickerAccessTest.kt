package com.droiddeck.launcher.ui

import android.os.Environment
import android.provider.Settings
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h752dp-land", application = android.app.Application::class)
class ExePickerAccessTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val allowRow get() = ctx.getString(R.string.fm_drive_access_title, ctx.getString(R.string.games_internal))

    private fun gameFolder(): File =
        File(Environment.getExternalStorageDirectory(), "Rom/Game").apply {
            mkdirs()
            File(this, "game.exe").writeText("x")
        }

    private fun showPicker(start: File) {
        compose.setContent { ExePickerDialog("Add", start = start, onPick = {}, onDismiss = {}) }
        compose.waitForIdle()
    }

    @Test fun withoutAllFilesAccessThePickerOffersToOpenTheSetting() {
        ShadowEnvironment.setIsExternalStorageManager(false)
        showPicker(gameFolder())
        compose.onNodeWithText(allowRow).performClick()
        compose.waitForIdle()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(ctx).nextStartedActivity?.action)
    }

    @Test fun withAllFilesAccessThePickerListsTheExeWithoutTheAccessRow() {
        ShadowEnvironment.setIsExternalStorageManager(true)
        showPicker(gameFolder())
        compose.onNodeWithText("game.exe").assertExists()
        compose.onNodeWithText(allowRow).assertDoesNotExist()
    }
}
