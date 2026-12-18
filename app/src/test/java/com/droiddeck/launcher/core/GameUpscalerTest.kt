package com.droiddeck.launcher.core

import org.junit.Assert.*
import org.junit.Test

class GameUpscalerTest {
    @Test fun aChoiceRoundTripsThroughTheGameEnvironment() {
        val choice = GameUpscaler.Choice(GameUpscaler.Mode.DLSS, GameUpscaler.Engine.XESS, 70, signatureFix = true)
        val config = GameUpscaler.withChoice(GameEnvironment.Config(), "42", choice)
        assertEquals(choice, GameUpscaler.choice(config, "42"))
        // NPU sync is gone: neither stored nor read back.
        val synced = GameUpscaler.withChoice(GameEnvironment.Config(), "42", choice.copy(npuSync = true))
        assertNull(synced.games["42"]?.get(GameUpscaler.NPU_SYNC))
        val old = GameEnvironment.Config().withEntries("42", GameUpscaler.entries(choice) + (GameUpscaler.NPU_SYNC to "1"))
        assertEquals(false, GameUpscaler.choice(old, "42")?.npuSync)
        // Nothing stored: off (the upscaler is opt-in).
        assertNull(GameUpscaler.choice(config, "43"))
    }

    @Test fun renderSizesAreSharesOfTheOutputAndRoundTrip() {
        assertEquals(852 to 480, GameUpscaler.RenderSize.QUALITY.size(1280 to 720))
        assertEquals(752 to 422, GameUpscaler.RenderSize.BALANCED.size(1280 to 720))
        assertEquals(640 to 360, GameUpscaler.RenderSize.PERFORMANCE.size(1280 to 720))
        assertEquals(426 to 240, GameUpscaler.RenderSize.ULTRA.size(1280 to 720))
        assertEquals(960 to 540, GameUpscaler.RenderSize.PERFORMANCE.size(1920 to 1080))
        val choice = GameUpscaler.Choice(GameUpscaler.Mode.FSR_XESS, render = GameUpscaler.RenderSize.BALANCED)
        val config = GameUpscaler.withChoice(GameEnvironment.Config(), "42", choice)
        assertEquals("balanced", config.games["42"]?.get(GameUpscaler.RENDER))
        assertEquals(choice, GameUpscaler.choice(config, "42"))
        // The game's own choice is stored as nothing.
        val gameChoice = GameUpscaler.withChoice(config, "42", choice.copy(render = null))
        assertNull(gameChoice.games["42"]?.get(GameUpscaler.RENDER))
    }

    @Test fun offIsStoredAndKeepsTheOtherEntries() {
        val start = GameEnvironment.Config().withEntries("42", mapOf("FEX_MULTIBLOCK" to "0"))
        val on = GameUpscaler.withChoice(start, "42", GameUpscaler.Choice(GameUpscaler.Mode.FSR_XESS))
        val off = GameUpscaler.withChoice(on, "42", null)
        assertEquals(mapOf("FEX_MULTIBLOCK" to "0", GameUpscaler.MODE to GameUpscaler.OFF), off.games["42"])
        assertNull(GameUpscaler.choice(off, "42"))
    }

    @Test fun autoIsStoredLikeEveryModeAndKeepsChosenEngines() {
        val start = GameEnvironment.Config().withEntries("42", mapOf("FEX_MULTIBLOCK" to "0", GameUpscaler.MODE to "dlss"))
        val auto = GameUpscaler.withChoice(start, "42", GameUpscaler.Choice(GameUpscaler.Mode.AUTO))
        assertEquals("auto", auto.games["42"]?.get(GameUpscaler.MODE))
        assertEquals("0", auto.games["42"]?.get("FEX_MULTIBLOCK"))
        assertEquals(GameUpscaler.Choice(GameUpscaler.Mode.AUTO), GameUpscaler.choice(auto, "42"))
        val npu = GameUpscaler.Choice(GameUpscaler.Mode.AUTO, GameUpscaler.Engine.FSR4_LITE_NPU, signatureFix = false)
        val entries = GameUpscaler.entries(npu)
        assertEquals("auto", entries[GameUpscaler.MODE])
        assertEquals("0", entries[GameUpscaler.SIGFIX])
        assertEquals(npu, GameUpscaler.choice(GameEnvironment.Config().withEntries("7", entries), "7"))
        assertEquals(GameUpscaler.Mode.AUTO, GameUpscaler.choice(GameEnvironment.Config().withEntries("7", mapOf(GameUpscaler.MODE to " Auto ")), "7")!!.mode)
    }

    @Test fun storedModesKeepTheirMeaning() {
        for (mode in listOf("fsr", "dlss", "native")) {
            val config = GameEnvironment.Config().withEntries("7", mapOf(GameUpscaler.MODE to mode))
            assertEquals(mode, GameUpscaler.choice(config, "7")!!.mode.id)
        }
    }

    @Test fun theLaunchScanParses() {
        val scan = GameUpscaler.parseLaunchScan("app=42\nfiles=libxess.dll,nvngx_dlss.dll\nupscaler=1\n", 5L)!!
        assertEquals("42", scan.appId)
        assertEquals(listOf("libxess.dll", "nvngx_dlss.dll"), scan.files)
        assertTrue(scan.on)
        assertEquals(5L, scan.timestampMs)
        assertFalse(scan.xess)
        assertTrue(GameUpscaler.parseLaunchScan("app=42\nfiles=\nupscaler=1\nxess=1\n")!!.xess)
        assertEquals(emptyList<String>(), GameUpscaler.parseLaunchScan("app=42\nfiles=\nupscaler=0\n")!!.files)
        assertNull(GameUpscaler.parseLaunchScan("files=libxess.dll\n"))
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
        assertEquals(3.25f, status.gpuMs!!, 0.001f)
        assertNull(status.npuMs)
        assertNull(GameUpscaler.parseStatus("layer=1\nactive=1\nnpu=0\ngpu_us=0\n")!!.ms)
        assertEquals("1920x1080", status.output)
        assertTrue(status.enabled)
        assertFalse(GameUpscaler.parseStatus("layer=1\nenabled=0\nactive=0\n")!!.enabled)
        assertNull(GameUpscaler.parseStatus("active=1\n"))
    }
}
