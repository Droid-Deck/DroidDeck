package com.droiddeck.launcher.stores

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreArchiveUnpackerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun link(at: File, to: File): Boolean =
        runCatching { Files.createSymbolicLink(at.toPath(), to.toPath()) }.isSuccess

    @Test fun linksAreRemovedWithoutTouchingWhatTheyPointAt() {
        val outside = tmp.newFolder("outside").apply { resolve("keep.txt").writeText("keep") }
        val secret = tmp.newFile("secret.txt").apply { writeText("secret") }
        val staged = tmp.newFolder("staged")
        staged.resolve("Data").mkdirs()
        staged.resolve("Data/plugin.dll").writeText("dll")
        assumeTrue("this host cannot make symbolic links", link(staged.resolve("Data/linked"), outside))
        assumeTrue(link(staged.resolve("secret.txt"), secret))

        assertEquals(2, StoreArchiveUnpacker.dropLinks(staged))

        assertFalse(Files.exists(staged.resolve("Data/linked").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(staged.resolve("secret.txt").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("dll", staged.resolve("Data/plugin.dll").readText())
        assertEquals("keep", outside.resolve("keep.txt").readText())
        assertEquals("secret", secret.readText())
    }

    @Test fun mergingKeepsTheFolderItsOwnFilesAndLinks() {
        val outside = tmp.newFolder("outside").apply { resolve("keep.txt").writeText("keep") }
        val work = tmp.newFolder("work")
        work.resolve("Data").mkdirs()
        work.resolve("Data/old.esp").writeText("old")
        work.resolve("readme.txt").writeText("old readme")
        assumeTrue("this host cannot make symbolic links", link(work.resolve("saves"), outside))
        val out = tmp.newFolder("out")
        out.resolve("Data").mkdirs()
        out.resolve("Data/new.esp").writeText("new")
        out.resolve("readme.txt").writeText("new readme")

        StoreArchiveUnpacker.mergeInto(out, work)

        assertEquals("old", work.resolve("Data/old.esp").readText())
        assertEquals("new", work.resolve("Data/new.esp").readText())
        assertEquals("new readme", work.resolve("readme.txt").readText())
        assertTrue(Files.isSymbolicLink(work.resolve("saves").toPath()))
        assertEquals("keep", outside.resolve("keep.txt").readText())
        assertFalse(out.resolve("Data/new.esp").exists())
    }

    @Test fun linksThatOnlyLeadDownInsideTheFolderCanStay() {
        val outside = tmp.newFolder("outside")
        val staged = tmp.newFolder("staged")
        staged.resolve("lib").mkdirs()
        staged.resolve("lib/libfoo.so.1").writeText("so")
        staged.resolve("textures").mkdirs()
        assumeTrue("this host cannot make symbolic links", link(staged.resolve("lib/libfoo.so"), File("libfoo.so.1")))
        link(staged.resolve("alias"), File("textures"))
        link(staged.resolve("lib/up"), File("../textures"))
        link(staged.resolve("lib/self"), File("."))
        link(staged.resolve("away"), outside)

        assertEquals(3, StoreArchiveUnpacker.dropLinks(staged, keepContained = true))

        assertTrue(Files.isSymbolicLink(staged.resolve("lib/libfoo.so").toPath()))
        assertTrue(Files.isSymbolicLink(staged.resolve("alias").toPath()))
        for (gone in listOf("lib/up", "lib/self", "away")) {
            assertFalse(gone, Files.exists(staged.resolve(gone).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        }
    }

    @Test fun readOnlyFoldersCanBeMergedAndDeleted() {
        val out = tmp.newFolder("out")
        out.resolve("Data/Scripts").mkdirs()
        out.resolve("Data/Scripts/a.pex").writeText("a")
        out.resolve("Data/Scripts").setWritable(false)
        out.resolve("Data").setWritable(false)
        val work = tmp.newFolder("work")
        work.resolve("Data").mkdirs()

        StoreArchiveUnpacker.dropLinks(out)
        StoreArchiveUnpacker.mergeInto(out, work)
        StoreArchiveUnpacker.deleteTree(out)

        assertEquals("a", work.resolve("Data/Scripts/a.pex").readText())
        assertFalse(out.exists())
    }

    @Test fun mergingMovesALinkedFolderAsALink() {
        val out = tmp.newFolder("out")
        out.resolve("textures").mkdirs()
        out.resolve("textures/t.dds").writeText("t")
        assumeTrue("this host cannot make symbolic links", link(out.resolve("alias"), File("textures")))
        val work = tmp.newFolder("work")
        work.resolve("alias").mkdirs()

        StoreArchiveUnpacker.mergeInto(out, work)

        assertTrue(Files.isSymbolicLink(work.resolve("alias").toPath()))
        assertEquals("t", work.resolve("textures/t.dds").readText())
    }

    @Test fun aFolderWithoutLinksIsLeftAsItIs() {
        val staged = tmp.newFolder("staged")
        staged.resolve("a/b").mkdirs()
        staged.resolve("a/b/c.txt").writeText("c")
        assertEquals(0, StoreArchiveUnpacker.dropLinks(staged))
        assertTrue(staged.resolve("a/b/c.txt").isFile)
        assertEquals(0, StoreArchiveUnpacker.dropLinks(tmp.root.resolve("missing")))
    }
}
