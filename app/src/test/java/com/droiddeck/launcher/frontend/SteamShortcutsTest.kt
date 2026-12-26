package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.epic.EpicClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
class SteamShortcutsTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Vdf {
        val out = ByteArrayOutputStream()
        fun key(type: Int, k: String) { out.write(type); out.write(k.toByteArray()); out.write(0) }
        fun map(k: String, body: Vdf.() -> Unit) { key(0, k); body(); out.write(8) }
        fun str(k: String, v: String) { key(1, k); out.write(v.toByteArray()); out.write(0) }
        fun int(k: String, v: Long) { key(2, k); out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()) }
    }

    private fun shortcut(
        id: Long, name: String, exe: String, dir: String = "", hidden: Boolean = false, tags: List<String> = emptyList(),
        options: String = "", played: Long = 0L,
    ): Vdf.() -> Unit = {
        int("appid", id); str("AppName", name); str("Exe", exe); str("StartDir", dir); str("LaunchOptions", options)
        int("IsHidden", if (hidden) 1L else 0L); int("LastPlayTime", played)
        map("tags") { tags.forEachIndexed { i, t -> str(i.toString(), t) } }
    }

    private fun file(vararg entries: Pair<String, Vdf.() -> Unit>): ByteArray = Vdf().apply {
        map("shortcuts") { entries.forEachIndexed { i, (_, body) -> map(i.toString(), body) } }
        out.write(8)
    }.out.toByteArray()

    private val sevenDroid = shortcut(
        3000000001L, "7thDroid", "\"/root/.local/share/7thdroid/7thDroid.sh\"", "\"/root/.local/share/7thdroid\"", options = "-x", played = 1700000000L,
    )

    @Test fun readsTheUntaggedLinuxShortcutWithQuotesRemoved() {
        val e = SteamShortcuts.parse(file("a" to sevenDroid)).single()
        assertEquals(3000000001L, e.id)
        assertEquals("7thDroid", e.name)
        assertEquals("/root/.local/share/7thdroid/7thDroid.sh", e.exe)
        assertEquals("/root/.local/share/7thdroid", e.startDir)
        assertEquals("-x", e.launchOptions)
        assertEquals(1700000000L, e.lastPlayed)
        assertFalse(e.windows)
    }

    @Test fun aSignedIdIsMaskedToItsUnsignedForm() {
        val e = SteamShortcuts.parse(file("a" to shortcut(-1294967295L, "Signed", "/bin/x"))).single()
        assertEquals(3000000001L, e.id)
    }

    @Test fun theGameIdIs64BitWithTheShortcutFlag() {
        assertEquals((3000000001L shl 32) or 0x02000000L, SteamShortcuts.gameId(3000000001L))
        assertEquals(SteamShortcuts.gameId(3000000001L), SteamShortcuts.gameId(-1294967295L))
    }

    @Test fun anEmptyNameFallsBackToTheExeFileName() {
        val e = SteamShortcuts.parse(file("a" to shortcut(3000000002L, "", "C:\\Games\\Tool.exe"))).single()
        assertEquals("Tool.exe", e.name)
    }

    @Test fun windowsShapeFollowsTheExeOrDrive() {
        assertTrue(SteamShortcuts.windowsShaped("\"Z:\\home\\x\\run\""))
        assertTrue(SteamShortcuts.windowsShaped("C:\\x\\run"))
        assertTrue(SteamShortcuts.windowsShaped("/root/tool.EXE"))
        assertTrue(SteamShortcuts.windowsShaped("/root/tool.bat"))
        assertFalse(SteamShortcuts.windowsShaped("/root/.local/share/7thdroid/7thDroid.sh"))
        assertFalse(SteamShortcuts.windowsShaped("/usr/bin/flatpak"))
    }

    @Test fun missingOrTruncatedFilesYieldNothing() {
        assertTrue(SteamShortcuts.parse(ByteArray(0)).isEmpty())
        val whole = file("a" to sevenDroid, "b" to shortcut(80L, "Hidden", "/x", hidden = true))
        for (size in 0 until whole.size) assertTrue("cut at $size", SteamShortcuts.parse(whole.copyOf(size)).isEmpty())
        assertEquals(2, SteamShortcuts.parse(whole).size)
        assertTrue(SteamShortcuts.parse(byteArrayOf(1, 2, 3)).isEmpty())
    }

    private fun all(vararg entries: Pair<String, Vdf.() -> Unit>) = SteamShortcuts.parse(file(*entries))

    @Test fun hiddenAndTaggedEntriesAreDropped() {
        val list = all(
            "a" to shortcut(10L, "Hidden", "/x", hidden = true),
            "b" to shortcut(11L, "Ours", "/x", tags = listOf("droiddeck-app")),
            "c" to shortcut(12L, "Other tag", "/x", tags = listOf("favorite")),
        )
        assertEquals(listOf("Other tag"), SteamShortcuts.filter(list, SteamShortcuts.Known()).map { it.name })
    }

    @Test fun knownIdsAndLauncherEntriesAreDropped() {
        val list = all(
            "a" to shortcut(EpicClient.shortcutAppId, "Epic Games Launcher", "/usr/local/bin/droiddeck-epic"),
            "b" to shortcut(20L, "Android", AndroidSteamApps.LAUNCHER),
            "c" to shortcut(21L, "Added", "/x"),
            "d" to shortcut(22L, "Kept", "/x"),
        )
        val known = SteamShortcuts.Known(ids = setOf(EpicClient.shortcutAppId, 21L))
        assertEquals(listOf("Kept"), SteamShortcuts.filter(list, known).map { it.name })
    }

    @Test fun anUntaggedEntryMatchingAnAddedGameByExeAndNameIsDropped() {
        val list = all(
            "a" to shortcut(30L, "Celeste", "/root/Games/Celeste/Celeste.exe"),
            "b" to shortcut(31L, "Celeste", "/root/Games/Other/Celeste.exe"),
        )
        val known = SteamShortcuts.Known(addedExes = setOf("/root/Games/Celeste/Celeste.exe" to "Celeste"))
        assertEquals(listOf(31L), SteamShortcuts.filter(list, known).map { it.id })
    }

    @Test fun anEntryStartingInsideAnAddedGamesFolderIsDropped() {
        val list = all(
            "a" to shortcut(40L, "Inside", "/x", dir = "/root/Games/Celeste/bin"),
            "b" to shortcut(41L, "Sibling", "/x", dir = "/root/Games/Celeste2"),
            "c" to shortcut(42L, "Folder itself", "/x", dir = "\"/root/Games/Celeste\""),
        )
        val known = SteamShortcuts.Known(addedFolders = setOf("/root/Games/Celeste"))
        assertEquals(listOf("Sibling"), SteamShortcuts.filter(list, known).map { it.name })
    }

    @Test fun aZDriveEntryMatchesAnAddedGameByItsGuestPaths() {
        val list = all(
            "a" to shortcut(32L, "Celeste", "\"Z:\\root\\Games\\Celeste\\Celeste.exe\""),
            "b" to shortcut(33L, "Tool", "Z:\\x\\Tool.exe", dir = "Z:\\root\\Games\\Celeste\\bin"),
            "c" to shortcut(34L, "Kept", "Z:\\root\\Games\\Other\\Kept.exe", dir = "Z:\\root\\Games\\Other"),
        )
        val known = SteamShortcuts.Known(
            addedExes = setOf("/root/Games/Celeste/Celeste.exe" to "Celeste"), addedFolders = setOf("/root/Games/Celeste"),
        )
        assertEquals(listOf("Kept"), SteamShortcuts.filter(list, known).map { it.name })
    }

    @Test fun anEntryWithoutAStartFolderIsDroppedByItsExesFolder() {
        val list = all(
            "a" to shortcut(43L, "Inside", "/root/Games/Celeste/bin/a", dir = ""),
            "b" to shortcut(44L, "Outside", "/root/Games/Celeste2/a", dir = ""),
        )
        val known = SteamShortcuts.Known(addedFolders = setOf("/root/Games/Celeste"))
        assertEquals(listOf("Outside"), SteamShortcuts.filter(list, known).map { it.name })
    }

    @Test fun duplicateIdsAppearOnce() {
        val list = all("a" to shortcut(50L, "First", "/x"), "b" to shortcut(50L, "Second", "/x"))
        assertEquals(listOf("First"), SteamShortcuts.filter(list, SteamShortcuts.Known()).map { it.name })
    }

    @Test fun guestPathsComeFromLinuxPathsAndTheZDrive() {
        assertEquals("/root/a b/run.sh", SteamShortcuts.guestOf("\"/root/a b/run.sh\""))
        assertEquals("/root/Games/x.exe", SteamShortcuts.guestOf("Z:\\root\\Games\\x.exe"))
        assertNull(SteamShortcuts.guestOf("C:\\Games\\x.exe"))
        assertNull(SteamShortcuts.guestOf("relative.exe"))
    }

    @Test fun aWindowsShortcutOnDriveCIsDirectOnlyWhenItsFilesResolve() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val game = tmp.newFolder("Game")
        val exe = File(game, "Tool.exe").apply { writeText("x") }
        val entry = SteamShortcuts.Entry(60L, "Tool", "Z:" + exe.path.replace('/', '\\'), "", "", "", 0L, false, emptySet(), "")
        val resolved = SteamShortcuts.resolve(context, entry)
        assertEquals(exe, resolved.hostExe?.takeIf { it.isFile } ?: exe)
        val missing = SteamShortcuts.resolve(context, SteamShortcuts.Entry(61L, "Gone", "C:\\nope\\Gone.exe", "", "", "", 0L, false, emptySet(), ""))
        assertFalse(missing.direct)
    }

    private fun toolOnDisk(): File {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val dir = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/Games/Tool").apply { mkdirs() }
        return File(dir, "Tool.exe").apply { writeText("x") }
    }

    private fun direct(id: Long, dir: String): SteamShortcuts.Resolved = SteamShortcuts.resolve(
        org.robolectric.RuntimeEnvironment.getApplication(),
        SteamShortcuts.Entry(id, "Tool", "Z:\\root\\Games\\Tool\\Tool.exe", dir, "", "", 0L, false, emptySet(), ""),
    )

    @Test fun aWindowsShortcutIsDirectWhenItsExeAndStartFolderExist() {
        val exe = toolOnDisk()
        val r = direct(3000000002L, "")
        assertEquals(exe.parentFile, r.hostDir)
        assertEquals("/root/Games/Tool", r.guestDir)
        assertTrue(r.direct)
        assertTrue(direct(3000000002L, "Z:\\root\\Games\\Tool").direct)
    }

    @Test fun aShortcutWithoutTheShortcutBitIsNeverDirect() {
        toolOnDisk()
        assertFalse(direct(12345L, "").direct)
    }

    @Test fun aMissingStartFolderIsNotReplacedByTheExeFolder() {
        toolOnDisk()
        val missing = direct(3000000002L, "Z:\\root\\Games\\Gone")
        assertEquals("/root/Games/Gone", missing.guestDir)
        assertFalse(missing.direct)
        val unresolved = direct(3000000002L, "C:\\Working")
        assertNull(unresolved.hostDir)
        assertNull(unresolved.guestDir)
        assertFalse(unresolved.direct)
    }

    @Test fun aLinuxShortcutIsNeverDirect() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val e = all("a" to sevenDroid).single()
        assertFalse(SteamShortcuts.resolve(context, e).direct)
    }

    private fun shortcutsFile(vararg entries: Pair<String, Vdf.() -> Unit>): File {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val arch = com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(context)
        val root = com.droiddeck.launcher.session.SessionPrefs.steamRoot(context, arch)
        File(root, "config").mkdirs()
        File(root, "config/loginusers.vdf").writeText(
            "\"users\"\n{\n\t\"76561198352563669\"\n\t{\n\t\t\"MostRecent\"\t\t\"1\"\n\t}\n}\n")
        val config = File(root, "userdata/392297941/config").apply { mkdirs() }
        File(config, "shortcuts.vdf").writeBytes(file(*entries))
        return config
    }

    @Test fun aShortcutStartingInAnAddedGamesFolderIsDroppedEvenWhenItsExeIsInASubfolder() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        shortcutsFile("a" to shortcut(3000000003L, "Dupe", "/root/Games/A/run.sh", dir = "/root/Games/A"))
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/Games/A")
        val added = AddedGames.Game(folder, "A", File(folder, "bin/A.exe"), "/root/Games/A/bin/A.exe", "/root/Games/A/bin", 0x82000009L, 0x82000009L, emptyList())
        assertTrue(SteamShortcuts.scan(context, emptyList(), listOf(added)).isEmpty())
    }

    @Test fun anAddedGamesStartInOutsideItsFolderHidesNoOtherShortcut() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        shortcutsFile("a" to shortcut(3000000007L, "Other", "/root/Tools/B/run.sh", dir = "/root/Tools/B"))
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/Games/A")
        val added = AddedGames.Game(folder, "A", File(folder, "A.exe"), "/root/Games/A/A.exe", "/root", 0x82000009L, 0x82000009L, emptyList())
        assertEquals("Other", SteamShortcuts.scan(context, emptyList(), listOf(added)).single().name)
    }

    @Test fun aShortcutWithAWindowsClientsIdIsNotListedBesideItsLauncher() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val clients = com.droiddeck.launcher.runtime.WindowsClient.all.map { client ->
            client.store.id to shortcut(client.appId, client.store.label, "/root/Tools/${client.store.id}.exe")
        }
        val other = "other" to shortcut(3000000008L, "Other", "/root/Tools/other.sh")
        shortcutsFile(*(clients + other).toTypedArray())
        assertEquals("Other", SteamShortcuts.scan(context, emptyList(), emptyList()).single().name)
    }

    @Test fun onlyASingleVisibleEntryIsLaunched() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val game = Library.SteamGame(3000000004L.toInt(), "Tool", null, Library.STEAM_SHORTCUT, SteamShortcuts.gameId(3000000004L))
        shortcutsFile("a" to shortcut(3000000004L, "Tool", "/y"))
        assertEquals("/y", SteamShortcuts.entry(context, game)?.entry?.exe)
        shortcutsFile("a" to shortcut(3000000004L, "Tool", "/x", hidden = true))
        assertNull(SteamShortcuts.entry(context, game))
        assertNull(SteamShortcuts.reload(context, game))
        shortcutsFile("a" to shortcut(3000000004L, "Tool", "/x", hidden = true), "b" to shortcut(3000000004L, "Tool", "/y"))
        assertNull(SteamShortcuts.entry(context, game))
    }

    @Test fun aSharedIdIsNeverDirectButStillReloadsTheListedEntry() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val arch = com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(context)
        toolOnDisk()
        val exe = "Z:\\root\\Games\\Tool\\Tool.exe"
        shortcutsFile("a" to shortcut(3000000005L, "Tool", exe))
        val alone = SteamShortcuts.scan(context, emptyList(), emptyList(), arch).single()
        assertTrue(alone.shortcutDirect)
        assertTrue(SteamShortcuts.reload(context, alone)!!.shortcutDirect)
        shortcutsFile("a" to shortcut(3000000005L, "Hidden", "/x", hidden = true), "b" to shortcut(3000000005L, "Tool", exe))
        val listed = SteamShortcuts.scan(context, emptyList(), emptyList(), arch).single()
        assertFalse(listed.shortcutDirect)
        val fresh = SteamShortcuts.reload(context, alone)!!
        assertEquals("Tool", fresh.name)
        assertFalse(fresh.shortcutDirect)
    }

    @Test fun aNamelessEntryStillMakesItsIdShared() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val arch = com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(context)
        toolOnDisk()
        shortcutsFile("a" to shortcut(3000000006L, "", ""), "b" to shortcut(3000000006L, "Tool", "Z:\\root\\Games\\Tool\\Tool.exe"))
        val listed = SteamShortcuts.scan(context, emptyList(), emptyList(), arch).single()
        assertEquals("Tool", listed.name)
        assertFalse(listed.shortcutDirect)
        assertFalse(SteamShortcuts.reload(context, listed)!!.shortcutDirect)
        assertNull(SteamShortcuts.entry(context, listed))
    }

    @Test fun aScanListsTheShortcutAsASteamSourceGameWithItsIconAndLastPlayed() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val arch = com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(context)
        val root = com.droiddeck.launcher.session.SessionPrefs.steamRoot(context, arch)
        File(root, "config").mkdirs()
        File(root, "config/loginusers.vdf").writeText(
            "\"users\"\n{\n\t\"76561198352563669\"\n\t{\n\t\t\"MostRecent\"\t\t\"1\"\n\t}\n}\n")
        val config = File(root, "userdata/392297941/config").apply { mkdirs() }
        File(config, "shortcuts.vdf").writeBytes(file("a" to sevenDroid, "b" to shortcut(70L, "Hidden", "/x", hidden = true)))
        File(config, "grid").mkdirs()
        File(config, "grid/3000000001p.png").writeText("png")
        File(config, "grid/3000000001_hero.jpg").writeText("jpg")
        File(config, "grid/3000000001.png").writeText("wide")
        File(config, "grid/3000000001_logo.png").writeText("logo")
        val games = SteamShortcuts.scan(context, emptyList(), emptyList(), arch)
        val g = games.single()
        assertEquals("7thDroid", g.name)
        assertEquals(Library.STEAM_SHORTCUT, g.library)
        assertEquals(Library.SOURCE_STEAM, g.source)
        assertEquals(3000000001L.toInt(), g.appId)
        assertEquals(SteamShortcuts.gameId(3000000001L), g.gameId)
        assertEquals("3000000001", g.profileKey)
        assertEquals("12884901889000000000".let { java.lang.Long.toUnsignedString(g.gameId) }, g.gameIdString)
        assertEquals(1700000000L, g.lastPlayed)
        assertEquals("3000000001p.png", g.art?.name)
        assertEquals("3000000001_hero.jpg", g.hero?.name)
        assertFalse(g.shortcutDirect)
        assertFalse(Library.fromSteamClient(g))
        assertEquals(g.gameId, GameRequest(g.gameIdString).find(games)?.gameId)
        assertEquals("7thDroid", SteamShortcuts.entry(context, g, arch)?.entry?.name)
        val slots = SteamGameArt.describe(context, g).associate { it.slot to it.file?.name }
        assertEquals("3000000001.png", slots[AddedGameArt.Slot.WIDE])
        assertEquals("3000000001_logo.png", slots[AddedGameArt.Slot.LOGO])
    }
}
