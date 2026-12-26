package com.droiddeck.launcher.session

import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import org.junit.Assert.*
import org.junit.Test

class SessionDisplayTest {
    private val scaledFollow = listOf("follow/1.5", "follow/2", "follow/2.5", "follow/3", "follow/4")

    @Test fun nativeSteamCanFillEitherDuoDisplayWithoutForcingSixteenByNine() {
        assertEquals(1920 to 1080, SessionDisplay.resolveChoice(1080 to 1920, SessionDisplay.MATCH_SCREEN))
        assertEquals(1280 to 960, SessionDisplay.resolveChoice(960 to 1280, SessionDisplay.MATCH_SCREEN))
        assertEquals(1240 to 1080, SessionDisplay.resolveChoice(1080 to 1240, SessionDisplay.MATCH_SCREEN))
    }

    @Test fun steamControlsBelowKeepTheExistingSixteenByTenViewportAtNativePixels() {
        assertEquals(1080 to 674, SessionDisplay.steamControlsSize(1080, 1920))
        assertEquals(960 to 600, SessionDisplay.steamControlsSize(960, 1280))
    }

    @Test fun portraitPresetsSwapTheOutputAndRetainTheResolutionCap() {
        assertEquals(720 to 1280, SessionDisplay.resolveChoice(1920 to 1080, "720p", portrait = true))
        assertEquals(900 to 1600, SessionDisplay.resolveChoice(1080 to 1920, "900p", portrait = true))
        assertEquals(720 to 1280, SessionDisplay.resolveChoice(1440 to 1080, "720p", portrait = true))
        assertEquals(720 to 1600, SessionDisplay.resolveChoice(2400 to 1080, "720p", portrait = true))
        assertEquals(1080 to 1920, SessionDisplay.resolveChoice(1921 to 1081, SessionDisplay.MATCH_SCREEN, portrait = true))
        assertEquals(1080 to 2400, SessionDisplay.resolveChoice(2400 to 1080, SessionDisplay.FOLLOW_SCREEN, portrait = true))
        assertEquals(720 to 1280, SessionDisplay.resolveChoice(1920 to 1080, "invalid", portrait = true))
    }

    @Test fun customDimensionsStayExplicitInEitherOrientation() {
        for (portrait in listOf(false, true)) {
            assertEquals(1280 to 720, SessionDisplay.resolveChoice(1920 to 1080, "1280x720", portrait))
            assertEquals(720 to 1280, SessionDisplay.resolveChoice(1920 to 1080, "720x1280", portrait))
        }
    }

    @Test fun fixedSizesAndMatchScreenResolveWithoutAnyAspectSetting() {
        assertEquals(1280 to 720, SessionDisplay.resolveChoice(1440 to 1080, "1280x720"))
        assertEquals(1600 to 900, SessionDisplay.resolveChoice(1280 to 720, "1600x900"))
        assertEquals(1440 to 1080, SessionDisplay.resolveChoice(1080 to 1440, SessionDisplay.MATCH_SCREEN))
        assertEquals(2400 to 1080, SessionDisplay.resolveChoice(1080 to 2400, SessionDisplay.MATCH_SCREEN))
    }

    @Test fun heightPresetsKeepThePanelShapeWithASixteenByNineFloor() {
        assertEquals(1600 to 720, SessionDisplay.resolveChoice(2400 to 1080, SessionDisplay.DEFAULT_RESOLUTION))
        assertEquals(1608 to 720, SessionDisplay.resolveChoice(2412 to 1080, "720p"))
        assertEquals(1560 to 720, SessionDisplay.resolveChoice(3120 to 1440, "720p"))
        assertEquals(2340 to 1080, SessionDisplay.resolveChoice(3120 to 1440, "1080p"))
        assertEquals(1280 to 720, SessionDisplay.resolveChoice(2208 to 1840, "720p"))
        assertEquals(1280 to 720, SessionDisplay.resolveChoice(1440 to 1080, "720p"))
        assertEquals(1280 to 720, SessionDisplay.resolveChoice(1280 to 720, "1080p"))
    }

    @Test fun optionsListTheHeightsThePanelCanShowThenThePanel() {
        val thor = SessionDisplay.resolutionOptions(1920 to 1080)
        assertEquals(listOf("720p", "900p", SessionDisplay.MATCH_SCREEN, SessionDisplay.FOLLOW_SCREEN) + scaledFollow, thor)
        assertEquals(listOf("720p", "900p", SessionDisplay.MATCH_SCREEN, SessionDisplay.FOLLOW_SCREEN) + scaledFollow,
            SessionDisplay.resolutionOptions(2400 to 1080))
        assertEquals(listOf("720p", "900p", "1080p", SessionDisplay.MATCH_SCREEN, SessionDisplay.FOLLOW_SCREEN) + scaledFollow,
            SessionDisplay.resolutionOptions(3120 to 1440))
        val small = SessionDisplay.resolutionOptions(1280 to 720)
        assertEquals(listOf(SessionDisplay.MATCH_SCREEN, SessionDisplay.FOLLOW_SCREEN) + scaledFollow, small)
        assertEquals(1280 to 720, SessionDisplay.resolveChoice(1280 to 720, SessionDisplay.MATCH_SCREEN))
        assertEquals(2560 to 1440, SessionDisplay.resolveChoice(2560 to 1440, SessionDisplay.MATCH_SCREEN))
    }

    @Test fun unfoldedControlsKeepTheGameSixteenByNineAcrossTheWidth() {
        assertEquals(606, SessionDisplay.unfoldedGameHeight(1080, 1920))
        assertEquals(606, SessionDisplay.unfoldedGameHeight(1080, 1920, 0, 16f / 9f))
        assertEquals(606, SessionDisplay.unfoldedGameHeight(1080, 1920, 0, 2.2f))
        assertEquals(1080, SessionDisplay.unfoldedGameHeight(1440, 3039, 192, 4f / 3f))
        assertEquals(1080, SessionDisplay.unfoldedGameHeight(1440, 3039, 0, 4f / 3f))
        assertEquals(2430, SessionDisplay.unfoldedGameHeight(1440, 3039, 0, 0.5f))
        assertEquals(1376, SessionDisplay.unfoldedGameHeight(2448, 1848))
        assertEquals(1038, SessionDisplay.unfoldedGameHeight(1848, 2448))
        assertEquals(864, SessionDisplay.unfoldedGameHeight(1920, 1080))
    }

    @Test fun aTabRowUnderTheBarComesOutOfTheGameNotTheControls() {
        assertEquals(1376, SessionDisplay.unfoldedGameHeight(2448, 1848, 0))
        assertEquals(1240, SessionDisplay.unfoldedGameHeight(2448, 1848, 136))
        assertEquals(1376, SessionDisplay.unfoldedGameHeight(2448, 1848, -20))
        assertEquals(0, SessionDisplay.unfoldedGameHeight(200, 100, 500))
    }

    private fun unfoldedWanted(
        enabled: Boolean = true,
        controller: Boolean = false,
        keepWithController: Boolean = false,
        foldable: Boolean = true,
        steamDeckPad: Boolean = true,
        pip: Boolean = false,
        smallestWidthDp: Int = 700,
    ) = SessionDisplay.unfoldedControlsWanted(enabled, foldable, controller, keepWithController, steamDeckPad, pip,
        2448, 1848, smallestWidthDp)

    @Test fun unfoldedControlsHideForAControllerUnlessKeptWithOne() {
        assertTrue(unfoldedWanted())
        assertFalse(unfoldedWanted(controller = true))
        assertTrue(unfoldedWanted(controller = true, keepWithController = true))
        assertTrue(unfoldedWanted(keepWithController = true))
    }

    @Test fun keepingUnfoldedControlsWithAControllerLeavesTheOtherConditions() {
        assertFalse(unfoldedWanted(enabled = false, controller = true, keepWithController = true))
        assertFalse(unfoldedWanted(foldable = false, keepWithController = true))
        assertFalse(unfoldedWanted(steamDeckPad = false, keepWithController = true))
        assertFalse(unfoldedWanted(pip = true, keepWithController = true))
        assertFalse(unfoldedWanted(smallestWidthDp = 599, keepWithController = true))
        assertFalse(SessionDisplay.unfoldedControlsWanted(true, true, true, true, true, false, 0, 1848, 700))
    }

    @Test fun portraitControlsWorkOnHandheldsAndPhonesWithoutAHinge() {
        fun wanted(width: Int = 1080, height: Int = 1920, controller: Boolean = false,
            keep: Boolean = false, pad: Boolean = true, pip: Boolean = false) =
            SessionDisplay.unfoldedControlsWanted(true, false, controller, keep, pad, pip, width, height, 393)
        assertTrue(wanted())
        assertFalse(wanted(width = 1920, height = 1080))
        assertFalse(wanted(controller = true))
        assertTrue(wanted(controller = true, keep = true))
        assertFalse(wanted(pad = false))
        assertFalse(wanted(pip = true))
    }


    @Test fun followScreenKeepsTheWindowShapeAndSkipsTinyWindows() {
        assertEquals(2520 to 1080, SessionDisplay.resolveChoice(1080 to 2520, SessionDisplay.FOLLOW_SCREEN))
        assertEquals(1968 to 2184, SessionDisplay.followSize(1968, 2184))
        assertEquals(2184 to 1968, SessionDisplay.followSize(2185, 1969))
        assertNull(SessionDisplay.followSize(640, 360))
    }

    @Test fun scaledFollowDividesTheWindowAndStaysEven() {
        assertEquals(1260 to 540, SessionDisplay.resolveChoice(1080 to 2520, "follow/2"))
        assertEquals(540 to 1260, SessionDisplay.resolveChoice(2520 to 1080, "follow/2", portrait = true))
        assertEquals(1092 to 984, SessionDisplay.followSize(2185, 1969, scale = 2f))
        assertEquals(656 to 728, SessionDisplay.followSize(1968, 2184, scale = 3f))
        assertNull(SessionDisplay.followSize(640, 360, scale = 2f))
        assertEquals(720 to 1600, SessionDisplay.resolveChoice(2400 to 1080, "follow/1.5", portrait = true))
        assertEquals(1600 to 720, SessionDisplay.resolveChoice(1080 to 2400, "follow/1.5"))
        assertNull(SessionDisplay.followScale("follow/1.0"))
    }

    @Test fun onlyKnownFollowChoicesCountAsFollow() {
        assertEquals(1f, SessionDisplay.followScale(SessionDisplay.FOLLOW_SCREEN))
        assertEquals(3f, SessionDisplay.followScale("follow/3"))
        assertEquals(1.3f, SessionDisplay.followScale("follow/1.3"))
        assertEquals(1.3f, SessionDisplay.followScale("follow/1.26"))
        assertEquals("follow/1.3", SessionDisplay.followScaled(1.3f))
        assertEquals("follow/2", SessionDisplay.followScaled(2f))
        assertNull(SessionDisplay.followScale("follow/1"))
        assertNull(SessionDisplay.followScale("follow/x"))
        assertNull(SessionDisplay.followScale("follow/9"))
        assertNull(SessionDisplay.followScale("720p"))
        assertFalse(SessionDisplay.isFollow(SessionDisplay.MATCH_SCREEN))
    }

    @Test fun aPhoneCanFollowTheShortGameAreaAboveItsControls() {
        assertNull(SessionDisplay.followSize(720, 404))
        assertEquals(720 to 404, SessionDisplay.followSize(720, 404, controlsBelow = true))
        assertNull(SessionDisplay.followSize(320, 180, controlsBelow = true))
        assertNull(SessionDisplay.followSize(720, 0, controlsBelow = true))
    }

    @Test fun resolutionCapsPreserveTheSelectedShapeWithoutExceedingPanelHeight() {
        assertEquals(1280 to 720, SessionDisplay.resolve(1920 to 1080, 720, SessionPrefs.SHAPE_AUTO))
        assertEquals(960 to 720, SessionDisplay.resolve(1440 to 1080, 720, SessionPrefs.SHAPE_EXACT))
        assertEquals(1280 to 720, SessionDisplay.resolve(1440 to 1080, 720, SessionPrefs.SHAPE_AUTO))
        assertEquals(1280 to 720, SessionDisplay.resolve(1280 to 720, 1080, SessionPrefs.SHAPE_AUTO))
    }

    @Test fun noCapUsesPanelHeightWhileCustomOverridesBothCapAndAspect() {
        assertEquals(1440 to 1080, SessionDisplay.resolve(1440 to 1080, 0, SessionPrefs.SHAPE_EXACT))
        assertEquals(1920 to 1080, SessionDisplay.resolve(1440 to 1080, 0, SessionPrefs.SHAPE_WIDE))
        assertEquals(1024 to 768, SessionDisplay.resolve(1920 to 1080, 720, SessionPrefs.SHAPE_WIDE, 1024 to 768))
    }

    @Test fun orientationAndOddDimensionsKeepTheExistingEvenLandscapeDisplay() {
        assertEquals(1920 to 1080, SessionDisplay.resolve(1081 to 1921, 0, SessionPrefs.SHAPE_EXACT))
        assertEquals(1600 to 720, SessionDisplay.resolve(2400 to 1080, 720, SessionPrefs.SHAPE_AUTO))
    }

    @Test fun gameStretchAvailabilityMatchesTheRuntimeIncludingRounding() {
        assertTrue(SessionDisplay.canStretch16x9(960 to 720))
        assertFalse(SessionDisplay.canStretch16x9(1280 to 720))
        assertTrue(SessionDisplay.canStretch16x9(1600 to 720))
        assertTrue(SessionDisplay.canStretch16x9(2400 to 1080))
        assertFalse(SessionDisplay.canStretch16x9(1920 to 1080))
        assertFalse(SessionDisplay.canStretch16x9(1366 to 768))
        val wide = SessionDisplay.resolve(1440 to 1080, 0, SessionPrefs.SHAPE_WIDE)
        assertFalse(SessionDisplay.canStretch16x9(wide))
    }

    @Test fun theNpuFilterIsOfferedOnlyWithAnNpuAndRunsBeforeFrameGeneration() {
        val npu = SessionPrefs.UPSCALER_NPU
        assertTrue(SessionPrefs.offeredUpscalers(npu = true).any { it.first == npu })
        assertFalse(SessionPrefs.offeredUpscalers(npu = false).any { it.first == npu })
        assertEquals(npu, SessionPrefs.canonicalUpscaler(npu))
        assertFalse(SessionPrefs.upscalerHasSharpness(npu))
        assertFalse(SessionPrefs.upscalerIsSpatial(npu))
        assertFalse(SessionPrefs.autoUpscaleAfterFrameGen(npu, lsfgNpu = false))
        assertFalse(SessionPrefs.autoUpscaleAfterFrameGen(npu, lsfgNpu = true))
    }

    @Test fun removedFilterAliasesRetainTheirEquivalentBehavior() {
        assertEquals(0, SessionPrefs.canonicalUpscaler(1))
        assertEquals(4, SessionPrefs.canonicalUpscaler(5))
        assertEquals(2, SessionPrefs.canonicalUpscaler(99))
        assertFalse(SessionPrefs.upscalerHasSharpness(0))
        assertFalse(SessionPrefs.upscalerHasSharpness(1))
        assertFalse(SessionPrefs.upscalerHasSharpness(2))
        for (mode in 3..8) assertTrue(SessionPrefs.upscalerHasSharpness(mode))
        assertFalse(SessionPrefs.upscalerIsSpatial(0))
        assertFalse(SessionPrefs.upscalerIsSpatial(2))
        assertFalse(SessionPrefs.upscalerIsSpatial(6))
        for (mode in listOf(3, 4, 5, 7, 8)) assertTrue(SessionPrefs.upscalerIsSpatial(mode))
        assertTrue(SessionPrefs.autoUpscaleAfterFrameGen(3, lsfgNpu = true))
        assertTrue(SessionPrefs.autoUpscaleAfterFrameGen(8, lsfgNpu = true))
        assertFalse(SessionPrefs.autoUpscaleAfterFrameGen(4, lsfgNpu = true))
        assertFalse(SessionPrefs.autoUpscaleAfterFrameGen(7, lsfgNpu = true))
        assertTrue(SessionPrefs.autoUpscaleAfterFrameGen(4, lsfgNpu = false))
        assertTrue(SessionPrefs.autoUpscaleAfterFrameGen(7, lsfgNpu = false))
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = false, afterMayBeUnavailable = false))
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(3, lsfgNpu = true, afterMayBeUnavailable = false))
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = false, afterMayBeUnavailable = true))
        assertNull(SessionPrefs.autoUpscaleOrderHint(3, lsfgNpu = true, afterMayBeUnavailable = true))
        assertEquals(false, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = true, afterMayBeUnavailable = false))
        assertEquals(false, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = true, afterMayBeUnavailable = true))
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = false, afterMayBeUnavailable = false, appliesToLiveOutput = false))
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = true, afterMayBeUnavailable = false, appliesToLiveOutput = false))
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = false, afterMayBeUnavailable = false, appliesToLiveOutput = true))
        assertEquals(false, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu = true, afterMayBeUnavailable = false, appliesToLiveOutput = true))
    }

    @Test
    fun upscaleOrderHintFollowsTheFrameGenerationTheCompositorRuns() {
        val lsfgGpu = FrameGen.Mode(FrameGen.ENGINE_LSFG)
        val lsfgNpu = FrameGen.Mode(FrameGen.ENGINE_LSFG, npu = true)
        // AMD FSR 1 (4) runs after LSFG on the GPU and before LSFG on the NPU; Snapdragon GSR (3) after both.
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(4, lsfgGpu, afterMayBeUnavailable = false))
        assertEquals(false, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu, afterMayBeUnavailable = false))
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(3, lsfgNpu, afterMayBeUnavailable = false))
        // The NPU switch counts for LSFG only, as in vkp_framegen_lsfg_npu().
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(4, FrameGen.Mode(FrameGen.ENGINE_DDFG, npu = true), afterMayBeUnavailable = false))
        // LSFG 4 has no NPU path: its NPU request waits for 3.1.
        assertEquals(true, SessionPrefs.autoUpscaleOrderHint(4, lsfgNpu, afterMayBeUnavailable = false, lsfg4 = true))
        // No frame generation runs: not applied, off, or held off for picture-in-picture.
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, null, afterMayBeUnavailable = false))
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, FrameGen.Mode.OFF, afterMayBeUnavailable = false))
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, lsfgGpu, afterMayBeUnavailable = true))
        assertNull(SessionPrefs.autoUpscaleOrderHint(4, lsfgGpu, afterMayBeUnavailable = false, appliesToLiveOutput = false))
    }

    @Test
    fun settingsDialogStatesTheUpscaleOrderRuleAndNoOrderInUse() {
        val lsfgGpu = FrameGen.Mode(FrameGen.ENGINE_LSFG)
        val lsfgNpu = FrameGen.Mode(FrameGen.ENGINE_LSFG, npu = true)
        val ddfgNpu = FrameGen.Mode(FrameGen.ENGINE_DDFG, npu = true)
        assertEquals(R.string.display_upscale_order_rule_after, SessionPrefs.autoUpscaleOrderRule(4, lsfgGpu))
        assertEquals(R.string.display_upscale_order_rule_before, SessionPrefs.autoUpscaleOrderRule(4, lsfgNpu))
        assertEquals(R.string.display_upscale_order_rule_after, SessionPrefs.autoUpscaleOrderRule(3, lsfgNpu))
        assertEquals(R.string.display_upscale_order_rule_after, SessionPrefs.autoUpscaleOrderRule(4, ddfgNpu))
        assertEquals(R.string.display_upscale_order_rule_after, SessionPrefs.autoUpscaleOrderRule(4, lsfgNpu, lsfg4 = true))
        // The in-game menu's lines name the order in use, which the dialog cannot know: effects, a game's own
        // filter and frame generation, HDR, and a VR, side-by-side 3D or virtual screen view are all outside it.
        val inUse = setOf(R.string.display_upscale_order_auto_after, R.string.display_upscale_order_auto_before)
        for (filter in listOf(3, 4, 5, 7, 8)) for (mode in listOf(lsfgGpu, lsfgNpu, ddfgNpu)) {
            assertFalse(SessionPrefs.autoUpscaleOrderRule(filter, mode) in inUse)
        }
    }
}
