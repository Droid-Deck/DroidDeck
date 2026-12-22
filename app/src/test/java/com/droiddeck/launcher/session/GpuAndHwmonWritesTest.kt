package com.droiddeck.launcher.session

import com.droiddeck.launcher.hud.HudMetrics
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GpuAndHwmonWritesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val gpus = ArrayList<GpuStatsComponent>()

    @After fun tearDown() {
        gpus.forEach { it.stop() }
        KgslBusy.status = "not tried"
        KgslClock.status = "not tried"
    }

    private fun snapshot(file: File): Pair<java.nio.file.attribute.FileTime, Any?> {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return attrs.lastModifiedTime() to attrs.fileKey()
    }

    @Test fun parseFirstSignedLongMatchesSignedDigitScanAcrossEdgeCases() {
        val cases = listOf(
            "" to null,
            "   \n\t " to null,
            "-" to null,
            "abc" to null,
            "586000000\n" to 586_000_000L,
            "temp: -5 C" to -5L,
            "--42" to -42L,
            "- 42" to 42L,
            "  +123  " to 123L,
            "0" to 0L,
            "-0" to 0L,
            Long.MAX_VALUE.toString() to Long.MAX_VALUE,
            Long.MIN_VALUE.toString() to Long.MIN_VALUE,
            "9223372036854775808" to null,
            "-9223372036854775809" to null,
        )
        for ((input, expected) in cases) {
            assertEquals("input=$input", expected, GpuStatsComponent.parseFirstSignedLong(input))
        }
    }

    @Test fun parseBusyPairHandlesWhitespaceAndRejectsMalformedInput() {
        assertArrayEquals(longArrayOf(1234L, 5678L), GpuStatsComponent.parseBusyPair("   1234   5678\n"))
        assertArrayEquals(longArrayOf(0L, 100L), GpuStatsComponent.parseBusyPair("\t0\t100\r\n"))
        assertArrayEquals(longArrayOf(10L, 20L), GpuStatsComponent.parseBusyPair("10 20 30"))
        assertArrayEquals(longArrayOf(-5L, 25L), GpuStatsComponent.parseBusyPair("-5 +25"))
        assertNull(GpuStatsComponent.parseBusyPair(""))
        assertNull(GpuStatsComponent.parseBusyPair("1234"))
        assertNull(GpuStatsComponent.parseBusyPair("1234 abc"))
        assertNull(GpuStatsComponent.parseBusyPair("10 20 garbage"))
        assertNull(GpuStatsComponent.parseBusyPair("9223372036854775808 100"))
    }

    @Test fun gpuStatsSkipsUnchangedWritesAndRepairsOutOfBandChanges() {
        var usage: Int? = 42
        val metrics = object : HudMetrics(null) {
            override fun getGpuUsagePercent(): Int? = usage
        }
        val gpu = GpuStatsComponent(
            tmp.newFolder("kgsl-3d0"),
            tmp.root,
            metrics,
            kgsl = false,
            loadNodes = { listOf("/sys/class/misc/mali0/device/utilisation") },
        ).also { gpus += it }

        assertTrue(gpu.prepare())
        val busyFile = File(gpu.dir, "gpu_busy_percentage")
        val perfFile = File(gpu.dir, "perf_now")
        assertEquals(" 42 %\n", busyFile.readText())
        assertEquals("42 %  \n", perfFile.readText())
        val writesAfterPrepare = gpu.diskWrites
        assertEquals(2, writesAfterPrepare)

        val busySnap = snapshot(busyFile)
        val perfSnap = snapshot(perfFile)
        gpu.refresh()
        assertEquals(writesAfterPrepare, gpu.diskWrites)
        assertEquals(busySnap, snapshot(busyFile))
        assertEquals(perfSnap, snapshot(perfFile))

        // Aging perf_now past HEARTBEAT_MS refreshes its mtime on an unchanged tick without rewriting bytes,
        // while gpu_busy_percentage stays untouched.
        val staleMs = System.currentTimeMillis() - 6_000L
        assertTrue(perfFile.setLastModified(staleMs))
        assertTrue(busyFile.setLastModified(staleMs))
        gpu.refresh()
        assertEquals(writesAfterPrepare, gpu.diskWrites)
        assertTrue("perf_now mtime should refresh for MangoReadings freshness", perfFile.lastModified() > staleMs + 3_000L)
        assertEquals(staleMs, busyFile.lastModified())

        // A future mtime (e.g. after a device clock rollback) is normalized back to current wall time.
        val futureMs = System.currentTimeMillis() + 60_000L
        assertTrue(perfFile.setLastModified(futureMs))
        val beforeRollbackMs = System.currentTimeMillis()
        gpu.refresh()
        assertEquals(writesAfterPrepare, gpu.diskWrites)
        val normalizedMs = perfFile.lastModified()
        assertTrue("future perf_now mtime should reset near current wall time", normalizedMs >= beforeRollbackMs - 2_000L)
        assertTrue("future perf_now mtime should reset after clock rollback", normalizedMs < futureMs - 30_000L)

        // Out-of-band longer content and deletion are both repaired on an unchanged tick.
        busyFile.writeText("999999999 %\n")
        assertTrue(perfFile.delete())
        gpu.refresh()
        assertEquals(writesAfterPrepare + 2, gpu.diskWrites)
        assertEquals(" 42 %\n", busyFile.readText())
        assertEquals("42 %  \n", perfFile.readText())

        // Changed value updates both files once.
        usage = 85
        gpu.refresh()
        assertEquals(writesAfterPrepare + 4, gpu.diskWrites)
        assertEquals(" 85 %\n", busyFile.readText())
        assertEquals("85 %  \n", perfFile.readText())
    }

    @Test fun gpuMemSkipsUnchangedWritesAndSamplesKgslProcAndMaps() {
        val out = File(tmp.newFolder("hud"), "gpu-mem")
        val kgslRoot = tmp.newFolder("kgsl")
        val procRoot = tmp.newFolder("proc")

        // 1. Readable kgsl/proc directory counts only the session's own GPU PIDs.
        File(procRoot, "123").mkdirs()
        File(kgslRoot, "proc/999").mkdirs()
        File(kgslRoot, "proc/999/gpumem_mapped").writeText("65536")
        File(kgslRoot, "proc/123").mkdirs()
        File(kgslRoot, "proc/123/gpumem_mapped").writeText("4096\n")
        File(kgslRoot, "proc/123/gpumem_unmapped").writeText("1024\n")
        val gpuMem = GpuMemComponent(out, tmp.root, kgslRoot = kgslRoot, procRoot = procRoot)
        assertEquals(5120L, gpuMem.sample())

        gpuMem.write(5120L)
        assertEquals(1, gpuMem.diskWrites)
        assertEquals("5120\n", out.readText())
        val snap = snapshot(out)

        gpuMem.write(5120L)
        assertEquals(1, gpuMem.diskWrites)
        assertEquals(snap, snapshot(out))

        // Aging gpu-mem past HEARTBEAT_MS refreshes its mtime without rewriting or renaming a .tmp file.
        val staleMs = System.currentTimeMillis() - 8_000L
        assertTrue(out.setLastModified(staleMs))
        val staleKey = snapshot(out).second
        gpuMem.write(5120L)
        assertEquals(1, gpuMem.diskWrites)
        assertTrue("gpu-mem mtime should refresh for MangoReadings freshness", out.lastModified() > staleMs + 4_000L)
        assertEquals(staleKey, snapshot(out).second)

        out.writeText("999999\n")
        gpuMem.write(5120L)
        assertEquals(2, gpuMem.diskWrites)
        assertEquals("5120\n", out.readText())

        gpuMem.write(8192L)
        assertEquals(3, gpuMem.diskWrites)
        assertEquals("8192\n", out.readText())

        // 2. Missing kgsl/proc falls back cleanly to /proc/<pid>/maps.
        File(kgslRoot, "proc").deleteRecursively()
        File(procRoot, "456").mkdirs()
        File(procRoot, "456/maps").writeText("10000000-10100000 rw-s 00000000 00:0f 123 /dev/kgsl-3d0\n")
        assertEquals(1024L * 1024L, gpuMem.sample())

        // 3. page_alloc takes precedence when present.
        File(kgslRoot, "page_alloc").writeText("2097152\n")
        assertEquals(2_097_152L, gpuMem.sample())
    }

    @Test fun hwmonSkipsUnchangedFanWritesAndRepairsEdits() {
        val dir = tmp.newFolder("hwmon")
        File(dir, "hwmon1").mkdirs()
        File(dir, "hwmon2").mkdirs()
        val hwmon = HwmonComponent(dir, tmp.root)
        val fan1 = File(dir, "hwmon1/fan1_input")
        val fan2 = File(dir, "hwmon2/fan1_input")

        hwmon.writeFan(2400L)
        assertEquals(2, hwmon.diskWrites)
        assertEquals("  2400\n", fan1.readText())
        assertEquals("  4800\n", fan2.readText())
        val snap1 = snapshot(fan1)
        val snap2 = snapshot(fan2)

        hwmon.writeFan(2400L)
        assertEquals(2, hwmon.diskWrites)
        assertEquals(snap1, snapshot(fan1))
        assertEquals(snap2, snapshot(fan2))

        fan1.writeText("999999999\n")
        hwmon.writeFan(2400L)
        assertEquals(3, hwmon.diskWrites)
        assertEquals("  2400\n", fan1.readText())
        assertEquals(snap2, snapshot(fan2))

        hwmon.writeFan(3000L)
        assertEquals(5, hwmon.diskWrites)
        assertEquals("  3000\n", fan1.readText())
        assertEquals("  6000\n", fan2.readText())
    }
}
