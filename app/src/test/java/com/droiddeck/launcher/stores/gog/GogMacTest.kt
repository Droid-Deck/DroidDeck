package com.droiddeck.launcher.stores.gog

import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.stores.CloudSavePaths
import com.droiddeck.launcher.stores.SteamLiveShortcuts
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GogMacTest {
    @get:Rule val temporary = TemporaryFolder()

    private val id = "1423049311"
    private val excerpt by lazy { JSONObject(javaClass.getResource("/gog/cyberpunk-macos-excerpt.json")!!.readText()) }
    private val builds by lazy { JSONObject().put("items", JSONArray(excerpt.getJSONArray("windows").objects() + excerpt.getJSONArray("osx").objects())) }
    private val build by lazy { GogBuild.select(builds, os = GogMac.OS)!! }

    private fun metadata(url: String, @Suppress("UNUSED_PARAMETER") token: String?): JSONObject =
        if (url == build.link) JSONObject(excerpt.getJSONObject("manifest").toString())
        else JSONObject(excerpt.getJSONObject("depots").getJSONObject(url.substringAfterLast('/')).toString())

    private fun thin(cpu: Int) = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putInt(0xFEEDFACF.toInt()).putInt(cpu).array()
    private fun universal(vararg cpus: Int) = ByteBuffer.allocate(8 + 20 * cpus.size).putInt(0xCAFEBABE.toInt()).putInt(cpus.size)
        .apply { cpus.forEach { putInt(it); repeat(4) { putInt(0) } } }.array()
    private fun plist(name: String) = "<?xml version=\"1.0\"?><plist><dict><key>CFBundleExecutable</key>\n\t<string>$name</string></dict></plist>".toByteArray()

    private fun probe(program: ByteArray, owned: Set<String> = emptySet(), read: MutableList<String> = ArrayList()) =
        GogMac.probe(id, build, "unused", ownership = { owned }, metadata = ::metadata) { _, file ->
            file.getString("path").let { path -> read.add(path); if (path.endsWith("Info.plist")) plist("Cyberpunk2077") else program }
        }

    @Test fun eachSystemHasItsOwnBuilds() {
        assertEquals("2.51_macOS", build.version)
        assertNotEquals(build.id, GogBuild.select(builds)!!.id)
        assertNull(GogBuild.select(builds, pinned = build.id))
        assertNull(GogBuild.select(JSONObject().put("items", excerpt.getJSONArray("windows")), os = GogMac.OS))
    }

    @Test fun theProgramsFirstBytesDecideBeforeAnythingIsDownloaded() {
        val read = ArrayList<String>()
        val usable = GogMac.usable(probe(universal(X86, ARM), read = read))!!
        assertEquals(listOf("Cyberpunk2077.app/Contents/Info.plist", "Cyberpunk2077.app/Contents/MacOS/Cyberpunk2077"), read)
        assertEquals(build.id, usable.id)
        assertNull(GogMac.usable(probe(thin(X86))))
        assertNull(GogMac.usable(GogMac.probe(id, null, "unused")))
    }

    @Test fun theSizeCountsTheChosenLanguageAndOwnedAddOns() {
        val base = 65681717152L + 3596L
        val usable = GogMac.usable(probe(thin(ARM)))!!
        assertEquals(base, usable.installedBytes("en-US"))
        assertTrue(usable.downloadBytes("en-US") < base)
        assertEquals(65681717152L + 5234630656L + 3628L, usable.installedBytes("de-DE"))
        assertEquals(base + 14194855852L + 1333L, GogMac.usable(probe(thin(ARM), setOf("1256837418")))!!.installedBytes("en-US"))
    }

    @Test fun programsAreMarkedExecutable() {
        val record = GogContent.snapshot(GogInstallRecord(id, "depot", os = GogMac.OS), build, "unused", ownership = { emptySet() }, metadata = ::metadata)
        assertEquals(listOf("Cyberpunk2077.app/Contents/MacOS/Cyberpunk2077"), record.files.objects().filter { it.optBoolean("executable") }.map { it.getString("path") })
        assertTrue(record.isMac)
        assertTrue(GogInstallRecord.parse(record.json())!!.isMac)
    }

    @Test fun recordsWithoutASystemAreWindows() {
        val old = GogInstallRecord("1", "depot").json().apply { remove("os") }
        assertEquals(GogInstallRecord.WINDOWS, GogInstallRecord.parse(old)!!.os)
        val sidecar = StoreGameSidecar(Store.GOG, "1", "Game", exe = "game.exe")
        assertFalse(GogInstallRecord.migrate(temporary.newFolder(), sidecar).isMac)
        assertTrue(GogInstallRecord.migrate(temporary.newFolder(), sidecar.copy(extra = mapOf(StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC))).isMac)
    }

    @Test fun onlyArm64ProgramsCount() {
        assertTrue(GogMac.hasArm64(thin(ARM)))
        assertTrue(GogMac.hasArm64(universal(X86, ARM)))
        assertFalse(GogMac.hasArm64(universal(X86, 7)))
        assertFalse(GogMac.hasArm64("#!/bin/sh\nexec ./game".toByteArray()))
        assertFalse(GogMac.hasArm64(ByteArray(0)))
    }

    @Test fun theProgramsNameIsReadFromBothPlistFormats() {
        assertEquals("Heroes & Dragons", GogMac.executableName(plist("Heroes &amp; Dragons")))
        assertEquals("Game", GogMac.executableName(binaryPlist("CFBundleName" to "Other", "CFBundleExecutable" to "Game")))
        assertEquals("Żółw", GogMac.executableName(binaryPlist("CFBundleExecutable" to "Żółw")))
        assertNull(GogMac.executableName(plist("../../bin/sh")))
        assertNull(GogMac.executableName("bplist00 broken".toByteArray()))
    }

    @Test fun theGameIsPickedAmongSeveralBundles() {
        val bundles = listOf("Launcher.app", "KSP.app")
        assertEquals("KSP.app", GogMac.mainBundle(bundles, null, "Kerbal Space Program"))
        val info = JSONObject("""{"playTasks":[{"category":"game","isPrimary":true,"path":"Launcher.app"}]}""")
        assertEquals("Launcher.app", GogMac.mainBundle(bundles, info, "KSP"))
        assertNull(GogMac.mainBundle(emptyList(), info, "KSP"))
        val tool = JSONObject("""{"playTasks":[{"category":"launcher","path":"Launcher.app"}]}""")
        assertEquals("KSP.app", GogMac.mainBundle(bundles, tool, "KSP"))
        val primary = JSONObject("""{"playTasks":[{"category":"game","path":"KSP.app"},{"category":"launcher","isPrimary":true,"path":"Launcher.app"}]}""")
        assertEquals("Launcher.app", GogMac.mainBundle(bundles, primary, "KSP"))
    }

    @Test fun aSwitchTakesOnlyTheBuildThatWasChecked() {
        assertEquals(build.id, GogMaintenance.switchBuild(builds, GogMac.OS, build.id, "")!!.id)
        assertNull(GogMaintenance.switchBuild(builds, GogMac.OS, "gone", ""))
        val windows = GogBuild.select(builds)!!
        assertEquals(windows.id, GogMaintenance.switchBuild(builds, GogInstallRecord.WINDOWS, null, "gone")!!.id)
    }

    @Test fun theInstalledGameStartsTheBundleThatWasProbed() {
        val folder = temporary.newFolder()
        for (name in listOf("LongGame", "Map")) {
            File(folder, "$name.app/Contents/MacOS").mkdirs()
            File(folder, "$name.app/Contents/Info.plist").writeBytes(plist(name))
            File(folder, "$name.app/Contents/MacOS/$name").writeBytes(thin(ARM))
        }
        assertEquals("LongGame.app/Contents/MacOS/LongGame", GogMac.launch(folder, "1", "Long Game Deluxe", "LongGame")?.path)
    }

    @Test fun aBuildThatIsTheInsideOfABundleGetsItsFolder() {
        val inside = listOf("Contents/Info.plist", "Contents/MacOS/factorio")
        assertEquals("Factorio.app/", GogMac.bundleFolder(inside, "Factorio.app"))
        assertEquals("Game.app/", GogMac.bundleFolder(inside, ""))
        assertEquals("Odd.app/", GogMac.bundleFolder(inside, "../Odd"))
        assertEquals("", GogMac.bundleFolder(listOf("Game.app/Contents/Info.plist"), "Game"))
    }

    @Test fun linksBecomeCopiesAndNeverLeaveTheInstallation() {
        val files = JSONArray()
        fun file(path: String, directory: Boolean = false) = files.put(JSONObject().put("path", path).put("directory", directory))
        file("A.framework/Versions/A/A"); file("A.framework/Versions/A/Resources/Info.plist")
        GogMac.expandLinks(files, mapOf(
            "A.framework/Versions/Current" to "A", "A.framework/A" to "Versions/Current/A", "A.framework/Resources" to "Versions/Current/Resources",
            "out" to "../../etc/passwd", "root" to "/etc/passwd", "gone" to "missing", "loop1" to "loop2", "loop2" to "loop1", "A.framework/Versions/A/self" to "."))
        assertEquals(setOf("A.framework/Versions/A/A", "A.framework/Versions/A/Resources/Info.plist", "A.framework/Versions/Current/A",
            "A.framework/Versions/Current/Resources/Info.plist", "A.framework/A", "A.framework/Resources/Info.plist"), files.objects().map { it.getString("path") }.toSet())
        assertEquals("A.framework/Versions/A/A", files.getJSONObject(0).getString("path"))
    }

    @Test fun theInstalledProgramAndItsArgumentsAreFound() {
        val folder = temporary.newFolder()
        assertNull(GogMac.launch(folder, "7", "Game"))
        File(folder, "Game.app/Contents/MacOS").mkdirs()
        File(folder, "Game.app/Contents/Info.plist").writeBytes(plist("Game"))
        assertNull(GogMac.launch(folder, "7", "Game"))
        File(folder, "Game.app/Contents/MacOS/Game").writeText("")
        assertEquals("Game.app/Contents/MacOS/Game", GogMac.launch(folder, "7", "Game")!!.path)
        assertEquals(folder, GogMac.installRoot(folder, "7"))
        File(folder, "Game.app/Contents/Resources").mkdirs()
        File(folder, "Game.app/Contents/Resources/goggame-7.info").writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"Game.app","arguments":"-a \"b c\""}]}""")
        assertEquals(listOf("-a", "b c"), GogMac.launch(folder, "7", "Game")!!.args.toList())
        assertEquals(File(folder, "Game.app"), GogMac.installRoot(folder, "7"))
    }

    @Test fun removingTheOldBuildKeepsWhatTheNewOneUses() {
        fun files(vararg entries: Pair<String, String>) = JSONArray(entries.map { (path, md5) ->
            JSONObject().put("path", path).put("chunks", JSONArray().put(JSONObject().put("md5", md5).put("size", 1))) })
        val old = files("game.exe" to "1", "data/shared.pak" to "2", "data/same.txt" to "3", "Readme.txt" to "4")
        val new = files("Game.app/Contents/MacOS/Game" to "5", "Game.app/shared.pak" to "2", "data/same.txt" to "6", "README.txt" to "7")
        assertEquals(listOf("game.exe", "Readme.txt"), GogMaintenance.removable(old, new).map { it.getString("path") })
        assertTrue(GogMaintenance.differOnlyByCase(old, new))
        assertFalse(GogMaintenance.differOnlyByCase(old, files("Data2/x" to "1", "data/new" to "2")))
        assertTrue(GogMaintenance.differOnlyByCase(old, files("Data/x" to "1")))
        assertEquals(6, GogMaintenance.withFilesOf(old, files("GAME.exe" to "9", "added" to "9")).length())

        val folder = temporary.newFolder()
        File(folder, "data/kept").mkdirs(); File(folder, "data/kept/player.sav").writeText("x"); File(folder, "empty/deep").mkdirs()
        GogMaintenance.pruneFolders(folder, files("data/kept/old.bin" to "1", "empty/deep/a" to "2"))
        assertTrue(File(folder, "data/kept/player.sav").isFile)
        assertFalse(File(folder, "empty").exists())
    }

    @Test fun aFileThePlayerChangedOutlivesTheOldBuild() {
        val folder = temporary.newFolder()
        fun entry(name: String, shipped: String) = JSONObject().put("path", name).put("size", shipped.length)
            .put("md5", java.security.MessageDigest.getInstance("MD5").digest(shipped.toByteArray()).joinToString("") { "%02x".format(it) })
        File(folder, "game.exe").writeText("program"); File(folder, "settings.ini").writeText("volume=9")
        GogMaintenance.removeOld(folder, JSONArray().put(entry("game.exe", "program")).put(entry("settings.ini", "volume=1")), JSONArray(), AtomicBoolean())
        assertFalse(File(folder, "game.exe").exists())
        assertEquals("volume=9", File(folder, "settings.ini").readText())
    }

    @Test fun aChangedFileInTheWayStopsASwitchBeforeAnythingIsDeleted() {
        val folder = temporary.newFolder()
        fun entry(name: String, shipped: String) = JSONObject().put("path", name).put("size", shipped.length)
            .put("md5", java.security.MessageDigest.getInstance("MD5").digest(shipped.toByteArray()).joinToString("") { "%02x".format(it) })
        File(folder, "Data").mkdirs()
        File(folder, "Readme.txt").writeText("shipped"); File(folder, "Data/a.pak").writeText("a")
        val before = JSONArray().put(entry("Readme.txt", "shipped")).put(entry("Data/a.pak", "a"))
        val target = JSONArray().put(entry("README.txt", "new")).put(entry("data/b.pak", "b"))
        fun check() = GogFiles.validate(target, folder, leaving = GogMaintenance.leaving(folder, before, target))
        assertEquals(setOf("Readme.txt", "Data/a.pak", "Data"), GogMaintenance.leaving(folder, before, target))
        check()
        File(folder, "Data/mod.pak").writeText("added by the player")
        assertThrows(IllegalArgumentException::class.java) { check() }
        File(folder, "Data/mod.pak").delete()
        File(folder, "Readme.txt").writeText("changed")
        assertThrows(IllegalArgumentException::class.java) { check() }
    }

    @Test fun switchingBackAfterAnInterruptionRemovesTheOtherSpelling() {
        val folder = temporary.newFolder()
        fun entry(name: String, shipped: String) = JSONObject().put("path", name).put("size", shipped.length)
            .put("md5", java.security.MessageDigest.getInstance("MD5").digest(shipped.toByteArray()).joinToString("") { "%02x".format(it) })
        val old = JSONArray().put(entry("Readme.txt", "old")); val interrupted = JSONArray().put(entry("README.txt", "new"))
        File(folder, "README.txt").writeText("new")
        val before = GogMaintenance.withFilesOf(old, interrupted)
        GogFiles.validate(old, folder, leaving = GogMaintenance.leaving(folder, before, old))
        GogMaintenance.removeOld(folder, before, old, AtomicBoolean())
        assertTrue(folder.list().orEmpty().none { it == "README.txt" })
    }

    private fun shipped(name: String, content: String) = JSONObject().put("path", name).put("size", content.length)
        .put("md5", java.security.MessageDigest.getInstance("MD5").digest(content.toByteArray()).joinToString("") { "%02x".format(it) })

    @Test fun bothVersionsOfAFileSurviveAnInterruptedSwitch() {
        val folder = temporary.newFolder()
        val before = GogMaintenance.withFilesOf(JSONArray().put(shipped("Data/a", "old")), JSONArray().put(shipped("Data/a", "newer")))
        assertEquals(2, before.length())
        assertEquals(2, GogMaintenance.withFilesOf(before, JSONArray().put(shipped("Data/a", "newer"))).length())
        val target = JSONArray().put(shipped("data/a", "next"))
        File(folder, "Data").mkdirs()
        for (content in listOf("old", "newer")) {
            File(folder, "Data/a").writeText(content)
            GogFiles.validate(target, folder, leaving = GogMaintenance.leaving(folder, before, target))
        }
        File(folder, "Data/a").writeText("edited")
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(target, folder, leaving = GogMaintenance.leaving(folder, before, target)) }
        File(folder, "Data/a").writeText("newer")
        GogMaintenance.removeOld(folder, before, target, AtomicBoolean())
        assertFalse(File(folder, "Data").exists())
    }

    @Test fun aFileWhereTheNewBuildHasAFolderGoesFirstOrStopsTheSwitch() {
        val folder = temporary.newFolder()
        val before = JSONArray().put(shipped("Data", "old")).put(shipped("game.exe", "program"))
        val target = JSONArray().put(shipped("Data/a.bin", "new"))
        assertTrue(GogMaintenance.rolesClash(before, target))
        fun check() = GogFiles.validate(target, folder, leaving = GogMaintenance.leaving(folder, before, target))
        File(folder, "Data").writeText("changed"); File(folder, "game.exe").writeText("program")
        assertThrows(IllegalArgumentException::class.java) { check() }
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(target, folder) }
        File(folder, "Data").writeText("old")
        check()
        GogMaintenance.removeOld(folder, before, target, AtomicBoolean())
        assertFalse(File(folder, "Data").exists())
    }

    @Test fun aFolderWhereTheNewBuildHasAFileGoesFirstOrStopsTheSwitch() {
        val folder = temporary.newFolder()
        // The new build reuses the old file's chunk; it is still in the way.
        val before = JSONArray().put(chunked("Data/sub/a.bin", "old"))
        val target = JSONArray().put(chunked("Data", "old"))
        assertTrue(GogMaintenance.rolesClash(before, target))
        fun check() = GogFiles.validate(target, folder, leaving = GogMaintenance.leaving(folder, before, target))
        File(folder, "Data/sub").mkdirs(); File(folder, "Data/sub/a.bin").writeText("new")
        assertThrows(IllegalArgumentException::class.java) { check() }
        File(folder, "Data/sub/a.bin").writeText("old")
        File(folder, "Data/mod.pak").writeText("added by the player")
        assertThrows(IllegalArgumentException::class.java) { check() }
        File(folder, "Data/mod.pak").delete()
        check()
        GogMaintenance.removeOld(folder, before, target, AtomicBoolean())
        assertFalse(File(folder, "Data").exists())
    }

    private fun chunked(name: String, content: String) = shipped(name, content).let {
        it.put("chunks", JSONArray().put(JSONObject().put("md5", it.getString("md5")).put("size", content.length).put("compressedSize", content.length)))
    }

    @Test fun aRemoveFirstSwitchCountsOnlyWhatReallyGoes() {
        val folder = temporary.newFolder()
        fun record(file: JSONObject) = GogInstallRecord("1", "depot", files = JSONArray().put(file))
        File(folder, "Data").mkdirs(); File(folder, "Data/a.bin").writeText("shared")
        val before = record(chunked("Data/a.bin", "shared"))
        val moved = record(chunked("Data", "shared"))
        assertEquals(0L, GogEstimate.calculate(folder, before, moved, JSONArray()).download)
        assertEquals(6L, GogMaintenance.removeFirstSize(folder, before, moved, true).download)

        // Where names differ only in case, the new build's file is the old one until that is removed.
        val respelled = record(chunked("data/a.bin", "shared"))
        assertEquals(6L, GogMaintenance.removeFirstSize(folder, before, respelled, true).download)

        val old = record(chunked("game.exe", "program"))
        val new = record(chunked("Game", "a longer program"))
        File(folder, "game.exe").writeText("program")
        val plain = GogEstimate.calculate(folder, old, new, JSONArray()).required
        assertEquals(plain - "program".length, GogMaintenance.removeFirstSize(folder, old, new, true).required)
        File(folder, "game.exe").writeText("changed")
        assertEquals(plain, GogMaintenance.removeFirstSize(folder, old, new, true).required)
    }

    @Test fun onlyARunningSteamThatDoesNotAnswerLeavesTheShortcutUnconfirmed() {
        val folder = temporary.newFolder()
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val game = com.droiddeck.launcher.frontend.AddedGames.Game(folder, "Game", File(folder, "game.exe"), "/g/game.exe", "/g", 1L, 1L, emptyList())
        val eval = SteamLiveShortcuts.steamEval
        fun answered(answer: () -> JSONObject): Boolean {
            SteamLiveShortcuts.steamEval = { _, _, _ -> answer() }
            return SteamLiveShortcuts.switchBuild(app, game, "/g/old.exe")
        }
        try {
            SessionState.running = false
            assertTrue(answered { error("not asked") })
            SessionState.running = true; SessionState.mode = SessionService.MODE_STEAM
            assertFalse(answered { error("no agent") })
            assertFalse(answered { JSONObject().put("ok", false) })
            assertTrue(answered { JSONObject().put("ok", true).put("value", 0) })
        } finally {
            SessionState.running = false
            SteamLiveShortcuts.steamEval = eval
        }
    }

    @Test fun anUnfinishedSwitchNamesTheBuildItHeadsFor() {
        val folder = temporary.newFolder()
        assertNull(GogMaintenance.switchingTo(folder))
        fun journal(operation: GogOperation) = GogFiles.write(GogFiles.journal(folder),
            JSONObject().put("operation", operation.name).put("target", GogInstallRecord("1", "depot", os = GogMac.OS).json()))
        journal(GogOperation.UPDATE)
        assertNull(GogMaintenance.switchingTo(folder))
        journal(GogOperation.SWITCH)
        assertEquals(GogMac.OS, GogMaintenance.switchingTo(folder))
    }

    @Test fun macSaveFoldersLieInTheGamesOwnHome() {
        val home = temporary.newFolder(); val install = temporary.newFolder()
        fun at(template: String) = CloudSavePaths.gogMac(template, home, install)
        assertEquals(File(home, "Library/Application Support/Larian/Saves"), at("<?APPLICATION_SUPPORT?>/Larian/Saves"))
        assertEquals(File(home, "Documents/Game"), at("<?DOCUMENTS?>/Game"))
        assertEquals(File(home, ".config/game"), at("<?HOME?>/.config/game"))
        assertEquals(File(install, "Contents/saves"), at("<?INSTALL?>/Contents/saves"))
        assertNull(at("<?HOME?>/../../other"))
        assertNull(at("<?SAVED_GAMES?>/Game"))
    }

    /** The binary property list of one dictionary of strings, as Apple's tools write it. */
    private fun binaryPlist(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream(); val data = DataOutputStream(out); val offsets = ArrayList<Int>()
        data.write("bplist00".toByteArray())
        offsets.add(out.size()); data.writeByte(0xd0 or entries.size)
        for (i in entries.indices) data.writeByte(1 + i)
        for (i in entries.indices) data.writeByte(1 + entries.size + i)
        for (text in entries.map { it.first } + entries.map { it.second }) {
            offsets.add(out.size())
            val ascii = text.all { it.code < 128 }
            val kind = if (ascii) 0x50 else 0x60
            if (text.length < 15) data.writeByte(kind or text.length) else { data.writeByte(kind or 15); data.writeByte(0x10); data.writeByte(text.length) }
            data.write(text.toByteArray(if (ascii) Charsets.US_ASCII else Charsets.UTF_16BE))
        }
        val table = out.size()
        offsets.forEach { data.writeShort(it) }
        data.write(ByteArray(6)); data.writeByte(2); data.writeByte(1)
        data.writeLong(offsets.size.toLong()); data.writeLong(0); data.writeLong(table.toLong())
        return out.toByteArray()
    }

    private companion object {
        const val X86 = 0x01000007
        const val ARM = 0x0100000C
    }
}
