package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestRefreshTargetTest {
    private var nowMs = 1_000L
    private fun target() = GuestRefreshTarget { nowMs }

    @Test
    fun cadenceDropEchoDoesNotOverwriteGuestRefreshAndRecoversOnRelease() {
        val t = target()
        assertTrue(t.update(120, 0))
        assertEquals(120, t.refresh)
        assertEquals(0, t.frameRate)

        // ContentCadence temporarily lowers the panel from 120 -> 90 Hz.
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // Gamescope follows the host to 90 Hz and Steam echoes 0 Hz then 90 Hz.
        assertFalse(t.update(0, 0))
        assertNotNull(t.pendingWithdrawalDelayMs())
        nowMs += 20L
        assertFalse(t.update(90, 0))
        assertNull(t.pendingWithdrawalDelayMs())
        assertEquals(120, t.refresh)
        assertEquals(0, t.frameRate)

        // Cadence clears; panel restores to 120 Hz.
        t.notePanelTarget(cadenceActive = false, selectedHz = 120, baseHz = 120)
        nowMs += 400L
        assertFalse(t.update(0, 0))
        nowMs += 20L
        assertFalse(t.update(120, 0))
        assertNull(t.pendingWithdrawalDelayMs())
        assertEquals(120, t.refresh)
        assertEquals(0, t.frameRate)
    }

    @Test
    fun unifiedLimiterEchoAtCadenceRateDoesNotClampGuestTarget() {
        val t = target()
        assertTrue(t.update(120, 120))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // Steam echoes 0hz/120fps then 90hz/90fps when the host drops to 90 Hz.
        assertFalse(t.update(0, 120))
        assertNotNull(t.pendingWithdrawalDelayMs())
        nowMs += 20L
        assertFalse(t.update(90, 90))
        assertNull(t.pendingWithdrawalDelayMs())
        assertEquals(120, t.refresh)
        assertEquals(120, t.frameRate)
    }

    @Test
    fun delayedEchoAfterCadenceReleaseIsIgnoredWithinGraceWindowOnly() {
        val t = target()
        assertTrue(t.update(165, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 120, baseHz = 165)
        nowMs += 300L
        t.notePanelTarget(cadenceActive = false, selectedHz = 165, baseHz = 165)

        // In-flight echo arrives 500 ms after release.
        nowMs += 500L
        assertFalse(t.update(0, 0))
        nowMs += 20L
        assertFalse(t.update(120, 0))
        assertEquals(165, t.refresh)

        // After the grace window expires, an explicit user request for 120 Hz is accepted.
        nowMs += GuestRefreshTarget.ECHO_GRACE_MS
        assertTrue(t.update(120, 0))
        assertEquals(120, t.refresh)
    }

    @Test
    fun restorationBeforeEchoDoesNotDisarmGraceAgainstDelayedEcho() {
        val t = target()
        assertTrue(t.update(120, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)
        nowMs += 300L
        t.notePanelTarget(cadenceActive = false, selectedHz = 120, baseHz = 120)

        // A stale (120, 0) before any 90 Hz echo was observed must not clear grace.
        assertFalse(t.update(120, 0))
        nowMs += 200L
        assertFalse(t.update(90, 0))
        assertEquals(120, t.refresh)

        // Once the 90 Hz echo has been absorbed, a following (120, 0) clears grace so a
        // deliberate user request for 90 Hz succeeds without waiting for grace expiry.
        nowMs += 200L
        assertFalse(t.update(120, 0))
        nowMs += 100L
        assertTrue(t.update(90, 0))
        assertEquals(90, t.refresh)
    }

    @Test
    fun ownerDestructionImmediatelyClearsTargetDuringCadenceAndGrace() {
        val t = target()
        assertTrue(t.update(120, 0, owner = 1))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        assertTrue(t.update(0, 0, owner = GuestRefreshTarget.OWNER_DESTROYED))
        assertEquals(0, t.refresh)
        assertEquals(0, t.frameRate)
        assertNull(t.pendingWithdrawalDelayMs())

        // Also during grace.
        assertTrue(t.update(120, 0, owner = 2))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)
        t.notePanelTarget(cadenceActive = false, selectedHz = 120, baseHz = 120)
        assertTrue(t.update(0, 0, owner = GuestRefreshTarget.OWNER_DESTROYED))
        assertEquals(0, t.refresh)
        assertEquals(0, t.frameRate)
    }

    @Test
    fun replacementOwnerOverridesPreviousTargetEvenAtCadenceRate() {
        val t = target()
        assertTrue(t.update(120, 0, owner = 1))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // A distinct Wayland resource takes ownership with 90 Hz; not an echo of resource 1.
        assertTrue(t.update(90, 0, owner = 2))
        assertEquals(90, t.refresh)
        assertEquals(0, t.frameRate)
    }

    @Test
    fun explicitZeroWithdrawalFlushesAndRetainsGraceEchoProtection() {
        val t = target()
        assertTrue(t.update(165, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 120, baseHz = 165)
        t.notePanelTarget(cadenceActive = false, selectedHz = 165, baseHz = 165)

        // Client sends (0, 0) during grace; withdrawal flushes after WITHDRAWAL_DEFER_MS.
        nowMs += 100L
        assertFalse(t.update(0, 0))
        assertEquals(GuestRefreshTarget.WITHDRAWAL_DEFER_MS, t.pendingWithdrawalDelayMs())
        assertEquals(165, t.refresh)

        nowMs += GuestRefreshTarget.WITHDRAWAL_DEFER_MS - 1L
        assertFalse(t.flushPendingWithdrawal())
        assertEquals(1L, t.pendingWithdrawalDelayMs())
        assertEquals(165, t.refresh)

        nowMs += 1L
        assertTrue(t.flushPendingWithdrawal())
        assertNull(t.pendingWithdrawalDelayMs())
        assertEquals(0, t.refresh)
        assertEquals(0, t.frameRate)

        // Delayed 120 Hz cadence echo still arriving inside the remaining grace window is rejected.
        nowMs += 100L
        assertFalse(t.update(120, 0))
        assertEquals(0, t.refresh)

        // Once the grace window expires, 120 Hz is accepted as a genuine preference.
        nowMs += GuestRefreshTarget.ECHO_GRACE_MS
        assertTrue(t.update(120, 0))
        assertEquals(120, t.refresh)
    }

    @Test
    fun genuineUserChangeDuringCadenceIsAcceptedImmediately() {
        val t = target()
        assertTrue(t.update(120, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // User opens Steam QAM and picks 60 Hz / 60 fps.
        assertTrue(t.update(60, 60))
        assertEquals(60, t.refresh)
        assertEquals(60, t.frameRate)
    }

    @Test
    fun genuineFrameCapAtSameRefreshDuringCadenceIsAcceptedImmediately() {
        val t = target()
        assertTrue(t.update(120, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // User explicitly caps at 45 fps at 90 Hz.
        assertTrue(t.update(90, 45))
        assertEquals(90, t.refresh)
        assertEquals(45, t.frameRate)
    }

    @Test
    fun userRaisingSliderBackToPreCadenceRateAfterEchoReleasesCadence() {
        val t = target()
        assertTrue(t.update(120, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // Steam echoes 90 Hz, then user manually moves Steam QAM back up to 120 Hz.
        assertFalse(t.update(0, 0))
        nowMs += 20L
        assertFalse(t.update(90, 0))
        assertTrue(t.update(120, 0))
        assertEquals(120, t.refresh)
        assertEquals(0, t.frameRate)
    }

    @Test
    fun cadenceWithUnchangedPanelRateDoesNotSuppressGuestUpdates() {
        val t = target()
        assertTrue(t.update(120, 0))
        // Steady 60 fps on a 120 Hz panel keeps 120 Hz (selectedHz == baseHz).
        t.notePanelTarget(cadenceActive = true, selectedHz = 120, baseHz = 120)
        assertTrue(t.update(90, 0))
        assertEquals(90, t.refresh)
    }

    @Test
    fun switchingBetweenCadenceRatesProtectsBothEchoes() {
        val t = target()
        assertTrue(t.update(165, 0))
        t.notePanelTarget(cadenceActive = true, selectedHz = 144, baseHz = 165)
        nowMs += 200L
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 165)

        // Delayed 144 Hz echo and current 90 Hz echo are both ignored.
        nowMs += 300L
        assertFalse(t.update(144, 0))
        assertFalse(t.update(90, 0))
        assertEquals(165, t.refresh)
    }

    @Test
    fun disconnectResetClearsUnifiedLimiterTarget() {
        val t = target()
        assertTrue(t.update(120, 120))
        t.notePanelTarget(cadenceActive = true, selectedHz = 90, baseHz = 120)

        // Gamescope teardown sends (0, 0), which does not match frameRate=120 or cadenceHz=90.
        assertTrue(t.update(0, 0))
        assertEquals(0, t.refresh)
        assertEquals(0, t.frameRate)
    }
}
