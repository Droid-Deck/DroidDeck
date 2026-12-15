package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class PageCacheTrimTest {
    private val meminfo = "MemFree:         1048576 kB\nActive(file):    2097152 kB\nInactive(file):  1048576 kB\n"

    @Test fun parsesFreeAndFileLru() = assertEquals(PageCacheTrim.Mem(1048576, 3145728), PageCacheTrim.parse(meminfo))
    @Test fun rejectsMissingFields() = assertNull(PageCacheTrim.parse("MemFree: 1 kB\n"))
    @Test fun trimsWhenCacheBuiltUpAndFreeIsLow() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(2000 * 1024, 2000 * 1024), 1000 * 1024))
    @Test fun skipsSmallBuildUp() = assertFalse(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(2000 * 1024, 1200 * 1024), 1000 * 1024))
    @Test fun skipsWhenPlentyFree() = assertFalse(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(6000 * 1024, 5000 * 1024), 1000 * 1024))
    @Test fun lowFreeAcceptsSmallerBuildUp() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(500 * 1024, 1200 * 1024), 1000 * 1024))

    @Test fun aQuickRestartReusesOnlyTheSameLibraryUntilTheOriginalDeadline() {
      val card = java.io.File("/storage/card")
      val files = listOf(byteArrayOf(0xff.toByte()))
      val recent = PageCacheTrim.RecentScan()
      val finished = 41_481L
      val deadline = finished + PageCacheTrim.RESCAN_MS

      assertTrue(recent.publish(card, finished, files) { true })
      assertSame(files, recent.lookup(card, deadline - 1))
      assertNull(recent.lookup(java.io.File("/storage/other"), deadline - 1))
      assertNull(recent.lookup(card, deadline))
    }

    @Test fun aCancelledCollectorCannotPublishItsPartialListWhenTheServiceRunsAgain() {
      var running = true
      val active = PageCacheTrim.untilCancelled { running }
      assertTrue(active.asBoolean)
      running = false
      assertFalse(active.asBoolean)
      running = true
      val recent = PageCacheTrim.RecentScan()
      val root = java.io.File("/storage/card")
      assertFalse(recent.publish(root, 0, listOf("partial".toByteArray()), active))
      assertNull(recent.lookup(root, 1))
    }

    @Test fun aCancelledWalkAndAnOldExpiryCannotReplaceANewerScan() {
      val root = java.io.File("/storage/card")
      val recent = PageCacheTrim.RecentScan()
      val current = listOf("current".toByteArray())

      assertTrue(recent.publish(root, 0, emptyList()) { true })
      assertTrue(recent.publish(root, 1000, current) { true })
      assertFalse(recent.publish(root, 2000, listOf("partial".toByteArray())) { false })
      recent.expire(PageCacheTrim.RESCAN_MS)
      assertSame(current, recent.lookup(root, PageCacheTrim.RESCAN_MS))
      recent.expire(PageCacheTrim.RESCAN_MS + 1000)
      assertNull(recent.lookup(root, PageCacheTrim.RESCAN_MS + 1000))
    }

    @Test fun bigFilesSkipLinksButEnterALinkedRoot() {
        fun big(dir: Path, name: String): Path = Files.createFile(dir.resolve(name)).also {
            java.io.RandomAccessFile(it.toFile(), "rw").use { it.setLength(PageCacheTrim.MIN_FILE_BYTES + 1) }
        }
        val base = Files.createTempDirectory("dd-trim")
        try {
            val root = Files.createDirectories(base.resolve("root"))
            val outside = Files.createDirectories(base.resolve("outside"))
            val big = big(root, "big.bin")
            big(Files.createDirectories(root.resolve("sub")), "nested.bin")
            Files.createFile(root.resolve("small.bin"))
            big(outside, "outside.bin")
            Files.createSymbolicLink(root.resolve("linked-dir"), outside)
            Files.createSymbolicLink(root.resolve("linked-file"), big)
            val rootLink = Files.createSymbolicLink(base.resolve("root-link"), root)

            val expected = listOf("big.bin", "nested.bin")
            assertEquals(expected, PageCacheTrim.bigFiles(root.toFile()).map { it.name }.sorted())
            assertEquals(expected, PageCacheTrim.bigFiles(rootLink.toFile()).map { it.name }.sorted())

            val dangling = Files.createSymbolicLink(base.resolve("dangling"), base.resolve("gone"))
            assertTrue(PageCacheTrim.bigFiles(dangling.toFile()).isEmpty())
        } finally {
            base.toFile().deleteRecursively()
        }
    }
}
