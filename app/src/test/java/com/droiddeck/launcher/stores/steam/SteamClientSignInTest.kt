package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.session.SessionPhase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamClientSignInTest {
    @Test fun syncsAfterTheNewClientSessionEnds() {
        assertTrue(SteamClientSignIn.shouldSync("previous-session", null, "steam-login-session"))
    }

    @Test fun doesNotSyncIfTheRequestedSessionNeverStarted() {
        assertFalse(SteamClientSignIn.shouldSync("previous-session", null, "previous-session"))
    }

    @Test fun syncsAfterReturningFromAnAlreadyRunningSteamSession() {
        assertTrue(SteamClientSignIn.shouldSync(null, "active-steam-session", "active-steam-session"))
    }

    @Test fun doesNotSyncIfTheActiveSessionChangedBeforeReturning() {
        assertFalse(SteamClientSignIn.shouldSync(null, "requested-session", "different-session"))
    }

    @Test fun accountSwitchAuthorizationOnlyMatchesTheCompletedSession() {
        assertTrue(SteamClientSignIn.accountSwitchAuthorizationMatches("completed-session", "completed-session"))
        assertFalse(SteamClientSignIn.accountSwitchAuthorizationMatches("completed-session", "later-session"))
        assertFalse(SteamClientSignIn.accountSwitchAuthorizationMatches("completed-session", null))
        assertFalse(SteamClientSignIn.accountSwitchAuthorizationMatches(null, "completed-session"))
    }

    @Test fun aDelayedStoreSignInResumeOnlyTargetsItsOriginalRunningSession() {
        assertTrue(SteamClientSignIn.delayedResumeStillTargetsCurrentSession(
            isStoreSignIn = true, isResume = true, targetSessionId = "active", sessionRunning = true, currentSessionId = "active",
        ))
        assertFalse(SteamClientSignIn.delayedResumeStillTargetsCurrentSession(
            isStoreSignIn = true, isResume = true, targetSessionId = "active", sessionRunning = false, currentSessionId = "active",
        ))
        assertFalse(SteamClientSignIn.delayedResumeStillTargetsCurrentSession(
            isStoreSignIn = true, isResume = true, targetSessionId = "active", sessionRunning = true, currentSessionId = "other",
        ))
        assertFalse(SteamClientSignIn.delayedResumeStillTargetsCurrentSession(
            isStoreSignIn = true, isResume = true, targetSessionId = null, sessionRunning = true, currentSessionId = "active",
        ))
        assertTrue(SteamClientSignIn.delayedResumeStillTargetsCurrentSession(
            isStoreSignIn = false, isResume = true, targetSessionId = null, sessionRunning = false, currentSessionId = null,
        ))
    }

    @Test fun waitsUntilTheRequestedSessionHasEnded() {
        assertFalse(SteamClientSignIn.readyToFinish(true, true, true, SessionPhase.READY))
        assertFalse(SteamClientSignIn.readyToFinish(true, true, false, SessionPhase.STOPPING))
        assertTrue(SteamClientSignIn.readyToFinish(true, true, false, SessionPhase.IDLE))
        assertFalse(SteamClientSignIn.readyToFinish(false, true, false, SessionPhase.IDLE))
    }

    @Test fun queuedButUndispatchedSignInSurvivesAnIdleLauncherResume() {
        assertFalse(SteamClientSignIn.readyToFinish(true, false, false, SessionPhase.IDLE))
        assertTrue(SteamClientSignIn.readyToFinish(true, true, false, SessionPhase.IDLE))
    }

    @Test fun onlyAStoredDroidDeckSignInRequestCanOpenTheFallback() {
        assertTrue(SteamClientSignIn.openRequestMatches(SteamClientSignIn.ACTION_OPEN, "request", "request"))
        assertFalse(SteamClientSignIn.openRequestMatches(SteamClientSignIn.ACTION_OPEN, "forged", "request"))
        assertFalse(SteamClientSignIn.openRequestMatches(SteamClientSignIn.ACTION_OPEN, null, "request"))
        assertFalse(SteamClientSignIn.openRequestMatches("external.action", "request", "request"))
    }
}
