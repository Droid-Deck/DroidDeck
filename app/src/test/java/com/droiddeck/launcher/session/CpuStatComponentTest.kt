package com.droiddeck.launcher.session

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CpuStatComponentTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun writeState(cpuRoot: File, core: Int, state: Int, us: Long): File =
        File(cpuRoot, "cpu$core/cpuidle/state$state/time").apply {
            parentFile!!.mkdirs()
            writeText("$us\n")
        }

    @Test fun preparesAndSamplesCachedIdleFilesAcrossTicks() {
        val cpuRoot = tmp.newFolder("cpu")
        val missingProcStat = File(tmp.root, "no-proc-stat")
        val out = File(tmp.root, "proc-stat")
        val c0s0 = writeState(cpuRoot, 0, 0, 100_000L)
        val c0s1 = writeState(cpuRoot, 0, 1, 200_000L)
        val c1s0 = writeState(cpuRoot, 1, 0, 500_000L)
        // Non-core entries must not be counted as CPU cores.
        File(cpuRoot, "cpuidle").mkdirs()
        File(cpuRoot, "cpufreq").mkdirs()

        var clock = 1_000L
        val component = CpuStatComponent(out, cpuRoot = cpuRoot, procStat = missingProcStat) { clock }
        assertTrue(component.prepare())

        // Advance 500 ms (50 ticks): core 0 adds 200 ms idle (20 idle, 30 busy), core 1 adds 500 ms idle (50 idle, 0 busy).
        clock += 500L
        c0s0.writeText("150000\n")
        c0s1.writeText("350000\n")
        c1s0.writeText("1000000\n")
        component.sample()
        component.write()

        val lines = out.readLines()
        assertEquals("cpu  30 0 0 70 0 0 0 0 0 0", lines[0])
        assertEquals("cpu0 30 0 0 20 0 0 0 0 0 0", lines[1])
        assertEquals("cpu1 0 0 0 50 0 0 0 0 0 0", lines[2])
    }

    @Test fun prepareReturnsFalseWhenProcStatIsReadableOrCpuidleIsMissing() {
        val cpuRoot = tmp.newFolder("cpu-empty")
        val readable = tmp.newFile("proc-stat-readable")
        val out = File(tmp.root, "out")
        writeState(cpuRoot, 0, 0, 100L)
        assertFalse(CpuStatComponent(out, cpuRoot = cpuRoot, procStat = readable).prepare())

        val noIdleRoot = tmp.newFolder("cpu-no-idle")
        File(noIdleRoot, "cpu0").mkdirs()
        assertFalse(CpuStatComponent(out, cpuRoot = noIdleRoot, procStat = File(tmp.root, "missing")).prepare())
    }

    @Test fun readAsciiLongParsesTrimmedIntegersAndRejectsInvalidInput() {
        val f = tmp.newFile("val")
        val buf = ByteArray(64)
        f.writeText("  123456789 \n")
        assertEquals(123456789L, CpuStatComponent.readAsciiLong(f, buf))
        f.writeText("0\n")
        assertEquals(0L, CpuStatComponent.readAsciiLong(f, buf))
        f.writeText("123abc\n")
        assertNull(CpuStatComponent.readAsciiLong(f, buf))
        f.writeText("   \n")
        assertNull(CpuStatComponent.readAsciiLong(f, buf))
    }
}
