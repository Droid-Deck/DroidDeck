package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreLaunch
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AddedGamesStoreScanTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun install(store: Store, id: String, title: String, exe: String, launcher: Boolean = false, workdir: String? = null): File {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), store), StoreInstallRoot.folderName(title, id))
        File(folder, exe).apply { parentFile!!.mkdirs(); writeText("game") }
        File(folder, "unins000.exe").writeText("uninstaller")
        var sidecar = StoreGameSidecar(store, id, title, exe, workdir = workdir, args = if (launcher) listOf("-EpicPortal") else emptyList())
        if (launcher) sidecar = StoreLaunch.writeLauncher(folder, sidecar)
        sidecar.write(folder)
        return folder
    }

    @Test fun aStoreGameIsFoundUnderTheInternalRootWithItsSource() {
        val folder = install(Store.GOG, "1207658924", "Heroes of Might and Magic 3: Complete", "HOMM3.exe")
        val games = AddedGames.scan(app)
        val game = games.single { it.folder.absolutePath == folder.absolutePath }
        assertEquals("Heroes of Might and Magic 3: Complete", game.name)
        assertEquals("HOMM3.exe", game.exe.name)
        assertEquals(Store.GOG.id, game.source)
        assertEquals("1207658924", game.storeId)
        assertEquals("/root/Games/Stores/GOG/Heroes of Might and Magic 3 Complete/HOMM3.exe", game.guestExe)
        assertEquals("/root/Games/Stores/GOG/Heroes of Might and Magic 3 Complete", game.guestDir)
    }

    @Test fun theLauncherIsWhatTheShortcutRunsAndTheExeIsWhatItShows() {
        val folder = install(Store.EPIC, "abc", "Celeste", "Celeste.exe", launcher = true)
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals("Celeste.exe", game.exe.name)
        assertTrue(game.guestExe.endsWith("/" + StoreLaunch.LAUNCHER))
        assertEquals(Store.EPIC.id, game.source)
    }

    @Test fun anEpicGameAlwaysUsesItsLauncherWrapperEvenAfterAnExeIsPicked() {
        for (store in listOf(Store.EPIC, Store.AMAZON, Store.GOG)) {
            val folder = install(store, "picked-${store.id}", "Picked ${store.id}", "Binaries/Game.exe", launcher = true)
            AddedExes.put(app, AddedExes.Entry(folder.path, File(folder, "Binaries/Game.exe").path, picked = true))
            val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
            assertEquals("Binaries/Game.exe", game.exe.relativeTo(folder).path)
            assertTrue(game.guestExe.endsWith("/" + StoreLaunch.LAUNCHER))
        }
    }

    @Test fun aDifferentPickedExeOnAnEpicGameIsRunDirectly() {
        val folder = install(Store.EPIC, "other", "Other Epic", "Binaries/Game.exe", launcher = true)
        val tool = File(folder, "Tools/Editor.exe").apply { parentFile!!.mkdirs(); writeText("tool") }
        AddedExes.put(app, AddedExes.Entry(folder.path, tool.path, picked = true))
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals("Tools/Editor.exe", game.exe.relativeTo(folder).path)
        assertTrue(game.guestExe.endsWith("/Tools/Editor.exe"))
    }

    @Test fun everyStoreKeepsItsLauncherWhenItsOwnExeIsReselected() {
        for (store in listOf(Store.GOG, Store.AMAZON, Store.EPIC)) {
            val folder = install(store, "own-${store.id}", "Own ${store.label}", "Binaries/Game.exe", launcher = true)
            val own = File(folder, "Binaries/Game.exe")
            val before = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
            assertTrue(AddedGames.addExe(app, own) is AddedGames.AddResult.Existing)
            val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
            assertEquals(own.path, game.exe.path)
            assertTrue(game.guestExe.endsWith("/" + StoreLaunch.LAUNCHER))
            assertEquals(before.appId, game.appId)
        }
    }

    @Test fun aDifferentPickedExeOnAnyStoreGameIsRunDirectly() {
        val folder = install(Store.GOG, "tool", "Tool GOG", "Binaries/Game.exe", launcher = true)
        val tool = File(folder, "Tools/Editor.exe").apply { parentFile!!.mkdirs(); writeText("tool") }
        AddedExes.put(app, AddedExes.Entry(folder.path, tool.path, picked = true))
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertTrue(game.guestExe.endsWith("/Tools/Editor.exe"))
    }

    @Test fun anOlderSidecarsSteamSwitchIsIgnoredEveryInstallIsListed() {
        val folder = install(Store.AMAZON, "amzn1.adg.product.x", "Yakuza 0", "Yakuza0.exe")
        val file = StoreGameSidecar.file(folder)
        file.writeText(file.readText().replaceFirst("{", "{\"addToSteam\": false,"))
        assertTrue(AddedGames.scan(app).any { it.folder.absolutePath == folder.absolutePath })
    }

    private fun installLinux(): File {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.ITCH), StoreInstallRoot.folderName("Lin Game", "77"))
        File(folder, "LinGame.x86_64").apply { parentFile!!.mkdirs(); writeText("game") }
        StoreGameSidecar(Store.ITCH, "77", "Lin Game", "LinGame.x86_64", extra = mapOf("platform" to "linux")).write(folder)
        return folder
    }

    @Test fun aLinuxInstallIsListedAsLinuxWithItsProgramAsTheExe() {
        val folder = installLinux()
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertTrue(game.linux)
        assertEquals("LinGame.x86_64", game.exe.name)
        assertTrue(game.guestExe.endsWith("/LinGame.x86_64"))
        assertEquals(Store.ITCH.id, game.source)
    }

    @Test fun onlyALinuxGameCarriesTheLinuxMarkInTheListing() {
        val linux = installLinux()
        val windows = install(Store.GOG, "1207658924", "Heroes of Might and Magic 3: Complete", "HOMM3.exe")
        val games = AddedGames.scan(app)
        val listing = org.json.JSONArray(AddedGames.writeListing(app, games).readText())
        val byName = (0 until listing.length()).map { listing.getJSONObject(it) }.associateBy { it.getString("name") }
        assertTrue(byName.getValue("Lin Game").optBoolean("linux"))
        assertFalse(byName.getValue("Heroes of Might and Magic 3: Complete").has("linux"))
        assertFalse(games.single { it.folder.absolutePath == windows.absolutePath }.linux)
        assertTrue(games.single { it.folder.absolutePath == linux.absolutePath }.linux)
    }

    @Test fun theListingCarriesTheLauncherAndTheTitle() {
        val folder = install(Store.EPIC, "abc", "Celeste", "Celeste.exe", launcher = true)
        val games = AddedGames.scan(app).filter { it.folder.absolutePath == folder.absolutePath }
        val listing = AddedGames.writeListing(app, games).readText()
        assertTrue(listing.contains("\"name\":\"Celeste\""))
        assertTrue(listing.contains(StoreLaunch.LAUNCHER))
        assertTrue(listing.contains("\"store\":\"${Store.EPIC.id}\""))
    }

    @Test fun directLaunchStoreGamesKeepSavedLaunchOptionsAndLauncherBackedStoresIgnoreThem() {
        val ea = install(Store.EA, "Origin.OFR.1", "Burnout Paradise", "bin/Game.exe", launcher = true)
        val gog = install(Store.GOG, "42", "Plain Gog", "Game.exe")
        val epic = install(Store.EPIC, "epic-1", "Epic Game", "Game.exe", launcher = true)
        val rockstar = install(Store.ROCKSTAR, "r-1", "Rockstar Game", "Game.exe", launcher = true)
        AddedGames.scan(app)
        AddedGameEdits.setLaunchOptions(app, ea.path, "-dx11")
        AddedGameEdits.setLaunchOptions(app, gog.path, "-nointro")
        AddedGameEdits.setLaunchOptions(app, epic.path, "-windowed")
        AddedGameEdits.setLaunchOptions(app, rockstar.path, "-ignored")
        val games = AddedGames.scan(app)
        assertEquals("-dx11", games.single { it.folder.absolutePath == ea.absolutePath }.launchOptions)
        assertEquals("-nointro", games.single { it.folder.absolutePath == gog.absolutePath }.launchOptions)
        assertEquals("-windowed", games.single { it.folder.absolutePath == epic.absolutePath }.launchOptions)
        assertEquals("", games.single { it.folder.absolutePath == rockstar.absolutePath }.launchOptions)
        val listing = AddedGames.writeListing(app, games).readText()
        assertTrue(listing.contains("\"launch\":\"-dx11\""))
        assertTrue(listing.contains("\"launch\":\"-nointro\""))
        assertTrue(listing.contains("\"launch\":\"-windowed\""))
    }

    @Test fun savingLaunchOptionsRefreshesAnOutdatedStoreWrapperKeepingArgsAndEnv() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val amazon = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.AMAZON), "Amazon Game")
        File(amazon, "Game.exe").apply { parentFile!!.mkdirs(); writeText("game") }
        val sidecar = StoreGameSidecar(
            Store.AMAZON, "amzn-1", "Amazon Game", "Game.exe",
            launcher = StoreLaunch.LAUNCHER, args = listOf("-existing"), env = mapOf("FUEL_TOKEN" to "abc"),
        )
        sidecar.write(amazon)
        val launcher = File(amazon, StoreLaunch.LAUNCHER)
        launcher.writeText("@echo off\r\nsetlocal\r\ncd /d \"%~dp0\"\r\nset \"FUEL_TOKEN=abc\"\r\n\"%~dp0Game.exe\" -existing\r\n")

        AddedGameEdits.setLaunchOptions(app, amazon.path, "-windowed")

        val refreshed = launcher.readText()
        assertTrue(refreshed.contains("set \"FUEL_TOKEN=abc\"\r\n"))
        assertTrue(refreshed.contains("\"%~dp0Game.exe\" -existing %*\r\n"))
        assertEquals(listOf("-existing"), StoreGameSidecar.read(amazon)!!.args)
        assertEquals(mapOf("FUEL_TOKEN" to "abc"), StoreGameSidecar.read(amazon)!!.env)

        val plainGog = install(Store.GOG, "plain-gog", "Plain GOG", "Game.exe")
        AddedGameEdits.setLaunchOptions(app, plainGog.path, "-nointro")
        assertFalse(File(plainGog, StoreLaunch.LAUNCHER).exists())
    }

    @Test fun anEaGameWithoutSavedLaunchOptionsHasNone() {
        val ea = install(Store.EA, "Origin.OFR.2", "Other EA", "bin/Game.exe", launcher = true)
        assertEquals("", AddedGames.scan(app).single { it.folder.absolutePath == ea.absolutePath }.launchOptions)
    }

    // GOG runs a task from its declared working directory; the install root when it declares none.
    @Test fun aTaskWorkingDirectoryBecomesTheShortcutsStartIn() {
        val folder = install(Store.GOG, "1207658924", "Witcher Game", "System/witcher.exe", workdir = "System")
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertTrue(game.guestDir.endsWith("/Witcher Game/System"))
    }

    @Test fun anEmptyTaskWorkingDirectoryIsTheGameFolder() {
        val folder = install(Store.GOG, "1207658924", "Witcher Game", "System/witcher.exe", workdir = "")
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals("/root/Games/Stores/GOG/Witcher Game", game.guestDir)
    }

    @Test fun aSidecarWithoutATaskDirectoryStillStartsInTheExeFolder() {
        val folder = install(Store.GOG, "7", "Old Game", "bin/old.exe")
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertTrue(game.guestDir.endsWith("/Old Game/bin"))
    }

    // A picked exe that is not the store's own keeps its own folder, not the task directory.
    @Test fun aPickedExeOnAGogGameStartsInItsOwnFolder() {
        val folder = install(Store.GOG, "1207658924", "Witcher Game", "System/witcher.exe", workdir = "")
        val tool = File(folder, "Tools/Editor.exe").apply { parentFile!!.mkdirs(); writeText("tool") }
        AddedExes.put(app, AddedExes.Entry(folder.path, tool.path, picked = true))
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertTrue(game.guestDir.endsWith("/Witcher Game/Tools"))
    }

    @Test fun pickingTheStoresOwnExeKeepsTheTaskDirectory() {
        val folder = install(Store.GOG, "1207658924", "Witcher Game", "System/witcher.exe", workdir = "")
        AddedExes.put(app, AddedExes.Entry(folder.path, File(folder, "System/witcher.exe").path, picked = true))
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals("/root/Games/Stores/GOG/Witcher Game", game.guestDir)
    }

    @Test fun aStoreGameThatIsUpdatingIsNotListedThroughItsSavedExe() {
        val folder = install(Store.GOG, "upd", "Updating GOG", "Binaries/Game.exe", launcher = true)
        val own = File(folder, "Binaries/Game.exe")
        assertTrue(AddedGames.addExe(app, own) is AddedGames.AddResult.Existing)
        assertTrue(AddedGames.scan(app).any { it.folder.absolutePath == folder.absolutePath })
        StoreGameSidecar.read(folder)!!.copy(state = StoreGameSidecar.STATE_UPDATING).write(folder)
        assertTrue(AddedGames.scan(app).none { it.folder.absolutePath == folder.absolutePath })
    }

    @Test fun reselectingTheMappedExeReplacesAnUnmappedAliasOfIt() {
        val folder = install(Store.EPIC, "alias", "Alias Epic", "Binaries/Game.exe", launcher = true)
        val own = File(folder, "Binaries/Game.exe")
        val alias = File(java.nio.file.Files.createTempDirectory("alias").toFile(), "bin")
        try {
            java.nio.file.Files.createSymbolicLink(alias.toPath(), File(folder, "Binaries").toPath())
        } catch (e: Exception) {
            org.junit.Assume.assumeNoException(e)
        }
        val aliased = File(alias, "Game.exe")
        assertNull(AddedGames.guestPath(app, aliased))
        SessionPrefs.setAddedGameExe(app, folder.path, aliased.path)
        assertTrue(AddedGames.addExe(app, own) is AddedGames.AddResult.Existing)
        assertEquals(own.path, SessionPrefs.addedGameExe(app, folder.path))
        assertEquals(own.path, AddedExes.list(app).single { it.folder == folder.path }.exe)
    }
}
