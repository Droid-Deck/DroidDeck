package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionVisibilityPolicyTest {
    @Test fun attachmentPickerKeepsTheDockedDrawerAliveDuringActivityStop() {
        assertFalse(SessionVisibilityPolicy.shouldCloseSecondScreenOnStop(
            screenOff = false, dockedDrawerOpen = true, attachmentPickerOpen = true,
        ))
        assertTrue(SessionVisibilityPolicy.shouldCloseSecondScreenOnStop(
            screenOff = false, dockedDrawerOpen = true, attachmentPickerOpen = false,
        ))
        assertTrue(SessionVisibilityPolicy.shouldCloseSecondScreenOnStop(
            screenOff = false, dockedDrawerOpen = false, attachmentPickerOpen = true,
        ))
        assertFalse(SessionVisibilityPolicy.shouldCloseSecondScreenOnStop(
            screenOff = true, dockedDrawerOpen = false, attachmentPickerOpen = false,
        ))
    }

    @Test fun handsetScreenStateControlsActivityOnDefaultDisplay() {
        assertFalse(SessionVisibilityPolicy.isHidden(true, true, true, false))
        assertTrue(SessionVisibilityPolicy.isHidden(true, false, true, true))
    }

    @Test fun externalDisplayStateControlsActivityIndependentlyOfHandset() {
        assertFalse(SessionVisibilityPolicy.isHidden(true, false, false, true))
        assertTrue(SessionVisibilityPolicy.isHidden(true, true, false, false))
    }

    @Test fun missingActivityDisplayIsHiddenUntilActivityMoves() {
        assertTrue(SessionVisibilityPolicy.isHidden(true, true, false, false))
        assertFalse(SessionVisibilityPolicy.isHidden(true, true, true, false))
    }

    @Test fun stoppedActivityIsHiddenButVisibleXrKeepsSessionVisible() {
        assertTrue(SessionVisibilityPolicy.isHidden(false, true, true, true))
        assertFalse(SessionVisibilityPolicy.isHidden(false, false, true, false, xrActivityVisible = true))
    }

    private fun wait(now: Long, lostAt: Long = 10_000, takenBackAt: Long = 0, pageOpenedAt: Long = 0) =
        SessionVisibilityPolicy.topTakeBackDelayMs(now, lostAt, takenBackAt, pageOpenedAt)

    @Test fun focusIsOnlyTakenBackOnceAPageOverTheSessionWouldHavePausedIt() {
        assertTrue(wait(now = 10_000) in 1..50)
        assertEquals(0, wait(now = 10_050))
    }

    @Test fun aPageTheSessionOpenedGetsLongerToCoverIt() {
        assertTrue(wait(now = 10_050, pageOpenedAt = 9_990) > 0)
        assertEquals(0, wait(now = 10_500, pageOpenedAt = 9_990))
    }

    @Test fun anEarlierPageDoesNotSlowALaterTakeBack() {
        assertEquals(0, wait(now = 10_050, pageOpenedAt = 8_000))
        assertEquals(0, wait(now = 10_050, pageOpenedAt = 10_020))
    }

    @Test fun takeBacksStayApart() {
        assertEquals(200, wait(now = 10_050, takenBackAt = 10_000))
    }
}
