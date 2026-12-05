package com.droiddeck.launcher.core

import org.junit.Assert.*
import org.junit.Test

class GameUpscalerTest {
    @Test fun aChoiceRoundTripsThroughTheGameEnvironment() {
        val choice = GameUpscaler.Choice(GameUpscaler.Mode.DLSS, GameUpscaler.Engine.XESS, 70, npuSync = true, signatureFix = true)
        val config = GameUpscaler.withChoice(GameEnvironment.Config(), "42", choice)
        assertEquals(choice, GameUpscaler.choice(config, "42"))
        assertNull(GameUpscaler.choice(config, "43"))
    }

    @Test fun offRemovesOnlyTheUpscalerEntries() {
        val start = GameEnvironment.Config().withEntries("42", mapOf("FEX_MULTIBLOCK" to "0"))
        val on = GameUpscaler.withChoice(start, "42", GameUpscaler.Choice(GameUpscaler.Mode.FSR_XESS))
        val off = GameUpscaler.withChoice(on, "42", null)
        assertEquals(mapOf("FEX_MULTIBLOCK" to "0"), off.games["42"])
    }

    @Test fun theSignatureFixIsOnlyKeptForDlss() {
        val fsr = GameUpscaler.entries(GameUpscaler.Choice(GameUpscaler.Mode.FSR_XESS, signatureFix = true))
        assertFalse(fsr.containsKey(GameUpscaler.SIGFIX))
        val dlss = GameUpscaler.entries(GameUpscaler.Choice(GameUpscaler.Mode.DLSS, signatureFix = true))
        assertEquals("1", dlss[GameUpscaler.SIGFIX])
    }

    @Test fun unknownValuesFallBackToDefaults() {
        val config = GameEnvironment.Config().withEntries("7", mapOf(
            GameUpscaler.MODE to "fsr", GameUpscaler.ENGINE to "bogus", GameUpscaler.SHARPNESS to "250"))
        val choice = GameUpscaler.choice(config, "7")!!
        assertEquals(GameUpscaler.DEFAULT_ENGINE, choice.engine)
        assertEquals(100, choice.sharpness)
        assertNull(GameUpscaler.choice(GameEnvironment.Config().withEntries("7", mapOf(GameUpscaler.MODE to "x")), "7"))
    }

    @Test fun npuEnginesRunOnTheGpuWithoutAnNpu() {
        assertEquals(GameUpscaler.Engine.FSR4_FULL_GPU, GameUpscaler.effectiveEngine(GameUpscaler.Engine.FSR4_NPU, false))
        assertEquals(GameUpscaler.Engine.FSR4_LITE_GPU, GameUpscaler.effectiveEngine(GameUpscaler.Engine.FSR4_LITE_NPU, false))
        assertEquals(GameUpscaler.Engine.FSR4_NPU, GameUpscaler.effectiveEngine(GameUpscaler.Engine.FSR4_NPU, true))
        assertEquals(GameUpscaler.Engine.XESS, GameUpscaler.effectiveEngine(GameUpscaler.Engine.XESS, false))
    }

    @Test fun fsr40NpuChoicesSavedEarlierRunFullFsr4OnTheNpu() {
        val config = GameEnvironment.Config().withEntries("7", mapOf(
            GameUpscaler.MODE to "fsr", GameUpscaler.ENGINE to "fsr4_0_npu"))
        assertEquals(GameUpscaler.Engine.FSR4_NPU, GameUpscaler.choice(config, "7")!!.engine)
        assertEquals("fsr4_1_full_npu", GameUpscaler.Engine.FSR4_NPU.id)
        assertEquals(GameUpscaler.Engine.SGSR2, GameUpscaler.Engine.byId("sgsr2_gpu"))
    }

    @Test fun dlssGamesHaveTheSignatureFixOnUnlessSwitchedOff() {
        val saved = GameEnvironment.Config().withEntries("7", mapOf(GameUpscaler.MODE to "dlss"))
        assertTrue(GameUpscaler.choice(saved, "7")!!.signatureFix)
        assertEquals("1", GameUpscaler.entries(GameUpscaler.Choice(GameUpscaler.Mode.DLSS))[GameUpscaler.SIGFIX])
        val off = GameUpscaler.entries(GameUpscaler.Choice(GameUpscaler.Mode.DLSS, signatureFix = false))
        assertEquals("0", off[GameUpscaler.SIGFIX])
        val reread = GameUpscaler.choice(GameEnvironment.Config().withEntries("7", off), "7")!!
        assertFalse(reread.signatureFix)
    }

    @Test fun theControlFileUsesTheLayersKeys() {
        assertEquals("enabled=1\nbackend=fsr4_1_lite_gpu\nsharpness=0.55\nnpu_sync=0\n",
            GameUpscaler.controlText(GameUpscaler.Engine.FSR4_LITE_GPU, 55, npuSync = false, enabled = true))
    }

    @Test fun theLayersStatusFileParses() {
        val status = GameUpscaler.parseStatus(
            "layer=1\nengine=fsr4\nbackend=fsr4_1_lite_gpu\nbackend_tag=FSR4.1-Lite-GPU\nactive=1\nnpu=0\n" +
                "render=960x540\noutput=1920x1080\ngpu_us=3250\nhtp_us=0\nreason=ok\nts_ms=99\n")!!
        assertTrue(status.active)
        assertEquals("FSR4.1-Lite-GPU", status.backendTag)
        assertEquals(3.25f, status.gpuMs, 0.001f)
        assertEquals("1920x1080", status.output)
        assertNull(GameUpscaler.parseStatus("active=1\n"))
    }
}
