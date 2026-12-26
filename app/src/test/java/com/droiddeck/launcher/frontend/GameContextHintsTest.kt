package com.droiddeck.launcher.frontend

import android.app.ActivityManager
import android.content.Context
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputProfile
import com.droiddeck.launcher.session.GameProfileManager
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.session.PageCacheTrim
import com.droiddeck.launcher.session.SessionHealthRecorder
import com.droiddeck.launcher.session.SteamGameProcess
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GameContextHintsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val gib = 1L shl 30

    @Test fun steamUsesTheGamepadDefaultAndLeavesChosenProfilesAlone() {
        val game = Library.SteamGame(42, "Game", null, "internal")
        val file = SteamAppInfo.appinfoFile(app)
        WinCompSourcesTest.writeAppinfo(file, 42, "full")
        assertEquals(SteamAppInfo.ControllerSupport.FULL, GameContextHints.controller(app, game))
        assertEquals(InputProfile.GAME, InputLibraries.read(app).activeId(false, "42"))
        WinCompSourcesTest.writeAppinfo(file, 42, "none")
        assertEquals(SteamAppInfo.ControllerSupport.NONE, GameContextHints.controller(app, game))
        assertTrue(InputLibraries.read(app).games.isEmpty())
        val library = InputLibraries.read(app)
        assertFalse(GameContextHints.followsDefault(library.selectProfile(false, InputProfile.DESKTOP), "42"))
        assertFalse(GameContextHints.followsDefault(library.withGameProfile("game:42", "Game", InputProfile.GAME), "42"))
        InputLibraries.update(app) { it.withGameProfile("42", "Game", InputProfile.DESKTOP) }
        assertNull(GameContextHints.controller(app, game) { _, _ -> error("override must skip appinfo") })
        assertEquals(InputProfile.DESKTOP, InputLibraries.read(app).activeId(false, "42"))
        assertTrue(GameContextHints.followsDefault(InputLibraries.read(app), "43"))
    }

    @Test fun otherStoresAndShortcutsNeverInheritSteamMetadata() {
        WinCompSourcesTest.writeAppinfo(SteamAppInfo.appinfoFile(app), 42, "none")
        for (source in listOf(Store.GOG.id, Store.EPIC.id, Store.AMAZON.id, Store.XBOX.id, Library.ADDED)) {
            val game = Library.SteamGame(42, "Game", null, Library.ADDED, source = source)
            assertNull(GameContextHints.controller(app, game))
        }
        assertNull(GameContextHints.controller(app, Library.SteamGame(42, "Game", null, Library.STEAM_SHORTCUT)))
    }

    @Test fun installSizeAndPhysicalRamMustBothCrossTheThreshold() {
        for (ram in listOf(6, 8, 12, 16)) {
            for (size in listOf(1, 24, 25, 30, 59, 60, 90)) {
                val expected = when (ram) {
                    6, 8 -> size >= 25
                    12 -> size >= 60
                    else -> false
                }
                assertEquals("$size GiB on $ram GiB", expected, GameContextHints.largeForMemory(size * gib, ram * gib))
            }
        }
        assertTrue(GameContextHints.largeForMemory(25 * gib, 72 * gib / 10))
        assertFalse(GameContextHints.largeForMemory(25 * gib, 112 * gib / 10))
        assertTrue(GameContextHints.largeForMemory(60 * gib, 112 * gib / 10))
        assertFalse(GameContextHints.largeForMemory(null, 6 * gib))
        assertFalse(GameContextHints.largeForMemory(90 * gib, 0))
        assertFalse(GameContextHints.largeForMemory(25 * gib - 1, 8 * gib))
        assertFalse(GameContextHints.largeForMemory(60 * gib - 1, 12 * gib))
    }

    @Test fun battleNetTitlesShareSettingsButHaveIndependentGuardsOutcomesAndDismissals() {
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { totalMem = 8 * gib },
        )
        fun title(id: Long, bytes: Long): Library.SteamGame {
            val folder = File(app.filesDir, id.toString())
            val game = Library.SteamGame(id.toInt(), "Game", null, Library.ADDED, (id shl 32) or 0x02000000L,
                gameFiles = folder, source = Store.BATTLENET.id, storeId = id.toString())
            assertEquals(SteamGameProcess.steamAppIdForGameId(game.gameIdString), game.hintKey)
            GameContextHints.prepare(app, game)
            FolderSizes.known[folder.path] = bytes
            return game
        }
        val a = title(3_000_000_001L, 40 * gib)
        val b = title(3_000_000_002L, gib)
        assertEquals(NoSteamLaunch.scope(a), NoSteamLaunch.scope(b))
        assertTrue(GameContextHints.guarded(a.hintKey))
        assertFalse(GameContextHints.guarded(b.hintKey))
        val tracker = SessionHealthRecorder.Tracker(app)
        tracker.begin(a.hintKey, 0)
        val second = tracker.begin(b.hintKey, 10_000, previousRunning = true)
        tracker.end(second, 137, false, 15_000)
        assertNull(SessionHealthRecorder.last(app, a.hintKey))
        SessionHealthRecorder.dismiss(app, a.hintKey, memory = true)
        assertFalse(SessionHealthRecorder.memoryDismissed(app, b.hintKey))
        GameProfileManager.reset(app, a.profileKey, a.hintKey)
        assertFalse(SessionHealthRecorder.memoryDismissed(app, a.hintKey))
        assertEquals(SessionHealthRecorder.Outcome.KILLED, SessionHealthRecorder.last(app, b.hintKey))
        GameProfileManager.reset(app, b.profileKey, b.hintKey)
        assertNull(SessionHealthRecorder.last(app, b.hintKey))
    }

    @Test fun abandonedLaunchesCannotEvictTheActiveGuardUntilHandoverOrExit() {
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { totalMem = 8 * gib },
        )
        fun prepare(id: Int) {
            val folder = File(app.filesDir, "install-$id")
            GameContextHints.prepare(app, Library.SteamGame(id, "Game", null, "internal", gameFiles = folder))
            FolderSizes.known[folder.path] = 30 * gib
        }
        val tracker = SessionHealthRecorder.Tracker(app)
        prepare(100)
        tracker.begin("100", 0)
        for (id in 101..112) prepare(id)
        assertTrue(GameContextHints.guarded("100"))
        assertFalse(GameContextHints.guarded("101"))
        val next = tracker.begin("112", 45_000, previousRunning = true)
        for (id in 113..125) prepare(id)
        assertFalse(GameContextHints.guarded("100"))
        assertTrue(GameContextHints.guarded("112"))
        tracker.end(next, 0, false, 120_000)
        for (id in 126..135) prepare(id)
        assertFalse(GameContextHints.guarded("112"))
    }

    @Test fun guardTrimsEarlierWithoutChangingTheSteamSleepChoice() {
        val mem = PageCacheTrim.Mem(2000 * 1024, 128 * 1024)
        assertFalse(PageCacheTrim.shouldTrim(mem, 0))
        assertTrue(PageCacheTrim.shouldTrim(mem, 0, largeGame = true))
        assertFalse(PageCacheTrim.shouldTrim(mem, 1, largeGame = true))
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { totalMem = 8 * gib },
        )
        for (choice in listOf(true, false)) {
            SessionPrefs.setSteamSleep(app, choice)
            for ((index, source) in listOf(Library.SOURCE_STEAM, Store.GOG.id, Store.EPIC.id, Store.AMAZON.id, Library.ADDED).withIndex()) {
                val folder = File(app.filesDir, source)
                val game = Library.SteamGame(42 + index, "Game", null, if (index == 0) "internal" else Library.ADDED,
                    gameFiles = folder, source = source)
                GameContextHints.prepare(app, game)
                FolderSizes.known[folder.path] = 60 * gib
                assertTrue(GameContextHints.guarded(game.profileKey))
                FolderSizes.known[folder.path] = 5 * gib
                assertFalse(GameContextHints.guarded(game.profileKey))
            }
            assertFalse(GameContextHints.guarded(null))
            assertEquals(choice, SessionPrefs.steamSleep(app))
        }
    }
}
