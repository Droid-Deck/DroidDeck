package com.droiddeck.launcher.files

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Which place a path is, and where the focus lands after moving between places. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExplorerPlacesTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var top: File
    private lateinit var state: ExplorerState

    @Before fun start() {
        top = temp.newFolder("top")
        File(top, "Alpha").mkdir()
        File(top, "Mods/Skins/Blue").mkdirs()
        File(top, "Mods/Audio").mkdirs()
        File(top, "Mods-old").mkdir()
        state = ExplorerState(RuntimeEnvironment.getApplication(), scope, top)
        settle()
    }

    @After fun stop() = scope.cancel()

    private fun settle() {
        val end = System.nanoTime() + 10_000_000_000
        while (state.tab.loading && System.nanoTime() < end) Thread.sleep(5)
        assertTrue("the folder never loaded", !state.tab.loading)
    }

    private fun go(path: String) {
        state.go(Place.Folder(if (path.isEmpty()) top else File(top, path)))
        settle()
    }

    private val focused get() = state.tab.focusKey?.let { File(it).name }

    @Test fun `opening a folder puts the focus on its first entry`() {
        go("Mods")
        assertEquals("Audio", focused)
    }

    @Test fun `going up puts the focus on the folder just left`() {
        go("Mods/Skins")
        go("Mods")
        assertEquals("Skins", focused)
    }

    @Test fun `going up several levels puts the focus on the way back down`() {
        go("Mods/Skins/Blue")
        go("")
        assertEquals("Mods", focused)
    }

    @Test fun `an empty folder has nothing to focus`() {
        go("Alpha")
        assertEquals(null, focused)
    }

    @Test fun `every name for internal storage is one place`() {
        fun name(path: String) = oneName(File(path)).path.replace(File.separatorChar, '/')
        val download = ExplorerState.INTERNAL + "/Download"
        if (File.separatorChar == '/') {
            assertEquals(download, name("/sdcard/Download"))
            assertEquals(download, name("/storage/self/primary/Download"))
            assertEquals(ExplorerState.INTERNAL, name("/sdcard"))
        }
        assertEquals(download, name(download))
        assertEquals("/sdcard2/Download", name("/sdcard2/Download"))
    }

    @Test fun `a file that opens slowly does not come up in a new tab`() {
        for (behind in listOf(false, true)) {
            val gate = java.util.concurrent.CountDownLatch(1)
            val read = java.util.concurrent.CountDownLatch(1)
            var shown = false
            state.inspect({ gate.await(); read.countDown() }) { shown = true }
            state.newTab(inBackground = behind)
            gate.countDown()
            assertTrue(read.await(10, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(300)
            assertEquals(behind, shown)
        }
    }
}
