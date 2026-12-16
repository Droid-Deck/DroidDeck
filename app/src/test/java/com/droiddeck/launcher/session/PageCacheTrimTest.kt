package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    @Test fun aQuarterGigabyteReadSinceTheLastTrimCounts() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(2200 * 1024, 1300 * 1024), 1000 * 1024))
    // MemFree counts the Movable zone, which page cache cannot use: a Thor was killed with 3.7 GB free.
    @Test fun trimsWithPlentyFree() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(3700 * 1024, 1300 * 1024), 1000 * 1024))
    @Test fun plentyFreeStillSkipsSmallBuildUp() = assertFalse(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(6000 * 1024, 1200 * 1024), 1000 * 1024))
    @Test fun lowFreeAcceptsSmallerBuildUp() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(500 * 1024, 1200 * 1024), 1000 * 1024))
    @Test fun listIsReusedForTwoMinutes() {
        assertFalse(PageCacheTrim.stale(10_000, 129_999))
        assertTrue(PageCacheTrim.stale(10_000, 130_000))
    }

    private fun paths(vararg names: String) = names.map { it.toByteArray() }
    private fun List<ByteArray>.names() = map { String(it) }

    @Test fun aRefreshedListOwesOnlyItsNewFiles() =
        assertEquals(listOf("/c"), PageCacheTrim.unadvised(paths("/a", "/b"), paths("/a", "/b", "/c"), missed = false).names())

    @Test fun aListATrimWaitedForOwesAllItsFiles() =
        assertEquals(listOf("/a", "/b"), PageCacheTrim.unadvised(null, paths("/a", "/b"), missed = true).names())

    @Test fun aFirstListNoTrimNeededOwesNothing() =
        assertEquals(emptyList<String>(), PageCacheTrim.unadvised(null, paths("/a"), missed = false).names())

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
