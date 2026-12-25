package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class SteamStoreDiscardTest {
    private val context = RuntimeEnvironment.getApplication()
    private val guest = "/root/.local/share/Steam"
    private val common get() = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/common")

    @Before
    fun clean() {
        File(LinuxRuntime.rootDir(context), "root/.local/share").deleteRecursively()
        File(context.filesDir, SteamStore.JOURNAL).deleteRecursively()
        common.mkdirs()
    }

    private fun game(name: String) = File(common, name).apply { mkdirs(); File(this, "game.exe").writeText("x") }

    @Test
    fun aCancelledDownloadRemovesTheFolderItMade() {
        val folder = File(common, "Game")
        assertTrue(SteamStore.claimFolder(context, 7, guest, folder))
        game("Game")
        SteamStore.discardPartial(context, 7, guest, "Game", true)
        assertFalse(folder.exists())
    }

    @Test
    fun aFolderThatWasThereBeforeTheDownloadStays() {
        val folder = game("Game")
        val created = SteamStore.claimFolder(context, 7, guest, folder)
        assertFalse(created)
        SteamStore.discardPartial(context, 7, guest, "Game", created)
        assertTrue(File(folder, "game.exe").isFile)
    }

    @Test
    fun aPlanThatNamesAnotherFolderDoesNotPutThatFolderAtRisk() {
        assertTrue(SteamStore.claimFolder(context, 7, guest, File(common, "Old name")))
        val made = game("Old name")
        val present = game("New name")
        val created = SteamStore.claimFolder(context, 7, guest, present)
        SteamStore.discardPartial(context, 7, guest, "New name", created)
        assertTrue(File(present, "game.exe").isFile)
        assertFalse(made.exists())
    }
}
