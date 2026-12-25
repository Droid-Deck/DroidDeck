package com.droiddeck.launcher.session

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SecondaryLibraryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun directContentKeepsTheConfiguredLibrarysPrivateDirectories() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val content = tmp.newFolder("direct")
        val private = SecondaryLibrary.privateRoot(files, library)
        val binds = SecondaryLibrary.binds(files, library, listOf("/mnt/droiddeck-sd"), content)
        assertEquals("${content.path}:/mnt/droiddeck-sd", binds.first())
        assertTrue(binds.contains("$private/steamapps/compatdata:/mnt/droiddeck-sd/steamapps/compatdata"))
        assertFalse(SecondaryLibrary.privateRoot(files, content).exists())
    }

    @Test fun aCardReachedThroughItsOtherPathKeepsItsPrivateDirectories() {
        val files = tmp.newFolder("files")
        val raw = SecondaryLibrary.privateRoot(files, File("/mnt/media_rw/A042-9B16/Games")).apply { mkdirs() }
        assertEquals(raw, SecondaryLibrary.privateRoot(files, File("/storage/A042-9B16/Games")))
        val storage = SecondaryLibrary.privateRoot(files, File("/storage/B2BD-BCFC/Games")).apply { mkdirs() }
        assertEquals(storage, SecondaryLibrary.privateRoot(files, File("/mnt/media_rw/B2BD-BCFC/Games")))
    }

    @Test fun aLibraryWithItsOwnPrivateDirectoriesKeepsThem() {
        val files = tmp.newFolder("files")
        val own = SecondaryLibrary.privateRoot(files, File("/storage/A042-9B16/Games")).apply { mkdirs() }
        val raw = File(own.parentFile, SecondaryLibrary.privateRoot(tmp.newFolder("other"), File("/mnt/media_rw/A042-9B16/Games")).name)
        raw.mkdirs()
        assertEquals(own, SecondaryLibrary.privateRoot(files, File("/storage/A042-9B16/Games")))
        assertEquals(raw, SecondaryLibrary.privateRoot(files, File("/mnt/media_rw/A042-9B16/Games")))
        assertFalse(SecondaryLibrary.privateRoot(files, File("/storage/emulated/0/Games")).exists())
    }

    @Test fun aWritableAliasIsSelectedAndItsProbeIsRemoved() {
        val library = tmp.newFolder("shared")
        val candidate = File(tmp.root, "direct")
        Files.createSymbolicLink(candidate.toPath(), library.toPath())
        assertEquals(candidate, SecondaryLibrary.verifiedAlias(library, candidate))
        assertTrue(library.listFiles()!!.isEmpty())
    }

    @Test fun aDeniedAliasFallsBackBeforeCreatingAProbe() {
        val library = tmp.newFolder("shared")
        val candidate = tmp.newFolder("denied")
        assertEquals(library, SecondaryLibrary.verifiedAlias(library, candidate) { false })
        assertTrue(candidate.listFiles()!!.isEmpty())
        assertTrue(library.listFiles()!!.isEmpty())
    }

    @Test fun anUnrelatedOrMissingDirectoryCannotReplaceTheLibrary() {
        val library = tmp.newFolder("shared")
        val candidate = tmp.newFolder("other")
        assertEquals(library, SecondaryLibrary.verifiedAlias(library, candidate))
        assertTrue(candidate.listFiles()!!.isEmpty())
        assertTrue(library.listFiles()!!.isEmpty())
        assertEquals(library, SecondaryLibrary.verifiedAlias(library, File(tmp.root, "missing")))
    }

    @Test fun aWorkingAliasReportsNoRefusal() {
        val library = tmp.newFolder("shared")
        val candidate = File(tmp.root, "direct")
        Files.createSymbolicLink(candidate.toPath(), library.toPath())
        val reasons = ArrayList<String>()
        assertEquals(candidate, SecondaryLibrary.verifiedAlias(library, candidate, { reasons.add(it) }))
        assertEquals(emptyList<String>(), reasons)
    }

    @Test fun eachRefusedAliasSaysWhyItFellBack() {
        val library = tmp.newFolder("shared")
        val missing = File(tmp.root, "missing")
        val denied = tmp.newFolder("denied")
        val other = tmp.newFolder("other")
        val reasons = ArrayList<String>()
        assertEquals(library, SecondaryLibrary.verifiedAlias(library, missing, { reasons.add(it) }))
        assertEquals(library, SecondaryLibrary.verifiedAlias(library, denied, { reasons.add(it) }) { false })
        assertEquals(library, SecondaryLibrary.verifiedAlias(library, other, { reasons.add(it) }))
        assertEquals(3, reasons.size)
        assertTrue(reasons[0], reasons[0].startsWith("$missing ") && reasons[0].contains("not a folder"))
        assertTrue(reasons[1], reasons[1].startsWith("$denied ") && reasons[1].contains("not readable and writable"))
        assertTrue(reasons[2], reasons[2].contains("$other") && reasons[2].contains("not the same file in $library"))
        assertTrue(denied.listFiles()!!.isEmpty())
        assertTrue(other.listFiles()!!.isEmpty())
        assertTrue(library.listFiles()!!.isEmpty())
    }

    @Test fun aNonStorageLibraryReportsNoRefusal() {
        val library = tmp.newFolder("internal")
        val reasons = ArrayList<String>()
        assertSame(library, SecondaryLibrary.contentPath(library) { reasons.add(it) })
        assertEquals(emptyList<String>(), reasons)
    }

    @Test fun aNonStorageLibraryKeepsItsConfiguredPath() {
        val library = tmp.newFolder("games")
        assertSame(library, SecondaryLibrary.contentPath(library))
    }

    @Test fun gamesStaySharedButPrefixesAndNativeDownloadsArePrivate() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("card")
        File(library, "steamapps/common/Game").mkdirs()
        val binds = SecondaryLibrary.binds(files, library)
        val private = SecondaryLibrary.privateRoot(files, library)
        for (guest in listOf("/mnt/droiddeck-sd", "/mnt/bannerlator-sd")) {
            assertTrue(binds.contains("${library.path}:$guest"))
            assertTrue(binds.contains("$private/steamapps/compatdata:$guest/steamapps/compatdata"))
            assertTrue(binds.contains("$private/steamapps/downloading/4185400:$guest/steamapps/downloading/4185400"))
            assertTrue(binds.contains("$private/steamapps/common/SteamLinuxRuntime_4-arm64:$guest/steamapps/common/steamlinuxruntime_4-arm64"))
            assertFalse(binds.any { it.endsWith(":$guest/steamapps/common/Game") })
        }
    }

    @Test fun aGamesFolderLibraryIsBoundOnlyAtItsOwnPath() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("PC")
        val binds = SecondaryLibrary.binds(files, library, listOf("/root/Games/PC"))
        val private = SecondaryLibrary.privateRoot(files, library)
        assertEquals("${library.path}:/root/Games/PC", binds.first())
        assertTrue(binds.contains("$private/steamapps/compatdata:/root/Games/PC/steamapps/compatdata"))
        assertTrue(binds.drop(1).all { it.substringAfter(':').startsWith("/root/Games/PC/steamapps/") })
        assertFalse(binds.any { it.contains("/mnt/") })
    }

    @Test fun migrationPreservesSavesLinksAndOriginalAndNeverOverwritesNewSaves() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("card")
        val save = File(library, "steamapps/compatdata/42/pfx/save.dat")
        save.parentFile!!.mkdirs()
        save.writeText("original")
        Files.createSymbolicLink(File(save.parentFile, "link").toPath(), File("save.dat").toPath())
        SecondaryLibrary.binds(files, library)
        val copied = File(SecondaryLibrary.privateRoot(files, library), "steamapps/compatdata/42/pfx/save.dat")
        assertEquals("original", copied.readText())
        assertTrue(Files.isSymbolicLink(File(copied.parentFile, "link").toPath()))
        copied.writeText("new save")
        SecondaryLibrary.binds(files, library)
        assertEquals("new save", copied.readText())
        assertEquals("original", save.readText())
    }

    @Test fun changingLibraryUsesADifferentPrivatePrefixDirectory() {
        val files = tmp.newFolder("files")
        assertNotEquals(SecondaryLibrary.privateRoot(files, tmp.newFolder("one")),
            SecondaryLibrary.privateRoot(files, tmp.newFolder("two")))
    }

    @Test fun installedNativeToolVersionsAlsoGetPrivateStaging() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("card")
        val manifest = File(library, "steamapps/appmanifest_123.acf")
        manifest.parentFile!!.mkdirs()
        manifest.writeText("\"AppState\" { \"appid\" \"123\" \"installdir\" \"Proton 99.0 (ARM64)\" }")
        assertTrue(SecondaryLibrary.binds(files, library).any {
            it.endsWith(":/mnt/droiddeck-sd/steamapps/downloading/123")
        })
    }

    @Test fun fexAndItsRuntimeInstallWhereTheirProgramsCanRun() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("card")
        val manifest = File(library, "steamapps/appmanifest_3127680.acf")
        manifest.parentFile!!.mkdirs()
        manifest.writeText("\"AppState\" { \"appid\" \"3127680\" \"installdir\" \"FEX\" }")
        val private = SecondaryLibrary.privateRoot(files, library)
        val binds = SecondaryLibrary.binds(files, library)
        assertTrue(binds.contains("$private/steamapps/common/FEX:/mnt/droiddeck-sd/steamapps/common/FEX"))
        assertTrue(binds.contains("$private/steamapps/downloading/3127680:/mnt/droiddeck-sd/steamapps/downloading/3127680"))
        assertTrue(binds.contains("$private/steamapps/common/SteamLinuxRuntime_sniper:/mnt/droiddeck-sd/steamapps/common/SteamLinuxRuntime_sniper"))
    }

    @Test fun runtimesNotInstalledYetAreStagedWhereTheirLinksCanBeMade() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val private = SecondaryLibrary.privateRoot(files, library)
        val guests = listOf("/mnt/droiddeck-sd")
        val required = SecondaryLibrary.binds(files, library, guests)
        val binds = required + SecondaryLibrary.runtimeBinds(files, library, guests)
        assertFalse(required.any { "SteamLinuxRuntime_soldier" in it })
        for ((id, dir) in listOf(
            "4183110" to "SteamLinuxRuntime_4", "1628350" to "SteamLinuxRuntime_sniper",
            "1391110" to "SteamLinuxRuntime_soldier", "1070560" to "SteamLinuxRuntime",
            "1826330" to "Proton EasyAntiCheat Runtime", "1161040" to "Proton BattlEye Runtime",
        )) for (path in listOf("steamapps/common/$dir", "steamapps/downloading/$id")) {
            assertTrue(path, binds.contains("$private/$path:/mnt/droiddeck-sd/$path"))
            assertTrue(path, File(private, path).isDirectory)
        }
        assertFalse(binds.any { "/steamapps/common/Some Game" in it })
    }

    @Test fun anInstalledRuntimeIsAlwaysStagedAndAGameWithItsIdNeverIs() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val apps = File(library, "steamapps").apply { mkdirs() }
        File(apps, "appmanifest_1391110.acf").writeText("\"AppState\" { \"appid\" \"1391110\" \"installdir\" \"SteamLinuxRuntime_soldier\" }")
        File(apps, "appmanifest_1070560.acf").writeText("\"AppState\" { \"appid\" \"1070560\" \"installdir\" \"Some Game\" }")
        val guests = listOf("/mnt/droiddeck-sd")
        val required = SecondaryLibrary.binds(files, library, guests)
        val later = SecondaryLibrary.runtimeBinds(files, library, guests)
        assertTrue(required.any { it.endsWith("common/SteamLinuxRuntime_soldier") })
        assertFalse(later.any { "SteamLinuxRuntime_soldier" in it })
        assertFalse((required + later).any { "Some Game" in it || "1070560" in it || it.endsWith("common/SteamLinuxRuntime") })
        assertTrue(later.any { it.endsWith("common/SteamLinuxRuntime_4") })
    }

    @Test fun runtimesWithoutRoomAreNotCopiedUntilTheyFit() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd", "/mnt/bannerlator-sd")
        val card = File(library, "steamapps/common/SteamLinuxRuntime_4").apply { mkdirs() }
        File(card, "run").writeText("older")
        val size = SecondaryLibrary.runtimeBinds(tmp.newFolder("other"), library, guests).size
        assertTrue(SecondaryLibrary.runtimeBinds(files, library, guests, size - 1).isEmpty())
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        assertFalse(target.exists())
        File(card, "run").writeText("newer")
        assertEquals(size, SecondaryLibrary.runtimeBinds(files, library, guests, size).size)
        assertEquals("newer", File(target, "run").readText())
    }

    @Test fun aRuntimeWithPrivateDataStaysBoundWithoutRoom() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd")
        SecondaryLibrary.runtimeBinds(files, library, guests)
        val private = SecondaryLibrary.privateRoot(files, library)
        File(private, "steamapps/downloading/1391110/part").writeText("half")
        val problems = ArrayList<String>()
        val binds = SecondaryLibrary.runtimeBinds(files, library, guests, -1) { problems.add(it) }
        assertEquals(1, problems.size)
        assertTrue(binds.contains("$private/steamapps/downloading/1391110:/mnt/droiddeck-sd/steamapps/downloading/1391110"))
        assertTrue(binds.contains("$private/steamapps/common/SteamLinuxRuntime_soldier:/mnt/droiddeck-sd/steamapps/common/SteamLinuxRuntime_soldier"))
        assertTrue(binds.all { "1391110" in it || "soldier" in it })
    }

    @Test fun oneRuntimePathThatFailsLeavesThePreparedOnesBound() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd")
        val card = File(library, "steamapps/common/SteamLinuxRuntime_4").apply { mkdirs() }
        File(card, "run").writeText("card")
        val private = SecondaryLibrary.privateRoot(files, library)
        val blocked = File(private, "steamapps/downloading/4183110")
        blocked.parentFile!!.mkdirs()
        blocked.writeText("in the way")
        val problems = ArrayList<String>()
        val binds = SecondaryLibrary.runtimeBinds(files, library, guests) { problems.add(it) }
        assertEquals(1, problems.size)
        assertEquals("card", File(private, "steamapps/common/SteamLinuxRuntime_4/run").readText())
        assertTrue(binds.contains("$private/steamapps/common/SteamLinuxRuntime_4:/mnt/droiddeck-sd/steamapps/common/SteamLinuxRuntime_4"))
        assertFalse(binds.any { "downloading/4183110" in it })
        assertTrue(binds.any { it.endsWith("downloading/1391110") })
    }

    @Test fun aRuntimeWhoseMarkerCannotBeWrittenStaysOnItsPrivateCopy() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd")
        SecondaryLibrary.runtimeBinds(files, library, guests)
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        File(target, "run").writeText("private")
        assertTrue(File(target.parentFile, ".SteamLinuxRuntime_4.migrated").mkdir())
        val problems = ArrayList<String>()
        val binds = SecondaryLibrary.runtimeBinds(files, library, guests) { problems.add(it) }
        assertEquals(1, problems.size)
        assertTrue(binds.contains("$target:/mnt/droiddeck-sd/steamapps/common/SteamLinuxRuntime_4"))
    }

    @Test fun aRuntimeWhoseMarkerCannotBeWrittenStaysBoundOnceItIsInstalled() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd")
        SecondaryLibrary.runtimeBinds(files, library, guests)
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        val run = File(target, "run").apply { writeText("private"); setExecutable(false) }
        assertTrue(File(target.parentFile, ".SteamLinuxRuntime_4.migrated").mkdir())
        val apps = File(library, "steamapps").apply { mkdirs() }
        File(apps, "appmanifest_4183110.acf").writeText("\"AppState\" { \"appid\" \"4183110\" \"installdir\" \"SteamLinuxRuntime_4\" }")
        val problems = ArrayList<String>()
        val binds = SecondaryLibrary.binds(files, library, guests) { problems.add(it) }
        assertEquals(1, problems.size)
        assertTrue(binds.contains("$library:/mnt/droiddeck-sd"))
        assertTrue(binds.contains("$target:/mnt/droiddeck-sd/steamapps/common/SteamLinuxRuntime_4"))
        assertTrue(run.canExecute())
    }

    @Test fun aLinkInsideARuntimeIsKeptAndItsTargetIsLeftAlone() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val outside = tmp.newFile("outside").apply { setExecutable(false) }
        val card = File(library, "steamapps/common/SteamLinuxRuntime_4").apply { mkdirs() }
        File(card, "run").writeText("card")
        Files.createSymbolicLink(File(card, "link").toPath(), outside.toPath())
        SecondaryLibrary.runtimeBinds(files, library, listOf("/mnt/droiddeck-sd"))
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        assertTrue(Files.isSymbolicLink(File(target, "link").toPath()))
        assertTrue(File(target, "run").canExecute())
        assertFalse(outside.canExecute())
    }

    @Test fun aFolderThatCannotBeReadLeavesTheRuntimeBound() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared").apply { resolve("steamapps").mkdirs() }
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        val closed = File(target, "closed").apply { mkdirs() }
        File(target, "run").apply { writeText("private"); setExecutable(false) }
        assertTrue(closed.setReadable(false))
        assumeFalse(closed.canRead())
        try {
            val problems = ArrayList<String>()
            val binds = SecondaryLibrary.runtimeBinds(files, library, listOf("/mnt/droiddeck-sd")) { problems += it }
            assertTrue(binds.any { it.startsWith("${target.path}:") })
            assertTrue(File(target, "run").canExecute())
            assertTrue(problems.any { closed.path in it })
        } finally {
            closed.setReadable(true)
        }
    }

    @Test fun aRuntimeInstalledAfterTheFirstPassKeepsItsPrivateCopy() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd")
        val first = SecondaryLibrary.binds(files, library, guests)
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        File(target, "run").apply { parentFile!!.mkdirs(); writeText("private") }
        File(library, "steamapps").mkdirs()
        File(library, "steamapps/appmanifest_4183110.acf").writeText("\"appid\" \"4183110\"\n\"installdir\" \"SteamLinuxRuntime_4\"")
        val late = SecondaryLibrary.runtimeBinds(files, library, guests, bound = first)
        assertEquals(1, late.count { it.endsWith("/common/SteamLinuxRuntime_4") })
        val both = SecondaryLibrary.binds(files, library, guests)
        val again = SecondaryLibrary.runtimeBinds(files, library, guests, bound = both)
        assertTrue(again.none { it in both || "SteamLinuxRuntime_4" in it })
    }

    @Test fun anInstalledToolThatCannotBeCopiedStillStopsTheLibrary() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        File(library, "steamapps/common/FEX-Emu").apply { mkdirs() }.resolve("FEX").writeText("card")
        val private = SecondaryLibrary.privateRoot(files, library)
        File(private, "steamapps").mkdirs()
        File(private, "steamapps/common").writeText("")
        assertThrows(IllegalStateException::class.java) { SecondaryLibrary.binds(files, library) }
    }

    @Test fun anUnusedPlaceholderTakesWhatAnEarlierVersionLeftOnTheCard() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("shared")
        val guests = listOf("/mnt/droiddeck-sd")
        SecondaryLibrary.runtimeBinds(files, library, guests)
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/common/SteamLinuxRuntime_4")
        assertTrue(target.list()!!.isEmpty())
        val card = File(library, "steamapps/common/SteamLinuxRuntime_4").apply { mkdirs() }
        SecondaryLibrary.runtimeBinds(files, library, guests)
        assertTrue(target.list()!!.isEmpty())
        File(card, "run").writeText("card")
        SecondaryLibrary.runtimeBinds(files, library, guests)
        assertEquals("card", File(target, "run").readText())
        assertTrue(File(target, "run").delete())
        SecondaryLibrary.runtimeBinds(files, library, guests)
        assertTrue(target.list()!!.isEmpty())
    }

    @Test fun deletingAStagedDepotDoesNotRestoreTheOldSharedDownload() {
        val files = tmp.newFolder("files")
        val library = tmp.newFolder("card")
        val stale = File(library, "steamapps/downloading/4185400/stale")
        stale.parentFile!!.mkdirs()
        stale.writeText("old download")
        SecondaryLibrary.binds(files, library)
        val target = File(SecondaryLibrary.privateRoot(files, library), "steamapps/downloading/4185400")
        assertTrue(File(target, "stale").isFile)
        target.deleteRecursively()
        SecondaryLibrary.binds(files, library)
        assertFalse(File(target, "stale").exists())
        assertTrue(stale.isFile)
    }
}
