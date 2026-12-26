package com.droiddeck.launcher.session

import android.content.ComponentCallbacks2
import com.droiddeck.launcher.session.AdaptiveSuspendPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveSuspendPolicyTest {
    private val hidden = AdaptiveSuspendPolicy(
        delaySeconds = 120, lowMemory = true, running = true, closing = false, stopRequested = false,
        steam = true, snapshotsOn = true, suspended = true, suspending = false, resuming = false,
        resumeFailed = false, saving = false, saved = false, blocked = false, downloadsBlocking = false,
        signInHold = false, signInNeedsSession = false, browserActive = false,
        activityVisible = false, xrVisible = false, screenOn = true,
    )

    @Test fun onlyAnUninterruptedAppSwitchReachesTheDeadline() {
        assertEquals(Action.ARM, hidden.action(false))
        assertEquals(Action.KEEP, hidden.action(true))
        assertEquals(Action.SAVE, hidden.action(true, expired = true))
        assertEquals(Action.CANCEL, hidden.copy(screenOn = false).action(true))
        assertEquals(Action.CANCEL, hidden.copy(screenOn = false).action(false))
        assertEquals(Action.CANCEL, hidden.copy(activityVisible = true).action(false))
        assertEquals(Action.ARM, hidden.action(false))
    }

    @Test fun everyBlockerCancelsAndPreventsBothTriggers() {
        val blocked = listOf(
            hidden.copy(delaySeconds = 0), hidden.copy(delaySeconds = -1), hidden.copy(running = false),
            hidden.copy(closing = true), hidden.copy(stopRequested = true), hidden.copy(steam = false),
            hidden.copy(snapshotsOn = false), hidden.copy(suspended = false), hidden.copy(suspending = true),
            hidden.copy(resuming = true), hidden.copy(resumeFailed = true), hidden.copy(saving = true),
            hidden.copy(saved = true), hidden.copy(blocked = true), hidden.copy(downloadsBlocking = true),
            hidden.copy(signInHold = true), hidden.copy(signInNeedsSession = true), hidden.copy(browserActive = true),
            hidden.copy(activityVisible = true), hidden.copy(xrVisible = true), hidden.copy(screenOn = false),
        )
        for (state in blocked) {
            assertEquals(state.toString(), Action.CANCEL, state.action(false))
            assertEquals(state.toString(), Action.CANCEL, state.action(true))
            assertEquals(state.toString(), Action.CANCEL, state.action(true, expired = true))
            assertEquals(state.toString(), Action.CANCEL, state.action(true, trim = ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
        }
    }

    @Test fun onlyCriticalPressureShortensTheWaitAndOnlyWhenEnabled() {
        for (level in listOf(0, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL - 1, ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)) {
            assertEquals(Action.KEEP, hidden.action(true, trim = level))
        }
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) {
            assertEquals(Action.SAVE, hidden.action(false, trim = level))
            assertEquals(Action.SAVE, hidden.action(true, trim = level))
            assertEquals(Action.KEEP, hidden.copy(lowMemory = false).action(true, trim = level))
        }
        assertEquals(Action.SAVE, hidden.copy(lowMemory = false).action(true, expired = true))
    }
}
