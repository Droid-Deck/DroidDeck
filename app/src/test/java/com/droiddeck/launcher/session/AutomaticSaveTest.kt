package com.droiddeck.launcher.session

import com.droiddeck.launcher.session.SessionService.AutomaticSave
import com.droiddeck.launcher.session.SessionService.AutomaticSave.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticSaveTest {
    private val cancelled = SessionSnapshots.Failure("save cancelled", untouched = true)

    @Test fun returnWhileWakingCancelsEvenBeforeTheDumperIsReady() {
        val save = AutomaticSave("auto")
        save.onReturn()
        var signals = 0
        save.control.attach { signals++ }
        save.onReturn()
        assertEquals(1, signals)
        assertFalse(save.blocksRetry(cancelled))
        assertFalse(save.control.commit { error("must not commit") })
        assertEquals(Outcome.RESUME, save.outcome(cancelled, visible = true))
        assertEquals(Outcome.REFREEZE, save.outcome(cancelled, visible = false))
    }

    @Test fun returningAfterCommitRequestsAnImmediateThaw() {
        val save = AutomaticSave("auto")
        save.control.attach { error("must not signal after commit") }
        assertTrue(save.control.commit {})
        assertEquals(Outcome.STOP, save.outcome(null, visible = false))
        save.onReturn()
        assertFalse(save.control.cancelled)
        assertEquals(Outcome.THAW, save.outcome(null, visible = true))
        assertEquals(Outcome.STOP, save.outcome(null, visible = false))
    }

    @Test fun anOutstandingRestoreMustFinishBeforeAnotherFreeze() {
        val save = AutomaticSave("auto")
        assertEquals(Outcome.WAKE_FAILED, save.outcome(cancelled, visible = false, restoreOutstanding = true))
        save.onReturn()
        assertEquals(Outcome.WAKE_FAILED, save.outcome(cancelled, visible = true, guestLost = true))
    }

    @Test fun onlyAnIntactHiddenGuestCanBeSuspendedAgain() {
        val save = AutomaticSave("auto")
        val refused = SessionSnapshots.noRoomFailure(0)
        assertTrue(save.blocksRetry(refused))
        assertEquals(Outcome.REFREEZE, save.outcome(refused, visible = false))
        assertEquals(Outcome.RESUME, save.outcome(refused, visible = true))
        assertEquals(Outcome.STOP, save.outcome(SessionSnapshots.dumpFailure(77, ""), visible = false))
    }
}
