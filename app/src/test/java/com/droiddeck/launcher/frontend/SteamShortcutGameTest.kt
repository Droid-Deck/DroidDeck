package com.droiddeck.launcher.frontend

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SteamShortcutGameTest {
    @get:Rule val tmp = TemporaryFolder()

    private val id = 3000000001L
    private val game = Library.SteamGame(
        id.toInt(), "7thDroid", null, Library.STEAM_SHORTCUT, gameId = SteamShortcuts.gameId(id), shortcutDirect = true,
    )

    @Test fun theLibraryCacheKeepsTheShortcutAndItsFlag() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        LibraryCache.save(context, listOf(game), false)
        val back = LibraryCache.load(context).single()
        assertEquals(Library.STEAM_SHORTCUT, back.library)
        assertEquals(game.gameId, back.gameId)
        assertTrue(back.shortcutDirect)
        assertTrue(game.withArt(null, null, null).shortcutDirect)
    }

    @Test fun aShortcutIsPlayedThroughSteamAndRecordsItsPlayTime() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        assertFalse(Library.fromSteamClient(game))
        assertEquals("3000000001", game.profileKey)
        assertEquals(0L, Library.recordedPlay(context, game.gameId))
        Library.recordPlayed(context, game)
        assertTrue(Library.recordedPlay(context, game.gameId) > 0L)
    }

    @Test fun removalNeverTouchesAForeignShortcut() {
        assertEquals(GameRemoval.Kind.FOREIGN, GameRemoval.kind(game))
    }

    @Test fun artFilesUseTheUnsignedId() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        assertEquals(id, SteamGrid.target(game, context).id)
        val positive = Library.SteamGame(413150, "Stardew Valley", null, "internal")
        assertEquals(413150L, SteamGrid.target(positive, context).id)
    }

    @Test fun launchOptionsComeFromShortcutsVdfForAShortcutOnly() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        assertNull(SteamLaunchOptions.current(context, game.appId, shortcut = true))
        assertEquals(SteamLaunchOptions.Saved.NO, SteamLaunchOptions.set(context, game.appId, "-x", "", shortcut = true))
    }

    @Test fun componentsNeedAWindowsShortcutAndNeverQuerySteam() {
        assertEquals("3000000001", AutoComponents.appKey(game))
        assertNull(AutoComponents.appKey(Library.SteamGame(id.toInt(), "Linux", null, Library.STEAM_SHORTCUT, gameId = game.gameId)))
        assertTrue(WinCompSources.forGame(org.robolectric.RuntimeEnvironment.getApplication(), game).isEmpty())
    }
}
