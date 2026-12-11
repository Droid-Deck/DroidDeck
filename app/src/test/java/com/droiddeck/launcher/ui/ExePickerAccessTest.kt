package com.droiddeck.launcher.ui

import android.Manifest
import android.app.AppOpsManager
import android.os.Environment
import android.os.Process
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

    private fun allFilesAccess(granted: Boolean) {
        ShadowEnvironment.addExternalDir(Environment.getExternalStorageDirectory().path)
        val mode = if (granted) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_ERRORED
        shadowOf(ctx.getSystemService(AppOpsManager::class.java)).setMode("android:manage_external_storage", Process.myUid(), ctx.packageName, mode)
    }

    private fun showPicker(start: File, kind: PickKind = PickKind.EXE) {
        compose.setContent { ExePickerDialog("Add", kind = kind, start = start, onPick = {}, onDismiss = {}) }
        compose.waitForIdle()
    }

    @Test fun theImagePickerNeedsNoAllFilesAccessOnceImagesAreReadable() {
        allFilesAccess(false)
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        showPicker(gameFolder(), PickKind.IMAGE)
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).assertDoesNotExist()
        compose.onNodeWithText(allowRow).assertDoesNotExist()
    }

    @Test fun theImagePickerStillAsksWhenImagesAreNotReadable() {
        allFilesAccess(false)
        shadowOf(ctx).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        showPicker(gameFolder(), PickKind.IMAGE)
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).assertExists()
    }

    @Test fun withoutAllFilesAccessThePickerAsksOnceAndOpensTheSetting() {
        allFilesAccess(false)
        showPicker(gameFolder())
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).performClick()
        compose.waitForIdle()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(ctx).nextStartedActivity?.action)
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).assertDoesNotExist()
    }

    @Test fun afterCancellingThePromptTheAccessRowStillOpensTheSetting() {
        allFilesAccess(false)
        showPicker(gameFolder())
        compose.onNodeWithText(ctx.getString(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).assertDoesNotExist()
        compose.onNodeWithText(allowRow).performClick()
        compose.waitForIdle()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(ctx).nextStartedActivity?.action)
    }

    @Test fun appOwnFoldersNeedNoAccessPrompt() {
        allFilesAccess(false)
        val own = File(Environment.getExternalStorageDirectory(), "Android/data/${ctx.packageName}/Game").apply {
            mkdirs()
            File(this, "game.exe").writeText("x")
        }
        showPicker(own)
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).assertDoesNotExist()
        compose.onNodeWithText(allowRow).assertDoesNotExist()
    }

    @Test fun withAllFilesAccessThePickerListsTheExeWithoutTheAccessRow() {
        allFilesAccess(true)
        showPicker(gameFolder())
        compose.onNodeWithText("game.exe").assertExists()
        compose.onNodeWithText(allowRow).assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).assertDoesNotExist()
    }
}
