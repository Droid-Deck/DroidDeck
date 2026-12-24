package com.droiddeck.launcher.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CpuCoresTest {
    private val every = (0..7).toSet()
    private val threeSizes = every.associateWith { if (it < 3) 280 else if (it < 7) 855 else 1024 }
    private val oneSize = every.associateWith { 1024 }

    private fun beside(session: Set<Int>, capacity: Map<Int, Int>, single: Set<Int> = emptySet(), allowed: Set<Int> = every) =
        CpuCores.besideGames(allowed, CpuCores.GameCores(session, single), capacity)

    @Test fun workBesideGamesGetsTheCoresTheyAreKeptOff() {
        assertEquals(setOf(0, 1, 2), beside(setOf(3, 4, 5, 6, 7), threeSizes))
        assertEquals(setOf(4, 5, 6, 7), beside(setOf(0, 1, 2, 3), oneSize))
    }

    @Test fun theSlowestOfSeveralFreeSizesAreTaken() {
        assertEquals(setOf(0, 1, 2), beside(setOf(4, 5), threeSizes))
        assertEquals(setOf(3, 6), beside(setOf(0, 1, 2, 4, 5), threeSizes))
    }

    @Test fun aFastCoreIsTakenIfItIsTheOnlyFreeOne() {
        assertEquals(setOf(7), beside(setOf(0, 1, 2, 3, 4, 5, 6), threeSizes))
    }

    @Test fun everyFreeCoreIsTakenIfTheirSpeedIsUnknown() {
        assertEquals(setOf(0, 1, 2, 3), beside(setOf(4, 5, 6, 7), emptyMap()))
        assertEquals(setOf(0, 1, 2, 3), beside(setOf(4, 5, 6, 7), threeSizes - 1))
    }

    @Test fun onlyCoresTheThreadMayUseAreTaken() {
        assertEquals(setOf(2), beside(setOf(3, 4, 5, 6, 7), threeSizes, allowed = setOf(2, 3, 4)))
        assertEquals(emptySet<Int>(), beside(setOf(3, 4, 5, 6, 7), threeSizes, allowed = setOf(3, 4)))
    }

    @Test fun aGameOnEveryCoreLeavesNoneOfOneSize() {
        assertEquals(emptySet<Int>(), beside(emptySet(), oneSize))
        assertEquals(emptySet<Int>(), beside(emptySet(), emptyMap()))
    }

    @Test fun gamesOnEveryCoreLeaveTheLittleOnes() {
        assertEquals(setOf(0, 1, 2), beside(emptySet(), threeSizes))
        assertEquals(setOf(1), beside(emptySet(), threeSizes, allowed = setOf(1, 3, 4)))
        assertEquals(emptySet<Int>(), beside(emptySet(), threeSizes, allowed = setOf(3, 4, 7)))
        assertEquals(setOf(2), beside(emptySet(), threeSizes, single = setOf(0, 1)))
    }

    @Test fun coresOfHalfTheSpeedAreNotLittle() {
        fun sizes(slow: Int) = every.associateWith { if (it < 6) slow else 1024 }
        assertEquals(emptySet<Int>(), beside(emptySet(), sizes(512)))
        assertEquals(setOf(0, 1, 2, 3, 4, 5), beside(emptySet(), sizes(511)))
    }

    @Test fun coresOfASingleGameAreNeverTaken() {
        assertEquals(setOf(2), beside(setOf(3, 4, 5, 6, 7), threeSizes, single = setOf(0, 1)))
        assertEquals(setOf(6, 7), beside(setOf(4, 5), oneSize, single = setOf(0, 1, 2, 3)))
        assertEquals(emptySet<Int>(), beside(setOf(3, 4, 5, 6, 7), threeSizes, single = setOf(0, 1, 2)))
    }

    @Test fun theListsOfSingleGamesAreReadAsTheirLaunchReadsThem() {
        assertEquals(CpuCores.GameCores(emptySet(), emptySet()), CpuCores.gameCores("", emptyList()))
        assertEquals(setOf(0, 2, 3, 4, 6), CpuCores.gameCores("", listOf("2-4, 6", "3", "0")).single)
        assertEquals(setOf(0, 1, 2), CpuCores.gameCores("", listOf("\t0-2\t")).single)
        assertEquals(setOf(5), CpuCores.gameCores("", listOf("5\n", "6,\t7")).single)
        assertEquals(setOf(0, 1, 2), CpuCores.gameCores("", listOf("\u0660-\u0662")).single)
        assertEquals(setOf(2), CpuCores.gameCores("", listOf("", "all", "4,x", "5-", "2")).single)
    }

    @Test fun capacitiesAreReadForEveryCoreOrNotAtAll() {
        val dir = Files.createTempDirectory("dd-cpu").toFile()
        fun write(core: Int, text: String) = File(dir, "cpu$core").apply { mkdirs() }.resolve("cpu_capacity").writeText(text)
        try {
            write(0, "325\n")
            write(1, "1024\n")
            assertEquals(mapOf(0 to 325, 1 to 1024), CpuCores.capacities(dir, listOf(0, 1)))
            assertEquals(emptyMap<Int, Int>(), CpuCores.capacities(dir, listOf(0, 1, 2)))
            // The clock does not stand in: a little core can run at more than half the fastest one's.
            File(dir, "cpu2/cpufreq").apply { mkdirs() }.resolve("cpuinfo_max_freq").writeText("2016000\n")
            assertEquals(emptyMap<Int, Int>(), CpuCores.capacities(dir, listOf(0, 1, 2)))
            for (bad in listOf("", "0\n", "fast\n")) {
                write(1, bad)
                assertEquals(emptyMap<Int, Int>(), CpuCores.capacities(dir, listOf(0, 1)))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun masksCountCoresFromTheLowestBit() {
        val mask = byteArrayOf(7, 0x81.toByte(), 0, 0, 0, 0, 0, 0x80.toByte())
        assertEquals(setOf(0, 1, 2, 8, 15, 63), CpuCores.ofMask(mask))
        assertArrayEquals(mask, CpuCores.toMask(setOf(0, 1, 2, 8, 15, 63), 8))
    }
}
