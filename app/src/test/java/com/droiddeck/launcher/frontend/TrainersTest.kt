package com.droiddeck.launcher.frontend

import android.os.Environment
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TrainersTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val tmp = TemporaryFolder()

    private fun exe(rel: String): File =
        File(Environment.getExternalStorageDirectory(), rel).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(16)) }

    @Before fun noGamesFolders() {
        AddedGamesPublisher.now = true
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(app, emptyList())
    }

    private fun added(exe: File): AddedGames.Game = (AddedGames.addExe(app, exe) as AddedGames.AddResult.Added).game

    @Test fun trainersKeepTheirOrderAndSettings() {
        val game = added(exe("Games/Game/Game.exe"))
        val folder = game.folder.path
        val one = exe("Games/Game/trainer/One.exe")
        val two = exe("Games/Game/trainer/Two.exe")

        var trainers = Trainers.add(emptyList(), one)
        trainers = Trainers.add(Trainers.add(trainers, two), one)
        assertEquals(listOf(one.path, two.path), trainers.map { it.exe })
        trainers = trainers.map { if (it.exe == two.path) it.with(args = "-hotkeys", delay = 25, enabled = false) else it }
        Trainers.save(app, folder, trainers)

        val loaded = Trainers.load(app, folder)
        assertEquals(listOf(one.path, two.path), loaded.map { it.exe })
        assertEquals("-hotkeys", loaded[1].args)
        assertEquals(25, loaded[1].delay)
        assertFalse(loaded[1].enabled)

        val moved = Trainers.move(loaded, 1, 0)
        assertEquals(listOf(two.path, one.path), moved.map { it.exe })
        assertEquals(listOf(two.path, one.path), Trainers.move(moved, 0, -1).map { it.exe })
    }

    @Test fun quickEditsBuildOnEachOther() {
        var trainers = listOf(Trainers.Trainer("/g/One.exe"), Trainers.Trainer("/g/Two.exe"))
        fun edit(change: (List<Trainers.Trainer>) -> List<Trainers.Trainer>) {
            trainers = change(trainers)
            AddedGameEdits.setTrainers(app, "/g", trainers)
        }
        edit { list -> list.map { if (it.exe == "/g/One.exe") it.with(enabled = false) else it } }
        edit { Trainers.move(it, 0, 1) }
        edit { Trainers.add(it, File("/g/Three.exe")) }
        val reopened = Trainers.load(app, "/g")
        assertEquals(listOf("/g/Two.exe", "/g/One.exe", "/g/Three.exe"), reopened.map { it.exe })
        assertEquals(listOf(true, false, true), reopened.map { it.enabled })
    }

    @Test fun aTrainerTheGameFolderCannotReachIsNotAdded() {
        added(exe("Games/Game/Game.exe"))
        val outside = File(tmp.newFolder("outside"), "Trainer.exe").apply { writeBytes(ByteArray(16)) }
        assertFalse(Trainers.usable(app, outside))
        assertTrue(Trainers.usable(app, exe("Games/Game/Trainer.exe")))
    }

    @Test fun onlyEnabledTrainersJoinTheGamesPrefixInOrder() {
        val game = added(exe("Games/Game/Game.exe"))
        val folder = game.folder.path
        val trainer = exe("Games/Game/Trainer.exe")
        Trainers.save(
            app, folder,
            Trainers.add(emptyList(), trainer).map { it.with(args = "/silent", delay = 5) },
        )

        val entries = Trainers.entries(app, game)
        assertEquals(1, entries.size)
        assertEquals("/root/Storage/Games/Game/Trainer.exe", entries[0].exe)
        assertEquals("/silent", entries[0].args)
        assertEquals(5, entries[0].delay)
        assertEquals(game.appId, entries[0].appId)
        assertEquals(game.guestDir, entries[0].dir)

        val file = File(tmp.newFolder("session"), "trainers.json")
        assertTrue(Trainers.write(file, entries))
        val written = JSONArray(file.readText()).getJSONObject(0)
        assertEquals("/root/Storage/Games/Game/Trainer.exe", written.getString("exe"))
        assertEquals(game.appId, written.getLong("app"))

        Trainers.save(app, folder, Trainers.load(app, folder).map { it.with(enabled = false) })
        assertFalse(Trainers.write(file, Trainers.entries(app, game)))
        assertFalse(file.exists())
    }

    @Test fun theGamesOwnProgramIsWatchedNotTheStoreScript() {
        val game = added(exe("Games/Game/Game.exe"))
        val store = AddedGames.Game(game.folder, game.name, game.exe, "/root/Storage/Games/Game/.droiddeck-launch.bat",
            game.guestDir, game.appId, game.gameId, game.candidates)
        assertEquals("/root/Storage/Games/Game/Game.exe", Trainers.gameExe(app, store))
    }

    @Test fun trainersInTheGameFolderMoveWithIt() {
        val list = """[{"exe":"/a/Game/Trainer.exe","args":"-x","delay":7},{"exe":"/a/Game 2/Other.exe","enabled":false}]"""
        val key = "addedTrainers:/a/Game"
        val moved = SessionPrefs.movedAddedGame(mapOf(key to list), "/a/Game", "/b/Game").getValue(key)
        assertEquals("addedTrainers:/b/Game", moved.first)
        SessionPrefs.setAddedGameTrainers(app, "/b/Game", moved.second as String)
        val loaded = Trainers.load(app, "/b/Game")
        assertEquals(listOf("/b/Game/Trainer.exe", "/a/Game 2/Other.exe"), loaded.map { it.exe })
        assertEquals("-x", loaded[0].args)
        assertEquals(7, loaded[0].delay)
        assertFalse(loaded[1].enabled)
    }

    @Test fun aSteamSessionFindsItsAddedGame() {
        val game = added(exe("Games/Game/Game.exe"))
        val id = java.lang.Long.toUnsignedString(game.gameId)
        assertEquals(game.folder.path, com.droiddeck.launcher.session.NoSteamLaunch.currentGame(app, "steam", id, emptyList())?.folder?.path)
        assertEquals(null, com.droiddeck.launcher.session.NoSteamLaunch.currentGame(app, "steam", "620", emptyList()))
        val shortcut = com.droiddeck.launcher.session.NoSteamLaunch.settingsId(game)
        assertEquals(game.folder.path,
            com.droiddeck.launcher.session.NoSteamLaunch.currentGame(app, "steam", null, emptyList(), shortcut)?.folder?.path)
    }

    @Test fun onlyTheFoldersOfEnabledTrainersAreNeeded() {
        Trainers.save(app, "/a/Game", listOf(Trainers.Trainer("/t/One.exe"), Trainers.Trainer("/t/Two.exe"), Trainers.Trainer("/u/Off.exe", enabled = false)))
        assertEquals(listOf("/t"), Trainers.folders(app).map { it.path })
    }
}
