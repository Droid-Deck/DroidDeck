package com.droiddeck.launcher.files

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ArchivesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var tree: File
    private val noise = ByteArray(300_000) { (it * 31 + it / 7).toByte() }

    private class Host : ArchiveHost {
        val skipped = ArrayList<Pair<String, FileFault>>()
        override fun checkpoint() = Unit
        override fun onItem(name: String) = Unit
        override fun onBytes(count: Long) = Unit
        override fun place(target: File, size: Long, modified: Long) = target
        override fun skipped(path: String, why: FileFault) { skipped += path to why }
    }

    @Before fun build() {
        tree = tmp.newFolder("game")
        File(tree, "readme.txt").writeText("hello")
        File(tree, "data").mkdir()
        File(tree, "data/level é.bin").writeBytes(noise)
        File(tree, "empty").mkdir()
    }

    private fun assertTree(root: File) {
        assertEquals("hello", File(root, "readme.txt").readText())
        assertArrayEquals(noise, File(root, "data/level é.bin").readBytes())
        assertTrue(File(root, "empty").isDirectory)
    }

    @Test fun cancellingAtTheVeryEndPublishesNothing() {
        var over = false
        val host = object : ArchiveHost by Host() {
            override fun checkpoint() { if (over) throw java.util.concurrent.CancellationException() }
        }
        val last = object : java.io.ByteArrayInputStream("text".toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it < 0) over = true }
        }
        val out = tmp.newFolder("out")
        assertTrue(runCatching { Archives.write(last, File(out, "a"), host) }.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals(0, out.list()!!.size)
        for (format in PackFormat.entries) {
            fun pack(stopAt: Int): Int {
                var asked = 0
                val counting = object : ArchiveHost by Host() {
                    override fun checkpoint() { if (++asked == stopAt) throw java.util.concurrent.CancellationException() }
                }
                runCatching { Archives.pack(listOf(tree), File(out, "a." + format.suffix), format, PackLevel.FAST, null, counting) }
                return asked
            }
            val times = pack(0)
            assertEquals(1, out.list()!!.size)
            out.listFiles()!!.forEach { it.delete() }
            pack(times)
            assertEquals(0, out.list()!!.size)
        }
    }

    @Test fun everyFormatComesBackAsItWent() {
        for (format in PackFormat.entries) for (level in listOf(PackLevel.STORE, PackLevel.NORMAL)) {
            val archive = File(tmp.root, "$format$level." + format.suffix)
            Archives.pack(listOf(tree), archive, format, level, null, Host())
            val names = Archives.list(context, archive, null).map { it.path.trimEnd('/') }.toSet()
            assertTrue("$format: $names", names.containsAll(listOf("game/readme.txt", "game/data/level é.bin", "game/empty")))
            val out = tmp.newFolder("out-$format$level")
            val host = Host()
            Archives.extract(context, archive, out, null, null, "", host)
            assertTree(File(out, "game"))
            assertEquals(format.name, emptyList<Any>(), host.skipped)
        }
    }

    @Test fun passwordsAreAskedForAndChecked() {
        for (format in PackFormat.entries.filter { it.passwords }) {
            val archive = File(tmp.root, "locked." + format.suffix)
            Archives.pack(listOf(tree), archive, format, PackLevel.FAST, "right", Host())
            for ((password, reason) in listOf(null to ArchiveException.Reason.PASSWORD_NEEDED, "wrong" to ArchiveException.Reason.WRONG_PASSWORD)) {
                val error = runCatching { Archives.extract(context, archive, tmp.newFolder(), password, null, "", Host()) }.exceptionOrNull()
                assertEquals("$format with $password", reason, (error as? ArchiveException)?.reason)
            }
            val out = tmp.newFolder("open-$format")
            Archives.extract(context, archive, out, "right", null, "", Host())
            assertTree(File(out, "game"))
        }
    }

    @Test fun onlyWhatWasPickedComesOutBelowItsFolder() {
        for (format in PackFormat.entries) {
            val archive = File(tmp.root, "part." + format.suffix)
            Archives.pack(listOf(tree), archive, format, PackLevel.FAST, null, Host())
            val out = tmp.newFolder("part-$format")
            Archives.extract(context, archive, out, null, setOf("game/data"), "game", Host())
            assertEquals(format.name, listOf("data"), out.list()!!.toList())
            assertArrayEquals(noise, File(out, "data/level é.bin").readBytes())
        }
    }

    @Test fun pathsCannotLeaveTheFolder() {
        val archive = File(tmp.root, "bad.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in listOf("../escaped.txt", "a/../../escaped2.txt", "/abs.txt", "ok.txt")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(1)
                zip.closeEntry()
            }
        }
        val out = tmp.newFolder("inside")
        Archives.extract(context, archive, out, null, null, "", Host())
        assertTrue(File(out, "ok.txt").isFile)
        assertFalse(File(tmp.root, "escaped.txt").exists())
        assertFalse(File(tmp.root, "escaped2.txt").exists())
    }

    @Test fun aWrongEndingDoesNotHideWhatTheFileIs() {
        val zip = File(tmp.root, "mod.zip")
        Archives.pack(listOf(tree), zip, PackFormat.ZIP, PackLevel.FAST, null, Host())
        val archive = File(tmp.root, "mod.7z")
        assertTrue(zip.renameTo(archive))
        assertTrue(Archives.list(context, archive, null).any { it.path.startsWith("game") })
    }

    @Test fun aDamagedArchiveSaysSo() {
        val archive = File(tmp.root, "broken.zip")
        Archives.pack(listOf(tree), archive, PackFormat.ZIP, PackLevel.FAST, null, Host())
        archive.writeBytes(archive.readBytes().copyOf(200))
        try {
            Archives.extract(context, archive, tmp.newFolder(), null, null, "", Host())
            fail("extracted")
        } catch (e: Exception) {
            assertEquals(FileFault.DAMAGED, FileFault.of(e))
        }
    }

    @Test fun packingDoesNotPutTheArchiveInItself() {
        for (format in PackFormat.entries) {
            val archive = File(tree, "self." + format.suffix)
            Archives.pack(listOf(tree), archive, format, PackLevel.FAST, null, Host())
            val names = Archives.list(context, archive, null).map { it.path }
            assertFalse("$format: $names", names.any { it.endsWith("self." + format.suffix) || ".droiddeck-" in it })
            assertTrue(archive.delete())
        }
    }

    @Test fun aFileThatDoesNotMatchItsChecksumReplacesNothing() {
        val archive = File(tmp.root, "flipped.zip")
        Archives.pack(listOf(File(tree, "readme.txt")), archive, PackFormat.ZIP, PackLevel.STORE, null, Host())
        val bytes = archive.readBytes()
        val at = String(bytes, Charsets.ISO_8859_1).indexOf("hello")
        bytes[at] = 'j'.code.toByte()
        archive.writeBytes(bytes)
        val out = tmp.newFolder("kept")
        File(out, "readme.txt").writeText("mine")
        val error = runCatching { Archives.extract(context, archive, out, null, null, "", Host()) }.exceptionOrNull()
        assertEquals(FileFault.DAMAGED, error?.let(FileFault::of))
        assertEquals("mine", File(out, "readme.txt").readText())
        assertEquals(1, out.list()!!.size)
    }

    @Test fun programsStayRunnable() {
        val archive = File(tmp.root, "tool.tar")
        org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(archive.outputStream()).use { tar ->
            for ((name, mode) in listOf("run.sh" to 0b111_101_101, "mine.sh" to 0b111_000_000, "notes" to 0b110_100_100)) {
                tar.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry(name).apply { size = 1; this.mode = mode })
                tar.write(1)
                tar.closeArchiveEntry()
            }
        }
        assertEquals(listOf(0b001_001_001, 0b001_000_000, 0), Archives.list(context, archive, null).map { it.execute })
        val out = tmp.newFolder("tools")
        Archives.extract(context, archive, out, null, null, "", Host())
        org.junit.Assume.assumeTrue("posix" in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews())
        fun runners(name: String) = java.nio.file.Files.getPosixFilePermissions(File(out, name).toPath()).map { it.name }.filter { it.endsWith("_EXECUTE") }.toSet()
        assertEquals(setOf("OWNER_EXECUTE", "GROUP_EXECUTE", "OTHERS_EXECUTE"), runners("run.sh"))
        assertEquals(setOf("OWNER_EXECUTE"), runners("mine.sh"))
        assertEquals(emptySet<String>(), runners("notes"))
    }

    @Test fun whatTheLinuxToolUnpackedCannotLeaveThroughALink() {
        val staging = tmp.newFolder("staging")
        File(staging, "way/planted").apply { parentFile!!.mkdir(); writeText("x") }
        val outside = tmp.newFolder("outside")
        val out = tmp.newFolder("target")
        org.junit.Assume.assumeTrue(runCatching { java.nio.file.Files.createSymbolicLink(File(out, "way").toPath(), outside.toPath()) }.isSuccess)
        // Java on Windows does not follow links when it works out a path.
        org.junit.Assume.assumeTrue(File(out, "way").canonicalPath == outside.canonicalPath)
        val host = Host()
        Archives.publish(staging, staging, out, "", host)
        assertEquals(FileFault.OUTSIDE, host.skipped.single().second)
        assertTrue(outside.list()!!.isEmpty())
    }

    @Test fun aFileInTheWayOfAFolderIsAskedAboutOnce() {
        val archive = File(tmp.root, "way.zip")
        Archives.pack(listOf(tree), archive, PackFormat.ZIP, PackLevel.FAST, null, Host())
        for (keep in listOf(true, false)) {
            val out = tmp.newFolder("way-$keep")
            File(out, "game").writeText("mine")
            var asked = 0
            Archives.extract(context, archive, out, null, null, "", object : ArchiveHost by Host() {
                override fun place(target: File, size: Long, modified: Long): File? {
                    if (size >= 0) return target
                    asked++
                    return if (keep) File(out, "game (1)") else null
                }
            })
            assertEquals(1, asked)
            assertEquals("mine", File(out, "game").readText())
            if (keep) assertTree(File(out, "game (1)")) else assertEquals(listOf("game"), out.list()!!.toList())
        }
    }

    @Test fun aSecondNameInATarGetsTheSameContent() {
        val archive = File(tmp.root, "twins.tar")
        org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(archive.outputStream()).use { tar ->
            tar.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry("bin/tool").apply { size = 4 })
            tar.write("tool".toByteArray())
            tar.closeArchiveEntry()
            for ((name, to) in listOf("bin/alias" to "bin/tool", "bin/lost" to "../outside")) {
                tar.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry(name, org.apache.commons.compress.archivers.tar.TarConstants.LF_LINK).apply { linkName = to })
                tar.closeArchiveEntry()
            }
        }
        val out = tmp.newFolder("twins")
        val host = Host()
        Archives.extract(context, archive, out, null, null, "", host)
        assertEquals("tool", File(out, "bin/alias").readText())
        assertEquals(listOf("bin/lost" to FileFault.LINKS), host.skipped)
        assertFalse(File(out, "bin/lost").exists())
    }

    @Test fun foldersAreMadeUpFromThePaths() {
        val items = listOf(ArchiveItem("a/b/c.txt", false, 5, 1L), ArchiveItem("top.txt", false, 2, 1L), ArchiveItem("../bad", false, 1, 1L))
        val top = PlaceReader.children(File("x.zip"), items, "")
        assertEquals(listOf("a" to true, "top.txt" to false), top.map { it.name to it.isDirectory })
        assertEquals("a/b/c.txt", PlaceReader.children(File("x.zip"), items, "a/b").single().inner)
    }
}
