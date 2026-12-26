package com.droiddeck.launcher.session

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class ProtonNativeExtractTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun buildTarBytes(populate: TarArchiveOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.populate()
            }
        }.toByteArray()

    private fun TarArchiveOutputStream.addDir(name: String, mtimeMs: Long = 1_700_000_000_000L, mode: Int = 0x1ED) {
        val dirName = if (name.endsWith("/")) name else "$name/"
        val entry = TarArchiveEntry(dirName)
        entry.mode = mode
        entry.setModTime(mtimeMs)
        putArchiveEntry(entry)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.addFile(
        name: String,
        content: String,
        mode: Int = 0x1A4,
        mtimeMs: Long = 1_700_000_000_000L,
    ) {
        val bytes = content.toByteArray()
        val entry = TarArchiveEntry(name)
        entry.size = bytes.size.toLong()
        entry.mode = mode
        entry.setModTime(mtimeMs)
        putArchiveEntry(entry)
        write(bytes)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.addSymlink(name: String, target: String) {
        val sym = TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK)
        sym.linkName = target
        putArchiveEntry(sym)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.addHardlink(name: String, target: String) {
        val link = TarArchiveEntry(name, TarArchiveEntry.LF_LINK)
        link.linkName = target
        putArchiveEntry(link)
        closeArchiveEntry()
    }

    private fun writeCompressed(dest: File, tarBytes: ByteArray, wrap: (OutputStream) -> OutputStream) {
        FileOutputStream(dest).use { fos ->
            wrap(fos).use { comp -> comp.write(tarBytes) }
        }
    }

    private fun writeMultiStreamXz(dest: File, tarBytes: ByteArray) {
        val mid = tarBytes.size / 2
        val part1 = ByteArrayOutputStream().also { out ->
            XZCompressorOutputStream(out).use { xz -> xz.write(tarBytes, 0, mid) }
        }.toByteArray()
        val part2 = ByteArrayOutputStream().also { out ->
            XZCompressorOutputStream(out).use { xz -> xz.write(tarBytes, mid, tarBytes.size - mid) }
        }.toByteArray()
        FileOutputStream(dest).use { fos ->
            fos.write(part1)
            fos.write(part2)
        }
    }

    private fun standardProtonTarBytes(): ByteArray = buildTarBytes {
        addDir("DroidDeck-Proton-11-99")
        addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
        addFile("DroidDeck-Proton-11-99/compatibilitytool.vdf", "\"from_oslist\" \"windows\"")
        addFile("DroidDeck-Proton-11-99/proton", "#!/usr/bin/env python3\n", 0x1ED)
        addSymlink("DroidDeck-Proton-11-99/proton-link", "proton")
        addFile("../escape.txt", "should-be-skipped")
    }

    @Test fun extractsTarGzMultiStreamTarXzAndTarZstNatively() {
        val tarBytes = standardProtonTarBytes()
        val archives = listOf(
            File(tmp.root, "proton.tar.gz").also { writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) } },
            File(tmp.root, "proton.tar.xz").also { writeMultiStreamXz(it, tarBytes) },
            File(tmp.root, "proton.tar.zst").also { writeCompressed(it, tarBytes) { os -> ZstdCompressorOutputStream(os) } },
        )
        for (archive in archives) {
            val toolsDir = tmp.newFolder("tools-${archive.name}")
            val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
            assertEquals("DroidDeck-Proton-11-99", placed.dirName)
            val dir = File(toolsDir, placed.dirName)
            assertTrue(File(dir, "toolmanifest.vdf").isFile)
            assertTrue(File(dir, "proton").canExecute())
            assertTrue(Files.isSymbolicLink(File(dir, "proton-link").toPath()))
            assertEquals("proton", Files.readSymbolicLink(File(dir, "proton-link").toPath()).toString())
            assertFalse(File(toolsDir, ".droiddeck-download/escape.txt").exists())
            assertFalse(File(toolsDir, "escape.txt").exists())
            assertFalse(File(toolsDir.parentFile, "escape.txt").exists())
        }
    }

    @Test fun preservesFileAndDirectoryMtimes() {
        val rootTime = 1_700_000_100_000L
        val wineDirTime = 1_700_000_200_000L
        val wineInfTime = 1_700_000_300_000L
        val pfxDirTime = 1_700_000_400_000L
        val timestampTime = 1_700_000_500_000L

        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99", rootTime)
            addDir("DroidDeck-Proton-11-99/files/share/wine", wineDirTime)
            addDir("DroidDeck-Proton-11-99/files/default_pfx", pfxDirTime)
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }", mtimeMs = rootTime)
            addFile("DroidDeck-Proton-11-99/files/share/wine/wine.inf", "[Version]", mtimeMs = wineInfTime)
            addFile("DroidDeck-Proton-11-99/files/default_pfx/.update-timestamp", "1700000500\n", mtimeMs = timestampTime)
        }
        val archive = File(tmp.root, "mtimes.tar.gz").also { writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) } }
        val toolsDir = tmp.newFolder("tools-mtimes")

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        val dir = File(toolsDir, placed.dirName)
        assertEquals(wineInfTime, File(dir, "files/share/wine/wine.inf").lastModified())
        assertEquals(timestampTime, File(dir, "files/default_pfx/.update-timestamp").lastModified())
        assertEquals(wineDirTime, File(dir, "files/share/wine").lastModified())
        assertEquals(pfxDirTime, File(dir, "files/default_pfx").lastModified())
        assertEquals(rootTime, dir.lastModified())
    }

    @Test fun handlesHardlinksOverwritesAndHardlinkToDeferredSymlink() {
        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99")
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            addFile("DroidDeck-Proton-11-99/files/bin/orig", "original", 0x1ED)
            addHardlink("DroidDeck-Proton-11-99/files/bin/kept-link", "DroidDeck-Proton-11-99/files/bin/orig")
            addHardlink("DroidDeck-Proton-11-99/files/bin/overwritten-link", "DroidDeck-Proton-11-99/files/bin/orig")
            addFile("DroidDeck-Proton-11-99/files/bin/overwritten-link", "replaced")
            addFile("DroidDeck-Proton-11-99/files/lib/libfoo.so.1.0", "elf")
            addSymlink("DroidDeck-Proton-11-99/files/lib/libfoo.so.1", "libfoo.so.1.0")
            addHardlink("DroidDeck-Proton-11-99/files/lib/libfoo.so", "DroidDeck-Proton-11-99/files/lib/libfoo.so.1")
        }
        val archive = File(tmp.root, "links.tar.gz").also { writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) } }
        val toolsDir = tmp.newFolder("tools-links")

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        val dir = File(toolsDir, placed.dirName)
        assertEquals("original", File(dir, "files/bin/orig").readText())
        assertEquals("original", File(dir, "files/bin/kept-link").readText())
        assertEquals("replaced", File(dir, "files/bin/overwritten-link").readText())
        val symHard = File(dir, "files/lib/libfoo.so").toPath()
        assertTrue(Files.isSymbolicLink(symHard))
        assertEquals("libfoo.so.1.0", Files.readSymbolicLink(symHard).toString())
    }

    @Test fun blocksSymlinkThroughSymlinkEscapeOutsideToolsDir() {
        val outside = tmp.newFolder("outside")
        val victim = File(outside, "victim.xml").apply { writeText("keep") }
        val toolsDir = tmp.newFolder("tools-escape")
        val relToOutside = "../../../../outside"

        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99")
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            addSymlink("DroidDeck-Proton-11-99/a", relToOutside)
            addSymlink("DroidDeck-Proton-11-99/a/evil", "target")
            addSymlink("DroidDeck-Proton-11-99/a/victim.xml", "hijacked")
        }
        val archive = File(tmp.root, "escape.tar.gz").also { writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) } }

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals("DroidDeck-Proton-11-99", placed.dirName)
        assertFalse(Files.exists(File(outside, "evil").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(victim.isFile)
        assertFalse(Files.isSymbolicLink(victim.toPath()))
        assertEquals("keep", victim.readText())
    }

    @Test fun stripsLeadingSlashesFromEntryAndHardlinkNames() {
        val tarBytes = buildTarBytes {
            addDir("/DroidDeck-Proton-11-99")
            addFile("/DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            addFile("///DroidDeck-Proton-11-99/files/bin/tool", "bin", 0x1ED)
            addHardlink("/DroidDeck-Proton-11-99/files/bin/tool-alias", "/DroidDeck-Proton-11-99/files/bin/tool")
            addFile("/../outside-leading.txt", "blocked")
        }
        val archive = File(tmp.root, "leading.tar.gz").also { writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) } }
        val toolsDir = tmp.newFolder("tools-leading")

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals("DroidDeck-Proton-11-99", placed.dirName)
        val dir = File(toolsDir, placed.dirName)
        assertEquals("bin", File(dir, "files/bin/tool").readText())
        assertEquals("bin", File(dir, "files/bin/tool-alias").readText())
        assertFalse(File(toolsDir, ".droiddeck-download/outside-leading.txt").exists())
        assertFalse(File(toolsDir, "outside-leading.txt").exists())
        assertFalse(File(toolsDir.parentFile, "outside-leading.txt").exists())
    }

    @Test fun replacesExistingProtonDirectoryCleanly() {
        val toolsDir = tmp.newFolder("tools-replace")
        val existing = File(toolsDir, "DroidDeck-Proton-11-99").apply {
            mkdirs()
            File(this, "stale.txt").writeText("old")
            File(this, "proton").writeText("old-proton")
        }
        val archive = File(tmp.root, "replace.tar.gz").also {
            writeCompressed(it, standardProtonTarBytes()) { os -> GZIPOutputStream(os) }
        }

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals("DroidDeck-Proton-11-99", placed.dirName)
        assertFalse(File(existing, "stale.txt").exists())
        assertEquals("#!/usr/bin/env python3\n", File(existing, "proton").readText())
        assertFalse(File(toolsDir, ".droiddeck-download/unpacked").exists())
        assertTrue(placed.backup?.isDirectory == true)
        ProtonExtras.discardPlacedBackup(placed)
        assertFalse(File(toolsDir, ".droiddeck-download/replaced").exists())
    }

    @Test fun cancellationBeforePlacementAbortsAndLeavesToolsDirClean() {
        val toolsDir = tmp.newFolder("tools-cancel")
        val existing = File(toolsDir, "DroidDeck-Proton-11-99").apply {
            mkdirs()
            File(this, "keep.txt").writeText("untouched")
        }
        val archive = File(tmp.root, "cancel.tar.gz").also {
            writeCompressed(it, standardProtonTarBytes()) { os -> GZIPOutputStream(os) }
        }
        val checks = AtomicInteger(0)

        assertThrows(InterruptedException::class.java) {
            ProtonExtras.extractProtonArchive(archive, toolsDir, { checks.incrementAndGet() >= 2 })
        }
        assertEquals("untouched", File(existing, "keep.txt").readText())
        assertFalse(File(existing, "toolmanifest.vdf").exists())
        assertFalse(File(toolsDir, ".droiddeck-download/unpacked").exists())
    }

    @Test fun selfHardlinkPreservesExistingFile() {
        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99")
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            addFile("DroidDeck-Proton-11-99/files/bin/self", "intact", 0x1ED)
            addHardlink("DroidDeck-Proton-11-99/files/bin/self", "DroidDeck-Proton-11-99/files/bin/self")
        }
        val archive = File(tmp.root, "self-hardlink.tar.gz").also {
            writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) }
        }
        val toolsDir = tmp.newFolder("tools-self-hardlink")

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        val self = File(toolsDir, "${placed.dirName}/files/bin/self")
        assertTrue(self.isFile)
        assertEquals("intact", self.readText())
    }

    @Test fun unresolvedHardlinkThrowsInsteadOfSilentlyOmitting() {
        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99")
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            addHardlink("DroidDeck-Proton-11-99/files/bin/dangling", "DroidDeck-Proton-11-99/files/bin/missing")
        }
        val archive = File(tmp.root, "unresolved-hardlink.tar.gz").also {
            writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) }
        }
        val toolsDir = tmp.newFolder("tools-unresolved")

        assertThrows(java.io.IOException::class.java) {
            ProtonExtras.extractProtonArchive(archive, toolsDir)
        }
        assertFalse(File(toolsDir, "DroidDeck-Proton-11-99").exists())
    }

    @Test fun forwardHardlinkAndDeferredSymlinkHardlinkResolveWhileEscapingHardlinkIsBlocked() {
        val outside = tmp.newFolder("outside-hl")
        File(outside, "secret.txt").writeText("top-secret")
        val toolsDir = tmp.newFolder("tools-forward-hl")

        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99")
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            addHardlink("DroidDeck-Proton-11-99/files/bin/before", "DroidDeck-Proton-11-99/files/bin/after")
            addFile("DroidDeck-Proton-11-99/files/bin/after", "from-later-entry", 0x1ED)
            addFile("DroidDeck-Proton-11-99/files/real/data.txt", "through-dir-symlink")
            addSymlink("DroidDeck-Proton-11-99/files/alias", "real")
            addHardlink("DroidDeck-Proton-11-99/files/via-symlink.txt", "DroidDeck-Proton-11-99/files/alias/data.txt")
            addSymlink("DroidDeck-Proton-11-99/escape", "../../../../outside-hl")
            addHardlink("DroidDeck-Proton-11-99/stolen.txt", "DroidDeck-Proton-11-99/escape/secret.txt")
        }
        val archive = File(tmp.root, "forward-hl.tar.gz").also {
            writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) }
        }

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        val dir = File(toolsDir, placed.dirName)
        assertEquals("from-later-entry", File(dir, "files/bin/before").readText())
        assertEquals("through-dir-symlink", File(dir, "files/via-symlink.txt").readText())
        assertFalse(File(dir, "stolen.txt").exists())
    }

    @Test fun rejectsTopLevelSymlinkToExternalDirectoryAsProtonTree() {
        val outside = tmp.newFolder("outside-proton").apply {
            File(this, "toolmanifest.vdf").writeText("\"manifest\" { \"commandline\" \"/proton %verb%\" }")
            File(this, "keep.txt").writeText("stay")
        }
        val toolsDir = tmp.newFolder("tools-top-symlink")

        val tarBytes = buildTarBytes {
            addSymlink("DroidDeck-Proton-Evil", outside.absolutePath)
        }
        val archive = File(tmp.root, "top-symlink.tar.gz").also {
            writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) }
        }

        assertThrows(java.io.IOException::class.java) {
            ProtonExtras.extractProtonArchive(archive, toolsDir)
        }
        assertTrue(File(outside, "keep.txt").isFile)
        assertFalse(File(toolsDir, "DroidDeck-Proton-Evil").exists())
    }

    @Test fun laterDirectoryOverridesEarlierDeferredSymlink() {
        val tarBytes = buildTarBytes {
            addSymlink("DroidDeck-Proton-11-99", "/tmp")
            addDir("DroidDeck-Proton-11-99")
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" { \"commandline\" \"/proton %verb%\" }")
        }
        val archive = File(tmp.root, "dir-overrides-sym.tar.gz").also {
            writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) }
        }
        val toolsDir = tmp.newFolder("tools-dir-override")

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        val dir = File(toolsDir, placed.dirName)
        assertTrue(dir.isDirectory)
        assertFalse(Files.isSymbolicLink(dir.toPath()))
        assertTrue(File(dir, "toolmanifest.vdf").isFile)
    }

    @Test fun preservesPosixPermissionsForFoldersProgramsAndFiles() {
        val tarBytes = buildTarBytes {
            addDir("DroidDeck-Proton-11-99", mode = 0x1ED)
            addDir("DroidDeck-Proton-11-99/files/bin", mode = 0x1ED)
            addDir("DroidDeck-Proton-11-99/files/readonly-dir", mode = 0x16D)
            addFile("DroidDeck-Proton-11-99/toolmanifest.vdf", "\"manifest\" {}", mode = 0x1A4)
            addFile("DroidDeck-Proton-11-99/files/bin/prog755", "#!/bin/sh\n", mode = 0x1ED)
            addFile("DroidDeck-Proton-11-99/files/bin/prog555", "#!/bin/sh\n", mode = 0x16D)
            addFile("DroidDeck-Proton-11-99/files/readonly-dir/ro444", "readonly", mode = 0x124)
            addFile("DroidDeck-Proton-11-99/files/implicit/data666", "shared", mode = 0x1B6)
        }
        val archive = File(tmp.root, "modes.tar.gz").also {
            writeCompressed(it, tarBytes) { os -> GZIPOutputStream(os) }
        }
        val toolsDir = tmp.newFolder("tools-modes")
        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        val dir = File(toolsDir, placed.dirName)
        fun modeOf(file: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

        try {
            assertEquals("rwxr-xr-x", modeOf(dir))
            assertEquals("rwxr-xr-x", modeOf(File(dir, "files/bin")))
            assertEquals("r-xr-xr-x", modeOf(File(dir, "files/readonly-dir")))
            assertEquals("rwxr-xr-x", modeOf(File(dir, "files/implicit")))
            assertEquals("rw-r--r--", modeOf(File(dir, "toolmanifest.vdf")))
            assertEquals("rwxr-xr-x", modeOf(File(dir, "files/bin/prog755")))
            assertEquals("r-xr-xr-x", modeOf(File(dir, "files/bin/prog555")))
            assertEquals("r--r--r--", modeOf(File(dir, "files/readonly-dir/ro444")))
            assertEquals("rw-rw-rw-", modeOf(File(dir, "files/implicit/data666")))
        } finally {
            File(dir, "files/readonly-dir").setWritable(true, true)
        }
    }

    @Test fun backupSurvivesUntilSteamCompatibilitySucceedsAndRestoresOnFailure() {
        val toolsDir = tmp.newFolder("tools-backup-lifecycle")
        val existing = File(toolsDir, "DroidDeck-Proton-11-99").apply {
            mkdirs()
            File(this, "proton").writeText("previous-build")
        }
        val archive = File(tmp.root, "backup-lifecycle.tar.gz").also {
            writeCompressed(it, standardProtonTarBytes()) { os -> GZIPOutputStream(os) }
        }

        val firstPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertTrue(firstPlaced.backup?.isDirectory == true)
        assertThrows(java.io.IOException::class.java) {
            ProtonExtras.finalizeNativeInstall(toolsDir, firstPlaced) {
                throw java.io.IOException("guest could not start")
            }
        }
        assertEquals("previous-build", File(existing, "proton").readText())
        assertFalse(File(toolsDir, ".droiddeck-download/replaced").exists())

        val secondPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals(127, ProtonExtras.finalizeNativeInstall(toolsDir, secondPlaced) { 127 })
        assertEquals("previous-build", File(existing, "proton").readText())
        assertFalse(File(toolsDir, ".droiddeck-download/replaced").exists())

        val thirdPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals(0, ProtonExtras.finalizeNativeInstall(toolsDir, thirdPlaced) { 0 })
        assertEquals("#!/usr/bin/env python3\n", File(existing, "proton").readText())
        assertFalse(File(toolsDir, ".droiddeck-download/replaced").exists())
    }

    @Test fun firstInstallIsRemovedWhenSteamCompatibilityFails() {
        val toolsDir = tmp.newFolder("tools-first-install-fail")
        val archive = File(tmp.root, "first-install-fail.tar.gz").also {
            writeCompressed(it, standardProtonTarBytes()) { os -> GZIPOutputStream(os) }
        }

        val firstPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals(null, firstPlaced.backup)
        assertTrue(File(toolsDir, firstPlaced.dirName).isDirectory)
        assertThrows(java.io.IOException::class.java) {
            ProtonExtras.finalizeNativeInstall(toolsDir, firstPlaced) {
                throw java.io.IOException("guest could not start")
            }
        }
        assertFalse(File(toolsDir, firstPlaced.dirName).exists())
        assertFalse(File(toolsDir, ".droiddeck-download/discard").exists())

        val secondPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals(null, secondPlaced.backup)
        assertEquals(127, ProtonExtras.finalizeNativeInstall(toolsDir, secondPlaced) { 127 })
        assertFalse(File(toolsDir, secondPlaced.dirName).exists())
        assertFalse(File(toolsDir, ".droiddeck-download/discard").exists())
        assertFalse(File(toolsDir, ".droiddeck-download/pending").exists())

        val crashedPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertTrue(File(toolsDir, crashedPlaced.dirName).isDirectory)
        assertTrue(File(toolsDir, ".droiddeck-download/pending/${crashedPlaced.dirName}").isFile)
        ProtonExtras.restoreBackups(toolsDir)
        assertFalse(File(toolsDir, crashedPlaced.dirName).exists())
        assertFalse(File(toolsDir, ".droiddeck-download/pending").exists())

        val succeededPlaced = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertEquals(0, ProtonExtras.finalizeNativeInstall(toolsDir, succeededPlaced) { 0 })
        assertTrue(File(toolsDir, succeededPlaced.dirName).isDirectory)
        assertFalse(File(toolsDir, ".droiddeck-download/pending").exists())
        ProtonExtras.restoreBackups(toolsDir)
        assertTrue(File(toolsDir, succeededPlaced.dirName).isDirectory)
    }

    @Test fun perBuildBackupIsPreservedAcrossOtherBuildsAndRestoredOrCleaned() {
        val toolsDir = tmp.newFolder("tools-per-build-backup")
        val otherBackup = File(toolsDir, ".droiddeck-download/replaced/Other-Proton").apply {
            mkdirs()
            File(this, "proton").writeText("other-previous")
        }
        File(toolsDir, "DroidDeck-Proton-11-99").apply {
            mkdirs()
            File(this, "proton").writeText("old-99")
        }
        val archive = File(tmp.root, "per-build.tar.gz").also {
            writeCompressed(it, standardProtonTarBytes()) { os -> GZIPOutputStream(os) }
        }

        val placed = ProtonExtras.extractProtonArchive(archive, toolsDir)
        assertTrue(otherBackup.isDirectory)
        assertTrue(placed.backup?.isDirectory == true)

        ProtonExtras.discardBackupFor(toolsDir, placed.dirName)
        assertFalse(placed.backup?.exists() == true)
        assertTrue(otherBackup.isDirectory)

        val unfinalizedBackup = File(toolsDir, ".droiddeck-download/replaced/Unfinalized-Proton").apply {
            mkdirs()
            File(this, "proton").writeText("good-previous")
        }
        File(toolsDir, "Unfinalized-Proton").apply {
            mkdirs()
            File(this, "proton").writeText("unfinalized-new")
        }
        val discardedHalfDeleted = File(toolsDir, ".droiddeck-download/discard/Finalized-Proton-123").apply {
            mkdirs()
            File(this, "partial").writeText("trash")
        }
        File(toolsDir, "Finalized-Proton").apply {
            mkdirs()
            File(this, "proton").writeText("finalized-good")
        }

        ProtonExtras.restoreBackups(toolsDir)
        assertEquals("other-previous", File(toolsDir, "Other-Proton/proton").readText())
        assertEquals("good-previous", File(toolsDir, "Unfinalized-Proton/proton").readText())
        assertEquals("finalized-good", File(toolsDir, "Finalized-Proton/proton").readText())
        assertFalse(unfinalizedBackup.exists())
        assertFalse(discardedHalfDeleted.exists())
        assertFalse(File(toolsDir, ".droiddeck-download/discard").exists())
        assertFalse(File(toolsDir, ".droiddeck-download/replaced").exists())
    }
}
