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

    private fun launcherText(folder: File) = File(folder, StoreLaunch.LAUNCHER).readText()

    @Test fun aDifferentPickedExeOnAnEaGameRunsThroughTheEaLauncher() {
        val folder = install(Store.EA, "Origin.OFR.9", "Config EA", "Setup/config.exe", launcher = true)
        val game = File(folder, "Game.exe").apply { writeText("game") }
        AddedGameEdits.setExe(app, folder.path, game)
        val listed = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals("Game.exe", listed.exe.relativeTo(folder).path)
        assertTrue(listed.guestExe.endsWith("/" + StoreLaunch.LAUNCHER))
        val text = launcherText(folder)
        assertTrue(text.contains("\"%~dp0Game.exe\" %*"))
        assertTrue(text.contains("start \"\" \"${StoreLaunch.EA_ORIGIN}\""))
        assertTrue(text.contains(StoreLaunch.EA_ENV))
        assertFalse(text.contains("config.exe"))
        assertFalse(text.contains("-EpicPortal"))
        assertEquals("Setup/config.exe", StoreGameSidecar.read(folder)!!.exe)
    }

    @Test fun theEaLaunchPreparationKeepsThePickedExeInTheLauncher() {
        val folder = install(Store.EA, "Origin.OFR.10", "Prepared EA", "Setup/config.exe", launcher = true)
        val game = File(folder, "bin/Game.exe").apply { parentFile!!.mkdirs(); writeText("game") }
        AddedGameEdits.setExe(app, folder.path, game)
        StoreLaunch.refreshLauncher(app, folder, StoreGameSidecar.read(folder)!!)
        assertTrue(launcherText(folder).contains("cd /d \"%~dp0bin\""))
        assertTrue(launcherText(folder).contains("\"%~dp0bin\\Game.exe\" %*"))
    }

    @Test fun aLauncherCommitWritesThePickThatIsCurrentWhenItRuns() {
        val folder = install(Store.EA, "Origin.OFR.14", "Stale EA", "Setup/config.exe", launcher = true)
        val first = File(folder, "First.exe").apply { writeText("first") }
        val second = File(folder, "Second.exe").apply { writeText("second") }
        AddedGameEdits.setExe(app, folder.path, first)
        assertTrue(launcherText(folder).contains("\"%~dp0First.exe\" %*"))
        SessionPrefs.setAddedGameExe(app, folder.path, second.path)
        assertTrue(StoreLaunch.refreshLauncher(app, folder, StoreGameSidecar.read(folder)!!))
        assertTrue(launcherText(folder).contains("\"%~dp0Second.exe\" %*"))
        assertFalse(launcherText(folder).contains("First.exe"))
    }

    @Test fun aLauncherThatCannotBeRewrittenIsNotPublishedForANewPick() {
        val folder = install(Store.EA, "Origin.OFR.15", "Locked EA", "Setup/config.exe", launcher = true)
        val first = File(folder, "First.exe").apply { writeText("first") }
        val second = File(folder, "bin/Second.exe").apply { parentFile!!.mkdirs(); writeText("second") }
        AddedGameEdits.setExe(app, folder.path, first)
        val launcher = File(folder, StoreLaunch.LAUNCHER)
        launcher.setWritable(false)
        try {
            org.junit.Assume.assumeFalse(launcher.canWrite())
            SessionPrefs.setAddedGameExe(app, folder.path, second.path)
            assertFalse(StoreLaunch.refreshLauncher(app, folder, StoreGameSidecar.read(folder)!!))
            val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
            assertTrue(game.guestExe.endsWith("/bin/Second.exe"))
            assertTrue(launcherText(folder).contains("\"%~dp0First.exe\" %*"))
        } finally {
            launcher.setWritable(true)
        }
    }

    @Test fun anotherStoresLauncherCommitIsANoOp() {
        val folder = install(Store.GOG, "noop", "Noop GOG", "Binaries/Game.exe", launcher = true)
        val original = launcherText(folder)
        SessionPrefs.setAddedGameExe(app, folder.path, File(folder, "Other.exe").apply { writeText("other") }.path)
        assertTrue(StoreLaunch.refreshLauncher(app, folder, StoreGameSidecar.read(folder)!!))
        assertEquals(original, launcherText(folder))
    }

    @Test fun pickingTheEaGamesOwnExeAgainPutsItsArgumentsBackInTheLauncher() {
        val folder = install(Store.EA, "Origin.OFR.11", "Back EA", "Setup/config.exe", launcher = true)
        val sidecar = StoreGameSidecar.read(folder)!!
        val original = launcherText(folder)
        AddedGameEdits.setExe(app, folder.path, File(folder, "Other.exe").apply { writeText("other") })
        AddedGames.scan(app)
        assertTrue(launcherText(folder) != original)
        AddedGameEdits.setExe(app, folder.path, sidecar.exeFile(folder))
        val game = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertTrue(game.guestExe.endsWith("/" + StoreLaunch.LAUNCHER))
        assertEquals(original, launcherText(folder))
    }

    @Test fun onlyAnExeInsideTheEaGamesFolderRunsThroughItsLauncher() {
        val folder = install(Store.EA, "Origin.OFR.12", "Inside EA", "Game.exe", launcher = true)
        val sidecar = StoreGameSidecar.read(folder)!!
        val outside = File(folder.parentFile, "outside-${folder.name}.exe").apply { writeText("x") }
        assertFalse(StoreLaunch.runsPicked(folder, sidecar, outside))
        assertSame(sidecar, StoreLaunch.launching(folder, sidecar, outside))
        assertTrue(StoreLaunch.runsPicked(folder, sidecar, File(folder, "Game.exe")))
        val gog = StoreGameSidecar(Store.GOG, "1", "Gog", "Game.exe", launcher = StoreLaunch.LAUNCHER)
        assertFalse(StoreLaunch.runsPicked(folder, gog, File(folder, "Game.exe")))
    }

    @Test fun aSteamEditOfAnEaGamesTargetStaysOnTheEaLauncher() {
        val folder = install(Store.EA, "Origin.OFR.13", "Steam Edit EA", "Setup/config.exe", launcher = true)
        val game = File(folder, "Game.exe").apply { writeText("game") }
        val config = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.local/share/Steam/userdata/123/config").apply { mkdirs() }
        val first = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        val guest = AddedGames.guestPath(app, folder)!!
        val record = org.json.JSONObject()
            .put("app", org.json.JSONObject().put("Exe", "\"${first.guestExe}\""))
            .put("steam", org.json.JSONObject().put("Exe", "\"$guest/Game.exe\""))
            .put("rev", 1)
        File(config, ".droiddeck-shortcuts.json").writeText(org.json.JSONObject().put("games", org.json.JSONObject().put(first.appId.toString(), record)).toString())
        val adopted = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals(game.path, SessionPrefs.addedGameExe(app, folder.path))
        assertEquals(game, adopted.exe)
        assertEquals(first.guestExe, adopted.guestExe)
        assertTrue(launcherText(folder).contains("\"%~dp0Game.exe\" %*"))
        val later = AddedGames.scan(app).single { it.folder.absolutePath == folder.absolutePath }
        assertEquals(first.guestExe, later.guestExe)
        assertEquals(first.appId, later.appId)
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

    @Test fun anEaGamesSavedLaunchOptionsReachTheListingAndOtherStoresIgnoreThem() {
        val ea = install(Store.EA, "Origin.OFR.1", "Burnout Paradise", "bin/Game.exe", launcher = true)
        val gog = install(Store.GOG, "42", "Plain Gog", "Game.exe")
        AddedGames.scan(app)
        AddedGameEdits.setLaunchOptions(app, ea.path, "-dx11")
        AddedGameEdits.setLaunchOptions(app, gog.path, "-ignored")
        val games = AddedGames.scan(app)
        assertEquals("-dx11", games.single { it.folder.absolutePath == ea.absolutePath }.launchOptions)
        assertEquals("", games.single { it.folder.absolutePath == gog.absolutePath }.launchOptions)
        assertTrue(AddedGames.writeListing(app, games).readText().contains("\"launch\":\"-dx11\""))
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
