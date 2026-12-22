package com.droiddeck.launcher.stores

import android.app.Application
import com.droiddeck.launcher.storage.StorageState
import com.droiddeck.launcher.storage.StoreGameUsage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class StoresStateUninstallTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val defaultStarter = StoresState.workerStarter

    private fun sampleGame(id: String = "42") = InstalledStoreGame(
        StoreGameSidecar(store = Store.GOG, id = id, title = "Sample", exe = "game.exe"),
        File(app.filesDir, "games/$id"),
    )

    @Before fun setUp() {
        StoresState.uninstalling.clear()
        StoresState.resetRefreshForTest()
        StoresState.workerStarter = defaultStarter
        StorageState.resetForTest()
    }

    @After fun tearDown() {
        StoresState.uninstalling.clear()
        StoresState.resetRefreshForTest()
        StoresState.workerStarter = defaultStarter
        StorageState.resetForTest()
    }

    @Test fun uninstallRollsBackUninstallingEntryWhenWorkerStartFails() {
        val game = sampleGame()
        StoresState.workerStarter = { _, _ -> throw RuntimeException("thread start failed") }

        var thrown: Throwable? = null
        try {
            StoresState.uninstall(app, game)
        } catch (t: Throwable) {
            thrown = t
        }

        assertEquals("thread start failed", thrown?.message)
        assertFalse(game.key in StoresState.uninstalling)
        assertTrue(StoresState.uninstalling.isEmpty())
    }

    @Test fun uninstallKeepsUninstallingEntryWhenWorkerStarts() {
        val game = sampleGame("99")
        StoresState.workerStarter = { _, _ -> }

        StoresState.uninstall(app, game)

        assertTrue(game.key in StoresState.uninstalling)
    }

    @Test fun storageBatchUninstallClearsStoreBatchAndUninstallingOnStartupFailure() {
        val game = sampleGame("77")
        StoresState.workerStarter = { name, _ ->
            if (name == "stores-uninstall") throw RuntimeException("cannot spawn worker")
        }
        StorageState.scanner = { throw IllegalStateException("skip scan") }

        StorageState.uninstallStoreGames(app, listOf(StoreGameUsage(game, 1024L, internal = true)))

        assertFalse(StorageState.storeBatch)
        assertFalse(StorageState.busy)
        assertTrue(StoresState.uninstalling.isEmpty())
        assertEquals("cannot spawn worker", StorageState.lastError)
    }
}
