package com.droiddeck.launcher.hud

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HudMetricsParsingTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun parseProcStatAggregateAndPerCoreMatchExpectedTotals() {
        val out = LongArray(2)
        assertTrue(HudMetrics.parseProcStatAggregate("cpu  100 20 30 400 50 6 7 8 0 0", out))
        assertEquals(621L, out[0])
        assertEquals(450L, out[1])

        assertFalse(HudMetrics.parseProcStatAggregate("cpu0 100 20 30 400", out))
        assertFalse(HudMetrics.parseProcStatAggregate("cpu  100 20 30", out))
        assertFalse(HudMetrics.parseProcStatAggregate("cpu  100 20 bad 400", out))

        assertEquals(7, HudMetrics.parseProcStatPerCore("cpu7 10 20 30 40 50 60", out))
        assertEquals(210L, out[0])
        assertEquals(90L, out[1])
        assertEquals(-1, HudMetrics.parseProcStatPerCore("cpu  10 20 30 40", out))
        assertEquals(-1, HudMetrics.parseProcStatPerCore("cpu7 10 bad 30 40", out))
    }

    @Test fun readTimeInStateParsesTableAndSkipsMalformedLines() {
        val file = File(tmp.root, "time_in_state").apply {
            writeText(
                """
                300000 120
                1804800   4500
                bad line
                2419200 99
                """.trimIndent() + "\n"
            )
        }
        val table = HudMetrics.readTimeInState(file.path)
        assertNotNull(table)
        assertArrayEquals(longArrayOf(300_000L, 1_804_800L, 2_419_200L), table!![0])
        assertArrayEquals(longArrayOf(120L, 4500L, 99L), table[1])
    }

    @Test fun parseNetDevLineExtractsRxAndTxAndSkipsLoopback() {
        val out = LongArray(2)
        assertFalse(HudMetrics.parseNetDevLine("Inter-|   Receive | Transmit", out))
        assertFalse(HudMetrics.parseNetDevLine("    lo: 1234 10 0 0 0 0 0 0 5678 10 0 0 0 0 0 0", out))
        assertTrue(HudMetrics.parseNetDevLine(" wlan0:  987654 100 0 0 0 0 0 0   432100 50 0 0 0 0 0 0", out))
        assertEquals(987_654L, out[0])
        assertEquals(432_100L, out[1])
        assertFalse(HudMetrics.parseNetDevLine(" wlan0: 100 200 300", out))
    }

    @Test fun parseMeminfoPercentAndPairHelpersHandleEdgeCases() {
        assertEquals(8_388_608L, HudMetrics.parseMeminfoKb("SwapTotal:       8388608 kB"))
        assertEquals(-1L, HudMetrics.parseMeminfoKb("SwapTotal:"))

        assertEquals(42, HudMetrics.parsePercentFromLine("  42%  "))
        assertEquals(100, HudMetrics.parsePercentFromLine("load: 150%"))
        assertNull(HudMetrics.parsePercentFromLine("   "))
        assertNull(HudMetrics.parsePercentFromLine(null))

        val pair = LongArray(2)
        assertTrue(HudMetrics.parsePairOfLongs("  25000   100000 ", pair))
        assertEquals(25_000L, pair[0])
        assertEquals(100_000L, pair[1])
        assertFalse(HudMetrics.parsePairOfLongs("25000", pair))
        assertFalse(HudMetrics.parsePairOfLongs("25000 abc", pair))

        assertEquals(987_654L, HudMetrics.parseLastLong("Mali-G720 123 987654  "))
        assertNull(HudMetrics.parseLastLong("Mali-G720 r0p0"))
    }
}
