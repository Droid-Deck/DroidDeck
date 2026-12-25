package com.droiddeck.launcher.storage

import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class StorageScanTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val tmp = TemporaryFolder()

    @Test fun gamesOnRemovableStorageWaitForTheirOwnMeasurement() {
        val card = tmp.newFolder("Card")
        File(card, "steamapps/common/Example/data.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(8192)) }
        File(card, "steamapps/appmanifest_10.acf").writeText(manifest(10, "Example"))
        val arm = SessionPrefs.steamRoot(app, "arm64")
        File(arm, "steamapps/common/Inside/data.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(8192)) }
        File(arm, "steamapps/appmanifest_20.acf").writeText(manifest(20, "Inside"))
        SessionPrefs.setGameStorage(app, card.path, "Card")

        val first = StorageScan.scan(app).games.associateBy { it.appId }
        assertFalse(first.getValue(10).sized)
        assertEquals(File(card, "steamapps/common/Example"), first.getValue(10).gameDir)
        assertTrue(first.getValue(20).sized)
        assertEquals(null, first.getValue(20).sizeKey)

        val second = StorageScan.scan(app, mapOf(first.getValue(10).sizeKey!! to longArrayOf(4096, 0))).games.single { it.appId == 10 }
        assertTrue(second.sized)
        assertEquals(4096L, second.game)
    }

    @Test fun aFolderThatCannotBeListedIsNotMeasuredAsEmpty() {
        assertEquals(null, StorageScan.measureFolder(File(tmp.root, "ejected")))
        assertTrue(StorageScan.measureFolder(tmp.newFolder("empty")) != null)
    }

    @Test fun aSubfolderThatCannotBeListedFailsTheMeasurementUntilItCanBe() {
        val game = tmp.newFolder("Game")
        val nested = File(game, "data").apply { mkdirs() }
        File(nested, "pak.bin").writeBytes(ByteArray(8192))
        assertEquals(null, StorageScan.measureFolder(game, list = { if (it == nested) null else it.list() }))
        assertTrue(StorageScan.measureFolder(game) != null)
    }

    @Test fun onlyNoSuchFileCountsAsVanished() {
        val dir = File("data")
        fun failing(errno: Int): (String) -> Unit = { throw android.system.ErrnoException("lstat", errno) }
        assertTrue(android.system.OsConstants.ENOENT != android.system.OsConstants.EIO)
        assertTrue(StorageScan.vanished(dir, failing(android.system.OsConstants.ENOENT)))
        assertFalse(StorageScan.vanished(dir, failing(android.system.OsConstants.EIO)))
        assertFalse(StorageScan.vanished(dir, failing(android.system.OsConstants.EACCES)))
        assertFalse(StorageScan.vanished(dir) {})
    }

    @Test fun onlyASubfolderThatIsGoneMayBeSkipped() {
        val game = tmp.newFolder("Game")
        val nested = File(game, "data").apply { mkdirs() }
        val unlisted = { f: File -> if (f == nested) null else f.list() }
        assertEquals(null, StorageScan.measureFolder(game, unlisted) { false })
        assertTrue(StorageScan.measureFolder(game, unlisted) { it == nested } != null)
    }

    private fun manifest(id: Int, dir: String) = "\"appid\" \"$id\"\n\"StateFlags\" \"4\"\n\"installdir\" \"$dir\"\n"

    @Test fun eachClientsLeftoversAreCheckedAgainstItsOwnGames() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val arm = SessionPrefs.steamRoot(app, "arm64")
        val x64 = SessionPrefs.steamRoot(app, "x86_64")
        File(arm, "steamapps/compatdata/10").mkdirs()
        File(arm, "steamapps/appmanifest_10.acf").writeText("\"appid\" \"10\"\n\"StateFlags\" \"4\"\n\"installdir\" \"Example\"\n")
        val removed = File(x64, "steamapps/compatdata/10").apply { mkdirs() }
        File(removed, "user.reg").writeText("x")

        val report = StorageScan.scan(app)
        assertTrue(report.leftoversChecked)
        assertEquals(listOf(removed.path), report.leftovers.map { it.prefix?.path })
    }

    @Test fun leftoverNonStubPrefixesResolveNamesInBatchFromAppinfo() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val arm = SessionPrefs.steamRoot(app, "arm64")
        val p1 = File(arm, "steamapps/compatdata/1145360").apply { mkdirs() }
        File(p1, "user.reg").writeText("x")
        val p2 = File(arm, "steamapps/compatdata/2054970").apply { mkdirs() }
        File(p2, "user.reg").writeText("x")
        File(arm, "steamapps/compatdata/99999").mkdirs()

        val strings = listOf("appinfo", "common", "name")
        fun key(s: String) = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(strings.indexOf(s)).array()
        val recs = java.io.ByteArrayOutputStream()
        for ((id, title) in listOf(1145360 to "Hades", 2054970 to "Dragon's Dogma 2")) {
            val kv = java.io.ByteArrayOutputStream().apply {
                write(0x00); write(key("appinfo"))
                write(0x00); write(key("common"))
                write(0x01); write(key("name")); write(title.toByteArray()); write(0)
                write(0x08); write(0x08); write(0x08)
            }.toByteArray()
            val body = ByteArray(60) + kv
            recs.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(id).putInt(body.size).array())
            recs.write(body)
        }
        recs.write(ByteArray(4))
        val recBytes = recs.toByteArray()
        val table = java.io.ByteArrayOutputStream().apply {
            write(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(strings.size).array())
            strings.forEach { write(it.toByteArray()); write(0) }
        }.toByteArray()
        val head = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(0x07564429).putInt(1).putLong(16L + recBytes.size).array()
        File(arm, "appcache/appinfo.vdf").apply {
            parentFile!!.mkdirs()
            writeBytes(head + recBytes + table)
        }

        val report = StorageScan.scan(app)
        val byId = report.leftovers.associateBy { it.appId }
        assertEquals("Hades", byId.getValue(1145360L).name)
        assertEquals("Dragon's Dogma 2", byId.getValue(2054970L).name)
        assertEquals(null, byId.getValue(99999L).name)
    }

    @Test fun valveExperimentalIsIdleOnlyWhenNothingCanRunIt() {
        val dir = "Proton Experimental (ARM64)"
        val own = "DroidDeck-Proton-11-19.4"
        val ownDefault = ProtonDefault.GameChoice(false, "DroidDeck-Proton 11-19.4")
        fun idle(
            mappings: Collection<String>? = listOf(own, own), choices: Collection<ProtonDefault.GameChoice?>? = listOf(ownDefault, null),
            ownFirst: Boolean = true, x64: Boolean = false, held: Boolean = false, appId: Int = SteamStorage.PROTON_ARM,
            folder: String = dir,
        ) = StorageScan.experimentalIdle(appId, folder, mappings, choices, ownFirst, x64, held)

        assertTrue(idle())
        assertFalse(idle(mappings = null))
        assertFalse(idle(choices = null))
        assertFalse(idle(mappings = listOf(own, SteamStorage.ARM_TOOL)))
        assertFalse(idle(mappings = listOf("proton_experimental")))
        assertFalse(idle(choices = listOf(ProtonDefault.GameChoice(true, dir))))
        assertFalse(idle(ownFirst = false))
        assertFalse(idle(x64 = true))
        assertFalse(idle(held = true))
        assertFalse(idle(folder = "SteamLinuxRuntime_sniper"))
        assertFalse(idle(appId = SteamStorage.PROTON_11_ARM))
    }

    @Test fun theNewestOwnProtonTakesWhatARemovedBuildRanAndTheDefaultWhileItComesFirst() {
        val newest = "DroidDeck-Proton 11-19.5"
        val names = setOf("DroidDeck-Proton-11-19.5", "DroidDeck-Proton-11-19.1-x86_64", "droiddeck-proton-arm64")
        val folders = setOf(newest, "DroidDeck-Proton 11-19.1 x86-64")
        val installed = setOf("1", "2", "3")
        fun share(
            mappings: Map<String, String>, ownFirst: Boolean = false, dir: String = newest,
            choices: List<ProtonDefault.GameChoice?> = listOf(null),
        ) = StorageScan.ownProtonShare(dir, newest, SteamStorage.ToolUse(mappings, installed), choices, names, folders, ownFirst)

        assertEquals(0 to false, share(mapOf("1" to "DroidDeck-Proton-11-19.5")))
        assertEquals(0 to true, share(emptyMap(), ownFirst = true))
        assertEquals(2 to false, share(mapOf("1" to "DroidDeck-Proton-11-19.4", "2" to "DroidDeck-Proton-11-19.3", "9" to "DroidDeck-Proton-11-19.4")))
        assertEquals(0 to true, share(mapOf("0" to "DroidDeck-Proton-11-19.4")))
        assertEquals(0 to false, share(mapOf("1" to "DroidDeck-Proton-11-18.1-x86_64")))
        assertEquals(0 to true, share(emptyMap(), choices = listOf(ProtonDefault.GameChoice(false, "DroidDeck-Proton 11-19.4"))))
        assertEquals(0 to false, share(emptyMap(), choices = listOf(ProtonDefault.GameChoice(false, newest))))
        assertEquals(0 to false, share(mapOf("1" to "DroidDeck-Proton-11-19.4"), ownFirst = true, dir = "DroidDeck-Proton 11-19.1 x86-64"))
    }

    @Test fun anUnreadableProtonChoiceIsNotTakenForNoChoice() {
        val d = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.local/share/droiddeck-compat").apply { mkdirs() }
        assertEquals(listOf(null), ProtonDefault.choices(app))
        File(d, "games.json").writeText("""{"version":1,"games":{"10":{"valve":true,"dir":"Proton Experimental (ARM64)"}}}""")
        assertEquals(listOf(null, ProtonDefault.GameChoice(true, "Proton Experimental (ARM64)")), ProtonDefault.choices(app))
        File(d, "games.json").delete()
        File(d, "games.json").mkdirs()
        assertEquals(null, ProtonDefault.choices(app))
    }

    @Test fun anInstalledSteamVrIsARemovableRuntimeAndLeavesTheSystemTotal() {
        val blocks = StorageScan.diskBytes
        StorageScan.diskBytes = { if (android.system.OsConstants.S_ISREG(it.st_mode)) it.st_size else 0 }
        try { steamVrIsARemovableRuntime() } finally { StorageScan.diskBytes = blocks }
    }

    @Test fun aToolIsRemovedOnlyWhileNoSessionRunsAndLeavesNothingAside() {
        val opt = tmp.newFolder("rootfs", "opt")
        val vr = File(opt, "steamvr/bin").apply { mkdirs() }.parentFile!!
        File(vr, "bin/vrserver").writeText("x")
        val tool = ToolUsage("steamvr", "SteamVR", 1, ToolState.UNUSED, ToolReason.STEAMVR, 0, false, emptyList(), listOf(vr))
        com.droiddeck.launcher.session.SessionState.running = true
        try {
            assertTrue(runCatching { StorageState.deleteTool(tool) }.isFailure)
        } finally {
            com.droiddeck.launcher.session.SessionState.running = false
        }
        assertTrue(File(vr, "bin/vrserver").isFile)
        StorageState.deleteTool(tool)
        assertFalse(vr.exists())
        assertEquals(listOf("opt"), opt.parentFile!!.list()!!.toList())
    }

    private fun steamVrIsARemovableRuntime() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
        File(rootfs, "usr/bin/tool").apply { parentFile?.mkdirs(); writeBytes(ByteArray(8192)) }
        val without = StorageScan.scan(app)
        assertTrue(without.tools.none { it.key == "steamvr" })

        File(rootfs, "${StorageScan.STEAMVR_DIR}/bin/linuxarm64/vrserver").apply { parentFile?.mkdirs(); writeBytes(ByteArray(65536)) }
        val with = StorageScan.scan(app)
        val vr = with.tools.single { it.key == "steamvr" }
        assertEquals(ToolState.UNUSED, vr.state)
        assertEquals(ToolReason.STEAMVR, vr.reason)
        assertEquals(65536L, vr.bytes)
        assertEquals(without.buckets.getValue(Bucket.TOOLS) + vr.bytes, with.buckets.getValue(Bucket.TOOLS))
        assertEquals(without.buckets.getValue(Bucket.SYSTEM), with.buckets.getValue(Bucket.SYSTEM))
    }

    @Test fun hardlinkedPrefixFilesAreCountedOnceAndConserveBuckets() {
        val blocks = StorageScan.diskBytes
        StorageScan.diskBytes = { if (android.system.OsConstants.S_ISREG(it.st_mode)) it.st_size else 0 }
        try {
            SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
            val arm = SessionPrefs.steamRoot(app, "arm64")
            File(arm, "steamapps/appmanifest_10.acf").apply { parentFile!!.mkdirs(); writeText(manifest(10, "Alpha")) }
            File(arm, "steamapps/appmanifest_20.acf").writeText(manifest(20, "Beta"))
            File(arm, "steamapps/common/Alpha/game.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096)) }
            File(arm, "steamapps/common/Beta/game.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096)) }

            val p1 = File(arm, "steamapps/compatdata/10")
            val p2 = File(arm, "steamapps/compatdata/20")
            val shared = ByteArray(32768) { (it and 0xff).toByte() }
            File(p1, "pfx/drive_c/windows/Fonts/Shared.ttf").apply { parentFile!!.mkdirs(); writeBytes(shared) }
            File(p2, "pfx/drive_c/windows/Fonts/Shared.ttf").apply { parentFile!!.mkdirs(); writeBytes(shared) }

            val before = StorageScan.scan(app)
            assertEquals(65536L, before.prefixes)

            val result = PrefixDedup.deduplicate(StorageScan.prefixDirs(app, before))
            assertEquals(1, result.filesLinked)

            val after = StorageScan.scan(app)
            assertEquals(32768L, after.prefixes)
            assertEquals(after.prefixes, after.buckets.getValue(Bucket.GAME_DATA))
            assertEquals(before.buckets.getValue(Bucket.SYSTEM), after.buckets.getValue(Bucket.SYSTEM))
        } finally {
            StorageScan.diskBytes = blocks
        }
    }

    @Test fun scanCountsDisconnectedPrivatePrefixesForDedup() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val arm = SessionPrefs.steamRoot(app, "arm64")
        File(arm, "steamapps/appmanifest_10.acf").apply { parentFile!!.mkdirs(); writeText(manifest(10, "Alpha")) }
        File(arm, "steamapps/common/Alpha/game.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096)) }
        File(arm, "steamapps/compatdata/10/pfx").mkdirs()
        val privateLib = File(app.filesDir, "steam-libraries/disconnected-sd")
        File(privateLib, "steamapps/compatdata/20/pfx").mkdirs()
        try {
            val report = StorageScan.scan(app)
            assertEquals(1, report.games.count { it.prefixDir != null })
            assertTrue(report.kept.isEmpty())
            assertTrue(report.leftovers.isEmpty())
            assertEquals(2, report.dedupPrefixCount)
            assertEquals(StorageScan.prefixDirs(app, report).size, report.dedupPrefixCount)
        } finally {
            privateLib.deleteRecursively()
        }
    }

    @Test fun prefixDirsRejectsPrefixesBehindSymlinkedAncestors() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val arm = SessionPrefs.steamRoot(app, "arm64")
        val realPrefix = File(arm, "steamapps/compatdata/10").apply { File(this, "pfx").mkdirs() }
        val backupLib = tmp.newFolder("backup-library")
        val backupPrefix = File(backupLib, "steamapps/compatdata/20").apply { File(this, "pfx").mkdirs() }
        val steamLibs = File(app.filesDir, "steam-libraries").apply { mkdirs() }
        val linkedLib = File(steamLibs, "linked-card")
        java.nio.file.Files.createSymbolicLink(linkedLib.toPath(), backupLib.toPath())
        val linkedPrefixThroughCard = File(linkedLib, "steamapps/compatdata/20")
        val fakeReport = StorageReport(
            at = 1L,
            total = 1L,
            free = 1L,
            buckets = Bucket.entries.associateWith { 0L },
            prefixes = 0L,
            shaders = 0L,
            workshop = 0L,
            flatpak = 0L,
            games = listOf(GameUsage(20, "Linked", null, "Card", false, 0L, 0L, 1L, 0L, 0L, emptyList(), prefixDir = linkedPrefixThroughCard)),
            tools = emptyList(),
            leftovers = listOf(Leftover(20L, linkedPrefixThroughCard, null, 1L, safe = true)),
            logs = emptyList(),
            logBytes = 0L,
            components = emptyList(),
            flatpakApps = emptyList(),
            flatpakRuntimes = 0L,
            kept = listOf(KeptPrefix(linkedPrefixThroughCard, PrefixOwner.GAME, "Linked", 1L, "Card", false)),
            leftoversChecked = true,
        )
        try {
            val found = StorageScan.prefixDirs(app, fakeReport).map { it.canonicalPath }.toSet()
            assertTrue(realPrefix.canonicalPath in found)
            assertFalse(backupPrefix.canonicalPath in found)
        } finally {
            java.nio.file.Files.deleteIfExists(linkedLib.toPath())
            realPrefix.deleteRecursively()
        }
    }
}
