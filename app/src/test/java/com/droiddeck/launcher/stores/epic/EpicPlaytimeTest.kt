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
}
