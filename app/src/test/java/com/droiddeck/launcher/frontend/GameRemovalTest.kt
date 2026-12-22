package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GameRemovalTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var apps: File

    @Before fun setUp() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setSteamClientArch(app, "arm64")
        apps = File(SessionPrefs.steamRoot(app, "arm64"), "steamapps").apply { mkdirs() }
    }

    private fun manifest(appId: Int, name: String, dir: String) =
        File(apps, "appmanifest_$appId.acf").apply {
            writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"$appId\"\n\t\"name\"\t\t\"$name\"\n\t\"StateFlags\"\t\t\"4\"\n\t\"installdir\"\t\t\"$dir\"\n}\n")
        }

    @Test fun aGameWhoseFilesWereDeletedCanStillBeRemoved() {
        val acf = manifest(17470, "Example", "Example")
        val partial = File(apps, "downloading/17470").apply { mkdirs() }
        File(partial, "chunk").writeText("x")
        val game = Library.steamGames(app, arch = "arm64").single()
        assertNull(game.gameFiles)

        val target = requireNotNull(GameRemoval.steamFiles(game))
        assertNull(target.dir)
        assertEquals(acf, target.manifest)
        assertTrue(GameRemoval.delete(target))
        assertFalse(acf.exists())
        assertFalse(partial.exists())
        assertEquals(emptyList<Library.SteamGame>(), Library.steamGames(app, arch = "arm64"))
    }

    @Test fun anInstalledGameStillRemovesItsFolder() {
        val acf = manifest(440, "Installed", "Installed")
        val folder = File(apps, "common/Installed").apply { mkdirs() }
        File(folder, "game.exe").writeText("x")
        val game = Library.steamGames(app, arch = "arm64").single()
        assertEquals(folder, game.gameFiles)

        val target = requireNotNull(GameRemoval.steamFiles(game))
        assertEquals(folder, target.dir)
        assertTrue(GameRemoval.delete(target))
        assertFalse(folder.exists())
        assertFalse(acf.exists())
    }

    @Test fun aRowWithoutFilesOrManifestOffersNoRemoval() {
        assertNull(GameRemoval.steamFiles(Library.SteamGame(17470, "Example", null, "steam")))
        val other = manifest(570, "Other", "Other")
        assertNull(GameRemoval.steamFiles(Library.SteamGame(17470, "Example", null, "steam", manifest = other)))
        assertTrue(other.exists())
    }

    @Test fun aSeededImportOfAnAddedGameOffersNoRemoval() {
        val appId = 400
        val acf = manifest(appId, "Added", "DroidDeck-$appId")
        val link = File(apps, "common/DroidDeck-$appId")
        link.parentFile!!.mkdirs()
        java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get("/guest/games/Added"))
        val game = Library.steamGames(app, arch = "arm64").single()
        assertNull(game.gameFiles)

        assertNull(GameRemoval.steamFiles(game))
        assertTrue(acf.exists())
        assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
    }
}
