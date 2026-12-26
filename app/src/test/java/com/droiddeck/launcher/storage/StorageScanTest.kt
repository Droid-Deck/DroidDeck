package com.droiddeck.launcher.storage

import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun anInstalledDesktopPackMovesFromSystemIntoDesktopBucket() {
        val blocks = StorageScan.diskBytes
        StorageScan.diskBytes = { if (android.system.OsConstants.S_ISREG(it.st_mode)) it.st_size else 0 }
        try { desktopPackAccounting() } finally { StorageScan.diskBytes = blocks }
    }

    @Test fun partiallyRemovedDesktopMeasuresOnlyRemainingOnDiskFiles() {
        val blocks = StorageScan.diskBytes
        StorageScan.diskBytes = { if (android.system.OsConstants.S_ISREG(it.st_mode)) it.st_size else 0 }
        try { partialDesktopRemovalAccounting() } finally { StorageScan.diskBytes = blocks }
    }

    @Test fun desktopScanIgnoresDirectoryReplacingFileAndEscapingMetaDir() {
        val blocks = StorageScan.diskBytes
        StorageScan.diskBytes = { if (android.system.OsConstants.S_ISREG(it.st_mode)) it.st_size else 0 }
        try { desktopScanBoundaryAccounting() } finally { StorageScan.diskBytes = blocks }
    }

    @Test fun desktopScanKeepsMetadataBytesWhenManifestIsUnreadable() {
        val blocks = StorageScan.diskBytes
        StorageScan.diskBytes = { if (android.system.OsConstants.S_ISREG(it.st_mode)) it.st_size else 0 }
        try { desktopScanCorruptManifestAccounting() } finally { StorageScan.diskBytes = blocks }
    }

    private fun writeDesktopPack(rootfs: File, entries: List<Triple<Char, String, Long>>): File {
        File(rootfs, com.droiddeck.launcher.runtime.DesktopPack.INFO).apply {
            parentFile?.mkdirs()
            writeText("""{"tag":"ubuntu-r1-desktop","url":"https://example.invalid/desktop.tar.zst","sha256":"00","size":1}""")
        }
        File(rootfs, ".droiddeck-pkg-${com.droiddeck.launcher.runtime.DesktopCatalog.DESKTOP_ID}").apply {
            parentFile?.mkdirs()
            writeText("ubuntu-r1-desktop\n")
        }
        val manifest = File(rootfs, "${com.droiddeck.launcher.runtime.DesktopPack.META}/files.tsv.gz").apply { parentFile?.mkdirs() }
        java.util.zip.GZIPOutputStream(manifest.outputStream()).bufferedWriter().use {
            for ((kind, path, size) in entries) it.write("$kind\tF\t$size\t00\t$path\n")
        }
        return manifest
    }

    private fun desktopPackAccounting() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
        File(rootfs, "usr/bin/base").apply { parentFile?.mkdirs(); writeBytes(ByteArray(32768)) }
        File(rootfs, "usr/lib/changed.so").apply { parentFile?.mkdirs(); writeBytes(ByteArray(16384)) }
        File(rootfs, "root/.local/share/flatpak/app/org.example.App/bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(4096)) }

        val without = StorageScan.scan(app)
        assertFalse(without.desktopPresent)
        assertEquals(0L, without.desktopBytes)
        assertEquals(4096L, without.buckets.getValue(Bucket.DESKTOP))

        File(rootfs, "usr/bin/kwin_wayland").apply { parentFile?.mkdirs(); writeBytes(ByteArray(65536)) }
        File(rootfs, "${com.droiddeck.launcher.runtime.DesktopPack.META}/originals/usr/lib/changed.so").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(8192))
        }
        val manifest = writeDesktopPack(
            rootfs,
            listOf(Triple('N', "usr/bin/kwin_wayland", 65536L), Triple('C', "usr/lib/changed.so", 16384L)),
        )
        val expectedDesktop = 65536L + 8192L + manifest.length()

        val with = StorageScan.scan(app)
        assertTrue(with.desktopPresent)
        assertEquals(expectedDesktop, with.desktopBytes)
        assertEquals(expectedDesktop + 4096L, with.buckets.getValue(Bucket.DESKTOP))
        assertEquals(
            with.buckets.getValue(Bucket.DESKTOP) + with.buckets.getValue(Bucket.SYSTEM),
            with.flatpak + with.desktopBytes + with.buckets.getValue(Bucket.SYSTEM),
        )
        assertTrue(with.buckets.getValue(Bucket.SYSTEM) >= 32768L + 16384L)
    }

    private fun partialDesktopRemovalAccounting() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
        File(rootfs, "usr/bin/base").apply { parentFile?.mkdirs(); writeBytes(ByteArray(32768)) }
        File(rootfs, "usr/bin/kwin_wayland").apply { parentFile?.mkdirs(); writeBytes(ByteArray(65536)) }
        val manifest = writeDesktopPack(
            rootfs,
            listOf(Triple('N', "usr/bin/kwin_wayland", 65536L), Triple('N', "usr/bin/plasmashell", 10_000_000L)),
        )
        File(rootfs, com.droiddeck.launcher.runtime.DesktopRemoval.PENDING).writeText("ubuntu-r1-desktop\n")

        val expectedDesktop = 65536L + manifest.length()
        val report = StorageScan.scan(app)
        assertTrue(report.desktopPresent)
        assertEquals(expectedDesktop, report.desktopBytes)
        assertEquals(expectedDesktop, report.buckets.getValue(Bucket.DESKTOP))
        assertTrue(report.buckets.getValue(Bucket.SYSTEM) >= 32768L)
    }

    private fun desktopScanBoundaryAccounting() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
        File(rootfs, "usr/bin/base").apply { parentFile?.mkdirs(); writeBytes(ByteArray(32768)) }
        File(rootfs, "usr/bin/kwin_wayland").apply { parentFile?.mkdirs(); writeBytes(ByteArray(65536)) }
        File(rootfs, "usr/bin/replaced/user.dat").apply { parentFile?.mkdirs(); writeBytes(ByteArray(40960)) }
        val manifest = writeDesktopPack(
            rootfs,
            listOf(Triple('N', "usr/bin/kwin_wayland", 65536L), Triple('N', "usr/bin/replaced", 1024L)),
        )

        val expectedDesktop = 65536L + manifest.length()
        val withReplacedDir = StorageScan.scan(app)
        assertEquals(expectedDesktop, withReplacedDir.desktopBytes)
        assertTrue(withReplacedDir.buckets.getValue(Bucket.SYSTEM) >= 32768L + 40960L)

        val outside = File(app.cacheDir, "outside-desktop-meta").apply { mkdirs() }
        File(outside, "desktop/originals/big.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(131072)) }
        File(outside, "desktop-pack.json").writeText(
            """{"tag":"ubuntu-r1-desktop","url":"https://example.invalid/desktop.tar.zst","sha256":"00","size":1}""",
        )
        val droiddeckShare = File(rootfs, "usr/share/droiddeck")
        droiddeckShare.deleteRecursively()
        java.nio.file.Files.createSymbolicLink(droiddeckShare.toPath(), outside.toPath())

        assertNull(com.droiddeck.launcher.runtime.DesktopCatalog.desktopMetaDir(app))
        val escaped = StorageScan.scan(app)
        assertEquals(0L, escaped.desktopBytes)
    }

    private fun desktopScanCorruptManifestAccounting() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
        File(rootfs, "usr/bin/base").apply { parentFile?.mkdirs(); writeBytes(ByteArray(32768)) }
        File(rootfs, com.droiddeck.launcher.runtime.DesktopPack.INFO).apply {
            parentFile?.mkdirs()
            writeText("""{"tag":"ubuntu-r1-desktop","url":"https://example.invalid/desktop.tar.zst","sha256":"00","size":1}""")
        }
        File(rootfs, ".droiddeck-pkg-${com.droiddeck.launcher.runtime.DesktopCatalog.DESKTOP_ID}").apply {
            parentFile?.mkdirs()
            writeText("ubuntu-r1-desktop\n")
        }
        val manifest = File(rootfs, "${com.droiddeck.launcher.runtime.DesktopPack.META}/files.tsv.gz").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val original = File(rootfs, "${com.droiddeck.launcher.runtime.DesktopPack.META}/originals/usr/lib/saved.so").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(12288))
        }

        val report = StorageScan.scan(app)
        assertTrue(report.desktopPresent)
        assertEquals(manifest.length() + original.length(), report.desktopBytes)
    }
}
