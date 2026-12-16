package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpscaleNpuHostTest {
    @Test fun theHelperRunsOnlyWithAnNpuAndAGameUsingTheUpscaler() {
        assertTrue(UpscaleNpuHost.wanted(npuHere = true, anyUpscaler = true))
        assertFalse(UpscaleNpuHost.wanted(npuHere = true, anyUpscaler = false))
        assertFalse(UpscaleNpuHost.wanted(npuHere = false, anyUpscaler = true))
    }

    @Test fun theSocketNameIsRandomButFixedForTheProcess() {
        val name = UpscaleNpuHost.socketName
        assertTrue(name, Regex("droiddeck-upscale-npu-[0-9a-f]{16}").matches(name))
        assertEquals(name, UpscaleNpuHost.socketName)
        // An abstract unix socket name: the layer adds the leading NUL; sun_path holds 107 more bytes.
        assertTrue(name.length < 107)
    }

    @Test fun theGuestLearnsTheNameUnderTheLayersVariable() {
        assertEquals("DROIDDECK_UPSCALE_NPU_HOST", UpscaleNpuHost.ENV)
    }
}
