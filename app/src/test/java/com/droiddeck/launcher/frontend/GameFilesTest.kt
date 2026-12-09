package com.droiddeck.launcher.frontend

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GameFilesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val tmp = TemporaryFolder()
    private fun game(id: String = "8400", name: String = "Geometry Wars") =
        Library.SteamGame(8400, name, null, "internal", id.toULong().toLong())

    @Test fun exportsPortableFilesAndAcceptsFileUriRawPathAndContentUri() {
        val folder = tmp.newFolder()
        val file = GameFiles.export(app, folder, game("18446744073709551615", "A/B: C"))
        assertEquals("A_B_ C.steam", file.name)
        assertEquals("18446744073709551615", file.readText())
        val context = RuntimeEnvironment.getApplication()
        listOf(Uri.fromFile(file), Uri.parse(file.path)).forEach { uri ->
            assertEquals("18446744073709551615", GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, uri))?.id)
        }
        val provider = LaunchFileProvider(file)
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "frontend" })
        ShadowContentResolver.registerProviderInternal("frontend", provider)
        val uri = Uri.parse("content://frontend/document/opaque%3A42")
        assertEquals("18446744073709551615", GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, uri))?.id)
    }

    @Test fun readsIdsFromEveryFrontendFileFormat() {
        listOf("8400\n", "steam://rungameid/8400", "droiddeck://game/8400",
            "# Daijishou Player Template\n[steamappid] 8400\n", "# DST\n[steamappid] 8400\n",
            "[InternetShortcut]\r\nIconIndex=0\r\nURL=steam://rungameid/8400\r\nIconFile=C:\\steam.ico\r\n").forEach { value ->
            assertEquals(value, "8400", GameFiles.read(ByteArrayInputStream(value.toByteArray())))
        }
    }

    @Test fun rejectsCommandsMalformedIdsLargeFilesAndUnsupportedIntents() {
        listOf("", "0", "01", "-1", "18446744073709551616", "steam://rungameid/8400?x=1", "steam://run/8400",
            "8400\n8401", "droiddeck://game/8400?command=quit", "x".repeat(4097),
            "[InternetShortcut]\nURL=https://example.com/8400", "[InternetShortcut]\nURL=8400",
            "# Daijishou Player Template\n[epicappid] 8400").forEach { value ->
            assertNull(value, GameFiles.read(ByteArrayInputStream(value.toByteArray())))
        }
        val context = RuntimeEnvironment.getApplication()
        assertNull(GameFiles.readIntent(context, Intent(Intent.ACTION_SEND, Uri.parse("droiddeck://game/8400"))))
        assertNull(GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/8400.steam"))))
        assertNull(GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.parse("file://remote/game.steam"))))
        assertNull(GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.fromFile(File(tmp.root, "missing.steam")))))
        assertEquals("8400", GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.parse("droiddeck://game/8400")))?.id)
        assertEquals("8400", GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.parse("8400")))?.id)
        assertEquals("8400", GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.parse("steam://rungameid/8400")))?.id)
    }

    @Test fun storeFilesCarryTheirSourceAndTitle() {
        val context = RuntimeEnvironment.getApplication()
        val epic = File(tmp.root, "Hades II.epic").apply { writeText("17") }
        val request = GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.fromFile(epic)))!!
        assertEquals("epic", request.source)
        assertEquals("Hades II", request.title)
        val daijishou = File(tmp.root, "Portal.steamappid").apply { writeText("# Daijishou Player Template\n[steamappid] 400\n") }
        val steam = GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.fromFile(daijishou)))!!
        assertEquals(Library.SOURCE_STEAM, steam.source)
        assertEquals("400", steam.id)
    }

    @Test fun programFilesArriveAsPathsNotContents() {
        val context = RuntimeEnvironment.getApplication()
        val exe = File(tmp.newFolder("Game"), "Game.exe").apply { writeBytes(byteArrayOf(0x4d, 0x5a)) }
        val request = GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.fromFile(exe)))!!
        assertEquals(exe.canonicalFile, request.program)
        assertNull(request.id)
        val provider = LaunchFileProvider(exe)
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "frontend.files" })
        ShadowContentResolver.registerProviderInternal("frontend.files", provider)
        val shared = Uri.parse("content://frontend.files/root" + exe.canonicalPath)
        assertEquals(exe.canonicalFile, GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, shared))?.program)
        assertNull(GameFiles.readIntent(context, Intent(Intent.ACTION_VIEW, Uri.fromFile(File(exe.parentFile, "Missing.exe")))))
    }

    @Test fun exportsGameIconBeforeCapsuleAndPreservesCustomArtwork() {
        val folder = tmp.newFolder()
        val art = tmp.newFile("cover.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val icon = tmp.newFile("icon.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val game = Library.SteamGame(8400, "Geometry Wars: Retro Evolved", art, "internal", icon = icon)
        GameFiles.export(app, folder, game)
        val image = File(folder, "images/geometry-wars-retro-evolved-icon.jpg")
        assertArrayEquals(icon.readBytes(), image.readBytes())
        LibraryCache.save(RuntimeEnvironment.getApplication(), listOf(game))
        assertEquals(icon, LibraryCache.load(RuntimeEnvironment.getApplication()).single().icon)
        image.writeText("custom artwork")
        GameFiles.sync(app, folder, listOf(game))
        assertEquals("custom artwork", image.readText())
        GameFiles.sync(app, folder, emptyList())
        assertEquals("custom artwork", image.readText())
        assertEquals("8400", File(folder, GameFiles.filename(game)).readText())
        assertEquals(1, folder.listFiles { f -> f.extension == GameFiles.EXTENSION }!!.size)
        icon.delete()
        val fallback = tmp.newFolder()
        GameFiles.export(app, fallback, game)
        assertArrayEquals(art.readBytes(), File(fallback, "images/${image.name}").readBytes())
    }

    @Test fun syncAddsRenamesAndRemovesOwnedFilesAndPreservesUnrelatedAndEditedFiles() {
        val folder = tmp.newFolder()
        val unrelated = File(folder, "manual.steam").apply { writeText("1") }
        val note = File(folder, "notes.txt").apply { writeText("Keep me") }
        val first = game()
        val second = game("620", "Portal 2")
        GameFiles.sync(app, folder, listOf(first, second))
        val firstFile = File(folder, GameFiles.filename(first))
        val secondFile = File(folder, GameFiles.filename(second))
        val modified = secondFile.apply { writeText("user edit") }
        val third = game("1", "New install")
        GameFiles.sync(app, folder, listOf(first, second, third))
        assertTrue(File(folder, GameFiles.filename(third)).isFile)
        assertEquals("user edit", modified.readText())
        val renamed = game(name = "Geometry Wars: Retro Evolved")
        GameFiles.sync(app, folder, listOf(renamed))
        assertFalse(firstFile.exists())
        assertTrue(File(folder, GameFiles.filename(renamed)).isFile)
        assertEquals("user edit", modified.readText())
        GameFiles.sync(app, folder, emptyList())
        assertFalse(File(folder, GameFiles.filename(renamed)).exists())
        assertTrue(unrelated.isFile)
        assertEquals("Keep me", note.readText())
        assertEquals("user edit", modified.readText())
    }

    @Test fun legacyInventoryKeepsOnlyVanishedGamesItIsAskedToKeep() {
        val folder = tmp.newFolder()
        val steam = game()
        val second = game("620", "Portal 2")
        val shortcut = game(java.lang.Long.toUnsignedString((0xC0FFEE01L shl 32) or 0x02000000L), "Card Game")
        val dropped = game(java.lang.Long.toUnsignedString((0xC0FFEE03L shl 32) or 0x02000000L), "Card Removed")
        val moved = game(java.lang.Long.toUnsignedString((0xC0FFEE02L shl 32) or 0x02000000L), "Card Tool")
        GameFiles.sync(app, folder, listOf(steam, second, shortcut, dropped, moved))
        val inventory = File(folder, ".droiddeck-sync.json")
        inventory.writeText(JSONObject(inventory.readText()).apply { remove("origins") }.toString())
        val renamed = game("620", "Portal 2 Remastered")
        val third = game("1", "New install")
        val movedRenamed = game(moved.gameIdString, "Card Tool Deluxe")
        val keep = setOf(shortcut.gameIdString, moved.gameIdString)
        GameFiles.sync(app, folder, listOf(renamed, third, movedRenamed), unmounted = keep)
        assertFalse(File(folder, GameFiles.filename(steam)).exists())
        assertEquals(shortcut.gameIdString, File(folder, GameFiles.filename(shortcut)).readText())
        assertFalse(File(folder, GameFiles.filename(dropped)).exists())
        assertFalse(File(folder, GameFiles.filename(second)).exists())
        assertFalse(File(folder, GameFiles.filename(moved)).exists())
        assertEquals("620", File(folder, GameFiles.filename(renamed)).readText())
        assertEquals("1", File(folder, GameFiles.filename(third)).readText())
        assertEquals(moved.gameIdString, File(folder, GameFiles.filename(movedRenamed)).readText())
        GameFiles.sync(app, folder, listOf(renamed, third, movedRenamed))
        assertFalse(File(folder, GameFiles.filename(steam)).exists())
        assertFalse(File(folder, GameFiles.filename(shortcut)).exists())
        assertTrue(File(folder, GameFiles.filename(renamed)).isFile)
        assertTrue(File(folder, GameFiles.filename(third)).isFile)
        assertTrue(File(folder, GameFiles.filename(movedRenamed)).isFile)
    }

    @Test fun currentSteamImportReplacesTheShortcutEvenWhenItsBindCannotBeListed() {
        val folder = tmp.newFolder()
        val install = tmp.newFolder()
        val originalId = 0xC0FFEE01L
        val encodedId = (originalId shl 32) or 0x02000000L
        val origin = java.lang.Long.toUnsignedString(encodedId)
        com.droiddeck.launcher.session.SessionPrefs.addedGameAppId(app, install.path, originalId)
        val shortcut = Library.SteamGame(0, "Old Shortcut", null, Library.ADDED, encodedId, gameFiles = install)
        val seeded = Library.SteamGame(620, "Steam Import", null, "internal", addedShortcutOrigin = origin)
        val oldFile = File(folder, GameFiles.filename(shortcut))
        val newFile = File(folder, GameFiles.filename(seeded))

        GameFiles.sync(app, folder, listOf(shortcut))
        assertEquals(origin, oldFile.readText())

        // Neither a lingering old export nor an old shortcut still in the scan should appear beside the import.
        GameFiles.sync(app, folder, listOf(seeded), unmounted = setOf(origin))
        assertFalse(oldFile.exists())
        assertEquals("620", newFile.readText())
        GameFiles.sync(app, folder, listOf(seeded, shortcut), unmounted = setOf(origin))
        assertFalse(oldFile.exists())
        assertEquals("620", newFile.readText())

        GameFiles.sync(app, folder, emptyList(), unmounted = setOf(origin))
        assertEquals("620", newFile.readText())
    }

    @Test fun failedExportDoesNotPruneOldInventoryAndNeverOverwritesCollisions() {
        val folder = tmp.newFolder()
        val first = game()
        GameFiles.sync(app, folder, listOf(first))
        val second = game("620", "Portal 2")
        val collision = File(folder, GameFiles.filename(second)).apply { writeText("personal file") }
        val fallback = File(folder, GameFiles.filename(second, disambiguate = true)).apply { writeText("another personal file") }
        assertThrows(IllegalArgumentException::class.java) { GameFiles.sync(app, folder, listOf(second)) }
        assertEquals("personal file", collision.readText())
        assertTrue(File(folder, GameFiles.filename(first)).isFile)
        collision.delete()
        fallback.delete()
        GameFiles.sync(app, folder, listOf(second))
        assertFalse(File(folder, GameFiles.filename(first)).exists())
        assertTrue(collision.isFile)
    }

    @Test fun sanitizedNamesFitFilesystemLimitsAndDoNotEscapeFolder() {
        val folder = tmp.newFolder()
        val games = listOf(game(name = "../.."), game(name = "🎮".repeat(200)), game(name = "\u0000\n"))
        games.forEach { game ->
            val file = GameFiles.export(app, folder, game)
            assertEquals(folder.canonicalFile, file.canonicalFile.parentFile)
            assertTrue(file.name.toByteArray().size < 255)
        }
    }

    @Test fun longTitlesKeepTheirEndingAndStayApart() {
        val folder = tmp.newFolder()
        val first = game("32370", "STAR WARS™ Knights of the Old Republic™")
        val second = game("208580", "STAR WARS™ Knights of the Old Republic™ II - The Sith Lords™")
        assertEquals("STAR WARS™ Knights of the Old Republic™ II - The Sith Lords™.steam", GameFiles.filename(second))
        GameFiles.sync(app, folder, listOf(first, second))
        GameFiles.sync(app, folder, listOf(first, second))
        assertEquals("32370", File(folder, "STAR WARS™ Knights of the Old Republic™.steam").readText())
        assertEquals("208580", File(folder, "STAR WARS™ Knights of the Old Republic™ II - The Sith Lords™.steam").readText())
        assertEquals(2, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
        assertEquals("a".repeat(200) + ".steam", GameFiles.filename(game(name = "a".repeat(300))))
        assertEquals("a".repeat(199) + ".steam", GameFiles.filename(game(name = "a".repeat(199) + " b")))
        assertEquals("Game.steam", GameFiles.filename(game(name = " . ")))
        assertEquals("Game.steam", GameFiles.filename(game(name = "Game . .")))
        assertEquals("a".repeat(197) + ".steam", GameFiles.filename(game(name = "a".repeat(197) + " . b")))
    }

    @Test fun refusesSymlinksLeavingTheExportFolder() {
        val folder = tmp.newFolder()
        val outside = tmp.newFile()
        outside.writeText("8400")
        java.nio.file.Files.createSymbolicLink(File(folder, GameFiles.filename(game())).toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { GameFiles.export(app, folder, game()) }
        assertEquals("8400", outside.readText())
    }

    @Test fun caseOnlyRenameKeepsTheLiveExportOnCaseInsensitiveStorage() {
        val folder = tmp.newFolder()
        val first = game(name = "Game")
        val renamed = game(name = "GAME")
        GameFiles.sync(app, folder, listOf(first))
        GameFiles.sync(app, folder, listOf(renamed))
        val file = File(folder, GameFiles.filename(renamed))
        assertTrue(file.isFile)
        assertEquals("8400", file.inputStream().use(GameFiles::read))
        assertEquals(1, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
        GameFiles.sync(app, folder, emptyList())
        assertFalse(file.exists())
    }

    @Test fun unrelatedInventoryIsPreserved() {
        val folder = tmp.newFolder()
        val inventory = File(folder, ".droiddeck-sync.json").apply { writeText("{}") }
        assertThrows(IllegalArgumentException::class.java) { GameFiles.sync(app, folder, listOf(game())) }
        assertEquals("{}", inventory.readText())
        assertEquals(0, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
    }

    @Test fun steamExportContainsOnlyIdForSteamAndAddedGames() {
        val folder = tmp.newFolder()
        val file = GameFiles.export(app, folder, game("620", "Portal 2"))
        assertEquals("Portal 2.steam", file.name)
        assertEquals("620", file.readText())
        assertEquals("620", GameFiles.readIntent(RuntimeEnvironment.getApplication(), Intent(Intent.ACTION_VIEW, Uri.fromFile(file)))?.id)
        val added = Library.SteamGame(1, "Added Game", null, Library.ADDED, -1L)
        val addedFile = GameFiles.export(app, folder, added)
        assertEquals("Added Game.steam", addedFile.name)
        assertEquals("18446744073709551615", addedFile.readText())
    }

    @Test fun storeGamesExportUnderTheirStoreExtensionAndLaunchBack() {
        val folder = tmp.newFolder()
        val forza = Library.SteamGame(1, "Forza Horizon 5", null, Library.ADDED, -7L, source = "xbox", storeId = "9NKX70BBCDRN")
        val steam = File(folder, "Forza Horizon 5.steam").apply { writeText(forza.gameIdString) }
        File(folder, ".droiddeck-sync.json").writeText(
            """{"format":"droiddeck-game-files-v1","games":{"Forza Horizon 5.steam":"${forza.gameIdString}"}}""")
        GameFiles.sync(app, folder, listOf(forza))
        val file = File(folder, "Forza Horizon 5.xbox")
        assertEquals(forza.gameIdString, file.readText())
        assertFalse(steam.exists())
        val request = GameFiles.readIntent(RuntimeEnvironment.getApplication(), Intent(Intent.ACTION_VIEW, Uri.fromFile(file)))!!
        assertEquals("xbox", request.source)
        assertSame(forza, request.find(listOf(game("620", "Portal 2"), forza)))
        listOf("ubisoft", "ea", "rockstar", "battlenet", "itch", "gamejolt", "epic", "gog", "amazon").forEach { store ->
            val game = Library.SteamGame(1, "Game", null, Library.ADDED, -8L, source = store)
            assertEquals("Game.$store", GameFiles.filename(game))
        }
    }

    @Test fun steamSyncDisambiguatesTitlesAndPreservesEditedAndForeignFiles() {
        val folder = tmp.newFolder()
        val first = game("620", "A/B")
        val second = game("8400", "A:B")
        val foreign = File(folder, "Existing.steam").apply { writeText("1") }
        val existing = game("1", "Existing")
        GameFiles.sync(app, folder, listOf(first, second, existing))
        val owned = File(folder, "A_B (620).steam")
        assertEquals("620", owned.readText())
        assertEquals("8400", File(folder, "A_B (8400).steam").readText())
        owned.writeText("user edit")
        GameFiles.sync(app, folder, listOf(first, second, existing))
        assertEquals("user edit", owned.readText())
        GameFiles.sync(app, folder, emptyList())
        assertEquals("user edit", owned.readText())
        assertEquals("1", foreign.readText())
        assertFalse(File(folder, "A_B (8400).steam").exists())
    }

    @Test fun steamCollisionFallbackDoesNotClaimAnExistingFile() {
        val folder = tmp.newFolder()
        val collision = File(folder, "Geometry Wars.steam").apply { writeText("other file") }
        val existing = File(folder, "Geometry Wars (8400).steam").apply { writeText("8400") }
        GameFiles.sync(app, folder, listOf(game()))
        GameFiles.sync(app, folder, emptyList())
        assertEquals("other file", collision.readText())
        assertEquals("8400", existing.readText())
        existing.writeText("another file")
        assertThrows(IllegalArgumentException::class.java) {
            GameFiles.sync(app, folder, listOf(game()))
        }
        assertEquals("another file", existing.readText())
    }

    private class LaunchFileProvider(private val file: File) : ContentProvider() {
        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
