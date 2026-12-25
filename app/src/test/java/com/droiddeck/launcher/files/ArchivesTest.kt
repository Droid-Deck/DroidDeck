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
        val archive = File(tree, "self.zip")
        Archives.pack(listOf(tree), archive, PackFormat.ZIP, PackLevel.FAST, null, Host())
        assertFalse(Archives.list(context, archive, null).any { it.path.endsWith("self.zip") })
    }

    @Test fun foldersAreMadeUpFromThePaths() {
        val items = listOf(ArchiveItem("a/b/c.txt", false, 5, 1L), ArchiveItem("top.txt", false, 2, 1L), ArchiveItem("../bad", false, 1, 1L))
        val top = PlaceReader.children(File("x.zip"), items, "")
        assertEquals(listOf("a" to true, "top.txt" to false), top.map { it.name to it.isDirectory })
        assertEquals("a/b/c.txt", PlaceReader.children(File("x.zip"), items, "a/b").single().inner)
    }
}
