package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class PageCacheTrimTest {
    private val meminfo = "MemFree:         1048576 kB\nActive(file):    2097152 kB\nInactive(file):  1048576 kB\n"

    private fun mem(freeMb: Long, fileMb: Long) = PageCacheTrim.Mem(freeMb * 1024, fileMb * 1024)

    @Test fun parsesFreeAndFileLru() = assertEquals(PageCacheTrim.Mem(1048576, 3145728), PageCacheTrim.parse(meminfo))

    @Test fun rejectsMissingFields() {
        assertNull(PageCacheTrim.parse("MemFree: 1 kB\n"))
        assertNull(PageCacheTrim.parse("MemFree: 1 kB\nActive(file): 2 kB\n"))
    }

    @Test fun trimsWhenCacheBuiltUpAndFreeIsLow() = assertTrue(PageCacheTrim.shouldTrim(mem(2000, 2000), 1000 * 1024))

    @Test fun skipsSmallBuildUp() = assertFalse(PageCacheTrim.shouldTrim(mem(2000, 1200), 1000 * 1024))

    @Test fun skipsWhenPlentyFree() = assertFalse(PageCacheTrim.shouldTrim(mem(6000, 5000), 1000 * 1024))

    @Test fun lowFreeAcceptsSmallerBuildUp() = assertTrue(PageCacheTrim.shouldTrim(mem(500, 1200), 1000 * 1024))

    @Test fun noNewFileCacheNeedsNoTrim() = assertFalse(PageCacheTrim.shouldTrim(mem(500, 900), 1000 * 1024))

    @Test fun describesWhatWasDropped() = assertEquals(
        "trim: free 2000 -> 2600 MB, file cache 2000 -> 1400 MB, 4 file(s), 1 failed, 12 ms",
        PageCacheTrim.describe(PageCacheTrim.Trim(mem(2000, 2000), mem(2600, 1400), 4, 1, 12)),
    )

    @get:Rule val temporary = TemporaryFolder()

    private class Harness(val root: File) {
        var current = PageCacheTrim.Mem(500 * 1024, 1024 * 1024)
        var now = 0L
        var active = true
        var reads = 0
        val advised = mutableListOf<String>()
        val reports = mutableListOf<String>()
        var onAdvice: () -> Unit = {}
        val worker = PageCacheTrim.Worker(
            { listOf(root) }, { active }, { reads++; current }, { now },
            { advised.add(it); onAdvice(); 0 }, { reports.add(it) },
        )
        fun grow() { current = current.copy(fileKb = current.fileKb + 128 * 1024) }
    }

    private fun large(root: File, name: String): File = File(root, name).also {
        RandomAccessFile(it, "rw").use { handle -> handle.setLength(8L shl 20) }
    }

    @Test fun startupAndInvalidSamplesDoNotDiscardWarmCache() {
        val root = temporary.newFolder()
        large(root, "data")
        val h = Harness(root)
        h.worker.poll()
        h.worker.poll()
        assertTrue(h.advised.isEmpty())
        h.grow()
        h.worker.poll()
        assertEquals(1, h.advised.size)
        var sample: PageCacheTrim.Mem? = null
        val worker = PageCacheTrim.Worker({ error("unexpected scan") }, { true }, { sample }, { 0L },
            { error("unexpected advice") }, { error("unexpected report") })
        worker.poll()
        sample = mem(500, 4096)
        worker.poll()
        worker.poll()
    }

    @Test fun cancellationStopsAdviceAndReportingAndRestartGetsFreshBaseline() {
        val root = temporary.newFolder()
        large(root, "a")
        large(root, "b")
        val h = Harness(root)
        h.worker.poll()
        h.grow()
        h.onAdvice = { h.active = false }
        h.worker.poll()
        assertEquals(1, h.advised.size)
        assertTrue(h.reports.isEmpty())
        val replacement = Harness(root)
        replacement.current = h.current
        replacement.worker.poll()
        assertTrue(replacement.advised.isEmpty())
        h.worker.poll()
        assertEquals(1, h.advised.size)
    }

    @Test fun cancellationDuringRootSelectionStopsTraversal() {
        val root = temporary.newFolder()
        large(root, "a")
        var active = true
        var sample = mem(500, 1024)
        val worker = PageCacheTrim.Worker({ active = false; listOf(root) }, { active },
            { sample }, { 0L }, { error("cancelled advice") }, { error("cancelled report") })
        worker.poll()
        sample = mem(500, 2048)
        worker.poll()
    }

    @Test fun cooldownStartsAtCompletionAndRescansAreBounded() {
        val root = temporary.newFolder()
        large(root, "a")
        val h = Harness(root)
        h.worker.poll()
        h.grow()
        h.onAdvice = { h.now += 40_000 }
        h.worker.poll()
        large(root, "b")
        h.grow()
        h.now += 29_999
        h.worker.poll()
        assertEquals(1, h.advised.size)
        h.now++
        h.onAdvice = {}
        h.worker.poll()
        assertEquals(2, h.advised.size)
        h.now = 120_000
        h.grow()
        h.worker.poll()
        assertEquals(4, h.advised.size)
    }

    @Test fun excludesSmallFilesAndLinksAndOtherStorage() {
        val root = temporary.newFolder()
        val outside = temporary.newFolder()
        val allowed = large(root, "payload")
        val other = large(outside, "payload")
        File(root, "small").writeText("small")
        Files.createSymbolicLink(File(root, "link").toPath(), other.toPath())
        Files.createSymbolicLink(File(root, "directory").toPath(), outside.toPath())
        val h = Harness(root)
        h.worker.poll()
        h.grow()
        h.worker.poll()
        assertEquals(listOf(allowed.canonicalPath), h.advised)
        assertTrue(other.exists())
        assertEquals("small", File(root, "small").readText())
    }

    @Test fun highFreeMemoryDoesNotTouchAnyProgramFiles() {
        val root = temporary.newFolder()
        large(root, "program-one")
        large(root, "program-two")
        val h = Harness(root)
        h.current = mem(6000, 1024)
        h.worker.poll()
        h.current = mem(6000, 8192)
        h.worker.poll()
        assertTrue(h.advised.isEmpty())
        assertTrue(h.reports.isEmpty())
    }

    @Test fun emptyScansAreThrottledAndEventuallyDiscoverNewFiles() {
        val root = temporary.newFolder()
        val h = Harness(root)
        h.worker.poll()
        h.grow()
        h.worker.poll()
        assertEquals(1, h.reports.size)
        large(root, "new")
        h.now = 30_000
        h.grow()
        h.worker.poll()
        assertTrue(h.advised.isEmpty())
        h.now = 120_000
        h.grow()
        h.worker.poll()
        assertEquals(1, h.advised.size)
    }

    @Test fun cancellationDuringFinalSampleSuppressesReporting() {
        val root = temporary.newFolder()
        large(root, "a")
        var active = true
        var reads = 0
        var advised = 0
        val worker = PageCacheTrim.Worker({ listOf(root) }, { active }, {
            reads++
            if (reads == 3) active = false
            mem(500, if (reads == 1) 1024 else 2048)
        }, { 0L }, { advised++; 0 }, { error("cancelled report") })
        worker.poll()
        worker.poll()
        assertEquals(1, advised)
        assertFalse(active)
    }
}
