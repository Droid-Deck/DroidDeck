package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpscaleLogComponentTest {
    private val status = """
        layer=1
        npu_state=ready
        backend_tag=FSR4.1-Lite-NPU
        render=852x479
        output=1280x720
        gpu_us=3194
        htp_us=5300
        dispatches=6817
        reason=ok_fsr412_lite_npu_async
        ts_ms=1797204804999
    """.trimIndent()

    @Test fun frameTimesDoNotMakeANewStatusLine() {
        val later = status.replace("gpu_us=3194", "gpu_us=2900").replace("ts_ms=1797204804999", "ts_ms=1797204805999")
        assertEquals(UpscaleLogComponent.statusKey(status), UpscaleLogComponent.statusKey(later))
        assertEquals("layer=1 npu_state=ready backend_tag=FSR4.1-Lite-NPU render=852x479 output=1280x720 reason=ok_fsr412_lite_npu_async",
            UpscaleLogComponent.statusKey(status))
    }

    @Test fun aChangedReasonMakesANewStatusLine() {
        val failed = status.replace("reason=ok_fsr412_lite_npu_async", "reason=npu_failed")
        assertTrue(UpscaleLogComponent.statusKey(status) != UpscaleLogComponent.statusKey(failed))
    }

    @Test fun theLaunchScanIsOneLine() {
        assertEquals("app=3094516493 files=nvngx_dlss.dll upscaler=1", UpscaleLogComponent.oneLine("app=3094516493\nfiles=nvngx_dlss.dll\nupscaler=1\n"))
        assertEquals("(empty)", UpscaleLogComponent.oneLine(null))
    }

    @Test fun theNpuCheckSaysWhatWasFound() {
        assertEquals("NPU check: chip CQ8725S, FastRPC yes, NPU ready (v79, DroidDeck's QNN, architecture from chip list)",
            UpscaleLogComponent.npuLine("CQ8725S", true, UpscaleComponent.Npu("v79", systemLibs = false), null))
        assertEquals("NPU check: chip SM8735, FastRPC yes, NPU ready (v73, DroidDeck's QNN, architecture from DSP)",
            UpscaleLogComponent.npuLine("SM8735", true, UpscaleComponent.Npu("v73", systemLibs = false, fromDsp = true), null))
        assertEquals("NPU check: chip CQ8725S, FastRPC no, NPU switched off (v79, no FastRPC)",
            UpscaleLogComponent.npuLine("CQ8725S", false, null, "v79"))
        assertEquals("NPU check: chip ?, FastRPC no, NPU none for this chip", UpscaleLogComponent.npuLine("", false, null, null))
    }

    @Test fun theLayerLogTakesThisAppsNpuLinesSinceTheSessionStarted() {
        val command = UpscaleLogComponent.command(1797204804999, 10138)
        assertTrue(command.startsWith("/system/bin/logcat -v threadtime -T 1797204804.999 --uid=10138 --regex="))
        assertTrue(command.contains("fastrpc") && command.contains("QNN"))
        assertEquals("the regex stays one argument", 7, command.split(' ').size)
    }
}
