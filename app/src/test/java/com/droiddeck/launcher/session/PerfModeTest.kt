package com.droiddeck.launcher.session

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 34], manifest = Config.NONE)
class PerfModeTest {
    private fun mode(id: Int, hz: Float, width: Int = 1080): Display.Mode =
        ShadowDisplayManager.ModeBuilder.modeBuilder(id)
            .setWidth(width).setHeight(2520).setRefreshRate(hz).build()

    @Test fun aPendingModeSwitchVotesForTheSelectedRateWithoutChangingMeasuredPacing() {
        assertEquals(185f, PerfMode.frameRateVote(185f, 60f), 0f)
        assertEquals(60f, PerfMode.frameRateVote(60f, 185f), 0f)
        assertEquals(120f, PerfMode.frameRateVote(120f, 120f), 0f)
        assertEquals(60f, PerfMode.frameRateVote(0f, 60f), 0f)
    }

    @Test fun aSurfaceVoteUsesTheSelectedCapAndGuestCadence() {
        val modes = arrayOf(mode(1, 60f), mode(2, 90f), mode(3, 120f), mode(4, 185f))
        val current = modes[0]
        val capped = PerfMode.selectMode(modes, current, 0, 90f)!!
        val limited = PerfMode.selectMode(modes, current, 60, Float.POSITIVE_INFINITY)!!
        assertEquals(90f, PerfMode.frameRateVote(capped.refreshRate, 60f), 0f)
        assertEquals(120f, PerfMode.frameRateVote(limited.refreshRate, 60f), 0f)
    }

    @Test fun sixtyHzMirrorChoosesSixtyEvenThoughOneTwentyHasMatchingCadence() {
        val low = mode(1, 60f)
        val high = mode(2, 120f)
        assertEquals(low, PerfMode.selectMode(arrayOf(low, high), high, 60, 60f))
        assertEquals(high, PerfMode.selectMode(arrayOf(low, high), low, 0, Float.POSITIVE_INFINITY))
    }

    @Test fun aLowerGameLimitDoesNotOverrideTheGlassesRefreshCeiling() {
        val modes = arrayOf(mode(1, 60f), mode(2, 90f), mode(3, 120f))
        assertEquals(modes[0], PerfMode.selectMode(modes, modes[2], 30, 60f))
        assertEquals(modes[1], PerfMode.selectMode(modes, modes[2], 45, 90f))
    }

    @Test fun selectionPreservesResolutionAndUsesTheLowestModeIfTheCapIsUnsupported() {
        val low = mode(1, 90f)
        val high = mode(2, 120f)
        val otherResolution = mode(3, 60f, 720)
        assertEquals(low, PerfMode.selectMode(arrayOf(low, high, otherResolution), high, 60, 60f))
    }

    @Test fun rotatedModeDimensionsAreTreatedAsTheSamePanelResolution() {
        val current = ShadowDisplayManager.ModeBuilder.modeBuilder(1)
            .setWidth(2400).setHeight(3392).setRefreshRate(50f).build()
        val target = ShadowDisplayManager.ModeBuilder.modeBuilder(2)
            .setWidth(3392).setHeight(2400).setRefreshRate(120f).build()
        val other = ShadowDisplayManager.ModeBuilder.modeBuilder(3)
            .setWidth(1280).setHeight(720).setRefreshRate(120f).build()
        assertEquals(target, PerfMode.selectMode(arrayOf(current, target, other), current, 30, 120.00001f))
    }

    @Test fun anotherModeWithTheRequestedRefreshRateKeepsTheRequestInsteadOfSwitchingBackAndForth() {
        val sixty = mode(2, 60f)
        val requested = mode(1, 120f)
        val reported = mode(255, 120f, 1440)
        val modes = arrayOf(sixty, requested, reported)
        assertEquals(reported, PerfMode.selectMode(modes, reported, 0, Float.POSITIVE_INFINITY))
        assertFalse(PerfMode.needsChange(modes, requested.modeId, reported))
        assertFalse(PerfMode.needsChange(modes, reported.modeId, requested))
    }

    @Test fun aDifferentRefreshRateNoRequestOrAMissingModeStillChangesTheMode() {
        val sixty = mode(2, 60f)
        val oneTwenty = mode(1, 120f)
        val modes = arrayOf(sixty, oneTwenty)
        assertTrue(PerfMode.needsChange(modes, sixty.modeId, oneTwenty))
        assertTrue(PerfMode.needsChange(modes, oneTwenty.modeId, sixty))
        assertTrue(PerfMode.needsChange(modes, 0, oneTwenty))
        assertTrue(PerfMode.needsChange(modes, 99, oneTwenty))
    }

    @Test fun aSystemOverrideToAWrongRateIsCorrectedEvenWhenThePreferredModeAlreadyMatches() {
        val modes = arrayOf(
            mode(1, 30f),
            mode(2, 48f),
            mode(3, 50f),
            mode(4, 60f),
            mode(5, 90f),
            mode(6, 120f),
            mode(7, 144f),
        )
        val current = modes[2]
        val best = PerfMode.selectMode(modes, current, 30, 120.00001f)
        assertEquals(modes[5], best)
        assertTrue(PerfMode.needsChange(modes, modes[5].modeId, best!!, current.refreshRate))
        assertFalse(PerfMode.needsChange(modes, modes[5].modeId, best, best.refreshRate))
    }

    @Test fun aGuestFrameRateChoosesTheHighestPanelRateItDividesEvenly() {
        val modes = arrayOf(mode(1, 60f), mode(2, 90f), mode(3, 120f), mode(4, 144f))
        val current = modes[3]
        assertEquals(modes[2], PerfMode.selectMode(modes, current, 60, Float.POSITIVE_INFINITY, 120))
        assertEquals(modes[2], PerfMode.selectMode(modes, current, 40, Float.POSITIVE_INFINITY, 120))
        assertEquals(modes[1], PerfMode.selectMode(modes, current, 45, Float.POSITIVE_INFINITY, 90))
        assertEquals(modes[3], PerfMode.selectMode(modes, current, 72, Float.POSITIVE_INFINITY, 144))
        assertEquals(modes[3], PerfMode.selectMode(modes, current, 50, Float.POSITIVE_INFINITY, 144))
    }

    @Test fun frameGenerationRaisesThePanelRateToItsOutputRate() {
        val modes = arrayOf(mode(1, 60f), mode(2, 90f), mode(3, 120f), mode(4, 144f))
        val current = modes[0]
        assertEquals(120, PerfMode.contentRate(60, 2, 0))
        assertEquals(60, PerfMode.contentRate(60, 1, 0))
        assertEquals(90, PerfMode.contentRate(40, 3, 90))
        assertEquals(0, PerfMode.contentRate(0, 2, 0))
        assertEquals(modes[2], PerfMode.selectMode(modes, current, PerfMode.contentRate(60, 2, 0), Float.POSITIVE_INFINITY))
        assertEquals(modes[1], PerfMode.selectMode(modes, current, PerfMode.contentRate(45, 2, 0), Float.POSITIVE_INFINITY))
        assertEquals(modes[3], PerfMode.selectMode(modes, current, PerfMode.contentRate(72, 2, 0), Float.POSITIVE_INFINITY))
        assertEquals(modes[3], PerfMode.selectMode(modes, current, PerfMode.contentRate(60, 3, 0), Float.POSITIVE_INFINITY))
        assertEquals(modes[2], PerfMode.selectMode(modes, current, PerfMode.contentRate(60, 4, 0), 120f))
    }

    @Test fun aGuestRefreshRequestWithoutAFrameRatePicksThatPanelRate() {
        val modes = arrayOf(mode(1, 60f), mode(2, 90f), mode(3, 120f))
        val current = modes[2]
        assertEquals(modes[0], PerfMode.selectMode(modes, current, 0, Float.POSITIVE_INFINITY, 60))
        assertEquals(modes[1], PerfMode.selectMode(modes, current, 0, Float.POSITIVE_INFINITY, 75))
        assertEquals(modes[1], PerfMode.selectMode(modes, current, 0, 90f, 120))
        assertEquals(modes[2], PerfMode.selectMode(modes, current, 0, Float.POSITIVE_INFINITY, 0))
    }

    @Test fun frameGenerationScalesAGuestRefreshRequestInsteadOfPinningThePanelLow() {
        val modes = arrayOf(mode(1, 60f), mode(2, 90f), mode(3, 120f), mode(4, 144f))
        val current = modes[0]
        assertEquals(60, PerfMode.requestedRefresh(0, 60, 1, 0))
        assertEquals(0, PerfMode.requestedRefresh(60, 60, 2, 0))
        assertEquals(0, PerfMode.requestedRefresh(0, 0, 2, 0))
        assertEquals(120, PerfMode.requestedRefresh(0, 60, 2, 0))
        assertEquals(90, PerfMode.requestedRefresh(0, 60, 2, 90))
        assertEquals(180, PerfMode.requestedRefresh(0, 60, 3, 0))
        assertEquals(modes[2], PerfMode.selectMode(modes, current, 0, Float.POSITIVE_INFINITY, PerfMode.requestedRefresh(0, 60, 2, 0)))
        assertEquals(modes[1], PerfMode.selectMode(modes, current, 0, Float.POSITIVE_INFINITY, PerfMode.requestedRefresh(0, 60, 2, 90)))
        assertEquals(modes[3], PerfMode.selectMode(modes, current, 0, Float.POSITIVE_INFINITY, PerfMode.requestedRefresh(0, 60, 3, 0)))
    }

    @Test fun panelRatesListOnlyTheCurrentSizeWithinTheCap() {
        val modes = arrayOf(mode(1, 60f), mode(2, 120f), mode(3, 144f), mode(4, 90f, 720), mode(5, 59.94f))
        assertEquals(listOf(60, 120, 144), PerfMode.panelRates(modes, modes[1], Float.POSITIVE_INFINITY).toList())
        assertEquals(listOf(60, 120), PerfMode.panelRates(modes, modes[1], 120f).toList())
    }

    @Test fun aPanelTheSystemHoldsOffersOnlyItsCurrentRate() {
        val modes = arrayOf(mode(1, 60f), mode(2, 120f), mode(3, 185f))
        assertTrue(PerfMode.panelHeld(185f, 120f))
        assertTrue(PerfMode.panelHeld(60f, 120f))
        assertFalse(PerfMode.panelHeld(120f, 119.88f))
        assertFalse(PerfMode.panelHeld(0f, 120f))
        assertEquals(listOf(120), PerfMode.panelRates(modes, modes[1], Float.POSITIVE_INFINITY, 120f).toList())
        assertEquals(listOf(60, 120, 185), PerfMode.panelRates(modes, modes[1], Float.POSITIVE_INFINITY, 0f).toList())
    }

    @Test fun aHeldPanelKeepsItsRateWhenTheSystemDropsItForAMoment() {
        val modes = arrayOf(mode(1, 30f), mode(2, 50f), mode(3, 60f), mode(4, 144f))
        assertEquals(60f, PerfMode.heldRate(60f, 50f), 0f)
        assertEquals(60f, PerfMode.heldRate(60f, 30f), 0f)
        assertEquals(listOf(60), PerfMode.panelRates(modes, modes[1], Float.POSITIVE_INFINITY, 60f).toList())
        assertEquals(listOf(60), PerfMode.panelRates(modes, modes[0], Float.POSITIVE_INFINITY, 60f).toList())
    }

    @Test fun aHeldPanelFollowsTheSystemWhenItRaisesTheRate() {
        val modes = arrayOf(mode(1, 50f), mode(2, 60f), mode(3, 120f))
        val held = PerfMode.heldRate(60f, 120f)
        assertEquals(120f, held, 0f)
        assertEquals(listOf(120), PerfMode.panelRates(modes, modes[2], Float.POSITIVE_INFINITY, held).toList())
        assertEquals(listOf(120), PerfMode.panelRates(modes, modes[1], Float.POSITIVE_INFINITY, PerfMode.heldRate(held, 60f)).toList())
    }

    @Test fun aHeldPanelOffersTheStoredRateEvenIfTheModeMovedSinceItWasRead() {
        val modes = arrayOf(mode(1, 60f), mode(2, 120f))
        assertEquals(listOf(60), PerfMode.panelRates(modes, modes[1], Float.POSITIVE_INFINITY, 60f).toList())
    }

    @Test fun aPanelTheSystemDoesNotHoldReportsItsRunningRate() {
        val modes = arrayOf(mode(1, 50f), mode(2, 60f), mode(3, 120f))
        assertEquals(50f, PerfMode.heldRate(0f, 50f), 0f)
        assertEquals(120f, PerfMode.heldRate(0f, 120f), 0f)
        assertEquals(listOf(50, 60, 120), PerfMode.panelRates(modes, modes[0], Float.POSITIVE_INFINITY, 0f).toList())
        assertEquals(listOf(50, 60), PerfMode.panelRates(modes, modes[0], 60f, 0f).toList())
    }

    @Test
    fun aSteadyRateBelowAnUnconstrainingLimiterSetsThePace() {
        assertEquals(30, PerfMode.pacedRate(30, 120, 120, 45))
        assertEquals(45, PerfMode.pacedRate(0, 0, 0, 45))
        assertEquals(40, PerfMode.pacedRate(0, 40, 120, 45))
        assertEquals(45, PerfMode.pacedRate(0, 120, 120, 45))
        assertEquals(120, PerfMode.pacedRate(0, 120, 120, 60))
        assertEquals(120, PerfMode.pacedRate(0, 120, 120, 0))
        assertEquals(60, PerfMode.pacedRate(0, 60, 0, 45))
    }

    @Test
    fun aPersistentlyHeldPanelRetriesOnceThenStopsUntilReset() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        assertFalse(hold.isHeld)

        assertEquals(60_000L, hold.noteHeld(60f))
        assertTrue(hold.isHeld)
        assertEquals(60f, hold.heldHz, 0f)

        assertTrue(hold.beginRetry())
        assertFalse(hold.isHeld)

        assertEquals(null, hold.noteHeld(60f))
        assertTrue(hold.isHeld)
        assertEquals(60f, hold.heldHz, 0f)

        assertTrue(hold.reset())
        assertFalse(hold.isHeld)
        assertEquals(60_000L, hold.noteHeld(60f))
    }

    @Test
    fun aPanelThatAcceptsAfterARetryClearsItsRefusalHistory() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        assertEquals(60_000L, hold.noteHeld(60f))
        assertTrue(hold.beginRetry())
        hold.noteAccepted()

        assertEquals(60_000L, hold.noteHeld(60f))
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(90f))
    }

    @Test
    fun updateRunningTracksUpwardRateChangesAndClearsHoldWhenRefusedTargetIsReached() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        hold.noteHeld(60f, intArrayOf(60, 90, 120), targetHz = 120f)
        assertFalse(hold.updateRunning(30f))
        assertEquals(60f, hold.heldHz, 0f)
        assertFalse(hold.updateRunning(90f))
        assertEquals(90f, hold.heldHz, 0f)
        assertTrue(hold.isHeld)

        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(90f, intArrayOf(60, 90, 120), targetHz = 120f))
        assertTrue(hold.updateRunning(120f))
        assertFalse(hold.isHeld)
        assertFalse(hold.hasHoldState)
        assertEquals(60_000L, hold.noteHeld(60f, intArrayOf(60, 90, 120), targetHz = 120f))
    }

    @Test
    fun aPanelRaisedAboveTheTargetAgainAndAgainKeepsTheRaisedRate() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        val rates = intArrayOf(60, 120)
        hold.noteHeld(120f, rates, targetHz = 60f)
        assertTrue(hold.updateRunning(60f))
        assertFalse(hold.isHeld)
        hold.noteAccepted(60f)
        hold.noteHeld(120f, rates, targetHz = 60f)
        assertFalse(hold.updateRunning(60f))
        assertEquals(120f, hold.heldHz, 0f)
        assertTrue(hold.reset())
        hold.noteHeld(120f, rates, targetHz = 60f)
        assertTrue(hold.updateRunning(60f))
    }

    @Test
    fun availableRateChangesClearHoldWithoutResumingPollingForUnchangedPanel() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        val initial = intArrayOf(60, 120)
        assertEquals(60_000L, hold.noteHeld(60f, initial))
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, initial))
        assertTrue(hold.isHeld)

        assertFalse(hold.onAvailableRatesChanged(intArrayOf(60, 120)))
        assertFalse(hold.onAvailableRatesChanged(IntArray(0)))
        assertTrue(hold.isHeld)

        assertTrue(hold.onAvailableRatesChanged(intArrayOf(60, 90, 120)))
        assertFalse(hold.isHeld)
        assertEquals(60_000L, hold.noteHeld(60f, intArrayOf(60, 90, 120)))
    }

    @Test
    fun emptySnapshotOnSecondRefusalPreservesPriorBaseline() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        assertEquals(60_000L, hold.noteHeld(60f, intArrayOf(60, 120)))
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, IntArray(0)))
        assertTrue(hold.isHeld)

        assertFalse(hold.onAvailableRatesChanged(intArrayOf(60, 120)))
        assertTrue(hold.isHeld)
        assertTrue(hold.onAvailableRatesChanged(intArrayOf(60, 90, 120)))
        assertFalse(hold.isHeld)
    }

    @Test
    fun missingBaselineIsEstablishedWhenRateQueriesRecover() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        assertEquals(60_000L, hold.noteHeld(60f, IntArray(0)))
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, IntArray(0)))
        assertTrue(hold.isHeld)

        assertFalse(hold.onAvailableRatesChanged(intArrayOf(60, 120)))
        assertTrue(hold.isHeld)
        assertFalse(hold.onAvailableRatesChanged(IntArray(0)))
        assertTrue(hold.isHeld)
        assertTrue(hold.onAvailableRatesChanged(intArrayOf(60, 90, 120)))
        assertFalse(hold.isHeld)
    }

    @Test
    fun rateChangeObservedInNoteHeldResetsConsecutiveHoldCount() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        assertEquals(60_000L, hold.noteHeld(60f, intArrayOf(60, 120), targetHz = 120f))
        assertTrue(hold.beginRetry())
        assertEquals(60_000L, hold.noteHeld(60f, intArrayOf(60, 90, 120), targetHz = 120f))
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, intArrayOf(60, 90, 120), targetHz = 120f))
    }

    @Test
    fun selectedRefreshTargetChangeClearsHoldWhileSameTargetKeepsRefusalHistory() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        val rates = intArrayOf(60, 90, 120)
        assertEquals(60_000L, hold.noteHeld(60f, rates, targetHz = 120f))
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, rates, targetHz = 120f))
        assertTrue(hold.isHeld)

        assertFalse(hold.onTargetChanged(120f))
        assertFalse(hold.onTargetChanged(null))
        assertTrue(hold.isHeld)

        assertTrue(hold.onTargetChanged(90f))
        assertFalse(hold.isHeld)
        assertEquals(60_000L, hold.noteHeld(60f, rates, targetHz = 90f))
    }

    @Test
    fun alternatingRefusedTargetsGetOneAttemptAndOneRetryEach() {
        val hold = PerfMode.PanelHold(retryDelayMs = 60_000L, maxRetries = 1)
        val rates = intArrayOf(60, 120, 165)
        assertEquals(60_000L, hold.noteHeld(60f, rates, targetHz = 120f))
        assertTrue(hold.onTargetChanged(165f, 60f))
        assertEquals(60_000L, hold.noteHeld(60f, rates, targetHz = 165f))

        assertFalse(hold.onTargetChanged(120f, 60f))
        assertFalse(hold.onTargetChanged(165f, 60f))
        assertTrue(hold.isHeld)
        assertEquals(null, hold.armRetry())
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, rates, targetHz = 165f))
        assertEquals(null, hold.armRetry())
        assertFalse(hold.onTargetChanged(120f, 60f))
        assertEquals(60_000L, hold.armRetry())
        assertEquals(null, hold.armRetry())
        assertFalse(hold.onTargetChanged(165f, 60f))
        assertTrue(hold.isHeld)

        assertTrue(hold.onTargetChanged(60f, 60f))
        hold.noteAccepted(60f)
        assertTrue(hold.onTargetChanged(120f, 60f))
        assertTrue(hold.isHeld)
        assertEquals(60f, hold.heldHz, 0f)
        assertEquals(60_000L, hold.armRetry())
        assertTrue(hold.beginRetry())
        assertEquals(null, hold.noteHeld(60f, rates, targetHz = 120f))
        assertEquals(null, hold.armRetry())
    }
}
