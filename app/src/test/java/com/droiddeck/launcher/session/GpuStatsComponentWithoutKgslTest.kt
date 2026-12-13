package com.droiddeck.launcher.session

import com.droiddeck.launcher.hud.HudMetrics
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GpuStatsComponentWithoutKgslTest {
    @get:Rule val tmp = TemporaryFolder()
    private val parts = ArrayList<GpuStatsComponent>()

    private fun component(nodes: List<String>, metrics: HudMetrics? = null) =
        GpuStatsComponent(tmp.newFolder("kgsl-3d0"), tmp.root, metrics, kgsl = false, loadNodes = { nodes }).also { parts += it }

    @After fun reset() {
        parts.forEach { it.stop() }
        KgslBusy.status = "not tried"
        KgslClock.status = "not tried"
    }

    @Test fun noReadableLoadNodeWithoutKgslTurnsTheTimingFeedOn() {
        assertTrue(GpuStatsComponent.noLoadNode(false) { emptyList() })
        assertFalse(GpuStatsComponent.noLoadNode(false) { listOf(MALI_NODE) })
        val identityDir = tmp.newFolder("identity")
        val identityOnly = File(identityDir, "gpuinfo")
        identityOnly.writeText("Mali-G57 MC2\n")
        assertTrue(GpuStatsComponent.noLoadNode(false) { listOf(identityOnly.path) })
        val cumulativeDir = tmp.newFolder("cumulative")
        val cumulative = File(cumulativeDir, "gpuinfo")
        cumulative.writeText("Mali-G57 123\n")
        assertFalse(GpuStatsComponent.noLoadNode(false) { listOf(cumulative.path) })
        val identityOnly = tmp.newFile("gpuinfo")
        identityOnly.writeText("Mali-G57 MC2\n")
        assertTrue(GpuStatsComponent.noLoadNode(false) { listOf(identityOnly.path) })
        val cumulativeDir = tmp.newFolder("gpuinfo-counter")
        val cumulative = File(cumulativeDir, "gpuinfo")
        cumulative.writeText("Mali-G57 MC2\n123 456\n")
        assertFalse(GpuStatsComponent.noLoadNode(false) { listOf(cumulative.path) })
    }

    @Test fun kgslDevicesIgnoreOtherGpusNodes() {
        val decided = GpuStatsComponent.noLoadNode(true) { throw AssertionError("kgsl devices read other GPUs' nodes") }
        assertEquals(GpuStatsComponent.loadBlocked(), decided)
    }

    @Test fun withoutAnyLoadNodeTheHudLoadComesFromVulkanTiming() {
        val gpu = component(emptyList())
        assertTrue(gpu.prepare())
        assertTrue(GpuStatsComponent.sources, GpuStatsComponent.sources.startsWith("gpu_busy_percentage Vulkan timing"))
        assertTrue(File(gpu.dir, "perf_now").isFile)
        assertEquals(emptyList<String>(), gpu.binds())
        assertEquals("", GpuStatsComponent.readerStatus())
    }

    @Test fun aReadableLoadNodeFeedsTheHudInsteadOfTheLayer() {
        val metrics = object : HudMetrics(null) {
            override fun getGpuUsagePercent(): Int? = 37
        }
        val gpu = component(listOf(MALI_NODE), metrics)
        assertTrue(gpu.prepare())
        assertTrue(GpuStatsComponent.sources, GpuStatsComponent.sources.startsWith("gpu_busy_percentage $MALI_NODE"))
        assertTrue(File(gpu.dir, "perf_now").isFile)
        assertEquals("37 %", File(gpu.dir, "gpu_busy_percentage").readText().trim())
        assertEquals("37 %", File(gpu.dir, "perf_now").readText().trim())
        assertFalse(File(GpuStatsComponent.guestLoadDir(tmp.root), "on").exists())
        assertEquals("", GpuStatsComponent.readerStatus())
    }

    private companion object {
        const val MALI_NODE = "/sys/class/misc/mali0/device/utilisation"
    }
}
