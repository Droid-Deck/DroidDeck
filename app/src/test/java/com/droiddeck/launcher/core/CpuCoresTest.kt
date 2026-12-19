package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CpuCoresTest {
    @Test
    fun tensorG4IsolatesNonPrimeCores() {
        val freqs = mapOf(
            0 to 1.95, 1 to 1.95, 2 to 1.95, 3 to 1.95,
            4 to 2.60, 5 to 2.60, 6 to 2.60,
            7 to 3.105,
        )
        val nonPrime = CpuCores.nonPrimeCores(freqs)
        assertEquals(setOf(0, 1, 2, 3, 4, 5, 6), nonPrime)
        assertEquals("0,1,2,3,4,5,6", CpuCores.nonPrimeList(freqs))
    }

    @Test
    fun dualPrimeClusterIsolatesSixNonPrimeCores() {
        val freqs = (0..5).associateWith { 3.63 } + mapOf(6 to 4.61, 7 to 4.61)
        val nonPrime = CpuCores.nonPrimeCores(freqs)
        assertEquals(setOf(0, 1, 2, 3, 4, 5), nonPrime)
        assertEquals("0,1,2,3,4,5", CpuCores.nonPrimeList(freqs))
    }

    @Test
    fun symmetricCoresReturnEmpty() {
        val freqs = (0..7).associateWith { 2.40 }
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(freqs))
        assertEquals("", CpuCores.nonPrimeList(freqs))
    }

    @Test
    fun evenBigLittleSplitReturnsEmpty() {
        val freqs = (0..3).associateWith { 1.80 } + (4..7).associateWith { 2.40 }
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(freqs))
        assertEquals("", CpuCores.nonPrimeList(freqs))
    }

    @Test
    fun twoOrFewerCoresReturnEmpty() {
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(emptyMap()))
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(mapOf(0 to 2.4)))
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(mapOf(0 to 1.8, 1 to 2.4)))
    }

    @Test
    fun invalidOrMissingFreqReturnsEmpty() {
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(mapOf(0 to 1.95, 1 to 0.0, 2 to 2.6, 3 to 3.1)))
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(mapOf(0 to 1.95, 1 to -1.0, 2 to 2.6, 3 to 3.1)))
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(mapOf(0 to 1.95, 1 to Double.NaN, 2 to 2.6, 3 to 3.1)))
    }

    @Test
    fun fewerThanTwoNonPrimeCoresReturnsEmpty() {
        val oneNonPrime = mapOf(0 to 1.8, 1 to 2.4, 2 to 2.4)
        assertEquals(emptySet<Int>(), CpuCores.nonPrimeCores(oneNonPrime))

        val twoNonPrime = mapOf(0 to 1.8, 1 to 1.8, 2 to 2.4)
        assertEquals(setOf(0, 1), CpuCores.nonPrimeCores(twoNonPrime))
    }

    @Test
    fun gameLaunchListFreesGamesWhenClientIsPinned() {
        val allCores = CpuCores.format(CpuCores.all.toSet())
        assertEquals("", CpuCores.gameLaunchList("", clientPinned = false))
        assertEquals(allCores, CpuCores.gameLaunchList("", clientPinned = true))
        if (CpuCores.all.size > 2) {
            assertEquals("0,1", CpuCores.gameLaunchList("0,1", clientPinned = true))
        }
    }
}
