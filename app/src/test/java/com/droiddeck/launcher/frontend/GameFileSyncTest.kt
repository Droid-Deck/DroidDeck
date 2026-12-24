package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GameFileSyncTest {
    @Test fun syncUsesFreshInstalledManifestsAndStopsWhenDisabled() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        listOf("usr/bin/gamescope", LinuxRuntime.SESSION_SCRIPT.removePrefix("/")).forEach { path ->
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AddonPack.PROOT.file(context, AddonPack.COMPLETE).apply { parentFile!!.mkdirs(); writeText("") }
        SessionPrefs.setGameStorage(context, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        val steamapps = File(root, "root/.local/share/Steam/steamapps").apply { mkdirs() }
        val manifest = File(steamapps, "appmanifest_8400.acf").apply {
            writeText("\"AppState\"\n{\n\"name\" \"Geometry Wars\"\n\"StateFlags\" \"4\"\n}")
        }
        val folder = File(context.filesDir, "exports").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        assertEquals("8400", File(folder, "Geometry Wars.steam").readText())
        assertEquals(folder.path, GameFileSync.folder(context))
        assertEquals(1, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
        val unavailable = File(steamapps.parentFile, "steamapps-unavailable")
        assertTrue(steamapps.renameTo(unavailable))
        assertThrows(IllegalStateException::class.java) { GameFileSync.syncConfigured(context) }
        assertEquals(1, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
        assertTrue(unavailable.renameTo(steamapps))
        GameFileSync.syncConfigured(context)
        assertTrue(File(folder, "Geometry Wars.steam").exists())
        assertTrue(manifest.delete())
        GameFileSync.syncConfigured(context)
        assertEquals(0, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
        GameFileSync.disable(context)
        manifest.writeText("\"name\" \"Geometry Wars\"\n\"StateFlags\" \"4\"")
        GameFileSync.syncConfigured(context)
        assertNull(GameFileSync.folder(context))
        assertFalse(File(folder, "Geometry Wars.steam").exists())
        assertEquals(0, folder.listFiles()!!.count { it.extension == GameFiles.EXTENSION })
    }

    @Test fun libraryNotCreatedYetOnPresentStorageIsEmptyNotUnavailable() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        listOf("usr/bin/gamescope", LinuxRuntime.SESSION_SCRIPT.removePrefix("/")).forEach { path ->
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AddonPack.PROOT.file(context, AddonPack.COMPLETE).apply { parentFile!!.mkdirs(); writeText("") }
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        File(root, "root/.local/share/Steam/steamapps").mkdirs()
        val volume = File(context.filesDir, "card").apply { mkdirs() }
        val library = File(volume, "steam")
        SessionPrefs.setGameStorage(context, library.path, "Card")
        val folder = File(context.filesDir, "exports-card").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        assertEquals(folder.path, GameFileSync.folder(context))
        assertFalse(library.exists())
        library.writeText("")
        GameFileSync.syncConfigured(context)
        assertTrue(library.delete())
        GameFileSync.disable(context)
    }

    @Test fun unmountedAddedGamesKeepTheirFilesWithoutStoppingTheSync() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        listOf("usr/bin/gamescope", LinuxRuntime.SESSION_SCRIPT.removePrefix("/")).forEach { path ->
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AddonPack.PROOT.file(context, AddonPack.COMPLETE).apply { parentFile!!.mkdirs(); writeText("") }
        SessionPrefs.setGameStorage(context, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        val steamapps = File(root, "root/.local/share/Steam/steamapps").apply { mkdirs() }
        val manifest = File(steamapps, "appmanifest_8400.acf").apply {
            writeText("\"AppState\"\n{\n\"name\" \"Geometry Wars\"\n\"StateFlags\" \"4\"\n}")
        }
        val card = File(context.filesDir, "old-card/Games")
        val solo = File(context.filesDir, "old-card/Solo")
        SessionPrefs.setGameFolderBinds(context, listOf(card.path to "${AddedGames.GUEST_DIR}/Games", solo.path to "${AddedGames.GUEST_DIR}/Solo"))
        val shortcuts = listOf("Card Game" to 0xC0FFEE01L, "Card Removed" to 0xC0FFEE02L, "Card Copy" to 0xC0FFEE03L, "Solo" to 0xC0FFEE04L).map { (name, appId) ->
            val dir = if (name == "Solo") solo else File(card, name)
            AddedExes.put(context, AddedExes.Entry(dir.path, File(dir, "game.exe").path))
            SessionPrefs.addedGameAppId(context, dir.path, appId)
            Library.SteamGame(0, name, null, Library.ADDED, (appId shl 32) or 0x02000000L, gameFiles = dir)
        }
        val (kept, removed, copied, single) = shortcuts
        val folder = File(context.filesDir, "exports-added").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        assertEquals(folder.path, GameFileSync.folder(context))
        assertEquals("8400", File(folder, "Geometry Wars.steam").readText())
        GameFiles.sync(context, folder, Library.launchableGames(context, strictRead = true) + shortcuts)
        shortcuts.forEach { assertEquals(it.gameIdString, File(folder, "${it.name}.steam").readText()) }
        SessionPrefs.setAddedGameRemoved(context, removed.gameFiles!!.path, true)
        assertTrue(manifest.delete())
        File(steamapps, "appmanifest_620.acf").writeText("\"AppState\"\n{\n\"name\" \"Portal 2\"\n\"StateFlags\" \"4\"\n}")
        GameFileSync.syncConfigured(context)
        assertEquals("620", File(folder, "Portal 2.steam").readText())
        assertFalse(File(folder, "Geometry Wars.steam").exists())
        assertEquals(kept.gameIdString, File(folder, "Card Game.steam").readText())
        assertEquals(copied.gameIdString, File(folder, "Card Copy.steam").readText())
        assertEquals(single.gameIdString, File(folder, "Solo.steam").readText())
        assertFalse(File(folder, "Card Removed.steam").exists())
        val copy = Library.SteamGame(0, "Card Copy", null, Library.ADDED, (0xBEEF0003L shl 32) or 0x02000000L,
            gameFiles = File(context.filesDir, "new-card/Games/Card Copy"))
        val steamCopy = Library.SteamGame(8400, "Card Game", null, "internal", gameFiles = File(context.filesDir, "steam/Card Game"))
        assertEquals(setOf(kept.gameIdString, single.gameIdString), AddedGames.unmountedShortcuts(context, listOf(copy, steamCopy)))
        assertTrue(card.mkdirs())
        assertEquals(setOf(single.gameIdString), AddedGames.unmountedShortcuts(context, emptyList()))
        assertTrue(solo.mkdirs())
        assertTrue(AddedGames.unmountedShortcuts(context, emptyList()).isEmpty())
        GameFileSync.syncConfigured(context)
        shortcuts.forEach { assertFalse(File(folder, "${it.name}.steam").exists()) }
        assertTrue(File(folder, "Portal 2.steam").isFile)
        GameFileSync.disable(context)
        shortcuts.forEach { AddedExes.drop(context, it.gameFiles!!.path) }
        SessionPrefs.setGameFolderBinds(context, emptyList())
    }

    @Test fun unavailableBindKeepsAnUnscannedGameWhoseSubdirectoryStillExists() {
        val context = RuntimeEnvironment.getApplication()
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        val bind = File(context.filesDir, "accessible-child").apply { mkdirs() }
        val game = File(bind, "Game").apply { mkdirs() }
        val nearby = File(context.filesDir, "accessible-child-other/Game").apply { mkdirs() }
        SessionPrefs.setGameFolderBinds(context, listOf(bind.path to "${AddedGames.GUEST_DIR}/test"))
        val appId = 0xC0FFEE10L
        val otherId = 0xC0FFEE11L
        for ((folder, id) in listOf(game to appId, nearby to otherId)) {
            AddedExes.put(context, AddedExes.Entry(folder.path, File(folder, "Game.exe").path))
            SessionPrefs.addedGameAppId(context, folder.path, id)
        }

        assertTrue(game.isDirectory)
        assertEquals(
            setOf(java.lang.Long.toUnsignedString((appId shl 32) or 0x02000000L)),
            AddedGames.unmountedShortcuts(context, emptyList(), canList = { it != bind }),
        )
        assertTrue(AddedGames.unmountedShortcuts(context, emptyList()).isEmpty())
    }

    @Test fun routedAddedGameKeepsItsFrontendFileAfterSteamRegeneratesRoutes() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        listOf("usr/bin/gamescope", LinuxRuntime.SESSION_SCRIPT.removePrefix("/")).forEach { path ->
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AddonPack.PROOT.file(context, AddonPack.COMPLETE).apply { parentFile!!.mkdirs(); writeText("") }
        SessionPrefs.setGameStorage(context, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        val steam = SessionPrefs.activeSteamRoot(context)
        val steamapps = File(steam, "steamapps").apply { mkdirs() }
        val native = File(steamapps, "appmanifest_8400.acf").apply {
            writeText("\"AppState\"\n{\n\"name\" \"Geometry Wars\"\n\"StateFlags\" \"4\"\n}")
        }
        val appId = 0xC0FFEE20L
        val routes = File(steam, "userdata/42/config/.droiddeck-routes.json").apply {
            parentFile!!.mkdirs()
            writeText(org.json.JSONObject().put(appId.toString(), 620).toString())
        }
        val bind = File(context.filesDir, "routed-card").apply { mkdirs() }
        val game = File(bind, "Routed Game").apply { mkdirs() }
        val exe = File(game, "Game.exe").apply { writeText("game") }
        SessionPrefs.setGameFolderBinds(context, listOf(bind.path to "${AddedGames.GUEST_DIR}/routed"))
        AddedExes.put(context, AddedExes.Entry(game.path, exe.path))
        SessionPrefs.addedGameAppId(context, game.path, appId)

        val exports = File(context.filesDir, "exports-routed").apply { mkdirs() }
        val routed = File(exports, "Routed Game.steam")
        GameFileSync.enable(context, exports)
        assertEquals("620", routed.readText())
        assertEquals("8400", File(exports, "Geometry Wars.steam").readText())

        assertTrue(bind.renameTo(File(bind.parentFile, "routed-card-detached")))
        routes.writeText("{}")
        assertTrue(native.delete())
        repeat(2) {
            GameFileSync.syncConfigured(context)
            assertEquals("620", routed.readText())
            assertFalse(File(exports, "Geometry Wars.steam").exists())
        }

        SessionPrefs.setAddedGameRemoved(context, game.path, true)
        GameFileSync.syncConfigured(context)
        assertFalse(routed.exists())
        GameFileSync.disable(context)
    }

    @Test fun seededManifestRetainsTheAddedOriginWithoutClaimingAnUnrelatedNativeInstall() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        listOf("usr/bin/gamescope", LinuxRuntime.SESSION_SCRIPT.removePrefix("/")).forEach { path ->
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AddonPack.PROOT.file(context, AddonPack.COMPLETE).apply { parentFile!!.mkdirs(); writeText("") }
        SessionPrefs.setGameStorage(context, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        val steam = SessionPrefs.activeSteamRoot(context)
        val steamapps = File(steam, "steamapps").apply { mkdirs() }
        val common = File(steamapps, "common").apply { mkdirs() }
        val bind = File(context.filesDir, "seeded-card").apply { mkdirs() }
        val guest = "${AddedGames.GUEST_DIR}/seeded"
        SessionPrefs.setGameFolderBinds(context, listOf(bind.path to guest))
        val addedId = 0xC0FFEE31L
        val unrelatedAddedId = 0xC0FFEE32L
        val imported = File(bind, "Imported Source")
        val unrelated = File(bind, "Other Source")
        for ((dir, id) in listOf(imported to addedId, unrelated to unrelatedAddedId)) {
            assertTrue(dir.mkdirs())
            val exe = File(dir, "Game.exe").apply { writeText("game") }
            AddedExes.put(context, AddedExes.Entry(dir.path, exe.path))
            SessionPrefs.addedGameAppId(context, dir.path, id)
        }
        val routes = File(steam, "userdata/42/config/.droiddeck-routes.json").apply {
            parentFile!!.mkdirs()
            writeText(org.json.JSONObject().put(addedId.toString(), 620).put(unrelatedAddedId.toString(), 440).toString())
        }
        // Steam seeds a symlink to the guest path, not to the Android host path.
        java.nio.file.Files.createSymbolicLink(File(common, "DroidDeck-620").toPath(), File("$guest/${imported.name}").toPath())
        File(common, "Native Install").mkdirs()
        fun manifest(id: Int, name: String, installDir: String) = File(steamapps, "appmanifest_$id.acf").apply {
            writeText("""
                "AppState"
                {
                    "name" "$name"
                    "StateFlags" "4"
                    "installdir" "$installDir"
                }
            """.trimIndent())
        }
        val seeded = manifest(620, "Steam Import", "DroidDeck-620")
        val native = manifest(440, "Native Install", "Native Install")
        assertEquals(setOf(620, 440), AddedGames.scan(context).map { it.steamAppId }.toSet())
        val games = Library.launchableGames(context, strictRead = true)
        assertEquals(listOf("internal"), games.filter { it.gameId == 620L }.map { it.library })
        assertEquals(listOf("internal"), games.filter { it.gameId == 440L }.map { it.library })
        val exports = File(context.filesDir, "exports-seeded").apply { mkdirs() }
        val importedExport = File(exports, "Steam Import.steam")
        val nativeExport = File(exports, "Native Install.steam")
        GameFileSync.enable(context, exports)
        assertEquals("620", importedExport.readText())
        assertEquals("440", nativeExport.readText())

        assertTrue(bind.renameTo(File(bind.parentFile, "seeded-card-detached")))
        // Sync may run before Steam has parked the now-dangling manifest.
        GameFileSync.syncConfigured(context)
        assertEquals("620", importedExport.readText())
        val parked = File(steamapps, ".droiddeck-parked").apply { mkdirs() }
        assertTrue(seeded.renameTo(File(parked, seeded.name)))
        assertTrue(native.delete())
        // Simulate an upgraded inventory: the old native export has only its numeric ID.
        // The stale route to 440 must not turn it into an export belonging to Other Source.
        val inventory = File(exports, ".droiddeck-sync.json")
        val record = org.json.JSONObject(inventory.readText())
        inventory.writeText(record.apply { getJSONObject("origins").remove(nativeExport.name) }.toString())
        GameFileSync.syncConfigured(context)
        assertEquals("620", importedExport.readText())
        assertFalse(nativeExport.exists())

        routes.writeText("{}")
        GameFileSync.syncConfigured(context)
        assertEquals("620", importedExport.readText())
        assertFalse(nativeExport.exists())

        SessionPrefs.setAddedGameRemoved(context, imported.path, true)
        GameFileSync.syncConfigured(context)
        assertFalse(importedExport.exists())
        GameFileSync.disable(context)
    }

    @Test fun libraryReadableOnlyWhenListableOrNotCreatedOnPresentParent() {
        val base = File(RuntimeEnvironment.getApplication().filesDir, "readable").apply { mkdirs() }
        assertTrue(GameFileSync.libraryReadable(File(base, "dir").apply { mkdirs() }))
        assertTrue(GameFileSync.libraryReadable(File(base, "missing")))
        assertFalse(GameFileSync.libraryReadable(File(base, "gone/steam")))
        assertFalse(GameFileSync.libraryReadable(File(base, "file").apply { writeText("") }))
    }

    private fun installedRuntime(): android.app.Application {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        listOf("usr/bin/gamescope", LinuxRuntime.SESSION_SCRIPT.removePrefix("/")).forEach { path ->
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AddonPack.PROOT.file(context, AddonPack.COMPLETE).apply { parentFile!!.mkdirs(); writeText("") }
        SessionPrefs.setAddedGamesDirs(context, emptyList())
        File(SessionPrefs.activeSteamRoot(context), "steamapps").mkdirs()
        return context
    }

    private fun install(library: File, appId: Int, name: String) = File(library, "steamapps/appmanifest_$appId.acf").apply {
        parentFile!!.mkdirs()
        writeText("\"AppState\"\n{\n\"name\" \"$name\"\n\"StateFlags\" \"4\"\n}")
    }

    @Test fun cardOutForAMomentKeepsItsFilesWhileTheRestKeepsSyncing() {
        val context = installedRuntime()
        val internal = SessionPrefs.activeSteamRoot(context)
        val card = File(context.filesDir, "momentary-card/steam")
        val onCard = install(card, 620, "Portal 2")
        install(internal, 8400, "Geometry Wars")
        SessionPrefs.setGameStorage(context, card.path, "Card")
        val folder = File(context.filesDir, "exports-momentary").apply { mkdirs() }
        assertTrue(GameFileSync.enable(context, folder).isEmpty())
        val exported = File(folder, "Portal 2.steam")
        assertEquals("620", exported.readText())

        val out = File(context.filesDir, "momentary-card-out")
        assertTrue(card.parentFile!!.renameTo(out))
        install(internal, 400, "Portal")
        for (setting in listOf("", card.path)) {
            SessionPrefs.setGameStorage(context, setting, "Card")
            GameFileSync.syncConfigured(context)
            assertEquals("620", exported.readText())
            assertEquals("400", File(folder, "Portal.steam").readText())
            assertEquals(listOf("Portal 2"), GameFileSync.skipped(context))
        }

        assertTrue(out.renameTo(card.parentFile!!))
        GameFileSync.syncConfigured(context)
        assertEquals("620", exported.readText())
        assertTrue(GameFileSync.skipped(context).isEmpty())
        assertTrue(onCard.delete())
        GameFileSync.syncConfigured(context)
        assertFalse(exported.exists())
        GameFileSync.disable(context)
    }

    @Test fun swappedCardSyncsItsGamesAndKeepsTheOldCardsFiles() {
        val context = installedRuntime()
        val old = File(context.filesDir, "first-card/steam")
        install(old, 620, "Portal 2")
        SessionPrefs.setGameStorage(context, old.path, "Card")
        val folder = File(context.filesDir, "exports-swapped").apply { mkdirs() }
        GameFileSync.enable(context, folder)

        assertTrue(old.parentFile!!.deleteRecursively())
        val new = File(context.filesDir, "second-card/steam")
        install(new, 400, "Portal")
        SessionPrefs.setGameStorage(context, new.path, "Card")
        GameFileSync.syncConfigured(context)
        assertEquals("620", File(folder, "Portal 2.steam").readText())
        assertEquals("400", File(folder, "Portal.steam").readText())
        assertEquals(listOf("Portal 2"), GameFileSync.skipped(context))
        GameFileSync.disable(context)
    }

    @Test fun inventoryWithoutLibrariesKeepsFilesOfTheMissingCard() {
        val context = installedRuntime()
        val card = File(context.filesDir, "upgraded-card/steam")
        install(card, 620, "Portal 2")
        SessionPrefs.setGameStorage(context, card.path, "Card")
        val folder = File(context.filesDir, "exports-upgraded").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        val inventory = File(folder, ".droiddeck-sync.json")
        inventory.writeText(org.json.JSONObject(inventory.readText()).apply { remove("libraries") }.toString())

        assertTrue(card.parentFile!!.deleteRecursively())
        SessionPrefs.setGameStorage(context, "", "")
        repeat(2) {
            GameFileSync.syncConfigured(context)
            assertEquals("620", File(folder, "Portal 2.steam").readText())
            assertEquals(listOf("Portal 2"), GameFileSync.skipped(context))
        }
        GameFileSync.disable(context)
    }

    @Test fun missingCardWithoutGamesNeverBlocks() {
        val context = installedRuntime()
        SessionPrefs.setGameStorage(context, "", "")
        context.getSharedPreferences("game_files", android.content.Context.MODE_PRIVATE).edit()
            .putString("storageSetting", "").putString("storagePath", File(context.filesDir, "removed-card/steam").path).apply()
        install(SessionPrefs.activeSteamRoot(context), 8400, "Geometry Wars")
        val folder = File(context.filesDir, "exports-empty-card").apply { mkdirs() }
        assertTrue(GameFileSync.enable(context, folder).isEmpty())
        assertEquals("8400", File(folder, "Geometry Wars.steam").readText())
        GameFileSync.disable(context)
    }

    @Test fun turningTheCardOffKeepsItsFilesOnlyWhileItIsOut() {
        val context = installedRuntime()
        val card = File(context.filesDir, "choice-card/steam")
        install(card, 620, "Portal 2")
        install(SessionPrefs.activeSteamRoot(context), 8400, "Geometry Wars")
        SessionPrefs.setGameStorage(context, card.path, "Card")
        val folder = File(context.filesDir, "exports-choice").apply { mkdirs() }
        val exported = File(folder, "Portal 2.steam")
        GameFileSync.enable(context, folder)

        val out = File(context.filesDir, "choice-card-out")
        assertTrue(card.parentFile!!.renameTo(out))
        SessionPrefs.setGameStorage(context, SessionPrefs.GAME_STORAGE_OFF, "")
        GameFileSync.syncConfigured(context)
        assertEquals("620", exported.readText())
        assertEquals(listOf("Portal 2"), GameFileSync.skipped(context))

        // Back in but not used: Steam no longer has the game, so its file goes until the card is chosen again.
        assertTrue(out.renameTo(card.parentFile!!))
        GameFileSync.syncConfigured(context)
        assertFalse(exported.exists())
        assertTrue(GameFileSync.skipped(context).isEmpty())
        assertEquals("8400", File(folder, "Geometry Wars.steam").readText())

        SessionPrefs.setGameStorage(context, card.path, "Card")
        GameFileSync.syncConfigured(context)
        assertEquals("620", exported.readText())
        GameFileSync.disable(context)
    }

    @Test fun theFirstCardsFilesAreCurrentAgainOnceItReplacesTheSecond() {
        val context = installedRuntime()
        val first = File(context.filesDir, "card-a/steam")
        val second = File(context.filesDir, "card-b/steam")
        install(first, 620, "Portal 2")
        SessionPrefs.setGameStorage(context, first.path, "Card")
        val folder = File(context.filesDir, "exports-two-cards").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        val out = File(context.filesDir, "card-a-out")
        assertTrue(first.parentFile!!.renameTo(out))
        install(second, 400, "Portal")
        SessionPrefs.setGameStorage(context, second.path, "Card")
        GameFileSync.syncConfigured(context)

        assertTrue(second.parentFile!!.renameTo(File(context.filesDir, "card-b-out")))
        assertTrue(out.renameTo(first.parentFile!!))
        SessionPrefs.setGameStorage(context, first.path, "Card")
        GameFileSync.syncConfigured(context)
        assertEquals("620", File(folder, "Portal 2.steam").readText())
        assertEquals("400", File(folder, "Portal.steam").readText())
        assertEquals(listOf("Portal"), GameFileSync.skipped(context))
        GameFileSync.disable(context)
    }

    @Test fun anInsertedCardWithoutGamesClearsItsFilesAndDoesNotBlock() {
        val context = installedRuntime()
        val card = File(context.filesDir, "emptied-card/steam")
        install(card, 620, "Portal 2")
        SessionPrefs.setGameStorage(context, card.path, "Card")
        val folder = File(context.filesDir, "exports-emptied").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        assertTrue(card.deleteRecursively())
        install(SessionPrefs.activeSteamRoot(context), 8400, "Geometry Wars")
        GameFileSync.syncConfigured(context)
        assertFalse(File(folder, "Portal 2.steam").exists())
        assertEquals("8400", File(folder, "Geometry Wars.steam").readText())
        assertTrue(GameFileSync.skipped(context).isEmpty())
        GameFileSync.disable(context)
    }

    /** Linux takes the read permission away; Windows has none, but refuses to read a locked file. */
    private fun <T> whileUnreadable(file: File, block: () -> T): T {
        if (file.setReadable(false) && !file.canRead()) return try { block() } finally { file.setReadable(true) }
        // Root on Linux reads everything.
        org.junit.Assume.assumeTrue(file.isFile && System.getProperty("os.name").orEmpty().startsWith("Windows"))
        return java.io.RandomAccessFile(file, "rw").use { open -> open.channel.lock().use { block() } }
    }

    private fun damagedCard(name: String, legacy: Boolean = false, damaged: (File) -> File) {
        val context = installedRuntime()
        val internal = SessionPrefs.activeSteamRoot(context)
        val card = File(context.filesDir, "$name-card/steam")
        install(card, 620, "Portal 2")
        SessionPrefs.setGameStorage(context, card.path, "Card")
        val folder = File(context.filesDir, "exports-$name").apply { mkdirs() }
        val exported = File(folder, "Portal 2.steam")
        GameFileSync.enable(context, folder)
        if (legacy) File(folder, ".droiddeck-sync.json").let { inventory ->
            inventory.writeText(org.json.JSONObject(inventory.readText()).apply { remove("libraries") }.toString())
        }
        install(internal, 400, "Portal")
        whileUnreadable(damaged(card)) {
            GameFileSync.syncConfigured(context)
            assertEquals("620", exported.readText())
            assertEquals("400", File(folder, "Portal.steam").readText())
            assertEquals(listOf("Portal 2"), GameFileSync.skipped(context))
        }
        GameFileSync.syncConfigured(context)
        assertEquals("620", exported.readText())
        assertTrue(GameFileSync.skipped(context).isEmpty())
        GameFileSync.disable(context)
    }

    @Test fun aCardWithAnUnreadableManifestKeepsItsFilesWhileTheRestSyncs() =
        damagedCard("manifest") { File(it, "steamapps/appmanifest_620.acf") }

    @Test fun aCardWithAnUnreadableLibraryKeepsItsFilesWhileTheRestSyncs() =
        damagedCard("library") { File(it, "steamapps") }

    @Test fun anInventoryWithoutLibrariesKeepsTheFilesOfAnUnreadableCard() =
        damagedCard("legacy", legacy = true) { File(it, "steamapps/appmanifest_620.acf") }

    @Test fun turningTheSyncOnSaysThatACardCannotBeRead() {
        val context = installedRuntime()
        val card = File(context.filesDir, "enable-card/steam")
        val manifest = install(card, 620, "Portal 2")
        SessionPrefs.setGameStorage(context, card.path, "Card")
        val folder = File(context.filesDir, "exports-enable").apply { mkdirs() }
        whileUnreadable(manifest) {
            assertThrows(Exception::class.java) { GameFileSync.enable(context, folder) }
        }
        assertNull(GameFileSync.folder(context))
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun anUnreadableInternalLibraryStillStopsTheSync() {
        val context = installedRuntime()
        SessionPrefs.setGameStorage(context, SessionPrefs.GAME_STORAGE_OFF, "")
        val manifest = install(SessionPrefs.activeSteamRoot(context), 8400, "Geometry Wars")
        val folder = File(context.filesDir, "exports-internal-damaged").apply { mkdirs() }
        GameFileSync.enable(context, folder)
        whileUnreadable(manifest) {
            assertThrows(Exception::class.java) { GameFileSync.syncConfigured(context) }
        }
        assertEquals("8400", File(folder, "Geometry Wars.steam").readText())
        GameFileSync.disable(context)
    }
}
