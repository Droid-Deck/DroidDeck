package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpscaleComponentNpuBlockTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ctrl(run: File, backend: String) =
        File(run, "ctrl").apply { writeText("enabled=1\nbackend=$backend\nsharpness=0.55\nnpu_sync=0\n") }

    @Test fun blockingMovesARunningNpuEngineToItsGpuEngine() {
        val run = tmp.root
        val file = ctrl(run, "fsr4_1_full_npu")
        UpscaleComponent.setNpuBlocked(run, true)
        assertTrue(File(run, "npu-blocked").isFile)
        assertEquals("enabled=1\nbackend=fsr4_1_full_gpu\nsharpness=0.55\nnpu_sync=0\n", file.readText())
    }

    @Test fun aGpuEngineIsLeftAlone() {
        val run = tmp.root
        val file = ctrl(run, "xess3_gpu")
        val before = file.readText()
        UpscaleComponent.setNpuBlocked(run, true)
        assertEquals(before, file.readText())
    }

    @Test fun unblockingRemovesTheFlag() {
        val run = tmp.root
        UpscaleComponent.setNpuBlocked(run, true)
        UpscaleComponent.setNpuBlocked(run, false)
        assertFalse(File(run, "npu-blocked").exists())
    }

    @Test fun aRepeatedBlockSwitchesAnNpuEngineTheFirstCallMissed() {
        val run = tmp.root
        UpscaleComponent.setNpuBlocked(run, true)
        val file = ctrl(run, "fsr4_1_lite_npu")
        assertTrue(UpscaleComponent.setNpuBlocked(run, true))
        assertEquals("enabled=1\nbackend=fsr4_1_lite_gpu\nsharpness=0.55\nnpu_sync=0\n", file.readText())
    }

    @Test fun aFailedSwitchIsReported() {
        val run = tmp.root
        UpscaleComponent.setNpuBlocked(run, true)
        ctrl(run, "fsr4_1_full_npu")
        run.setWritable(false) // the marker is there, but the control file cannot be replaced
        try {
            assertFalse(UpscaleComponent.setNpuBlocked(run, true))
        } finally {
            run.setWritable(true)
        }
    }
}
