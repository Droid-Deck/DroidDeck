package com.droiddeck.launcher.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerHardwareTest {
    private class Fake(val files: Map<String, String>) : SysFs {
        override fun read(path: String) = files[path]
        override fun list(path: String) = files.keys.filter { it.startsWith("$path/") }
            .map { it.removePrefix("$path/").substringBefore('/') }.distinct()
    }

    private val base = mapOf(
        "/sys/devices/system/cpu/cpufreq/policy0/scaling_available_frequencies" to "300000 600000 900000",
        "/sys/devices/system/cpu/cpufreq/policy0/cpuinfo_max_freq" to "1000000",
        "/sys/devices/system/cpu/cpufreq/policy0/cpuinfo_min_freq" to "300000",
        "/sys/devices/system/cpu/cpufreq/policy0/related_cpus" to "0 1 2",
        "/sys/devices/system/cpu/cpufreq/policy3/scaling_available_frequencies" to "500000 1000000",
        "/sys/devices/system/cpu/cpufreq/policy3/cpuinfo_max_freq" to "1500000",
        "/sys/devices/system/cpu/cpufreq/policy3/related_cpus" to "3 4 5 6",
        "/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies" to "680000000 475000000 124800000",
    )

    @Test fun clustersGainTheBoostBinAndSort() {
        val hw = HardwareProbe.read(Fake(base))
        assertEquals(2, hw.clusters.size)
        assertEquals(listOf(300000, 600000, 900000, 1000000), hw.clusters[0].stepsKhz)
        assertEquals(listOf(500000, 1000000, 1500000), hw.clusters[1].stepsKhz)
        assertEquals("0–2", hw.clusters[0].cores)
        assertEquals("3–6", hw.clusters[1].cores)
    }

    @Test fun gpuStepsAscendAndLevelsRunFromTheFastest() {
        val gpu = HardwareProbe.read(Fake(base)).gpu!!
        assertEquals(listOf(124_800_000L, 475_000_000L, 680_000_000L), gpu.stepsHz)
        assertEquals(0, gpu.levelOf(2))
        assertEquals(2, gpu.levelOf(0))
        assertEquals(2, gpu.indexOf(0))
    }

    @Test fun aPolicyWithoutRangeIsDropped() {
        val hw = HardwareProbe.read(Fake(mapOf("/sys/devices/system/cpu/cpufreq/policy0/scaling_available_frequencies" to "300000")))
        assertTrue(hw.clusters.isEmpty())
        assertTrue(!hw.supported)
    }

    @Test fun stockSpansEverything() {
        val hw = HardwareProbe.read(Fake(base))
        val stock = hw.stock()
        assertEquals(ClusterLimit(300000, 1000000), stock.cpu[0])
        assertEquals(GpuLimit(minLevel = 2, maxLevel = 0), stock.gpu)
    }

    @Test fun foreignLimitsAreTheOnesTighterThanStock() {
        val hw = HardwareProbe.read(Fake(base))
        val now = Limits(
            mapOf(0 to ClusterLimit(600000, 900000), 3 to ClusterLimit(500000, 1500000)),
            GpuLimit(minLevel = 1, maxLevel = 0),
        )
        val kinds = ForeignLimits.detect(hw, now).map { it.kind to it.cluster }
        assertEquals(listOf(ForeignLimit.Kind.CPU_MAX to 0), kinds)
        val capped = now.copy(gpu = GpuLimit(minLevel = 2, maxLevel = 1))
        assertEquals(ForeignLimit.Kind.GPU_MAX, ForeignLimits.detect(hw, capped).last().kind)
    }

    @Test fun raisedFloorsAreTheVendorsAndNotReported() {
        val hw = HardwareProbe.read(Fake(base))
        val floors = Limits(mapOf(0 to ClusterLimit(900000, 1000000), 3 to ClusterLimit(1000000, 1500000)), GpuLimit(minLevel = 0, maxLevel = 0))
        assertTrue(ForeignLimits.detect(hw, floors).isEmpty())
    }

    @Test fun ceilingsReadOnlyTheMaximums() {
        val files = base + mapOf(
            "/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq" to "900000",
            "/sys/devices/system/cpu/cpufreq/policy3/scaling_max_freq" to "1500000",
            "/sys/class/kgsl/kgsl-3d0/max_pwrlevel" to "1",
        )
        val fs = Fake(files)
        val c = HardwareProbe.ceilings(fs, HardwareProbe.read(fs))!!
        assertEquals(900000, c.cpu[0]!!.maxKhz)
        assertEquals(1, c.gpu!!.maxLevel)
    }

    @Test fun stockLimitsReportNothing() {
        val hw = HardwareProbe.read(Fake(base))
        assertTrue(ForeignLimits.detect(hw, hw.stock()).isEmpty())
    }

    @Test fun limitsReadBackFromSysfs() {
        val files = base + mapOf(
            "/sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq" to "600000",
            "/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq" to "900000",
            "/sys/devices/system/cpu/cpufreq/policy3/scaling_min_freq" to "500000",
            "/sys/devices/system/cpu/cpufreq/policy3/scaling_max_freq" to "1500000",
            "/sys/class/kgsl/kgsl-3d0/min_pwrlevel" to "1",
            "/sys/class/kgsl/kgsl-3d0/max_pwrlevel" to "0",
        )
        val fs = Fake(files)
        val limits = HardwareProbe.limits(fs, HardwareProbe.read(fs))!!
        assertEquals(ClusterLimit(600000, 900000), limits.cpu[0])
        assertEquals(GpuLimit(1, 0), limits.gpu)
        assertNull(HardwareProbe.limits(Fake(base), HardwareProbe.read(Fake(base))))
    }
}
