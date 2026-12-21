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
        val firstOk = AddedGames.syncRestoredShortcuts(app, restored, running = true) { _, games ->
            synced.add(games.map { it.name })
            false
        }
        assertEquals(false, firstOk)
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })

        val retryRestored = AddedGames.restoreStorage(app, storage.path, storage.path)
        assertEquals(emptyList<String>(), retryRestored)
        val secondOk = AddedGames.syncRestoredShortcuts(app, retryRestored, running = true) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, secondOk)
        assertEquals(listOf(listOf("Alpha"), listOf("Alpha")), synced)

        val thirdOk = AddedGames.syncRestoredShortcuts(app, emptyList(), running = true) { _, games ->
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
        // Storage disconnected: exact-root folder is temporarily missing
        SessionPrefs.setGameStorage(app, alpha.path, "Alpha")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
        SessionPrefs.setAddedGameRemoved(app, alpha.path, true)

        assertEquals(emptyList<String>(), AddedGames.restoreFolder(app, alpha))
        assertEquals(listOf(alpha.path), SessionPrefs.removedAddedGames(app))
        assertEquals(emptyList<String>(), AddedExes.list(app))

        // Storage reconnects: re-selecting the exact-root folder now saves AddedExes and restores the game
        alpha.mkdirs()
        File(alpha, "Alpha.exe").writeText("game")
        assertEquals(listOf(alpha.path), AddedGames.restoreFolder(app, alpha))
        assertEquals(emptyList<String>(), SessionPrefs.removedAddedGames(app))
        assertEquals(listOf(alpha.path), AddedExes.list(app).map { it.folder })
        assertEquals(listOf("Alpha"), AddedGames.scan(app).map { it.name })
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
        // Only offline + userRemoved pending: userRemoved is dropped, offline stays pending
        val firstOk = AddedGames.syncRestoredShortcuts(app, listOf(offline.path, userRemoved.path), running = true) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(false, firstOk)
        assertEquals(0, synced.size)

        // Adding online succeeds for online, but keeps offline pending (returns false)
        val secondOk = AddedGames.syncRestoredShortcuts(app, listOf(online.path), running = true) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(false, secondOk)
        assertEquals(listOf(listOf("Online")), synced)

        // Storage reconnects for offline: next sync resolves and clears offline without re-syncing online or userRemoved
        offline.mkdirs()
        File(offline, "Offline.exe").writeText("game")
        userRemoved.mkdirs()
        File(userRemoved, "Removed.exe").writeText("game")
        val thirdOk = AddedGames.syncRestoredShortcuts(app, emptyList(), running = true) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, thirdOk)
        assertEquals(listOf(listOf("Online"), listOf("Offline")), synced)

        // Queue is now empty
        val fourthOk = AddedGames.syncRestoredShortcuts(app, emptyList(), running = true) { _, games ->
            synced.add(games.map { it.name })
            true
        }
        assertEquals(true, fourthOk)
        assertEquals(2, synced.size)
    }
}
