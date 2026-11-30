package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
