package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AddedGamesRemoveTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val tmp = TemporaryFolder()

    @org.junit.Before fun publishAtOnce() {
        AddedGamesPublisher.now = true
        AddedGames.clearPendingLiveRestore()
    }

    private fun gamesFolder(vararg names: String): File {
        val games = tmp.newFolder("PC")
        for (n in names) File(games, "$n/$n.exe").apply { parentFile!!.mkdirs() }.writeText("game")
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, listOf(games.path))
        return games
    }

    @Test fun theExclusionListAddsRemovesAndKeepsOrder() {
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        SessionPrefs.setAddedGameRemoved(app, "/a/One", true)
        SessionPrefs.setAddedGameRemoved(app, "/a/Two", true)
        SessionPrefs.setAddedGameRemoved(app, "/a/One", true)
        assertEquals(listOf("/a/Two", "/a/One"), SessionPrefs.removedAddedGames(app))
        SessionPrefs.setAddedGameRemoved(app, "/a/Two", false)
        assertEquals(listOf("/a/One"), SessionPrefs.removedAddedGames(app))
        SessionPrefs.setAddedGameRemoved(app, "/a/Missing", false)
        assertEquals(listOf("/a/One"), SessionPrefs.removedAddedGames(app))
    }

    @Test fun aScanSkipsRemovedFoldersUntilRestored() {
        val games = gamesFolder("Alpha", "Beta", "Gamma")
        assertEquals(listOf("Alpha", "Beta", "Gamma"), AddedGames.scan(app).map { it.name })

        SessionPrefs.setAddedGameRemoved(app, File(games, "Beta").path, true)
        assertEquals(listOf("Alpha", "Gamma"), AddedGames.scan(app).map { it.name })
        assertEquals(listOf("Alpha", "Gamma"), AddedGames.scan(app).map { it.name })

        SessionPrefs.setAddedGameRemoved(app, File(games, "Beta").path, false)
        assertEquals(listOf("Alpha", "Beta", "Gamma"), AddedGames.scan(app).map { it.name })
    }

    @Test fun removeDropsItFromTheListingAndLeavesTheFolder() {
        val games = gamesFolder("Alpha", "Beta")
        val beta = File(games, "Beta")
        AddedGames.remove(app, beta)

        assertEquals(listOf(beta.path), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })
        val listing = File(app.filesDir, "session/added-games.json").readText()
        assertTrue(listing.contains("\"Alpha\""))
        assertTrue(!listing.contains("\"Beta\""))
        assertTrue(File(beta, "Beta.exe").isFile)

        assertTrue(AddedGames.addExe(app, File(beta, "Beta.exe")) is AddedGames.AddResult.Switched)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertTrue(File(app.filesDir, "session/added-games.json").readText().contains("\"Beta\""))
    }

    @Test fun addFolderOnASingleGameFolderRestoresARemovedGame() {
        val games = gamesFolder("Alpha", "Beta")
        val beta = File(games, "Beta")
        File(beta, "Data").mkdirs()
        AddedGames.remove(app, beta)
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })

        val result = AddedGames.addFolder(app, beta)
        assertEquals(listOf("Beta"), result.added.map { it.name })
        assertEquals(0, result.already)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf("Alpha", "Beta"), AddedGames.scan(app).map { it.name })
        assertTrue(File(app.filesDir, "session/added-games.json").readText().contains("\"Beta\""))

        val again = AddedGames.addFolder(app, beta)
        assertEquals(emptyList<String>(), again.added.map { it.name })
        assertEquals(1, again.already)
    }

    @Test fun addFolderOnAnUnrealStyleGameFolderAddsTheGameNotItsSubdir() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        val game = tmp.newFolder("UnrealGame")
        File(game, "Engine").mkdirs()
        File(game, "UnrealGame/Binaries/Win64/UnrealGame-Win64-Shipping.exe").apply { parentFile!!.mkdirs() }.writeText("game")

        val result = AddedGames.addFolder(app, game)
        assertEquals(listOf("UnrealGame"), result.added.map { it.name })
        assertEquals(game.path, result.added.single().folder.path)
    }

    @Test fun addFolderOnAContainerWithALooseExeStillAddsEachGameSubfolder() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        val downloads = tmp.newFolder("Downloads")
        File(downloads, "Tool.exe").writeText("tool")
        File(downloads, "Alpha/Alpha.exe").apply { parentFile!!.mkdirs() }.writeText("game")
        File(downloads, "Beta/Beta.exe").apply { parentFile!!.mkdirs() }.writeText("game")

        val result = AddedGames.addFolder(app, downloads)
        assertEquals(listOf("Alpha", "Beta"), result.added.map { it.name })
    }

    @Test fun addFolderOnAContainerWithOneGameAndALooseExeAddsTheGameSubfolder() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        val downloads = tmp.newFolder("DownloadsSingle")
        File(downloads, "Tool.exe").writeText("tool")
        File(downloads, "Alpha/Alpha.exe").apply { parentFile!!.mkdirs() }.writeText("game")

        val result = AddedGames.addFolder(app, downloads)
        assertEquals(listOf("Alpha"), result.added.map { it.name })
        assertEquals(File(downloads, "Alpha").path, result.added.single().folder.path)
    }

    @Test fun addFolderOnARemovedLooseExeContainerAddsTheGameSubfolders() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        val downloads = tmp.newFolder("DownloadsRemoved")
        val tool = File(downloads, "Tool.exe")
        tool.writeText("tool")
        File(downloads, "Alpha/Alpha.exe").apply { parentFile!!.mkdirs() }.writeText("game")
        File(downloads, "Beta/Beta.exe").apply { parentFile!!.mkdirs() }.writeText("game")
        assertTrue(AddedGames.addExe(app, tool) is AddedGames.AddResult.Added)
        AddedGames.remove(app, downloads)

        val result = AddedGames.addFolder(app, downloads)
        assertEquals(listOf("Alpha", "Beta"), result.added.map { it.name })
        assertEquals(listOf(downloads.path), SessionPrefs.removedAddedGames(app))
    }

    @Test fun restoreStorageWithAutoRestoresEffectiveFolderAndOffRestoresNothing() {
        val storage = tmp.newFolder("AutoStorage")
        val alpha = File(storage, "Alpha").apply { mkdirs() }
        File(alpha, "Alpha.exe").writeText("game")
        SessionPrefs.setGameStorage(app, storage.path, "AutoStorage")
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)

        assertEquals(emptyList<String>(), AddedGames.restoreStorage(app, SessionPrefs.GAME_STORAGE_OFF, storage.path))
        assertEquals(listOf(alpha.path), SessionPrefs.removedAddedGames(app))

        val restored = AddedGames.restoreStorage(app, "", storage.path)
        assertEquals(listOf(alpha.path), restored)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })
    }

    @Test fun failedLiveShortcutRestoreStaysRetryableWithoutReExcludingTheGame() {
        val storage = tmp.newFolder("RetryStorage")
        val alpha = File(storage, "Alpha").apply { mkdirs() }
        File(alpha, "Alpha.exe").writeText("game")
        SessionPrefs.setGameStorage(app, storage.path, "RetryStorage")
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)

        val restored = AddedGames.restoreStorage(app, storage.path, storage.path)
        assertEquals(listOf(alpha.path), restored)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))

        val synced = ArrayList<List<String>>()
        val firstOk = AddedGames.syncRestoredShortcuts(app, restored, running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            false
        }
        assertEquals(false, firstOk)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })

        val retryRestored = AddedGames.restoreStorage(app, storage.path, storage.path)
        assertEquals(emptyList<String>(), retryRestored)
        val secondOk = AddedGames.syncRestoredShortcuts(app, retryRestored, running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, secondOk)
        assertEquals(listOf(listOf("Alpha"), listOf("Alpha")), synced)

        val thirdOk = AddedGames.syncRestoredShortcuts(app, emptyList(), running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, thirdOk)
        assertEquals(2, synced.size)
    }

    @Test fun restoreStorageOnExactRemovedGameFolderMakesItDiscoverable() {
        val storage = tmp.newFolder("ExactRootStorage")
        val alpha = File(storage, "Alpha").apply { mkdirs() }
        File(alpha, "Alpha.exe").writeText("game")
        SessionPrefs.setGameStorage(app, storage.path, "ExactRootStorage")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })
        assertEquals(emptyList<String>(), AddedExes.list(app).map { it.folder })

        AddedGames.remove(app, alpha)
        assertEquals(emptyList<String>(), AddedGames.scan(app).map { it.name })

        SessionPrefs.setGameStorage(app, alpha.path, "Alpha")
        val restored = AddedGames.restoreStorage(app, alpha.path, alpha.path)
        assertEquals(listOf(alpha.path), restored)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf(alpha.path), AddedExes.list(app).map { it.folder })
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })
    }

    @Test fun restoreFolderClearsOnlyRemovedGamesInsideTheSelectedFolder() {
        val storage = tmp.newFolder("Storage")
        val sibling = tmp.newFolder("Storage2")
        val alpha = File(storage, "Alpha").apply { mkdirs() }
        val beta = File(storage, "Collection/Beta").apply { mkdirs() }
        val delta = File(storage, "Collection/Delta").apply { mkdirs() }
        val other = File(sibling, "Gamma").apply { mkdirs() }
        File(alpha, "Alpha.exe").writeText("game")
        File(beta, "Beta.exe").writeText("game")
        File(delta, "Delta.exe").writeText("game")
        File(other, "Gamma.exe").writeText("game")
        SessionPrefs.setGameStorage(app, storage.path, "Storage")
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)
        SessionPrefs.setAddedGameRemoved(app, beta.path, true)
        SessionPrefs.setAddedGameRemoved(app, delta.path, true)
        SessionPrefs.setAddedGameRemoved(app, other.path, true)
        assertEquals(emptyList<String>(), AddedGames.scan(app).map { it.name })

        val restored = AddedGames.restoreFolder(app, storage)
        assertEquals(setOf(alpha.path, beta.path, delta.path), restored.toSet())
        assertEquals(listOf(other.path), SessionPrefs.removedAddedGames(app))
        assertEquals(emptyList<String>(), AddedExes.list(app).map { it.folder })
        assertEquals(listOf("Alpha", "Beta", "Delta"), AddedGames.scan(app).map { it.name })
    }

    @Test fun exactRootRestoreRetainsRemovalRecordUntilEntryCanBeSaved() {
        val storage = tmp.newFolder("DisconnectStorage")
        val alpha = File(storage, "Alpha")
        SessionPrefs.setGameStorage(app, alpha.path, "Alpha")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)

        assertEquals(emptyList<String>(), AddedGames.restoreFolder(app, alpha))
        assertEquals(listOf(alpha.path), SessionPrefs.removedAddedGames(app))
        assertEquals(emptyList<String>(), AddedExes.list(app))

        alpha.mkdirs()
        File(alpha, "Alpha.exe").writeText("game")
        assertEquals(listOf(alpha.path), AddedGames.restoreFolder(app, alpha))
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf(alpha.path), AddedExes.list(app).map { it.folder })
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })
    }

    @Test fun aGameRemovedAfterTheFolderWasChosenStaysRemoved() {
        val storage = tmp.newFolder("LateStorage")
        val early = File(storage, "Early").apply { mkdirs() }
        val late = File(storage, "Late").apply { mkdirs() }
        SessionPrefs.setAddedGameRemoved(app, early.path, true)
        val chosen = SessionPrefs.removedAddedGames(app)
        SessionPrefs.setAddedGameRemoved(app, late.path, true)

        assertEquals(listOf(early.path), AddedGames.restoreFolder(app, storage, chosen))
        assertEquals(listOf(late.path), SessionPrefs.removedAddedGames(app))
    }

    @Test fun aGameAddedBackAfterTheFolderWasChosenKeepsItsOwnEntry() {
        val alpha = tmp.newFolder("PickedAlpha")
        File(alpha, "Alpha.exe").writeText("game")
        val other = File(alpha, "Other.exe").apply { writeText("game") }
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)
        val chosen = SessionPrefs.removedAddedGames(app)
        SessionPrefs.setAddedGameRemoved(app, alpha.path, false)
        AddedExes.put(app, AddedExes.Entry(alpha.path, other.path))

        assertEquals(emptyList<String>(), AddedGames.restoreFolder(app, alpha, chosen))
        AddedExes.putIfAbsent(app, AddedExes.Entry(alpha.path, File(alpha, "Alpha.exe").path, picked = false))
        assertEquals(listOf(other.path to true), AddedExes.list(app).map { it.exe to it.picked })
    }

    @Test fun aFolderBoundWhileAnotherIsBeingSavedIsKept() {
        val first = tmp.newFolder("FirstBound")
        val second = tmp.newFolder("SecondBound")
        val reading = java.util.concurrent.CountDownLatch(1)
        val slow = Thread {
            SessionPrefs.updateGameFolderBinds(app) { binds ->
                reading.countDown()
                Thread.sleep(300)
                binds + (first.path to "/first")
            }
        }.apply { start() }
        reading.await()
        AddedGames.bindFolder(app, second)
        slow.join()

        assertEquals(true, SessionPrefs.gameFolderBinds(app).map { it.first }.containsAll(listOf(first.path, second.path)))
    }

    @Test fun temporarilyUnresolvedPendingShortcutStaysPendingUntilStorageReturnsOrUserRemovesIt() {
        val storage = tmp.newFolder("PendingStorage")
        val online = File(storage, "Online").apply { mkdirs() }
        val offline = File(storage, "Offline")
        val userRemoved = File(storage, "Removed")
        File(online, "Online.exe").writeText("game")
        SessionPrefs.setGameStorage(app, storage.path, "PendingStorage")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        SessionPrefs.setAddedGameRemoved(app, userRemoved.path, true)

        val synced = ArrayList<List<String>>()
        val firstOk = AddedGames.syncRestoredShortcuts(app, listOf(offline.path, userRemoved.path), running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(false, firstOk)
        assertEquals(0, synced.size)

        val secondOk = AddedGames.syncRestoredShortcuts(app, listOf(online.path), running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(false, secondOk)
        assertEquals(listOf(listOf("Online")), synced)

        offline.mkdirs()
        File(offline, "Offline.exe").writeText("game")
        userRemoved.mkdirs()
        File(userRemoved, "Removed.exe").writeText("game")
        val thirdOk = AddedGames.syncRestoredShortcuts(app, emptyList(), running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, thirdOk)
        assertEquals(listOf(listOf("Online"), listOf("Offline")), synced)

        val fourthOk = AddedGames.syncRestoredShortcuts(app, emptyList(), running = true, mountedLibrary = storage) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, fourthOk)
        assertEquals(2, synced.size)
    }

    @Test fun restoredLibraryGameStaysPendingWhenRunningSessionMountedDifferentStorage() {
        val storageA = tmp.newFolder("StorageA")
        val storageB = tmp.newFolder("StorageB")
        val beta = File(storageB, "Beta").apply { mkdirs() }
        File(beta, "Beta.exe").writeText("game")
        SessionPrefs.setGameStorage(app, storageB.path, "StorageB")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        SessionPrefs.setAddedGameRemoved(app, beta.path, true)
        SessionPrefs.setAddedGameStartIn(app, beta.path, "/root/Games/CustomStart")

        val restored = AddedGames.restoreStorage(app, storageB.path, storageB.path)
        assertEquals(listOf(beta.path), restored)

        val synced = ArrayList<List<String>>()
        assertEquals(false, AddedGames.syncRestoredShortcuts(app, restored, running = true, mountedLibrary = storageA) { _, games ->
            synced.add(games.map { it.name })
            true
        })
        assertEquals(false, AddedGames.syncRestoredShortcuts(app, emptyList(), running = true, mountedLibrary = null) { _, games ->
            synced.add(games.map { it.name })
            true
        })
        assertEquals(0, synced.size)

        assertEquals(true, AddedGames.syncRestoredShortcuts(app, emptyList(), running = true, mountedLibrary = storageB) { _, games ->
            synced.add(games.map { it.name })
            true
        })
        assertEquals(listOf(listOf("Beta")), synced)
    }

    @Test fun exactRootRestoreRetainsRemovalRecordWhenAddedExesSaveFailsAndPreservesDescendantRestores() {
        val storage = tmp.newFolder("SaveFailStorage")
        val alpha = File(storage, "Alpha").apply { mkdirs() }
        val beta = File(alpha, "Beta").apply { mkdirs() }
        File(alpha, "Alpha.exe").writeText("game")
        File(beta, "Beta.exe").writeText("game")
        SessionPrefs.setGameStorage(app, alpha.path, "Alpha")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)
        SessionPrefs.setAddedGameRemoved(app, beta.path, true)

        val blocker = File(app.filesDir, "added-exes.json")
        blocker.delete()
        blocker.mkdirs()
        val sentinel = File(blocker, "keep")
        sentinel.writeText("x")
        try {
            val failures = ArrayList<Throwable>()
            val restored = AddedGames.restoreFolder(app, alpha) { failures.add(it) }
            assertEquals(1, failures.size)
            assertEquals(listOf(beta.path), restored)
            assertEquals(listOf(alpha.path), SessionPrefs.removedAddedGames(app))
            assertEquals(emptyList<String>(), AddedExes.list(app))

            val solo = File(storage, "Solo").apply { mkdirs() }
            File(solo, "Solo.exe").writeText("game")
            SessionPrefs.setAddedGameRemoved(app, solo.path, true)
            val addRes = AddedGames.addFolder(app, solo)
            assertEquals(0, addRes.already)
            assertEquals(emptyList<String>(), addRes.added.map { it.name })
            assertEquals(listOf(alpha.path, solo.path), SessionPrefs.removedAddedGames(app))
        } finally {
            sentinel.delete()
            blocker.delete()
        }
    }

    @Test fun addFolderOnContainerWithSeparateGamePartSubdirsAddsEachChild() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        val container = tmp.newFolder("PartContainer")
        File(container, "launcher/Alpha.exe").apply { parentFile!!.mkdirs() }.writeText("game")
        File(container, "engine/Beta.exe").apply { parentFile!!.mkdirs() }.writeText("game")

        val result = AddedGames.addFolder(app, container)
        assertEquals(listOf("engine", "launcher"), result.added.map { it.name })

        val singleWithPart = tmp.newFolder("SingleWithPart")
        File(singleWithPart, "Game.exe").writeText("game")
        File(singleWithPart, "launcher/Launcher.exe").apply { parentFile!!.mkdirs() }.writeText("launcher")
        val singleRes = AddedGames.addFolder(app, singleWithPart)
        assertEquals(listOf("SingleWithPart"), singleRes.added.map { it.name })

        val ueGame = tmp.newFolder("UeDirectBinaries")
        File(ueGame, "Engine").mkdirs()
        File(ueGame, "Binaries/Win64/UeGame.exe").apply { parentFile!!.mkdirs() }.writeText("game")
        val ueRes = AddedGames.addFolder(app, ueGame)
        assertEquals(listOf("UeDirectBinaries"), ueRes.added.map { it.name })

        val uePopulated = tmp.newFolder("UePopulatedEngine")
        File(uePopulated, "Engine/Binaries/Win64/UnrealCEFSubProcess.exe").apply { parentFile!!.mkdirs() }.writeText("cef")
        val projectExe = File(uePopulated, "Project/Binaries/Win64/Project.exe").apply { parentFile!!.mkdirs() }
        projectExe.writeText("game")
        val uePopRes = AddedGames.addFolder(app, uePopulated)
        assertEquals(listOf("UePopulatedEngine"), uePopRes.added.map { it.name })
        assertEquals(uePopulated.path, uePopRes.added.single().folder.path)
        assertEquals(projectExe.path, uePopRes.added.single().exe.path)

        val atlas = tmp.newFolder("Atlas")
        File(atlas, "bin/7za.exe").apply { parentFile!!.mkdirs() }.writeText("zip")
        val atlasExe = File(atlas, "bin/Atlas.exe").apply { parentFile!!.mkdirs() }
        atlasExe.writeText("game")
        val atlasRes = AddedGames.addFolder(app, atlas)
        assertEquals(listOf("Atlas"), atlasRes.added.map { it.name })
        assertEquals(atlasExe.path, atlasRes.added.single().exe.path)

        val atlasHuge = tmp.newFolder("AtlasHugeData")
        val dataDir = File(atlasHuge, "Data").apply { mkdirs() }
        for (i in 0 until 405) File(dataDir, "d%03d".format(i)).mkdir()
        val atlasHugeExe = File(atlasHuge, "Binaries/Win64/Atlas.exe").apply { parentFile!!.mkdirs() }
        atlasHugeExe.writeText("game")
        val atlasHugeRes = AddedGames.addFolder(app, atlasHuge)
        assertEquals(listOf("AtlasHugeData"), atlasHugeRes.added.map { it.name })
        assertEquals(atlasHugeExe.path, atlasHugeRes.added.single().exe.path)

        val ueHuge = tmp.newFolder("UeHugeEngine")
        val contentDir = File(ueHuge, "Engine/Content").apply { mkdirs() }
        for (i in 0 until 405) File(contentDir, "d%03d".format(i)).mkdir()
        val hugeExe = File(ueHuge, "Project/Binaries/Win64/Project.exe").apply { parentFile!!.mkdirs() }
        hugeExe.writeText("game")
        val ueHugeRes = AddedGames.addFolder(app, ueHuge)
        assertEquals(listOf("UeHugeEngine"), ueHugeRes.added.map { it.name })
        assertEquals(ueHuge.path, ueHugeRes.added.single().folder.path)
        assertEquals(hugeExe.path, ueHugeRes.added.single().exe.path)

        val ueStorage = tmp.newFolder("UeStorage")
        val ueRemoved = File(ueStorage, "UeRemoved").apply { mkdirs() }
        val engineHelper = File(ueRemoved, "Engine/Binaries/Win64/UnrealCEFSubProcess.exe").apply { parentFile!!.mkdirs() }
        engineHelper.writeText("cef")
        val ueRemovedExe = File(ueRemoved, "Project/Binaries/Win64/Project.exe").apply { parentFile!!.mkdirs() }
        ueRemovedExe.writeText("game")
        SessionPrefs.setGameStorage(app, ueStorage.path, "UeStorage")
        SessionPrefs.setAddedGameRemoved(app, ueRemoved.path, true)

        val restoredUe = AddedGames.addFolder(app, ueRemoved)
        assertEquals(listOf("UeRemoved"), restoredUe.added.map { it.name })
        assertEquals(ueRemovedExe.path, restoredUe.added.single().exe.path)
        val scannedUe = AddedGames.scan(app).first { it.folder.path == ueRemoved.path }
        assertEquals(ueRemovedExe.path, scannedUe.exe.path)

        AddedGames.remove(app, ueRemoved)
        SessionPrefs.setAddedGameExe(app, ueRemoved.path, engineHelper.path)
        val overridden = AddedGames.addFolder(app, ueRemoved)
        assertEquals(engineHelper.path, overridden.added.single().exe.path)
        assertEquals(engineHelper.path, AddedGames.scan(app).first { it.folder.path == ueRemoved.path }.exe.path)
    }
}
