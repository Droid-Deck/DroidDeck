package com.droiddeck.launcher.session

import com.droiddeck.launcher.ui.npuPrepFill
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleNpuCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun theKeyNamesArchRuntimeAndData() {
        val bundled = UpscaleNpuCache.runtimeId(UpscaleComponent.Npu("v79", systemLibs = false), fingerprint = "a")
        assertTrue(bundled.matches(Regex("qnn-[0-9a-f]{8}")))
        val system = UpscaleNpuCache.runtimeId(UpscaleComponent.Npu("v85", systemLibs = true), fingerprint = "brand/device:15/build")
        assertTrue(system.startsWith("system-"))
        assertNotEquals(system, UpscaleNpuCache.runtimeId(UpscaleComponent.Npu("v85", systemLibs = true), fingerprint = "brand/device:16/build"))
        assertEquals("neuralscale-" + UpscaleComponent.UPSTREAM_COMMIT.take(8), UpscaleNpuCache.dataVersion)
        assertEquals("v79_qnn-1a2b3c4d_neuralscale-71c140d9", UpscaleNpuCache.key("v79", "qnn-1a2b3c4d", "neuralscale-71c140d9"))
        assertEquals("v79_a_b_c", UpscaleNpuCache.key("v79", "a/b", "c"))
    }

    @Test fun theArchFolderLinksToTheKeptCacheAndOldCachesMoveIn() {
        val root = tmp.newFolder("npu-cache")
        val fsr4 = tmp.newFolder("data", "fsr4")
        File(root, "v79_old_neuralscale-0").apply { mkdirs(); File(this, "x_cache.bin").writeText("old") }
        val real = File(fsr4, "v79").apply { mkdirs() }
        File(real, "fsr412_lite_zc_s8_cache.bin").writeText("graph")

        val dir = UpscaleNpuCache.link(root, fsr4, "v79", "v79_new")!!
        val link = File(fsr4, "v79").toPath()
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(dir.absolutePath, Files.readSymbolicLink(link).toString())
        assertEquals("graph", File(dir, "fsr412_lite_zc_s8_cache.bin").readText())
        assertEquals(listOf("v79_new"), root.list()!!.toList())
        assertEquals(UpscaleNpuCache.LITE.files[0], UpscaleNpuCache.cached(root, "v79_new", UpscaleNpuCache.LITE)!!.name)
        assertNull(UpscaleNpuCache.cached(root, "v79_new", UpscaleNpuCache.FULL))

        // Again: nothing changes; another key replaces the link and drops the old cache.
        assertEquals(dir, UpscaleNpuCache.link(root, fsr4, "v79", "v79_new"))
        val next = UpscaleNpuCache.link(root, fsr4, "v79", "v79_next")!!
        assertEquals(next.absolutePath, Files.readSymbolicLink(link).toString())
        assertFalse(dir.exists())
        // No key (NPU not usable): only the link goes.
        assertNull(UpscaleNpuCache.link(root, fsr4, "v79", null))
        assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(next.isDirectory)
    }

    @Test fun theU8FallbackCountsAsTheGraphsCache() {
        val root = tmp.newFolder("npu-cache")
        File(root, "k").mkdirs()
        File(File(root, "k"), "fsr411_full_zc_i8_v2_cache.bin").writeText("u8")
        assertEquals("fsr411_full_zc_i8_v2_cache.bin", UpscaleNpuCache.cached(root, "k", UpscaleNpuCache.FULL)!!.name)
        File(File(root, "k"), "fsr412_lite_zc_s8_cache.bin").createNewFile()
        assertNull(UpscaleNpuCache.cached(root, "k", UpscaleNpuCache.LITE))
    }

    @Test fun progressIsExactAtEachGraphAndEstimatedInBetween() {
        val st = mapOf("state" to "running", "graph" to "full", "ts" to "1000", "index" to "1", "total" to "2",
            "since" to "1000", "expect" to "4000")
        assertEquals(0.75f, UpscaleNpuCache.fraction(st, 3000L), 0.001f)
        // Never past 95 % of the step while that graph builds, however long it takes.
        assertEquals((1 + 0.95f) / 2, UpscaleNpuCache.fraction(st, 60_000L), 0.001f)
        assertEquals(0.5f, UpscaleNpuCache.fraction(st, 1000L), 0.001f)
        val state = UpscaleNpuCache.prepState(true, setOf("lite"), st, 3000L)
        assertEquals("full", state.running)
        assertFalse(state.allReady)
        assertEquals(0.75f, npuPrepFill(state)!!, 0.001f)
    }

    @Test fun aDeadPrepAndAFailureAreNotShownAsRunning() {
        val stale = mapOf("state" to "running", "graph" to "lite", "ts" to "0")
        assertNull(UpscaleNpuCache.prepState(true, emptySet(), stale, 11L * 60L * 1000L).running)
        val died = UpscaleNpuCache.prepState(true, emptySet(), mapOf("state" to "running", "ts" to "5"), 10L, died = true)
        assertNull(died.running)
        assertEquals("", died.failed)
        val failed = UpscaleNpuCache.prepState(true, emptySet(), mapOf("state" to "failed", "error" to "qnn_dev_0x1", "ts" to "5"), 10L)
        assertEquals("qnn_dev_0x1", failed.failed)
        assertNull(npuPrepFill(failed))
        val ready = UpscaleNpuCache.prepState(true, setOf("lite", "full"), mapOf("state" to "done"), 10L)
        assertTrue(ready.allReady)
        assertEquals(1f, npuPrepFill(ready)!!, 0f)
        assertFalse(UpscaleNpuCache.prepState(false, setOf("lite", "full"), emptyMap(), 10L).allReady)
    }

    @Test fun theStatusFileParses() {
        assertEquals(mapOf("state" to "running", "error" to ""), UpscaleNpuCache.parseStatus(listOf("state=running", "error=", "junk")))
    }
}
