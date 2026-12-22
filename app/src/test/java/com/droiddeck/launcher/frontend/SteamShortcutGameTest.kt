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

    @Test fun aQuickRefreshKeepsTheShortcut() {
        val folder = tmp.newFolder("tool")
        val placed = Library.SteamGame(
            id.toInt(), "7thDroid", null, Library.STEAM_SHORTCUT, gameId = SteamShortcuts.gameId(id), gameFiles = folder,
        )
        val steam = Library.SteamGame(42, "Example", null, "internal")
        assertEquals(listOf(steam.gameId, placed.gameId),
            Library.mergeQuickSteamGames(listOf(steam), listOf(placed), setOf(folder.absolutePath)).map { it.gameId })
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
    }

    @Test fun componentsNeedAWindowsShortcutAndNeverQuerySteam() {
        assertEquals("3000000001", AutoComponents.appKey(game))
        assertNull(AutoComponents.appKey(Library.SteamGame(id.toInt(), "Linux", null, Library.STEAM_SHORTCUT, gameId = game.gameId)))
        assertTrue(WinCompSources.forGame(org.robolectric.RuntimeEnvironment.getApplication(), game).isEmpty())
        assertEquals("3000000001", com.droiddeck.launcher.ui.windowsComponentsKey(game))
        val positiveLinux = Library.SteamGame(12345, "Linux", null, Library.STEAM_SHORTCUT, gameId = SteamShortcuts.gameId(12345))
        assertNull(com.droiddeck.launcher.ui.windowsComponentsKey(positiveLinux))
        assertEquals("413150", com.droiddeck.launcher.ui.windowsComponentsKey(Library.SteamGame(413150, "Stardew Valley", null, "internal")))
    }

    @Test fun steamInputIsKeptUnderTheUnsignedShortcutId() {
        val root = tmp.newFolder("Steam")
        File(root, "config").mkdirs()
        File(root, "config/loginusers.vdf").writeText(
            "\"users\"\n{\n\t\"76561198352563669\"\n\t{\n\t\t\"MostRecent\"\t\t\"1\"\n\t}\n}\n")
        val local = File(root, "userdata/392297941/config").apply { mkdirs() }.resolve("localconfig.vdf")
        local.writeText("\"UserLocalConfigStore\"\n{\n\t\"apps\"\n\t{\n\t\t\"3000000001\"\n\t\t{\n\t\t\t\"UseSteamControllerConfig\"\t\t\"0\"\n\t\t}\n\t}\n}\n")
        assertEquals("0", SteamLaunchOptions.steamAppSetting(root, game.appId, "UseSteamControllerConfig", "1"))
        assertTrue(SteamLaunchOptions.writeSteamAppSetting(root, game.appId, "UseSteamControllerConfig", "0", "2", "1"))
        assertTrue(local.readText().contains("\"3000000001\"") && local.readText().contains("\"2\""))
    }

    @Test fun aLinuxShortcutIsReadyToLaunchWithoutComponents() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val linux = Library.SteamGame(id.toInt(), "7thDroid", null, Library.STEAM_SHORTCUT, gameId = game.gameId)
        assertTrue(AutoComponents.prepareLaunch(context, linux))
        assertFalse(AutoComponents.prepareLaunch(context, Library.SteamGame(0, "Nothing", null, "internal")))
    }
}
