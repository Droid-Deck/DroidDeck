package com.droiddeck.launcher.files

import android.Manifest
import android.app.AppOpsManager
import android.os.Environment
import android.os.Process
import android.provider.Settings
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.PickKind
import com.droiddeck.launcher.ui.createRobolectricComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File

/** Choosing a program or picture, and what the explorer says while Android hides files from it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h752dp-land", application = android.app.Application::class)
class ExplorerPickTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()

    private fun gameFolder(path: String = "Rom/Game"): File = File(Environment.getExternalStorageDirectory(), path).apply {
        mkdirs()
        listOf("game.exe", "Other.EXE", "notes.txt", "cover.jpg").forEach { File(this, it).writeText("x") }
    }

    private fun allFilesAccess(granted: Boolean) {
        ShadowEnvironment.addExternalDir(Environment.getExternalStorageDirectory().path)
        val mode = if (granted) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_ERRORED
        shadowOf(ctx.getSystemService(AppOpsManager::class.java)).setMode("android:manage_external_storage", Process.myUid(), ctx.packageName, mode)
    }

    private fun show(start: File, kind: PickKind = PickKind.EXE, all: String? = null, onAll: (File, Boolean) -> Unit = { _, _ -> }, onPick: (File) -> Unit = {}) {
        compose.setContent { FileManagerScreen(pickMode = true, pickExtensions = kind.extensions.toList(), initialDir = start, pickerTitle = "Add", pickAll = all, onPickAll = onAll, onPick = onPick) }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(if (kind == PickKind.EXE) "game.exe" else "cover.jpg")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `only the asked for kind is offered, whatever its case, and one press chooses it`() {
        allFilesAccess(true)
        var picked: File? = null
        val folder = gameFolder()
        show(folder) { picked = it }
        compose.onNodeWithText("Other.EXE").assertExists()
        compose.onNodeWithText("notes.txt").assertDoesNotExist()
        compose.onNodeWithText("cover.jpg").assertDoesNotExist()
        compose.onNodeWithText("game.exe").performClick()
        compose.waitForIdle()
        assertEquals(File(folder, "game.exe"), picked)
    }

    @Test fun `the whole folder can be added at once`() {
        allFilesAccess(true)
        var added: File? = null
        val folder = gameFolder()
        show(folder, all = "Add all", onAll = { dir, _ -> added = dir })
        compose.onNodeWithText("Add all").performClick()
        compose.waitForIdle()
        assertEquals(folder, added)
    }

    @Test fun `files Android hides are pointed out, and the button opens the setting`() {
        assumeTrue("storage paths are recognised by their slashes", File.separatorChar == '/')
        allFilesAccess(false)
        show(gameFolder())
        compose.onNodeWithTag("files-access").assertExists()
        compose.onNodeWithText(ctx.getString(R.string.upd_open_settings)).performClick()
        compose.waitForIdle()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(ctx).nextStartedActivity?.action)
    }

    @Test fun `pictures only need the pictures permission`() {
        allFilesAccess(false)
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        show(gameFolder(), PickKind.IMAGE)
        assertEquals(0, compose.onAllNodesWithTag("files-access").fetchSemanticsNodes().size)
    }

    @Test fun `this app's own folder asks for nothing`() {
        allFilesAccess(false)
        show(gameFolder("Android/data/${ctx.packageName}/Game"))
        compose.onNode(hasTestTag("files-access")).assertDoesNotExist()
    }
}
