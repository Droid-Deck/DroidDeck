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

    @Test fun aFolderWithoutLinksIsLeftAsItIs() {
        val staged = tmp.newFolder("staged")
        staged.resolve("a/b").mkdirs()
        staged.resolve("a/b/c.txt").writeText("c")
        assertEquals(0, StoreArchiveUnpacker.dropLinks(staged))
        assertTrue(staged.resolve("a/b/c.txt").isFile)
        assertEquals(0, StoreArchiveUnpacker.dropLinks(tmp.root.resolve("missing")))
    }
}
