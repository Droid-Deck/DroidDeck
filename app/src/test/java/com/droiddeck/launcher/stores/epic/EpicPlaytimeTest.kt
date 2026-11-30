package com.droiddeck.launcher.stores.epic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric provides a working org.json; the plain JVM android.jar stubs cannot parse text.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EpicPlaytimeTest {
    @Test
    fun floorsSecondsToMinutes() {
        assertEquals(1721L, EpicPlaytime.steamMinutes(103279L))
        assertEquals(2L, EpicPlaytime.steamMinutes(120L))
        assertEquals(0L, EpicPlaytime.steamMinutes(59L))
        assertEquals(0L, EpicPlaytime.steamMinutes(0L))
    }

    @Test
    fun parsesTheAllEndpointArray() {
        val totals = EpicPlaytime.parse(
            """
            [
              {"accountId": "a", "artifactId": "e8bbb84be35640cda646233152ff3428", "totalTime": 103279},
              {"accountId": "a", "artifactId": "Catnip", "totalTime": 647},
              {"accountId": "a", "artifactId": "NoTime", "totalTime": 0}
            ]
            """.trimIndent(),
        )
        assertEquals(1721L, totals["e8bbb84be35640cda646233152ff3428"])
        assertEquals(10L, totals["Catnip"])
        assertEquals(0L, totals["NoTime"])
        assertEquals(null, totals["missing"])
    }

    @Test
    fun garbageParsesToEmpty() {
        assertTrue(EpicPlaytime.parse("").isEmpty())
        assertTrue(EpicPlaytime.parse("not json").isEmpty())
        assertTrue(EpicPlaytime.parse("{}").isEmpty())
    }

    @Test
    fun firstSyncAdoptsTheServerTotalOnlyWhenAhead() {
        // Steam has local-only minutes (120) while the server has more: raise to the server's total
        assertEquals(EpicPlaytime.SyncPlan(1721L, 1721L), EpicPlaytime.syncPlan(switched = false, baseKnown = false, base = 0L, current = 120L, epic = 1721L))
        // Steam is ahead of a server that never saw this account play: local wins, remember the server level
        assertEquals(EpicPlaytime.SyncPlan(null, 60L), EpicPlaytime.syncPlan(switched = false, baseKnown = false, base = 0L, current = 120L, epic = 60L))
    }

    @Test
    fun switchingAccountsRewritesTheDisplayToTheNewTotalsIncludingZero() {
        assertEquals(EpicPlaytime.SyncPlan(180L, 180L), EpicPlaytime.syncPlan(switched = true, baseKnown = true, base = 1721L, current = 1721L, epic = 180L))
        assertEquals(EpicPlaytime.SyncPlan(0L, 0L), EpicPlaytime.syncPlan(switched = true, baseKnown = true, base = 1721L, current = 1721L, epic = 0L))
    }

    @Test
    fun serverGrowthCarriesLocalResidualForward() {
        // server grew by 20 (PC) while 30 local minutes were never uploaded: 120 + 20 = 140
        assertEquals(EpicPlaytime.SyncPlan(140L, 120L), EpicPlaytime.syncPlan(switched = false, baseKnown = true, base = 100L, current = 120L, epic = 120L))
        // steady state writes nothing
        assertEquals(EpicPlaytime.SyncPlan(null, 1721L), EpicPlaytime.syncPlan(switched = false, baseKnown = true, base = 1721L, current = 1721L, epic = 1721L))
    }

    @Test
    fun restoresASteamFileThatLostItsValue() {
        // cloud rollback / wiped file: the server still knows 1721, restore it
        assertEquals(EpicPlaytime.SyncPlan(1721L, 1721L), EpicPlaytime.syncPlan(switched = false, baseKnown = true, base = 1721L, current = 0L, epic = 1721L))
    }

    @Test
    fun sessionEndUploadsMinutesSinceTheLastSync() {
        // plain session: 60 minutes played, nothing on the server grew
        assertEquals(EpicPlaytime.EndPlan(null, 100L, 60L), EpicPlaytime.endPlan(baseKnown = true, base = 100L, current = 160L, epic = 100L))
        // failed upload earlier: 60 + 30 go out together
        assertEquals(EpicPlaytime.EndPlan(null, 100L, 90L), EpicPlaytime.endPlan(baseKnown = true, base = 100L, current = 190L, epic = 100L))
    }

    @Test
    fun sessionEndAdoptsServerGrowthAndUploadsTheResidual() {
        // the PC added 20 while this device played 30: write 150, upload the 30 played here
        assertEquals(EpicPlaytime.EndPlan(150L, 120L, 30L), EpicPlaytime.endPlan(baseKnown = true, base = 100L, current = 130L, epic = 120L))
        // nothing happened at all
        assertEquals(EpicPlaytime.EndPlan(null, 1721L, 0L), EpicPlaytime.endPlan(baseKnown = true, base = 1721L, current = 1721L, epic = 1721L))
    }
}
