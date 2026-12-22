package com.droiddeck.launcher.hud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MangoReadingsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun readings() = MangoReadings(tmp.root, tmp.root)

    @Test fun chipTemperatureUsesWarmerHudReading() {
        assertEquals(58, hotterHudTemperature(58, 43))
        assertEquals(68, hotterHudTemperature(58, 68))
        assertEquals(105, hotterHudTemperature(105, 68))
    }

    @Test fun chipTemperatureDoesNotInventMissingSensorReadings() {
        assertEquals(58, hotterHudTemperature(58, null))
        assertEquals(43, hotterHudTemperature(null, 43))
        assertNull(hotterHudTemperature(null, null))
    }

    @Test fun cpuLoadFollowsMangoHudsFormulaAndTruncates() {
        val stat = File(tmp.root, "stat")
        val m = readings()
        stat.writeText("cpu  1000 100 500 8000 400 50 50 0 200 0\ncpu0 500 50 250 4000 200 25 25 0 100 0\ncpu1 500 50 250 4000 200 25 25 0 100 0\nintr 0\n")
        m.cpu(stat)
        stat.writeText("cpu  1500 100 700 8600 500 60 70 10 300 0\ncpu0 900 50 400 4100 250 30 35 10 200 0\ncpu1 600 50 300 4500 250 30 35 0 100 0\nintr 0\n")
        val cpu = m.cpu(stat)!!
        assertEquals((740 * 100f / 1440).toInt(), cpu.percent)
        assertEquals(51, cpu.percent)
        assertArrayEquals(intArrayOf(((300 + 165 + 10 + 100) * 100f / (300 + 165 + 10 + 100 + 150)).toInt(), ((100 + 65) * 100f / (100 + 65 + 550)).toInt()), cpu.perCore)
    }

    @Test fun resumedCpuSkipsTheGapAndUsesOnlyTheNewInterval() {
        val stat = File(tmp.root, "stat")
        val m = readings()
        stat.writeText("cpu  100 0 0 100 0 0 0 0 0 0\n")
        m.cpu(stat)
        m.pauseCpu()
        stat.writeText("cpu  900 0 0 100 0 0 0 0 0 0\n")
        assertNull(m.cpu(stat))
        stat.writeText("cpu  925 0 0 175 0 0 0 0 0 0\n")
        assertEquals(25, m.cpu(stat)!!.percent)
    }

    @Test fun anUnchangedCounterKeepsTheLastLoad() {
        val stat = File(tmp.root, "stat")
        val m = readings()
        stat.writeText("cpu  100 0 0 100 0 0 0 0 0 0\n")
        m.cpu(stat)
        stat.writeText("cpu  200 0 0 100 0 0 0 0 0 0\n")
        assertEquals(100, m.cpu(stat)!!.percent)
        assertEquals(100, m.cpu(stat)!!.percent)
    }

    private fun battery(status: String, chargeNow: Long, chargeFull: Long, powerUw: Long, currentUa: Long = 1_000_000L) {
        val dir = File(tmp.root, "sys/power_supply/BAT1").apply { mkdirs() }
        File(dir, "status").writeText("$status\n")
        File(dir, "charge_now").writeText("$chargeNow\n")
        File(dir, "charge_full").writeText("$chargeFull\n")
        File(dir, "power_now").writeText("$powerUw\n")
        File(dir, "current_now").writeText("$currentUa\n")
        File(dir, "voltage_now").writeText("4000000\n")
    }

    @Test fun batteryHidesWattsWhileChargingAsMangoHudDoes() {
        battery("Discharging", 3_622_942, 3_854_193, 8_760_000)
        val discharging = readings().battery()!!
        assertEquals(94, discharging.percent)
        assertEquals(8.76f, discharging.watts, 0.001f)
        assertEquals("3 hrs 37 mins", discharging.runtimeText)
        assertFalse(discharging.charging)
        battery("Charging", 3_622_942, 3_854_193, 8_760_000)
        val charging = readings().battery()!!
        assertEquals(0f, charging.watts, 0f)
        assertEquals("Charging", charging.runtimeText)
        assertTrue(charging.charging)
    }

    @Test fun resumedBatteryDropsEstimatesFromBeforeTheGap() {
        val m = readings()
        battery("Discharging", 2_000_000, 3_000_000, 4_000_000, 1_000_000)
        assertEquals("2 hrs", m.battery()!!.runtimeText)
        m.pauseBattery()
        battery("Discharging", 2_000_000, 3_000_000, 2_000_000, 500_000)
        assertEquals("4 hrs", m.battery()!!.runtimeText)
    }

    @Test fun dualBatteryRuntimeSumsBothPacksAndBothCurrents() {
        battery("Discharging", 2_000_000, 3_000_000, 2_000_000, 500_000)
        val second = File(tmp.root, "sys/power_supply/BAT2").apply { mkdirs() }
        File(second, "status").writeText("Discharging\n")
        File(second, "charge_now").writeText("2000000\n")
        File(second, "charge_full").writeText("3000000\n")
        File(second, "power_now").writeText("2000000\n")
        File(second, "current_now").writeText("500000\n")
        File(second, "voltage_now").writeText("4000000\n")
        val result = readings().battery()!!
        assertEquals(67, result.percent)
        assertEquals("4 hrs", result.runtimeText)
        assertEquals(4f, result.watts, 0.001f)
    }

    @Test fun energyOnlyBatteryConvertsEnergyToChargeBeforeEstimatingRuntime() {
        val dir = File(tmp.root, "sys/power_supply/BAT1").apply { mkdirs() }
        File(dir, "status").writeText("Discharging\n")
        File(dir, "energy_now").writeText("4000000\n")
        File(dir, "energy_full").writeText("5000000\n")
        File(dir, "current_now").writeText("1000000\n")
        File(dir, "voltage_now").writeText("4000000\n")
        val result = readings().battery()!!
        assertEquals(80, result.percent)
        assertEquals("1 hr", result.runtimeText)
    }

    @Test fun noBatteryFolderMeansNoReading() {
        assertNull(readings().battery())
    }

    @Test fun diagnosticsIgnoreAnUnexpiredGpuReadingUntilTheProducerUpdatesIt() {
        val feed = File(tmp.newFolder("sys", "kgsl-3d0"), "perf_now")
        feed.writeText("82")
        val requested = System.currentTimeMillis() - 1000L
        assertTrue(feed.setLastModified(requested - 1000L))
        val diagnostics = MangoReadings(tmp.root, tmp.root, gpuSampleAfterMs = requested)
        assertEquals(82, readings().gpuPercent())
        assertNull(diagnostics.gpuPercent())
        assertTrue(feed.setLastModified(requested))
        assertNull(diagnostics.gpuPercent())
        feed.writeText("0")
        assertEquals(0, diagnostics.gpuPercent())
    }

    @Test fun gpuLoadIsTheLeadingNumber() {
        val f = File(tmp.root, "perf_now").apply { writeText("  6 %\n") }
        assertEquals(6.0, MangoReadings.leadingNumber(f)!!, 0.0)
        f.writeText("  -12.5 MHz\nsecond line\n")
        assertEquals(-12.5, MangoReadings.leadingNumber(f)!!, 0.0)
        f.writeText("42. units\n")
        assertEquals(42.0, MangoReadings.leadingNumber(f)!!, 0.0)
        f.writeText(" -abc\n")
        assertNull(MangoReadings.leadingNumber(f))
    }

    @Test fun memoryReadsFieldsInOnePassAndHandlesMissingSwap() {
        val meminfo = File(tmp.root, "meminfo")
        meminfo.writeText(
            "MemTotal:       1000 kB\n" +
                "MemFree:         200 kB\n" +
                "MemAvailable:    400 kB\n" +
                "SwapTotal:       500 kB\n" +
                "SwapFree:        300 kB\n" +
                "HugePages_Total: 0\n",
        )
        val m = readings().memory(meminfo)!!
        assertEquals(600L * 1024, m.usedBytes)
        assertEquals(1000L * 1024, m.totalBytes)
        assertEquals(200L * 1024, m.swapUsedBytes)
        assertEquals(500L * 1024, m.swapTotalBytes)

        meminfo.writeText("MemTotal: 100 kB\nMemAvailable: 25 kB\n")
        val noSwap = readings().memory(meminfo)!!
        assertEquals(75L * 1024, noSwap.usedBytes)
        assertEquals(0L, noSwap.swapTotalBytes)

        meminfo.writeText("MemTotal: 100 kB\n")
        assertNull(readings().memory(meminfo))
    }
}
